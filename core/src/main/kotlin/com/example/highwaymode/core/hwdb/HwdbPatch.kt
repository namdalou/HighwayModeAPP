package com.example.highwaymode.core.hwdb

import com.example.highwaymode.core.net.CancelToken
import com.example.highwaymode.core.osm.TileId
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * 地図データ（HWDB）の「変わったところだけ」の配布（v2.25）。
 *
 *  - [rebase]: 新しく作ったファイルのうち、中身が公開中の版と同じタイル（[HwdbDiff.tileFingerprint]）は、
 *    公開中の版の圧縮済みのバイト列をそのまま使う。これで、変わっていないタイルはどの版でもバイト単位で同じになる
 *    （作成ツールの並び順の揺れ・圧縮の違いがあっても）。
 *  - [create]: 前の版 → 新しい版の差分ファイル（.hwdp）を作る。新しい版の先頭（メタ情報・タイル目録）と、
 *    前の版とバイト列の違うタイルの本体だけを入れる。
 *  - [apply]: 端末にある前の版と差分ファイルから新しい版を組み立てる。最後に大きさと SHA-256 を確かめるので、
 *    組み立てに使った前の版が違っても、壊れたファイルを使うことは無い（呼び出し側は全体のダウンロードに切り替える）。
 *
 * 差分ファイルの形（版 1）:
 *   "HWDP" | 版(u8) | 前の版の名前 | 前の版の SHA-256 | 新しい版の名前 | 新しい版の SHA-256 | 新しい版の大きさ(varLong)
 *   | 先頭の長さ(varInt) | 新しい版の先頭 | タイルの数(varInt) | { iy(zigzag) ix(zigzag) 長さ(varInt) 本体 } × タイルの数
 *   文字列は長さ(varInt)＋UTF-8。タイルは新しい版の中の並び（本体の位置の順）。
 */
object HwdbPatch {
    const val FORMAT = 1
    /** 差分ファイルの拡張子 */
    const val EXT = ".hwdp"
    private val MAGIC = byteArrayOf('H'.code.toByte(), 'W'.code.toByte(), 'D'.code.toByte(), 'P'.code.toByte())

    class RebaseResult(val tiles: Int, val reused: Int, val reusedBytes: Long, val newTiles: Int, val newBytes: Long)

    /** 差分ファイルの情報 */
    class Info(
        val fromVersion: String,
        val fromSha256: String,
        val toVersion: String,
        val toSha256: String,
        val toLength: Long,
        /** 中に入れたタイルの数 */
        val tiles: Int,
        /** 差分ファイルの大きさ */
        val bytes: Long
    ) {
        fun withTiles(n: Int) = Info(fromVersion, fromSha256, toVersion, toSha256, toLength, n, bytes)
    }

    /**
     * [built]（新しく作ったファイル）を [out] に書き直す。中身が [base] と同じタイルは [base] のバイト列を使う。
     * メタ情報・タイルの並び・中身は [built] と同じ。
     */
    fun rebase(base: HwdbFile, built: HwdbFile, out: File): RebaseResult {
        val keys = built.tiles.sortedWith(compareBy({ it.iy }, { it.ix }))
        val list = ArrayList<HwdbFile.RawTile>(keys.size)
        var reused = 0
        var reusedBytes = 0L
        var fresh = 0
        var freshBytes = 0L
        for (t in keys) {
            val e = built.entry(t) ?: continue
            if (e.compLen == 0) {
                list.add(HwdbFile.RawTile(t, ByteArray(0), 0, 0, e.partial))
                continue
            }
            val b = base.entry(t)
            var raw: HwdbFile.RawTile? = null
            if (b != null && b.compLen > 0 && b.partial == e.partial) {
                val same = try {
                    val x = base.read(t)
                    val y = built.read(t)
                    x != null && y != null && HwdbDiff.tileFingerprint(x, b.partial) == HwdbDiff.tileFingerprint(y, e.partial)
                } catch (ex: IOException) {
                    false
                }
                if (same) {
                    val comp = base.readCompressed(t)
                    if (comp != null && comp.size == b.compLen) {
                        raw = HwdbFile.RawTile(t, comp, b.rawLen, b.crc, e.partial)
                        reused++
                        reusedBytes += comp.size
                    }
                }
            }
            if (raw == null) {
                val comp = built.readCompressed(t) ?: throw IOException("HWDB: タイル ${t.key()} を読めません")
                raw = HwdbFile.RawTile(t, comp, e.rawLen, e.crc, e.partial)
                fresh++
                freshBytes += comp.size
            }
            list.add(raw)
        }
        HwdbFile.writeRaw(out, built.meta, list)
        return RebaseResult(keys.size, reused, reusedBytes, fresh, freshBytes)
    }

    /**
     * [base] → [target] の差分ファイルを [out] に書く。書いたあと、実際に組み立てて SHA-256 が合うことを確かめる。
     * @param baseSha256 [base] のファイルの SHA-256（差分ファイルに記録する）
     */
    fun create(base: HwdbFile, baseSha256: String, target: File, out: File): Info {
        val toSha = HwdbManifest.sha256(target)
        val info: Info
        HwdbFile.open(target).use { tg ->
            val header = tg.readHeader()
            val order = tg.tiles.mapNotNull { t -> tg.entry(t)?.takeIf { it.compLen > 0 }?.let { t to it } }.sortedBy { it.second.offset }
            val include = ArrayList<Pair<TileId, ByteArray>>()
            for ((t, e) in order) {
                val comp = tg.readCompressed(t) ?: continue
                val b = base.entry(t)
                val same = b != null && b.compLen == e.compLen && b.crc == e.crc && b.rawLen == e.rawLen &&
                    base.readCompressed(t)?.contentEquals(comp) == true
                if (!same) include.add(t to comp)
            }
            val tmp = File(out.path + ".tmp")
            FileOutputStream(tmp).use { fos ->
                val os = BufferedOutputStream(fos, 256 * 1024)
                val head = ByteSink(header.size + 1024)
                head.bytes(MAGIC)
                head.u8(FORMAT)
                head.string(base.dataVersion)
                head.string(baseSha256.lowercase())
                head.string(tg.dataVersion)
                head.string(toSha)
                head.varLong(target.length())
                head.varInt(header.size)
                head.bytes(header)
                head.varInt(include.size)
                os.write(head.toByteArray())
                for ((t, comp) in include) {
                    val s = ByteSink(32)
                    s.zigzag(t.iy.toLong())
                    s.zigzag(t.ix.toLong())
                    s.varInt(comp.size)
                    os.write(s.toByteArray())
                    os.write(comp)
                }
                os.flush()
                fos.fd.sync()
            }
            if (out.exists() && !out.delete()) throw IOException("${out.name} を置き換えられません")
            if (!tmp.renameTo(out)) throw IOException("${out.name} を書き込めません")
            info = Info(base.dataVersion, baseSha256.lowercase(), tg.dataVersion, toSha, target.length(), include.size, out.length())
        }
        // 実際に組み立てて確かめる
        val check = File(out.path + ".check")
        try {
            apply(base, out, check, toSha)
        } finally {
            check.delete()
        }
        return info
    }

    /** 差分ファイルの情報だけを読む */
    fun readInfo(patch: File): Info {
        BufferedInputStream(FileInputStream(patch), 64 * 1024).use { input ->
            val r = Reader(input)
            val (info, _) = readPreamble(r, patch.length())
            return info.withTiles(r.varInt())
        }
    }

    /**
     * [base]（端末にある前の版）と差分ファイル [patch] から新しい版を [out] に書く。
     * @param expectSha256 新しい版の SHA-256（目録の値）。差分ファイルの記録と違えば使わない
     * @throws IOException 前の版が合わない・差分ファイルが壊れている・できたファイルの SHA-256 が合わないとき（[out] は消す）
     */
    fun apply(base: HwdbFile, patch: File, out: File, expectSha256: String? = null, cancel: CancelToken? = null): Info {
        try {
            BufferedInputStream(FileInputStream(patch), 64 * 1024).use { input ->
                val r = Reader(input)
                val (info, header) = readPreamble(r, patch.length())
                if (expectSha256 != null && !info.toSha256.equals(expectSha256, ignoreCase = true)) {
                    throw IOException("差分ファイルの版が目録と合いません")
                }
                val h = HwdbFile.parseHeader(header)
                val order = h.entries.entries.filter { it.value.compLen > 0 }.sortedBy { it.value.offset }
                val n = r.varInt()
                if (n > order.size) throw IOException("差分ファイルのタイルの数が不正です")
                val result = info.withTiles(n)
                var left = n
                var next: TileId? = null
                var nextLen = 0
                fun readNext() {
                    if (left == 0) {
                        next = null
                        return
                    }
                    left--
                    val iy = r.zigzag().toInt()
                    val ix = r.zigzag().toInt()
                    next = TileId(iy, ix)
                    nextLen = r.varInt()
                }
                readNext()
                FileOutputStream(out).use { fos ->
                    val os = BufferedOutputStream(fos, 256 * 1024)
                    os.write(header)
                    var pos = 0L
                    val buf = ByteArray(64 * 1024)
                    for ((t, e) in order) {
                        cancel?.check()
                        if (e.offset != pos) throw IOException("差分ファイルのタイルの並びが合いません")
                        if (next == t) {
                            if (nextLen != e.compLen) throw IOException("差分ファイルのタイル ${t.key()} の長さが合いません")
                            var rest = nextLen
                            while (rest > 0) {
                                val k = r.read(buf, minOf(buf.size, rest))
                                rest -= k
                                os.write(buf, 0, k)
                            }
                            readNext()
                        } else {
                            val b = base.entry(t) ?: throw IOException("前の版にタイル ${t.key()} がありません")
                            if (b.compLen != e.compLen || b.crc != e.crc || b.rawLen != e.rawLen) {
                                throw IOException("前の版のタイル ${t.key()} が新しい版と合いません")
                            }
                            os.write(base.readCompressed(t) ?: throw IOException("前の版のタイル ${t.key()} を読めません"))
                        }
                        pos += e.compLen
                    }
                    if (next != null) throw IOException("差分ファイルに使われないタイルがあります")
                    os.flush()
                    fos.fd.sync()
                }
                if (out.length() != info.toLength) throw IOException("差分から作ったファイルの大きさが合いません（${out.length()} / ${info.toLength}）")
                val sha = HwdbManifest.sha256(out)
                if (sha != info.toSha256) throw IOException("差分から作ったファイルの SHA-256 が合いません")
                return result
            }
        } catch (e: Exception) {
            out.delete()
            throw e
        }
    }

    private fun readPreamble(r: Reader, fileLength: Long): Pair<Info, ByteArray> {
        val magic = ByteArray(4)
        r.readFully(magic)
        if (!magic.contentEquals(MAGIC)) throw IOException("差分ファイルではありません")
        val ver = r.u8()
        if (ver != FORMAT) throw IOException("未対応の差分ファイルの版 $ver")
        val fromVersion = r.string()
        val fromSha = r.string()
        val toVersion = r.string()
        val toSha = r.string()
        val toLength = r.varLong()
        val headerLen = r.varInt()
        if (headerLen <= 0 || headerLen > 64 shl 20 || headerLen > fileLength) throw IOException("差分ファイルの目録の長さが不正です")
        val header = ByteArray(headerLen)
        r.readFully(header)
        return Info(fromVersion, fromSha, toVersion, toSha, toLength, -1, fileLength) to header
    }

    /** 可変長整数などを読む（ストリームから。ファイル全体をメモリに読まない） */
    private class Reader(private val input: InputStream) {
        fun u8(): Int {
            val b = input.read()
            if (b < 0) throw IOException("差分ファイルが途中で切れています")
            return b
        }

        fun varLong(): Long {
            var shift = 0
            var result = 0L
            while (true) {
                val b = u8()
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw IOException("差分ファイルが壊れています")
            }
        }

        fun varInt(): Int {
            val v = varLong()
            if (v < 0 || v > Int.MAX_VALUE) throw IOException("差分ファイルが壊れています")
            return v.toInt()
        }

        fun zigzag(): Long {
            val v = varLong()
            return (v ushr 1) xor -(v and 1)
        }

        fun readFully(b: ByteArray) {
            var off = 0
            while (off < b.size) {
                val n = input.read(b, off, b.size - off)
                if (n < 0) throw IOException("差分ファイルが途中で切れています")
                off += n
            }
        }

        /** 1〜[max] バイト読む */
        fun read(b: ByteArray, max: Int): Int {
            val n = input.read(b, 0, max)
            if (n <= 0) throw IOException("差分ファイルが途中で切れています")
            return n
        }

        fun string(): String {
            val n = varInt()
            if (n > 4096) throw IOException("差分ファイルが壊れています")
            val b = ByteArray(n)
            readFully(b)
            return String(b, Charsets.UTF_8)
        }
    }
}
