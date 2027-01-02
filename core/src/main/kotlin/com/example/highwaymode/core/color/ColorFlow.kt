package com.example.highwaymode.core.color

import kotlin.math.PI
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * スペアナの色「グラデーション」（v2.26）: 明るく見やすい色の輪の上を、時間とともにゆっくり進む。
 *
 * 利用者の指示「色が徐々に変化していく。濃い色は目立ちすぎて見えにくいので、明るい青・水色のような見やすい色で。
 * 色・変化のさせ方・速さは、自然で違和感のないように」。
 *
 *  - 色: [STOPS] の明るく淡い色だけ（どの色も、下の色まで明るい。濃い青・赤・紫は使わない）
 *  - 変化のさせ方: 決め手の色を、見た目の差がそろう色の座標（OKLab）の上でなめらかな曲線でつなぎ、
 *    1 段ごとの見た目の差がほぼ同じになるように [STEPS] 段に分ける（途中で濁ったり、急に変わったりしない）。
 *    ピンク・ラベンダーのあたりは少し早く通り過ぎる（赤・紫は見にくいと言われたため）
 *  - 並べ方: 低音から高音までに輪の 1/6（[SPREAD] 段）を並べ、色が低音（左）から高音（右）へ流れる
 *  - 速さ: 1 周 [CYCLE_MS]（72 秒）。1 段は 0.5 秒で、見た目の差は見分けられる差の 1/3 以下
 *
 * 時刻だけで決まるので、スマホ・車の画面・設定画面の見本で同じ色になる。
 *
 * v2.29: 明るい背景（ライトテーマ）用の色の輪（[lightTops]・[lightBottoms]）。色の並び・段の数・進む速さは同じで、
 * 白い背景でも見えるように、中くらいの明るさの色にしてある（淡い色のままだと背景に溶ける）。
 */
object ColorFlow {

    /** 色の輪の段の数 */
    const val STEPS = 144

    /** 低音から高音までに並べる色の幅（段。輪の 1/6） */
    const val SPREAD = 24

    /** 1 周の時間（ミリ秒） */
    const val CYCLE_MS = 72_000L

    /** 1 段をさらに分ける数（帯ごとに、色が次の段へ移る時刻をずらす。全部の帯が一度に変わらないように） */
    private const val SUB = 2

    /** 位置（[tickAt]）の数 */
    const val TICKS = STEPS * SUB

    /** 決め手の色（バーの上・下）と、そのあたりに留まる時間の割合 */
    private class Stop(val top: Int, val bottom: Int, val pace: Double)

    /** 暗い背景（ダークテーマ）用 */
    private val STOPS = arrayOf(
        Stop(0x9AE2FF, 0x5CBEF8, 1.0),   // 水色
        Stop(0xA6CFFF, 0x7DB3FF, 1.0),   // 明るい青
        Stop(0xCDC9FF, 0xB0AAFE, 0.75),  // ラベンダー（淡く）
        Stop(0xFFCBE6, 0xFAACD4, 0.6),   // ピンク（淡く）
        Stop(0xFFD4BC, 0xFFB399, 0.8),   // ピーチ
        Stop(0xFFEBA6, 0xF9CE6C, 1.0),   // 淡い黄色
        Stop(0xDAF4AC, 0xB1DF7E, 1.0),   // 若草色
        Stop(0xA5F3CC, 0x72DFAD, 1.0),   // ミント
        Stop(0x96F0E8, 0x5AD7D3, 1.0)    // アクア
    )

    /**
     * 明るい背景（ライトテーマ）用（v2.29）。並びは [STOPS] と同じ。
     * v2.32 で、白い地でもはっきり見えるように、下の色を中心に濃くした（白との明るさの比は、下が 2 以上・上が 2.8 以上）
     */
    private val LIGHT_STOPS = arrayOf(
        Stop(0x0092D9, 0x47B5F0, 1.0),   // 水色
        Stop(0x387DE6, 0x69A6F3, 1.0),   // 青
        Stop(0x7F6FDF, 0xA197EE, 0.75),  // ラベンダー
        Stop(0xD85695, 0xEC82B1, 0.6),   // ピンク
        Stop(0xE16639, 0xF18F5F, 0.8),   // ピーチ
        Stop(0xCD8D00, 0xE5AB27, 1.0),   // 山吹色
        Stop(0x75A127, 0x97C048, 1.0),   // 若草色
        Stop(0x169F65, 0x45C48A, 1.0),   // ミント
        Stop(0x00999F, 0x30BFC2, 1.0)    // アクア
    )

    /** 段ごとの色（バーの上・下。0xFFRRGGBB。書き換えないこと） */
    val tops = IntArray(STEPS)
    val bottoms = IntArray(STEPS)

    /** 明るい背景用の、段ごとの色（v2.29。書き換えないこと） */
    val lightTops = IntArray(STEPS)
    val lightBottoms = IntArray(STEPS)

    init {
        build(STOPS, tops, bottoms)
        build(LIGHT_STOPS, lightTops, lightBottoms)
    }

    /** 決め手の色から、段ごとの色（上・下）を作る */
    private fun build(stops: Array<Stop>, tops: IntArray, bottoms: IntArray) {
        val n = stops.size
        val top = Array(n) { toLab(stops[it].top) }
        val bottom = Array(n) { toLab(stops[it].bottom) }
        // 決め手の色の間を細かく分けて、曲線の道のり（見た目の差の合計）を測る
        val total = n * FINE
        val pt = Array(total) { curve(top, it) }
        val pb = Array(total) { curve(bottom, it) }
        val way = DoubleArray(total + 1)
        for (i in 0 until total) {
            val j = (i + 1) % total
            way[i + 1] = way[i] + (difference(pt[i], pt[j]) + difference(pb[i], pb[j])) / 2 * pace(stops, i.toDouble() / FINE)
        }
        // 道のりを STEPS 等分する
        var i = 0
        for (k in 0 until STEPS) {
            val want = way[total] * k / STEPS
            while (way[i + 1] <= want) i++
            val f = (want - way[i]) / (way[i + 1] - way[i])
            val j = (i + 1) % total
            tops[k] = toRgb(between(pt[i], pt[j], f))
            bottoms[k] = toRgb(between(pb[i], pb[j], f))
        }
    }

    /** 時刻（ミリ秒）から、いまの位置（0 until [TICKS]） */
    fun tickAt(ms: Long): Int = (Math.floorMod(ms, CYCLE_MS) * TICKS / CYCLE_MS).toInt()

    /**
     * 位置 tick のとき、n 本の帯のうち i 番目（0 = いちばん低い音）の色の段（[tops]・[bottoms] の何番目か）。
     * 低い音の帯ほど先の色で、時間がたつと同じ色が高い音の側へ移っていく
     */
    fun step(tick: Int, i: Int, n: Int): Int =
        Math.floorMod(Math.floorDiv(tick - i * SPREAD * SUB / n, SUB), STEPS)

    // ================================================================== 曲線

    private const val FINE = 64

    /** 決め手の色を通るなめらかな閉じた曲線（Catmull-Rom）の k 番目の点（1 区間を FINE に分けたとき） */
    private fun curve(p: Array<DoubleArray>, k: Int): DoubleArray {
        val n = p.size
        val i = k / FINE
        val t = (k % FINE).toDouble() / FINE
        val a = p[(i + n - 1) % n]
        val b = p[i]
        val c = p[(i + 1) % n]
        val d = p[(i + 2) % n]
        return DoubleArray(3) {
            0.5 * (2 * b[it] + (c[it] - a[it]) * t + (2 * a[it] - 5 * b[it] + 4 * c[it] - d[it]) * t * t +
                (3 * b[it] - a[it] - 3 * c[it] + d[it]) * t * t * t)
        }
    }

    /** 位置 pos（決め手の色の番号）のあたりに留まる時間の割合（決め手の色の間はなめらかにつなぐ） */
    private fun pace(stops: Array<Stop>, pos: Double): Double {
        val n = stops.size
        val i = pos.toInt() % n
        val f = pos - pos.toInt()
        val w = (1 - cos(PI * f)) / 2
        return stops[i].pace * (1 - w) + stops[(i + 1) % n].pace * w
    }

    private fun between(a: DoubleArray, b: DoubleArray, f: Double) = DoubleArray(3) { a[it] + (b[it] - a[it]) * f }

    // ================================================================== 色の座標（OKLab）

    /** 見た目の差（OKLab の距離。0.02 がおよそ見分けられる差） */
    fun difference(a: DoubleArray, b: DoubleArray): Double =
        sqrt((a[0] - b[0]).pow(2) + (a[1] - b[1]).pow(2) + (a[2] - b[2]).pow(2))

    /** 0xRRGGBB → OKLab（明るさ 0〜1・色の 2 つの軸） */
    fun toLab(rgb: Int): DoubleArray {
        val r = linear(rgb shr 16 and 0xFF)
        val g = linear(rgb shr 8 and 0xFF)
        val b = linear(rgb and 0xFF)
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        return doubleArrayOf(
            0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
            1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
            0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
        )
    }

    /** OKLab → 0xFFRRGGBB。画面で出せない色は、明るさと色合いを保ったまま、出せるところまで淡くする */
    internal fun toRgb(lab: DoubleArray): Int {
        var k = 1.0
        if (!displayable(lab, 1.0)) {
            var lo = 0.0
            var hi = 1.0
            repeat(24) {
                val mid = (lo + hi) / 2
                if (displayable(lab, mid)) lo = mid else hi = mid
            }
            k = lo
        }
        val c = toLinear(lab, k)
        return (0xFF shl 24) or (encode(c[0]) shl 16) or (encode(c[1]) shl 8) or encode(c[2])
    }

    private fun displayable(lab: DoubleArray, k: Double): Boolean = toLinear(lab, k).all { it >= -1e-4 && it <= 1.0001 }

    private fun toLinear(lab: DoubleArray, k: Double): DoubleArray {
        val a = lab[1] * k
        val b = lab[2] * k
        val l = (lab[0] + 0.3963377774 * a + 0.2158037573 * b).pow(3)
        val m = (lab[0] - 0.1055613458 * a - 0.0638541728 * b).pow(3)
        val s = (lab[0] - 0.0894841775 * a - 1.2914855480 * b).pow(3)
        return doubleArrayOf(
            4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
            -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
            -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
        )
    }

    private fun linear(v: Int): Double {
        val x = v / 255.0
        return if (x <= 0.04045) x / 12.92 else ((x + 0.055) / 1.055).pow(2.4)
    }

    private fun encode(v: Double): Int {
        val x = v.coerceIn(0.0, 1.0)
        val y = if (x <= 0.0031308) 12.92 * x else 1.055 * x.pow(1 / 2.4) - 0.055
        return (y * 255 + 0.5).toInt().coerceIn(0, 255)
    }
}
