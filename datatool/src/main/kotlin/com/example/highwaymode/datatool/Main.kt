package com.example.highwaymode.datatool

import com.example.highwaymode.core.camera.CameraCatalog
import com.example.highwaymode.core.graph.BypassClassifier
import com.example.highwaymode.core.hwdb.DatasetBuilder
import com.example.highwaymode.core.hwdb.HwdbDiff
import com.example.highwaymode.core.hwdb.HwdbFile
import com.example.highwaymode.core.hwdb.HwdbManifest
import com.example.highwaymode.core.hwdb.HwdbPatch
import com.example.highwaymode.core.hwdb.OverpassDatasetBuilder
import com.example.highwaymode.core.hwdb.Prefectures
import com.example.highwaymode.core.net.Http
import com.example.highwaymode.core.net.OverpassHttp
import com.example.highwaymode.core.osm.OsmDataSet
import com.example.highwaymode.core.osm.OsmTileData
import java.io.File
import kotlin.system.exitProcess

/**
 * 地図データ（HWDB）作成ツール。
 *
 *  osm      --in located.osm.gz --out japan-highways.hwdb [--report 一覧.txt] [--report-area 南,西,北,東] [--check-only true] [--meta キー=値]...
 *           osmium で絞り込んだ OSM 抽出（Geofabrik の japan-latest.osm.pbf 等）から全国データを作る（推奨・最速）。
 *           主要バイパスの判定の一覧（採用・不採用の区間）を出す。--check-only true なら一覧だけ（データは書かない）。
 *           --meta はメタ情報に足す項目（build-hwdb は元データの時点 osmTimestamp=… を入れる）
 *           --orbis・--orbis-osm はオービスの補う一覧・OpenStreetMap の直しの一覧（リポジトリの data/）、
 *           --camera-refs はオービスを通る道路などを元データから取り出したもの（[CameraRefsLoader]）、--camera-report はまとめの書き出し先（v2.30）
 *  overpass --regions all|kanto,chubu|JP-23,... --out japan-highways.hwdb [--endpoint URL]...
 *           Overpass API から都道府県単位で取得して作る（osmium 不要。全国で 30〜90 分程度）
 *  diff     --old 公開中.hwdb --new 新しい.hwdb [--report 記録.txt] [--notice お知らせ.txt] [--env 結果.env]
 *           中身の違いを調べる（v2.25。並び順・作成日時は見ない）。--env に、違いの有無・大きく減ったか・
 *           元データが古いかを「キー=値」で書く（build-hwdb が公開するかを決めるのに使う）
 *  rebase   --base 公開中.hwdb --in 新しい.hwdb --out 公開する.hwdb
 *           中身が公開中と同じタイルは公開中のバイト列を使って書き直す（差分ファイルを小さくするため）
 *  patch    --from 前の版.hwdb --to 公開する.hwdb --out 差分.hwdp [--max-ratio 0.7]
 *           前の版からの差分ファイルを作る（全体の max-ratio 倍より大きくなるなら作らない）
 *  manifest --base-url URL --out hwdb-manifest.json [--changes-file お知らせ.txt] [--patch 差分.hwdp]... file.hwdb...
 *           アプリの「地図データを更新」が読む目録を作る
 *  info     file.hwdb...
 *           内容と検証結果を表示
 *  meta     --key dataVersion file.hwdb
 *           メタ情報の値を 1 つ表示する
 */
fun main(args: Array<String>) {
    if (args.isEmpty() || args[0] in setOf("help", "-h", "--help")) {
        usage()
        return
    }
    val cmd = args[0]
    val opts = Opts(args.drop(1))
    try {
        when (cmd) {
            "osm" -> buildFromOsm(opts)
            "overpass" -> buildFromOverpass(opts)
            "manifest" -> writeManifest(opts)
            "diff" -> diff(opts)
            "rebase" -> rebase(opts)
            "patch" -> patch(opts)
            "info" -> info(opts)
            "meta" -> meta(opts)
            else -> {
                usage()
                exitProcess(2)
            }
        }
    } catch (e: Exception) {
        System.err.println("エラー: ${e.message}")
        e.printStackTrace()
        exitProcess(1)
    }
}

private fun usage() {
    println(
        """
        HighwayMode 地図データ作成ツール

          osm      --in located.osm.gz --out japan-highways.hwdb
                   [--orbis data/orbis.csv --orbis-osm data/orbis-osm.csv --camera-refs cameras.osm.gz --camera-report 記録.txt]
          overpass --regions all --out japan-highways.hwdb [--endpoint URL]...
                   地域: all / hokkaido tohoku kanto chubu kinki chugoku shikoku kyushu / JP-23 など（カンマ区切り）
          diff     --old 公開中.hwdb --new 新しい.hwdb [--report 記録.txt] [--notice お知らせ.txt] [--env 結果.env]
          rebase   --base 公開中.hwdb --in 新しい.hwdb --out 公開する.hwdb
          patch    --from 前の版.hwdb --to 公開する.hwdb --out 差分.hwdp [--max-ratio 0.7]
          manifest --base-url https://github.com/USER/REPO/releases/download/TAG/ --out hwdb-manifest.json [--changes-file お知らせ.txt] [--patch 差分.hwdp]... japan-highways.hwdb
          info     japan-highways.hwdb
          meta     --key dataVersion japan-highways.hwdb
        """.trimIndent()
    )
}

private class Opts(args: List<String>) {
    val values = HashMap<String, MutableList<String>>()
    val positional = ArrayList<String>()

    init {
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a.startsWith("--")) {
                val v = args.getOrNull(i + 1) ?: throw IllegalArgumentException("$a の値がありません")
                values.getOrPut(a.removePrefix("--")) { ArrayList() }.add(v)
                i += 2
            } else {
                positional.add(a)
                i++
            }
        }
    }

    fun get(k: String): String? = values[k]?.lastOrNull()
    fun req(k: String): String = get(k) ?: throw IllegalArgumentException("--$k を指定してください")
    fun all(k: String): List<String> = values[k] ?: emptyList()
}

private fun buildFromOsm(o: Opts) {
    val input = File(o.req("in"))
    val out = File(o.get("out") ?: if (o.get("check-only") == "true") "unused.hwdb" else o.req("out"))
    if (o.get("check-only") != "true") out.absoluteFile.parentFile?.mkdirs()
    val t0 = System.currentTimeMillis()
    val raw = OsmXmlLoader(input).load()
    val (ds, result) = BypassClassifier.filterWithResult(OsmDataSet.merge(listOf(raw)), markBypass = true)
    val bypass = ds.roads.values.count { it.tags[BypassClassifier.TAG] == BypassClassifier.TAG_BYPASS }
    println("主要バイパス判定: 道路 ${raw.roads.size} → ${ds.roads.size}（うち一般国道のバイパス区間 $bypass）")
    // 確認用: 採用した区間・不採用にした区間のまとめ（記録に残す）。区間ごとの細かい一覧は --report のファイルに書く
    val area = o.get("report-area")?.split(',')?.mapNotNull { it.trim().toDoubleOrNull() }?.takeIf { it.size == 4 }?.toDoubleArray()
    val summary = BypassClassifier.summary(result, area = area, taggedBarriers = raw.barrierNodes.size)
    summary.forEach { println(it) }
    o.get("report")?.let {
        val full = BypassClassifier.report(result, (o.get("report-lines") ?: "400").toInt(), area)
        File(it).writeText((summary + listOf("", "==== 区間ごとの一覧") + full).joinToString("\n") + "\n", Charsets.UTF_8)
    }
    if (o.get("check-only") == "true") {
        println("確認だけ（--check-only true）: 地図データは書き出しません")
        return
    }
    val cams = cameras(o, ds)
    val b = DatasetBuilder()
    b.add(OsmTileData(ds.roads.values.toList(), ds.junctions.values.toList(), ds.tollBooths.values.toList(), ds.restAreas.values.toList(), ds.pois.values.toList(), cams.cameras))
    val regions = Prefectures.resolve(o.get("regions") ?: "all")
    val extra = linkedMapOf("builder" to "osm", "input" to input.name, HwdbFile.META_SEMI_CAMERAS to cams.semiCount.toString())
    for (kv in o.all("meta")) {
        val i = kv.indexOf('=')
        if (i <= 0) throw IllegalArgumentException("--meta はキー=値で指定してください: $kv")
        val v = kv.substring(i + 1).trim()
        if (v.isNotEmpty()) extra[kv.substring(0, i).trim()] = v
    }
    val meta = b.write(out, regions, extra)
    println("作成: ${out.path} (${out.length() / 1024} KB, ${(System.currentTimeMillis() - t0) / 1000} 秒)")
    meta.forEach { (k, v) -> println("  $k = ${v.take(120)}") }
    verify(out)
}

/**
 * 地図データに入れるオービスをまとめる（v2.30。[CameraCatalog]）。
 * 補う一覧・直しの一覧（リポジトリの data/）は、指定したのに無い・書き方がまちがっているときは、作るのをやめる（黙って抜けないように）
 */
private fun cameras(o: Opts, ds: OsmDataSet): CameraCatalog.Result {
    fun text(k: String): String? = o.get(k)?.let { File(it).readText(Charsets.UTF_8) }
    val entries = text("orbis")?.let { CameraCatalog.parseEntries(it) } ?: emptyList()
    val fixes = text("orbis-osm")?.let { CameraCatalog.parseFixes(it) } ?: emptyList()
    val refs = o.get("camera-refs")?.let { CameraRefsLoader.load(File(it)) }
    val r = CameraCatalog.merge(ds.roads.values, ds.cameras.values, entries, fixes, refs)
    r.summary.forEach { println(it) }
    r.warnings.forEach { println("  ※ $it") }
    r.details.forEach { println("  ・$it") }
    o.get("camera-report")?.let { path ->
        val lines = r.summary + r.warnings.map { "  ※ $it" }
        File(path).writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
    }
    return r
}

private fun buildFromOverpass(o: Opts) {
    val out = File(o.req("out"))
    out.absoluteFile.parentFile?.mkdirs()
    val regions = Prefectures.resolve(o.get("regions") ?: "all")
    val eps = o.all("endpoint").ifEmpty { OverpassHttp.DEFAULT_ENDPOINTS }
    Http.userAgent = "HighwayMode-datatool/1.1 (OSM data builder)"
    val http = OverpassHttp({ eps }, hedgeAfterMs = 90_000, maxParallel = 2, readTimeoutMs = 900_000)
    val t0 = System.currentTimeMillis()
    val res = OverpassDatasetBuilder(http, retries = 4, retryWaitMs = 60_000).build(regions, out) { p ->
        println("[${p.done}/${p.total}] ${p.message}")
    }
    http.shutdown()
    println("作成: ${out.path} (${out.length() / 1024} KB, ${(System.currentTimeMillis() - t0) / 60000} 分)")
    if (res.failed.isNotEmpty()) {
        println("取得できなかった都道府県（アプリではその範囲だけオンライン取得になります）:")
        res.failed.forEach { println("  ${it.first.name}: ${it.second.take(150)}") }
    }
    verify(out)
}

private fun writeManifest(o: Opts) {
    val base = o.req("base-url").let { if (it.endsWith("/")) it else "$it/" }
    val out = File(o.req("out"))
    val files = o.positional.map { File(it) }
    if (files.isEmpty()) throw IllegalArgumentException("HWDB ファイルを指定してください")
    // 差分ファイル（新しい版の SHA-256 で、どのファイルの差分かを決める）
    val patches = o.all("patch").map { File(it) }.filter { it.isFile }.map { p -> HwdbPatch.readInfo(p) to p }
    var version = ""
    var created: String? = null
    var osmTime: String? = null
    val entries = files.map { f ->
        val hw = HwdbFile.open(f)
        hw.use {
            if (it.dataVersion > version) {
                version = it.dataVersion
                created = it.createdAt
                osmTime = it.meta[HwdbDiff.META_OSM_TIME]
            }
            val sha = HwdbManifest.sha256(f)
            val mine = patches.filter { (info, _) -> info.toSha256 == sha }.map { (info, p) ->
                HwdbManifest.PatchEntry(info.fromVersion, info.fromSha256, p.name, base + p.name, p.length(), HwdbManifest.sha256(p))
            }.sortedByDescending { pe -> pe.from }
            HwdbManifest.FileEntry(f.name, base + f.name, f.length(), sha, it.meta[HwdbFile.META_COVERAGE], it.meta[HwdbFile.META_PREFECTURES], mine)
        }
    }
    val unused = patches.filter { (info, _) -> entries.none { e -> e.sha256 == info.toSha256 } }
    if (unused.isNotEmpty()) throw IllegalArgumentException("どのファイルにも合わない差分ファイルがあります: ${unused.joinToString { it.second.name }}")
    val changes = o.get("changes-file")?.let { File(it) }?.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.ifEmpty { null }
    val m = HwdbManifest(
        HwdbManifest.FORMAT, version, created, o.get("description") ?: "全国の高速道路・有料道路・都市高速・主要バイパス（OpenStreetMap）",
        entries, osmTime, changes
    )
    out.absoluteFile.parentFile?.mkdirs()
    out.writeText(m.toJson(), Charsets.UTF_8)
    println(m.toJson())
}

/** 公開中のデータとの違い（v2.25。build-hwdb が公開するかを決める） */
private fun diff(o: Opts) {
    HwdbFile.open(File(o.req("old"))).use { old ->
        HwdbFile.open(File(o.req("new"))).use { nb ->
            val t0 = System.currentTimeMillis()
            val r = HwdbDiff.compare(old, nb)
            val drops = r.dropWarnings()
            val report = r.report(200) + (if (drops.isEmpty()) emptyList() else listOf("大きく減ったもの:") + drops.map { "  $it" })
            report.forEach { println(it) }
            println("（比べるのにかかった時間 ${System.currentTimeMillis() - t0} ms）")
            o.get("report")?.let { File(it).writeText(report.joinToString("\n") + "\n", Charsets.UTF_8) }
            o.get("notice")?.let { r.notice().let { n -> File(it).writeText(if (n.isEmpty()) "" else n + "\n", Charsets.UTF_8) } }
            o.get("env")?.let { path ->
                fun clean(v: String?): String = (v ?: "").replace(Regex("[\r\n=]"), " ").trim()
                val env = linkedMapOf(
                    "DIFF_IDENTICAL" to r.identical.toString(),
                    "DIFF_TILES" to r.changedTiles.size.toString(),
                    "DIFF_SUMMARY" to clean(r.shortSummary()),
                    "DIFF_REGIONS" to clean(r.regions.joinToString("・")),
                    "DIFF_DROP" to drops.isNotEmpty().toString(),
                    "DIFF_DROP_REASON" to clean(drops.joinToString("／")),
                    "DIFF_SOURCE_OLDER" to r.sourceOlder.toString(),
                    "DIFF_OLD_VERSION" to clean(r.oldVersion),
                    "DIFF_NEW_VERSION" to clean(r.newVersion),
                    "DIFF_OLD_OSM" to clean(r.oldOsmTime),
                    "DIFF_NEW_OSM" to clean(r.newOsmTime)
                )
                File(path).writeText(env.entries.joinToString("") { (k, v) -> "$k=$v\n" }, Charsets.UTF_8)
            }
        }
    }
}

/** 中身が公開中と同じタイルは公開中のバイト列を使って書き直す（v2.25） */
private fun rebase(o: Opts) {
    val out = File(o.req("out"))
    out.absoluteFile.parentFile?.mkdirs()
    HwdbFile.open(File(o.req("base"))).use { base ->
        HwdbFile.open(File(o.req("in"))).use { built ->
            val r = HwdbPatch.rebase(base, built, out)
            println("書き直し: タイル ${r.tiles}（公開中と同じ ${r.reused}・${r.reusedBytes / 1024} KB、新しい ${r.newTiles}・${r.newBytes / 1024} KB）→ ${out.path}")
            // 中身が変わっていないことを確かめる
            HwdbFile.open(out).use { z ->
                if (!HwdbDiff.compare(built, z).identical) throw IllegalStateException("書き直したファイルの中身が元と違います")
            }
        }
    }
    verify(out)
}

/** 前の版からの差分ファイル（v2.25） */
private fun patch(o: Opts) {
    val from = File(o.req("from"))
    val to = File(o.req("to"))
    val out = File(o.req("out"))
    out.absoluteFile.parentFile?.mkdirs()
    val maxRatio = (o.get("max-ratio") ?: "0.7").toDouble()
    HwdbFile.open(from).use { base ->
        val info = HwdbPatch.create(base, HwdbManifest.sha256(from), to, out)
        val ratio = out.length().toDouble() / to.length()
        val line = String.format(java.util.Locale.US, "差分 %s → %s: タイル %d、%d KB（全体の %.0f%%）", info.fromVersion, info.toVersion, info.tiles, out.length() / 1024, ratio * 100)
        if (ratio > maxRatio) {
            out.delete()
            println("$line … 全体の ${(maxRatio * 100).toInt()}% より大きいので作りません")
        } else {
            println("$line → ${out.path}")
        }
    }
}

private fun meta(o: Opts) {
    val key = o.req("key")
    for (p in o.positional) HwdbFile.open(File(p)).use { println(it.meta[key] ?: "") }
}

private fun info(o: Opts) {
    for (p in o.positional) verify(File(p))
}

private fun verify(f: File) {
    HwdbFile.open(f).use { hw ->
        println("${f.name}: 版 ${hw.dataVersion}, 作成 ${hw.createdAt}, 範囲 ${hw.meta[HwdbFile.META_COVERAGE]}, タイル ${hw.tileCount}（データあり ${hw.nonEmptyTileCount}）")
        for (k in listOf("roads", "restAreas", HwdbFile.META_CAMERAS, HwdbFile.META_SEMI_CAMERAS, "partialTiles")) hw.meta[k]?.let { println("  $k = $it") }
        val t0 = System.currentTimeMillis()
        val n = hw.verifyAll()
        println("  検証 OK: $n タイル（${System.currentTimeMillis() - t0} ms）")
    }
}
