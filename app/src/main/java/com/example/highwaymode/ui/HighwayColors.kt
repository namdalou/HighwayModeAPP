package com.example.highwaymode.ui

import android.graphics.Color

/**
 * ハイウェイモードの画面（[PanelRenderer]）の色。[DARK] はこれまでの色、[LIGHT] はライトテーマ（v2.29）の色。
 * テーマで変わるのは地・枠・文字だけ。道路の案内と同じ意味のある色（IC・SA などの緑、一般国道の青、渋滞の赤・橙、
 * 制限速度の標識など）は、どちらのテーマでも同じ（[PanelRenderer] の中の決まった色）で、その上の文字はいつも白。
 */
internal class PanelColors private constructor(
    /** 区画の地（0 = 塗らない。ライトテーマは、画面全体の 1 枚のシート（LightSheet）を持ち主が先に塗る） */
    val bg: Int,
    /** 施設の名前の段（地・枠・出口の無い IC の地）と、オービスの段 */
    val bar: Int,
    val barEdge: Int,
    val barDim: Int,
    val camBar: Int,
    val camEdge: Int,
    /** 到着予定の段（地・枠・出口の無い IC の枠） */
    val eta: Int,
    val etaEdge: Int,
    val etaEdgeDim: Int,
    /** 文字（主・控えめ・補足） */
    val text: Int,
    val textDim: Int,
    val sub: Int,
    /** 赤・黄色の文字（通行止め、データの状態・推測航法） */
    val redText: Int,
    val amberText: Int,
    /** 「この先」の帯に出す、渋滞・混雑の文字 */
    val jamText: Int,
    val slowText: Int,
    /** 道路の帯 */
    val strip: Int,
    /** ボタン（地・枠・文字）と、押せないとき */
    val btn: Int,
    val btnEdge: Int,
    val btnText: Int,
    val btnOff: Int,
    val btnOffEdge: Int,
    val btnOffText: Int,
    /** ページの数字（1/4）・「この先の施設はありません」 */
    val pageText: Int,
    /** 地図の出典（車の画面・スマホの下のボタンの右） */
    val credit: Int,
    val creditPhone: Int,
    /** 時計の板・左右の欄の区切り線 */
    val box: Int,
    val divider: Int,
    /** データの状態の帯の地 */
    val softBg: Int,
    /** 自車マーク（丸の地・輪・矢印） */
    val carFill: Int,
    val carRing: Int,
    val carArrow: Int,
    /** 出口の無い IC の、種別の札の文字 */
    val badgeDimText: Int,
    /** スマホの縦画面の下のボタンの地 */
    val phoneBtn: Int,
    /** 白い文字を載せる黄色の札（GPS 待ち・推測航法） */
    val amberChip: Int,
    /** 全面の案内（権限が無いときなど）の地 */
    val overlay: Int
) {
    companion object {
        val DARK = PanelColors(
            bg = 0xFF0A0C10.toInt(),
            bar = 0xFF2B313C.toInt(),
            barEdge = 0xFF3D4552.toInt(),
            barDim = 0xFF1C2028.toInt(),
            camBar = 0xFF3A2224.toInt(),
            camEdge = 0xFF6D2E31.toInt(),
            eta = 0xFF000000.toInt(),
            etaEdge = 0xFF9AA4B2.toInt(),
            etaEdgeDim = 0xFF59616C.toInt(),
            text = Color.WHITE,
            textDim = 0xFF9AA3AE.toInt(),
            sub = 0xFFA7B0BD.toInt(),
            redText = 0xFFE53935.toInt(),
            amberText = 0xFFFFB300.toInt(),
            jamText = 0xFFFF6B66.toInt(),
            slowText = 0xFFFFA94D.toInt(),
            strip = 0xFF7D8590.toInt(),
            btn = 0xFF1A212B.toInt(),
            btnEdge = 0xFF35404E.toInt(),
            btnText = 0xFFDDE5EE.toInt(),
            btnOff = 0xFF12161C.toInt(),
            btnOffEdge = 0xFF222831.toInt(),
            btnOffText = 0xFF6B7480.toInt(),
            pageText = 0xFF8A94A1.toInt(),
            credit = 0xFF5F6873.toInt(),
            creditPhone = 0xFF7D8590.toInt(),
            box = 0xFF1A1E25.toInt(),
            divider = 0xFF1F252E.toInt(),
            softBg = 0xFF2A2410.toInt(),
            carFill = 0xFF2A2F37.toInt(),
            carRing = 0xFFCFD6DE.toInt(),
            carArrow = 0xFF1E88E5.toInt(),
            badgeDimText = 0xFFD0D5DB.toInt(),
            phoneBtn = 0xFF232830.toInt(),
            amberChip = 0xFFFFB300.toInt(),
            overlay = 0xE6000000.toInt()
        )
        val LIGHT = PanelColors(
            bg = 0,
            bar = 0xFFFFFFFF.toInt(),
            barEdge = 0xFFC3CDDD.toInt(),
            barDim = 0xFFECEFF6.toInt(),
            camBar = 0xFFFFE9EA.toInt(),
            camEdge = 0xFFE9A9AE.toInt(),
            eta = 0xFFF1F6FE.toInt(),
            etaEdge = 0xFFA3B2C8.toInt(),
            etaEdgeDim = 0xFFC9D2E0.toInt(),
            text = 0xFF182034.toInt(),
            textDim = 0xFF67738A.toInt(),
            sub = 0xFF46526A.toInt(),
            redText = 0xFFC62828.toInt(),
            amberText = 0xFF8A5A00.toInt(),
            jamText = 0xFFC62828.toInt(),
            slowText = 0xFFA85200.toInt(),
            strip = 0xFF93A0B4.toInt(),
            btn = 0xFFFFFFFF.toInt(),
            btnEdge = 0xFFC0CBDB.toInt(),
            btnText = 0xFF26324A.toInt(),
            btnOff = 0xFFF3F5FA.toInt(),
            btnOffEdge = 0xFFDCE2EC.toInt(),
            btnOffText = 0xFF8792A6.toInt(),
            pageText = 0xFF5F6B82.toInt(),
            credit = 0xFF69758C.toInt(),
            creditPhone = 0xFF69758C.toInt(),
            box = 0xFFFFFFFF.toInt(),
            divider = 0xFFCDD6E4.toInt(),
            softBg = 0xFFFFF1CC.toInt(),
            carFill = 0xFFFFFFFF.toInt(),
            carRing = 0xFF55637C.toInt(),
            carArrow = 0xFF1A73D9.toInt(),
            badgeDimText = Color.WHITE,
            phoneBtn = 0xFFFFFFFF.toInt(),
            amberChip = 0xFFC07200.toInt(),
            overlay = 0xF2FFFFFF.toInt()
        )
    }
}

/** 下の切替バー（ModeBarRenderer）の色。[DARK] はこれまでの色、[LIGHT] はライトテーマ（v2.29）の色 */
internal class BarColors private constructor(
    /** バーの地（0 = 塗らない。[PanelColors.bg] と同じ理由） */
    val bg: Int,
    val edge: Int,
    val seg: Int,
    val segEdge: Int,
    /** 選んでいるボタン・再生ボタンの地（左 → 右。同じ色なら 1 色）と、その上の文字・絵 */
    val sel: Int,
    val selEnd: Int,
    val selText: Int,
    val text: Int,
    val sub: Int,
    /** 曲名 */
    val title: Int,
    val jamText: Int,
    /** ジャケットが無いときの板と ♪ */
    val artBox: Int,
    val artNote: Int
) {
    companion object {
        val DARK = BarColors(
            bg = Color.rgb(7, 13, 19),
            edge = Color.rgb(30, 46, 60),
            seg = Color.rgb(19, 30, 41),
            segEdge = Color.rgb(40, 58, 74),
            sel = Color.rgb(40, 190, 245),
            selEnd = Color.rgb(40, 190, 245),
            selText = Color.rgb(3, 26, 40),
            text = Color.rgb(212, 226, 236),
            sub = Color.rgb(128, 150, 166),
            title = Color.WHITE,
            jamText = Color.rgb(255, 120, 110),
            artBox = Color.rgb(20, 40, 55),
            artNote = Color.rgb(110, 140, 160)
        )
        val LIGHT = BarColors(
            bg = 0,
            edge = Color.rgb(205, 214, 228),
            seg = Color.WHITE,
            segEdge = Color.rgb(192, 203, 219),
            sel = Color.rgb(255, 160, 200),
            selEnd = Color.rgb(112, 200, 255),
            selText = Color.rgb(20, 30, 56),
            text = Color.rgb(38, 50, 74),
            sub = Color.rgb(84, 98, 124),
            title = Color.rgb(24, 32, 52),
            jamText = Color.rgb(198, 40, 40),
            artBox = Color.rgb(226, 232, 244),
            artNote = Color.rgb(130, 146, 174)
        )
    }
}
