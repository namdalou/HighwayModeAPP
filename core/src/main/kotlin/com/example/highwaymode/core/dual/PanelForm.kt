package com.example.highwaymode.core.dual

/**
 * ハイウェイモードの画面（1 つの区画）の並べ方。区画の大きさから [choose] で決める（描くのは PanelRenderer）。
 */
enum class PanelForm {
    /** 縦長: 見出し → ページ送り → 施設の一覧 → 現在地 → 制限速度・車速・状態（スマホの縦画面など） */
    PORTRAIT,

    /** 大きな行: ページ送り → 施設の一覧（大きい文字） → 路線・制限速度・車速の 1 段（2 画面の右側など） */
    MEDIUM,

    /** 横に長い: 左に走行中の情報、右（運転席側）に施設の一覧（ハイウェイだけの表示など） */
    WIDE;

    companion object {
        /** これより横に長い区画は、左に走行中の情報・右に施設の一覧の 2 列にする（幅 ÷ 高さ） */
        const val WIDE_ASPECT = 1.75f

        // ---- 縦長の並びの、施設の一覧のほかの段の高さ [dp]（PanelRenderer と共用）
        const val PORTRAIT_PAD_DP = 8f
        /** 見出し（路線・方面）: 区画の高さに対する割合と範囲 */
        const val PORTRAIT_HEADER_K = 0.115f
        const val PORTRAIT_HEADER_MIN_DP = 56f
        const val PORTRAIT_HEADER_MAX_DP = 96f
        /** ページ送り［︿ この先］と、一覧との間 */
        const val PORTRAIT_PAGE_BAR_DP = 42f
        const val PORTRAIT_PAGE_GAP_DP = 6f
        /** 現在地（自車マークと路線） */
        const val PORTRAIT_MARKER_DP = 40f
        /** 制限速度・車速・状態 */
        const val PORTRAIT_STATUS_DP = 52f
        /** 下のボタン（スマホだけ） */
        const val PORTRAIT_BUTTONS_DP = 50f
        /** 地図の出典（車だけ。スマホは下のボタンの段に出す） */
        const val PORTRAIT_ATTRIBUTION_DP = 10f

        /**
         * 縦長の並びを使う、施設 1 行の高さの下限 [dp]（v2.28）。1 行がこれより低くなる区画では [MEDIUM] にする。
         * 車の画面は離れて見るので大きく（縦長の並びで 110dp の行の施設名は約 31dp。[MEDIUM] の 84dp の行の約 34dp と同じくらい）。
         * スマホは手元で見るので、ふつうの縦画面の 2 画面（行の高さ 55〜90dp）は今までどおりにし、
         * 縦に短いスマホ（行の高さ 25〜43dp）だけ [MEDIUM] にする
         */
        const val CAR_MIN_ROW_DP = 110f
        const val PHONE_MIN_ROW_DP = 44f

        // ---- 横長の並び（[MEDIUM]・[WIDE]）の、施設の一覧のほかの段の高さ（PanelRenderer と共用）
        /** ページ送りの帯［︿ この先］と、一覧との間 [dp] */
        const val PAGE_GAP_DP = 5f

        /**
         * 横長の並びで、ページ送りの帯［︿ この先］をいつも出しておく、施設 1 行の高さの下限 [dp]（v2.33。車の画面だけ）。
         * 帯を出すと 1 行がこれより低くなる区画では、現在地のページの帯をやめて、［︿］だけの小さなボタンにする（[smallPager]）
         */
        const val CAR_PAGER_ROW_DP = 82f

        /**
         * 区画の大きさから並べ方を決める。
         *
         * v2.27 までは「縦が横より長ければ縦長」だけで決めていた。800×480 で右に Android Auto の列がある車では、
         * 2 画面の右側が 377×389 画素（335×346dp）と、ほんの少し縦に長いだけで縦長の並びになり、
         * 見出し・状態などの段（高さはほぼ決まっている）を引くと施設の 1 行が 40 画素しか残らなかった（利用者の報告）。
         *
         * @param minRowDp 縦長の並びを使う、施設 1 行の高さの下限（[CAR_MIN_ROW_DP]・[PHONE_MIN_ROW_DP]）
         * @param buttons 下のボタンを出す（スマホの縦画面）
         */
        fun choose(w: Float, h: Float, density: Float, minRowDp: Float, buttons: Boolean): PanelForm = when {
            w >= h * WIDE_ASPECT -> WIDE
            w > h -> MEDIUM
            // 注意の帯（オービスなど）は数えない: 帯が出たり消えたりするたびに並べ方が入れ替わらないように
            portraitRowDp(h / density, buttons) < minRowDp -> MEDIUM
            else -> PORTRAIT
        }

        /** 横長の並び（[WIDE]・[MEDIUM]）の、区画の内側の余白 [px] */
        fun pad(h: Float, density: Float): Float = (h * 0.014f).coerceIn(4f * density, 8f * density)

        /** いちばん下の段（現在地・路線・制限速度・車速）の高さ [px]。[WIDE] は速度を左の欄に出すので低い。@param h 余白を除いた区画の高さ */
        fun bottomRow(h: Float, density: Float, form: PanelForm): Float = when (form) {
            MEDIUM -> (h * 0.13f).coerceIn(30f * density, 50f * density)
            WIDE -> (h * 0.10f).coerceIn(24f * density, 40f * density)
            PORTRAIT -> 0f
        }

        /** 横長の並びの、ページ送りの帯［︿ この先］の高さ [px]。@param h 余白を除いた区画の高さ */
        fun pageBar(h: Float, density: Float): Float = (h * 0.10f).coerceIn(30f * density, 46f * density)

        /**
         * 横長の並びの、施設 1 行の高さ [px]（3 件・注意の帯なし）
         * @param h 余白を除いた区画の高さ
         * @param bar ページ送りの帯を出す
         */
        fun rowHeight(h: Float, density: Float, form: PanelForm, bar: Boolean): Float =
            (h - bottomRow(h, density, form) - (if (bar) pageBar(h, density) + PAGE_GAP_DP * density else 0f)) / 3f

        /**
         * 現在地のページで、ページ送りの帯［︿ この先］の代わりに、［︿］だけの小さなボタンを使うか（v2.33）。
         *
         * 利用者の報告「2 画面のとき、ハイウェイ側の表示が小さい」。800×480 で下に Android Auto の列がある車では、下のバーの上に
         * 319 画素しか残らず、ページ送りの帯（37 画素）まで引くと 1 行が 77 画素（73dp）だった。帯をやめると 90 画素（85dp）で、
         * v2.28 で「見やすくなった」と言われた車（710×480。84dp）と同じ大きさになる。
         * 区画の高さだけで決める（注意の帯などは数えない）ので、走っている間に入れ替わらない。[WIDE] でも [MEDIUM] の行の高さで決める:
         * 同じ画面の「2 画面」と「ハイウェイだけ」で同じ形になるように（ハイウェイだけの方が、行が低くならないように）
         *
         * @param h 余白を除いた区画の高さ（横長の並び）
         * @param minRowDp 帯を出しておく、施設 1 行の高さの下限（[CAR_PAGER_ROW_DP]。0 なら、いつも帯を出す）
         */
        fun smallPager(h: Float, density: Float, minRowDp: Float): Boolean =
            minRowDp > 0f && rowHeight(h, density, MEDIUM, bar = true) < minRowDp * density

        /** [WIDE] の左の欄（走行中の情報）の幅 [px]。@param w 余白を除いた区画の幅 */
        fun infoWidth(w: Float, density: Float): Float = (w * 0.37f).coerceIn(200f * density, 420f * density)

        /** 縦長の並びにしたときの、施設 1 行の高さ [dp]（3 件・注意の帯なし） */
        fun portraitRowDp(hDp: Float, buttons: Boolean): Float {
            val inner = hDp - 2 * PORTRAIT_PAD_DP
            val header = (inner * PORTRAIT_HEADER_K).coerceIn(PORTRAIT_HEADER_MIN_DP, PORTRAIT_HEADER_MAX_DP)
            val below = if (buttons) PORTRAIT_BUTTONS_DP + PORTRAIT_PAD_DP else PORTRAIT_ATTRIBUTION_DP
            val list = inner - header - PORTRAIT_PAD_DP - PORTRAIT_PAGE_BAR_DP - PORTRAIT_PAGE_GAP_DP -
                PORTRAIT_MARKER_DP - PORTRAIT_PAD_DP - PORTRAIT_STATUS_DP - below
            return list / 3f
        }
    }
}
