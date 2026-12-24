package com.example.highwaymode.core

import com.example.highwaymode.core.speed.InertialSpeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * GPS も車速信号も無い間の車速の推定（[InertialSpeed]。v2.27）。
 *
 * 坂・カーブ・加減速・取り付けの傾き・ジャイロのずれ・タイヤの回転の振動を入れた、合成の走行で確かめる
 * （実際の走行の記録での成績は README の「車速の推定」）。
 */
class InertialSpeedTest {

    /** 時刻 t [s] の速さの予定（km/h）。(時刻, 速さ) の間は、加速度 1.2m/s² までで追いかける */
    private class Plan(private vararg val points: Pair<Double, Double>) {
        fun target(t: Double): Double = points.last { it.first <= t }.second / 3.6
    }

    /**
     * 合成の走行。車の座標は 前・左・上。スマホは [mountYaw]・[mountTilt] だけ回して取り付ける。
     * @param tyre タイヤの周長 [m]（0 = 回転の振動なし）
     * @param loss センサーの値が抜ける割合。抜けるときは、届く時刻も ±3ms ゆれる
     */
    private class Car(
        private val plan: Plan,
        private val tyre: Double = 1.98,
        private var mountYaw: Double = 35.0,
        private var mountTilt: Double = 25.0,
        private val hz: Double = 50.0,
        seed: Int = 1,
        start: Double = 0.0,
        private val gpsDelay: Double = 0.6,
        private val loss: Double = 0.0
    ) {
        val est = InertialSpeed()
        private val rnd = Random(seed)
        private val bias = doubleArrayOf(0.021, -0.034, 0.012)
        private var t = 0.0
        var v = start / 3.6
            private set
        var distance = 0.0
            private set
        private var turns = 0.0
        private var pitch = 0.0
        private var nextGps = 1.0
        private class Fix(val at: Double, val v: Double, val measured: Double)
        private val fixes = ArrayDeque<Fix>()

        // 置き直し: かかる時間と、行き先の角度
        private var moving = 0.0
        private var yawTo = 0.0
        private var tiltTo = 0.0
        private var rot = rotation()

        /** sec 秒かけて、スマホの向きを変える（ジャイロにも、その回転が出る） */
        fun remount(yaw: Double, tilt: Double, sec: Double) {
            yawTo = yaw
            tiltTo = tilt
            moving = sec
        }

        /** 止まっているときのエンジンの振動・走っているときの路面の揺れ */
        private fun rough() = if (v < 0.05) 0.02 else 0.03 + 0.12 * min(1.0, v / 12)

        private fun gauss(): Double {
            val u = max(1e-12, rnd.nextDouble())
            return kotlin.math.sqrt(-2 * kotlin.math.ln(u)) * cos(2 * PI * rnd.nextDouble())
        }

        /** 車の座標（前・左・上）→ スマホの座標の回転行列 */
        private fun rotation(): DoubleArray {
            val a = Math.toRadians(mountYaw)
            val b = Math.toRadians(mountTilt)
            return doubleArrayOf(
                sin(a), -cos(a), 0.0,
                sin(b) * cos(a), sin(b) * sin(a), cos(b),
                -cos(b) * cos(a), -cos(b) * sin(a), sin(b)
            )
        }

        private fun phone(f: Double, l: Double, u: Double) =
            DoubleArray(3) { rot[it * 3] * f + rot[it * 3 + 1] * l + rot[it * 3 + 2] * u }

        /** 向きを h 秒分だけ変えて、そのときのスマホの回転の速さ（スマホの座標）を返す */
        private fun turnPhone(h: Double): DoubleArray {
            if (moving <= 0) return DoubleArray(3)
            val k = min(1.0, h / moving)
            mountYaw += (yawTo - mountYaw) * k
            mountTilt += (tiltTo - mountTilt) * k
            moving -= h
            val old = rot
            rot = rotation()
            // 新しい向き × 古い向きの逆 = 単位行列 − [回転の速さ]× × h
            fun d(i: Int, j: Int) = (0..2).sumOf { rot[i * 3 + it] * old[j * 3 + it] }
            return doubleArrayOf((d(1, 2) - d(2, 1)) / 2 / h, (d(2, 0) - d(0, 2)) / 2 / h, (d(0, 1) - d(1, 0)) / 2 / h)
        }

        /**
         * sec 秒走る。
         * @param gps GPS の速度を届けるか
         * @param each 1 秒ごとに呼ぶ
         */
        fun drive(sec: Double, gps: Boolean, sensors: Boolean = true, each: (Double) -> Unit = {}) {
            val end = t + sec
            var nextSec = t + 1
            while (t < end - 1e-9) {
                val h = 1 / hz
                t += h
                val target = plan.target(t)
                val a = if (target <= 0 && v < 1) -0.8 else ((target - v) * 0.8).coerceIn(-1.6, 1.2)
                val was = v
                v = max(0.0, v + a * h)
                val acc = (v - was) / h
                distance += v * h
                if (tyre > 0) turns += v * h / tyre
                // 道の坂（±3%。350〜1300m の周期）・カーブ（半径 600m〜）と、加減速での車体の傾き
                val s = distance
                val slope = 0.022 * sin(2 * PI * s / 1300) + 0.008 * sin(2 * PI * s / 350 + 1)
                val p = slope + 0.004 * acc
                val pitchRate = (p - pitch) / h
                pitch = p
                val yaw = v * (sin(2 * PI * s / 1700) / 700 + sin(2 * PI * s / 610 + 2) / 2500)
                val g = 9.8
                val n = rough()
                // タイヤの 1 回転に 1 回・2 回の揺れ（速さの 2 乗に比例）
                val q = if (tyre > 0) (v / 27.8) * (v / 27.8) else 0.0
                val w1 = 0.09 * q * sin(2 * PI * turns)
                val w2 = 0.05 * q * sin(4 * PI * turns + 0.7)
                val f = phone(
                    acc + g * sin(p) + 0.5 * w1 + n * gauss(),
                    v * yaw + n * gauss(),
                    g * cos(p) + w1 + w2 + n * gauss()
                )
                val m = if (v < 0.05) 0.0008 else 0.004
                val w = phone(m * gauss(), -pitchRate + m * gauss(), yaw + m * gauss())
                val r = turnPhone(h)
                val ns = START + (t * 1e9).toLong()
                fun arrives() = sensors && (loss <= 0 || rnd.nextDouble() >= loss)
                fun late() = if (loss > 0) rnd.nextLong(-3_000_000L, 3_000_000L) else 0L
                if (arrives()) est.onAccel(ns + late(), f[0] + 0.05, f[1] - 0.04, f[2] + 0.06)
                if (arrives()) est.onGyro(ns + 3_000_000L + late(), w[0] + r[0] + bias[0], w[1] + r[1] + bias[1], w[2] + r[2] + bias[2])
                if (t >= nextGps) {
                    nextGps += 1.0
                    // 受信機の平滑化の分（0.25 秒）だけ前の速さが、さらに遅れて届く
                    fixes.addLast(Fix(t + gpsDelay, max(0.0, v - 0.25 * acc + 0.1 * gauss()), t))
                }
                while (fixes.isNotEmpty() && fixes.first().at <= t) {
                    val x = fixes.removeFirst()
                    if (gps) est.onSpeed(x.v, 0.3, START + (x.measured * 1e9).toLong())
                }
                if (t >= nextSec) {
                    nextSec += 1
                    each(t)
                }
            }
        }

        /** いまの差 [km/h] */
        val error: Double get() = (est.speed - v) * 3.6
    }

    /** GPS の無い間の、実際の車速との差 [km/h]（平均・最大・最後） */
    private class Result(val mean: Double, val worst: Double, val last: Double)

    /** 15 分走って向き・周長を覚えたあと、GPS の無い道に sec 秒入る */
    private fun tunnel(car: Car, sec: Double, print: String): Result {
        car.drive(900.0, gps = true)
        assertTrue("覚え終わっている\n" + car.est.report().joinToString("\n"), car.est.ready)
        var worst = 0.0
        var sum = 0.0
        var n = 0
        val from = car.distance
        var travel = 0.0
        car.drive(sec, gps = false) {
            travel += car.est.speed
            if (car.est.coasting) {
                worst = max(worst, abs(car.error))
                sum += abs(car.error)
                n++
            }
        }
        println("%s: %.0f 秒・%.1fkm ずれ 平均 %.2f・最大 %.2f・最後 %.2f km/h・距離 %.2f%%".format(
            print, sec, (car.distance - from) / 1000, sum / n, worst, abs(car.error), 100 * abs(travel / (car.distance - from) - 1)))
        assertTrue("GPS なしで計算している", car.est.coasting && n > sec - 10)
        return Result(sum / n, worst, abs(car.error))
    }

    private val town = arrayOf(0.0 to 0.0, 5.0 to 40.0, 60.0 to 0.0, 75.0 to 50.0, 130.0 to 20.0, 160.0 to 60.0)

    /** 長いトンネル（10 分・約 15km）: タイヤの回転の振動で、時間がたってもずれない */
    @Test
    fun longTunnelDoesNotDriftWithTyreVibration() {
        val plan = Plan(*town, 220.0 to 90.0, 500.0 to 75.0, 620.0 to 100.0, 900.0 to 85.0, 1000.0 to 100.0, 1150.0 to 70.0, 1300.0 to 95.0)
        for (seed in 1..3) {
            val r = tunnel(Car(plan, seed = seed), 600.0, "振動あり $seed")
            assertTrue("ずれの平均 ${r.mean} km/h", r.mean < 1.0)
            assertTrue("ずれの最大 ${r.worst} km/h", r.worst < 6.0)
            assertTrue("10 分後のずれ ${r.last} km/h", r.last < 2.0)
        }
    }

    /** タイヤの回転の振動が見えない車・置き方でも、ずれが増え続けない（v2.26 までは 4 分で 40〜80km/h ずれることがあった） */
    @Test
    fun longTunnelWithoutTyreVibrationStaysBounded() {
        val plan = Plan(*town, 220.0 to 90.0, 500.0 to 75.0, 620.0 to 100.0, 900.0 to 85.0, 1000.0 to 100.0, 1150.0 to 70.0, 1300.0 to 95.0)
        for (seed in 1..3) {
            val r = tunnel(Car(plan, tyre = 0.0, seed = seed), 600.0, "振動なし $seed")
            assertTrue("ずれの平均 ${r.mean} km/h", r.mean < 7.0)
            assertTrue("ずれの最大 ${r.worst} km/h", r.worst < 30.0)
        }
    }

    /** 渋滞のトンネル: 止まったら 0 になり、走り出してからも合っている */
    @Test
    fun stopAndGoInTunnel() {
        val plan = Plan(*town, 220.0 to 90.0, 500.0 to 75.0, 620.0 to 100.0, 870.0 to 60.0, 930.0 to 15.0, 960.0 to 0.0, 990.0 to 30.0,
            1030.0 to 0.0, 1050.0 to 20.0, 1080.0 to 0.0, 1110.0 to 80.0)
        val car = Car(plan)
        car.drive(900.0, gps = true)
        assertTrue(car.est.ready)
        var stopped = 0
        car.drive(300.0, gps = false) { t ->
            if (t > 975 && t < 989 || t > 1042 && t < 1049 || t > 1095 && t < 1109) {
                assertEquals("止まっている（$t 秒）", 0.0, car.v, 1e-6)
                assertTrue("車速 ${car.est.speed * 3.6} km/h（$t 秒）", car.est.speed * 3.6 < 1.0)
                if (car.est.stopped) stopped++
            }
            assertTrue("ずれ ${car.error} km/h（$t 秒）", abs(car.error) < 12.0)
        }
        assertTrue("停車と判定した秒数 $stopped", stopped > 15)
    }

    /** センサーの届く回数が違っても（100・200 回/秒、少しずれた 52 回/秒）、同じように使える */
    @Test
    fun worksAtOtherSensorRates() {
        val plan = Plan(*town, 220.0 to 90.0, 500.0 to 75.0, 620.0 to 100.0, 1000.0 to 80.0)
        for (hz in doubleArrayOf(52.0, 100.0, 200.0)) {
            val r = tunnel(Car(plan, hz = hz), 240.0, "%.0f 回/秒".format(hz))
            assertTrue("$hz 回/秒: ずれの最大 ${r.worst} km/h", r.worst < 4.0)
        }
    }

    /** センサーの値がときどき抜けても（3%。端末が忙しいときなど）・時刻がゆれても、タイヤの振動を使える */
    @Test
    fun worksWhenSensorValuesAreMissing() {
        val plan = Plan(*town, 220.0 to 90.0, 500.0 to 75.0, 620.0 to 100.0, 1000.0 to 80.0)
        for (hz in doubleArrayOf(50.0, 100.0)) {
            val car = Car(plan, hz = hz, loss = 0.03)
            val r = tunnel(car, 240.0, "3%% 抜ける・%.0f 回/秒".format(hz))
            assertTrue("$hz 回/秒: ずれの最大 ${r.worst} km/h\n" + car.est.report().joinToString("\n"), r.worst < 5.0)
        }
    }

    /**
     * 高速道路を一定の速さで走っている途中から始めても（自動の速度維持など、手がかりが少ない）、覚えて使える。
     * 100km/h・52 回/秒は「3 回 × 車速 ÷ 周長 = 1 秒に届く回数」となる周長（1.60m）が、本物（1.98m）と紛らわしい組み合わせ
     */
    @Test
    fun learnsWhileCruising() {
        val plan = Plan(0.0 to 100.0, 200.0 to 97.0, 420.0 to 100.0, 900.0 to 92.0, 1000.0 to 80.0)
        for (hz in doubleArrayOf(50.0, 52.0)) {
            val car = Car(plan, hz = hz, start = 100.0)
            val r = tunnel(car, 300.0, "一定の速さ・%.0f 回/秒".format(hz))
            assertTrue("$hz 回/秒: ずれの最大 ${r.worst} km/h\n" + car.est.report().joinToString("\n"), r.worst < 5.0)
        }
    }

    /** 走っている途中でスマホを置き直したら（ゆっくり・すばやく）、向きを覚え直してから使う */
    @Test
    fun relearnsAfterRemounting() {
        val plan = Plan(*town, 220.0 to 90.0, 400.0 to 70.0, 500.0 to 95.0, 640.0 to 75.0, 720.0 to 100.0, 800.0 to 80.0, 880.0 to 95.0, 960.0 to 80.0)
        for (sec in doubleArrayOf(3.0, 0.6)) {
            val car = Car(plan)
            car.drive(600.0, gps = true)
            assertTrue(car.est.ready)
            car.remount(-100.0, 60.0, sec)
            car.drive(8.0, gps = true)
            assertFalse("置き直した直後は使わない", car.est.ready)
            car.drive(292.0, gps = true)
            assertTrue("覚え直した\n" + car.est.report().joinToString("\n"), car.est.ready)
            var worst = 0.0
            car.drive(180.0, gps = false) { worst = max(worst, abs(car.error)) }
            println("置き直し（$sec 秒）: ずれの最大 %.2f km/h".format(worst))
            assertTrue("ずれの最大 $worst km/h", worst < 5.0)
        }
    }

    /** センサーを止めて（電池の節約）、また動かしたとき: 置き方が同じなら、覚えた向き・周長をすぐ使える */
    @Test
    fun resumesQuicklyAfterSensorPause() {
        val plan = Plan(*town, 220.0 to 90.0, 500.0 to 75.0, 620.0 to 100.0, 1100.0 to 80.0)
        val car = Car(plan)
        car.drive(900.0, gps = true)
        assertTrue(car.est.ready)
        car.est.onPause()
        car.drive(60.0, gps = true, sensors = false)
        assertFalse(car.est.ready)
        car.drive(20.0, gps = true)
        assertTrue("20 秒で使える\n" + car.est.report().joinToString("\n"), car.est.ready)
        var worst = 0.0
        car.drive(240.0, gps = false) { worst = max(worst, abs(car.error)) }
        assertTrue("ずれの最大 $worst km/h", worst < 5.0)
    }

    /** センサー・GPS のこわれた値（数でない・無限大・ありえない大きさ）が混ざっても、計算はこわれない */
    @Test
    fun ignoresBrokenValues() {
        val plan = Plan(*town, 220.0 to 90.0, 500.0 to 75.0)
        val car = Car(plan)
        val bad = doubleArrayOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1e30)
        var worst = 0.0
        val broken: (Double) -> Unit = { t ->
            val ns = car.est.time + 1
            for (x in bad) {
                car.est.onAccel(ns, x, 0.0, 9.8)
                car.est.onGyro(ns, 0.0, x, 0.0)
                car.est.onSpeed(x, 0.3, ns)
                car.est.onSpeed(20.0, x, ns)
            }
            assertTrue(car.est.speed.isFinite() && car.est.sigma.isFinite())
            if (t > 900) worst = max(worst, abs(car.error))
        }
        car.drive(900.0, gps = true, each = broken)
        assertTrue(car.est.ready)
        car.drive(120.0, gps = false, each = broken)
        assertTrue("ずれの最大 $worst km/h", worst < 4.0)
    }

    private companion object {
        const val START = 5_000_000_000L
    }
}
