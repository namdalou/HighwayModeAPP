package com.example.highwaymode.core.traffic

import com.example.highwaymode.core.geo.Geo

/** 交通情報の種類 */
enum class TrafficKind(val label: String) {
    /** 流れ（速度）だけの情報 */
    FLOW("流れ"),
    SLOW("混雑"),
    JAM("渋滞"),
    ACCIDENT("事故"),
    CLOSURE("通行止"),
    ROADWORK("工事"),
    LANE_CLOSED("車線規制"),
    HAZARD("障害物"),
    WEATHER("気象"),
    OTHER("規制");

    val isEvent: Boolean get() = this != FLOW && this != SLOW && this != JAM
}

/**
 * 交通情報の線が載る道路の種類（取得元が知らせるときだけ。v2.30）。
 * 高架の高速道路と、その真下・真横の一般道の線を取り違えないために、道路との照合（[TrafficMapper]）で使う。
 */
enum class RoadKind(val expressway: Boolean, val ramp: Boolean) {
    EXPRESSWAY(true, false),
    EXPRESSWAY_RAMP(true, true),
    GENERAL(false, false),
    GENERAL_RAMP(false, true)
}

/**
 * 1 件の交通情報。座標列は「その情報が当てはまる進行方向」の順。
 * @param ratio 自由流に対する速度比（1=順調, 0.2=渋滞）。不明なら null
 */
class TrafficItem(
    val lat: DoubleArray,
    val lon: DoubleArray,
    val kind: TrafficKind,
    val ratio: Double?,
    val speedKmh: Double? = null,
    val delaySec: Double? = null,
    val description: String? = null,
    /** 0〜4（4=最も深刻） */
    val severity: Int = 0,
    /** その区間が空いているときの速さ [km/h]（分かるときだけ。v2.30） */
    val freeKmh: Double? = null,
    /** 線が載る道路の種類（分かるときだけ。v2.30） */
    val road: RoadKind? = null
) {
    val length: Double by lazy {
        var s = 0.0
        for (i in 0 until lat.size - 1) s += Geo.distance(lat[i], lon[i], lat[i + 1], lon[i + 1])
        s
    }
}

/**
 * 取得した交通情報。順調な区間も情報（[TrafficKind.FLOW]・ratio 1）として [items] に入っていて、
 * 何も無い区間は「情報なし」（v2.30。「渋滞なし」と「情報が届いていない」を取り違えないように）。
 */
class TrafficData(
    val provider: String,
    val fetchedWallMs: Long,
    val items: List<TrafficItem>,
    /** 経路全体の遅れ（Google の duration − staticDuration 等）[s] */
    val totalDelaySec: Double? = null,
    /** 取得の様子（件数・失敗。開発者向け設定の「渋滞情報（確認用）」に出す。v2.23） */
    val notes: List<String> = emptyList(),
    /** 一部が取得できなかったときの説明（取得できた分は使う。v2.23） */
    val warning: String? = null
)

/** 交通情報の問い合わせ範囲（エンジンが前方経路から作る） */
class TrafficQuery(
    val lat: DoubleArray,
    val lon: DoubleArray,
    /** 各点での進行方位 [deg] */
    val bearing: DoubleArray,
    /** 各点の現在地からの道のり [m] */
    val dist: DoubleArray,
    val lengthM: Double
) {
    val isEmpty: Boolean get() = lat.size < 2
}

/** 交通情報の取得元 */
interface TrafficProvider {
    val name: String

    /** 通信して取得する（作業スレッドから呼ぶ） */
    fun fetch(q: TrafficQuery, cancel: com.example.highwaymode.core.net.CancelToken? = null): TrafficData
}
