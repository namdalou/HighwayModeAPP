package com.example.highwaymode.core

import com.example.highwaymode.core.color.ColorFlow
import com.example.highwaymode.core.color.LightGround
import com.example.highwaymode.core.color.LightTones
import com.example.highwaymode.core.dual.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * ライトテーマ（v2.29）: テーマの決め方、地の色（v2.32: 白が主、ピンク・水色は差し色）、地の上での色の見やすさ。
 */
class LightThemeTest {

    // ================================================================== テーマの決め方

    @Test
    fun autoFollowsDayAndNight() {
        assertTrue("昼はライト", ThemeChoice.light(ThemeChoice.AUTO, night = false))
        assertFalse("夜はダーク", ThemeChoice.light(ThemeChoice.AUTO, night = true))
        assertFalse("分からなければ、これまでの見た目（ダーク）", ThemeChoice.light(ThemeChoice.AUTO, night = null))
        assertTrue("知らない番号は自動と同じ", ThemeChoice.light(9, night = false))
        assertFalse(ThemeChoice.light(9, night = true))
    }

    @Test
    fun fixedChoiceIgnoresDayAndNight() {
        for (night in listOf(null, false, true)) {
            assertTrue(ThemeChoice.light(ThemeChoice.LIGHT, night))
            assertFalse(ThemeChoice.light(ThemeChoice.DARK, night))
        }
    }

    @Test
    fun pressingCyclesThroughAllChoices() {
        assertEquals(ThemeChoice.LIGHT, ThemeChoice.next(ThemeChoice.AUTO))
        assertEquals(ThemeChoice.DARK, ThemeChoice.next(ThemeChoice.LIGHT))
        assertEquals(ThemeChoice.AUTO, ThemeChoice.next(ThemeChoice.DARK))
    }

    // ================================================================== 地の色

    /** 画面の大きさ（車 4 種類・スマホの縦と横） */
    private val screens = listOf(800 to 480, 710 to 480, 1280 to 720, 1920 to 720, 1080 to 1920, 1080 to 2340, 2340 to 1080)

    private fun ground(x: Double, y: Double, w: Int, h: Int) = LightGround.at(x * w, y * h, w.toDouble(), h.toDouble())
    private fun red(c: Int) = c shr 16 and 0xFF
    private fun green(c: Int) = c shr 8 and 0xFF
    private fun blue(c: Int) = c and 0xFF
    private fun lowest(c: Int) = minOf(red(c), green(c), blue(c))

    @Test
    fun whiteIsTheMainColorOfTheGround() {
        for ((w, h) in screens) {
            var white = 0
            var tinted = 0
            var darkest = 1.0
            val n = 100
            for (j in 0 until n) for (i in 0 until n) {
                val c = ground((i + 0.5) / n, (j + 0.5) / n, w, h)
                if (lowest(c) >= 250) white++
                if (lowest(c) < 235) tinted++
                darkest = minOf(darkest, lab(c)[0])
            }
            // 画面の 3 分の 2 以上は、見た目には真っ白。色がはっきり分かるのは、2 つの角のあたりだけ
            assertTrue("$w×$h の白い部分が $white%", white >= 0.66 * n * n)
            assertTrue("$w×$h の色のついた部分が $tinted%", tinted <= 0.12 * n * n)
            assertTrue("$w×$h の地が濃い $darkest", darkest >= 0.92)
            // 画面のまん中と、色を置いていない 2 つの角は、ほぼ真っ白
            for ((x, y) in listOf(0.5 to 0.5, 1.0 to 0.0, 0.0 to 1.0)) {
                assertTrue("$w×$h の ($x, $y) が ${hex(ground(x, y, w, h))}", lowest(ground(x, y, w, h)) >= 250)
            }
        }
    }

    @Test
    fun pinkAndBlueShineThroughAtTheCorners() {
        for ((w, h) in screens) {
            val pink = ground(0.0, 0.0, w, h)
            val blue = ground(1.0, 1.0, w, h)
            assertTrue("左上はピンク ${hex(pink)}", red(pink) == 255 && green(pink) in 220..232 && blue(pink) in 232..244)
            assertTrue("右下は水色 ${hex(blue)}", blue(blue) == 255 && red(blue) in 205..218 && green(blue) in 232..242)
        }
    }

    @Test
    fun groundFadesOutWithoutAnEdge() {
        // 角から中へ向かって、とぎれずに白くなる（色の終わりに線が見えない）
        val w = 1280
        val h = 720
        for ((x0, y0, dx, dy) in listOf(listOf(0.0, 0.0, 1.0, 1.0), listOf(1280.0, 720.0, -1.0, -1.0), listOf(0.0, 0.0, 1.0, 0.0))) {
            var last = LightGround.at(x0, y0, w.toDouble(), h.toDouble())
            for (k in 1 until 700) {
                val c = LightGround.at(x0 + dx * k, y0 + dy * k, w.toDouble(), h.toDouble())
                assertTrue("$k 画素で急に変わる ${hex(last)} → ${hex(c)}", lowest(c) - lowest(last) in 0..1)
                last = c
            }
        }
    }

    @Test
    fun smallPictureLooksTheSameWhenStretched() {
        // 毎フレーム計算しないで済むように、小さな絵を引き伸ばして敷く。引き伸ばしても、計算した色と変わらない
        for ((w, h) in screens) {
            val p = LightGround.Picture(w, h)
            assertEquals("長いほうの辺", 160, maxOf(p.width, p.height))
            for (j in 0..40) for (i in 0..40) {
                val x = i / 40.0
                val y = j / 40.0
                val want = ground(x, y, w, h)
                val got = stretched(p, x, y)
                for (shift in intArrayOf(16, 8, 0)) {
                    val d = (want shr shift and 0xFF) - got[shift / 8]
                    assertTrue("$w×$h の ($x, $y) が $d 違う", abs(d) <= 1.6)
                }
            }
        }
        // 画面が小さいときは、そのままの大きさ
        assertEquals(100, LightGround.Picture(100, 60).width)
        assertEquals(60, LightGround.Picture(100, 60).height)
        assertEquals("幅の無い画面でも落ちない", 1, LightGround.Picture(0, 0).pixels.size)
    }

    /** 引き伸ばした絵（となりの画素となめらかにつなぐ）の、位置 (x, y)（0〜1）の色（青・緑・赤） */
    private fun stretched(p: LightGround.Picture, x: Double, y: Double): DoubleArray {
        val u = (x * p.width - 0.5).coerceIn(0.0, p.width - 1.0)
        val v = (y * p.height - 0.5).coerceIn(0.0, p.height - 1.0)
        val i = minOf(u.toInt(), p.width - 2)
        val j = minOf(v.toInt(), p.height - 2)
        return DoubleArray(3) { k ->
            fun at(a: Int, b: Int) = (p.pixels[b * p.width + a] shr (8 * k) and 0xFF).toDouble()
            val top = at(i, j) + (at(i + 1, j) - at(i, j)) * (u - i)
            val low = at(i, j + 1) + (at(i + 1, j + 1) - at(i, j + 1)) * (u - i)
            top + (low - top) * (v - j)
        }
    }

    // ================================================================== 地の上の色

    private fun lab(c: Int) = ColorFlow.toLab(c and 0xFFFFFF)
    private fun chroma(c: Int) = lab(c).let { hypot(it[1], it[2]) }
    private fun hue(c: Int) = lab(c).let { Math.toDegrees(atan2(it[2], it[1])) }
    private fun hex(c: Int) = "%06X".format(c and 0xFFFFFF)

    /** 地のうち、色のついた角 */
    private val corners = intArrayOf(ground(0.0, 0.0, 800, 480), ground(1.0, 1.0, 800, 480))

    /** 地のいちばん見にくい所（色のついた角）との、明るさの比 */
    private fun worst(c: Int) = corners.minOf { LightTones.contrast(c, it) }
    private fun onPaper(c: Int) = LightTones.contrast(c, LightGround.PAPER)

    /** 試す色: 赤・緑・青を 15 きざみで全部 */
    private inline fun forManyColors(f: (Int) -> Unit) {
        for (r in 0..255 step 15) for (g in 0..255 step 15) for (b in 0..255 step 15) f((r shl 16) or (g shl 8) or b)
    }

    @Test
    fun barsStandOutOnTheLightSheet() {
        // どの色を選んでも（ジャケットの色・カラーコードを含む）、バーの上の色は明るい地の上ではっきり見える
        forManyColors { c ->
            val deep = LightTones.deep(c)
            val soft = LightTones.soft(c)
            assertEquals("不透明", 0xFF, deep ushr 24)
            // 下の段だけが光る低いバーも、上まで伸びたバーも、白い地・ピンクと水色の角のどちらでも見える
            assertTrue("${hex(c)} の下の段 ${hex(soft)} が地に溶ける ${onPaper(soft)}", onPaper(soft) >= 2.05 && worst(soft) >= 1.7)
            assertTrue("${hex(c)} の上の段 ${hex(deep)} が地に溶ける ${onPaper(deep)}", onPaper(deep) >= 3.1 && worst(deep) >= 2.5)
            // 下は明るめ・上は濃いめ（暗い地とは反対。動く上の端ほど、地との差が大きい）
            assertTrue("${hex(c)} の上下の差が小さい", lab(soft)[0] - lab(deep)[0] >= 0.105)
            // ピークはバーより濃い色。ただし、黒い線に見えるほど濃くはしない
            val peak = LightTones.peak(deep)
            assertTrue("${hex(c)} のピークがバーと見分けにくい", lab(deep)[0] - lab(peak)[0] >= 0.09)
            assertTrue("${hex(c)} のピークが黒すぎる", lab(peak)[0] >= 0.46)
            // 再生ボタン: 白い絵が見える
            assertTrue("${hex(c)} のボタンに白い絵が見えない", LightTones.contrast(LightTones.accent(c), 0xFFFFFF) >= 3.15)
        }
    }

    @Test
    fun colorsKeepTheirHue() {
        // 設定で選んだ色・ジャケットの色が、テーマが変わっても同じ色に見える
        forManyColors { c ->
            if (chroma(c) > 0.06) for (t in listOf(LightTones.deep(c), LightTones.soft(c), LightTones.accent(c))) {
                val d = (hue(t) - hue(c)).let { if (it > 180) it - 360 else if (it < -180) it + 360 else it }
                if (hue(c) in 84.0..128.0) {
                    // 黄色だけは、濁って見えないように、山吹色の側へ少し寄せる（緑の側へは動かさない）
                    assertTrue("${hex(c)} → ${hex(t)} の色合いが $d° ずれる", d in -24.0..2.0)
                } else {
                    assertTrue("${hex(c)} → ${hex(t)} の色合いが $d° ずれる", abs(d) <= 2.0)
                }
            }
        }
        // 白黒のジャケット・白いバーは、わずかに青い灰色（はっきりした色にはしない）
        for (c in listOf(0x000000, 0x808080, 0xC0C0C0, 0xFFFFFF)) {
            assertTrue(chroma(LightTones.deep(c)) in 0.02..0.035)
            assertEquals(262.0, (hue(LightTones.deep(c)) + 360) % 360, 4.0)
        }
    }

    @Test
    fun orangeIsNotMistakenForYellow() {
        // 暗い地用の色（下・上）。オレンジは上の明るい色が黄色寄りなので、そのまま下の段にすると黄色・ゴールドと同じに見える
        val orange = LightTones.soft(0xFFC440, 0xC44600)
        val others = listOf("黄色" to LightTones.soft(0xFFF070, 0xB07C00), "ゴールド" to LightTones.soft(0xFFD87A, 0x8C600C), "赤" to LightTones.soft(0xFF6A52, 0xA60016))
        for ((name, c) in others) {
            assertTrue("$name と見分けにくい ${hex(orange)} ${hex(c)}", ColorFlow.difference(lab(orange), lab(c)) >= 0.06)
        }
        assertEquals("赤みのあるオレンジ", 65.0, hue(orange), 2.0)
        // ほかの色・上下の色合いが近い組では、変わらない
        assertEquals(LightTones.soft(0xFFF070), LightTones.soft(0xFFF070, 0xB07C00))
        assertEquals(LightTones.soft(0x28BEF5), LightTones.soft(0x28BEF5, 0x005AC8))
        assertEquals(LightTones.soft(0xFF6A52), LightTones.soft(0xFF6A52, 0xA60016))
    }

    @Test
    fun gradientWheelIsVisibleAndSmoothOnTheLightSheet() {
        for (k in 0 until ColorFlow.STEPS) {
            val t = ColorFlow.lightTops[k]
            val b = ColorFlow.lightBottoms[k]
            assertTrue("段 $k の上が地に溶ける ${onPaper(t)}", onPaper(t) >= 2.8 && worst(t) >= 2.3)
            assertTrue("段 $k の下が地に溶ける ${onPaper(b)}", onPaper(b) >= 2.0 && worst(b) >= 1.65)
            // 濃い色は目立ちすぎるので使わない（標準の青の下の色は明るさ 0.49）
            assertTrue("段 $k が濃すぎる ${hex(t)}", lab(t)[0] >= 0.58 && chroma(t) <= 0.19)
            assertTrue("段 $k の上と下の差が小さい", lab(b)[0] - lab(t)[0] >= 0.08)
        }
        for (colors in listOf(ColorFlow.lightTops, ColorFlow.lightBottoms)) {
            var turned = 0.0
            for (k in 0 until ColorFlow.STEPS) {
                val next = colors[(k + 1) % ColorFlow.STEPS]
                assertTrue("段 $k で急に変わる", ColorFlow.difference(lab(colors[k]), lab(next)) <= 0.0125)
                var h = hue(next) - hue(colors[k])
                if (h > 180) h -= 360
                if (h < -180) h += 360
                assertTrue("段 $k で色合いが戻る $h", h > -1.5)
                turned += h
            }
            assertEquals("ちょうど 1 周", 360.0, turned, 0.01)
        }
    }

    @Test
    fun darkWheelIsUnchanged() {
        // ダークテーマは、これまでの見た目のまま（v2.26〜v2.28 の色の輪と同じ値）
        assertEquals(-1247374141, ColorFlow.tops.contentHashCode())
        assertEquals(-179484222, ColorFlow.bottoms.contentHashCode())
    }

    @Test
    fun contrastFollowsTheStandardFormula() {
        assertEquals(21.0, LightTones.contrast(0x000000, 0xFFFFFF), 1e-9)
        assertEquals(1.0, LightTones.contrast(0x3366CC, 0x3366CC), 1e-9)
        assertEquals("順番によらない", LightTones.contrast(0x777777, 0xFFFFFF), LightTones.contrast(0xFFFFFF, 0x777777), 1e-12)
        assertEquals(4.478, LightTones.contrast(0x777777, 0xFFFFFF), 0.001)
    }
}
