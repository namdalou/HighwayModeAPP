package com.example.highwaymode.core

import com.example.highwaymode.core.dual.Box
import com.example.highwaymode.core.dual.DualFrame
import com.example.highwaymode.core.dual.DualGeometry
import com.example.highwaymode.core.dual.DualLayout
import com.example.highwaymode.core.dual.HighwayPresence
import com.example.highwaymode.core.dual.PanelForm
import com.example.highwaymode.core.engine.EngineStatus
import com.example.highwaymode.core.engine.HighwayEngine
import com.example.highwaymode.core.geo.Geo
import com.example.highwaymode.core.model.GpsFix
import com.example.highwaymode.core.route.RouteAheadBuilder
import com.example.highwaymode.core.sim.SimParams
import com.example.highwaymode.core.sim.SimPath
import com.example.highwaymode.core.sim.SimSink
import com.example.highwaymode.core.sim.TraceSimulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spectrum との 2 画面表示: 自動切替の判定（HighwayPresence）と画面の区画割り（DualGeometry）。
 */
class DualModeTest {

    // ================================================================== 自動切替の判定

    /** 状態の並び（秒ごと）を流して、切り替わった時刻を返す */
    private fun run(p: HighwayPresence, seq: List<Pair<EngineStatus, Int>>, step: Double = 1.0): List<Pair<Double, Boolean>> {
        val out = ArrayList<Pair<Double, Boolean>>()
        var t = 0.0
        for ((st, sec) in seq) {
            val n = (sec / step).toInt()
            repeat(n) {
                if (p.update(st, t)) out.add(t to p.active)
                t += step
            }
        }
        return out
    }

    @Test
    fun presence_entersAfter5s_exitsAfter15s() {
        val p = HighwayPresence()
        val ch = run(p, listOf(EngineStatus.OFF_HIGHWAY to 10, EngineStatus.ON_HIGHWAY to 60, EngineStatus.OFF_HIGHWAY to 30))
        assertEquals(2, ch.size)
        assertEquals(15.0, ch[0].first, 0.01)      // 10 秒目から高速上 → 5 秒後
        assertTrue(ch[0].second)
        assertEquals(85.0, ch[1].first, 0.01)      // 70 秒目から高速外 → 15 秒後
        assertFalse(ch[1].second)
    }

    @Test
    fun presence_exitDelayFromSettings() {
        // 設定「音楽に戻るまで: 1 分」
        val p = HighwayPresence(exitSec = 60.0)
        val ch = run(p, listOf(EngineStatus.ON_HIGHWAY to 30, EngineStatus.OFF_HIGHWAY to 90))
        assertEquals(2, ch.size)
        assertEquals(90.0, ch[1].first, 0.01)      // 30 秒目から高速外 → 60 秒後
        // 高速道路の外にいる途中で 15 秒 → 30 秒に変えても、それまでの経過は数えたまま
        val q = HighwayPresence()
        run(q, listOf(EngineStatus.ON_HIGHWAY to 20, EngineStatus.OFF_HIGHWAY to 10))
        q.exitSec = 30.0
        var t = 30.0
        var leftAt = Double.NaN
        while (t < 80.0 && leftAt.isNaN()) {
            if (q.update(EngineStatus.OFF_HIGHWAY, t)) leftAt = t
            t += 1.0
        }
        assertEquals(50.0, leftAt, 0.01)           // 20 秒目に外れてから 30 秒
        assertFalse(q.active)
    }

    @Test
    fun presence_ignoresShortMatchesAndShortExits() {
        val p = HighwayPresence()
        // 高架下の一般道で 3 秒だけ高速道路に当てはまった → 入らない
        assertTrue(run(p, listOf(EngineStatus.OFF_HIGHWAY to 5, EngineStatus.ON_HIGHWAY to 3, EngineStatus.OFF_HIGHWAY to 20)).isEmpty())
        // 高速上 → ランプ・料金所で 10 秒だけ外れる → 戻る（切り替わらない）
        val p2 = HighwayPresence()
        val ch2 = run(p2, listOf(EngineStatus.ON_HIGHWAY to 20, EngineStatus.OFF_HIGHWAY to 10, EngineStatus.ON_HIGHWAY to 30))
        assertEquals(1, ch2.size)
        assertTrue(p2.active)
        // 高速外が続く途中で 1 秒だけ当てはまっても、外にいた時間は通算する（側道を並走したとき）
        val p3 = HighwayPresence()
        val ch3 = run(p3, listOf(EngineStatus.ON_HIGHWAY to 20, EngineStatus.OFF_HIGHWAY to 10, EngineStatus.ON_HIGHWAY to 1, EngineStatus.OFF_HIGHWAY to 10))
        assertEquals(2, ch3.size)
        assertEquals(35.0, ch3[1].first, 0.01)     // 20 秒目に外れてから 15 秒
        assertFalse(p3.active)
    }

    @Test
    fun presence_restStopGeneralRoadAndUnknown() {
        // SA/PA で停車中は対象エリア内のまま
        val p = HighwayPresence()
        run(p, listOf(EngineStatus.ON_HIGHWAY to 30, EngineStatus.REST_STOP to 600))
        assertTrue(p.active)
        // 一般道モードは即座に対象外
        assertTrue(p.update(EngineStatus.GENERAL_ROAD_MODE, 1000.0))
        assertFalse(p.active)
        // 測位待ち・読み込み中は 60 秒までは保つ
        val q = HighwayPresence()
        run(q, listOf(EngineStatus.ON_HIGHWAY to 30, EngineStatus.LOADING_MAP to 59))
        assertTrue(q.active)
        q.update(EngineStatus.LOADING_MAP, 30.0 + 60.0)
        assertFalse(q.active)
        // 測位待ちの間は入らない
        val w = HighwayPresence()
        assertTrue(run(w, listOf(EngineStatus.WAITING_GPS to 120)).isEmpty())
    }

    // ================================================================== 実際のエンジンでの判定（走行シミュレーション）

    private class Sink(val e: HighwayEngine) : SimSink {
        override fun gyro(t: Long, x: Double, y: Double, z: Double) = e.onGyro(t, x, y, z)
        override fun accel(t: Long, x: Double, y: Double, z: Double) = e.onAccel(t, x, y, z)
        override fun gravity(t: Long, x: Double, y: Double, z: Double) = e.onGravity(t, x, y, z)
        override fun rotation(t: Long, r: DoubleArray, fieldUt: Double, expectedUt: Double) = e.onRotationMatrix(t, r, fieldUt, expectedUt)
        override fun gps(fix: GpsFix) = e.onGps(fix)
        override fun vehicleSpeed(t: Long, rawMs: Double) = e.onVehicleSpeed(t, rawMs, null)
        override fun vehicleGyro(t: Long, x: Double, y: Double, z: Double) = e.onVehicleGyro(t, x, y, z)
    }

    @Test
    fun presence_withEngine_staysOnThroughTunnelAndJunction_thenLeavesAfterExit() {
        val net = TestNetwork().build()
        val graph = net.graph()
        val p0 = net.sbPoint(500.0)
        val start = graph.nearby(p0.lat, p0.lon, 20.0) { it.wayId in net.sbWayIds }.first()
        val route = RouteAheadBuilder().build(graph, start.edge, start.offset)
        val sim = TraceSimulator(SimPath.fromRoute(route, graph), SimParams(driverRatio = 1.05, initialSpeedKmh = 95.0), seed = 3)
        val e = HighwayEngine()
        e.setGraph(graph)
        val sink = Sink(e)
        val presence = HighwayPresence()
        val t0 = sim.t
        var firstOn = Double.NaN
        var activatedAt = Double.NaN
        var deactivations = 0
        var tunnelTicks = 0
        // 下り 0.5km → 47km（JCT 30km・トンネル 35〜40km・スマートIC 45km を通過）
        while (sim.advance(0.25, sink) && sim.s < 46_500.0) {
            val snap = e.onTick(sim.t, sim.wallMs())
            val tSec = (sim.t - t0) * 1e-9
            if (snap.status == EngineStatus.ON_HIGHWAY && firstOn.isNaN()) firstOn = tSec
            if (presence.update(snap.status, tSec)) {
                if (presence.active) activatedAt = tSec else deactivations++
            }
            if (sim.inTunnel && presence.active) tunnelTicks++
        }
        println("2画面への自動切替: 高速道路と判定 %.1f 秒後 → 切替 %.1f 秒後（その後の解除 %d 回、トンネル内 %d tick）".format(firstOn, activatedAt, deactivations, tunnelTicks))
        assertFalse(activatedAt.isNaN())
        assertTrue("判定から 5〜6 秒で切替", activatedAt - firstOn in 4.9..6.5)
        assertEquals("高速道路を走っている間は戻らない", 0, deactivations)
        assertTrue("トンネル内も 2 画面のまま", tunnelTicks > 100)

        // IC を出て一般道へ（いまの位置から、道路の無い東へ時速 40km で離れていく）
        var p = sim.trueLatLon
        var t = sim.t
        var wall = sim.wallMs()
        val exitT = (t - t0) * 1e-9
        var leftAt = Double.NaN
        for (i in 0 until 240) {             // 60 秒
            t += 250_000_000L
            wall += 250
            if (i % 4 == 0) {
                p = Geo.destination(p.lat, p.lon, 90.0, 11.1)
                e.onGps(GpsFix(t, wall, p.lat, p.lon, 5.0, 11.1, 0.5, 90.0, 5.0))
            }
            val snap = e.onTick(t, wall)
            val tSec = (t - t0) * 1e-9
            if (presence.update(snap.status, tSec) && !presence.active) leftAt = tSec
        }
        println("高速道路を離れ始めてから音楽画面に戻るまで: %.1f 秒".format(leftAt - exitT))
        assertFalse(presence.active)
        // 道路から外れたと判定されるまで（数秒）＋ 15 秒
        assertTrue("離れ始めて 15〜30 秒で音楽画面へ", leftAt - exitT in 15.0..30.0)
    }

    // ================================================================== 画面の区画割り

    private fun Box.inside(o: Box) = l >= o.l - 0.01f && t >= o.t - 0.01f && r <= o.r + 0.01f && b <= o.b + 0.01f
    private fun overlap(a: Box, b: Box) = a.l < b.r - 0.01f && b.l < a.r - 0.01f && a.t < b.b - 0.01f && b.t < a.b - 0.01f

    @Test
    fun geometry_carSplitIsFourToFive() {
        // 一般的な車載画面の解像度（幅, 高さ, 密度）
        val screens = listOf(
            Triple(800f, 480f, 1.0f), Triple(1280f, 720f, 1.25f), Triple(1920f, 720f, 1.5f),
            Triple(1024f, 600f, 1.0f), Triple(2400f, 900f, 2.0f), Triple(1280f, 480f, 1.0f)
        )
        for ((w, h, d) in screens) {
            val full = Box(0f, 0f, w, h)
            val f = DualGeometry.car(w, h, 0f, w, 0f, DualLayout.SPLIT, true, d)
            val m = f.music!!
            val hw = f.highway!!
            val bar = f.bar!!
            listOf(m, hw, bar).forEach { assertTrue("$w×$h: 画面内 $it", it.inside(full)) }
            assertFalse(overlap(m, hw)); assertFalse(overlap(m, bar)); assertFalse(overlap(hw, bar))
            // Spectrum : ハイウェイ = 4 : 5（どちらも細くならない）
            assertEquals("$w×$h: Spectrum は 4/9", w * 4f / 9f, m.w, 1f)
            assertTrue("$w×$h: ハイウェイ側は半分以上 $hw", hw.w >= w * 0.54f)
            assertTrue("$w×$h: ハイウェイ側は 6 割未満 $hw", hw.w < w * 0.6f)
            // 下部バーは押しやすい高さ（56dp 以上）で、画面の 22% 以下
            assertTrue(bar.h >= minOf(56f * d, h * 0.22f) - 0.01f && bar.h <= h * 0.22f + 0.01f)
            println("  %4.0f×%3.0f: Spectrum %s（%.0f%%）/ ハイウェイ %s / バー高さ %.0f".format(w, h, m, m.w / w * 100, hw, bar.h))
        }
    }

    @Test
    fun geometry_splitBarStaysOnHighwaySide() {
        // v2.18: 2 画面（左右）の下部バーはハイウェイ側の下だけ。音楽側は表示範囲の下端まで
        // 利用者の車（800x480・下に Android Auto の列。安定した範囲の下端 383）
        val f = DualGeometry.car(800f, 480f, 0f, 800f, 0f, DualLayout.SPLIT, true, 1f, bottom = 383f)
        val m = f.music!!
        val hw = f.highway!!
        val bar = f.bar!!
        assertEquals("音楽側は一番下まで", 383f, m.b, 0.01f)
        assertEquals("区切り線も一番下まで", 383f, f.divider!!.b, 0.01f)
        assertTrue("バーは音楽側に掛からない $bar / $m", bar.l >= m.r)
        assertEquals("バーはハイウェイ側の幅", hw.l, bar.l, 0.01f)
        assertEquals(hw.r, bar.r, 0.01f)
        assertEquals("バーはハイウェイ側のすぐ下", hw.b, bar.t, 0.01f)
        assertEquals(383f, bar.b, 0.01f)
        assertFalse(overlap(m, bar))
        assertFalse(overlap(hw, bar))
        // 音楽だけ・ハイウェイだけは、今までどおり横いっぱいのバー
        for (lay in listOf(DualLayout.MUSIC, DualLayout.HIGHWAY)) {
            val g = DualGeometry.car(800f, 480f, 0f, 800f, 0f, lay, true, 1f, bottom = 383f)
            assertEquals(0f, g.bar!!.l, 0.01f)
            assertEquals(800f, g.bar!!.r, 0.01f)
            val area = (g.music ?: g.highway)!!
            assertEquals(g.bar!!.t, area.b, 0.01f)
        }
        // 縦長の車の画面（上下の 2 画面）は、今までどおり下に横いっぱい
        val tall = DualGeometry.car(720f, 1280f, 0f, 720f, 0f, DualLayout.SPLIT, true, 1.5f)
        assertTrue(tall.stacked)
        assertEquals(0f, tall.bar!!.l, 0.01f)
        assertEquals(720f, tall.bar!!.r, 0.01f)
        assertEquals(tall.bar!!.t, tall.music!!.b, 0.01f)
        // スマホの横画面の 2 画面も同じ（バーはハイウェイ側の下だけ）
        val land = DualGeometry.phone(2400f, 1080f, DualLayout.SPLIT, 2.75f)
        assertEquals(1080f, land.music!!.b, 0.01f)
        assertTrue(land.bar!!.l >= land.music!!.r)
        assertEquals(land.highway!!.b, land.bar!!.t, 0.01f)
        // スマホの縦画面の 2 画面は、今までどおり下に横いっぱい
        val port = DualGeometry.phone(1080f, 2200f, DualLayout.SPLIT, 2.75f)
        assertEquals(0f, port.bar!!.l, 0.01f)
        assertEquals(1080f, port.bar!!.r, 0.01f)
    }

    @Test
    fun geometry_soloMusicIsTheMusicOnlyArea() {
        // v2.26: どの構成のときも「音楽だけ」にしたときの音楽の区画が分かる（2 画面のスペアナを同じ本数・段数で描くため）
        fun same(what: String, a: Box, b: Box) {
            assertEquals(what, a.l, b.l, 0.01f)
            assertEquals(what, a.t, b.t, 0.01f)
            assertEquals(what, a.r, b.r, 0.01f)
            assertEquals(what, a.b, b.b, 0.01f)
        }
        // 車: 利用者の車（下に Android Auto の列）・ふつうの横長・左にカードのある画面・縦長の画面
        class Car(val w: Float, val h: Float, val l: Float, val bottom: Float, val density: Float)
        for (s in listOf(Car(800f, 480f, 0f, 383f, 1f), Car(1280f, 720f, 0f, 720f, 1.5f), Car(1920f, 720f, 400f, 720f, 1f), Car(1080f, 1920f, 0f, 1920f, 1.5f))) {
            val solo = DualGeometry.car(s.w, s.h, s.l, s.w, 0f, DualLayout.MUSIC, true, s.density, bottom = s.bottom).music!!
            for (lay in DualLayout.values()) {
                same("車 ${s.w}x${s.h} $lay", solo, DualGeometry.car(s.w, s.h, s.l, s.w, 0f, lay, true, s.density, bottom = s.bottom).soloMusic)
            }
        }
        // スマホ: 横・縦（縦は上下の 2 画面）
        for ((w, h) in listOf(2400f to 1080f, 1080f to 2200f)) {
            val solo = DualGeometry.phone(w, h, DualLayout.MUSIC, 2.75f).music!!
            for (lay in DualLayout.values()) same("スマホ ${w}x$h $lay", solo, DualGeometry.phone(w, h, lay, 2.75f).soloMusic)
        }
    }

    @Test
    fun geometry_carModesAndVisibleArea() {
        // 高速道路外: バー無しで Spectrum 全画面（今までの Spectrum と同じ）
        val off = DualGeometry.car(1280f, 720f, 0f, 1280f, 0f, DualLayout.MUSIC, false, 1.25f)
        assertNull(off.bar); assertNull(off.highway)
        assertEquals(720f, off.music!!.b, 0.01f)
        // 音楽カードが横に並んで表示範囲が狭いとき: その範囲に収める。上端はハイウェイ側だけ下げる
        val f = DualGeometry.car(1280f, 720f, 0f, 860f, 64f, DualLayout.SPLIT, true, 1.25f)
        assertEquals(860f, f.highway!!.r, 0.01f)
        assertEquals(64f, f.highway!!.t, 0.01f)
        assertEquals(0f, f.music!!.t, 0.01f)
        assertEquals(860f, f.bar!!.r, 0.01f)
        // おかしな表示範囲（画面外・狭すぎ）は無視して全体を使う
        val bad = DualGeometry.car(1280f, 720f, -10f, 300f, 0f, DualLayout.HIGHWAY, true, 1.25f)
        assertEquals(0f, bad.highway!!.l, 0.01f)
        assertEquals(1280f, bad.highway!!.r, 0.01f)
        // ハイウェイだけ
        val hw = DualGeometry.car(800f, 480f, 0f, 800f, 0f, DualLayout.HIGHWAY, true, 1f)
        assertNull(hw.music)
        assertNotNull(hw.bar)
    }

    @Test
    fun geometry_phonePortraitStacksAndLandscapeSplits() {
        val port = DualGeometry.phone(1080f, 2200f, DualLayout.SPLIT, 2.75f)
        assertTrue(port.stacked)
        val m = port.music!!
        val hw = port.highway!!
        assertTrue("縦画面: 上にハイウェイ、下に音楽", hw.b <= m.t)
        assertTrue("音楽は横レイアウトが収まる高さ", m.h >= 1080f * DualGeometry.LANDSCAPE_H_PER_W * 0.9f)
        assertTrue(hw.h > m.h)
        val land = DualGeometry.phone(2200f, 1080f, DualLayout.SPLIT, 2.75f)
        assertFalse(land.stacked)
        assertTrue(land.music!!.r <= land.highway!!.l)
        assertEquals("横画面も 4 : 5", 2200f * 4f / 9f, land.music!!.w, 1f)
        for (lay in DualLayout.values()) {
            val f = DualGeometry.phone(1080f, 2200f, lay, 2.75f)
            assertNotNull("スマホは常にバーを表示", f.bar)
        }
    }

    // ================================================================== ハイウェイ側の並べ方（v2.28）

    /** 車の画面のハイウェイ側の並べ方 */
    private fun carForm(w: Int, h: Int, density: Float, lay: DualLayout, l: Int = 0, r: Int = w, bottom: Int = h): PanelForm {
        val b = DualGeometry.car(w.toFloat(), h.toFloat(), l.toFloat(), r.toFloat(), 0f, lay, true, density, bottom.toFloat()).highway!!
        return PanelForm.choose(b.w, b.h, density, PanelForm.CAR_MIN_ROW_DP, buttons = false)
    }

    @Test
    fun panelForm_carSplitKeepsRowsLarge() {
        // 利用者の車（800×480、右に Android Auto の列）: 2 画面のハイウェイ側は 377×389 画素で、ほんの少しだけ縦に長い。
        // v2.27 までは「縦が長ければ縦長の並び」だったので、施設の 1 行が約 40 画素になり、読めなかった
        val b = DualGeometry.car(800f, 480f, 14f, 696f, 0f, DualLayout.SPLIT, true, 1.125f, 452f).highway!!
        println("この車の 2 画面のハイウェイ側 $b（縦長の並びなら 1 行 %.0f dp）".format(PanelForm.portraitRowDp(b.h / 1.125f, false)))
        assertTrue("縦が少し長い", b.h > b.w)
        assertTrue("縦長の並びでは行が小さすぎる", PanelForm.portraitRowDp(b.h / 1.125f, false) < 50f)
        assertEquals(PanelForm.MEDIUM, carForm(800, 480, 1.125f, DualLayout.SPLIT, 14, 696, 452))
        // ハイウェイだけの表示は、今までどおり左右の 2 列
        assertEquals(PanelForm.WIDE, carForm(800, 480, 1.125f, DualLayout.HIGHWAY, 14, 696, 452))
        // 利用者の前からの車（800×480、下に Android Auto の列）も、今までどおり
        assertEquals(PanelForm.MEDIUM, carForm(800, 480, 1f, DualLayout.SPLIT, bottom = 383))
        assertEquals(PanelForm.WIDE, carForm(800, 480, 1f, DualLayout.HIGHWAY, bottom = 383))
        // ふつうの横長の画面の 2 画面・ハイウェイだけ（v2.27 と同じ）
        for ((s, forms) in listOf(
            Triple(1280, 720, 1.25f) to (PanelForm.MEDIUM to PanelForm.WIDE),
            Triple(1920, 720, 1.5f) to (PanelForm.MEDIUM to PanelForm.WIDE),
            Triple(1024, 600, 1f) to (PanelForm.MEDIUM to PanelForm.WIDE)
        )) {
            assertEquals("$s の 2 画面", forms.first, carForm(s.first, s.second, s.third, DualLayout.SPLIT))
            assertEquals("$s のハイウェイだけ", forms.second, carForm(s.first, s.second, s.third, DualLayout.HIGHWAY))
        }
        // 縦に長い車の画面で高さが十分あれば、今までどおり縦長の並び（ハイウェイだけの表示）
        assertEquals(PanelForm.PORTRAIT, carForm(1080, 1920, 1.5f, DualLayout.HIGHWAY))
        assertEquals(PanelForm.PORTRAIT, carForm(768, 1024, 1f, DualLayout.HIGHWAY))
    }

    @Test
    fun panelForm_phonePortraitIsUnchanged() {
        fun form(wDp: Float, hDp: Float): PanelForm {
            val d = 2.625f
            val b = DualGeometry.phone(wDp * d, hDp * d, DualLayout.SPLIT, d).highway!!
            return PanelForm.choose(b.w, b.h, d, PanelForm.PHONE_MIN_ROW_DP, buttons = true)
        }
        // ふつうのスマホの縦画面の 2 画面（上にハイウェイ）は、今までどおり縦長の並び
        for ((w, h) in listOf(411f to 842f, 393f to 780f, 360f to 708f)) assertEquals("$w×$h", PanelForm.PORTRAIT, form(w, h))
        // 縦に短いスマホでは、施設の行が読めない高さになるので、大きな行の並び
        for ((w, h) in listOf(360f to 650f, 360f to 620f)) assertEquals("$w×$h", PanelForm.MEDIUM, form(w, h))
        // ハイウェイだけの表示は、どれも縦長の並び
        for ((w, h) in listOf(411f to 842f, 360f to 620f)) {
            val b = DualGeometry.phone(w * 2f, h * 2f, DualLayout.HIGHWAY, 2f).highway!!
            assertEquals("$w×$h", PanelForm.PORTRAIT, PanelForm.choose(b.w, b.h, 2f, PanelForm.PHONE_MIN_ROW_DP, buttons = true))
        }
    }

    /** 車の画面のハイウェイ側の、施設 1 行の高さ [dp]（3 件・注意の帯なし。PanelRenderer と同じ計算） */
    private class CarRow(val dp: Float, /** ページ送りの帯の代わりに、小さなボタンにする */ val small: Boolean, /** 帯を出したときの高さ */ val withBar: Float)

    private fun carRow(w: Int, h: Int, d: Float, lay: DualLayout, l: Int = 0, r: Int = w, bottom: Int = h): CarRow {
        val b = DualGeometry.car(w.toFloat(), h.toFloat(), l.toFloat(), r.toFloat(), 0f, lay, true, d, bottom.toFloat()).highway!!
        val form = PanelForm.choose(b.w, b.h, d, PanelForm.CAR_MIN_ROW_DP, buttons = false)
        assertNotEquals("横長の並び", PanelForm.PORTRAIT, form)
        val inner = b.h - 2 * PanelForm.pad(b.h, d)
        val small = PanelForm.smallPager(inner, d, PanelForm.CAR_PAGER_ROW_DP)
        return CarRow(PanelForm.rowHeight(inner, d, form, bar = !small) / d, small, PanelForm.rowHeight(inner, d, form, bar = true) / d)
    }

    @Test
    fun smallPager_keepsRowsReadableOnLowScreens() {
        // 利用者の車（描画面 924×480・密度 1.0625、下に Android Auto の列）: 帯を出したままだと、1 行が約 73dp だった（v2.32 まで）
        val own = carRow(924, 480, 1.0625f, DualLayout.SPLIT, 9, 915, 378)
        assertEquals(72.8f, own.withBar, 0.5f)
        assertTrue("小さなボタンにする", own.small)
        // もう 1 台の車（710×480・密度 1.125、右に列）の、見やすくなったと言われた大きさ（v2.28）と同じくらい。こちらは帯のまま変えない
        val other = carRow(710, 480, 1.125f, DualLayout.SPLIT, 14, 696, 452)
        assertFalse("もう 1 台の車は、今までどおり", other.small)
        assertEquals(84.5f, other.dp, 0.5f)
        assertEquals("2 台の車で、同じ読みやすさ", other.dp, own.dp, 1f)

        // ほかの大きさの車の画面: 2 画面とハイウェイだけで同じ形。ハイウェイだけの行の方が低くならない
        class Car(val w: Int, val h: Int, val d: Float, val l: Int = 0, val r: Int = w, val bottom: Int = h)
        for (c in listOf(
            Car(924, 480, 1.0625f, 9, 915, 378), Car(800, 480, 1f, bottom = 383), Car(800, 480, 1f, bottom = 400), Car(800, 480, 1.25f, bottom = 383),
            Car(710, 480, 1.125f, 14, 696, 452), Car(800, 480, 1f), Car(1024, 600, 1f, bottom = 540), Car(1280, 720, 1.25f, bottom = 640),
            Car(1280, 720, 1.5f, bottom = 600), Car(1920, 720, 1.5f, bottom = 640), Car(1920, 1080, 2f, bottom = 980)
        )) {
            val name = "${c.w}×${c.h}@${c.d}"
            val split = carRow(c.w, c.h, c.d, DualLayout.SPLIT, c.l, c.r, c.bottom)
            val only = carRow(c.w, c.h, c.d, DualLayout.HIGHWAY, c.l, c.r, c.bottom)
            println("$name: 2 画面 %.1f dp・ハイウェイだけ %.1f dp%s".format(split.dp, only.dp, if (split.small) "（小さなボタン。帯なら %.1f dp）".format(split.withBar) else ""))
            assertEquals("$name: 2 画面とハイウェイだけで同じ形", split.small, only.small)
            assertTrue("$name: ハイウェイだけの行が低くならない", only.dp >= split.dp - 0.01f)
            // 帯をやめるのは、行がはっきり高くなるときだけ。密度の高い小さい画面（800×480@1.25）のほかは、どれも 80dp 以上
            if (split.small) assertTrue("$name: はっきり高くなる", split.dp >= split.withBar + 10f)
            assertTrue("$name: 読める高さ", split.dp >= (if (c.d == 1.25f && c.h == 480) 70f else 80f))
        }
        // 高さの足りる画面では、帯のまま（今までと同じ）
        assertFalse(carRow(1024, 600, 1f, DualLayout.SPLIT, bottom = 540).small)
        assertFalse(carRow(1280, 720, 1.25f, DualLayout.SPLIT, bottom = 640).small)
        // スマホは、いつも帯（下限 0）
        for (h in listOf(60f, 200f, 319f)) assertFalse(PanelForm.smallPager(h, 1f, 0f))
    }

    // ================================================================== 画面にさわっても届かない車（v2.31）

    /** 右上にアイコンだけのボタン 4 つ（幅 332dp・下端 80dp の見積もり。DualCarScreen と同じ） */
    private fun hostFrame(
        w: Int, h: Int, d: Float, lay: DualLayout, l: Int = 0, r: Int = w, bottom: Int = h, stripH: Float = 80f * d, ticker: Boolean = false
    ): DualFrame = DualGeometry.carHostButtons(
        w.toFloat(), h.toFloat(), l.toFloat(), r.toFloat(), lay, d, bottom.toFloat(), stripW = 332f * d, stripH = stripH, ticker = ticker
    )

    /** 横に長い並びの、左の欄（走行中の情報）の右端 */
    private fun infoRight(hw: Box, d: Float): Float {
        val pad = PanelForm.pad(hw.h, d)
        return hw.l + pad + PanelForm.infoWidth(hw.w - 2 * pad, d)
    }

    @Test
    fun hostButtons_thisCarUsesTheWholeScreen() {
        // 利用者の車（描画面 710×480・密度 1.125。表示範囲 14,100,696,452）。画面にさわっても届かないので、下のバーは描かない
        fun frame(lay: DualLayout, ticker: Boolean = false) = hostFrame(710, 480, 1.125f, lay, 14, 696, 452, stripH = 100f, ticker = ticker)
        val s = frame(DualLayout.SPLIT)
        println("この車の 2 画面: 音楽 ${s.music}・ハイウェイ ${s.highway}・右上のボタン ${s.strip}・${s.form}")
        assertNull("押せない下のバーは出さない", s.bar)
        assertEquals("音楽 : ハイウェイ = 4 : 5", 682f * 4f / 9f, s.music!!.w, 0.01f)
        assertEquals("音楽は下端まで", 452f, s.music!!.b, 0.01f)
        assertEquals("音楽は上端から（ボタンは音楽の側に掛からない）", 0f, s.music!!.t, 0.01f)
        assertTrue("ボタンはハイウェイ側の上だけ", s.strip!!.l >= s.music!!.r)
        assertEquals("大きな行の並びのまま", PanelForm.MEDIUM, s.form)
        // 施設の一覧に使える高さ: 下のバーのあったとき（v2.28〜v2.30）の、ページ送りを除いた高さより低くならない
        val before = DualGeometry.car(710f, 480f, 14f, 696f, 0f, DualLayout.SPLIT, true, 1.125f, 452f).highway!!
        assertTrue("一覧の高さ", s.highway!!.h - s.stripOver(s.highway!!) >= before.h - 40f * 1.125f)

        val m = frame(DualLayout.MUSIC)
        assertEquals(682f, m.music!!.w, 0.01f)
        assertEquals("音楽だけ: 下端まで", 452f, m.music!!.b, 0.01f)
        assertNull("高速道路の外では、下の段も出さない", m.info)
        val t = frame(DualLayout.MUSIC, ticker = true)
        assertEquals("高速道路では、下に次の施設など", t.music!!.b, t.info!!.t, 0.01f)
        assertEquals(452f, t.info!!.b, 0.01f)
        assertTrue("読める高さ", t.info!!.h >= 44f * 1.125f)

        val h = frame(DualLayout.HIGHWAY)
        assertEquals(PanelForm.WIDE, h.form)
        assertEquals("左の欄は上端から", 0f, h.highway!!.t, 0.01f)
        assertEquals("一覧はボタンの下から", 100f, h.stripOver(h.highway!!), 0.01f)
        assertTrue("左の欄はボタンと重ならない", infoRight(h.highway!!, 1.125f) <= h.strip!!.l)
        assertTrue("曲名は左の欄の下に、欄の幅で", h.info!!.inside(h.highway!!) && h.info!!.r <= infoRight(h.highway!!, 1.125f) + 0.01f)
    }

    @Test
    fun hostButtons_narrowSplitKeepsOneColumn() {
        // 利用者の 1 台目の車で「右上にボタン」を選んだとき: ボタンの分だけ低くなって「横に長い」と判定されても、
        // 2 画面の狭い区画（471dp）では、左の欄を作らずに、施設の一覧に幅をいっぱいに使う（v2.33）
        val s = hostFrame(924, 480, 1.0625f, DualLayout.SPLIT, 9, 915, 378, stripH = 94f)
        assertTrue("ボタンの下だけなら、横に長い", s.highway!!.w >= (378f - 94f) * PanelForm.WIDE_ASPECT)
        assertEquals(PanelForm.MEDIUM, s.form)
        // 幅が十分ある画面は、今までどおり 2 列
        assertEquals(PanelForm.WIDE, hostFrame(2400, 600, 1.25f, DualLayout.SPLIT).form)
        assertEquals(PanelForm.WIDE, hostFrame(924, 480, 1.0625f, DualLayout.HIGHWAY, 9, 915, 378, stripH = 94f).form)
    }

    @Test
    fun hostButtons_nothingIsHiddenOnAnyScreen() {
        class Car(val w: Int, val h: Int, val d: Float, val l: Int = 0, val r: Int = w, val bottom: Int = h)
        val cars = listOf(
            Car(710, 480, 1.125f, 14, 696, 452), Car(800, 480, 1f, bottom = 383), Car(1024, 600, 1f, bottom = 540), Car(1280, 720, 1.25f, bottom = 640),
            Car(1920, 720, 1.25f, 200, 1720, 640), Car(1280, 720, 1.5f, 0, 1140), Car(2400, 900, 1.5f), Car(2400, 600, 1.25f),
            // 縦長・ほかのアプリと並べて狭くなった画面・密度の高い小さい画面
            Car(1080, 1920, 1.5f, bottom = 1760), Car(768, 1024, 1f), Car(480, 480, 1f, bottom = 400), Car(480, 360, 1f), Car(800, 480, 1.5f, bottom = 400), Car(400, 480, 1f)
        )
        for (c in cars) for (lay in DualLayout.values()) for (ticker in listOf(false, true)) {
            val f = hostFrame(c.w, c.h, c.d, lay, c.l, c.r, c.bottom, ticker = ticker)
            val name = "${c.w}×${c.h}@${c.d} $lay"
            val area = Box(c.l.toFloat(), 0f, c.r.toFloat(), c.bottom.toFloat())
            val strip = f.strip!!
            assertNull(name, f.bar)
            listOfNotNull(f.music, f.highway, f.info, f.divider, strip).forEach { assertTrue("$name: 画面内 $it", !it.isEmpty && it.inside(area)) }
            f.music?.let { m -> f.highway?.let { assertFalse("$name: 音楽とハイウェイ", overlap(m, it)) } }
            f.music?.let { m -> f.info?.let { assertFalse("$name: 音楽と下の段", overlap(m, it)) } }
            // 2 画面の音楽の側（文字が上端にある）は、ボタンに隠れない
            if (lay == DualLayout.SPLIT) assertFalse("$name: 音楽とボタン ${f.music} $strip", overlap(f.music!!, strip))
            assertEquals("$name: 並べ方はハイウェイのあるときだけ", f.highway != null, f.form != null)
            val hw = f.highway ?: continue
            val wide = f.form == PanelForm.WIDE
            if (wide) {
                // 左の欄が上端から始まるのは、ボタンが掛からないときだけ（見積もりの余裕 10dp まで）
                assertTrue("$name: 左の欄とボタン", hw.t >= strip.b - 0.01f || infoRight(hw, c.d) <= strip.l + 10f * c.d + 0.01f)
            }
            f.info?.let {
                // 曲名の段は、左の欄の下（欄の幅）か、ハイウェイの区画の下
                if (wide) assertTrue("$name: $it", it.inside(hw) && it.r <= infoRight(hw, c.d) + 0.01f) else assertFalse("$name: $it", overlap(hw, it))
            }
            // 施設の一覧に、少なくとも 1 行は読める高さが残る
            assertTrue("$name: 一覧の高さ", hw.h - f.stripOver(hw) >= 110f * c.d)
        }
    }

    @Test
    fun hostButtons_musicOnlyAreaIsSharedByEveryLayout() {
        // 2 画面のスペアナを「音楽だけ」と同じ本数・段数で描くための区画（v2.26 と同じ決まり）
        for (ticker in listOf(false, true)) {
            val solo = hostFrame(710, 480, 1.125f, DualLayout.MUSIC, 14, 696, 452, 100f, ticker).music!!
            for (lay in DualLayout.values()) {
                val b = hostFrame(710, 480, 1.125f, lay, 14, 696, 452, 100f, ticker).soloMusic
                assertTrue("$lay", b.inside(solo) && solo.inside(b))
            }
        }
    }

    @Test
    fun hostButtons_oddAreas() {
        // 表示範囲がおかしい（狭すぎ・画面外）ときは画面全体、ボタンの下端がおかしいときは画面の 4 割まで
        val f = hostFrame(1280, 720, 1.25f, DualLayout.HIGHWAY, -10, 300, 200, stripH = 700f)
        assertEquals(1280f, f.highway!!.r, 0.01f)
        assertEquals(720f, f.highway!!.b, 0.01f)
        assertEquals(720f * DualGeometry.HOST_STRIP_MAX, f.strip!!.b, 0.01f)
        // 下のバーが無くても、画面の下の余白を触ったら、すぐ上の区画
        val s = hostFrame(710, 480, 1.125f, DualLayout.SPLIT, 14, 696, 452, 100f)
        assertTrue(s.highway!!.contains(s.snapX(705f), s.snapY(479f)))
        assertTrue(s.music!!.contains(s.snapX(2f), s.snapY(470f)))
    }

    @Test
    fun hostButtons_otherCarsAreUnchanged() {
        // 画面のタップが届く車の区画には、右上のボタンの場所・並べ方の指定は無い（部品が今までどおり区画の大きさから決める）
        for (lay in DualLayout.values()) {
            val f = DualGeometry.car(800f, 480f, 0f, 800f, 0f, lay, true, 1f, 383f)
            assertNull(f.strip)
            assertNull(f.info)
            assertNull(f.form)
            assertNotNull(f.bar)
            assertEquals(0f, f.stripOver(f.soloMusic), 0f)
        }
    }
}
