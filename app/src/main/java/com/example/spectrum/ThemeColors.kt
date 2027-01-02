package com.example.spectrum

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.example.highwaymode.core.color.LightGround

/**
 * ライトテーマ（v2.29）の地: 白い 1 枚のシート。左上の角からピンク、右下の角から水色が、白の裏から透けて見える
 * （色は [LightGround]。v2.32 で、白を主の色に作り直した）。
 * 画面全体に 1 枚だけ敷き、その上に音楽・ハイウェイ・下のバーを描く（2 画面でも、地の色が途中で切れない）。
 * 描き手（PlayerRenderer・PanelRenderer・ModeBarRenderer）は、ライトテーマでは自分の地を塗らない。
 * 敷くのは持ち主（車の画面は DualCarScreen、スマホは画面の根もとの背景 [SheetDrawable]）。
 */
object LightSheet {

    /** シートのおおよその色（1 色でしか塗れないところ） */
    const val BASE = LightGround.PAPER

    /**
     * シートを敷く部品（描くスレッドごとに 1 つ持つ）。
     * 色の計算は画面の大きさが変わったときに 1 回だけで、小さな絵（長いほうが 160 画素）にしておく。毎フレームは、それを
     * 引き伸ばして 1 回描くだけ（v2.31 までは、画面全体のグラデーションを毎フレーム計算して塗っていた）
     */
    class Painter {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val area = RectF()
        private var picture: Bitmap? = null

        fun draw(c: Canvas, width: Float, height: Float) {
            var p = picture
            if (p == null || width != area.right || height != area.bottom) {
                if (width < 1f || height < 1f) return
                area.set(0f, 0f, width, height)
                val g = LightGround.Picture(width.toInt(), height.toInt())
                p = Bitmap.createBitmap(g.pixels, g.width, g.height, Bitmap.Config.ARGB_8888)
                p.setHasAlpha(false)
                picture = p
            }
            c.drawBitmap(p, null, area, paint)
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
    /** ジャケットのうちスペアナが重なる部分に掛ける色（ダークは、上は透明・下がこの色。ライトの濃さは PlayerRenderer の VEIL） */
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
            artShade = Color.WHITE
        )
    }
}
