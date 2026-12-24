package com.example.highwaymode.core.speed

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 車速の候補（0〜50 m/s、[DV] ごと）の確率（v2.27）。
 *
 * 振動から分かる速さには「まぎらわしい別の候補」があり、平均とばらつきだけのカルマンフィルタでは扱えない。
 * 候補ごとの確率を持ち、慣性の計算（[InertialFilter]）で動かしながら、振動の確からしさ（[WheelVibration]）を掛けていく。
 * 覚えるのは、窓の中心（3 秒前）の車速。
 */
internal class SpeedGrid {
    val p = DoubleArray(SIZE)
    // p の内訳: タイヤの振動の山が見えている場合・見えていない場合（路面が荒いなど）
    private val seen = DoubleArray(SIZE)
    private val hidden = DoubleArray(SIZE)
    private val moved = DoubleArray(SIZE)

    /** [around]・[heaviest] の結果: 確率・平均・分散 */
    var mass = 0.0
        private set
    var mean = 0.0
        private set
    var variance = 0.0
        private set

    fun copyFrom(o: SpeedGrid) {
        o.p.copyInto(p)
        o.seen.copyInto(seen)
        o.hidden.copyInto(hidden)
    }

    /** 正規分布で始める */
    fun set(m: Double, v: Double) {
        var s = 0.0
        for (i in p.indices) {
            val d = i * DV - m
            p[i] = exp(max(-0.5 * d * d / v, -40.0))
            s += p[i]
        }
        for (i in p.indices) {
            p[i] /= s
            seen[i] = p[i] * START
            hidden[i] = p[i] - seen[i]
        }
    }

    /** 内訳から p を作り直す（合計を 1 にする） */
    private fun total() {
        var s = 0.0
        for (i in p.indices) {
            p[i] = seen[i] + hidden[i]
            s += p[i]
        }
        if (s <= 0) return
        for (i in p.indices) {
            p[i] /= s
            seen[i] /= s
            hidden[i] /= s
        }
    }

    /**
     * 1 秒進める: 速さ from → to、from との差は gain 倍（差が limit より大きい分は 1 倍のまま）、標準偏差 blur でぼかす。
     * [LEAK] の確率で、どの速さにもなりうる（見失ったときに戻れるように）。
     */
    fun move(from: Double, to: Double, gain: Double, limit: Double, blur: Double) {
        move(seen, from, to, gain, limit, blur)
        move(hidden, from, to, gain, limit, blur)
        total()
        for (i in p.indices) hidden[i] = hidden[i] * (1 - LEAK) + LEAK / SIZE
        total()
    }

    private fun move(p: DoubleArray, from: Double, to: Double, gain: Double, limit: Double, blur: Double) {
        moved.fill(0.0)
        for (i in p.indices) {
            if (p[i] < 1e-14) continue
            val d = i * DV - from
            val t = (to + d + (gain - 1) * d.coerceIn(-limit, limit)) / DV
            val k = floor(t).toInt()
            val w = t - k
            moved[k.coerceIn(0, SIZE - 1)] += p[i] * (1 - w)
            moved[(k + 1).coerceIn(0, SIZE - 1)] += p[i] * w
        }
        val q = max(blur, 0.03)
        val n = max(1, ceil(3.5 * q / DV).toInt()).coerceAtMost(SIZE)
        val kernel = DoubleArray(n + 1)
        var s = 0.0
        for (k in 0..n) {
            val z = k * DV / q
            kernel[k] = exp(-0.5 * z * z)
            s += if (k == 0) kernel[k] else 2 * kernel[k]
        }
        for (k in 0..n) kernel[k] /= s
        p.fill(0.0)
        for (i in moved.indices) {
            val m = moved[i]
            if (m == 0.0) continue
            p[i] += m * kernel[0]
            for (k in 1..n) {
                p[min(i + k, SIZE - 1)] += m * kernel[k]
                p[max(i - k, 0)] += m * kernel[k]
            }
        }
    }

    /** 測定（値 z・分散 r）を掛ける */
    fun multiply(z: Double, r: Double) {
        if (r <= 0 || r > 1e6) return
        for (i in p.indices) {
            val d = i * DV - z
            val w = exp(max(-0.5 * d * d / r, -30.0))
            seen[i] *= w
            hidden[i] *= w
        }
        total()
    }

    /** 対数の確からしさ × power を掛ける */
    fun weigh(logLikelihood: DoubleArray, power: Double) {
        for (i in p.indices) {
            val w = exp(logLikelihood[i] * power)
            seen[i] *= w
            hidden[i] *= w
        }
        total()
    }

    /**
     * タイヤの振動の、対数の確からしさ × power を掛ける（null = 今回は測れない）。山は、見え続ける・見えないままのことが多いので、
     * 「見えている」場合にだけ掛ける（見えない所で、たまたま出た山に引っ張られないように）
     */
    fun see(logLikelihood: DoubleArray?, power: Double) {
        for (i in p.indices) {
            val a = seen[i] * (1 - LOSE) + hidden[i] * FIND
            val b = seen[i] * LOSE + hidden[i] * (1 - FIND)
            seen[i] = if (logLikelihood == null) a else a * exp(logLikelihood[i] * power)
            hidden[i] = b
        }
        total()
    }

    /** 山が見えている確率 */
    val visible: Double get() = seen.sum()

    /** center ± half の中の確率・平均・分散 */
    fun around(center: Double, half: Double) {
        val a = max(0, ((center - half) / DV).toInt())
        val b = min(SIZE, ((center + half) / DV).toInt() + 2)
        moments(a, max(a, b))
    }

    /** 幅 ±half の中の確率がいちばん大きい所の、確率・平均・分散 */
    fun heaviest(half: Double) {
        val h = (half / DV + 0.5).toInt()
        var s = 0.0
        for (i in 0..min(h, SIZE - 1)) s += p[i]
        var best = -1.0
        var at = 0
        for (i in p.indices) {
            if (s > best) {
                best = s
                at = i
            }
            if (i + h + 1 < SIZE) s += p[i + h + 1]
            if (i - h >= 0) s -= p[i - h]
        }
        for (k in 0..2) {
            moments(max(0, at - h), min(SIZE, at + h + 1))
            val n = (mean / DV + 0.5).toInt()
            if (n == at) break
            at = n
        }
        moments(max(0, at - h), min(SIZE, at + h + 1))
    }

    private fun moments(a: Int, b: Int) {
        var s = 0.0
        var m = 0.0
        for (i in a until b) {
            s += p[i]
            m += p[i] * i * DV
        }
        mass = s
        if (s <= 0) {
            mean = 0.0
            variance = 1e6
            return
        }
        m /= s
        var q = 0.0
        for (i in a until b) {
            val d = i * DV - m
            q += p[i] * d * d
        }
        mean = m
        variance = q / s
    }

    companion object {
        /** 候補の間隔 [m/s] と数 */
        const val DV = 0.1
        const val SIZE = 501
        private const val LEAK = 1e-7
        /** 山が見えなくなる・見えるようになる確率（1 秒あたり）と、はじめに見えている確率 */
        private const val LOSE = 0.03
        private const val FIND = 0.05
        private const val START = 0.5
    }
}
