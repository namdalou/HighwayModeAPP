package com.example.spectrum

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import com.example.highwaymode.core.color.ColorFlow
import com.example.highwaymode.core.color.LightTones
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * 画面全体(ジャケット/スペアナ/曲情報/操作/シーク)を描く。
 * 横長なら横レイアウト、縦長なら縦レイアウトに自動で切り替える。
 * スマホの View と Android Auto の Surface の両方から使う。
 *
 * 軽く・なめらかに描くための工夫:
 *  - スペアナの段(LED)は、段の色と隙間を描いた細い画像を模様として使い、1 本のバーを 1 回で描く
 *    (従来は段ごとに描いていたので 1 フレームで数百回)
 *  - バーの動きは経過時間で計算する(描く間隔が多少ぶれても、動く速さが変わらない)
 *  - ジャケットの縮小と代表色の計算は別スレッドで行う(曲が変わった瞬間に描画が止まらない)
 *  - 毎フレーム作り直していた背景のグラデーション・時刻の文字などは使い回す
 *
 * v2.29: ライトテーマ（[light]）。並び・大きさ・動きは同じで、色だけを替える（[MusicColors]・[LightSheet]・[LightTones]）。
 */
class PlayerRenderer {
    companion object {
        private val BOLD: Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

        /** スペアナのグラデーション（標準の青）: 一番下の色 / 一番上の色。色は設定（SpectrumStyle）で変えられる */
        private val BAR_BOTTOM = Color.rgb(0, 90, 200)     // 深い青
        private val BAR_TOP = Color.rgb(40, 190, 245)      // 明るい水色寄りの青

        /**
         * バーの動き（v2.10、v2.12 で速く）: 上がるときは時定数 [RISE_TAU] 秒ですぐ目標へ、下がるときは一定の速さ [FALL_PER_SEC]
         * （解析の値/秒。画面の高さでは毎秒約 4 本分）で落ちる。拍でパッと上がって、上がるよりは少しゆっくり落ちる
         */
        /** 2 画面でスペアナを重ねるとき、ジャケットの上からこの割合の位置からスペアナを始める（v2.17） */
        private const val OVERLAY_FROM = 0.32f
        /** 横長の区画で案内を出すとき（ジャケットが小さめなので、上の方から重ねてスペアナの高さを取る。v2.17.1） */
        private const val OVERLAY_FROM_WIDE = 0.25f
        /** ライトテーマの、スペアナに重なるジャケットにかける白い霧の濃さ（上から下へ。0〜255）と位置（v2.32） */
        private val VEIL = intArrayOf(0, 44, 138, 190, 255)
        private val VEIL_AT = floatArrayOf(0f, 0.12f, 0.32f, 0.55f, 1f)
        /** 白い霧が出るまで・音が止まってから消え始めるまで・消えるまでの時間（秒） */
        private const val VEIL_IN_SEC = 0.15f
        private const val VEIL_HOLD_SEC = 0.3f
        private const val VEIL_OUT_SEC = 0.5f
        private const val RISE_TAU = 0.012f
        private const val FALL_PER_SEC = 4.0f

        /** 案内の帯（スペアナの区画の上を使うとき）とスペアナの間 */
        private const val GUIDE_GAP = 5f

        /** 操作ボタンを描かない画面（[controls]）の、ボタンの場所 */
        private val NO_BUTTON = RectF()

        /** 長い曲名などの流し表示: 先頭で止める時間 / 末尾で止める時間 / 流す速さ(仮想座標/秒) */
        private const val MARQUEE_HOLD_START_MS = 3000L
        private const val MARQUEE_HOLD_END_MS = 1500L
        private const val MARQUEE_SPEED = 30f

        /** 再生バー(Android Auto 風の波): 波の高さ / 波の長さ / 流れる速さ(周/秒) */
        private const val WAVE_AMP = 2.4f
        private const val WAVE_LENGTH = 14f
        private const val WAVE_SPEED = 0.8f

        /**
         * 再生ボタンと再生バーの色(アクセント色)。アルバムアートから自動で決める。
         * ジャケットが白黒など色を取り出せないときはこの色を使う。
         */
        private val DEFAULT_ACCENT = Color.rgb(214, 208, 250)
        /** 同じく、ライトテーマのとき（v2.29。淡い藤色は白い背景に溶けるので、地の水色に合わせた青） */
        private val LIGHT_DEFAULT_ACCENT = Color.rgb(64, 132, 230)
        /** アクセント色の明るさ・鮮やかさ(Android Auto の淡いボタン色に合わせる) */
        private const val ACCENT_SATURATION = 0.35f
        private const val ACCENT_VALUE = 0.97f
        /** 曲が変わったときの色の切り替わりの速さ(1 フレームあたり。大きいほど速い) */
        private const val ACCENT_FADE = 0.08f

        /** ジャケットの縮小・代表色の計算用(描画のスレッドを止めないため) */
        private val artWorker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "spectrum-art-prep").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }

        /** 表示用のジャケットの大きさの上限(画素) */
        private const val ART_MAX_PX = 512

        /** ジャケットを正方形に切り抜いて、表示に十分な大きさまで縮小する(ハードウェア画像も可) */
        fun prepareArt(src0: Bitmap): Bitmap? = try {
            val src = if (src0.config == Bitmap.Config.HARDWARE) {
                src0.copy(Bitmap.Config.ARGB_8888, false) ?: src0
            } else {
                src0
            }
            val side = min(src.width, src.height)
            if (side <= 0) {
                null
            } else {
                val target = min(side, ART_MAX_PX)
                val m = Matrix().apply { setScale(target.toFloat() / side, target.toFloat() / side) }
                val out = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side, m, true)
                if (src !== src0 && src !== out) src.recycle()
                out
            }
        } catch (_: Throwable) {
            null
        }

        /** アルバムアートの代表色(鮮やかで面積の多い色相)を、淡いアクセント色にして返す */
        fun extractAccent(src: Bitmap): Int = try {
            extractAccentInner(src)
        } catch (_: Exception) {
            DEFAULT_ACCENT
        }

        private fun extractAccentInner(src0: Bitmap): Int {
            // ハードウェア画像は画素を直接読めないので、読める形式に写してから縮小する
            val src = if (src0.config == Bitmap.Config.HARDWARE) {
                src0.copy(Bitmap.Config.ARGB_8888, false) ?: return DEFAULT_ACCENT
            } else {
                src0
            }
            val small = Bitmap.createScaledBitmap(src, 24, 24, true)
            val hsv = FloatArray(3)
            val score = FloatArray(36)
            val hueSum = FloatArray(36)
            var total = 0
            for (y in 0 until small.height) for (x in 0 until small.width) {
                total++
                Color.colorToHSV(small.getPixel(x, y), hsv)
                val s = hsv[1]; val v = hsv[2]
                if (v < 0.25f || s < 0.2f) continue          // 暗すぎ・灰色に近い色は除く
                val b = (hsv[0] / 10f).toInt().coerceIn(0, 35)
                val w = s * s * v                              // 鮮やかな色ほど重視
                score[b] += w
                hueSum[b] += hsv[0] * w
            }
            if (small !== src) small.recycle()
            if (src !== src0) src.recycle()
            var best = 0
            for (i in 1 until 36) if (score[i] > score[best]) best = i
            // 色のある部分がほとんど無いジャケットは既定色
            if (score[best] < total * 0.01f) return DEFAULT_ACCENT
            val hue = hueSum[best] / score[best]
            return Color.HSVToColor(floatArrayOf(hue, ACCENT_SATURATION, ACCENT_VALUE))
        }

        /** アクセント色のボタン上に置くアイコン色(同じ色相の濃い色)。hsv は計算用の置き場（色がゆっくり変わる間は毎フレーム呼ぶため） */
        fun darkOf(c: Int, hsv: FloatArray = FloatArray(3)): Int {
            Color.colorToHSV(c, hsv)
            // 色味のほとんど無い色（白黒のジャケットの銀色）は、濃い灰色にする（色合いが決まらず、関係のない色になるため）
            if (hsv[1] >= 0.12f) hsv[1] = 0.55f
            hsv[2] = 0.25f
            return Color.HSVToColor(hsv)
        }
    }

    /** 仮想座標でのレイアウト定義 */
    private class Layout(
        val vw: Float, val vh: Float,
        val art: RectF,
        val spec: RectF,          // 曲情報ありのときのスペアナ
        val specOnly: RectF,      // 曲情報なしのときのスペアナ
        val textX: Float, val textRight: Float, val iconX: Float,
        val titleY: Float, val albumY: Float, val artistY: Float,
        val titleSize: Float, val subSize: Float,
        val prev: RectF, val play: RectF, val next: RectF,
        val seekX0: Float, val seekX1: Float, val seekY: Float,
        val timeY: Float, val timeSize: Float,
        val seekTouch: RectF,
        val hintY: Float,
        // ---- スペアナの見え方 ----
        val segUnit: Float,       // 1 段の高さ(隙間込み)。小さいほど段が細かく、動きが滑らか
        val gain: Float,          // 表示上の伸び。大きいほどバーが高く上がる
        val noiseFloor: Float,    // これ以下の小さな値は 0 とみなす(下の段のちらつき防止)
        val boldTitle: Boolean = false,
        val timeMargin: Float = 8f, // 再生時間・残り時間の文字の、画面の端からの位置
        // ---- v2.17（2 画面）----
        val guide: RectF? = null,      // カーナビの案内の帯の専用の場所（null なら、スペアナの区画の上を帯にする）
        val overlay: Boolean = false   // スペアナをジャケットの下の部分に重ねる（参考の車載の表示のように）
    )

    /**
     * 横画面(Android Auto 全画面・横向きスマホ・ディスプレイオーディオ): 高さ 214、幅は画面の比率に合わせる(400〜640)。
     * 左上ジャケット、右にスペアナ(高め)、左下に曲情報、右下に大きい操作ボタン、最下部にシーク。
     * v2.9 までは幅 400 に固定して画面に収めていたので、横に長い画面(車の 1920x720 など)では左右に大きな余白が出ていた。
     * v2.10 から、横に長い分はスペアナ・曲情報・シークを横に広げる(ジャケット・文字・ボタンの大きさと形はそのまま)。
     * v2.11: v2.10 は端まで使いすぎて窮屈だったので、左右に幅の約 4.5%（18〜28）、上に 12 の余白を取る
     * （テレビ・車の画面の「見やすい範囲」の目安（端から 3.5〜5%）と、スマホの縦画面の余白（幅の約 4%）に合わせた）。
     */
    private fun landscapeLayout(vw: Float): Layout {
        val m = (vw * 0.045f).coerceIn(18f, 28f)   // 左右の余白
        val top = 12f
        val artSize = 110f
        val right = vw - m
        return Layout(
            vw = vw, vh = 214f,
            art = RectF(m, top, m + artSize, top + artSize),        // 下端をスペアナの下端に揃える
            spec = RectF(m + artSize + 18f, top, right, top + artSize),
            specOnly = RectF(m, top, right, top + artSize + 4f),
            textX = m + 20f, textRight = right - 160f, iconX = m,
            titleY = 142f, albumY = 160f, artistY = 178f,
            titleSize = 14f, subSize = 12f,
            prev = RectF(right - 140f, 140f, right - 106f, 174f),
            play = RectF(right - 100f, 139f, right - 40f, 175f),
            next = RectF(right - 34f, 140f, right, 174f),
            seekX0 = m + 62f, seekX1 = right - 70f, seekY = 198f,
            timeY = 202f, timeSize = 11f,
            seekTouch = RectF(m + 56f, 186f, right - 64f, 214f),
            hintY = 202f,
            // LED のブロックはスマホの縦画面と同じ大きさ（段の間隔 5.5）、伸びも縦画面と同じ 1.0（v2.12。1.25 だと上に張り付いて見えた）
            segUnit = 5.5f, gain = 1.0f, noiseFloor = 0.03f,
            timeMargin = m
        )
    }
    private val landscape = landscapeLayout(400f)
    private var landscapeCache: Layout? = null
    private var landscapeW = 0
    private var landscapeH = 0

    /**
     * 縦画面: 幅 240 固定、高さは実際の画面比率に合わせる(縦長スマホでも余白が出ないように)。
     * 上に曲情報、その下にジャケット、ジャケットの下にスペアナ（重ねない）、最下部に操作とシーク。
     * v2.5 まではジャケットの下半分にスペアナを重ねていたが、消えている段・表示窓を描く表示ではジャケットに被るので、
     * v2.6 から重ねずに上下に並べる（ジャケットの大きさは画面の高さに合わせる）。
     */
    private fun portraitLayout(vh: Float): Layout {
        val midTop = 100f
        val midBottom = if (controls) vh - 74f else vh - 32f
        val gap = 10f
        val artSize = ((midBottom - midTop - gap) * 0.56f).coerceIn(96f, 168f)
        val specTop = midTop + artSize + gap
        return Layout(
            vw = 240f, vh = vh,
            art = RectF(120f - artSize / 2, midTop, 120f + artSize / 2, midTop + artSize),
            spec = RectF(10f, specTop, 230f, midBottom),
            specOnly = RectF(10f, 40f, 230f, midBottom),
            textX = 34f, textRight = 228f, iconX = 12f,
            titleY = 34f, albumY = 60f, artistY = 86f,
            titleSize = 17f, subSize = 15f,
            prev = button(52f, vh - 61f, 80f, vh - 33f),
            play = button(95f, vh - 62f, 145f, vh - 32f),
            next = button(160f, vh - 61f, 188f, vh - 33f),
            seekX0 = 50f, seekX1 = 190f, seekY = vh - 16f,
            timeY = vh - 12f, timeSize = 9f,
            seekTouch = RectF(44f, vh - 28f, 196f, vh),
            hintY = vh - 12f,
            segUnit = 5.5f, gain = 1.0f, noiseFloor = 0.03f
        )
    }
    private var portraitCache: Layout? = null

    /**
     * 操作ボタンを描かない横長の画面（v2.31。[controls] = false。Android Auto が描くボタンで操作する車）: 幅は横画面と同じ決め方、高さは画面いっぱい。
     * 右上の隅（いつも出ている Android Auto のボタン。cornerW × cornerH）を空けて、その左に曲名・アルバム名・アーティスト名、
     * 下にジャケット（左）とスペアナ（右。操作ボタンが無い分だけ高い）、いちばん下に再生位置のバー
     */
    private fun openLayout(vw: Float, vh: Float, cornerW: Float, cornerH: Float): Layout {
        val m = (vw * 0.045f).coerceIn(18f, 28f)
        val right = vw - m
        val titleSize = 17f
        val subSize = 14f
        // 文字はボタンの左。狭すぎるときは、ボタンの下に横いっぱい
        val beside = min(right, vw - cornerW - 8f)
        val below = cornerH > 0f && beside - (m + 20f) < 110f
        val titleY = (if (below) cornerH else 6f) + titleSize
        val albumY = titleY + subSize + 5f
        val artistY = albumY + subSize + 5f
        val seekY = vh - 16f
        val midTop = max(artistY + 10f, cornerH + 6f)
        val midBottom = seekY - 14f
        // ジャケットの下端は、スペアナの下端（バーの根もと）にそろえる
        val a = min(midBottom - midTop, vw * 0.38f)
        return Layout(
            vw = vw, vh = vh,
            art = RectF(m, midBottom - a, m + a, midBottom),
            spec = RectF(m + a + 18f, midTop, right, midBottom),
            specOnly = RectF(m, max(12f, cornerH + 6f), right, midBottom),
            textX = m + 22f, textRight = if (below) right else beside, iconX = m,
            titleY = titleY, albumY = albumY, artistY = artistY,
            titleSize = titleSize, subSize = subSize,
            prev = NO_BUTTON, play = NO_BUTTON, next = NO_BUTTON,
            seekX0 = m + 62f, seekX1 = right - 70f, seekY = seekY,
            timeY = seekY + 4f, timeSize = 11f,
            seekTouch = RectF(m + 56f, seekY - 12f, right - 64f, vh),
            hintY = seekY + 4f,
            segUnit = 5.5f, gain = 1.0f, noiseFloor = 0.03f,
            timeMargin = m
        )
    }

    /** 操作ボタンの場所（描かない画面では空） */
    private fun button(l: Float, t: Float, r: Float, b: Float): RectF = if (controls) RectF(l, t, r, b) else NO_BUTTON

    /**
     * 操作ボタン（再生・前の曲・次の曲）を描く。false にすると描かず、その分だけジャケットとスペアナを大きくする
     * （v2.31。画面にさわっても届かない車では、Android Auto が描くボタンで操作する。押せないボタンは描かない）
     */
    var controls = true
        set(v) {
            if (field == v) return
            field = v
            clearLayouts()
        }

    private fun clearLayouts() {
        landscapeCache = null
        portraitCache = null
        splitCaches.fill(null)
        soloLay = null
    }

    /**
     * 2 画面（車の画面・スマホ横画面の左側。Spectrum 4 : ハイウェイ 5）用: 幅 400 固定、高さは区画の比率に合わせる。
     * 上に曲名・アルバム名・アーティスト名（アイコン付き。運転中でも読めるよう大きく）、
     * 中段にジャケットとスペアナ、下に操作ボタンとシーク。
     *
     * v2.17: 利用者の報告「2 画面でマップの案内を出すと、スペアナも案内の帯もとても小さい（特に Android Auto）」。
     * v2.16 までは、ジャケットの横（縦長の区画では下）の残りにスペアナを置き、案内の帯もその上の一部を使っていたので、
     * 車の 800×480 では帯の文字が約 12px、スペアナの高さが約 80px しかなかった。参考の車載の表示（ジャケットに大きなバーを重ねる）にならって:
     *  - 案内の帯は区画のいちばん上に横いっぱい・大きく（[guide]。区画の高さの約 19%）。案内中は文字を 2 行（曲名・アーティスト名）に減らす
     *  - スペアナはジャケットの下の部分に重ねて、横いっぱい・下は操作ボタンの上まで使う（[overlay]。表示窓・消えている段は描かない）
     *  - 縦長の区画（車の 2 画面など）: ジャケットを中央に大きく、文字はその上
     *  - 横長の区画（スマホの横画面の 2 画面など）: ジャケットを左に、文字はその右、スペアナは文字の下に横いっぱい
     *  - アナログメーターは針の板でジャケットが隠れるので重ねない（v2.16 までと同じ並び。案内の帯の扱いだけ新しくする）
     *
     * v2.17.1: 利用者の報告「2 画面で案内を出すと、曲名だけになった。アルバム名・アーティスト名も出して（小さくはしないで。
     * 音楽とハイウェイの幅の比率は変えないで）」。案内中も 3 行（曲名・アルバム名・アーティスト名）を出す:
     *  - 縦長の区画（車の 2 画面）: 文字を 3 行に戻す（ジャケットとスペアナが少し小さくなるだけで足りる）
     *  - 横長の区画（スマホの横画面の 2 画面など）: 縦に並べると足りないので、全画面の横の配置と同じく
     *    「文字は左下・操作ボタンは右下」にする（[splitWideGuide]）
     *
     * v2.18: 2 画面の下部バーをハイウェイ側の下だけにして、音楽側は下端まで使うようになった（利用者の車 800×480 で
     * 区画が 357×323 → 357×383。高さ 362 → 429）。高さ 380 以上（縦長の並び）でも、案内を出すときは 480 未満なら
     * [splitWideGuide] を使う（縦長の並びに 2 行の帯と 3 行の文字を足すと、スペアナが約 105 しか残らない。
     * [splitWideGuide] なら帯 2 行・ジャケット 195・スペアナ 183）。メーターの縦の並び（ジャケットの下にメーター）は、
     * 中段の高さ 260 以上から（それより低いと、左にジャケット・右にメーター 2 つの方が大きく見える）。
     */
    private fun splitLayout(vh: Float, guide: Boolean, overlay: Boolean): Layout {
        val m = 12f
        val right = 400f - m
        // 案内を出すとき、縦長でない区画（高さ 480 未満）は別の並び（文字と操作ボタンを下に横並び）
        if (guide && vh < 480f) return splitWideGuide(vh, overlay)
        val roomy = vh >= 290f
        val titleSize = if (roomy) 27f else 24f
        val subSize = if (roomy) 20f else 18f
        val gap = if (roomy) 8.5f else 7.5f

        val seekY = vh - 12f
        val playH = if (roomy) 50f else 44f
        val ctrlCy = seekY - 17f - playH / 2
        val side = playH * 0.92f
        val midBottom = if (controls) ctrlCy - playH / 2 - 9f else seekY - 15f

        // 案内の帯（ナビ中）: いちばん上に横いっぱい
        val g = if (guide) RectF(m, 8f, right, 8f + (vh * 0.19f).coerceIn(52f, 104f)) else null
        val top0 = g?.let { it.bottom + 6f } ?: 0f
        val stacked = vh >= 380f

        val art: RectF
        val spec: RectF
        val iconX: Float
        val textX: Float
        val titleY: Float
        var albumY: Float
        var artistY: Float
        if (stacked || !overlay) {
            // 文字は上に横いっぱい（曲名・アルバム名・アーティスト名の 3 行。v2.17.1 から案内中も 3 行）
            iconX = 16f
            textX = 46f
            titleY = top0 + titleSize * 1.22f
            albumY = titleY + subSize + gap
            artistY = albumY + subSize + gap - 0.5f
            val midTop = artistY + subSize * 0.5f + 6f
            val midH = midBottom - midTop
            if (overlay) {
                // 縦長: ジャケットを中央に大きく、スペアナはジャケットの下の部分に重ねて横いっぱい
                val a = (midH * 0.78f).coerceIn(80f, 300f).coerceAtMost(midH)
                art = RectF(200f - a / 2, midTop, 200f + a / 2, midTop + a)
                spec = RectF(m, midTop + a * OVERLAY_FROM, right, midBottom)
            } else if (midH >= 260f) {
                // メーター（重ねない）: 縦長はジャケットの下に
                val a = ((midH - 10f) * 0.56f).coerceIn(90f, 210f)
                art = RectF(200f - a / 2, midTop, 200f + a / 2, midTop + a)
                spec = RectF(m, midTop + a + 10f, right, midBottom)
            } else {
                // メーター（重ねない）: 横長は左にジャケット、右にメーター
                val a = min(midH, 172f).coerceAtLeast(40f)
                val at = midTop + (midH - a) / 2
                art = RectF(m, at, m + a, at + a)
                spec = RectF(m + a + 16f, midTop, right, midBottom)
            }
        } else {
            // 横長で重ねる（案内なし）: ジャケットは左に中段の高さいっぱい、文字はその右、スペアナは文字の下に横いっぱい
            val midTop = top0 + 10f
            // 曲名の幅を残すため、ジャケットは幅の約 4 割（170）まで
            val a = (midBottom - midTop).coerceIn(40f, 170f)
            art = RectF(m, midTop, m + a, midTop + a)
            iconX = art.right + 12f
            textX = iconX + 30f
            titleY = midTop + titleSize * 1.02f
            albumY = titleY + subSize + gap
            artistY = albumY + subSize + gap - 0.5f
            val textBottom = artistY + subSize * 0.5f
            spec = RectF(m, max(textBottom + 6f, midTop + a * OVERLAY_FROM), right, midBottom)
        }
        return Layout(
            vw = 400f, vh = vh,
            art = art,
            spec = spec,
            specOnly = RectF(m, top0 + 40f, right, midBottom),
            textX = textX, textRight = right, iconX = iconX,
            titleY = titleY, albumY = albumY, artistY = artistY,
            titleSize = titleSize, subSize = subSize,
            prev = button(130f - side * 1.55f, ctrlCy - side / 2, 130f - side * 0.55f, ctrlCy + side / 2),
            play = button(200f - playH, ctrlCy - playH / 2, 200f + playH, ctrlCy + playH / 2),
            next = button(270f + side * 0.55f, ctrlCy - side / 2, 270f + side * 1.55f, ctrlCy + side / 2),
            seekX0 = 66f, seekX1 = 334f, seekY = seekY,
            timeY = seekY + 4f, timeSize = 11f,
            seekTouch = RectF(60f, seekY - 13f, 340f, vh),
            hintY = seekY + 4f,
            segUnit = 5.5f,
            gain = 1.0f,
            noiseFloor = 0.03f,
            boldTitle = true,
            guide = g,
            overlay = overlay
        )
    }
    /**
     * 2 画面の横長の区画（スマホの横画面の 2 画面・横に長い車の 2 画面）で、カーナビの案内を出すとき（v2.17.1）。
     *  - いちばん上に案内の帯（横いっぱい。区画の高さの約 15.5%。1 行で、距離を大きく）
     *  - 中段にジャケット（左）とスペアナ（ジャケットの下の部分に重ねて横いっぱい。メーターは重ねずにジャケットの右）
     *  - 下に曲名・アルバム名・アーティスト名の 3 行（左。大きさは 22・17）と、操作ボタン（右）。全画面の横の配置と同じ形
     *  - いちばん下に再生位置のバー
     * 縦に 3 行を足すとスペアナが約 50 しか残らないので、文字と操作ボタンを横に並べて高さを空けた
     * （スマホの横画面の 2 画面で、スペアナの高さは v2.17 の 84 とほぼ同じ 85）
     *
     * v2.18: 高さ 380〜480 の区画（下部バーをハイウェイ側だけにした車の 2 画面。利用者の車で 429）にも使う。
     * 高さに余裕がある分（380 → 440 で 0 → 1）、帯を 2 行の大きさ（最大 80）、文字（22・17 → 24・18.5）、
     * 操作ボタン、ジャケット（170 → 200 まで）を少しずつ大きくする。高さ 380 未満は v2.17.1 と同じ
     */
    private fun splitWideGuide(vh: Float, overlay: Boolean): Layout {
        val m = 12f
        val right = 400f - m
        val k = ((vh - 380f) / 60f).coerceIn(0f, 1f)
        val titleSize = 22f + 2f * k
        val subSize = 17f + 1.5f * k
        val gap = 6f + k
        val g = RectF(m, 6f, right, 6f + (vh * (0.155f + 0.025f * k)).coerceIn(40f, 60f + 20f * k))
        // 下から: 再生位置のバー → 3 行の文字（左）と操作ボタン（右）
        val seekY = vh - 11f
        val artistY = seekY - 19f
        val albumY = artistY - subSize - gap
        val titleY = albumY - subSize - gap
        val textTop = titleY - titleSize * 0.92f
        val cy = (textTop + artistY + subSize * 0.25f) / 2f
        val playH = 42f + 4f * k
        val playW = 66f + 6f * k
        val side = 36f + 3f * k
        val next = RectF(right - side, cy - side / 2, right, cy + side / 2)
        val play = RectF(next.left - 8f - playW, cy - playH / 2, next.left - 8f, cy + playH / 2)
        val prev = RectF(play.left - 8f - side, cy - side / 2, play.left - 8f, cy + side / 2)
        // 中段: ジャケット（左）とスペアナ
        val midTop = g.bottom + 6f
        val midBottom = (if (controls) min(textTop, play.top) else textTop) - 8f
        val a = (midBottom - midTop).coerceIn(40f, 170f + 30f * k)
        val art = RectF(m, midTop, m + a, midTop + a)
        val spec = if (overlay) RectF(m, midTop + a * OVERLAY_FROM_WIDE, right, midBottom)
        else RectF(art.right + 14f, midTop, right, midBottom)
        return Layout(
            vw = 400f, vh = vh,
            art = art,
            spec = spec,
            specOnly = RectF(m, midTop, right, midBottom),
            textX = m + 30f, textRight = if (controls) prev.left - 10f else right, iconX = m,
            titleY = titleY, albumY = albumY, artistY = artistY,
            titleSize = titleSize, subSize = subSize,
            prev = if (controls) prev else NO_BUTTON, play = if (controls) play else NO_BUTTON, next = if (controls) next else NO_BUTTON,
            seekX0 = 66f, seekX1 = 334f, seekY = seekY,
            timeY = seekY + 4f, timeSize = 11f,
            seekTouch = RectF(60f, seekY - 12f, 340f, vh),
            hintY = seekY + 4f,
            segUnit = 5.5f,
            gain = 1.0f,
            noiseFloor = 0.03f,
            boldTitle = true,
            guide = g,
            overlay = overlay
        )
    }

    /** 2 画面の表示（案内の有無・重ねるかどうかの組み合わせごと） */
    private val splitCaches = arrayOfNulls<Layout>(4)

    /** 2 画面（左右に並べたとき）の表示にする */
    var large = false

    private var lay = landscape

    // ---- スペアナの本数・段数のもとになる「音楽だけの画面」（v2.26）
    private var soloW = 0
    private var soloH = 0
    /** 音楽だけの画面の右上の隅で、Android Auto のボタンのために空けておく大きさ [px]（v2.31。[controls] = false のときだけ使う） */
    private var cornerW = 0f
    private var cornerH = 0f
    /** 音楽だけの画面の配置と、1 単位あたりの画素数（大きさが変わったときだけ作り直す） */
    private var soloLay: Layout? = null
    private var soloScale = 1f
    /** いまは 2 画面（音楽だけの画面とは配置が違う） */
    private var inSplit = false

    /**
     * 同じ画面で「音楽だけ」にしたときの、音楽の区画の大きさ（画素）を知らせる（v2.26。毎フレーム呼んでよい）。
     *
     * 利用者の報告「Android Auto の 2 画面で、スペアナのブロックの数や上下の動き方が、音楽だけの画面（正しい表示）と違う」。
     * ブロックの大きさは配置の座標（仮想座標）で決めていたが、2 画面と音楽だけの画面では 1 単位の画素数が違うので
     * （利用者の車で 0.89 と 1.53）、2 画面だけブロックが小さく・多くなっていた（38 本 × 20 段 → 41 本 × 32 段）。
     * v2.26 からは、2 画面でも**そのときの音楽だけの画面と同じ本数・段数**で描く（[drawSpectrum]）。
     * 知らせが無ければ（0）、いまの区画を音楽だけの画面とみなす
     * @param freeW 音楽だけの画面の右上の隅で、Android Auto のボタンのために空けておく幅 [px]（v2.31。[controls] = false のときだけ）
     * @param freeH 同じく高さ [px]
     */
    fun setSoloSize(w: Int, h: Int, freeW: Float = 0f, freeH: Float = 0f) {
        if (w == soloW && h == soloH && freeW == cornerW && freeH == cornerH && (soloLay != null || w <= 0 || h <= 0)) return
        if (freeW != cornerW || freeH != cornerH) landscapeCache = null
        soloW = w
        soloH = h
        cornerW = freeW
        cornerH = freeH
        val sl = if (w > 0 && h > 0) soloLayout(w, h) else null
        soloLay = sl
        if (sl != null) soloScale = min(w / sl.vw, h / sl.vh)
    }

    /** 音楽だけの画面の配置（区画 w×h 画素。縦長なら縦、ほかは横） */
    private fun soloLayout(w: Int, h: Int): Layout =
        if (h > w) portraitLayout(portraitVh(w, h)) else wideLayout(w, h)

    /** 横長の音楽だけの画面の配置。操作ボタンを描かない画面は、高さも区画いっぱいに使う（[openLayout]） */
    private fun wideLayout(w: Int, h: Int): Layout {
        val vw = landscapeVw(w, h)
        if (controls) return landscapeLayout(vw)
        val k = min(w / vw, h / 214f)
        return openLayout(vw, h / k, cornerW / k, cornerH / k)
    }

    private fun portraitVh(w: Int, h: Int): Float = (240f * h / w).coerceIn(380f, 560f)
    private fun landscapeVw(w: Int, h: Int): Float = (214f * (if (h > 0) w.toFloat() / h else 1f)).coerceIn(400f, 640f)

    /** ジャケット(アルバムアート)がタップされたときの処理 */
    var onArtTap: (() -> Unit)? = null

    // ---- 画面のテーマ（v2.29）----

    /** いまのテーマの色 */
    private var col = MusicColors.DARK

    /**
     * ライトテーマ（白を基調に、ピンクと水色）で描く。ダーク（これまでの色）とは色だけが違う。描くスレッドで変えること。
     * ライトテーマでは背景を塗らないので、持ち主が先に画面全体のシート（[LightSheet]）を塗っておくこと
     * （音楽・ハイウェイ・下のバーのどれも同じ 1 枚の上に描くので、画面を分けても地の色が途中で切れない）
     */
    var light = false
        set(v) {
            if (field == v) return
            field = v
            col = if (v) MusicColors.LIGHT else MusicColors.DARK
            painter.light = v
            // 覚えておいたグラデーション・色を作り直す。ボタンの色は、なめらかに変えずにすぐ替える
            shadeTop = Float.NaN
            artAccentValid = false
            lightAccentFor = 0
            accentJump = true
        }

    /** カーナビの案内の帯がタップされたときの処理（スマホではナビのアプリを開く。車の画面では何もしない） */
    var onGuideTap: (() -> Unit)? = null

    private val n = SpectrumEngine.BANDS
    private val target = FloatArray(n)
    private val level = FloatArray(n)
    private val peak = FloatArray(n)

    private var scale = 1f
    private var ox = 0f
    private var oy = 0f

    private val bg = Paint()
    private val shape = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    /** 背景のグラデーション(区画が変わったときだけ作り直す) */
    private var bgTop = Float.NaN
    private var bgLeft = Float.NaN
    private var bgHeight = -1
    private var bgStyle = -1
    private val bgColors = IntArray(2)

    /** スペアナの表示（LED・バー・ライン・ドット・レトロ・メーターなど）を描く部品 */
    private val painter = SpectrumPainter(n)
    /** 帯ごとの見える高さ（0〜1）と、ピークを止めておく時刻 */
    private val visArr = FloatArray(n)
    private val peakHoldUntil = LongArray(n)
    /** スペアナを描く区画（メーターはジャケットの下に） */
    private val specRect = RectF()

    /** いまのバーの色（帯ごと）。色の設定・ジャケットが変わったときだけ作り直す */
    private val barBottoms = IntArray(n) { BAR_BOTTOM }
    private val barTops = IntArray(n) { BAR_TOP }
    private var colorsForTheme = -1
    private var colorsForVersion = -1
    private var colorsForArt = Int.MIN_VALUE

    /** バーの動きの計算に使う、前回描いた時刻 */
    private var lastSpecMs = 0L
    private var lastFrameMs = 0L
    /** 前のフレームからの経過(60fps の 1 フレームを 1 とする) */
    private var frameDt = 1f

    private val iconRect = RectF()
    private val artSrc = Rect()

    /** 曲名などの幅(文字と大きさが同じ間は測り直さない) */
    private val widthCache = arrayOf(WidthEntry(), WidthEntry(), WidthEntry())

    private class WidthEntry {
        var text = ""
        var size = 0f
        var bold = false
        var width = 0f
    }

    /** 再生位置の文字(1 秒ごとに作る) */
    private var posSec = -1L
    private var remSec = Long.MIN_VALUE
    private var posText = ""
    private var remText = ""

    /** 曲名・アルバム名・アーティスト名それぞれの流し表示の状態 */
    private class Marquee {
        var text = ""
        var start = 0L
    }
    private val marquees = Array(3) { Marquee() }

    // ---- アクセント色(アルバムアート連動) ----
    private var artRef: Bitmap? = null
    private var accentTarget = DEFAULT_ACCENT
    private var accR = Color.red(DEFAULT_ACCENT).toFloat()
    private var accG = Color.green(DEFAULT_ACCENT).toFloat()
    private var accB = Color.blue(DEFAULT_ACCENT).toFloat()
    private var accent = DEFAULT_ACCENT
    private var accentDark = darkOf(DEFAULT_ACCENT)
    /** テーマが変わった直後: アクセント色を、なめらかに変えずにすぐ替える */
    private var accentJump = false
    /** ライトテーマのアクセント色と、その元の色（元の色が変わったときだけ作り直す） */
    private var lightAccent = LIGHT_DEFAULT_ACCENT
    private var lightAccentFor = 0

    /** 表示用に縮小したジャケット(別スレッドで作る)と、その元の画像 */
    @Volatile private var artShown: Bitmap? = null
    @Volatile private var artShownFor: Bitmap? = null
    @Volatile private var artRequested: Bitmap? = null
    @Volatile private var accentReady = DEFAULT_ACCENT
    /** ジャケットから選んだバーの色（[ArtPalette]。0 = ジャケットなし） */
    @Volatile private var artBarReady = 0
    /** 色の設定が「ジャケットの色」のときのアクセント色（[artBarReady] から作ったバーの上の色）と、その元の色 */
    private var artAccent = DEFAULT_ACCENT
    private var artAccentFor = 0
    private var artAccentValid = false
    private val accentPair = IntArray(2)
    private val hsvTmp = FloatArray(3)

    /**
     * ジャケットが変わったら、縮小した画像と代表色を別スレッドで作り、できたら差し替える。
     * 代表色へはなめらかに近づける。
     */
    private fun updateAccent(dtFrames: Float, nowMs: Long) {
        val bmp = NowPlaying.art
        if (bmp !== artRef) {
            artRef = bmp
            artRequested = bmp
            if (bmp == null || bmp.isRecycled) {
                accentReady = DEFAULT_ACCENT
                artBarReady = 0
                artShown = null
                artShownFor = bmp
            } else {
                artWorker.execute {
                    val small = prepareArt(bmp)
                    val acc = extractAccent(small ?: bmp)
                    val barBase = ArtPalette.dominant(small ?: bmp) ?: 0
                    if (artRequested === bmp) {
                        artShown = small
                        artShownFor = bmp
                        accentReady = acc
                        artBarReady = barBase
                    }
                }
            }
        }
        // 色の設定が「ジャケットの色」のときは、再生ボタン・再生位置のバーも、スペアナのバーと同じ色（バーの上の色）にする（v2.15）。
        // それまでは、ボタンの色だけ別の方法でジャケットから選んでいて、スペアナと違う色になることがあった
        accentTarget = if (SpectrumStyle.theme == SpectrumStyle.THEME_ART) {
            val art = artBarReady
            if (art != artAccentFor || !artAccentValid) {
                artAccentFor = art
                artAccentValid = true
                // スペアナのバーと同じ作り方（ジャケットの色が無いときは、バーと同じ標準の青）
                if (art != 0) SpectrumStyle.gradientFor(art, accentPair) else SpectrumStyle.fixedColors(SpectrumStyle.THEME_BLUE, accentPair)
                // 白い背景では、バーの上の色は元の下の濃い色から作る（[LightTones]）
                artAccent = accentPair[if (light) 0 else 1]
            }
            if (light) onLight(artAccent) else artAccent
        } else if (SpectrumStyle.theme == SpectrumStyle.THEME_GRADIENT) {
            // 「グラデーション」: スペアナの真ん中の帯の上の色（いっしょにゆっくり変わる。v2.26）
            val k = ColorFlow.step(ColorFlow.tickAt(nowMs), n / 2, n)
            if (light) onLight(ColorFlow.lightTops[k]) else ColorFlow.tops[k]
        } else {
            if (light) onLight(accentReady) else accentReady
        }
        val k = if (accentJump) 1f else 1f - (1f - ACCENT_FADE).pow(dtFrames)
        accentJump = false
        accR += (Color.red(accentTarget) - accR) * k
        accG += (Color.green(accentTarget) - accG) * k
        accB += (Color.blue(accentTarget) - accB) * k
        val c = Color.rgb(accR.roundToIntSafe(), accG.roundToIntSafe(), accB.roundToIntSafe())
        if (c != accent) {
            accent = c
            accentDark = darkOf(c, hsvTmp)
        }
    }

    /** ライトテーマのアクセント色（白い背景ではっきり見え、上に白い絵を描ける濃さ） */
    private fun onLight(c: Int): Int {
        if (c != lightAccentFor) {
            lightAccentFor = c
            lightAccent = if (c == DEFAULT_ACCENT) LIGHT_DEFAULT_ACCENT else LightTones.accent(c)
        }
        return lightAccent
    }

    private fun Float.roundToIntSafe(): Int = (this + 0.5f).toInt().coerceIn(0, 255)

    /**
     * 設定のバーの色を反映する（毎フレーム呼ぶが、色の設定・ジャケットが変わったときだけ作り直す）。
     *  - 決まった色: 下を濃く・上を明るくしたグラデーション
     *  - ジャケットの色: ジャケットから選んだ色（[ArtPalette]）を同じようなグラデーションに。ジャケットが無いときは標準の青
     *  - カラーコード: 指定の色を中ほどにしたグラデーション
     *  - 虹色: 低音の赤から高音の紫まで、帯ごとに色を変える
     */
    private fun updateBarColors(nowMs: Long) {
        val t = SpectrumStyle.theme
        if (t == SpectrumStyle.THEME_GRADIENT) {
            // 「グラデーション」: 時刻に合わせて色を進める（スマホ・車・設定画面の見本で同じ色になる。v2.26）
            colorsForTheme = t
            painter.setFlow(ColorFlow.tickAt(nowMs))
            return
        }
        val ver = SpectrumStyle.version
        val art = if (t == SpectrumStyle.THEME_ART) artBarReady else 0
        if (t == colorsForTheme && ver == colorsForVersion && art == colorsForArt) return
        colorsForTheme = t
        colorsForVersion = ver
        colorsForArt = art
        SpectrumStyle.colorsFor(t, art, barBottoms, barTops)
        painter.setColors(barBottoms, barTops)
    }

    private val wavePath = Path()
    /** 波の高さ(再生中は WAVE_AMP、停止中は 0 へなめらかに変化) */
    private var waveAmp = 0f

    fun setSpectrum(v: FloatArray) {
        System.arraycopy(v, 0, target, 0, min(v.size, n))
    }

    /** バー・ピーク・再生バーの波がまだ動いている（描き直す間隔を決めるのに使う） */
    val animating: Boolean
        get() {
            if (waveAmp > 0.05f || painter.animating) return true
            return sounding() || (light && veilMoving)
        }

    /** 音が出ている（バーかピークが見えている、またはこれから伸びる） */
    private fun sounding(): Boolean {
        for (i in 0 until n) if (target[i] > 0.01f || level[i] > 0.01f || peak[i] > 0.01f) return true
        return false
    }

    /** ダークテーマの背景（v2.8 から、どの表示の種類も同じ） */
    private fun drawBackground(c: Canvas, l: Float, t: Float, w: Int, h: Int, style: Int) {
        if (t != bgTop || l != bgLeft || h != bgHeight || style != bgStyle) {
            bgTop = t
            bgLeft = l
            bgHeight = h
            bgStyle = style
            SpectrumPainter.screenBackground(style, bgColors)
            bg.shader = LinearGradient(l, t, l, t + h, bgColors[0], bgColors[1], Shader.TileMode.CLAMP)
        }
        c.drawRect(l, t, l + w, t + h, bg)
    }

    fun draw(c: Canvas, left: Int, top: Int, w: Int, h: Int) {
        val l = left.toFloat()
        val t = top.toFloat()
        val style = SpectrumStyle.visual
        if (!light) drawBackground(c, l, t, w, h, style)
        // 前のフレームからの経過(60fps のときを 1 とする)。描く間隔がぶれても動きの速さを保つ
        val nowMs = SystemClock.uptimeMillis()
        val dtFrames = if (lastFrameMs == 0L) 1f else ((nowMs - lastFrameMs) / (1000f / 60f)).coerceIn(0f, 6f)
        lastFrameMs = nowMs
        frameDt = dtFrames
        updateAccent(dtFrames, nowMs)
        updateBarColors(nowMs)
        if (light) stepVeil()

        val aspect = if (h > 0) w.toFloat() / h else 1f
        // カーナビの案内（ナビ中）
        guideShown = Guidance.active
        lay = if (large && aspect in 0.62f..1.75f) {
            // 2 画面: 区画の比率に合わせた表示（曲名・アルバム名・アーティスト名を大きく）。
            // 案内の有無・メーターかどうかで並びが変わる（v2.17）
            val vh = (400f / aspect).coerceIn(250f, 600f)
            val overlay = !SpectrumStyle.isMeter(style)
            val k = (if (guideShown) 1 else 0) + (if (overlay) 2 else 0)
            val sc = splitCaches[k]
            if (sc != null && sc.vh == vh) sc else splitLayout(vh, guideShown, overlay).also { splitCaches[k] = it }
        } else if (h > w) {
            val vh = portraitVh(w, h)
            val pc = portraitCache
            if (pc != null && pc.vh == vh) pc else portraitLayout(vh).also { portraitCache = it }
        } else {
            // 横画面: 幅を画面の比率に合わせる（横に長い画面でも左右に余白を出さない）
            val lc = landscapeCache
            if (lc != null && w == landscapeW && h == landscapeH) {
                lc
            } else {
                landscapeW = w
                landscapeH = h
                wideLayout(w, h).also { landscapeCache = it }
            }
        }
        inSplit = large || soloW != w || soloH != h
        scale = min(w / lay.vw, h / lay.vh)
        ox = l + (w - lay.vw * scale) / 2f
        oy = t + (h - lay.vh * scale) / 2f

        c.save()
        c.translate(ox, oy)
        c.scale(scale, scale)
        // カーナビの案内（ナビ中）: 2 画面は専用の場所（いちばん上）、ほかはスペアナの区画の上の部分に帯を出す（一般道でも）
        if (NowPlaying.hasInfo) {
            drawArt(c)
            if (lay.overlay) drawArtShade(c)
            drawSpectrum(c, guideSplit(lay.spec))
            drawTexts(c)
            drawControls(c)
            if (NowPlaying.durationMs > 0 || NowPlaying.state != null) drawSeek(c)
        } else {
            // 曲情報が取れないとき: スペアナを大きく表示
            drawSpectrum(c, guideSplit(lay.specOnly))
            drawControls(c)
            drawHint(c)
        }
        if (guideShown) drawGuidance(c, guideRect)
        c.restore()
    }

    // ---------------------------------------------------------------- カーナビの案内の帯

    private var guideShown = false
    private val guideRect = RectF()
    private val guideSpec = RectF()
    private val guidePath = Path()
    private var gkVersion = -1
    private var gkAvail = -1f
    private var gkLine = ""
    private var gkDist = ""
    private var gkSub = ""
    private var gkTwo = false
    private var gkSize = -1f

    /** 案内を出すときは、スペアナの区画の上を帯に使い、残りをスペアナにする（2 画面は専用の場所があるので、スペアナはそのまま） */
    private fun guideSplit(spec: RectF): RectF {
        if (!guideShown) return spec
        lay.guide?.let {
            guideRect.set(it)
            return spec
        }
        val bh = guideBandH(spec.height())
        guideRect.set(spec.left, spec.top, spec.right, spec.top + bh)
        guideSpec.set(spec.left, spec.top + bh + GUIDE_GAP, spec.right, spec.bottom)
        return guideSpec
    }

    /** スペアナの区画の上を案内の帯にするときの、帯の高さ */
    private fun guideBandH(specH: Float): Float = (specH * 0.3f).coerceIn(28f, 40f)

    private fun drawGuidance(c: Canvas, r: RectF) {
        // 地の色: 濃い緑（Google マップの案内の色）と、上側の細い光
        shape.style = Paint.Style.FILL
        shape.color = Color.rgb(14, 102, 56)
        c.drawRoundRect(r, 6f, 6f, shape)
        shape.color = Color.argb(40, 255, 255, 255)
        c.drawRect(r.left + 5f, r.top + 0.8f, r.right - 5f, r.top + 1.5f, shape)
        // 背の高い帯（2 画面の専用の場所。v2.17）は、距離と 2 行の案内の文で描く
        val tall = r.height() >= 70f && r.width() / r.height() < 6f
        // 矢印（ナビアプリの画像。無ければ案内の文から描く）
        val ih = if (tall) r.height() * 0.74f else r.height() - 8f
        val iy = r.centerY() - ih / 2f
        iconRect.set(r.left + (if (tall) 8f else 5f), iy, r.left + (if (tall) 8f else 5f) + ih, iy + ih)
        val icon = Guidance.icon
        if (icon != null && !icon.isRecycled) {
            artSrc.set(0, 0, icon.width, icon.height)
            c.drawBitmap(icon, artSrc, iconRect, bmpPaint)
        } else {
            drawArrow(c, iconRect, Guidance.arrow)
        }
        val x = iconRect.right + 7f
        val avail = r.right - 6f - x
        // 背の高い帯: 1 行目に距離を大きく、その下に案内の文を 2 行まで
        if (tall) {
            drawGuidanceTall(c, r, x, avail)
            return
        }
        // 2 段（距離の下に案内の文）にするか: 区画が横に長くなければ 2 段
        val two = r.width() / r.height() < 7.5f
        val big = r.height() * (if (two) 0.40f else 0.5f)
        val small = r.height() * (if (two) 0.30f else 0.36f)
        if (Guidance.version != gkVersion || avail != gkAvail || two != gkTwo || big != gkSize) {
            gkVersion = Guidance.version
            gkAvail = avail
            gkTwo = two
            gkSize = big
            gkDist = Guidance.distanceM?.let { Guidance.distanceLabel(it) } ?: ""
            if (gkDist.isEmpty()) {
                // 距離の読めない案内（「東に進む」など）は、案内の文そのものを大きく出す（v2.17.1。
                // v2.17 まではアプリの名前を大きく出していて、肝心の案内が小さかった）
                text.typeface = BOLD
                text.textSize = big
                // 1 段だけの帯では、小さく添える文も続けて出す（v2.29。2 段なら下の段に出す）
                val sub = Guidance.sub
                val line = if (two || sub == null) Guidance.text.orEmpty() else Guidance.text.orEmpty() + "・" + sub
                gkLine = TextUtils.ellipsize(line, text, avail.coerceAtLeast(10f), TextUtils.TruncateAt.END).toString()
                text.typeface = Typeface.DEFAULT
                text.textSize = small
                gkSub = TextUtils.ellipsize(sub ?: Guidance.source, text, avail.coerceAtLeast(10f), TextUtils.TruncateAt.END).toString()
            } else {
                text.typeface = BOLD
                text.textSize = big
                val distW = text.measureText(gkDist) + 6f
                text.typeface = Typeface.DEFAULT
                text.textSize = small
                val lineAvail = if (two) avail else avail - distW
                gkLine = TextUtils.ellipsize(Guidance.text.orEmpty(), text, lineAvail.coerceAtLeast(10f), TextUtils.TruncateAt.END).toString()
            }
        }
        text.textAlign = Paint.Align.LEFT
        text.color = Color.WHITE
        if (gkDist.isEmpty()) {
            // 距離なし: 案内の文を大きく（2 段なら下に、添える文かアプリの名前を小さく）
            text.typeface = BOLD
            text.textSize = big
            if (two) {
                c.drawText(gkLine, x, r.top + r.height() * 0.46f, text)
                text.typeface = Typeface.DEFAULT
                text.textSize = small
                text.color = Color.rgb(222, 245, 230)
                c.drawText(gkSub, x, r.top + r.height() * 0.84f, text)
            } else {
                c.drawText(gkLine, x, r.centerY() + big * 0.36f, text)
            }
        } else if (two) {
            text.typeface = BOLD
            text.textSize = big
            val y1 = r.top + r.height() * 0.46f
            c.drawText(gkDist, x, y1, text)
            text.typeface = Typeface.DEFAULT
            text.textSize = small
            text.color = Color.rgb(222, 245, 230)
            c.drawText(gkLine, x, r.top + r.height() * 0.84f, text)
        } else {
            val base = r.centerY() + big * 0.36f
            text.typeface = BOLD
            text.textSize = big
            c.drawText(gkDist, x, base, text)
            val xx = x + text.measureText(gkDist) + 6f
            text.typeface = Typeface.DEFAULT
            text.textSize = small
            text.color = Color.rgb(222, 245, 230)
            c.drawText(gkLine, xx, base, text)
        }
        text.typeface = Typeface.DEFAULT
    }

    private var gtVersion = -1
    private var gtAvail = -1f
    private var gtSize = -1f
    private var gtDist = ""
    private var gtLine1 = ""
    private var gtLine2 = ""

    /**
     * 背の高い案内の帯（2 画面の専用の場所。v2.17）: 距離（大きく）と、案内の文（2 行まで。収まらなければ末尾を省く）。
     * 距離の読めない案内は、案内の文の頭を大きく、残りを小さく（残りが無ければ、添える文かアプリの名前を小さく。v2.17.1）
     */
    private fun drawGuidanceTall(c: Canvas, r: RectF, x: Float, avail: Float) {
        val h = r.height()
        val big = h * 0.34f
        val small = h * 0.205f
        if (Guidance.version != gtVersion || avail != gtAvail || small != gtSize) {
            gtVersion = Guidance.version
            gtAvail = avail
            gtSize = small
            val s = Guidance.text.orEmpty().trim()
            val dist = Guidance.distanceM?.let { Guidance.distanceLabel(it) }
            val rest: String
            val sub = Guidance.sub
            if (dist != null) {
                gtDist = dist
                rest = s
            } else if (sub != null) {
                // 小さく添える文があるとき（「次の案内を待っています」など。v2.29）: 案内の文は 1 行に収める
                text.typeface = BOLD
                text.textSize = big
                gtDist = TextUtils.ellipsize(s, text, avail.coerceAtLeast(10f), TextUtils.TruncateAt.END).toString()
                rest = sub
            } else {
                // 1 行目（大きく）に入るところまで。空白で切れるなら、その位置で切る
                text.typeface = BOLD
                text.textSize = big
                val cut = fitCut(s, avail)
                gtDist = s.substring(0, cut).trimEnd()
                rest = s.substring(cut).trimStart()
            }
            text.typeface = Typeface.DEFAULT
            text.textSize = small
            if (rest.isEmpty()) {
                gtLine1 = if (dist == null) Guidance.source else ""
                gtLine2 = ""
            } else {
                val cut = fitCut(rest, avail)
                if (cut >= rest.length) {
                    gtLine1 = rest
                    gtLine2 = ""
                } else {
                    gtLine1 = rest.substring(0, cut).trimEnd()
                    gtLine2 = TextUtils.ellipsize(rest.substring(cut).trimStart(), text, avail.coerceAtLeast(10f), TextUtils.TruncateAt.END).toString()
                }
            }
        }
        text.textAlign = Paint.Align.LEFT
        text.color = Color.WHITE
        text.typeface = BOLD
        text.textSize = big
        c.drawText(gtDist, x, r.top + h * 0.38f, text)
        text.typeface = Typeface.DEFAULT
        text.textSize = small
        text.color = Color.rgb(222, 245, 230)
        c.drawText(gtLine1, x, r.top + h * 0.66f, text)
        if (gtLine2.isNotEmpty()) c.drawText(gtLine2, x, r.top + h * 0.89f, text)
    }

    /**
     * 文字列 s のうち、いまの文字の大きさで幅 avail に入る長さ（全部入ればその長さ）。
     * 入りきらないときは、後半にある空白の位置で切る（地名の途中で切らないように。日本語は文字単位で測る。二分探索）
     */
    private fun fitCut(s: String, avail: Float): Int {
        if (s.isEmpty() || text.measureText(s, 0, s.length) <= avail) return s.length
        var lo = 0
        var hi = s.length
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (text.measureText(s, 0, mid) <= avail) lo = mid else hi = mid
        }
        val sp = s.lastIndexOf(' ', lo - 1)
        return if (sp > lo / 2) sp else lo.coerceAtLeast(1)
    }

    /** 白い矢印（Guidance.ARROW_*）を box の中に描く */
    private fun drawArrow(c: Canvas, box: RectF, kind: Int) {
        val s = min(box.width(), box.height())
        val l = box.centerX() - s / 2f
        val t = box.centerY() - s / 2f
        fun X(f: Float) = l + s * f
        fun Y(f: Float) = t + s * f
        shape.color = Color.WHITE
        shape.style = Paint.Style.STROKE
        shape.strokeWidth = s * 0.15f
        shape.strokeCap = Paint.Cap.ROUND
        shape.strokeJoin = Paint.Join.ROUND
        val p = guidePath
        p.reset()
        // 矢印の先（三角）は塗りで描く
        var hx = 0f; var hy = 0f; var dx = 0f; var dy = -1f
        when (kind) {
            Guidance.ARROW_RIGHT, Guidance.ARROW_LEFT -> {
                val sg = if (kind == Guidance.ARROW_RIGHT) 1f else -1f
                p.moveTo(X(0.5f - 0.18f * sg), Y(0.92f))
                p.lineTo(X(0.5f - 0.18f * sg), Y(0.42f))
                p.lineTo(X(0.5f + 0.2f * sg), Y(0.42f))
                hx = X(0.5f + 0.38f * sg); hy = Y(0.42f); dx = sg; dy = 0f
            }
            Guidance.ARROW_SLIGHT_RIGHT, Guidance.ARROW_SLIGHT_LEFT -> {
                val sg = if (kind == Guidance.ARROW_SLIGHT_RIGHT) 1f else -1f
                p.moveTo(X(0.5f - 0.12f * sg), Y(0.92f))
                p.lineTo(X(0.5f - 0.12f * sg), Y(0.56f))
                p.lineTo(X(0.5f + 0.16f * sg), Y(0.28f))
                hx = X(0.5f + 0.3f * sg); hy = Y(0.14f); dx = 0.707f * sg; dy = -0.707f
            }
            Guidance.ARROW_UTURN -> {
                // 日本の U ターン（右回り）: 左を上がって右へ回り、右を下がる
                p.moveTo(X(0.3f), Y(0.92f))
                p.lineTo(X(0.3f), Y(0.4f))
                p.quadTo(X(0.3f), Y(0.12f), X(0.52f), Y(0.12f))
                p.quadTo(X(0.74f), Y(0.12f), X(0.74f), Y(0.4f))
                p.lineTo(X(0.74f), Y(0.52f))
                hx = X(0.74f); hy = Y(0.72f); dx = 0f; dy = 1f
            }
            Guidance.ARROW_INFO -> {
                // 次の案内を待っている: 点を 3 つ（進む向きは示さない。v2.29）
                shape.style = Paint.Style.FILL
                for (i in -1..1) c.drawCircle(X(0.5f + 0.27f * i), Y(0.5f), s * 0.085f, shape)
                return
            }
            Guidance.ARROW_DEST -> {
                // 目的地: 旗
                p.moveTo(X(0.32f), Y(0.92f))
                p.lineTo(X(0.32f), Y(0.1f))
                c.drawPath(p, shape)
                shape.style = Paint.Style.FILL
                p.reset()
                p.moveTo(X(0.32f), Y(0.1f))
                p.lineTo(X(0.82f), Y(0.26f))
                p.lineTo(X(0.32f), Y(0.44f))
                p.close()
                c.drawPath(p, shape)
                shape.style = Paint.Style.FILL
                return
            }
            else -> {
                // 直進（方向が分からないときも）
                p.moveTo(X(0.5f), Y(0.92f))
                p.lineTo(X(0.5f), Y(0.36f))
                hx = X(0.5f); hy = Y(0.1f); dx = 0f; dy = -1f
            }
        }
        c.drawPath(p, shape)
        // 先の三角
        shape.style = Paint.Style.FILL
        val hl = s * 0.3f
        val hw = s * 0.24f
        val bx = hx - dx * hl
        val by = hy - dy * hl
        p.reset()
        p.moveTo(hx, hy)
        p.lineTo(bx - dy * hw, by + dx * hw)
        p.lineTo(bx + dy * hw, by - dx * hw)
        p.close()
        c.drawPath(p, shape)
    }

    // ---------------------------------------------------------------- 再生位置のバーを指で動かす（v2.14）

    /** 指で動かしている間の位置（0〜1）。動かしていないときは -1（離すまで曲の位置は変えない） */
    private var scrubFrac = -1f

    /** 画面の座標 (x, y) が再生位置のバーの上か（曲の長さが分かり、操作できるときだけ） */
    fun isSeekAt(x: Float, y: Float): Boolean {
        if (scale <= 0f || NowPlaying.durationMs <= 0L || NowPlaying.controller == null) return false
        return lay.seekTouch.contains((x - ox) / scale, (y - oy) / scale)
    }

    /** 前の曲・次の曲のボタンの上か（車の画面で、すばやく続けて押した分も数えるため） */
    fun isSkipAt(x: Float, y: Float): Boolean {
        if (scale <= 0f) return false
        val vx = (x - ox) / scale
        val vy = (y - oy) / scale
        return lay.prev.contains(vx, vy) || lay.next.contains(vx, vy)
    }

    /** 指の位置に合わせて、バーの現在位置を動かす */
    fun scrubTo(x: Float) {
        if (scale <= 0f) return
        val vx = (x - ox) / scale
        scrubFrac = ((vx - lay.seekX0) / (lay.seekX1 - lay.seekX0)).coerceIn(0f, 1f)
    }

    /** 指を離した（commit なら、その位置へ曲を移す。取り消しなら元の位置のまま） */
    fun endScrub(commit: Boolean) {
        if (commit && scrubFrac >= 0f) NowPlaying.seekToFraction(scrubFrac)
        scrubFrac = -1f
    }

    fun onTap(x: Float, y: Float): Boolean {
        val vx = (x - ox) / scale
        val vy = (y - oy) / scale
        when {
            guideShown && guideRect.contains(vx, vy) -> onGuideTap?.invoke()
            lay.prev.contains(vx, vy) -> NowPlaying.prev()
            lay.play.contains(vx, vy) -> NowPlaying.playPause()
            lay.next.contains(vx, vy) -> NowPlaying.next()
            lay.seekTouch.contains(vx, vy) -> NowPlaying.seekToFraction(
                ((vx - lay.seekX0) / (lay.seekX1 - lay.seekX0)).coerceIn(0f, 1f)
            )
            NowPlaying.hasInfo && lay.art.contains(vx, vy) -> onArtTap?.invoke()
            else -> return false
        }
        return true
    }

    // ---------------------------------------------------------------- parts

    private fun drawArt(c: Canvas) {
        val dst = lay.art
        val original = NowPlaying.art
        // 縮小済みの画像があればそれを描く。無ければ(作っている間)、そのまま描いても重くない画像だけ描く
        val prepared = artShown?.takeIf { artShownFor === original && !it.isRecycled }
        val bmp = prepared ?: original?.takeIf {
            !it.isRecycled && (it.config == Bitmap.Config.HARDWARE || max(it.width, it.height) <= 1200)
        }
        if (bmp != null) {
            val side = min(bmp.width, bmp.height)
            artSrc.set(
                (bmp.width - side) / 2, (bmp.height - side) / 2,
                (bmp.width + side) / 2, (bmp.height + side) / 2
            )
            c.drawBitmap(bmp, artSrc, dst, bmpPaint)
        } else {
            shape.style = Paint.Style.FILL
            shape.color = col.artBox
            c.drawRect(dst, shape)
            text.color = col.artNote
            text.textSize = dst.height() * 0.5f
            text.textAlign = Paint.Align.CENTER
            c.drawText("♪", dst.centerX(), dst.centerY() + dst.height() * 0.18f, text)
            text.textAlign = Paint.Align.LEFT
        }
    }

    /**
     * スペアナを重ねる 2 画面（v2.17）: ジャケットのうちスペアナが重なる部分を、下へ行くほど少し暗くする
     * （明るいジャケットでもバーが見えるように。枠や板は描かない。上は元のジャケットのまま）。
     * ライトテーマでは、暗くする代わりに白くする（バーの色が白い背景用なので）。下の端は白い地に溶けるまで白くするので、
     * 音が出ていない間（一時停止など）は霧を消して、ジャケットを全部見せる（[stepVeil]）
     */
    private fun drawArtShade(c: Canvas) {
        val a = lay.art
        val top = max(a.top, lay.spec.top)
        if (a.bottom - top < 4f || (light && veil <= 0f)) return
        if (top != shadeTop || a.bottom != shadeBottom) {
            shadeTop = top
            shadeBottom = a.bottom
            shadePaint.shader = if (light) {
                // 白い霧: 上の端はすぐ濃くなり、下の端では白い地に溶ける（v2.32）
                LinearGradient(0f, top, 0f, a.bottom, IntArray(VEIL.size) { SpectrumPainter.withAlpha(col.artShade, VEIL[it]) }, VEIL_AT, Shader.TileMode.CLAMP)
            } else {
                LinearGradient(0f, top, 0f, a.bottom, SpectrumPainter.withAlpha(col.artShade, 0), col.artShade, Shader.TileMode.CLAMP)
            }
        }
        shadePaint.alpha = if (light) (255 * veil + 0.5f).toInt() else 255
        // ライトでは下へ 1 画素だけ余分に（ジャケットの下の端の画素が、細い線になって残らないように）
        c.drawRect(a.left, top, a.right, if (light) a.bottom + 1f / scale else a.bottom, shadePaint)
    }

    /** ライトテーマの白い霧の濃さ（0〜1）を進める: 音が出ている間だけ出し、止まったら少し待ってから、なめらかに消す（v2.32） */
    private fun stepVeil() {
        val dt = frameDt / 60f
        val on = sounding()
        quietSec = if (on) 0f else quietSec + dt
        veil = when {
            on -> min(1f, veil + dt / VEIL_IN_SEC)
            quietSec < VEIL_HOLD_SEC -> veil
            else -> max(0f, veil - dt / VEIL_OUT_SEC)
        }
        veilMoving = if (on) veil < 1f else veil > 0f
    }
    private var veil = 0f
    private var quietSec = 0f
    private var veilMoving = false
    private val shadePaint = Paint()
    private var shadeTop = Float.NaN
    private var shadeBottom = Float.NaN

    /**
     * バーの高さを目標（解析の値）へ動かす。上がるのは速く（[RISE_TAU]）、下がるのは一定の速さ（[FALL_PER_SEC]）。
     * v2.9 はばねでなめらかにしたが、遅くてほとんど動いて見えなかったので、v2.10 で上がり・下がりを別にした
     */
    private fun stepLevel(i: Int, dt: Float) {
        if (dt <= 0f) return
        val tgt = target[i]
        val d = dt.coerceAtMost(0.1f)
        level[i] = if (tgt > level[i]) {
            level[i] + (tgt - level[i]) * (1f - kotlin.math.exp(-d / RISE_TAU))
        } else {
            max(tgt, level[i] - FALL_PER_SEC * d)
        }
    }

    /**
     * スペアナ: 帯ごとの高さ・ピークの動き（経過時間で計算）を求めて、設定の表示の種類で描く（[SpectrumPainter]）。
     */
    private fun drawSpectrum(c: Canvas, r: RectF) {
        val st = SpectrumEngine.status
        if (st != SpectrumEngine.Status.RUNNING) target.fill(0f)

        // 経過時間に合わせた動き（ピークは 60fps で 1 フレームあたり 0.01 と同じ速さ）
        val nowMs = SystemClock.uptimeMillis()
        val f60 = if (lastSpecMs == 0L) 1f else ((nowMs - lastSpecMs) / (1000f / 60f)).coerceIn(0f, 6f)
        lastSpecMs = nowMs
        val dtSec = f60 / 60f
        val peakFall = 0.01f * f60
        val style = SpectrumStyle.visual
        // ピークを止めておく時間（レトロは長め。昔の表示管のように少し止まってから落ちる）
        val holdMs = if (style == SpectrumStyle.VISUAL_RETRO) 650L else 220L

        val floor = lay.noiseFloor
        // バーの高さ（設定の「スペアナの高さ」で伸びを変える）
        val gain = lay.gain * SpectrumStyle.gainScale
        for (i in 0 until n) {
            stepLevel(i, dtSec)
            // 小さな値は切り捨てて(下の段のちらつき防止)、残りを伸ばして高さを使い切る
            val vis = (((level[i] - floor) / (1f - floor)) * gain).coerceIn(0f, 1f)
            visArr[i] = vis
            if (vis > peak[i]) {
                peak[i] = vis
                peakHoldUntil[i] = nowMs + holdMs
            } else if (nowMs >= peakHoldUntil[i]) {
                peak[i] = max(0f, peak[i] - peakFall)
            }
        }

        // 描く区画（v2.6 から、どの画面の配置でもジャケットとは重ならない）
        specRect.set(r)
        // ブロックの本数・段数を決める区画（v2.26）: 音楽だけの画面では描く区画そのもの。2 画面では、同じ画面を音楽だけにしたときの
        // スペアナの区画（案内の帯が出ている間は、音楽だけの画面と同じく帯の分だけ低い）。同じ本数・段数・動き方になり、
        // ブロックの大きさだけが描く区画に合わせて変わる
        var gw = r.width()
        var gh = r.height()
        var gs = scale
        val solo = soloLay
        if (inSplit && solo != null) {
            val s = if (NowPlaying.hasInfo) solo.spec else solo.specOnly
            gw = s.width()
            gh = s.height()
            if (guideShown) gh -= guideBandH(gh) + GUIDE_GAP
            gs = soloScale
        }
        // メーターは、高さに伸ばして 1 で切る前の強さ（level）で振る（切ると強弱が消えて、針が端に張り付くため）
        painter.draw(
            c, specRect, style, visArr, peak, scale, lay.segUnit, f60 / 60f, raw = level,
            gridW = gw, gridH = gh, gridScale = gs
        )

        val msg = when (st) {
            SpectrumEngine.Status.NO_PERMISSION -> "マイク権限を許可してください"
            SpectrumEngine.Status.UNSUPPORTED -> "この端末では音声解析を開始できません"
            else -> null
        }
        if (msg != null) {
            text.color = col.hint
            text.textSize = 11f
            text.textAlign = Paint.Align.CENTER
            c.drawText(msg, r.centerX(), r.centerY(), text)
            text.textAlign = Paint.Align.LEFT
        }
    }

    /** 画面の座標 (x, y) がスペアナの区画の中か（長押しで表示の種類を変えるため） */
    fun isSpectrumAt(x: Float, y: Float): Boolean {
        if (scale <= 0f) return false
        val vx = (x - ox) / scale
        val vy = (y - oy) / scale
        val r = if (NowPlaying.hasInfo) lay.spec else lay.specOnly
        if (!r.contains(vx, vy)) return false
        if (guideShown && guideRect.contains(vx, vy)) return false
        // ジャケットのタップ（音楽アプリを開く）と重なる場所は除く
        return !(NowPlaying.hasInfo && lay.art.contains(vx, vy))
    }

    private fun drawHint(c: Canvas) {
        val msg = if (!NowPlaying.listenerConnected) "通知アクセスを許可すると曲名を表示できます"
                  else "曲情報を取得できません"
        text.color = col.hint
        text.textSize = 10f
        text.textAlign = Paint.Align.CENTER
        val cut = TextUtils.ellipsize(msg, text, lay.vw - 16f, TextUtils.TruncateAt.END)
        c.drawText(cut, 0, cut.length, lay.vw / 2f, lay.hintY, text)
        text.textAlign = Paint.Align.LEFT
    }

    private fun drawTexts(c: Canvas) {
        val ix = lay.iconX
        if (ix >= 0f) {
            val cx = ix + 7f
            val k = lay.subSize / 13f        // アイコンの大きさを文字に合わせる

            // ♪ / ディスク / 人 のアイコン
            text.color = col.icon
            text.textSize = lay.titleSize + 1f
            c.drawText("♪", ix, lay.titleY, text)

            shape.color = col.icon
            if (lay.albumY >= 0f) {
                shape.style = Paint.Style.STROKE
                shape.strokeWidth = 1.6f
                val dy = lay.albumY - 5f * k
                c.drawCircle(cx, dy, 7f * k, shape)
                shape.style = Paint.Style.FILL
                c.drawCircle(cx, dy, 2f * k, shape)
            }
            shape.style = Paint.Style.FILL
            if (lay.artistY >= 0f) {
                c.drawCircle(cx, lay.artistY - 10f * k, 3.2f * k, shape)
                iconRect.set(cx - 6.5f * k, lay.artistY - 6f * k, cx + 6.5f * k, lay.artistY + 8f * k)
                c.drawArc(iconRect, 180f, 180f, true, shape)
            }
        }

        text.typeface = if (lay.boldTitle) BOLD else null
        marqueeText(c, 0, NowPlaying.title, lay.titleY, lay.titleSize, col.title)
        text.typeface = null
        // 案内中の 2 画面などでは、アルバム名・アーティスト名を出さない（位置が負）
        if (lay.albumY >= 0f) marqueeText(c, 1, NowPlaying.album, lay.albumY, lay.subSize, col.sub)
        if (lay.artistY >= 0f) marqueeText(c, 2, NowPlaying.artist, lay.artistY, lay.subSize, col.sub)
    }

    /**
     * 1 行の文字を描く。表示幅に収まらないときは
     * 「先頭で 3 秒止める → 右から左へ流して末尾まで表示 → 末尾で少し止める → 先頭に戻る」を繰り返す。
     */
    private fun marqueeText(c: Canvas, index: Int, s: String, y: Float, size: Float, color: Int) {
        val m = marquees[index]
        val now = SystemClock.uptimeMillis()
        if (m.text != s) {             // 曲が変わったら先頭からやり直す
            m.text = s
            m.start = now
        }
        if (s.isEmpty()) return
        text.color = color
        text.textSize = size

        val x = lay.textX
        val avail = lay.textRight - x
        // 文字の幅は、文字・大きさ・太さが変わったときだけ測る
        val wc = widthCache[index]
        val bold = text.typeface === BOLD
        if (wc.text != s || wc.size != size || wc.bold != bold) {
            wc.text = s
            wc.size = size
            wc.bold = bold
            wc.width = text.measureText(s)
        }
        val overflow = wc.width - avail
        if (overflow <= 0f) {
            c.drawText(s, x, y, text)
            return
        }

        val scrollMs = (overflow / MARQUEE_SPEED * 1000f).toLong().coerceAtLeast(1L)
        val cycle = MARQUEE_HOLD_START_MS + scrollMs + MARQUEE_HOLD_END_MS
        val t = (now - m.start) % cycle
        val offset = when {
            t < MARQUEE_HOLD_START_MS -> 0f
            t < MARQUEE_HOLD_START_MS + scrollMs -> overflow * (t - MARQUEE_HOLD_START_MS) / scrollMs
            else -> overflow
        }

        // 表示枠の外(アイコン側・右側)にはみ出さないよう切り抜いて描く
        c.save()
        c.clipRect(x, y - size * 1.2f, lay.textRight, y + size * 0.4f)
        c.drawText(s, x - offset, y, text)
        c.restore()
    }

    /** Android Auto 風の大きいボタン: 再生/一時停止は丸いボタン、前/次は大きいアイコン */
    private fun drawControls(c: Canvas) {
        if (!controls) return
        shape.style = Paint.Style.FILL

        // 再生/一時停止
        val p = lay.play
        shape.color = accent
        c.drawRoundRect(p, p.height() / 2f, p.height() / 2f, shape)
        shape.color = if (light) Color.WHITE else accentDark
        val pcx = p.centerX(); val pcy = p.centerY()
        val s = p.height() * 0.24f
        if (NowPlaying.isPlaying) {
            val bw = s * 0.55f
            c.drawRoundRect(pcx - s * 0.9f, pcy - s, pcx - s * 0.9f + bw, pcy + s, bw * 0.3f, bw * 0.3f, shape)
            c.drawRoundRect(pcx + s * 0.9f - bw, pcy - s, pcx + s * 0.9f, pcy + s, bw * 0.3f, bw * 0.3f, shape)
        } else {
            tri(c, pcx - s * 0.7f, pcy - s, pcx - s * 0.7f, pcy + s, pcx + s, pcy)
        }

        // 前の曲 / 次の曲 (|◀  ▶|)
        shape.color = col.control
        val q = lay.prev.height() * 0.26f
        var cx = lay.prev.centerX(); var cy = lay.prev.centerY()
        c.drawRect(cx - q, cy - q, cx - q + q * 0.3f, cy + q, shape)
        tri(c, cx + q, cy - q, cx + q, cy + q, cx - q * 0.55f, cy)
        cx = lay.next.centerX(); cy = lay.next.centerY()
        c.drawRect(cx + q - q * 0.3f, cy - q, cx + q, cy + q, shape)
        tri(c, cx - q, cy - q, cx - q, cy + q, cx + q * 0.55f, cy)
    }

    private fun tri(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
        path.reset()
        path.moveTo(x1, y1); path.lineTo(x2, y2); path.lineTo(x3, y3); path.close()
        c.drawPath(path, shape)
    }

    private fun drawSeek(c: Canvas) {
        val dur = NowPlaying.durationMs
        // 指で動かしている間は、指の位置を表示する（v2.14。それまでは離すまで動かなかった）
        val scrub = scrubFrac >= 0f && dur > 0L
        val pos = if (scrub) (dur * scrubFrac).toLong() else NowPlaying.positionMs()

        // 時刻の文字は秒が変わったときだけ作る
        val ps = pos / 1000
        val rs = if (dur > 0) (dur - pos) / 1000 else -1L
        if (ps != posSec) {
            posSec = ps
            posText = fmt(pos)
        }
        if (rs != remSec) {
            remSec = rs
            remText = if (dur > 0) "-" + fmt(dur - pos) else "-:--:--"
        }
        text.color = col.time
        text.textSize = lay.timeSize
        text.textAlign = Paint.Align.LEFT
        c.drawText(posText, lay.timeMargin, lay.timeY, text)
        text.textAlign = Paint.Align.RIGHT
        c.drawText(remText, lay.vw - lay.timeMargin, lay.timeY, text)
        text.textAlign = Paint.Align.LEFT

        val x0 = lay.seekX0
        val x1 = lay.seekX1
        val y = lay.seekY
        val frac = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
        val xp = x0 + (x1 - x0) * frac

        // 再生中は波打ち、停止中は平らな線になる(なめらかに切り替え)
        val targetAmp = if (NowPlaying.isPlaying) WAVE_AMP else 0f
        waveAmp += (targetAmp - waveAmp) * (1f - 0.92f.pow(frameDt))
        val phase = (SystemClock.uptimeMillis() % 100000L) / 1000f * WAVE_SPEED * 2f * PI.toFloat()

        // 残り部分: 細い線 + 終端の小さな点
        shape.style = Paint.Style.STROKE
        shape.strokeCap = Paint.Cap.ROUND
        shape.strokeWidth = 2.5f
        shape.color = col.track
        if (xp + 6f < x1) c.drawLine(xp + 6f, y, x1, y, shape)
        shape.style = Paint.Style.FILL
        c.drawCircle(x1, y, 2f, shape)

        // 再生済み部分: 波
        if (xp > x0 + 1f) {
            wavePath.reset()
            var x = x0
            wavePath.moveTo(x, y + waveAmp * sin(-phase))
            while (x < xp) {
                x = min(x + 1.5f, xp)
                wavePath.lineTo(x, y + waveAmp * sin((x - x0) / WAVE_LENGTH * 2f * PI.toFloat() - phase))
            }
            shape.style = Paint.Style.STROKE
            shape.strokeWidth = 3f
            shape.color = accent
            c.drawPath(wavePath, shape)
        }

        shape.style = Paint.Style.FILL
        shape.color = accent
        if (scrub) {
            // 指で動かしている間: 丸いつまみと、上に移る先の時刻（指でバーが隠れても分かるように）
            c.drawCircle(xp, y, 6.5f, shape)
            text.textSize = lay.timeSize
            text.textAlign = Paint.Align.CENTER
            val tw = text.measureText(posText)
            val bw = tw + 12f
            val bh = lay.timeSize + 8f
            val bx = (xp - bw / 2f).coerceIn(2f, lay.vw - 2f - bw)
            val by = y - 14f - bh
            shape.color = col.bubble
            c.drawRoundRect(bx, by, bx + bw, by + bh, bh / 2f, bh / 2f, shape)
            text.color = col.bubbleText
            c.drawText(posText, bx + bw / 2f, by + bh / 2f + lay.timeSize * 0.36f, text)
            text.textAlign = Paint.Align.LEFT
        } else {
            // 現在位置: 縦の短いバー
            c.drawRoundRect(xp - 1.6f, y - 7f, xp + 1.6f, y + 7f, 1.6f, 1.6f, shape)
        }
        shape.strokeCap = Paint.Cap.BUTT
    }

    private fun fmt(ms: Long): String {
        val s = ms.coerceAtLeast(0L) / 1000
        return "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    }
}
