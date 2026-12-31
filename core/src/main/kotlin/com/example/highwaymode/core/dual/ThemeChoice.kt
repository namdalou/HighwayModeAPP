package com.example.highwaymode.core.dual

/**
 * 画面のテーマ（v2.29）の設定と、ライト・ダークの決め方。スマホの画面と車の画面で別々に選べる（保存する番号は [AUTO]〜[DARK]）。
 */
object ThemeChoice {
    /** 自動: スマホの画面は端末のダークテーマの設定、車の画面は Android Auto が知らせる昼・夜に合わせる */
    const val AUTO = 0
    const val LIGHT = 1
    const val DARK = 2

    /**
     * ライトで描くか。
     * @param setting 設定（[AUTO]〜[DARK]。知らない番号は自動）
     * @param night 端末・車が知らせる「夜（ダーク）」か。分からなければ null（これまでの見た目 = ダークにする）
     */
    fun light(setting: Int, night: Boolean?): Boolean = when (setting) {
        LIGHT -> true
        DARK -> false
        else -> night == false
    }

    /** 押すたびに切り替えるときの、次の設定（自動 → ライト → ダーク → 自動） */
    fun next(setting: Int): Int = when (setting) {
        AUTO -> LIGHT
        LIGHT -> DARK
        else -> AUTO
    }
}
