package com.example.highwaymode.core.facility

/** 施設種別（表示バッジ） */
enum class FacilityType(val badge: String, val label: String) {
    IC("IC", "インターチェンジ"),
    SIC("SIC", "スマートIC"),
    JCT("JCT", "ジャンクション"),
    SA("SA", "サービスエリア"),
    PA("PA", "パーキングエリア"),
    TB("TB", "本線料金所"),
    CAMERA("オービス", "速度取締機（オービス）"),
    /** 本線から直接入れる道の駅、バイパス沿いの道の駅（v2.24。SA・PA と見分ける） */
    MICHINOEKI("道の駅", "道の駅");

    val isRestArea: Boolean get() = this == SA || this == PA || this == MICHINOEKI
    val isExit: Boolean get() = this == IC || this == SIC
}

/** SA/PA 等の設備アイコン */
enum class Amenity(val label: String, val order: Int) {
    GAS("ガソリンスタンド", 0),
    EV("EV充電", 1),
    RESTAURANT("レストラン", 2),
    SNACK("軽食・フードコート", 3),
    CONVENIENCE("コンビニ", 4),
    SHOP("ショッピング", 5),
    TOILET("トイレ", 6),
    INFO("インフォメーション", 7),
    SHOWER("シャワー", 8),
    HOTEL("宿泊施設", 9),
    DOG_RUN("ドッグラン", 10),
    ATM("ATM", 11);
}

/** 施設内の個別 POI */
class PoiInfo(
    val amenity: Amenity,
    val name: String?,
    val brand: String?,
    val openingHours: String?
) {
    fun describe(): String {
        val sb = StringBuilder(amenity.label)
        val n = listOfNotNull(brand, name).distinct().joinToString(" ")
        if (n.isNotEmpty()) sb.append("：").append(n)
        if (!openingHours.isNullOrBlank()) sb.append("（").append(openingHours).append("）")
        return sb.toString()
    }
}

/**
 * IC / JCT / SA / PA / スマートIC / 本線料金所。
 * id はデータ上で一意（同名でも上下線で別オブジェクト）。
 */
class Facility(
    val id: String,
    val type: FacilityType,
    /** 「辰野」「岡谷」など種別サフィックスを除いた名称 */
    val baseName: String,
    /** OSM 上の元の名称 */
    val rawName: String,
    val lat: Double,
    val lon: Double,
    /** ETC 専用（スマート IC、現金不可の料金所） */
    var etcOnly: Boolean,
    /** ETC 専用と判定した根拠 */
    var etcReason: String?,
    /** 出口番号（ref タグ） */
    val exitRef: String?,
    /** 案内方面（destination タグ） */
    var destination: String?
) {
    val amenities: MutableSet<Amenity> = java.util.EnumSet.noneOf(Amenity::class.java)
    val pois: MutableList<PoiInfo> = ArrayList()
    /** 上下線の注記（OSM 名称に含まれる「上り」「下り」等） */
    var directionNote: String? = null
    /** 種別を名称でなくネットワーク形状から推定した場合 true */
    var typeInferred: Boolean = false
    /** オービス: 取締速度・種類（OSM の maxspeed / camera:type 等） */
    var maxspeedKmh: Int? = null
    var cameraType: String? = null
    /** オービス: 半固定式（可搬式の機械を、ときどき置く場所）か（v2.30） */
    var semiFixed: Boolean = false
    /** オービス: 位置の誤差の目安（m）。キロポストから計算した、おおよその位置のときだけ（v2.30） */
    var positionErrorM: Int? = null
    /** オービス: あると確かめられた、いちばん新しい情報の年月（YYYY-MM。v2.30） */
    var checkedYm: String? = null
    /** オービス: OpenStreetMap ではなく、地図データの作成で補った一覧から入れたもの（v2.30） */
    var supplemented: Boolean = false
    /** 利用者が登録したデータ */
    var userDefined: Boolean = false
    /**
     * この進行方向には出口が無い IC（反対車線にだけ出口がある、いわゆるハーフ IC）。
     * 一覧で飛ばすと「IC があるのに表示されない」ことになるため、「出口なし」として並べる。
     */
    var noExit: Boolean = false
    /** 名称の無い分岐に、行き先（道路名・方面）を名前として付けた（「国道23号方面」と表示する） */
    var nameIsDestination: Boolean = false
    /** 休憩施設の名前に種別を付けない（「亀山トラックステーション」「うずまちテラス」。v2.24） */
    var plainName: Boolean = false

    /** 同じ休憩施設かどうかを比べるための名前（書き方の違い「ヶ」「ケ」・空白などをそろえたもの。v2.24） */
    val restKey: String by lazy(LazyThreadSafetyMode.PUBLICATION) { FacilityNameParser.restKey(baseName) }

    val displayName: String
        get() = when {
            type == FacilityType.TB -> if (baseName.isEmpty()) "本線料金所" else "${baseName}料金所"
            type == FacilityType.CAMERA -> baseName
            nameIsDestination -> "${baseName}方面"
            // 名前のわからない出口（「出口」「出口3」）は「出口IC」としない
            type.isExit && baseName.startsWith("出口") -> baseName
            // 「道の駅○○」（v2.24: IC・SA・PA も）、「○○ハイウェイオアシス」は種別を付けない
            baseName.startsWith("道の駅") -> baseName
            type.isRestArea && (plainName || baseName.endsWith("オアシス")) -> baseName
            type == FacilityType.SIC -> "${baseName}スマートIC"
            else -> baseName + type.badge
        }

    /** 一覧に出す名前（種別のバッジと並べるので種別は付けない。行き先の名前は「○○方面」） */
    val listName: String
        get() = when {
            nameIsDestination -> "${baseName}方面"
            // バッジが「道の駅」なので、名前の「道の駅」は省く
            type == FacilityType.MICHINOEKI -> baseName.removePrefix("道の駅").trim().ifEmpty { baseName }
            // バッジが「オービス」なので「固定式オービス」「半固定式オービス」は「固定式」「半固定式」に
            type == FacilityType.CAMERA -> baseName.removeSuffix("オービス").trim().ifEmpty { baseName }
            else -> baseName
        }

    fun sortedAmenities(): List<Amenity> = amenities.sortedBy { it.order }

    /**
     * 利用者が登録したオービスに、地図データの同じオービス [known] の取締速度・種類を足した写し（v2.30。位置は登録した方）。
     * 道路グラフの施設は経路ごとに使い回すので、元のものは変えない
     */
    fun withCameraInfo(known: Facility): Facility {
        val f = Facility(id, type, baseName, rawName, lat, lon, etcOnly, etcReason, exitRef, destination)
        f.maxspeedKmh = maxspeedKmh ?: known.maxspeedKmh
        f.cameraType = cameraType ?: known.cameraType
        f.semiFixed = semiFixed || known.semiFixed
        f.userDefined = userDefined
        return f
    }

    fun mergeFrom(other: Facility) {
        amenities.addAll(other.amenities)
        for (p in other.pois) if (pois.none { it.amenity == p.amenity && it.name == p.name && it.brand == p.brand }) pois.add(p)
        if (other.etcOnly && !etcOnly) {
            etcOnly = true
            etcReason = other.etcReason
        }
        if (destination == null) destination = other.destination
        if (directionNote == null) directionNote = other.directionNote
    }
}

/** 有向エッジ上の施設位置 */
class FacilityAnchor(val facility: Facility, val edgeId: Int, val offset: Double)
