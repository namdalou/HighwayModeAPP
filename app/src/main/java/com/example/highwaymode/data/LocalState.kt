package com.example.highwaymode.data

import android.content.Context
import com.example.highwaymode.core.dual.CarButtons

/**
 * この端末・このインストールだけの状態（v2.20）。
 * 自動バックアップ（res/xml の規則）にも設定の書き出しにも入れない（入れ直したとき・機種変更のときは最初から）。
 */
class LocalState(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("local_state", Context.MODE_PRIVATE)

    /**
     * 最初の説明（このアプリが使う情報と権限）に同意した版。0 = まだ。
     * 説明を変えたら [com.example.highwaymode.MainActivity] の DISCLOSURE_VERSION を上げる（もう一度出す）
     */
    var disclosureVersion: Int
        get() = sp.getInt("disclosure_version", 0)
        set(v) = sp.edit().putInt("disclosure_version", v).apply()

    /** Google Play のアプリ内アップデートで、更新を勧めた時刻（1 日に 1 回まで） */
    var updateAskedMs: Long
        get() = sp.getLong("update_asked_ms", 0L)
        set(v) = sp.edit().putLong("update_asked_ms", v).apply()

    // ---- 車の画面ごとの記録（v2.28。名前は CarScreenKey。車によって違うので、画面の大きさ・Android Auto の列の位置で分ける）

    /** 最後に使った車の画面（つないだ直後、画面の見分けが付くまでの間の、操作ボタンの出し方を決めるのに使う） */
    var carLastScreen: String
        get() = sp.getString("car_last_screen", "") ?: ""
        set(v) = sp.edit().putString("car_last_screen", v).apply()

    /** この車の画面で、画面のタップが届いたことがある（画面の下のバーなどで操作する。v2.31 から、届いていない車では右上のボタンで） */
    fun carTouchSeen(screen: String): Boolean = screen in screens("car_touch_screens")

    /** 画面の大きさ（CarScreenKey.size）だけで見当を付ける（左右の端が分かる前。v2.31） */
    fun guessCarTouch(size: String): Boolean = CarButtons.guessTouch(size, carLastScreen, screens("car_touch_screens"))

    fun noteCarTouch(screen: String) = addScreen("car_touch_screens", screen)

    /**
     * この車の画面では、Action.PAN を入れると余計なボタンが出る（タッチできない車。PAN を入れない）。
     * 取り違えて入れないままになると、タッチできる車で画面のボタンが効かなくなるので、別々の 2 回で出たときだけ、そうとみなす
     */
    fun carPanButton(screen: String): Boolean = "$screen x2" in screens("car_pan_button_screens")

    fun noteCarPanButton(screen: String) =
        addScreen("car_pan_button_screens", if (screen in screens("car_pan_button_screens")) "$screen x2" else screen)

    /** 車の画面ごとの記録を消す（タッチの受け取り方の設定を変えたとき。確かめ直す） */
    fun clearCarScreens() = sp.edit().remove("car_touch_screens").remove("car_pan_button_screens").apply()

    private fun screens(key: String): Set<String> = sp.getStringSet(key, null) ?: emptySet()

    private fun addScreen(key: String, screen: String) {
        val now = screens(key)
        // 取り出した集合は書き換えられないので、写しに足して保存する
        if (screen !in now) sp.edit().putStringSet(key, now + screen).apply()
    }
}
