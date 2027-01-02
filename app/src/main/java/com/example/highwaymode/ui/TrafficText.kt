package com.example.highwaymode.ui

import com.example.highwaymode.core.engine.TrafficView
import kotlin.math.min

/**
 * 渋滞情報の状態の言い方（ハイウェイの画面・設定画面・動作状態で共用。v2.30）。
 * 「渋滞なし」と言うのは、この先の道路の情報が実際に届いている範囲だけ（[TrafficView.coveredAheadM]）。
 * v2.29 までは、取得先が空の結果を返しても「渋滞なし」と出していた。
 */
object TrafficText {
    /** この先の情報がこれより短いときは「情報なし」とみなす [m] */
    private const val MIN_COVERED_M = 1_000.0

    /** いまの取得からの経過（「取得済」「3分前」） */
    private fun age(fetchedWallMs: Long): String {
        val min = ((System.currentTimeMillis() - fetchedWallMs) / 60_000).toInt()
        return if (min <= 0) "取得済" else "${min}分前"
    }

    /** この先の道路の情報が届いているか（null = 高速道路の外など、まだ分からない） */
    fun covered(t: TrafficView): Boolean? = t.coveredAheadM?.let { it >= MIN_COVERED_M }

    /** 近くに渋滞が無いときの一文。「この先98km 渋滞なし（2分前）」。この先の情報が届いていなければ null */
    fun clear(t: TrafficView): String? {
        val fetched = t.fetchedWallMs ?: return null
        if (covered(t) != true) return null
        // 先の方に渋滞があるときは、その手前まで
        val m = min(t.coveredAheadM ?: 0.0, t.nextJamDistanceM ?: Double.MAX_VALUE)
        return "この先${Formats.distance(m)} 渋滞なし（${age(fetched)}）"
    }

    /** 取得はできたが、この先の道路の情報が届いていないときの一文 */
    fun none(t: TrafficView): String? {
        val fetched = t.fetchedWallMs ?: return null
        return "この先の渋滞情報なし（${t.provider?.let { "$it " } ?: ""}${age(fetched)}）"
    }

    /** 設定画面・動作状態の説明（「TomTom 2分前・前方98kmの情報あり・12km先に渋滞3.4km」） */
    fun summary(t: TrafficView): String? {
        val fetched = t.fetchedWallMs ?: return null
        return buildString {
            t.provider?.let { append(it).append(' ') }
            append(age(fetched))
            when (covered(t)) {
                true -> {
                    append("・前方").append(Formats.distance(t.coveredAheadM ?: 0.0)).append("の情報あり")
                    val d = t.nextJamDistanceM
                    val l = t.nextJamLengthM
                    append("・")
                    if (d != null && l != null) {
                        append(Formats.distance(d)).append("先に").append(if (t.nextJamSlowOnly) "混雑" else "渋滞").append(Formats.distance(l))
                    } else append("渋滞なし")
                }
                false -> append("・この先の道路の情報は届いていません")
                null -> Unit
            }
        }
    }
}
