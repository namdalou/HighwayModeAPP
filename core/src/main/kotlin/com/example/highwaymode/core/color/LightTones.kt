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
 * 白い地（[LightGround]）で見やすい色を作る。
 *
 * 暗い背景のバーは「下は濃く・上は明るく」で、上ほど背景との差が大きい（動くところが目立つ）。白い背景で同じ見え方に
 * するために、上下を入れ替える: 下は明るめの色（[soft]。暗い背景用の上の明るい色から）、上は濃いめの色（[deep]。暗い背景用の
 * 下の濃い色から）。色合いはどちらも元のまま（明るさと鮮やかさだけを、見た目の差がそろう座標（OKLab）で合わせる）ので、
 * 設定で選んだ色・ジャケットの色が、テーマが変わっても同じ色に見える。黄色だけは、白い地で見える明るさまで下げると
 * 緑に濁って見えるので、少しだけ山吹色へ寄せる（[warm]）。
 *
 * v2.32 で、全体に濃く・鮮やかにした（v2.31 まではバーの下が淡すぎて、低いバー（下だけが光る）が白い地に溶けていた。
 * 選べる色での白との明るさの比は、下が 1.5〜2.0 → 2.1〜2.7、上が 2.7〜4.2 → 3.4〜5.0）。
 */
object LightTones {

    /**
     * 明るめの色（バーの下の方）。暗い背景用の、上の明るい色から作る
     * @param pair 同じバーの、暗い背景用の下の濃い色。暖かい色では、下の段の色合いをこの色から [WARM_SPREAD] までにする
     *   （「オレンジ」は上の明るい色が黄色寄りなので、そのままだと白い地の低いバーが「黄色」「ゴールド」と見分けられない）
     */
    fun soft(c: Int, pair: Int = c): Int = tone(c, 0.705, 0.731, 0.105, 0.155, lift = 0.040, limit = pair)

    /** 濃いめの色（バーの上の方・線）。暗い背景用の、下の濃い色から作る */
    fun deep(c: Int): Int = tone(c, 0.565, 0.611, 0.128, 0.200, lift = 0.050)

    /** 再生ボタン・再生位置の線の色（上に白い絵を描く） */
    fun accent(c: Int): Int = tone(c, 0.575, 0.615, 0.120, 0.190, lift = 0.040)

    /**
     * ピークの色（バーの上の色 [deep] より少し濃く。暗い背景では反対に、白に寄せた色）。
     * v2.31 までは黒に近い紺・茶色まで濃くしていて、細い線だけが目立ち、暗いジャケットの上では見えなかった
     */
    fun peak(deep: Int): Int {
        val p = ColorFlow.toLab(deep and 0xFFFFFF)
        val l = (p[0] - 0.095).coerceAtLeast(0.40)
        return ColorFlow.toRgb(doubleArrayOf(l, p[1], p[2]))
    }

    /**
     * 明るさを lo〜hi に、鮮やかさを cMin〜cMax に合わせる（元が明るいほど hi に近い）。
     * 白・灰色・黒は、青みのある灰色にする（白い背景に、色の無い灰色だけだと汚れて見えるため）。
     * @param lift 黄色のあたりだけ、明るさを少し上げる量（黄色は暗くすると濁った色になるため）
     * @param limit 暖かい色の色合いを、この色から離しすぎない（[soft]）
     */
    private fun tone(c: Int, lo: Double, hi: Double, cMin: Double, cMax: Double, lift: Double, limit: Int = c): Int {
        val p = ColorFlow.toLab(c and 0xFFFFFF)
        val x = ((p[0] - 0.40) / 0.55).coerceIn(0.0, 1.0)
        val chroma = hypot(p[1], p[2])
        // 色味があるか（0 = 灰色、1 = はっきりした色）
        val w = ((chroma - 0.025) / 0.03).coerceIn(0.0, 1.0)
        val hue = if (w <= 0.0) GRAY_HUE else near(Math.toDegrees(atan2(p[2], p[1])), limit)
        val vivid = (chroma * 1.05).coerceIn(cMin, cMax)
        val ch = GRAY_CHROMA + (vivid - GRAY_CHROMA) * w
        val l = lo + (hi - lo) * x + lift * w * yellowness(hue)
        val h = Math.toRadians(if (w <= 0.0) hue else warm(hue))
        return ColorFlow.toRgb(doubleArrayOf(l, ch * cos(h), ch * sin(h)))
    }

    /** 黄色らしさ（色合い 95° で 1、±50° で 0） */
    private fun yellowness(hue: Double): Double {
        var d = abs(hue - 95.0)
        if (d > 180.0) d = 360.0 - d
        return if (d >= 50.0) 0.0 else cos(d / 50.0 * Math.PI / 2).pow(2)
    }

    /**
     * 黄色（色合い [WARM_FROM]〜[WARM_TO]）を山吹色へ寄せる。純粋な黄色（110°）は約 89° に。
     * 黄緑（[WARM_TO] から先）・ゴールド（[WARM_FROM] まで）は変えない（間はつながるので、虹色の並びも途切れない）
     */
    private fun warm(hue: Double): Double = when {
        hue <= WARM_FROM || hue >= WARM_TO -> hue
        hue <= WARM_MID -> WARM_FROM + (hue - WARM_FROM) * WARM_KEEP
        else -> {
            val y = WARM_FROM + (WARM_MID - WARM_FROM) * WARM_KEEP
            y + (hue - WARM_MID) * (WARM_TO - y) / (WARM_TO - WARM_MID)
        }
    }

    /** 暖かい色（赤〜黄色）の色合い hue を、色 c の色合いから黄色の側へ [WARM_SPREAD] までにする */
    private fun near(hue: Double, c: Int): Double {
        if (hue < 30.0 || hue > 115.0) return hue
        val p = ColorFlow.toLab(c and 0xFFFFFF)
        val from = Math.toDegrees(atan2(p[2], p[1]))
        return if (from in 15.0..hue) min(hue, from + WARM_SPREAD) else hue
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

    /** 灰色に足す青み（色合い（度）・鮮やかさ） */
    private const val GRAY_HUE = 262.0
    private const val GRAY_CHROMA = 0.028

    /** 山吹色へ寄せる色合いの範囲（度）と、[WARM_MID] までに残す割合 */
    private const val WARM_FROM = 84.0
    private const val WARM_MID = 112.0
    private const val WARM_TO = 128.0
    private const val WARM_KEEP = 0.2

    /** 暖かい色で、バーの下の段が上の段から黄色の側へ離れてよい色合い（度） */
    private const val WARM_SPREAD = 24.0
}
