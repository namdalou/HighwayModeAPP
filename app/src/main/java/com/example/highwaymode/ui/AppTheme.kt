package com.example.highwaymode.ui

import android.app.Activity
import android.content.res.Configuration
import android.os.Build
import android.view.View
import android.view.WindowInsetsController
import com.example.highwaymode.R
import com.example.highwaymode.core.dual.ThemeChoice
import com.example.highwaymode.data.AppSettings

/**
 * スマホの画面のテーマ（v2.29）。設定（[AppSettings.themePhone]）が「自動」のときは、端末のダークテーマの設定に合わせる。
 * 車の画面のテーマ（[com.example.highwaymode.car.CarTheme]）とは別（スマホが夜の設定でも、車の画面は昼、ということがある）。
 *
 *  - 画面を作る前に [applyTo] で決める。色は [colors]、ダイアログの見た目は [dialogTheme]（どちらも、いまのテーマの値を毎回読む）
 *  - 設定画面は、端末の設定が変わると作り直される。スマホのメイン画面は作り直さずに、その場で塗り替える（MainActivity.updateTheme）
 */
object AppTheme {

    /** スマホの画面をライトで描くか（[refresh] が決める） */
    @Volatile
    var light = false
        private set

    /** 設定画面・ダイアログの色 */
    val colors: UiColors
        get() = if (light) UiColors.LIGHT else UiColors.DARK

    /** ダイアログ（AlertDialog）の見た目 */
    val dialogTheme: Int
        get() = if (light) android.R.style.Theme_DeviceDefault_Light_Dialog_Alert else android.R.style.Theme_DeviceDefault_Dialog_Alert

    /** 設定と、端末のダークテーマの設定から決め直す */
    fun refresh(a: Activity) {
        light = ThemeChoice.light(AppSettings.themePhone, phoneNight(a))
    }

    /** 端末がダークテーマか。Android 9 以前には端末のダークテーマの設定が無いので null（これまでの見た目のまま） */
    private fun phoneNight(a: Activity): Boolean? {
        if (Build.VERSION.SDK_INT < 29) return null
        return (a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    /** 画面（Activity）の見た目を決める。[Activity.onCreate] の super より前に、設定（AppSettings.apply）を読んでから呼ぶ */
    fun applyTo(a: Activity) {
        refresh(a)
        a.setTheme(if (light) R.style.Theme_HighwayMode_Light else R.style.Theme_HighwayMode_Dark)
    }

    /** ステータスバー・ナビゲーションバーの絵を、地の色に合わせて暗い色・明るい色にする（setContentView のあとに呼ぶ） */
    fun applyBarIcons(a: Activity) {
        // ライトは地が白く、絵は暗い色なので、ナビゲーションバーに Android が足す半透明の幕は要らない（地のシートを下の端まで見せる）
        if (Build.VERSION.SDK_INT >= 29) a.window.isNavigationBarContrastEnforced = !light
        if (Build.VERSION.SDK_INT >= 30) {
            val m = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            a.window.insetsController?.setSystemBarsAppearance(if (light) m else 0, m)
        } else {
            @Suppress("DEPRECATION")
            val m = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            val v = a.window.decorView
            @Suppress("DEPRECATION")
            v.systemUiVisibility = if (light) v.systemUiVisibility or m else v.systemUiVisibility and m.inv()
        }
    }

    /** 起動画面に伝えた設定（-1 = まだ） */
    private var splashSetting = -1

    /**
     * 次に起動したときに Android が出す起動画面（アプリの絵だけの画面）も、設定のテーマの色にする（Android 12 以降）。
     * 「自動」なら、端末のダークテーマの設定どおり（res/values-notnight-v29）。[Activity.onStart] 以降に呼ぶ
     */
    fun applySplash(a: Activity) {
        val s = AppSettings.themePhone
        if (Build.VERSION.SDK_INT < 31 || splashSetting == s) return
        splashSetting = s
        try {
            a.splashScreen.setSplashScreenTheme(
                when (s) {
                    ThemeChoice.LIGHT -> R.style.Theme_HighwayMode_Light
                    ThemeChoice.DARK -> R.style.Theme_HighwayMode_Dark
                    else -> 0
                }
            )
        } catch (e: Exception) {
            // 起動画面の色を替えられない端末
        }
    }
}

/**
 * 設定画面・ダイアログの色。[DARK] はこれまでの色、[LIGHT] はライトテーマ（v2.29）の色。
 * ライトの設定画面の地は、メインの画面と同じ白いシート（[SheetDrawable]。v2.32）で、[bg]・[bar] は 1 色でしか塗れないところに使う
 */
class UiColors private constructor(
    val bg: Int,
    /** 画面の上の帯（題名） */
    val bar: Int,
    /** まとまり（カード）の地・枠と、行の区切り線 */
    val card: Int,
    val cardEdge: Int,
    val divider: Int,
    val title: Int,
    val sub: Int,
    val accent: Int,
    val ok: Int,
    val warn: Int,
    val danger: Int,
    /** スイッチ: つまみ（オフ）・溝（オン・オフ）。オンのつまみは [accent] */
    val thumbOff: Int,
    val trackOn: Int,
    val trackOff: Int,
    /** ダイアログの中の文（ふつう・控えめ）と、入力欄の文字・見本の文字 */
    val body: Int,
    val bodyDim: Int,
    val input: Int,
    val hint: Int,
    /** 選ぶ画面で、いま選んでいる行の地 */
    val picked: Int,
    /** 色の見本の枠（ふつう・選んでいるもの） */
    val swatchEdge: Int,
    val swatchPicked: Int
) {
    companion object {
        val DARK = UiColors(
            bg = 0xFF0A0F14.toInt(),
            bar = 0xFF0F161D.toInt(),
            card = 0xFF131B23.toInt(),
            cardEdge = 0xFF1F2B36.toInt(),
            divider = 0xFF1C2630.toInt(),
            title = 0xFFE9EFF5.toInt(),
            sub = 0xFF8C98A5.toInt(),
            accent = 0xFF28BEF5.toInt(),
            ok = 0xFF4CD07D.toInt(),
            warn = 0xFFFFB300.toInt(),
            danger = 0xFFFF7A70.toInt(),
            thumbOff = 0xFFB7C0C9.toInt(),
            trackOn = 0x8028BEF5.toInt(),
            trackOff = 0xFF3A4652.toInt(),
            body = 0xFFD0D6DE.toInt(),
            bodyDim = 0xFF8D96A3.toInt(),
            input = 0xFFFFFFFF.toInt(),
            hint = 0xFF7D8590.toInt(),
            picked = 0xFF1C2C3A.toInt(),
            swatchEdge = 0x40FFFFFF,
            swatchPicked = 0xFFFFFFFF.toInt()
        )
        val LIGHT = UiColors(
            bg = 0xFFFFFFFF.toInt(),
            bar = 0xFFFFFFFF.toInt(),
            card = 0xFFFFFFFF.toInt(),
            cardEdge = 0xFFD3DBE8.toInt(),
            divider = 0xFFE6EAF2.toInt(),
            title = 0xFF1A2236.toInt(),
            sub = 0xFF5A667D.toInt(),
            accent = 0xFF006BA8.toInt(),
            ok = 0xFF15803D.toInt(),
            warn = 0xFF935C00.toInt(),
            danger = 0xFFC62828.toInt(),
            thumbOff = 0xFF8C98AB.toInt(),
            trackOn = 0x80006BA8.toInt(),
            trackOff = 0xFFCBD3E0.toInt(),
            body = 0xFF26324A.toInt(),
            bodyDim = 0xFF5F6B82.toInt(),
            input = 0xFF1A2236.toInt(),
            hint = 0xFF6F7B90.toInt(),
            picked = 0xFFE3F1FB.toInt(),
            swatchEdge = 0x33203A5C,
            swatchPicked = 0xFF006BA8.toInt()
        )
    }
}
