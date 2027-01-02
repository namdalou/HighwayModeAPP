package com.example.highwaymode.core.traffic

import com.example.highwaymode.core.geo.Geo
import com.example.highwaymode.core.graph.EdgeProjection
import com.example.highwaymode.core.graph.RoadAttr
import com.example.highwaymode.core.graph.RoadClass
import com.example.highwaymode.core.graph.RoadGraph
import com.example.highwaymode.core.route.RouteAhead
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** 有向エッジ上の交通情報の区間 */
class EdgeSpan(val start: Double, val end: Double, val item: TrafficItem)

/**
 * 取得した交通情報（座標列）を道路グラフの有向エッジに対応づける。
 *  - 情報の座標列を 40m ごとに区切り、近く（maxDist 以内）で進行方位が合うエッジに載せる
 *  - 進行方向が逆（対向車線の情報）や、並行する一般道の情報は載らない
 *  - 取得元が道路の種類を知らせるとき（TomTom）は、種類の合う車線に載せる。高架の都市高速の真下の国道のように、
 *    線がほとんど重なっていて向きも同じ道路があるため（v2.30。実際の応答で、都市高速の 1 割ほどの区間で、
 *    下の国道の速さが高速の速さと大きく違っていた）。種類の合わない線は、道路とぴったり重なっていて、
 *    合う線が 1 本も無い区間の速さにだけ使う（取得元と OpenStreetMap で種類の付け方が違う道路のため）。
 *    通行止め・事故などには使わない（伊勢湾岸道の真下の国道 302 号の通行止めを、高速の通行止めと取り違えないように）
 * [matched] は、どこかの車線に載った情報（確認用の集計に使う）。
 */
class EdgeTraffic(
    val data: TrafficData,
    val graphGeneration: Long,
    val spans: Map<Int, List<EdgeSpan>>,
    val matched: Set<TrafficItem> = emptySet()
) {
    val isEmpty: Boolean get() = spans.isEmpty()
}

object TrafficMapper {

    private const val STEP = 40.0

    /**
     * 照合の許容距離 [m]。v2.22 までは 18m で、取得元の地図と OpenStreetMap の道路の線が少しずれている所
     * （高架・分岐の近くなど）の渋滞が載らないことがあった。上下線の間隔（約 13〜17m）より大きいが、
     * 方位が合う車線のうち近い方に載せるので、反対車線には載らない
     */
    const val MATCH_DIST_M = 25.0

    /** 種類の合わない車線は、この分だけ遠いとみなして比べる [m]（合う車線がすぐ横にあれば、そちらに載せる） */
    private const val KIND_PENALTY_M = 10.0

    /** 種類の合わない車線に載せるのは、線がこの距離の中で重なっているときだけ [m]（同じ道路なら 1m 前後） */
    private const val KIND_MAX_M = 6.0

    /** 種類の合う線の無い「すき間」がこれより短ければ、種類の合わない線で埋めない [m] */
    private const val MIN_PIECE_M = 60.0

    /** 車線に載せる候補。[fit] は線の道路の種類と車線の合い方（2 = 合う、1 = 決められない、0 = 合わない） */
    private class Cand(val fit: Int, val start: Double, val end: Double, val item: TrafficItem)

    fun annotate(graph: RoadGraph, data: TrafficData, maxDist: Double = MATCH_DIST_M): EdgeTraffic {
        val cands = HashMap<Int, ArrayList<Cand>>()
        for (item in data.items) {
            if (item.lat.size == 1) {
                // 地点情報（事故など）: 近い車線のうち最も近い 1 本だけ
                val near = graph.nearby(item.lat[0], item.lon[0], maxDist * 1.5)
                val best = near.minByOrNull { it.dist } ?: continue
                cands.getOrPut(best.edge) { ArrayList() }.add(Cand(1, max(0.0, best.offset - 50), best.offset + 50, item))
                continue
            }
            val res = mapLine(graph, item.lat, item.lon, maxDist, item.road)
            if (res.matched < max(1, res.samples / 4)) continue
            for ((edge, range) in res.ranges) {
                val f = fit(graph.edges[edge].attr, item.road)
                if (f == 0 && item.kind.isEvent) continue
                cands.getOrPut(edge) { ArrayList() }.add(Cand(f, range[0], range[1], item))
            }
        }
        val spans = HashMap<Int, MutableList<EdgeSpan>>()
        val matched = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<TrafficItem, Boolean>())
        for ((edge, list) in cands) {
            val out = ArrayList<EdgeSpan>(list.size)
            val top = list.maxOf { it.fit }
            var cover = emptyList<DoubleArray>()
            for (level in top downTo 0) {
                val cur = list.filter { it.fit == level }
                if (cur.isEmpty()) continue
                for (c in cur) {
                    if (cover.isEmpty()) out.add(EdgeSpan(c.start, c.end, c.item))
                    else for (g in gaps(cover, c.start, c.end)) out.add(EdgeSpan(g[0], g[1], c.item))
                }
                // 速さの分かっている（流れの情報がある）区間だけを「埋まった」とみなす
                cover = union(cover + cur.filter { it.item.ratio != null }.map { doubleArrayOf(it.start, it.end) })
            }
            if (out.isEmpty()) continue
            spans[edge] = out
            for (s in out) matched.add(s.item)
        }
        return EdgeTraffic(data, graph.generation, spans, matched)
    }

    /** 線の道路の種類と車線の合い方 */
    private fun fit(a: RoadAttr, road: RoadKind?): Int = when {
        road == null -> 1
        a.isLink != road.ramp -> 0
        a.isLink -> if ((a.roadClass == RoadClass.MOTORWAY_LINK) == road.expressway) 2 else 1
        a.roadClass == RoadClass.MOTORWAY -> if (road.expressway) 2 else 0
        // 有料・自動車専用の国道（小田原厚木道路など）: 取得元が高速・国道のどちらに入れているかは道路による
        !a.generalRoad -> if (road.expressway) 2 else 1
        else -> if (road.expressway) 0 else 2
    }

    /** 重なる・つながる区間をまとめる（始まりの順） */
    private fun union(list: List<DoubleArray>): List<DoubleArray> {
        if (list.size <= 1) return list
        val out = ArrayList<DoubleArray>()
        for (r in list.sortedBy { it[0] }) {
            val last = out.lastOrNull()
            if (last != null && r[0] <= last[1] + 1.0) last[1] = max(last[1], r[1]) else out.add(doubleArrayOf(r[0], r[1]))
        }
        return out
    }

    /** a〜b のうち、cover に入っていない部分（[MIN_PIECE_M] より短いものは除く） */
    private fun gaps(cover: List<DoubleArray>, a: Double, b: Double): List<DoubleArray> {
        val out = ArrayList<DoubleArray>(1)
        var x = a
        for (c in cover) {
            if (c[1] <= x) continue
            if (c[0] >= b) break
            if (c[0] - x >= MIN_PIECE_M) out.add(doubleArrayOf(x, c[0]))
            x = max(x, c[1])
        }
        if (b - x >= MIN_PIECE_M) out.add(doubleArrayOf(x, b))
        return out
    }

    private class LineMatch(val samples: Int, val matched: Int, val ranges: Map<Int, DoubleArray>)

    private fun mapLine(graph: RoadGraph, lat: DoubleArray, lon: DoubleArray, maxDist: Double, road: RoadKind?): LineMatch {
        val ranges = LinkedHashMap<Int, DoubleArray>()
        var samples = 0
        var matched = 0
        var prevEdge = -1
        for (i in 0 until lat.size - 1) {
            val segLen = Geo.distance(lat[i], lon[i], lat[i + 1], lon[i + 1])
            if (segLen < 0.5) continue
            val brg = Geo.bearing(lat[i], lon[i], lat[i + 1], lon[i + 1])
            val n = max(1, ceil(segLen / STEP).toInt())
            for (k in 0 until n) {
                val f = (k + 0.5) / n
                val pla = lat[i] + (lat[i + 1] - lat[i]) * f
                val plo = lon[i] + (lon[i + 1] - lon[i]) * f
                samples++
                var best: EdgeProjection? = null
                var bestScore = Double.MAX_VALUE
                for (c in graph.nearby(pla, plo, maxDist)) {
                    val e = graph.edges[c.edge]
                    if (abs(Geo.diffDeg(e.bearingAt(c.offset), brg)) >= 40.0) continue
                    val other = fit(e.attr, road) == 0
                    if (other && c.dist > KIND_MAX_M) continue
                    val score = c.dist + if (other) KIND_PENALTY_M else 0.0
                    if (score < bestScore) {
                        bestScore = score
                        best = c
                    }
                }
                if (best == null) {
                    prevEdge = -1
                    continue
                }
                matched++
                val half = segLen / n / 2
                val r = ranges.getOrPut(best.edge) { doubleArrayOf(Double.MAX_VALUE, -Double.MAX_VALUE) }
                r[0] = min(r[0], max(0.0, best.offset - half))
                r[1] = max(r[1], min(graph.edges[best.edge].length, best.offset + half))
                // 隣り合うエッジへ移ったら境界まで埋める
                if (prevEdge >= 0 && prevEdge != best.edge) {
                    val pe = graph.edges[prevEdge]
                    if (pe.to == graph.edges[best.edge].from) {
                        ranges[prevEdge]?.let { it[1] = pe.length }
                        r[0] = 0.0
                    }
                }
                prevEdge = best.edge
            }
        }
        return LineMatch(samples, matched, ranges)
    }

    /**
     * 前方経路に沿った交通情報（ETA 用の 50m セル）。
     * ratio[k] = NaN は「情報なし」。
     */
    class RouteTraffic(
        val provider: String,
        val fetchedWallMs: Long,
        val cell: Double,
        val ratio: DoubleArray,
        val events: List<RouteEvent>,
        val totalDelaySec: Double?,
        /** 渋滞区間の実際の速さ（取得元が速さを出す場合）の逆数 [s/m]。NaN = なし */
        val absPace: DoubleArray = DoubleArray(ratio.size) { Double.NaN },
        /** 自由流からの遅れ [s/m]（取得元の遅れ時間をそのまま保つ）。NaN = 情報なし、0 = 順調 */
        val extraPace: DoubleArray = DoubleArray(ratio.size) { Double.NaN }
    ) {
        val hasCoverage: Boolean = ratio.any { !it.isNaN() }

        /**
         * [from]（ルート始点からの道のり）から先、どこまで情報が続いているか [m]（v2.30）。
         * 情報の無い所が [COVER_GAP_M] 続いたら、その手前まで。すぐ先に情報が無ければ 0
         */
        fun coveredAhead(from: Double): Double {
            var end = from
            var k = (from / cell).toInt().coerceAtLeast(0)
            while (k < ratio.size) {
                if (!ratio[k].isNaN()) end = (k + 1) * cell
                else if ((k + 1) * cell - end > COVER_GAP_M) break
                k++
            }
            return max(0.0, end - from)
        }

        fun ageSec(nowWallMs: Long): Double = (nowWallMs - fetchedWallMs) / 1000.0
    }

    /** 経路上の出来事（渋滞・事故・通行止めなど）。距離はルート始点から */
    class RouteEvent(val start: Double, val end: Double, val kind: TrafficKind, val description: String?, val delaySec: Double?, val ratio: Double?)

    /**
     * 1 件の情報から、渋滞の「実際の速さの逆数」と「自由流からの遅れ」[s/m] を求める（無ければ NaN）。
     *  - 渋滞・混雑（速度比 0.6 未満）: 渋滞の中は誰でも同じように進むので、実際の速さを使う。
     *    速さがわかる取得元（TomTom・HERE）はその速さ、遅れ時間がわかれば「自由流 80km/h ＋ 遅れ」から、
     *    速度比だけ（Google）は 80km/h × 速度比。
     *  - 流れが少し悪い程度: 自由流からの遅れ（遅れ時間 ÷ 長さ、または速度比から）を、自分の自由流の速さに足す
     *    （運転のくせによる速さの違いを残す）。自由流の速さは、その区間の値（TomTom・HERE。v2.30）、無ければ 80km/h。
     */
    fun paces(item: TrafficItem): Pair<Double, Double> {
        val r = item.ratio ?: return Double.NaN to Double.NaN
        // 通行止めは、通れたときの時刻を参考に出す（v2.29 までは時速 2km で進むとみなし、先の時刻が何時間も遅れて出た）
        if (item.kind == TrafficKind.CLOSURE) return Double.NaN to Double.NaN
        if (r >= 0.98) return Double.NaN to 0.0
        val d = item.delaySec
        val len = item.length
        val hasDelay = d != null && d > 0 && len > 50
        if (r < 0.6) {
            val sp = item.speedKmh?.let { it / 3.6 }
            val v = when {
                sp != null && sp > 0.5 -> sp
                hasDelay -> len / (len / REF_FREE_MS + d!!)
                else -> r.coerceAtLeast(0.02) * REF_FREE_MS
            }.coerceAtLeast(0.3)
            return (1.0 / v) to max(0.0, 1.0 / v - 1.0 / REF_FREE_MS)
        }
        val free = item.freeKmh?.let { it / 3.6 }?.coerceIn(8.0, 36.0) ?: REF_FREE_MS
        return Double.NaN to (if (hasDelay) d!! / len else (1.0 / r - 1.0) / free)
    }

    /** 取得元の遅れ・速度比の基準にする自由流の速さ（80km/h） */
    private const val REF_FREE_MS = 22.2

    /** 情報の無い所がこれより長く続いたら、そこから先は「情報なし」とみなす [m]（長いトンネルなどの短い抜けは気にしない） */
    private const val COVER_GAP_M = 2_000.0

    /** 渋滞と渋滞の間の、情報の無い所がこれより短ければ、渋滞の続きとみなす [m]（v2.30.1。事故の場所・IC の中など） */
    private const val BRIDGE_M = 1_000.0

    fun forRoute(route: RouteAhead, graph: RoadGraph, et: EdgeTraffic, cell: Double): RouteTraffic {
        val n = max(1, ceil(route.length / cell).toInt())
        val ratio = DoubleArray(n) { Double.NaN }
        val absPace = DoubleArray(n) { Double.NaN }
        val extraPace = DoubleArray(n) { Double.NaN }
        val rawEvents = ArrayList<RouteEvent>()
        for (seg in route.segments) {
            val list = et.spans[seg.edge] ?: continue
            for (sp in list) {
                val a = max(sp.start, seg.startOffset)
                val b = min(sp.end, seg.endOffset)
                if (b <= a) continue
                val d0 = seg.startDist + (a - seg.startOffset)
                val d1 = seg.startDist + (b - seg.startOffset)
                val r = sp.item.ratio
                if (r != null) {
                    val k0 = (d0 / cell).toInt().coerceIn(0, n - 1)
                    val k1 = ((d1 - 1e-6) / cell).toInt().coerceIn(0, n - 1)
                    val (pa, pe) = paces(sp.item)
                    for (k in k0..k1) {
                        // 同じセルに複数の情報があれば遅い方
                        ratio[k] = if (ratio[k].isNaN()) r else min(ratio[k], r)
                        if (!pa.isNaN()) absPace[k] = if (absPace[k].isNaN()) pa else max(absPace[k], pa)
                        if (!pe.isNaN()) extraPace[k] = if (extraPace[k].isNaN()) pe else max(extraPace[k], pe)
                    }
                }
                if (sp.item.kind != TrafficKind.FLOW) rawEvents.add(RouteEvent(d0, d1, sp.item.kind, sp.item.description, sp.item.delaySec, r))
            }
        }
        bridge(cell, ratio, absPace, extraPace, rawEvents)
        // 同じ種類で隣接・重なる出来事はまとめる（種類ごとに。v2.30.0 までは、渋滞と重なった 1 件の事故がいくつにも分かれ、
        // 画面に同じ事故が 2 つ並ぶことがあった）
        val events = ArrayList<RouteEvent>()
        val lastOf = HashMap<TrafficKind, Int>()
        for (e in rawEvents.sortedBy { it.start }) {
            val i = lastOf[e.kind]
            val last = i?.let { events[it] }
            if (last != null && e.start <= last.end + 150.0) {
                events[i] = RouteEvent(last.start, max(last.end, e.end), last.kind, last.description ?: e.description,
                    if (last.delaySec != null || e.delaySec != null) max(last.delaySec ?: 0.0, e.delaySec ?: 0.0) else null,
                    if (last.ratio != null && e.ratio != null) min(last.ratio, e.ratio) else last.ratio ?: e.ratio)
            } else {
                lastOf[e.kind] = events.size
                events.add(e)
            }
        }
        return RouteTraffic(et.data.provider, et.data.fetchedWallMs, cell, ratio, events, et.data.totalDelaySec, absPace, extraPace)
    }

    /**
     * 渋滞・混雑の途中で情報の抜けている短い所（[BRIDGE_M] まで）を、前後と同じ流れとみなして埋める（v2.30.1）。
     * 事故の起きた所そのものは、取得元が「通行止め」とみなして速さを出さないことがある（新東名 上り 岡崎東IC の 435m）。
     * 埋めないと、ひと続きの渋滞が 2 つに分かれて見え、そこの遅れも数えられない。順調な情報がある所は埋めない。
     */
    private fun bridge(cell: Double, ratio: DoubleArray, absPace: DoubleArray, extraPace: DoubleArray, events: MutableList<RouteEvent>) {
        // どちらかが NaN なら NaN（渋滞と混雑の間では、実際の速さではなく、自由流からの遅れの方を使う）
        fun mean(a: Double, b: Double) = (a + b) / 2
        val add = ArrayList<RouteEvent>()
        var last: RouteEvent? = null
        for (e in events.filter { it.kind == TrafficKind.JAM || it.kind == TrafficKind.SLOW }.sortedBy { it.start }) {
            val p = last
            if (p != null && e.start > p.end && e.start - p.end <= BRIDGE_M) {
                // 前後の渋滞がかかっているセルの間（すべて情報が無いときだけ）
                val k0 = ((p.end - 1e-6) / cell).toInt() + 1
                val k1 = (e.start / cell).toInt() - 1
                if (k0 in 1..k1 && k1 + 1 < ratio.size && (k0..k1).all { ratio[it].isNaN() }) {
                    for (k in k0..k1) {
                        ratio[k] = mean(ratio[k0 - 1], ratio[k1 + 1])
                        absPace[k] = mean(absPace[k0 - 1], absPace[k1 + 1])
                        extraPace[k] = mean(extraPace[k0 - 1], extraPace[k1 + 1])
                    }
                    val kind = if (p.kind == TrafficKind.JAM && e.kind == TrafficKind.JAM) TrafficKind.JAM else TrafficKind.SLOW
                    add.add(RouteEvent(p.end, e.start, kind, null, null, ratio[k0]))
                }
            }
            if (p == null || e.end > p.end) last = e
        }
        events.addAll(add)
    }
}
