package com.example.highwaymode.core

import com.example.highwaymode.core.engine.EngineStatus
import com.example.highwaymode.core.engine.FacilityView
import com.example.highwaymode.core.engine.HighwayEngine
import com.example.highwaymode.core.facility.FacilityType
import com.example.highwaymode.core.model.GpsFix
import com.example.highwaymode.core.route.NavFollow
import com.example.highwaymode.core.route.RouteAheadBuilder
import com.example.highwaymode.core.sim.SimParams
import com.example.highwaymode.core.sim.SimPath
import com.example.highwaymode.core.sim.SimSink
import com.example.highwaymode.core.sim.TraceSimulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * カーナビの案内地点を過ぎて、次の案内の通知が来るまでの帯（v2.24。利用者の報告: 数 km の直進の間「案内中」とだけ出た）。
 * 高速道路では次の JCT・出口のある IC までの道のりで「○○ まで道なり」、それ以外は「道なりに進む」。
 */
class NavFollowTest {

    @Test
    fun headingSteps() {
        // 出発のときの方角の案内（どこまで進むかは通知に無い）
        for (t in listOf("東に進む", "国道1号 を 北西に進む", "南へ進みます", "Head east")) assertTrue(t, NavFollow.isHeadingStep(t))
        // 曲がる・分かれる・降りる案内は方角の案内ではない
        for (t in listOf("右折", "東京方面に進む", "テスト南IC で 降りる", "中央JCT で 左方向", "道なりに進む")) {
            assertFalse(t, NavFollow.isHeadingStep(t))
        }
    }

    private fun fv(id: String, type: FacilityType, dist: Double, noExit: Boolean = false) = FacilityView(
        id = id, type = type, name = id, displayName = id + type.badge, distanceM = dist, etaEpochMs = 0L, travelSec = dist / 25.0,
        amenities = emptyList(), etcOnly = false, etcReason = null, pois = emptyList(), lat = 35.0, lon = 137.0,
        exitRef = null, destination = null, directionNote = null, typeInferred = false, flowBefore = 1.0, noExit = noExit
    )

    @Test
    fun nextPointSkipsRestAreasNoExitAndPassingPoint() {
        val list = listOf(
            fv("通過中", FacilityType.IC, 60.0),
            fv("休憩", FacilityType.SA, 2_000.0),
            fv("料金所", FacilityType.TB, 3_000.0),
            fv("ハーフ", FacilityType.IC, 4_000.0, noExit = true),
            fv("分岐", FacilityType.JCT, 9_000.0),
            fv("出口", FacilityType.IC, 12_000.0)
        )
        assertEquals("分岐", NavFollow.nextPoint(list)?.id)
        // スマート IC も出口
        assertEquals("小", NavFollow.nextPoint(listOf(fv("小", FacilityType.SIC, 800.0), fv("分岐", FacilityType.JCT, 9_000.0)))?.id)
        // 遠すぎる施設は目安にしない
        assertNull(NavFollow.nextPoint(listOf(fv("遠い", FacilityType.JCT, 150_000.0))))
        assertNull(NavFollow.nextPoint(emptyList()))
    }

    @Test
    fun offHighwayFollowText() {
        val b = NavFollow.banner(null, "20:56 着")
        assertEquals("道なりに進む・20:56 着", b.text)
        assertNull(b.distanceM)
        assertEquals("道なりに進む", NavFollow.banner(null, null).text)
        // 案内が進んだのに通知が届いていないと分かっているとき（v2.29）: 道なりとは言わない
        val w = NavFollow.banner(null, "20:56 着", trusted = false, app = "Google マップ")
        assertEquals("次の案内を待っています", w.text)
        assertEquals("20:56 着・Google マップを開くと更新", w.sub)
        assertEquals("Google マップを開くと更新", NavFollow.banner(null, null, trusted = false, app = "Google マップ").sub)
    }

    private class Sink(val e: HighwayEngine) : SimSink {
        override fun gyro(t: Long, x: Double, y: Double, z: Double) = e.onGyro(t, x, y, z)
        override fun accel(t: Long, x: Double, y: Double, z: Double) = e.onAccel(t, x, y, z)
        override fun gravity(t: Long, x: Double, y: Double, z: Double) = e.onGravity(t, x, y, z)
        override fun rotation(t: Long, r: DoubleArray, fieldUt: Double, expectedUt: Double) = e.onRotationMatrix(t, r, fieldUt, expectedUt)
        override fun gps(fix: GpsFix) = e.onGps(fix)
        override fun vehicleSpeed(t: Long, rawMs: Double) = e.onVehicleSpeed(t, rawMs, null)
        override fun vehicleGyro(t: Long, x: Double, y: Double, z: Double) = e.onVehicleGyro(t, x, y, z)
    }

    /** 合成した道路網を南下: 10km 北IC → 20km SA → 30km 中央JCT。帯は次の分かれ道までの道のりを出し、過ぎたら次へ替わる */
    @Test
    fun highwayFollowsNextJunctionOrExit() {
        val net = TestNetwork().build()
        val graph = net.graph()
        val p = net.sbPoint(500.0)
        val m = graph.nearby(p.lat, p.lon, 20.0) { it.wayId in net.sbWayIds }.first()
        val route = RouteAheadBuilder().build(graph, m.edge, m.offset)
        val sim = TraceSimulator(SimPath.fromRoute(route, graph), SimParams(driverRatio = 1.0, initialSpeedKmh = 95.0), seed = 7)
        val e = HighwayEngine()
        e.setGraph(graph)
        val sink = Sink(e)
        var before: NavFollow.Banner? = null
        var beforeSnap: com.example.highwaymode.core.engine.HighwaySnapshot? = null
        var beforeS = 0.0
        var after: NavFollow.Banner? = null
        var afterS = 0.0
        while (sim.advance(0.25, sink) && sim.s < 16_000.0) {
            val snap = e.onTick(sim.t, sim.wallMs())
            if (snap.status != EngineStatus.ON_HIGHWAY) continue
            if (before == null && sim.s > 5_000.0) {
                before = NavFollow.banner(snap, "20:56 着")
                beforeSnap = snap
                beforeS = sim.s
            }
            if (sim.s > 13_000.0) {
                after = NavFollow.banner(snap, "20:56 着")
                afterS = sim.s
                break
            }
        }
        assertNotNull("5km で高速道路を走行中", before)
        assertNotNull("13km で高速道路を走行中", after)
        println("道なりの帯: ${before!!.text} ${before.distanceM}m（${beforeS.toInt()}m 地点）→ ${after!!.text} ${after.distanceM}m（${afterS.toInt()}m 地点）")
        assertEquals("テスト北IC まで道なり", before.text)
        assertTrue("北IC までの道のり", abs(before.distanceM!! - (10_000.0 - beforeS)) < 600.0)
        // 案内が届いていないと分かっているときは、地図からの事実だけ
        assertEquals("この先 テスト北IC", NavFollow.banner(beforeSnap, "20:56 着", trusted = false, app = "Google マップ").text)
        // 北IC を過ぎたら、SA は飛ばして 30km の JCT
        assertEquals("中央JCT まで道なり", after.text)
        assertTrue("JCT までの道のり", abs(after.distanceM!! - (30_000.0 - afterS)) < 800.0)
    }
}
