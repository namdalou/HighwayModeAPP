package com.example.highwaymode.core.facility

import com.example.highwaymode.core.camera.CameraCatalog
import com.example.highwaymode.core.camera.CameraTags
import com.example.highwaymode.core.geo.Geo
import com.example.highwaymode.core.graph.Edge
import com.example.highwaymode.core.graph.EdgeProjection
import com.example.highwaymode.core.graph.FacilityRefName
import com.example.highwaymode.core.graph.RestAreaRef
import com.example.highwaymode.core.graph.RoadAttr
import com.example.highwaymode.core.graph.RoadGraph
import com.example.highwaymode.core.osm.OsmArea
import com.example.highwaymode.core.osm.OsmDataSet
import com.example.highwaymode.core.osm.OsmNode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * OSM データから IC / JCT / SA / PA / スマート IC / 本線料金所 / オービスを抽出し、
 * 道路グラフの有向エッジ上に位置づける（＝どの進行方向から利用できるかを確定する）。
 *
 * 主な判定:
 *  - motorway_junction（出口分岐点）はその車線（片方向エッジ）上にのみ存在するため、進行方向別に正しく付く。
 *  - 名称にサフィックスが無い場合は、出口ランプを辿って「別路線に合流→JCT」「SA/PA 区域に入る→SA/PA」
 *    「高速道路網の外へ出る→IC」と推定する。同じ本線へ戻るだけのランプ（SA・PA の出入口、並行する車線）は
 *    JCT とみなさない（v2.24）。名称が無い分岐は、反対車線などの同じ種類の分岐の名前・案内方面・ランプ名で補う。
 *  - motorway_junction が登録されていない出口（片方向だけ登録されている IC 等）も、
 *    本線からランプが分かれる地点を「推定出口」として拾う。
 *  - 区域（highway=services / rest_area）は、名前で SA・PA / 道の駅 / そのほか / 名前なし に分ける（v2.24）。
 *    SA・PA は (1) その車線から分かれるランプが区域に入る (2) 区域が本線のすぐ左側にある (3) 区域が本線にかかっている
 *    のどれかで、その方向の施設とする（集約型 SA も両方向に出る）。道の駅・そのほかの区域は、ランプがその区域で終わる
 *    （本線から直接入れる）ときと、バイパス（一般道）のすぐ左側にあるときだけ。名前の無い区域・SA の中の店などは、
 *    近くの SA・PA の一部として扱い、別の施設としては出さない。
 *  - ETC 専用: スマート IC、名称の「ETC専用」、出口ランプ上の料金所の payment:cash=no 等。
 *  - オービス: 地図データの作成で決めた車の進む方位（v2.30）の、いちばん近い車線に付ける。方位が無ければ、
 *    道路上のノードはその車線（direction=forward/backward も考慮）、道路外はその左側の車線。
 */
object FacilityExtractor {

    class Params(
        val areaSearchRadius: Double = 330.0,
        val linkSearchMaxDist: Double = 4500.0,
        val poiAreaRadius: Double = 260.0,
        val areaNearLinkDist: Double = 140.0,
        /** 既存の出口から この距離以内のランプ分岐は推定出口にしない */
        val inferredMergeDist: Double = 260.0,
        /** 道路外にあるオービスを道路に付ける最大距離 */
        val cameraRadius: Double = 40.0,
        val userCameraRadius: Double = 80.0,
        /** IC の地点が出口か入口かを、この距離以内の分岐・合流で決める（v2.17） */
        val rampNearDist: Double = 60.0,
        /** 入口側の地点と同じ IC の出口を、同じ車線の前後この距離まで探す（v2.17。前方経路の重複の判定と同じ 3km） */
        val entrancePairDist: Double = 3000.0,
        /** 名前の無い区域・SA の中の店などを、この距離以内の SA・PA の一部とみなす（v2.24） */
        val aliasDist: Double = 600.0,
        /** ランプが同じ本線へ戻るかを、分岐から本線を前へこの距離までたどって調べる（v2.24） */
        val rejoinSearchDist: Double = 4500.0
    )

    private class Occ(val edge: Int, val index: Int)

    /** 区域の種類（v2.24） */
    private enum class AreaKind {
        /** 名前が「○○SA」「○○PA」「○○ハイウェイオアシス」 */
        SAPA,
        /** 名前が「道の駅○○」 */
        MICHI,
        /** そのほかの名前（「亀山トラックステーション」「コインパーキング」など） */
        OTHER,
        /** 名前なし */
        UNNAMED
    }

    private const val TOUCH_NEAR = 1
    private const val TOUCH_PASS = 2
    private const val TOUCH_ENTER = 3

    private class AreaInfo(val area: OsmArea, val kind: AreaKind, val facility: Facility) {
        /** 中心から外周までの最大距離（上限 450m）と、上限なしの値 */
        val extent: Double = areaExtent(area)
        val radius: Double = areaRadius(area)
        val nameKey: String = FacilityNameParser.restKey(facility.baseName)
        /** 近くの SA・PA の一部（名前の無い駐車場・SA の中の店など）。その SA・PA として扱う */
        var aliasOf: AreaInfo? = null
        /** 名前の無い区域を、近くの分岐の SA・PA（区域に名前の無いもの）として扱う */
        var aliasFacility: Facility? = null
        /** 道路に付いた */
        var anchored = false
        /** 分岐（「○○SA」）の施設と結び付いた */
        var linked = false
        /** 近くのほかの区域（ランプの行き止まりがどちらの区域のものかを決めるのに使う） */
        var neighbors: List<AreaInfo> = emptyList()

        /** 出口の行き先・施設として使う区域（別名なら元の SA・PA。名前の無い区域は null） */
        fun resolved(): AreaInfo? = aliasOf ?: if (kind == AreaKind.UNNAMED) null else this

        /** 片方の車線だけの施設（名前に「上り」「下り」などが付く・同じ名前の区域が反対側にもある） */
        fun oneSided(): Boolean =
            facility.directionNote != null || neighbors.any { it !== this && it.kind == kind && it.nameKey == nameKey }
    }

    private class ExitInfo(
        val type: FacilityType?,
        val area: AreaInfo?,
        val etcOnly: Boolean,
        val etcReason: String?,
        val destination: String?,
        val otherRoadName: String?,
        val linkName: String?,
        /** ランプの先の道路が高速道路・有料道路・自動車専用道路（JCT とみなせる） */
        val otherRoadHighway: Boolean = false,
        /** ランプが同じ本線の先へ戻る（SA・PA の出入口、並行する車線。v2.24） */
        val rejoins: Boolean = false
    )

    /**
     * 名称つき分岐。type が null は「豊川為当」のように種別の付かない名前（バイパスに多い）。
     * bearing・mainAttr は、その分岐のある本線の向きと道路（v2.24: 名前を借りるときに、反対車線か同じ車線かを見分ける）
     */
    private class NamedJunction(
        val lat: Double,
        val lon: Double,
        val base: String,
        val type: FacilityType?,
        val bearing: Double?,
        val mainAttr: RoadAttr?
    )

    /** 名称の無い分岐に付ける名前 */
    private class Fallback(val base: String, val type: FacilityType?, val destination: Boolean)

    /** 道路名・方面のような名前（施設名としては「○○方面」と表示する） */
    private val ROAD_LIKE = Regex("^(国道|県道|府道|都道|道道|市道|E\\d)|号$|号線$|(自動車道|高速道路|有料道路|道路|バイパス|街道|環状線|線)$")

    /** 施設名にならない一般語 */
    private val GENERIC = setOf("出口", "入口", "出入口", "ランプ", "IC", "JCT", "SA", "PA", "本線")

    fun looksLikeRoad(name: String): Boolean = ROAD_LIKE.containsMatchIn(name)

    /** 同じ路線か（路線番号が共通、または名称が同じ）。前方経路の継続・反対車線の判定に使う */
    fun sameRoute(a: RoadAttr, b: RoadAttr): Boolean {
        if (a.normRefs.isNotEmpty() && b.normRefs.isNotEmpty()) return a.normRefs.any { it in b.normRefs }
        return a.normName != null && a.normName == b.normName
    }

    fun attach(graph: RoadGraph, data: OsmDataSet, params: Params = Params()) {
        val perEdge = Array<MutableList<FacilityAnchor>>(graph.edges.size) { ArrayList(0) }
        if (graph.isEmpty) {
            graph.anchors = Array(0) { emptyList() }
            return
        }

        // ---- ノード出現位置（出口分岐・料金所・オービス）
        val interesting = HashSet<Long>(data.junctions.size + data.tollBooths.size + data.cameras.size)
        interesting.addAll(data.junctions.keys)
        interesting.addAll(data.tollBooths.keys)
        interesting.addAll(data.cameras.keys)
        val occ = HashMap<Long, MutableList<Occ>>()
        for (e in graph.edges) {
            val ids = e.nodeIds
            for (i in ids.indices) {
                if (ids[i] in interesting) occ.getOrPut(ids[i]) { ArrayList(2) }.add(Occ(e.id, i))
            }
        }

        // ---- SA/PA・道の駅などの区域（v2.24: 名前で種類を分け、名前の無い区域・SA の中の店は近くの SA・PA の一部に）
        val areaInfos = classifyAreas(data.restAreas.values)
        val infoByKey = areaInfos.associateBy { it.area.key }
        linkNeighbors(areaInfos)
        assignPois(data, areaInfos, params)
        linkAliases(areaInfos, params)

        // 名前の末尾が「入口」「出口」の分岐（v2.17: 入口側の地点の見分けに使う）
        val entranceNamed = HashSet<String>()
        val exitNamed = HashSet<String>()

        // 名称つき分岐の一覧（名称の無い分岐・推定出口の名前探しに使う）と、IC・JCT の名前の付いた頂点
        val named = ArrayList<NamedJunction>()
        val namedExitVertices = HashSet<Int>()
        for (n in data.junctions.values) {
            val parts = FacilityNameParser.parseParts(nameOf(n.tags))
            val dir = mainDirectionAt(graph, occ[n.id])
            for (p in parts) {
                if (p.base.isEmpty() || p.type == FacilityType.TB || p.base in GENERIC) continue
                // 種別の付かない名前（「○○出口」なども）は、道路名・方面（「国道1号」等）でなければ IC 名として使う
                if ((p.type == null || p.entryWordOnly) && looksLikeRoad(p.base)) continue
                named.add(NamedJunction(n.lat, n.lon, p.base, p.type, dir?.first, dir?.second))
            }
            if (parts.any { it.type != null && !it.type.isRestArea }) graph.vertexByNode[n.id]?.let { namedExitVertices.add(it) }
        }

        // ---- 出口分岐（IC/JCT/SA・PA出口/SIC）
        val mergedArea = HashMap<String, MutableList<Facility>>()
        val restJunctions = ArrayList<Facility>()
        for ((nodeId, node) in data.junctions) {
            val occs = occ[nodeId] ?: continue
            val spots = occs.filter { isAnchorSpot(graph, it) }
            if (spots.isEmpty()) continue
            val raw = nameOf(node.tags)
            val parts = FacilityNameParser.parseParts(raw)
            // 本線側のエッジを基準にする（ランプ側を基準にすると別路線判定が狂う）
            val mainSpot = spots.firstOrNull { !graph.edges[it.edge].attr.isLink } ?: spots.first()
            val mainEdge = graph.edges[mainSpot.edge]
            val mainBearing = mainEdge.bearingAt(mainEdge.cum[mainSpot.index])
            val vIdx = graph.vertexByNode[nodeId]
            val exit = if (vIdx != null) analyzeExit(graph, vIdx, mainEdge.attr, mainBearing, data, areaInfos, params) else null

            // 複合名（「浜松SA、スマートIC」「増穂IC・PA」「○○IC・JCT」）: 出口を主にし、SA・PA は別に並べる（v2.24）
            val exitP = FacilityNameParser.exitPart(parts)
            val jctP = FacilityNameParser.jctPart(parts)
            val restP = FacilityNameParser.restPart(parts)
            val parsed = when {
                parts.size == 1 -> parts[0]
                exitP != null && jctP != null -> if (exit?.type == FacilityType.JCT) jctP else exitP
                exitP != null -> exitP
                jctP != null -> jctP
                restP != null -> restP
                else -> parts[0]
            }
            val extraRest = restP?.takeIf { parts.size > 1 && it !== parsed && (it.type == FacilityType.SA || it.type == FacilityType.PA) }
            val hasName = parsed.base.isNotEmpty() && parsed.base !in GENERIC

            var type: FacilityType = parsed.type ?: exit?.type ?: when {
                hasName -> FacilityType.IC
                // 名前の無い分岐で、ランプが同じ本線へ戻るだけ・近くに SA・PA がある → その SA・PA の出入口（区域の側で出す。v2.24）
                exit?.rejoins == true && sapaNear(areaInfos, node.lat, node.lon, 1000.0) -> null
                else -> FacilityType.IC
            } ?: continue
            if (type == FacilityType.TB) type = FacilityType.IC
            // 一般道のバイパスで、種別の付かない名前の分岐が別の一般道へ出る → JCT ではなく IC（「豊川為当」「幸田芦谷」）
            if (parsed.type == null && type == FacilityType.JCT && mainEdge.attr.generalRoad && exit?.otherRoadHighway != true) type = FacilityType.IC
            val linkedArea = if (type.isRestArea || parsed.type == null) exit?.area else null
            if (parsed.type == null && linkedArea != null) type = linkedArea.facility.type
            var base = parsed.base
            var inferredByName = false
            var nameIsDestination = false
            if (!hasName) {
                val fb = fallbackName(node.tags, node.lat, node.lon, exit, linkedArea, named, type, mainEdge.attr, mainBearing) ?: continue
                base = fb.base
                if (parsed.type == null && fb.type != null) type = fb.type
                inferredByName = true
                nameIsDestination = fb.destination
            } else if ((parsed.type == null || parsed.entryWordOnly) && looksLikeRoad(base)) {
                // 分岐ノードの名前が道路名（「国道23号」「国道2号出口」等）→ 行き先として表示
                nameIsDestination = true
            }

            val etcByTag = node.tags["payment:cash"] == "no"
            val etcOnly = parsed.etcOnly || type == FacilityType.SIC || etcByTag || (exit?.etcOnly == true)
            val reason = when {
                type == FacilityType.SIC -> "スマートIC（ETC専用）"
                parsed.etcOnly -> "名称に「ETC専用」"
                etcByTag -> "現金払い不可（payment:cash=no）"
                exit != null && exit.etcOnly -> exit.etcReason
                else -> null
            }
            val f = Facility(
                id = "j$nodeId", type = type, baseName = base, rawName = raw ?: "",
                lat = node.lat, lon = node.lon, etcOnly = etcOnly, etcReason = reason,
                exitRef = node.tags["ref"]?.takeIf { it.isNotBlank() },
                destination = exit?.destination ?: (node.tags["exit_to"] ?: node.tags["destination"])?.replace(';', '・')
            )
            f.directionNote = parsed.direction
            f.typeInferred = parsed.type == null || inferredByName
            f.nameIsDestination = nameIsDestination
            if (linkedArea != null && base == linkedArea.facility.baseName) f.plainName = linkedArea.facility.plainName
            when (parsed.entryWord) {
                "入口" -> entranceNamed.add(f.id)
                "出口" -> exitNamed.add(f.id)
            }
            if (type == FacilityType.JCT && f.destination == null) f.destination = exit?.otherRoadName

            if (type.isRestArea) {
                linkRestJunction(f, linkedArea ?: findAreaByName(areaInfos, base, node.lat, node.lon), mergedArea)
                restJunctions.add(f)
            }
            // SA・PA は、対面通行の道路で反対向きの車線（ランプが U ターンの向き）には付けない（v2.24）
            val restSpots = spots.filter { !wrongSideSpot(graph, it) }.ifEmpty { spots }
            for (s in if (type.isRestArea) restSpots else spots) perEdge[s.edge].add(FacilityAnchor(f, s.edge, graph.edges[s.edge].cum[s.index]))

            // 「浜松SA、スマートIC」「増穂IC・PA」: 出口と同じ地点に SA・PA も並べる
            if (extraRest != null && !type.isRestArea) {
                val rt = extraRest.type ?: FacilityType.PA
                val g = Facility(
                    id = "j${nodeId}r", type = rt, baseName = extraRest.base, rawName = raw ?: "",
                    lat = node.lat, lon = node.lon, etcOnly = false, etcReason = null, exitRef = null, destination = null
                )
                g.directionNote = extraRest.direction
                linkRestJunction(g, findAreaByName(areaInfos, extraRest.base, node.lat, node.lon), mergedArea)
                restJunctions.add(g)
                for (s in restSpots) perEdge[s.edge].add(FacilityAnchor(g, s.edge, graph.edges[s.edge].cum[s.index]))
            }
        }

        // ---- 出口分岐ノードが登録されていないランプ分岐を「推定出口」として追加
        addInferredExits(graph, data, areaInfos, named, perEdge, params)

        // ---- IC の入口側（ランプが合流する地点）に付いた同じ IC の名前を整理する（v2.17）
        resolveEntrances(graph, perEdge, entranceNamed, exitNamed, params)

        // ---- 片方向にしか出口の無い IC を、反対車線にも「出口なし」として並べる
        addNoExitCounterparts(graph, perEdge)

        // ---- SA/PA・道の駅などの区域
        for (info in areaInfos) {
            if (info.aliasOf != null || info.kind == AreaKind.UNNAMED) continue
            info.anchored = anchorRestArea(graph, info, perEdge, params, namedExitVertices)
        }
        // 出口分岐で SA/PA と結び付いた場合、区域側にも設備情報を反映
        for ((key, list) in mergedArea) {
            val af = infoByKey[key]?.facility ?: continue
            for (jf in list) af.mergeFrom(jf)
        }
        // 名前の無い区域で、近くに SA・PA が無いもの: 近くの分岐の SA・PA（区域に名前の無いもの）の一部とみなす
        linkUnnamedToJunctions(areaInfos, restJunctions, params)

        // ---- 本線料金所
        for ((nodeId, node) in data.tollBooths) {
            val occs = occ[nodeId] ?: continue
            val spots = occs.filter { !graph.edges[it.edge].attr.isLink && isAnchorSpot(graph, it) }
            if (spots.isEmpty()) continue
            val raw = nameOf(node.tags)
            val p = FacilityNameParser.parse(raw)
            val etc = isEtcOnlyToll(node.tags) || p.etcOnly
            val f = Facility(
                id = "t$nodeId", type = FacilityType.TB, baseName = p.base, rawName = raw ?: "",
                lat = node.lat, lon = node.lon, etcOnly = etc,
                etcReason = if (etc) "ETC専用料金所" else null, exitRef = null, destination = null
            )
            for (s in spots) perEdge[s.edge].add(FacilityAnchor(f, s.edge, graph.edges[s.edge].cum[s.index]))
        }

        // ---- オービス
        for ((nodeId, node) in data.cameras) {
            anchorCamera(graph, nodeId, node, occ[nodeId], perEdge, params)
        }

        graph.anchors = Array(graph.edges.size) { i -> perEdge[i].sortedBy { it.offset } }
        graph.restAreas = restAreaRefs(areaInfos)
    }

    /** dist 以内に SA・PA の区域があるか */
    private fun sapaNear(infos: List<AreaInfo>, lat: Double, lon: Double, dist: Double): Boolean =
        infos.any {
            it.kind == AreaKind.SAPA && abs(it.area.centerLat - lat) < 0.02 && abs(it.area.centerLon - lon) < 0.025 &&
                Geo.distance(lat, lon, it.area.centerLat, it.area.centerLon) < dist + it.radius
        }

    /** 分岐の SA・PA の施設を区域と結び付ける（設備を引き継ぐ） */
    private fun linkRestJunction(f: Facility, area: AreaInfo?, mergedArea: MutableMap<String, MutableList<Facility>>) {
        if (area != null) {
            f.mergeFrom(area.facility)
            if (area.facility.type == f.type && area.facility.baseName == f.baseName) f.plainName = area.facility.plainName
            area.linked = true
            mergedArea.getOrPut(area.area.key) { ArrayList() }.add(f)
        } else {
            f.amenities.add(Amenity.TOILET)
        }
    }

    /** 分岐ノードのある本線の向きと道路（本線に無ければ null） */
    private fun mainDirectionAt(graph: RoadGraph, occs: List<Occ>?): Pair<Double, RoadAttr>? {
        val o = occs?.firstOrNull { !graph.edges[it.edge].attr.isLink && isAnchorSpot(graph, it) } ?: return null
        val e = graph.edges[o.edge]
        return e.bearingAt(e.cum[o.index]) to e.attr
    }

    // ------------------------------------------------------------------ IC の入口側（v2.17）

    private const val RAMP_UNKNOWN = 0
    private const val RAMP_EXIT = 1
    private const val RAMP_ENTRANCE = 2

    /**
     * IC の入口側（一般道からのランプが本線に合流する地点）に付いた施設を整理する（v2.17）。
     *
     * OSM では、出口の分岐点のほかに、入口の合流点にも同じ IC の名前（「○○IC」「○○IC入口」）の分岐ノードが
     * 登録されていることがある。そのままだと、近づくと出口が出て、出口を過ぎると入口側が同じ IC としてもう一度出る
     * （利用者の報告: バイパスで、IC を過ぎて消えたはずの IC がもう一度出た）。
     *  - IC・スマート IC の地点ごとに、近く（[Params.rampNearDist] 以内）の分岐・合流から、出口（本線からランプが分かれる）か
     *    入口（ランプが合流するだけ）かを決める。決まらなければ名前の「出口」「入口」で決める
     *  - 入口、または決められない地点は、同じ車線の前後 [Params.entrancePairDist] に同じ IC の出口があれば出さない
     *    （その IC は、走行車線側の出口で表す）。入口の地点は、決められない地点（出口の分岐ノードが分岐から離れて
     *    登録されているもの）も出口とみなす
     *  - 入口で、同じ車線に同じ IC の出口が無ければ（入口だけのハーフ IC）、「出口なし」として出す
     */
    private fun resolveEntrances(
        graph: RoadGraph,
        perEdge: Array<MutableList<FacilityAnchor>>,
        entranceNamed: Set<String>,
        exitNamed: Set<String>,
        params: Params
    ) {
        // 地点（アンカー）ごとの種類。アンカーは同じ施設でも車線ごとに別なので、アンカーで覚える
        val kinds = java.util.IdentityHashMap<FacilityAnchor, Int>()
        for (e in graph.edges) {
            if (e.attr.isLink) continue
            for (a in perEdge[e.id]) {
                val f = a.facility
                if (f.type != FacilityType.IC && f.type != FacilityType.SIC) continue
                if (f.noExit || f.baseName.isEmpty() || f.baseName in GENERIC) continue
                kinds[a] = rampKind(graph, e, a.offset, f.id in entranceNamed, f.id in exitNamed, params.rampNearDist)
            }
        }
        val drop = java.util.IdentityHashMap<FacilityAnchor, Boolean>()
        val replace = java.util.IdentityHashMap<FacilityAnchor, FacilityAnchor>()
        for ((a, kind) in kinds) {
            if (kind == RAMP_EXIT) continue
            val f = a.facility
            var exitNear = false
            walkRoad(graph, a.edgeId, a.offset, params.entrancePairDist) { eid, from, to ->
                for (x in perEdge[eid]) {
                    if (x === a || x.offset < from - 1e-6 || x.offset > to + 1e-6) continue
                    if (x.facility.baseName != f.baseName) continue
                    val xk = kinds[x] ?: continue
                    if (xk == RAMP_EXIT || (kind == RAMP_ENTRANCE && xk == RAMP_UNKNOWN)) exitNear = true
                }
            }
            if (exitNear) {
                drop[a] = true
            } else if (kind == RAMP_ENTRANCE) {
                // 入口だけ（この向きには出口が無い）: 「出口なし」として出す（同じ施設を別の車線で出口として使っていることがあるので写しを作る）
                val g = Facility(
                    id = f.id + "e", type = f.type, baseName = f.baseName, rawName = f.rawName,
                    lat = f.lat, lon = f.lon, etcOnly = f.etcOnly, etcReason = f.etcReason,
                    exitRef = null, destination = null
                )
                g.noExit = true
                g.typeInferred = f.typeInferred
                g.directionNote = f.directionNote
                replace[a] = FacilityAnchor(g, a.edgeId, a.offset)
            }
        }
        if (drop.isEmpty() && replace.isEmpty()) return
        for (list in perEdge) {
            if (list.isEmpty()) continue
            val it = list.listIterator()
            while (it.hasNext()) {
                val a = it.next()
                if (drop.containsKey(a)) it.remove() else replace[a]?.let { r -> it.set(r) }
            }
        }
    }

    /**
     * IC の地点 (e, offset) が、この車線の出口か入口か。地点の近くの頂点で、本線から分かれるランプがあれば出口、
     * 合流するランプだけなら入口。どちらも無ければ（分岐ノードがランプから離れて登録されている）名前で決める
     */
    private fun rampKind(graph: RoadGraph, e: Edge, offset: Double, namedEntrance: Boolean, namedExit: Boolean, near: Double): Int {
        var diverge = false
        var merge = false
        fun look(v: Int) {
            for (id in graph.outEdges(v)) {
                if (id == e.id || id == e.twin) continue
                if (graph.edges[id].attr.isLink) diverge = true
            }
            for (id in graph.inEdges(v)) {
                if (id == e.id || id == e.twin) continue
                if (graph.edges[id].attr.isLink) merge = true
            }
        }
        if (offset <= near) look(e.from)
        if (e.length - offset <= near) look(e.to)
        return when {
            diverge -> RAMP_EXIT
            namedExit -> RAMP_EXIT
            merge -> RAMP_ENTRANCE
            namedEntrance -> RAMP_ENTRANCE
            else -> RAMP_UNKNOWN
        }
    }

    // ------------------------------------------------------------------ 出口なしの IC

    /**
     * 上下線が別々の道路で、片方の車線にだけ出口のある IC（ハーフ IC・出口の無い側）を、
     * 反対車線にも「出口なし」の施設として付ける。付けないと、反対方向ではその IC が一覧から消え、
     * 「IC があるのに飛ばされる」ように見える。反対車線の 2.5km 以内に同名の施設があるとき、
     * 150m 以内に別の出口があるとき（同じ IC を別の名前で登録）は付けない。
     */
    private fun addNoExitCounterparts(graph: RoadGraph, perEdge: Array<MutableList<FacilityAnchor>>) {
        val done = HashSet<String>()
        val additions = ArrayList<FacilityAnchor>()
        val p = DoubleArray(2)
        for (e in graph.edges) {
            if (e.attr.isLink || e.twin >= 0) continue // 対面通行は両方向に付いている
            for (a in perEdge[e.id]) {
                val f = a.facility
                if (f.type != FacilityType.IC && f.type != FacilityType.SIC) continue
                if (f.noExit || f.nameIsDestination || f.baseName.isEmpty() || f.baseName in GENERIC || f.baseName.startsWith("出口")) continue
                if (!done.add(f.id)) continue
                e.pointAt(a.offset, p)
                val brg = e.bearingAt(a.offset)
                val opp = graph.nearby(p[0], p[1], 150.0) { c -> !c.attr.isLink && c.twin < 0 && c.id != e.id && sameRoute(c.attr, e.attr) }
                    .filter { abs(Geo.diffDeg(graph.edges[it.edge].bearingAt(it.offset), brg + 180.0)) < 40.0 }
                    .minByOrNull { it.dist } ?: continue
                var paired = false
                walkRoad(graph, opp.edge, opp.offset, 2500.0) { eid, from, to ->
                    for (x in perEdge[eid]) {
                        if (x.offset < from - 1e-6 || x.offset > to + 1e-6) continue
                        val xf = x.facility
                        if (xf.type == FacilityType.CAMERA || xf.type == FacilityType.TB) continue
                        if (xf.baseName == f.baseName) paired = true
                    }
                }
                if (paired) continue
                var otherExit = false
                walkRoad(graph, opp.edge, opp.offset, 150.0) { eid, from, to ->
                    for (x in perEdge[eid]) {
                        if (x.offset < from - 1e-6 || x.offset > to + 1e-6) continue
                        if (x.facility.type != FacilityType.CAMERA && x.facility.type != FacilityType.TB) otherExit = true
                    }
                }
                if (otherExit) continue
                val g = Facility(
                    id = f.id + "n", type = f.type, baseName = f.baseName, rawName = f.rawName,
                    lat = opp.lat, lon = opp.lon, etcOnly = f.etcOnly, etcReason = f.etcReason,
                    exitRef = null, destination = null
                )
                g.noExit = true
                g.typeInferred = true
                additions.add(FacilityAnchor(g, opp.edge, opp.offset))
            }
        }
        for (x in additions) perEdge[x.edgeId].add(x)
    }

    /**
     * 地点 (edge, offset) から同じ路線の本線を前後に dist だけたどり、通る区間 (エッジ, 始点, 終点) を渡す。
     */
    private fun walkRoad(graph: RoadGraph, edge: Int, offset: Double, dist: Double, visit: (Int, Double, Double) -> Unit) {
        // 前方
        var cur = graph.edges[edge]
        var from = offset
        var left = dist
        var guard = 0
        while (left > 0 && guard++ < 60) {
            val to = min(cur.length, from + left)
            visit(cur.id, from, to)
            left -= to - from
            if (left <= 0) break
            val next = graph.outEdges(cur.to).map { graph.edges[it] }
                .filter { !it.attr.isLink && it.id != cur.twin && sameRoute(it.attr, cur.attr) }
                .minByOrNull { abs(Geo.diffDeg(it.startBearing, cur.endBearing)) } ?: break
            cur = next
            from = 0.0
        }
        // 後方
        cur = graph.edges[edge]
        var to = offset
        left = dist
        guard = 0
        while (left > 0 && guard++ < 60) {
            val fromB = maxOf(0.0, to - left)
            visit(cur.id, fromB, to)
            left -= to - fromB
            if (left <= 0) break
            val prev = graph.inEdges(cur.from).map { graph.edges[it] }
                .filter { !it.attr.isLink && it.id != cur.twin && sameRoute(it.attr, cur.attr) }
                .minByOrNull { abs(Geo.diffDeg(cur.startBearing, it.endBearing)) } ?: break
            cur = prev
            to = cur.length
        }
    }

    // ------------------------------------------------------------------ 推定出口

    private fun addInferredExits(
        graph: RoadGraph,
        data: OsmDataSet,
        areas: List<AreaInfo>,
        named: List<NamedJunction>,
        perEdge: Array<MutableList<FacilityAnchor>>,
        params: Params
    ) {
        for (v in graph.vertices.indices) {
            val outs = graph.outEdges(v)
            if (outs.size < 2) continue
            val ins = graph.inEdges(v).map { graph.edges[it] }.filter { !it.attr.isLink }
            if (ins.isEmpty()) continue
            // 対面通行の高速道路では、ランプが左へ出ていく向き（U ターンの向きでない方）の車線の出口（v2.24）
            val linkOuts = outs.map { graph.edges[it] }.filter { it.attr.isLink }
            val mainIn = ins.firstOrNull { m -> m.attr.generalRoad || linkOuts.any { !uTurnRamp(it, m.endBearing) } } ?: ins.first()
            val outEdges = outs.map { graph.edges[it] }.filter { it.twin != mainIn.id && !(it.wayId == mainIn.wayId && it.forwardOnWay != mainIn.forwardOnWay) }
            val links = outEdges.filter { it.attr.isLink && (mainIn.attr.generalRoad || !mainIn.attr.bidirectional || !uTurnRamp(it, mainIn.endBearing)) }
            val mains = outEdges.filter { !it.attr.isLink }
            if (mains.isEmpty()) continue
            // 本線同士の分岐（別路線へ）もランプ扱いで判定する
            val branchMains = mains.filter { FacilityExtractor.differentRoad(it.attr, mainIn.attr) }
            if (links.isEmpty() && (branchMains.isEmpty() || branchMains.size == mains.size)) continue
            val continuation = mains.filter { it !in branchMains }.ifEmpty { mains }
            // 近くに既に出口がある（分岐ノードが少しずれて登録されている等）なら作らない
            if (hasExitNear(graph, perEdge, mainIn, continuation, params.inferredMergeDist)) continue

            val vert = graph.vertices[v]
            val exit = analyzeExit(graph, v, mainIn.attr, mainIn.endBearing, data, areas, params)
            val area = exit.area
            val f: Facility = if (area != null) {
                area.facility
            } else {
                // 同じ本線へ戻るだけのランプ（SA・PA の出入口・並行する車線。v2.24）は type が null → 出口にしない
                var type = exit.type ?: if (branchMains.isNotEmpty()) FacilityType.JCT else continue
                // 一般道どうしをランプでつなぐ分岐は IC 扱い（JCT は高速道路・有料道路への分岐だけ）
                if (type == FacilityType.JCT && mainIn.attr.generalRoad && !exit.otherRoadHighway &&
                    branchMains.none { !it.attr.generalRoad }
                ) type = FacilityType.IC
                val fb = fallbackName(emptyMap(), vert.lat, vert.lon, exit, null, named, type, mainIn.attr, mainIn.endBearing) ?: continue
                Facility(
                    id = "x${vert.nodeId}", type = fb.type ?: type, baseName = fb.base, rawName = "",
                    lat = vert.lat, lon = vert.lon, etcOnly = exit.etcOnly || fb.type == FacilityType.SIC,
                    etcReason = if (fb.type == FacilityType.SIC) "スマートIC（ETC専用）" else exit.etcReason,
                    exitRef = null, destination = exit.destination ?: exit.otherRoadName
                ).also {
                    it.typeInferred = true
                    it.nameIsDestination = fb.destination
                }
            }
            for (m in continuation) perEdge[m.id].add(FacilityAnchor(f, m.id, 0.0))
        }
    }

    private fun hasExitNear(
        graph: RoadGraph,
        perEdge: Array<MutableList<FacilityAnchor>>,
        mainIn: Edge,
        continuation: List<Edge>,
        dist: Double
    ): Boolean {
        for (a in perEdge[mainIn.id]) {
            if (a.facility.type != FacilityType.TB && a.facility.type != FacilityType.CAMERA && a.offset > mainIn.length - dist) return true
        }
        for (m in continuation) for (a in perEdge[m.id]) {
            if (a.facility.type != FacilityType.TB && a.facility.type != FacilityType.CAMERA && a.offset < dist) return true
        }
        // 1 つ手前のエッジの末尾も確認（短いエッジで分割されている場合）
        if (mainIn.length < dist) {
            for (pid in graph.inEdges(mainIn.from)) {
                val pe = graph.edges[pid]
                if (pe.attr.isLink) continue
                for (a in perEdge[pid]) if (a.facility.type != FacilityType.TB && a.offset > pe.length - (dist - mainIn.length)) return true
            }
        }
        return false
    }

    /**
     * 名称の無い出口の名前を補う。見つからなければ null。
     *  1. SA/PA 区域に入るランプ → その SA/PA
     *  2. 近くの名称つき分岐で、種類の合うもの（v2.24: IC は IC・スマート IC・種別の無い名前、JCT は JCT、
     *     SA・PA は SA・PA だけ）。同じ道路の反対車線は 1.5km、同じ向きの車線は 1km、それ以外は 400m まで
     *     （v2.23 までは IC が近くの JCT の名前と種別をそのまま借り、JCT の近くに同じ名前が並んだ）
     *  3. exit_to / ランプの名前 / 案内方面 / 合流先の道路名 →「○○方面」と表示
     * 名前の手がかりの無い出口（v2.23 までの「出口」）は出さない。
     */
    private fun fallbackName(
        tags: Map<String, String>,
        lat: Double,
        lon: Double,
        exit: ExitInfo?,
        linkedArea: AreaInfo?,
        named: List<NamedJunction>,
        type: FacilityType,
        mainAttr: RoadAttr?,
        bearing: Double?
    ): Fallback? {
        if (linkedArea != null) {
            val af = linkedArea.facility
            return Fallback(af.baseName, af.type, false)
        }
        var best: NamedJunction? = null
        var bestD = Double.MAX_VALUE
        for (n in named) {
            if (abs(n.lat - lat) > 0.03 || abs(n.lon - lon) > 0.04) continue
            val nt = n.type
            val typeOk = when {
                type.isRestArea -> nt != null && nt.isRestArea
                type == FacilityType.JCT -> nt == FacilityType.JCT
                else -> nt == null || nt.isExit
            }
            if (!typeOk) continue
            val limit = borrowLimit(n, mainAttr, bearing)
            val d = Geo.distance(lat, lon, n.lat, n.lon)
            if (d > limit || d >= bestD) continue
            bestD = d
            best = n
        }
        if (best != null) return Fallback(best.base, best.type, false)
        val exitTo = tags["exit_to"]
        if (!exitTo.isNullOrBlank()) return Fallback(exitTo.split(';').first().trim(), null, true)
        val ln = exit?.linkName
        if (!ln.isNullOrBlank()) {
            val p = FacilityNameParser.parse(ln)
            if (p.base.isNotEmpty() && p.base !in GENERIC) {
                // ランプ名が「○○IC」なら IC 名、道路名なら方面として
                return if (p.type != null) Fallback(p.base, p.type, false) else Fallback(p.base, null, true)
            }
        }
        val dest = exit?.destination
        if (!dest.isNullOrBlank()) return Fallback(dest.split('・').first(), null, true)
        if (type == FacilityType.JCT && !exit?.otherRoadName.isNullOrBlank()) return Fallback(exit!!.otherRoadName!!, FacilityType.JCT, true)
        if (!exit?.otherRoadName.isNullOrBlank()) return Fallback(exit!!.otherRoadName!!, null, true)
        val ref = tags["ref"]
        if (!ref.isNullOrBlank()) return Fallback("出口$ref", FacilityType.IC, false)
        return null
    }

    /**
     * 名前を借りてよい距離。同じ道路（路線番号・名前）の反対車線なら 1.5km（反対側の同じ IC）、
     * 同じ向きの車線なら 1km（同じ IC の別のランプ）。向きの分からないもの・別の道路は 400m。
     * （1.5km より遠いと、隣の別の出口に同じ IC の名前が付くことがあった。升形IC など）
     */
    private fun borrowLimit(n: NamedJunction, mainAttr: RoadAttr?, bearing: Double?): Double {
        val nb = n.bearing
        val na = n.mainAttr
        return when {
            nb == null || na == null || bearing == null || mainAttr == null -> 400.0
            !sameRoute(na, mainAttr) -> 400.0
            abs(Geo.diffDeg(nb, bearing)) > 120.0 -> 1500.0
            abs(Geo.diffDeg(nb, bearing)) < 60.0 -> 1000.0
            else -> 400.0
        }
    }

    // ------------------------------------------------------------------ SA/PA・道の駅などの区域（v2.24 で作り直し）

    /** 区域を名前で SA・PA / 道の駅 / そのほか / 名前なし に分け、施設を作る */
    private fun classifyAreas(areas: Collection<OsmArea>): List<AreaInfo> {
        val out = ArrayList<AreaInfo>(areas.size)
        for (a in areas) {
            val raw = nameOf(a.tags)
            val parts = FacilityNameParser.parseParts(raw)
            val rest = FacilityNameParser.restPart(parts)
            val first = parts.firstOrNull { it.base.isNotEmpty() && it.base !in GENERIC }
            val tagType = if (a.tags["highway"] == "services") FacilityType.SA else FacilityType.PA
            val kind: AreaKind
            val type: FacilityType
            val base: String
            val direction: String?
            when {
                rest != null && !rest.base.startsWith("道の駅") -> {
                    kind = AreaKind.SAPA
                    type = rest.type?.takeIf { it.isRestArea } ?: tagType
                    base = rest.base
                    direction = rest.direction
                }
                rest != null -> {
                    kind = AreaKind.MICHI
                    type = FacilityType.MICHINOEKI
                    base = rest.base
                    direction = rest.direction
                }
                // 「○○IC」などの名前の区域は施設として出さない（近くの SA・PA の一部とみなすだけ）
                first == null || (first.type != null && !first.type.isRestArea) -> {
                    kind = AreaKind.UNNAMED
                    type = tagType
                    base = "名称不明"
                    direction = null
                }
                else -> {
                    kind = AreaKind.OTHER
                    type = tagType
                    base = first.base
                    direction = first.direction
                }
            }
            val f = Facility(
                id = "a" + a.key, type = type, baseName = base, rawName = raw ?: "",
                lat = a.centerLat, lon = a.centerLon,
                etcOnly = false, etcReason = null, exitRef = null, destination = null
            )
            f.directionNote = direction
            f.amenities.add(Amenity.TOILET) // 日本の SA/PA・道の駅は全てトイレあり
            // 「亀山トラックステーション」「うずまちテラス」は種別を付けない（「羽沢」「都筑」のような地名だけなら「羽沢PA」）
            if (kind == AreaKind.OTHER && !looksLikePlaceName(base)) f.plainName = true
            out.add(AreaInfo(a, kind, f))
        }
        return out
    }

    /** 区域ごとに、すぐ近く（外周どうしが 300m 以内くらい）のほかの区域を覚える */
    private fun linkNeighbors(infos: List<AreaInfo>) {
        if (infos.size < 2) return
        val sorted = infos.sortedBy { it.area.centerLat }
        val lists = HashMap<AreaInfo, MutableList<AreaInfo>>()
        for (i in sorted.indices) {
            val a = sorted[i]
            for (j in i + 1 until sorted.size) {
                val b = sorted[j]
                if (b.area.centerLat - a.area.centerLat > 0.02) break
                val d = Geo.distance(a.area.centerLat, a.area.centerLon, b.area.centerLat, b.area.centerLon)
                if (d > a.radius + b.radius + 300.0) continue
                lists.getOrPut(a) { ArrayList(2) }.add(b)
                lists.getOrPut(b) { ArrayList(2) }.add(a)
            }
        }
        for ((info, list) in lists) info.neighbors = list
    }

    /** 漢字 4 文字以内（地名だけの名前） */
    private fun looksLikePlaceName(s: String): Boolean =
        s.length in 1..4 && s.all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }

    /**
     * 名前の無い区域・SA の中の店など（[AreaKind.UNNAMED]・[AreaKind.OTHER]）は、[Params.aliasDist] 以内に SA・PA があれば
     * その一部とみなす（設備はその SA・PA に寄せる）。名前の無い区域を「名称不明SA」として出さないため。
     */
    private fun linkAliases(infos: List<AreaInfo>, params: Params) {
        val sapa = infos.filter { it.kind == AreaKind.SAPA }
        if (sapa.isEmpty()) return
        for (info in infos) {
            if (info.kind != AreaKind.OTHER && info.kind != AreaKind.UNNAMED) continue
            val a = info.area
            var best: AreaInfo? = null
            var bestD = params.aliasDist
            for (s in sapa) {
                if (abs(s.area.centerLat - a.centerLat) > 0.01 || abs(s.area.centerLon - a.centerLon) > 0.012) continue
                val d = Geo.distance(a.centerLat, a.centerLon, s.area.centerLat, s.area.centerLon)
                if (d < bestD) {
                    bestD = d
                    best = s
                }
            }
            if (best != null) {
                info.aliasOf = best
                best.facility.mergeFrom(info.facility)
            }
        }
    }

    /** 名前の無い区域（近くに SA・PA の区域が無いもの）を、近くの分岐の SA・PA の一部とみなす */
    private fun linkUnnamedToJunctions(infos: List<AreaInfo>, restJunctions: List<Facility>, params: Params) {
        if (restJunctions.isEmpty()) return
        for (info in infos) {
            if (info.kind != AreaKind.UNNAMED || info.aliasOf != null) continue
            val a = info.area
            var best: Facility? = null
            var bestD = params.aliasDist
            for (f in restJunctions) {
                if (f.type == FacilityType.MICHINOEKI) continue
                if (abs(f.lat - a.centerLat) > 0.01 || abs(f.lon - a.centerLon) > 0.012) continue
                val d = Geo.distance(a.centerLat, a.centerLon, f.lat, f.lon)
                if (d < bestD) {
                    bestD = d
                    best = f
                }
            }
            if (best != null) {
                info.aliasFacility = best
                best.mergeFrom(info.facility)
            }
        }
    }

    /** 停車中の判定に使う区域（道路に付いた・分岐と結び付いた区域と、その一部とみなした区域だけ） */
    private fun restAreaRefs(infos: List<AreaInfo>): List<RestAreaRef> {
        val out = ArrayList<RestAreaRef>()
        for (info in infos) {
            val alias = info.aliasOf
            val target: Facility = when {
                alias != null -> if (alias.anchored || alias.linked) alias.facility else null
                info.aliasFacility != null -> info.aliasFacility
                info.anchored || info.linked -> info.facility
                else -> null
            } ?: continue
            val a = info.area
            out.add(RestAreaRef(a.centerLat, a.centerLon, max(info.extent, 150.0) + 80.0, FacilityRefName(target.displayName)))
        }
        return out
    }

    /**
     * 区域を道路の向き（有向エッジ）に付ける。付いたら true。
     *  - SA・PA: その区域に入るランプが分かれる地点（右側の出口・集約型 SA でも正しい向きに付く）と、
     *    ランプが見つからないときは、区域が本線のすぐ左側（または本線にかかっている）こと
     *  - 道の駅・そのほか: ランプがその区域で終わる（本線から直接入れる）ときと、バイパス（一般道）のすぐ左側にあるときだけ
     */
    private fun anchorRestArea(
        graph: RoadGraph,
        info: AreaInfo,
        perEdge: Array<MutableList<FacilityAnchor>>,
        params: Params,
        namedExitVertices: Set<Int>
    ): Boolean {
        val strict = info.kind != AreaKind.SAPA
        val ramps = rampAnchors(graph, info, perEdge, params, strict, namedExitVertices)
        val geo = geometricAnchors(graph, info, perEdge, ramps)
        return ramps || geo
    }

    /** ランプが、本線のこの向きから U ターンの向き（100° より大きく曲がる）に出ていくか（対面通行の道路で反対向きの車線のランプ） */
    private fun uTurnRamp(ramp: Edge, mainBearing: Double): Boolean =
        abs(Geo.diffDeg(ramp.bearingAt(min(20.0, ramp.length)), mainBearing)) > 100.0

    /**
     * 対面通行の高速道路で、その向きから入れない（ランプが U ターンの向きに出る）地点か。
     * 名前の付いた SA・PA の分岐を、反対向きの車線に付けないために使う
     */
    private fun wrongSideSpot(graph: RoadGraph, o: Occ): Boolean {
        val e = graph.edges[o.edge]
        if (o.index != 0 || e.attr.isLink || !e.attr.bidirectional || e.attr.generalRoad) return false
        val links = graph.outEdges(e.from).map { graph.edges[it] }.filter { it.attr.isLink }
        return links.isNotEmpty() && links.all { uTurnRamp(it, e.bearingAt(0.0)) }
    }

    /** ランプがほかの区域（この区域の一部とみなしたものを除く）の中を通るか */
    private fun passesOtherArea(e: Edge, info: AreaInfo): Boolean {
        if (info.neighbors.isEmpty()) return false
        val p = DoubleArray(2)
        for (nb in info.neighbors) {
            if (nb.area.rings.isEmpty()) continue
            val r = nb.resolved()
            if (r === info || nb.aliasOf === info) continue
            if (Geo.distance(e.lat[0], e.lon[0], nb.area.centerLat, nb.area.centerLon) > nb.radius + e.length + 20.0) continue
            var off = 0.0
            while (true) {
                e.pointAt(off, p)
                if (distToArea(nb, p[0], p[1]) <= 0.0) return true
                if (off >= e.length) break
                off = min(e.length, off + 15.0)
            }
        }
        return false
    }

    /** ランプの先（前方）のようす: 区域の中で終わるか、本線へ出るか */
    private class Chain(val endsInside: Boolean, val reached: List<RoadAttr>)

    /** その区域へ入るランプが本線から分かれる地点に付ける。付けた（見つけた）ら true */
    private fun rampAnchors(
        graph: RoadGraph,
        info: AreaInfo,
        perEdge: Array<MutableList<FacilityAnchor>>,
        params: Params,
        strict: Boolean,
        namedExitVertices: Set<Int>
    ): Boolean {
        val a = info.area
        val f = info.facility
        val linkNear = graph.nearby(a.centerLat, a.centerLon, info.extent + 220.0) { it.attr.isLink }
        val levels = linkNear.map { graph.edges[it.edge] }.associateWith { touchLevel(graph, it, info, params) }.filterValues { it > 0 }
        if (levels.isEmpty()) return false
        // 区域に入る（中で終わる）ランプがあれば、通り抜ける・そばを通るだけのランプ（反対車線のスマート IC のランプなど）は使わない
        val best = levels.values.max()
        val touching = levels.filterValues { it == best }.keys
        var found = false
        val maxBack = if (strict) 1500.0 else 3000.0
        for (t in touching) {
            // 道の駅などは、ランプがその区域で終わる・同じ本線へ戻るものだけ（そばを通る IC のランプは使わない）
            val chain = if (strict) chainFrom(graph, t, info) ?: continue else null
            val visited = HashSet<Int>()
            val queue = ArrayDeque<Pair<Int, Double>>()
            queue.add(t.id to 0.0)
            while (queue.isNotEmpty()) {
                val (eid, d) = queue.removeFirst()
                if (!visited.add(eid)) continue
                val e = graph.edges[eid]
                val start = e.from
                val mainIns = graph.inEdges(start).map { graph.edges[it] }.filter { !it.attr.isLink }
                if (mainIns.isNotEmpty()) {
                    // IC・JCT の名前の付いた分岐から入るもの（IC を出た先の道の駅など）は使わない
                    if (strict && start in namedExitVertices) continue
                    // ここで本線から分かれている → 本線の続き（同じ路線）に出口として付ける
                    for (mi in mainIns) {
                        if (chain != null && !chain.endsInside && chain.reached.none { sameRoute(it, mi.attr) }) continue
                        // 対面通行の高速道路で、反対車線から右へ（U ターンの向きに）入るランプは使わない
                        if (!mi.attr.generalRoad && uTurnRamp(e, mi.bearingAt(mi.length))) continue
                        val conts = graph.outEdges(start).map { graph.edges[it] }
                            .filter { !it.attr.isLink && it.twin != mi.id && !(it.wayId == mi.wayId && it.forwardOnWay != mi.forwardOnWay) }
                        for (c in conts) {
                            found = true
                            if (perEdge[c.id].none { it.facility === f && it.offset < 50.0 }) perEdge[c.id].add(FacilityAnchor(f, c.id, 0.0))
                        }
                    }
                    continue
                }
                for (pid in graph.inEdges(start)) {
                    if (pid == e.twin) continue
                    val pe = graph.edges[pid]
                    if (!pe.attr.isLink) continue
                    // ほかの SA・PA（反対車線の PA・ハイウェイオアシス）を通ってくる道は、その区域のもの
                    if (passesOtherArea(pe, info)) continue
                    val nd = d + pe.length
                    if (nd < maxBack) queue.add(pid to nd)
                }
            }
        }
        return found
    }

    /** ランプ t から前へたどって、区域の中（すぐそば）で終わるか・どの本線へ出るか。どちらでもなければ null */
    private fun chainFrom(graph: RoadGraph, t: Edge, info: AreaInfo): Chain? {
        val node = info.area.rings.isEmpty()
        var inside = false
        val reached = ArrayList<RoadAttr>()
        val visited = HashSet<Int>()
        val queue = ArrayDeque<Pair<Int, Double>>()
        queue.add(t.id to 0.0)
        while (queue.isNotEmpty()) {
            val (eid, d) = queue.removeFirst()
            if (!visited.add(eid)) continue
            val e = graph.edges[eid]
            val nexts = graph.outEdges(e.to).filter { it != e.twin }
            if (nexts.isEmpty()) {
                val vx = graph.vertices[e.to]
                if (distToArea(info, vx.lat, vx.lon) <= (if (node) 120.0 else 40.0)) inside = true
                continue
            }
            for (n in nexts) {
                val ne = graph.edges[n]
                if (ne.attr.isLink) {
                    val nd = d + e.length
                    if (nd < 1500.0) queue.add(n to nd)
                } else {
                    reached.add(ne.attr)
                }
            }
        }
        return if (inside || reached.isNotEmpty()) Chain(inside, reached) else null
    }

    /**
     * ランプで付けられなかった区域を、道路とのすき間・左右で付ける。付けたら true。
     *  - SA・PA（高速道路）: 区域が本線から 120m（ノードだけの区域は中心が 220m）以内で、進行方向の左側にある。
     *    右側は、ほかに区域を左側に見る車線（対向車線）が無いときだけ（集約型）。区域が本線にかかっていれば両方向
     *  - バイパス（一般道）: 30m（ノードは 120m）以内で左側。道の駅などはバイパスだけ
     *  - 対面通行の道路は両方向。区域の中心が道路の端より先にある（射影が端で止まる）エッジは使わない（v2.23 まではこれで反対車線に付いた）
     * ランプで付いた区域は、本線にかかっているとき・対面通行のときだけ（ほかの車線に余計に付けない）
     */
    private fun geometricAnchors(
        graph: RoadGraph,
        info: AreaInfo,
        perEdge: Array<MutableList<FacilityAnchor>>,
        rampFound: Boolean
    ): Boolean {
        val a = info.area
        val f = info.facility
        val node = a.rings.isEmpty()
        val sapa = info.kind == AreaKind.SAPA
        class Cand(val p: EdgeProjection, val e: Edge, val gap: Double)
        val near = graph.nearby(a.centerLat, a.centerLon, info.extent + 240.0) { !it.attr.isLink }
        val cands = ArrayList<Cand>()
        for (p in near) {
            val e = graph.edges[p.edge]
            val gen = e.attr.generalRoad
            if (!sapa && !gen) continue
            val limit = when {
                sapa && !gen -> if (node) 220.0 else 120.0
                else -> if (node) 120.0 else 30.0
            }
            if (p.dist - info.radius > limit) continue
            val gap = if (node) p.dist else edgeGapNear(e, info, p.offset)
            if (gap > limit) continue
            cands.add(Cand(p, e, gap))
        }
        if (cands.isEmpty()) return false
        val minGap = cands.minOf { it.gap }
        var any = false
        for (c in cands) {
            val e = c.e
            val p = c.p
            // 射影が端で止まるもの: 区域の中心がちょうど頂点の横にあるときだけ、先のエッジの始点を使う
            val atStart = p.offset <= 0.5
            val atEnd = p.offset >= e.length - 0.5
            if (atEnd) continue
            if (atStart && cands.none { q ->
                    q !== c && q.e.to == e.from && q.e.id != e.twin && q.p.offset >= q.e.length - 0.5 && abs(q.p.dist - p.dist) < 3.0
                }
            ) continue
            val spanning = !node && c.gap <= 0.0 && a.contains(p.lat, p.lon)
            val ok = when {
                spanning -> true
                rampFound -> false
                // 対面通行の道路: 片方の車線だけの施設（「上り」「下り」・反対側にも同じ名前の区域）は左側の向きだけ。そのほかは両方向
                e.attr.bidirectional -> !info.oneSided() || p.lateral > 0
                p.lateral > 0 -> c.gap <= minGap + 60.0
                !sapa -> false
                // 右側: ほかに区域を左側に見る車線があれば、そちらの施設
                else -> cands.none { q -> q !== c && q.e.id != e.twin && !q.e.attr.bidirectional && q.p.lateral > 0 && q.gap <= c.gap + 30.0 }
            }
            if (!ok) continue
            any = true
            if (perEdge[e.id].none { it.facility === f && abs(it.offset - p.offset) < 50.0 }) perEdge[e.id].add(FacilityAnchor(f, e.id, p.offset))
        }
        return any
    }

    /** エッジの offset の前後（区域の大きさ＋80m）で、区域までのいちばん短い距離（10m おきに調べる） */
    private fun edgeGapNear(e: Edge, info: AreaInfo, offset: Double): Double {
        val from = max(0.0, offset - info.extent - 80.0)
        val to = min(e.length, offset + info.extent + 80.0)
        val p = DoubleArray(2)
        var best = Double.MAX_VALUE
        var off = from
        while (true) {
            e.pointAt(off, p)
            val d = distToArea(info, p[0], p[1])
            if (d < best) best = d
            if (best <= 0.0 || off >= to) break
            off = min(to, off + 10.0)
        }
        return best
    }

    /**
     * ランプと区域の関係（v2.24）。
     *  - [TOUCH_ENTER]: ランプが区域の中で終わる・区域のすぐそば（40m 以内）で行き止まりになる
     *    （区域の中の通路が道路のデータに無い。湾岸長島PA など）。行き止まりは、いちばん近い区域のものだけで、
     *    行き先（destination）がほかの所（「国道23号」など）のランプは入れない（IC のランプが地図データの端で切れているもの）
     *  - [TOUCH_PASS]: 区域の中を通り抜ける（談合坂SA の上り線の区域を通る、下り線のスマート IC のランプなど）
     *  - [TOUCH_NEAR]: 区域のすぐそば（8m 以内）を通る。ノードだけの区域は中心から [Params.areaNearLinkDist] 以内
     *  - 0: 関係なし
     */
    private fun touchLevel(graph: RoadGraph, e: Edge, info: AreaInfo, params: Params): Int {
        val a = info.area
        if (a.rings.isEmpty()) {
            for (i in 0 until e.pointCount) {
                if (Geo.distance(e.lat[i], e.lon[i], a.centerLat, a.centerLon) < params.areaNearLinkDist) return TOUCH_NEAR
            }
            return 0
        }
        if (Geo.distance(e.lat[0], e.lon[0], a.centerLat, a.centerLon) > info.radius + e.length + 60.0) return 0
        val end = graph.vertices[e.to]
        val endD = distToArea(info, end.lat, end.lon)
        if (endD <= 1.0) return TOUCH_ENTER
        if (endD <= 40.0 && graph.outEdges(e.to).none { it != e.twin }) {
            // 隣り合う区域（上下線の SA が並ぶ所など）では、行き止まりがいちばん近い区域のものだけ
            val dest = e.attr.destination
            val destOk = dest == null || FacilityNameParser.restKey(dest).contains(info.nameKey)
            if (destOk && info.neighbors.none { it.resolved() !== info && distToArea(it, end.lat, end.lon) < endD }) return TOUCH_ENTER
        }
        // 端の点がポリゴンの外でも、途中で横切るものを拾う（15m おき）
        val p = DoubleArray(2)
        var off = 0.0
        var near = false
        while (true) {
            e.pointAt(off, p)
            val d = distToArea(info, p[0], p[1])
            if (d <= 0.0) return TOUCH_PASS
            if (d <= 8.0) near = true
            if (off >= e.length) break
            off = min(e.length, off + 15.0)
        }
        return if (near) TOUCH_NEAR else 0
    }

    /** 点から区域までの距離 [m]（中なら 0。ノードだけの区域は中心から） */
    private fun distToArea(info: AreaInfo, lat: Double, lon: Double): Double {
        val a = info.area
        val dc = Geo.distance(lat, lon, a.centerLat, a.centerLon)
        if (a.rings.isEmpty()) return dc
        if (dc > info.radius + 2000.0) return dc - info.radius
        if (a.contains(lat, lon)) return 0.0
        val kx = Geo.metersPerDegLon(lat)
        val ky = Geo.metersPerDegLat(lat)
        var best = Double.MAX_VALUE
        for (r in a.rings) {
            val n = r.lat.size
            if (n == 0) continue
            if (n == 1) {
                best = min(best, Geo.distance(lat, lon, r.lat[0], r.lon[0]))
                continue
            }
            for (i in 0 until n - 1) {
                val ax = (r.lon[i] - lon) * kx
                val ay = (r.lat[i] - lat) * ky
                val bx = (r.lon[i + 1] - lon) * kx
                val by = (r.lat[i + 1] - lat) * ky
                val dx = bx - ax
                val dy = by - ay
                val l2 = dx * dx + dy * dy
                val t = if (l2 < 1e-9) 0.0 else ((-ax * dx - ay * dy) / l2).coerceIn(0.0, 1.0)
                val px = ax + t * dx
                val py = ay + t * dy
                best = min(best, sqrt(px * px + py * py))
            }
        }
        return best
    }

    // ------------------------------------------------------------------ オービス

    /**
     * オービスを車線に付ける。
     *
     * 地図データ（HWDB）のオービスには、作成のときに決めた車の進む方位（[CameraTags.BEARING]）が付いている（v2.30）。
     * 方位があれば、その向きの車線のうちいちばん近い 1 本だけに付ける。
     * 方位が無いもの（対面通行の道路で向きの分からないもの・オンラインで取得した地図・v2.29 までの地図データ）は、
     * 道路の上のノードはその道路に、道路の横のものは左側の車線に付ける。
     */
    private fun anchorCamera(
        graph: RoadGraph,
        nodeId: Long,
        node: OsmNode,
        occs: List<Occ>?,
        perEdge: Array<MutableList<FacilityAnchor>>,
        params: Params
    ) {
        val tags = node.tags
        val user = nodeId < 0 || tags["source"] == "user"
        val semi = tags[CameraTags.KIND] == CameraTags.SEMI
        val f = Facility(
            id = "c$nodeId", type = FacilityType.CAMERA,
            baseName = (nameOf(tags)?.takeIf { it != "オービス" } ?: if (semi) "半固定式オービス" else "速度取締機"),
            rawName = nameOf(tags) ?: "", lat = node.lat, lon = node.lon,
            etcOnly = false, etcReason = null, exitRef = null, destination = null
        )
        f.maxspeedKmh = RoadAttr.parseMaxspeed(tags["maxspeed"])
        f.cameraType = tags["camera:type"] ?: tags["speed_camera:type"] ?: tags["enforcement:type"] ?: tags["type:ja"]
        f.userDefined = user
        f.semiFixed = semi
        f.positionErrorM = tags[CameraTags.ACCURACY]?.toIntOrNull()
        f.checkedYm = tags[CameraTags.CHECKED]
        f.supplemented = nodeId >= CameraCatalog.ID_BASE
        val dirTag = tags["direction"]?.trim()?.lowercase()
        val built = tags[CameraTags.BEARING]?.toDoubleOrNull()
        // 道路の上のノード
        val spots = occs?.filter { isAnchorSpot(graph, it) } ?: emptyList()
        if (spots.isNotEmpty()) {
            fun brg(o: Occ): Double = graph.edges[o.edge].let { it.bearingAt(it.cum[o.index]) }
            var use = when {
                built != null -> spots.filter { abs(Geo.diffDeg(brg(it), built)) <= 60.0 }
                dirTag == "forward" -> spots.filter { graph.edges[it.edge].forwardOnWay }
                dirTag == "backward" -> spots.filter { !graph.edges[it.edge].forwardOnWay }
                else -> {
                    // 数字の direction（機械の向き）。一方通行の車線と合わないときは使わない（車線の向きの方が確か）
                    val b = CameraTags.travelBearing(dirTag)
                    if (b == null) spots else spots.filter { abs(Geo.diffDeg(brg(it), b)) <= 60.0 }.ifEmpty { spots }
                }
            }
            // 分岐の地点にある 1 つのオービスを、本線とランプの両方には付けない
            if (built != null && use.any { !graph.edges[it.edge].attr.isLink }) use = use.filter { !graph.edges[it.edge].attr.isLink }
            for (o in use) perEdge[o.edge].add(FacilityAnchor(f, o.edge, graph.edges[o.edge].cum[o.index]))
            if (use.isNotEmpty()) return
        }
        // 道路の外（路側・門型）に登録されたもの・位置を計算したもの → 近くの車線へ
        val radius = if (user) params.userCameraRadius else params.cameraRadius
        val near = graph.nearby(node.lat, node.lon, radius)
        val userBearing = tags["user:bearing"]?.toDoubleOrNull()
        val bearing = built ?: userBearing ?: CameraTags.travelBearing(dirTag)
        if (bearing != null && !user) {
            // 1 つのオービスは 1 本の車線に（ランプと本線がほとんど同じ近さなら本線）
            val p = near.filter { abs(Geo.diffDeg(graph.edges[it.edge].bearingAt(it.offset), bearing)) <= 60.0 }
                .minByOrNull { it.dist + if (graph.edges[it.edge].attr.isLink) 8.0 else 0.0 }
            if (p != null) {
                perEdge[p.edge].add(FacilityAnchor(f, p.edge, p.offset))
                return
            }
            if (built != null) return
        }
        val best = HashMap<Long, EdgeProjection>() // (wayId, 向き) ごとに最近傍
        for (p in near) {
            val e = graph.edges[p.edge]
            val ok = if (user && userBearing != null) {
                abs(Geo.diffDeg(e.bearingAt(p.offset), userBearing)) < 45.0
            } else {
                // 日本の取締機は進行方向の左側か車線の上 → 右側に離れているものは対向車線用
                p.lateral >= -8.0
            }
            if (!ok) continue
            val key = (e.wayId shl 1) or (if (e.forwardOnWay) 1L else 0L)
            val prev = best[key]
            if (prev == null || p.dist < prev.dist) best[key] = p
        }
        if (best.isEmpty()) return
        // 上下線とも候補になった場合（中央分離帯付近）は、方位指定が無ければ最も近い車線だけ
        val list = if (userBearing == null && best.size > 1 && best.values.map { graph.edges[it.edge].attr.isLink }.all { !it }) {
            listOf(best.values.minByOrNull { it.dist }!!)
        } else best.values.toList()
        for (p in list) perEdge[p.edge].add(FacilityAnchor(f, p.edge, p.offset))
    }

    // ------------------------------------------------------------------ helpers

    fun nameOf(tags: Map<String, String>): String? =
        (tags["name:ja"] ?: tags["name"] ?: tags["official_name"])?.trim()?.takeIf { it.isNotEmpty() }

    /** エッジ終端のノードは後続エッジの始点として現れるので重複させない */
    private fun isAnchorSpot(graph: RoadGraph, o: Occ): Boolean {
        val e = graph.edges[o.edge]
        return o.index < e.pointCount - 1 || graph.outEdges(e.to).isEmpty()
    }

    fun isEtcOnlyToll(tags: Map<String, String>): Boolean {
        if (tags["payment:cash"] == "no") return true
        if (tags["payment:coins"] == "no" && tags["payment:notes"] == "no") return true
        val etcTag = tags["payment:etc"]
        if (etcTag == "only" || etcTag == "exclusive") return true
        val text = listOfNotNull(tags["name"], tags["name:ja"], tags["description"], tags["note"]).joinToString(" ")
        return text.contains("ETC専用") || text.contains("ＥＴＣ専用")
    }

    /** 2 つの道路属性が別路線か（名称・路線番号の両方で判定） */
    fun differentRoad(a: RoadAttr, b: RoadAttr): Boolean {
        val na = a.normName
        val nb = b.normName
        if (na != null && nb != null && na != nb) return true
        val ra = a.normRefs
        val rb = b.normRefs
        if (ra.isNotEmpty() && rb.isNotEmpty() && ra.none { it in rb }) return true
        return false
    }

    private fun analyzeExit(
        graph: RoadGraph,
        vertex: Int,
        mainAttr: RoadAttr,
        mainBearing: Double,
        data: OsmDataSet,
        areas: List<AreaInfo>,
        params: Params
    ): ExitInfo {
        val v = graph.vertices[vertex]
        val outs = graph.outEdges(vertex)
        val exitEdges = outs.filter { graph.edges[it].attr.isLink }
        if (exitEdges.isEmpty()) {
            // 本線同士の分岐（JCT で本線が 2 方向に分かれる形）
            val other = outs.map { graph.edges[it] }.firstOrNull { !it.attr.isLink && differentRoad(it.attr, mainAttr) }
            return ExitInfo(
                if (other != null) FacilityType.JCT else null, null, false, null,
                other?.attr?.destination, other?.attr?.displayName, null,
                otherRoadHighway = other != null && !other.attr.generalRoad
            )
        }
        val nearAreas = areas.filter {
            it.resolved() != null && abs(it.area.centerLat - v.lat) < 0.03 && abs(it.area.centerLon - v.lon) < 0.04 &&
                Geo.distance(it.area.centerLat, it.area.centerLon, v.lat, v.lon) < 3000.0 + it.radius
        }
        val destination = exitEdges.firstNotNullOfOrNull { graph.edges[it].attr.destination }
        val linkName = exitEdges.firstNotNullOfOrNull { graph.edges[it].attr.name }
        // 同じ本線の先（ランプがここへ戻るなら、別の道路への分岐ではない）
        val forward = forwardMainLine(graph, vertex, mainAttr, mainBearing, params.rejoinSearchDist)

        // 区域に入る（中で終わる）ランプの SA・PA と、通り抜ける・そばを通るだけの SA・PA（同じ本線へ戻るときだけ使う）
        var touchedSapa: AreaInfo? = null
        var passedSapa: AreaInfo? = null
        val touchedOther = LinkedHashSet<AreaInfo>()
        var otherRoad: RoadAttr? = null
        var deadEnd = false
        var rejoins = false
        val deadEnds = ArrayList<Int>()
        var etcOnly = false
        var etcReason: String? = null
        val visited = HashSet<Int>()
        val queue = ArrayDeque<Pair<Int, Double>>()
        for (e in exitEdges) queue.add(e to 0.0)
        while (queue.isNotEmpty()) {
            val (eid, d) = queue.removeFirst()
            if (!visited.add(eid)) continue
            val e = graph.edges[eid]
            for (info in nearAreas) {
                if (touchedSapa != null && info.kind == AreaKind.SAPA) continue
                val level = touchLevel(graph, e, info, params)
                if (level == 0) continue
                val r = info.resolved() ?: continue
                if (r.kind == AreaKind.SAPA) {
                    if (level == TOUCH_ENTER) touchedSapa = r else if (passedSapa == null) passedSapa = r
                } else {
                    touchedOther.add(r)
                }
            }
            for (nid in e.nodeIds) {
                val tb = data.tollBooths[nid] ?: continue
                if (isEtcOnlyToll(tb.tags)) {
                    etcOnly = true
                    etcReason = "出口料金所がETC専用（" + (nameOf(tb.tags) ?: "料金所") + "）"
                }
            }
            val nexts = graph.outEdges(e.to)
            if (nexts.isEmpty() || nexts.all { it == e.twin }) {
                deadEnd = true
                deadEnds.add(e.to)
                continue
            }
            for (n in nexts) {
                if (n == e.twin) continue
                val ne = graph.edges[n]
                if (ne.attr.isLink) {
                    val nd = d + e.length
                    if (nd < params.linkSearchMaxDist) queue.add(n to nd)
                } else if (n in forward) {
                    rejoins = true
                } else if (differentRoad(ne.attr, mainAttr)) {
                    if (otherRoad == null) otherRoad = ne.attr
                }
            }
        }
        // ランプが入る区域: SA・PA はランプが区域の中で終わるとき（通り抜けるだけなら、同じ本線へ戻るときだけ。
        // 反対車線の PA の中を通るスマート IC のランプなどを除く）、そのほか（道の駅など）はランプが区域の中（すぐそば）で終わるときだけ。
        // SA・PA の区域を通らなくても、ランプが SA・PA のすぐそばで終わる（駐車場の中の道が無い）ならその SA・PA
        var reached: AreaInfo? = touchedSapa
        if (reached == null && deadEnds.isNotEmpty()) {
            var bestD = Double.MAX_VALUE
            for (vx in deadEnds) {
                val p = graph.vertices[vx]
                for (info in nearAreas) {
                    val r = info.resolved() ?: continue
                    val node = info.area.rings.isEmpty()
                    val lim = if (r.kind == AreaKind.SAPA) (if (node) 220.0 else 150.0) else (if (node) 120.0 else 40.0)
                    val d = distToArea(info, p.lat, p.lon)
                    if (d <= lim && d < bestD) {
                        bestD = d
                        reached = r
                    }
                }
            }
        }
        // 区域を通って同じ本線へ戻る（駐車場の中の道もランプとして登録されている）
        if (reached == null && rejoins) reached = passedSapa ?: touchedOther.firstOrNull()
        val type = when {
            reached != null -> reached.facility.type
            otherRoad != null && !deadEnd -> FacilityType.JCT
            otherRoad != null && deadEnd -> FacilityType.IC // 一般道へも出られるランプ（IC と JCT の複合）
            deadEnd -> FacilityType.IC
            else -> null
        }
        return ExitInfo(
            type, reached, etcOnly, etcReason, destination, otherRoad?.displayName, linkName,
            otherRoadHighway = otherRoad != null && !otherRoad.generalRoad,
            rejoins = rejoins
        )
    }

    /**
     * 頂点 vertex から同じ路線の本線を進行方向（mainBearing の向き）へ dist までたどったエッジの集合。
     * ランプがこの中へ戻るなら、SA・PA の出入口や並行する車線（v2.24: 名前が途中で変わる路線
     * 「伊勢湾岸自動車道 → 新東名高速道路」の SA へのランプを JCT としていた）
     */
    private fun forwardMainLine(graph: RoadGraph, vertex: Int, mainAttr: RoadAttr, mainBearing: Double, dist: Double): Set<Int> {
        val set = HashSet<Int>()
        val queue = ArrayDeque<Pair<Int, Double>>()
        for (id in graph.outEdges(vertex)) {
            val e = graph.edges[id]
            if (e.attr.isLink || !sameRoute(e.attr, mainAttr)) continue
            if (abs(Geo.diffDeg(e.startBearing, mainBearing)) > 90.0) continue
            queue.add(id to 0.0)
        }
        while (queue.isNotEmpty()) {
            val (id, d) = queue.removeFirst()
            if (!set.add(id)) continue
            val e = graph.edges[id]
            val nd = d + e.length
            if (nd >= dist) continue
            for (n in graph.outEdges(e.to)) {
                if (n == e.twin) continue
                val ne = graph.edges[n]
                if (ne.attr.isLink || !sameRoute(ne.attr, mainAttr)) continue
                if (abs(Geo.diffDeg(ne.startBearing, e.endBearing)) > 100.0) continue
                queue.add(n to nd)
            }
        }
        return set
    }

    private fun areaExtent(a: OsmArea): Double = min(areaRadius(a), 450.0)

    /** 中心から外周までの最大距離 [m] */
    private fun areaRadius(a: OsmArea): Double {
        var m = 0.0
        for (r in a.rings) for (i in r.lat.indices) {
            m = maxOf(m, Geo.distance(a.centerLat, a.centerLon, r.lat[i], r.lon[i]))
        }
        return m
    }

    /** 名前の同じ区域（2.5km 以内でいちばん近いもの。「牧の原」と「牧之原」のような書き方の違いは同じとみなす） */
    private fun findAreaByName(infos: List<AreaInfo>, base: String, lat: Double, lon: Double): AreaInfo? {
        val key = FacilityNameParser.restKey(base)
        var best: AreaInfo? = null
        var bestD = 2500.0
        for (info in infos) {
            if (info.kind == AreaKind.UNNAMED || info.aliasOf != null) continue
            val a = info.area
            if (abs(a.centerLat - lat) > 0.03 || abs(a.centerLon - lon) > 0.04) continue
            if (info.nameKey != key) continue
            val d = Geo.distance(lat, lon, a.centerLat, a.centerLon)
            if (d < bestD) {
                bestD = d
                best = info
            }
        }
        return best
    }

    private fun assignPois(
        data: OsmDataSet,
        infos: List<AreaInfo>,
        params: Params
    ) {
        if (infos.isEmpty()) return
        for (p in data.pois.values) {
            val amenity = amenityOf(p.tags) ?: continue
            var target: AreaInfo? = null
            var bestD = params.poiAreaRadius
            for (info in infos) {
                val a = info.area
                if (abs(a.centerLat - p.lat) > 0.006 || abs(a.centerLon - p.lon) > 0.008) continue
                if (a.contains(p.lat, p.lon)) {
                    target = info
                    break
                }
                val d = Geo.distance(p.lat, p.lon, a.centerLat, a.centerLon)
                if (d < bestD) {
                    bestD = d
                    target = info
                }
            }
            val f = target?.facility ?: continue
            f.amenities.add(amenity)
            val name = nameOf(p.tags)
            val brand = p.tags["brand:ja"] ?: p.tags["brand"]
            val info = PoiInfo(amenity, name, brand?.takeIf { it != name }, p.tags["opening_hours"])
            if (f.pois.none { it.amenity == info.amenity && it.name == info.name && it.brand == info.brand }) f.pois.add(info)
        }
    }

    fun amenityOf(tags: Map<String, String>): Amenity? {
        when (tags["amenity"]) {
            "fuel" -> return Amenity.GAS
            "charging_station" -> return Amenity.EV
            "restaurant" -> return Amenity.RESTAURANT
            "fast_food", "food_court", "cafe" -> return Amenity.SNACK
            "toilets" -> return Amenity.TOILET
            "shower" -> return Amenity.SHOWER
            "atm", "bank" -> return Amenity.ATM
            "information" -> return Amenity.INFO
        }
        val shop = tags["shop"]
        if (shop != null && shop != "vacant" && shop != "no") {
            return if (shop == "convenience") Amenity.CONVENIENCE else Amenity.SHOP
        }
        when (tags["tourism"]) {
            "information" -> {
                val kind = tags["information"]
                return if (kind == null || kind == "office" || kind == "visitor_centre" || kind == "terminal") Amenity.INFO else null
            }
            "hotel", "motel", "guest_house" -> return Amenity.HOTEL
        }
        if (tags["leisure"] == "dog_park") return Amenity.DOG_RUN
        return null
    }
}
