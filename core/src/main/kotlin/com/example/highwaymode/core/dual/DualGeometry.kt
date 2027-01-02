package com.example.highwaymode.core.dual

/** 画面の区画（ピクセル） */
class Box(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w: Float get() = r - l
    val h: Float get() = b - t
    val isEmpty: Boolean get() = r <= l || b <= t
    fun contains(x: Float, y: Float): Boolean = x >= l && x < r && y >= t && y < b
    override fun toString(): String = "[%.0f,%.0f – %.0f,%.0f]".format(l, t, r, b)
}

/** 画面の構成（label は切替ボタンの表示名） */
enum class DualLayout(val label: String) {
    /** Spectrum（音楽）だけ */
    MUSIC("音楽"),
    /** 左に Spectrum、右にハイウェイモード（スマホ縦画面では上下） */
    SPLIT("2画面"),
    /** ハイウェイモードだけ */
    HIGHWAY("ハイウェイ")
}

/**
 * 1 フレーム分の配置。表示しない部分は null。
 * @param soloMusic 同じ画面で「音楽だけ」にしたときの音楽の区画（どの構成でも入る。v2.26）。
 *   2 画面のスペアナを、音楽だけのときと同じ本数・段数で描くのに使う（PlayerRenderer.setSoloSize）
 * @param stacked スマホ縦画面の 2 画面（上にハイウェイモード、下に音楽）
 * @param info 下部バーの無い車の画面（[DualGeometry.carHostButtons]）で、下部バーの左側と同じ情報を表示だけで出す場所（v2.31）。
 *   「ハイウェイだけ」では再生中の曲（[highway] の左の欄の下か、いちばん下）、高速道路での「音楽だけ」では次の施設など
 * @param strip いつも出ている、Android Auto の右上のボタンの場所（[DualGeometry.carHostButtons] だけ。v2.31）
 * @param form ハイウェイモードの区画の並べ方（[DualGeometry.carHostButtons] だけ。null なら、描く側が区画の大きさから決める）
 */
class DualFrame(
    val layout: DualLayout,
    val music: Box?,
    val highway: Box?,
    val bar: Box?,
    val divider: Box?,
    val soloMusic: Box,
    val stacked: Boolean = false,
    val info: Box? = null,
    val strip: Box? = null,
    val form: PanelForm? = null
) {
    /** 区画 [box] の上の部分のうち、右上のボタン（[strip]）と重なる高さ */
    fun stripOver(box: Box): Float = strip?.let { if (it.l < box.r && it.b > box.t) it.b - box.t else 0f } ?: 0f

    /**
     * タップの位置を、いちばん近い区画の中に寄せる（v2.28）。画面の端の余白（表示範囲の外側）を触ったときも、
     * すぐ内側のボタンを押したことにする（下のバーの下・横の余白など）
     */
    fun snapX(x: Float): Float = x.coerceIn(soloMusic.l, soloMusic.r - 1f)

    fun snapY(y: Float): Float = y.coerceIn(0f, bottom() - 1f)

    /** 描いている所の下端（下部バーの無い車の画面では、いちばん下の区画） */
    private fun bottom(): Float = bar?.b ?: maxOf(maxOf(soloMusic.b, music?.b ?: 0f), maxOf(highway?.b ?: 0f, info?.b ?: 0f))
}

/**
 * 車の画面・スマホ画面の区画割り（描画とタップ判定の両方で使う）。
 *
 * 2 画面（左右）は Spectrum : ハイウェイモード = 4 : 5。どちらも細長くならないよう、
 * Spectrum 側は区画の比率に合わせた 2 画面用の表示（曲名・アルバム名・アーティスト名を大きく）にする。
 *
 * v2.18: 2 画面（左右）の下部バー（音楽・2画面・ハイウェイ）は、ハイウェイモード側（右）の下だけに置き、
 * Spectrum 側は表示範囲の下端まで使う（利用者の指示。バーが Spectrum 側の下まで横いっぱいに伸びていて、音楽の表示が狭かった）。
 * 上下の 2 画面（縦長の画面）と、音楽だけ・ハイウェイだけの表示は、今までどおり下に横いっぱい。
 */
object DualGeometry {

    /** Spectrum の縦レイアウトが余白なく収まる「幅 ÷ 高さ」（PlayerRenderer の縦画面 240×380） */
    const val PORTRAIT_W_PER_H = 240f / 380f

    /** Spectrum の横レイアウトの「高さ ÷ 幅」（PlayerRenderer の横画面 400×214） */
    const val LANDSCAPE_H_PER_W = 214f / 400f

    /** 2 画面の左側（Spectrum）の幅の割合（Spectrum 4 : ハイウェイ 5） */
    const val SPLIT_MUSIC_FRACTION = 4f / 9f

    /** 2 画面の左側の幅の範囲（画面幅に対する割合） */
    const val SPLIT_MIN = 0.36f
    const val SPLIT_MAX = 0.50f

    /** 車の画面の下部バーの高さ（画面の 12.5%、56〜84dp、画面の 22% まで） */
    fun carBarHeight(height: Float, density: Float): Float =
        (height * 0.125f).coerceIn(56f * density, 84f * density).coerceAtMost(height * 0.22f)

    /** スマホの下部バーの高さ */
    fun phoneBarHeight(height: Float, density: Float): Float = (60f * density).coerceAtMost(height * 0.15f)

    /** 区切り線の太さ */
    fun dividerWidth(density: Float): Float = maxOf(1f, 2f * density)

    /**
     * 車の画面。
     * @param left 表示範囲の左端（Android Auto の音楽カードなどが横に並ぶと狭くなる）
     * @param right 表示範囲の右端。範囲がおかしい（幅の 30% 未満・画面外）ときは画面全体を使う
     * @param highwayTop ハイウェイモード側の上端（右上のボタンと重ならないよう、表示範囲の上端を渡す）
     * @param barVisible 下部バーを出す（v2.17 から車の画面ではいつも出す。右上のボタンが出ない車でも操作できるように）
     * @param bottom 表示範囲の下端（Android Auto が画面の下に何かを重ねる車。高さの 60% 未満・画面外なら画面の下端）
     *
     * 縦長の画面（縦型のディスプレイ。幅が高さの 0.9 倍未満）の 2 画面は、スマホの縦画面と同じく上下に分ける（v2.17）。
     * 左右の 2 画面の下部バーは、ハイウェイモード側の下だけ（Spectrum 側は [bottom] まで。v2.18）。
     */
    fun car(
        width: Float, height: Float,
        left: Float, right: Float, highwayTop: Float,
        layout: DualLayout, barVisible: Boolean, density: Float,
        bottom: Float = height
    ): DualFrame {
        val valid = left >= 0f && right <= width && right - left >= width * 0.3f
        val l = if (valid) left else 0f
        val r = if (valid) right else width
        val bot = if (bottom >= height * 0.6f && bottom <= height) bottom else height
        val barH = if (barVisible) carBarHeight(bot, density) else 0f
        val areaB = bot - barH
        if (layout == DualLayout.SPLIT && r - l < areaB * 0.9f) {
            val bar = if (barVisible) Box(l, areaB, r, bot) else null
            // 縦長: 上にハイウェイモード、下に Spectrum（横の表示）
            val w = r - l
            val musicH = (w * LANDSCAPE_H_PER_W).coerceIn(areaB * 0.30f, areaB * 0.45f)
            val div = dividerWidth(density)
            val my = areaB - musicH
            return DualFrame(
                layout,
                music = Box(l, my, r, areaB),
                highway = Box(l, highwayTop.coerceIn(0f, my * 0.25f), r, my - div),
                bar = bar,
                divider = Box(l, my - div, r, my),
                soloMusic = Box(l, 0f, r, areaB),
                stacked = true
            )
        }
        return arrange(layout, l, r, bot, barH, highwayTop.coerceIn(0f, areaB * 0.25f), density)
    }

    /** 右上のボタンのために空ける高さの上限（画面の高さに対する割合。知らせてきた値がおかしいときに、画面がつぶれないように） */
    const val HOST_STRIP_MAX = 0.4f

    /** 右上のボタンの幅の見積もりは大きめなので、これだけ掛かっていても重ならないとみなす [dp] */
    private const val STRIP_SLACK_DP = 10f

    /**
     * [carHostButtons] の 2 画面で、ハイウェイ側を「左に走行中の情報・右に施設の一覧」の 2 列（[PanelForm.WIDE]）にする幅の下限 [dp]（v2.33）。
     * ボタンの分だけ低くなるので、狭くても横に長いと判定されることがある（800×480 で下に Android Auto の列がある車）。
     * 左の欄に 200dp 取られると一覧が 250dp しか残らず、施設の名前が小さくなる
     */
    private const val HOST_SPLIT_WIDE_DP = 540f

    /** 下部バーの無い車の画面で、表示だけの情報（再生中の曲・次の施設）の段の高さ */
    fun infoHeight(height: Float, density: Float): Float =
        (height * 0.12f).coerceIn(44f * density, 64f * density).coerceAtMost(height * 0.18f)

    /**
     * 画面にさわっても届かない車の画面（v2.31。v2.33 から、スマホの設定で「右上にボタン」を選んだときだけ使う）。
     *
     * 利用者の報告「画面のボタンをタップしても、下部の 3 つのボタンと再生ボタンなどの全部が反応しない。ほかのアプリでは反応する」
     * （710×480 の描画面で、タッチを受け取る指定を入れても、タップが 1 回も届かなかった）。Android Auto は、車によっては、
     * アプリが描いた画面へのタッチをアプリに知らせない。そこで、操作は Android Auto が描く右上のボタンだけで行い
     * （DualCarScreen の StripKind.HOST）、画面には押せないボタンを描かない:
     *  - 下部バーは無し（その分、音楽もハイウェイも下端まで使う）
     *  - 右上のボタンはいつも出ているので、その場所（[DualFrame.strip]）を空ける。空けるのはボタンと重なる所だけで、音楽の区画と
     *    ハイウェイの左の欄は上端から使う（区画の中でどこを空けるかは、描く側が [DualFrame.strip] から決める）
     *  - 縦長の画面では、ボタンが横幅の大半を使うので、全部をボタンの下に置く
     *
     * @param stripW 右上のボタンの幅 [px]（表示範囲の右端から）
     * @param stripH 右上のボタンの下端 [px]（画面の上端から）
     * @param ticker 「音楽だけ」のとき、下に次の施設などの段を出す（高速道路にいる間）
     */
    fun carHostButtons(
        width: Float, height: Float,
        left: Float, right: Float,
        layout: DualLayout, density: Float,
        bottom: Float, stripW: Float, stripH: Float,
        ticker: Boolean = false
    ): DualFrame {
        val valid = left >= 0f && right <= width && right - left >= width * 0.3f
        val l = if (valid) left else 0f
        val r = if (valid) right else width
        val b = if (bottom >= height * 0.6f && bottom <= height) bottom else height
        val w = r - l
        val top = stripH.coerceIn(0f, b * HOST_STRIP_MAX)
        val strip = Box((r - stripW).coerceIn(l, r), 0f, r, top)
        val infoH = infoHeight(b, density)
        // 縦長: ボタンが横幅の大半を使うので、全部をボタンの下に
        val tall = w < b * 0.9f
        val t = if (tall) top else 0f
        // 音楽だけの画面（横長なら、右上の隅だけを空ける）
        val solo = Box(l, t, r, if (ticker) b - infoH else b)
        return when (layout) {
            DualLayout.MUSIC ->
                DualFrame(layout, solo, null, null, null, solo, info = if (ticker) Box(l, solo.b, r, b) else null, strip = strip)
            DualLayout.HIGHWAY -> {
                val form = PanelForm.choose(w, b - top, density, PanelForm.CAR_MIN_ROW_DP, false)
                if (!tall && form == PanelForm.WIDE) {
                    val hw = Box(l, wideTop(l, r, b, strip, density), r, b)
                    // 再生中の曲は、左の欄（走行中の情報）の下に、欄の幅で
                    val pad = PanelForm.pad(hw.h, density)
                    val info = Box(l + pad, b - pad - infoH, l + pad + PanelForm.infoWidth(w - 2 * pad, density), b - pad)
                    DualFrame(layout, null, hw, null, null, solo, info = info, strip = strip, form = form)
                } else {
                    // いちばん下に横いっぱい
                    val under = PanelForm.choose(w, b - infoH - top, density, PanelForm.CAR_MIN_ROW_DP, false)
                    DualFrame(
                        layout, null, Box(l, t, r, b - infoH), null, null, solo, info = Box(l, b - infoH, r, b), strip = strip,
                        form = if (under == PanelForm.WIDE) PanelForm.MEDIUM else under
                    )
                }
            }
            DualLayout.SPLIT -> {
                val div = dividerWidth(density)
                if (tall) {
                    // 上にハイウェイモード、下に Spectrum（[car] と同じ分け方）
                    val my = b - (w * LANDSCAPE_H_PER_W).coerceIn(b * 0.30f, b * 0.45f)
                    DualFrame(
                        layout,
                        music = Box(l, my, r, b), highway = Box(l, t, r, my - div), bar = null,
                        divider = Box(l, my - div, r, my), soloMusic = solo, stacked = true, strip = strip,
                        form = PanelForm.choose(w, my - div - t, density, PanelForm.CAR_MIN_ROW_DP, false)
                    )
                } else {
                    val mx = l + splitMusicWidth(w)
                    val hl = mx + div
                    val form = PanelForm.choose(r - hl, b - top, density, PanelForm.CAR_MIN_ROW_DP, false)
                        .let { if (it == PanelForm.WIDE && r - hl < HOST_SPLIT_WIDE_DP * density) PanelForm.MEDIUM else it }
                    DualFrame(
                        layout,
                        // ボタンが音楽の側まで掛かる（密度の高い小さい画面）ときは、音楽もボタンの下から
                        music = Box(l, if (strip.l < mx) top else 0f, mx, b),
                        highway = Box(hl, if (form == PanelForm.WIDE) wideTop(hl, r, b, strip, density) else 0f, r, b), bar = null,
                        divider = Box(mx, 0f, hl, b), soloMusic = solo, strip = strip, form = form
                    )
                }
            }
        }
    }

    /**
     * 横に長い並び（[PanelForm.WIDE]）にする区画の上端。左の欄（走行中の情報）は右上のボタン [strip] と重ならないので、画面の上端から使う。
     * 幅の狭い画面で左の欄まで掛かるときは、ボタンの下から
     */
    private fun wideTop(l: Float, r: Float, b: Float, strip: Box, density: Float): Float {
        val pad = PanelForm.pad(b, density)
        val infoR = l + pad + PanelForm.infoWidth(r - l - 2 * pad, density)
        return if (strip.l < infoR - STRIP_SLACK_DP * density) strip.b else 0f
    }

    /** 左右の 2 画面の、左側（Spectrum）の幅 */
    private fun splitMusicWidth(w: Float): Float = (w * SPLIT_MUSIC_FRACTION).coerceIn(w * SPLIT_MIN, w * SPLIT_MAX)

    /**
     * スマホの画面（下部バーは常に表示）。
     * 横画面は車と同じ左右の 2 画面（下部バーはハイウェイモード側の下だけ。v2.18）。
     * 縦画面の 2 画面は上にハイウェイモード、下に Spectrum（横レイアウト）、いちばん下に横いっぱいのバー。
     */
    fun phone(width: Float, height: Float, layout: DualLayout, density: Float): DualFrame {
        val barH = phoneBarHeight(height, density)
        val areaB = height - barH
        if (width >= height || layout != DualLayout.SPLIT) return arrange(layout, 0f, width, height, barH, 0f, density)
        val bar = Box(0f, areaB, width, height)
        val musicH = (width * LANDSCAPE_H_PER_W).coerceIn(areaB * 0.26f, areaB * 0.42f)
        val div = dividerWidth(density)
        val my = areaB - musicH
        return DualFrame(
            layout,
            music = Box(0f, my, width, areaB),
            highway = Box(0f, 0f, width, my - div),
            bar = bar,
            divider = Box(0f, my - div, width, my),
            soloMusic = Box(0f, 0f, width, areaB),
            stacked = true
        )
    }

    /**
     * 左右の配置（車・スマホ横画面）。
     * @param bottom 表示範囲の下端（下部バーを含む）
     * @param barH 下部バーの高さ（0 ならバーなし）
     */
    private fun arrange(layout: DualLayout, l: Float, r: Float, bottom: Float, barH: Float, hwTop: Float, density: Float): DualFrame {
        val areaB = bottom - barH
        val solo = Box(l, 0f, r, areaB)
        return when (layout) {
            DualLayout.MUSIC -> DualFrame(layout, solo, null, if (barH > 0f) Box(l, areaB, r, bottom) else null, null, solo)
            DualLayout.HIGHWAY -> DualFrame(layout, null, Box(l, hwTop, r, areaB), if (barH > 0f) Box(l, areaB, r, bottom) else null, null, solo)
            DualLayout.SPLIT -> {
                val w = r - l
                val musicW = splitMusicWidth(w)
                val div = dividerWidth(density)
                val mx = l + musicW
                // 下部バーはハイウェイモード側の下だけ。Spectrum 側（と区切り線）は下端まで（v2.18）
                DualFrame(
                    layout,
                    music = Box(l, 0f, mx, bottom),
                    highway = Box(mx + div, hwTop, r, areaB),
                    bar = if (barH > 0f) Box(mx + div, areaB, r, bottom) else null,
                    divider = Box(mx, 0f, mx + div, bottom),
                    soloMusic = solo
                )
            }
        }
    }
}
