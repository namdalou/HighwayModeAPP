package com.example.highwaymode.core

import com.example.highwaymode.core.facility.Amenity
import com.example.highwaymode.core.facility.FacilityNameParser
import com.example.highwaymode.core.facility.FacilityType
import com.example.highwaymode.core.geo.Geo
import com.example.highwaymode.core.geo.LatLon
import com.example.highwaymode.core.graph.GraphBuilder
import com.example.highwaymode.core.graph.RoadGraph
import com.example.highwaymode.core.osm.OsmArea
import com.example.highwaymode.core.osm.OsmDataSet
import com.example.highwaymode.core.osm.OsmNode
import com.example.highwaymode.core.osm.OsmPoi
import com.example.highwaymode.core.osm.OsmTileData
import com.example.highwaymode.core.osm.OsmWay
import com.example.highwaymode.core.osm.TileId
import com.example.highwaymode.core.route.RouteAhead
import com.example.highwaymode.core.route.RouteAheadBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * SA・PA・JCT の判定（v2.24）。利用者の報告「一般道の店舗が SA になる」「JCT の所で IC が同じ名前で埋まる」への対策。
 *
 * 南北に真っすぐな上下線分離の自動車道（下り = 南行き = 東側、上り = 北行き = 西側）:
 *   3.0km  道の駅（下り線のすぐ東。ランプなし）→ 本線には出さない
 *   5.0km  名前が SA・PA でない区域「ドライブイン峠」（すぐ東。ランプなし）→ 出さない
 *   7.7km  北ケ丘SA（下り）。分岐ノードの名前は「北ヶ丘PA」、すぐ隣に名前の無い区域（給油所あり）→ 1 行にまとめ、給油所も
 *  11.7km  中SA (下り)・中SA (上り)。上りの 12.7km から出るスマート IC のランプが、中SA (下り) の区域の中を通り抜ける
 *          → 中SA (下り) を上り線に付けない
 *  16.0km  南JCT（下りだけ分岐ノードあり）。上りは 16.5km に名前の無い JCT、15.5km に名前の無い IC
 *          → 上りの JCT は「南JCT」、IC は JCT の名前を借りない（行き先の「テスト市方面」）
 *
 * 東西の対面通行の自動車道: 北側（東行きの左）に「東PA (上り)」→ 東行きだけ
 */
class RestAreaJudgeTest {

    private class Net(val lat0: Double, val lon0: Double) {
        var nextId = 1L
        val pos = HashMap<Long, LatLon>()
        val ways = ArrayList<OsmWay>()
        val junctions = ArrayList<OsmNode>()
        val areas = ArrayList<OsmArea>()
        val pois = ArrayList<OsmPoi>()

        /** s: 南へ [m]、x: 東へ [m] */
        fun pt(s: Double, x: Double): LatLon =
            LatLon(lat0 - s / Geo.metersPerDegLat(lat0), lon0 + x / Geo.metersPerDegLon(lat0))

        fun node(s: Double, x: Double): Long {
            val id = nextId++
            pos[id] = pt(s, x)
            return id
        }

        fun way(ids: List<Long>, tags: Map<String, String>) {
            val id = 1_000_000 + nextId++
            ways.add(OsmWay(id, ids.toLongArray(), DoubleArray(ids.size) { pos[ids[it]]!!.lat }, DoubleArray(ids.size) { pos[ids[it]]!!.lon }, tags))
        }

        fun ramp(from: Long, pts: List<Pair<Double, Double>>, to: Long? = null, tags: Map<String, String> = emptyMap()) {
            way(listOf(from) + pts.map { node(it.first, it.second) } + listOfNotNull(to), LINK + tags)
        }

        fun rampFrom(pts: List<Pair<Double, Double>>, to: Long) {
            way(pts.map { node(it.first, it.second) } + to, LINK)
        }

        fun junction(id: Long, name: String) {
            junctions.add(OsmNode(id, pos[id]!!.lat, pos[id]!!.lon, mapOf("highway" to "motorway_junction", "name" to name)))
        }

        fun area(key: String, s0: Double, s1: Double, x0: Double, x1: Double, tags: Map<String, String>) {
            val ring = listOf(pt(s0, x0), pt(s0, x1), pt(s1, x1), pt(s1, x0), pt(s0, x0))
            val c = pt((s0 + s1) / 2, (x0 + x1) / 2)
            areas.add(
                OsmArea(
                    key, key.drop(1).toLong(), c.lat, c.lon,
                    listOf(OsmArea.Ring(ring.map { it.lat }.toDoubleArray(), ring.map { it.lon }.toDoubleArray())), tags
                )
            )
        }

        fun poi(key: String, s: Double, x: Double, tags: Map<String, String>) {
            val p = pt(s, x)
            pois.add(OsmPoi(key, p.lat, p.lon, tags))
        }

        fun graph(): RoadGraph {
            val data = OsmDataSet.merge(listOf(OsmTileData(ways, junctions, emptyList(), areas, pois, emptyList())))
            val tiles = HashSet<TileId>()
            for (w in ways) for (i in w.lat.indices) tiles.add(TileId.of(w.lat[i], w.lon[i]))
            return GraphBuilder.build(data, tiles)
        }

        fun route(g: RoadGraph, s: Double, x: Double, bearing: Double): RouteAhead {
            val p0 = pt(s, x)
            val p = g.nearby(p0.lat, p0.lon, 30.0) { !it.attr.isLink }
                .filter { kotlin.math.abs(Geo.diffDeg(g.edges[it.edge].bearingAt(it.offset), bearing)) < 45.0 }
                .minByOrNull { it.dist }!!
            return RouteAheadBuilder().build(g, p.edge, p.offset)
        }

        companion object {
            val LINK = mapOf("highway" to "motorway_link", "oneway" to "yes")
        }
    }

    companion object {
        private lateinit var main: Net
        private lateinit var mainGraph: RoadGraph
        private lateinit var two: Net
        private lateinit var twoGraph: RoadGraph

        private const val N = 600 // 50m おき、30km

        @BeforeClass
        @JvmStatic
        fun setup() {
            main = buildMain()
            mainGraph = main.graph()
            two = buildTwoWay()
            twoGraph = two.graph()
        }

        private fun buildMain(): Net {
            val n = Net(36.5, 138.5)
            val sb = LongArray(N + 1) { n.node(it * 50.0, 12.5) }
            val nb = LongArray(N + 1) { n.node(it * 50.0, -12.5) }
            val mainTags = mapOf("highway" to "motorway", "name" to "テスト自動車道", "ref" to "E90", "oneway" to "yes")
            n.way(sb.toList(), mainTags)
            n.way(nb.reversed(), mainTags)

            // 3km: 道の駅（ランプなし）、5km: ドライブイン（ランプなし）
            n.area("w11", 2900.0, 3100.0, 25.0, 200.0, mapOf("highway" to "services", "name" to "道の駅テスト"))
            n.area("w12", 4900.0, 5100.0, 25.0, 120.0, mapOf("highway" to "rest_area", "name" to "ドライブイン峠"))

            // 7.7km: 北ケ丘SA（下り）と、隣の名前の無い区域（給油所）
            n.area("w21", 7800.0, 8200.0, 60.0, 220.0, mapOf("highway" to "services", "name" to "北ケ丘SA"))
            n.area("w22", 8250.0, 8400.0, 60.0, 220.0, mapOf("highway" to "rest_area"))
            n.poi("n22", 8325.0, 140.0, mapOf("amenity" to "fuel", "brand" to "テスト石油"))
            n.ramp(sb[154], listOf(7750.0 to 30.0, 7800.0 to 50.0, 7850.0 to 70.0, 7900.0 to 90.0, 7950.0 to 100.0))
            n.rampFrom(listOf(8150.0 to 100.0, 8200.0 to 70.0, 8300.0 to 40.0, 8400.0 to 25.0), sb[170])
            n.junction(sb[154], "北ヶ丘PA")

            // 11.7km: 中SA（上下線）と、上りのスマート IC のランプ（中SA (下り) の区域を通り抜ける）
            n.area("w31", 11800.0, 12200.0, 60.0, 220.0, mapOf("highway" to "services", "name" to "中SA (下り)"))
            n.area("w32", 11800.0, 12200.0, -220.0, -60.0, mapOf("highway" to "services", "name" to "中SA (上り)"))
            n.ramp(sb[234], listOf(11750.0 to 30.0, 11800.0 to 50.0, 11850.0 to 70.0, 11900.0 to 100.0))
            n.rampFrom(listOf(12100.0 to 100.0, 12200.0 to 60.0, 12300.0 to 30.0), sb[248])
            n.ramp(nb[246], listOf(12250.0 to -30.0, 12200.0 to -50.0, 12150.0 to -70.0, 12100.0 to -100.0))
            n.rampFrom(listOf(11900.0 to -100.0, 11800.0 to -60.0, 11700.0 to -30.0), nb[232])
            n.ramp(
                nb[254],
                listOf(12650.0 to -30.0, 12550.0 to -60.0, 12400.0 to -40.0, 12250.0 to 0.0, 12150.0 to 60.0, 12100.0 to 150.0, 12050.0 to 250.0, 12000.0 to 400.0),
                tags = mapOf("destination" to "テスト市")
            )
            n.junction(nb[254], "中スマートIC")

            // 16km: 南JCT（下りだけ分岐ノード）
            n.way(listOf(sb[320]) + (1..20).map { j -> n.node(16000.0 + 50 * j, 12.5 + j * j * 1.5) },
                mapOf("highway" to "motorway", "name" to "南支線", "ref" to "E91", "oneway" to "yes"))
            n.junction(sb[320], "南JCT")
            // 上り: 16.5km の名前の無い JCT（ランプの先が南支線）
            val branchStart = n.node(16350.0, -100.0)
            n.ramp(nb[330], listOf(16450.0 to -30.0, 16400.0 to -60.0), branchStart)
            n.way(listOf(branchStart) + (1..10).map { j -> n.node(16350.0 - 30 * j, -100.0 - 50 * j) },
                mapOf("highway" to "motorway", "name" to "南支線", "ref" to "E91", "oneway" to "yes"))
            // 上り: 15.5km の名前の無い IC（一般道へ。行き先「テスト市」）
            n.ramp(nb[310], listOf(15450.0 to -30.0, 15400.0 to -60.0, 15350.0 to -100.0, 15300.0 to -150.0), tags = mapOf("destination" to "テスト市"))
            return n
        }

        private fun buildTwoWay(): Net {
            val n = Net(37.5, 139.5)
            val road = LongArray(201) { n.node(0.0, it * 50.0) }
            n.way(road.toList(), mapOf("highway" to "motorway", "name" to "対面自動車道", "ref" to "E92", "oneway" to "no"))
            // 北側（東行きの左）に東PA (上り)
            n.area("w41", -150.0, -40.0, 4800.0, 5200.0, mapOf("highway" to "rest_area", "name" to "東PA (上り)"))
            n.ramp(road[94], listOf(-15.0 to 4750.0, -40.0 to 4800.0, -70.0 to 4850.0, -100.0 to 4900.0))
            n.rampFrom(listOf(-100.0 to 5100.0, -70.0 to 5150.0, -40.0 to 5200.0, -15.0 to 5250.0), road[106])
            return n
        }

        private fun RouteAhead.describe() = facilities.joinToString { "${it.facility.displayName}@${"%.2f".format(it.distance / 1000)}km" }
    }

    @Test
    fun compoundNamesAreSplit() {
        fun parts(raw: String) = FacilityNameParser.parseParts(raw).map { "${it.base}/${it.type}/${it.direction}" }
        assertEquals(listOf("浜松/SA/null", "浜松/SIC/null"), parts("浜松SA、スマートIC"))
        assertEquals(listOf("増穂/IC/上り", "増穂/PA/上り"), parts("増穂IC・PA（上り）"))
        assertEquals(listOf("かつらぎ西/PA/null", "かつらぎ西/IC/null"), parts("かつらぎ西PA/IC"))
        assertEquals(listOf("名和/PA/null", "道の駅大山恵みの里/null/null"), parts("名和PA;道の駅大山 恵みの里").map { it.replace(" ", "") })
        // 道の駅の名前の中の中黒は区切らない
        assertEquals(1, FacilityNameParser.parseParts("道の駅「筆柿の里・幸田」").size)
        assertEquals(FacilityType.SIC, FacilityNameParser.parse("大井川焼津藤枝スマート").type)
        // 書き方の違い
        assertEquals(FacilityNameParser.restKey("関ヶ原"), FacilityNameParser.restKey("関ケ原"))
        assertEquals(FacilityNameParser.restKey("牧之原"), FacilityNameParser.restKey("牧の原"))
        assertFalse(FacilityNameParser.restKey("足柄") == FacilityNameParser.restKey("足利"))
    }

    @Test
    fun southboundListsOnlyRealRestAreas() {
        val r = main.route(mainGraph, 1000.0, 12.5, 180.0)
        println("下り: " + r.describe())
        val rest = r.facilities.filter { it.facility.type.isRestArea }
        // 道の駅・ドライブインは本線の休憩施設にしない
        assertTrue(rest.none { it.facility.baseName.contains("道の駅") || it.facility.baseName.contains("ドライブイン") })
        // 北ケ丘: 分岐ノード（北ヶ丘PA）と区域（北ケ丘SA）を 1 行に。名前の無い区域の給油所も
        val kita = rest.filter { it.facility.restKey == FacilityNameParser.restKey("北ケ丘") }
        assertEquals(1, kita.size)
        assertEquals(6700.0, kita[0].distance, 30.0)
        assertTrue("給油所", Amenity.GAS in kita[0].facility.amenities)
        assertTrue(r.facilities.none { it.facility.baseName == "名称不明" })
        // 中SA は下り線の分岐（11.7km）
        val naka = rest.filter { it.facility.baseName == "中" }
        assertEquals(1, naka.size)
        assertEquals(10_700.0, naka[0].distance, 30.0)
        // 南JCT
        val jct = r.facilities.first { it.facility.type == FacilityType.JCT }
        assertEquals("南JCT", jct.facility.displayName)
    }

    @Test
    fun northboundDoesNotTakeOppositeAreaOrJctName() {
        val r = main.route(mainGraph, 29_000.0, -12.5, 0.0)
        println("上り: " + r.describe())
        val names = r.facilities.map { it.facility.displayName }
        // JCT（名前の無い分岐）は反対車線の南JCT の名前
        val jct = r.facilities.first { it.facility.type == FacilityType.JCT }
        assertEquals("南JCT", jct.facility.displayName)
        assertEquals(12_500.0, jct.distance, 30.0)
        // IC（名前の無い分岐）は JCT の名前を借りない
        val ic = r.facilities.first { it.facility.type == FacilityType.IC }
        assertEquals("テスト市方面", ic.facility.displayName)
        assertEquals(13_500.0, ic.distance, 30.0)
        // スマート IC のあと、中SA は上り線の分岐（12.3km）。区域を通り抜けるスマート IC のランプ（12.7km）で中SA (下り) を付けない
        val sic = r.facilities.first { it.facility.type == FacilityType.SIC }
        assertEquals("中スマートIC", sic.facility.displayName)
        assertEquals(16_300.0, sic.distance, 30.0)
        val naka = r.facilities.filter { it.facility.type.isRestArea && it.facility.baseName == "中" }
        assertEquals(1, naka.size)
        assertEquals(16_700.0, naka[0].distance, 30.0)
        // 下り線だけの SA・道の駅・店舗は出さない
        assertTrue(names.toString(), names.none { it.contains("北") || it.contains("道の駅") || it.contains("ドライブイン") })
    }

    @Test
    fun twoWayRoadRestAreaOnlyOnItsSide() {
        val east = two.route(twoGraph, 0.0, 1000.0, 90.0)
        val west = two.route(twoGraph, 0.0, 9000.0, 270.0)
        println("東行き: " + east.describe())
        println("西行き: " + west.describe())
        val pa = east.facilities.firstOrNull { it.facility.type.isRestArea }
        assertEquals("東PA", pa?.facility?.displayName)
        assertEquals(3700.0, pa!!.distance, 30.0)
        assertNull(west.facilities.firstOrNull { it.facility.type.isRestArea })
    }
}
