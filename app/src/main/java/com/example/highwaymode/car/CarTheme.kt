package com.example.highwaymode.car

import android.content.res.Configuration
import androidx.car.app.CarContext
import com.example.highwaymode.core.dual.ThemeChoice
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 車の画面のテーマ（v2.29）。設定（[setting]）が「自動」のときは、Android Auto が知らせる昼・夜に合わせる。
 *
 * 昼・夜を決めるのは Android Auto（ライト・ダークの設定、車のライトの点灯・消灯、明るさのセンサーなど）で、アプリに届くのは
 * 「いまは昼か夜か」だけ（Car App Library の `CarContext.isDarkMode` と `Session.onCarConfigurationChanged`）。
 * 車のライトの状態そのものを読む方法は、アプリには用意されていない。
 *
 * 知らせの値は、つながったとき（[onConnected]）と、変わったとき（[onHostChanged]）にだけ取る。**`isDarkMode` を定期的に読み直さないこと**:
 * この値は、このアプリの中の「車の画面の設定」に上書きで入っているだけなので、スマホの側の設定が変わる（スマホを横に向けたなど）と、
 * Android が全部の設定を組み直して、つながったときの値に戻してしまう（ResourcesManager.applyConfigurationToResources）。
 */
object CarTheme {

    /** 設定（[ThemeChoice.AUTO]〜。[com.example.highwaymode.data.AppSettings.apply] が Prefs.themeCar を写す） */
    @Volatile
    var setting = ThemeChoice.AUTO
        set(v) {
            field = v
            update()
        }

    /** 車の画面をライトで描くか（描画スレッドが毎フレーム読む） */
    @Volatile
    var light = false
        private set

    /** Android Auto が最後に知らせた値（夜なら true。まだ知らせが無ければ null） */
    @Volatile
    private var hostNight: Boolean? = null

    /** 確認用: つながってから、昼・夜が変わった知らせの回数と、最後の時刻 */
    @Volatile
    private var changes = 0
    @Volatile
    private var changedAtMs = 0L

    /** [light] が変わったとき（車の画面がすぐ描き直す） */
    @Volatile
    private var listener: (() -> Unit)? = null

    fun listen(l: () -> Unit) {
        listener = l
    }

    fun unlisten(l: () -> Unit) {
        if (listener === l) listener = null
    }

    /** Android Auto とつながった・開き直した（このとき `isDarkMode` は、いま届いたばかりの値） */
    fun onConnected(ctx: CarContext) {
        changes = 0
        changedAtMs = 0L
        hostNight = try {
            ctx.isDarkMode
        } catch (e: Exception) {
            null
        }
        update()
    }

    /**
     * Android Auto から、車の画面の設定が変わった知らせが来た（昼・夜のほかに、画面の大きさなどが変わったときも来る）。
     * @return ライト・ダークが切り替わったか
     */
    fun onHostChanged(config: Configuration): Boolean {
        val night = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        if (night != hostNight) {
            hostNight = night
            changes++
            changedAtMs = System.currentTimeMillis()
        }
        return update()
    }

    @Synchronized
    private fun update(): Boolean {
        val l = ThemeChoice.light(setting, hostNight)
        if (l == light) return false
        light = l
        listener?.invoke()
        return true
    }

    /** 確認用（「車の画面の表示範囲」に出す）。[ctx] の「いまの読み取り」は、上に書いた理由で、知らせと食い違うことがある */
    fun report(ctx: CarContext): String {
        val now = try {
            ctx.isDarkMode
        } catch (e: Exception) {
            null
        }
        val at = if (changedAtMs == 0L) "" else "・最後 ${SimpleDateFormat("H:mm:ss", Locale.JAPAN).format(Date(changedAtMs))}"
        return "テーマ ${if (light) "ライト" else "ダーク"}（設定 ${LABELS[setting.coerceIn(0, LABELS.size - 1)]}）・" +
            "Android Auto の知らせ ${nightLabel(hostNight)}・変わった回数 $changes$at・いまの読み取り ${nightLabel(now)}"
    }

    private fun nightLabel(night: Boolean?) = when (night) {
        null -> "まだ無い"
        true -> "夜"
        false -> "昼"
    }

    /** 設定の短い名前（[ThemeChoice] の番号の順） */
    val LABELS = arrayOf("自動", "ライト", "ダーク")
}
