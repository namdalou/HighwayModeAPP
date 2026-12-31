package com.example.highwaymode.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import com.example.spectrum.LightSheet

/** ライトテーマの地のシート（[LightSheet]）を、スマホの画面の根もとの背景に敷く（ステータスバーの下まで 1 枚で） */
class SheetDrawable : Drawable() {

    private val painter = LightSheet.Painter()

    override fun draw(canvas: Canvas) {
        val b = bounds
        canvas.save()
        canvas.translate(b.left.toFloat(), b.top.toFloat())
        painter.draw(canvas, b.width().toFloat(), b.height().toFloat())
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Drawable の決まり")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
