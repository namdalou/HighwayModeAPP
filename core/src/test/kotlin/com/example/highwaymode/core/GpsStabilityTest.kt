package com.example.highwaymode.core

import com.example.highwaymode.core.engine.GpsReception
import com.example.highwaymode.core.engine.HighwayEngine
import com.example.highwaymode.core.engine.HighwaySnapshot
import com.example.highwaymode.core.graph.RoadGraph
import com.example.highwaymode.core.model.GpsFix
import com.example.highwaymode.core.route.RouteAheadBuilder
import com.example.highwaymode.core.sim.SimParams
import com.example.highwaymode.core.sim.SimPath
import com.example.highwaymode.core.sim.SimSink
import com.example.highwaymode.core.sim.TraceSimulator
import com.example.highwaymode.core.speed.SpeedFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * GPS と推測航法が細かく入れ替わらないこと・速度の出どころが安定していること（v2.24）。
 * 利用者の報告: 開けた場所でも「GPS」と「推測航法」が 1 秒ごとに入れ替わる。
 * 原因は、測位が受信機で測られてから届くまでの遅れ（端末によって 1 秒以上）と、
 * 「測った時刻から 2.2 秒」で推測航法に入れていたこと。
 */
class GpsStabilityTest {

    companion object {
        lateinit var net: TestNetwork
        lateinit var graph: RoadGraph

        @BeforeClass
        @JvmStatic
        fun setup() {
            net = TestNetwork().build()
            graph = net.graph()
        }

        private const val S = 1_000_000_000L
    }

    private open class EngineSink(val e: HighwayEngine) : SimSink {
        override fun gyro(t: Long, x: Double, y: Double, z: Double) = e.onGyro(t, x, y, z)
        override fun accel(t: Long, x: Double, y: Double, z: Double) = e.onAccel(t, x, y, z)
        override fun gravity(t: Long, x: Double, y: Double, z: Double) = e.onGravity(t, x, y, z)
        override fun rotation(t: Long, r: DoubleArray, fieldUt: Double, expectedUt: Double) = e.onRotationMatrix(t, r, fieldUt, expectedUt)
        override fun gps(fix: GpsFix) = e.onGps(fix)
        override fun vehicleSpeed(t: Long, rawMs: Double) = e.onVehicleSpeed(t, rawMs, null)
        override fun vehicleGyro(t: Long, x: Double, y: Double, z: Double) = e.onVehicleGyro(t, x, y, z)
    }

    private fun fix(meas: Long, received: Long, vehicle: Boolean = false, acc: Double = 5.0) = GpsFix(
        meas, 0L, 35.0, 137.0, acc, 25.0, 0.3, 90.0, 1.0, receivedNanos = received, fromVehicle = vehicle
    )

    @Test
    fun receptionCountsByArrivalTime() {
        val g = GpsReception()
        val rnd = Random(3)
        var t = 10 * S
        var lostTicks = 0
        // 毎秒の測位・遅れ 1.4 秒 ± 0.4 秒（v2.23 までは、届く直前に「測ってから 2.2 秒」を超えて推測航法に入っていた）
        var nextMeas = t
        val pending = ArrayList<GpsFix>()
        val end = t + 120 * S
        while (t < end) {
            if (t >= nextMeas) {
                val lag = ((1.4 + 0.4 * (2 * rnd.nextDouble() - 1)) * 1e9).toLong()
                pending += fix(nextMeas, nextMeas + lag)
                nextMeas += S
            }
            pending.removeAll { f -> (f.receivedNanos <= t).also { if (it) g.onFix(f, true) } }
            if (g.update(t, false)) lostTicks++
            t += 250_000_000L
        }
        assertEquals("毎秒届いていれば途切れない", 0, lostTicks)
        assertEquals(1.4, g.latencySec, 0.15)
        assertEquals(2.6, g.timeoutSec, 0.05)
        // 届かなくなったら、最後に届いてから 2.6 秒で途切れる
        val lastArrival = g.lastGoodArrival
        var lostAt = Long.MIN_VALUE
        while (lostAt == Long.MIN_VALUE) {
            if (g.update(t, false)) lostAt = t
            t += 250_000_000L
        }
        val wait = (lostAt - lastArrival) * 1e-9
        assertTrue("途切れの判定 2.6〜2.9 秒（$wait）", wait in 2.6..2.9)
        assertFalse(g.fresh(lostAt))
        // 処理が詰まって遅れた回は入らない
        val g2 = GpsReception()
        g2.onFix(fix(0, S), true)
        assertFalse(g2.update(5 * S, stalled = true))
        assertEquals(1, g2.stallSkips)
        assertTrue(g2.update(5 * S + 250_000_000L, stalled = false))
        // 良い測位が 1 回届けば戻る。誤差の大きい測位では戻らない
        g2.onFix(fix(6 * S, 6 * S, acc = 80.0), false)
        assertTrue(g2.lost)
        g2.onFix(fix(7 * S, 7 * S), true)
        assertFalse(g2.lost)
        // 車の GPS: スマホの測位が途切れている間だけ使う
        assertFalse(g2.phoneStale(8 * S))
        assertTrue(g2.phoneStale(10 * S))
        g2.onFix(fix(10 * S, 10 * S, vehicle = true), true)
        assertTrue("車の測位ではスマホの途切れは戻らない", g2.phoneStale(10 * S + 1))
        assertFalse(g2.lost)
    }

    @Test
    fun speedFilterComparesDelayedGpsSpeedAtMeasurementTime() {
        // 20 → 32 m/s を 1 m/s² で加速。加速度センサー 50Hz（雑音つき）、GPS の速度は毎秒・1.2 秒遅れ
        fun run(compensate: Boolean): Double {
            val f = SpeedFilter()
            val rnd = Random(5)
            var t = 0L
            var v = 20.0
            var maxErr = 0.0
            var nextGps = S
            val pending = ArrayList<Pair<Long, Double>>() // 測った時刻・速度
            val hist = ArrayList<Pair<Long, Double>>()
            f.updateSpeed(v, 0.3)
            while (t < 40 * S) {
                t += 20_000_000L
                val a = if (t in 5 * S..17 * S) 1.0 else 0.0
                v += a * 0.02
                hist += t to v
                f.predict(a + 0.05 * rnd.nextDouble(-1.0, 1.0), t)
                if (t >= nextGps) {
                    pending += t to v + 0.2 * rnd.nextDouble(-1.0, 1.0)
                    nextGps += S
                }
                while (pending.isNotEmpty() && pending[0].first + 1_200_000_000L <= t) {
                    val (mt, z) = pending.removeAt(0)
                    if (compensate) f.updateSpeed(z, 0.3, measuredAt = mt) else f.updateSpeed(z, 0.3)
                }
                if (t > 3 * S) maxErr = max(maxErr, abs(f.v - v))
            }
            return maxErr
        }
        val old = run(false)
        val now = run(true)
        println("加速中の速度の最大誤差: 遅れを補わない %.2f m/s → 補う %.2f m/s".format(old, now))
        assertTrue("遅れを補うと誤差が半分以下（$old → $now）", now < old * 0.5)
        assertTrue("誤差 0.4 m/s 未満", now < 0.4)
    }

    private class DriveStats(
        val engine: HighwayEngine,
        /** トンネルの外（出口から 8 秒以上）で GPS が途切れたと判定した tick 数・推測航法の表示に変わった回数 */
        val openLostTicks: Int,
        val openDrShownChanges: Int,
        /** トンネル内（入ってから 6 秒以上）で推測航法を表示していた割合 */
        val tunnelDrShare: Double,
        /** 速度の出どころの表示が変わった回数（最初の 30 秒を除く） */
        val sourceChanges: Int,
        val sources: Map<String, Int>,
        /** トンネルの外の速度の誤差 RMS [km/h] */
        val speedRmsKmh: Double,
        val snapshots: Int,
        /** 比較: v2.23 までの決め方（測った時刻から 2.2 秒）なら途切れとみなした tick 数（トンネルの外） */
        val oldRuleLostTicks: Int
    )

    private fun drive(params: SimParams, seed: Int = 7, sinkOf: (HighwayEngine, TraceSimulator) -> SimSink = { e, _ -> EngineSink(e) }): DriveStats {
        val p0 = net.sbPoint(500.0)
        val start = graph.nearby(p0.lat, p0.lon, 20.0) { it.wayId in net.sbWayIds }.first()
        val route = RouteAheadBuilder().build(graph, start.edge, start.offset)
        val path = SimPath.fromRoute(route, graph)
        val sim = TraceSimulator(path, params, seed = seed)
        val engine = HighwayEngine()
        engine.setGraph(graph)
        val sink = sinkOf(engine, sim)
        val t0 = sim.t
        var lastTunnelT = -1e9
        var openLost = 0
        var drChanges = 0
        var lastDr = false
        var tunnelTicks = 0
        var tunnelDr = 0
        var enteredTunnelT = Double.NaN
        var lastSnap: HighwaySnapshot? = null
        var lastSource: String? = null
        var sourceChanges = 0
        val sources = HashMap<String, Int>()
        var sq = 0.0
        var n = 0
        var snaps = 0
        var oldLost = 0
        var lastGoodMeas = Long.MIN_VALUE
        while (sim.advance(0.25, sink)) {
            val snap = engine.onTick(sim.t, sim.wallMs())
            engine.lastFix?.let { if (it.accuracyM <= 50.0) lastGoodMeas = max(lastGoodMeas, it.timeNanos) }
            val tSec = (sim.t - t0) * 1e-9
            if (sim.inTunnel) {
                if (enteredTunnelT.isNaN()) enteredTunnelT = tSec
                lastTunnelT = tSec
            } else {
                enteredTunnelT = Double.NaN
            }
            if (tSec < 15) continue
            val open = !sim.inTunnel && tSec - lastTunnelT > 8.0
            if (open && engine.gpsReception.lost) openLost++
            if (open && lastGoodMeas != Long.MIN_VALUE && sim.t - lastGoodMeas > 2_200_000_000L) oldLost++
            if (snap !== lastSnap) {
                lastSnap = snap
                snaps++
                if (open && snap.deadReckoning != lastDr && snap.deadReckoning) drChanges++
                lastDr = snap.deadReckoning
                if (sim.inTunnel && tSec - enteredTunnelT > 6.0) {
                    tunnelTicks++
                    if (snap.deadReckoning) tunnelDr++
                }
                if (tSec > 30) {
                    sources[snap.speedSource] = (sources[snap.speedSource] ?: 0) + 1
                    if (lastSource != null && snap.speedSource != lastSource) sourceChanges++
                    lastSource = snap.speedSource
                }
                val sp = snap.speedKmh
                if (open && sp != null) {
                    val err = sp - sim.v * 3.6
                    sq += err * err
                    n++
                }
            }
        }
        return DriveStats(
            engine, openLost, drChanges, if (tunnelTicks == 0) Double.NaN else tunnelDr.toDouble() / tunnelTicks,
            sourceChanges, sources, sqrt(sq / max(1, n)), snaps, oldLost
        )
    }

    @Test
    fun delayedGpsDoesNotToggleDeadReckoning() {
        // 測位の遅れ 1.3 秒 ± 0.45 秒（v2.23 までは毎秒のように推測航法に出入りした）
        val st = drive(SimParams(driverRatio = 1.08, initialSpeedKmh = 95.0, gpsLatencySec = 1.3, gpsLatencyJitterSec = 0.45))
        val g = st.engine.gpsReception
        println(
            "遅れ 1.3±0.45 秒: 開けた場所で途切れ判定 %d tick・推測航法の表示 %d 回・トンネル内の推測航法の表示 %.1f%%・速度の誤差 %.2f km/h・遅れの推定 %.2f 秒・推測航法に入った回数 %d"
                .format(st.openLostTicks, st.openDrShownChanges, st.tunnelDrShare * 100, st.speedRmsKmh, g.latencySec, g.lostCount) +
                "（v2.23 までの決め方なら途切れ判定 ${st.oldRuleLostTicks} tick）"
        )
        assertTrue("この条件は v2.23 までの決め方では途切れとみなされていた", st.oldRuleLostTicks > 100)
        assertEquals("開けた場所では途切れない", 0, st.openLostTicks)
        assertEquals("開けた場所では推測航法を表示しない", 0, st.openDrShownChanges)
        assertTrue("トンネルの中では推測航法（${st.tunnelDrShare}）", st.tunnelDrShare > 0.95)
        assertTrue("速度の誤差 < 2 km/h（${st.speedRmsKmh}）", st.speedRmsKmh < 2.0)
        // 出どころが変わるのはトンネルの出入り（GPS → 推定 → GPS）だけ
        assertTrue("出どころの切り替わり ${st.sourceChanges} 回（${st.sources}）", st.sourceChanges <= 2)
    }

    @Test
    fun vehicleSpeedArrivingAboutOncePerSecondStaysTheSource() {
        // 車速信号が約 1 秒ごと（± 0.4 秒）に届く車。v2.23 までは 1.5 秒で途切れとみなし、「車速信号」と「GPS」が入れ替わった
        val st = drive(
            SimParams(
                driverRatio = 1.08, initialSpeedKmh = 95.0, vehicleSpeedHz = 1.0, vehicleSpeedJitterSec = 0.4,
                vehicleSpeedScale = 1.03, gpsLatencySec = 0.8, gpsLatencyJitterSec = 0.3
            )
        )
        println("車速信号 1Hz±0.4 秒: 出どころ ${st.sources}・切り替わり ${st.sourceChanges} 回・速度の誤差 %.2f km/h・倍率 %.4f".format(st.speedRmsKmh, st.engine.vehicle.scale))
        assertEquals("出どころは車速信号のまま", setOf("車速信号"), st.sources.keys)
        assertEquals(0, st.sourceChanges)
        assertEquals("開けた場所では途切れない", 0, st.openLostTicks)
        assertTrue("速度の誤差 < 2 km/h（${st.speedRmsKmh}）", st.speedRmsKmh < 2.0)
    }

    @Test
    fun vehicleGpsIsUsedContinuouslyWhilePhoneGpsIsOut() {
        // 8〜18km の間、スマホの GPS が止まり、車の GPS（Android Auto）だけが届く。
        // v2.23 までは車の GPS を 3 回に 1 回しか使わず、その合間に推測航法に入っていた
        var phoneOut = 0
        var vehicleUsed = 0
        var drDuring = 0
        var lostDuring = 0
        var ticksDuring = 0
        val st = drive(SimParams(driverRatio = 1.08, initialSpeedKmh = 95.0, gpsLatencySec = 0.6, gpsLatencyJitterSec = 0.2)) { e, sim ->
            object : EngineSink(e) {
                override fun gps(fix: GpsFix) {
                    if (sim.s in 8_000.0..18_000.0) {
                        phoneOut++
                        // 車の GPS は測った時刻が分からないことがある（受け取った時刻を使う）
                        val car = GpsFix(
                            fix.receivedNanos, fix.wallTimeMs, fix.lat, fix.lon, 8.0, fix.speedMs, 0.5, fix.bearingDeg, 3.0,
                            receivedNanos = fix.receivedNanos, fromVehicle = true
                        )
                        val before = e.gpsReception.vehicleFixes
                        e.onVehicleLocation(car)
                        if (e.gpsReception.vehicleFixes > before) vehicleUsed++
                    } else {
                        e.onGps(fix)
                    }
                    if (sim.s in 9_000.0..18_000.0) {
                        ticksDuring++
                        if (e.snapshot.deadReckoning) drDuring++
                        if (e.gpsReception.lost) lostDuring++
                    }
                }
            }
        }
        println("車の GPS: 届いた ${phoneOut}・使った ${vehicleUsed}・その間の推測航法の表示 ${drDuring}・途切れ判定 ${lostDuring}（${ticksDuring} 回中）")
        assertTrue("車の GPS をほぼ毎回使う", vehicleUsed >= phoneOut - 4)
        assertEquals("車の GPS の間は推測航法を表示しない", 0, drDuring)
        assertEquals(0, lostDuring)
        assertTrue(st.snapshots > 100)
    }
}
