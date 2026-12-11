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
 */
object NavFollow {

    /** 帯に出す文と距離 [m]（距離が分からなければ null）。pointId は目安にした施設（確認用） */
    class Banner(val text: String, val distanceM: Double?, val pointId: String?)

    /** すぐ目の前の施設（通過中）は飛ばして、その次にする [m] */
    const val SKIP_NEAR_M = 100.0

    /** これより遠い施設は目安にしない [m]（データの端などで、遠すぎる施設を出さない） */
    const val MAX_AHEAD_M = 100_000.0

    /** 一般道などで出す文 */
    const val FOLLOW_TEXT = "道なりに進む"

    /**
     * 次の案内が来るまでの帯。
     * @param s エンジンの最新の状態（古いとき・動いていないときは null）
     * @param etaText 到着予定時刻の表示（「20:56 着」。分からなければ null）
     */
    fun banner(s: HighwaySnapshot?, etaText: String?): Banner {
        if (s != null && s.status == EngineStatus.ON_HIGHWAY) {
            val p = nextPoint(s.facilities)
            if (p != null) return Banner("${p.displayName} まで道なり", p.distanceM, p.id)
        }
        return Banner(if (etaText.isNullOrBlank()) FOLLOW_TEXT else "$FOLLOW_TEXT・$etaText", null, null)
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
