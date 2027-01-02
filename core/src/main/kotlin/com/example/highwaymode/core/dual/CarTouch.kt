package com.example.highwaymode.core.dual

import kotlin.math.abs
import kotlin.math.hypot

/*
 * 車の画面（Android Auto）のタッチ操作の決まり（v2.28・v2.31）。Android に依存しない判断だけをここに置く（DualCarScreen が使う）。
 *
 * 利用者の報告「800×480 で右に Android Auto の列がある車で、下部の［音楽］［2画面］［ハイウェイ］を押しても反応しない」。
 *
 *  - Car App Library の説明では、画面のタッチ（タップ・ドラッグ）は、テンプレートの「地図の操作」のボタンに Action.PAN を
 *    入れたアプリに届く（https://developer.android.com/training/cars/apps/library/interact-map ）。v2.27 までは入れておらず、
 *    入れなくても届く車と、届かない車があった → PAN を入れる（PanProbe）
 *  - **PAN を入れても届かない車がある**（v2.28 を入れた利用者の車で確かめた。描画面 710×480・タッチ画面あり・PAN 入りで、
 *    何回押してもタップ 0 回。ほかのアプリの、Android Auto が描くボタンは効く）。資料にも「車によっては、この知らせは来ない。
 *    必要な操作はボタンで用意すること」とある（SurfaceCallback・NavigationTemplate の説明）。アプリから届くようにする方法は無いので、
 *    タップが一度も届いていない画面では、操作を Android Auto が描くボタンだけで行う（v2.31。[CarButtons]・DualGeometry.carHostButtons）
 *  - どちらの形にするかは、車（画面）ごとに覚える（CarScreenKey）。全部の車で 1 つの記録にしていた v2.27 までは、別の車で届いたあと、
 *    届かない車でも［画面切替］［メニュー］が出ず、車の画面から切り替える方法が無くなっていた
 */

/**
 * 車の画面の操作ボタンを、どちらが描くか（v2.31）。
 *  - Android Auto: 画面の右上（テンプレートのボタン）。アプリが描いた画面にさわっても届かない車でも押せる
 *  - アプリ: 画面の下のバー・再生ボタンなど。さわると届く車で使う（v2.30 までは、届かない車でもこちらだった）
 */
object CarButtons {
    /** 設定の番号（変えない）。自動: 画面のタップが届いたことのある画面だけ、アプリのボタンにする */
    const val AUTO = 0
    const val HOST = 1
    const val SCREEN = 2
    val LABELS = listOf("自動（標準）", "いつも右上（Android Auto のボタン）", "いつも画面の下")

    /** @param touchSeen この車の画面に、タップが届いたことがある */
    fun useHost(setting: Int, touchSeen: Boolean): Boolean = when (setting) {
        HOST -> true
        SCREEN -> false
        else -> !touchSeen
    }

    /** いまの画面構成のときに、切り替え先として右上に並べる 2 つ（並ぶ順はいつも 音楽 → 2画面 → ハイウェイ） */
    fun targets(now: DualLayout): List<DualLayout> = DualLayout.values().filter { it != now }

    /**
     * 画面の大きさだけが分かった時点で（左右の端の知らせが落ち着く前に）、この車の画面にタップが届いたことがあるとみなすか。
     * つないだ直後に、違う形の画面が一瞬出ないようにするための見当（正しい見分けは、端が落ち着いてから [CarScreenKey] で）
     * @param size [CarScreenKey.size]
     * @param last 最後に使った車の画面
     * @param seen タップが届いたことのある画面
     */
    fun guessTouch(size: String, last: String, seen: Set<String>): Boolean =
        if (CarScreenKey.sameSize(last, size)) last in seen else seen.any { CarScreenKey.sameSize(it, size) }
}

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
        return size(width, height, dpi) + (if (rail.isEmpty()) "" else "-$rail")
    }

    /** 名前のうち、描画面の大きさの部分（左右の端が分かる前でも決まる） */
    fun size(width: Int, height: Int, dpi: Int): String = "${width}x$height@$dpi"

    /** 名前 [key] の画面が、大きさ [size] の画面か */
    fun sameSize(key: String, size: String): Boolean = key == size || key.startsWith("$size-")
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
     * （一瞬だけ画面の並びが変わって見えないように）。
     * @param icons 「地図の操作」に、このアプリのボタン（メニュー・前の曲など）も入れている（v2.31。[CarButtons]）。
     *   そのボタンの列の分だけ片側が狭くなり続けるので、ずっと入れる前の端を使う（ボタンが出ている間は、描く側が列の分だけ空ける）
     */
    fun left(left: Int, right: Int, icons: Boolean = false): Int = if (holding(left, right, icons)) baseL else left

    fun right(left: Int, right: Int, icons: Boolean = false): Int = if (holding(left, right, icons)) baseR else right

    private fun holding(left: Int, right: Int, icons: Boolean) = when {
        state == State.WAIT -> false
        // 縦に並びきらないボタンは 2 列になる
        icons -> narrowed(left, right, MAX_COLUMNS_DP)
        else -> (state == State.CHECK || state == State.BACK) && narrowed(left, right)
    }

    /**
     * 右端に入れたこのアプリのボタン（v2.31）の列の分だけ、入れる前より狭くなっている幅 [px]。
     * 右側なら正、左側（左端に出る車）なら負、狭くなっていなければ 0
     */
    fun side(left: Int, right: Int): Int = when {
        state == State.WAIT || !narrowed(left, right, MAX_COLUMNS_DP) -> 0
        same(left - baseL) -> baseR - right
        else -> baseL - left
    }

    /** 片側だけ、ボタンの列の分だけ狭くなった */
    private fun narrowed(left: Int, right: Int, maxDp: Float = MAX_BUTTON_DP): Boolean {
        val l = left - baseL
        val r = baseR - right
        return (same(l) && button(r, maxDp)) || (same(r) && button(l, maxDp))
    }

    private fun same(px: Int) = abs(px) <= SAME_DP * density
    private fun button(px: Int, maxDp: Float) = px >= MIN_BUTTON_DP * density && px <= maxDp * density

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
        private const val MAX_COLUMNS_DP = 220f
        /** これより小さい違いは、動いていないとみなす [dp] */
        private const val SAME_DP = 6f
    }
}

/**
 * 画面をすばやく続けて押したときの扱い。
 *
 * Android Auto はダブルタップを「2 倍に拡大」（onScale）として知らせる。1 回目のタップは、先に onClick で知らせる車と、
 * 知らせない車が考えられる（拡大だけを使っていないと、続けて押したボタンが効かない）。また、どちらも onClick で届くこともある。
 * どの届き方でも、押した回数と「すばやく続けた 2 回目以降か」が同じになるようにそろえる。
 * 2 回目以降をどう使うかは呼ぶ側が決める（ページ送り・曲送りは押した分だけ、画面の切替・メニューは 1 回）
 */
class TapFilter(density: Float) {
    private val near = 48f * density
    private var lastX = 0f
    private var lastY = 0f
    private var lastAt = NEVER

    /** タップが届いた。@return すばやく続けて同じ所を押した 2 回目以降 */
    fun onClick(x: Float, y: Float, nowMs: Long): Boolean {
        val again = lastAt != NEVER && nowMs - lastAt < REPEAT_MS && hypot(x - lastX, y - lastY) < near
        lastX = x
        lastY = y
        lastAt = nowMs
        return again
    }

    /**
     * 「拡大・縮小」が届いた。
     * @return ダブルタップなら、まだ数えていないタップの数: 1 = 2 回目だけ（1 回目は [onClick] で届いている）、2 = 2 回とも。
     *         ダブルタップでなければ 0
     */
    fun onScale(x: Float, y: Float, factor: Float, nowMs: Long): Int {
        // 2 本指の拡大・縮小は少しずつ届く（倍率は 1 に近い）。位置が分からないときは負の値
        if (factor < DOUBLE_TAP_MIN || factor > DOUBLE_TAP_MAX || x < 0f || y < 0f) return 0
        return if (onClick(x, y, nowMs)) 1 else 2
    }

    companion object {
        /** これより短い間に同じ所を押したら「すばやく続けた」とみなす（Android のダブルタップは 0.3 秒まで。届く遅れの分を足す） */
        const val REPEAT_MS = 450L
        private const val NEVER = Long.MIN_VALUE
        private const val DOUBLE_TAP_MIN = 1.9f
        private const val DOUBLE_TAP_MAX = 2.1f
    }
}
