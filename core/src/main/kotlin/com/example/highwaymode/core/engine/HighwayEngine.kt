package com.example.highwaymode.core.engine

import com.example.highwaymode.core.eta.DriverProfile
import com.example.highwaymode.core.eta.EtaPredictor
import com.example.highwaymode.core.eta.EtaResult
import com.example.highwaymode.core.eta.EtaSmoother
import com.example.highwaymode.core.eta.RouteProfile
import com.example.highwaymode.core.eta.SpeedLimitModel
import com.example.highwaymode.core.eta.TrafficTracker
import com.example.highwaymode.core.facility.Amenity
import com.example.highwaymode.core.facility.Facility
import com.example.highwaymode.core.facility.FacilityType
import com.example.highwaymode.core.geo.Geo
import com.example.highwaymode.core.graph.RoadGraph
import com.example.highwaymode.core.heading.CompassMountCalibrator
import com.example.highwaymode.core.heading.HeadingFilter
import com.example.highwaymode.core.match.MapMatcher
import com.example.highwaymode.core.match.MatchStatus
import com.example.highwaymode.core.model.GpsFix
import com.example.highwaymode.core.model.HeadingObs
import com.example.highwaymode.core.osm.TileId
import com.example.highwaymode.core.route.NavGuide
import com.example.highwaymode.core.route.NavHint
import com.example.highwaymode.core.route.NavMatch
import com.example.highwaymode.core.route.RouteAhead
import com.example.highwaymode.core.route.RouteAheadBuilder
import com.example.highwaymode.core.route.RouteEnd
import com.example.highwaymode.core.route.UpcomingFacility
import com.example.highwaymode.core.speed.InertialSpeed
import com.example.highwaymode.core.speed.SpeedFilter
import com.example.highwaymode.core.traffic.EdgeTraffic
import com.example.highwaymode.core.traffic.ExtTraffic
import com.example.highwaymode.core.traffic.JamModel
import com.example.highwaymode.core.traffic.JamSpan
import com.example.highwaymode.core.traffic.JamTracker
import com.example.highwaymode.core.traffic.TrafficData
import com.example.highwaymode.core.traffic.TrafficKind
import com.example.highwaymode.core.traffic.TrafficMapper
import com.example.highwaymode.core.traffic.TrafficQuery
import com.example.highwaymode.core.vehicle.TollCardState
import com.example.highwaymode.core.vehicle.VehicleState
import com.example.highwaymode.core.vehicle.VehicleYawCalibrator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class EngineConfig(
    val maxRouteLength: Double = 150_000.0,
    val maxFacilities: Int = 30,
    /**
     * GPS の測位が届かなくなってから推測航法に入るまでの最短の時間 [s]。測位の届く間隔に合わせて長くする（[GpsReception]。v2.24）。
     * v2.23 までは測った時刻から 2.2 秒で、測位の遅れの大きい端末では毎秒の測位でも推測航法に出入りしていた
     */
    val drStartAfterSec: Double = 2.6,
    val outputIntervalSec: Double = 1.0,
    val routeRefreshSec: Double = 8.0
)

/**
 * ハイウェイモードの中核。センサー・GPS・地図を統合して画面表示用スナップショットを作る。
 * Android には依存しない（JVM 単体テスト・シミュレーションで検証可能）。
 * スレッド安全ではないので、すべての呼び出しを同じスレッドから行うこと。
 *
 * 時刻 t はすべて elapsedRealtimeNanos 基準。
 */
class HighwayEngine(val config: EngineConfig = EngineConfig()) {

    val heading = HeadingFilter()
    val compass = CompassMountCalibrator()
    val speedFilter = SpeedFilter()
    /** GPS も車速信号も無い間の車速の推定（v2.27） */
    val inertial = InertialSpeed()
    val driver = DriverProfile()
    val eta = EtaPredictor(driver)
    private val etaSmoother = EtaSmoother()

    /** 近くまで来た、おおよその位置のオービス（計算上の位置に着くときの走行距離と、そのときの進む方位。v2.30） */
    private class PassingCamera(val view: FacilityView, val odometer: Double, val bearing: Double)
    private var passingCam: PassingCamera? = null

    // ---- 通過した IC（v2.17）: 同じ IC の入口側などが、通過した直後にもう一度出ないように
    private class PassedIc(val key: String, val odometer: Double, val bearing: Double)
    private val passedIcs = ArrayList<PassedIc>()
    /** いちばん近い前方の IC（id・名前・距離・そのときの積算距離）。次の更新で消えていて、その位置を過ぎていたら通過とみなす */
    private var approachIcId: String? = null
    private var approachIcKey = ""
    private var approachIcDist = 0.0
    private var approachIcOdo = 0.0
    private val traffic = TrafficTracker()
    private val routeBuilder = RouteAheadBuilder(config.maxRouteLength, 60)

    var graph: RoadGraph = RoadGraph.empty()
        private set
    val matcher = MapMatcher(graph)

    // ---- 取付姿勢
    private val up = DoubleArray(3)
    private val gravityRaw = DoubleArray(3)
    private var upValid = false
    private val upRef = DoubleArray(3)
    private var upRefValid = false
    private var upDeviateSince = Long.MIN_VALUE
    var mountAxis = CompassMountCalibrator.AXIS_UNKNOWN
        private set

    // ---- ジャイロ
    private var lastGyroT = Long.MIN_VALUE
    private var yawAbsEmaDeg = 0.0
    private var gyroIntervalSum = 0.0
    private var gyroIntervalDt = 0.0

    // ---- 停止検出
    private val still = StationaryDetector()
    var stationary = false
        private set
    private var stillRateSum = 0.0
    private var stillRateN = 0
    private var stillSince = Long.MIN_VALUE
    private var lastBiasUpdateT = Long.MIN_VALUE

    // ---- 加速度
    private var lastAccelT = Long.MIN_VALUE

    // ---- コンパス
    private var compassAxisHeading = Double.NaN
    private var compassT = Long.MIN_VALUE
    private var compassMagOk = false
    private var lastCompassUpdateT = Long.MIN_VALUE
    /** 磁気偏角 [deg]（東偏正。日本は約 -5〜-10°）。ホスト側で GeomagneticField から設定 */
    var declinationDeg = -7.5

    // ---- GPS
    var lastFix: GpsFix? = null
        private set
    /** 最後の良い測位の、受信機が測った時刻（推測航法で位置を進める起点） */
    private var lastGoodFixT = Long.MIN_VALUE
    /** 最後の良い測位が車の GPS か */
    private var lastGoodFromVehicle = false
    /** GPS の受信状態（受信中・途切れた）の判定。届いた時刻で数える（v2.24） */
    val gpsReception = GpsReception(minTimeoutSec = config.drStartAfterSec)
    /** 周期処理の時刻と間隔（処理が詰まって遅れた回を見分ける。v2.24） */
    private var lastTickT = Long.MIN_VALUE
    private var tickGapSec = 0.25
    /** 速度の出どころの表示（「車速信号」「GPS」「推定」）。3 秒続いたら切り替える（v2.24） */
    private var speedSrcShown: String? = null
    private var speedSrcCand: String? = null
    private var speedSrcCandSince = Long.MIN_VALUE
    private var lastFixSpeed = Double.NaN
    private var lastFixSpeedT = Long.MIN_VALUE
    private var lastDrT = Long.MIN_VALUE
    private var lastMapHeadingT = Long.MIN_VALUE
    private var lastLearnT = Long.MIN_VALUE

    // ---- 経路・ETA
    var route: RouteAhead? = null
        private set
    private var profile: RouteProfile? = null
    private var routeBuiltT = Long.MIN_VALUE
    private var lastOutputT = Long.MIN_VALUE
    private var lastTrafficT = Long.MIN_VALUE
    private var currentProgress = Double.NaN
    var lastEta: EtaResult? = null
        private set

    // ---- 外部の交通情報（HERE / TomTom / Google）
    /** いまの交通情報（新しい道路グラフへの対応づけを作業スレッドで先に済ませるため、ほかのスレッドからも読む） */
    @Volatile
    var trafficData: TrafficData? = null
        private set
    private var edgeTraffic: EdgeTraffic? = null
    /** 渋滞の最後尾の動き（取得のたびに前回と照合） */
    private val jamTracker = JamTracker()
    /** いまの経路上の渋滞（経路・交通情報が変わったときだけ作り直す） */
    private var jamSpans: List<JamSpan> = emptyList()
    private var jamSpansFor: TrafficMapper.RouteTraffic? = null
    private var routeTraffic: TrafficMapper.RouteTraffic? = null
    private var routeTrafficFor: RouteAhead? = null
    /** 交通情報の取得状況（ホストが設定。例:「渋滞情報: API キー未設定」） */
    var trafficMessage: String? = null
    /** 取得・照合の様子（開発者向け設定の「渋滞情報（確認用）」。v2.23） */
    private var trafficDiag: List<String> = emptyList()

    // ---- 車両（Android Auto）
    val vehicle = VehicleState()
    private val vehicleYaw = VehicleYawCalibrator()
    /** 診断用 */
    val vehicleYawCalibrator: VehicleYawCalibrator get() = vehicleYaw
    private var vehicleYawWasActive = false
    /** 車両ジャイロ使用中のスマホのジャイロのバイアス（切替時の推定値で固定） */
    private var phoneBias = Double.NaN
    private var lastVehicleUpdateT = Long.MIN_VALUE
    private var lastInertialVehicleT = Long.MIN_VALUE
    private var lastScaleLearnT = Long.MIN_VALUE
    private var lastGpsBearing = Double.NaN
    private var lastGpsBearingT = Long.MIN_VALUE

    // ---- SA/PA 停車中の表示保持
    private var lastOnSnapshot: HighwaySnapshot? = null
    private var lastOnT = Long.MIN_VALUE

    // ---- 状態
    /** 取得中のタイル数（ホストが設定） */
    var loadingTiles = 0
    /** データ取得に関するメッセージ（ホストが設定） */
    var dataMessage: String? = null

    // ---- カーナビ（Google マップなど）の案内との連携
    /** 次の案内（ナビ中でなければ null） */
    var navHint: NavHint? = null
        private set
    private var navHintT = Long.MIN_VALUE
    /** 前方経路をナビに合わせた結果（経路を作るたびに決める） */
    private var navMatch: NavMatch? = null
    /** 積算の走行距離 [m]（案内地点までの距離を、受け取ってから進んだ分だけ減らすため） */
    var odometerM = 0.0
        private set
    private var odoT = Long.MIN_VALUE

    /**
     * カーナビの次の案内を受け取る（カーナビのアプリの通知から。source はアプリの名前）。text が空ならナビ終了。
     * 案内の内容が変わったら前方経路を作り直す（距離だけの更新では作り直さない）。
     */
    fun setNavInstruction(text: String?, distanceM: Double?, t: Long, source: String = "Google マップ") {
        if (text.isNullOrBlank()) {
            if (navHint != null) {
                navHint = null
                navMatch = null
                route = null
            }
            return
        }
        val prev = navHint
        val h = NavHint(text, distanceM, odometerM, source)
        navHint = h
        navHintT = t
        if (prev == null || prev.norm != h.norm) route = null
    }

    /** 通過した IC を覚えるときの名前（種別と名前。出口なしの写しも同じ名前になる） */
    private fun passKey(f: Facility): String = f.type.name + "|" + f.baseName

    /**
     * いちばん近い前方の IC を覚えておき、次の更新でそれが一覧から消えていて、その位置を走り過ぎていたら「通過した」とみなす（v2.17）。
     * 経路の作り直しなどで一時的に消えただけ（まだ手前）のときは通過にしない
     */
    private fun notePassedIc(nearest: UpcomingFacility?, shownIds: Set<String>, progress: Double, bearing: Double) {
        val prevId = approachIcId
        if (prevId != null && prevId !in shownIds && approachIcDist < 1000.0 &&
            odometerM - approachIcOdo >= approachIcDist - 80.0
        ) {
            passedIcs.removeAll { it.key == approachIcKey }
            passedIcs.add(PassedIc(approachIcKey, odometerM, bearing))
            approachIcId = null
        }
        if (nearest != null) {
            approachIcId = nearest.facility.id
            approachIcKey = passKey(nearest.facility)
            approachIcDist = nearest.distance - progress
            approachIcOdo = odometerM
        } else if (approachIcId != null && approachIcId !in shownIds && odometerM - approachIcOdo > approachIcDist + 500.0) {
            approachIcId = null
        }
    }

    /**
     * おおよその位置のオービスは、計算上の位置を過ぎても、誤差の分だけ走るまで距離 0 のまま残す（v2.30）。
     * 実際の機械がその先にあるのに「もう過ぎた」と見えないように。次のオービスが近い（2km 以内）ときは、そちらを出す
     */
    private fun keepPassingCamera(cams: MutableList<FacilityView>, bearing: Double, wallMs: Long) {
        val near = cams.firstOrNull()
        val p = passingCam
        if (near?.positionErrorM != null && near.distanceM < 300.0) {
            passingCam = PassingCamera(near, odometerM + near.distanceM, bearing)
        } else if (p != null) {
            val past = odometerM - p.odometer
            // まだ手前なのに前方から消えた = 別の道に入った
            val gone = past < -100.0 || past > (p.view.positionErrorM ?: 0) || abs(Geo.diffDeg(bearing, p.bearing)) > 60.0
            if (gone) passingCam = null
            else if (past >= 0.0 && cams.none { it.distanceM < 2000.0 || it.id == p.view.id }) cams.add(0, p.view.at(0.0, wallMs, 0.0))
        }
    }

    /** 新しい案内（10 分以上更新されない案内は使わない） */
    private fun freshNavHint(t: Long): NavHint? {
        val h = navHint ?: return null
        return if (navHintT != Long.MIN_VALUE && t - navHintT < NAV_STALE_NANOS) h else null
    }

    /** 前方経路を作る。カーナビの案内があれば、JCT の乗り換え先・降りる IC を案内に合わせる */
    private fun buildRoute(edge: Int, offset: Double, t: Long): RouteAhead {
        val base = routeBuilder.build(graph, edge, offset)
        val h = freshNavHint(t)
        if (h == null) {
            navMatch = null
            return base
        }
        val dNow = h.distanceNow(odometerM)
        val plan = NavGuide.plan(base, h, dNow)
        val rt = if (plan.chooser != null) routeBuilder.build(graph, edge, offset, plan.chooser) else base
        navMatch = NavGuide.match(rt, h, plan, dNow)
        return rt
    }

    var generalRoadMode: Boolean = false
        set(value) {
            field = value
            matcher.suppressed = value
            if (value) {
                route = null
                profile = null
            }
        }
    var snapshot: HighwaySnapshot = HighwaySnapshot.initial(0)
        private set

    /** GPS も車速信号も無く、[inertial] の車速を使っている */
    var estimating = false
        private set

    // ------------------------------------------------------------------ 入力

    /**
     * @param ready 交通情報を [g] に対応づけておいたもの（[TrafficMapper.annotate]。計算が少し重いので、呼ぶ側が作業スレッドで
     *   先に済ませておける。いまの交通情報と違えば、ここで計算し直す。v2.30）
     */
    fun setGraph(g: RoadGraph, ready: EdgeTraffic? = null) {
        graph = g
        matcher.setGraph(g)
        route = null
        profile = null
        routeTraffic = null
        routeTrafficFor = null
        edgeTraffic = mapTraffic(g, trafficData, ready)
    }

    private fun mapTraffic(g: RoadGraph, data: TrafficData?, ready: EdgeTraffic?): EdgeTraffic? = when {
        data == null || g.isEmpty -> null
        ready != null && ready.data === data && ready.graphGeneration == g.generation -> ready
        else -> TrafficMapper.annotate(g, data)
    }

    // ------------------------------------------------------------------ 交通情報

    /** 取得した交通情報を設定する（null で消去）。[ready] は [setGraph] と同じ */
    fun setTraffic(data: TrafficData?, ready: EdgeTraffic? = null) {
        trafficData = data
        edgeTraffic = mapTraffic(graph, data, ready)
        routeTraffic = null
        routeTrafficFor = null
        jamSpansFor = null
        if (data == null) {
            jamTracker.clear()
            trafficDiag = emptyList()
            return
        }
        // 前回の取得結果と照合して、渋滞の最後尾が伸びているか・縮んでいるかを求める
        val rt = route
        val pf = profile
        val et = edgeTraffic
        val routeOk = rt != null && pf != null && et != null && rt.graphGeneration == graph.generation
        if (routeOk) {
            try {
                val rtf = TrafficMapper.forRoute(rt!!, graph, et!!, pf!!.cell)
                jamTracker.update(rt, graph, JamModel.spans(rtf, rt, graph, null), data.fetchedWallMs)
            } catch (e: Exception) {
                // 照合できなくても予測は続ける（伸び縮みは不明として扱う）
            }
        }
        trafficDiag = matchDiag(data, et, if (routeOk) rt else null)
    }

    /**
     * 確認用: 取得元の件数（[TrafficData.notes]）と、道路との照合の結果。
     * 「進む車線に」= いまの前方経路に載った件数、「ほかの車線や道路」= 反対車線・分岐の先などに載った件数、
     * 「道路と合わない」= どの車線にも載らなかった件数（多いときは照合がうまくいっていない）。
     */
    private fun matchDiag(data: TrafficData, et: EdgeTraffic?, rt: RouteAhead?): List<String> {
        val out = ArrayList<String>(data.notes)
        if (et == null) {
            out.add("照合: 地図データが読み込まれていません")
            return out
        }
        if (rt == null) {
            out.add("照合: 前方経路が未確定（高速道路の上で次に取得したときに照合します）")
            return out
        }
        val onRoute = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<com.example.highwaymode.core.traffic.TrafficItem, Boolean>())
        for (seg in rt.segments) et.spans[seg.edge]?.forEach { onRoute.add(it.item) }
        fun line(label: String, list: List<com.example.highwaymode.core.traffic.TrafficItem>) {
            if (list.isEmpty()) return
            val on = list.count { it in onRoute }
            val other = list.count { it !in onRoute && it in et.matched }
            out.add("照合（$label ${list.size} 件）: 進む車線に $on・ほかの車線や道路 $other・道路と合わない ${list.size - on - other}")
        }
        line("渋滞", data.items.filter { it.kind == TrafficKind.JAM })
        line("混雑", data.items.filter { it.kind == TrafficKind.SLOW })
        line("流れ", data.items.filter { it.kind == TrafficKind.FLOW })
        line("事故・工事・規制", data.items.filter { it.kind.isEvent })
        if (data.items.isEmpty()) out.add("照合: 経路の近くに情報はありません")
        return out
    }

    val trafficFetchedWallMs: Long? get() = trafficData?.fetchedWallMs

    /**
     * 交通情報の問い合わせ範囲（前方経路を 200m ごとに、最長 maxLength）。高速道路走行中でなければ null
     */
    fun trafficQuery(maxLength: Double = 100_000.0): TrafficQuery? {
        val rt = route ?: return null
        if (rt.graphGeneration != graph.generation || snapshot.status != EngineStatus.ON_HIGHWAY) return null
        val prog = if (currentProgress.isNaN()) 0.0 else currentProgress
        val end = min(rt.length, prog + maxLength)
        if (end - prog < 2000.0) return null
        val la = ArrayList<Double>()
        val lo = ArrayList<Double>()
        val br = ArrayList<Double>()
        val ds = ArrayList<Double>()
        val p = DoubleArray(2)
        var d = prog
        while (d <= end + 1e-6) {
            val si = rt.segmentIndexAt(d)
            if (si < 0) break
            val seg = rt.segments[si]
            val e = graph.edges[seg.edge]
            val off = (seg.startOffset + (d - seg.startDist)).coerceIn(0.0, e.length)
            e.pointAt(off, p)
            la.add(p[0]); lo.add(p[1]); br.add(e.smoothBearingAt(off)); ds.add(d - prog)
            if (d >= end) break
            d = min(end, d + 200.0)
        }
        if (la.size < 2) return null
        return TrafficQuery(la.toDoubleArray(), lo.toDoubleArray(), br.toDoubleArray(), ds.toDoubleArray(), end - prog)
    }

    /** 交通情報の重み: 10 分までは 1、30 分で 0 */
    private fun trafficWeight(wallMs: Long): Double {
        val td = trafficData ?: return 0.0
        val age = (wallMs - td.fetchedWallMs) / 1000.0
        return (1.0 - (age - 600.0) / 1200.0).coerceIn(0.0, 1.0)
    }

    // ------------------------------------------------------------------ 車両（Android Auto）

    /** 車速信号 [m/s]（生の車速・メーター表示速度のどちらか一方でも可） */
    fun onVehicleSpeed(t: Long, rawMs: Double?, displayMs: Double?) {
        vehicle.connected = true
        vehicle.setSpeed(t, rawMs, displayMs)
        if (!vehicle.speedFresh(t)) return
        if (lastVehicleUpdateT != Long.MIN_VALUE && t - lastVehicleUpdateT < 90_000_000L) return
        lastVehicleUpdateT = t
        speedFilter.updateSpeed(vehicle.correctedSpeed, vehicle.speedSigma())
        // GPS も車速信号も無いときのための学習（0.4 秒に 1 回で足りる）
        if (vehiclePrimary(t) && (lastInertialVehicleT == Long.MIN_VALUE || t - lastInertialVehicleT >= 400_000_000L)) {
            lastInertialVehicleT = t
            inertial.onSpeed(vehicle.correctedSpeed, vehicle.speedSigma(), t, fromVehicle = true)
        }
    }

    /** 車速信号が届いていて、倍率を学習済み（GPS より車速信号を主にする） */
    private fun vehiclePrimary(t: Long): Boolean = vehicle.speedFresh(t) && vehicle.scaleLearnedSec >= 30.0

    /** 車両のジャイロ [rad/s]（座標系は車種ごとに異なるので GPS の旋回と照合して軸を決める） */
    fun onVehicleGyro(t: Long, x: Double, y: Double, z: Double) {
        vehicle.connected = true
        val rate = vehicleYaw.onSample(t, x, y, z)
        if (vehicleYaw.active != vehicleYawWasActive) {
            vehicleYawWasActive = vehicleYaw.active
            phoneBias = if (vehicleYaw.active) heading.bias else Double.NaN
            heading.resetBias()
            heading.inflate(2.0 * Geo.DEG)
            stillRateSum = 0.0
            stillRateN = 0
        }
        if (rate == null) return
        if (stationary) {
            heading.holdStill(t)
            stillRateSum += rate
            stillRateN++
        } else {
            heading.predict(rate, t)
        }
    }

    /**
     * 電池の節約でセンサーを止めたとき。止まる直前の「停車中」の判定が残って
     * 速度が 0 に固定されないよう、判定材料を捨てる（再開後は GPS の方位から方位を取り直す）。
     */
    fun onSensorsPaused() {
        still.reset()
        inertial.onPause()
        stationary = false
        stillSince = Long.MIN_VALUE
        stillRateSum = 0.0
        stillRateN = 0
        lastAccelT = Long.MIN_VALUE
        upDeviateSince = Long.MIN_VALUE
    }

    /** 直近の GPS 測位の速度 [m/s]（無ければ NaN）。電池の節約の判定に使う */
    val lastGpsSpeedMs: Double get() = lastFixSpeed

    /**
     * 車両の GPS（スマホの測位が途切れているときだけ使う）。
     * v2.24 から、スマホの良い測位が届いた時刻で比べる（v2.23 までは測った時刻どうしを比べていて、
     * 車の GPS を使い始めると次の 2 回は使われず、その合間に推測航法に入っていた）
     */
    fun onVehicleLocation(fix: GpsFix) {
        vehicle.connected = true
        if (gpsReception.phoneStale(fix.receivedNanos)) onGps(fix)
    }

    fun setVehicleConnected(connected: Boolean) {
        vehicle.connected = connected
        if (!connected) {
            vehicle.reset()
            vehicleYaw.reset()
            if (vehicleYawWasActive) {
                vehicleYawWasActive = false
                heading.resetBias()
            }
        }
    }

    /** 重力センサー（TYPE_GRAVITY）[m/s²] */
    fun onGravity(t: Long, x: Double, y: Double, z: Double) {
        val n = sqrt(x * x + y * y + z * z)
        if (n < 3.0) return
        gravityRaw[0] = x; gravityRaw[1] = y; gravityRaw[2] = z
        up[0] = x / n; up[1] = y / n; up[2] = z / n
        upValid = true
        if (!upRefValid) {
            setMount()
            return
        }
        val dot = up[0] * upRef[0] + up[1] * upRef[1] + up[2] * upRef[2]
        if (dot < COS_12) {
            if (upDeviateSince == Long.MIN_VALUE) upDeviateSince = t
            else if (t - upDeviateSince > 1_500_000_000L) {
                // スマホの取付が変わった → コンパス較正を学習し直し、方位の信頼度を下げる（車速の推定は [inertial] が自分で見分ける）
                setMount()
                heading.inflate(15.0 * Geo.DEG)
            }
        } else {
            upDeviateSince = Long.MIN_VALUE
        }
    }

    private fun setMount() {
        upRef[0] = up[0]; upRef[1] = up[1]; upRef[2] = up[2]
        upRefValid = true
        upDeviateSince = Long.MIN_VALUE
        val az = abs(up[2])
        mountAxis = if (az < 0.75) CompassMountCalibrator.AXIS_BACK else CompassMountCalibrator.AXIS_TOP
        compass.reset(mountAxis)
    }

    /**
     * ジャイロ [rad/s]。x・y・z は端末がずれを補正した値（TYPE_GYROSCOPE）。
     * raw は、途中で補正の変わらない値（TYPE_GYROSCOPE_UNCALIBRATED から、始めたときの補正だけを引いたもの）。
     * 端末は停車中などに補正を変えることがあり、そのたびに車速の推定が乱れるので、そちらに使う（無ければ同じ値。v2.27）
     */
    fun onGyro(t: Long, x: Double, y: Double, z: Double, rawX: Double = x, rawY: Double = y, rawZ: Double = z) {
        inertial.onGyro(t, rawX, rawY, rawZ)
        if (!upValid) return
        // 鉛直軸まわりの角速度（左回り正）→ 方位変化率（時計回り正）
        val raw = -(x * up[0] + y * up[1] + z * up[2])
        still.onGyro(t, x, y, z)
        val dt = if (lastGyroT == Long.MIN_VALUE) 0.0 else (t - lastGyroT) * 1e-9
        lastGyroT = t
        // 車両のジャイロが使える間はそちらで方位を進める（スマホは置き方で揺れるため）
        val vehicleYawInUse = vehicleYaw.active && vehicleYaw.fresh(t)
        if (!vehicleYawInUse) {
            if (stationary) {
                heading.holdStill(t)
                stillRateSum += raw
                stillRateN++
            } else {
                heading.predict(raw, t)
            }
        }
        if (dt > 0 && dt < 0.2) {
            val b = if (vehicleYawInUse && !phoneBias.isNaN()) phoneBias else heading.bias
            val corr = if (stationary) 0.0 else raw - b
            gyroIntervalSum += corr * dt
            gyroIntervalDt += dt
            val a = min(1.0, dt / 2.0)
            yawAbsEmaDeg += a * (abs(corr) * Geo.RAD - yawAbsEmaDeg)
        }
    }

    /** 加速度センサー（TYPE_ACCELEROMETER）[m/s²] */
    fun onAccel(t: Long, x: Double, y: Double, z: Double) {
        inertial.onAccel(t, x, y, z)
        if (!upValid) return
        val lx = x - gravityRaw[0]
        val ly = y - gravityRaw[1]
        val lz = z - gravityRaw[2]
        still.onAccel(t, sqrt(lx * lx + ly * ly + lz * lz))
        // 前後の加速度が分かれば、GPS の測位の合間も速度の変化を追う（分からなければ一定の速さとみなす）
        speedFilter.predict(if (stationary) 0.0 else inertial.acceleration, t)
        lastAccelT = t
    }

    /**
     * 回転ベクトルセンサー由来の回転行列（デバイス→世界 ENU、行優先 3x3）と磁場強度。
     * @param fieldUt 測定磁場の大きさ [μT]
     * @param expectedFieldUt その地点の地磁気の大きさ [μT]（GeomagneticField）
     */
    fun onRotationMatrix(t: Long, r: DoubleArray, fieldUt: Double, expectedFieldUt: Double) {
        if (mountAxis == CompassMountCalibrator.AXIS_UNKNOWN || r.size < 9) return
        val ax = if (mountAxis == CompassMountCalibrator.AXIS_BACK) doubleArrayOf(0.0, 0.0, -1.0) else doubleArrayOf(0.0, 1.0, 0.0)
        val east = r[0] * ax[0] + r[1] * ax[1] + r[2] * ax[2]
        val north = r[3] * ax[0] + r[4] * ax[1] + r[5] * ax[2]
        if (east * east + north * north < 0.04) return
        compassAxisHeading = Geo.normalizeDeg(atan2(east, north) * Geo.RAD + declinationDeg)
        compassT = t
        compassMagOk = expectedFieldUt > 0 && fieldUt > 0 && abs(fieldUt - expectedFieldUt) / expectedFieldUt < 0.2
        maybeCompassUpdate(t)
    }

    private fun maybeCompassUpdate(t: Long) {
        if (!compassMagOk || compassAxisHeading.isNaN()) return
        if (lastCompassUpdateT != Long.MIN_VALUE && t - lastCompassUpdateT < 1_000_000_000L) return
        val gpsFresh = gpsReception.fresh(t)
        if (gpsFresh && speedFilter.v >= 3.0) return // GPS 方位の方が圧倒的に正確
        val ch = compass.carHeading(compassAxisHeading) ?: return
        // 車内の地磁気は車体の鉄・電装品で数度〜十数度ゆがむ。ジャイロ積分の方が正確な間は使わず、
        // 方位が未確定・大きく不確か（σ がコンパス精度に近い）なときだけ使う。
        if (heading.initialized && heading.sigmaDeg < ch.second * 0.7) return
        heading.updateAngle(ch.first * Geo.DEG, ch.second * Geo.DEG, t, HeadingFilter.Source.COMPASS, 3.0)
        lastCompassUpdateT = t
    }

    /** GPS 測位 */
    fun onGps(fix: GpsFix) {
        val t = fix.timeNanos
        val prev = lastFix
        lastFix = fix
        val good = fix.accuracyM <= 50.0
        // トンネルなどで途切れていた GPS が戻った: 推定とずれていたら、すぐ GPS の速度に合わせる
        if (good && gpsReception.lost) speedFilter.loosen(REGAIN_SIGMA)
        gpsReception.onFix(fix, good)

        // ---- 速度
        var vGps: Double? = fix.speedMs
        var vSigma = max(fix.speedAccMs ?: 0.5, 0.2)
        // 速度を測った時刻（ドップラー速度は測位の時刻。位置の差から求めた速度は 2 回の測位の中ほど）
        var vAt = t
        if (vGps == null && prev != null && good && prev.accuracyM <= 50.0) {
            val dt = (t - prev.timeNanos) * 1e-9
            if (dt in 0.5..5.0) {
                vGps = Geo.distance(prev.lat, prev.lon, fix.lat, fix.lon) / dt
                vSigma = 1.0 + 0.5 * (fix.accuracyM + prev.accuracyM) / dt
                vAt = prev.timeNanos + (t - prev.timeNanos) / 2
            }
        }
        if (vGps != null && good) {
            // 車速信号が届いていて倍率を学習済みなら、車速信号を主にする（GPS の速度は弱く効かせる。
            // 遅れて届く GPS の速度と引っ張り合って、表示の速度が揺れないように。v2.24）
            val vehiclePrimary = vehiclePrimary(fix.receivedNanos)
            speedFilter.updateSpeed(vGps, if (vehiclePrimary) vSigma * 3.0 + 0.5 else vSigma, measuredAt = vAt)
            // GPS なしの推定の学習には、ドップラー速度だけを使う。トンネルの入口などで誤差の大きくなった測位は、弱く
            if (!vehiclePrimary && fix.speedMs != null) inertial.onSpeed(vGps, max(vSigma, (fix.accuracyM - 15.0) / 20.0), vAt)
        }
        // 車速信号の倍率を GPS 速度で学習（直進中・速度がほぼ一定のとき。GPS の速度は少し前のものなので、加減速中は比べない）
        val steady = !lastFixSpeed.isNaN() && lastFixSpeedT != Long.MIN_VALUE && vGps != null &&
            (t - lastFixSpeedT) * 1e-9 in 0.5..2.5 && abs(vGps - lastFixSpeed) / ((t - lastFixSpeedT) * 1e-9) < 0.3
        if (vGps != null && good && steady && vehicle.speedFresh(fix.receivedNanos, 0.6 + gpsReception.latencySec) && yawAbsEmaDeg < 1.0) {
            val dtl = if (lastScaleLearnT == Long.MIN_VALUE) 1.0 else ((t - lastScaleLearnT) * 1e-9).coerceIn(0.0, 2.0)
            vehicle.learnScale(vGps, vSigma, dtl)
            lastScaleLearnT = t
        }
        // 車両ジャイロの軸の判定: スマホのジャイロ（あれば）または GPS 方位の変化と照合
        val brg0 = fix.bearingDeg
        val dtB = if (lastGpsBearingT == Long.MIN_VALUE) -1.0 else (t - lastGpsBearingT) * 1e-9
        if (gyroIntervalDt > 0.3 && !stationary && (t - lastGyroT) < 300_000_000L) {
            vehicleYaw.onReferenceInterval(gyroIntervalSum, gyroIntervalDt)
        } else if (good && brg0 != null && vGps != null && vGps >= 5.0 && !lastGpsBearing.isNaN() && dtB in 0.5..2.5) {
            vehicleYaw.onReferenceInterval(Geo.diffDeg(brg0, lastGpsBearing) * Geo.DEG, dtB, minTurnDeg = 30.0)
        } else {
            vehicleYaw.clearInterval()
        }
        if (good && brg0 != null && vGps != null && vGps >= 5.0) {
            lastGpsBearing = brg0
            lastGpsBearingT = t
        } else {
            lastGpsBearing = Double.NaN
        }

        // ---- GPS 方位による方位フィルタ更新（遅延補償つき）
        var bearingSigma = Double.NaN
        val brg = fix.bearingDeg
        if (good && brg != null && vGps != null && vGps >= 2.5) {
            val computed = atan2(max(fix.speedAccMs ?: 0.3, 0.15), vGps) * Geo.RAD + 0.5
            val reported = fix.bearingAccDeg?.takeIf { it > 0 } ?: 0.0
            bearingSigma = max(computed, min(reported, 15.0)).coerceAtLeast(0.8)
            heading.updateAngle(brg * Geo.DEG, bearingSigma * Geo.DEG, t, HeadingFilter.Source.GPS)
            if (vGps >= 8.0 && bearingSigma <= 3.0 && yawAbsEmaDeg < 1.5 && compassMagOk &&
                !compassAxisHeading.isNaN() && abs(t - compassT) < 600_000_000L
            ) {
                compass.addSample(t, brg, compassAxisHeading)
            }
        }

        gyroIntervalSum = 0.0
        gyroIntervalDt = 0.0
        if (vGps != null && good) {
            lastFixSpeed = vGps
            lastFixSpeedT = t
        }

        // ---- マップマッチング
        if (good) {
            lastGoodFixT = t
            lastGoodFromVehicle = fix.fromVehicle
            lastDrT = t
            matcher.onFix(fix, speedFilter.v, headingObs(fix, bearingSigma))
            learnDriver(t, vGps)
        }
    }

    /**
     * 周期処理（4Hz 程度で呼ぶ）。推測航法・停止検出・表示更新を行う。
     */
    fun onTick(t: Long, wallMs: Long): HighwaySnapshot {
        // 周期処理が大きく遅れた（処理が詰まっていた）回は、届いている測位がまだ処理されていないことがある
        val gap = if (lastTickT == Long.MIN_VALUE) 0.0 else (t - lastTickT) * 1e-9
        val stalled = lastTickT != Long.MIN_VALUE && gap > max(1.0, tickGapSec * 3.0)
        if (!stalled && gap in 0.02..3.0) tickGapSec += (gap - tickGapSec) * 0.1
        lastTickT = t
        if (lastAccelT == Long.MIN_VALUE || t - lastAccelT > 500_000_000L) {
            speedFilter.predict(if (stationary) 0.0 else null, t)
        }
        // 積算の走行距離（車速 × 時間）
        if (odoT != Long.MIN_VALUE && speedFilter.initialized) {
            odometerM += speedFilter.v * ((t - odoT) * 1e-9).coerceIn(0.0, 2.0)
        }
        odoT = t
        val gpsLost = gpsReception.update(t, stalled)
        // GPS も車速信号も無い: スマホの加速度センサー・ジャイロからの推定に合わせる
        estimating = gpsLost && !vehicle.speedFresh(t) && inertial.ready && inertial.coasting && t - inertial.time < 1_000_000_000L
        updateStationary(t)
        if (estimating && !stationary) speedFilter.follow(inertial.speed, inertial.sigma, t)
        deadReckonIfNeeded(t, gpsLost)
        trackTraffic(t)
        if (lastOutputT == Long.MIN_VALUE || t - lastOutputT >= (config.outputIntervalSec * 0.95e9).toLong()) {
            updateOutputs(t, wallMs)
        }
        return snapshot
    }

    /** 「再探索」: マッチング状態を捨てて取り直す */
    fun forceRematch() {
        matcher.reset()
        route = null
        profile = null
        traffic.clear()
    }

    /** 必要なタイル（現在地・前方・データ端） */
    fun wantedTiles(): List<TileId> {
        val fix = lastFix ?: return emptyList()
        val out = LinkedHashSet<TileId>()
        val lat = fix.lat
        val lon = fix.lon
        out.add(TileId.of(lat, lon))
        val rt = route
        if (rt != null && rt.end == RouteEnd.DATA_BOUNDARY) out.add(TileId.of(rt.endLat, rt.endLon))
        if (heading.initialized && speedFilter.v > 5.0) {
            val p = Geo.destination(lat, lon, heading.headingDeg, 12_000.0)
            out.add(TileId.of(p.lat, p.lon))
        }
        addWithMargin(lat, lon, 4000.0, out)
        // 前方経路沿い（40km 先まで）。経路のすぐ脇にある SA/PA・分岐の相手側を取りこぼさないよう、
        // タイル境界に近い地点では隣のタイルも加える
        if (rt != null && rt.graphGeneration == graph.generation && !graph.isEmpty) {
            val p = DoubleArray(2)
            var next = 0.0
            for (s in rt.segments) {
                if (s.startDist > PREFETCH_AHEAD) break
                val e = graph.edges[s.edge]
                while (next <= s.endDist && next <= PREFETCH_AHEAD) {
                    if (next >= s.startDist) {
                        e.pointAt(s.startOffset + (next - s.startDist), p)
                        addWithMargin(p[0], p[1], 1500.0, out)
                    }
                    next += 1000.0
                }
            }
        }
        return out.filter { it.inJapan }
    }

    private fun addWithMargin(lat: Double, lon: Double, margin: Double, out: MutableSet<TileId>) {
        val here = TileId.of(lat, lon)
        out.add(here)
        for (dy in -1..1) for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val n = TileId(here.iy + dy, here.ix + dx)
            val cLat = lat.coerceIn(n.south, n.north)
            val cLon = lon.coerceIn(n.west, n.east)
            if (Geo.distance(lat, lon, cLat, cLon) < margin) out.add(n)
        }
    }

    // ------------------------------------------------------------------ 内部処理

    private fun headingObs(fix: GpsFix?, bearingSigma: Double): HeadingObs? {
        if (heading.initialized) return HeadingObs(heading.headingDeg, max(heading.sigmaDeg, 0.5))
        val b = fix?.bearingDeg
        if (b != null && !bearingSigma.isNaN()) return HeadingObs(b, bearingSigma)
        return null
    }

    private fun updateStationary(t: Long) {
        val gpsFresh = gpsReception.fresh(t)
        val quiet: Boolean
        val need: Long
        if (vehicle.speedFresh(t)) {
            // 車速信号があれば、それが 0 かどうかで判定（最も確実）
            quiet = vehicle.speedMs < 0.1
            need = 800_000_000L
        } else if (gpsFresh) {
            quiet = still.isQuiet(false) && !lastFixSpeed.isNaN() && lastFixSpeed < 0.4
            need = 1_500_000_000L
        } else {
            // 揺れが止まって 2 秒あまりで分かる（[InertialSpeed.stopped]）。使えないときは厳しい基準で 4 秒
            val stopped = estimating && inertial.stopped
            quiet = stopped || still.isQuiet(true)
            need = if (stopped) 0L else 4_000_000_000L
        }
        if (quiet) {
            if (stillSince == Long.MIN_VALUE) stillSince = t
            if (!stationary && t - stillSince >= need) {
                stationary = true
                stillRateSum = 0.0
                stillRateN = 0
            }
        } else {
            stillSince = Long.MIN_VALUE
            if (stationary) {
                stationary = false
                stillRateSum = 0.0
                stillRateN = 0
            }
        }
        if (stationary) {
            speedFilter.updateZero()
            if (stillRateN >= 20 && (lastBiasUpdateT == Long.MIN_VALUE || t - lastBiasUpdateT >= 1_000_000_000L)) {
                heading.updateBias(stillRateSum / stillRateN, 0.002)
                stillRateSum = 0.0
                stillRateN = 0
                lastBiasUpdateT = t
            }
        }
    }

    /** @param gpsLost GPS の測位が届かなくなった（[GpsReception.update]） */
    private fun deadReckonIfNeeded(t: Long, gpsLost: Boolean) {
        if (!gpsLost || matcher.candidateCount == 0 || lastGoodFixT == Long.MIN_VALUE) return
        // 最後の測位を測った時刻からの時間（速度の不確かさの増え方に使う）
        val gpsAge = (t - lastGoodFixT) * 1e-9
        val from = if (lastDrT == Long.MIN_VALUE) lastGoodFixT else lastDrT
        if (t <= from) return
        val dt = (t - from) * 1e-9
        val v = speedFilter.v
        val ds = v * dt
        // 前後方向の不確かさ: 車速信号も [inertial] の推定も無い場合は「0.5m/s² で加減速しうる」とみなす
        val growth = if (vehicle.speedFresh(t) || estimating) 0.0 else 0.5
        val sigmaV = min(sqrt(speedFilter.sigma * speedFilter.sigma + (growth * gpsAge).let { it * it }), v + 3.0)
        val dsSigma = sigmaV * dt + 0.01 * ds
        val obs = if (heading.initialized) HeadingObs(heading.headingDeg, max(heading.sigmaDeg, 0.5)) else null
        matcher.deadReckon(t, dt, v, dsSigma, obs)
        lastDrT = t
        mapAidedHeading(t)
    }

    /** トンネル内: 直線区間で確信度が高ければ道路方位でジャイロのドリフトを抑える */
    private fun mapAidedHeading(t: Long) {
        val r = matcher.result
        // 分岐の可能性（別車線の仮説）が残っている間は地図方位を使わない（判定を歪めないため）
        if (!r.onRoad || !r.deadReckoning || r.confidence < 0.999) return
        if (lastMapHeadingT != Long.MIN_VALUE && t - lastMapHeadingT < 1_000_000_000L) return
        val e = graph.edges[r.edge]
        if (r.offset < 60.0 || e.length - r.offset < 60.0) return // 分岐・合流の近く
        if (graph.outEdges(e.from).size >= 2 && r.offset - r.alongSigma < 400.0) return // 分岐直後
        val b0 = e.smoothBearingAt(r.offset, 20.0)
        val bA = e.smoothBearingAt(r.offset - 40.0, 20.0)
        val bB = e.smoothBearingAt(r.offset + 40.0, 20.0)
        if (abs(Geo.diffDeg(bA, b0)) > 3.0 || abs(Geo.diffDeg(bB, b0)) > 3.0) return
        heading.updateAngle(b0 * Geo.DEG, 3.0 * Geo.DEG, t, HeadingFilter.Source.MAP, 4.0)
        lastMapHeadingT = t
    }

    private fun trackTraffic(t: Long) {
        if (lastTrafficT == Long.MIN_VALUE) {
            lastTrafficT = t
            return
        }
        val dt = (t - lastTrafficT) * 1e-9
        lastTrafficT = t
        val r = matcher.result
        if (!r.onRoad || dt <= 0 || dt > 5) return
        val e = graph.edges[r.edge]
        if (e.attr.isLink) return
        val vFree = currentFreeSpeed() ?: run {
            val lim = SpeedLimitModel.limitFor(e.attr).kmh
            lim / 3.6 * driver.ratio(lim)
        }
        traffic.add(t * 1e-9, dt, speedFilter.v * dt, vFree)
    }

    private fun currentFreeSpeed(): Double? {
        val p = profile ?: return null
        val prog = currentProgress
        if (prog.isNaN()) return null
        val k = min(p.cells - 1, max(0, (prog / p.cell).toInt()))
        return eta.freeSpeed(p, k)
    }

    private fun learnDriver(t: Long, vGps: Double?) {
        val prevT = lastLearnT
        lastLearnT = t
        if (vGps == null || prevT == Long.MIN_VALUE) return
        val dt = min((t - prevT) * 1e-9, 2.0)
        val r = matcher.result
        if (!r.onRoad || r.deadReckoning || r.confidence < 0.9 || stationary) return
        val e = graph.edges[r.edge]
        if (e.attr.isLink) return
        val lim = SpeedLimitModel.limitFor(e.attr).kmh
        val ratio = vGps * 3.6 / lim
        if (ratio < 0.75) return // 渋滞・合流中などは学習しない
        val p = profile
        val prog = currentProgress
        if (p != null && !prog.isNaN()) {
            val k = min(p.cells - 1, max(0, (prog / p.cell).toInt()))
            if (p.vCap[k] < lim / 3.6 * 1.1) return // カーブ・料金所付近
            val k2 = min(p.cells - 1, k + 20)
            for (i in k..k2) if (p.vCap[i] < 25.0 / 3.6) return
        }
        driver.learn(lim, ratio, dt)
    }

    private fun progressOn(rt: RouteAhead, edge: Int, offset: Double): Double? {
        for (s in rt.segments) {
            if (s.edge == edge && offset >= s.startOffset - 1.0 && offset <= s.endOffset + 1.0) {
                return s.startDist + (offset - s.startOffset)
            }
        }
        return null
    }

    private fun updateOutputs(t: Long, wallMs: Long) {
        lastOutputT = t
        val r = matcher.result
        val fix = lastFix
        // 最後の良い測位が届いてからの時間（測った時刻からではない。v2.24）
        val gpsAge = gpsReception.ageSec(t)
        val status = when {
            generalRoadMode -> EngineStatus.GENERAL_ROAD_MODE
            fix == null -> EngineStatus.WAITING_GPS
            graph.isEmpty || r.status == MatchStatus.NO_DATA -> EngineStatus.LOADING_MAP
            r.onRoad && (r.confidence >= 0.5 || r.stableCount >= 2) -> EngineStatus.ON_HIGHWAY
            else -> EngineStatus.OFF_HIGHWAY
        }
        val speedKmh = if (speedFilter.initialized) speedFilter.v * 3.6 else null
        val speedSource = stableSpeedSource(
            t,
            when {
                vehicle.speedFresh(t) -> "車速信号"
                gpsReception.fresh(t) -> "GPS"
                else -> "推定"
            }
        )
        // 推測航法の表示は、入ってから [DR_SHOW_AFTER_SEC] 続いたときだけ（一瞬の出入りで表示が入れ替わらないように。v2.24）
        val drShown = r.deadReckoning && gpsReception.lostForSec(t) >= DR_SHOW_AFTER_SEC
        val hdg = if (heading.initialized) heading.headingDeg else null
        val hdgSigma = if (heading.initialized) heading.sigmaDeg else null
        val srcLabel = when {
            !heading.initialized -> "-"
            drShown -> "ジャイロ"
            else -> when (heading.lastSource) {
                HeadingFilter.Source.GPS -> "GPS"
                HeadingFilter.Source.COMPASS -> "コンパス"
                HeadingFilter.Source.MAP -> "地図"
                else -> "ジャイロ"
            }
        }

        if (status == EngineStatus.OFF_HIGHWAY && fix != null) {
            val rs = restStopSnapshot(t, wallMs, fix)
            if (rs != null) {
                currentProgress = Double.NaN
                snapshot = rs
                return
            }
        }
        if (status != EngineStatus.ON_HIGHWAY) {
            currentProgress = Double.NaN
            snapshot = HighwaySnapshot(
                status, wallMs, null, null, false, null, null, speedKmh, null, false,
                hdg, hdgSigma, srcLabel, drShown, fix?.accuracyM, gpsAge, r.confidence, emptyList(),
                compass.calibrated, if (compass.calibrated) compass.offsetDeg else null, inertial.ready,
                heading.biasDegPerSec, null, null, fix?.lat, fix?.lon, dataMessage, 0.0, false,
                traffic = trafficView(null, null, wallMs, 0.0), vehicle = vehicleView(t, null, 0.0), speedSource = speedSource,
                gpsFromVehicle = lastGoodFromVehicle
            )
            return
        }

        // ---- 前方経路（同じ車線上を進んでいる間は作り直さず進捗だけ更新）
        var rt = route
        var prog: Double? = null
        if (rt != null && rt.graphGeneration == graph.generation) prog = progressOn(rt, r.edge, r.offset)
        if (rt == null || prog == null || rt.graphGeneration != graph.generation ||
            t - routeBuiltT > (config.routeRefreshSec * 1e9).toLong()
        ) {
            rt = buildRoute(r.edge, r.offset, t)
            route = rt
            profile = eta.buildProfile(rt, graph)
            routeBuiltT = t
            prog = 0.0
        }
        // マッチ結果は最後の GPS 測位時刻のもの → 現在時刻まで車速で外挿（推測航法に入るまでの時間＋測位の遅れの分まで）
        val lagSec = ((t - r.timeNanos) * 1e-9).coerceIn(0.0, gpsReception.timeoutSec + 2.0)
        val progress: Double = ((prog ?: 0.0) + speedFilter.v * lagSec).coerceAtMost(rt.length)
        currentProgress = progress
        val pf = profile!!
        // 外部の交通情報を前方経路に対応づける（経路を作り直したときだけ）
        val et = edgeTraffic
        if (et != null && et.graphGeneration == graph.generation && routeTrafficFor !== rt) {
            routeTraffic = TrafficMapper.forRoute(rt, graph, et, pf.cell)
            routeTrafficFor = rt
        } else if (et == null) {
            routeTraffic = null
            routeTrafficFor = null
        }
        val rtf = routeTraffic
        val tw = trafficWeight(wallMs)
        // 渋滞（量・位置・最後尾の動き）を含めた交通情報
        val ext: ExtTraffic? = if (rtf != null) {
            if (jamSpansFor !== rtf) {
                jamSpans = JamModel.spans(rtf, rt, graph, jamTracker)
                jamSpansFor = rtf
            }
            ExtTraffic(rtf.absPace, rtf.extraPace, jamSpans, tw, max(0.0, rtf.ageSec(wallMs)))
        } else null
        val res = eta.predict(pf, progress, speedFilter.v, traffic.state(), ext)
        lastEta = res
        val events = if (rtf != null && tw > 0.05) rtf.events.filter { it.end > progress } else emptyList()

        val views = ArrayList<FacilityView>()
        val cams = ArrayList<FacilityView>()
        val ids = HashSet<String>()
        var prevDist = progress
        val nm = navMatch
        // 通過した IC（同じ IC・同じ向きで、通過してから REPASS_SUPPRESS_M の間）は出さない
        val passBearing = graph.edges[r.edge].smoothBearingAt(r.offset)
        passedIcs.removeAll { odometerM - it.odometer > REPASS_SUPPRESS_M }
        var nearestIc: UpcomingFacility? = null
        // カーナビで降りる IC が分かれば、その先の施設は出さない
        val navExitDist = nm?.exitDistance
        for (uf in rt.facilities) {
            if (uf.distance <= progress + 2.0) continue
            if (navExitDist != null && uf.distance > navExitDist + 5.0) break
            if (!RouteAheadBuilder.isDisplayable(uf.facility)) continue
            val f = uf.facility
            if (f.type == FacilityType.IC || f.type == FacilityType.SIC) {
                val key = passKey(f)
                if (passedIcs.any { it.key == key && abs(Geo.diffDeg(passBearing, it.bearing)) < 90.0 }) continue
                if (nearestIc == null) nearestIc = uf
            }
            val isCam = f.type == FacilityType.CAMERA
            if (isCam) {
                if (cams.size >= 5 || uf.distance - progress > 30_000.0) continue
            } else if (views.size >= config.maxFacilities) continue
            val travel = res.timeTo(uf.distance)
            val shown = etaSmoother.update(f.id, wallMs + travel * 1000.0)
            ids.add(f.id)
            val from = if (isCam) uf.distance else prevDist
            var jam = 0.0
            var slow = 0.0
            var note: String? = null
            var closed = false
            for (ev in events) {
                if (ev.start < uf.distance && ev.end > progress && ev.start <= uf.distance) {
                    if (ev.kind == TrafficKind.CLOSURE) closed = true
                }
                if (ev.end <= from || ev.start >= uf.distance) continue
                when (ev.kind) {
                    TrafficKind.JAM -> jam += min(ev.end, uf.distance) - max(ev.start, from)
                    TrafficKind.SLOW -> slow += min(ev.end, uf.distance) - max(ev.start, from)
                    else -> if (note == null) note = ev.kind.label
                }
            }
            val v = FacilityView(
                id = f.id, type = f.type, name = f.listName, displayName = f.displayName,
                distanceM = uf.distance - progress, etaEpochMs = shown, travelSec = travel,
                amenities = f.sortedAmenities(), etcOnly = f.etcOnly, etcReason = f.etcReason,
                pois = f.pois.toList(), lat = f.lat, lon = f.lon, exitRef = f.exitRef,
                destination = f.destination, directionNote = f.directionNote,
                typeInferred = f.typeInferred, flowBefore = res.flowRatio(prevDist, uf.distance),
                jamBeforeM = jam, slowBeforeM = slow, trafficNote = note, closedBefore = closed,
                maxspeedKmh = f.maxspeedKmh, cameraType = f.cameraType, userDefined = f.userDefined,
                semiFixed = f.semiFixed, positionErrorM = f.positionErrorM, checkedYm = f.checkedYm, supplemented = f.supplemented,
                noExit = f.noExit,
                navExit = nm?.exitId == f.id,
                navNote = when {
                    nm == null -> null
                    nm.exitId == f.id -> "ここで降ります"
                    nm.transferId == f.id -> nm.transferText?.let { "→ $it" } ?: "ナビの経路"
                    else -> null
                }
            )
            if (isCam) cams.add(v) else {
                views.add(v)
                prevDist = uf.distance
            }
        }
        etaSmoother.retain(ids)
        notePassedIc(nearestIc, ids, progress, passBearing)
        keepPassingCamera(cams, passBearing, wallMs)

        val e = graph.edges[r.edge]
        val lim = SpeedLimitModel.limitFor(e.attr)
        val roadBearing = e.smoothBearingAt(r.offset)
        val firstChange = rt.roadChanges.firstOrNull { it.distance > progress }
        val horizon = firstChange?.distance ?: rt.length
        val terminal = rt.facilities.lastOrNull {
            it.distance <= horizon + 50 && it.distance > progress &&
                (it.facility.type == FacilityType.JCT || it.facility.type.isExit)
        }
        val dirWord = Geo.compassJa(roadBearing) + "行き"
        val directionText = if (terminal != null) "$dirWord・${terminal.facility.displayName}方面" else dirWord
        val nextRoadText = firstChange?.let { ch ->
            val km = (ch.distance - progress) / 1000.0
            if (km > 80) null else {
                val jct = rt.facilities.firstOrNull { it.facility.type == FacilityType.JCT && abs(it.distance - ch.distance) < 2500 }
                val to = ch.toName ?: ch.toRef ?: "別路線"
                if (jct != null) "${fmtKm(km)}先 ${jct.facility.displayName}から $to" else "${fmtKm(km)}先 $to へ"
            }
        }
        val roadName = e.attr.displayName ?: if (e.attr.isLink) {
            firstChange?.toName?.let { "ランプ（$it へ）" } ?: "ランプ"
        } else null
        val tr = traffic.state()

        snapshot = HighwaySnapshot(
            status = status, wallTimeMs = wallMs,
            roadName = roadName, roadRef = e.attr.displayRef, onLink = e.attr.isLink,
            directionText = directionText, nextRoadText = nextRoadText,
            speedKmh = speedKmh, limitKmh = lim.kmh.toInt(), limitTagged = lim.tagged,
            headingDeg = hdg, headingSigmaDeg = hdgSigma, headingSource = srcLabel,
            deadReckoning = drShown, gpsAccuracyM = fix?.accuracyM, gpsAgeSec = gpsAge,
            matchConfidence = r.confidence, facilities = views,
            compassCalibrated = compass.calibrated,
            compassOffsetDeg = if (compass.calibrated) compass.offsetDeg else null,
            inertialReady = inertial.ready, gyroBiasDegPerSec = heading.biasDegPerSec,
            driverRatio = driver.ratio(lim.kmh), trafficRatio = if (tr.valid) tr.ratio else null,
            lat = r.lat, lon = r.lon, dataMessage = dataMessage,
            routeLengthM = rt.length - progress, routeTruncated = rt.end == RouteEnd.DATA_BOUNDARY,
            cameras = cams, traffic = trafficView(rtf, events, wallMs, progress, res, ext),
            vehicle = vehicleView(t, rt, progress), speedSource = speedSource,
            generalRoad = e.attr.generalRoad,
            nav = navView(t, progress),
            gpsFromVehicle = lastGoodFromVehicle
        )
        lastOnSnapshot = snapshot
        lastOnT = t
    }

    /**
     * 高速道路を外れた直後に SA/PA 区域内で停車している場合、直前の前方施設を
     * 「今出発したら」の到着予定で表示し続ける。
     */
    private fun restStopSnapshot(t: Long, wallMs: Long, fix: GpsFix): HighwaySnapshot? {
        val lo = lastOnSnapshot ?: return null
        if (lastOnT == Long.MIN_VALUE || t - lastOnT > REST_HOLD_NANOS) return null
        val area = graph.restAreaAt(fix.lat, fix.lon) ?: return null
        val views = lo.facilities.map { f ->
            f.at(f.distanceM, Math.round((wallMs + f.travelSec * 1000.0) / 60_000.0) * 60_000L, f.travelSec)
        }
        val hdg = if (heading.initialized) heading.headingDeg else null
        return HighwaySnapshot(
            status = EngineStatus.REST_STOP, wallTimeMs = wallMs,
            roadName = lo.roadName, roadRef = lo.roadRef, onLink = false,
            directionText = "${area.facility.displayName} に停車中", nextRoadText = lo.nextRoadText,
            speedKmh = if (speedFilter.initialized) speedFilter.v * 3.6 else null,
            limitKmh = lo.limitKmh, limitTagged = lo.limitTagged,
            headingDeg = hdg, headingSigmaDeg = if (heading.initialized) heading.sigmaDeg else null,
            headingSource = lo.headingSource, deadReckoning = false, gpsAccuracyM = fix.accuracyM,
            gpsAgeSec = gpsReception.ageSec(t), matchConfidence = 0.0, facilities = views,
            compassCalibrated = compass.calibrated, compassOffsetDeg = lo.compassOffsetDeg,
            inertialReady = inertial.ready, gyroBiasDegPerSec = heading.biasDegPerSec,
            driverRatio = lo.driverRatio, trafficRatio = null, lat = fix.lat, lon = fix.lon,
            dataMessage = dataMessage ?: "到着予定は「今から出発した場合」", routeLengthM = lo.routeLengthM,
            routeTruncated = lo.routeTruncated, cameras = emptyList(), traffic = lo.traffic,
            vehicle = vehicleView(t, route, if (currentProgress.isNaN()) 0.0 else currentProgress),
            speedSource = lo.speedSource, generalRoad = lo.generalRoad, nav = lo.nav,
            gpsFromVehicle = lastGoodFromVehicle
        )
    }

    /** 速度の出どころの表示。新しい出どころが 3 秒続いたら切り替える（細かく入れ替わらないように。v2.24） */
    private fun stableSpeedSource(t: Long, raw: String): String {
        val shown = speedSrcShown
        if (shown == null || raw == shown) {
            speedSrcShown = raw
            speedSrcCand = null
            return raw
        }
        if (raw != speedSrcCand) {
            speedSrcCand = raw
            speedSrcCandSince = t
        }
        if (t - speedSrcCandSince >= SPEED_SOURCE_HOLD_NS) {
            speedSrcShown = raw
            speedSrcCand = null
            return raw
        }
        return shown
    }

    /**
     * 位置と速度の受け取りの様子（開発者向け設定の「位置と速度（確認用）」。v2.24）。
     * エンジン用スレッドで呼ぶ。
     */
    fun positionReport(t: Long): List<String> {
        val g = gpsReception
        val out = ArrayList<String>()
        fun f1(x: Double) = String.format(Locale.US, "%.1f", x)
        fun f2(x: Double) = String.format(Locale.US, "%.2f", x)
        val age = g.ageSec(t)
        out += "GPS: " + when {
            age == null -> "まだ受け取っていません"
            g.lost -> "途切れています（最後の良い測位から ${f1(age)} 秒・推測航法 ${f1(g.lostForSec(t))} 秒）"
            else -> "受信中（最後の良い測位から ${f1(age)} 秒" + (if (lastGoodFromVehicle) "・車の GPS" else "") + "）"
        }
        out += "測位の届く間隔 ${f2(g.intervalSec)} 秒・遅れ（測ってから届くまで）平均 ${f2(g.latencySec)} 秒・最大 ${f2(g.maxLatencySec)} 秒"
        out += "推測航法に入るまで ${f1(g.timeoutSec)} 秒・入った回数 ${g.lostCount}" +
            (if (g.lostCount > 0) "（最後は届いてから ${f1(g.lastLostAgeSec)} 秒）" else "") +
            (if (g.stallSkips > 0) "・処理の遅れで見送った回数 ${g.stallSkips}" else "")
        out += "受け取った測位: スマホ ${g.phoneFixes}・車 ${g.vehicleFixes}（誤差 50m 超で使わなかった ${g.poorFixes}）"
        lastFix?.let { fx ->
            out += "最後の測位: 誤差 ${f1(fx.accuracyM)}m" +
                (fx.speedMs?.let { "・速度 ${f1(it * 3.6)}km/h" } ?: "・速度なし") +
                (fx.bearingDeg?.let { "・方位 ${it.toInt()}°" } ?: "") +
                (if (fx.fromVehicle) "（車の GPS）" else "")
        }
        val v = vehicle
        out += if (v.speedSamples == 0) "車速信号: 受け取っていません" + (if (v.connected) "（車に接続中）" else "")
        else "車速信号: " + (if (v.speedFresh(t)) "受信中" else "途切れています") +
            "・届く間隔 ${f2(v.speedIntervalSec)} 秒・新しいとみなす ${f1(v.freshLimitSec)} 秒・" +
            (if (v.speedIsRaw) "生の車速" else "メーターの速度") + "・倍率 ${String.format(Locale.US, "%.3f", v.scale)}（学習 ${v.scaleLearnedSec.toInt()} 秒）・受け取った数 ${v.speedSamples}"
        out += "速度: " + (if (speedFilter.initialized) "${f1(speedFilter.v * 3.6)}km/h（±${f1(speedFilter.sigma * 3.6)}）" else "-") +
            "・出どころ ${speedSrcShown ?: "-"}・GPS の遅れの補正 ${f1(speedFilter.lastLagCorrection * 3.6)}km/h" +
            (if (stationary) "・停車中" else "")
        out += "周期処理の間隔 ${f2(tickGapSec)} 秒"
        out += inertial.report()
        return out
    }

    /** カーナビの案内との連携の状態（表示用） */
    private fun navView(t: Long, progress: Double): NavView? {
        val h = freshNavHint(t) ?: return null
        val m = navMatch
        return NavView(
            source = h.source,
            text = h.text,
            distanceM = h.distanceNow(odometerM)?.coerceAtLeast(0.0),
            exitName = m?.exitName,
            exitDistanceM = m?.exitDistance?.let { (it - progress).coerceAtLeast(0.0) },
            transferText = m?.transferText,
            matched = m?.matched == true
        )
    }

    private fun trafficView(
        rtf: TrafficMapper.RouteTraffic?,
        events: List<TrafficMapper.RouteEvent>?,
        wallMs: Long,
        progress: Double,
        res: EtaResult? = null,
        ext: ExtTraffic? = null
    ): TrafficView? {
        val td = trafficData
        if (td == null && trafficMessage == null) return null
        val ev = events ?: emptyList()
        var jamDelay: Double? = null
        var jamLen: Double? = null
        var jamDist: Double? = null
        var trend = 0
        // 表示する渋滞の範囲（道のり）。中に「渋滞」が無く「混雑」だけなら、表示を「混雑」にする
        var jamFrom = Double.NaN
        var jamTo = Double.NaN
        // いちばん近い渋滞。位置は伸び縮みを入れたいまの最後尾、遅れは到着予測（伸び縮み込み）から。
        // 取得からいままでに解消したとみられる渋滞は除く
        val span = if (ext == null || ext.weight <= 0.05) null
        else ext.jams.filter { it.head > progress + 50 && it.tailAfter(ext.ageSec) < it.head - 100.0 }.minByOrNull { it.tail }
        if (span != null && res != null) {
            val tailNow = span.tailAfter(ext!!.ageSec)
            jamDist = max(0.0, tailNow - progress)
            jamLen = span.head - max(tailNow, progress)
            trend = span.trend
            jamFrom = span.tail
            jamTo = span.head
            // 1 つ手前の渋滞の先頭から、この渋滞の先頭までの遅れ（最後尾が伸びた分を含む）
            val prevHead = ext.jams.filter { it.head <= span.tail && it.head > progress }.maxOfOrNull { it.head } ?: progress
            jamDelay = res.delayBetween(max(progress, prevHead), span.head).takeIf { it >= 0.0 }
        }
        val slowOnly = jamLen != null && !jamFrom.isNaN() &&
            ev.none { it.kind == TrafficKind.JAM && it.end > jamFrom + 1 && it.start < jamTo - 1 }
        val routeDelay = if (res != null && rtf != null && rtf.hasCoverage) {
            var d = 0.0
            for (k in res.vPred.indices) {
                val l = res.bound[k + 1] - res.bound[k]
                d += l / max(res.vPred[k], 0.5) - l / max(res.vFree[k], 0.5)
            }
            d.coerceAtLeast(0.0)
        } else null
        return TrafficView(
            provider = td?.provider, fetchedWallMs = td?.fetchedWallMs, message = trafficMessage,
            nextJamDistanceM = jamDist, nextJamLengthM = jamLen, nextJamDelaySec = jamDelay,
            // 事故・工事・通行止めなど（v2.23 から渋滞は入れない。道路の流れの細かい渋滞の区間で、事故などが押し出されないように）
            events = ev.filter { it.kind.isEvent }.take(8).map { Triple(max(0.0, it.start - progress), it.kind, it.description) },
            routeDelaySec = routeDelay,
            nextJamTrend = trend,
            nextJamSlowOnly = slowOnly,
            // 取得から 30 分たって使わなくなった情報は「ある」と数えない
            coveredAheadM = if (rtf == null) null else if (trafficWeight(wallMs) > 0.05) rtf.coveredAhead(progress) else 0.0,
            diag = if (td == null) emptyList() else trafficDiag + aheadDiag(ev, progress, rtf != null && trafficWeight(wallMs) > 0.05)
        )
    }

    /** 確認用: いまの前方経路に載っている渋滞・混雑（近い順に 6 件） */
    private fun aheadDiag(ev: List<TrafficMapper.RouteEvent>, progress: Double, onRoute: Boolean): List<String> {
        if (!onRoute) return listOf("前方: 経路に対応づけていません（高速道路の外、または取得から 30 分以上）")
        val jams = ev.filter { (it.kind == TrafficKind.JAM || it.kind == TrafficKind.SLOW) && it.end > progress }
        if (jams.isEmpty()) return listOf("前方: 渋滞・混雑なし")
        // 隣り合う区間（300m 以内）はまとめる
        val merged = ArrayList<DoubleArray>()
        val hasJam = ArrayList<Boolean>()
        for (e in jams.sortedBy { it.start }) {
            val last = merged.lastOrNull()
            if (last != null && e.start <= last[1] + 300.0) {
                last[1] = max(last[1], e.end)
                if (e.kind == TrafficKind.JAM) hasJam[hasJam.size - 1] = true
            } else {
                merged.add(doubleArrayOf(e.start, e.end))
                hasJam.add(e.kind == TrafficKind.JAM)
            }
        }
        val parts = merged.take(6).mapIndexed { i, m ->
            val d = max(0.0, m[0] - progress)
            String.format(java.util.Locale.US, "%.1fkm先 %.1fkm（%s）", d / 1000, (m[1] - max(m[0], progress)) / 1000, if (hasJam[i]) "渋滞" else "混雑")
        }
        return listOf("前方: " + parts.joinToString("、") + if (merged.size > 6) " ほか ${merged.size - 6} か所" else "")
    }

    private fun vehicleView(t: Long, rt: RouteAhead?, progress: Double): VehicleView? {
        val v = vehicle
        if (!v.connected) return null
        var advice: String? = null
        var level = 0
        val range = v.rangeRemainingM
        if (range != null && rt != null && rt.graphGeneration == graph.generation) {
            val want = if (v.electric) Amenity.EV else Amenity.GAS
            val stops = rt.facilities.filter { it.distance > progress + 200 && it.facility.type.isRestArea && want in it.facility.amenities }
            val s1 = stops.getOrNull(0)
            val s2 = stops.getOrNull(1)
            val what = if (v.electric) "充電" else "給油"
            val kmR = range / 1000.0
            when {
                s1 == null && kmR < 60 -> {
                    advice = String.format(Locale.JAPAN, "航続%.0fkm：前方に%sできるSA/PAが見つかりません", kmR, what); level = 2
                }
                s1 != null && s1.distance - progress > range -> {
                    advice = String.format(Locale.JAPAN, "航続%.0fkm：次の%s（%s）まで%.0fkm", kmR, what, s1.facility.displayName, (s1.distance - progress) / 1000); level = 2
                }
                s1 != null && (s2 == null && kmR < 120 || s2 != null && s2.distance - progress > range) -> {
                    advice = String.format(Locale.JAPAN, "次の%sで%sを（航続%.0fkm）", s1.facility.displayName, what, kmR); level = 1
                }
                v.energyLow == true -> {
                    advice = "燃料残量が少なくなっています"; level = 1
                }
            }
        } else if (v.energyLow == true) {
            advice = "燃料残量が少なくなっています"
            level = 1
        }
        return VehicleView(
            connected = true, model = v.model, speedSignal = v.speedFresh(t), tollCard = v.tollCard,
            rangeRemainingM = range, fuelPercent = v.fuelPercent ?: v.batteryPercent, energyLow = v.energyLow,
            fuelAdvice = advice, fuelAdviceLevel = level, vehicleGyro = vehicleYaw.active && vehicleYaw.fresh(t)
        )
    }

    companion object {
        /** 推測航法の表示を出すまでの時間 [s]（v2.24） */
        private const val DR_SHOW_AFTER_SEC = 1.0
        /** 速度の出どころの表示を切り替えるまでの時間 [ns]（v2.24） */
        private const val SPEED_SOURCE_HOLD_NS = 3_000_000_000L
        /** GPS が戻ったときに、車速の不確かさを広げる幅 [m/s]（v2.27） */
        private const val REGAIN_SIGMA = 3.0
        private val COS_12 = cos(12.0 * Geo.DEG)
        private const val PREFETCH_AHEAD = 40_000.0
        /** SA/PA 停車中に直前の表示を保持する最長時間（2 時間） */
        private const val REST_HOLD_NANOS = 2L * 3600L * 1_000_000_000L
        /** カーナビの案内が更新されないまま、この時間が過ぎたら使わない（10 分） */
        private const val NAV_STALE_NANOS = 10L * 60L * 1_000_000_000L
        /** 通過した IC と同じ IC（入口側など）を、通過してからこの距離を走るまで出さない [m]（v2.17） */
        private const val REPASS_SUPPRESS_M = 3000.0

        fun fmtKm(km: Double): String =
            if (km < 10) String.format(Locale.US, "%.1fkm", km) else String.format(Locale.US, "%.0fkm", km)
    }
}
