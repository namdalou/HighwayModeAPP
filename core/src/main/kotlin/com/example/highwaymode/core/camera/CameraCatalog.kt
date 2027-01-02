package com.example.highwaymode.core.camera

import com.example.highwaymode.core.geo.Geo
import com.example.highwaymode.core.geo.LatLon
import com.example.highwaymode.core.geo.LocalFrame
import com.example.highwaymode.core.geo.SegmentMath
import com.example.highwaymode.core.geo.SegmentProjection
import com.example.highwaymode.core.graph.NameNorm
import com.example.highwaymode.core.graph.OnewayMode
import com.example.highwaymode.core.graph.RoadAttr
import com.example.highwaymode.core.graph.RoadClass
import com.example.highwaymode.core.osm.OsmNode
import com.example.highwaymode.core.osm.OsmWay
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.max
import kotlin.math.roundToInt

/** 地図データのオービスのノードに付ける、このアプリだけのタグ（v2.30。[com.example.highwaymode.core.hwdb.TileCodec.NODE_KEYS] に入っている） */
object CameraTags {
    /** 取締りを受ける車の進む方位（度。北=0・東=90）。この向きの車線に付ける */
    const val BEARING = "hwm:bearing"

    /** 種類。[SEMI] なら半固定式（可搬式の機械を、ときどき置く場所）。無ければ固定式 */
    const val KIND = "hwm:kind"
    const val SEMI = "semi"

    /** 位置の誤差の目安（m）。キロポストから計算した位置など、おおよその位置のときだけ付く */
    const val ACCURACY = "hwm:acc"

    /** あると確かめられた、いちばん新しい情報の年月（YYYY-MM） */
    const val CHECKED = "hwm:checked"

    /**
     * タグの direction が数字のときの、取締りを受ける車の進む方位。
     * OpenStreetMap では機械の向いている方位を書く（近づいてくる車の方を向く）ので、反対向きにする。
     * 2026-12 の全国のデータで、数字の付いた高速道路のオービス 11 か所すべてがこの決まりだった
     */
    fun travelBearing(direction: String?): Double? {
        val d = direction?.trim()?.toDoubleOrNull() ?: return null
        return if (d in -360.0..360.0) Geo.normalizeDeg(d + 180.0) else null
    }
}

/**
 * 地図データに入れるオービス（速度取締機）をまとめる（v2.30。地図データの作成 `datatool osm` で使う）。
 *
 * 元になるのは 3 つ:
 *  1. **OpenStreetMap** の highway=speed_camera。毎週の元データから取り直す。
 *     ただし、そのままでは ①高速道路のオービスの多くが登録されていない ②撤去されたものが残っている
 *     ③すぐ横の一般道のオービスが、高速道路の車線に付いてしまう、という問題がある。
 *  2. **補う一覧**（data/orbis.csv。[Entry]）。報道・公開された情報で「路線・向き・キロポスト」が分かっているもの。
 *     位置はキロポストから計算したおおよその値（[Entry.accuracyM]）。
 *     OpenStreetMap に同じ場所のものが登録されたら、そちらの位置を使う。
 *  3. **OpenStreetMap の直し**（data/orbis-osm.csv。[Fix]）。撤去されたものを消す・種類を足す。
 *
 * ここで、オービスを 1 つずつ地図の車線に付け、車の進む方位（[CameraTags.BEARING]）を決めておく。
 * 地図の道路（高速道路・有料道路・主要バイパス）に付かないもの（一般道のオービス）は入れない。
 */
object CameraCatalog {

    /** 補う一覧のオービスの番号（[Entry.nodeId]）の始まり。OpenStreetMap のノードの番号（2026 年で約 1.4e10）と重ならない */
    const val ID_BASE = 8_000_000_000_000L

    /** 道路から離れて登録されているオービスを、車線に付ける距離（m） */
    private const val OSM_RADIUS_M = 40.0

    /** 補う一覧の位置（車線の上のはず）と車線の、許すずれ（m） */
    private const val ENTRY_RADIUS_M = 60.0

    /** 同じ向きの車線に、この距離以内で並んでいるものは 1 か所とみなす（門型の両端・車線ごとに登録されたもの。m） */
    private const val SAME_SPOT_M = 60.0

    /** 補う一覧のオービスと OpenStreetMap のオービスを、少なくともこの距離までは同じものとみなす（m） */
    private const val MIN_MERGE_M = 100.0

    /** ランプの方が近くても、本線がこの差（m）までなら本線に付ける */
    private const val MAIN_ROAD_BONUS_M = 8.0

    /** 補う一覧（data/orbis.csv）の 1 行 */
    class Entry(
        /** 番号（一覧の中で重ならない記号。地図データの番号を決めるので、位置などを直しても変えない） */
        val id: String,
        val road: String,
        /** 向きの名前（上り・下り・内回り など） */
        val direction: String,
        val section: String,
        val kp: String,
        val semi: Boolean,
        /** 方式（ループコイル式・LHシステム など。分からなければ空） */
        val method: String,
        val maxspeed: Int?,
        val lat: Double,
        val lon: Double,
        /** そこを走る車の進む方位 */
        val bearing: Double,
        /** 位置の誤差の目安（m） */
        val accuracyM: Int,
        /** 確かめた年月（YYYY-MM。分からなければ空） */
        val checked: String,
        val source: String,
        val memo: String
    ) {
        val nodeId: Long get() = ID_BASE + CRC32().apply { update(id.toByteArray(Charsets.UTF_8)) }.value

        /** 記録に出す名前 */
        val label: String get() = "$road $direction" + (if (kp.isNotEmpty()) " ${kp}KP" else "") + (if (section.isNotEmpty()) "（$section）" else "") + " [$id]"
    }

    /** OpenStreetMap の直し（data/orbis-osm.csv）の 1 行 */
    class Fix(
        val nodeId: Long,
        /** 撤去されたもの（地図データに入れない） */
        val remove: Boolean,
        /** 半固定式か（null = 書いていない） */
        val semi: Boolean?,
        val bearing: Double?,
        val checked: String,
        val label: String
    )

    /** 取締りのリレーション（type=enforcement）。from → device → to の順に車が進む */
    class Enforcement(val device: Long, val from: LatLon?, val to: LatLon?, val maxspeed: String?)

    /**
     * 元データ全体から調べた、オービスのまわりの情報（地図データには一般道が入っていないので、別に調べておく）。
     * @param roads オービスのノードを通る道路（車の道すべて）のウェイの番号
     */
    class Refs(val roads: Map<Long, Set<Long>>, val enforcements: List<Enforcement>)

    class Result(
        /** 地図データに入れるオービス（番号順） */
        val cameras: List<OsmNode>,
        /** 記録（実行結果に出すまとめ） */
        val summary: List<String>,
        /** 一覧を直した方がよいところ */
        val warnings: List<String>,
        /** 入れなかったもの・まとめたものの細かい記録 */
        val details: List<String>,
        val semiCount: Int
    )

    // ------------------------------------------------------------------ 一覧の読み取り

    /** 補う一覧を読む。書き方のまちがいは、行の番号つきの例外にする（黙って抜けないように） */
    fun parseEntries(text: String): List<Entry> {
        val out = ArrayList<Entry>()
        val ids = HashSet<String>()
        table(text, "補う一覧", listOf("番号", "路線", "向き", "種類", "緯度", "経度", "進む方位", "誤差")) { no, r ->
            fun fail(why: String): Nothing = throw IllegalArgumentException("オービスの補う一覧の $no 行目: $why")
            fun num(key: String): Double = r(key).toDoubleOrNull() ?: fail("「$key」が数字ではありません（${r(key)}）")
            val id = r("番号")
            if (id.isEmpty()) fail("番号がありません")
            if (!ids.add(id)) fail("番号が重なっています（$id）")
            val lat = num("緯度")
            val lon = num("経度")
            if (lat !in 20.0..46.5 || lon !in 122.0..154.5) fail("日本の範囲の緯度・経度ではありません（$lat, $lon）")
            val brg = num("進む方位")
            if (brg !in 0.0..360.0) fail("「進む方位」は 0〜360 で書いてください（$brg）")
            val acc = num("誤差")
            if (acc !in 0.0..2000.0) fail("「誤差」は 0〜2000 で書いてください（$acc）")
            val spd = r("制限速度")
            val limit = if (spd.isEmpty()) null else spd.toIntOrNull()?.takeIf { it in 20..140 } ?: fail("「制限速度」が正しくありません（$spd）")
            out.add(
                Entry(
                    id, r("路線"), r("向き"), r("区間"), r("キロポスト"), semiOf(r("種類")) ?: fail("「種類」は 固定式 か 半固定式 です（${r("種類")}）"),
                    r("方式"), limit, lat, lon, brg, acc.roundToInt(), yearMonth(r("確認年月")) ?: fail("「確認年月」は 2026-03 の形で書いてください（${r("確認年月")}）"),
                    r("出典"), r("メモ")
                )
            )
        }
        val dup = out.groupBy { it.nodeId }.values.firstOrNull { it.size > 1 }
        if (dup != null) throw IllegalArgumentException("オービスの補う一覧: 番号を変えてください（${dup.joinToString { it.id }} から作る番号が同じになります）")
        return out
    }

    /** OpenStreetMap の直しの一覧を読む */
    fun parseFixes(text: String): List<Fix> {
        val out = ArrayList<Fix>()
        val ids = HashSet<Long>()
        table(text, "OpenStreetMap の直しの一覧", listOf("OSMの番号", "扱い", "種類", "進む方位")) { no, r ->
            fun fail(why: String): Nothing = throw IllegalArgumentException("オービスの OpenStreetMap の直しの一覧の $no 行目: $why")
            val id = r("OSMの番号").toLongOrNull() ?: fail("「OSMの番号」が数字ではありません（${r("OSMの番号")}）")
            if (!ids.add(id)) fail("同じ番号の行が 2 つあります（$id）")
            val remove = when (r("扱い")) {
                "消す" -> true
                "直す" -> false
                else -> fail("「扱い」は 消す か 直す です（${r("扱い")}）")
            }
            val kind = r("種類")
            val semi = if (kind.isEmpty()) null else semiOf(kind) ?: fail("「種類」は 固定式 か 半固定式 です（$kind）")
            val b = r("進む方位")
            val brg = if (b.isEmpty()) null else b.toDoubleOrNull()?.takeIf { it in 0.0..360.0 } ?: fail("「進む方位」は 0〜360 で書いてください（$b）")
            val checked = yearMonth(r("確認年月")) ?: fail("「確認年月」は 2026-03 の形で書いてください（${r("確認年月")}）")
            val name = listOf(r("路線"), r("向き"), r("キロポスト").let { if (it.isEmpty()) "" else "${it}KP" }, r("メモ")).filter { it.isNotEmpty() }.joinToString(" ")
            out.add(Fix(id, remove, semi, brg, checked, "$name [$id]"))
        }
        return out
    }

    private fun semiOf(kind: String): Boolean? = when (kind) {
        "半固定式" -> true
        "固定式" -> false
        else -> null
    }

    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /**
     * 年月を「2026-03」の形にそろえる。空なら空。読めなければ null。
     * Excel で開いて保存すると日付とみなされて「Mar-26」「2026/3/1」などに変わるので、その形も読む
     */
    private fun yearMonth(s: String): String? {
        if (s.isEmpty()) return s
        val m = Regex("(20\\d{2})[-/年](\\d{1,2})(?:[-/月](?:\\d{1,2}日?)?)?").matchEntire(s)
        val x = Regex("([A-Z][a-z]{2})-(\\d{2})").matchEntire(s)
        val year = m?.groupValues?.get(1)?.toInt() ?: x?.let { 2000 + it.groupValues[2].toInt() } ?: return null
        val month = m?.groupValues?.get(2)?.toInt() ?: (MONTHS.indexOf(x!!.groupValues[1]) + 1)
        return if (month in 1..12) String.format(Locale.US, "%04d-%02d", year, month) else null
    }

    /** 見出しの名前で列を引く表（CSV）。「#」で始まる行は読まない */
    private fun table(text: String, what: String, required: List<String>, row: (Int, (String) -> String) -> Unit) {
        var cols: Map<String, Int>? = null
        text.removePrefix("\uFEFF").lineSequence().forEachIndexed { i, raw ->
            val line = raw.trim()
            // 説明の行（Excel で保存すると、引用符で囲まれることがある）・空の行
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("\"#") || line.all { it == ',' }) return@forEachIndexed
            val f = fields(line)
            val c = cols
            if (c == null) {
                val m = HashMap<String, Int>()
                f.forEachIndexed { k, h -> m.putIfAbsent(h.trim(), k) }
                val missing = required.filter { it !in m }
                if (missing.isNotEmpty()) throw IllegalArgumentException("オービスの$what: 見出しに ${missing.joinToString("・")} がありません")
                cols = m
            } else {
                row(i + 1) { key -> c[key]?.let { f.getOrNull(it) }?.trim() ?: "" }
            }
        }
        if (cols == null) throw IllegalArgumentException("オービスの$what: 見出しの行がありません")
    }

    private fun fields(line: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && quoted && line.getOrNull(i + 1) == '"' -> {
                    sb.append('"')
                    i++
                }
                c == '"' -> quoted = !quoted
                c == ',' && !quoted -> {
                    out.add(sb.toString())
                    sb.setLength(0)
                }
                else -> sb.append(c)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    // ------------------------------------------------------------------ まとめる

    /** 点の近くの車線（ウェイの 1 つの向き） */
    private class Lane(
        val way: OsmWay, val forward: Boolean, val bearing: Double, val dist: Double,
        /** 正 = 点が車線の左側にある */
        val lateral: Double,
        val lat: Double, val lon: Double, val link: Boolean
    )

    /** 付ける車線の決まったオービス。bearing が null なら対面通行の道路で、向きが分からない（両方の向きに付く） */
    private class Spot(val id: Long, val lat: Double, val lon: Double, val tags: MutableMap<String, String>, val lane: Lane, val bearing: Double?) {
        fun sameDirection(b: Double?): Boolean = bearing == null || b == null || Geo.absDiffDeg(bearing, b) <= 45.0
        fun node() = OsmNode(id, lat, lon, tags)
    }

    /**
     * @param roads 地図データに入れる道路（判定のすんだもの）
     * @param osm OpenStreetMap のオービス
     * @param refs オービスのまわりの情報。null なら、一般道のオービスを見分けられない（近い道路に付ける）
     */
    fun merge(roads: Collection<OsmWay>, osm: Collection<OsmNode>, entries: List<Entry>, fixes: List<Fix>, refs: Refs?): Result {
        val index = LaneIndex(roads)
        val details = ArrayList<String>()
        val warnings = ArrayList<String>()
        val fixOf = fixes.associateBy { it.nodeId }
        val used = HashSet<Long>()
        val devices = HashMap<Long, Enforcement>()
        refs?.enforcements?.forEach { e -> if (devices[e.device]?.from == null) devices[e.device] = e }

        // ---- 1. OpenStreetMap
        var removed = 0
        var otherRoad = 0
        val spots = ArrayList<Spot>()
        for (n in osm.sortedBy { it.id }) {
            val fix = fixOf[n.id]
            if (fix != null) used.add(n.id)
            if (fix?.remove == true) {
                removed++
                details.add("撤去されたもの: ${fix.label}")
                continue
            }
            val parents = refs?.roads?.get(n.id)
            if (parents != null && parents.isNotEmpty() && parents.none { index.has(it) }) {
                otherRoad++
                continue
            }
            val spot = locate(index, n, fix, devices[n.id], details)
            if (spot == null) {
                otherRoad++
                continue
            }
            spots.add(spot)
        }
        for (f in fixes) if (f.nodeId !in used) warnings.add("OpenStreetMap に無くなりました（直しの一覧の行を消してよい）: ${f.label}")

        // 門型の両端・車線ごとなど、同じ場所の 2 つ目からは除く（タグの多い方・番号の小さい方を残す）
        val kept = ArrayList<Spot>()
        var twins = 0
        for (s in spots.sortedWith(compareBy({ -it.tags.size }, { it.id }))) {
            val other = kept.firstOrNull {
                it.sameDirection(s.bearing) && sameRoad(it.lane, s.lane) && Geo.distance(it.lat, it.lon, s.lat, s.lon) < SAME_SPOT_M
            }
            if (other == null) kept.add(s) else {
                twins++
                details.add("同じ場所に 2 つ: ${s.id} は ${other.id} と同じものとして除きました（${roadName(s.lane.way)}）")
            }
        }
        val fromOsm = kept.size

        // ---- 2. 補う一覧
        var merged = 0
        var added = 0
        for (e in entries) {
            val near = index.near(e.lat, e.lon, ENTRY_RADIUS_M).filter { Geo.absDiffDeg(it.bearing, e.bearing) <= 45.0 }
            val lane = near.filter { nameMatches(e.road, it.way) }.let { pick(it) } ?: pick(near)
            if (lane == null) {
                warnings.add("近くに、向きの合う車線がありません（入れませんでした）: ${e.label}")
                continue
            }
            if (!nameMatches(e.road, lane.way)) warnings.add("付けた道路の名前が違います（${roadName(lane.way)}）: ${e.label}")
            val limit = max(e.accuracyM.toDouble(), MIN_MERGE_M)
            val same = kept.filter { it.id < ID_BASE && it.sameDirection(lane.bearing) && sameRoad(it.lane, lane) }
                .map { it to Geo.distance(it.lat, it.lon, lane.lat, lane.lon) }.filter { it.second <= limit }.minByOrNull { it.second }
            if (same != null) {
                // OpenStreetMap の位置を使い、分かっていることだけ足す
                val t = same.first.tags
                if (e.semi) t[CameraTags.KIND] = CameraTags.SEMI
                if (e.method.isNotEmpty() && t["camera:type"] == null) t.putIfAbsent("speed_camera:type", e.method)
                if (e.maxspeed != null) t.putIfAbsent("maxspeed", e.maxspeed.toString())
                if (e.checked > (t[CameraTags.CHECKED] ?: "")) t[CameraTags.CHECKED] = e.checked
                merged++
                details.add(String.format(Locale.US, "OpenStreetMap の位置を使うもの: %s ← %d（%.0fm）", e.label, same.first.id, same.second))
                continue
            }
            val near2 = kept.firstOrNull { it.id >= ID_BASE && it.sameDirection(lane.bearing) && Geo.distance(it.lat, it.lon, lane.lat, lane.lon) < MIN_MERGE_M }
            if (near2 != null) warnings.add("補う一覧の中で、同じ場所に 2 つあります: ${e.label}")
            val t = HashMap<String, String>()
            t["highway"] = "speed_camera"
            t[CameraTags.BEARING] = degree(lane.bearing)
            if (e.semi) t[CameraTags.KIND] = CameraTags.SEMI
            if (e.method.isNotEmpty()) t["speed_camera:type"] = e.method
            if (e.maxspeed != null) t["maxspeed"] = e.maxspeed.toString()
            if (e.accuracyM > 30) t[CameraTags.ACCURACY] = e.accuracyM.toString()
            if (e.checked.isNotEmpty()) t[CameraTags.CHECKED] = e.checked
            kept.add(Spot(e.nodeId, lane.lat, lane.lon, t, lane, lane.bearing))
            added++
        }

        val semi = kept.count { it.tags[CameraTags.KIND] == CameraTags.SEMI }
        val summary = listOf(
            "オービス: ${kept.size} か所（うち半固定式 $semi か所）",
            "  OpenStreetMap: ${osm.size} 件 → $fromOsm か所（撤去されたもの $removed・この地図に無い一般道など $otherRoad・同じ場所の 2 つ目 $twins を除く）",
            "  補う一覧: ${entries.size} 件 → $added か所を追加（OpenStreetMap にもあるもの $merged・車線が見つからないもの ${entries.size - added - merged}）"
        )
        if (refs == null) warnings.add("オービスのまわりの道路の情報がありません（一般道のオービスが、横の高速道路に付くことがあります）")
        return Result(kept.sortedBy { it.id }.map { it.node() }, summary, warnings, details, semi)
    }

    /** OpenStreetMap のオービスを付ける車線を決める。地図の道路に付かなければ null */
    private fun locate(index: LaneIndex, n: OsmNode, fix: Fix?, enf: Enforcement?, details: MutableList<String>): Spot? {
        val all = index.near(n.lat, n.lon, OSM_RADIUS_M)
        val onWay = all.filter { n.id in it.way.nodeIds }
        val near = onWay.ifEmpty { all }
        if (near.isEmpty()) return null
        val dir = n.tags["direction"]?.trim()?.lowercase()
        // 車の進む方位の手がかり: 直しの一覧 → 取締りのリレーション → direction の数字
        val hint = fix?.bearing ?: enf?.let { bearingOf(it, n) } ?: CameraTags.travelBearing(dir)
        val cand: List<Lane> = when {
            onWay.isNotEmpty() && hint == null && (dir == "forward" || dir == "backward") -> near.filter { it.forward == (dir == "forward") }.ifEmpty { near }
            hint != null -> near.filter { Geo.absDiffDeg(it.bearing, hint) <= 60.0 }.ifEmpty {
                details.add(String.format(Locale.US, "向きの情報が車線と合わないので使いません: %d（%.0f°。%s）", n.id, hint, roadName(near.first().way)))
                near
            }
            // 道路の横に登録されたもの: 日本の取締機は進む方向の左側か車線の上にある → 右に離れているのは反対車線のもの
            onWay.isEmpty() -> near.filter { it.lateral >= -8.0 }
            else -> near
        }
        val lane = pick(cand)
        if (lane == null) {
            details.add("道路の右に離れているので付けません: ${n.id}（${roadName(near.first().way)}）")
            return null
        }
        // 対面通行の道路で、向きの手がかりが無い（同じウェイの両方の向きが残っている）
        val both = cand.any { it.way.id == lane.way.id && it.forward != lane.forward && it.dist <= lane.dist + 0.5 }
        val t = HashMap(n.tags)
        if (!both) t[CameraTags.BEARING] = degree(lane.bearing)
        if (fix?.semi ?: (t["name"]?.contains("半固定") == true)) t[CameraTags.KIND] = CameraTags.SEMI
        if (fix != null && fix.checked.isNotEmpty()) t[CameraTags.CHECKED] = fix.checked
        if (enf?.maxspeed != null) t.putIfAbsent("maxspeed", enf.maxspeed)
        return Spot(n.id, n.lat, n.lon, t, lane, if (both) null else lane.bearing)
    }

    /** 取締りのリレーションの from → device → to から、車の進む方位を求める */
    private fun bearingOf(e: Enforcement, n: OsmNode): Double? {
        fun ok(a: LatLon, b: LatLon): Double? {
            val d = Geo.distance(a.lat, a.lon, b.lat, b.lon)
            return if (d in 3.0..3000.0) Geo.bearing(a.lat, a.lon, b.lat, b.lon) else null
        }
        val here = LatLon(n.lat, n.lon)
        // 機械の近くの向きに近い方（from から機械まで）を先に使う。カーブで離れていると from → to は大きくずれることがある
        return e.from?.let { ok(it, here) } ?: e.to?.let { ok(here, it) }
    }

    /** いちばん近い車線。ランプと本線がほとんど同じ近さなら本線 */
    private fun pick(list: List<Lane>): Lane? =
        list.minWithOrNull(compareBy<Lane>({ it.dist + if (it.link) MAIN_ROAD_BONUS_M else 0.0 }, { -it.lateral }, { it.way.id }))

    private fun degree(b: Double): String = (b.roundToInt() % 360).toString()

    private fun roadName(w: OsmWay): String = w.tags["name:ja"] ?: w.tags["name"] ?: w.tags["ref"] ?: "名前のない道路"

    private fun norm(s: String): String = NameNorm.normalizeRoadName(s).replace(" ", "")

    private fun nameMatches(road: String, w: OsmWay): Boolean {
        val a = norm(road)
        val names = listOfNotNull(w.tags["name:ja"], w.tags["name"]).flatMap { it.split(';', '；', '・') }.map { norm(it) }.filter { it.isNotEmpty() }
        return names.any { it == a || it.contains(a) || a.contains(it) }
    }

    /** 同じ路線か（名前か路線番号が重なる。名前も番号も無ければ、近さだけで同じとみなす）。本線とランプは別にする（並んでいるので） */
    private fun sameRoad(p: Lane, q: Lane): Boolean {
        val a = p.way
        val b = q.way
        if (a.id == b.id) return true
        if (p.link != q.link) return false
        fun keys(w: OsmWay) = (listOfNotNull(w.tags["name:ja"], w.tags["name"], w.tags["ref"]).flatMap { it.split(';') }.map { norm(it) }).filter { it.isNotEmpty() }.toSet()
        val x = keys(a)
        val y = keys(b)
        return x.isEmpty() || y.isEmpty() || x.any { it in y }
    }

    /** 点の近くの車線を探す（全国の道路に、数百か所だけ調べるので、ウェイの範囲でしぼるだけ） */
    private class LaneIndex(roads: Collection<OsmWay>) {
        private val ways = roads.filter { it.nodeIds.size >= 2 }.sortedBy { it.id }
        private val ids = ways.mapTo(HashSet()) { it.id }
        private val south = DoubleArray(ways.size) { ways[it].lat.min() }
        private val north = DoubleArray(ways.size) { ways[it].lat.max() }
        private val west = DoubleArray(ways.size) { ways[it].lon.min() }
        private val east = DoubleArray(ways.size) { ways[it].lon.max() }

        fun has(wayId: Long): Boolean = wayId in ids

        fun near(lat: Double, lon: Double, radius: Double): List<Lane> {
            val frame = LocalFrame(lat, lon)
            val dy = radius / frame.mLat
            val dx = radius / frame.mLon
            val out = ArrayList<Lane>()
            val p = SegmentProjection()
            for (i in ways.indices) {
                if (lat < south[i] - dy || lat > north[i] + dy || lon < west[i] - dx || lon > east[i] + dx) continue
                val w = ways[i]
                var best = radius
                var seg = -1
                var t = 0.0
                var side = 0.0
                for (k in 0 until w.nodeIds.size - 1) {
                    SegmentMath.project(0.0, 0.0, frame.x(w.lon[k]), frame.y(w.lat[k]), frame.x(w.lon[k + 1]), frame.y(w.lat[k + 1]), p)
                    if (p.dist < best || (seg < 0 && p.dist <= best)) {
                        best = p.dist
                        seg = k
                        t = p.t
                        side = p.lateral
                    }
                }
                if (seg < 0) continue
                val la = w.lat[seg] + (w.lat[seg + 1] - w.lat[seg]) * t
                val lo = w.lon[seg] + (w.lon[seg + 1] - w.lon[seg]) * t
                val b = bearingAt(w, seg, la, lo)
                val rc = RoadClass.of(w.tags["highway"])
                val mode = RoadAttr.onewayMode(w.tags, rc)
                if (mode != OnewayMode.BACKWARD) out.add(Lane(w, true, b, best, side, la, lo, rc.isLink))
                if (mode == OnewayMode.BACKWARD || mode == OnewayMode.BOTH) out.add(Lane(w, false, Geo.normalizeDeg(b + 180.0), best, -side, la, lo, rc.isLink))
            }
            return out
        }

        /** ウェイの記述の向きの方位。短い線分の細かい折れに左右されないよう、前後 15m ほどの範囲で求める */
        private fun bearingAt(w: OsmWay, seg: Int, lat: Double, lon: Double): Double {
            var i = seg
            while (i > 0 && Geo.distance(w.lat[i], w.lon[i], lat, lon) < 15.0) i--
            var j = seg + 1
            while (j < w.nodeIds.size - 1 && Geo.distance(w.lat[j], w.lon[j], lat, lon) < 15.0) j++
            return Geo.bearing(w.lat[i], w.lon[i], w.lat[j], w.lon[j])
        }
    }
}
