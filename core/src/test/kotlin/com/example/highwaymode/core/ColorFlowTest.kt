package com.example.highwaymode.core

import com.example.highwaymode.core.color.ColorFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * スペアナの色「グラデーション」（v2.26）: 明るく見やすい色だけで、なめらかに・同じ速さで変わり、1 周して元の色に戻る。
 */
class ColorFlowTest {

    private fun lab(c: Int) = ColorFlow.toLab(c and 0xFFFFFF)

    /** 背景との明るさの比（WCAG の計算） */
    private fun contrast(a: Int, b: Int): Double {
        fun lum(c: Int): Double {
            fun lin(v: Int): Double = (v / 255.0).let { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
            return 0.2126 * lin(c shr 16 and 0xFF) + 0.7152 * lin(c shr 8 and 0xFF) + 0.0722 * lin(c and 0xFF)
        }
        return (max(lum(a), lum(b)) + 0.05) / (min(lum(a), lum(b)) + 0.05)
    }

    @Test
    fun colorsAreBrightAndSoft() {
        // 音楽の画面の背景の、いちばん明るいところ
        val background = 0x0E2A3A
        for (k in 0 until ColorFlow.STEPS) {
            val top = ColorFlow.tops[k]
            val bottom = ColorFlow.bottoms[k]
            assertEquals("不透明", 0xFF, top ushr 24)
            assertEquals("不透明", 0xFF, bottom ushr 24)
            val t = lab(top)
            val b = lab(bottom)
            // 濃い色（標準の青の下の色は明るさ 0.48）は使わない
            assertTrue("段 $k の下の色が暗い ${"%06X".format(bottom and 0xFFFFFF)} ${b[0]}", b[0] >= 0.74)
            assertTrue("段 $k の上の色が暗い ${"%06X".format(top and 0xFFFFFF)} ${t[0]}", t[0] >= 0.83)
            // 鮮やかすぎない（標準の青の下の色の鮮やかさは 0.2）
            assertTrue("段 $k の色が強すぎる", hypot(b[1], b[2]) <= 0.14 && hypot(t[1], t[2]) <= 0.12)
            // 上の方が明るい（1 本のバーの中でも、下から上へ色が変わって見える）
            assertTrue("段 $k の上と下の差が小さい", t[0] - b[0] >= 0.045)
            assertTrue("段 $k が背景に対して見にくい ${contrast(bottom, background)}", contrast(bottom, background) >= 6.0)
        }
    }

    @Test
    fun redAndPurpleAreOnlyPaleAndPassQuickly() {
        // 赤・紫は見にくいと言われたので、そのあたり（色合い 290〜30°）は淡い色だけで、1 周の 1/4 より短い
        var n = 0
        for (k in 0 until ColorFlow.STEPS) {
            val b = lab(ColorFlow.bottoms[k])
            val hue = (Math.toDegrees(atan2(b[2], b[1])) + 360) % 360
            if (hue >= 290 || hue <= 30) {
                n++
                assertTrue("段 $k の赤・紫が濃い", hypot(b[1], b[2]) <= 0.12 && b[0] >= 0.77)
            }
        }
        assertTrue("赤・紫の時間が長い: $n 段", n < ColorFlow.STEPS / 4)
    }

    @Test
    fun changesSmoothlyAndEvenlyAllTheWayAround() {
        for (colors in listOf(ColorFlow.tops, ColorFlow.bottoms)) {
            var turned = 0.0
            for (k in 0 until ColorFlow.STEPS) {
                val a = lab(colors[k])
                val b = lab(colors[(k + 1) % ColorFlow.STEPS])   // 最後の段の次は最初の段（つなぎ目も同じ）
                val d = ColorFlow.difference(a, b)
                assertTrue("段 $k で急に変わる $d", d <= 0.0105)
                var h = Math.toDegrees(atan2(b[2], b[1]) - atan2(a[2], a[1]))
                if (h > 180) h -= 360
                if (h < -180) h += 360
                turned += h
                // 行ったり来たりしない（8bit の丸めによるわずかな戻りは除く）
                assertTrue("段 $k で色合いが戻る $h", h > -1.5)
            }
            assertEquals("ちょうど 1 周", 360.0, turned, 0.01)
        }
    }

    @Test
    fun colorDependsOnlyOnTimeAndRepeats() {
        assertEquals(0, ColorFlow.tickAt(0))
        assertEquals(ColorFlow.TICKS - 1, ColorFlow.tickAt(ColorFlow.CYCLE_MS - 1))
        assertEquals("1 周で元に戻る", 0, ColorFlow.tickAt(ColorFlow.CYCLE_MS))
        // 何日も動かし続けた端末でも、とばずに 1 つずつ進む
        val from = 40L * 24 * 3600 * 1000
        var last = ColorFlow.tickAt(from)
        for (ms in from until from + ColorFlow.CYCLE_MS step 16) {
            val t = ColorFlow.tickAt(ms)
            val moved = Math.floorMod(t - last, ColorFlow.TICKS)
            assertTrue("$ms で $moved 進んだ", moved <= 1)
            last = t
        }
    }

    @Test
    fun colorsFlowFromLowToHighBands() {
        for (n in listOf(48, 24)) {
            for (tick in 0 until ColorFlow.TICKS) {
                val steps = IntArray(n) { ColorFlow.step(tick, it, n) }
                assertTrue(steps.all { it in 0 until ColorFlow.STEPS })
                // となりの帯とは同じ段か 1 段違い（帯の並びもなめらか）
                for (i in 1 until n) assertTrue(Math.floorMod(steps[i - 1] - steps[i], ColorFlow.STEPS) <= 1)
                // 低音から高音までで、輪の約 1/6
                val width = Math.floorMod(steps[0] - steps[n - 1], ColorFlow.STEPS)
                assertTrue("幅 $width", abs(width - ColorFlow.SPREAD) <= 1)
                // 次の位置では、どの帯も同じ段のままか 1 段進む。色は低い音の帯から高い音の帯へ移る
                for (i in 0 until n) {
                    val next = ColorFlow.step((tick + 1) % ColorFlow.TICKS, i, n)
                    assertTrue(Math.floorMod(next - steps[i], ColorFlow.STEPS) <= 1)
                }
                if (n == 48) for (i in 1 until n) {
                    assertEquals(steps[i - 1], ColorFlow.step((tick + 1) % ColorFlow.TICKS, i, n))
                }
            }
        }
        // 48 本（LED など）と 24 本（なめらかなバーなど）で、同じ場所は同じ色
        for (tick in 0 until ColorFlow.TICKS) for (j in 0 until 24) {
            assertEquals(ColorFlow.step(tick, j * 2, 48), ColorFlow.step(tick, j, 24))
        }
    }
}
