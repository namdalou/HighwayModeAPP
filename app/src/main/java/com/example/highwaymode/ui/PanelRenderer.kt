package com.example.highwaymode.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.example.highwaymode.core.dual.PanelForm
import com.example.highwaymode.core.engine.EngineStatus
import com.example.highwaymode.core.engine.FacilityView
import com.example.highwaymode.core.engine.HighwaySnapshot
import com.example.highwaymode.core.facility.FacilityType
import com.example.highwaymode.core.traffic.TrafficKind
import com.example.highwaymode.core.vehicle.TollCardState
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * ハイウェイモード画面の描画（スマホの View と Android Auto の車載画面で共用）。
 * 下から近い順に施設（種別バッジ・名称・距離・到着予定時刻・設備アイコン）を積み上げ、
 * 左側の帯で道路と予測した流れ（渋滞は赤/橙）を表す。上部にオービス・ETC・給油の注意を出す。
 *
 * 横長の画面（Android Auto・スマホ横向き）は、運転中に読みやすいよう施設の一覧を大きく出し、
 * 右下に走行中の区間の制限速度と車速を出す（方位・GPS などの細かい状態は出さない）。
 * 一覧の上の［︿ この先］で、さらに先の施設・渋滞を順に見られる。先を見ている間は、
 * 上の［現在地へ］で現在地に、下の［﹀ 手前へ］で 1 ページ手前に戻る（操作しなければ 20 秒で現在地に戻る）。
 * 高さの足りない車の画面では、現在地のページの［︿ この先］を、左の帯の上の小さなボタン［︿ 先へ］にして、
 * その分だけ施設の行を大きくする（v2.33。[pagerRowDp]）。
 */
class PanelRenderer(var density: Float) {

    /** 0=大きく 3 件, 1=一覧, 2=SA/PA のみ */
    var displayMode: Int = 0
    /** 一覧にオービスも並べる */
    var showCamerasInList: Boolean = false
    /** 下部のボタン（スマホ縦画面のみ。横画面・車載画面は設定・メニューを使う） */
    var showButtons: Boolean = true
    /** ボタンを出さないとき、右下に地図データの出典を小さく出す（車載画面） */
    var attribution: Boolean = false
    /** 見出しの右端に時計を出す（車の画面では出さない） */
    var showClock: Boolean = true
    /**
     * 縦長の並び（見出し・状態の段つき）を使う、施設 1 行の高さの下限 [dp]。1 行がこれより低くなる区画では、
     * 横長と同じ大きな行の並びにする（v2.28。[PanelForm]。車の画面は CAR_MIN_ROW_DP）
     */
    var minRowDp: Float = PanelForm.PHONE_MIN_ROW_DP
    /**
     * 横長の並びで、ページ送りの帯［︿ この先］をいつも出しておく、施設 1 行の高さの下限 [dp]。1 行がこれより低くなる区画では、
     * 現在地のページの帯をやめて［︿］だけの小さなボタンにし、その分だけ行を高くする（v2.33。0 = いつも帯を出す。
     * 車の画面は [PanelForm.CAR_PAGER_ROW_DP]）
     */
    var pagerRowDp: Float = 0f
    /**
     * 右上に Android Auto のボタンが出ている間だけ、そのために空ける所 [px]（区画の右上の角から。幅・高さ。0 = 空けない）。
     * 横長の並びでは、ボタンの高さに重なる段（ページ送りの帯・注意の帯・いちばん上の施設）だけ、右端をボタンの手前までにする
     * （段の高さ・文字の大きさの決め方は変えない）。縦長の並びでは、見出しの右側に幅だけを使う。
     * ボタンが出る・隠れるときは、車の画面が幅を少しずつ変えて、右端をなめらかに動かす
     */
    var headerRightReserve: Float = 0f
    var topRightReserveH: Float = 0f

    // ---- 画面にさわっても届かない車（v2.31。操作は Android Auto が描く右上のボタンだけ。DualCarScreen・DualGeometry.carHostButtons）
    /** 並べ方（null なら、区画の大きさから決める） */
    var form: PanelForm? = null
    /** ページ送りのボタン（［︿ この先］・小さな［︿ 先へ］など）を描く。false なら、その分だけ一覧の行を高くする */
    var pageButtons: Boolean = true
    /** 右上にいつも出ているボタンの下端（区画の上端から）[px]。横に長い並びの左の欄だけは、上端から使う */
    var fixedTop: Float = 0f
    /** 横に長い並びの左の欄の下に空けておく高さ [px]（車の画面が、再生中の曲を描く） */
    var infoReserve: Float = 0f
    /** 一覧の右に空けておく幅 [px]（操作した直後だけ右端に出るボタンの列の分。車の画面が少しずつ変えて、なめらかに動かす） */
    var rightReserve: Float = 0f

    var overlayMessage: String? = null

    class Hit(val rect: RectF, val facility: FacilityView?, val button: Int)

    companion object {
        const val BUTTON_DISPLAY = 0
        const val BUTTON_REROUTE = 1
        const val BUTTON_MENU = 2
        /** ［︿ この先］ */
        const val BUTTON_PAGE_NEXT = 10
        /** ［﹀ 手前へ］ */
        const val BUTTON_PAGE_PREV = 11
        /** ［現在地へ］ */
        const val BUTTON_PAGE_HOME = 12

        /** 制限速度が、標識の登録ではなく道路の種別から推定した値のとき */
        private const val NOTE_ESTIMATED = "（制限は推定）"

        /** 先のページを見ていて操作が無ければ、現在地のページに戻るまで */
        const val PAGE_AUTO_RETURN_MS = 20_000L
    }

    // ================================================================== ページ送り（先の施設）

    /** 表示中のページ（0 = 現在地から） */
    @Volatile
    var page: Int = 0
        private set

    /** 直前の描画でのページ数 */
    @Volatile
    var pageCount: Int = 1
        private set

    @Volatile
    private var pageTouchedMs = 0L

    /** さらに先のページへ。@return 送れた */
    fun pageNext(): Boolean {
        pageTouchedMs = System.currentTimeMillis()
        if (page + 1 >= pageCount) return false
        page++
        return true
    }

    /** 手前のページへ。@return 戻れた */
    fun pagePrev(): Boolean {
        pageTouchedMs = System.currentTimeMillis()
        if (page <= 0) return false
        page--
        return true
    }

    /** 現在地のページへ。@return 戻した */
    fun pageHome(): Boolean {
        pageTouchedMs = System.currentTimeMillis()
        if (page == 0) return false
        page = 0
        return true
    }

    /** ページ送りのボタン（BUTTON_PAGE_*）を処理する。@return 表示が変わった */
    fun pageButton(button: Int): Boolean = when (button) {
        BUTTON_PAGE_NEXT -> pageNext()
        BUTTON_PAGE_PREV -> pagePrev()
        BUTTON_PAGE_HOME -> pageHome()
        else -> false
    }

    /** 描画中に作るタップ判定（描画スレッド専用） */
    private val hits = ArrayList<Hit>()

    /** 最後に描き終えた画面のタップ判定（別スレッドから読む） */
    @Volatile
    private var publishedHits: List<Hit> = emptyList()

    private val bgFill = Paint()

    private fun dp(v: Float) = v * density

    // ---- 色（テーマで変わるもの。v2.29）
    private var col = PanelColors.DARK

    /**
     * ライトテーマで描く（v2.29）。並び・大きさは同じで、色だけが違う。
     * ライトテーマでは区画の地を塗らないので、持ち主が先に画面全体のシート（LightSheet）を塗っておくこと
     */
    var light = false
        set(v) {
            field = v
            col = if (v) PanelColors.LIGHT else PanelColors.DARK
        }

    private val cBar get() = col.bar
    private val cBarEdge get() = col.barEdge
    /** 地・段・ボタンの上の文字 */
    private val cText get() = col.text
    private val cTextDim get() = col.textDim
    private val cSub get() = col.sub
    private val cStrip get() = col.strip
    private val cBtnText get() = col.btnText

    // ---- 色（どちらのテーマでも同じもの）
    /** 色の付いた札・帯の上の文字 */
    private val cOn = Color.WHITE
    private val cGreen = 0xFF1E8E3E.toInt()
    private val cPurple = 0xFF8E24AA.toInt()
    private val cBlue = 0xFF1565C0.toInt()
    private val cOrange = 0xFFF08C00.toInt()
    private val cRed = 0xFFE53935.toInt()
    private val cDarkRed = 0xFFB71C1C.toInt()
    private val cAmber = 0xFFFFB300.toInt()
    private val cGray = 0xFF616A75.toInt()
    /** カーナビ（Google マップ）の案内の色 */
    private val cNav = 0xFF1E6FD9.toInt()

    // ---- 描画オブジェクト
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val textNormal = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()

    private class Banner(val text: String, val color: Int, val icon: String?, val soft: Boolean = false)

    private enum class RowStyle { BIG, NORMAL, COMPACT }

    /**
     * @param nowMs 時計表示用の現在時刻
     */
    fun draw(c: Canvas, l0: Float, t0: Float, r0: Float, b0: Float, s: HighwaySnapshot?, nowMs: Long) {
        hits.clear()
        drawNowMs = nowMs
        try {
            drawPanel(c, l0, t0, r0, b0, s, nowMs)
        } finally {
            publishedHits = ArrayList(hits)
        }
    }

    /** いま描いている区画の上端・右端（右上のボタンの位置を区画の中の位置にするため） */
    private var panelTop = 0f
    private var panelRight = 0f

    /** いま描いている画面の時刻（到着予定を残り時間で出すとき用） */
    private var drawNowMs = 0L

    private fun onHighway(s: HighwaySnapshot?): Boolean =
        s?.status == EngineStatus.ON_HIGHWAY || s?.status == EngineStatus.REST_STOP

    private fun drawPanel(c: Canvas, l0: Float, t0: Float, r0: Float, b0: Float, s: HighwaySnapshot?, nowMs: Long) {
        // 自分の区画だけを塗る（2 画面表示では左側に Spectrum がある）。ライトテーマは塗らない（画面全体のシートの上に描く）
        if (col.bg != 0) {
            bgFill.color = col.bg
            c.drawRect(l0, t0, r0, b0, bgFill)
        }
        panelTop = t0
        panelRight = r0
        val w0 = r0 - l0
        val mode = form ?: PanelForm.choose(w0, b0 - t0, density, minRowDp, showButtons)
        // 右上のボタンがいつも出ている車（v2.31）: 横に長い並びの左の欄は、ボタンと重ならないので上端から使う。ほかの並びは、全部をボタンの下に
        val h0 = b0 - t0 - (if (mode == PanelForm.WIDE) 0f else fixedTop)
        val landscape = mode != PanelForm.PORTRAIT
        val pad = if (landscape) PanelForm.pad(h0, density) else dp(PanelForm.PORTRAIT_PAD_DP)
        val left = l0 + pad
        val right = r0 - pad
        val top = b0 - h0 + pad
        val bottom = b0 - pad
        if (right - left < dp(100f) || bottom - top < dp(90f)) return

        // 先のページを見たまま操作が無ければ、現在地のページへ戻す。高速道路を出たとき・ページ送りの無い画面に替えたときも戻す
        if (page > 0 && (!pageButtons || !onHighway(s) || System.currentTimeMillis() - pageTouchedMs > PAGE_AUTO_RETURN_MS)) page = 0

        when (mode) {
            PanelForm.WIDE -> {
                // 左: 路線・注意・渋滞・この先の路線・制限速度と車速 ／ 右（運転席側）: 施設の一覧
                val infoW = PanelForm.infoWidth(right - left, density)
                val gap = dp(12f)
                drawInfoColumn(c, s, left, top, left + infoW, bottom - infoReserve, nowMs)
                fill.color = col.divider
                val dx = left + infoW + gap / 2
                c.drawRect(dx - dp(0.75f), top + dp(4f), dx + dp(0.75f), bottom - dp(4f), fill)
                drawMainArea(c, s, left + infoW + gap, if (fixedTop > 0f) t0 + fixedTop + pad else top, right, bottom, PanelForm.WIDE)
            }
            PanelForm.MEDIUM -> drawMainArea(c, s, left, top, right, bottom, PanelForm.MEDIUM)
            PanelForm.PORTRAIT -> {
                // 段の高さは PanelForm の値（並べ方を決めるときの計算と同じ）
                val headerH = ((bottom - top) * PanelForm.PORTRAIT_HEADER_K).coerceIn(dp(PanelForm.PORTRAIT_HEADER_MIN_DP), dp(PanelForm.PORTRAIT_HEADER_MAX_DP))
                drawHeader(c, s, left, top, right, top + headerH, showSubLine = true, nowMs = nowMs)
                val buttonsH = if (showButtons) dp(PanelForm.PORTRAIT_BUTTONS_DP) else 0f
                val btnTop = bottom - buttonsH
                if (showButtons) drawButtons(c, left, btnTop, right, bottom)
                val mainBottom = if (showButtons) btnTop - pad else bottom - (if (attribution) dp(PanelForm.PORTRAIT_ATTRIBUTION_DP) else 0f)
                val statusH = dp(PanelForm.PORTRAIT_STATUS_DP)
                drawStatusRow(c, s, left, mainBottom - statusH, right, mainBottom)
                drawMainArea(c, s, left, top + headerH + pad, right, mainBottom - statusH - pad, PanelForm.PORTRAIT)
                if (!showButtons && attribution) drawAttribution(c, r0, b0)
            }
        }
        overlayMessage?.let { drawOverlay(c, it, left, top, right, bottom) }
    }

    private fun drawAttribution(c: Canvas, r0: Float, b0: Float) {
        textNormal.textSize = dp(9f)
        textNormal.color = col.credit
        textNormal.textAlign = Paint.Align.RIGHT
        c.drawText("地図 © OpenStreetMap contributors", r0 - dp(6f), b0 - dp(2.5f), textNormal)
        textNormal.textAlign = Paint.Align.LEFT
    }

    private fun drawHeader(c: Canvas, s: HighwaySnapshot?, l: Float, t: Float, r: Float, b: Float, showSubLine: Boolean, nowMs: Long) {
        val h = b - t
        // 時計（車の画面では Android Auto が時刻を出すので省き、右上のボタンの分を空ける）
        val cw: Float
        if (showClock) {
            val clock = Formats.clock(nowMs)
            text.textSize = if (showSubLine) h * 0.46f else h * 0.62f
            cw = text.measureText(clock) + h * 0.4f
            rect.set(r - cw, t, r, t + h * (if (showSubLine) 0.78f else 0.92f))
            fill.color = col.box
            c.drawRoundRect(rect, h * 0.12f, h * 0.12f, fill)
            text.color = cText
            drawTextCentered(c, clock, rect.centerX(), rect.centerY(), text, Paint.Align.CENTER)
        } else {
            cw = headerRightReserve.coerceIn(0f, (r - l) * 0.62f)
        }

        var x = l
        val maxR = r - cw - dp(8f)
        val onHw = s?.status == EngineStatus.ON_HIGHWAY || s?.status == EngineStatus.REST_STOP
        val general = onHw && s?.generalRoad == true
        // 一般国道は「国道23号」→ 青地に「23」（おにぎり標識風）
        val ref = (if (onHw) s?.roadRef else null)?.let { if (general && it.startsWith("国道")) it.removePrefix("国道").removeSuffix("号") else it }
        val line1Y = if (showSubLine) t + h * 0.30f else t + h * 0.46f
        if (ref != null) {
            text.textSize = if (showSubLine) h * 0.30f else h * 0.46f
            val maxBadge = (maxR - l) * 0.3f
            if (text.measureText(ref) + h * 0.3f > maxBadge) text.textSize = fitSize(text, ref, maxBadge - h * 0.3f, text.textSize)
            val bw = text.measureText(ref) + h * 0.3f
            val bh = if (showSubLine) h * 0.22f else h * 0.36f
            rect.set(x, line1Y - bh, x + bw, line1Y + bh)
            // 高速道路ナンバリングは緑、一般国道は青
            fill.color = if (general) cBlue else cGreen
            c.drawRoundRect(rect, h * 0.1f, h * 0.1f, fill)
            stroke.color = Color.WHITE
            stroke.strokeWidth = dp(1.2f)
            rect.inset(dp(2f), dp(2f))
            c.drawRoundRect(rect, h * 0.08f, h * 0.08f, stroke)
            text.color = cOn
            drawTextCentered(c, ref, rect.centerX(), rect.centerY(), text, Paint.Align.CENTER)
            x += bw + dp(8f)
        }
        var generalTagShown = false
        if (general) {
            textNormal.textSize = if (showSubLine) h * 0.2f else h * 0.3f
            val label = "一般道"
            val w = textNormal.measureText(label) + h * 0.2f
            if (maxR - x > w + h * 2.0f) {
                generalTagShown = true
                val bh = if (showSubLine) h * 0.15f else h * 0.24f
                rect.set(x, line1Y - bh, x + w, line1Y + bh)
                fill.color = cGray
                c.drawRoundRect(rect, bh, bh, fill)
                textNormal.color = Color.WHITE
                drawTextCentered(c, label, rect.centerX(), rect.centerY(), textNormal, Paint.Align.CENTER)
                x += w + dp(8f)
            }
        }
        val title = when (s?.status) {
            EngineStatus.ON_HIGHWAY, EngineStatus.REST_STOP -> s.roadName ?: if (general) "一般道（バイパス）" else "高速道路"
            else -> "ハイウェイモード"
        }
        val titleSize = if (showSubLine) h * 0.36f else h * 0.54f
        if (maxR - x > titleSize * 1.5f) {
            text.color = cText
            text.textSize = fitSize(text, title, maxR - x, titleSize)
            drawTextCentered(c, ellipsize(text, title, maxR - x), x, line1Y, text, Paint.Align.LEFT)
        }

        if (!showSubLine) return
        val sub = buildString {
            if (general && !generalTagShown) append("一般道（信号・歩行者に注意）　")
            if (onHw) {
                s?.directionText?.let { append(it) }
                s?.nextRoadText?.let { if (isNotEmpty()) append("　"); append(it) }
            }
            val dm = s?.dataMessage
            if (dm != null) {
                if (isNotEmpty()) append("　")
                append(dm)
            }
        }
        if (sub.isNotEmpty()) {
            textNormal.textSize = fitSize(textNormal, sub, maxR - l, h * 0.22f)
            textNormal.color = if (s?.dataMessage != null && !onHw) col.amberText else cSub
            drawTextCentered(c, sub, l, t + h * 0.78f, textNormal, Paint.Align.LEFT)
        }
    }

    /** 上部に出す注意（オービス接近・ETC カード・給油・通行止め。横画面ではデータの状態も） */
    private fun banners(s: HighwaySnapshot, withDataMessage: Boolean): List<Banner> {
        val out = ArrayList<Banner>()
        val cam = s.cameras.firstOrNull()
        if (cam != null && cam.distanceM < 2000) {
            val lim = cam.maxspeedKmh?.let { "　制限${it}km/h" } ?: ""
            val who = if (cam.userDefined) "オービス（登録地点）" else if (cam.semiFixed) "オービス（半固定式）" else "オービス"
            out.add(Banner("$who ${Formats.cameraAhead(cam)}$lim", cRed, "camera"))
        }
        val v = s.vehicle
        if (v != null && (v.tollCard == TollCardState.NOT_INSERTED || v.tollCard == TollCardState.INVALID)) {
            out.add(Banner(if (v.tollCard == TollCardState.NOT_INSERTED) "ETCカードが挿入されていません" else "ETCカードを確認してください（無効）", cPurple, "etc"))
        }
        if (v?.fuelAdvice != null) {
            out.add(Banner(v.fuelAdvice!!, if (v.fuelAdviceLevel >= 2) cDarkRed else 0xFFB26A00.toInt(), "fuel"))
        }
        val closure = s.traffic?.events?.firstOrNull { it.second == TrafficKind.CLOSURE }
        if (closure != null && closure.first < 50_000) {
            out.add(Banner("${Formats.distance(closure.first)}先 通行止め" + (closure.third?.let { "（${it.take(18)}）" } ?: ""), cDarkRed, null))
        }
        if (withDataMessage) s.dataMessage?.let { out.add(Banner(it, cAmber, null, soft = true)) }
        return out
    }

    /** 一覧に並べる施設（表示モード・オービスの設定に応じて） */
    private fun itemsFor(s: HighwaySnapshot): List<FacilityView> {
        val base = when (displayMode) {
            2 -> s.facilities.filter { it.type.isRestArea }
            else -> s.facilities
        }
        return if (showCamerasInList && displayMode != 2 && s.cameras.isNotEmpty()) (base + s.cameras).sortedBy { it.distanceM } else base
    }

    /** 1 ページの行数と行の高さ（@param rowW 行の幅） */
    private fun rowsFor(areaH: Float, landscape: Boolean, rowW: Float): Pair<Int, Float> = when (displayMode) {
        1 -> {
            val rh = if (landscape) max(areaH / 5f, dp(56f)) else dp(68f)
            val n = max(1, (areaH / rh).toInt())
            n to (if (landscape) areaH / n else rh)
        }
        2 -> {
            val n = if (landscape) 3 else 4
            n to (if (landscape) areaH / n else min(areaH / n, dp(150f)))
        }
        else -> if (landscape) {
            // 大きく: 3 件（縦に十分な余裕があれば 4 件）。
            // 行の幅が高さのわりに狭いと、名前が距離に押されて小さくなるので、そのときも（読める高さが残るなら）4 件（v2.28）
            val q = areaH / 4
            val n = if (q >= dp(118f) || q >= dp(84f) && rowW < areaH / 3 * 3.2f) 4 else 3
            n to areaH / n
        } else {
            val n = if (areaH / 4 >= dp(135f)) 4 else 3
            n to min(areaH / n, dp(155f))
        }
    }

    /** 注意の帯（オービス・ETC カード・給油・通行止め・データの状態）を上から並べる。@return 次の段の上端 */
    private fun drawBanners(
        c: Canvas, s: HighwaySnapshot, l: Float, t0: Float, rFull: Float, areaH: Float, landscape: Boolean, withData: Boolean
    ): Float {
        var t = t0
        val bannerH = if (landscape) (areaH * 0.085f).coerceIn(dp(24f), dp(38f)) else dp(30f)
        for (bn in banners(s, withDataMessage = withData).take(2)) {
            val bh = if (bn.soft) bannerH * 0.8f else bannerH
            val r = if (landscape) rightEnd(l, t, rFull) else rFull
            rect.set(l, t, r, t + bh)
            if (bn.soft) {
                // データの状態（GPS・通信など）は控えめに: 薄い地に黄色の文字
                fill.color = col.softBg
                c.drawRoundRect(rect, dp(5f), dp(5f), fill)
                textNormal.color = col.amberText
                val msg = "⚠ " + bn.text
                textNormal.textSize = fitSize(textNormal, msg, r - l - dp(16f), bh * 0.58f)
                drawTextCentered(c, ellipsize(textNormal, msg, r - l - dp(16f)), l + dp(8f), t + bh / 2, textNormal, Paint.Align.LEFT)
            } else {
                fill.color = bn.color
                c.drawRoundRect(rect, dp(5f), dp(5f), fill)
                var tx = l + dp(10f)
                if (bn.icon == "camera") {
                    drawCameraIcon(c, tx + bh * 0.35f, t + bh / 2, bh * 0.36f)
                    tx += bh * 0.8f
                }
                text.color = cOn
                text.textSize = fitSize(text, bn.text, r - tx - dp(8f), bh * 0.6f)
                drawTextCentered(c, ellipsize(text, bn.text, r - tx - dp(8f)), tx, t + bh / 2, text, Paint.Align.LEFT)
            }
            t += bh + dp(4f)
        }
        return t
    }

    /**
     * 高さ [t] から始まる段の右端（横長の並び）。右上のボタン（Android Auto が描く。操作した直後だけ出る）と重なる段だけ、ボタンの手前まで。
     *
     * v2.32 までは、ボタンが出ている間は一覧の全体をボタンの下へずらしていた。800×480 の車の 2 画面では、画面にさわるたびに
     * 施設の 1 行が 77 画素から 46 画素になり、約 10 秒間とても小さかった（利用者の報告「ハイウェイ側の表示が小さくなっている」）
     */
    private fun rightEnd(l: Float, t: Float, r: Float): Float {
        // 少しだけ掛かる段は、重ならないとみなす（高さの見積もりは、ボタンの下のすき間を含む）
        if (headerRightReserve <= 0f || t >= panelTop + topRightReserveH - dp(6f)) return r
        return min(r, panelRight - headerRightReserve).coerceAtLeast(l + (r - l) * 0.38f)
    }

    private fun drawMainArea(c: Canvas, s: HighwaySnapshot?, l: Float, t0: Float, rFull: Float, b: Float, mode: PanelForm) {
        val landscape = mode != PanelForm.PORTRAIT
        // 右端に出ている間だけのボタン（v2.31）の分だけ、右を空ける
        val r = rFull - rightReserve.coerceIn(0f, (rFull - l) * 0.4f)
        // 下の段の高さ（横長: 自車・路線・出典・制限速度・車速）
        val bottomH = PanelForm.bottomRow(b - t0, density, mode)
        if (s == null || !onHighway(s)) {
            drawStatusMessage(c, s, l, t0, r, b - bottomH)
            if (landscape) drawBottomRow(c, s, 0, l, b - bottomH, r, b, l + dp(17f), l + dp(40f), mode)
            return
        }
        var t = t0
        // 縦長: 注意の帯は一番上（従来どおり）
        if (mode == PanelForm.PORTRAIT) t = drawBanners(c, s, l, t, r, b - t0, landscape = false, withData = false)

        // ---- ページ送りの帯・一覧の範囲
        val list = itemsFor(s)
        // 帯を出すと行が小さくなる区画（車の低い画面。v2.33）: 現在地のページでは、帯の代わりに［︿］だけの小さなボタン。
        // 先のページでは、［現在地へ］の入る帯を今までどおり出す（一覧の表示は行の高さが決まっているので、いつも帯）
        val lowPanel = pageButtons && landscape && displayMode != 1 && PanelForm.smallPager(b - t0, density, pagerRowDp)
        val pageBar = pageButtons && !(lowPanel && min(page, (list.size - 1) / 3) <= 0)
        val pageBarH = if (landscape) PanelForm.pageBar(b - t0, density) else dp(PanelForm.PORTRAIT_PAGE_BAR_DP)
        val pbTop = t
        if (pageBar) t += pageBarH + dp(if (landscape) PanelForm.PAGE_GAP_DP else PanelForm.PORTRAIT_PAGE_GAP_DP)
        // 2 画面の右側: 注意の帯はページ送りの下に（横に長い画面は左の欄に出す）
        if (mode == PanelForm.MEDIUM) t = drawBanners(c, s, l, t, r, b - t0, landscape = true, withData = true)
        val markerH = if (landscape) bottomH else dp(PanelForm.PORTRAIT_MARKER_DP)
        val rowsBottom = b - markerH
        val rowLeft = l + (if (landscape) dp(40f) else dp(38f))
        // 行の数は、右を空けていないときの幅で決める（ボタンが出るたびに行の数が変わらないように）
        val rowW = rFull - rowLeft
        // ページ送りの帯の無い画面（v2.31・v2.33）: 一覧より先に渋滞・通行止めなどがあるときだけ、1 行で知らせる
        // （横に長い画面は左の欄に出す）
        if (!pageBar && mode != PanelForm.WIDE && beyondTrouble(list, rowsFor(rowsBottom - t, landscape, rowW).first) != null) {
            val h = ((b - t0) * 0.07f).coerceIn(dp(20f), dp(32f))
            val step = h + dp(4f)
            // 1 行出すと行の数が減ることがあるので、出したあとの行の数で見直す
            beyondTrouble(list, rowsFor(rowsBottom - t - step, landscape, rowW).first)?.let {
                drawBeyond(c, it, l, t, rightEnd(l, t, r), t + h)
                if (pageButtons) hits.add(Hit(RectF(l, t, r, t + step), null, BUTTON_PAGE_NEXT))
            }
            t += step
        }
        val listTop = t
        val areaH = rowsBottom - listTop
        val (n, rowH) = rowsFor(areaH, landscape, rowW)
        val pages = max(1, (list.size + n - 1) / n)
        pageCount = pages
        val pg = page.coerceIn(0, pages - 1)
        if (pg != page) page = pg
        val from = min(pg * n, list.size)
        val shown = list.subList(from, min(from + n, list.size))
        if (pageBar) {
            val pbR = if (landscape) rightEnd(l, pbTop, r) else r
            drawPageBar(c, s, list, pg, pages, from + shown.size, l, pbTop, pbR, pbTop + pageBarH, short = pbR < r)
        }

        // ---- 道路の帯（下=現在地。先のページでは下端を点線にする）
        val stripX = l + (if (landscape) dp(17f) else dp(16f))
        val carY = b - markerH / 2
        val stripW = if (landscape) dp(11f) else dp(10f)
        val linkK = if (landscape) 0.70f else 0.69f
        val topY = if (shown.isEmpty()) listTop else rowsBottom - (shown.size - 1) * rowH - rowH * linkK
        val stripBottom = if (pg == 0) carY else rowsBottom
        fill.color = cStrip
        rect.set(stripX - stripW / 2, topY - dp(10f), stripX + stripW / 2, stripBottom)
        c.drawRect(rect, fill)
        var prevY = stripBottom
        for (i in shown.indices) {
            val f = shown[i]
            val cy = rowsBottom - i * rowH - rowH * linkK
            if (f.type != FacilityType.CAMERA) {
                val flowColor = when {
                    f.closedBefore -> cDarkRed
                    f.flowBefore < 0.55 || f.jamBeforeM > 1000 -> cRed
                    f.flowBefore < 0.85 || f.jamBeforeM > 200 || f.slowBeforeM > 300 -> cOrange
                    else -> 0
                }
                if (flowColor != 0) {
                    fill.color = flowColor
                    rect.set(stripX - stripW / 2, cy, stripX + stripW / 2, prevY)
                    c.drawRect(rect, fill)
                }
                prevY = cy
            }
            stroke.color = if (f.type == FacilityType.CAMERA) cRed else cStrip
            stroke.strokeWidth = dp(2f)
            c.drawLine(stripX, cy, rowLeft, cy, stroke)
        }
        if (lowPanel && pg + 1 < pages) {
            if (!pageBar) drawNextButton(c, stripX, listTop)
            // 押せる範囲は広く: 道路の帯の列の、いちばん上の行の高さまで。先のページでも同じ所で続けて送れる
            hits.add(Hit(RectF(l - dp(8f), pbTop, rowLeft + dp(8f), listTop + rowH), null, BUTTON_PAGE_NEXT))
        }

        // ---- 行
        val style = when {
            displayMode == 1 -> RowStyle.COMPACT
            landscape -> RowStyle.BIG
            else -> RowStyle.NORMAL
        }
        for (i in shown.indices) {
            val rb = rowsBottom - i * rowH
            drawRow(c, shown[i], rowLeft, rb - rowH, r, rb, style, landscape)
        }
        if (shown.isEmpty()) {
            textNormal.textSize = if (landscape) dp(20f) else dp(16f)
            textNormal.color = cSub
            val msg = if (s.routeTruncated) "前方の地図データを取得中…" else "前方に施設がありません"
            drawTextCentered(c, msg, (rowLeft + r) / 2, (listTop + rowsBottom) / 2, textNormal, Paint.Align.CENTER)
        }

        // ---- 自車マーク（先のページでは「…」と［﹀ 手前へ］）
        if (landscape) {
            drawBottomRow(c, s, pg, l, rowsBottom, r, b, stripX, rowLeft, mode)
            return
        }
        if (pg == 0) {
            drawCarMarker(c, stripX, carY, min(markerH * 0.42f, dp(17f)))
            text.color = cText
            val label = buildString {
                if (s.status == EngineStatus.REST_STOP) append(s.directionText ?: "停車中")
                else append(s.roadName ?: "")
                if (s.deadReckoning) append("　（推測航法）")
            }
            text.textSize = fitSize(text, label, r - rowLeft - dp(8f), dp(16f))
            drawTextCentered(c, label, rowLeft + dp(4f), carY, text, Paint.Align.LEFT)
        } else {
            drawMoreDots(c, stripX, rowsBottom, markerH)
            // ［﹀ 手前へ］は現在地の側（下）に
            drawPrevButton(c, rowLeft, rowsBottom + markerH * 0.12f, rowLeft + (r - rowLeft) * 0.55f, b - markerH * 0.06f)
        }
    }

    // ================================================================== 横に長い画面の左の欄

    /** 左の欄の 1 項目（カード = 2 行の目立つ表示、行 = 1 行の補足） */
    private class Info(val title: String, val detail: String?, val color: Int, val card: Boolean)

    /**
     * 横に長い画面の左の欄: 路線と方向、注意（通行止め・オービス・ETC カード・給油）、渋滞の詳細、
     * 事故・工事、この先の路線、データの状態、下に制限速度と車速。
     * 運転席から遠い左側には、施設の一覧ほど急いで読まなくてよい情報を置く。
     */
    private fun drawInfoColumn(c: Canvas, s: HighwaySnapshot?, l: Float, t: Float, r: Float, b: Float, nowMs: Long) {
        val hh = b - t
        val onHw = onHighway(s)
        // ---- 路線
        val routeH = (hh * 0.13f).coerceIn(dp(28f), dp(56f))
        if (onHw && s != null) {
            drawRouteInline(c, s, l, t + routeH / 2, routeH * 0.78f, r)
        } else {
            text.color = cText
            text.textSize = fitSize(text, "ハイウェイモード", r - l, routeH * 0.6f)
            drawTextCentered(c, "ハイウェイモード", l, t + routeH / 2, text, Paint.Align.LEFT)
        }
        var y = t + routeH
        // ---- 方向（スマホでは右に時計）
        val dirH = (hh * 0.085f).coerceIn(dp(18f), dp(34f))
        var dirR = r
        if (showClock) {
            val clock = Formats.clock(nowMs)
            text.textSize = dirH * 0.78f
            val cw = text.measureText(clock) + dirH * 0.5f
            rect.set(r - cw, y + dirH * 0.04f, r, y + dirH * 0.96f)
            fill.color = col.box
            c.drawRoundRect(rect, dirH * 0.2f, dirH * 0.2f, fill)
            text.color = cText
            drawTextCentered(c, clock, rect.centerX(), rect.centerY(), text, Paint.Align.CENTER)
            dirR = r - cw - dp(6f)
        }
        val dir = if (onHw) {
            buildString {
                if (s?.generalRoad == true) append("一般道（信号・歩行者に注意）　")
                s?.directionText?.let { append(it) }
            }
        } else ""
        if (dir.isNotEmpty() && dirR - l > dp(40f)) {
            textNormal.color = cSub
            textNormal.textSize = fitSize(textNormal, dir, dirR - l, dirH * 0.66f, minScale = 0.7f)
            drawTextCentered(c, ellipsize(textNormal, dir, dirR - l), l, y + dirH / 2, textNormal, Paint.Align.LEFT)
        }
        y += dirH + dp(6f)
        // ---- 制限速度・車速（下）
        val spH = (hh * 0.25f).coerceIn(dp(44f), dp(100f))
        drawSpeedBlock(c, s, onHw, l, b - spH, r, b)
        // ---- 注意・渋滞・この先
        drawInfoItems(c, infoItems(s, onHw), l, y, r, b - spH - dp(8f), hh)
    }

    /** 左の欄に並べる項目（大事な順） */
    private fun infoItems(s: HighwaySnapshot?, onHw: Boolean): List<Info> {
        val out = ArrayList<Info>()
        if (s == null) return out
        if (onHw) {
            val tr = s.traffic
            // 通行止め
            tr?.events?.firstOrNull { it.second == TrafficKind.CLOSURE && it.first < 50_000 }?.let { ev ->
                out.add(Info("${Formats.distance(ev.first)}先 通行止", ev.third?.take(24), cDarkRed, true))
            }
            // オービス
            s.cameras.firstOrNull()?.takeIf { it.distanceM < 2000 }?.let { cam ->
                val lim = cam.maxspeedKmh?.let { "制限 ${it}km/h" }
                val who = if (cam.userDefined) "オービス（登録）" else "オービス"
                val kind = if (cam.semiFixed) "半固定式" else null
                out.add(Info("$who ${Formats.cameraAhead(cam)}", listOfNotNull(lim, kind).joinToString("・").ifEmpty { null }, cRed, true))
            }
            // カーナビ（Google マップ）: 降りる IC・乗り換え先
            s.nav?.let { nv ->
                val exit = nv.exitName
                val title = when {
                    exit != null -> "$exit で降ります" + (nv.exitDistanceM?.let { "（${Formats.distance(it)}）" } ?: "")
                    nv.transferText != null -> "ナビ: ${nv.transferText}"
                    else -> "${nv.source}でナビ中"
                }
                val detail = if (exit != null || nv.transferText != null) nv.source else nv.text.take(28)
                out.add(Info(title, detail, cNav, true))
            }
            // ETC カード・給油
            val v = s.vehicle
            if (v != null && (v.tollCard == TollCardState.NOT_INSERTED || v.tollCard == TollCardState.INVALID)) {
                out.add(Info("ETCカード", if (v.tollCard == TollCardState.NOT_INSERTED) "挿入されていません" else "無効です。確認してください", cPurple, true))
            }
            v?.fuelAdvice?.let { out.add(Info(if (v.fuelAdviceLevel >= 2) "給油・充電" else "給油・充電の目安", it, if (v.fuelAdviceLevel >= 2) cDarkRed else 0xFFB26A00.toInt(), true)) }
            // 渋滞（位置・長さ・遅れ・伸び縮み）
            val jd = tr?.nextJamDistanceM
            val jl = tr?.nextJamLengthM
            if (tr != null && jd != null && jl != null && jd < 40_000) {
                // 渋滞ほど遅くない区間だけなら「混雑」（v2.23）
                val what = if (tr.nextJamSlowOnly) "混雑" else "渋滞"
                val title = if (jd < 50) "${what}中 残り${Formats.distance(jl)}" else "${Formats.distance(jd)}先 $what${Formats.distance(jl)}"
                val parts = ArrayList<String>()
                tr.nextJamDelaySec?.let { if (it >= 60) parts.add("+${(it / 60).roundToInt()}分") }
                when (tr.nextJamTrend) {
                    1 -> parts.add("伸びています")
                    -1 -> parts.add("縮んでいます")
                }
                tr.routeDelaySec?.let { d ->
                    val jamOnly = tr.nextJamDelaySec ?: 0.0
                    if (d >= 120 && d - jamOnly >= 60) parts.add("この先 計+${(d / 60).roundToInt()}分")
                }
                val severe = !tr.nextJamSlowOnly && jl >= 1000 || (tr.nextJamDelaySec ?: 0.0) >= 300
                out.add(Info(title, parts.joinToString("・").ifEmpty { null }, if (severe) cRed else cOrange, true))
            }
            // 事故・工事・規制など
            tr?.events?.filter { it.second.isEvent && it.second != TrafficKind.CLOSURE && it.first < 30_000 }?.take(2)?.forEach { ev ->
                val what = ev.second.label + (ev.third?.takeIf { it.isNotBlank() && it != ev.second.label }?.let { "（${it.take(14)}）" } ?: "")
                out.add(Info("${Formats.distance(ev.first)}先 $what", null, cOrange, false))
            }
            // 渋滞なし・渋滞情報の状態（「渋滞なし」は、この先の情報が実際に届いているときだけ。v2.30）
            if (tr != null && (jd == null || jd >= 40_000)) {
                val clear = TrafficText.clear(tr)
                when {
                    clear != null -> out.add(Info(clear, null, 0xFF2E7D32.toInt(), false))
                    tr.message != null -> out.add(Info(tr.message!!, null, cGray, false))
                    else -> TrafficText.none(tr)?.let { out.add(Info(it, null, cGray, false)) }
                }
            }
            // この先の路線（JCT で別の道路へ）
            s.nextRoadText?.let { out.add(Info(it, null, cBlue, false)) }
        }
        // データの状態（GPS・通信・デモ走行など）
        s.dataMessage?.let { out.add(Info(it, null, cAmber, false)) }
        return out
    }

    /** 左の欄の項目を上から並べる（入りきらない分は出さない） */
    private fun drawInfoItems(c: Canvas, items: List<Info>, l: Float, t: Float, r: Float, b: Float, hh: Float) {
        var y = t
        val cardH = (hh * 0.19f).coerceIn(dp(40f), dp(80f))
        val lineH = (hh * 0.09f).coerceIn(dp(20f), dp(38f))
        val w = r - l
        for (it in items) {
            val ih = if (it.card) (if (it.detail != null) cardH else cardH * 0.62f) else lineH
            if (y + ih > b + dp(1f)) break
            if (it.card) {
                rect.set(l, y, r, y + ih)
                fill.color = it.color
                c.drawRoundRect(rect, dp(6f), dp(6f), fill)
                val tx = l + dp(10f)
                val maxW = w - dp(18f)
                text.color = cOn
                if (it.detail != null) {
                    text.textSize = fitSize(text, it.title, maxW, ih * 0.38f, minScale = 0.6f)
                    drawTextCentered(c, ellipsize(text, it.title, maxW), tx, y + ih * 0.32f, text, Paint.Align.LEFT)
                    textNormal.color = 0xFFF2F4F7.toInt()
                    textNormal.textSize = fitSize(textNormal, it.detail, maxW, ih * 0.30f, minScale = 0.6f)
                    drawTextCentered(c, ellipsize(textNormal, it.detail, maxW), tx, y + ih * 0.73f, textNormal, Paint.Align.LEFT)
                } else {
                    text.textSize = fitSize(text, it.title, maxW, ih * 0.56f, minScale = 0.6f)
                    drawTextCentered(c, ellipsize(text, it.title, maxW), tx, y + ih / 2, text, Paint.Align.LEFT)
                }
            } else {
                // 1 行: 左に色の印、文字は地の上の色（小さい色付きの文字は映像の圧縮でにじむため）
                fill.color = it.color
                rect.set(l, y + ih * 0.18f, l + dp(5f), y + ih * 0.82f)
                c.drawRoundRect(rect, dp(2f), dp(2f), fill)
                val tx = l + dp(12f)
                val maxW = w - dp(14f)
                text.color = cText
                text.textSize = fitSize(text, it.title, maxW, ih * 0.62f, minScale = 0.62f)
                drawTextCentered(c, ellipsize(text, it.title, maxW), tx, y + ih / 2, text, Paint.Align.LEFT)
            }
            y += ih + dp(5f)
        }
    }

    /**
     * 左の欄の下: 走行中の区間の制限速度（標識）と車速を大きく。
     * 3 桁の車速と「km/h」が横に並ばない狭い欄（800×480 で横に Android Auto の列がある車など）では、
     * 「km/h」を数字の下に置く（v2.28。v2.27 までは右の一覧にはみ出していた）
     */
    private fun drawSpeedBlock(c: Canvas, s: HighwaySnapshot?, onHw: Boolean, l: Float, t: Float, r: Float, b: Float) {
        val h = b - t
        val cy = (t + b) / 2
        var x = l
        val lim = if (onHw) s?.limitKmh else null
        if (lim != null) {
            val rad = min(h * 0.46f, (r - l) * 0.2f)
            val cx = x + rad
            fill.color = Color.WHITE
            c.drawCircle(cx, cy, rad, fill)
            stroke.color = 0xFFD32F2F.toInt()
            stroke.strokeWidth = rad * 0.2f
            c.drawCircle(cx, cy, rad * 0.88f, stroke)
            text.color = cBlue
            text.textSize = rad * (if (lim >= 100) 0.74f else 0.94f)
            drawTextCentered(c, lim.toString(), cx, cy, text, Paint.Align.CENTER)
            x += rad * 2 + h * 0.18f
        }
        val spText = s?.speedKmh?.let { max(0, it.roundToInt()).toString() } ?: "--"
        text.color = cText
        text.textSize = h * 0.80f
        text.textAlign = Paint.Align.LEFT
        textNormal.textAlign = Paint.Align.LEFT
        textNormal.color = cSub
        textNormal.textSize = h * 0.26f
        val unitW = textNormal.measureText("km/h")
        // 並べ方は 3 桁の幅で決める（100km/h をまたぐたびに、数字の大きさ・位置が変わらないように）。
        // 欄の右には区切り線までのすき間があるので、わずかなはみ出しは横に並べたままにする
        val w3 = text.measureText("000")
        val estimated = lim != null && s?.limitTagged == false
        if (x + w3 + h * 0.06f + unitW <= r + dp(3f)) {
            val baseY = cy + h * 0.29f
            val nw = text.measureText(spText)
            c.drawText(spText, x, baseY, text)
            x += nw + h * 0.06f
            c.drawText("km/h", x, baseY, textNormal)
            if (estimated) {
                // 標識の登録が無く、道路の種別から推定した制限速度
                textNormal.textSize = fitSize(textNormal, NOTE_ESTIMATED, r - x, h * 0.22f)
                c.drawText(NOTE_ESTIMATED, x, baseY - h * 0.34f, textNormal)
            }
        } else {
            // 数字の下に単位（と「制限は推定」）。数字＋単位の高さが標識の高さとそろうように
            if (x + w3 > r) text.textSize = h * 0.80f * (r - x) / w3
            c.drawText(spText, x, cy + h * 0.15f, text)
            val unitY = cy + h * 0.43f
            c.drawText("km/h", x, unitY, textNormal)
            if (estimated) {
                x += unitW + h * 0.04f
                textNormal.textSize = fitSize(textNormal, NOTE_ESTIMATED, r - x, h * 0.22f)
                c.drawText(NOTE_ESTIMATED, x, unitY, textNormal)
            }
        }
    }

    /** 自車マーク（丸に進行方向の矢印） */
    private fun drawCarMarker(c: Canvas, cx: Float, cy: Float, mr: Float) {
        fill.color = col.carFill
        c.drawCircle(cx, cy, mr, fill)
        stroke.color = col.carRing
        stroke.strokeWidth = max(dp(1.5f), mr * 0.12f)
        c.drawCircle(cx, cy, mr, stroke)
        path.reset()
        path.moveTo(cx, cy - mr * 0.62f)
        path.lineTo(cx + mr * 0.48f, cy + mr * 0.5f)
        path.lineTo(cx, cy + mr * 0.22f)
        path.lineTo(cx - mr * 0.48f, cy + mr * 0.5f)
        path.close()
        fill.color = col.carArrow
        c.drawPath(path, fill)
    }

    /** 先のページを見ているとき、道路の帯の下端に「…」（現在地はこの下） */
    private fun drawMoreDots(c: Canvas, stripX: Float, top: Float, h: Float) {
        fill.color = cStrip
        for (k in 0..2) c.drawCircle(stripX, top + h * (0.2f + 0.28f * k), dp(2.2f), fill)
    }

    /** ［﹀ 手前へ］ */
    private fun drawPrevButton(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val h = b - t
        rect.set(l, t, r, b)
        drawButtonBg(c, rect, enabled = true)
        val label = "手前へ"
        text.color = cBtnText
        text.textSize = fitSize(text, label, r - l - h * 1.3f, h * 0.48f)
        val tw = text.measureText(label)
        val x0 = rect.centerX() - (tw + h * 0.62f) / 2
        drawChevron(c, x0 + h * 0.22f, (t + b) / 2, h * 0.22f, up = false, color = cBtnText)
        drawTextCentered(c, label, x0 + h * 0.62f, (t + b) / 2, text, Paint.Align.LEFT)
        hits.add(Hit(RectF(rect), null, BUTTON_PAGE_PREV))
    }

    /**
     * 横長の画面の下の段（現在地の段）。
     *  - 2 画面の右側（MEDIUM）: 左に自車と路線（先のページでは［﹀ 手前へ］）、右に走行中の区間の制限速度と車速
     *  - 横に長い画面（WIDE）: 自車（先のページでは［﹀ 手前へ］）だけ。制限速度と車速は左の欄に大きく出す
     * 地図の出典は、空いている所に小さく。
     */
    private fun drawBottomRow(
        c: Canvas, s: HighwaySnapshot?, pg: Int, l: Float, t: Float, r: Float, b: Float, stripX: Float, rowLeft: Float, mode: PanelForm
    ) {
        val h = b - t
        val cy = (t + b) / 2
        val onHw = onHighway(s)
        // ---- 右: 制限速度・車速（2 画面の右側だけ）
        val speedLeft = if (mode == PanelForm.MEDIUM) drawSpeedGroup(c, s, onHw, r, t, b) else r
        val rightLimit = speedLeft - dp(10f)
        // ---- 左: 自車と路線 /［﹀ 手前へ］
        var midL: Float
        var attrY = b - dp(2.5f)
        if (onHw && pg > 0) {
            drawMoreDots(c, stripX, t, h)
            val br = max(rowLeft + dp(72f), min(rowLeft + (r - rowLeft) * 0.40f, rightLimit))
            drawPrevButton(c, rowLeft, t + h * 0.1f, br, b - h * 0.04f)
            midL = br + dp(8f)
        } else {
            if (onHw) drawCarMarker(c, stripX, cy, min(h * 0.42f, dp(17f)))
            midL = rowLeft
            if (onHw && s != null) {
                val maxW = rightLimit - midL
                if (s.deadReckoning) {
                    // トンネル内など: 路線名の代わりに推測航法中であることを出す
                    textNormal.color = col.amberText
                    val msg = "推測航法（トンネル内など）"
                    if (maxW > dp(40f)) {
                        textNormal.textSize = fitSize(textNormal, msg, maxW, h * 0.42f)
                        drawTextCentered(c, ellipsize(textNormal, msg, maxW), midL, t + h * 0.38f, textNormal, Paint.Align.LEFT)
                    }
                } else if (mode == PanelForm.MEDIUM && maxW > dp(60f)) {
                    // 走行中の路線（見出しの代わり）。SA/PA で停車中はその旨
                    if (s.status == EngineStatus.REST_STOP) {
                        text.color = cText
                        val msg = s.directionText ?: "停車中"
                        text.textSize = fitSize(text, msg, maxW, h * 0.40f)
                        drawTextCentered(c, ellipsize(text, msg, maxW), midL, t + h * 0.38f, text, Paint.Align.LEFT)
                    } else {
                        drawRouteInline(c, s, midL, t + h * 0.38f, h * 0.52f, rightLimit)
                    }
                }
            }
        }
        // ---- 地図の出典（下端に小さく）
        val maxW = rightLimit + dp(2f) - midL
        if (maxW > dp(30f)) {
            textNormal.color = col.credit
            var label = "地図 © OpenStreetMap contributors"
            textNormal.textSize = fitSize(textNormal, label, maxW, dp(9f), minScale = 0.78f)
            if (textNormal.measureText(label) > maxW) {
                label = "© OpenStreetMap"
                textNormal.textSize = fitSize(textNormal, label, maxW, dp(9f), minScale = 0.7f)
            }
            textNormal.textAlign = Paint.Align.LEFT
            c.drawText(label, midL, attrY, textNormal)
        }
    }

    /**
     * 路線の番号（緑。一般国道は青のおにぎり風）と名前を 1 行で描く。
     * @param cy 行の中心  @param size 番号の札の高さ  @return 描いた右端
     */
    private fun drawRouteInline(c: Canvas, s: HighwaySnapshot, x0: Float, cy: Float, size: Float, maxR: Float): Float {
        var x = x0
        val general = s.generalRoad
        val ref = s.roadRef?.let { if (general && it.startsWith("国道")) it.removePrefix("国道").removeSuffix("号") else it }
        if (ref != null) {
            text.textSize = size * 0.66f
            val bw = text.measureText(ref) + size * 0.42f
            if (x + bw < maxR - size) {
                rect.set(x, cy - size / 2, x + bw, cy + size / 2)
                fill.color = if (general) cBlue else cGreen
                c.drawRoundRect(rect, size * 0.16f, size * 0.16f, fill)
                stroke.color = Color.WHITE
                stroke.strokeWidth = max(dp(1f), size * 0.05f)
                rect.inset(size * 0.08f, size * 0.08f)
                c.drawRoundRect(rect, size * 0.12f, size * 0.12f, stroke)
                text.color = cOn
                drawTextCentered(c, ref, rect.centerX(), cy, text, Paint.Align.CENTER)
                x += bw + size * 0.25f
            }
        }
        val name = s.roadName ?: if (general) "一般道（バイパス）" else "高速道路"
        // 一般国道のバイパスは「一般道」の札も（信号・歩行者に注意）。入らなければ省く
        textNormal.textSize = size * 0.5f
        val tagW = if (general && s.roadName != null) textNormal.measureText("一般道") + size * 0.5f else 0f
        val maxW = maxR - x - (if (tagW > 0f) tagW + size * 0.25f else 0f)
        if (maxW > size) {
            text.color = cText
            text.textSize = fitSize(text, name, maxW, size * 0.78f, minScale = 0.6f)
            drawTextCentered(c, ellipsize(text, name, maxW), x, cy, text, Paint.Align.LEFT)
            x += min(maxW, text.measureText(name))
            if (tagW > 0f) {
                x += size * 0.25f
                val th = size * 0.36f
                rect.set(x, cy - th, x + tagW, cy + th)
                fill.color = cGray
                c.drawRoundRect(rect, th, th, fill)
                textNormal.color = Color.WHITE
                drawTextCentered(c, "一般道", rect.centerX(), cy, textNormal, Paint.Align.CENTER)
                x += tagW
            }
        }
        return x
    }

    /**
     * 制限速度の標識（白地に赤枠・青数字）と車速を右寄せで描く。
     * @return 描いた範囲の左端
     */
    private fun drawSpeedGroup(c: Canvas, s: HighwaySnapshot?, onHw: Boolean, r: Float, t: Float, b: Float): Float {
        val h = b - t
        val cy = (t + b) / 2
        var x = r - dp(2f)
        // 車速（数字は大きく、単位は小さく）
        val spd = s?.speedKmh
        val spText = spd?.let { max(0, it.roundToInt()).toString() } ?: "--"
        // 数字（高さ ≒ 0.6h）を段の中央に置き、単位は数字の下端に揃える
        val baseY = cy + h * 0.30f
        textNormal.textSize = h * 0.34f
        textNormal.color = cSub
        val uw = textNormal.measureText("km/h")
        textNormal.textAlign = Paint.Align.LEFT
        c.drawText("km/h", x - uw, baseY, textNormal)
        x -= uw + dp(3f)
        text.color = cText
        text.textSize = h * 0.84f
        val nw = text.measureText(spText)
        text.textAlign = Paint.Align.LEFT
        c.drawText(spText, x - nw, baseY, text)
        x -= nw
        // 制限速度
        val lim = if (onHw) s?.limitKmh else null
        if (lim != null) {
            x -= dp(10f)
            val rad = h * 0.47f
            val cx = x - rad
            fill.color = Color.WHITE
            c.drawCircle(cx, cy, rad, fill)
            stroke.color = 0xFFD32F2F.toInt()
            stroke.strokeWidth = rad * 0.2f
            c.drawCircle(cx, cy, rad * 0.88f, stroke)
            text.color = cBlue
            text.textSize = rad * (if (lim >= 100) 0.74f else 0.94f)
            drawTextCentered(c, lim.toString(), cx, cy, text, Paint.Align.CENTER)
            text.color = cText
            x = cx - rad
            if (s?.limitTagged == false) {
                // 標識の登録が無く、道路の種別から推定した制限速度
                textNormal.textSize = h * 0.3f
                textNormal.color = cSub
                val ew = textNormal.measureText("推定")
                x -= dp(4f)
                drawTextCentered(c, "推定", x - ew, cy, textNormal, Paint.Align.LEFT)
                x -= ew
            }
        }
        return x
    }

    /**
     * 一覧の上の帯: ［︿ この先 … 先の渋滞または次の施設 … 1/4］。
     * 先のページを見ているときは、その右に［現在地へ］（1 ページずつ戻る［﹀ 手前へ］は一覧の下）。
     * @param short 右上のボタンを避けて短くしている（この先の情報は、小さくしすぎずに末尾を省く。v2.33）
     */
    private fun drawPageBar(
        c: Canvas, s: HighwaySnapshot, list: List<FacilityView>, pg: Int, pages: Int, shownEnd: Int,
        l: Float, t: Float, r: Float, b: Float, short: Boolean
    ) {
        val h = b - t
        val hasNext = pg + 1 < pages
        var nextR = r
        if (pg > 0) {
            // ［現在地へ］（自車マーク付き）
            text.textSize = h * 0.44f
            val label = "現在地へ"
            val w = min((r - l) * 0.36f, text.measureText(label) + h * 1.5f)
            rect.set(r - w, t, r, b)
            drawButtonBg(c, rect, enabled = true)
            text.color = cBtnText
            text.textSize = fitSize(text, label, w - h * 1.25f, h * 0.44f)
            val tw = text.measureText(label)
            val x0 = rect.centerX() - (tw + h * 0.78f) / 2
            drawCarMarker(c, x0 + h * 0.3f, (t + b) / 2, h * 0.3f)
            drawTextCentered(c, label, x0 + h * 0.78f, (t + b) / 2, text, Paint.Align.LEFT)
            hits.add(Hit(RectF(rect), null, BUTTON_PAGE_HOME))
            nextR = r - w - dp(6f)
        }
        // ［︿ この先］
        val nextL = l
        val r1 = nextR
        rect.set(nextL, t, r1, b)
        drawButtonBg(c, rect, enabled = hasNext)
        if (hasNext) hits.add(Hit(RectF(rect), null, BUTTON_PAGE_NEXT))
        val fg = if (hasNext) cBtnText else col.btnOffText
        var x = nextL + h * 0.3f
        drawChevron(c, x + h * 0.2f, (t + b) / 2, h * 0.2f, up = true, color = fg)
        x += h * 0.6f
        text.color = fg
        text.textSize = h * 0.44f
        val label = "この先"
        drawTextCentered(c, label, x, (t + b) / 2, text, Paint.Align.LEFT)
        x += text.measureText(label) + h * 0.35f
        // 右端: ページ
        textNormal.textSize = h * 0.36f
        textNormal.color = col.pageText
        val pageText = "${pg + 1}/$pages"
        val pw = textNormal.measureText(pageText)
        drawTextCentered(c, pageText, r1 - h * 0.3f - pw, (t + b) / 2, textNormal, Paint.Align.LEFT)
        // 中: この先の渋滞・次の施設
        val (summary, color) = beyondSummary(s, list, shownEnd)
        val maxW = r1 - h * 0.6f - pw - x
        if (maxW > h) {
            textNormal.color = color
            textNormal.textSize = fitSize(textNormal, summary, maxW, h * 0.40f, minScale = if (short) 0.85f else 0.5f)
            drawTextCentered(c, ellipsize(textNormal, summary, maxW), x, (t + b) / 2, textNormal, Paint.Align.LEFT)
        }
    }

    /** ［︿］だけの小さなページ送りのボタン（v2.33。道路の帯のいちばん上。「この先の道路へ」） */
    private fun drawNextButton(c: Canvas, cx: Float, t: Float) {
        val w = dp(34f)
        val h = dp(44f)
        rect.set(cx - w / 2, t + dp(1f), cx + w / 2, t + dp(1f) + h)
        val cy = rect.top
        drawButtonBg(c, rect, enabled = true)
        drawChevron(c, cx, cy + h * 0.34f, dp(8f), up = true, color = cBtnText)
        text.color = cBtnText
        text.textSize = dp(12.5f)
        drawTextCentered(c, "先へ", cx, cy + h * 0.74f, text, Paint.Align.CENTER)
    }

    /** 表示中の範囲より先の、いちばん気にすべきこと（渋滞・事故・通行止め。無ければ次の施設） */
    private fun beyondSummary(s: HighwaySnapshot, list: List<FacilityView>, from: Int): Pair<String, Int> {
        if (from >= list.size) {
            return (if (s.routeTruncated) "前方の地図データを読み込み中…" else "この先の施設はありません") to col.pageText
        }
        beyondTrouble(list, from)?.let { return it }
        val nx = list[from]
        val name = nx.displayName + if (nx.noExit) "（出口なし）" else ""
        return "$name ${Formats.distance(nx.distanceM)}" to cSub
    }

    /** 表示中の範囲より先の、いちばん手前の渋滞・事故・通行止め（無ければ null） */
    private fun beyondTrouble(list: List<FacilityView>, from: Int): Pair<String, Int>? {
        if (from >= list.size) return null
        val ev = list.subList(from, list.size).firstOrNull {
            it.type != FacilityType.CAMERA && (it.closedBefore || it.jamBeforeM >= 200 || it.slowBeforeM >= 300 || it.trafficNote != null)
        } ?: return null
        val what = when {
            ev.closedBefore -> "通行止"
            ev.jamBeforeM >= 200 -> "渋滞${Formats.distance(ev.jamBeforeM)}"
            ev.slowBeforeM >= 300 -> "混雑${Formats.distance(ev.slowBeforeM)}"
            else -> ev.trafficNote ?: "交通情報"
        }
        val color = when {
            ev.closedBefore || ev.jamBeforeM >= 1000 -> col.jamText
            else -> col.slowText
        }
        return "$what（${ev.displayName}の手前）" to color
    }

    /** 一覧に出ている施設より先の渋滞・通行止めなどを、1 行で知らせる（押せない表示。ページ送りの無い画面だけ。v2.31） */
    private fun drawBeyond(c: Canvas, trouble: Pair<String, Int>, l: Float, t: Float, r: Float, b: Float) {
        rect.set(l, t, r, b)
        fill.color = col.softBg
        c.drawRoundRect(rect, dp(5f), dp(5f), fill)
        val msg = "この先 ${trouble.first}"
        val maxW = r - l - dp(16f)
        textNormal.color = trouble.second
        textNormal.textSize = fitSize(textNormal, msg, maxW, (b - t) * 0.66f, minScale = 0.7f)
        drawTextCentered(c, ellipsize(textNormal, msg, maxW), l + dp(8f), (t + b) / 2, textNormal, Paint.Align.LEFT)
    }

    private fun drawButtonBg(c: Canvas, r: RectF, enabled: Boolean) {
        val rad = r.height() * 0.24f
        fill.color = if (enabled) col.btn else col.btnOff
        c.drawRoundRect(r, rad, rad, fill)
        stroke.color = if (enabled) col.btnEdge else col.btnOffEdge
        stroke.strokeWidth = dp(1f)
        c.drawRoundRect(r, rad, rad, stroke)
    }

    /** 山形の矢印（up=true で ︿） */
    private fun drawChevron(c: Canvas, cx: Float, cy: Float, s: Float, up: Boolean, color: Int) {
        stroke.color = color
        stroke.strokeWidth = max(dp(2.2f), s * 0.34f)
        stroke.strokeCap = Paint.Cap.ROUND
        val dy = if (up) -s * 0.5f else s * 0.5f
        c.drawLine(cx - s, cy - dy, cx, cy + dy, stroke)
        c.drawLine(cx, cy + dy, cx + s, cy - dy, stroke)
        stroke.strokeCap = Paint.Cap.BUTT
    }

    private fun drawCameraIcon(c: Canvas, cx: Float, cy: Float, r: Float) {
        fill.color = Color.WHITE
        rect.set(cx - r, cy - r * 0.6f, cx + r * 0.6f, cy + r * 0.6f)
        c.drawRoundRect(rect, r * 0.2f, r * 0.2f, fill)
        path.reset()
        path.moveTo(cx + r * 0.6f, cy - r * 0.25f)
        path.lineTo(cx + r, cy - r * 0.55f)
        path.lineTo(cx + r, cy + r * 0.55f)
        path.lineTo(cx + r * 0.6f, cy + r * 0.25f)
        path.close()
        c.drawPath(path, fill)
        fill.color = cRed
        c.drawCircle(cx - r * 0.2f, cy, r * 0.28f, fill)
    }

    /** @param avoid 右上のボタンが出ている間、ボタンの高さに重なる所の右端を、ボタンの手前までにする（横長の並び。v2.33） */
    private fun drawRow(c: Canvas, f: FacilityView, l: Float, t: Float, rFull: Float, b: Float, style: RowStyle, avoid: Boolean) {
        val h = b - t
        // 名称の段と到着予定の段の割合・文字の大きさ
        val nameTopK: Float
        val nameBottomK: Float
        val nameFontK: Float
        val numK: Float
        val etaBottomK: Float
        val etaFontK: Float
        when (style) {
            RowStyle.BIG -> {
                // 運転中に読む施設名・距離・到着予定時刻をどれも大きく（到着予定の段を高くして時刻を大きく）
                nameTopK = 0.03f; nameBottomK = 0.585f; nameFontK = 0.72f; numK = 0.80f; etaBottomK = 0.975f; etaFontK = 0.82f
            }
            RowStyle.NORMAL -> {
                nameTopK = 0.06f; nameBottomK = 0.56f; nameFontK = 0.56f; numK = 0.66f; etaBottomK = 0.95f; etaFontK = 0.74f
            }
            RowStyle.COMPACT -> {
                nameTopK = 0.04f; nameBottomK = 0.56f; nameFontK = 0.58f; numK = 0.66f; etaBottomK = 0.95f; etaFontK = 0.66f
            }
        }
        val nameTop = t + h * nameTopK
        val nameBottom = t + h * nameBottomK
        val nameH = nameBottom - nameTop
        // 名前の段の右端（到着予定の段は下にあるので、別に決める）
        val r = if (avoid) rightEnd(l, t, rFull) else rFull
        val isCam = f.type == FacilityType.CAMERA
        // この方向には出口が無い IC（ハーフ IC）は控えめに
        val dim = f.noExit && !isCam
        // 名称バー
        rect.set(l, nameTop, r, nameBottom)
        fill.color = when {
            isCam -> col.camBar
            dim -> col.barDim
            else -> cBar
        }
        c.drawRoundRect(rect, dp(4f), dp(4f), fill)
        // カーナビで降りる IC は、名前の枠を案内の色で目立たせる
        stroke.color = if (f.navExit) cNav else if (isCam) col.camEdge else cBarEdge
        stroke.strokeWidth = if (f.navExit) dp(2.5f) else dp(1f)
        c.drawRoundRect(rect, dp(4f), dp(4f), stroke)

        // 種別バッジ
        val badge = when (f.type) {
            FacilityType.TB -> "料金所"
            else -> f.type.badge
        }
        val bs = nameH * 0.78f
        val bx = l + nameH * 0.11f
        val by = nameTop + nameH * 0.11f
        text.textSize = bs * 0.5f
        val bw = max(bs, text.measureText(badge) + bs * 0.3f)
        rect.set(bx, by, bx + bw, by + bs)
        fill.color = when {
            dim -> cGray
            f.type == FacilityType.TB -> cBlue
            isCam -> cRed
            else -> cGreen
        }
        c.drawRoundRect(rect, dp(3f), dp(3f), fill)
        text.color = if (dim) col.badgeDimText else cOn
        text.textSize = fitSize(text, badge, bw - bs * 0.15f, bs * 0.5f)
        drawTextCentered(c, badge, rect.centerX(), rect.centerY(), text, Paint.Align.CENTER)

        // 距離（右寄せ、数値大・単位小）
        // おおよその位置のオービスは「約 1.2 km」、機械があるかもしれない範囲に入ったら「付近」（v2.30）
        val approx = f.positionErrorM != null
        val around = f.aroundHere
        val (num, unit) = if (around) "付近" to "" else Formats.distanceParts(if (approx) Formats.round100(f.distanceM) else f.distanceM)
        val nm = if (isCam) (f.name + if (f.userDefined) "（登録）" else "") else f.name.ifEmpty { f.displayName }
        var numSize = nameH * (if (around) 0.5f else numK)
        var unitSize = nameH * 0.40f
        if (r < rFull) {
            // ボタンを避けて短くした段で、名前が半分より小さくなるとき: 距離の文字を控えめにして、名前に場所をゆずる
            text.textSize = nameH * nameFontK
            val need = text.measureText(nm) * 0.5f
            text.textSize = numSize
            val dist = text.measureText(num)
            text.textSize = unitSize
            if (r - bx - bw - nameH * 0.38f - dp(14f) - dist - text.measureText(unit) < need) {
                numSize *= 0.75f
                unitSize *= 0.8f
            }
        }
        text.color = if (dim) cTextDim else cText
        text.textSize = unitSize
        val uw = text.measureText(unit)
        text.textSize = numSize
        val nw = text.measureText(num)
        val dx = r - nameH * 0.2f
        val baseY = nameBottom - nameH * 0.2f
        text.textSize = unitSize
        drawTextBaseline(c, unit, dx - uw, baseY, text)
        text.textSize = numSize
        drawTextBaseline(c, num, dx - uw - nw - dp(2f), baseY, text)
        var aboutW = 0f
        if (approx && !around) {
            text.textSize = unitSize * 0.8f
            aboutW = text.measureText("約") + dp(2f)
            drawTextBaseline(c, "約", dx - uw - nw - dp(2f) - aboutW, baseY, text)
        }

        // 名称
        val nameX = bx + bw + nameH * 0.18f
        val nameMax = dx - uw - nw - aboutW - dp(12f) - nameX
        // 長い名前（道の駅など）は小さくしてでも全体を出す。それでも入らなければ 2 行に分け、なお入らなければ末尾を省く
        text.textSize = fitSize(text, nm, nameMax, nameH * nameFontK, minScale = 0.4f)
        if (text.measureText(nm) > nameMax && nm.length >= (if (r < rFull) 4 else 6) && nameMax > 0) {
            val (l1, l2) = splitName(nm)
            val size2 = min(nameH * 0.36f, min(fitSize(text, l1, nameMax, nameH * 0.36f), fitSize(text, l2, nameMax, nameH * 0.36f)))
            text.textSize = size2
            val cy = (nameTop + nameBottom) / 2
            drawTextCentered(c, ellipsize(text, l1, nameMax), nameX, cy - nameH * 0.21f, text, Paint.Align.LEFT)
            drawTextCentered(c, ellipsize(text, l2, nameMax), nameX, cy + nameH * 0.21f, text, Paint.Align.LEFT)
        } else {
            drawTextCentered(c, ellipsize(text, nm, nameMax), nameX, (nameTop + nameBottom) / 2, text, Paint.Align.LEFT)
        }
        text.color = cText

        // 到着予定時刻バー（左端を斜めに）
        val etaTop = nameBottom - dp(1f)
        val etaBottom = t + h * etaBottomK
        val etaH = etaBottom - etaTop
        val slant = min(etaH * 0.45f, dp(22f))
        val el = l + nameH * 0.55f
        val etaR = if (avoid) rightEnd(l, etaTop, rFull) else rFull
        path.reset()
        path.moveTo(el, etaTop)
        path.lineTo(etaR, etaTop)
        path.lineTo(etaR, etaBottom)
        path.lineTo(el + slant, etaBottom)
        path.close()
        fill.color = col.eta
        c.drawPath(path, fill)
        stroke.color = if (dim) col.etaEdgeDim else col.etaEdge
        stroke.strokeWidth = dp(1.2f)
        c.drawPath(path, stroke)

        val etaText = when {
            isCam -> f.maxspeedKmh?.let { "制限 ${it}km/h" } ?: "速度取締機"
            f.closedBefore -> "通行止"
            // 到着時刻「17:50」か残り時間「あと12分」（設定）
            else -> Formats.eta(f.etaEpochMs, drawNowMs)
        }
        text.textSize = min(etaH * (if (isCam) 0.5f else etaFontK), if (style == RowStyle.BIG) dp(58f) else dp(40f))
        text.color = when {
            f.closedBefore && !isCam -> col.redText
            dim -> cTextDim
            else -> cText
        }
        val etaX = el + slant + etaH * 0.25f
        drawTextCentered(c, etaText, etaX, (etaTop + etaBottom) / 2, text, Paint.Align.LEFT)
        text.color = cText
        var ix = etaX + text.measureText(etaText) + etaH * 0.4f
        val iconSize = min(etaH * 0.76f, if (style == RowStyle.BIG) dp(46f) else dp(34f))
        val iy = etaTop + (etaH - iconSize) / 2

        // 交通情報のタグ（手前の区間の渋滞・事故など）・出口なし・ETC 専用
        val tags = ArrayList<Pair<String, Int>>()
        if (!isCam) {
            // カーナビの案内（いちばん前に）: ここで降りる IC・乗り換える JCT
            if (f.navExit) tags.add("ここで降りる" to cNav)
            else f.navNote?.let { note -> tags.add("ナビ " + note.removePrefix("→ ").take(10) to cNav) }
            if (f.noExit) tags.add("出口なし" to cGray)
            if (f.jamBeforeM >= 200) tags.add("渋滞${Formats.distance(f.jamBeforeM)}" to cRed)
            else if (f.slowBeforeM >= 300) tags.add("混雑${Formats.distance(f.slowBeforeM)}" to cOrange)
            f.trafficNote?.let { if (!f.closedBefore || it != "通行止") tags.add(it to cOrange) }
            if (f.etcOnly) tags.add("ETC専用" to cPurple)
        }
        for ((label, color) in tags) {
            text.textSize = iconSize * 0.5f
            var shown = label
            var w = text.measureText(label) + iconSize * 0.4f
            if (ix + w >= etaR - dp(4f)) {
                // 入らない札は、文字を少し小さくして出す（v2.28。狭い区画で、渋滞・カーナビの案内の札が消えないように）。
                // カーナビの案内は、それでも入らなければ末尾を省く（数字の入る札は、途中で切ると違う値に見えるので省かない）
                val room = etaR - dp(5f) - ix - iconSize * 0.3f
                val nav = color == cNav
                text.textSize = fitSize(text, label, room, iconSize * 0.5f, minScale = 0.7f)
                if (text.measureText(label) > room) {
                    if (!nav || room < iconSize * 2.2f) break
                    shown = ellipsize(text, label, room)
                }
                w = text.measureText(shown) + iconSize * 0.3f
            }
            rect.set(ix, iy, ix + w, iy + iconSize)
            fill.color = color
            c.drawRoundRect(rect, dp(3f), dp(3f), fill)
            text.color = cOn
            drawTextCentered(c, shown, rect.centerX(), rect.centerY(), text, Paint.Align.CENTER)
            ix += w + dp(5f)
        }
        for (a in f.amenities) {
            if (ix + iconSize > etaR - dp(4f)) break
            AmenityIcons.draw(c, a, ix, iy, iconSize)
            ix += iconSize + dp(4f)
        }
        hits.add(Hit(RectF(l, t, rFull, b), f, -1))
    }

    private fun drawStatusRow(c: Canvas, s: HighwaySnapshot?, l: Float, t: Float, r: Float, b: Float) {
        val h = b - t
        var x = l
        // 制限速度標識（白地に赤枠・青数字）
        val lim = s?.limitKmh
        if (s?.status == EngineStatus.ON_HIGHWAY && lim != null) {
            val rad = h * 0.46f
            val cx = x + rad
            val cy = t + h / 2
            fill.color = Color.WHITE
            c.drawCircle(cx, cy, rad, fill)
            stroke.color = 0xFFD32F2F.toInt()
            stroke.strokeWidth = rad * 0.2f
            c.drawCircle(cx, cy, rad * 0.88f, stroke)
            text.color = cBlue
            text.textSize = rad * (if (lim >= 100) 0.72f else 0.92f)
            drawTextCentered(c, lim.toString(), cx, cy, text, Paint.Align.CENTER)
            text.color = cText
            if (!s.limitTagged) {
                textNormal.textSize = h * 0.22f
                textNormal.color = cSub
                drawTextCentered(c, "推定", cx, t + h * 1.02f, textNormal, Paint.Align.CENTER)
            }
            x += rad * 2 + dp(12f)
        }
        // 車速
        val spd = s?.speedKmh
        text.textSize = h * 0.62f
        text.color = cText
        val spText = spd?.roundToInt()?.toString() ?: "--"
        drawTextCentered(c, spText, x, t + h / 2, text, Paint.Align.LEFT)
        x += text.measureText(spText) + dp(4f)
        textNormal.textSize = h * 0.3f
        textNormal.color = cSub
        drawTextCentered(c, "km/h", x, t + h * 0.62f, textNormal, Paint.Align.LEFT)
        x += textNormal.measureText("km/h") + dp(14f)
        drawChips(c, s, x, t, r, b)
    }

    private fun drawChips(c: Canvas, s: HighwaySnapshot?, l: Float, t: Float, r: Float, b: Float) {
        val h = b - t
        val chips = ArrayList<Pair<String, Int>>()
        if (s != null) {
            val acc = s.gpsAccuracyM
            when {
                s.deadReckoning -> chips.add((if (s.speedSource == "車速信号") "推測航法（車速）" else "推測航法") to col.amberChip)
                // 推測航法に入るまで（測位の間隔によって 2.6〜6 秒）は GPS のまま（v2.24。3 秒で「GPS 待ち」にすると、間隔のあく端末で入れ替わる）
                acc != null && (s.gpsAgeSec ?: 99.0) < 8 ->
                    chips.add((if (s.gpsFromVehicle) "車の GPS ±" else "GPS ±") + "${acc.roundToInt()}m" to 0xFF43A047.toInt())
                else -> chips.add("GPS 待ち" to col.amberChip)
            }
            val tr = s.traffic
            if (tr != null) {
                val jd = tr.nextJamDistanceM
                val jl = tr.nextJamLengthM
                when {
                    jd != null && jl != null && jd < 40_000 -> {
                        val delay = tr.nextJamDelaySec?.let { if (it >= 60) " +${(it / 60).roundToInt()}分" else "" } ?: ""
                        val trend = when (tr.nextJamTrend) {
                            1 -> "↑"
                            -1 -> "↓"
                            else -> ""
                        }
                        val what = if (tr.nextJamSlowOnly) "混雑" else "渋滞"
                        val where = if (jd < 50) "${what}中 残り" else "${Formats.distance(jd)}先 $what"
                        chips.add("$where${Formats.distance(jl)}$trend$delay" to if (tr.nextJamSlowOnly) cOrange else cRed)
                    }
                    else -> {
                        val clear = TrafficText.clear(tr)
                        when {
                            clear != null -> chips.add(clear to 0xFF2E7D32.toInt())
                            tr.message != null -> chips.add(tr.message!! to cGray)
                            else -> TrafficText.none(tr)?.let { chips.add(it to cGray) }
                        }
                    }
                }
            }
            if (s.vehicle?.connected == true) {
                chips.add((if (s.vehicle?.speedSignal == true) "車速信号" else "車両接続") to 0xFF1565C0.toInt())
            }
            // 方位の推定の確からしさ（「方位 GPS ±3.2°」）は確認用の情報なので、v2.19 から出さない
            if (s.status == EngineStatus.ON_HIGHWAY && s.matchConfidence < 0.8) chips.add("車線判定中" to cOrange)
        }
        var x = l
        textNormal.textSize = h * 0.27f
        val ch = h * 0.46f
        var row = 0
        for ((label, color) in chips) {
            val w = textNormal.measureText(label) + ch * 0.6f
            if (x + w > r) {
                if (row == 1) break
                row = 1
                x = l
                if (x + w > r) break
            }
            val y0 = t + h * 0.04f + row * (ch + h * 0.04f)
            rect.set(x, y0, x + w, y0 + ch)
            fill.color = color
            c.drawRoundRect(rect, ch / 2, ch / 2, fill)
            textNormal.color = Color.WHITE
            drawTextCentered(c, label, rect.centerX(), rect.centerY(), textNormal, Paint.Align.CENTER)
            x += w + dp(6f)
        }
    }

    private fun drawStatusMessage(c: Canvas, s: HighwaySnapshot?, l: Float, t: Float, r: Float, b: Float) {
        val (title, sub) = when (s?.status) {
            null, EngineStatus.WAITING_GPS -> "GPS 測位中…" to "空が開けた場所で少しお待ちください"
            EngineStatus.LOADING_MAP -> "高速道路データを読み込み中…" to (s.dataMessage ?: "周辺の高速道路を読み込んでいます")
            EngineStatus.OFF_HIGHWAY -> "高速道路外" to "高速道路・有料道路・都市高速・主要バイパスに入ると自動で表示します"
            EngineStatus.GENERAL_ROAD_MODE -> "一般道モード" to "高速道路の判定を停止中です（スマホの設定・車のメニューで解除）"
            EngineStatus.ON_HIGHWAY, EngineStatus.REST_STOP -> "" to ""
        }
        val cx = (l + r) / 2
        val cy = (t + b) / 2
        text.color = cText
        text.textSize = fitSize(text, title, r - l, dp(28f))
        drawTextCentered(c, title, cx, cy - dp(18f), text, Paint.Align.CENTER)
        textNormal.color = cSub
        textNormal.textSize = fitSize(textNormal, sub, r - l, dp(15f))
        drawTextCentered(c, sub, cx, cy + dp(18f), textNormal, Paint.Align.CENTER)
        // GPS・通信などの問題（読み込み中の表示で出していないもの）
        val dm = s?.dataMessage
        if (dm != null && s.status != EngineStatus.LOADING_MAP) {
            textNormal.color = col.amberText
            textNormal.textSize = fitSize(textNormal, dm, r - l, dp(15f))
            drawTextCentered(c, dm, cx, cy + dp(48f), textNormal, Paint.Align.CENTER)
        }
    }

    private fun drawButtons(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val labels = arrayOf(
            when (displayMode) {
                1 -> "表示: 一覧"
                2 -> "表示: SA/PA"
                else -> "表示変更"
            },
            "再探索", "設定"
        )
        val attribW = dp(118f)
        val gap = dp(6f)
        val bw = (r - l - attribW - gap * labels.size) / labels.size
        var x = l
        for (i in labels.indices) {
            rect.set(x, t + dp(4f), x + bw, b)
            fill.color = col.phoneBtn
            c.drawRoundRect(rect, dp(6f), dp(6f), fill)
            stroke.color = cBarEdge
            stroke.strokeWidth = dp(1f)
            c.drawRoundRect(rect, dp(6f), dp(6f), stroke)
            text.color = cText
            text.textSize = fitSize(text, labels[i], bw - dp(8f), dp(17f))
            drawTextCentered(c, labels[i], rect.centerX(), rect.centerY(), text, Paint.Align.CENTER)
            hits.add(Hit(RectF(rect), null, i))
            x += bw + gap
        }
        textNormal.textSize = dp(9.5f)
        textNormal.color = col.creditPhone
        drawTextCentered(c, "地図 © OpenStreetMap", r - attribW / 2, (t + b) / 2 - dp(6f), textNormal, Paint.Align.CENTER)
        drawTextCentered(c, "contributors (ODbL)", r - attribW / 2, (t + b) / 2 + dp(8f), textNormal, Paint.Align.CENTER)
    }

    private fun drawOverlay(c: Canvas, msg: String, l: Float, t: Float, r: Float, b: Float) {
        fill.color = col.overlay
        c.drawRect(l, t, r, b, fill)
        textNormal.color = cText
        textNormal.textSize = dp(17f)
        val lines = msg.split('\n')
        var y = (t + b) / 2 - (lines.size - 1) * dp(14f)
        for (line in lines) {
            drawTextCentered(c, line, (l + r) / 2, y, textNormal, Paint.Align.CENTER)
            y += dp(28f)
        }
    }

    // ================================================================== text helpers

    private fun drawTextCentered(c: Canvas, s: String, x: Float, cy: Float, p: Paint, align: Paint.Align) {
        p.textAlign = align
        val fm = p.fontMetrics
        c.drawText(s, x, cy - (fm.ascent + fm.descent) / 2, p)
        p.textAlign = Paint.Align.LEFT
    }

    private fun drawTextBaseline(c: Canvas, s: String, x: Float, baseline: Float, p: Paint) {
        p.textAlign = Paint.Align.LEFT
        c.drawText(s, x, baseline, p)
    }

    /** 長い名前を 2 行に分ける（「道の駅」の後・「・」「」」の後など、切れ目の良い所を優先） */
    private fun splitName(s: String): Pair<String, String> {
        val half = s.length / 2
        var best = -1
        var bestScore = Int.MAX_VALUE
        for (i in 2 until s.length - 1) {
            val prev = s[i - 1]
            val good = prev == '・' || prev == '」' || prev == '）' || prev == ')' || s.startsWith("道の駅") && i == 3 || s[i] == '「'
            if (!good) continue
            val score = kotlin.math.abs(i - half)
            if (score < bestScore) {
                bestScore = score
                best = i
            }
        }
        // 切れ目の良い所でも、2 行の長さが大きく違うなら真ん中で分ける（長い方の行が小さくなりすぎないように）
        if (best < 0 || maxOf(best, s.length - best) > (s.length + 1) / 2 + 1) best = (s.length + 1) / 2
        return s.substring(0, best) to s.substring(best)
    }

    /** 収まらなければ末尾を「…」にする */
    private fun ellipsize(p: Paint, s: String, maxWidth: Float): String {
        if (p.measureText(s) <= maxWidth) return s
        var n = s.length
        while (n > 1 && p.measureText(s.substring(0, n) + "…") > maxWidth) n--
        return s.substring(0, n) + "…"
    }

    /** maxWidth に収まる文字サイズ（最大 size、最小 size×minScale） */
    private fun fitSize(p: Paint, s: String, maxWidth: Float, size: Float, minScale: Float = 0.5f): Float {
        if (maxWidth <= 0) return size * minScale
        p.textSize = size
        val w = p.measureText(s)
        if (w <= maxWidth) return size
        // 文字の大きさと幅は厳密には比例しないので、少しだけ余裕をみる
        return max(size * minScale, size * maxWidth / w * 0.97f)
    }

    /** タップ位置の施設・ボタン（描画と別スレッドから呼んでよい） */
    fun hitAt(x: Float, y: Float): Hit? = publishedHits.firstOrNull { it.rect.contains(x, y) }
}
