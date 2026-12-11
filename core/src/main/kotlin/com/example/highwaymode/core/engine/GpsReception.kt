package com.example.highwaymode.core.engine

import com.example.highwaymode.core.model.GpsFix
import kotlin.math.max

/**
 * GPS の受信状態（受信中・途切れた＝推測航法）の判定（v2.24）。
 *
 * v2.23 までは「最後の良い測位の時刻（受信機が測った時刻）から 2.2 秒」で推測航法に入れていた。
 * 測位は受信機が測ってから端末に届くまで 0.1〜1.5 秒ほど遅れる端末があり、毎秒の測位でも
 * 次が届く直前には 2.2 秒を超えるので、開けた場所でも「GPS」と「推測航法」が 1 秒ごとに入れ替わっていた
 * （利用者の報告）。いまは:
 *  - 測位が**届いた時刻**（[GpsFix.receivedNanos]）で数える（遅れの大きい端末でも毎秒届いていれば途切れない）
 *  - 待つ時間は、最近の良い測位の届く間隔に合わせる（間隔 × 2 + 0.6 秒。毎秒なら [minTimeoutSec] 2.6 秒、最大 6 秒）
 *  - 処理が詰まって周期処理が遅れた回は入らない（届いている測位がまだ処理されていないことがあるため）
 *  - 良い測位（誤差 50m 以内）が 1 回届いたら戻る
 *  - 車の GPS（Android Auto）は、スマホの GPS が途切れている間だけ使う（[phoneStale]。v2.23 までは測位の時刻の比べ方の
 *    せいで 3 回に 1 回だけ使われ、その合間に推測航法に入っていた）
 * 電池への影響は無い（測位の間隔・センサーは変えない。計算だけ）。
 */
class GpsReception(
    /** 待つ時間の下限 [s] */
    val minTimeoutSec: Double = 2.6,
    /** 待つ時間の上限 [s] */
    val maxTimeoutSec: Double = 6.0
) {
    /** 良い測位（スマホ・車のどちらでも）が最後に届いた時刻 [ns] */
    var lastGoodArrival = Long.MIN_VALUE
        private set
    /** スマホの良い測位が最後に届いた時刻 [ns] */
    var lastPhoneArrival = Long.MIN_VALUE
        private set
    /** 良い測位の届く間隔の平均 [s] */
    var intervalSec = 1.0
        private set
    /** 測位の遅れ（受信機が測ってから届くまで）の平均と最大 [s]（確認用） */
    var latencySec = 0.0
        private set
    var maxLatencySec = 0.0
        private set
    /** 受信が途切れている（推測航法） */
    var lost = false
        private set
    private var lostSince = Long.MIN_VALUE
    /** 推測航法に入った回数・最後に入ったときの経過時間 [s]・周期処理の遅れで入らなかった回数（確認用） */
    var lostCount = 0
        private set
    var lastLostAgeSec = Double.NaN
        private set
    var stallSkips = 0
        private set
    /** 受け取った測位の数（スマホ・車・誤差が大きくて使わなかったもの）（確認用） */
    var phoneFixes = 0
        private set
    var vehicleFixes = 0
        private set
    var poorFixes = 0
        private set

    /** 待つ時間 [s] */
    val timeoutSec: Double get() = (intervalSec * 2.0 + 0.6).coerceIn(minTimeoutSec, maxTimeoutSec)

    /** 測位を受け取ったとき（良い測位かどうかにかかわらず） */
    fun onFix(fix: GpsFix, good: Boolean) {
        if (fix.fromVehicle) vehicleFixes++ else phoneFixes++
        if (!good) {
            poorFixes++
            return
        }
        val a = fix.receivedNanos
        if (lastGoodArrival != Long.MIN_VALUE && a > lastGoodArrival) {
            val dt = (a - lastGoodArrival) * 1e-9
            // トンネルなどの長い途切れは間隔に数えない
            if (dt in 0.2..5.0) intervalSec += (dt - intervalSec) * 0.1
        }
        if (!fix.fromVehicle) {
            val lat = ((a - fix.timeNanos) * 1e-9).coerceIn(0.0, 5.0)
            latencySec += (lat - latencySec) * 0.1
            maxLatencySec = max(maxLatencySec * 0.999, lat)
            lastPhoneArrival = max(lastPhoneArrival, a)
        }
        lastGoodArrival = max(lastGoodArrival, a)
        lost = false
        lostSince = Long.MIN_VALUE
    }

    /** 最後の良い測位が届いてからの時間 [s]（まだ無ければ null） */
    fun ageSec(t: Long): Double? =
        if (lastGoodArrival == Long.MIN_VALUE) null else max(0.0, (t - lastGoodArrival) * 1e-9)

    /** スマホの GPS が途切れている（車の GPS を使ってよい） */
    fun phoneStale(t: Long): Boolean =
        lastPhoneArrival == Long.MIN_VALUE || (t - lastPhoneArrival) * 1e-9 > timeoutSec

    /**
     * 周期処理から呼ぶ。
     * @param stalled 前回の周期処理から長く間があいた（処理が詰まっていた）
     * @return 受信が途切れている（推測航法に入る・続ける）
     */
    fun update(t: Long, stalled: Boolean): Boolean {
        if (lost || lastGoodArrival == Long.MIN_VALUE) return lost
        val age = (t - lastGoodArrival) * 1e-9
        if (age > timeoutSec) {
            if (stalled) {
                stallSkips++
            } else {
                lost = true
                lostSince = t
                lostCount++
                lastLostAgeSec = age
            }
        }
        return lost
    }

    /** 受信中（途切れていない・最後の良い測位が新しい） */
    fun fresh(t: Long): Boolean {
        val age = ageSec(t) ?: return false
        return !lost && age <= timeoutSec
    }

    /** 途切れてからの時間 [s]（受信中なら 0） */
    fun lostForSec(t: Long): Double = if (!lost || lostSince == Long.MIN_VALUE) 0.0 else max(0.0, (t - lostSince) * 1e-9)
}
