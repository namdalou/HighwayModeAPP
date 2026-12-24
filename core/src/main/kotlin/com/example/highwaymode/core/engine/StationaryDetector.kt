package com.example.highwaymode.core.engine

import kotlin.math.sqrt

/**
 * 1 秒窓のジャイロと加速度の標準偏差から「車が止まっているか」を判定する材料を作る。
 * ジャイロは軸ごとに平均を引く（v2.27。v2.26 まではずれを含めた大きさで見ていて、ずれの大きい端末では停車が分からなかった）。
 * （停止中はジャイロのバイアス推定と速度ゼロ更新に使う）
 */
class StationaryDetector {
    private var winStart = Long.MIN_VALUE
    private val gyroSum = DoubleArray(3)
    private var gyroSq = 0.0
    private var gyroN = 0
    private var accSum = 0.0
    private var accSq = 0.0
    private var accN = 0

    var gyroStd = 1.0
        private set
    var accStd = 1.0
        private set
    var hasWindow = false
        private set

    fun onGyro(t: Long, x: Double, y: Double, z: Double) {
        gyroSum[0] += x; gyroSum[1] += y; gyroSum[2] += z
        gyroSq += x * x + y * y + z * z
        gyroN++
        roll(t)
    }

    fun onAccel(t: Long, linearMagnitude: Double) {
        accSum += linearMagnitude
        accSq += linearMagnitude * linearMagnitude
        accN++
        roll(t)
    }

    private fun roll(t: Long) {
        if (winStart == Long.MIN_VALUE) {
            winStart = t
            return
        }
        if (t - winStart < 1_000_000_000L) return
        if (gyroN > 5) {
            var m = 0.0
            for (q in gyroSum) m += (q / gyroN) * (q / gyroN)
            gyroStd = sqrt((gyroSq / gyroN - m).coerceAtLeast(0.0))
        }
        if (accN > 5) {
            val mean = accSum / accN
            accStd = sqrt((accSq / accN - mean * mean).coerceAtLeast(0.0))
        }
        hasWindow = gyroN > 5 || accN > 5
        gyroSum.fill(0.0); gyroSq = 0.0; gyroN = 0
        accSum = 0.0; accSq = 0.0; accN = 0
        winStart = t
    }

    /** センサーを止めたとき: 古い判定材料を捨てる（止まったままの判定が残らないように） */
    fun reset() {
        winStart = Long.MIN_VALUE
        gyroSum.fill(0.0); gyroSq = 0.0; gyroN = 0
        accSum = 0.0; accSq = 0.0; accN = 0
        gyroStd = 1.0
        accStd = 1.0
        hasWindow = false
    }

    /** strict = GPS が無い状況用の厳しい閾値 */
    fun isQuiet(strict: Boolean): Boolean {
        if (!hasWindow) return false
        return if (strict) gyroStd < 0.012 && accStd < 0.05 else gyroStd < 0.03 && accStd < 0.12
    }
}
