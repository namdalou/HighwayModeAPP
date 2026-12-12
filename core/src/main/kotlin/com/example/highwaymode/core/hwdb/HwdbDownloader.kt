package com.example.highwaymode.core.hwdb

import com.example.highwaymode.core.json.JsonReader
import com.example.highwaymode.core.net.CancelToken
import com.example.highwaymode.core.net.CancelledException
import com.example.highwaymode.core.net.Http
import com.example.highwaymode.core.net.HttpStatusException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.security.MessageDigest

/**
 * 配布用の目録（hwdb-manifest.json）。
 *
 * v2.25 で足した項目（前の版のアプリは読み飛ばす）: [osmTimestamp]（元データの時点）・[changes]（前の版から変わったところ。
 * 利用者向けの短い文）・ファイルごとの [FileEntry.patches]（前の版からの差分ファイル。[HwdbPatch]）
 */
class HwdbManifest(
    val format: Int,
    val dataVersion: String,
    val createdAt: String?,
    val description: String?,
    val files: List<FileEntry>,
    /** 元データ（OpenStreetMap）の時点（例 2026-12-11T20:21:47Z） */
    val osmTimestamp: String? = null,
    /** 前の版から変わったところ（改行区切り。[HwdbDiff.Result.notice]） */
    val changes: String? = null
) {
    class FileEntry(
        val name: String,
        val url: String,
        val bytes: Long,
        val sha256: String,
        val coverage: String?,
        val prefectures: String?,
        /** 前の版からの差分ファイル（前の版ごと。端末に同じ版があれば、全体の代わりにこれを取る） */
        val patches: List<PatchEntry> = emptyList()
    )

    /** 差分ファイル（[from] の版 → このファイル） */
    class PatchEntry(
        /** 前の版（HWDB の dataVersion） */
        val from: String,
        /** 前の版のファイルの SHA-256 */
        val fromSha256: String,
        val name: String,
        val url: String,
        val bytes: Long,
        val sha256: String
    )

    val totalBytes: Long get() = files.sumOf { it.bytes }

    /** 端末にある版（[have] のどれか）からの差分ファイルのうち、いちばん小さいもの（無ければ null） */
    fun patchFor(file: FileEntry, have: Collection<String>): PatchEntry? =
        file.patches.filter { it.from in have }.minByOrNull { it.bytes }

    fun patchFor(file: FileEntry, haveVersion: String?): PatchEntry? = patchFor(file, listOfNotNull(haveVersion))

    /** 端末にある版（[have]）から更新するときにダウンロードする量（差分ファイルがあればその大きさ） */
    fun downloadBytes(have: Collection<String>): Long = files.sumOf { f -> patchFor(f, have)?.bytes ?: f.bytes }

    fun downloadBytes(haveVersion: String?): Long = downloadBytes(listOfNotNull(haveVersion))

    fun toJson(): String {
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"format\": ").append(format).append(",\n")
        sb.append("  \"dataVersion\": ").append(q(dataVersion)).append(",\n")
        if (createdAt != null) sb.append("  \"createdAt\": ").append(q(createdAt)).append(",\n")
        if (osmTimestamp != null) sb.append("  \"osmTimestamp\": ").append(q(osmTimestamp)).append(",\n")
        if (description != null) sb.append("  \"description\": ").append(q(description)).append(",\n")
        if (changes != null) sb.append("  \"changes\": ").append(q(changes)).append(",\n")
        sb.append("  \"license\": ").append(q("© OpenStreetMap contributors, ODbL 1.0")).append(",\n")
        sb.append("  \"files\": [\n")
        files.forEachIndexed { i, f ->
            sb.append("    {\"name\": ").append(q(f.name))
                .append(", \"url\": ").append(q(f.url))
                .append(", \"bytes\": ").append(f.bytes)
                .append(", \"sha256\": ").append(q(f.sha256))
            if (f.coverage != null) sb.append(", \"coverage\": ").append(q(f.coverage))
            if (f.prefectures != null) sb.append(", \"prefectures\": ").append(q(f.prefectures))
            if (f.patches.isNotEmpty()) {
                sb.append(",\n     \"patches\": [\n")
                f.patches.forEachIndexed { j, p ->
                    sb.append("       {\"from\": ").append(q(p.from))
                        .append(", \"fromSha256\": ").append(q(p.fromSha256))
                        .append(", \"name\": ").append(q(p.name))
                        .append(", \"url\": ").append(q(p.url))
                        .append(", \"bytes\": ").append(p.bytes)
                        .append(", \"sha256\": ").append(q(p.sha256))
                        .append("}").append(if (j < f.patches.size - 1) ",\n" else "\n")
                }
                sb.append("     ]")
            }
            sb.append("}").append(if (i < files.size - 1) ",\n" else "\n")
        }
        sb.append("  ]\n}\n")
        return sb.toString()
    }

    companion object {
        const val FORMAT = 1

        private fun q(s: String): String {
            val sb = StringBuilder("\"")
            for (c in s) {
                when {
                    c == '"' -> sb.append("\\\"")
                    c == '\\' -> sb.append("\\\\")
                    c == '\n' -> sb.append("\\n")
                    c.code < 0x20 -> sb.append(String.format("\\u%04x", c.code))
                    else -> sb.append(c)
                }
            }
            return sb.append('"').toString()
        }

        /** @param baseUrl 相対 URL の基準（目録の URL） */
        fun parse(json: String, baseUrl: String? = null): HwdbManifest {
            val r = JsonReader(json)
            var format = 0
            var version = ""
            var created: String? = null
            var desc: String? = null
            var osmTime: String? = null
            var changes: String? = null
            val files = ArrayList<FileEntry>()
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "format" -> format = r.nextLong().toInt()
                    "dataVersion" -> version = r.nextString()
                    "createdAt" -> created = r.nextString()
                    "description" -> desc = r.nextString()
                    "osmTimestamp" -> osmTime = r.nextString()
                    "changes" -> changes = r.nextString()
                    "files" -> {
                        r.beginArray()
                        while (r.hasNext()) {
                            var name = ""
                            var url = ""
                            var bytes = -1L
                            var sha = ""
                            var cov: String? = null
                            var prefs: String? = null
                            var patches: List<PatchEntry> = emptyList()
                            r.beginObject()
                            while (r.hasNext()) {
                                when (r.nextName()) {
                                    "name" -> name = r.nextString()
                                    "url" -> url = r.nextString()
                                    "bytes" -> bytes = r.nextLong()
                                    "sha256" -> sha = r.nextString().lowercase()
                                    "coverage" -> cov = r.nextString()
                                    "prefectures" -> prefs = r.nextString()
                                    "patches" -> patches = parsePatches(r, baseUrl)
                                    else -> r.skipValue()
                                }
                            }
                            r.endObject()
                            if (name.isEmpty() || !name.matches(Regex("[A-Za-z0-9._-]+\\.hwdb"))) throw IOException("目録のファイル名が不正です: $name")
                            if (sha.length != 64) throw IOException("目録に SHA-256 がありません: $name")
                            val abs = if (baseUrl != null && !url.startsWith("http")) URI(baseUrl).resolve(url.ifEmpty { name }).toString() else url
                            files.add(FileEntry(name, abs, bytes, sha, cov, prefs, patches))
                        }
                        r.endArray()
                    }
                    else -> r.skipValue()
                }
            }
            r.endObject()
            if (format != FORMAT) throw IOException("未対応の目録形式 $format（アプリを更新してください）")
            if (files.isEmpty()) throw IOException("目録にファイルがありません")
            return HwdbManifest(format, version, created, desc, files, osmTime, changes)
        }

        /** 差分ファイルの一覧（おかしな項目は使わない。全体のダウンロードはできるので、目録ごと捨てない） */
        private fun parsePatches(r: JsonReader, baseUrl: String?): List<PatchEntry> {
            val out = ArrayList<PatchEntry>()
            r.beginArray()
            while (r.hasNext()) {
                var from = ""
                var fromSha = ""
                var name = ""
                var url = ""
                var bytes = -1L
                var sha = ""
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "from" -> from = r.nextString()
                        "fromSha256" -> fromSha = r.nextString().lowercase()
                        "name" -> name = r.nextString()
                        "url" -> url = r.nextString()
                        "bytes" -> bytes = r.nextLong()
                        "sha256" -> sha = r.nextString().lowercase()
                        else -> r.skipValue()
                    }
                }
                r.endObject()
                if (from.isEmpty() || !name.matches(Regex("[A-Za-z0-9._-]+\\${HwdbPatch.EXT}")) || sha.length != 64 || bytes <= 0) continue
                val abs = if (baseUrl != null && !url.startsWith("http")) URI(baseUrl).resolve(url.ifEmpty { name }).toString() else url
                out.add(PatchEntry(from, fromSha, name, abs, bytes, sha))
            }
            r.endArray()
            return out
        }

        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * HWDB の更新ダウンロード。
 *  - 目録（数百バイト）だけ取得して版を比較し、新しいときだけ本体を取得する
 *  - 端末に前の版があり、目録にその版からの差分ファイルがあれば、差分だけを取得して組み立てる（v2.25。[HwdbPatch]）。
 *    組み立てられなければ（前の版が合わない・壊れている など）全体を取得する
 *  - 途中で切れても .part から再開（HTTP Range）
 *  - SHA-256 と全タイルの CRC を確認してから差し替える
 */
class HwdbDownloader(private val destDir: File) {

    class Progress(val fileName: String, val doneBytes: Long, val totalBytes: Long, val message: String)

    /**
     * @param files 書き込んだ（または既に最新だった）ファイル
     * @param downloadedBytes 実際にダウンロードした量（差分ファイル・全体の合計）
     * @param patched 差分ファイルから組み立てたファイルがある
     * @param upToDate どのファイルも最新だった（何もダウンロードしていない）
     */
    class Result(val files: List<File>, val downloadedBytes: Long, val patched: Boolean, val upToDate: Boolean)

    fun fetchManifest(manifestUrl: String, cancel: CancelToken? = null): HwdbManifest {
        val text = Http.getText(manifestUrl, headers = mapOf("Cache-Control" to "no-cache"), cancel = cancel)
        return HwdbManifest.parse(text, manifestUrl)
    }

    /**
     * @param bases 端末にある地図データ（差分ファイルの元にする前の版。アプリ同梱・ダウンロード済みなど。閉じるのは呼び出し側）
     */
    fun download(manifest: HwdbManifest, cancel: CancelToken? = null, bases: List<HwdbFile> = emptyList(), progress: (Progress) -> Unit = {}): Result {
        destDir.mkdirs()
        val out = ArrayList<File>()
        var downloaded = 0L
        var patched = false
        var upToDate = true
        for (f in manifest.files) {
            val dest = File(destDir, f.name)
            if (dest.exists() && (f.bytes < 0 || dest.length() == f.bytes) && HwdbManifest.sha256(dest) == f.sha256) {
                out.add(dest)
                continue
            }
            upToDate = false
            val part = File(destDir, f.name + ".part")
            // ---- 差分ファイル（端末にある版からのもの）
            val choice = choosePatch(f, bases)
            if (choice != null) {
                val (p, base) = choice
                try {
                    val got = fetchPatch(p, base, f, part, cancel, progress)
                    downloaded += got
                    install(part, dest)
                    patched = true
                    out.add(dest)
                    continue
                } catch (e: CancelledException) {
                    throw e
                } catch (e: Exception) {
                    // 前の版が合わない・差分ファイルが壊れている → 全体を取得する
                    part.delete()
                    progress(Progress(f.name, 0, f.bytes, "変わったところだけの更新ができなかったので、全体をダウンロードします（${e.message?.take(60)}）"))
                }
            }
            // ---- 全体
            var attempt = 0
            while (true) {
                cancel?.check()
                try {
                    fetchResumable(f.name, f.url, f.bytes, part, cancel) { done ->
                        progress(Progress(f.name, done, f.bytes, "ダウンロード中"))
                    }
                    break
                } catch (e: CancelledException) {
                    throw e
                } catch (e: IOException) {
                    attempt++
                    if (attempt >= 4) throw e
                    progress(Progress(f.name, part.length(), f.bytes, "再接続中（${attempt}回目）: ${e.message?.take(60)}"))
                    Thread.sleep(2000L * attempt)
                }
            }
            progress(Progress(f.name, part.length(), f.bytes, "検証中"))
            val sha = HwdbManifest.sha256(part)
            if (sha != f.sha256) {
                part.delete()
                throw IOException("${f.name} の SHA-256 が一致しません（配布ファイルが更新された可能性。再度お試しください）")
            }
            downloaded += part.length()
            install(part, dest)
            out.add(dest)
        }
        return Result(out, downloaded, patched, upToDate)
    }

    /**
     * 端末にある版のうち、差分ファイルのある版（いちばん小さい差分）。
     * 版の名前が同じでも中身の違うファイルは、組み立ての途中（タイルの確かめ）か最後の SHA-256 の確かめで分かり、全体を取り直す
     */
    private fun choosePatch(f: HwdbManifest.FileEntry, bases: List<HwdbFile>): Pair<HwdbManifest.PatchEntry, HwdbFile>? {
        var best: Pair<HwdbManifest.PatchEntry, HwdbFile>? = null
        for (p in f.patches) {
            val b = bases.firstOrNull { it.dataVersion == p.from && it.coversAll == (f.coverage == "all") } ?: continue
            if (best == null || p.bytes < best.first.bytes) best = p to b
        }
        return best
    }

    /** 差分ファイルを取得して [part] に新しい版を組み立てる。@return ダウンロードした量 */
    private fun fetchPatch(
        p: HwdbManifest.PatchEntry, base: HwdbFile, f: HwdbManifest.FileEntry, part: File,
        cancel: CancelToken?, progress: (Progress) -> Unit
    ): Long {
        val pf = File(destDir, p.name + ".part")
        try {
            var attempt = 0
            while (true) {
                cancel?.check()
                try {
                    fetchResumable(p.name, p.url, p.bytes, pf, cancel) { done ->
                        progress(Progress(f.name, done, p.bytes, "変わったところをダウンロード中"))
                    }
                    break
                } catch (e: CancelledException) {
                    throw e
                } catch (e: IOException) {
                    attempt++
                    if (attempt >= 3) throw e
                    progress(Progress(f.name, pf.length(), p.bytes, "再接続中（${attempt}回目）: ${e.message?.take(60)}"))
                    Thread.sleep(2000L * attempt)
                }
            }
            if (HwdbManifest.sha256(pf) != p.sha256) throw IOException("${p.name} の SHA-256 が一致しません")
            progress(Progress(f.name, p.bytes, p.bytes, "組み立て中"))
            HwdbPatch.apply(base, pf, part, f.sha256, cancel)
            return pf.length()
        } finally {
            pf.delete()
        }
    }

    /** 全タイルを確かめてから差し替える */
    private fun install(part: File, dest: File) {
        try {
            HwdbFile.open(part).use { it.verifyAll() }
        } catch (e: Exception) {
            part.delete()
            throw e
        }
        if (dest.exists() && !dest.delete()) throw IOException("${dest.name} を置き換えられません")
        if (!part.renameTo(dest)) throw IOException("${dest.name} を保存できません")
    }

    private fun fetchResumable(name: String, url: String, bytes: Long, part: File, cancel: CancelToken?, onProgress: (Long) -> Unit) {
        var have = if (part.exists()) part.length() else 0L
        if (bytes in 1..have) {
            if (have == bytes) return
            part.delete()
            have = 0
        }
        val headers = if (have > 0) mapOf("Range" to "bytes=$have-") else emptyMap()
        Http.execute(Http.Request(url, headers = headers, readTimeoutMs = 60_000), cancel) { code, _, body ->
            val append = have > 0 && code == 206
            if (!append) have = 0
            FileOutputStream(part, append).use { fos ->
                val buf = ByteArray(128 * 1024)
                var done = have
                var lastReport = 0L
                while (true) {
                    if (cancel?.cancelled == true) throw CancelledException()
                    val n = body.read(buf)
                    if (n < 0) break
                    fos.write(buf, 0, n)
                    done += n
                    if (done - lastReport > 256 * 1024) {
                        lastReport = done
                        onProgress(done)
                    }
                }
                fos.fd.sync()
                onProgress(done)
            }
        }
        if (bytes > 0 && part.length() != bytes) {
            if (part.length() > bytes) part.delete()
            throw IOException("$name: 受信サイズが一致しません（${part.length()} / $bytes）")
        }
    }

    companion object {
        fun isNotFound(e: Exception): Boolean = e is HttpStatusException && e.code == 404
    }
}
