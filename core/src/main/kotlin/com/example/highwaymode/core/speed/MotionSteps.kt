package com.example.highwaymode.core.speed

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 加速度センサーとジャイロの生の値を、[STEP_NS]（0.1 秒）ごとの平均にそろえる（v2.27）。
 *
 * 2 つのセンサーの値は、時刻も間隔も別々に届く（50Hz を頼んでも、ほかのアプリの都合で 100〜200Hz で届くこともある）。
 * 値と値の間は直線でつなぎ、区切りの時刻で正確に分けて積分するので、間隔が違っても・途中で変わっても同じ結果になる。
 * どちらかの値が [GAP_NS] より長く届かなかったら、続きとは扱わずに最初からそろえ直す（[Sink.onGap]）。
 */
internal class MotionSteps(private val sink: Sink) {

    interface Sink {
        /** 0.1 秒ぶんがそろった（endNanos = 区切りの終わりの時刻。acc・gyro はその間の平均。配列は使い回す） */
        fun onStep(endNanos: Long, acc: DoubleArray, gyro: DoubleArray)

        /** センサーの値が途切れた（次の [onStep] は、その前の続きではない） */
        fun onGap()
    }

    private class Stream {
        var lastT = Long.MIN_VALUE
        val last = DoubleArray(3)
        val sum = DoubleArray(3)
        var cursor = 0L
        val done = Array(QUEUE) { DoubleArray(3) }
        var count = 0L

        fun restart(at: Long) {
            cursor = at
            count = 0L
            sum.fill(0.0)
        }
    }

    private val acc = Stream()
    private val gyro = Stream()
    private var base = Long.MIN_VALUE
    private var emitted = 0L

    fun onAccel(t: Long, x: Double, y: Double, z: Double) = push(acc, gyro, t, x, y, z)

    fun onGyro(t: Long, x: Double, y: Double, z: Double) = push(gyro, acc, t, x, y, z)

    /** センサーを止めたとき: 途中の値を捨てる */
    fun reset() {
        acc.lastT = Long.MIN_VALUE
        gyro.lastT = Long.MIN_VALUE
        base = Long.MIN_VALUE
        emitted = 0L
    }

    private fun push(s: Stream, other: Stream, t: Long, x: Double, y: Double, z: Double) {
        if (s.lastT != Long.MIN_VALUE && t <= s.lastT) return
        val gap = s.lastT != Long.MIN_VALUE && t - s.lastT > GAP_NS
        // 片方のセンサーだけが止まっている
        val stalled = base != Long.MIN_VALUE && s.count - other.count > QUEUE - 3
        if (gap || stalled) {
            if (base != Long.MIN_VALUE) sink.onGap()
            base = Long.MIN_VALUE
            if (stalled) other.lastT = Long.MIN_VALUE
            s.lastT = Long.MIN_VALUE
        }
        if (s.lastT == Long.MIN_VALUE || base == Long.MIN_VALUE) {
            s.lastT = t
            s.last[0] = x; s.last[1] = y; s.last[2] = z
            if (other.lastT != Long.MIN_VALUE && t - other.lastT <= GAP_NS) {
                base = max(t, other.lastT)
                emitted = 0L
                s.restart(base)
                other.restart(base)
            }
            return
        }
        val span = (t - s.lastT).toDouble()
        while (true) {
            val end = base + (s.count + 1) * STEP_NS
            val to = min(t, end)
            if (to > s.cursor) {
                // 台形の面積（区間の両端の値は直線で求める）
                val f0 = (s.cursor - s.lastT) / span
                val f1 = (to - s.lastT) / span
                val m = 0.5 * (f0 + f1)
                val w = (to - s.cursor).toDouble()
                s.sum[0] += (s.last[0] + (x - s.last[0]) * m) * w
                s.sum[1] += (s.last[1] + (y - s.last[1]) * m) * w
                s.sum[2] += (s.last[2] + (z - s.last[2]) * m) * w
                s.cursor = to
            }
            if (t < end) break
            val o = s.done[(s.count % QUEUE).toInt()]
            for (k in 0..2) {
                o[k] = s.sum[k] / STEP_NS
                s.sum[k] = 0.0
            }
            s.count++
        }
        s.lastT = t
        s.last[0] = x; s.last[1] = y; s.last[2] = z
        while (base != Long.MIN_VALUE && emitted < min(acc.count, gyro.count)) {
            val k = (emitted % QUEUE).toInt()
            emitted++
            sink.onStep(base + emitted * STEP_NS, acc.done[k], gyro.done[k])
        }
    }

    companion object {
        /** 区切りの長さ [ns]・[s] */
        const val STEP_NS = 100_000_000L
        const val STEP_SEC = 0.1
        private const val GAP_NS = 300_000_000L
        private const val QUEUE = 32
    }
}

/**
 * 振動を調べるための、直近の生の値（3 軸）。およそ 50Hz にそろえて [CAP] 件（7 秒以上）覚える（v2.27）。
 * 100Hz・200Hz などで届くときは、続く 2 件・4 件…を平均して 1 件にする。
 * 端末が忙しいときなどに値が抜けたら、間を直線で補う（周波数に分けるには、等間隔に並んでいる必要があるため）。
 */
internal class VibrationBuffer {
    val t = LongArray(CAP)
    val x = Array(3) { FloatArray(CAP) }
    var count = 0
        private set
    private var head = 0

    // 届く間隔の平均 [s]
    private var dt = 0.0
    private var seen = 0
    private var lastT = Long.MIN_VALUE
    private val last = DoubleArray(3)
    /** 最後の値の時刻の、ゆらぎをならした時刻からの遅れ [s]（時刻がゆれているだけの値を、抜けたと間違えないように） */
    private var late = 0.0
    /** 間隔が長い（値が抜けたとみなした）ことが続いた回数 */
    private var longRun = 0
    /** 抜けたので補った値の割合（最近の約 1,000 件。確認用） */
    var lost = 0.0
        private set

    // まとめている途中の値
    private var n = 0
    private var need = 1
    private var firstT = 0L
    private var offset = 0.0
    private val sum = DoubleArray(3)

    /** 届く回数（1 秒あたり。確認用） */
    val rateHz: Double get() = if (dt > 0) 1.0 / dt else 0.0

    /** 新しい方から k 番目（0 が最新）の場所 */
    fun index(k: Int): Int = (head - 1 - k + 2 * CAP) % CAP

    fun push(time: Long, a: Double, b: Double, c: Double) {
        if (lastT != Long.MIN_VALUE) {
            val d = (time - lastT) * 1e-9
            if (d <= 0) return
            if (d > 0.3) {
                clear()
            } else {
                var k = if (seen < 20) 1 else max(1, ((late + d) / dt).roundToInt())
                if (k == 1) {
                    longRun = 0
                } else if (++longRun > 5) {     // 抜けたのではなく、届く間隔が長くなった
                    longRun = 0
                    late = 0.0
                    dt = d
                    k = 1
                }
                lost *= 0.999
                if (d <= FILL_MAX_SEC || seen < 20) {
                    late = if (seen < 20) 0.0 else (late + d - k * dt) * 0.9
                    dt += (d / k - dt) / min(++seen, 100)
                    for (i in 1 until k) {
                        val w = i.toDouble() / k
                        add(lastT + ((time - lastT) * w).toLong(), last[0] + (a - last[0]) * w, last[1] + (b - last[1]) * w, last[2] + (c - last[2]) * w)
                        lost += 0.001
                    }
                } else {
                    late = 0.0
                }
            }
        }
        lastT = time
        last[0] = a; last[1] = b; last[2] = c
        add(time, a, b, c)
    }

    private fun add(time: Long, a: Double, b: Double, c: Double) {
        if (n == 0) {
            need = if (seen < 5) 1 else max(1, (TARGET_DT / dt).roundToInt())
            firstT = time
            offset = 0.0
            sum.fill(0.0)
        }
        offset += (time - firstT).toDouble()
        sum[0] += a; sum[1] += b; sum[2] += c
        n++
        if (n < need) return
        t[head] = firstT + (offset / n).toLong()
        for (k in 0..2) x[k][head] = (sum[k] / n).toFloat()
        head = (head + 1) % CAP
        if (count < CAP) count++
        n = 0
    }

    fun clear() {
        count = 0
        head = 0
        n = 0
        lastT = Long.MIN_VALUE
    }

    /**
     * endNanos までの sec 秒に入る件数。間隔がそろっていない（途切れた・届く回数が途中で変わった）ときは 0。
     * 入る範囲は、新しい方から [skipped] 件目から。
     */
    fun window(endNanos: Long, sec: Double): Int {
        var s = 0
        while (s < count && t[index(s)] > endNanos) s++
        skipped = s
        val from = endNanos - (sec * 1e9).toLong()
        var m = 0
        var maxGap = 0L
        while (s + m < count && t[index(s + m)] > from) {
            if (m > 0) maxGap = max(maxGap, t[index(s + m - 1)] - t[index(s + m)])
            m++
        }
        if (m < sec * MIN_RATE || s + m >= count && count < CAP && t[index(s + m - 1)] - from > 60_000_000L) return 0
        val mean = (t[index(s)] - t[index(s + m - 1)]).toDouble() / (m - 1)
        return if (maxGap > mean * 1.7) 0 else m
    }

    var skipped = 0
        private set

    companion object {
        const val CAP = 512
        private const val TARGET_DT = 0.02
        private const val MIN_RATE = 28.0
        /** 抜けた値を補う、間の長さの上限 [s]（これより長い間は、途切れたものとして扱う） */
        private const val FILL_MAX_SEC = 0.11
    }
}

/**
 * 直近 1 秒の「揺れの大きさ」と平均（停車の判定用。v2.27）。
 * ジャイロは平均（ずれ）を引いたばらつきで見る（ずれがあっても判定できるように）。
 */
internal class MotionStats {
    /** ジャイロのばらつき（3 軸の合計）[rad/s]・加速度の大きさのばらつき [m/s²] */
    var gyroStd = Double.NaN
        private set
    var accStd = Double.NaN
        private set
    /** 加速度の、続く値どうしの差の大きさ（ゆっくりした動きを除いた細かい揺れ）[m/s²] */
    var shake = Double.NaN
        private set
    val acc = DoubleArray(3)
    val gyro = DoubleArray(3)
    val valid: Boolean get() = !gyroStd.isNaN()

    fun measure(a: VibrationBuffer, g: VibrationBuffer, endNanos: Long) {
        gyroStd = Double.NaN
        shake = Double.NaN
        val na = a.window(endNanos, 1.0)
        val sa = a.skipped
        val ng = g.window(endNanos, 1.0)
        val sg = g.skipped
        if (na < 10 || ng < 10) return
        var v = 0.0
        for (c in 0..2) {
            var m = 0.0
            var q = 0.0
            for (k in 0 until ng) {
                val y = g.x[c][g.index(sg + k)].toDouble()
                m += y
                q += y * y
            }
            m /= ng
            gyro[c] = m
            v += q / ng - m * m
        }
        var m = 0.0
        var q = 0.0
        acc.fill(0.0)
        for (k in 0 until na) {
            val i = a.index(sa + k)
            val x = a.x[0][i].toDouble()
            val y = a.x[1][i].toDouble()
            val z = a.x[2][i].toDouble()
            acc[0] += x; acc[1] += y; acc[2] += z
            val s = x * x + y * y + z * z
            m += sqrt(s)
            q += s
        }
        for (c in 0..2) acc[c] /= na.toDouble()
        m /= na
        var d = 0.0
        for (c in 0..2) for (k in 1 until na) {
            val e = (a.x[c][a.index(sa + k)] - a.x[c][a.index(sa + k - 1)]).toDouble()
            d += e * e
        }
        shake = sqrt(d / (na - 1))
        gyroStd = sqrt(max(0.0, v))
        accStd = sqrt(max(0.0, q / na - m * m))
    }
}
