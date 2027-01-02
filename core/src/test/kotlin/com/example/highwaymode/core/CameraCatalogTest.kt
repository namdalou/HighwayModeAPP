package com.example.highwaymode.core

import com.example.highwaymode.core.camera.CameraAlertPlanner
import com.example.highwaymode.core.camera.CameraCatalog
import com.example.highwaymode.core.camera.CameraTags
import com.example.highwaymode.core.camera.UserCameras
import com.example.highwaymode.core.engine.FacilityView
import com.example.highwaymode.core.engine.HighwayEngine
import com.example.highwaymode.core.facility.FacilityType
import com.example.highwaymode.core.geo.Geo
import com.example.highwaymode.core.geo.LatLon
import com.example.highwaymode.core.graph.GraphBuilder
import com.example.highwaymode.core.graph.RoadGraph
import com.example.highwaymode.core.hwdb.DatasetBuilder
import com.example.highwaymode.core.hwdb.HwdbDiff
import com.example.highwaymode.core.hwdb.HwdbFile
import com.example.highwaymode.core.model.GpsFix
import com.example.highwaymode.core.osm.OsmDataSet
import com.example.highwaymode.core.osm.OsmNode
import com.example.highwaymode.core.osm.OsmTileData
import com.example.highwaymode.core.osm.OsmWay
import com.example.highwaymode.core.osm.TileId
import com.example.highwaymode.core.route.RouteAhead
import com.example.highwaymode.core.route.RouteAheadBuilder
import com.example.highwaymode.core.sim.SimParams
import com.example.highwaymode.core.sim.SimPath
import com.example.highwaymode.core.sim.SimSink
import com.example.highwaymode.core.sim.TraceSimulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * オービスのデータのまとめ方（v2.30。[CameraCatalog]）と、車線への付け方・画面と音声案内での扱い。
 * 利用者の報告「オービスがあるのに出ない・実際の位置とずれている」への対策。
 *
 * 試験の道路（s = 南へ [m]、x = 東へ [m]）:
 *  - 南北に真っすぐな「試験自動車道」。下り = 南行き = 東側（x=+8）、上り = 北行き = 西側（x=-8）。20km
 *  - 下り線の東（x=+30）に並行する一般道。地図データには入れない（番号 900）
 *  - 下り線の 10.0km から東へ出るランプ（本線と並んで 300m 進む）
 *  - 東西の対面通行の「東西道路」（s=-3000）
 */
class CameraCatalogTest {

    private val lat0 = 35.5
    private val lon0 = 138.0

    private fun pt(s: Double, x: Double) = LatLon(lat0 - s / Geo.metersPerDegLat(lat0), lon0 + x / Geo.metersPerDegLon(lat0))

    private fun way(id: Long, pts: List<Pair<Double, Double>>, tags: Map<String, String>, nodes: Map<Int, Long> = emptyMap()): OsmWay {
        val p = pts.map { pt(it.first, it.second) }
        return OsmWay(id, LongArray(p.size) { nodes[it] ?: (id * 1000 + it) }, DoubleArray(p.size) { p[it].lat }, DoubleArray(p.size) { p[it].lon }, tags)
    }

    private val motorway = mapOf("highway" to "motorway", "name" to "試験自動車道", "ref" to "E99", "oneway" to "yes")

    /** 本線の点は 100m ごと。[southNodes] = 下り線の点の番号 → ノード ID（道路の上のオービス） */
    private fun roads(southNodes: Map<Int, Long> = emptyMap(), twoWayNodes: Map<Int, Long> = emptyMap()): List<OsmWay> = listOf(
        way(1, (0..200).map { it * 100.0 to 8.0 }, motorway, southNodes),
        way(2, (200 downTo 0).map { it * 100.0 to -8.0 }, motorway),
        way(3, listOf(10_000.0 to 8.0, 10_030.0 to 12.0, 10_100.0 to 18.0, 10_300.0 to 18.0, 10_500.0 to 60.0), mapOf("highway" to "motorway_link", "oneway" to "yes"), mapOf(0 to (southNodes[100] ?: 1100L))),
        way(4, (0..20).map { -3000.0 to it * 100.0 }, mapOf("highway" to "trunk", "name" to "東西道路", "motorroad" to "yes", "oneway" to "no"), twoWayNodes)
    )

    private fun cam(id: Long, s: Double, x: Double, vararg tags: Pair<String, String>): OsmNode =
        pt(s, x).let { OsmNode(id, it.lat, it.lon, mapOf("highway" to "speed_camera") + tags) }

    private fun entry(
        id: String, s: Double, x: Double = 8.0, bearing: Double = 180.0, acc: Int = 200, semi: Boolean = false,
        road: String = "試験自動車道", method: String = "", speed: Int? = null, checked: String = "2025-08"
    ) = pt(s, x).let { CameraCatalog.Entry(id, road, "下り", "", "", semi, method, speed, it.lat, it.lon, bearing, acc, checked, "https://example.com/", "") }

    private fun refs(roads: Map<Long, Set<Long>> = emptyMap(), vararg enf: CameraCatalog.Enforcement) = CameraCatalog.Refs(roads, enf.toList())

    private fun CameraCatalog.Result.cam(id: Long) = cameras.first { it.id == id }
    private val OsmNode.bearing get() = tags[CameraTags.BEARING]?.toInt()

    // ------------------------------------------------------------------ 付ける車線

    @Test
    fun cameraOfTheRoadNextToTheHighwayIsLeftOut() {
        // 並行する一般道（x=30）の上のオービス。高速道路の下り線からは 22m
        val c = cam(50, 4000.0, 30.0)
        val r = CameraCatalog.merge(roads(), listOf(c), emptyList(), emptyList(), refs(mapOf(50L to setOf(900L))))
        assertTrue("一般道のオービスは、横の高速道路に付けない", r.cameras.isEmpty())
        // まわりの道路の情報が無いと見分けられない（v2.29 までの問題）→ 注意を出す
        val old = CameraCatalog.merge(roads(), listOf(c), emptyList(), emptyList(), null)
        assertEquals(1, old.cameras.size)
        assertTrue(old.warnings.any { "まわりの道路" in it })
        // この地図に入っている道路の上なら残る
        assertEquals(1, CameraCatalog.merge(roads(mapOf(40 to 50L)), listOf(cam(50, 4000.0, 8.0)), emptyList(), emptyList(), refs(mapOf(50L to setOf(900L, 1L)))).cameras.size)
    }

    @Test
    fun roadsideCameraBelongsToTheLaneOnItsRight() {
        val list = listOf(cam(51, 2000.0, 14.0), cam(52, 2000.0, -14.0), cam(53, 6000.0, 300.0))
        val r = CameraCatalog.merge(roads(), list, emptyList(), emptyList(), refs())
        assertEquals("下り線の左（東）の路側 → 南行き", 180, r.cam(51).bearing)
        assertEquals("上り線の左（西）の路側 → 北行き", 0, r.cam(52).bearing)
        assertTrue("道路から離れたものは入れない", r.cameras.none { it.id == 53L })
    }

    @Test
    fun directionAndRelationDecideTheLaneInTheMedian() {
        // 中央分離帯（どちらの車線からも 8m）。direction の数字は機械の向き（近づく車の方を向く）
        val n = pt(5000.0, 0.0)
        val north = pt(4800.0, 8.0)
        val south = pt(5200.0, -8.0)
        fun bearing(c: OsmNode, vararg e: CameraCatalog.Enforcement) =
            CameraCatalog.merge(roads(), listOf(c), emptyList(), emptyList(), refs(emptyMap(), *e)).cam(c.id).bearing
        assertEquals("北を向く機械 = 南行きの車", 180, bearing(cam(54, 5000.0, 0.0, "direction" to "0")))
        assertEquals(0, bearing(cam(54, 5000.0, 0.0, "direction" to "180")))
        assertEquals("リレーション（from → device）", 180, bearing(cam(54, 5000.0, 0.0), CameraCatalog.Enforcement(54, north, null, "80")))
        assertEquals("リレーション（device → to）", 180, bearing(cam(54, 5000.0, 0.0), CameraCatalog.Enforcement(54, null, south, null)))
        assertEquals(0, bearing(cam(54, 5000.0, 0.0), CameraCatalog.Enforcement(54, south, north, null)))
        val limit = CameraCatalog.merge(roads(), listOf(OsmNode(54, n.lat, n.lon, mapOf("highway" to "speed_camera"))), emptyList(), emptyList(), refs(emptyMap(), CameraCatalog.Enforcement(54, north, null, "80")))
        assertEquals("80", limit.cam(54).tags["maxspeed"])
    }

    @Test
    fun wrongDirectionOnAOneWayLaneIsIgnored() {
        // 下り線（一方通行）の上のノード。direction が逆でも、走れる向きは南だけ
        val r = CameraCatalog.merge(roads(mapOf(30 to 55L)), listOf(cam(55, 3000.0, 8.0, "direction" to "180")), emptyList(), emptyList(), refs(mapOf(55L to setOf(1L))))
        assertEquals(180, r.cam(55).bearing)
        assertTrue(r.details.any { "合わない" in it })
    }

    @Test
    fun twoWayRoadKeepsBothDirectionsUnlessKnown() {
        val on = roads(twoWayNodes = mapOf(10 to 56L))
        val both = CameraCatalog.merge(on, listOf(cam(56, -3000.0, 1000.0)), emptyList(), emptyList(), refs(mapOf(56L to setOf(4L))))
        assertNull("向きが分からない → 両方の向き", both.cam(56).bearing)
        assertEquals(2, anchors(graph(on, both.cameras), "c56").size)
        val back = CameraCatalog.merge(on, listOf(cam(56, -3000.0, 1000.0, "direction" to "backward")), emptyList(), emptyList(), refs(mapOf(56L to setOf(4L))))
        assertEquals("backward = 道路の記述と逆（西行き）", 270, back.cam(56).bearing)
        assertEquals(listOf(270), anchors(graph(on, back.cameras), "c56"))
    }

    @Test
    fun eachCameraIsAttachedToExactlyOneLane() {
        // 分岐の地点（本線とランプの両方に入るノード）・ランプと本線の間・門型の両端
        val on = roads(mapOf(100 to 57L))
        val r = CameraCatalog.merge(
            on, listOf(cam(57, 10_000.0, 8.0), cam(58, 10_200.0, 14.0)), listOf(entry("a", 15_000.0), entry("b", 10_150.0, x = 18.0, acc = 20)), emptyList(),
            refs(mapOf(57L to setOf(1L, 3L)))
        )
        val g = graph(on, r.cameras)
        for (c in r.cameras) assertEquals("車線は 1 つ: ${c.id}", listOf(180), anchors(g, "c${c.id}"))
        val e = g.edges.first { e -> g.anchors[e.id].any { it.facility.id == "c57" } }
        assertFalse("分岐の地点のものは本線に", e.attr.isLink)
    }

    // ------------------------------------------------------------------ まとめる

    @Test
    fun sameSpotRegisteredTwiceBecomesOne() {
        val r = CameraCatalog.merge(
            roads(), listOf(cam(60, 7000.0, 13.0), cam(61, 7025.0, 4.0, "maxspeed" to "80"), cam(62, 7010.0, -12.0)), emptyList(), emptyList(), refs()
        )
        assertEquals("同じ向きの 2 つは 1 つに（タグの多い方）。反対向きは別", listOf(61L, 62L), r.cameras.map { it.id })
    }

    @Test
    fun supplementIsPlacedOnTheLaneWithItsDetails() {
        val r = CameraCatalog.merge(
            roads(), emptyList(),
            listOf(entry("kan-1", 3050.0, x = 25.0, bearing = 176.0, acc = 300, semi = true, method = "LHシステム", speed = 80), entry("kan-2", 3050.0, x = 0.0, bearing = 2.0, acc = 20)),
            emptyList(), refs()
        )
        assertEquals(2, r.cameras.size)
        val a = r.cameras.first { it.tags[CameraTags.BEARING] == "180" }
        val p = pt(3050.0, 8.0)
        assertEquals("車線の上に移す", 0.0, Geo.distance(a.lat, a.lon, p.lat, p.lon), 0.5)
        assertTrue(a.id >= CameraCatalog.ID_BASE)
        assertEquals(mapOf("highway" to "speed_camera", CameraTags.BEARING to "180", CameraTags.KIND to CameraTags.SEMI, "speed_camera:type" to "LHシステム", "maxspeed" to "80", CameraTags.ACCURACY to "300", CameraTags.CHECKED to "2025-08"), a.tags)
        val b = r.cameras.first { it.id != a.id }
        assertEquals(0, b.bearing)
        assertNull("位置が確かなものには、誤差を付けない", b.tags[CameraTags.ACCURACY])
        assertEquals(1, r.semiCount)
        val g = graph(roads(), r.cameras)
        val f = g.anchors.flatMap { it }.first { it.facility.id == "c${a.id}" }.facility
        assertTrue(f.semiFixed && f.supplemented)
        assertEquals(300, f.positionErrorM)
        assertEquals("2025-08", f.checkedYm)
        assertEquals("半固定式オービス", f.displayName)
        assertEquals("半固定式", f.listName)
    }

    @Test
    fun osmPositionIsUsedWhenTheSameCameraIsRegistered() {
        val osm = listOf(cam(70, 5000.0, 13.0))
        val list = listOf(
            entry("same", 5250.0, acc = 300, semi = true, speed = 80),
            entry("next", 5600.0, acc = 300),
            entry("other-side", 5100.0, x = -8.0, bearing = 0.0, acc = 300)
        )
        val r = CameraCatalog.merge(roads(), osm, list, emptyList(), refs())
        assertEquals("誤差の中にあるものは OpenStreetMap の位置を使う。離れたもの・反対向きは別のもの", 3, r.cameras.size)
        val c = r.cam(70)
        assertEquals(CameraTags.SEMI, c.tags[CameraTags.KIND])
        assertEquals("80", c.tags["maxspeed"])
        assertEquals("2025-08", c.tags[CameraTags.CHECKED])
        assertNull("位置は確か", c.tags[CameraTags.ACCURACY])
        assertEquals(setOf(list[1].nodeId, list[2].nodeId, 70L), r.cameras.map { it.id }.toSet())
        assertTrue(r.summary.any { "204" !in it && "2 か所を追加" in it && "もあるもの 1" in it })
    }

    @Test
    fun supplementWithoutAMatchingLaneIsReported() {
        val list = listOf(entry("far", 5000.0, x = 500.0), entry("turned", 5000.0, bearing = 90.0), entry("renamed", 8000.0, road = "別の自動車道"))
        val r = CameraCatalog.merge(roads(), emptyList(), list, emptyList(), refs())
        assertEquals("車線の無いものは入れない", listOf(list[2].nodeId), r.cameras.map { it.id })
        assertEquals(2, r.warnings.count { "向きの合う車線がありません" in it })
        assertEquals("道路の名前が違えば知らせる", 1, r.warnings.count { "名前が違います" in it })
    }

    @Test
    fun correctionsRemoveAndMarkOsmCameras() {
        val fixes = CameraCatalog.parseFixes(
            "# 直し\nOSMの番号,扱い,種類,進む方位,路線,向き,キロポスト,確認年月,出典,メモ\n" +
                "80,消す,,,試験自動車道,下り,1.0,2024-06,https://example.com/a#b,撤去\n81,直す,半固定式,,試験自動車道,下り,2.0,2025-08,,\n99,消す,,,試験自動車道,上り,,,,\n"
        )
        val r = CameraCatalog.merge(roads(), listOf(cam(80, 1000.0, 13.0), cam(81, 2000.0, 13.0), cam(82, 3000.0, 13.0)), emptyList(), fixes, refs())
        assertEquals(listOf(81L, 82L), r.cameras.map { it.id })
        assertEquals(CameraTags.SEMI, r.cam(81).tags[CameraTags.KIND])
        assertEquals("2025-08", r.cam(81).tags[CameraTags.CHECKED])
        assertNull(r.cam(82).tags[CameraTags.KIND])
        assertTrue("元データから無くなった番号は知らせる", r.warnings.any { "無くなりました" in it && "[99]" in it })
    }

    @Test
    fun resultDoesNotDependOnTheOrderOfTheInput() {
        val osm = (0 until 12).map { cam(100L + it, 1000.0 * it + 500, if (it % 2 == 0) 13.0 else -13.0) } + cam(150, 530.0, 9.0)
        val list = (0 until 6).map { entry("e$it", 1200.0 * it + 700) }
        fun key(r: CameraCatalog.Result) = r.cameras.map { Triple(it.id, it.lat to it.lon, it.tags) }
        val a = CameraCatalog.merge(roads(), osm, list, emptyList(), refs())
        val b = CameraCatalog.merge(roads().reversed(), osm.reversed(), list, emptyList(), refs())
        assertEquals("毎週の比較で「変わった」と出ないように、いつも同じ結果にする", key(a), key(b))
    }

    // ------------------------------------------------------------------ 一覧の読み取り

    private val head = "番号,路線,向き,区間,キロポスト,種類,方式,制限速度,緯度,経度,進む方位,誤差,確認年月,出典,メモ\n"

    @Test
    fun listIsReadStrictly() {
        val ok = CameraCatalog.parseEntries("\uFEFF# 説明\n" + head + "a-1,東名高速道路,下り,\"A,B\",16.5,半固定式,,100,35.1,139.1,250,200,2025-08,https://example.com/x#y https://example.com/z,\"\"\"メモ\"\"\"\r\n,,,,,,,,,,,,,,\n")
        assertEquals(1, ok.size)
        assertEquals("A,B", ok[0].section)
        assertTrue("URL の # の後ろも残す", ok[0].source.startsWith("https://example.com/x#y "))
        assertEquals("\"メモ\"", ok[0].memo)
        fun fails(part: String, text: String) {
            val e = assertThrows(IllegalArgumentException::class.java) { CameraCatalog.parseEntries(text) }
            assertTrue("${e.message} に「$part」", part in e.message!!)
        }
        val row = "a-1,東名高速道路,下り,,,固定式,,,35.1,139.1,250,200,,,\n"
        fails("見出し", "番号,路線\na,b\n")
        fails("見出しの行", "# だけ\n")
        fails("3 行目", head + row + row)
        fails("種類", head + row.replace("固定式", "こてい"))
        fails("緯度", head + row.replace("35.1", "x"))
        fails("日本の範囲", head + row.replace("35.1", "139.1"))
        fails("進む方位", head + row.replace("250", "400"))
        fails("確認年月", head + row.replace("200,,", "200,2025-13,"))
        fails("確認年月", head + row.replace("200,,", "200,去年,"))
        // Excel で保存したときの形
        for (ym in listOf("2025-08", "2025/8", "2025/8/1", "2025年8月", "Aug-25")) {
            assertEquals(ym, "2025-08", CameraCatalog.parseEntries("\"# 説明, 引用符つき\",,\n" + head + row.replace("200,,", "200,$ym,"))[0].checked)
        }
        val e = assertThrows(IllegalArgumentException::class.java) { CameraCatalog.parseFixes("OSMの番号,扱い,種類,進む方位\n1,けす,,\n") }
        assertTrue("扱い" in e.message!!)
    }

    /** リポジトリの一覧（data/orbis.csv・data/orbis-osm.csv）が読めるか。毎週の地図データの作成を止めないように */
    @Test
    fun repositoryListsAreValid() {
        val dir = listOfNotNull(System.getenv("HWM_DATA_DIR"), "../data", "data").map { File(it) }.firstOrNull { File(it, "orbis.csv").isFile }
        assumeTrue("data/orbis.csv が見つからない", dir != null)
        val list = CameraCatalog.parseEntries(File(dir, "orbis.csv").readText(Charsets.UTF_8))
        val fixes = CameraCatalog.parseFixes(File(dir, "orbis-osm.csv").readText(Charsets.UTF_8))
        println("オービスの補う一覧 ${list.size} 件（半固定式 ${list.count { it.semi }}）・OpenStreetMap の直し ${fixes.size} 件")
        assertTrue(list.size >= 100)
        assertTrue("出典のない行: " + list.filter { it.source.isBlank() }.map { it.id }, list.none { it.source.isBlank() })
        assertTrue("確かめた年月のない行: " + list.filter { it.checked.isEmpty() }.map { it.id }, list.none { it.checked.isEmpty() })
        // 同じ路線・同じ向きで近すぎるもの（同じものの二重の登録）
        for ((i, a) in list.withIndex()) for (b in list.drop(i + 1)) {
            if (a.road == b.road && Geo.absDiffDeg(a.bearing, b.bearing) < 45) assertTrue("${a.id} と ${b.id} が近すぎる", Geo.distance(a.lat, a.lon, b.lat, b.lon) > 300)
        }
    }

    // ------------------------------------------------------------------ 地図データ

    @Test
    fun cameraDetailsSurviveTheMapFileAndTheNotice() {
        val dir = Files.createTempDirectory("cam").toFile()
        try {
            fun write(name: String, cams: List<OsmNode>): HwdbFile {
                val b = DatasetBuilder()
                b.add(OsmTileData(roads(), emptyList(), emptyList(), emptyList(), emptyList(), cams))
                val f = File(dir, "$name.hwdb")
                b.write(f, null, mapOf(HwdbFile.META_DATA_VERSION to name, HwdbFile.META_SEMI_CAMERAS to "1"))
                return HwdbFile.open(f)
            }
            val r = CameraCatalog.merge(roads(), listOf(cam(90, 1000.0, 13.0)), listOf(entry("x", 4000.0, semi = true, speed = 80)), emptyList(), refs())
            val old = write("20261228-0724", listOf(cam(90, 1000.0, 13.0), cam(91, 2000.0, 13.0)))
            val new = write("20270104-0317", r.cameras)
            assertEquals("2", new.meta[HwdbFile.META_CAMERAS])
            val back = OsmDataSet.merge(new.tiles.mapNotNull { new.read(it) }).cameras
            assertEquals(r.cameras.associate { it.id to it.tags }, back.mapValues { it.value.tags })
            val d = HwdbDiff.compare(old, new)
            assertFalse(d.identical)
            assertTrue(d.notice(), "オービス: 追加 1・削除 1・修正 1（いま 2 か所）" in d.notice())
            assertTrue("オービスだけの変更でも、減ったと間違えて止めない", d.dropWarnings().isEmpty())
            old.close()
            new.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ 前方の経路・画面・音声案内

    private fun graph(on: List<OsmWay>, cams: Collection<OsmNode>, hidden: Set<Long> = emptySet(), user: List<OsmNode> = emptyList()): RoadGraph {
        val tiles = HashSet<TileId>()
        for (w in on) for (i in w.lat.indices) tiles.add(TileId.of(w.lat[i], w.lon[i]))
        return GraphBuilder.build(OsmDataSet.merge(listOf(OsmTileData(on, emptyList(), emptyList(), emptyList(), emptyList(), cams.toList())), user, hidden), tiles)
    }

    /** 施設が付いた車線の進む方位 */
    private fun anchors(g: RoadGraph, id: String): List<Int> =
        g.edges.flatMap { e -> g.anchors[e.id].filter { it.facility.id == id }.map { Math.round(e.bearingAt(it.offset)).toInt() % 360 } }.sorted()

    private fun route(g: RoadGraph, s: Double): RouteAhead {
        val p0 = pt(s, 8.0)
        val p = g.nearby(p0.lat, p0.lon, 20.0) { it.wayId == 1L }.minByOrNull { it.dist }!!
        return RouteAheadBuilder().build(g, p.edge, p.offset)
    }

    private fun userCam(s: Double, bearing: Double = 180.0) = pt(s, 8.0).let { UserCameras.Entry(it.lat, it.lon, bearing, null, "登録地点").toNode() }

    @Test
    fun registeredPositionReplacesTheMapPosition() {
        val cams = CameraCatalog.merge(roads(), emptyList(), listOf(entry("x", 5000.0, acc = 300, semi = true, speed = 80), entry("y", 9000.0)), emptyList(), refs()).cameras
        fun cameras(vararg user: OsmNode) = route(graph(roads(), cams, user = user.toList()), 1000.0).facilities.filter { it.facility.type == FacilityType.CAMERA }
        assertEquals(listOf(4000.0, 8000.0), cameras().map { Math.round(it.distance / 10) * 10.0 })
        for (s in listOf(4700.0, 5350.0)) {
            val l = cameras(userCam(s))
            assertEquals("登録した位置だけになる", listOf(s - 1000, 8000.0), l.map { Math.round(it.distance / 10) * 10.0 })
            val f = l[0].facility
            assertTrue(f.userDefined && f.semiFixed)
            assertEquals("取締速度は地図データから", 80, f.maxspeedKmh)
            assertNull(f.positionErrorM)
        }
        assertEquals("離れた地点の登録では置き換えない", 3, cameras(userCam(6000.0)).size)
        assertEquals("反対向きの登録では置き換えない", listOf(4000.0, 8000.0), cameras(userCam(5100.0, 0.0)).map { Math.round(it.distance / 10) * 10.0 })
    }

    @Test
    fun hiddenCameraIsNotShown() {
        val cams = CameraCatalog.merge(roads(), listOf(cam(95, 3000.0, 13.0)), listOf(entry("x", 5000.0)), emptyList(), refs()).cameras
        val g = graph(roads(), cams, hidden = setOf(95L))
        assertTrue(anchors(g, "c95").isEmpty())
        assertEquals(1, route(g, 1000.0).facilities.count { it.facility.type == FacilityType.CAMERA })
    }

    private fun view(id: String, d: Double, error: Int? = null, semi: Boolean = false, user: Boolean = false) = FacilityView(
        id, FacilityType.CAMERA, "速度取締機", "速度取締機", d, 0L, 0.0, emptyList(), false, null, emptyList(),
        0.0, 0.0, null, null, null, false, 1.0, maxspeedKmh = 80, userDefined = user, semiFixed = semi, positionErrorM = error
    )

    @Test
    fun approximatePositionIsAnnouncedEarlier() {
        val p = CameraAlertPlanner()
        assertNull(p.update(listOf(view("c1", 1350.0, error = 300)), 80.0))
        val a = p.update(listOf(view("c1", 1290.0, error = 300, semi = true)), 80.0)!!
        assertEquals("およそ1.5キロ先、半固定式の速度取締機の設置場所です、制限速度80キロ", a.text)
        assertNull(p.update(listOf(view("c1", 900.0, error = 300)), 80.0))
        val b = p.update(listOf(view("c1", 790.0, error = 300)), 80.0)!!
        assertEquals(1, b.stage)
        assertEquals("およそ700メートル先、速度取締機です、制限速度80キロ", b.text)
        // 計算上の位置を過ぎて残っている間は、次のものを案内する
        val c = p.update(listOf(view("c1", 0.0, error = 300), view("c2", 950.0, user = true)), 80.0)!!
        assertEquals("c2", c.cameraId)
        assertEquals("1キロ先、登録地点の速度取締機です、制限速度80キロ", c.text)
    }

    /** エンジンを走らせて、おおよその位置のオービスの出方を見る */
    @Test
    fun approximateCameraStaysUntilTheEndOfItsRange() {
        val cams = CameraCatalog.merge(roads(), listOf(cam(96, 8000.0, 13.0)), listOf(entry("x", 4000.0, acc = 200)), emptyList(), refs()).cameras
        val g = graph(roads(), cams)
        val rt = route(g, 300.0)
        val sim = TraceSimulator(SimPath.fromRoute(rt, g), SimParams(), seed = 5)
        val e = HighwayEngine()
        e.setGraph(g)
        val sink = object : SimSink {
            override fun gyro(t: Long, x: Double, y: Double, z: Double) = e.onGyro(t, x, y, z)
            override fun accel(t: Long, x: Double, y: Double, z: Double) = e.onAccel(t, x, y, z)
            override fun gravity(t: Long, x: Double, y: Double, z: Double) = e.onGravity(t, x, y, z)
            override fun rotation(t: Long, r: DoubleArray, fieldUt: Double, expectedUt: Double) = e.onRotationMatrix(t, r, fieldUt, expectedUt)
            override fun gps(fix: GpsFix) = e.onGps(fix)
            override fun vehicleSpeed(t: Long, rawMs: Double) = e.onVehicleSpeed(t, rawMs, null)
            override fun vehicleGyro(t: Long, x: Double, y: Double, z: Double) = e.onVehicleGyro(t, x, y, z)
        }
        val id = "c" + cams.first { it.id >= CameraCatalog.ID_BASE }.id
        var around = Double.NaN to Double.NaN
        var exactGone = Double.NaN
        while (sim.advance(0.25, sink) && sim.s < 9000) {
            val s = e.onTick(sim.t, sim.wallMs())
            val at = sim.s + 300.0
            if (at < 2000) continue
            val first = s.cameras.firstOrNull()
            if (first?.id == id && first.aroundHere) around = (if (around.first.isNaN()) at else around.first) to at
            if (s.cameras.any { it.id == "c96" }) exactGone = at
            if (at in 2500.0..3700.0) {
                assertEquals(id, first?.id)
                assertFalse(first!!.aroundHere)
                assertEquals(4000.0 - at, first.distanceM, 80.0)
            }
        }
        assertTrue("計算上の位置の 200m 手前から: ${around.first}", around.first in 3720.0..3880.0)
        assertTrue("200m 先まで残る: ${around.second}", around.second in 4120.0..4290.0)
        assertTrue("位置の確かなものは、過ぎたら消える: $exactGone", exactGone in 7920.0..8080.0)
        assertNotNull(e.snapshot)
    }
}
