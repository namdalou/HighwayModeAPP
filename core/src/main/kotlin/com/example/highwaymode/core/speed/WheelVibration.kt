package com.example.highwaymode.core.speed

import com.example.highwaymode.core.audio.Fft
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * タイヤの回転に合わせた、わずかな振動から車速を測る（v2.27）。
 *
 * タイヤのごくわずかな偏り・ゆがみで、車体は「1 回転に 1 回・2 回…」ゆれる。周波数は「回数 × 車速 ÷ タイヤの周長」なので、
 * 加速度センサーとジャイロ（50Hz）の値を直近 [WINDOW_SEC] 秒ぶん周波数に分けると、車速に比例した所に細い山が出る
 * （実際の走行の記録では、60km/h 以上ならほとんどの時間で見える。周長は 1 台ずつ 0.1% まで決まる）。
 * 慣性の計算と違って時間がたってもずれないので、長いトンネルでも車速の誤差がたまらない。
 *
 *  - GPS（または車速信号）で車速が分かっている間に、タイヤの周長と、速さごとの山の強さを覚える（[learn]・[fit]）
 *  - 分からない間は、車速の候補ごとに「山があるはずの所」の強さから、確からしさを求める（[logLikelihood]）
 *
 * 加速・減速で山がぼやけないように、慣性の計算で分かる「窓の中の速さの変化」の分だけ、先に波形の位相を戻しておく。
 * マイクは使わない。センサーの種類・間隔も増やさない（計算だけ）。
 */
internal class WheelVibration {
    /** タイヤの周長（GPS の速度に合わせた値）[m] と、その目立ち方 */
    var circumference = 2.0
        private set
    var score = 0.0
        private set

    /** 周長が決まっている（車速の推定に使える） */
    val ready: Boolean get() = score > MIN_SCORE

    /** 覚えた時間 [s]（いまの重み） */
    var learnedSec = 0.0
        private set

    // 回数・信号ごとの「まわりに比べた強さ」（周波数の番号ごと）
    private val ratio = DoubleArray(ORDERS * CHANNELS * NF)
    /** 1Hz あたりの周波数の番号の数（加速度・ジャイロ） */
    private val binsPerHz = DoubleArray(2)

    // 覚えた強さ: [速さの区分][回数][信号][周長の候補]
    private val table = FloatArray(BINS * ORDERS * CHANNELS * CANDIDATES)
    private val weight = DoubleArray(BINS)
    /** 速さの区分ごとの山の強さ（まわりの何倍か − 1） */
    private val strength = DoubleArray(BINS * ORDERS * CHANNELS)
    private val raw = DoubleArray(BINS * ORDERS * CHANNELS)

    // 作業用
    private val fft = Fft(NF)
    private val re = FloatArray(NF)
    private val im = FloatArray(NF)
    private val y = DoubleArray(NF)
    private val phase = DoubleArray(NF)
    private val sum = DoubleArray(2 * NF + 1)

    fun reset() {
        table.fill(0f)
        weight.fill(0.0)
        strength.fill(0.0)
        circumference = 2.0
        score = 0.0
        learnedSec = 0.0
    }

    /**
     * endNanos までの [WINDOW_SEC] 秒の振動を周波数に分ける。
     * @param deviation 窓の始めから 0.1 秒ごとの「窓の中心の速さで走った場合との、距離の差」[m]（中心で 0）
     * @return 使えたか（値が途切れている・間隔がそろっていないときは false）
     */
    fun analyze(acc: VibrationBuffer, gyro: VibrationBuffer, endNanos: Long, deviation: DoubleArray): Boolean {
        return spectrum(acc, 0, endNanos, deviation) && spectrum(gyro, 1, endNanos, deviation)
    }

    private fun spectrum(b: VibrationBuffer, group: Int, endNanos: Long, deviation: DoubleArray): Boolean {
        val n = b.window(endNanos, WINDOW_SEC)
        if (n == 0 || n > NF) return false
        val skip = b.skipped
        val newest = b.t[b.index(skip)]
        val oldest = b.t[b.index(skip + n - 1)]
        val fs = (n - 1) / ((newest - oldest) * 1e-9)
        val perHz = NF / fs
        binsPerHz[group] = perHz
        val start = endNanos - (WINDOW_SEC * 1e9).toLong()
        // 山のまわり: ±1.5Hz のうち、山そのものの幅を除いた平均と比べる
        val half = (1.5 * perHz).roundToInt()
        val guard = (2.0 / WINDOW_SEC * perHz).roundToInt()
        for (axis in 0..2) {
            val xs = b.x[axis]
            var mean = 0.0
            for (k in 0 until n) mean += xs[b.index(skip + k)]
            mean /= n
            for (k in 0 until n) {
                val i = b.index(skip + n - 1 - k)
                val s = (b.t[i] - start) * 1e-9
                y[k] = (xs[i] - mean) * (0.5 - 0.5 * cos(2 * PI * s / WINDOW_SEC))
                if (axis == 0) {
                    val u = (s / MotionSteps.STEP_SEC).coerceIn(0.0, deviation.size - 1.0)
                    val a = min(u.toInt(), deviation.size - 2)
                    phase[k] = deviation[a] + (deviation[a + 1] - deviation[a]) * (u - a)
                }
            }
            for (m in 0 until ORDERS) {
                val c = -2 * PI * (m + 1) / circumference
                for (k in 0 until n) {
                    val q = c * phase[k]
                    re[k] = (y[k] * cos(q)).toFloat()
                    im[k] = (y[k] * sin(q)).toFloat()
                }
                re.fill(0f, n, NF)
                im.fill(0f, n, NF)
                fft.transform(re, im)
                for (k in 0 until NF) re[k] = re[k] * re[k] + im[k] * im[k]
                sum[0] = 0.0
                for (k in 0 until 2 * NF) sum[k + 1] = sum[k] + re[(k - NF / 2) and (NF - 1)]
                val at = (m * CHANNELS + group * 3 + axis) * NF
                for (k in 0 until NF) {
                    val q = k + NF / 2
                    val around = (sum[q + half + 1] - sum[q - half] - (sum[q + guard + 1] - sum[q - guard])) / (2 * (half - guard))
                    ratio[at + k] = if (around > 0) re[k] / around else 1.0
                }
            }
        }
        return true
    }

    /**
     * 回数 m・信号 c の、周波数 hz での強さ（まわりの何倍か）。
     * [LOW_HZ] より低い所（折り返して見える分も含む）は、坂や車体のゆっくりした動きでいつも強いので、使わない（NaN）。
     * 使うと、一定の速さで長く走ったとき（自動の速度維持など）に「3 回 × 車速 ÷ 周長 = 1 秒に届く回数」となる周長を、本物と取り違える
     */
    private fun at(m: Int, c: Int, hz: Double): Double {
        val perHz = binsPerHz[c / 3]
        val x = hz * perHz
        val turn = x / NF
        if (abs(turn - floor(turn + 0.5)) * NF < LOW_HZ * perHz) return Double.NaN
        val k = floor(x)
        val w = x - k
        val i = k.toInt()
        val o = (m * CHANNELS + c) * NF
        return ratio[o + (i and (NF - 1))] * (1 - w) + ratio[o + ((i + 1) and (NF - 1))] * w
    }

    /** 車速 v（窓の中心）が分かっているとき: 直前の [analyze] の結果を覚える */
    fun learn(v: Double) {
        if (v < MIN_SPEED) return
        val b = min(BINS - 1, (v / BIN_MS).toInt())
        val keep = 1 - 1 / MEMORY_SEC
        val o = b * ORDERS * CHANNELS * CANDIDATES
        for (i in o until o + ORDERS * CHANNELS * CANDIDATES) table[i] = (table[i] * keep).toFloat()
        weight[b] = weight[b] * keep + 1
        learnedSec = weight.sum()
        for (m in 0 until ORDERS) for (c in 0 until CHANNELS) {
            val q = o + (m * CHANNELS + c) * CANDIDATES
            for (j in 0 until CANDIDATES) {
                val r = at(m, c, (m + 1) * v / (C_MIN + j * C_STEP))
                table[q + j] += if (r.isNaN()) 1f else r.toFloat()
            }
        }
    }

    /** 覚えた強さから、周長と、速さの区分ごとの山の強さを決める（10 秒に 1 回くらい） */
    fun fit() {
        val total = DoubleArray(CANDIDATES)
        for (b in 0 until BINS) {
            if (weight[b] <= 3) continue
            val n = weight[b] / WINDOW_OVERLAP
            for (m in 0 until ORDERS) for (c in 0 until CHANNELS) {
                val q = ((b * ORDERS + m) * CHANNELS + c) * CANDIDATES
                for (j in 0 until CANDIDATES) {
                    val s = table[q + j] / weight[b]
                    if (s > 1) total[j] += n * (s - 1 - ln(s))
                }
            }
        }
        var best = 0
        for (j in 1 until CANDIDATES) if (total[j] > total[best]) best = j
        var c0 = C_MIN + best * C_STEP
        if (best in 1 until CANDIDATES - 1) {
            val a = total[best - 1]
            val e = total[best + 1]
            val q = a - 2 * total[best] + e
            if (q < 0) c0 += C_STEP * 0.5 * (a - e) / q
        }
        circumference = c0
        val peak = total[best]
        total.sort()
        score = peak - total[CANDIDATES / 2]

        for (b in 0 until BINS) for (m in 0 until ORDERS) for (c in 0 until CHANNELS) {
            val i = (b * ORDERS + m) * CHANNELS + c
            raw[i] = 0.0
            if (weight[b] <= 0) continue
            var s = 0.0
            for (j in max(0, best - 1)..min(CANDIDATES - 1, best + 1)) s = max(s, table[i * CANDIDATES + j] / weight[b])
            raw[i] = max(0.0, s - 1 - 0.5 / sqrt(max(weight[b] / WINDOW_OVERLAP, 0.3)))
        }
        // あまり走っていない速さの区分は、近い区分の強さを借りる（遅い方へは、速さの 2 乗で弱く）
        for (b in 0 until BINS) for (k in 0 until ORDERS * CHANNELS) {
            val vb = b * BIN_MS + BIN_MS / 2
            var num = 0.0
            var den = 0.0
            for (q in 0 until BINS) {
                if (weight[q] <= 0) continue
                val vq = q * BIN_MS + BIN_MS / 2
                val w = min(weight[q], 60.0) * exp(-2.0 * abs(b - q))
                num += w * raw[q * ORDERS * CHANNELS + k] * min(1.0, (vb / vq) * (vb / vq))
                den += w
            }
            strength[b * ORDERS * CHANNELS + k] = num / (den + 5.0)
        }
    }

    /**
     * 直前の [analyze] の結果から、車速の候補（[SpeedGrid] と同じ並び。窓の中心の速さ）ごとの対数の確からしさを求める。
     * 路面の継ぎ目などの「タイヤではない山」に引っ張られないように、大きさには上限（[CAP]）を付ける。
     */
    fun logLikelihood(out: DoubleArray) {
        val c1 = 1.0 / circumference
        for (i in out.indices) {
            val v = i * SpeedGrid.DV
            if (v < MIN_SPEED) {
                out[i] = 0.0
                continue
            }
            val x = v / BIN_MS - 0.5
            val b = floor(x).toInt()
            val w = x - b
            val b0 = b.coerceIn(0, BINS - 1) * ORDERS * CHANNELS
            val b1 = (b + 1).coerceIn(0, BINS - 1) * ORDERS * CHANNELS
            var l = 0.0
            for (k in 0 until ORDERS * CHANNELS) {
                val s = strength[b0 + k] * (1 - w) + strength[b1 + k] * w
                if (s < 0.05) continue
                val m = k / CHANNELS
                val r = at(m, k % CHANNELS, (m + 1) * v * c1)
                if (r.isNaN()) continue
                // 山が無い所の強さは指数分布。ときどき（[STRAY]）ほかの原因の強い山がある
                val other = STRAY * exp(-r / 6) / 6
                l += ln(((1 - STRAY) * exp(-r / (1 + s)) / (1 + s) + other) / ((1 - STRAY) * exp(-r) + other))
            }
            out[i] = min(ln(MISS + (1 - MISS) * exp(min(l * TEMPER, 40.0))), CAP)
        }
    }

    /** 確認用: 速さの区分ごとの、いちばん強い山の強さ（覚えていない区分は 0） */
    fun strongest(): List<Pair<Int, Double>> {
        val out = ArrayList<Pair<Int, Double>>()
        for (b in 0 until BINS) {
            if (weight[b] < 5) continue
            var s = 0.0
            for (k in 0 until ORDERS * CHANNELS) s = max(s, raw[b * ORDERS * CHANNELS + k])
            out += ((b * BIN_MS + BIN_MS / 2) * 3.6).roundToInt() to s
        }
        return out
    }

    companion object {
        /** 振動を見る窓の長さ [s]（中心は 3 秒前） */
        const val WINDOW_SEC = 6.0
        /** 1 秒ごとに見るときの、重なりの分の割引（独立な回数 = 秒数 ÷ これ） */
        private const val WINDOW_OVERLAP = 3.5
        /** 確からしさを 1 秒ごとに掛けるときの重み */
        const val POWER = 0.5
        /** これより遅いと振動では測れない [m/s] */
        const val MIN_SPEED = 5.0
        /** これより低い周波数の山は使わない [Hz] */
        private const val LOW_HZ = 2.0

        private const val NF = 512
        private const val ORDERS = 3
        private const val CHANNELS = 6
        private const val BINS = 8
        private const val BIN_MS = 5.0
        // 周長の候補: 1.60〜2.40m（軽自動車〜大きな SUV）
        private const val C_MIN = 1.60
        private const val C_STEP = 0.005
        private const val CANDIDATES = 161
        private const val MEMORY_SEC = 300.0
        private const val MIN_SCORE = 8.0
        private const val STRAY = 0.03
        private const val MISS = 0.3
        private const val TEMPER = 0.7
        private const val CAP = 4.0
    }
}
