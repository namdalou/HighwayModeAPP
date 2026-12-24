package com.example.highwaymode.core.speed

import java.util.Locale
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * GPS も車速信号も無い間（長いトンネルなど）の車速の推定（v2.27）。
 *
 * v2.26 までは、Android の「重力センサー」で重力を引いた加速度を足していた。重力センサーは車の加速も 1 秒ほどで重力とみなすので、
 * 加速・減速がほとんど残らず、実際の車速とのずれがだんだん大きくなった。いまは、加速度センサーとジャイロの生の値から:
 *
 *  1. **慣性の計算**（[InertialFilter]）: ジャイロで傾きを追いながら重力を引き、前後の加速度を足していく。
 *     カーブでは「横の加速度 ÷ 旋回の速さ」から車速そのものも分かるので、ずれが直る
 *  2. **タイヤの回転の振動**（[WheelVibration]）: 車速に比例した細かい振動の周波数から、車速を直接測る（時間がたってもずれない）
 *  3. **停車の検知**: 揺れが止まったら車速 0 にし、ジャイロのずれと重力の向きも取り直す
 *
 * を 1 つの確率の計算（[SpeedGrid]）にまとめる。前向きの軸（スマホがどう取り付けられているか）・ジャイロのずれ・タイヤの周長は、
 * GPS（または車速信号）で車速が分かっている間に自動で覚える。取り付けが変わったら覚え直す。
 *
 * 本当に使えるかは走りながら確かめる: GPS が届いている間、ときどき「GPS を使わなかったことにした計算」（試し）を並べて動かし、
 * GPS と比べる（[trialSummary]）。合わないスマホ・置き方では [ready] にならず、これまでの計算のまま。
 *
 * センサーの種類・間隔は増やさない（計算だけ）。スレッド安全ではない（エンジンと同じスレッドで呼ぶ）。
 */
class InertialSpeed {

    private enum class Phase {
        /** 傾きを取る（1 秒ぶんの平均） */
        LEVELING,
        /** 前向きの軸を覚えている */
        AXIS,
        /** 計算できる */
        READY
    }

    // ---- 入力をそろえる
    private val vibAcc = VibrationBuffer()
    private val vibGyro = VibrationBuffer()
    private val steps = MotionSteps(object : MotionSteps.Sink {
        override fun onStep(endNanos: Long, acc: DoubleArray, gyro: DoubleArray) = step(endNanos, acc, gyro)
        override fun onGap() = lostMotion()
    })
    private val stats = MotionStats()

    // ---- 計算
    private val main = Track()
    private val trial = Track()
    private val wheel = WheelVibration()
    private val likelihood = DoubleArray(SpeedGrid.SIZE)
    private val deviation = DoubleArray(WINDOW_STEPS + 1)

    private var phase = Phase.LEVELING
    private var stepT = Long.MIN_VALUE
    private var inSecond = 0
    private var seconds = 0L

    // ---- 傾き（LEVELING）
    private val levelSum = DoubleArray(3)
    private var levelN = 0
    /** 取り付けの向き（前向きの軸を覚えたときの上向き） */
    private val mountUp = DoubleArray(3)
    private var axisKnown = false
    private var tiltedSec = 0
    /** 取り付けの前後の傾き（重力の前向きの成分の長い平均）[m/s²] */
    private var mountPitch = 0.0
    private var mountPitchN = 0

    // ---- 前向きの軸の学習（AXIS）。0.1 秒ごとの「加速度 − 重力（測った値による直しを含まない）」と左回りの角速度
    private val histT = LongArray(HISTORY)
    private val histA = Array(3) { DoubleArray(HISTORY) }
    private val histR = DoubleArray(HISTORY)
    private var histN = 0
    /** 重力の「測った値による直し」の積み上げ */
    private val corrected = DoubleArray(3)
    private val interval = DoubleArray(3)
    private var axisSec = 0.0
    private var axisMotion = 0.0
    private var axisMisfit = 0

    // ---- 測った車速（GPS・車速信号）
    private class Measured(val v: Double, val sigma: Double, val t: Long, val source: Int)
    private val pending = ArrayDeque<Measured>()
    /** 最後に使った車速の、届いた時点の [stepT]・測った時刻・値 */
    private var speedAt = Long.MIN_VALUE
    private var lastMeasured: Measured? = null
    private var rejected = 0
    /** 測った車速の、遅れと誤差の見積もり（GPS・車速信号） */
    private val sources = arrayOf(SourceQuality(0.25), SourceQuality(0.2))

    // ---- 軸が合っているかの見張り（測った加速度と計算した加速度の相関）
    private var pairFrom: Measured? = null
    private var sXY = 0.0
    private var sXX = 0.0
    private var sYY = 0.0
    private var readyT = Long.MIN_VALUE
    /** 前向きの軸を覚え直した回数・計算がこわれて最初からやり直した回数（確認用） */
    private var axisLost = 0
    private var broken = 0

    // ---- 試し（GPS を使わなかったことにした計算）
    private var trialSec = -1
    private var restSec = 0
    private var trialWheel = true
    private var trialNo = 0
    private val trials = arrayOf(TrialLog(), TrialLog())

    // ---- 途切れた区間の記録（確認用）
    private var outageFrom = Long.MIN_VALUE
    private var outageTravel = 0.0
    private var lastOutage: String? = null

    /** 計算に使えるか（前向きの軸・傾きが分かっていて、試しの結果も悪くない） */
    val ready: Boolean
        get() = phase == Phase.READY && readyT != Long.MIN_VALUE && (main.coasting || stepT - readyT > READY_AFTER_NS) && trialsOk &&
            main.f.x[InertialFilter.V].isFinite()

    /** GPS も車速信号も使わずに計算している */
    val coasting: Boolean get() = main.coasting

    /** いまの車速 [m/s] と不確かさ */
    val speed: Double get() = max(0.0, main.f.x[InertialFilter.V])
    val sigma: Double
        get() = sqrt(main.f.variance(InertialFilter.V) + 0.01) + (if (main.coasting && main.away > 0) 2.0 else 0.0)

    /** 前後の加速度（直前の 0.1 秒の平均）[m/s²]。使えなければ null */
    val acceleration: Double? get() = if (ready) main.f.accel else null

    /** 停車していると判定した（揺れが止まって 3 秒） */
    val stopped: Boolean get() = phase == Phase.READY && main.still.confirmed

    /** 計算の最後の時刻 [ns] */
    val time: Long get() = stepT

    // ------------------------------------------------------------------ 入力

    /** 加速度センサー（重力を含む生の値）[m/s²] */
    fun onAccel(t: Long, x: Double, y: Double, z: Double) {
        if (!usable(x, y, z, ACC_MAX)) return
        vibAcc.push(t, x, y, z)
        steps.onAccel(t, x, y, z)
    }

    /**
     * ジャイロ [rad/s]。端末が途中でずれの補正を変えると計算が乱れるので、補正の無い値（TYPE_GYROSCOPE_UNCALIBRATED。
     * 始めたときの補正の値を引いたまま変えないもの）を渡すのがよい
     */
    fun onGyro(t: Long, x: Double, y: Double, z: Double) {
        if (!usable(x, y, z, GYRO_MAX)) return
        vibGyro.push(t, x, y, z)
        steps.onGyro(t, x, y, z)
    }

    /**
     * 測った車速（GPS のドップラー速度・車速信号）。
     * @param measuredAt 測った時刻 [ns]（届いた時刻ではない）
     */
    fun onSpeed(v: Double, sigma: Double, measuredAt: Long, fromVehicle: Boolean = false) {
        if (stepT == Long.MIN_VALUE || !usable(v, sigma, 0.0, SPEED_MAX)) return
        if (pending.size >= 8) pending.removeFirst()
        pending.addLast(Measured(max(0.0, v), sigma, measuredAt, if (fromVehicle) 1 else 0))
        drain()
    }

    /** センサーを止めた（電池の節約）。覚えた軸・周長は残す */
    fun onPause() {
        steps.reset()
        vibAcc.clear()
        vibGyro.clear()
        lostMotion()
    }

    /** 値が途切れた: 傾きを取り直す（取り付けが同じなら、前向きの軸はそのまま使う） */
    private fun lostMotion() {
        relevel()
        stepT = Long.MIN_VALUE
        pending.clear()
        speedAt = Long.MIN_VALUE
    }

    /** 計算がこわれた（ふつうは起きない）: 覚えた傾き・軸・ジャイロのずれを捨てて、最初からやり直す */
    private fun startOver() {
        broken++
        main.f.clear()
        trial.f.clear()
        axisKnown = false
        lastMeasured = null
        lostMotion()
    }

    private fun relevel() {
        phase = Phase.LEVELING
        levelN = 0
        levelSum.fill(0.0)
        inSecond = 0
        histN = 0
        main.restart()
        trialSec = -1
        restSec = 0
        pairFrom = null
        outageFrom = Long.MIN_VALUE
    }

    // ------------------------------------------------------------------ 0.1 秒ごと

    private fun step(end: Long, acc: DoubleArray, gyro: DoubleArray) {
        stepT = end
        val f = main.f
        val w = sqrt(sq(gyro[0] - f.x[InertialFilter.B]) + sq(gyro[1] - f.x[InertialFilter.B + 1]) + sq(gyro[2] - f.x[InertialFilter.B + 2]))
        if (phase == Phase.LEVELING) {
            leveling(acc, w)
            return
        }
        if (w > HANDLED_RATE) {        // 車ではありえない速さで回った = 手で持って動かしている
            relevel()
            return
        }
        if (inSecond == 0) {
            main.begin()
            if (trialSec >= 0) trial.begin()
        }
        main.step(acc, gyro, phase == Phase.READY)
        if (trialSec >= 0) trial.step(acc, gyro, true)
        if (phase == Phase.AXIS) remember(end, acc, gyro)
        drain()
        if (++inSecond == 5) {
            half()
        } else if (inSecond == 10) {
            inSecond = 0
            seconds++
            second()
        }
    }

    private fun leveling(acc: DoubleArray, w: Double) {
        if (w > CALM_RATE) {
            levelN = 0
            levelSum.fill(0.0)
            return
        }
        for (k in 0..2) levelSum[k] += acc[k]
        if (++levelN < 10) return
        for (k in 0..2) levelSum[k] /= 10.0
        val f = main.f
        val v = lastMeasured?.v ?: 0.0
        val bias = f.x.copyOfRange(InertialFilter.B, InertialFilter.B + 3)
        f.init(v, levelSum)
        // ジャイロのずれは、前に求めた値から（ゆっくりしか変わらない）
        for (k in 0..2) f.x[InertialFilter.B + k] = bias[k]
        inSecond = 0
        f.geometry()
        if (axisKnown && angle(f.up, mountUp) < SAME_MOUNT_DEG) {
            f.inflate(InertialFilter.E, 0.1)
            startReady()
        } else {
            startAxis()
        }
    }

    // ------------------------------------------------------------------ 前向きの軸

    private fun startAxis() {
        phase = Phase.AXIS
        axisKnown = false
        histN = 0
        axisSec = 0.0
        axisMotion = 0.0
        axisMisfit = 0
        pairFrom = null
        trialSec = -1
        for (t in trials) t.clear()
        // 仮の軸（車速の計算には使わない）: 上向きといちばん離れたスマホの軸
        val f = main.f
        f.geometry()
        var k = 0
        for (i in 1..2) if (abs(f.up[i]) < abs(f.up[k])) k = i
        f.axis.fill(0.0)
        f.axis[k] = 1.0
        f.startLearning()
    }

    /** 重力の「測った値による直し」を数えながら、f を呼ぶ */
    private inline fun correcting(f: () -> Unit) {
        val x = main.f.x
        val a = x[InertialFilter.G]
        val b = x[InertialFilter.G + 1]
        val c = x[InertialFilter.G + 2]
        f()
        corrected[0] += x[InertialFilter.G] - a
        corrected[1] += x[InertialFilter.G + 1] - b
        corrected[2] += x[InertialFilter.G + 2] - c
    }

    /** 加速度から重力を引いた残りと、左回りの角速度を覚えておく（測った車速は遅れて届くため） */
    private fun remember(end: Long, acc: DoubleArray, gyro: DoubleArray) {
        val f = main.f
        val i = histN % HISTORY
        f.geometry()
        var r = 0.0
        for (k in 0..2) {
            histA[k][i] = acc[k] - (f.x[InertialFilter.G + k] - corrected[k])
            r += f.up[k] * (gyro[k] - f.x[InertialFilter.B + k])
        }
        histT[i] = end
        histR[i] = r
        histN++
    }

    /** 測った車速の変化（前後）・車速 × 旋回（左右）と、スマホの加速度を比べて、前向きの向きを求める */
    private fun learnAxis(m: Measured) {
        val from = pairFrom
        if (from == null || from.source != m.source) {
            pairFrom = m
            return
        }
        val dt = (m.t - from.t) * 1e-9
        if (dt < AXIS_INTERVAL_SEC) return
        pairFrom = m
        if (dt > 4.0) return
        val shift = sources[m.source].lagNanos
        val t0 = from.t - shift
        val t1 = m.t - shift
        var n = 0
        var r = 0.0
        interval.fill(0.0)
        for (i in 0 until min(histN, HISTORY)) {
            val mid = histT[i] - MotionSteps.STEP_NS / 2
            if (mid <= t0 || mid > t1) continue
            for (k in 0..2) interval[k] += histA[k][i]
            r += histR[i]
            n++
        }
        if (n < dt * 10 * 0.8) return
        val f = main.f
        for (k in 0..2) interval[k] = interval[k] / n + f.x[InertialFilter.G + k] - corrected[k]
        r /= n
        val along = (m.v - from.v) / dt
        val speed = 0.5 * (m.v + from.v)
        val side = speed * r
        var chi = 0.0
        correcting { chi = f.learnAxis(interval, along, side, speed, AXIS_SIGMA * AXIS_SIGMA) }
        axisSec += dt
        axisMotion += (along * along + side * side) * dt
        axisMisfit = if (chi > 30) axisMisfit + 1 else 0
        if (axisMisfit >= 3) {      // 合わなくなった（途中で置き方が変わったなど）: 覚え直す
            startAxis()
            return
        }
        // 一定の速さで走り続けていて手がかりが少ないときは、少しあいまいでも始める（残りの左右のずれは、走りながら直る）
        val limit = min(AXIS_LATE_SIGMA, AXIS_MAX_SIGMA * (1 + max(0.0, axisSec - 60) / 120))
        if (axisSec < 8 || axisMotion < AXIS_MIN_MOTION || f.learnedSigma > limit) return
        if (f.learnedLength !in 0.55..1.4) {
            if (axisSec > 120 && f.learnedSigma < AXIS_MAX_SIGMA / 2) startAxis()
            return
        }
        settleAxis()
    }

    /** 前向きの軸を決めて、計算を始める */
    private fun settleAxis() {
        val f = main.f
        f.finishLearning()
        axisKnown = true
        f.geometry()
        f.up.copyInto(mountUp)
        mountPitch = f.pitchG
        mountPitchN = 0
        startReady()
    }

    private fun startReady() {
        phase = Phase.READY
        readyT = stepT
        tiltedSec = 0
        sXY = 0.0; sXX = 0.0; sYY = 0.0
        pairFrom = null
        trialSec = -1
        restSec = 0
        main.slow = main.f.x[InertialFilter.V]
    }

    // ------------------------------------------------------------------ 測った車速

    private fun drain() {
        while (pending.isNotEmpty()) {
            val m = pending.first()
            if (m.t - sources[m.source].lagNanos > stepT && m.t - stepT < 2_000_000_000L) return
            pending.removeFirst()
            if (phase != Phase.LEVELING) measured(m) else lastMeasured = m
        }
    }

    /**
     * 測った車速の質:
     *  - 遅れ: 受信機や車の中の平滑化で、知らされた時刻より少し前の車速になっている（GPS で 0.2〜0.3 秒ほど）。
     *    2 秒間の速さの変化を、慣性の計算を少しずつずらしたものと比べて、いちばん合うずれを探す
     *  - 誤差: 端末が知らせる誤差は、実際より大きい・小さいことが多い。慣性の計算との食い違いから何倍かを合わせる
     */
    private class SourceQuality(private val usual: Double) {
        private val misfit = DoubleArray(17)
        private var weight = 0.0
        var lag = usual
            private set
        var scale = 1.0
            private set
        private var variance = 1.0

        val lagNanos: Long get() = (lag * 1e9).toLong()

        /** 候補 k の遅れ [s] */
        fun candidate(k: Int) = -0.2 + 0.1 * k
        val candidates: Int get() = misfit.size

        /** 変化の差（候補ごと。errors は使い回しの配列）を足す */
        fun addMisfit(errors: DoubleArray) {
            for (k in misfit.indices) misfit[k] = misfit[k] * 0.995 + errors[k]
            weight = weight * 0.995 + 1
            if (weight < 10) return
            // 手がかりが少ない間は、ふつうの遅れの近くに
            fun cost(k: Int) = misfit[k] + 0.3 * (candidate(k) - usual) * (candidate(k) - usual)
            var b = 0
            for (k in misfit.indices) if (cost(k) < cost(b)) b = k
            var t = candidate(b)
            if (b in 1 until misfit.size - 1) {
                val q = cost(b - 1) - 2 * cost(b) + cost(b + 1)
                if (q > 1e-9) t += 0.05 * (cost(b - 1) - cost(b + 1)) / q
            }
            lag += (t - lag) * 0.1
        }

        /** 予測との差 y（計算の側の分散 own、知らされた誤差 sigma）*/
        fun addError(y: Double, own: Double, sigma: Double) {
            val e = ((y * y - own) / (sigma * sigma)).coerceIn(0.0, 9.0)
            variance += (e - variance) * 0.03
            scale = sqrt(variance).coerceIn(0.4, 2.0)
        }
    }

    private val lagErrors = DoubleArray(17)

    private fun measured(m: Measured) {
        val f = main.f
        val q = sources[m.source]
        val at = m.t - q.lagNanos
        if (!main.locate(at)) return
        val a = main.atFrom
        val b = main.atTo
        val w = main.atWeight
        val before = (1 - w) * f.x[a] + w * f.x[b]
        val sigma = max(m.sigma * q.scale, MIN_SPEED_SIGMA)
        val e = f.measureSpeed(a, b, w, m.v, sigma * sigma, SPEED_GATE)
        if (e > SPEED_GATE) {
            // 大きく合わない: 1〜2 回だけなら測った値の間違いとみなす。続くなら計算の方を直す
            if (++rejected < 3) return
            f.jumpSpeed(m.v - before, 1.0)
            if (phase == Phase.READY) for (k in 0..2) f.inflate(InertialFilter.G + k, 0.3)
        }
        rejected = 0
        speedAt = stepT
        if (main.coasting) {
            endCoasting(m.v - before)
        } else if (phase == Phase.READY && stepT - readyT > READY_AFTER_NS) {
            q.addError(m.v - before, f.lastPredicted, m.sigma)
        }
        lastMeasured = m
        if (phase == Phase.AXIS) learnAxis(m) else watchAxis(m)
    }

    /** 測った加速度と計算した加速度が合っているかを見張る。合わなければ前向きの軸を覚え直す。遅れもここで合わせる */
    private fun watchAxis(m: Measured) {
        val from = pairFrom
        if (from == null || from.source != m.source) {
            pairFrom = m
            return
        }
        val dt = (m.t - from.t) * 1e-9
        if (dt < 1.7) return
        pairFrom = m
        if (dt > 4.0) return
        val q = sources[m.source]
        var known = true
        for (k in 0 until q.candidates) {
            val l = (q.candidate(k) * 1e9).toLong()
            val d = main.shapeAt(m.t - l) - main.shapeAt(from.t - l) - (m.v - from.v)
            if (d.isNaN()) known = false
            lagErrors[k] = min(d * d, 1.0)
        }
        if (known) q.addMisfit(lagErrors)
        val shift = sources[m.source].lagNanos
        val u0 = main.shapeAt(from.t - shift)
        val u1 = main.shapeAt(m.t - shift)
        if (u0.isNaN() || u1.isNaN()) return
        val x = (u1 - u0) / dt
        val y = (m.v - from.v) / dt
        val keep = 1 - dt / WATCH_MEMORY_SEC
        sXY = sXY * keep + x * y * dt
        sXX = sXX * keep + x * x * dt
        sYY = sYY * keep + y * y * dt
        if (sYY > WATCH_MIN_MOTION && watchCorrelation() < WATCH_MIN_CORR) {
            axisLost++
            startAxis()
        }
    }

    private fun watchCorrelation(): Double = if (sXX * sYY > 1e-12) sXY / sqrt(sXX * sYY) else 1.0

    // ------------------------------------------------------------------ 1 秒ごと

    /** 測った車速が届いている */
    private val fresh: Boolean get() = speedAt != Long.MIN_VALUE && stepT - speedAt <= COAST_AFTER_NS

    /** 1 秒の中ほど: 停車の判定だけ（短い停車も分かるように、0.5 秒ごとに直近 1 秒を見る） */
    private fun half() {
        stats.measure(vibAcc, vibGyro, stepT)
        if (phase == Phase.AXIS) {
            correcting { main.judgeStill(fresh) }
        } else {
            main.judgeStill(fresh)
            if (trialSec >= 0) trial.judgeStill(false)
        }
    }

    private fun second() {
        stats.measure(vibAcc, vibGyro, stepT)
        shake.add(stats.shake)
        val f = main.f
        val fresh = fresh
        if (fresh) learnQuiet()
        // 覚えている途中で測った車速が途切れた: だいたい分かっていれば、その向きで計算を始める（不確かさは引き継ぐ）
        if (phase == Phase.AXIS && !fresh && pairFrom != null && axisSec >= 8 &&
            f.learnedSigma < AXIS_ROUGH_SIGMA && f.learnedLength in 0.5..1.6
        ) settleAxis()
        if (phase == Phase.AXIS) {
            // 測った車速があるときは [learnAxis] で傾きも直る。無いときは加速度の平均がほぼ重力とみなす
            if (!fresh || pairFrom == null) correcting { f.levelUnknown(main.meanAcc) }
            correcting { main.judgeStill(fresh) }
            if (!f.healthy()) startOver()
            return
        }
        if (!fresh && !main.coasting) startCoasting()
        main.finish(fresh)
        if (!f.healthy()) {
            startOver()
            return
        }
        if (main.coasting) {
            outageTravel += speed
            trialSec = -1
            restSec = 0
        } else {
            main.slow += (f.x[InertialFilter.V] - main.slow) / 60
            mountPitchN++
            mountPitch += (f.pitchG - mountPitch) / min(300, mountPitchN)
            if (fresh) shake.learn(f.x[InertialFilter.V3])
            if (f.x[InertialFilter.V3] > 6.0 && f.variance(InertialFilter.V3) < 0.09 && main.shape(deviation) &&
                wheel.analyze(vibAcc, vibGyro, stepT, deviation)
            ) {
                wheel.learn(f.x[InertialFilter.V3])
                if (seconds % 10 == 0L) wheel.fit()
            }
            runTrial()
        }
        keepAxis()
        watchMount()
    }

    /** 左右のずれが大きくなったら、覚えた軸の方に移す（小さい角度の近似のため） */
    private fun keepAxis() {
        val f = main.f
        val e = f.x[InertialFilter.E]
        if (abs(e) < 0.08) return
        f.geometry()
        // 前向き（ずれを足したもの）を新しい軸にする。軸の上下の成分はそのまま
        f.forward.copyInto(f.axis)
        val v = f.variance(InertialFilter.E)
        f.x[InertialFilter.E] = 0.0
        f.p[InertialFilter.E * InertialFilter.N + InertialFilter.E] = v
        if (trialSec >= 0) trialSec = -1
    }

    /** 取り付けの向きが変わったら、前向きの軸を覚え直す */
    private fun watchMount() {
        val f = main.f
        f.geometry()
        if (angle(f.up, mountUp) > REMOUNT_DEG) {
            if (++tiltedSec >= 3) {
                axisLost++
                startAxis()
            }
        } else {
            tiltedSec = 0
            // 坂道などの平均に、ゆっくり合わせる
            for (k in 0..2) mountUp[k] += (f.up[k] - mountUp[k]) / 300
            InertialFilter.normalize(mountUp)
        }
    }

    private fun startCoasting() {
        main.startCoasting()
        outageFrom = if (speedAt == Long.MIN_VALUE) stepT else speedAt
        outageTravel = 0.0
    }

    private fun endCoasting(error: Double) {
        main.coasting = false
        main.away = 0
        if (outageFrom != Long.MIN_VALUE) {
            val sec = (stepT - outageFrom) * 1e-9
            if (sec >= 10) {
                lastOutage = "${f0(sec)} 秒・約 ${f1(outageTravel / 1000)}km・戻ったときの差 ${sign(-error * 3.6)}km/h"
            }
        }
        outageFrom = Long.MIN_VALUE
    }

    // ------------------------------------------------------------------ 試し

    /** 試しの結果（10・30・60 秒後の、GPS を使う計算との差） */
    private class TrialLog {
        val error = Array(POINTS.size) { DoubleArray(KEEP) }
        val n = IntArray(POINTS.size)

        fun add(point: Int, e: Double) {
            error[point][n[point] % KEEP] = abs(e)
            n[point]++
        }

        fun median(point: Int): Double {
            val m = min(n[point], KEEP)
            if (m == 0) return Double.NaN
            val s = error[point].copyOf(m)
            s.sort()
            return s[m / 2]
        }

        fun worst(point: Int): Double = error[point].copyOf(min(n[point], KEEP)).maxOrNull() ?: Double.NaN

        fun clear() = n.fill(0)

        companion object {
            const val KEEP = 12
            val POINTS = intArrayOf(10, 30, 60)
        }
    }

    /** 試しの成績が悪すぎないか（30 秒後の差の中央値） */
    private val trialsOk: Boolean
        get() {
            val t = trials[if (useWheel) 1 else 0].takeIf { it.n[1] > 0 } ?: trials[0]
            return t.n[1] < 3 || t.median(1) < MAX_TRIAL_ERROR
        }

    /** 振動の車速を使うか（周長が決まっていて、試しで慣性だけより悪くない） */
    private val useWheel: Boolean
        get() {
            if (!wheel.ready || !wheelAllowed) return false
            val with = trials[1]
            val without = trials[0]
            return with.n[1] < 3 || without.n[1] < 3 || with.median(1) < without.median(1) + 0.3
        }

    /** 試験用: タイヤの回転の振動を使わない */
    internal var wheelAllowed = true

    private fun runTrial() {
        if (trialSec < 0) {
            restSec++
            if (restSec < TRIAL_REST_SEC || main.f.x[InertialFilter.V] < 8.0 || stepT - readyT < READY_AFTER_NS) return
            trialNo++
            trialWheel = wheel.ready && wheelAllowed && trialNo % 3 != 0
            trial.copyFrom(main)
            trial.startCoasting()
            trialSec = 0
            return
        }
        trial.finish(false, trialWheel)
        if (!trial.f.healthy()) {
            trialSec = -1
            restSec = 0
            return
        }
        trialSec++
        for (i in TrialLog.POINTS.indices) {
            if (TrialLog.POINTS[i] != trialSec) continue
            trials[if (trialWheel) 1 else 0].add(i, trial.f.x[InertialFilter.V2] - main.f.x[InertialFilter.V2])
        }
        if (trialSec >= TrialLog.POINTS.last()) {
            trialSec = -1
            restSec = 0
        }
    }

    // ------------------------------------------------------------------ 1 本分の計算

    /**
     * 「止まっている」とみなす揺れの大きさ。車・スマホの置き方で違うので、測った車速がある間に、
     * 止まっているときの揺れ（エンジンの振動など）と、走っているときのいちばん小さい揺れから合わせる
     */
    private class QuietLevel(private val standard: Double) {
        private var stopped = 0.0
        private var moving = Double.MAX_VALUE
        var limit = standard
            private set

        fun learn(level: Double, isMoving: Boolean) {
            if (isMoving) moving = min(moving * 1.002, level)
            else stopped += (level - stopped) * (if (stopped == 0.0) 1.0 else 0.1)
            limit = min(max(standard, stopped * 1.6), moving * 0.6)
        }
    }

    private fun learnQuiet() {
        val m = lastMeasured ?: return
        if (!stats.valid || abs(m.v - speed) > 1.0) return
        val moving = m.v > 4.0
        if (!moving && (m.v > 0.15 || main.f.x[InertialFilter.V3] > 0.3)) return
        quietGyro.learn(stats.gyroStd, moving)
        quietAcc.learn(stats.accStd, moving)
    }

    private val quietGyro = QuietLevel(STILL_GYRO)
    private val quietAcc = QuietLevel(STILL_ACC)

    /**
     * 路面から伝わる揺れの大きさと、車速の関係。およそ 40km/h までは速いほど大きく、それより上は変わらない（実際の走行の記録）。
     * 細かくは分からないが、「大きく揺れているのに 10km/h」「ほとんど揺れないのに 40km/h」のような大きな間違いに気づける
     * （発進と停車をくり返す渋滞で効く）。大きさは車・スマホ・置き方で違うので、測った車速がある間に基準を合わせる。
     */
    private class ShakeLevel {
        private val recent = DoubleArray(4)
        private var n = 0
        private var base = 0.0
        private var learned = 0
        val ready: Boolean get() = learned >= 20 && n >= 4

        /** 直近 1 秒の揺れの大きさ（1 秒ごと） */
        fun add(level: Double) {
            if (level.isNaN() || level <= 0) n = 0 else recent[n++ % 4] = ln(level)
        }

        /** 3 秒前を中心にした 2 秒の平均 */
        private val value: Double get() = 0.5 * (recent[(n - 3 + 4) % 4] + recent[(n - 4 + 4) % 4])

        fun learn(v: Double) {
            if (n < 4 || v < 2.0) return
            learned++
            base += (value - shape(v) - base) / min(learned, 180)
        }

        fun logLikelihood(out: DoubleArray) {
            val y = value - base
            for (i in out.indices) {
                val e = (y - shape(i * SpeedGrid.DV)) / SHAKE_SIGMA
                out[i] = -0.5 * e * e
            }
        }

        private fun shape(v: Double): Double {
            val i = SHAKE_SPEEDS.indexOfFirst { it > v }
            if (i < 0) return 0.0
            val w = (v - SHAKE_SPEEDS[i - 1]) / (SHAKE_SPEEDS[i] - SHAKE_SPEEDS[i - 1])
            return SHAKE_LEVELS[i - 1] * (1 - w) + SHAKE_LEVELS[i] * w
        }
    }

    private val shake = ShakeLevel()

    /** 停車の判定: 0.5 秒ごとに直近 1 秒を見て、揺れが小さく、平均も変わらない状態が続いた回数を数える */
    private inner class Still {
        /** 続いた回数。[run] は揺れだけで数えたもの、[count] はそのうち「加速していない」とみなせるもの */
        var count = 0
            private set
        private var run = 0
        /** 2.5 秒続いた = 止まっている */
        val confirmed: Boolean get() = count >= 4
        private val meanAcc = DoubleArray(3)
        private val meanGyro = DoubleArray(3)
        private val pastAcc = Array(3) { DoubleArray(3) }
        private val pastGyro = Array(3) { DoubleArray(3) }
        /** 1 秒前の窓の平均（いまの窓には発進が入っているかもしれないので、こちらを使う） */
        val acc: DoubleArray get() = pastAcc[run % 3]
        val gyro: DoubleArray get() = pastGyro[run % 3]

        fun clear() {
            count = 0
            run = 0
        }

        fun copyFrom(o: Still) {
            count = o.count
            run = o.run
            o.meanAcc.copyInto(meanAcc)
            o.meanGyro.copyInto(meanGyro)
            for (k in 0..2) {
                o.pastAcc[k].copyInto(pastAcc[k])
                o.pastGyro[k].copyInto(pastGyro[k])
            }
        }

        /**
         * @param allowed 止まっていることがありうる（測った車速が 0 に近いなど）
         * @param steady 加速度の平均が、いまの重力の見込みと合う（なめらかな発進は揺れが小さいので、これで見分ける）
         */
        fun update(allowed: Boolean, steady: Boolean) {
            val quiet = allowed && stats.valid && stats.gyroStd < quietGyro.limit && stats.accStd < quietAcc.limit &&
                (run == 0 || distance(stats.acc, meanAcc) <= STILL_ACC_MOVE && distance(stats.gyro, meanGyro) <= STILL_GYRO_MOVE)
            if (!quiet) {
                clear()
                return
            }
            val a = 1.0 / min(run + 1, 40)
            for (k in 0..2) {
                meanAcc[k] = if (run == 0) stats.acc[k] else meanAcc[k] + a * (stats.acc[k] - meanAcc[k])
                meanGyro[k] = if (run == 0) stats.gyro[k] else meanGyro[k] + a * (stats.gyro[k] - meanGyro[k])
            }
            stats.acc.copyInto(pastAcc[run % 3])
            stats.gyro.copyInto(pastGyro[run % 3])
            run++
            // 揺れの無いまま長く続いたら、重力の見込みの方が違っていたとみなす
            count = if (steady || run >= STILL_LONG) count + 1 else 0
        }
    }

    /** 計算 1 本分（本番と試しの 2 本を並べて動かす） */
    private inner class Track {
        val f = InertialFilter()
        val grid = SpeedGrid()
        val still = Still()
        val meanAcc = DoubleArray(3)
        val meanGyro = DoubleArray(3)
        var coasting = false
        /** 確率の大きい所が、計算の見込みから離れている秒数 */
        var away = 0
        /** 最近 1 分くらいの車速の平均・途切れる前の速さ */
        var slow = 0.0
        private var anchor = 0.0

        // 計算した車速の形（測った値による直しを含まない積み上げ。0.1 秒ごと）と、写し（V〜V3）の時刻
        private val shapeT = LongArray(SHAPE)
        private val shapeV = DoubleArray(SHAPE)
        private var shapeN = 0
        private var shapeNow = 0.0
        private val cloneT = LongArray(4)
        var atFrom = 0
            private set
        var atTo = 0
            private set
        var atWeight = 0.0
            private set

        private var priorMean = 0.0
        private var priorVar = 0.0

        fun restart() {
            coasting = false
            away = 0
            shapeN = 0
            still.clear()
            cloneT.fill(Long.MIN_VALUE)
        }

        fun copyFrom(o: Track) {
            f.copyFrom(o.f)
            grid.copyFrom(o.grid)
            still.copyFrom(o.still)
            coasting = o.coasting
            away = o.away
            slow = o.slow
            anchor = o.anchor
            o.shapeT.copyInto(shapeT)
            o.shapeV.copyInto(shapeV)
            shapeN = o.shapeN
            shapeNow = o.shapeNow
            o.cloneT.copyInto(cloneT)
        }

        fun startCoasting() {
            coasting = true
            away = 0
            anchor = max(f.x[InertialFilter.V], slow)
            grid.set(f.x[InertialFilter.V3], max(f.variance(InertialFilter.V3), 0.01))
        }

        /** 1 秒の始め */
        fun begin() {
            val i3 = InertialFilter.V3
            val m3 = f.x[i3]
            val p33 = f.variance(i3)
            val p23 = f.p[InertialFilter.V2 * InertialFilter.N + i3]
            f.shiftClones()
            for (k in 3 downTo 1) cloneT[k] = cloneT[k - 1]
            meanAcc.fill(0.0)
            meanGyro.fill(0.0)
            if (!coasting) return
            priorMean = f.x[i3]
            priorVar = f.variance(i3)
            val gain = if (p33 > 1e-9) p23 / p33 else 1.0
            grid.move(m3, priorMean, gain, 3 * sqrt(p33), sqrt(max(0.0, priorVar - gain * p23) + 0.05 * 0.05))
        }

        fun step(acc: DoubleArray, gyro: DoubleArray, axisKnown: Boolean) {
            val before = f.x[InertialFilter.V]
            f.predict(acc, gyro, MotionSteps.STEP_SEC, axisKnown)
            shapeNow += f.x[InertialFilter.V] - before
            shapeT[shapeN % SHAPE] = stepT
            shapeV[shapeN % SHAPE] = shapeNow
            shapeN++
            cloneT[0] = stepT
            for (k in 0..2) {
                meanAcc[k] += acc[k] / 10
                meanGyro[k] += gyro[k] / 10
            }
        }

        /** 停車の判定。測った車速が無いときは、計算した車速が 0 に近い（不確かさの範囲に 0 が入る）ときだけ */
        fun judgeStill(fresh: Boolean) {
            val v = f.x[InertialFilter.V]
            still.update(
                if (fresh) (lastMeasured?.v ?: 9.9) < STOP_SPEED else v < 3 * sqrt(f.variance(InertialFilter.V)) + 4,
                f.isSteady(stats.acc)
            )
            // 揺れが小さいのは、止まっているか、とてもゆっくり動いているとき（1 秒だけなら 1.5m/s まで、続くほど 0 に近い）
            when (still.count) {
                0 -> return
                1 -> f.measure(InertialFilter.V, 0.0, 0.8 * 0.8)
                2 -> f.measure(InertialFilter.V, 0.0, 0.5 * 0.5)
                3 -> f.measure(InertialFilter.V, 0.0, 0.3 * 0.3)
                else -> f.stop(still.acc, still.gyro)
            }
        }

        /** 1 秒の終わり。fresh = 測った車速が届いている */
        fun finish(fresh: Boolean, withWheel: Boolean = useWheel) {
            val v = InertialFilter.V
            val v3 = InertialFilter.V3
            f.x[v] = max(0.0, f.x[v])
            f.level(meanAcc, meanGyro)
            judgeStill(fresh)
            if (coasting) {
                // 弱い見込み: 速さは途切れる前の近く、前後の傾きは（取り付けの傾き＋坂道）の近く（何分も手がかりが無いときだけ効く）
                f.measure(v, anchor, ANCHOR_SIGMA * ANCHOR_SIGMA)
                f.measurePitch(mountPitch, PITCH_SIGMA * PITCH_SIGMA)
                val now = f.variance(v3)
                if (now < priorVar * 0.99999) {
                    val r = 1 / (1 / now - 1 / priorVar)
                    grid.multiply(r * (f.x[v3] / now - priorMean / priorVar), r)
                }
                if (withWheel && f.x[v3] > 4.0 && shape(deviation) && wheel.analyze(vibAcc, vibGyro, stepT, deviation)) {
                    wheel.logLikelihood(likelihood)
                    grid.see(likelihood, WheelVibration.POWER)
                } else {
                    grid.see(null, 0.0)
                }
                if (shake.ready && !still.confirmed) {
                    shake.logLikelihood(likelihood)
                    grid.weigh(likelihood, SHAKE_POWER)
                }
                follow()
            }
            if (coasting && still.confirmed && f.x[v] < 0.3) {
                grid.set(max(0.0, f.x[v3]), max(f.variance(v3), 0.05 * 0.05))
                away = 0
            }
            f.x[v] = max(0.0, f.x[v])
        }

        /**
         * 候補の確率を計算に戻す。いまの見込みのまわりに半分以上あれば、その平均・広がりに合わせる。
         * ほかの所に集まっていたら合わせず、4 秒続いたらそちらへ移る（見失ったときの立て直し）
         */
        private fun follow() {
            val v3 = InertialFilter.V3
            grid.around(f.x[v3], max(4 * sqrt(f.variance(v3)), 1.5))
            if (grid.mass >= 0.5) {
                // 広がりは狭める方にだけ直す（広げると、ほかの状態（軸・傾き）の確かさまで少しずつ失われる）
                f.replaceMarginal(v3, grid.mean, min(f.variance(v3), max(grid.variance, GRID_SIGMA * GRID_SIGMA)))
                away = 0
                return
            }
            grid.heaviest(1.5)
            away = if (grid.mass > 0.9) away + 1 else 0
            if (away < 4) return
            away = 0
            f.jumpSpeed(grid.mean - f.x[v3], max(grid.variance, GRID_SIGMA * GRID_SIGMA))
            for (k in 0..2) {
                f.inflate(InertialFilter.G + k, 0.3)
                f.inflate(InertialFilter.B + k, 0.0005)
            }
        }

        /** 時刻 t の車速が、状態の何番と何番の間か */
        fun locate(t: Long): Boolean {
            if (t >= cloneT[0]) {
                atFrom = InertialFilter.V; atTo = InertialFilter.V; atWeight = 0.0
                return true
            }
            for (k in 0..2) {
                if (cloneT[k + 1] == Long.MIN_VALUE) return false
                if (t < cloneT[k + 1]) continue
                val span = (cloneT[k] - cloneT[k + 1]).toDouble()
                atFrom = CLONES[k]
                atTo = CLONES[k + 1]
                atWeight = if (span > 0) (cloneT[k] - t) / span else 0.0
                return true
            }
            return false
        }

        /** 時刻 t の、計算した車速の形の値（範囲の外なら NaN） */
        fun shapeAt(t: Long): Double {
            val n = min(shapeN, SHAPE)
            if (n < 2) return Double.NaN
            val newest = shapeT[(shapeN - 1) % SHAPE]
            val k = (newest - t).toDouble() / MotionSteps.STEP_NS
            if (k < 0 || k > n - 2) return Double.NaN
            val i = k.toInt()
            val w = k - i
            return shapeV[(shapeN - 1 - i) % SHAPE] * (1 - w) + shapeV[(shapeN - 2 - i) % SHAPE] * w
        }

        /** 窓（直近 6 秒）の、中心の速さで走った場合との距離の差（0.1 秒ごと。中心で 0） */
        fun shape(out: DoubleArray): Boolean {
            if (shapeN < WINDOW_STEPS + 1) return false
            val c = shapeV[(shapeN - 1 - WINDOW_STEPS / 2) % SHAPE]
            var s = 0.0
            var prev = 0.0
            for (i in 0..WINDOW_STEPS) {
                val d = shapeV[(shapeN - 1 - WINDOW_STEPS + i) % SHAPE] - c
                if (i > 0) s += 0.5 * (prev + d) * MotionSteps.STEP_SEC
                out[i] = s
                prev = d
            }
            val mid = out[WINDOW_STEPS / 2]
            for (i in out.indices) out[i] -= mid
            return true
        }
    }

    // ------------------------------------------------------------------ 確認用

    /** 試しの成績（10・30・60 秒後の差。確認用） */
    fun trialSummary(): String {
        val t = trials[if (useWheel && trials[1].n[1] > 0) 1 else 0]
        if (t.n[1] == 0) return "まだありません"
        val sb = StringBuilder()
        for (i in TrialLog.POINTS.indices) {
            if (t.n[i] == 0) continue
            if (sb.isNotEmpty()) sb.append("・")
            sb.append("${TrialLog.POINTS[i]} 秒後 ${f1(t.median(i) * 3.6)}（最大 ${f1(t.worst(i) * 3.6)}）")
        }
        return "$sb km/h（${t.n[1]} 回）"
    }

    /** 様子（開発者向け設定の「位置と速度（確認用）」） */
    fun report(): List<String> {
        val out = ArrayList<String>()
        val f = main.f
        out += "GPS なしの車速の推定: " + when {
            stepT == Long.MIN_VALUE -> "センサーの値が届いていません"
            phase == Phase.LEVELING -> "傾きを測っています"
            phase == Phase.AXIS -> "スマホの向きを覚えています（${f0(axisSec)} 秒・動き ${f1(axisMotion)}・強さ ${f2(f.learnedLength)}・角度の不確かさ ${f1(Math.toDegrees(f.learnedSigma))}°）"
            !trialsOk -> "試しの差が大きいので使いません"
            main.coasting -> "計算中（±${f1(sigma * 3.6)}km/h）"
            ready -> "準備できています"
            else -> "まもなく使えます"
        }
        if (phase == Phase.READY) {
            f.geometry()
            out += "スマホの向き: 前後の傾きの不確かさ ±${f2(f.tiltSigma())}m/s²・加速度の合い方 ${f2(watchCorrelation())}・覚え直した回数 $axisLost${if (broken > 0) "・やり直した回数 $broken" else ""}・GPS の遅れ ${f2(sources[0].lag)} 秒・誤差 ${f2(sources[0].scale)} 倍"
        }
        out += "タイヤの回転の振動: " + if (wheel.ready) {
            "見つかりました（周長 ${String.format(Locale.US, "%.3f", wheel.circumference)}m・目立ち方 ${f0(wheel.score)}・覚えた時間 ${f0(wheel.learnedSec)} 秒" +
                (if (useWheel) "" else "・合わないので使いません") + "）" +
                wheel.strongest().joinToString("・", "、強さ ") { "${it.first}km/h ${f1(it.second)}" }
        } else "まだ見つかっていません（目立ち方 ${f1(wheel.score)}・覚えた時間 ${f0(wheel.learnedSec)} 秒）"
        out += "GPS を使わない試し: " + trialSummary()
        val lost = max(vibAcc.lost, vibGyro.lost)
        out += "センサーの届く回数: 加速度 ${f0(vibAcc.rateHz)}・ジャイロ ${f0(vibGyro.rateHz)} 回/秒${if (lost > 0.002) "（抜け ${f1(lost * 100)}%）" else ""}・揺れ ${f(stats.gyroStd)}rad/s・${f(stats.accStd)}m/s²" +
            (if (stopped) "・停車中" else "")
        lastOutage?.let { out += "前回の途切れ: $it" }
        return out
    }

    private fun f0(x: Double) = String.format(Locale.US, "%.0f", x)
    private fun f1(x: Double) = String.format(Locale.US, "%.1f", x)
    private fun f2(x: Double) = String.format(Locale.US, "%.2f", x)
    private fun f(x: Double) = if (x.isNaN()) "-" else String.format(Locale.US, "%.4f", x)
    private fun sign(x: Double) = String.format(Locale.US, "%+.1f", x)

    private companion object {
        /** 振動の窓の 0.1 秒の数 */
        const val WINDOW_STEPS = 60
        const val SHAPE = 96
        const val HISTORY = 80
        val CLONES = intArrayOf(InertialFilter.V, InertialFilter.V1, InertialFilter.V2, InertialFilter.V3)

        /** これより大きい値は、センサーの間違いとみなす [m/s²]・[rad/s]・[m/s] */
        const val ACC_MAX = 400.0
        const val GYRO_MAX = 100.0
        const val SPEED_MAX = 200.0

        /** 手で動かしているとみなす回転の速さ・落ち着いたとみなす速さ [rad/s] */
        const val HANDLED_RATE = 2.0
        const val CALM_RATE = 0.6
        /** 取り付けが同じ・変わったとみなす、上向きの差 [°] */
        const val SAME_MOUNT_DEG = 8.0
        const val REMOUNT_DEG = 13.0

        // 前向きの軸の学習: 区間の長さ・加速度の誤差（坂・測った車速の誤差）・決めるまでの動きの量 [(m/s²)²·s] と角度の不確かさ [rad]・
        // 測った車速が途切れたときに、とりあえず使ってよい角度の不確かさ [rad]
        const val AXIS_INTERVAL_SEC = 1.7
        const val AXIS_SIGMA = 0.18
        const val AXIS_MIN_MOTION = 3.0
        const val AXIS_MAX_SIGMA = 0.12
        const val AXIS_ROUGH_SIGMA = 0.3
        /** 長く決まらないときに、決めてよい角度の不確かさの上限 [rad] */
        const val AXIS_LATE_SIGMA = 0.25
        const val WATCH_MIN_MOTION = 4.0
        const val WATCH_MIN_CORR = 0.4
        const val WATCH_MEMORY_SEC = 180.0

        /** 測った車速が届かなくなって、GPS なしの計算に入るまで */
        const val COAST_AFTER_NS = 2_200_000_000L
        const val READY_AFTER_NS = 10_000_000_000L
        const val MIN_SPEED_SIGMA = 0.12
        /** 測った車速を使わない、予測との差（標準偏差の何倍） */
        const val SPEED_GATE = 5.0
        const val STOP_SPEED = 0.6

        const val ANCHOR_SIGMA = 44.0
        const val PITCH_SIGMA = 1.6
        const val GRID_SIGMA = 0.12

        // 停車の判定
        const val STILL_GYRO = 0.0035
        const val STILL_ACC = 0.11
        const val STILL_ACC_MOVE = 0.12
        const val STILL_GYRO_MOVE = 0.004
        const val STILL_LONG = 16

        // 揺れの大きさと車速の関係（いちばん大きいところとの差の対数）・ばらつき・1 秒ごとに掛けるときの重み
        val SHAKE_SPEEDS = doubleArrayOf(0.0, 1.0, 3.0, 5.0, 7.0, 10.0)
        val SHAKE_LEVELS = doubleArrayOf(-1.8, -1.5, -1.05, -0.65, -0.3, 0.0)
        const val SHAKE_SIGMA = 0.55
        const val SHAKE_POWER = 0.3

        const val TRIAL_REST_SEC = 30
        const val MAX_TRIAL_ERROR = 5.0

        /** 数として扱える、ありえる大きさの値か（数でない値は、どの比較も成り立たない） */
        fun usable(x: Double, y: Double, z: Double, limit: Double) = abs(x) < limit && abs(y) < limit && abs(z) < limit
        fun sq(x: Double) = x * x
        fun distance(a: DoubleArray, b: DoubleArray) = sqrt(sq(a[0] - b[0]) + sq(a[1] - b[1]) + sq(a[2] - b[2]))
        fun angle(a: DoubleArray, b: DoubleArray): Double =
            Math.toDegrees(acos((a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).coerceIn(-1.0, 1.0)))
    }
}
