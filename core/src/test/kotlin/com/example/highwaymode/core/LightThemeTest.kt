package com.example.highwaymode.core

import com.example.highwaymode.core.color.ColorFlow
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
 * ライトテーマ（v2.29）: テーマの決め方と、白に近い背景の上での色の見やすさ。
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

    // ================================================================== 色

    /** ライトの地（LightSheet）の色。淡いピンク → 白 → 淡い水色 */
    private val sheet = intArrayOf(0xFFE0EC, 0xFDF0F9, 0xF5F5FF, 0xE6F3FF, 0xD0EAFF)

    private fun lab(c: Int) = ColorFlow.toLab(c and 0xFFFFFF)
    private fun chroma(c: Int) = lab(c).let { hypot(it[1], it[2]) }
    private fun hue(c: Int) = lab(c).let { Math.toDegrees(atan2(it[2], it[1])) }
    private fun hex(c: Int) = "%06X".format(c and 0xFFFFFF)

    /** 地のいちばん見にくい所との、明るさの比 */
    private fun worst(c: Int) = sheet.minOf { LightTones.contrast(c, it) }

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
            assertTrue("${hex(c)} → ${hex(deep)} が地に溶ける ${worst(deep)}", worst(deep) >= 1.9)
            // 下は淡く・上は濃く（暗い地とは反対。動く上の端ほど、地との差が大きい）
            assertTrue("${hex(c)} の上下の差が小さい", lab(soft)[0] - lab(deep)[0] >= 0.13)
            assertTrue("${hex(c)} のピークがバーと見分けにくい", lab(deep)[0] - lab(LightTones.peak(deep))[0] >= 0.12)
            // 再生ボタン: 白い絵が見える
            assertTrue("${hex(c)} のボタンに白い絵が見えない", LightTones.contrast(LightTones.accent(c), 0xFFFFFF) >= 2.8)
        }
    }

    @Test
    fun colorsKeepTheirHue() {
        // 設定で選んだ色・ジャケットの色が、テーマが変わっても同じ色に見える
        forManyColors { c ->
            if (chroma(c) > 0.06) for (t in listOf(LightTones.deep(c), LightTones.soft(c), LightTones.accent(c))) {
                val d = abs(hue(t) - hue(c)).let { if (it > 180) 360 - it else it }
                assertTrue("${hex(c)} → ${hex(t)} の色合いが $d° ずれる", d <= 2.0)
            }
        }
        // 白黒のジャケット・白いバーは、わずかに青い灰色（はっきりした色にはしない）
        for (c in listOf(0x000000, 0x808080, 0xC0C0C0, 0xFFFFFF)) {
            assertTrue(chroma(LightTones.deep(c)) in 0.02..0.035)
            assertEquals(262.0, (hue(LightTones.deep(c)) + 360) % 360, 4.0)
        }
    }

    @Test
    fun gradientWheelIsVisibleAndSmoothOnTheLightSheet() {
        for (k in 0 until ColorFlow.STEPS) {
            val t = ColorFlow.lightTops[k]
            val b = ColorFlow.lightBottoms[k]
            assertTrue("段 $k が地に溶ける ${worst(t)}", worst(t) >= 1.8)
            // 濃い色は目立ちすぎるので使わない（標準の青の下の色は明るさ 0.48）
            assertTrue("段 $k が濃すぎる", lab(t)[0] >= 0.62 && chroma(t) <= 0.18 && lab(b)[0] >= 0.78)
            assertTrue("段 $k の上と下の差が小さい", lab(b)[0] - lab(t)[0] >= 0.10)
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
