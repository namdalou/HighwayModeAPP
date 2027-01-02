package com.example.highwaymode.core.engine

import com.example.highwaymode.core.facility.Amenity
import com.example.highwaymode.core.facility.FacilityType
import com.example.highwaymode.core.facility.PoiInfo
import com.example.highwaymode.core.traffic.TrafficKind
import com.example.highwaymode.core.vehicle.TollCardState

enum class EngineStatus {
    /** GPS 測位待ち */
    WAITING_GPS,
    /** 周辺の高速道路データを取得中 */
    LOADING_MAP,
    /** 高速道路の外（一般道・SA/PA の駐車場など） */
    OFF_HIGHWAY,
    /** 高速道路走行中 */
    ON_HIGHWAY,
    /** SA/PA で停車中（直前の前方施設と、出発した場合の到着予定を表示） */
    REST_STOP,
    /** 利用者が「一般道走行中」を指定 */
    GENERAL_ROAD_MODE
}

/** 画面に表示する前方施設 1 件 */
class FacilityView(
    val id: String,
    val type: FacilityType,
    val name: String,
    val displayName: String,
    /** 道のり [m] */
    val distanceM: Double,
    /** 表示用到着予定時刻（分単位丸め済み）[epoch ms] */
    val etaEpochMs: Long,
    /** 到着までの予測秒数 */
    val travelSec: Double,
    val amenities: List<Amenity>,
    val etcOnly: Boolean,
    val etcReason: String?,
    val pois: List<PoiInfo>,
    val lat: Double,
    val lon: Double,
    val exitRef: String?,
    val destination: String?,
    val directionNote: String?,
    val typeInferred: Boolean,
    /** 手前の区間の流れ（自由流所要時間/予測所要時間, 1=順調） */
    val flowBefore: Double,
    /** 手前の区間（1 つ前の施設から）にある渋滞の長さ [m]（交通情報による。v2.23 から混雑は [slowBeforeM]） */
    val jamBeforeM: Double = 0.0,
    /** 手前の区間の事故・通行止め・工事など（「事故」「通行止」…） */
    val trafficNote: String? = null,
    /** 手前に通行止めがある（到着予定は参考値） */
    val closedBefore: Boolean = false,
    /** オービス: 取締速度 */
    val maxspeedKmh: Int? = null,
    val cameraType: String? = null,
    val userDefined: Boolean = false,
    /** この進行方向には出口が無い IC（ハーフ IC）。「出口なし」と表示する */
    val noExit: Boolean = false,
    /** 手前の渋滞の先頭（解消地点）までの道のり [m]（渋滞の中にいるときなど、無ければ null） */
    val jamEndM: Double? = null,
    /** カーナビの案内で、ここで降りる IC */
    val navExit: Boolean = false,
    /** カーナビの案内（「ここで降ります」「→ 東名高速道路 東京方面」など。無ければ null） */
    val navNote: String? = null,
    /** 手前の区間にある混雑（渋滞ほどではない遅い区間）の長さ [m]（v2.23） */
    val slowBeforeM: Double = 0.0,
    /** オービス: 半固定式（可搬式の機械を、ときどき置く場所。v2.30） */
    val semiFixed: Boolean = false,
    /**
     * オービス: 位置の誤差の目安 [m]（v2.30）。キロポストから計算した、おおよその位置のときだけ。
     * 計算上の位置を過ぎても、この長さだけ走るまでは [distanceM] 0 で残る（実際の機械が少し先にあるかもしれないため）
     */
    val positionErrorM: Int? = null,
    /** オービス: あると確かめられた、いちばん新しい情報の年月（YYYY-MM。v2.30） */
    val checkedYm: String? = null,
    /** オービス: OpenStreetMap ではなく、公開された情報から補ったもの（v2.30） */
    val supplemented: Boolean = false
) {
    /** おおよその位置のオービスで、機械があるかもしれない範囲に入っている（v2.30） */
    val aroundHere: Boolean get() = positionErrorM != null && distanceM <= positionErrorM

    /** 距離・到着予定だけを替えた写し */
    fun at(distanceM: Double, etaEpochMs: Long, travelSec: Double) = FacilityView(
        id, type, name, displayName, distanceM, etaEpochMs, travelSec, amenities, etcOnly, etcReason, pois, lat, lon,
        exitRef, destination, directionNote, typeInferred, flowBefore, jamBeforeM, trafficNote, closedBefore,
        maxspeedKmh, cameraType, userDefined, noExit, jamEndM, navExit, navNote, slowBeforeM,
        semiFixed, positionErrorM, checkedYm, supplemented
    )
}

/** カーナビ（Google マップ）の案内との連携の状態 */
class NavView(
    /** ナビアプリの名前 */
    val source: String,
    /** 次の案内の文（通知の文字） */
    val text: String,
    /** 案内地点までの距離 [m]（分からなければ null） */
    val distanceM: Double?,
    /** 降りる IC の名前と道のり [m] */
    val exitName: String?,
    val exitDistanceM: Double?,
    /** 乗り換え先（例「東名高速道路 東京方面」） */
    val transferText: String?,
    /** 案内と前方経路が合った */
    val matched: Boolean
)

/** 交通情報の状態 */
class TrafficView(
    /** 取得元（HERE / TomTom / Google） */
    val provider: String?,
    /** 取得時刻 [epoch ms] */
    val fetchedWallMs: Long?,
    /** 状態メッセージ（未設定・失敗など） */
    val message: String?,
    /** 次の渋滞までの距離 [m] と長さ [m]、見込みの遅れ [s] */
    val nextJamDistanceM: Double?,
    val nextJamLengthM: Double?,
    val nextJamDelaySec: Double?,
    /** 前方の出来事（距離 [m], 種類, 説明） */
    val events: List<Triple<Double, TrafficKind, String?>>,
    /** 交通情報を考慮した場合の、考慮しない場合からの遅れ（経路全体）[s] */
    val routeDelaySec: Double?,
    /** 次の渋滞が 伸びている (+1) / 縮んでいる (-1) / 変わらない・不明 (0) */
    val nextJamTrend: Int = 0,
    /** 次の渋滞が「混雑」だけ（渋滞ほど遅くない区間だけ。表示を「混雑」にする。v2.23） */
    val nextJamSlowOnly: Boolean = false,
    /** 取得・照合の様子と前方の渋滞の一覧（開発者向け設定の「渋滞情報（確認用）」。v2.23） */
    val diag: List<String> = emptyList(),
    /**
     * 前方のどこまで、いまの渋滞情報があるか [m]（v2.30）。0 = この先の道路の情報が届いていない、null = まだ分からない。
     * 「渋滞なし」と出すのは、この範囲だけ（v2.29 までは、情報が空でも「渋滞なし」と出していた）
     */
    val coveredAheadM: Double? = null
)

/** 車両の状態（Android Auto 接続時） */
class VehicleView(
    val connected: Boolean,
    val model: String?,
    val speedSignal: Boolean,
    val tollCard: TollCardState,
    val rangeRemainingM: Double?,
    val fuelPercent: Double?,
    val energyLow: Boolean?,
    /** 給油の目安（例: 「次の◯◯SAで給油を」） */
    val fuelAdvice: String?,
    /** 0=情報, 1=注意, 2=警告 */
    val fuelAdviceLevel: Int,
    val vehicleGyro: Boolean
)

class HighwaySnapshot(
    val status: EngineStatus,
    val wallTimeMs: Long,
    val roadName: String?,
    val roadRef: String?,
    val onLink: Boolean,
    /** 例: 「南行き・岡谷JCT方面」 */
    val directionText: String?,
    /** 例: 「12km先 岡谷JCTから 中央自動車道」 */
    val nextRoadText: String?,
    val speedKmh: Double?,
    val limitKmh: Int?,
    val limitTagged: Boolean,
    val headingDeg: Double?,
    val headingSigmaDeg: Double?,
    val headingSource: String,
    /** 推測航法中（入ってから 1 秒以上続いているとき。v2.24） */
    val deadReckoning: Boolean,
    val gpsAccuracyM: Double?,
    /** 最後の良い測位が届いてからの時間 [s]（v2.24 から、受信機が測った時刻ではなく届いた時刻で数える） */
    val gpsAgeSec: Double?,
    val matchConfidence: Double,
    val facilities: List<FacilityView>,
    val compassCalibrated: Boolean,
    val compassOffsetDeg: Double?,
    val inertialReady: Boolean,
    val gyroBiasDegPerSec: Double,
    /** 現在の制限速度帯で学習した速度比 */
    val driverRatio: Double?,
    /** 直近の流れ（1=順調） */
    val trafficRatio: Double?,
    val lat: Double?,
    val lon: Double?,
    val dataMessage: String?,
    val routeLengthM: Double,
    val routeTruncated: Boolean,
    /** 前方のオービス（近い順, 30km 以内） */
    val cameras: List<FacilityView> = emptyList(),
    val traffic: TrafficView? = null,
    val vehicle: VehicleView? = null,
    /** 車速の取得元（「車速信号」「GPS」「推定」） */
    val speedSource: String = "GPS",
    /** 一般道のバイパスを走行中（信号・歩行者がありうる） */
    val generalRoad: Boolean = false,
    /** カーナビの案内との連携（ナビ中でなければ null） */
    val nav: NavView? = null,
    /** 最後の良い測位が車の GPS（Android Auto）のもの（v2.24） */
    val gpsFromVehicle: Boolean = false
) {
    companion object {
        fun initial(wallMs: Long) = HighwaySnapshot(
            EngineStatus.WAITING_GPS, wallMs, null, null, false, null, null, null, null, false,
            null, null, "-", false, null, null, 0.0, emptyList(), false, null, false, 0.0,
            null, null, null, null, null, 0.0, false
        )
    }
}
