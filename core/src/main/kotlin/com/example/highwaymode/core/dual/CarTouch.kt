package com.example.highwaymode.core.dual

import kotlin.math.abs
import kotlin.math.hypot

/*
 * 車の画面（Android Auto）のタッチ操作の決まり（v2.28）。Android に依存しない判断だけをここに置く（DualCarScreen が使う）。
 *
 * 利用者の報告「800×480 で右に Android Auto の列がある車で、下部の［音楽］［2画面］［ハイウェイ］を押しても反応しない」。
 *
 *  - Car App Library の決まりでは、画面のタッチ（タップ・ドラッグ）は、テンプレートの「地図の操作」のボタンに Action.PAN を
 *    入れたアプリにだけ届く（https://developer.android.com/training/cars/apps/library/interact-map ）。v2.27 までは入れておらず、
 *    入れなくても届く車と、届かない車があった → PAN を入れる（PanProbe）
 *  - 右上のボタンを 1 つに減らすかどうか（v2.18）を「どれかの車でタップが届いた」だけで決めていたので、別の車で届いたあとは、
 *    届かない車でも［画面切替］［メニュー］が出ず、車の画面から切り替える方法が無くなっていた → 車（画面）ごとに覚える（CarScreenKey）
 */

/**
 * 車の画面の見分け。タップが届いたか・PAN のボタンが出るかを、車（画面）ごとに覚えるための名前。
 * 同じ 800×480 でも、Android Auto の列が下にある車と横にある車を分ける。
 */
object CarScreenKey {
    /** 表示範囲の端が、画面の端からこの割合以上離れていれば、そちらに Android Auto の列などがあるとみなす */
    private const val RAIL = 0.08f

    /**
     * @param width 描画面の大きさ [px]
     * @param left いつも見えている範囲の端 [px]（分からなければ 0・描画面の大きさ）
     */
    fun of(width: Int, height: Int, dpi: Int, left: Int, right: Int, bottom: Int): String {
        val rail = StringBuilder()
        if (left >= width * RAIL) rail.append('L')
        if (width - right >= width * RAIL) rail.append('R')
        if (height - bottom >= height * RAIL) rail.append('B')
        return "${width}x$height@$dpi" + (if (rail.isEmpty()) "" else "-$rail")
    }
}

/**
 * テンプレートに Action.PAN を入れるかどうか。
 *
 * タッチできる車では、PAN のボタンは画面に出ない（指で直接さわれるため）。タッチできない車（ダイヤル操作など）では画面の端にボタンが出て、
 * アプリが使える範囲がその分だけ狭くなる。そこで、まず PAN なしで出して左右の端を覚え（[start]）、PAN を入れて端が狭くなったら
 * （＝ボタンが出た）外す。外して元に戻ったら、その画面では入れない（[buttonFound]。呼ぶ側が画面ごとに覚えておく）。
 * 戻らなければ、狭くなったのは別の理由（ほかのアプリと並べて表示したなど）なので、入れ直す。
 *
 * 状態を進める関数（start・onArea・onTime）は、テンプレートを作り直すなら true を返す。時刻は止まらずに進む時計のミリ秒。
 */
class PanProbe(private val density: Float) {

    enum class State(val label: String) {
        WAIT("まだ入れていない"),
        /** PAN を入れて、ボタンが出ないか見ている */
        CHECK("入れた（ボタンが出ないか確認中）"),
        ON("入れた"),
        /** 端が狭くなったので PAN を外し、元に戻るか見ている */
        BACK("外した（元に戻るか確認中）"),
        OFF("入れない")
    }

    var state = State.WAIT
        private set

    /** テンプレートに PAN を入れるか */
    val pan: Boolean get() = state == State.CHECK || state == State.ON

    /** この画面では PAN のボタンが出ると確かめた */
    var buttonFound = false
        private set

    // PAN を入れる前の左右の端 [px]
    private var baseL = 0
    private var baseR = 0
    private var since = 0L

    /** 最初から（設定を変えたとき） */
    fun reset() {
        state = State.WAIT
        buttonFound = false
    }

    /**
     * 画面が出て、左右の端が落ち着いた。
     * @param use PAN を入れる（true）・入れない（false）と決まっている。null なら、入れてみて確かめる
     * @param right 端が分からなければ 0
     */
    fun start(use: Boolean?, left: Int, right: Int, nowMs: Long): Boolean {
        val had = pan
        baseL = left
        baseR = right
        move(
            when {
                use == false -> State.OFF
                // 端を知らせてこない車: 比べるものが無いので、確かめずに入れる
                use == true || right <= left -> State.ON
                else -> State.CHECK
            },
            nowMs
        )
        return pan != had
    }

    /** 左右の端が届いた */
    fun onArea(left: Int, right: Int, nowMs: Long): Boolean {
        if (right <= left) return false
        if (state == State.CHECK && narrowed(left, right)) {
            move(State.BACK, nowMs)
            return true
        }
        if (state == State.BACK && same(left - baseL) && same(baseR - right)) {
            buttonFound = true
            move(State.OFF, nowMs)
        }
        return false
    }

    /** 時間がたった（状態が変わってから [CHECK_MS] 後に呼ぶ） */
    fun onTime(nowMs: Long): Boolean {
        if (nowMs - since < CHECK_MS) return false
        return when (state) {
            State.CHECK -> {
                move(State.ON, nowMs)
                false
            }
            State.BACK -> {
                // 外しても元に戻らない: 狭くなったのは PAN のボタンのせいではなかった
                move(State.ON, nowMs)
                true
            }
            else -> false
        }
    }

    /**
     * 描くときに使う左右の端。PAN のボタンのために狭くなっている間（外して知らせが来るまで）は、入れる前の端を返す
     * （一瞬だけ画面の並びが変わって見えないように）
     */
    fun left(left: Int, right: Int): Int = if (holding(left, right)) baseL else left

    fun right(left: Int, right: Int): Int = if (holding(left, right)) baseR else right

    private fun holding(left: Int, right: Int) = (state == State.CHECK || state == State.BACK) && narrowed(left, right)

    /** 片側だけ、ボタン 1 列分だけ狭くなった */
    private fun narrowed(left: Int, right: Int): Boolean {
        val l = left - baseL
        val r = baseR - right
        return (same(l) && button(r)) || (same(r) && button(l))
    }

    private fun same(px: Int) = abs(px) <= SAME_DP * density
    private fun button(px: Int) = px >= MIN_BUTTON_DP * density && px <= MAX_BUTTON_DP * density

    private fun move(s: State, nowMs: Long) {
        state = s
        since = nowMs
    }

    companion object {
        /** PAN を入れて（外して）から、端の変化を見る時間 */
        const val CHECK_MS = 4000L
        /** PAN のボタンの列の幅（丸いボタンと余白）の範囲 [dp] */
        private const val MIN_BUTTON_DP = 40f
        private const val MAX_BUTTON_DP = 140f
        /** これより小さい違いは、動いていないとみなす [dp] */
        private const val SAME_DP = 6f
    }
}

/**
 * 画面を 2 回続けてたたいたときの扱い。Android Auto はダブルタップを「2 倍に拡大」（onScale）として知らせ、
 * タップとしては知らせないことがある。ボタンを続けて押したときも効くように、これもタップとして扱う
 * （直前のタップが届いていたら、これまでどおり 1 回と数える）。
 */
class TapFilter(density: Float) {
    private val near = 48f * density
    private var lastX = 0f
    private var lastY = 0f
    private var lastAt = NEVER

    /** タップが届いた */
    fun onClick(x: Float, y: Float, nowMs: Long) {
        lastX = x
        lastY = y
        lastAt = nowMs
    }

    /** 「拡大・縮小」が届いた。@return タップとして扱う */
    fun onScale(x: Float, y: Float, factor: Float, nowMs: Long): Boolean {
        // 2 本指の拡大・縮小は少しずつ届く（倍率は 1 に近い）。位置が分からないときは負の値
        if (factor < DOUBLE_TAP_MIN || factor > DOUBLE_TAP_MAX || x < 0f || y < 0f) return false
        val again = lastAt != NEVER && nowMs - lastAt < DOUBLE_TAP_MS && hypot(x - lastX, y - lastY) < near
        onClick(x, y, nowMs)
        return !again
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE
        const val DOUBLE_TAP_MIN = 1.9f
        const val DOUBLE_TAP_MAX = 2.1f
        const val DOUBLE_TAP_MS = 600L
    }
}
