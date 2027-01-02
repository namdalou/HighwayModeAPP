package com.example.highwaymode.core.traffic

import com.example.highwaymode.core.net.CancelToken
import com.example.highwaymode.core.net.CancelledException
import com.example.highwaymode.core.net.Http
import com.example.highwaymode.core.net.HttpStatusException
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

/**
 * TomTom の渋滞情報（Orbis Maps の Traffic API v2 のベクトルタイル。v2.30 で作り直し）。
 *
 * v2.29 まで使っていた TomTom Maps の Traffic API（/traffic/services/5・/traffic/map/4）は**日本が対象の国に入っていない**。
 * それでも HTTP 200 と空の結果が返るので、取得は成功しているように見えて、渋滞が 1 件も出なかった（2027-01 に、実際の応答と
 * TomTom の対応国の表で確かめた）。日本が対象に入っている Orbis Maps の方に替えた（API キーは同じものが使える）。
 *
 * 2 種類のタイルを、前方の経路にかかる分だけ読む（z11 = 1 枚 約 16km 四方。100km 先まででそれぞれ 8〜11 枚・合わせて約 100KB）:
 *  - 道路の流れ（flow）: 道路の区間ごとの、いまの速さ（absolute_speed。km/h、5 刻み）と、空いているときとの比（relative_speed。0〜1）。
 *    順調な区間も載っているので、「情報があって順調」と「情報が無い」を区別できる。
 *  - 事故・規制（incidents）: 事故・通行止め・工事・車線規制など。渋滞は、流れのタイルが読めなかった所だけで使う。
 *    **通行止めはこちらだけを使う**。流れのタイルの通行止めの印（road_closure）は、事故で追越車線が規制されているだけの所にも
 *    付いていた（2027-01-02 の新東名 上り 岡崎東IC。JARTIC の情報と比べた）。事故・規制の方の通行止めは、合っていた（首都高の
 *    八重洲線など）。ただし、載っていない通行止めもある（同じ日の東海北陸道 美濃IC〜白鳥IC の雪の通行止め）。
 * 線は、進む向き・車線ごとに別れている（実際の応答で、高速の本線 220 本・ランプ 275 本のすべてが、走る向きの順に並び、
 * OpenStreetMap の道路との差は 1m 前後だった）。
 */
class TomTomTiles(
    private val apiKey: String,
    /** 通信（試験では、作った応答に差し替える） */
    private val get: (url: String, headers: Map<String, String>, cancel: CancelToken?) -> ByteArray =
        { url, headers, cancel -> Http.getBytes(url, headers, cancel, timeoutMs = 15_000, keepAlive = true) }
) {

    /** 取得の結果。1 枚でも読めれば error は null（読めなかった枚数は [notes] に書く） */
    class Result(
        val items: List<TrafficItem>,
        val notes: List<String>,
        val flowError: Exception?,
        val incidentError: Exception?
    )

    /** 読んだタイルの集計（確認用） */
    class Stats {
        var lines = 0
        var near = 0
        var jam = 0
        var slow = 0
        var smooth = 0
        var closures = 0
        var noValue = 0
        var minKmh = Double.NaN
        var maxKmh = Double.NaN
        val layers = LinkedHashSet<String>()
        val keys = LinkedHashSet<String>()

        fun speed(v: Double) {
            if (minKmh.isNaN() || v < minKmh) minKmh = v
            if (maxKmh.isNaN() || v > maxKmh) maxKmh = v
        }
    }

    private enum class Kind(val label: String) { FLOW("道路の流れ"), INCIDENT("事故・規制") }

    private val cache = LinkedHashMap<String, Pair<Long, ByteArray>>()

    /** 1 回の取得での、種類ごとの進み具合 */
    private inner class Part(val kind: Kind) {
        var ok = 0
        var failed = 0
        var error: Exception? = null
        /** キーで使えない・上限・続けて失敗: 残りのタイルは読まない */
        var stopped = false
        private var consecutive = 0

        fun load(x: Int, y: Int, cancel: CancelToken?): ByteArray? {
            if (stopped) return null
            val key = "${kind.ordinal}/$x/$y"
            try {
                val bytes = synchronized(cache) { cache[key]?.second } ?: download(kind, x, y, cancel).also { b ->
                    synchronized(cache) { cache[key] = System.currentTimeMillis() to b }
                }
                consecutive = 0
                return bytes
            } catch (e: Exception) {
                if (e is CancelledException) throw e
                fail(e)
                consecutive++
                if (e is HttpStatusException && e.code in STOP_CODES || consecutive >= 3) stopped = true
                return null
            }
        }

        fun fail(e: Exception) {
            failed++
            if (error == null) error = e
        }

        fun note(detail: String, skipped: Int): String = buildString {
            append(kind.label).append("（タイル）: ")
            if (ok == 0) {
                append("取得できません")
                error?.let { append("（").append(short(it)).append("）") }
                return@buildString
            }
            append("$ok 枚")
            if (failed > 0) append("（読めなかった $failed 枚: ").append(error?.let { short(it) } ?: "").append("）")
            if (skipped > 0) append("（時間切れで読まなかった $skipped 枚）")
            append(detail)
        }
    }

    /** 前方経路（q の終わりまで）にかかるタイルを近い順に読み、経路の近くの、進む向きの情報を返す */
    fun fetch(q: TrafficQuery, corridor: RouteCorridor, cancel: CancelToken?): Result {
        val tiles = tilesFor(q, q.lengthM)
        val flow = Part(Kind.FLOW)
        val inc = Part(Kind.INCIDENT)
        val fs = Stats()
        val items = ArrayList<TrafficItem>()
        val events = ArrayList<TrafficItem>()
        var skipped = 0
        val start = System.currentTimeMillis()
        synchronized(cache) {
            val it = cache.entries.iterator()
            while (it.hasNext()) if (start - it.next().value.first !in 0..CACHE_MS) it.remove()
        }
        for ((i, t) in tiles.withIndex()) {
            cancel?.check()
            // 通信が遅いときに、渋滞情報の取得のスレッドを長く止めない（残りのタイルは次の取得で。近い順に読んでいる）
            if (System.currentTimeMillis() - start > TIME_BUDGET_MS) {
                skipped = tiles.size - i
                break
            }
            val (x, y) = t[0] to t[1]
            var flowOk = false
            flow.load(x, y, cancel)?.let { b ->
                try {
                    items.addAll(parseFlow(b, ZOOM, x, y, corridor, fs))
                    flow.ok++
                    flowOk = true
                } catch (e: Exception) {
                    flow.fail(e)
                }
            }
            inc.load(x, y, cancel)?.let { b ->
                try {
                    events.addAll(parseIncidents(b, ZOOM, x, y, corridor, withJams = !flowOk))
                    inc.ok++
                } catch (e: Exception) {
                    inc.fail(e)
                }
            }
            if (flow.stopped && inc.stopped) break
        }
        items.addAll(events)
        val fn = buildString {
            append("・線 ${fs.lines}・経路の近くの進む向き ${fs.near}（渋滞 ${fs.jam}・混雑 ${fs.slow}・それより速い ${fs.smooth}）")
            if (!fs.minKmh.isNaN()) append(String.format(Locale.US, "・速さ %.0f〜%.0fkm/h", fs.minKmh, fs.maxKmh))
            if (fs.closures > 0) append("・通行止めの印（使わない）${fs.closures}")
            if (fs.noValue > 0) append("・速さの無い線 ${fs.noValue}")
            if (fs.near == 0) append("・層 ${fs.layers.joinToString(",")}・属性 ${fs.keys.take(12).joinToString(",")}")
        }
        val en = "・経路の近く ${events.size} 件" + if (events.isEmpty()) "" else "（${kindSummary(events)}）"
        return Result(
            items, listOf(flow.note(fn, skipped), inc.note(en, skipped)),
            if (flow.ok == 0) (flow.error ?: IllegalStateException("タイルがありません")) else null,
            if (inc.ok == 0) (inc.error ?: IllegalStateException("タイルがありません")) else null
        )
    }

    private fun download(kind: Kind, x: Int, y: Int, cancel: CancelToken?): ByteArray = get(
        url(kind, x, y),
        // キーは URL ではなくヘッダーで渡す（記録やエラーの文に残らないように）
        mapOf("TomTom-Api-Key" to apiKey, "TomTom-Api-Version" to "2", "Accept-Language" to "ja-JP"),
        cancel
    )

    private fun url(kind: Kind, x: Int, y: Int): String = when (kind) {
        Kind.FLOW -> "$BASE/flow/vector/tile/$ZOOM/$x/$y?attributes=" + enc(
            "tags(relative_speed,absolute_speed,road_category,part_of_two_way_road,road_closure),roadCategories($ROADS)"
        )
        Kind.INCIDENT -> "$BASE/incidents/vector/tile/$ZOOM/$x/$y?attributes=" + enc(
            "tags(road_category,icon_category,magnitude_of_delay,description,average_speed_kmph),timeValidity(present),roadCategories($ROADS)"
        )
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    companion object {
        private const val BASE = "https://api.tomtom.com/maps/orbis/traffic"
        /** 読む道路の種類。日本の高速道路・都市高速は motorway、自動車専用の国道・主要バイパスは trunk（実際の応答で確かめた） */
        private const val ROADS = "motorway,motorway_link,trunk,trunk_link"
        /** タイルの細かさ（11 = 1 枚 約 16km 四方。座標の細かさ 約 4m） */
        const val ZOOM = 11
        /** 1 回に読む枚数の上限（種類ごと。100km 先までなら 8〜11 枚） */
        const val MAX_TILES = 16
        /** これより遅い（空いているときとの比）区間を「渋滞」 */
        const val JAM_BELOW = 0.45
        /** これより遅い区間を「混雑」 */
        const val SLOW_BELOW = 0.7
        /** これより速い区間は「順調」（比を 1 とみなす） */
        const val SMOOTH_FROM = 0.9
        /** 高速道路では、この速さ [km/h] 以下なら渋滞（NEXCO の渋滞の目安と同じ） */
        const val JAM_KMH = 40.0
        /** [JAM_KMH] で決めるのは、空いているときの速さがこれ [km/h] 以上の道路だけ（都市高速・ランプ・一般道は比だけで決める） */
        const val FAST_ROAD_KMH = 75.0
        /** 経路からこの距離の中にある線だけを残す [m] */
        const val NEAR_M = 60.0
        /** 経路の進む向きとの差がこの角度までの線だけを残す */
        const val MAX_ANGLE = 60.0
        /** 同じタイルを読み直さない時間（続けて取り直したとき。TomTom 側の更新は 1 分ごと） */
        const val CACHE_MS = 100_000L
        /** 1 回の取得にかける時間の上限 */
        const val TIME_BUDGET_MS = 40_000L
        private val STOP_CODES = intArrayOf(400, 401, 403, 429)

        /** 速さの比 [ratio]・いまの速さ [kmh]・空いているときの速さ [freeKmh] から、渋滞・混雑・流れを決める */
        fun kindFor(ratio: Double, kmh: Double? = null, freeKmh: Double? = null): TrafficKind = when {
            ratio < JAM_BELOW -> TrafficKind.JAM
            kmh != null && freeKmh != null && freeKmh >= FAST_ROAD_KMH && kmh <= JAM_KMH -> TrafficKind.JAM
            ratio < SLOW_BELOW -> TrafficKind.SLOW
            else -> TrafficKind.FLOW
        }

        fun severityFor(kind: TrafficKind): Int = when (kind) {
            TrafficKind.JAM -> 3
            TrafficKind.SLOW -> 1
            else -> 0
        }

        /** road_category → 道路の種類（知らない値は null） */
        fun roadKind(category: String?): RoadKind? = when (category) {
            "motorway" -> RoadKind.EXPRESSWAY
            "motorway_link" -> RoadKind.EXPRESSWAY_RAMP
            "trunk", "primary" -> RoadKind.GENERAL
            "trunk_link", "primary_link" -> RoadKind.GENERAL_RAMP
            else -> null
        }

        /** 前方経路（rangeM まで）にかかるタイル（x, y）。近い順 */
        fun tilesFor(q: TrafficQuery, rangeM: Double, z: Int = ZOOM): List<IntArray> {
            val seen = LinkedHashSet<Long>()
            val out = ArrayList<IntArray>()
            fun add(la: Double, lo: Double) {
                val x = VectorTile.tileX(z, lo)
                val y = VectorTile.tileY(z, la)
                if (seen.add((x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL))) out.add(intArrayOf(x, y))
            }
            if (q.lat.isEmpty()) return out
            add(q.lat[0], q.lon[0])
            for (i in 0 until q.lat.size - 1) {
                val d0 = q.dist.getOrElse(i) { 0.0 }
                if (d0 >= rangeM || out.size >= MAX_TILES) break
                val d1 = q.dist.getOrElse(i + 1) { d0 }
                val steps = max(1, ceil((d1 - d0) / 50.0).toInt())
                for (j in 1..steps) {
                    val f = j.toDouble() / steps
                    if (d0 + (d1 - d0) * f > rangeM) break
                    add(q.lat[i] + (q.lat[i + 1] - q.lat[i]) * f, q.lon[i] + (q.lon[i + 1] - q.lon[i]) * f)
                }
            }
            return out.take(MAX_TILES)
        }

        /** タイルの中の線のうち、経路の近くの進む向きのもの（緯度の列, 経度の列）。corridor が null なら全部 */
        private inline fun eachLine(
            f: VectorTile.Feature, z: Int, x: Int, y: Int, corridor: RouteCorridor?, use: (DoubleArray, DoubleArray) -> Unit
        ) {
            for (line in f.lines) {
                val n = line.size / 2
                if (n < 2) continue
                val la = DoubleArray(n) { VectorTile.lat(z, y, line[2 * it + 1].toDouble(), f.extent) }
                val lo = DoubleArray(n) { VectorTile.lon(z, x, line[2 * it].toDouble(), f.extent) }
                if (corridor != null && !corridor.lineNear(la, lo, NEAR_M, MAX_ANGLE)) continue
                use(la, lo)
            }
        }

        /** 道路の流れのタイルを読み、区間ごとの速さを交通情報にする（順調な区間も、情報があると分かるように残す） */
        fun parseFlow(bytes: ByteArray, z: Int, x: Int, y: Int, corridor: RouteCorridor?, stats: Stats? = null): List<TrafficItem> {
            val out = ArrayList<TrafficItem>()
            for (layer in VectorTile.decode(bytes)) {
                stats?.layers?.add(layer.name)
                for (f in layer.features) {
                    if (f.type != VectorTile.TYPE_LINE) continue
                    stats?.let { s ->
                        s.lines += f.lines.size
                        if (s.keys.size < 40) s.keys.addAll(f.tags.keys)
                    }
                    // 通行止めの印が付いた線は、速さが 0 になっているだけで、実際の速さは分からない（通行止めは事故・規制のタイルから）。
                    // 渋滞の途中なら、続きとみなされる（TrafficMapper.forRoute）
                    if (f.bool("road_closure") == true) {
                        stats?.let { s -> eachLine(f, z, x, y, corridor) { _, _ -> s.closures++ } }
                        continue
                    }
                    val rel = f.number("relative_speed")?.takeIf { !it.isNaN() }
                    if (rel == null) {
                        stats?.let { it.noValue += f.lines.size }
                        continue
                    }
                    val kmh = f.number("absolute_speed")?.takeIf { it >= 0.0 }
                    val road = roadKind(f.text("road_category"))
                    eachLine(f, z, x, y, corridor) { la, lo ->
                        val r = rel.coerceIn(0.0, 1.0)
                        val free = if (kmh != null && r > 0.05) (kmh / r).coerceIn(10.0, 130.0) else null
                        val kind = kindFor(r, kmh, free)
                        stats?.let {
                            it.near++
                            when (kind) {
                                TrafficKind.JAM -> it.jam++
                                TrafficKind.SLOW -> it.slow++
                                else -> it.smooth++
                            }
                            if (kmh != null) it.speed(kmh)
                        }
                        out.add(
                            TrafficItem(
                                la, lo, kind, if (r >= SMOOTH_FROM) 1.0 else r.coerceAtLeast(0.03), kmh, null, null,
                                severityFor(kind), free, road
                            )
                        )
                    }
                }
            }
            return out
        }

        /**
         * 事故・規制のタイルを読む。渋滞（jam）は、流れのタイルの方が細かく正しいので、[withJams]（流れが読めなかった）のときだけ使う。
         * 同じ 1 件が、かかるタイルごとに切れて届く（つながる所は [TrafficMapper.forRoute] でまとまる）。
         */
        fun parseIncidents(bytes: ByteArray, z: Int, x: Int, y: Int, corridor: RouteCorridor?, withJams: Boolean): List<TrafficItem> {
            val out = ArrayList<TrafficItem>()
            for (layer in VectorTile.decode(bytes)) for (f in layer.features) {
                // 点の層（アイコンの位置）にも同じものが載っているので、線だけを読む
                if (f.type != VectorTile.TYPE_LINE) continue
                // 1 件に種類がいくつか付くことがある（icon_category_0・1…）。いちばん大事なものを使う
                var kind: TrafficKind? = null
                var text: String? = null
                for (k in 0 until 6) {
                    val c = f.text("icon_category_$k") ?: break
                    val m = incidentKind(c)
                    if (kind == null || PRIORITY.indexOf(m) < PRIORITY.indexOf(kind)) {
                        kind = m
                        text = f.text("description_$k")
                    }
                }
                val kd = kind ?: continue
                val road = roadKind(f.text("road_category"))
                val desc = text?.trim()?.takeIf { it.isNotEmpty() && it !in PLAIN_TEXTS }
                val sev = when (f.text("magnitude_of_delay")) {
                    "minor" -> 1
                    "moderate" -> 2
                    "major" -> 3
                    else -> 0
                }
                if (kd == TrafficKind.JAM) {
                    if (!withJams) continue
                    val kmh = f.number("average_speed_kmph")?.takeIf { it > 0.0 }
                    val ratio = if (kmh != null) (kmh / 80.0).coerceIn(0.03, 0.9) else when (sev) {
                        1 -> 0.6
                        3 -> 0.15
                        else -> 0.35
                    }
                    val jk = if (kmh != null && kmh > JAM_KMH || ratio >= JAM_BELOW + 0.1) TrafficKind.SLOW else TrafficKind.JAM
                    eachLine(f, z, x, y, corridor) { la, lo -> out.add(TrafficItem(la, lo, jk, ratio, kmh, null, null, sev, road = road)) }
                } else {
                    // 種類の分からないものは、説明があるときだけ
                    if (kd == TrafficKind.OTHER && desc == null) continue
                    val closed = kd == TrafficKind.CLOSURE
                    eachLine(f, z, x, y, corridor) { la, lo ->
                        out.add(TrafficItem(la, lo, kd, if (closed) 0.0 else null, null, null, desc, if (closed) 4 else sev, road = road))
                    }
                }
            }
            return out
        }

        /** 1 件に種類がいくつか付いているときの、大事な順 */
        private val PRIORITY = listOf(
            TrafficKind.CLOSURE, TrafficKind.ACCIDENT, TrafficKind.LANE_CLOSED, TrafficKind.HAZARD, TrafficKind.ROADWORK,
            TrafficKind.WEATHER, TrafficKind.JAM, TrafficKind.OTHER
        )

        /** 種類の名前と同じ意味しか無い説明（「通行止（閉鎖）」のように重ねて出さない） */
        private val PLAIN_TEXTS = setOf("閉鎖", "通行止め", "通行止", "工事", "道路工事", "事故", "事案", "車線規制", "車線閉鎖", "不明", "Closed", "Roadworks", "Accident", "Unknown")

        private fun incidentKind(c: String): TrafficKind = when (c.replace("_", "").lowercase(Locale.ROOT)) {
            "accident" -> TrafficKind.ACCIDENT
            "jam" -> TrafficKind.JAM
            "laneclosed" -> TrafficKind.LANE_CLOSED
            "roadclosed" -> TrafficKind.CLOSURE
            "roadworks" -> TrafficKind.ROADWORK
            "brokendownvehicle", "dangerousconditions" -> TrafficKind.HAZARD
            "fog", "rain", "ice", "wind", "flooding" -> TrafficKind.WEATHER
            else -> TrafficKind.OTHER
        }

        /** 確認用: 種類ごとの件数（「渋滞 2・工事 3」） */
        fun kindSummary(items: List<TrafficItem>): String =
            items.groupingBy { it.kind }.eachCount().entries.sortedBy { it.key.ordinal }.joinToString("・") { "${it.key.label} ${it.value}" }

        fun short(e: Exception): String = when (e) {
            is HttpStatusException -> "HTTP ${e.code}"
            else -> (e.message ?: e.javaClass.simpleName).take(60)
        }
    }
}
