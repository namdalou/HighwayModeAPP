package com.example.highwaymode.core.color

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * ライトテーマ（v2.29）の色の作り方: 暗い背景用に作った色（スペアナのバー・再生ボタンなど）から、
 * 白に近い背景で見やすい色を作る。
 *
 * 暗い背景のバーは「下は濃く・上は明るく」で、上ほど背景との差が大きい（動くところが目立つ）。白い背景で同じ見え方に
 * するために、上下を入れ替える: 下は淡い色（[soft]。暗い背景用の上の明るい色から）、上は濃いめの色（[deep]。暗い背景用の
 * 下の濃い色から）。色合いはどちらも元のまま（明るさと鮮やかさだけを、見た目の差がそろう座標（OKLab）で合わせる）ので、
 * 設定で選んだ色・ジャケットの色が、テーマが変わっても同じ色に見える。
 */
object LightTones {

    /** 淡い色（バーの下の方）。暗い背景用の、上の明るい色から作る */
    fun soft(c: Int): Int = tone(c, 0.770, 0.800, 0.060, 0.120)

    /** 濃いめの色（バーの上の方・線）。暗い背景用の、下の濃い色から作る */
    fun deep(c: Int): Int = tone(c, 0.600, 0.660, 0.100, 0.185)

    /** 再生ボタン・再生位置の線の色（上に白い絵を描いても見えるよう、[deep] よりわずかに暗く） */
    fun accent(c: Int): Int = tone(c, 0.600, 0.635, 0.110, 0.185, lift = 0.045)

    /** ピークの色（バーの上の色 [deep] よりさらに濃く。暗い背景では反対に、白に寄せた色） */
    fun peak(deep: Int): Int {
        val p = ColorFlow.toLab(deep and 0xFFFFFF)
        val l = (p[0] - 0.13).coerceAtLeast(0.36)
        return ColorFlow.toRgb(doubleArrayOf(l, p[1] * 0.95, p[2] * 0.95))
    }

    /**
     * 明るさを lo〜hi に、鮮やかさを cMin〜cMax に合わせる（元が明るいほど hi に近い）。
     * 白・灰色・黒は、青みのある灰色にする（白い背景に、色の無い灰色だけだと汚れて見えるため）。
     * @param lift 黄色のあたりだけ、明るさを少し上げる量（黄色は暗くすると濁った色になるため）
     */
    private fun tone(c: Int, lo: Double, hi: Double, cMin: Double, cMax: Double, lift: Double = 0.06): Int {
        val p = ColorFlow.toLab(c and 0xFFFFFF)
        val x = ((p[0] - 0.40) / 0.55).coerceIn(0.0, 1.0)
        val chroma = hypot(p[1], p[2])
        // 色味があるか（0 = 灰色、1 = はっきりした色）
        val w = ((chroma - 0.025) / 0.03).coerceIn(0.0, 1.0)
        val hue = if (w <= 0.0) GRAY_HUE else atan2(p[2], p[1])
        val vivid = (chroma * 1.05).coerceIn(cMin, cMax)
        val ch = GRAY_CHROMA + (vivid - GRAY_CHROMA) * w
        val l = lo + (hi - lo) * x + lift * w * yellowness(hue)
        return ColorFlow.toRgb(doubleArrayOf(l, ch * cos(hue), ch * sin(hue)))
    }

    /** 黄色らしさ（色合い 95° で 1、±50° で 0） */
    private fun yellowness(hue: Double): Double {
        var d = abs(Math.toDegrees(hue) - 95.0)
        if (d > 180.0) d = 360.0 - d
        return if (d >= 50.0) 0.0 else cos(d / 50.0 * Math.PI / 2).pow(2)
    }

    /** 明るさの比（WCAG の計算。1〜21。文字は 4.5 以上、絵・ボタンは 3 以上が目安） */
    fun contrast(a: Int, b: Int): Double {
        val x = luminance(a)
        val y = luminance(b)
        return (max(x, y) + 0.05) / (min(x, y) + 0.05)
    }

    private fun luminance(c: Int): Double =
        0.2126 * linear(c shr 16 and 0xFF) + 0.7152 * linear(c shr 8 and 0xFF) + 0.0722 * linear(c and 0xFF)

    private fun linear(v: Int): Double {
        val x = v / 255.0
        return if (x <= 0.04045) x / 12.92 else ((x + 0.055) / 1.055).pow(2.4)
    }

    /** 灰色に足す青み（色合い 262°・鮮やかさ） */
    private val GRAY_HUE = Math.toRadians(262.0)
    private const val GRAY_CHROMA = 0.028
}
