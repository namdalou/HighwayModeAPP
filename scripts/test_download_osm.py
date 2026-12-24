#!/usr/bin/env python3
"""download_osm.py の試験（手元の小さなサーバーで、切れる・遅い・入れ替わる などをまねる。約 6 秒）。

    python3 scripts/test_download_osm.py
"""
import concurrent.futures
import hashlib
import http.server
import os
import random
import re
import subprocess
import sys
import tempfile
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
SIZE = 3_000_000


def data(seed, size=SIZE):
    return b"\x00\x00\x00\x0d\x0a\x09OSMHeader" + random.Random(seed).randbytes(size - 15)


def read(path):
    if not os.path.exists(path):
        return b""
    with open(path, "rb") as f:
        return f.read()


class Site:
    """1 つの配布元のまね。cuts: つなぐたびに、何バイト送ったら切るか（無くなったら最後まで）"""

    def __init__(self, body, cuts=(), rate=None, ranges=True, md5=True, stall=False, wrong_md5=False, latest=None, status=None):
        self.body = body
        self.cuts = list(cuts)
        self.rate = rate
        self.ranges = ranges
        self.md5 = md5
        self.stall = stall
        self.wrong_md5 = wrong_md5
        self.latest = latest          # 「latest」の転送先（呼ぶと名前を返す）
        self.status = status
        self.replace_with = None      # 1 回切れたあとに入れ替わる中身
        self.tags = None              # つなぐたびに違う ETag（同じファイルを何台かのサーバーで配っているとき）
        self.miss = 0                 # 続きを頼まれたとき、この回数だけ 404 を返す
        self.requests = []            # 頼まれた続きの位置
        self.sent = 0
        site = self

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_):
                pass

            def do_GET(self):
                site.handle(self)

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def url(self, name="japan-latest.osm.pbf"):
        return f"http://127.0.0.1:{self.server.server_address[1]}/asia/{name}"

    def handle(self, h):
        body = self.body
        if h.path.endswith(".md5"):
            if not self.md5 or "-latest" in h.path:
                return self.small(h, 404, b"no")
            d = hashlib.md5(b"x" if self.wrong_md5 else body).hexdigest()
            return self.small(h, 200, f"{d}  japan.osm.pbf\n".encode())
        if self.status:
            return self.small(h, self.status, b"busy")
        if self.latest and "-latest" in h.path:
            h.send_response(302)
            h.send_header("Location", "/asia/" + self.latest())
            h.send_header("Content-Length", "0")
            h.end_headers()
            return None
        tag = '"' + (next(self.tags) if self.tags else hashlib.md5(body).hexdigest()[:8]) + '"'
        at = 0
        if self.miss and h.headers.get("Range"):
            self.miss -= 1
            return self.small(h, 404, b"no")
        m = re.match(r"bytes=(\d+)-$", h.headers.get("Range", ""))
        if m and self.ranges and h.headers.get("If-Range", tag) == tag:
            at = int(m[1])
            h.send_response(206)
            h.send_header("Content-Range", f"bytes {at}-{len(body) - 1}/{len(body)}")
        else:
            h.send_response(200)
        self.requests.append(at)
        h.send_header("Content-Length", str(len(body) - at))
        h.send_header("ETag", tag)
        h.send_header("Last-Modified", "Sun, 20 Dec 2026 20:21:22 GMT")
        h.end_headers()
        end = min(len(body), at + self.cuts.pop(0)) if self.cuts else len(body)
        cut = end < len(body)
        try:
            while at < end:
                n = min(65536, end - at)
                if self.rate:
                    n = min(n, max(1, int(self.rate / 20)))
                    time.sleep(n / self.rate)
                h.wfile.write(body[at:at + n])
                at += n
                self.sent += n
            h.wfile.flush()
            if cut and self.stall:
                time.sleep(3)
        except OSError:
            pass
        if cut:
            h.close_connection = True
            if self.replace_with is not None:
                self.body = self.replace_with
        return None

    @staticmethod
    def small(h, code, text):
        h.send_response(code)
        h.send_header("Content-Length", str(len(text)))
        h.end_headers()
        h.wfile.write(text)


class DownloadTest(unittest.TestCase):
    def run_it(self, *urls, **options):
        o = {"min-size": 100_000, "window": 0.6, "stall": 1, "waits": "0.05,0.1,0.1", "short-wait": 0.2, "long-wait": 30,
             "slow-minutes": 5 / 60, "give-up-minutes": 3 / 60, "deadline-minutes": 1, "report": 0.5}
        o.update(options)
        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "japan.osm.pbf")
            used = os.path.join(d, "used.txt")
            cmd = [sys.executable, os.path.join(HERE, "download_osm.py"), *urls, "--out", out, "--used", used]
            for k, v in o.items():
                cmd += [f"--{k}", str(v)]
            p = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", timeout=60)
            self.log = p.stdout
            self.code = p.returncode
            if self.code == 0:      # 取りかけのファイルを残していない
                self.assertEqual(["japan.osm.pbf", "used.txt"], sorted(os.listdir(d)), self.log)
            self.used = read(used).decode().strip()
            return read(out) or None

    def test_plain(self):
        a = Site(data(1))
        self.assertEqual(a.body, self.run_it(a.url()), self.log)
        self.assertIn("MD5 あり", self.log)

    def test_resumes_where_it_was_cut(self):
        a = Site(data(1), cuts=[1_000_000, 700_000, 900_000])
        b = Site(data(2))
        self.assertEqual(a.body, self.run_it(a.url(), b.url()), self.log)
        self.assertEqual([0, 1_000_000, 1_700_000, 2_600_000], a.requests, self.log)
        self.assertEqual(SIZE, a.sent)       # 同じ所を 2 度取っていない
        self.assertEqual([], b.requests)     # 予備の配布元は使っていない

    def test_starts_over_when_the_file_was_replaced(self):
        a = Site(data(1), cuts=[2_000_000])
        a.replace_with = data(3, SIZE + 1234)
        self.assertEqual(data(3, SIZE + 1234), self.run_it(a.url()), self.log)
        self.assertIn("はじめから", self.log)

    def test_keeps_the_dated_file_when_latest_moves_on(self):
        old, new = Site(data(1), cuts=[2_000_000]), data(3)
        names = iter(["japan-261219.osm.pbf"] + ["japan-261220.osm.pbf"] * 9)
        old.latest = lambda: next(names)
        got = self.run_it(old.url())
        self.assertEqual(old.body, got, self.log)
        self.assertNotEqual(new, got)
        self.assertTrue(self.used.endswith("japan-261219.osm.pbf"), self.used)

    def test_starts_over_when_replaced_without_md5(self):
        a = Site(data(1), cuts=[2_000_000], md5=False)
        a.replace_with = data(3)      # 大きさは同じ。ETag で分かる
        self.assertEqual(data(3), self.run_it(a.url()), self.log)

    def test_resumes_from_a_mirror_with_another_tag(self):
        a = Site(data(1), cuts=[1_000_000, 1_000_000])
        a.tags = iter(["a", "b", "c", "d"])
        self.assertEqual(a.body, self.run_it(a.url()), self.log)
        self.assertEqual([0, 1_000_000, 2_000_000], a.requests, self.log)

    def test_resumes_when_the_file_was_missing_for_a_moment(self):
        a = Site(data(1), cuts=[1_000_000])
        a.miss = 2
        self.assertEqual(a.body, self.run_it(a.url()), self.log)
        self.assertEqual([0, 1_000_000], a.requests, self.log)

    def test_starts_over_when_the_file_is_gone(self):
        a = Site(data(1), cuts=[1_000_000])
        a.miss = 3
        self.assertEqual(a.body, self.run_it(a.url()), self.log)
        self.assertEqual([0, 0], a.requests, self.log)

    def test_spare_when_cut_again_and_again(self):
        # 少し届いては切れる: 1 回ごとの速さは速くても、全体では遅い
        a, b = Site(data(1), cuts=[20_000] * 200), Site(data(2))
        self.assertEqual(b.body, self.run_it(a.url(), b.url()), self.log)
        self.assertIn("遅すぎます", self.log)

    def test_server_without_ranges(self):
        a = Site(data(1), cuts=[1_500_000], ranges=False)
        self.assertEqual(a.body, self.run_it(a.url()), self.log)

    def test_nothing_arrives_for_a_while(self):
        a = Site(data(1), cuts=[1_000_000], stall=True)
        self.assertEqual(a.body, self.run_it(a.url()), self.log)
        self.assertEqual([0, 1_000_000], a.requests, self.log)

    def test_spare_when_not_reachable(self):
        a = Site(data(1))
        a.server.shutdown()
        a.server.server_close()
        b = Site(data(2), cuts=[1_000_000])
        self.assertEqual(b.body, self.run_it(a.url(), b.url()), self.log)
        self.assertIn("切り替えます", self.log)
        self.assertEqual([0, 1_000_000], b.requests, self.log)

    def test_spare_when_the_server_is_busy(self):
        a, b = Site(data(1), status=503), Site(data(2))
        self.assertEqual(b.body, self.run_it(a.url(), b.url()), self.log)

    def test_spare_when_too_slow(self):
        a, b = Site(data(1), rate=100_000), Site(data(2))
        t = time.monotonic()
        self.assertEqual(b.body, self.run_it(a.url(), b.url()), self.log)
        self.assertIn("遅すぎます", self.log)
        self.assertLess(time.monotonic() - t, 6)

    def test_stays_when_a_little_slow(self):
        a, b = Site(data(1), rate=1_500_000), Site(data(2))
        self.assertEqual(a.body, self.run_it(a.url(), b.url()), self.log)
        self.assertEqual([], b.requests)

    def test_uses_the_faster_one_when_both_are_slow(self):
        # 予備の方がもっと遅い: 戻って、続きから取る
        a, b = Site(data(1), rate=400_000), Site(data(2), rate=60_000)
        self.assertEqual(a.body, self.run_it(a.url(), b.url()), self.log)
        self.assertEqual(2, len(a.requests), self.log)
        self.assertGreater(a.requests[1], 0)
        self.assertEqual(1, len(b.requests), self.log)

    def test_spare_when_broken(self):
        a, b = Site(data(1), wrong_md5=True), Site(data(2), md5=False)
        self.assertEqual(b.body, self.run_it(a.url(), b.url()), self.log)
        self.assertIn("MD5 と合いません", self.log)

    def test_spare_when_not_a_map(self):
        for body in (b"<html>" * 100, b"<html>" * 100_000):
            a, b = Site(body, md5=False), Site(data(2))
            self.assertEqual(b.body, self.run_it(a.url(), b.url()), self.log)

    def test_gives_up_when_nothing_works(self):
        a, b = Site(data(1), status=500), Site(b"x" * 1000)
        t = time.monotonic()
        self.assertIsNone(self.run_it(a.url(), b.url(), **{"long-wait": 0.5}))
        self.assertEqual(1, self.code)
        self.assertIn("::error::", self.log)
        self.assertLess(time.monotonic() - t, 15)


def run_one(name):
    result = unittest.TestResult()
    t = time.monotonic()
    DownloadTest(name).run(result)
    return name, time.monotonic() - t, "".join(text for _, text in result.failures + result.errors)


if __name__ == "__main__":
    # 待っている時間がほとんどなので、4 つずつ同時に試す
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        done = list(pool.map(run_one, unittest.TestLoader().getTestCaseNames(DownloadTest)))
    for test, sec, text in done:
        print(f"{'NG' if text else 'OK'} {test}（{sec:.1f} 秒）" + (f"\n{text}" if text else ""), flush=True)
    bad = sum(1 for _, _, text in done if text)
    print(f"{len(done)} 件中 {len(done) - bad} 件成功")
    sys.exit(1 if bad else 0)
