package com.example.highwaymode.core.speed

import kotlin.math.max
import kotlin.math.sqrt

/**
 * 表示・位置の計算に使う車速のカルマンフィルタ（状態: 速度 v, 前後の加速度の残りのずれ ba）。
 * GPS ドップラー速度・車速信号で更新し、その間は前後の加速度（[InertialSpeed.acceleration]。分かるとき）で速度の変化を追う。
 * GPS も車速信号も無い間（トンネルなど）は、[InertialSpeed] の車速をそのまま使う（[follow]。v2.27）。
 *
 * GPS の速度は受信機が測った時刻のもので、届くまでに遅れがある（0.1〜1.5 秒）。v2.23 までは届いた時点の
 * 速度と比べていたので、加速・減速中は遅れた分だけ引き戻されて、表示の速度が毎秒行ったり来たりした。
 * v2.24 から、最近の速度の記録（[HIST] 件・約 4 秒）から測った時刻の速度を求めて比べる（[updateSpeed] の measuredAt）。
 */
class SpeedFilter {
    var v = 0.0
        private set
    var accelBias = 0.0
        private set
    var initialized = false
        private set

    private var p00 = 100.0
    private var p01 = 0.0
    private var p11 = 0.05 * 0.05
    private var lastT = Long.MIN_VALUE

    // ---- 最近の速度の記録（遅れて届く測定の比較用。v2.24）
    private val histT = LongArray(HIST)
    private val histV = DoubleArray(HIST)
    private var histN = 0
    private var histHead = 0
    /** 最後に遅れを補って比べたときの差 [m/s]（確認用: 測った時刻の速度 − 届いた時点の速度） */
    var lastLagCorrection = 0.0
        private set

    val sigma: Double get() = sqrt(p00.coerceAtLeast(0.0))
    val biasSigma: Double get() = sqrt(p11.coerceAtLeast(0.0))

    /**
     * @param aLong 前後加速度 [m/s²]（前向き正）。取付向きが不明なら null。
     */
    fun predict(aLong: Double?, tNanos: Long) {
        if (lastT == Long.MIN_VALUE || tNanos <= lastT) {
            lastT = tNanos
            return
        }
        val dt = (tNanos - lastT) * 1e-9
        lastT = tNanos
        if (dt > 1.0 || !initialized) {
            record(tNanos)
            return
        }
        if (aLong != null) {
            v = max(0.0, v + (aLong - accelBias) * dt)
            val q00 = 0.25 * 0.25 * dt
            val q11 = 0.002 * 0.002 * dt
            val n00 = p00 - 2 * dt * p01 + dt * dt * p11 + q00
            val n01 = p01 - dt * p11
            p00 = n00
            p01 = n01
            p11 += q11
        } else {
            // 加速度情報なし: 等速仮定で不確かさだけ増やす
            p00 += 0.6 * 0.6 * dt
            p11 += 0.002 * 0.002 * dt
        }
        record(tNanos)
    }

    /** 速度の記録に足す（[HIST_STEP_NS] より細かくは足さず、最後の値を書き換える） */
    private fun record(t: Long) {
        if (t == Long.MIN_VALUE) return
        if (histN > 0) {
            val last = (histHead - 1 + HIST) % HIST
            if (t < histT[last]) return
            if (t - histT[last] < HIST_STEP_NS) {
                histV[last] = v
                return
            }
        }
        histT[histHead] = t
        histV[histHead] = v
        histHead = (histHead + 1) % HIST
        if (histN < HIST) histN++
    }

    /** 時刻 t の速度（記録の範囲外なら NaN） */
    private fun velocityAt(t: Long): Double {
        if (histN < 2) return Double.NaN
        val oldest = (histHead - histN + HIST) % HIST
        if (t < histT[oldest]) return Double.NaN
        var prev = oldest
        for (k in 1 until histN) {
            val i = (oldest + k) % HIST
            if (histT[i] >= t) {
                val span = (histT[i] - histT[prev]).toDouble()
                val f = if (span > 0) (t - histT[prev]) / span else 1.0
                return histV[prev] + (histV[i] - histV[prev]) * f
            }
            prev = i
        }
        return Double.NaN // 記録より新しい（いまの値と比べる）
    }

    /**
     * 速度の測定で更新する。
     * @param measuredAt 測った時刻 [ns]（GPS のように遅れて届く測定。指定しなければ、いまの速度と比べる）
     */
    fun updateSpeed(z: Double, sigmaZ: Double, measuredAt: Long = Long.MIN_VALUE) {
        if (!initialized) {
            v = max(0.0, z)
            p00 = sigmaZ * sigmaZ
            p01 = 0.0
            initialized = true
            record(lastT)
            return
        }
        val r = sigmaZ * sigmaZ
        val s = p00 + r
        // 遅れて届いた測定は、測った時刻の速度と比べ、その差だけいまの速度を直す
        val past = if (measuredAt != Long.MIN_VALUE && lastT != Long.MIN_VALUE && measuredAt < lastT) velocityAt(measuredAt) else Double.NaN
        val ref = if (past.isNaN()) v else past
        lastLagCorrection = if (past.isNaN()) 0.0 else past - v
        val y = z - ref
        val k0 = p00 / s
        val k1 = p01 / s
        val before = v
        v = max(0.0, v + k0 * y)
        // 記録も同じだけ直す（続けて届く測定が、直した後の速度と比べられるように）
        val shift = v - before
        if (shift != 0.0 && histN > 0 && !past.isNaN()) {
            for (k in 0 until histN) {
                val i = (histHead - 1 - k + 2 * HIST) % HIST
                if (histT[i] < measuredAt) break
                histV[i] = max(0.0, histV[i] + shift)
            }
        }
        accelBias = (accelBias + k1 * y).coerceIn(-0.5, 0.5)
        val n00 = (1 - k0) * p00
        val n01 = (1 - k0) * p01
        val n11 = p11 - k1 * p01
        p00 = n00
        p01 = n01
        p11 = n11.coerceAtLeast(1e-10)
        if (lastT != Long.MIN_VALUE) record(lastT)
    }

    /** 停車検出時のゼロ速度更新 */
    fun updateZero() = updateSpeed(0.0, 0.05)

    /** GPS も車速信号も無い間: ほかで推定した車速と不確かさに合わせる（v2.27） */
    fun follow(speed: Double, sigma: Double, tNanos: Long) {
        v = max(0.0, speed)
        p00 = sigma * sigma
        p01 = 0.0
        initialized = true
        if (lastT == Long.MIN_VALUE || tNanos > lastT) lastT = tNanos
        record(lastT)
    }

    /** 不確かさを少なくとも sigma まで広げる（途切れていた GPS が戻ったとき、すぐ GPS の速度に合うように。v2.27） */
    fun loosen(sigma: Double) {
        if (p00 < sigma * sigma) {
            p00 = sigma * sigma
            p01 = 0.0
        }
    }

    fun reset() {
        initialized = false
        v = 0.0
        p00 = 100.0
        p01 = 0.0
        histN = 0
        histHead = 0
    }

    private companion object {
        /** 速度の記録の数と間隔（約 4 秒分） */
        const val HIST = 48
        const val HIST_STEP_NS = 80_000_000L
    }
}
