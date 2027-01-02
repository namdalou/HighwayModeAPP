package com.example.highwaymode.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import com.example.highwaymode.BuildConfig
import com.example.highwaymode.R
import com.example.highwaymode.TrackingService
import com.example.highwaymode.alerts.AlertManager
import com.example.highwaymode.core.backup.SettingsArchive
import com.example.highwaymode.core.dual.CarButtons
import com.example.highwaymode.core.dual.DualLayout
import com.example.highwaymode.core.engine.EngineStatus
import com.example.highwaymode.data.AppSettings
import com.example.highwaymode.data.DataSyncState
import com.example.highwaymode.data.Prefs
import com.example.highwaymode.data.SettingsBackup
import com.example.highwaymode.data.UserCameraStore
import com.example.highwaymode.dual.DualMode
import com.example.highwaymode.engine.EngineHost
import com.example.highwaymode.engine.RunDiagnostics
import com.example.highwaymode.nav.NavNotifications
import android.view.View
import android.view.ViewGroup
import com.example.spectrum.SessionScanner
import com.example.spectrum.ShizukuHelper
import com.example.spectrum.SpectrumEngine
import com.example.spectrum.SpectrumStyle
import kotlin.concurrent.thread

/**
 * スマホの画面の設定（ひとつの画面にまとめたもの）。下部のバーの［⋮］・ハイウェイ側の［設定］から開く。
 *
 * 上から: よく使う操作（再探索・一般道モード・終了）／画面の切り替え／画面のテーマ／ハイウェイの表示／ナビアプリの連携／スマホの画面／
 * 音楽（スペアナ）／音声案内／オービス／地図データ／Android Auto・電池／権限／その他。
 * 変えた設定はすぐ反映する（保存ボタンは無い）。スマホと車の画面の両方に効く。
 *
 * 開発者向けの設定（診断・デモ走行・渋滞情報の取得元と API キー・地図データの細かい設定など）はここには出さず、
 * 音楽の画面の何もない場所を 20 回続けてタップ → パスワードで開く（[DevSettingsActivity]）。
 */
class SettingsActivity : Activity(), SettingsDialogs.CameraFileActions {

    private lateinit var ui: SettingsUi
    private lateinit var prefs: Prefs
    /** 画面に戻るたびに、いまの状態（権限・登録数・地図データなど）を表示し直す行 */
    private val refreshers = ArrayList<() -> Unit>()
    private var mapRow: SettingsUi.Row? = null
    /** 地図データの版（作成日時）。更新が終わったら読み直す */
    private var versionRow: SettingsUi.Row? = null
    private var generalTile: SettingsUi.TileView? = null
    private var spectrumPreview: SpectrumPreviewView? = null
    /** スペアナの表示の種類・色の行と見本を表示し直す */
    private var spectrumRefresh: (() -> Unit)? = null
    /** 音声案内のテスト再生用（開いている間だけ） */
    private var voiceTest: AlertManager? = null
    /** 地図データの更新の進み具合（終わったら、端末内のデータの版も読み直す） */
    private val syncListener = DataSyncState.Listener {
        mapRow?.summary(SettingsDialogs.syncProgress())
        if (!DataSyncState.running) refreshMap()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = Prefs(this)
        AppSettings.apply(this)
        AppTheme.applyTo(this)
        super.onCreate(savedInstanceState)
        ScreenOptions.applyOrientation(this, prefs)
        ui = SettingsUi(this)
        build()
        DataSyncState.addListener(syncListener)
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    override fun onDestroy() {
        DataSyncState.removeListener(syncListener)
        voiceTest?.shutdown()
        voiceTest = null
        super.onDestroy()
    }

    private fun refreshAll() {
        for (r in refreshers) r()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ================================================================== 画面の中身

    private fun build() {
        val c = ui.page("設定", null) { finish() }

        // ---- よく使う操作
        val ops = ui.section(c, "操作")
        val tiles = ui.tiles(
            ops,
            listOf(
                SettingsUi.Tile("道路を再探索", "上下線を取り違えたとき") { reroute() },
                SettingsUi.Tile("一般道モード", "オフ") { toggleGeneralRoad() },
                SettingsUi.Tile("終了", "常駐を止めて閉じる") { quit() }
            )
        )
        generalTile = tiles[1]
        refreshers += { showGeneralRoad(generalRoadOn()) }
        ui.note(c, "一般道モード: 高架の高速道路の真下を走るときなどに、高速道路の判定を止めて音楽の画面のままにします。")

        // ---- 画面の切り替え
        val sw = ui.section(
            c, "画面の切り替え",
            "高速道路・有料道路・都市高速・主要バイパスに入って 5 秒で切り替わります。IC のランプ・料金所・JCT・SA/PA では戻りません。下のバーの［音楽］［2画面］［ハイウェイ］で、いつでも切り替えられます。"
        )
        val layouts = arrayOf("2画面（左に音楽・右にハイウェイ）", "ハイウェイだけ", "自動で切り替えない（ボタンで切り替える）")
        lateinit var exitRow: SettingsUi.Row
        ui.choiceRow(sw, "高速道路に入ったときの画面", layouts, layoutIndex()) { which ->
            when (which) {
                0 -> {
                    prefs.autoSwitch = true
                    prefs.highwayLayout = DualLayout.SPLIT.name
                }
                1 -> {
                    prefs.autoSwitch = true
                    prefs.highwayLayout = DualLayout.HIGHWAY.name
                }
                else -> prefs.autoSwitch = false
            }
            DualMode.settingsChanged()
            AppSettings.changed(this)
            exitRow.enabled(which != 2)
        }
        val exitLabels = Prefs.EXIT_DELAYS.mapIndexed { i, s ->
            (if (s < 60) "$s 秒" else "${s / 60} 分") + if (i == 0) "（標準）" else ""
        }.toTypedArray()
        exitRow = ui.choiceRow(
            sw, "高速道路を出てから音楽に戻るまで", exitLabels,
            Prefs.EXIT_DELAYS.indexOf(prefs.exitDelaySec).coerceAtLeast(0),
            "高架下・側道などで何度も切り替わるときは長めに"
        ) { which ->
            prefs.exitDelaySec = Prefs.EXIT_DELAYS[which]
            DualMode.settingsChanged()
        }
        exitRow.enabled(prefs.autoSwitch)

        // ---- 車の画面のレイアウト（v2.33。車の画面の操作では替わらない。ここで選んだものだけを使う）
        val ly = ui.section(
            c, "車の画面のレイアウト（Android Auto）",
            "ふだんは「下に 3 つのボタン」です。画面の下の［音楽］［2画面］［ハイウェイ］や再生ボタンにさわっても反応しない車では、" +
                "「右上にボタン」にすると、Android Auto が画面の右上に出すボタンで、画面の切り替え・再生・次の曲を操作できます" +
                "（「音楽」「ハイウェイ」に切り替えた直後は、右端にメニューなども出ます）。車につないだまま選んでも、すぐに替わります。"
        )
        ui.choiceRow(ly, "操作ボタンの位置", CarButtons.LABELS.toTypedArray(), prefs.carButtons) {
            prefs.carButtons = it
            AppSettings.changed(this)
        }

        // ---- 画面のテーマ（v2.29）
        val th = ui.section(
            c, "画面のテーマ",
            "ライトは、白をもとにした淡いピンクと水色のグラデーションの画面です。ダークは、黒い画面です。" +
                "車の画面を「自動」にすると、Android Auto の昼・夜の切り替わり（Android Auto の設定・車のライトなど）に合わせて変わります。"
        )
        ui.choiceRow(th, "スマホの画面", arrayOf("自動（端末のダークテーマに合わせる）", "ライト", "ダーク"), prefs.themePhone) {
            prefs.themePhone = it
            AppSettings.changed(this)
            // この設定画面も、見ている場所のまま塗り替える
            val before = AppTheme.light
            AppTheme.refresh(this)
            if (AppTheme.light != before) recreate()
        }
        ui.choiceRow(th, "車の画面（Android Auto）", arrayOf("自動（Android Auto の昼・夜に合わせる）", "ライト", "ダーク"), prefs.themeCar) {
            prefs.themeCar = it
            AppSettings.changed(this)
        }

        // ---- ハイウェイの表示
        val hw = ui.section(c, "ハイウェイの表示")
        ui.choiceRow(hw, "表示の種類", arrayOf("大きく（3〜4 件）", "一覧（多く並べる）", "SA・PA だけ"), prefs.displayMode) {
            prefs.displayMode = it
            AppSettings.changed(this)
        }
        ui.choiceRow(hw, "到着予定の表示", arrayOf("到着時刻（例: 17:50）", "残り時間（例: あと12分）"), prefs.etaStyle) {
            prefs.etaStyle = it
            AppSettings.changed(this)
        }
        ui.switchRow(hw, "施設の一覧にオービスも並べる", "オフでも、2km 手前から上部に表示します", prefs.camerasInList) {
            prefs.camerasInList = it
            AppSettings.changed(this)
        }

        // ---- カーナビのアプリ（Google マップなど）のナビ連携
        val nv = ui.section(
            c, "ナビアプリの連携（Google マップなど）",
            "Google マップなどのカーナビのアプリでルートを決めてナビを始めると、ナビの通知から次の案内を読み取ります。" +
                "音楽の画面に次の案内（矢印・距離・案内の文）を出し（一般道でも）、高速道路ではハイウェイの一覧をナビの経路に合わせます" +
                "（JCT で乗り換え先の路線へ、降りる IC より先は出しません）。" +
                "案内をしているときだけ出します（ナビを始めていないときの通知では出しません）。" +
                "Google マップのほか、次の案内（距離・曲がる方向）を通知に出すアプリ（Yahoo!カーナビ・moviLink・カーナビタイム・COCCHi など）に対応します。" +
                "案内の更新がいちばん確実に届くのは、スマホの Google マップでナビを始めて、車の画面ではこのアプリだけを開く使い方です" +
                "（車の画面で Google マップを開くと、このアプリに替えたあとの案内が届かないことがあります。そのときは「次の案内を待っています」と出ます）。" +
                "通知へのアクセス（曲名と同じ許可）を使います。読み取った内容は端末の中だけで使い、保存・送信しません。"
        )
        ui.switchRow(nv, "音楽の画面にナビの案内を出す", "スペアナの上に、次に曲がる方向・距離・案内の文を出します（一般道でも）。押すとナビのアプリを開きます", prefs.navBanner) {
            prefs.navBanner = it
            AppSettings.changed(this)
            NavNotifications.settingsChanged(this)
        }
        ui.switchRow(nv, "ハイウェイの一覧をナビに合わせる", "高速道路で、JCT の乗り換え先の路線へ進み、降りる IC までを表示します。ナビをしていないときは、いつもどおり同じ路線を先まで表示します", prefs.navSync) {
            prefs.navSync = it
            NavNotifications.settingsChanged(this)
        }
        val navStatus = ui.infoRow(nv, "いまの状態", null)
        refreshers += {
            val st = EngineHost.latest?.nav
            val text = when {
                !prefs.navSync && !prefs.navBanner -> "オフ"
                !isListenerEnabled() -> "通知へのアクセスを許可すると使えます（下の「権限」）"
                st != null && st.exitName != null -> "${st.exitName} で降ります（${st.source}）"
                st != null && st.transferText != null -> "乗り換え: ${st.transferText}（${st.source}）"
                NavNotifications.active && !NavNotifications.trusted && NavNotifications.following -> "次の案内を待っています（ナビのアプリから新しい案内が届いていません）"
                NavNotifications.active -> "ナビの案内を受け取っています: ${NavNotifications.lastText?.take(40) ?: ""}"
                else -> "Google マップなどでナビを始めると使えます"
            }
            navStatus.value(text, SettingsUi.C_SUB)
        }

        // ---- スマホの画面
        val ph = ui.section(c, "スマホの画面", "車の画面（Android Auto）には関係しません。")
        ui.choiceRow(
            ph, "画面の向き", arrayOf("自動（端末の設定どおり）", "縦に固定", "横に固定"), prefs.orientation,
            "スマホを車に固定して使うとき、向きが変わらないように"
        ) {
            prefs.orientation = it
            ScreenOptions.applyOrientation(this, prefs)
        }
        ui.choiceRow(ph, "画面を消さない", arrayOf("いつも（標準）", "高速道路を走行中だけ", "端末の設定どおりに消す"), prefs.keepScreenOn) {
            prefs.keepScreenOn = it
        }

        // ---- 音楽（スペアナ）
        val mu = ui.section(
            c, "音楽（スペアナ）",
            "ジャケットをタップすると、再生中の音楽アプリを開きます。音楽の画面でスペアナを長押しすると、表示の種類を順に切り替えられます。"
        )
        val preview = SpectrumPreviewView(this)
        spectrumPreview = preview
        ui.viewRow(mu, preview, 108f) { SpectrumPickers.chooseVisual(this) { spectrumChanged() } }
        val visualRow = ui.actionRow(mu, "表示の種類", "LED バー・カーオーディオ・アナログメーターなど 10 種類（見本を見て選べます）") {
            SpectrumPickers.chooseVisual(this) { spectrumChanged() }
        }
        // 色の見本（大きさを決めて置く。決めないと行の横幅いっぱいに広がる）
        val swatch = View(this).apply {
            layoutParams = ViewGroup.LayoutParams(ui.dp(34), ui.dp(34))
        }
        val colorRow = ui.actionRow(mu, "色", "ジャケットの色・グラデーション（ゆっくり変わる）・12 色・虹色・好きな色", right = swatch) {
            SpectrumPickers.chooseColor(this) { spectrumChanged() }
        }
        // アナログメーターの設定（v2.14。メーターを選んでいるときだけ出す）
        val meterLight = ui.choiceRow(
            mu, "メーターの照明の色", SpectrumStyle.METER_LIGHT_CHOICES, SpectrumStyle.meterLight,
            "車の内装の照明の色に合わせると、なじんで見えます"
        ) {
            SpectrumStyle.setMeterLight(this, it)
            spectrumChanged()
        }
        val meterCount = ui.choiceRow(
            mu, "メーターの数", SpectrumStyle.METER_COUNT_LABELS, if (SpectrumStyle.meterSingle) 1 else 0,
            "1 つにすると、狭い画面（車の 2 画面など）でも大きく見えます"
        ) {
            SpectrumStyle.setMeterSingle(this, it == 1)
            spectrumChanged()
        }
        val meterPeak = ui.switchRow(mu, "ピークのランプ", "強い音（+1 VU 以上）で、右下のランプが赤く光ります", SpectrumStyle.meterPeak) {
            SpectrumStyle.setMeterPeak(this, it)
            spectrumChanged()
        }
        spectrumRefresh = {
            visualRow.value(SpectrumStyle.VISUAL_LABELS[SpectrumStyle.visual])
            colorRow.value(SpectrumStyle.themeLabel())
            swatch.background = SpectrumPickers.swatchDrawable(this, SpectrumStyle.theme, false)
            val meter = SpectrumStyle.isMeter(SpectrumStyle.visual)
            meterLight.shown(meter)
            meterCount.shown(meter)
            meterPeak.shown(meter)
            preview.refresh()
        }
        spectrumRefresh?.invoke()
        ui.choiceRow(mu, "高さ", SpectrumStyle.GAIN_LABELS, SpectrumStyle.gainIndex, "音が小さくバーが低いときは「高め」に") {
            SpectrumStyle.setGain(this, it)
            AppSettings.changed(this)
        }
        val shizuku = ui.actionRow(mu, "音声の読み取り（Shizuku）", "スペアナが動かない音楽アプリがあるとき（手順を表示します）") {
            SettingsDialogs.showShizukuGuide(this) { refreshAll() }
        }
        refreshers += {
            val ok = SessionScanner.hasPermission(this)
            shizuku.value(if (ok) "許可済み" else "未許可（通常は不要）", if (ok) SettingsUi.C_OK else SettingsUi.C_SUB)
        }

        // ---- 渋滞情報（リアルタイム）
        buildTraffic(c)

        // ---- 音声案内
        val vo = ui.section(c, "音声案内", "案内はナビの音声として流れ、その間は音楽の音が小さくなります。")
        ui.switchRow(vo, "オービスの接近", "1km・500m 手前で知らせます（合図の音つき）", prefs.cameraVoice) { prefs.cameraVoice = it }
        val jam = ui.switchRow(vo, "前方の渋滞", "10km 以内に新しく渋滞が現れたとき（長さ・遅れ）", prefs.voiceJam) { prefs.voiceJam = it }
        // 渋滞の案内は、リアルタイムの渋滞情報を使う設定のときだけ
        refreshers += { jam.shown(prefs.trafficProvider != "none") }
        ui.switchRow(vo, "ETC カードの未挿入", "Android Auto で、車から ETC カードの状態が分かるとき", prefs.voiceEtc) { prefs.voiceEtc = it }
        ui.switchRow(vo, "給油・充電の目安", "Android Auto で、燃料・電池の残りが分かるとき", prefs.voiceFuel) { prefs.voiceFuel = it }
        ui.choiceRow(vo, "音量", arrayOf("標準", "やや小さく", "小さく"), prefs.voiceVolume, "音楽の音量に対する大きさ") { prefs.voiceVolume = it }
        ui.choiceRow(vo, "話す速さ", arrayOf("ゆっくり", "標準", "速め"), prefs.voiceRate) { prefs.voiceRate = it }
        ui.actionRow(vo, "テスト再生", "いまの音量・速さで案内を流します") { testVoice() }

        // ---- オービス
        val cam = ui.section(
            c, "オービス",
            "地図データのオービスに、自分で登録・取り込みした地点を加えて表示します。すべてを網羅したものではなく、位置のずれや、撤去されたものが残っていることもあります。" +
                "位置が違うときは、その場所で登録すると、登録した位置に置き換わります。制限速度を守って運転してください。"
        )
        val camData = ui.infoRow(cam, "地図データのオービス", "読み込み中…")
        refreshers += {
            SettingsDialogs.cameraSummary(this) { count, note ->
                camData.value(count, SettingsUi.C_TITLE)
                camData.summary(note)
            }
        }
        val camRow = ui.actionRow(cam, "登録した地点", "現在地の登録・CSV の取り込みと書き出し・削除") {
            SettingsDialogs.showCameras(this, this) { refreshAll() }
        }
        refreshers += { camRow.value("${UserCameraStore(this).count()} 件") }
        val hiddenRow = ui.actionRow(cam, "表示しないオービス", "押すと、すべて元に戻します") {
            ui.confirm("表示しないオービス", "「表示しない」にしたオービスを、すべて元に戻しますか？", "元に戻す") {
                prefs.hiddenCameras = emptySet()
                EngineHost.reloadUserCameras()
                refreshAll()
            }
        }
        refreshers += {
            val n = prefs.hiddenCameras.size
            hiddenRow.shown(n > 0)
            hiddenRow.value("$n 件")
        }

        // ---- 地図データ
        val map = ui.section(c, "地図データ", "地図 © OpenStreetMap contributors（ODbL）。施設・設備・ETC 専用の情報は OpenStreetMap の登録内容によります。地図データは毎週作り直し、変わったところがあるときだけ新しい版になります（更新では、変わったところだけを取ります）。")
        versionRow = ui.infoRow(map, "地図データの版（作成日時）", "読み込み中…")
        mapRow = ui.actionRow(map, "最新の地図データに更新", null) { SettingsDialogs.startDownload(this) }
        refreshers += { refreshMap() }
        ui.switchRow(map, "起動時に新しい地図データを確認する", "1 日 1 回。新しい版があればお知らせします（自動では更新しません）", prefs.autoCheckUpdate) {
            prefs.autoCheckUpdate = it
        }

        // ---- Android Auto・電池
        val aa = ui.section(c, "Android Auto・電池")
        val run = ui.actionRow(aa, "スマホを開かずに Android Auto で使う", "電池の設定（最適化しない）と、いまの動作状態を確認します") {
            SettingsDialogs.showRunStatus(this)
        }
        refreshers += {
            val bad = RunDiagnostics.collect(this).filter { !it.ok }
            if (bad.isEmpty()) run.value("問題ありません", SettingsUi.C_OK)
            else run.value("確認が必要: " + bad.joinToString("・") { it.title }, SettingsUi.C_WARN)
        }
        ui.choiceRow(
            aa, "右上のボタンのために空ける広さ",
            arrayOf("自動（標準）", "少し広め", "広め"), prefs.stripExtra,
            "車の画面で、右上の丸いボタンとハイウェイの一覧が重なるときは「少し広め」「広め」に"
        ) {
            prefs.stripExtra = it
            AppSettings.changed(this)
        }
        ui.choiceRow(
            aa, "Android Auto の接続が切れたあと",
            arrayOf("3 分後に終了（標準）", "10 分後に終了", "終了しない"), prefs.carStopAfter,
            "スマホでこのアプリを開いていないとき、車との接続が切れてからこの時間たつと、位置情報の取得と通知を止めます" +
                "（つなぎ直すと続けます。高速道路を走っている間は止めません）。車のメニューの電源のボタンで終了したときは、すぐ止めます。"
        ) { prefs.carStopAfter = it }
        ui.switchRow(
            aa, "電池の節約",
            "高速道路から離れているときや停車中は、位置情報の取得を控えます（高速道路の近くでは毎秒）。オフにすると、いつも毎秒取得します。",
            prefs.batterySaver
        ) { prefs.batterySaver = it }

        // ---- 権限
        val pm = ui.section(c, "権限", "押すと、許可の確認か、端末の設定画面を開きます。")
        val loc = ui.actionRow(pm, "位置情報（正確な位置）", "高速道路の判定・距離・到着予定に使います") {
            askPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
        val mic = ui.actionRow(pm, "マイク", "スペアナで、再生中の音を解析します（録音はしません）") {
            askPermissions(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
        val listener = ui.actionRow(pm, "通知へのアクセス", "曲名・ジャケット・再生の操作に使います") { openNotificationAccess() }
        val notify = if (Build.VERSION.SDK_INT >= 33) {
            ui.actionRow(pm, "通知の表示", "走行中の次の施設などを通知に出します") {
                askPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
        } else null
        refreshers += {
            mark(loc, has(Manifest.permission.ACCESS_FINE_LOCATION), if (has(Manifest.permission.ACCESS_COARSE_LOCATION)) "「おおよその位置」だけ許可（正確な位置が必要）" else null)
            mark(mic, has(Manifest.permission.RECORD_AUDIO))
            mark(listener, isListenerEnabled())
            if (notify != null && Build.VERSION.SDK_INT >= 33) mark(notify, has(Manifest.permission.POST_NOTIFICATIONS))
        }

        // ---- 設定の引き継ぎ（v2.19）
        buildBackup(c)

        // ---- その他
        val ot = ui.section(c, "その他")
        ui.actionRow(ot, "到着予定の学習をリセット", "運転のくせ（速さ）の学習を最初からやり直します（別の人が運転するときなど）") {
            ui.confirm("到着予定の学習をリセット", "これまでに学習した運転のくせを消して、最初から学習し直します。", "リセット") {
                EngineHost.post { it.driver.reset() }
                prefs.driverProfile = null
                toast("リセットしました")
            }
        }
        ui.actionRow(ot, "不具合を報告する", "落ちたときの記録・車の画面の動きの記録を、メールなどで送れます（送る前に内容を確認できます）") {
            SettingsDialogs.shareProblemReport(this)
        }
        ui.actionRow(ot, "プライバシーポリシー", "このアプリが使う情報と、その扱い（ブラウザで開きます）") {
            SettingsDialogs.openPrivacyPolicy(this)
        }
        // 版と版番号（Google Play Console の「バージョン コード」と同じ数）
        ui.actionRow(ot, "このアプリについて", null) { showAbout() }.value("版 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）", SettingsUi.C_SUB)
    }

    /** スペアナの表示の種類・色を変えた（スマホと車の画面にはすぐ反映される） */
    private fun spectrumChanged() {
        AppSettings.changed(this)
        spectrumRefresh?.invoke()
    }

    /**
     * 渋滞情報（リアルタイム）: 取得元（おすすめは TomTom）・API キー（取り方の手順つき）・キーの確認・取得間隔・通信量・いまの状態。
     * API キーは利用者が自分で作って入れる（v2.5 から開発者向け設定から移した）。
     */
    private fun buildTraffic(c: android.widget.LinearLayout) {
        val tr = ui.section(
            c, "渋滞情報（リアルタイム）",
            "高速道路を走行中だけ取得し、到着予定時刻・左の帯の色（赤＝渋滞）・施設の行の「渋滞」「事故」「通行止」に反映します。" +
                "使うには取得元の API キー（無料で作れます。おすすめは TomTom）が必要です。キーは端末の中にだけ保存します。"
        )
        val keys = SettingsDialogs.PROVIDERS.map { it.first }
        val labels = SettingsDialogs.PROVIDERS.map { it.second }.toTypedArray()
        lateinit var keyRow: SettingsUi.Row
        lateinit var guideRow: SettingsUi.Row
        lateinit var testRow: SettingsUi.Row
        lateinit var intervalRow: SettingsUi.Row
        lateinit var shortRow: SettingsUi.Row
        val update = {
            val p = prefs.trafficProvider
            val on = p != "none"
            keyRow.value(SettingsDialogs.maskedKey(prefs.trafficKey(p)), if (prefs.trafficKey(p).isBlank()) SettingsUi.C_WARN else SettingsUi.C_OK)
            guideRow.summary(if (on) "${SettingsDialogs.providerName(p)} の開発者サイトでキーを作る手順" else "おすすめの TomTom の手順を表示します")
            for (r in listOf(keyRow, testRow, intervalRow, shortRow)) r.enabled(on)
        }
        ui.choiceRow(tr, "取得元", labels, keys.indexOf(prefs.trafficProvider).coerceAtLeast(0)) { which ->
            prefs.trafficProvider = keys[which]
            EngineHost.refreshTraffic()
            update()
            if (keys[which] != "none" && prefs.trafficKey(keys[which]).isBlank()) {
                // キーがまだ無いなら、続けて入れてもらう
                SettingsDialogs.editKey(this, keys[which]) { update() }
            }
        }
        keyRow = ui.actionRow(tr, "API キー", "取得元の開発者サイトで作ったキーを貼り付けます") {
            SettingsDialogs.editKey(this, prefs.trafficProvider) { update() }
        }
        guideRow = ui.actionRow(tr, "API キーの取り方", null) { SettingsDialogs.showKeyGuide(this, prefs.trafficProvider) }
        testRow = ui.actionRow(tr, "キーを確かめる", "東名高速（横浜町田IC 付近）のいまの流れを取得して、情報が届くか確かめます") {
            testRow.value("確かめています…", SettingsUi.C_SUB)
            SettingsDialogs.testKey(this, prefs.trafficProvider, prefs.trafficKey(prefs.trafficProvider)) { ok, msg ->
                testRow.value(msg, if (ok) SettingsUi.C_OK else SettingsUi.C_DANGER)
            }
        }
        val ivals = SettingsDialogs.INTERVALS
        intervalRow = ui.choiceRow(tr, "取得間隔", ivals.map { it.second }.toTypedArray(), ivals.indexOfFirst { it.first == prefs.trafficIntervalMin }.coerceAtLeast(0)) {
            prefs.trafficIntervalMin = ivals[it].first
            EngineHost.refreshTraffic()
        }
        shortRow = ui.switchRow(tr, "通信量を抑える", "問い合わせる範囲を前方 60km までにします（通常は 100km）", prefs.trafficShortRange) {
            prefs.trafficShortRange = it
        }
        val status = ui.infoRow(tr, "いまの状態", null)
        refreshers += {
            update()
            val t = EngineHost.latest?.traffic
            val p = prefs.trafficProvider
            val message = t?.message
            val state = t?.let { TrafficText.summary(it) }
            val text = when {
                p == "none" -> "使っていません（自車の走行から渋滞を推定）"
                prefs.trafficKey(p).isBlank() -> "API キーを入れると使えます"
                message != null -> message + (state?.let { "\n前回: $it" } ?: "")
                state != null -> state
                else -> "高速道路を走行中に取得します"
            }
            status.value(text, if (p != "none" && (message != null || t?.let { TrafficText.covered(it) } == false)) SettingsUi.C_WARN else SettingsUi.C_SUB)
        }
    }

    /**
     * 設定の引き継ぎ（v2.19）: 設定・スペアナ・登録したオービス・API キーを 1 つのファイルに書き出す／読み込む。
     * アプリの更新では何もしなくても引き継がれる。機種変更・入れ直しで、端末のバックアップから戻らないときに使う。
     */
    private fun buildBackup(c: android.widget.LinearLayout) {
        val bk = ui.section(
            c, "設定の引き継ぎ",
            "アプリを更新しても、設定・登録したオービス・API キーはそのまま引き継がれます。" +
                "機種変更やアプリの入れ直しのときは、端末のバックアップ（Google アカウント）がオンなら自動で戻ります。" +
                "戻らないときは、ここで書き出したファイルを、入れ直したあとに読み込んでください。"
        )
        ui.actionRow(bk, "設定を書き出す", "設定・スペアナの見た目・登録したオービス・渋滞情報の API キーを、1 つのファイルに保存します") {
            askExport()
        }
        ui.actionRow(bk, "設定を読み込む", "書き出したファイルから、設定を戻します") { openBackupFile() }
    }

    /** 書き出す前に、API キーを含めるかを聞く */
    private fun askExport() {
        val hasKey = SettingsDialogs.PROVIDERS.any { (p, _) -> p != "none" && prefs.trafficKey(p).isNotBlank() }
        if (!hasKey) {
            exportSecrets = false
            createBackupFile()
            return
        }
        val box = android.widget.CheckBox(this).apply {
            text = "渋滞情報の API キーも含める"
            isChecked = true
            setTextColor(AppTheme.colors.body)
        }
        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0)
            addView(box)
            addView(android.widget.TextView(this@SettingsActivity).apply {
                text = "API キーを含めたファイルは、ほかの人に渡さないでください（キーを使われると、利用の回数・料金が発生することがあります）。"
                textSize = 12f
                setTextColor(AppTheme.colors.bodyDim)
                setPadding(0, ui.dp(6), 0, 0)
            })
        }
        AlertDialog.Builder(this, SettingsUi.DIALOG_THEME)
            .setTitle("設定を書き出す")
            .setView(col)
            .setPositiveButton("保存先を選ぶ") { _, _ ->
                exportSecrets = box.isChecked
                createBackupFile()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    /** 書き出すときに API キーを含めるか（保存先を選ぶ画面から戻ったときに使う） */
    private var exportSecrets = true

    private fun createBackupFile() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json")
            .putExtra(Intent.EXTRA_TITLE, SettingsBackup.fileName())
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_BACKUP_EXPORT)
        } catch (e: Exception) {
            toast("ファイルを選ぶ画面を開けませんでした")
        }
    }

    private fun openBackupFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream"))
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_BACKUP_IMPORT)
        } catch (e: Exception) {
            toast("ファイルを選ぶ画面を開けませんでした")
        }
    }

    /** 書き出す（保存先を選んだあと） */
    private fun exportBackup(uri: Uri) {
        val secrets = exportSecrets
        thread(name = "settings-export") {
            val msg = try {
                val a = SettingsBackup.collect(this, secrets)
                SettingsBackup.write(this, uri, a)
                val cams = a.camerasCsv?.let { com.example.highwaymode.core.camera.UserCameras.parse(it).entries.size } ?: 0
                "書き出しました（設定 ${a.settingCount()} 項目・登録したオービス $cams 件" +
                    (if (a.secretCount() > 0) "・API キー" else "") + "）"
            } catch (e: Exception) {
                "書き出せませんでした（${e.message ?: e.javaClass.simpleName}）"
            }
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }
    }

    /** 読み込む（ファイルを選んだあと）: 中身を確かめてから、置き換えてよいかを聞く */
    private fun importBackup(uri: Uri) {
        thread(name = "settings-import") {
            val result: Result<SettingsArchive> = try {
                Result.success(SettingsBackup.read(this, uri))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val a = result.getOrElse { e ->
                    val why = if (e is SettingsArchive.ArchiveException) e.message else "ファイルを読めませんでした（${e.message ?: e.javaClass.simpleName}）"
                    AlertDialog.Builder(this, SettingsUi.DIALOG_THEME)
                        .setTitle("設定を読み込めませんでした")
                        .setMessage(why)
                        .setPositiveButton("閉じる", null)
                        .show()
                    return@runOnUiThread
                }
                val cams = a.camerasCsv?.let { com.example.highwaymode.core.camera.UserCameras.parse(it).entries.size } ?: 0
                val whenText = SettingsDialogs.formatCreated(a.exportedAt)?.removeSuffix(" 作成") ?: a.exportedAt.ifBlank { "不明" }
                val msg = "書き出した日時: $whenText（版 ${a.appVersion.ifBlank { "不明" }}）\n" +
                    "設定 ${a.settingCount()} 項目・登録したオービス $cams 件・API キー ${if (a.secretCount() > 0) "あり" else "なし"}\n\n" +
                    "いまの設定は、ファイルの内容に置き換わります" +
                    (if (a.secretCount() == 0) "（API キーは、いまのものを残します）" else "") +
                    "。登録したオービスは、いまの登録に足します。"
                AlertDialog.Builder(this, SettingsUi.DIALOG_THEME)
                    .setTitle("設定を読み込む")
                    .setMessage(msg)
                    .setPositiveButton("読み込む") { _, _ -> applyBackup(a) }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        }
    }

    private fun applyBackup(a: SettingsArchive) {
        val r = try {
            SettingsBackup.apply(this, a)
        } catch (e: Exception) {
            toast("読み込めませんでした（${e.message ?: e.javaClass.simpleName}）")
            return
        }
        // 音声の読み取り（Shizuku）を使っていた設定なら、許可を取り直す（Shizuku の許可が残っていれば黙って）
        ShizukuHelper.restoreIfNeeded(this)
        val needShizuku = ShizukuHelper.isWanted(this) && !SessionScanner.hasPermission(this)
        val msg = "設定 ${r.settings} 項目を読み込みました" +
            (if (r.secrets > 0) "（API キーを含む）" else "") + "。" +
            (if (r.camerasInFile > 0) "\n登録したオービス: ${r.camerasAdded} 件を追加しました（同じ地点 ${r.camerasInFile - r.camerasAdded} 件は登録済み）。" else "") +
            (if (needShizuku) "\n\n音声の読み取り（Shizuku）は、許可を移せません。必要なら「音楽（スペアナ）」→「音声の読み取り（Shizuku）」で、もう一度許可してください。" else "")
        AlertDialog.Builder(this, SettingsUi.DIALOG_THEME)
            .setTitle("設定を読み込みました")
            .setMessage(msg)
            .setPositiveButton("閉じる") { _, _ -> recreate() }
            .setOnCancelListener { recreate() }
            .show()
    }

    private fun layoutIndex(): Int = when {
        !prefs.autoSwitch -> 2
        prefs.highwayLayout == DualLayout.HIGHWAY.name -> 1
        else -> 0
    }

    private fun refreshMap() {
        val row = mapRow ?: return
        if (prefs.manifestUrl.isBlank()) {
            row.enabled(false)
            row.summary("このアプリには地図データの配布元が設定されていません")
        } else {
            row.enabled(true)
            row.summary(SettingsDialogs.syncProgress())
        }
        SettingsDialogs.mapSummary(this) { row.value(it) }
        versionRow?.let { v ->
            SettingsDialogs.mapVersion(this) { text, note ->
                v.value(text, SettingsUi.C_TITLE)
                v.summary(note)
            }
        }
    }

    private fun mark(row: SettingsUi.Row, ok: Boolean, partial: String? = null) {
        when {
            ok -> row.value("許可済み", SettingsUi.C_OK)
            partial != null -> row.value(partial, SettingsUi.C_WARN)
            else -> row.value("未許可（押して許可）", SettingsUi.C_WARN)
        }
    }

    // ================================================================== よく使う操作

    private fun generalRoadOn(): Boolean = EngineHost.latest?.status == EngineStatus.GENERAL_ROAD_MODE

    private fun showGeneralRoad(on: Boolean) {
        val t = generalTile ?: return
        t.sub.text = if (on) "オン（判定を止めています）" else "オフ"
        t.sub.setTextColor(if (on) SettingsUi.C_WARN else SettingsUi.C_SUB)
    }

    private fun reroute() {
        if (!EngineHost.running) {
            toast("位置情報を許可すると使えます")
            return
        }
        EngineHost.post { it.forceRematch() }
        toast("現在地の道路を再探索します")
    }

    private fun toggleGeneralRoad() {
        if (!EngineHost.running) {
            toast("位置情報を許可すると使えます")
            return
        }
        val on = !generalRoadOn()
        EngineHost.post { it.generalRoadMode = on }
        showGeneralRoad(on)
        toast(if (on) "一般道モードにしました（高速道路の判定を止めます）" else "一般道モードを解除しました")
    }

    private fun quit() {
        ui.confirm("アプリを終了", "位置情報の常駐を止めて、アプリを閉じます。", "終了") {
            TrackingService.stop(this)
            finishAndRemoveTask()
        }
    }

    // ================================================================== 音声案内のテスト

    private fun testVoice() {
        val am = voiceTest ?: AlertManager(this).also {
            it.onUnavailable = { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() } }
            voiceTest = it
        }
        am.preview()
    }

    // ================================================================== 権限

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun isListenerEnabled(): Boolean =
        Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains(packageName) == true

    /** 許可していなければ確認を出す。許可済みなら端末の設定画面（取り消したいとき用） */
    private fun askPermissions(perms: Array<String>) {
        if (has(perms[0])) {
            openAppSettings()
        } else {
            requestPermissions(perms, REQ_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return
        refreshAll()
        SpectrumEngine.retry(applicationContext)
        if (has(Manifest.permission.ACCESS_FINE_LOCATION)) TrackingService.start(this)
        // 確認を出しても許可されず、もう確認が出ない状態 → アプリの設定画面へ
        val blocked = permissions.indices.any { i ->
            grantResults.getOrNull(i) != PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(permissions[i])
        }
        if (blocked && !has(permissions[0])) {
            AlertDialog.Builder(this, SettingsUi.DIALOG_THEME)
                .setTitle("権限の設定")
                .setMessage("確認の画面が出ない状態です。アプリの設定 →「権限」で許可してください。")
                .setPositiveButton("設定を開く") { _, _ -> openAppSettings() }
                .setNegativeButton("閉じる", null)
                .show()
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            toast("設定を開けませんでした")
        }
    }

    private fun openNotificationAccess() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (e: Exception) {
            toast("設定を開けませんでした")
        }
    }

    // ================================================================== オービスの CSV

    override fun importCameraCsv() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/csv", "text/comma-separated-values", "text/plain", "application/octet-stream"))
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_IMPORT)
        } catch (e: Exception) {
            toast("ファイルを選ぶ画面を開けませんでした")
        }
    }

    override fun exportCameraCsv() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/csv")
            .putExtra(Intent.EXTRA_TITLE, "highway_cameras.csv")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_EXPORT)
        } catch (e: Exception) {
            toast("ファイルを選ぶ画面を開けませんでした")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQ_BACKUP_EXPORT -> {
                exportBackup(uri)
                return
            }
            REQ_BACKUP_IMPORT -> {
                importBackup(uri)
                return
            }
        }
        val store = UserCameraStore(this)
        thread(name = "camera-csv") {
            val msg = try {
                when (requestCode) {
                    REQ_IMPORT -> {
                        val (added, skipped) = store.import(uri)
                        EngineHost.reloadUserCameras()
                        "取り込みました: $added 件" + if (skipped > 0) "（読めなかった行 $skipped）" else ""
                    }
                    REQ_EXPORT -> {
                        store.export(uri)
                        "書き出しました: ${store.count()} 件"
                    }
                    else -> null
                }
            } catch (e: Exception) {
                "失敗しました: ${e.message}"
            }
            if (msg != null) {
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    refreshAll()
                }
            }
        }
    }

    // ================================================================== このアプリについて

    private fun showAbout() {
        val msg = """
            音楽（Spectrum）とハイウェイモードを 1 つにまとめたアプリです。

            ・高速道路の外: 再生中の曲（ジャケット・曲名・操作）とスペクトラムアナライザーを表示します。
            ・高速道路・有料道路・都市高速・主要バイパス（名豊道路・名阪国道など）に入ると、自動で 2 画面（左に音楽、右にハイウェイモード）に切り替わり、出ると音楽の画面に戻ります。下のバー（車によっては画面の右上のボタン）でいつでも切り替えられます。
            ・ハイウェイモード: 前方の IC / JCT / SA / PA / スマート IC / 本線料金所までの距離と到着予定時刻、SA/PA の設備、ETC 専用、渋滞・事故・通行止め、オービスを表示します。
            ・Android Auto に対応しています（車速・ETC カード・燃料の情報も使います）。

            再生中の曲の情報・音の解析結果は端末の中だけで使い、外へ送りません（録音もしません）。位置情報も端末の中で使います。外へ送るのは、渋滞情報を使う設定にしたときの提供元への問い合わせ（前方の道路の位置）と、地図データに無い地域を走るときの地図の取得（おおよその位置）だけです。開発者に送ることはありません。

            地図データ © OpenStreetMap contributors（ODbL）
            施設・設備・ETC 専用の情報は OpenStreetMap の登録内容に依存します。運転中は画面を注視せず、安全を最優先にしてください。
        """.trimIndent()
        AlertDialog.Builder(this, SettingsUi.DIALOG_THEME)
            .setTitle(getString(R.string.app_name) + "　版 " + BuildConfig.VERSION_NAME + "（" + BuildConfig.VERSION_CODE + "）")
            .setMessage(msg)
            .setPositiveButton("閉じる", null)
            .setNeutralButton("プライバシーポリシー") { _, _ -> SettingsDialogs.openPrivacyPolicy(this) }
            .show()
    }

    companion object {
        private const val REQ_PERMISSIONS = 30
        private const val REQ_IMPORT = 20
        private const val REQ_EXPORT = 21
        private const val REQ_BACKUP_EXPORT = 22
        private const val REQ_BACKUP_IMPORT = 23
    }
}

/** スマホの画面の設定（画面の向き・画面を消さない）を画面に当てはめる */
object ScreenOptions {

    fun applyOrientation(a: Activity, prefs: Prefs) {
        val want = when (prefs.orientation) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (a.requestedOrientation != want) a.requestedOrientation = want
    }

    /** 画面を消さない（いつも / 高速道路を走行中だけ / 端末の設定どおり） */
    fun applyKeepScreenOn(a: Activity, prefs: Prefs, onHighway: Boolean) {
        val keep = when (prefs.keepScreenOn) {
            0 -> true
            1 -> onHighway
            else -> false
        }
        if (keep) a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
