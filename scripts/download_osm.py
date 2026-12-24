#!/usr/bin/env python3
"""大きなファイル（日本全体の OpenStreetMap のデータ。約 2〜3GB）を、2 つ以上の配布元から取る（build-hwdb で使う。v2.27）。

使い方:
    python3 scripts/download_osm.py --out japan.osm.pbf 配布元の URL 予備の配布元の URL …

 - 途中で切れたら、続きから取り直す。続きを取るのは、配布元のファイルが前と同じとき（全体の大きさと、最後に MD5。
   MD5 が無い配布元では ETag・更新日時）だけ。入れ替わっていたら、はじめから取り直す（別の日のデータをつなぎ合わせないため）
 - 遅すぎるとき（いまの速さでは残りに --slow-minutes 分より長くかかる）は、ほかの配布元に切り替える。
   ほかの配布元も遅いときは、残りの時間が短い方を使う。取りかけのファイルは残しておき、戻ってきたら続きから取る
 - つながらない・何度も切れるときも、ほかの配布元に切り替える
 - 取り終えたら、大きさ・配布元の MD5（あれば）・中身の先頭（OpenStreetMap のファイルか）を確かめる

12/14 の定期実行は、いつもの配布元がとても遅く（0.3〜0.5MB/秒）、48 分・53% で切れたあと、はじめから取り直して
時間切れになった（v2.26 まで）。
"""
import argparse
import hashlib
import http.client
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

AGENT = "osm-extract-downloader/1.0"
CHUNK = 256 * 1024


def say(text):
    print(text, flush=True)


def warn(text):
    say(f"::warning::{text}")


def mb(n):
    return f"{n / 1e6:,.0f}MB"


def minutes(sec):
    return f"{sec / 60:.0f} 分" if sec >= 90 else f"{sec:.0f} 秒"


class Problem(Exception):
    """この配布元からは、いまは取れない（理由つき）。retry が False なら、しばらくこの配布元を使わない"""

    def __init__(self, text, retry=True):
        super().__init__(text)
        self.retry = retry


class Source:
    """配布元 1 つと、そこからの取りかけのファイル"""

    def __init__(self, url, order, args):
        self.url = url
        self.args = args
        self.order = order
        self.name = urllib.parse.urlsplit(url).netloc
        self.path = f"{args.out}.part{order + 1}"
        if os.path.exists(self.path):
            os.remove(self.path)
        self.have = 0
        self.total = None
        # つながったときの本当の URL（「latest」は日付の付いたファイルに転送されることがある。続きは同じファイルから）
        self.final_url = None
        # 同じファイルかどうかの印（ETag か更新日時）
        self.mark = None
        self.md5 = None
        # 直近の速さ [バイト/秒]（まだ分からなければ None）と、それを測るための（時刻, 位置）。
        # 切れて取り直すまでの待ち時間も入れる（少しずつしか届かずに何度も切れるときも、遅いと分かるように）
        self.speed = None
        self.marks = []
        self.errors = 0
        # 続きを頼んだファイルが、続けて何回見つからなかったか
        self.missing = 0
        self.not_before = 0.0

    def eta(self):
        """残りにかかる見込みの時間 [秒]（速さがまだ分からなければ 0 = 試す価値がある）"""
        if self.speed is None:
            return 0.0
        left = (self.total or self.args.min_size) - self.have
        return left / max(self.speed, 1.0)

    def restart(self):
        self.have = 0
        self.total = None
        self.mark = None
        self.md5 = None
        self.final_url = None
        self.marks = []
        self.missing = 0
        self.errors = 0
        if os.path.exists(self.path):
            os.remove(self.path)

    def request(self, url, headers=None):
        h = {"User-Agent": AGENT, "Accept-Encoding": "identity"}
        h.update(headers or {})
        return urllib.request.urlopen(urllib.request.Request(url, headers=h), timeout=self.args.stall)

    def connect(self):
        """つないで、続き（またははじめ）から読めるようにする"""
        headers = {}
        if self.have > 0:
            headers["Range"] = f"bytes={self.have}-"
            # MD5 があれば、つなぎ合わせたものが正しいかは最後に分かる。配布元のサーバーが何台かあると、同じファイルでも
            # ETag が違うことがあるので、そのときは全体の大きさだけを見る
            if self.mark and not self.md5:
                headers["If-Range"] = self.mark
        try:
            r = self.request(self.final_url if self.have > 0 else self.url, headers)
        except urllib.error.HTTPError as e:
            code = e.code
            e.close()
            if self.have > 0 and code in (404, 410, 412, 416):
                self.missing += 1
                if self.missing >= 3:
                    self.restart()
                    raise Problem(f"取りかけのファイルが無くなっていました（HTTP {code}）")
            raise Problem(f"HTTP {code}")
        if r.status == 206:
            m = re.match(r"bytes (\d+)-\d+/(\d+)", r.headers.get("Content-Range", ""))
            if not m or int(m[1]) != self.have or int(m[2]) != self.total:
                r.close()
                self.restart()
                raise Problem("取りかけのファイルが新しいものに入れ替わっていました")
            self.missing = 0
            say(f"{self.name}: 続きから取ります（{mb(self.have)} / {mb(self.total)}）")
            return r
        # はじめから（続きを頼んだのに全体が返ってきた = ファイルが入れ替わった・続きに対応していない）
        if self.have > 0:
            say(f"{self.name}: ファイルが新しくなったか、続きに対応していないので、はじめから取り直します")
            self.restart()
        n = r.headers.get("Content-Length")
        self.total = int(n) if n and n.isdigit() else None
        if self.total is not None and self.total < self.args.min_size:
            size = self.total
            r.close()
            self.restart()
            raise Problem(f"ファイルが小さすぎます（{size:,} バイト）", retry=False)
        self.final_url = r.geturl()
        tag = r.headers.get("ETag")
        self.mark = tag if tag and not tag.startswith("W/") else r.headers.get("Last-Modified")
        self.md5 = self.fetch_md5()
        say(
            f"{self.name}: 取り始めます（{self.final_url}・{mb(self.total) if self.total else '大きさ不明'}"
            f"・更新 {r.headers.get('Last-Modified', '不明')}・MD5 {'あり' if self.md5 else 'なし'}）"
        )
        return r

    def fetch_md5(self):
        """配布元の MD5（<ファイル>.md5。「-latest」を付けない名前のこともある）。無ければ None"""
        urls = [self.final_url + ".md5"]
        if "-latest" in self.final_url:
            urls.append(self.final_url.replace("-latest", "") + ".md5")
        for u in urls:
            try:
                with self.request(u) as r:
                    m = re.match(rb"\s*([0-9a-fA-F]{32})\b", r.read(4096))
                    if m:
                        return m[1].decode().lower()
            except (OSError, http.client.HTTPException):
                continue
        return None

    def check(self):
        """取り終えたファイルを確かめる。合わなければ捨てる"""
        size = os.path.getsize(self.path)
        problem = None
        if size < self.args.min_size:
            problem = f"ファイルが小さすぎます（{size:,} バイト）"
        else:
            with open(self.path, "rb") as f:
                # .osm.pbf は、先頭の塊の名前が必ず OSMHeader
                if self.args.pbf and b"OSMHeader" not in f.read(64):
                    problem = "OpenStreetMap のファイル（.osm.pbf）ではありません"
                elif self.md5:
                    f.seek(0)
                    h = hashlib.md5()
                    while True:
                        b = f.read(4 * 1024 * 1024)
                        if not b:
                            break
                        h.update(b)
                    if h.hexdigest() not in (self.md5, self.fetch_md5()):
                        problem = "配布元の MD5 と合いません（途中で壊れた）"
        if problem:
            self.restart()
            raise Problem(problem, retry=False)


class Slow(Exception):
    """遅すぎるので、ほかの配布元へ"""


class Downloader:
    def __init__(self, args):
        self.args = args
        self.sources = [Source(u, i, args) for i, u in enumerate(args.urls)]
        self.begin = time.monotonic()
        self.progress_at = self.begin

    def left(self):
        return self.args.deadline_minutes * 60 - (time.monotonic() - self.begin)

    def choose(self, last):
        """
        次に使う配布元。前と同じもの（遅すぎなければ）、なければ残りの時間の見込みが短い順（同じなら書いた順）。
        少し待てば使えるものは待つ。どれも休ませている間なら、いちばん早く使えるようになるもの
        """
        now = time.monotonic()
        ready = [s for s in self.sources if s.not_before - now <= self.args.short_wait]
        if last in ready and last.eta() <= self.args.slow_minutes * 60:
            s = last
        elif ready:
            s = min(ready, key=lambda q: (q.eta(), q.order))
        else:
            s = min(self.sources, key=lambda q: (q.not_before, q.order))
        if s.not_before > now:
            time.sleep(min(s.not_before - now, max(0.0, self.left())))
        return s

    def better(self, s):
        """s よりずっと早く終わりそうな、いま使える配布元"""
        now = time.monotonic()
        for o in sorted(self.sources, key=lambda q: (q.eta(), q.order)):
            if o is not s and o.not_before <= now and o.eta() < 0.7 * s.eta():
                return o
        return None

    def read(self, s):
        """つないで、終わり・切れる・遅すぎるまで読む"""
        a = self.args
        with s.connect() as r:
            shown = time.monotonic()
            marks = s.marks
            if not marks or marks[-1][1] > s.have:
                marks[:] = [(shown, s.have)]
            with open(s.path, "ab") as f:
                while True:
                    # read1: 届いた分だけすぐ返す（遅いときも速さが分かるように）
                    b = r.read1(CHUNK)
                    now = time.monotonic()
                    if not b:
                        break
                    f.write(b)
                    s.have += len(b)
                    self.progress_at = now
                    if now - marks[-1][0] >= a.window / 30:
                        marks.append((now, s.have))
                        while len(marks) > 2 and now - marks[1][0] >= a.window:
                            marks.pop(0)
                    if now - marks[0][0] >= a.window:
                        s.speed = (s.have - marks[0][1]) / (now - marks[0][0])
                        if s.eta() > a.slow_minutes * 60 and self.better(s):
                            raise Slow()
                    if now - shown >= a.report:
                        shown = now
                        v = (s.have - marks[0][1]) / max(now - marks[0][0], 0.1)
                        rest = f"・残り約 {minutes((s.total - s.have) / max(v, 1))}" if s.total else ""
                        say(f"  {mb(s.have)}{f' / {mb(s.total)}（{100 * s.have / s.total:.0f}%）' if s.total else ''}・{v / 1e6:.1f}MB/秒{rest}")
                    if self.left() <= 0:
                        raise TimeoutError
        if s.total is not None and s.have < s.total:
            raise Problem(f"{mb(s.have)} / {mb(s.total)} で切れました")

    def run(self):
        a = self.args
        last = None
        while True:
            if self.left() <= 0:
                say(f"::error::{a.deadline_minutes:.0f} 分たっても取り終わりませんでした")
                return None
            if time.monotonic() - self.progress_at > a.give_up_minutes * 60:
                say(f"::error::どの配布元からも {a.give_up_minutes:.0f} 分間 取れませんでした")
                return None
            s = self.choose(last)
            if last is not None and s is not last:
                say(f"配布元を切り替えます: {last.name} → {s.name}")
                s.marks = []
            last = s
            had = s.have
            try:
                self.read(s)
                s.check()
                os.replace(s.path, a.out)
                for o in self.sources:
                    if o is not s:
                        o.restart()
                return s
            except Slow:
                warn(
                    f"{s.name} が遅すぎます（{s.speed / 1e6:.2f}MB/秒。残り {mb((s.total or 0) - s.have)} に約 {minutes(s.eta())}）。"
                    "ほかの配布元を試します"
                )
            except TimeoutError as e:
                if self.left() > 0:
                    self.failed(s, had, f"{a.stall:.0f} 秒間 何も届きません" if not str(e) else str(e))
            except Problem as e:
                self.failed(s, had, str(e), e.retry)
            except (OSError, http.client.HTTPException) as e:
                reason = getattr(e, "reason", None)
                self.failed(s, had, f"{type(e).__name__}: {reason or e}")

    def failed(self, s, had, text, retry=True):
        """切れた・つながらない: 少し待って同じ配布元から。続けて 4 回進まなければ、しばらくほかの配布元を使う"""
        if s.have > had:
            s.errors = 0
        s.errors += 1
        waits = self.args.waits
        long = not retry or s.errors > len(waits)
        wait = self.args.long_wait if long else waits[s.errors - 1]
        s.not_before = time.monotonic() + wait
        again = "続きから" if s.have else "はじめから" if had else ""
        warn(f"{s.name}: {text}。" + (f"{minutes(wait)}間はほかの配布元を使います" if long else f"{wait:.0f} 秒後に{again}取り直します"))


def main():
    p = argparse.ArgumentParser(description="大きなファイルを、続きから取り直しながら・配布元を切り替えながら取る")
    p.add_argument("urls", nargs="+", help="配布元の URL（先に書いたものを先に使う）")
    p.add_argument("--out", required=True)
    p.add_argument("--min-size", type=int, default=500_000_000, help="これより小さいファイルは使わない（エラーのページなど）")
    p.add_argument("--deadline-minutes", type=float, default=140, help="全体の制限時間")
    p.add_argument("--give-up-minutes", type=float, default=60, help="どの配布元からも進まないまま、これだけたったらあきらめる")
    p.add_argument("--slow-minutes", type=float, default=25, help="残りにこれより長くかかりそうなら、ほかの配布元を試す")
    p.add_argument("--window", type=float, default=120, help="速さを見る長さ [秒]")
    p.add_argument("--stall", type=float, default=60, help="これだけ何も届かなければ、切れたとみなす [秒]")
    p.add_argument("--report", type=float, default=30, help="進み具合を出す間隔 [秒]")
    p.add_argument("--waits", type=lambda t: [float(x) for x in t.split(",")], default=[10.0, 20.0, 30.0], help="取り直すまでの待ち時間 [秒]（コンマ区切り）")
    p.add_argument("--short-wait", type=float, default=30, help="これくらいの待ち時間なら、同じ配布元を待つ [秒]")
    p.add_argument("--long-wait", type=float, default=600, help="続けて失敗した配布元を休ませる時間 [秒]")
    p.add_argument("--no-pbf", dest="pbf", action="store_false", help="中身の先頭を確かめない（.osm.pbf 以外）")
    p.add_argument("--used", help="使った配布元の URL を書くファイル")
    args = p.parse_args()
    d = Downloader(args)
    s = d.run()
    if s is None:
        return 1
    sec = time.monotonic() - d.begin
    say(f"取得元: {s.final_url}（{mb(os.path.getsize(args.out))}・{minutes(sec)}）")
    if args.used:
        with open(args.used, "w", encoding="utf-8") as f:
            f.write(s.final_url + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
