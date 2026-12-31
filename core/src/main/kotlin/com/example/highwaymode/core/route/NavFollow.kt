package com.example.highwaymode.core.route

import com.example.highwaymode.core.engine.EngineStatus
import com.example.highwaymode.core.engine.FacilityView
import com.example.highwaymode.core.engine.HighwaySnapshot
import com.example.highwaymode.core.facility.FacilityType

/**
 * カーナビの案内地点を過ぎたあと、次の案内の通知が届くまでの帯の表示（v2.24）。
 *
 * Android Auto で Google マップが案内しているとき、このアプリを車の画面の前に出している間は、Google マップは
 * このアプリに切り替えたときと、曲がる場所などが近づいたときにだけ案内の通知を出し、少しで消す（と考えられる）。
 * 曲がったあとに何 km も道なりが続く間は通知が来ないので、v2.23.2 は案内地点を過ぎると「案内中・20:56 着」とだけ
 * 出していた（利用者の報告: 数 km の直進の間、残りの距離も出ない）。いまは、次の案内が来るまで:
 *  - 高速道路を走行中（エンジンが前方の施設を出している）: 次の分かれ道（JCT・出口のある IC）までの道のりで
 *    「○○IC まで道なり」。その施設を過ぎたら次の施設に替わる（ナビが降りる IC を知らせていれば、一覧はその IC まで）
 *  - それ以外（一般道など）: 「道なりに進む」（到着予定時刻が分かれば「・20:56 着」をつける）
 *
 * ナビのアプリが次の案内の通知を出せば、それに替わる（[com.example.highwaymode.core.route.NavText] で読む）。
 *
 * v2.29 から（利用者の報告: 「○○km 直進」「○○:○○ 着」を出している間に Google マップの案内が進んでも変わらない）:
 * 案内が進んだのに通知が届いていないと分かったとき（[NavSession.trusted] が false）は、「道なり」とは言わない。
 *  - 高速道路: 「この先 ○○IC」と道のり（地図データからの事実だけ）
 *  - それ以外: 「次の案内を待っています」と、小さく「20:56 着・Google マップを開くと更新」
 *    （Google マップは、車の画面を切り替えたときに、いまの案内を通知で出す。利用者の実機で確認）
 */
object NavFollow {

    /** 帯に出す文と距離 [m]（距離が分からなければ null）。pointId は目安にした施設（確認用）、sub は小さく添える文 */
    class Banner(val text: String, val distanceM: Double?, val pointId: String?, val sub: String? = null)

    /** すぐ目の前の施設（通過中）は飛ばして、その次にする [m] */
    const val SKIP_NEAR_M = 100.0

    /** これより遠い施設は目安にしない [m]（データの端などで、遠すぎる施設を出さない） */
    const val MAX_AHEAD_M = 100_000.0

    /** 一般道などで出す文 */
    const val FOLLOW_TEXT = "道なりに進む"

    /** 案内が進んだのに、次の案内が届いていないときに出す文 */
    const val WAIT_TEXT = "次の案内を待っています"

    /**
     * 次の案内が来るまでの帯。
     * @param s エンジンの最新の状態（古いとき・動いていないときは null）
     * @param etaText 到着予定時刻の表示（「20:56 着」。分からなければ null）
     * @param trusted 案内が進めば通知が届く、とみなしてよいか（false なら「道なり」とは言わない。v2.29）
     * @param app ナビのアプリの名前
     */
    fun banner(s: HighwaySnapshot?, etaText: String?, trusted: Boolean = true, app: String = ""): Banner {
        if (s != null && s.status == EngineStatus.ON_HIGHWAY) {
            val p = nextPoint(s.facilities)
            if (p != null) return Banner(if (trusted) "${p.displayName} まで道なり" else "この先 ${p.displayName}", p.distanceM, p.id)
        }
        val eta = etaText?.takeIf { it.isNotBlank() }
        if (!trusted) {
            return Banner(WAIT_TEXT, null, null, listOfNotNull(eta, "${app.ifBlank { "ナビのアプリ" }}を開くと更新").joinToString("・"))
        }
        return Banner(if (eta == null) FOLLOW_TEXT else "$FOLLOW_TEXT・$eta", null, null)
    }

    /**
     * 次の分かれ道: 前方の施設のうち、いちばん近い JCT か出口のある IC（スマート IC を含む）。
     * SA・PA・料金所、この向きに出口の無い IC（出口なし）は分かれ道にしない
     */
    fun nextPoint(list: List<FacilityView>): FacilityView? = list.firstOrNull { f ->
        f.distanceM > SKIP_NEAR_M && f.distanceM < MAX_AHEAD_M &&
            (f.type == FacilityType.JCT || (f.type.isExit && !f.noExit))
    }

    /** 方角へ進む案内（出発したときの「東に進む」「国道1号を北西に進む」など。どこまで進むかは通知に無い） */
    private val HEADING = Regex("(北東|北西|南東|南西|北|南|東|西)(に|へ)(向かって)?進")
    private val HEADING_EN = Regex("head\\s*(north|south|east|west)", RegexOption.IGNORE_CASE)

    fun isHeadingStep(text: String): Boolean {
        val t = text.replace(" ", "").replace("　", "")
        return HEADING.containsMatchIn(t) || HEADING_EN.containsMatchIn(text)
    }
}
