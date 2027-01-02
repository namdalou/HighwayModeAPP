package com.example.highwaymode.dual

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import com.example.highwaymode.core.dual.DualLayout
import com.example.highwaymode.core.engine.EngineStatus
import com.example.highwaymode.core.engine.HighwaySnapshot
import com.example.highwaymode.core.facility.FacilityType
import com.example.highwaymode.core.traffic.TrafficKind
import com.example.highwaymode.ui.BarColors
import com.example.highwaymode.ui.Formats
import com.example.spectrum.NowPlaying
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 下部の切替バー（車の画面・スマホで共用）。
 *
 *  右側（車では運転席に近い側）: ［♪ 音楽］［2画面］［ハイウェイ］（スマホは右端に［⋮］設定）
 *  左側（幅に余裕があるとき）:
 *   - 音楽だけの表示中 … 次の IC/SA などまでの距離・到着時刻（オービス 2km 以内・通行止め・渋滞を優先）
 *   - ハイウェイだけの表示中 … 再生中の曲と 再生/一時停止
 *   - 2画面 … 何も出さない（両方見えているため）
 */
class ModeBarRenderer(var density: Float) {

    companion object {
        // 曲名・アーティスト名が収まらないときの流し表示（音楽の画面と同じ動き:
        // 先頭で止める → 右から左へ流して末尾まで見せる → 末尾で少し止める → 先頭に戻る）
        private const val MARQUEE_HOLD_START_MS = 3000L
        private const val MARQUEE_HOLD_END_MS = 1500L
        /** 流す速さ（曲名の文字の大きさの何倍/秒） */
        private const val MARQUEE_EM_PER_SEC = 2.0f
        /**
         * これより長く描かれなかったら（別の表示に切り替えていた）、先頭からやり直す。
         * v2.21 で 700ms → 2000ms: 流す前に止めている間は、スマホも車も最大 1 秒おきにしか描き直さない（車は v2.21 から
         * バーを記録しておき、変わったとき・1 秒ごとだけ描き直す）ので、700ms では止めている間に毎回先頭へ戻ってしまい、
         * いつまでも流れ始めなかった（スマホのハイウェイだけの表示では v2.15 から起きていた）
         */
        private const val MARQUEE_RESET_GAP_MS = 2000L
        /** ボタンの間・端のすき間を押したとき、これより近いボタンを押したことにする [dp] */
        private const val SNAP_DP = 12f
    }

    enum class Target { MUSIC, SPLIT, HIGHWAY, MENU, PLAY_PAUSE, OPEN_SPLIT }

    class Hit(val rect: RectF, val target: Target)

    /** 右端にメニューのボタン（スマホは［⋮］設定、車は［≡］メニュー。v2.17 から車にも出す） */
    var showMenuButton = false

    /** メニューのボタンを「≡」（3 本線）で描く（車の画面。右上のボタンの「メニュー」と同じ形）。false なら「⋮」 */
    var menuAsLines = false

    /** 対象エリア外で音楽だけを表示しているときの案内（スマホ横画面など） */
    var idleHint: String? = null

    /** 2 画面のときの案内（例:「高速道路を出ると自動で音楽に戻ります」）。null なら何も出さない */
    var splitHint: String? = null

    @Volatile
    private var published: List<Hit> = emptyList()
    private val hits = ArrayList<Hit>()

    /** 流し表示 1 行分の状態（文字の幅は、文字・大きさが変わったときだけ測る） */
    private class Marquee {
        var text = ""
        var size = 0f
        var width = 0f
        var start = 0L
    }
    private val marquees = Array(2) { Marquee() }
    private var marqueeDrawnAt = 0L

    /**
     * 流し表示が動いている最中か（[draw] のたびに更新）。動いている間は、呼ぶ側が続けて描き直す
     * （車の画面は 30fps、スマホは画面の更新ごと）。止まっている間は [marqueeWaitMs] 後に描き直せばよい
     */
    @Volatile
    var marqueeMoving = false
        private set

    /** 流し表示が次に動き出すまでの時間 [ms]（流すものが無ければ Long.MAX_VALUE） */
    @Volatile
    var marqueeWaitMs = Long.MAX_VALUE
        private set

    private fun dp(v: Float) = v * density

    // ---- 色（Spectrum の配色に合わせる。テーマで変わるもの。v2.29）
    private var col = BarColors.DARK

    /**
     * ライトテーマで描く（v2.29）。並び・大きさは同じで、色だけが違う。
     * ライトテーマではバーの地を塗らないので、持ち主が先に画面全体のシート（LightSheet）を塗っておくこと
     */
    var light = false
        set(v) {
            field = v
            col = if (v) BarColors.LIGHT else BarColors.DARK
        }

    private val cText get() = col.text
    private val cSub get() = col.sub
    // どちらのテーマでも同じもの（色の札。上の文字は白）
    private val cGreen = 0xFF1E8E3E.toInt()
    private val cBlue = 0xFF1565C0.toInt()
    private val cRed = 0xFFE53935.toInt()
    private val cOrange = 0xFFF08C00.toInt()
    private val cDarkRed = 0xFFB71C1C.toInt()
    private val cNav = 0xFF1E6FD9.toInt()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
    private val textN = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()

    fun draw(c: Canvas, l: Float, t: Float, r: Float, b: Float, layout: DualLayout, snap: HighwaySnapshot?) {
        hits.clear()
        marqueeMoving = false
        marqueeWaitMs = Long.MAX_VALUE
        if (col.bg != 0) {
            fill.color = col.bg
            c.drawRect(l, t, r, b, fill)
        }
        stroke.color = col.edge
        stroke.strokeWidth = max(1f, dp(1f))
        c.drawLine(l, t + stroke.strokeWidth / 2, r, t + stroke.strokeWidth / 2, stroke)

        val h = b - t
        val pad = min(h * 0.13f, dp(8f))
        val segT = t + pad
        val segB = b - pad
        val segH = segB - segT
        val gap = dp(4f)
        val menuW = if (showMenuButton) segH * 1.1f else 0f
        val width = r - l
        // 幅に余裕があれば、左側に情報を出して切替ボタンは右側にまとめる
        val wide = width >= dp(520f)
        val segW = if (wide) min(dp(150f), (width * 0.56f - menuW) / 3f) else (width - 2 * pad - 2 * gap - (if (showMenuButton) menuW + gap else 0f)) / 3f
        val groupW = segW * 3 + gap * 2 + (if (showMenuButton) gap + menuW else 0f)
        val segL = if (wide) r - pad - groupW else l + pad

        val items = listOf(
            Triple(Target.MUSIC, DualLayout.MUSIC.label, layout == DualLayout.MUSIC),
            Triple(Target.SPLIT, DualLayout.SPLIT.label, layout == DualLayout.SPLIT),
            Triple(Target.HIGHWAY, DualLayout.HIGHWAY.label, layout == DualLayout.HIGHWAY)
        )
        // 3 つのボタンで文字の大きさとアイコンの有無をそろえる（いちばん長い「ハイウェイ」に合わせる）
        val iconSize = segH * 0.46f
        val iconGap = segH * 0.14f
        val avail = segW - segH * 0.3f
        var size = min(segH * 0.36f, dp(18f))
        text.textSize = size
        val longest = items.maxOf { text.measureText(it.second) }
        var withIcon = true
        if (iconSize + iconGap + longest > avail) {
            // まず文字を少し小さくしてアイコンを残す。それでも入らなければアイコンを省く
            val fitWithIcon = size * (avail - iconSize - iconGap) / longest
            if (fitWithIcon >= size * 0.78f) {
                size = fitWithIcon
            } else {
                withIcon = false
                if (longest > avail) size *= avail / longest
            }
        }
        var x = segL
        for ((target, label, selected) in items) {
            rect.set(x, segT, x + segW, segB)
            drawSegment(c, rect, target, label, selected, size, if (withIcon) iconSize else 0f, iconGap)
            hits.add(Hit(RectF(x, t, x + segW, b), target))
            x += segW + gap
        }
        if (showMenuButton) {
            rect.set(x, segT, x + menuW, segB)
            fill.color = col.seg
            c.drawRoundRect(rect, segH * 0.22f, segH * 0.22f, fill)
            stroke.color = col.segEdge
            stroke.strokeWidth = dp(1f)
            c.drawRoundRect(rect, segH * 0.22f, segH * 0.22f, stroke)
            fill.color = cText
            val cx = rect.centerX()
            if (menuAsLines) {
                // ≡（車の画面: Android Auto の右上の「メニュー」と同じ形）
                val lw = segH * 0.44f
                val lh = max(dp(2f), segH * 0.075f)
                for (k in -1..1) {
                    val cy = rect.centerY() + k * segH * 0.18f
                    c.drawRoundRect(cx - lw / 2, cy - lh / 2, cx + lw / 2, cy + lh / 2, lh / 2, lh / 2, fill)
                }
            } else {
                val rr = segH * 0.065f
                for (k in -1..1) c.drawCircle(cx, rect.centerY() + k * segH * 0.2f, rr, fill)
            }
            hits.add(Hit(RectF(x, t, x + menuW, b), Target.MENU))
        }

        if (wide) {
            val cr = segL - pad * 1.5f
            if (cr - (l + pad) > dp(120f)) drawContext(c, l + pad, segT, cr, segB, layout, snap)
        }
        published = ArrayList(hits)
    }

    /**
     * 下部バーの無い車の画面（v2.31。画面にさわっても届かない車。DualGeometry.carHostButtons）で、バーの左側と同じ情報を
     * 表示だけで描く（押せるものは描かない）。「ハイウェイだけ」では再生中の曲、高速道路での「音楽だけ」では次の施設など
     */
    fun drawInfo(c: Canvas, l: Float, t: Float, r: Float, b: Float, layout: DualLayout, snap: HighwaySnapshot?) {
        hits.clear()
        marqueeMoving = false
        marqueeWaitMs = Long.MAX_VALUE
        val pad = min((b - t) * 0.1f, dp(6f))
        when (layout) {
            DualLayout.HIGHWAY -> drawNowPlaying(c, l + pad, t + pad, r - pad, b - pad, button = false)
            else -> {
                if (col.bg != 0) {
                    fill.color = col.bg
                    c.drawRect(l, t, r, b, fill)
                }
                stroke.color = col.edge
                stroke.strokeWidth = max(1f, dp(1f))
                c.drawLine(l, t + stroke.strokeWidth / 2, r, t + stroke.strokeWidth / 2, stroke)
                if (snap != null && snap.status.let { it == EngineStatus.ON_HIGHWAY || it == EngineStatus.REST_STOP }) {
                    drawTicker(c, l + dp(12f), t + pad, r - dp(12f), b - pad, snap, button = false)
                }
            }
        }
        published = emptyList()
    }

    /**
     * タップされた場所の操作（描画と別スレッドから呼んでよい）。
     * ボタンの間・端のすき間なら、いちばん近いボタン（v2.28。小さい画面で、少し外れて押しても効くように）
     */
    fun hitAt(x: Float, y: Float): Target? {
        val list = published
        list.firstOrNull { it.rect.contains(x, y) }?.let { return it.target }
        val near = list.minByOrNull { gapX(it.rect, x) } ?: return null
        return if (gapX(near.rect, x) <= dp(SNAP_DP)) near.target else null
    }

    private fun gapX(r: RectF, x: Float): Float = max(0f, max(r.left - x, x - r.right))

    // ================================================================== 切替ボタン

    /** @param icon アイコンの大きさ（0 ならアイコンなし） */
    private fun drawSegment(c: Canvas, r: RectF, target: Target, label: String, selected: Boolean, textSize: Float, icon: Float, gapIcon: Float) {
        val h = r.height()
        val rad = h * 0.22f
        fill.color = if (selected) col.sel else col.seg
        if (selected) segTint.apply(r)
        c.drawRoundRect(r, rad, rad, fill)
        fill.shader = null
        if (!selected) {
            stroke.color = col.segEdge
            stroke.strokeWidth = dp(1f)
            c.drawRoundRect(r, rad, rad, stroke)
        }
        val fg = if (selected) col.selText else cText
        text.textSize = textSize
        text.color = fg
        val tw = text.measureText(label)
        val total = if (icon > 0f) icon + gapIcon + tw else tw
        var x = r.centerX() - total / 2
        val cy = r.centerY()
        if (icon > 0f) {
            drawIcon(c, target, x, cy - icon / 2, icon, fg)
            x += icon + gapIcon
        }
        drawTextCentered(c, label, x, cy, text, Paint.Align.LEFT)
    }

    /**
     * 選んでいるボタン・再生ボタンの地を、左から右へ変わる色にする（ライトテーマだけ。ダークは 1 色のまま）。
     * ボタンごとに 1 つ持つ（v2.32。v2.31 までは 2 つのボタンで 1 つを取り合って、描くたびに作り直していた。
     * ハイウェイだけの画面で曲名を流している間は 1 秒に 60 回）
     */
    private inner class Tint {
        private var l = Float.NaN
        private var r = Float.NaN
        private var shader: Shader? = null

        fun apply(b: RectF) {
            if (col.sel == col.selEnd) return
            if (b.left != l || b.right != r || shader == null) {
                l = b.left
                r = b.right
                shader = LinearGradient(l, 0f, r, 0f, col.sel, col.selEnd, Shader.TileMode.CLAMP)
            }
            // 絵の具の色の濃さ（アルファ）は模様にも掛かるので、塗る前に濃さを戻しておく
            fill.color = col.sel
            fill.shader = shader
        }
    }

    private val segTint = Tint()
    private val playTint = Tint()

    /** 音楽: 音符 / 2画面: 左右に分かれた画面 / ハイウェイ: 道路（路肩の線と中央の破線） */
    private fun drawIcon(c: Canvas, target: Target, x: Float, y: Float, s: Float, fg: Int) {
        fill.color = fg
        when (target) {
            Target.MUSIC -> {
                // 八分音符 2 つ（連桁）
                val stemW = s * 0.11f
                val hx1 = x + s * 0.28f
                val hx2 = x + s * 0.78f
                val hy1 = y + s * 0.80f
                val hy2 = y + s * 0.70f
                c.drawOval(RectF(hx1 - s * 0.2f, hy1 - s * 0.14f, hx1 + s * 0.12f, hy1 + s * 0.14f), fill)
                c.drawOval(RectF(hx2 - s * 0.2f, hy2 - s * 0.14f, hx2 + s * 0.12f, hy2 + s * 0.14f), fill)
                c.drawRect(hx1 + s * 0.12f - stemW, y + s * 0.18f, hx1 + s * 0.12f, hy1, fill)
                c.drawRect(hx2 + s * 0.12f - stemW, y + s * 0.08f, hx2 + s * 0.12f, hy2, fill)
                path.reset()
                path.moveTo(hx1 + s * 0.12f - stemW, y + s * 0.18f)
                path.lineTo(hx2 + s * 0.12f, y + s * 0.08f)
                path.lineTo(hx2 + s * 0.12f, y + s * 0.26f)
                path.lineTo(hx1 + s * 0.12f - stemW, y + s * 0.36f)
                path.close()
                c.drawPath(path, fill)
            }
            Target.SPLIT -> {
                val rr = s * 0.08f
                c.drawRoundRect(RectF(x, y + s * 0.12f, x + s * 0.38f, y + s * 0.88f), rr, rr, fill)
                c.drawRoundRect(RectF(x + s * 0.46f, y + s * 0.12f, x + s, y + s * 0.88f), rr, rr, fill)
            }
            Target.HIGHWAY -> {
                stroke.color = fg
                stroke.strokeWidth = s * 0.13f
                stroke.strokeCap = Paint.Cap.ROUND
                c.drawLine(x + s * 0.30f, y + s * 0.10f, x + s * 0.06f, y + s * 0.92f, stroke)
                c.drawLine(x + s * 0.70f, y + s * 0.10f, x + s * 0.94f, y + s * 0.92f, stroke)
                stroke.strokeCap = Paint.Cap.BUTT
                c.drawRect(x + s * 0.455f, y + s * 0.10f, x + s * 0.545f, y + s * 0.28f, fill)
                c.drawRect(x + s * 0.445f, y + s * 0.42f, x + s * 0.555f, y + s * 0.62f, fill)
                c.drawRect(x + s * 0.435f, y + s * 0.76f, x + s * 0.565f, y + s * 0.95f, fill)
            }
            else -> {}
        }
    }

    // ================================================================== 左側の情報

    private fun drawContext(c: Canvas, l: Float, t: Float, r: Float, b: Float, layout: DualLayout, s: HighwaySnapshot?) {
        when (layout) {
            DualLayout.MUSIC -> {
                val onHw = s != null && (s.status == EngineStatus.ON_HIGHWAY || s.status == EngineStatus.REST_STOP)
                if (onHw) drawTicker(c, l, t, r, b, s!!)
                else idleHint?.let { hint ->
                    textN.color = cSub
                    textN.textSize = fitSize(textN, hint, r - l, min((b - t) * 0.32f, dp(14f)))
                    drawTextCentered(c, ellipsize(textN, hint, r - l), l, (t + b) / 2, textN, Paint.Align.LEFT)
                }
            }
            DualLayout.HIGHWAY -> drawNowPlaying(c, l, t, r, b)
            DualLayout.SPLIT -> {
                // 前方の渋滞があれば、その距離・長さ・遅れを出す（無ければ案内）
                val jam = jamSummary(s)
                if (jam != null) {
                    textN.color = col.jamText
                    textN.textSize = fitSize(textN, jam, r - l, min((b - t) * 0.40f, dp(18f)))
                    drawTextCentered(c, ellipsize(textN, jam, r - l), l, (t + b) / 2, textN, Paint.Align.LEFT)
                } else splitHint?.let { hint ->
                    textN.color = cSub
                    textN.textSize = fitSize(textN, hint, r - l, min((b - t) * 0.32f, dp(14f)))
                    drawTextCentered(c, ellipsize(textN, hint, r - l), l, (t + b) / 2, textN, Paint.Align.LEFT)
                }
            }
        }
    }

    /** 「5.2km先 渋滞2.6km +9分」（前方 40km 以内に渋滞があるとき） */
    private fun jamSummary(s: HighwaySnapshot?): String? {
        if (s == null || s.status != EngineStatus.ON_HIGHWAY) return null
        val tr = s.traffic ?: return null
        val d = tr.nextJamDistanceM ?: return null
        val len = tr.nextJamLengthM ?: return null
        if (d > 40_000) return null
        val delay = tr.nextJamDelaySec?.let { if (it >= 60) " +${(it / 60).roundToInt()}分" else "" } ?: ""
        // 取得のたびの比較で、渋滞の最後尾が手前に伸びている／縮んでいる
        val trend = when (tr.nextJamTrend) {
            1 -> "（伸びています）"
            -1 -> "（縮んでいます）"
            else -> ""
        }
        // 渋滞ほど遅くない区間だけなら「混雑」（v2.23。道路の流れの情報で、少し遅い区間も出るようになったため）
        val what = if (tr.nextJamSlowOnly) "混雑" else "渋滞"
        return if (d < 50) "${what}中 残り${Formats.distance(len)}$delay$trend" else "${Formats.distance(d)}先 $what${Formats.distance(len)}$delay$trend"
    }

    /** 次の施設（注意があればそちらを優先）。タップで 2 画面へ（[button] = false なら表示だけ） */
    private fun drawTicker(c: Canvas, l: Float, t: Float, r: Float, b: Float, s: HighwaySnapshot, button: Boolean = true) {
        val h = b - t
        val cam = s.cameras.firstOrNull()?.takeIf { it.distanceM < 2000 }
        val closure = s.traffic?.events?.firstOrNull { it.second == TrafficKind.CLOSURE && it.first < 50_000 }
        val tr = s.traffic
        val jamD = tr?.nextJamDistanceM
        val jamL = tr?.nextJamLengthM
        // この方向に出口の無い IC（出口なし）より、降りられる施設を先に案内する
        val next = s.facilities.firstOrNull { it.type != FacilityType.CAMERA && !it.noExit }
            ?: s.facilities.firstOrNull { it.type != FacilityType.CAMERA }
        // カーナビで降りる IC（20km 以内なら、次の施設より先に出す。ナビ中でなければ null）
        val navExit = s.facilities.firstOrNull { it.navExit }?.takeIf { it.distanceM < 20_000 }
        val badge: String
        val badgeColor: Int
        val main: String
        val sub: String?
        when {
            cam != null -> {
                badge = "オービス"
                badgeColor = cRed
                main = Formats.cameraAhead(cam)
                sub = cam.maxspeedKmh?.let { "制限${it}km/h" }
            }
            closure != null -> {
                badge = "通行止"
                badgeColor = cDarkRed
                main = "${Formats.distance(closure.first)}先"
                sub = closure.third?.take(16)
            }
            navExit != null -> {
                badge = "降りる"
                badgeColor = cNav
                main = navExit.name.ifEmpty { navExit.displayName }
                sub = Formats.distance(navExit.distanceM) + "  " + Formats.etaLabel(navExit.etaEpochMs)
            }
            jamD != null && jamL != null && jamD < 10_000 -> {
                badge = if (tr.nextJamSlowOnly) "混雑" else "渋滞"
                badgeColor = if (jamL >= 1000 && !tr.nextJamSlowOnly) cRed else cOrange
                main = "${Formats.distance(jamD)}先 ${Formats.distance(jamL)}"
                sub = tr.nextJamDelaySec?.let { if (it >= 60) "+${(it / 60).roundToInt()}分" else null }
            }
            next != null -> {
                badge = if (next.type == FacilityType.TB) "料金所" else next.type.badge
                badgeColor = if (next.type == FacilityType.TB) cBlue else cGreen
                main = next.name.ifEmpty { next.displayName }
                sub = Formats.distance(next.distanceM) + "  " + (if (next.closedBefore) "通行止" else Formats.etaLabel(next.etaEpochMs))
            }
            else -> {
                badge = ""
                badgeColor = cGreen
                main = s.roadName ?: "高速道路"
                sub = null
            }
        }
        var x = l
        val bh = h * 0.62f
        if (badge.isNotEmpty()) {
            text.textSize = bh * 0.5f
            val bw = max(bh * 1.25f, text.measureText(badge) + bh * 0.4f)
            rect.set(x, (t + b) / 2 - bh / 2, x + bw, (t + b) / 2 + bh / 2)
            fill.color = badgeColor
            c.drawRoundRect(rect, dp(4f), dp(4f), fill)
            text.color = Color.WHITE
            drawTextCentered(c, badge, rect.centerX(), rect.centerY(), text, Paint.Align.CENTER)
            x += bw + h * 0.18f
        }
        // 右端の「›」（タップで 2 画面）
        val chevW = h * 0.36f
        val textR = if (button) r - chevW - h * 0.1f else r
        text.color = cText
        text.textSize = min(h * 0.42f, dp(19f))
        val subW = sub?.let { textN.textSize = min(h * 0.36f, dp(16f)); textN.measureText(it) } ?: 0f
        val mainMax = max(h, textR - x - (if (sub != null) subW + h * 0.25f else 0f))
        val mainShown = ellipsize(text, main, mainMax)
        drawTextCentered(c, mainShown, x, (t + b) / 2, text, Paint.Align.LEFT)
        x += text.measureText(mainShown) + h * 0.25f
        if (sub != null && x + subW <= textR + 0.5f) {
            textN.color = cText
            drawTextCentered(c, sub, x, (t + b) / 2, textN, Paint.Align.LEFT)
        }
        if (!button) return
        stroke.color = cSub
        stroke.strokeWidth = max(1.5f, h * 0.05f)
        stroke.strokeCap = Paint.Cap.ROUND
        val cx = r - chevW / 2
        val cy = (t + b) / 2
        c.drawLine(cx - chevW * 0.18f, cy - h * 0.16f, cx + chevW * 0.18f, cy, stroke)
        c.drawLine(cx + chevW * 0.18f, cy, cx - chevW * 0.18f, cy + h * 0.16f, stroke)
        stroke.strokeCap = Paint.Cap.BUTT
        hits.add(Hit(RectF(l, t, r, b), Target.OPEN_SPLIT))
    }

    /** 再生中の曲と 再生/一時停止。曲名側のタップで 2 画面へ（[button] = false なら、ボタンを描かず表示だけ） */
    private fun drawNowPlaying(c: Canvas, l: Float, t: Float, r: Float, b: Float, button: Boolean = true) {
        val h = b - t
        // 再生/一時停止（丸いボタン）
        val bs = h
        val bx = if (button) r - bs else r
        if (button) {
            rect.set(bx, t, r, b)
            fill.color = col.sel
            playTint.apply(rect)
            c.drawOval(rect, fill)
            fill.shader = null
            fill.color = col.selText
            val cx = rect.centerX()
            val cy = rect.centerY()
            val q = bs * 0.2f
            if (NowPlaying.isPlaying) {
                val bw = q * 0.62f
                c.drawRect(cx - q * 0.85f, cy - q, cx - q * 0.85f + bw, cy + q, fill)
                c.drawRect(cx + q * 0.85f - bw, cy - q, cx + q * 0.85f, cy + q, fill)
            } else {
                path.reset()
                path.moveTo(cx - q * 0.6f, cy - q)
                path.lineTo(cx - q * 0.6f, cy + q)
                path.lineTo(cx + q, cy)
                path.close()
                c.drawPath(path, fill)
            }
            hits.add(Hit(RectF(bx - h * 0.15f, t, r, b), Target.PLAY_PAUSE))
        }

        // ジャケット
        var x = l
        val art: Bitmap? = NowPlaying.art
        rect.set(x, t, x + h, b)
        if (art != null && !art.isRecycled) {
            val side = min(art.width, art.height)
            val src = Rect((art.width - side) / 2, (art.height - side) / 2, (art.width + side) / 2, (art.height + side) / 2)
            c.drawBitmap(art, src, rect, bmpPaint)
        } else {
            fill.color = col.artBox
            c.drawRoundRect(rect, dp(4f), dp(4f), fill)
            textN.color = col.artNote
            textN.textSize = h * 0.5f
            drawTextCentered(c, "♪", rect.centerX(), rect.centerY(), textN, Paint.Align.CENTER)
        }
        if (!button && NowPlaying.hasInfo && !NowPlaying.isPlaying) {
            // ボタンの形で再生中か分からないので、一時停止中はジャケットに印を付ける
            fill.color = 0x99000000.toInt()
            c.drawRect(rect, fill)
            fill.color = Color.WHITE
            val q = h * 0.2f
            c.drawRect(rect.centerX() - q * 0.85f, rect.centerY() - q, rect.centerX() - q * 0.25f, rect.centerY() + q, fill)
            c.drawRect(rect.centerX() + q * 0.25f, rect.centerY() - q, rect.centerX() + q * 0.85f, rect.centerY() + q, fill)
        }
        x += h + h * 0.22f
        val maxW = (if (button) bx - h * 0.25f else r) - x
        if (maxW < dp(40f)) return
        val title = NowPlaying.title.ifEmpty { "曲情報なし" }
        val artist = NowPlaying.artist
        // 収まらない曲名・アーティスト名は、音楽の画面と同じように右から左へ流して全体を見せる（v2.15）
        val now = SystemClock.uptimeMillis()
        if (now - marqueeDrawnAt > MARQUEE_RESET_GAP_MS) for (m in marquees) m.text = ""
        marqueeDrawnAt = now
        if (artist.isNotEmpty() && h >= dp(46f)) {
            text.color = col.title
            text.textSize = min(h * 0.36f, dp(17f))
            val speed = text.textSize * MARQUEE_EM_PER_SEC
            drawMarquee(c, 0, title, x, t + h * 0.32f, maxW, text, speed, now)
            textN.color = cSub
            textN.textSize = min(h * 0.30f, dp(14f))
            drawMarquee(c, 1, artist, x, t + h * 0.74f, maxW, textN, speed, now)
        } else {
            text.color = col.title
            text.textSize = min(h * 0.40f, dp(18f))
            // 「曲名 — アーティスト名」を 1 行で（2 行目は使わない）
            oneLine.setLength(0)
            oneLine.append(title)
            if (artist.isNotEmpty()) oneLine.append(" — ").append(artist)
            val m = marquees[0]
            val line = if (sameText(m.text, oneLine)) m.text else oneLine.toString()
            marquees[1].text = ""
            drawMarquee(c, 0, line, x, (t + b) / 2, maxW, text, text.textSize * MARQUEE_EM_PER_SEC, now)
        }
        if (button) hits.add(Hit(RectF(l, t, bx - h * 0.15f, b), Target.OPEN_SPLIT))
    }

    private val oneLine = StringBuilder(96)

    private fun sameText(a: String, b: StringBuilder): Boolean {
        if (a.length != b.length) return false
        for (i in a.indices) if (a[i] != b[i]) return false
        return true
    }

    /**
     * 1 行の文字を、上下の中央を cy にして描く。幅 maxW に収まらないときは
     * 「先頭で 3 秒止める → 右から左へ流して末尾まで表示 → 末尾で少し止める → 先頭に戻る」を繰り返す。
     * @param speed 流す速さ [px/秒]
     */
    private fun drawMarquee(c: Canvas, index: Int, s: String, x: Float, cy: Float, maxW: Float, p: Paint, speed: Float, now: Long) {
        val m = marquees[index]
        val size = p.textSize
        if (m.text != s || m.size != size) {
            if (m.text != s) m.start = now          // 曲が変わったら先頭からやり直す
            m.text = s
            m.size = size
            m.width = p.measureText(s)
        }
        if (s.isEmpty()) return
        val overflow = m.width - maxW
        if (overflow <= 0f) {
            drawTextCentered(c, s, x, cy, p, Paint.Align.LEFT)
            return
        }
        val scrollMs = (overflow / speed * 1000f).toLong().coerceAtLeast(1L)
        val cycle = MARQUEE_HOLD_START_MS + scrollMs + MARQUEE_HOLD_END_MS
        val tt = (now - m.start) % cycle
        val offset: Float
        when {
            tt < MARQUEE_HOLD_START_MS -> {
                offset = 0f
                marqueeWaitMs = min(marqueeWaitMs, MARQUEE_HOLD_START_MS - tt)
            }
            tt < MARQUEE_HOLD_START_MS + scrollMs -> {
                offset = overflow * (tt - MARQUEE_HOLD_START_MS) / scrollMs
                marqueeMoving = true
                marqueeWaitMs = 0L
            }
            else -> {
                offset = overflow
                // 末尾で止まったあと先頭に戻る（戻った瞬間を描く）
                marqueeWaitMs = min(marqueeWaitMs, cycle - tt)
            }
        }
        // 表示枠の外（ジャケット・再生ボタンの側）にはみ出さないよう切り抜いて描く。
        // 1 画素より細かい位置で描いて、ゆっくり流してもがたつかないようにする
        p.getFontMetrics(fm)
        val base = cy - (fm.ascent + fm.descent) / 2
        val wasSub = p.isSubpixelText
        p.isSubpixelText = true
        c.save()
        c.clipRect(x, base + fm.top, x + maxW, base + fm.bottom)
        c.drawText(s, x - offset, base, p)
        c.restore()
        p.isSubpixelText = wasSub
    }

    // ================================================================== 文字

    /** 文字の高さを読むための入れ物（毎回作らない） */
    private val fm = Paint.FontMetrics()

    private fun drawTextCentered(c: Canvas, s: String, x: Float, cy: Float, p: Paint, align: Paint.Align) {
        p.textAlign = align
        p.getFontMetrics(fm)
        c.drawText(s, x, cy - (fm.ascent + fm.descent) / 2, p)
        p.textAlign = Paint.Align.LEFT
    }

    private fun ellipsize(p: Paint, s: String, maxWidth: Float): String {
        if (p.measureText(s) <= maxWidth) return s
        var lo = 0
        var hi = s.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (p.measureText(s.substring(0, mid) + "…") <= maxWidth) lo = mid else hi = mid - 1
        }
        return if (lo <= 0) "…" else s.substring(0, lo) + "…"
    }

    private fun fitSize(p: Paint, s: String, maxWidth: Float, size: Float): Float {
        if (maxWidth <= 0) return size * 0.5f
        p.textSize = size
        val w = p.measureText(s)
        return if (w <= maxWidth) size else max(size * 0.6f, size * maxWidth / w)
    }
}
