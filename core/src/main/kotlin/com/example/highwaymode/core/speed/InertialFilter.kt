package com.example.highwaymode.core.speed

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 加速度センサーとジャイロから車速を計算する拡張カルマンフィルタ（v2.27）。
 *
 * 車の前後の加速度は「加速度センサーの前向きの成分 − 重力の前向きの成分」。取り付けの傾きや坂道の分の重力を、
 * ジャイロでスマホの向きの変化を追いながら引く。Android の「重力センサー」は、車の加速も 1 秒ほどで重力とみなして
 * しまい、加速度が 1〜7% しか残らなかったので使わない（実際の走行の記録で確かめた）。
 *
 * 状態（[N] 個）:
 *  - [V] いまの車速 [m/s]
 *  - [G] 重力（3 軸。スマホの座標で、止まっているときの加速度センサーの値。加速度センサーのずれも含む）[m/s²]
 *  - [B] ジャイロのずれ（3 軸）[rad/s]
 *  - [C] 旋回の角速度がほかの軸にもれる割合（3 軸。ジャイロと加速度センサーの軸の向きの差。実測で 1〜4%）
 *  - [E] 前向きの軸の、左右のずれ [rad]（学習した向き [axis] からの差）
 *  - [V1]〜[V3] 1・2・3 秒前の車速（遅れて届く GPS の速度・6 秒の窓の中心で測る振動の速度と比べるため）
 *  - [AC]・[AS] 前向きの軸を覚えている間だけ使う: 仮の軸から見た前向きの向き（cos・sin）
 */
internal class InertialFilter {
    val x = DoubleArray(N)
    val p = DoubleArray(N * N)

    /** 使っている状態の数（前向きの軸が決まったら [AC]・[AS] は使わない） */
    private var size = N

    /** 前向きの軸（スマホの座標の単位ベクトル。学習した向き） */
    val axis = DoubleArray(3)

    /** 上向き・前向き・左向き（[geometry] で更新） */
    val up = DoubleArray(3)
    val forward = DoubleArray(3)
    val left = DoubleArray(3)

    /** 直前の [predict] の前後の加速度 [m/s²] */
    var accel = 0.0
        private set

    // 作業用
    private val f = DoubleArray(4 * NX)
    private val m = DoubleArray(NX * N)
    private val rot = DoubleArray(9)
    private val h = DoubleArray(N)
    private val ph = DoubleArray(N)

    fun variance(i: Int): Double = p[i * N + i]

    /** 静止または一定の速さとみなして始める（acc = 最初の 1 秒の加速度の平均） */
    fun init(v: Double, acc: DoubleArray, sigmaG: Double = 0.5, sigmaB: Double = 0.026) {
        x.fill(0.0)
        p.fill(0.0)
        x[V] = v
        for (k in 0..2) x[G + k] = acc[k]
        p[V * N + V] = 1.0
        for (k in 0..2) {
            p[(G + k) * N + G + k] = sigmaG * sigmaG
            p[(B + k) * N + B + k] = sigmaB * sigmaB
            p[(C + k) * N + C + k] = SIGMA_C * SIGMA_C
        }
        p[E * N + E] = SIGMA_E * SIGMA_E
        size = NK
        repeat(3) { shiftClones() }
    }

    /** 前向きの軸を覚え始める（[axis] は仮の軸） */
    fun startLearning() {
        size = N
        setIndependent(AC, 0.0, SIGMA_A * SIGMA_A)
        setIndependent(AS, 0.0, SIGMA_A * SIGMA_A)
        setIndependent(E, 0.0, SIGMA_E * SIGMA_E)
        for (k in 0..2) setIndependent(C + k, 0.0, SIGMA_C * SIGMA_C)
    }

    fun copyFrom(o: InertialFilter) {
        o.x.copyInto(x)
        o.p.copyInto(p)
        o.axis.copyInto(axis)
        accel = o.accel
        size = o.size
    }

    /** 計算がこわれていない（どの値も、数として扱えて、ありえない大きさではない） */
    fun healthy(): Boolean {
        for (i in 0 until size) if (!(abs(x[i]) < 1e4 && p[i * N + i] >= 0 && p[i * N + i] < 1e9)) return false
        return true
    }

    /** 覚えたことをすべて捨てる */
    fun clear() {
        x.fill(0.0)
        p.fill(0.0)
        accel = 0.0
    }

    /** 状態 i の分散を足す（疑い直すとき） */
    fun inflate(i: Int, sigma: Double) {
        p[i * N + i] += sigma * sigma
    }

    /** 状態 i を、ほかと関係の無い値・分散にする */
    fun setIndependent(i: Int, value: Double, variance: Double) {
        x[i] = value
        for (k in 0 until size) {
            p[i * N + k] = 0.0
            p[k * N + i] = 0.0
        }
        p[i * N + i] = variance
    }

    /** 1 秒の区切り: いまの車速 → 1 秒前 → 2 秒前 → 3 秒前 */
    fun shiftClones() {
        copyState(V2, V3)
        copyState(V1, V2)
        copyState(V, V1)
    }

    private fun copyState(from: Int, to: Int) {
        x[to] = x[from]
        for (k in 0 until size) p[to * N + k] = p[from * N + k]
        p[to * N + to] = p[from * N + from]
        for (k in 0 until size) p[k * N + to] = p[to * N + k]
    }

    /** 上向き・前向き・左向きを、いまの重力と前向きの軸から求める */
    fun geometry() {
        val n = sqrt(x[G] * x[G] + x[G + 1] * x[G + 1] + x[G + 2] * x[G + 2]).coerceAtLeast(1e-6)
        for (k in 0..2) up[k] = x[G + k] / n
        cross(up, axis, left)
        normalize(left)
        for (k in 0..2) forward[k] = axis[k] + x[E] * left[k]
        normalize(forward)
        cross(up, forward, left)
        normalize(left)
    }

    /**
     * dt 秒ぶん進める（acc・gyro はその間の平均）。
     * @param axisKnown 前向きの軸が分かっているか（分からない間は、車速は変えずに不確かさだけ増やす）
     */
    fun predict(acc: DoubleArray, gyro: DoubleArray, dt: Double, axisKnown: Boolean) {
        geometry()
        val g0 = x[G]
        val g1 = x[G + 1]
        val g2 = x[G + 2]
        val w0 = gyro[0] - x[B]
        val w1 = gyro[1] - x[B + 1]
        val w2 = gyro[2] - x[B + 2]
        val r = up[0] * w0 + up[1] * w1 + up[2] * w2
        rotation(-(w0 - x[C] * r) * dt, -(w1 - x[C + 1] * r) * dt, -(w2 - x[C + 2] * r) * dt)
        val n0 = rot[0] * g0 + rot[1] * g1 + rot[2] * g2
        val n1 = rot[3] * g0 + rot[4] * g1 + rot[5] * g2
        val n2 = rot[6] * g0 + rot[7] * g1 + rot[8] * g2
        val d0 = acc[0] - 0.5 * (g0 + n0)
        val d1 = acc[1] - 0.5 * (g1 + n1)
        val d2 = acc[2] - 0.5 * (g2 + n2)
        f.fill(0.0)
        f[V] = 1.0
        if (axisKnown) {
            accel = forward[0] * d0 + forward[1] * d1 + forward[2] * d2
            x[V] += dt * accel
            for (k in 0..2) f[G + k] = -dt * forward[k]
            f[E] = dt * (left[0] * d0 + left[1] * d1 + left[2] * d2)
        } else {
            accel = 0.0
        }
        x[G] = n0; x[G + 1] = n1; x[G + 2] = n2
        for (a in 0..2) for (c in 0..2) f[(1 + a) * NX + G + c] = rot[a * 3 + c]
        // 重力の向きの変化 = −ずれ × 重力（外積）
        f[1 * NX + B + 1] = dt * g2; f[1 * NX + B + 2] = -dt * g1
        f[2 * NX + B] = -dt * g2; f[2 * NX + B + 2] = dt * g0
        f[3 * NX + B] = dt * g1; f[3 * NX + B + 1] = -dt * g0
        for (a in 1..3) for (c in 0..2) f[a * NX + C + c] = f[a * NX + B + c] * r

        // P ← F P Fᵀ（F は 0〜3 行目だけが単位行列と違う。写し（V1〜V3）は変わらない）
        for (i in 0 until NX) {
            val row = i * N
            if (i > 3) {
                for (j in 0 until size) m[row + j] = p[row + j]
            } else {
                for (j in 0 until size) {
                    var s = 0.0
                    for (k in 0 until NX) {
                        val q = f[i * NX + k]
                        if (q != 0.0) s += q * p[k * N + j]
                    }
                    m[row + j] = s
                }
            }
        }
        for (i in 0 until NX) {
            for (j in 0 until NX) {
                p[i * N + j] = if (j > 3) m[i * N + j] else {
                    var s = 0.0
                    for (k in 0 until NX) {
                        val q = f[j * NX + k]
                        if (q != 0.0) s += m[i * N + k] * q
                    }
                    s
                }
            }
            for (j in NX until size) {
                p[i * N + j] = m[i * N + j]
                p[j * N + i] = m[i * N + j]
            }
        }
        val qv = if (axisKnown) Q_V else Q_V_UNKNOWN
        p[V * N + V] += qv * qv * dt
        for (k in 0..2) {
            p[(G + k) * N + G + k] += Q_G * Q_G * dt
            p[(B + k) * N + B + k] += Q_B * Q_B * dt
            p[(C + k) * N + C + k] += Q_C * Q_C * dt
        }
        p[E * N + E] += Q_E * Q_E * dt
        if (size > NK) {
            p[AC * N + AC] += Q_A * Q_A * dt
            p[AS * N + AS] += Q_A * Q_A * dt
        }
    }

    /**
     * 1 秒ごとの補正（acc・gyro は 1 秒の平均）:
     *  - 横: カーブでは「車速 × 左回りの角速度」の加速度が左向きに出る。横の傾き・ジャイロのずれのほか、
     *    カーブを走っている間は車速そのものも分かる
     *  - 縦: 上下の加速度の平均は 0
     */
    fun level(acc: DoubleArray, gyro: DoubleArray) {
        geometry()
        val r = up[0] * (gyro[0] - x[B]) + up[1] * (gyro[1] - x[B + 1]) + up[2] * (gyro[2] - x[B + 2])
        h.fill(0.0)
        var y = 0.0
        for (k in 0..2) {
            h[G + k] = left[k]
            h[B + k] = -x[V] * up[k]
            y += left[k] * (acc[k] - x[G + k])
        }
        h[V] = r
        y -= x[V] * r
        if (abs(y) < LEVEL_GATE) update(h, y, R_SIDE * R_SIDE)
        vertical(acc)
    }

    private fun vertical(acc: DoubleArray) {
        h.fill(0.0)
        var y = 0.0
        for (k in 0..2) {
            h[G + k] = up[k]
            y += up[k] * (acc[k] - x[G + k])
        }
        if (abs(y) < LEVEL_GATE) update(h, y, R_UP * R_UP)
    }

    /** 前向きの軸がまだ分からない間の、1 秒ごとの補正: 加速度の平均はほぼ重力（車の加速・旋回の分は誤差とみなす） */
    fun levelUnknown(acc: DoubleArray) {
        for (k in 0..2) {
            h.fill(0.0)
            h[G + k] = 1.0
            val y = acc[k] - x[G + k]
            val s = R_UNKNOWN * (1.0 + abs(y))
            update(h, y, s * s)
        }
    }

    /**
     * 前向きの軸の学習: ある区間の加速度の平均 z（スマホの座標。重力を含む）を、測った車速の変化 along [m/s²] と
     * 横の加速度 side（車速 × 左回りの角速度）で説明する。
     *   z = 重力 + (c・along − s・side) × 仮の前 + (s・along + c・side) × 仮の左
     * 向き（c・s）と重力・ジャイロのずれを一緒に求める（重力が分かっていなくても、加速と旋回で向きが分かる）。
     * @param speed 区間の平均の車速。横の加速度は、ジャイロのずれの分だけ「車速 × ずれ」まちがうので、そのずれも一緒に求める
     * @return 予測との差の大きさ（水平の 2 方向。標準偏差の何倍か、の 2 乗の和）
     */
    fun learnAxis(z: DoubleArray, along: Double, side: Double, speed: Double, r: Double): Double {
        horizontal()
        var chi = 0.0
        for (d in 0..2) {
            val e = when (d) {
                0 -> level1
                1 -> level2
                else -> up
            }
            h.fill(0.0)
            var y = 0.0
            for (k in 0..2) {
                h[G + k] = e[k]
                y += e[k] * (z[k] - x[G + k])
            }
            if (d == 0) {
                h[AC] = along
                h[AS] = -side
            } else if (d == 1) {
                h[AC] = side
                h[AS] = along
            }
            y -= h[AC] * x[AC] + h[AS] * x[AS]
            if (d < 2) {
                val q = speed * (if (d == 0) x[AS] else -x[AC])
                for (k in 0..2) h[B + k] = q * up[k]
            }
            if (d < 2) chi += y * y / (sensitivity(h) + r)
            update(h, y, r)
        }
        return chi
    }

    private val level1 = DoubleArray(3)
    private val level2 = DoubleArray(3)

    /** 水平面の 2 方向: 仮の軸を水平にしたもの・その左 */
    private fun horizontal() {
        geometry()
        val d = axis[0] * up[0] + axis[1] * up[1] + axis[2] * up[2]
        for (k in 0..2) level1[k] = axis[k] - d * up[k]
        normalize(level1)
        cross(up, level1, level2)
    }

    private fun sensitivity(h: DoubleArray): Double {
        var s = 0.0
        for (i in 0 until size) if (h[i] != 0.0) for (j in 0 until size) if (h[j] != 0.0) s += h[i] * h[j] * p[i * N + j]
        return s
    }

    /** 覚えている途中の、前向きの向きの強さ（正しければ 1）と、角度の不確かさ [rad] */
    val learnedLength: Double get() = sqrt(x[AC] * x[AC] + x[AS] * x[AS])
    val learnedSigma: Double
        get() {
            val c = x[AC]
            val s = x[AS]
            val q = c * c + s * s
            if (q < 1e-6) return 9.9
            val v = c * c * p[AS * N + AS] - 2 * c * s * p[AC * N + AS] + s * s * p[AC * N + AC]
            return sqrt(max(0.0, v)) / q
        }

    /** 前向きの軸を決める: 覚えた向き（[AC]・[AS]）を [axis] に移し、不確かさは [E] に移す */
    fun finishLearning() {
        horizontal()
        val c = x[AC]
        val s = x[AS]
        val q = max(1e-6, c * c + s * s)
        val v = learnedSigma
        for (k in 0..2) axis[k] = c * level1[k] + s * level2[k]
        normalize(axis)
        for (k in 0 until NK) {
            val r = (c * p[AS * N + k] - s * p[AC * N + k]) / q
            p[E * N + k] = r
            p[k * N + E] = r
        }
        x[E] = 0.0
        p[E * N + E] = v * v + 0.02 * 0.02
        setIndependent(AC, 0.0, 1.0)
        setIndependent(AS, 0.0, 1.0)
        size = NK
    }

    /** 測定 y（予測との差）で更新する。h は状態への感度（書き換えない）、r は測定の分散 */
    fun update(h: DoubleArray, y: Double, r: Double) {
        var s = r
        for (i in 0 until size) {
            var q = 0.0
            for (k in 0 until size) if (h[k] != 0.0) q += p[i * N + k] * h[k]
            ph[i] = q
        }
        for (k in 0 until size) if (h[k] != 0.0) s += h[k] * ph[k]
        for (i in 0 until size) x[i] += ph[i] / s * y
        for (i in 0 until size) {
            for (j in 0..i) {
                val q = p[i * N + j] - ph[i] * ph[j] / s
                p[i * N + j] = q
                p[j * N + i] = q
            }
            if (p[i * N + i] < 1e-14) p[i * N + i] = 1e-14
        }
    }

    /** 状態 i を直接測った（値 z・分散 r） */
    fun measure(i: Int, z: Double, r: Double) {
        h.fill(0.0)
        h[i] = 1.0
        update(h, z - x[i], r)
    }

    /**
     * 車速の測定。いま〜3 秒前の車速のうち a 番と b 番の間（重み w が b）の値 z と比べる。
     * @return 予測との差 ÷ 見込みの標準偏差（使わなかったときも返す。limit より大きければ使わない）
     */
    fun measureSpeed(a: Int, b: Int, w: Double, z: Double, r: Double, limit: Double): Double {
        h.fill(0.0)
        h[a] = 1 - w
        if (b != a) h[b] = w
        val y = z - ((1 - w) * x[a] + (if (b != a) w * x[b] else 0.0))
        lastPredicted = (1 - w) * (1 - w) * p[a * N + a] + (if (b != a) 2 * w * (1 - w) * p[a * N + b] + w * w * p[b * N + b] else 0.0)
        val e = abs(y) / sqrt(lastPredicted + r)
        if (e <= limit) update(h, y, r)
        return e
    }

    /** 直前の [measureSpeed] の、予測の側の分散 */
    var lastPredicted = 0.0
        private set

    /** 前向きの軸の方向の重力の測定（取り付けの傾き。坂の分のばらつきを r に含める） */
    fun measurePitch(z: Double, r: Double) {
        h.fill(0.0)
        var y = z
        for (k in 0..2) {
            h[G + k] = axis[k]
            y -= axis[k] * x[G + k]
        }
        update(h, y, r)
    }

    /** 重力の、前向きの軸の方向の成分 */
    val pitchG: Double get() = axis[0] * x[G] + axis[1] * x[G + 1] + axis[2] * x[G + 2]

    /** 状態 i の分布（平均・分散）を (mean, variance) に置き換える。ほかの状態は、i との関係のとおりに動かす */
    fun replaceMarginal(i: Int, mean: Double, variance: Double) {
        val pi = p[i * N + i]
        if (pi < 1e-12) return
        for (k in 0 until size) ph[k] = p[k * N + i] / pi
        val dm = mean - x[i]
        val dp = variance - pi
        for (k in 0 until size) x[k] += ph[k] * dm
        for (a in 0 until size) for (b in 0 until size) p[a * N + b] += ph[a] * ph[b] * dp
        for (k in 0 until size) if (p[k * N + k] < 1e-14) p[k * N + k] = 1e-14
    }

    /** 車速（いま〜3 秒前）をまとめて d だけ動かし、ほかの状態との関係を切る（別の速さに移るとき） */
    fun jumpSpeed(d: Double, variance: Double) {
        for (i in SPEEDS) {
            x[i] = max(0.0, x[i] + d)
            for (k in 0 until size) {
                p[i * N + k] = 0.0
                p[k * N + i] = 0.0
            }
        }
        for (i in SPEEDS) for (j in SPEEDS) p[i * N + j] = variance
        p[V * N + V] += 0.3 * 0.3
    }

    /** 加速度の平均が、いまの重力の見込みと合う（加速・減速していない） */
    fun isSteady(acc: DoubleArray): Boolean {
        for (k in 0..2) if (abs(acc[k] - x[G + k]) > 3 * sqrt(variance(G + k) + 0.1 * 0.1)) return false
        return true
    }

    /** 停車: 車速 0、ジャイロの値 = ずれ、加速度の値 = 重力 */
    fun stop(acc: DoubleArray, gyro: DoubleArray) {
        measure(V, 0.0, 0.05 * 0.05)
        for (k in 0..2) {
            measure(B + k, gyro[k], 0.01 * 0.01)
            measure(G + k, acc[k], 0.1 * 0.1)
        }
    }

    /** 前後の傾きの不確かさ（加速度に直した値）[m/s²] */
    fun tiltSigma(): Double {
        geometry()
        var s = 0.0
        for (a in 0..2) for (b in 0..2) s += forward[a] * forward[b] * p[(G + a) * N + G + b]
        return sqrt(max(0.0, s))
    }

    /** 回転ベクトル（角度 rad）の回転行列 */
    private fun rotation(a: Double, b: Double, c: Double) {
        val q = a * a + b * b + c * c
        val n = sqrt(q)
        val s = if (n < 1e-3) 1 - q / 6 else sin(n) / n
        val k = if (n < 1e-3) 0.5 - q / 24 else (1 - cos(n)) / q
        rot[0] = 1 - k * (b * b + c * c); rot[4] = 1 - k * (a * a + c * c); rot[8] = 1 - k * (a * a + b * b)
        rot[1] = -s * c + k * a * b; rot[3] = s * c + k * a * b
        rot[2] = s * b + k * a * c; rot[6] = -s * b + k * a * c
        rot[5] = -s * a + k * b * c; rot[7] = s * a + k * b * c
    }

    companion object {
        const val N = 16
        /** 前向きの軸が決まったあとの状態の数 */
        private const val NK = 14
        /** 動く状態の数（残りは昔の車速の写しなど） */
        private const val NX = 11
        const val V = 0
        const val G = 1
        const val B = 4
        const val C = 7
        const val E = 10
        const val V1 = 11
        const val V2 = 12
        const val V3 = 13
        const val AC = 14
        const val AS = 15
        private val SPEEDS = intArrayOf(V, V1, V2, V3)

        // 1 秒あたりの揺らぎ（実際の走行の記録で合わせた）
        private const val Q_V = 0.05
        private const val Q_V_UNKNOWN = 1.0
        private const val Q_G = 9.8 * 3e-4
        private const val Q_B = 1.5e-4
        private const val Q_C = 1e-5
        private const val Q_E = 1e-4
        private const val Q_A = 0.005
        // 1 秒ごとの補正の誤差 [m/s²]
        private const val R_SIDE = 0.1
        private const val R_UP = 0.3
        private const val R_UNKNOWN = 1.0
        private const val LEVEL_GATE = 2.5
        private const val SIGMA_C = 0.02
        private const val SIGMA_E = 0.05
        private const val SIGMA_A = 0.8

        fun cross(a: DoubleArray, b: DoubleArray, out: DoubleArray) {
            val x = a[1] * b[2] - a[2] * b[1]
            val y = a[2] * b[0] - a[0] * b[2]
            val z = a[0] * b[1] - a[1] * b[0]
            out[0] = x; out[1] = y; out[2] = z
        }

        fun normalize(a: DoubleArray) {
            val n = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
            if (n < 1e-9) return
            a[0] /= n; a[1] /= n; a[2] /= n
        }
    }
}
