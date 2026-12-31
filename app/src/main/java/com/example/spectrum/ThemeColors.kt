package com.example.spectrum

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader

/**
 * ライトテーマ（v2.29）の地: 白を基調に、左上の淡いピンクから右下の淡い水色へ、なめらかに変わる 1 枚のシート。
 * 画面全体に 1 枚だけ塗り、その上に音楽・ハイウェイ・下のバーを描く（2 画面でも、地の色が途中で切れない）。
 * 描き手（PlayerRenderer・PanelRenderer・ModeBarRenderer）は、ライトテーマでは自分の地を塗らない。
 * 塗るのは持ち主（車の画面は DualCarScreen、スマホは画面の根もとの背景 [SheetDrawable]）。
 */
object LightSheet {

    private val COLORS = intArrayOf(
        Color.rgb(255, 224, 236),   // 淡いピンク
        Color.rgb(253, 240, 249),   // 白に近いピンク
        Color.rgb(245, 245, 255),   // 白に近い薄紫
        Color.rgb(230, 243, 255),   // 白に近い水色
        Color.rgb(208, 234, 255)    // 淡い水色
    )
    private val STOPS = floatArrayOf(0f, 0.30f, 0.52f, 0.74f, 1f)

    /** シートのおおよその色（1 色でしか塗れないところ） */
    val BASE = Color.rgb(247, 244, 253)

    /** 四角 (l, t)-(r, b) に広げたシート（左上から右下へ） */
    fun shader(l: Float, t: Float, r: Float, b: Float): LinearGradient =
        LinearGradient(l, t, r, b, COLORS, STOPS, Shader.TileMode.CLAMP)

    /** シートを塗る部品（グラデーションは、大きさが変わったときだけ作り直す。描くスレッドごとに 1 つ持つ） */
    class Painter {
        private val paint = Paint()
        private var w = 0f
        private var h = 0f

        fun draw(c: Canvas, width: Float, height: Float) {
            if (width != w || height != h) {
                w = width
                h = height
                paint.shader = shader(0f, 0f, width, height)
            }
            c.drawRect(0f, 0f, width, height, paint)
        }
    }
}

/** 音楽の画面の色。[DARK] はこれまでの色、[LIGHT] はライトテーマ（v2.29）の色 */
internal class MusicColors private constructor(
    /** 曲名の左の絵（♪・ディスク・人） */
    val icon: Int,
    val title: Int,
    /** アルバム名・アーティスト名 */
    val sub: Int,
    /** 前の曲・次の曲のボタン */
    val control: Int,
    /** 再生時間・残り時間 */
    val time: Int,
    /** 再生位置の線の、残りの部分 */
    val track: Int,
    /** 再生位置を指で動かしている間の、時刻の吹き出し */
    val bubble: Int,
    val bubbleText: Int,
    /** ジャケットが無いときの板と ♪ */
    val artBox: Int,
    val artNote: Int,
    /** 権限の案内などの小さな文 */
    val hint: Int,
    /** ジャケットのうちスペアナが重なる部分に掛ける色（上は透明、下がこの色） */
    val artShade: Int
) {
    companion object {
        val DARK = MusicColors(
            icon = Color.rgb(200, 225, 240),
            title = Color.WHITE,
            sub = Color.rgb(215, 230, 240),
            control = Color.WHITE,
            time = Color.WHITE,
            track = Color.rgb(95, 105, 125),
            bubble = Color.argb(235, 28, 44, 58),
            bubbleText = Color.WHITE,
            artBox = Color.rgb(20, 40, 55),
            artNote = Color.rgb(90, 120, 140),
            hint = Color.rgb(140, 165, 180),
            artShade = Color.argb(110, 0, 0, 0)
        )
        val LIGHT = MusicColors(
            icon = Color.rgb(92, 110, 140),
            title = Color.rgb(24, 32, 52),
            sub = Color.rgb(62, 76, 104),
            control = Color.rgb(44, 56, 84),
            time = Color.rgb(44, 56, 84),
            track = Color.rgb(186, 196, 214),
            bubble = Color.argb(240, 44, 56, 84),
            bubbleText = Color.WHITE,
            artBox = Color.rgb(226, 232, 244),
            artNote = Color.rgb(150, 164, 190),
            hint = Color.rgb(84, 98, 126),
            artShade = Color.argb(176, 255, 255, 255)
        )
    }
}
