package com.example.highwaymode.core

import com.example.highwaymode.core.graph.RoadGraph
import com.example.highwaymode.core.net.HttpStatusException
import com.example.highwaymode.core.route.RouteAhead
import com.example.highwaymode.core.route.RouteAheadBuilder
import com.example.highwaymode.core.traffic.JamModel
import com.example.highwaymode.core.traffic.RoadKind
import com.example.highwaymode.core.traffic.RouteCorridor
import com.example.highwaymode.core.traffic.TomTomTiles
import com.example.highwaymode.core.traffic.TomTomTrafficProvider
import com.example.highwaymode.core.traffic.TrafficData
import com.example.highwaymode.core.traffic.TrafficItem
import com.example.highwaymode.core.traffic.TrafficKind
import com.example.highwaymode.core.traffic.TrafficMapper
import com.example.highwaymode.core.traffic.TrafficQuery
import com.example.highwaymode.core.traffic.VectorTile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.tan

/**
 * v2.30: TomTom（Orbis Maps の Traffic API v2）の「道路の流れ」「事故・規制」のタイルの読み取りと、前方経路への対応づけ。
 * タイルは、実際の応答と同じ形（層・属性の名前・値の型）で、このテストの中で作る。
 */
class TomTomTilesTest {

    companion object {
        lateinit var net: TestNetwork
        lateinit var graph: RoadGraph
        private const val Z = TomTomTiles.ZOOM

        @BeforeClass
        @JvmStatic
        fun setup() {
            net = TestNetwork().build()
            graph = net.graph()
        }
    }

    // ---------------------------------------------------------------- protobuf を書く（テスト用）

    private class Pb {
        val out = ByteArrayOutputStream()
        fun varint(v: Long) {
            var x = v
            while (true) {
                if (x and 0x7FL.inv() == 0L) {
                    out.write(x.toInt())
                    return
                }
                out.write(((x and 0x7F) or 0x80).toInt())
                x = x ushr 7
            }
        }

        fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())
        fun bytes(field: Int, b: ByteArray) {
            tag(field, 2); varint(b.size.toLong()); out.write(b)
        }

        fun string(field: Int, s: String) = bytes(field, s.toByteArray(Charsets.UTF_8))
        fun uint(field: Int, v: Long) {
            tag(field, 0); varint(v)
        }

        fun double(field: Int, v: Double) {
            tag(field, 1)
            val bits = java.lang.Double.doubleToLongBits(v)
            for (k in 0 until 8) out.write(((bits ushr (8 * k)) and 0xFF).toInt())
        }

        fun float(field: Int, v: Float) {
            tag(field, 5)
            val bits = java.lang.Float.floatToIntBits(v)
            for (k in 0 until 4) out.write((bits ushr (8 * k)) and 0xFF)
        }

        fun packed(field: Int, vals: List<Long>) {
            val p = Pb()
            vals.forEach { p.varint(it) }
            bytes(field, p.out.toByteArray())
        }

        fun toBytes(): ByteArray = out.toByteArray()
    }

    private fun zz(n: Long): Long = (n shl 1) xor (n shr 63)

    private class Feat(val la: DoubleArray, val lo: DoubleArray, val tags: Map<String, Any>, val type: Int = VectorTile.TYPE_LINE)

    private fun tile(x: Int, y: Int, layerName: String, feats: List<Feat>, z: Int = Z, extent: Int = 4096): ByteArray {
        val keys = ArrayList<String>()
        val values = ArrayList<Any>()
        fun <T> index(list: ArrayList<T>, v: T): Long {
            val i = list.indexOf(v)
            if (i >= 0) return i.toLong()
            list.add(v)
            return list.size - 1L
        }
        val features = feats.mapIndexed { n, ft ->
            val f = Pb()
            f.uint(1, n.toLong() + 1)
            f.packed(2, ft.tags.flatMap { (k, v) -> listOf(index(keys, k), index(values, v)) })
            f.uint(3, ft.type.toLong())
            val g = ArrayList<Long>()
            var cx = 0L
            var cy = 0L
            for (k in ft.la.indices) {
                val px = Math.round(((ft.lo[k] + 180.0) / 360.0 * (1 shl z) - x) * extent)
                val r = Math.toRadians(ft.la[k])
                val py = Math.round(((1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * (1 shl z) - y) * extent)
                if (k == 0) g.add(9L) else if (k == 1) g.add(2L or ((ft.la.size - 1).toLong() shl 3))
                g.add(zz(px - cx)); g.add(zz(py - cy))
                cx = px; cy = py
            }
            f.packed(4, g)
            f.toBytes()
        }
        val layer = Pb()
        layer.uint(15, 2)
        layer.string(1, layerName)
        for (f in features) layer.bytes(2, f)
        for (k in keys) layer.string(3, k)
        for (v in values) {
            val vp = Pb()
            when (v) {
                is Double -> vp.double(3, v)
                is Float -> vp.float(2, v)
                is Boolean -> vp.uint(7, if (v) 1 else 0)
                is String -> vp.string(1, v)
            }
            layer.bytes(4, vp.toBytes())
        }
        layer.uint(5, extent.toLong())
        val t = Pb()
        t.bytes(3, layer.toBytes())
        return t.toBytes()
    }

    private fun line(fromS: Double, toS: Double, nb: Boolean = false, lateral: Double = 0.0): Pair<DoubleArray, DoubleArray> {
        val n = 40
        val pts = (0..n).map { k ->
            val s = fromS + (toS - fromS) * k / n
            if (nb) net.nbPoint(s, lateral) else net.sbPoint(s, lateral)
        }
        return pts.map { it.lat }.toDoubleArray() to pts.map { it.lon }.toDoubleArray()
    }

    /** 流れの線（速さ [kmh]・空いているときとの比 [rel]） */
    private fun flow(
        fromS: Double, toS: Double, rel: Double, kmh: Double, road: String = "motorway", nb: Boolean = false, lateral: Double = 0.0,
        closed: Boolean = false
    ): Feat {
        val (la, lo) = line(fromS, toS, nb, lateral)
        val tags = linkedMapOf<String, Any>("road_category" to road, "relative_speed" to rel, "absolute_speed" to kmh)
        if (closed) tags["road_closure"] = true
        return Feat(la, lo, tags)
    }

    private fun incident(fromS: Double, toS: Double, tags: Map<String, Any>, road: String = "motorway", lateral: Double = 0.0): Feat {
        val (la, lo) = line(fromS, toS, lateral = lateral)
        return Feat(la, lo, mapOf<String, Any>("road_category" to road) + tags)
    }

    /** 下り線の s0 からの前方経路と、その問い合わせ（200m ごと） */
    private fun routeAndQuery(s0: Double): Pair<RouteAhead, TrafficQuery> {
        val p0 = net.sbPoint(s0)
        val p = graph.nearby(p0.lat, p0.lon, 20.0) { it.wayId in net.sbWayIds }.first()
        val route = RouteAheadBuilder().build(graph, p.edge, p.offset)
        val la = ArrayList<Double>()
        val lo = ArrayList<Double>()
        val ds = ArrayList<Double>()
        var s = s0
        while (s <= 59_000.0) {
            val q = net.sbPoint(s)
            la.add(q.lat); lo.add(q.lon); ds.add(s - s0)
            s += 200.0
        }
        return route to TrafficQuery(la.toDoubleArray(), lo.toDoubleArray(), DoubleArray(la.size), ds.toDoubleArray(), ds.last())
    }

    private fun tileOf(f: Feat): Pair<Int, Int> = VectorTile.tileX(Z, f.lo[0]) to VectorTile.tileY(Z, f.la[0])

    /** 前方経路に載せる（距離はルート始点 = 道路上 1km から） */
    private fun onRoute(route: RouteAhead, items: List<TrafficItem>) =
        TrafficMapper.forRoute(route, graph, TrafficMapper.annotate(graph, TrafficData("TomTom", 0L, items)), 50.0)

    // ---------------------------------------------------------------- 読み取り

    @Test
    fun vectorTileDecodesLinesAndTags() {
        val (la, lo) = line(20_000.0, 20_400.0)
        val x = VectorTile.tileX(Z, lo[0])
        val y = VectorTile.tileY(Z, la[0])
        val bytes = tile(
            x, y, "Traffic flow", listOf(
                Feat(la, lo, mapOf("relative_speed" to 0.3, "road_closure" to false, "road_category" to "motorway")),
                Feat(la, lo, mapOf("relative_speed" to 0.62f, "road_closure" to true, "road_category" to "motorway"))
            )
        )
        val layers = VectorTile.decode(bytes)
        assertEquals(1, layers.size)
        assertEquals("Traffic flow", layers[0].name)
        assertEquals(2, layers[0].features.size)
        val f0 = layers[0].features[0]
        assertEquals(VectorTile.TYPE_LINE, f0.type)
        assertEquals(0.3, f0.number("relative_speed")!!, 1e-9)
        assertEquals(false, f0.bool("road_closure"))
        assertEquals("motorway", f0.text("road_category"))
        assertEquals(0.62, layers[0].features[1].number("relative_speed")!!, 1e-6)
        assertEquals(true, layers[0].features[1].bool("road_closure"))
        // 座標が元の経度・緯度に戻る（タイル z11 の 1 目盛り ≈ 4m）
        val pts = f0.lines[0]
        assertEquals(la.size * 2, pts.size)
        for (k in la.indices) {
            val back = com.example.highwaymode.core.geo.Geo.distance(
                la[k], lo[k],
                VectorTile.lat(Z, y, pts[2 * k + 1].toDouble(), 4096), VectorTile.lon(Z, x, pts[2 * k].toDouble(), 4096)
            )
            assertTrue("点 $k のずれ ${back}m", back < 4.0)
        }
        // 壊れたデータは例外（途中で切れた）
        try {
            VectorTile.decode(bytes.copyOf(bytes.size - 3))
            fail("途中で切れたタイルは読めないはず")
        } catch (e: IllegalArgumentException) {
            // 想定どおり
        }
    }

    @Test
    fun tilesCoverTheRouteAhead() {
        val (_, q) = routeAndQuery(1000.0)
        val tiles = TomTomTiles.tilesFor(q, q.lengthM)
        assertTrue("上限以内", tiles.size in 1..TomTomTiles.MAX_TILES)
        // 前方の経路の点は、どれかのタイルに入る
        val set = tiles.map { it[0] to it[1] }.toSet()
        assertEquals("同じタイルを 2 度読まない", tiles.size, set.size)
        for (i in q.lat.indices) {
            assertTrue("経路の点 ${q.dist[i]} のタイル", VectorTile.tileX(Z, q.lon[i]) to VectorTile.tileY(Z, q.lat[i]) in set)
        }
        // 近い順（最初のタイルは現在地）
        assertEquals(VectorTile.tileX(Z, q.lon[0]), tiles[0][0])
        assertEquals(VectorTile.tileY(Z, q.lat[0]), tiles[0][1])
        println("前方 ${q.lengthM / 1000}km のタイル: ${tiles.size} 枚")
    }

    @Test
    fun speedsBecomeJamSlowOrSmooth() {
        assertEquals(TrafficKind.JAM, TomTomTiles.kindFor(0.3, 25.0, 83.0))
        // 高速道路で 40km/h 以下なら、比が 0.45 より大きくても渋滞
        assertEquals(TrafficKind.JAM, TomTomTiles.kindFor(0.5, 40.0, 80.0))
        // 空いていても 50km/h ほどの道路（都市高速の環状線・ランプ）では、比だけで決める
        assertEquals(TrafficKind.SLOW, TomTomTiles.kindFor(0.6, 30.0, 50.0))
        assertEquals(TrafficKind.FLOW, TomTomTiles.kindFor(0.8, 40.0, 50.0))
        assertEquals(TrafficKind.SLOW, TomTomTiles.kindFor(0.6, 60.0, 100.0))
        assertEquals(TrafficKind.FLOW, TomTomTiles.kindFor(0.95, 95.0, 100.0))
        assertEquals(TrafficKind.JAM, TomTomTiles.kindFor(0.3))
    }

    // ---------------------------------------------------------------- 道路の流れ

    @Test
    fun flowIsMappedToTheCarriagewayAhead() {
        val (route, q) = routeAndQuery(1000.0)
        val all = listOf(
            flow(1_000.0, 20_000.0, 1.0, 90.0),
            flow(20_000.0, 23_000.0, 0.3, 25.0),
            flow(23_000.0, 30_000.0, 0.95, 90.0),
            flow(30_000.0, 31_000.0, 0.6, 55.0),
            // 31〜40km は情報なし
            flow(40_000.0, 41_000.0, 0.8, 75.0),
            // 上り（反対車線）の渋滞・経路から 400m 離れた道路の渋滞・交わる道路は使わない
            flow(23_000.0, 20_000.0, 0.1, 10.0, nb = true),
            flow(15_000.0, 16_000.0, 0.1, 10.0, lateral = 400.0),
            // 速さの無い線
            Feat(line(50_000.0, 50_500.0).first, line(50_000.0, 50_500.0).second, mapOf("road_category" to "motorway"))
        )
        val (x, y) = tileOf(all[1])
        val stats = TomTomTiles.Stats()
        val items = TomTomTiles.parseFlow(tile(x, y, "Traffic flow", all), Z, x, y, RouteCorridor(q), stats)
        println(String.format(Locale.US, "流れのタイル: 線 %d・近く %d（渋滞 %d・混雑 %d・それより速い %d）", stats.lines, stats.near, stats.jam, stats.slow, stats.smooth))
        assertEquals(8, stats.lines)
        assertEquals(1, stats.noValue)
        assertEquals("順調な区間も残る（情報があると分かるように）", 5, items.size)
        val jamItem = items.first { it.kind == TrafficKind.JAM }
        assertEquals(25.0, jamItem.speedKmh!!, 1e-9)
        assertEquals(25.0 / 0.3, jamItem.freeKmh!!, 1e-6)
        assertEquals(RoadKind.EXPRESSWAY, jamItem.road)

        val rt = onRoute(route, items)
        println("経路の出来事: " + rt.events.joinToString { String.format(Locale.US, "%s %.0f〜%.0f", it.kind.label, it.start, it.end) })
        assertEquals("渋滞と混雑が 1 つずつ", listOf(TrafficKind.JAM, TrafficKind.SLOW), rt.events.map { it.kind })
        assertEquals(19_000.0, rt.events[0].start, 150.0)
        assertEquals(22_000.0, rt.events[0].end, 150.0)
        assertEquals(29_000.0, rt.events[1].start, 200.0)
        fun at(d: Double) = rt.ratio[(d / 50).toInt()]
        assertEquals("反対車線の 0.1 にはならない", 0.3, at(20_000.0), 1e-9)
        assertEquals("順調", 1.0, at(10_000.0), 1e-9)
        assertEquals("離れた道路の渋滞は載らない", 1.0, at(14_500.0), 1e-9)
        assertEquals("やや遅い", 0.8, at(39_500.0), 1e-9)
        assertTrue("情報の無い区間", at(35_000.0).isNaN())
        // 渋滞の中は、その区間の実際の速さ（25km/h）で進むとみなす
        assertEquals(3.6 / 25.0, rt.absPace[(20_000.0 / 50).toInt()], 1e-9)
        // やや遅い区間の遅れは、その区間の空いているときの速さ（93.75km/h）から
        assertEquals((1 / 0.8 - 1) * 3.6 / 93.75, rt.extraPace[(39_500.0 / 50).toInt()], 1e-9)
        // 情報は 30km 先まで（31〜40km の抜けの手前）
        assertEquals(30_000.0, rt.coveredAhead(0.0), 200.0)
        assertEquals(25_000.0, rt.coveredAhead(5_000.0), 200.0)
        assertEquals("抜けの中では「情報なし」", 0.0, rt.coveredAhead(33_000.0), 1e-9)
    }

    @Test
    fun roadUnderTheExpresswayIsNotMixedUp() {
        // 高架の高速道路の真下を、国道が同じ向きに走っている（線はほとんど重なる）
        val (route, q) = routeAndQuery(1000.0)
        val all = listOf(
            flow(1_000.0, 10_000.0, 1.0, 90.0),
            flow(5_000.0, 8_000.0, 0.1, 5.0, road = "trunk", lateral = 3.0),
            flow(7_000.0, 9_000.0, 0.2, 10.0, road = "motorway_link", lateral = 4.0),
            // 12〜14km は高速の線が無く、国道の線だけ: 重なっていれば速さに使う（取得元で国道に分類された自動車専用道路）
            flow(12_000.0, 14_000.0, 0.5, 30.0, road = "trunk"),
            // 16〜18km も国道の線だけだが、15m 横を並んで走る別の道路
            flow(16_000.0, 18_000.0, 0.1, 5.0, road = "trunk", lateral = 15.0)
        )
        val closures = listOf(
            incident(5_000.0, 9_000.0, mapOf("icon_category_0" to "roadClosed", "description_0" to "閉鎖"), road = "trunk"),
            incident(12_000.0, 14_000.0, mapOf("icon_category_0" to "roadClosed", "description_0" to "閉鎖"), road = "trunk")
        )
        val (x, y) = tileOf(all[0])
        val cor = RouteCorridor(q)
        val items = TomTomTiles.parseFlow(tile(x, y, "Traffic flow", all), Z, x, y, cor) +
            TomTomTiles.parseIncidents(tile(x, y, "Traffic incident flow", closures), Z, x, y, cor, withJams = false)
        val rt = onRoute(route, items)
        fun at(d: Double) = rt.ratio[((d - 1000.0) / 50).toInt()]
        for (s in listOf(5_500.0, 6_500.0, 7_500.0, 8_500.0)) assertEquals("高速の速さを使う（$s）", 1.0, at(s), 1e-9)
        assertEquals("高速の線が無く、国道の線が重なっている", 0.5, at(13_000.0), 1e-9)
        assertTrue("横を並んで走る国道は使わない", at(17_000.0).isNaN())
        assertTrue("下の国道の通行止めは、高速の通行止めではない", rt.events.none { it.kind == TrafficKind.CLOSURE })
    }

    @Test
    fun closureMarkOfTheFlowTileIsNotAClosure() {
        // 2027-01-02 の新東名 上り 岡崎東IC: 事故で追越車線が規制されているだけの所の 435m に、流れのタイルの通行止めの印が付いていた
        // （速さは 0。前後は 10km/h の渋滞。事故・規制のタイルに通行止めは無い）。v2.30.0 は、その先の施設を全部「通行止」と出した
        val (route, q) = routeAndQuery(1000.0)
        val all = listOf(
            flow(1_000.0, 20_000.0, 1.0, 100.0),
            flow(20_000.0, 25_000.0, 0.08, 10.0),
            flow(25_000.0, 25_435.0, 0.0, 0.0, closed = true),
            flow(25_435.0, 30_000.0, 0.1, 12.0),
            flow(30_000.0, 40_000.0, 1.0, 100.0),
            // 順調な所の途中の印・長い印は、情報の無い所として残す
            flow(40_000.0, 40_500.0, 0.0, 0.0, closed = true),
            flow(40_500.0, 45_000.0, 1.0, 100.0),
            flow(45_000.0, 46_000.0, 0.2, 20.0),
            flow(46_000.0, 47_500.0, 0.0, 0.0, closed = true),
            flow(47_500.0, 48_500.0, 0.2, 20.0)
        )
        val (x, y) = tileOf(all[1])
        val stats = TomTomTiles.Stats()
        val items = TomTomTiles.parseFlow(tile(x, y, "Traffic flow", all), Z, x, y, RouteCorridor(q), stats)
        assertEquals(3, stats.closures)
        assertTrue(items.none { it.kind == TrafficKind.CLOSURE })
        assertEquals("速さの数に入れない", 10.0, stats.minKmh, 1e-9)

        val rt = onRoute(route, items)
        println("経路の出来事: " + rt.events.joinToString { String.format(Locale.US, "%s %.0f〜%.0f", it.kind.label, it.start, it.end) })
        assertTrue(rt.events.none { it.kind == TrafficKind.CLOSURE })
        val jams = rt.events.filter { it.kind == TrafficKind.JAM }
        assertEquals("短い抜けのある渋滞は 1 つ、1.5km 抜けた渋滞は 2 つ", 3, jams.size)
        assertEquals(19_000.0, jams[0].start, 150.0)
        assertEquals(29_000.0, jams[0].end, 150.0)
        fun cell(d: Double) = ((d - 1000.0) / 50).toInt()
        assertEquals("前後の平均", 0.09, rt.ratio[cell(25_200.0)], 1e-9)
        assertEquals((3.6 / 10.0 + 3.6 / 12.0) / 2, rt.absPace[cell(25_200.0)], 1e-9)
        assertTrue("順調な所の途中は「情報なし」のまま", rt.ratio[cell(40_250.0)].isNaN())
        assertTrue("長い抜けは「情報なし」のまま", rt.ratio[cell(46_750.0)].isNaN())
        val spans = JamModel.spans(rt, route, graph, null)
        assertEquals(3, spans.size)
        assertEquals(10_000.0, spans[0].length, 200.0)
    }

    @Test
    fun smoothStretchBetweenTwoJamsIsKept() {
        // 渋滞と渋滞の間に順調な情報があれば、つながない（情報の無い所だけを埋める）
        val (route, q) = routeAndQuery(1000.0)
        val all = listOf(
            flow(20_000.0, 22_000.0, 0.2, 20.0), flow(22_000.0, 22_600.0, 1.0, 100.0), flow(22_600.0, 24_000.0, 0.2, 20.0),
            // 混雑と渋滞の間の抜けは「混雑」
            flow(30_000.0, 31_000.0, 0.6, 60.0), flow(31_600.0, 33_000.0, 0.2, 20.0)
        )
        val (x, y) = tileOf(all[0])
        val rt = onRoute(route, TomTomTiles.parseFlow(tile(x, y, "Traffic flow", all), Z, x, y, RouteCorridor(q)))
        assertEquals(
            listOf(TrafficKind.JAM, TrafficKind.JAM, TrafficKind.SLOW, TrafficKind.JAM), rt.events.map { it.kind }
        )
        fun cell(d: Double) = ((d - 1000.0) / 50).toInt()
        assertEquals(1.0, rt.ratio[cell(22_300.0)], 1e-9)
        assertEquals(0.4, rt.ratio[cell(31_300.0)], 1e-9)
        assertTrue("渋滞の速さをそのまま当てはめない", rt.absPace[cell(31_300.0)].isNaN())
        assertEquals((rt.extraPace[cell(30_500.0)] + rt.extraPace[cell(32_000.0)]) / 2, rt.extraPace[cell(31_300.0)], 1e-9)
        assertTrue(rt.extraPace[cell(31_300.0)] > 0.0)
        assertEquals(30_600.0, rt.events[2].end, 150.0)
    }

    // ---------------------------------------------------------------- 事故・規制

    @Test
    fun incidentsAreReadOncePerKind() {
        val (route, q) = routeAndQuery(1000.0)
        val cor = RouteCorridor(q)
        val feats = listOf(
            incident(10_000.0, 12_000.0, mapOf("icon_category_0" to "jam", "description_0" to "渋滞（低速）", "magnitude_of_delay" to "minor", "average_speed_kmph" to 30.0)),
            incident(20_000.0, 21_000.0, mapOf("icon_category_0" to "roadWorks", "description_0" to "工事")),
            incident(25_000.0, 27_000.0, mapOf("icon_category_0" to "jam", "description_0" to "渋滞", "icon_category_1" to "accident", "description_1" to "多重事故")),
            incident(30_000.0, 35_000.0, mapOf("icon_category_0" to "roadClosed", "description_0" to "閉鎖")),
            incident(36_000.0, 37_000.0, mapOf("icon_category_0" to "roadClosed", "description_0" to "橋梁閉鎖")),
            incident(38_000.0, 39_000.0, mapOf("icon_category_0" to "unknown")),
            // 点の層（アイコンの位置）は読まない
            Feat(doubleArrayOf(net.sbPoint(20_500.0).lat), doubleArrayOf(net.sbPoint(20_500.0).lon), mapOf("icon_category_0" to "roadClosed"), type = 1)
        )
        val (x, y) = tileOf(feats[0])
        val bytes = tile(x, y, "Traffic incident flow", feats)
        val items = TomTomTiles.parseIncidents(bytes, Z, x, y, cor, withJams = false)
        assertEquals(
            listOf(TrafficKind.ROADWORK, TrafficKind.ACCIDENT, TrafficKind.CLOSURE, TrafficKind.CLOSURE), items.map { it.kind }
        )
        assertNull("「工事（工事）」のように重ねない", items[0].description)
        assertEquals("多重事故", items[1].description)
        assertNull(items[2].description)
        assertEquals("橋梁閉鎖", items[3].description)
        // 流れのタイルが読めなかったときは、渋滞もこちらから
        val withJams = TomTomTiles.parseIncidents(bytes, Z, x, y, cor, withJams = true)
        val jam = withJams.first { it.kind == TrafficKind.JAM }
        assertEquals(30.0, jam.speedKmh!!, 1e-9)

        val rt = onRoute(route, items)
        val closed = rt.events.first { it.kind == TrafficKind.CLOSURE }
        assertEquals(29_000.0, closed.start, 150.0)
        assertEquals(34_000.0, closed.end, 150.0)
        // 通行止めの先の到着予定（参考）を、何時間も先にしない
        assertTrue(rt.absPace[(32_000.0 / 50).toInt()].isNaN())
        assertTrue(rt.extraPace[(32_000.0 / 50).toInt()].isNaN())
        // 工事は流れの情報ではない（速さは分からない）
        assertTrue(rt.ratio[(19_500.0 / 50).toInt()].isNaN())
    }

    @Test
    fun accidentInsideAJamIsOneEvent() {
        // 2027-01-02 の東海北陸道 下り 美濃IC: 混雑 → 渋滞 → とても遅い渋滞 と区切りが続く所に、ほぼ同じ範囲の事故が 2 件載っていた。
        // v2.30.0 は、区切りごとに別の事故として 4 つ並べた
        val (route, q) = routeAndQuery(1000.0)
        val cor = RouteCorridor(q)
        val flows = listOf(
            flow(20_000.0, 20_500.0, 0.52, 50.0), flow(20_500.0, 21_500.0, 0.35, 35.0), flow(21_500.0, 22_500.0, 0.03, 5.0),
            // 隣のタイルにも入っている同じ渋滞（重なりを 2 度数えない）
            flow(21_000.0, 21_500.0, 0.35, 35.0), flow(22_000.0, 22_500.0, 0.03, 5.0)
        )
        val inc = listOf(
            incident(20_200.0, 22_300.0, mapOf("icon_category_0" to "accident", "description_0" to "事案")),
            incident(20_800.0, 22_600.0, mapOf("icon_category_0" to "accident", "description_0" to "事案")),
            incident(30_000.0, 31_000.0, mapOf("icon_category_0" to "accident", "description_0" to "多重事故"))
        )
        val (x, y) = tileOf(flows[0])
        val rt = onRoute(
            route,
            TomTomTiles.parseFlow(tile(x, y, "Traffic flow", flows), Z, x, y, cor) +
                TomTomTiles.parseIncidents(tile(x, y, "Traffic incident flow", inc), Z, x, y, cor, withJams = false)
        )
        println("経路の出来事: " + rt.events.joinToString { String.format(Locale.US, "%s %.0f〜%.0f", it.kind.label, it.start, it.end) })
        val acc = rt.events.filter { it.kind == TrafficKind.ACCIDENT }
        assertEquals("事故は 2 件（近い所の 2 つは 1 件に）", 2, acc.size)
        assertEquals(19_200.0, acc[0].start, 150.0)
        assertEquals(21_600.0, acc[0].end, 150.0)
        assertNull("「事故（事案）」とは出さない", acc[0].description)
        assertEquals("多重事故", acc[1].description)
        val jam = rt.events.filter { it.kind == TrafficKind.JAM }
        assertEquals(1, jam.size)
        assertEquals(2_000.0, jam[0].end - jam[0].start, 200.0)
        assertEquals("近い順", rt.events.map { it.start }.sorted(), rt.events.map { it.start })
    }

    // ---------------------------------------------------------------- 取得

    /** タイルの URL に、場面の線を返す（error があれば、その種類は例外） */
    private fun provider(flows: List<Feat>, incidents: List<Feat>, flowError: Int? = null, incidentError: Int? = null, calls: MutableList<String> = ArrayList()) =
        TomTomTrafficProvider(TomTomTiles("KEY") { url, headers, _ ->
            calls.add(url)
            assertEquals("KEY", headers["TomTom-Api-Key"])
            assertEquals("2", headers["TomTom-Api-Version"])
            assertTrue("キーを URL に入れない", !url.contains("KEY"))
            val m = Regex("^https://api\\.tomtom\\.com/maps/orbis/traffic/(flow|incidents)/vector/tile/11/(\\d+)/(\\d+)\\?attributes=").find(url)!!.groupValues
            val x = m[2].toInt()
            val y = m[3].toInt()
            val isFlow = m[1] == "flow"
            (if (isFlow) flowError else incidentError)?.let { throw HttpStatusException(it, "HTTP $it") }
            val own = (if (isFlow) flows else incidents).filter { tileOf(it) == x to y }
            if (own.isEmpty()) ByteArray(0) else tile(x, y, if (isFlow) "Traffic flow" else "Traffic incident flow", own)
        })

    private val sceneFlows by lazy { (1..57).map { k -> flow(k * 1000.0, k * 1000.0 + 1000.0, if (k in 20..22) 0.3 else 1.0, if (k in 20..22) 25.0 else 90.0) } }
    private val sceneIncidents by lazy { listOf(incident(40_000.0, 41_000.0, mapOf("icon_category_0" to "roadWorks", "description_0" to "工事"))) }

    @Test
    fun providerReadsBothTileKindsAlongTheRoute() {
        val (route, q) = routeAndQuery(1000.0)
        val calls = ArrayList<String>()
        val p = provider(sceneFlows, sceneIncidents, calls = calls)
        val d = p.fetch(q)
        d.notes.forEach { println("  $it") }
        assertNull(d.warning)
        val tiles = TomTomTiles.tilesFor(q, q.lengthM).size
        assertEquals("種類ごとに 1 枚ずつ", 2 * tiles, calls.size)
        val rt = onRoute(route, d.items)
        assertEquals(19_000.0, rt.events.first { it.kind == TrafficKind.JAM }.start, 150.0)
        assertEquals(22_000.0, rt.events.first { it.kind == TrafficKind.JAM }.end, 150.0)
        assertEquals(39_000.0, rt.events.first { it.kind == TrafficKind.ROADWORK }.start, 150.0)
        assertTrue("最後まで情報がある", rt.coveredAhead(0.0) > 56_000.0)
        // すぐ取り直したときは、読んだタイルを使い回す
        p.fetch(q)
        assertEquals(2 * tiles, calls.size)
    }

    @Test
    fun emptyAnswersAreNotCalledSmooth() {
        // v2.29 までの取得先は、日本では空の結果を返していた（HTTP 200）。「渋滞なし」ではなく「情報なし」とみなす
        val (route, q) = routeAndQuery(1000.0)
        val d = provider(emptyList(), emptyList()).fetch(q)
        assertEquals(0, d.items.size)
        val rt = onRoute(route, d.items)
        assertEquals(0.0, rt.coveredAhead(0.0), 1e-9)
        assertTrue(!rt.hasCoverage)
    }

    @Test
    fun oneFailingKindDoesNotStopTheOther() {
        val (_, q) = routeAndQuery(1000.0)
        // 事故・規制だけ読めない
        val calls = ArrayList<String>()
        val a = provider(sceneFlows, sceneIncidents, incidentError = 403, calls = calls).fetch(q)
        assertTrue(a.items.any { it.kind == TrafficKind.JAM })
        assertTrue(a.warning!!, a.warning!!.contains("事故・規制") && a.warning!!.contains("403"))
        assertEquals("使えないと分かったら、残りのタイルは読まない", 1, calls.count { it.contains("/incidents/") })
        // 流れだけ読めない: 事故・規制のタイルの渋滞を使う
        val jam = incident(20_000.0, 23_000.0, mapOf("icon_category_0" to "jam", "average_speed_kmph" to 20.0))
        val b = provider(sceneFlows, sceneIncidents + jam, flowError = 429).fetch(q)
        assertEquals(listOf(TrafficKind.JAM, TrafficKind.ROADWORK), b.items.map { it.kind }.sortedBy { it.ordinal })
        assertTrue(b.warning!!, b.warning!!.contains("道路の流れ") && b.warning!!.contains("429"))
        // どちらも読めない: 失敗（キーの間違いなど）
        try {
            provider(sceneFlows, sceneIncidents, flowError = 401, incidentError = 401).fetch(q)
            fail("失敗になるはず")
        } catch (e: HttpStatusException) {
            assertEquals(401, e.code)
        }
    }

    // ---------------------------------------------------------------- 経路のまわり

    @Test
    fun corridorFindsNearLinesOnly() {
        val (_, q) = routeAndQuery(1000.0)
        val c = RouteCorridor(q)
        val p = net.sbPoint(20_000.0)
        assertNotNull(c.distanceTo(p.lat, p.lon, 60.0))
        assertEquals(19_000.0, c.alongOf(p.lat, p.lon, 60.0)!!, 60.0)
        val far = net.sbPoint(20_000.0, lateral = 400.0)
        assertNull(c.distanceTo(far.lat, far.lon, 60.0))
        // 頂点が経路から離れていても、線の途中が経路に近ければ近い（経路を横切る線）
        val a = net.sbPoint(25_000.0, lateral = -500.0)
        val b = net.sbPoint(25_000.0, lateral = 500.0)
        val cross = doubleArrayOf(a.lat, b.lat) to doubleArrayOf(a.lon, b.lon)
        assertTrue(c.lineNear(cross.first, cross.second, 60.0))
        // 向きも見るときは、横切る線・反対車線は入らない
        assertTrue(!c.lineNear(cross.first, cross.second, 60.0, 60.0))
        val back = line(23_000.0, 20_000.0, nb = true)
        assertTrue(!c.lineNear(back.first, back.second, 60.0, 60.0))
        val same = line(20_000.0, 23_000.0)
        assertTrue(c.lineNear(same.first, same.second, 60.0, 60.0))
    }
}
