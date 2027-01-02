package com.example.spectrum

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import com.example.highwaymode.core.color.LightTones
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 昔のカーオーディオのスペアナを、利用者が示した動画（1990〜2000 年代の 2DIN デッキ・イコライザーの表示）に合わせて描く（v2.7）。
 * v2.8 から、表示窓（枠・照らされた画面）・消えている段・飾り（目盛り・矢印・周波数の文字）は描かず、
 * LED（標準）と同じように、音楽の画面の背景の上に点灯している段（ブロック）だけを描く。
 *
 *  - [STYLE_BLUE] ブルー: 奥へすぼまる 20 本の青いバー。細い段（約 30 段。区画が小さいときは減らす）の間に青いもや。
 *    白いピークは、投げ上げたボールのように少し浮いてから重力で加速して落ちる（v2.13。v2.11〜v2.12 は止まってから落ちていた）
 *  - [STYLE_STEREO] ステレオ: 9 つの帯（v2.9 で左右 2 本を 1 本にまとめた）× 15 段＋床の段。奥へすぼまる形に、
 *    二重線の段（下が白っぽい水色・中ほどが水色・上が青）と、段の間に青緑のもや。床の段は音が出ている間だけ点灯。
 *    青いピークは少し止まってから落ちる
 *  - [STYLE_EQ] イコライザー: 蛍光表示管の 15 本の幅の広いバー。下半分が白、上が水色。細い線の集まりで、とても速く動く
 *
 * バーの動きは、ここで計算する（上がるのは速く、落ちるのは一定の速さ。ピークの動きも表示ごと）。
 * v2.10 で、利用者の「遅い・高すぎる」に合わせて、上がる速さを 2〜3 倍に、入力の伸び（v2.7 は 1.1〜1.2 倍）を 1.0〜1.05 倍にした。
 * v2.12 で、さらに上がり 24（イコライザー 40）・下がり 3.6（6）高さ/秒に速くした。
 * 奥へすぼまる形は、平らに描いた絵を射影変換（Matrix.setPolyToPoly）で台形に写して描く（1 本 1 回で描くのはそのまま）。
 * 色の設定が標準の青のときは本物の色で、ほかの色を選んだときは点灯している段をその色にする。
 * v2.9: 動画のコマを測り直して、段の数・段の太さ・色・段の間のもや（点灯しているところだけ）を合わせた。
 * v2.29: ライトテーマ（[light]）では、形・動きはそのままで、段・もや・ピークの色を白い背景用にする。
 */
class CarAudioPainter(private val bands: Int) {

    companion object {
        const val STYLE_BLUE = 0
        const val STYLE_STEREO = 1
        const val STYLE_EQ = 2

        private const val MAX_COLS = 20

        /**
         * 高さの曲げ方（1 より大きいほど小さい音が低くなる。v2.11 は 1.5）と、曲げたあとの伸び（v2.13）。
         * v2.13 でエンジンを「強い音でも天井に張り付かない」ように直したら、カーオーディオは上の方まで届きにくくなったので、
         * 2 乗 × 1.2 倍にして、v2.12 と同じくらいの高さ・振れ幅に戻した（試しの曲で、平均・上から 1 割の高さ・
         * 半分を超える時間を v2.12 に合わせた。上の 1 割にいる時間は v2.12 より 3〜4 割短い）
         */
        private const val CA_CURVE = 2.0f
        private const val CA_GAIN = 1.2f

        /**
         * ブルーのピークの動き（v2.13）: 重力（高さ/秒²）・押し上げの速さの上限・落ちる速さの上限（高さ/秒）。
         * 1 段（約 1/30）落ちるまで約 0.1 秒（押し上げの勢いによって 0.08〜0.17 秒。v2.12 は約 0.37 秒）。浮く高さは最大で約半段
         */
        private const val PEAK_GRAVITY = 10f
        private const val PEAK_LAUNCH = 0.6f
        private const val PEAK_MAX_FALL = 4f

        private val STD_BOTTOM = Color.rgb(0, 90, 200)
        private val STD_TOP = Color.rgb(40, 190, 245)

        /** 標準の青か（本物の色で描く） */
        fun isStandard(bottom: Int, top: Int): Boolean = bottom == STD_BOTTOM && top == STD_TOP
    }

    // ================================================================== 色

    /** 本物の色で描く（設定の色が標準の青） */
    private var authentic = true
    private var tintBottom = STD_BOTTOM
    private var tintTop = STD_TOP
    private var colorsVersion = 0

    /** ライトテーマ（v2.29）: 白に近い背景の上に描く */
    var light = false
        set(v) {
            if (field == v) return
            field = v
            lightPeak = LightTones.peak(tintTop)
            colorsVersion++
        }
    /** 白い背景でのピークの色（設定の色が標準の青でないとき。上の段の色より濃く） */
    private var lightPeak = 0

    /**
     * 照明の色（下・上）。昔のデッキの照明と同じく、全部の列を 1 つの色で光らせる
     * （帯ごとに色が違う設定では真ん中の帯の色。「グラデーション」では全体の色がゆっくり変わる）。
     * ライトテーマでは、白い背景用にした色を受け取る
     * @param standard 設定の色が標準の青（本物の色で描く。[isStandard]）
     */
    fun setColors(bottom: Int, top: Int, standard: Boolean) {
        if (standard == authentic && bottom == tintBottom && top == tintTop) return
        authentic = standard
        tintBottom = bottom
        tintTop = top
        if (light) lightPeak = LightTones.peak(top)
        colorsVersion++
    }

    /** 点灯している段の色（行 k / 行数）。本物の色か、設定の色のグラデーション。暗い背景の上でよく見えるよう、少し明るめ */
    private fun litColor(style: Int, k: Int, rows: Int): Int {
        val f = if (rows > 1) k.toFloat() / (rows - 1) else 0f
        if (!authentic) return mix(tintBottom, tintTop, f)
        if (light) return when (style) {
            // 白い背景: 同じ並びの色を、上ほど濃く（床は青みのある灰色、白だった段は明るい青に）。
            // 細い段の集まりなので、白い地がすき間から混ざって淡く見える。その分だけ濃いめにする（v2.32）
            STYLE_BLUE -> mix(Color.rgb(84, 154, 248), Color.rgb(38, 106, 232), f)
            STYLE_STEREO -> when {
                k == 0 -> Color.rgb(122, 146, 190)
                f < 0.3f -> Color.rgb(24, 172, 198)
                f < 0.68f -> Color.rgb(14, 144, 220)
                else -> Color.rgb(48, 104, 228)
            }
            else -> if (f < 0.45f) Color.rgb(94, 144, 216) else Color.rgb(0, 140, 190)
        }
        return when (style) {
            // 動画（DPX-990MD）: 点灯している段は明るい水色がかった青（下ほど少し深い青）
            STYLE_BLUE -> mix(Color.rgb(96, 168, 255), Color.rgb(160, 218, 255), f)
            // 動画（DPX-5000）: 床は白っぽい青、下の段は白っぽい水色、中ほどは水色、上は青
            STYLE_STEREO -> when {
                k == 0 -> Color.rgb(150, 196, 232)
                f < 0.3f -> Color.rgb(160, 250, 255)
                f < 0.68f -> Color.rgb(96, 224, 252)
                else -> Color.rgb(84, 146, 255)
            }
            else -> if (f < 0.45f) Color.rgb(236, 246, 234) else Color.rgb(36, 224, 244)
        }
    }

    /**
     * 段の間のもや（動画の表示の、光っている段の間がうっすら光る色）。点灯しているところだけ、段と同じ幅で描く
     * （外側にはみ出すと枠のように見えるので、はみ出さない）
     */
    private fun hazeColor(style: Int): Int {
        if (light) {
            // 白い背景: 下の段の色を混ぜた、ほぼ透けない白（ジャケットに重なるところでも、段が絵に溶けない。v2.32）
            val tint = if (!authentic) tintBottom else if (style == STYLE_STEREO) Color.rgb(24, 172, 198) else Color.rgb(84, 154, 248)
            return withAlpha(mix(Color.WHITE, tint, 0.42f), 225)
        }
        if (!authentic) return withAlpha(tintBottom, 80)
        return if (style == STYLE_STEREO) Color.argb(84, 20, 150, 180) else Color.argb(90, 40, 90, 235)
    }

    // ================================================================== 状態（バーの動き）

    private val target = FloatArray(MAX_COLS)
    private val disp = FloatArray(MAX_COLS)
    private val peakPos = FloatArray(MAX_COLS) { -1f }
    private val peakHold = FloatArray(MAX_COLS)
    /** ブルーのピークの速さ（高さ/秒。上向きが正）と、前のフレームのバーの高さ（v2.13） */
    private val peakVel = FloatArray(MAX_COLS)
    private val prevDisp = FloatArray(MAX_COLS)
    private var lastStyle = -1

    var animating = false
        private set

    /**
     * 帯（48）を m 本にまとめる（重なる帯の最大と平均を混ぜる）。
     * v2.11: 利用者の「少しの音でも半分以上まで上がって、上に張り付く」に合わせて、高さを [CA_CURVE] 乗する
     * （小さい音は低く、大きい音（拍）は上まで届く。v2.13 の 2 乗 × 1.2: 0.4 → 0.19、0.6 → 0.43、0.8 → 0.77、0.9 → 0.97）
     */
    private fun resample(vis: FloatArray, m: Int, gain: Float) {
        for (j in 0 until m) {
            val a = j * bands.toFloat() / m
            val b = (j + 1) * bands.toFloat() / m
            var mx = 0f
            var sum = 0f
            var cnt = 0
            var i = floor(a).toInt()
            while (i < b && i < bands) {
                if (i >= 0) {
                    mx = max(mx, vis[i])
                    sum += vis[i]
                    cnt++
                }
                i++
            }
            val v = if (cnt > 0) 0.55f * mx + 0.45f * sum / cnt else 0f
            target[j] = (v.pow(CA_CURVE) * gain).coerceIn(0f, 1f)
        }
    }

    /**
     * 本物の表示に近い動き: 上がるのは速く（rise [高さ/秒]）、落ちるのは一定の速さ（fall）。
     * dt = 0（止めた見本）なら、すぐ目標の高さにする
     */
    private fun ballistics(m: Int, dt: Float, rise: Float, fall: Float) {
        for (j in 0 until m) {
            val t = target[j]
            val d = disp[j]
            disp[j] = when {
                dt <= 0f -> t
                t > d -> min(t, d + rise * dt)
                else -> max(t, d - fall * dt)
            }
            if (disp[j] != t) animating = true
        }
    }

    /**
     * @param gridH 段の数を決める区画の高さ（v2.26。[SpectrumPainter.draw] の gridH）
     */
    fun draw(c: Canvas, r: RectF, style: Int, vis: FloatArray, scale: Float, dtSec: Float, gridH: Float = r.height()) {
        if (r.width() < 8f || r.height() < 8f || scale <= 0f) return
        animating = false
        if (style != lastStyle) {
            lastStyle = style
            for (j in 0 until MAX_COLS) {
                peakPos[j] = -1f
                peakHold[j] = 0f
                peakVel[j] = 0f
                prevDisp[j] = 0f
            }
        }
        val dt = dtSec.coerceIn(0f, 0.1f)
        when (style) {
            STYLE_STEREO -> drawStereo(c, r, vis, scale, dt)
            STYLE_EQ -> drawEq(c, r, vis, scale, dt)
            else -> drawBlue(c, r, vis, scale, dt, gridH)
        }
    }

    // ================================================================== 共通の部品

    private val plain = Paint()
    private val area = RectF()
    private val matrix = Matrix()
    private val persp = Matrix()
    private val src = FloatArray(8)
    private val dst = FloatArray(8)

    /** 段の模様（幅 1 画素。点灯している段の色と隙間） */
    private class Pattern {
        var shader: BitmapShader? = null
        var hPx = 0
        var style = -1
        var rows = -1
        var unit = -1f
        var seg = -1f
        var scale = -1f
        var ver = -1
        var auth = false
        var geom = -1
    }

    private val litPattern = Pattern()
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val litPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val hazePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /**
     * 行の模様を作る（区画・色が変わったときだけ。判断は数値の比較で、毎フレームの割り当てはしない）。画像の下端 = 行 0 の下。
     * @param uniformGeom 0 以上なら台形用（行の位置は rowTop / rowBot。平らな座標の上から）
     */
    private fun pattern(style: Int, rows: Int, unit: Float, segH: Float, s: Float, uniformGeom: Int = -1): BitmapShader? {
        val p = litPattern
        if (p.shader != null && p.style == style && p.rows == rows && p.unit == unit && p.seg == segH && p.scale == s &&
            p.ver == colorsVersion && p.auth == authentic && p.geom == uniformGeom
        ) return p.shader
        val hPx = ceil(rows * unit * s).toInt().coerceIn(1, 4096)
        val px = IntArray(hPx)
        // ライトでは 1 画素を縦に 4 つに分けて平均する（白い地では、画素のまん中だけで決めると、細いすき間が出る段と出ない段が
        // できて、線の並びがふぞろいに見えるため。v2.32）。ダークは、これまでどおり画素のまん中の色
        val sub = if (light) 4 else 1
        for (y in 0 until hPx) {
            var n = 0
            var cr = 0
            var cg = 0
            var cb = 0
            for (q in 0 until sub) {
                val c = rowColorAt((y + (q + 0.5f) / sub) / s, style, rows, unit, segH, uniformGeom >= 0)
                if (c == 0) continue
                n++
                cr += Color.red(c)
                cg += Color.green(c)
                cb += Color.blue(c)
            }
            if (n > 0) px[y] = Color.argb(255 * n / sub, cr / n, cg / n, cb / n)
        }
        val bmp = try {
            Bitmap.createBitmap(1, hPx, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            return null
        }
        bmp.setPixels(px, 0, 1, 0, 0, 1, hPx)
        p.shader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.CLAMP)
        p.hPx = hPx
        p.style = style
        p.rows = rows
        p.unit = unit
        p.seg = segH
        p.scale = s
        p.ver = colorsVersion
        p.auth = authentic
        p.geom = uniformGeom
        return p.shader
    }

    /** 模様の上端から v の位置の色（段のすき間は 0） */
    private fun rowColorAt(v: Float, style: Int, rows: Int, unit: Float, segH: Float, trapezoid: Boolean): Int {
        if (!trapezoid) {
            val fromBottom = rows * unit - v
            val k = floor(fromBottom / unit).toInt()
            return if (k in 0 until rows && fromBottom - k * unit < segH) litColor(style, k, rows) else 0
        }
        // 台形: 行の位置は rowTop / rowBot（平らな座標の上からの位置。画面の上では等間隔）
        for (k in 0 until rows) {
            if (v < rowTop[k] || v >= rowBot[k]) continue
            val c = litColor(style, k, rows)
            if (style != STYLE_STEREO || k == 0) return c
            // ステレオの段は二重線（上下の細い線がはっきりした色で、間は背景に寄せた色）
            val u = (v - rowTop[k]) / (rowBot[k] - rowTop[k])
            if (u <= 0.36f || u >= 0.64f) return c
            return if (light) mix(c, Color.WHITE, 0.40f) else mix(c, Color.rgb(10, 60, 80), 0.45f)
        }
        return 0
    }

    /** 台形用の模様の位置: 模様の 1 画素 = 1/s 単位、模様の上端 = v 0 */
    private fun placePatternTop(s: Float) {
        val sh = litPattern.shader ?: return
        matrix.setScale(1f / s, 1f / s)
        sh.setLocalMatrix(matrix)
    }

    /** 模様の位置: 模様の 1 画素 = 1/s 単位、模様の下端 = y = base */
    private fun placePattern(s: Float, base: Float) {
        val sh = litPattern.shader ?: return
        matrix.setScale(1f / s, 1f / s)
        matrix.postTranslate(0f, base - litPattern.hPx / s)
        sh.setLocalMatrix(matrix)
    }

    /**
     * 平らな区画 (0,0)-(w,h) を、下の幅いっぱい・上を ratio 倍にすぼめた台形（area の中、左右中央）へ写す射影変換を設定する
     */
    private fun perspective(a: RectF, w: Float, h: Float, ratio: Float) {
        val cx = a.centerX()
        val bw = a.width()
        val tw = bw * ratio
        src[0] = 0f; src[1] = 0f
        src[2] = w; src[3] = 0f
        src[4] = w; src[5] = h
        src[6] = 0f; src[7] = h
        dst[0] = cx - tw / 2f; dst[1] = a.top
        dst[2] = cx + tw / 2f; dst[3] = a.top
        dst[4] = a.right; dst[5] = a.bottom
        dst[6] = a.left; dst[7] = a.bottom
        persp.setPolyToPoly(src, 0, dst, 0, 4)
    }

    // ---- 台形の上で、行を画面の上では等間隔に並べる（射影変換のままだと、奥の段ほど詰まって見えるため。本物の表示は等間隔）
    private val rowTop = FloatArray(32)
    private val rowBot = FloatArray(32)
    private val mapPt = FloatArray(2)
    private var rgW = -1f
    private var rgH = -1f
    private var rgRatio = -1f
    private var rgRows = -1
    private var rgSeg = -1f
    /** 行の位置を計算し直した回数（模様の作り直しの判断） */
    private var rgVersion = 0

    private fun screenY(v: Float, fw: Float): Float {
        mapPt[0] = fw / 2f
        mapPt[1] = v
        persp.mapPoints(mapPt)
        return mapPt[1]
    }

    /** 画面の y になる、平らな座標の v（上が 0）。射影変換の y は v について単調なので二分法で求める */
    private fun localV(ys: Float, fw: Float, fh: Float): Float {
        var lo = 0f
        var hi = fh
        repeat(22) {
            val mid = (lo + hi) / 2f
            if (screenY(mid, fw) < ys) lo = mid else hi = mid
        }
        return (lo + hi) / 2f
    }

    /** rows 段を画面の上で等間隔に（1 段のうち segFrac が点灯部分）。区画が変わったときだけ計算する */
    private fun uniformRows(rows: Int, segFrac: Float, fw: Float, fh: Float, ratio: Float): Int {
        if (fw == rgW && fh == rgH && ratio == rgRatio && rows == rgRows && segFrac == rgSeg) return rgVersion
        rgW = fw
        rgH = fh
        rgRatio = ratio
        rgRows = rows
        rgSeg = segFrac
        val yt = screenY(0f, fw)
        val yb = screenY(fh, fw)
        val pitch = (yb - yt) / rows
        for (k in 0 until rows) {
            val bot = yb - k * pitch
            rowBot[k] = localV(bot, fw, fh)
            rowTop[k] = localV(bot - pitch * segFrac, fw, fh)
        }
        rgVersion++
        return rgVersion
    }

    // ================================================================== ブルー（奥へすぼまる 20 本・浮かぶピーク）

    private fun drawBlue(c: Canvas, r: RectF, vis: FloatArray, scale: Float, dt: Float, gridH: Float) {
        val m = 20
        resample(vis, m, CA_GAIN)
        ballistics(m, dt, rise = 24f, fall = 3.6f)
        area.set(r)
        val fw = area.width()
        val fh = area.height()
        // 段の数: 動画は約 30 段の細い段。小さな区画では段が細くなりすぎないよう減らす（1 段 4.2 単位以上）。
        // どの画面でも、音楽だけの画面と同じ段数にする（v2.26）
        val rows = (gridH / 4.2f).toInt().coerceIn(16, 30)
        val unit = fh / rows
        val segH = unit * 0.5f
        val pitch = fw / m
        val slatW = pitch * 0.62f
        val off = (pitch - slatW) / 2f
        // ピーク（v2.13）: 「投げ上げたボール」のように動かす。バーが上がる間はバーの上に乗り、バーが止まる・下がると、
        // そのときの上向きの速さ（上限 [PEAK_LAUNCH]）で少しだけ浮いてから、重力 [PEAK_GRAVITY] で加速して落ちる。
        // 止まっている時間は作らない（v2.11〜v2.12 は 0.35 秒止まってから一定の速さで落ちていて、止まりが気になると言われた）
        for (j in 0 until m) {
            val top = disp[j]
            val barV = if (dt > 0f) (top - prevDisp[j]) / dt else 0f
            when {
                dt <= 0f -> {
                    peakPos[j] = (top + 0.18f).coerceAtMost(0.98f)
                    peakVel[j] = 0f
                }
                top >= peakPos[j] -> {
                    peakPos[j] = if (top > 0.04f) top else -1f
                    peakVel[j] = barV.coerceIn(0f, PEAK_LAUNCH)
                }
                else -> {
                    peakVel[j] = max(peakVel[j] - PEAK_GRAVITY * dt, -PEAK_MAX_FALL)
                    peakPos[j] += peakVel[j] * dt
                    if (peakPos[j] <= top) {
                        peakPos[j] = if (top > 0.04f) top else -1f
                        peakVel[j] = 0f
                    }
                    animating = true
                }
            }
            prevDisp[j] = top
        }
        perspective(area, fw, fh, 0.84f)
        val geom = uniformRows(rows, 0.5f, fw, fh, 0.84f)
        val lit = pattern(STYLE_BLUE, rows, unit, segH, scale, uniformGeom = geom)
        c.save()
        c.concat(persp)
        placePatternTop(scale)
        litPaint.shader = lit
        hazePaint.color = hazeColor(STYLE_BLUE)
        peakPaint.color = when {
            !light -> Color.rgb(228, 242, 255)
            authentic -> Color.rgb(20, 76, 196)
            else -> lightPeak
        }
        for (j in 0 until m) {
            val x = j * pitch + off
            val litRows = (disp[j] * rows + 0.001f).toInt().coerceIn(0, rows)
            if (litRows > 0 && lit != null) {
                val top = rowTop[litRows - 1]
                c.drawRect(x, top, x + slatW, fh, hazePaint)
                c.drawRect(x, top - unit * 0.05f, x + slatW, fh, litPaint)
            }
            val p = peakPos[j]
            if (p > 0f) {
                val pr = (p * rows).toInt().coerceIn(0, rows - 1)
                if (pr >= litRows) {
                    val pt = rowTop[pr]
                    val pb = rowBot[pr]
                    c.drawRect(x, pt, x + slatW, pb, peakPaint)
                }
            }
        }
        c.restore()
    }

    // ================================================================== ステレオ（9 帯・奥へすぼまる形・二重線の段）

    private fun drawStereo(c: Canvas, r: RectF, vis: FloatArray, scale: Float, dt: Float) {
        val m = 9
        resample(vis, m, CA_GAIN)
        ballistics(m, dt, rise = 24f, fall = 3.6f)
        area.set(r)
        val rows = 16            // 行 0 = 床（音が出ている間は点灯）＋ 15 段
        val fw = area.width()
        val fh = area.height()
        val unit = fh / rows
        val segH = unit * 0.56f
        // 9 本（動画は左右 2 本の組。v2.9 で 1 本にまとめた。幅は組と同じ）
        val pitch = fw / m
        val colW = pitch * 0.78f
        val off = (pitch - colW) / 2f
        // ピーク: 少し止まってから落ちる
        for (j in 0 until m) {
            val top = disp[j]
            when {
                dt <= 0f -> peakPos[j] = (top + 0.12f).coerceAtMost(1f)
                top >= peakPos[j] -> {
                    peakPos[j] = top
                    peakHold[j] = 0.5f
                }
                peakHold[j] > 0f -> {
                    peakHold[j] -= dt
                    animating = true
                }
                else -> {
                    peakPos[j] = max(top, peakPos[j] - 1.6f * dt)
                    if (peakPos[j] > top) animating = true
                }
            }
        }
        perspective(area, fw, fh, 0.74f)
        val geom = uniformRows(rows, 0.56f, fw, fh, 0.74f)
        val lit = pattern(STYLE_STEREO, rows, unit, segH, scale, uniformGeom = geom)
        c.save()
        c.concat(persp)
        placePatternTop(scale)
        litPaint.shader = lit
        hazePaint.color = hazeColor(STYLE_STEREO)
        peakPaint.color = when {
            light -> if (authentic) Color.rgb(24, 74, 194) else lightPeak
            authentic -> Color.rgb(88, 148, 255)
            else -> mix(tintTop, Color.WHITE, 0.35f)
        }
        for (j in 0 until m) {
            val x = j * pitch + off
            // 音が出ていない帯は床も消す（再生していないときに何も出さない）
            val litRows = if (disp[j] < 0.015f) 0 else (1 + (disp[j] * (rows - 1) + 0.001f).toInt()).coerceIn(1, rows)
            if (litRows > 0 && lit != null) {
                val top = rowTop[litRows - 1]
                if (litRows > 1) c.drawRect(x, top, x + colW, rowTop[0], hazePaint)
                c.drawRect(x, top, x + colW, fh, litPaint)
            }
            val p = peakPos[j]
            if (p > 0.02f && litRows > 0) {
                val pr = (1 + (p * (rows - 1)).toInt()).coerceIn(1, rows - 1)
                if (pr >= litRows) c.drawRect(x, rowTop[pr], x + colW, rowBot[pr], peakPaint)
            }
        }
        c.restore()
    }

    // ================================================================== イコライザー（蛍光表示管の 15 本）

    private fun drawEq(c: Canvas, r: RectF, vis: FloatArray, scale: Float, dt: Float) {
        val m = 15
        resample(vis, m, CA_GAIN * 1.05f)
        ballistics(m, dt, rise = 40f, fall = 6f)
        area.set(r)
        // 細い線の集まり（蛍光表示管の 1 本 1 本の線）
        val unit = (area.height() / 40f).coerceAtLeast(1.0f)
        val rows = floor(area.height() / unit).toInt()
        if (rows < 4) return
        // 線のすき間は 16%。ライトでは、小さな画面でも線に見えるように、1 画素より細くはしない
        val segH = if (light) min(unit * 0.84f, unit - 1f / scale).coerceAtLeast(unit * 0.6f) else unit * 0.84f
        val base = area.bottom
        val pitch = area.width() / m
        val barW = pitch * 0.8f
        val off = (pitch - barW) / 2f
        val lit = pattern(STYLE_EQ, rows, unit, segH, scale) ?: return
        placePattern(scale, base)
        litPaint.shader = lit
        for (j in 0 until m) {
            val x = area.left + j * pitch + off
            val litRows = (disp[j] * rows + 0.001f).toInt().coerceIn(0, rows)
            if (litRows > 0) {
                c.drawRect(x, base - litRows * unit, x + barW, base, litPaint)
            }
        }
    }

    private fun mix(a: Int, b: Int, t: Float): Int = SpectrumPainter.mix(a, b, t)
    private fun withAlpha(c: Int, a: Int): Int = SpectrumPainter.withAlpha(c, a)
}
