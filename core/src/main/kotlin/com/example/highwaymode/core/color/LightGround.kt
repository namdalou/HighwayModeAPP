package com.example.highwaymode.core.color

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * ライトテーマの地の色（v2.32 で作り直し）: **白が主の色**で、左上の角からピンク、右下の角から水色が、白い紙の裏から
 * 透けて見えるように、ふんわり広がる（差し色）。画面の中ほどは、ほぼ真っ白。
 *
 * v2.31 までは、左上のピンクから右下の水色へ画面全体を斜めに塗り分けていて、真っ白な所がどこにも無かった
 * （利用者の指示「白をメインの色にし、ピンクや水色のグラデーションは差し色として白の裏にくるようなイメージに」）。
 *
 * 透ける光は円で、広がりは画面の広さ（縦 × 横の平方根）から決める。縦長・横長のどの画面でも、白い部分の割合は同じ。
 * 外側へ向かってなめらかに消えるので（(1 − t²)²）、色の終わりに線が見えない。
 *
 * 画面に描く絵（[pixels]）も、試験（LightThemeTest）も、ここの同じ計算を使う。
 */
object LightGround {

    /** 白い紙の裏から透ける光（x・y は中心。画面の幅・高さに対する割合。radius は画面の広さの平方根に対する割合） */
    private class Glow(val rgb: Int, val strength: Double, val x: Double, val y: Double, val radius: Double)

    private val GLOWS = arrayOf(
        Glow(0xFFAACC, 0.34, 0.0, 0.0, 0.52),   // 左上のピンク
        Glow(0x80CAFF, 0.34, 1.0, 1.0, 0.56)    // 右下の水色
    )

    /** 紙の色（光の当たっていない所） */
    const val PAPER = 0xFFFFFFFF.toInt()

    /** 幅 w × 高さ h の画面の、位置 (x, y) の色（0xFFRRGGBB） */
    fun at(x: Double, y: Double, w: Double, h: Double): Int {
        var r = 255.0
        var g = 255.0
        var b = 255.0
        val size = sqrt(max(1.0, w * h))
        for (o in GLOWS) {
            val t = hypot(x - o.x * w, y - o.y * h) / (o.radius * size)
            if (t >= 1.0) continue
            val k = (1 - t * t) * (1 - t * t) * o.strength
            r += ((o.rgb shr 16 and 0xFF) - r) * k
            g += ((o.rgb shr 8 and 0xFF) - g) * k
            b += ((o.rgb and 0xFF) - b) * k
        }
        return (0xFF shl 24) or (r.roundToInt() shl 16) or (g.roundToInt() shl 8) or b.roundToInt()
    }

    /**
     * 画面 w × h の地を、長いほうの辺が [side] 画素の小さな絵にしたもの（引き伸ばして敷く。ゆるやかな色なので、
     * 引き伸ばしても見た目は変わらない）。大きさは [width]・[height]
     */
    class Picture(w: Int, h: Int, side: Int = SIDE) {
        val width: Int
        val height: Int
        val pixels: IntArray

        init {
            val long = max(1, max(w, h)).toDouble()
            val k = minOf(1.0, side / long)
            width = (w * k).roundToInt().coerceAtLeast(1)
            height = (h * k).roundToInt().coerceAtLeast(1)
            pixels = IntArray(width * height) { i ->
                // 画素のまん中の色
                at((i % width + 0.5) / width * w, (i / width + 0.5) / height * h, w.toDouble(), h.toDouble())
            }
        }
    }

    /** [Picture] の長いほうの辺（画素） */
    private const val SIDE = 160
}
