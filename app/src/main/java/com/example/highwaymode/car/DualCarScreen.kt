package com.example.highwaymode.car

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RenderNode
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.example.highwaymode.CrashLog
import com.example.highwaymode.R
import com.example.highwaymode.core.dual.Box
import com.example.highwaymode.core.dual.CarButtons
import com.example.highwaymode.core.dual.CarScreenKey
import com.example.highwaymode.core.dual.DualFrame
import com.example.highwaymode.core.dual.DualGeometry
import com.example.highwaymode.core.dual.DualLayout
import com.example.highwaymode.core.dual.PanProbe
import com.example.highwaymode.core.dual.PanelForm
import com.example.highwaymode.core.dual.TapFilter
import com.example.highwaymode.core.engine.HighwaySnapshot
import com.example.highwaymode.data.AppSettings
import com.example.highwaymode.data.LocalState
import com.example.highwaymode.data.Prefs
import com.example.highwaymode.dual.DualMode
import com.example.highwaymode.dual.ModeBarRenderer
import com.example.highwaymode.engine.EngineHost
import com.example.highwaymode.nav.NavNotifications
import com.example.highwaymode.ui.BarColors
import com.example.highwaymode.ui.PanelRenderer
import com.example.spectrum.LightSheet
import com.example.spectrum.MediaTracker
import com.example.spectrum.NowPlaying
import com.example.spectrum.PlayerRenderer
import com.example.spectrum.SpectrumEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * 車の画面（Android Auto）。ナビ用テンプレートの地図面に、Spectrum とハイウェイモードを描く。
 *
 *  - 高速道路の外: Spectrum を全画面（従来の Spectrum と同じ）
 *  - 高速道路の対象エリアに入ると自動で 2 画面（左: Spectrum の縦レイアウト / 右: ハイウェイモード）
 *  - 下部に切替バー（音楽 / 2画面 / ハイウェイ / ≡ メニュー）。v2.17 から高速道路の外でもいつも出す
 *    （右上のボタンの代わりに「アップデートを確認」しか出ない車があった。右上のボタンが出なくても、画面のタッチで操作できるように）。
 *    v2.18 から、2 画面のときはハイウェイモード側の下だけに置き、Spectrum 側は下端まで使う
 *  - 右上のボタン（Android Auto が出す。1 つは必ず要る）は v2.18 から、画面のタップが届いたことのある車では 1 つだけ（アイコン）:
 *    高速道路では「オービス登録」、外では「スペアナの表示」。画面の切替・メニューは下部バーと重複するので出さない（利用者の指示）
 *
 * **画面にさわっても届かない車（v2.31）**: 利用者の報告「画面をタッチしても反応しない不具合が直っていない。下部の 3 つのボタンと
 * 再生ボタンなどの全てが反応しない。ほかのアプリではタップは反応する」。画面のタッチは、テンプレートの「地図の操作」のボタンに
 * Action.PAN を入れたアプリに届く決まりで、v2.28 から入れているが、この車（描画面 710×480）ではタップが 1 回も届かなかった。
 * Android Auto の資料にも「車によっては届かない。必要な操作はボタンで用意すること」とある（決まり・車ごとの記録は core の dual/CarTouch）。
 * そこで、タップが一度も届いていない車では（[hostButtons]。タッチのできない車・ダイヤル操作の車も。設定で固定もできる）:
 *  - 操作は、どの車でも押せる Android Auto のボタンで行う。右上に、ほかの 2 つの画面・再生／一時停止・次の曲（隠さない指定つき）。
 *    1 画面のときは、操作した直後だけ右端にも、メニューと、前の曲（音楽）・オービス登録（ハイウェイ）（[StripKind.HOST]・[mapButtons]）。
 *    2 画面では右端には出さない（出ている間は施設の一覧が狭くなり、名前が読めなくなるため）
 *  - 押しても届かない下部バー・再生ボタン・ページ送りは描かず、その分だけ音楽とハイウェイを大きくする（DualGeometry.carHostButtons）
 *  - タップが届いたら（その車で最初の 1 回だけ）、画面のボタンで操作する表示に替えて、車の画面ごとに覚える
 *
 * 描画は専用スレッド（表示用の優先度）で、決まった間隔で行う。
 * Spectrum が再生中で見えている間は 30fps（Android Auto の映像と同じ程度）、一時停止中は 15fps、
 * ハイウェイだけのときは 10fps（下のバーの曲名を流している間は 30fps）。
 * ハイウェイモードの画面は内容が変わったとき（約 1 秒ごと）だけ描き直し、間は記録した描画を再生する。
 *
 * **画面へ出す時刻をそろえる（v2.15）**: Android Auto の映像は、スマホの中の画面の合成（約 16.7ms ごと）を通って車へ送られる。
 * 出す時刻が数 ms ずつぶれると、合成の区切りをまたいだフレームだけ 1 区切り遅れ、動きがときどき引っかかって見える
 * （利用者の報告: Android Auto でスペアナがときどきカクつく）。そこで
 *  - 出す時刻は 33.33ms ごとの決まった時刻（ナノ秒で管理）にする。描くのにかかる時間（最近の最大に近い値）だけ前から描き始め、
 *    描き終わったら決まった時刻まで待ってから出す。描くのにかかる時間が変わっても、出す時刻は変わらない
 *  - 約 1 秒ごとのハイウェイモードの画面の描き直しは、フレームを出した直後の空き時間に行う（その分だけ遅れるフレームを作らない）
 *
 * **起動直後・大きい画面のカクつき（v2.21）**: 利用者の報告「Android Auto の起動時や、大きい画面のディスプレイオーディオで、
 * ときどきスペアナがカクつく」「画面の切り替えがもっさりする」。
 *  - ハイウェイモードの画面の約 1 秒ごとの描き直しは、v2.15 からフレームを出した直後の空き時間に描画スレッドで行っていたが、
 *    描き直しにかかる時間が空き時間より長いと次のフレームが遅れる。1 秒に 1 回しか動かない処理は、起動してしばらくは
 *    速いコードに置き換わらない（Android の実行時の最適化が進まない）うえ、大きい画面では行・文字が多い。そこで、
 *    描き直しは別のスレッド（car-panel）で裏の記録に描き、できあがったら表と入れ替える（2 枚の記録を交互に使う）。
 *    すぐ反映したいとき（操作・区画の変更）だけ、これまでどおり描画スレッドでその場で描く
 *  - 下部の切替バーは毎フレーム描いていた（文字の幅を測る・文字列を作る処理が毎回あった）。記録（RenderNode）に描いておき、
 *    中身（画面構成・エンジンの状態・曲・案内の文・曲名の流し表示）が変わったとき・1 秒ごとだけ描き直す
 *  - 利用者がボタンで画面を切り替えたときは、黒からのフェード（約 0.26 秒）をやめてすぐ切り替える（自動の切替だけ短くフェード）
 *  - 確認用に、描画の様子（1 秒あたりのフレーム数・遅れたフレーム・描く時間）を「車の画面の表示範囲（確認用）」に出す
 *  - 開発者向け設定で 60fps にもできる（試験。車・スマホによっては、なめらかになる）
 *
 * 表示する状態は、毎フレーム エンジンの最新の状態（EngineHost.latest）を読む。
 * 画面の状態（他の画面を重ねた・Android Auto の別のアプリを前に出した）によらず、スマホの画面と同じ内容になる。
 *
 * 右上のボタン（Android Auto が表示。操作しないと約 10 秒で隠れる）のために画面を下げない（[StripKind.HOST] のときは隠れないので、いつも空ける）。
 * 画面いっぱいに描き、ボタンが出ている間だけ、施設の一覧の列をボタンの下へずらす。
 * ボタンが隠れたことを表示範囲の通知で知らせてこない車もあるので、最後の操作（タップ・ボタン・画面の表示）から
 * 約 10 秒たったら、通知が無くても隠れたとみなして画面いっぱいに戻す（ずらす・戻すときは短くなめらかに動かす）。
 */
class DualCarScreen(carContext: CarContext, private val onReady: () -> Unit) :
    Screen(carContext), SurfaceCallback, DualMode.Listener {

    companion object {
        private const val TAG = "DualCarScreen"
        /** Spectrum が再生中で見えているときの描画間隔（30fps） */
        private const val FRAME_MS = 1000.0 / 30.0
        /** 開発者向け設定で 60fps を選んだとき（v2.21。試験） */
        private const val FRAME_MS_60 = 1000.0 / 60.0
        /** Spectrum が見えていて一時停止中の描画間隔（曲名の流し表示用。15fps） */
        private const val PAUSED_FRAME_MS = 1000.0 / 15.0
        /** ハイウェイモードだけのときの描画間隔 */
        private const val IDLE_FRAME_MS = 100.0
        // ---- 画面へ出す時刻の管理（System.nanoTime 基準）
        /** 描くのにかかる時間の見積もりの初期値・下限・上限 [ns] */
        private const val DRAW_COST_START_NS = 6_000_000L
        private const val DRAW_COST_MIN_NS = 2_000_000L
        private const val DRAW_COST_MAX_NS = 20_000_000L
        /** 見積もりを 1 フレームごとに下げる量 [ns]（たまに重いフレームがあっても、約 1 秒に 1ms ずつ元に戻る） */
        private const val DRAW_COST_DECAY_NS = 30_000L
        /** 見積もりに足す余裕 [ns] */
        private const val DRAW_MARGIN_NS = 1_500_000L
        /** Handler に起こしてもらう時刻を、描き始める時刻のどれだけ前にするか [ns]（Handler は 1ms 刻みなので、残りは正確に待つ） */
        private const val WAKE_EARLY_NS = 2_000_000L
        /** 出す時刻がこれ以上遅れたら、決まった時刻を数え直す [ns] */
        private const val ON_TIME_NS = 3_000_000L
        /** 予定の時刻をこれ以上過ぎていたら（止まっていた）、いまから数え直す [ns] */
        private const val LATE_RESET_NS = 50_000_000L

        /** 曲情報の取りこぼしを確認する間隔 */
        private const val HEAL_MS = 2000L
        /** ハイウェイモードの画面を描き直す間隔（時計・残り時間） */
        private const val PANEL_REFRESH_MS = 1000L
        /** 下部の切替バーを描き直す間隔（到着予定の時刻など。中身が変わったときは、すぐ描き直す） */
        private const val BAR_REFRESH_MS = 1000L
        /**
         * 自動の切替（高速道路に入った・出た）のときのフェードの長さと、最初の暗さ（0〜255）。
         * 利用者がボタンで切り替えたときはフェードしない（v2.21。v2.20 までは 260ms・170 で、もっさりして見えた）
         */
        private const val AUTO_FADE_MS = 180L
        private const val AUTO_FADE_ALPHA = 120
        /**
         * ハイウェイだけにしてから Spectrum の音声解析を止めるまで（すぐ戻す場合に備える）。
         * v2.21 で 4 秒 → 30 秒（戻したときに解析の付け直し・音量の慣らしからやり直さず、すぐ動くように。解析は軽い）
         */
        private const val SPECTRUM_RELEASE_DELAY_MS = 30_000L
        /**
         * 右上のボタンが、最後の操作から隠れるまで。Android Auto は約 10 秒操作が無いとボタンを隠す
         * （この時間はアプリからは変えられない）。隠れたことを知らせてこない車でも、この時間で一覧を元に戻す
         */
        private const val STRIP_HIDE_MS = 10_000L
        /** 一覧をボタンの下へずらす・戻す動きの時定数（約 0.2 秒で動き終わる） */
        private const val SHIFT_TAU_MS = 70.0
        /** 画面が出てから、表示範囲の左右の端の知らせが落ち着いたとみなすまで（知らせが来たら、そこから数え直す） */
        private const val AREA_SETTLE_MS = 700L
        /** 表示範囲の知らせが来ない車で、待つのをやめるまで */
        private const val AREA_WAIT_MS = 1500L
        /** テンプレートを渡してからこの時間 [ms] がたったあとの左右の端の変化は、自分のボタンのためではないとみなす */
        private const val TEMPLATE_AREA_MS = 1500L
        /** 左右の端を覚え直す回数の上限（1 回の接続で。覚え直すたびにボタンが出直すため） */
        private const val MAX_REBASE = 2
        /** 右上のボタン（アイコンだけ）が 1 つのときの幅の見積もり [dp]（画面の端・すき間を含む） */
        private const val STRIP_ICON_DP = 72f
        /** 右上にアイコンだけのボタンを並べたときの、1 つの幅（すき間を含む）と、画面の端との間の見積もり [dp]（v2.31） */
        private const val STRIP_EACH_DP = 80f
        private const val STRIP_EDGE_DP = 12f
        /** 右端に縦に並ぶボタンの列の幅の見積もり [dp]（表示範囲で知らせてこない車。v2.31） */
        private const val SIDE_DP = 80f
        /** 右端のボタンを使う、画面の幅の下限 [dp] */
        private const val SIDE_MIN_WIDTH_DP = 520f
        /** 右端のボタンの列の幅が、これより小さい違いなら同じとみなす [dp] */
        private const val SIDE_SAME_DP = 6f
        /** 知らせてきた右上のボタンの下端が、画面の高さのこの割合より下なら、ボタンのものとはみなさない */
        private const val STRIP_MAX_PART = 0.35f
        /** [repeatable] の値（ページ送りは PanelRenderer.BUTTON_PAGE_*） */
        private const val REPEAT_NONE = -1
        private const val REPEAT_SKIP = 100
        /** 車の画面を出してから、メニューの見本の絵を作り始めるまで（起動直後の描画と重ならないように） */
        private const val PREWARM_DELAY_MS = 8000L
        /** 音楽とハイウェイの区切り線（ダークテーマ。ライトは [BarColors.LIGHT] の線の色） */
        private val DARK_DIVIDER = Color.rgb(24, 38, 50)

        /**
         * 右上のボタンの下端の見積もり [dp]（上の余白 12 ＋ ボタン 60 ＋ 一覧との間 8）。
         * 車によっては Android Auto が知らせる表示範囲の上端がボタンの下端より小さく、
         * その分だけ下げると一覧がボタンに重なる（v2.6 まで）。知らせてくる値とこの見積もりの大きいほうまで下げる
         */
        private const val STRIP_BOTTOM_DP = 80f

        /** 確認用（開発者向け設定）: 車の画面の大きさ・Android Auto が知らせた表示範囲・一覧を下げた量 */
        @Volatile
        var areaInfo: String = "まだ車の画面を表示していません"
            private set
    }

    private val prefs = Prefs(carContext)
    private val local = LocalState(carContext)
    private val main = Handler(Looper.getMainLooper())

    // ---- 描画部品
    // 2 画面の左側は、運転中でも読めるよう曲名・アルバム名・アーティスト名を大きくした表示（large）
    private val music = PlayerRenderer().apply {
        onArtTap = { openPlayingAppOnCar() }
    }
    private val panel = PanelRenderer(1f).apply {
        showButtons = false
        attribution = true
        // 時刻は Android Auto が出すので省き、見出しの右側は右上のボタンのために空ける
        showClock = false
        displayMode = prefs.displayMode
        // 車の画面は離れて見るので、縦長の並びで施設の行が小さくなる区画では、大きな行の並びにする（v2.28）
        minRowDp = PanelForm.CAR_MIN_ROW_DP
    }
    private val bar = ModeBarRenderer(1f).apply {
        // 右上のボタンが出ない車でも、メニュー（画面の切替・スペアナの表示・設定）を開けるように（v2.17）
        showMenuButton = true
        menuAsLines = true
        idleHint = "高速道路に入ると自動で 2 画面になります"
    }
    private val dividerPaint = Paint().apply { color = DARK_DIVIDER }
    private val fadePaint = Paint()
    /** ライトテーマの地（画面全体で 1 枚のシート。v2.29） */
    private val sheet = LightSheet.Painter()
    /** いま描いているテーマ（描画スレッド。[CarTheme.light] が変わったら [applyTheme]） */
    private var lightShown = false

    // ---- 描画面（描画スレッドとメインスレッドで共有）
    @Volatile private var surface: Surface? = null
    /** Android Auto と取り決めた Car App API のレベル（確認用。読めなければ -1） */
    @Volatile private var hostApiLevel = -1
    @Volatile private var width = 0
    @Volatile private var height = 0
    @Volatile private var density = 1f
    private var dpi = 0
    private val visible = Rect()
    private val stable = Rect()
    /** 描画スレッドで使う写し（毎フレームの確保をしない） */
    private val vCopy = Rect()
    private val sCopy = Rect()
    /** Android Auto が右上のボタンの表示・非表示を表示範囲で知らせてくる（一度でも隠れたのを確認した） */
    @Volatile private var hostReportsStrip = false
    /**
     * 右上のボタンが出た（出たまま）とみなした時刻（SystemClock.uptimeMillis）。
     * 画面の表示・タップ・ボタンの操作・表示範囲の上端が下がった通知のたびに更新し、
     * ここから [STRIP_HIDE_MS] たったらボタンは隠れたとみなす
     */
    @Volatile private var stripShownAt = SystemClock.uptimeMillis()
    /** 目標へなめらかに近づける値 [px]（ボタンが出る・隠れるときに、一覧が飛ばずに動く） */
    private class Glide {
        private var shown = 0f
        private var at = 0L

        /** @return いまの値（動き終わったら [target] と同じ） */
        fun to(target: Float, now: Long): Float {
            val dt = (now - at).coerceIn(16L, 100L)
            at = now
            val diff = target - shown
            shown = if (abs(diff) < 1f) target else shown + diff * (1f - exp(-dt / SHIFT_TAU_MS).toFloat())
            return shown
        }
    }
    /** いま一覧を下へずらしている量・右を空けている幅（描画スレッド専用） */
    private val shiftDown = Glide()
    private val shiftSide = Glide()
    /** 次のフレームを画面へ出す予定の時刻 [ns]（System.nanoTime 基準。0 = 予定なし: すぐ描く。描画スレッド専用） */
    private var postAtNs = 0L
    /** 「すぐ描く」の依頼の数（メインスレッドが進める。最初の 1 回も依頼として数える） */
    @Volatile private var frameRequests = 1
    /** 描画スレッドが応えた依頼の数（描画スレッド専用） */
    private var handledRequests = 0
    /** 描き始めてから画面へ出せるようになるまでの時間の見積もり [ns]（描画スレッド専用） */
    private var drawCostNs = DRAW_COST_START_NS
    /** いまのフレームを描き終えた（出せるようになった）時刻 [ns]。描かなかったら 0（描画スレッド専用） */
    private var frameReadyNs = 0L
    /** 右上のボタンの組み合わせ（v2.18） */
    private enum class StripKind {
        /** 操作を Android Auto のボタンで行う車（[hostButtons]。v2.31）: ほかの 2 つの画面・再生／一時停止・次の曲（アイコンだけ） */
        HOST,
        /** 画面のボタンで操作できる車・高速道路の外: スペアナの表示（アイコンだけ） */
        TOUCH_MUSIC,
        /** 画面のボタンで操作できる車・高速道路: オービス登録（アイコンだけ） */
        TOUCH_HIGHWAY
    }

    /** テンプレートに入れるもの。これが変わるときだけ作り直す（作り直すと Android Auto がボタンを出し直すため） */
    private data class TemplateKey(
        val kind: StripKind,
        /** Action.PAN（画面のタッチを受け取る指定）を入れる */
        val pan: Boolean,
        /** いまの画面（[StripKind.HOST] だけ。右上に、ほかの 2 つの画面を並べるため） */
        val layout: DualLayout? = null,
        /** 右端（「地図の操作」のボタン）に、メニューなどを入れる（[StripKind.HOST] の、1 画面のとき） */
        val side: Boolean = false,
        /** 右端に、オービス登録も入れる（高速道路での「ハイウェイだけ」） */
        val camera: Boolean = false,
        /** 右端を使えないので、右上の 4 つ目を「次の曲」ではなくメニューにする */
        val menuOnTop: Boolean = false
    )

    /**
     * この車の画面に、画面のタップが届いたことがある（v2.18）。届いたことがあれば、操作は画面の下のバーなどで行う。
     * v2.28 から車の画面ごとに覚える（[LocalState]。v2.27 までは全部の車で 1 つで、別の車で届いたあとは、届かない車でも
     * 右上に画面切替が出なかった）。画面の見分けが付くまでは、最後に使った画面と同じとみなす
     */
    @Volatile private var touchSeen = local.carTouchSeen(local.carLastScreen)
    /** 操作ボタンの出し方の設定（[CarButtons] の番号） */
    @Volatile private var buttonSetting = prefs.carButtons
    /** 操作を Android Auto が描くボタンで行う（v2.31。画面にさわっても届かない車。描画スレッドも読む） */
    private val hostButtons: Boolean get() = CarButtons.useHost(buttonSetting, touchSeen)
    /** 最後に作ったテンプレートの中身 */
    @Volatile private var templateKey: TemplateKey? = null
    /** 右端のボタンを受け付けない車（メニューは右上に入れる） */
    private var sideFailed = false
    /** 右端のボタンの列の分だけ狭くなった幅 [px]（0 = まだ知らせが無い）と、左右の端を覚え直した回数 */
    private var sideWidth = 0
    private var rebases = 0
    /** 右端のボタンを外した直後: 表示範囲の知らせが元の幅に戻るまで、入れる前の端のまま描く時刻（並びが一瞬ずれて見えないように） */
    @Volatile private var sideGoneUntil = 0L
    /** [StripKind.HOST] の右上のボタンの下端 [px]（この描画面で知らせてきた値の最大。描画スレッドも読む） */
    @Volatile private var hostStripH = 0f
    /** 右端のボタンが隠れたことを、表示範囲で知らせてくる（一度でも確認した） */
    @Volatile private var hostReportsSide = false
    // 確認用（開発者向け設定）: Android Auto が描いたボタンが押された回数と、最後の 1 回
    @Volatile private var pressCount = 0
    @Volatile private var lastPress = ""

    // ---- 画面のタッチの受け取り方（v2.28。メインスレッド専用。probe は描画スレッドも読むので visible の鍵を取ってから）
    /** いまの車の画面の見分け（表示範囲が落ち着くまで null） */
    @Volatile private var screenKey: String? = null
    /** この車はタッチできる: この接続の間に画面のタップが届いた、または前に届いたことのある画面だった（画面の大きさが変わっても同じ車） */
    private var tapped = false
    /** Action.PAN を入れるかの判断（描画面の大きさごと） */
    private val probes = HashMap<String, PanProbe>()
    @Volatile private var probe = PanProbe(1f)
    private var tapFilter = TapFilter(1f)
    /** 最後に見た左右の端（変わったときだけ、落ち着くのを待ち直す） */
    private var areaL = -1
    private var areaR = -1
    private var panSetting = prefs.carPan
    // 確認用（開発者向け設定）: 届いた操作の数と、最後のタップ
    @Volatile private var tapCount = 0
    @Volatile private var dragCount = 0
    @Volatile private var zoomCount = 0
    @Volatile private var lastTap = ""
    /** 画面に触れると Android Auto は右上のボタンを出し直す。出し直したのに、どの操作も届かなかった回数（＝届いていないタッチ） */
    @Volatile private var silentTouches = 0
    private var gestureAt = 0L
    /** 最後に押した物が、押した分だけ効くもの（ページ送りのボタンの番号・曲送り REPEAT_SKIP）ならその番号。ほかは REPEAT_NONE */
    private var repeatable = REPEAT_NONE
    private var templateAt = 0L
    @Volatile private var snap: HighwaySnapshot? = EngineHost.latest
    @Volatile private var lastFrame: DualFrame? = null
    @Volatile private var panelInvalid = true
    /**
     * ハイウェイモードの画面の中身が古くなった（新しい位置情報が来た）。[panelInvalid] と違い、急がない:
     * 次のフレームを出した直後の空き時間に描き直す（描き直しの分だけフレームが遅れないように）
     */
    @Volatile private var panelStale = false
    /** 自動切替の設定（描画スレッドで設定を読まないよう、メインスレッドで写しておく） */
    @Volatile private var autoSwitch = prefs.autoSwitch
    /** 再生中の描画間隔（30fps。開発者向け設定で 60fps。v2.21） */
    @Volatile private var frameMs = if (prefs.carFps60) FRAME_MS_60 else FRAME_MS

    private var drawThread: HandlerThread? = null
    @Volatile private var drawHandler: Handler? = null

    // ---- ハイウェイモード画面の記録（Android 10 以降。v2.21 から 2 枚を交互に使う）
    /** 描画スレッドが毎フレーム描く記録（表）と、別のスレッドが描き直す記録（裏）。型は RenderNode（Android 9 以前で読み込まないよう Any） */
    private var panelFront: Any? = null
    private var panelBack: Any? = null
    /** 裏の記録を別のスレッドで描き直している最中（描画スレッド専用） */
    private var panelRecording = false
    /** 別のスレッドで描き直し終えた裏の記録（別のスレッドが書き、描画スレッドが受け取る） */
    @Volatile private var panelResult: PanelResult? = null
    /** 記録の世代（その場で描き直したら増やす。古い世代の描き直しは使わない。描画スレッド専用） */
    private var panelGen = 0
    private var panelThread: HandlerThread? = null
    @Volatile private var panelHandler: Handler? = null
    /** ハイウェイモードの画面の部品（PanelRenderer）を 2 つのスレッドで同時に使わないための鍵 */
    private val panelLock = Any()
    private var panelDrawnAt = 0L
    /** 記録したときの区画と画面の大きさ（変わったら描き直す。毎フレーム文字列を作らないよう数値で持つ） */
    private var panelBoxL = -1f
    private var panelBoxT = -1f
    private var panelBoxR = -1f
    private var panelBoxB = -1f
    private var panelSurfaceW = 0
    private var panelSurfaceH = 0
    /** ハイウェイモードの画面の中で、ボタンなどのために空ける所（描画スレッドが決め、記録するときに部品へ渡す） */
    private class PanelSpace(
        /** 右上のボタンが出ている間だけ: 空ける幅・一覧を下げる量 */
        val topW: Float, val topH: Float,
        /** 右端のボタンが出ている間だけ: 空ける幅 */
        val sideW: Float,
        /** いつも出ている右上のボタンの下端・左の欄の下に曲名を出す高さ（[StripKind.HOST]） */
        val fixedTop: Float, val infoH: Float,
        /** 並べ方（null なら、部品が区画の大きさから決める）・ページ送りのボタンを描く */
        val form: PanelForm?, val pages: Boolean
    ) {
        fun same(topW: Float, topH: Float, sideW: Float, fixedTop: Float, infoH: Float, form: PanelForm?, pages: Boolean) =
            topW == this.topW && topH == this.topH && sideW == this.sideW && fixedTop == this.fixedTop && infoH == this.infoH &&
                form == this.form && pages == this.pages
    }
    private var panelSpace = PanelSpace(0f, 0f, 0f, 0f, 0f, null, true)

    /** 別のスレッドで描き直した記録（node は RenderNode）と、その世代・かかった時間 */
    private class PanelResult(val node: Any, val gen: Int, val costNs: Long)

    // ---- 下部の切替バーの記録（Android 10 以降。v2.21。中身が変わったときだけ描き直す）
    private var barNode: Any? = null
    private var barL = -1f
    private var barT = -1f
    private var barR = -1f
    private var barB = -1f
    private var barSurfaceW = 0
    private var barSurfaceH = 0
    private var barInfo = false
    private var barLayout: DualLayout? = null
    private var barSnap: HighwaySnapshot? = null
    private var barHint: String? = null
    private var barTitle: String? = null
    private var barArtist: String? = null
    private var barPlaying = false
    private var barArt: Any? = null
    /** 次に描き直す時刻（SystemClock.uptimeMillis。曲名を流している間は 0 = 毎フレーム） */
    private var barNextAt = 0L

    // ---- 描画の様子（確認用。描画スレッド専用。1 秒ごとに文字にする。v2.21）
    private var statSince = 0L
    private var statFrames = 0
    private var statLate = 0
    private var statDrawSumNs = 0L
    private var statDrawMaxNs = 0L
    private var statPanelSyncNs = 0L
    @Volatile private var statPanelBgNs = 0L
    private var statText = ""

    // ---- Spectrum の音声解析
    private val specListener: (FloatArray) -> Unit = { music.setSpectrum(it) }
    private var spectrumAcquired = false
    private val releaseSpectrum = Runnable { stopSpectrum() }

    private val snapshotListener = EngineHost.SnapshotListener { s ->
        snap = s
        panelStale = true
    }

    private val frame = object : Runnable {
        override fun run() {
            val h = drawHandler ?: return
            // 二重に予約されていたら 1 つにまとめる
            h.removeCallbacks(this)
            val requests = frameRequests
            // 「すぐ描く」の依頼が来ていたら（最初・タップなど）、予定の時刻を待たずに描いて、そこから数え直す。
            // 依頼は数で見分ける（予定の時刻を別のスレッドから書き換えると、ここで書き戻してしまうことがあるため）
            var target = if (requests != handledRequests) 0L else postAtNs
            handledRequests = requests
            // 大きく遅れたとき（止まっていた）も、そこから数え直す
            if (target != 0L && System.nanoTime() - target > LATE_RESET_NS) target = 0L
            // 描き始める時刻まで正確に待つ（描き始めの間隔がそろうと、経過時間で計算している動きもそろう）
            if (target != 0L) waitUntil(target - drawCostNs - DRAW_MARGIN_NS)
            val t0 = System.nanoTime()
            frameReadyNs = 0L
            val periodMs = try {
                drawFrame(target)
            } catch (e: Exception) {
                Log.w(TAG, "draw failed: ${e.message}")
                CrashLog.note("車の画面: 描画", e)
                IDLE_FRAME_MS
            }
            val posted = System.nanoTime()
            // 描くのにかかった時間の見積もり（最近の最大に近い値。少しずつ下げる）
            if (frameReadyNs != 0L) {
                val cost = frameReadyNs - t0
                drawCostNs = max(cost, drawCostNs - DRAW_COST_DECAY_NS).coerceIn(DRAW_COST_MIN_NS, DRAW_COST_MAX_NS)
                // 確認用の数（描き終えたのが出す予定の時刻より 1ms 以上後なら「遅れた」）
                statFrames++
                statDrawSumNs += cost
                if (cost > statDrawMaxNs) statDrawMaxNs = cost
                if (target != 0L && frameReadyNs - target > 1_000_000L) statLate++
            }
            // ハイウェイモードの画面の記録が古くなっていたら、別のスレッドで描き直してもらう（v2.21。描画スレッドは待たない）
            try {
                schedulePanelRefresh()
            } catch (e: Exception) {
                Log.w(TAG, "panel refresh failed: ${e.message}")
                CrashLog.note("車の画面: ハイウェイ側の描き直しの依頼", e)
            }
            // 描いている間に「すぐ描く」の依頼が来ていたら、その予約に任せる
            if (frameRequests != requests) return
            // 次に出す時刻: 予定どおり出せたなら予定の時刻から数える（ずれをためない）。遅れたら出した時刻から
            val base = if (target != 0L && posted - target < ON_TIME_NS) target else posted
            val next = base + (periodMs * 1_000_000.0).toLong()
            postAtNs = next
            val wakeNs = next - drawCostNs - DRAW_MARGIN_NS - WAKE_EARLY_NS
            h.postDelayed(this, ((wakeNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L))
        }
    }

    /** 決まった時刻まで待つ（描画スレッド。Handler の 1ms 刻みより細かく合わせる） */
    private fun waitUntil(deadlineNs: Long) {
        while (true) {
            val left = deadlineNs - System.nanoTime()
            // 長すぎる待ちはしない（予定の計算違いに備える）
            if (left <= 0L || left > 200_000_000L) return
            LockSupport.parkNanos(left)
            if (Thread.currentThread().isInterrupted) return
        }
    }

    /** 曲情報が空になっていたら取り直す（Spectrum と同じ）。スマホで設定を変えたら読み直す */
    private val heal = object : Runnable {
        override fun run() {
            MediaTracker.heal(carContext)
            if (settingsVersion != AppSettings.version) reloadSettings()
            main.postDelayed(this, HEAL_MS)
        }
    }

    /** ライト・ダークが変わった（Android Auto の昼・夜の知らせ、設定）: 次の予定を待たずに、すぐ塗り替える（v2.29） */
    private val themeListener: () -> Unit = { requestFrame() }

    /** 最後に読んだ設定の版（スマホの設定画面で変えたら読み直す） */
    private var settingsVersion = AppSettings.version
    /** 右上のボタンが出たときに一覧を下げる量に足す分 [dp]（設定。0 / 16 / 32） */
    @Volatile private var stripExtraDp = prefs.stripExtra * 16f

    /** 表示の設定を読み直す（メインスレッド） */
    private fun reloadSettings() {
        settingsVersion = AppSettings.version
        synchronized(panelLock) {
            panel.displayMode = prefs.displayMode
            panel.showCamerasInList = prefs.camerasInList
        }
        autoSwitch = prefs.autoSwitch
        stripExtraDp = prefs.stripExtra * 16f
        frameMs = if (prefs.carFps60) FRAME_MS_60 else FRAME_MS
        panelInvalid = true
        if (buttonSetting != prefs.carButtons) {
            // 操作ボタンの出し方を変えた
            buttonSetting = prefs.carButtons
            refreshTemplate()
            requestFrame()
        }
        if (panSetting != prefs.carPan) {
            // タッチの受け取り方を変えた（開発者向け設定）: 確かめ直す（タップが届くまでは、Android Auto のボタンで操作する）
            panSetting = prefs.carPan
            tapped = false
            touchSeen = false
            synchronized(visible) { for (p in probes.values) p.reset() }
            refreshTemplate()
            if (surface != null) startSettling()
        }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(this@DualCarScreen)
                DualMode.attach(carContext)
                DualMode.addListener(this@DualCarScreen)
                CarTheme.listen(themeListener)
                onReady()
            }

            override fun onStart(owner: LifecycleOwner) {
                // メニュー・施設一覧から戻ったとき、設定の変更を反映する
                reloadSettings()
                // 画面が前に出ると Android Auto は右上のボタンを出す
                stripTouched()
                EngineHost.addListener(snapshotListener)
                EngineHost.latest?.let { snap = it }
                // ほかのアプリ（Google マップなど）からこの画面に替わった: ナビのアプリは、このとき、いまの案内を通知で出す（v2.29）
                NavNotifications.onCarScreenShown(carContext)
            }

            override fun onResume(owner: LifecycleOwner) {
                MediaTracker.heal(carContext)
                // テンプレートは画面が前に戻ったときに Android Auto が取り直すので、ここでは作り直さない
                // （作り直すたびに右上のボタンが出直して、隠れなくなるため）
            }

            override fun onStop(owner: LifecycleOwner) {
                EngineHost.removeListener(snapshotListener)
            }

            override fun onDestroy(owner: LifecycleOwner) {
                stopDrawing()
                CarTheme.unlisten(themeListener)
                DualMode.removeListener(this@DualCarScreen)
                DualMode.detach()
                try {
                    carContext.getCarService(AppManager::class.java).setSurfaceCallback(null)
                } catch (e: Exception) {
                    // ホストとの接続が切れている
                }
            }
        })
    }

    // ================================================================== テンプレート（右上のボタン）

    override fun onGetTemplate(): Template = try {
        buildTemplate()
    } catch (e: Exception) {
        // 画面を作る処理で例外が出ると、アプリごと落とされる（CarTemplates の決まり 5）。最小限のボタンで出し直す
        Log.w(TAG, "template failed: ${e.message}")
        CrashLog.note("車の画面: 右上のボタンを作る処理", e)
        NavigationTemplate.Builder()
            .setActionStrip(
                ActionStrip.Builder()
                    .addAction(
                        Action.Builder()
                            .setTitle("メニュー")
                            .setOnClickListener(CarTemplates.click { screenManager.push(CarMenuScreen(carContext)) })
                            .build()
                    )
                    .build()
            )
            .build()
    }

    /** いまの状態で、テンプレートに入れるもの */
    private fun wantTemplate(): TemplateKey {
        val pan = wantPan()
        if (!hostButtons) return TemplateKey(if (DualMode.highwayActive) StripKind.TOUCH_HIGHWAY else StripKind.TOUCH_MUSIC, pan)
        val layout = DualMode.layout
        // 右端のボタンは、表示範囲の左右の端が落ち着いてから入れる（入れるとその列の分だけ狭くなるので、入れる前の端を覚えておく）
        val allowed = sideAllowed()
        val side = layout != DualLayout.SPLIT && allowed && synchronized(visible) { probe.state != PanProbe.State.WAIT }
        return TemplateKey(
            StripKind.HOST, pan, layout, side, camera = side && layout == DualLayout.HIGHWAY && DualMode.highwayActive, menuOnTop = !allowed
        )
    }

    /**
     * 右端のボタン（「地図の操作」のボタン。Car App API レベル 2 から）を使えるか。
     * 幅の狭い画面（ほかのアプリと並べて表示したときなど）では、出ている間に施設の名前が読めなくなるので使わない
     */
    private fun sideAllowed() = hostApiLevel >= 2 && !sideFailed && (width == 0 || width >= SIDE_MIN_WIDTH_DP * density)

    private fun buildTemplate(): Template {
        // テンプレートを渡すと Android Auto は右上のボタンを出し直す（隠れるまでの時間を数え直す）
        stripTouched()
        templateAt = SystemClock.uptimeMillis()
        readApiLevel()
        val key = wantTemplate()
        // 右端のボタンを外した（大きさの違う画面になったとき）: 左右の端の知らせが来るのを待ってから見分ける
        if (templateKey?.side == true && !key.side) {
            sideGoneUntil = templateAt + TEMPLATE_AREA_MS
            if (synchronized(visible) { probe.state == PanProbe.State.WAIT }) settleAgain()
        }
        templateKey = key
        if (!key.side) sideWidth = 0
        val b = NavigationTemplate.Builder()
        mapButtons(b, key)
        val strip = ActionStrip.Builder()
        when (key.kind) {
            // 画面のボタンで操作できる車（v2.18）: 1 つだけ・アイコンだけ（画面を隠さないように）。
            // NavigationTemplate は右上のボタンが 1 つは要るので、その画面で役に立つものを置く
            StripKind.TOUCH_HIGHWAY -> strip.addAction(iconAction(R.drawable.ic_car_camera, "オービス登録") { registerCamera() })
            StripKind.TOUCH_MUSIC -> strip.addAction(iconAction(R.drawable.ic_car_spectrum, "スペアナの表示") {
                screenManager.push(CarSpectrumScreen(carContext))
            })
            // 画面にさわっても届かない車（v2.31）: よく使うものを、隠れないボタンで。並びは下部バーと同じ 音楽 → 2画面 → ハイウェイ
            StripKind.HOST -> {
                for (to in CarButtons.targets(DualMode.layout)) {
                    strip.addAction(iconAction(layoutIcon(to), to.label, keep = true) { DualMode.select(to) })
                }
                strip.addAction(iconAction(R.drawable.ic_car_play_pause, "再生・一時停止", keep = true) { NowPlaying.playPause() })
                strip.addAction(
                    if (key.menuOnTop || sideFailed) iconAction(R.drawable.ic_car_menu, "メニュー", keep = true) { screenManager.push(CarMenuScreen(carContext)) }
                    else iconAction(R.drawable.ic_car_next, "次の曲", keep = true) { NowPlaying.next() }
                )
            }
        }
        return b.setActionStrip(strip.build())
            .setBackgroundColor(CarColor.createCustom(Color.BLACK, Color.BLACK))
            .build()
    }

    private fun layoutIcon(l: DualLayout): Int = when (l) {
        DualLayout.MUSIC -> R.drawable.ic_car_music
        DualLayout.SPLIT -> R.drawable.ic_car_split
        DualLayout.HIGHWAY -> R.drawable.ic_car_highway
    }

    /** Android Auto と取り決めた Car App API のレベルを読む（つながった直後は読めないことがある） */
    private fun readApiLevel() {
        hostApiLevel = try {
            carContext.carAppApiLevel
        } catch (e: Exception) {
            -1
        }
    }

    /** Action.PAN を入れるか（「地図の操作」のボタンは Car App API レベル 2 から） */
    private fun wantPan(): Boolean = hostApiLevel >= 2 && synchronized(visible) { probe.pan }

    /**
     * 「地図の操作」のボタン（画面の右端。操作した直後だけ出る）。
     *  - Action.PAN: 画面のタッチを受け取る指定（v2.28）。これが無いアプリには、Android Auto は画面のタッチを知らせない決まり。
     *    タッチできる車では、このボタンは画面に出ない
     *  - 画面にさわっても届かない車（v2.31）の 1 画面: 右上に入りきらない操作（メニューと、音楽では前の曲、ハイウェイではオービス登録）。
     *    文字は出せない決まりなのでアイコンだけ
     */
    private fun mapButtons(b: NavigationTemplate.Builder, key: TemplateKey) {
        if (!key.pan && !key.side) return
        try {
            val strip = ActionStrip.Builder()
            if (key.side) {
                strip.addAction(iconAction(R.drawable.ic_car_menu, "メニュー") { screenManager.push(CarMenuScreen(carContext)) })
                if (key.layout == DualLayout.MUSIC) strip.addAction(iconAction(R.drawable.ic_car_prev, "前の曲") { NowPlaying.prev() })
                if (key.camera) strip.addAction(iconAction(R.drawable.ic_car_camera, "オービス登録") { registerCamera() })
            }
            if (key.pan) strip.addAction(Action.PAN)
            b.setMapActionStrip(strip.build())
        } catch (e: Exception) {
            // 受け付けられなくても、右上のボタンは出す（メニューは右上に移す）
            Log.w(TAG, "map buttons failed: ${e.message}")
            CrashLog.note("車の画面: 右端のボタン・タッチを受け取る指定", e)
            if (key.side) sideFailed = true
        }
    }

    /**
     * テンプレートに入れるもの（右上・右端のボタンの組み合わせ、Action.PAN の有無）が変わるときだけ、作り直す
     * （作り直すと Android Auto がボタンを表示し直すため、必要なとき以外は呼ばない）
     */
    private fun refreshTemplate() {
        if (templateKey != wantTemplate()) invalidate()
    }

    /**
     * アイコンだけのボタン（v2.18。文字のボタンより小さく、画面を隠さない）
     * @param keep 操作が無くても隠さない（v2.31。Car App API レベル 5 から）
     */
    private fun iconAction(icon: Int, name: String, keep: Boolean = false, onClick: () -> Unit): Action {
        val b = Action.Builder()
            .setIcon(CarTemplates.icon(carContext, icon))
            .setOnClickListener(CarTemplates.click {
                // ボタンを押した後も、操作が無くなってから約 10 秒はボタンが出ている
                stripTouched()
                pressCount++
                lastPress = "$name ${clockOf(System.currentTimeMillis())}"
                // 車の画面の操作のたびに、スマホ側の常駐（GPS・通信）が動いているか確かめる
                CarRuntime.ensure(carContext)
                onClick()
            })
        if (keep && hostApiLevel >= 5) b.setFlags(Action.FLAG_IS_PERSISTENT)
        return b.build()
    }

    /** 現在地をオービスとして登録する（右上のボタン） */
    private fun registerCamera() {
        EngineHost.registerCameraHere { ok ->
            CarToast.makeText(carContext, if (ok) "現在地をオービスとして登録しました" else "現在地が未取得です", CarToast.LENGTH_SHORT).show()
        }
    }

    /**
     * 画面のタップが届いた（v2.18）: この車は画面のボタンで操作できる。右上のボタンを 1 つだけにする
     * （初めて届いたときだけテンプレートを作り直す。この車の画面の、次の接続からは最初から 1 つ）
     */
    private fun noteTouch() {
        if (tapped && touchSeen) return
        tapped = true
        touchSeen = true
        // 画面の見分けがまだ付いていなければ、付いたとき（settleScreen）に覚える
        screenKey?.let { local.noteCarTouch(it) }
        refreshTemplate()
    }

    // ---- 車の画面の見分けと、Action.PAN を入れるかの判断（v2.28。メインスレッド）

    /** 表示範囲が落ち着くのを待ってから [settleScreen] を呼ぶ */
    private fun startSettling(delayMs: Long = AREA_WAIT_MS) {
        main.removeCallbacks(settleScreen)
        main.postDelayed(settleScreen, delayMs)
    }

    /** 左右の端が変わりそうなので、待ち直す */
    private fun settleAgain() = startSettling(AREA_SETTLE_MS)

    /** 画面が出て、左右の端の知らせが落ち着いた: どの車の画面かを決め、右上のボタンとタッチの受け取り方を決める */
    private val settleScreen = Runnable {
        if (surface == null) return@Runnable
        // 右端に自分のボタンを入れている（v2.31）: その列の分だけ狭くなっているので、入れる前の端で見分ける
        val side = templateKey?.side == true
        val key = synchronized(visible) {
            // 大きさの違う画面になったばかりで、右端のボタンを外したテンプレートがまだ渡っていない → もう少し待つ
            if (side && probe.state == PanProbe.State.WAIT) null
            else {
                val a = if (!stable.isEmpty) stable else visible
                CarScreenKey.of(
                    width, height, dpi,
                    if (a.isEmpty) 0 else probe.left(a.left, a.right, side), if (a.isEmpty) width else probe.right(a.left, a.right, side),
                    if (stable.isEmpty) height else stable.bottom
                )
            }
        }
        if (key == null) {
            settleAgain()
            return@Runnable
        }
        screenKey = key
        if (tapped) local.noteCarTouch(key) else tapped = local.carTouchSeen(key)
        touchSeen = tapped
        local.carLastScreen = key
        startProbe(key)
        refreshTemplate()
        watchPan()
    }

    /**
     * Action.PAN を入れるかを決める（この描画面でまだ決めていないときだけ）
     * @param key 車の画面の見分け（まだ分からなければ null）
     */
    private fun startProbe(key: String?) {
        val use: Boolean? = when (panSetting) {
            1 -> true
            2 -> false
            else -> when {
                // タッチできると分かっている車では PAN のボタンは出ないので、確かめずに入れる
                tapped -> true
                key != null && local.carPanButton(key) -> false
                // 右端にほかのボタンも入れるとき（v2.31）は、狭くなり方では確かめられない: Android Auto が知らせるタッチ画面の有無で決める
                hostButtons && sideAllowed() -> touchScreen()
                else -> null
            }
        }
        synchronized(visible) {
            if (probe.state != PanProbe.State.WAIT) return
            val a = if (!stable.isEmpty) stable else visible
            probe.start(use, a.left, a.right, SystemClock.uptimeMillis())
        }
    }

    /** Android Auto が「タッチ画面あり」と知らせている */
    private fun touchScreen(): Boolean = carContext.resources.configuration.touchscreen == Configuration.TOUCHSCREEN_FINGER

    /** PAN を入れた（外した）あとの左右の端の変化を、しばらくしてから確かめる */
    private val panTick = Runnable {
        synchronized(visible) { probe.onTime(SystemClock.uptimeMillis()) }
        refreshTemplate()
        watchPan()
    }

    private fun watchPan() {
        main.removeCallbacks(panTick)
        val st = synchronized(visible) { probe.state }
        if (st == PanProbe.State.CHECK || st == PanProbe.State.BACK) main.postDelayed(panTick, PanProbe.CHECK_MS + 100L)
    }

    /** 表示範囲の知らせが来た */
    private fun areaChanged() {
        val now = SystemClock.uptimeMillis()
        val before: PanProbe.State
        val after: PanProbe.State
        val moved: Boolean
        synchronized(visible) {
            val a = if (!stable.isEmpty) stable else visible
            moved = !a.isEmpty && (a.left != areaL || a.right != areaR)
            if (moved) {
                areaL = a.left
                areaR = a.right
            }
            before = probe.state
            if (!a.isEmpty) {
                if (templateKey?.side != true) probe.onArea(a.left, a.right, now)
                else {
                    // 右端に自分のボタンを入れている間に狭くなるのは、そのボタンの列の分（PAN のボタンとは取り違えない）。
                    // ずっとあとで違う幅になったら、Android Auto の列が出たなど別の理由なので、左右の端を覚え直す
                    val n = probe.side(a.left, a.right)
                    if (n != 0) {
                        val other = sideWidth != 0 && abs(n - sideWidth) > SIDE_SAME_DP * density
                        if (other && now - templateAt > TEMPLATE_AREA_MS && rebases < MAX_REBASE) {
                            rebases++
                            probe.reset()
                        } else sideWidth = n
                    }
                }
            }
            after = probe.state
        }
        when {
            // まだ決めていない: 左右の端が落ち着くまで待つ
            before == PanProbe.State.WAIT -> if (moved) startSettling(AREA_SETTLE_MS)
            after == PanProbe.State.WAIT -> {
                refreshTemplate()
                startSettling()
            }
            before != after -> {
                // PAN のボタンが出る車だった: この画面では入れない（次の接続でも）
                if (after == PanProbe.State.OFF && probe.buttonFound) screenKey?.let { local.noteCarPanButton(it) }
                refreshTemplate()
                watchPan()
            }
        }
    }

    /** 右上のボタンが出直した: 画面に触れたのに、どの操作も届いていないかを少し後で確かめる（確認用の数） */
    private fun watchSilentTouch() {
        val at = SystemClock.uptimeMillis()
        if (at - templateAt < 2000L) return      // テンプレートを作り直したため
        main.postDelayed({ if (gestureAt < at - 1000L) silentTouches++ }, 1200L)
    }

    /**
     * 右上のボタンが出た（または出たまま）とみなす。ここから [STRIP_HIDE_MS] 操作が無ければ、
     * Android Auto から知らせが無くても隠れたとみなし、一覧を画面いっぱいに戻す
     */
    private fun stripTouched() {
        stripShownAt = SystemClock.uptimeMillis()
        panelInvalid = true
    }

    /** 画面構成が変わった（自動切替・ボタン操作） */
    override fun onDualChanged() {
        autoSwitch = prefs.autoSwitch
        refreshTemplate()
        panelInvalid = true
        updateSpectrumUse()
        requestFrame()
    }

    // ================================================================== 描画面

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        // 画面サイズが変わったときにも呼ばれる。新しい描画面の大きさで描き直す
        val old = surface
        surface = surfaceContainer.surface
        // 大きさの違う画面: 右上のボタンの下端を測り直す（同じ大きさなら、いまの値のまま。並びが動いて見えないように）
        if (surfaceContainer.width != width || surfaceContainer.height != height || surfaceContainer.dpi != dpi) hostStripH = 0f
        width = surfaceContainer.width
        height = surfaceContainer.height
        dpi = surfaceContainer.dpi
        density = if (dpi > 0) (dpi / 160f).coerceIn(0.75f, 3f) else 1f
        readApiLevel()
        synchronized(panelLock) { panel.density = density }
        bar.density = density
        // 表示範囲は新しい描画面に合わせて改めて通知されるので、古い値は捨てる
        synchronized(visible) {
            visible.setEmpty()
            probe = probes.getOrPut("${width}x$height@$dpi") { PanProbe(density) }
        }
        tapFilter = TapFilter(density)
        areaL = -1
        areaR = -1
        // どの車の画面かがはっきりするまで（settleScreen）は、大きさから見当を付ける（違う形の画面が一瞬出ないように。v2.31）
        if (!tapped) touchSeen = local.guessCarTouch(CarScreenKey.size(width, height, dpi))
        startSettling()
        // 大きさの違う画面になった（ほかのアプリと並べて表示したなど）: タッチできる車なら、待たずに受け取れるようにする
        if (tapped) startProbe(null)
        if (templateKey != null) refreshTemplate()
        panelInvalid = true
        MediaTracker.start(carContext)
        updateSpectrumUse()
        // 車の画面に描いている間は、スマホの画面の描き直しを 30fps に下げる（車の画面を優先。v2.21）
        com.example.spectrum.PlayerView.carScreenActive = true
        // ハイウェイモードの画面を描き直すスレッド（v2.21。描画スレッドを待たせないように。優先度は普通）
        if (panelThread == null) {
            val pt = HandlerThread("car-panel", Process.THREAD_PRIORITY_DEFAULT).also { it.start() }
            panelThread = pt
            panelHandler = Handler(pt.looper)
        }
        // 描画スレッドは 1 本だけ（素早い切り替えで多重に起動しないように）
        if (drawThread == null) {
            // 表示用の優先度（エンジンの計算・音声解析より先に描けるように）
            val t = HandlerThread("car-draw", Process.THREAD_PRIORITY_DISPLAY).also { it.start() }
            drawThread = t
            drawHandler = Handler(t.looper).also { it.post(frame) }
            // メニューの「スペアナの表示」の見本の絵を先に作っておく（開いたときに待たせない。v2.21）
            main.postDelayed({ CarSpectrumScreen.prewarm() }, PREWARM_DELAY_MS)
        } else {
            requestFrame()
        }
        if (old != null && old !== surface) {
            drawHandler?.post { releaseSurface(old) }
        }
        main.removeCallbacks(heal)
        main.post(heal)
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        stopDrawing()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        var stripAppeared = false
        // 描画面からはみ出す範囲が来たら（切り替え途中の古い値など）無視して全体を使う
        synchronized(visible) {
            // 上端が下がっていた（ボタン表示中）のが 0 に戻った → ボタンが隠れたことを知らせてくる車
            if (!visible.isEmpty && visible.top > 0 && visibleArea.top == 0) hostReportsStrip = true
            // 上端が下がった・下がり方が変わった → ボタンが出た（隠れるまでの時間を数え直す）。
            // 同じ値が続くだけなら数え直さない（隠れても値を戻さない車では、古い値のままになるため）
            if (visibleArea.top > 0 && (visible.isEmpty || visible.top != visibleArea.top)) stripAppeared = true
            // 右端のボタン（v2.31）の列の分だけ狭くなった → 出た。元の幅に戻った → 隠れたことを知らせてくる車
            if (templateKey?.side == true && !visible.isEmpty && visible.right != visibleArea.right) {
                if (probe.side(visibleArea.left, visibleArea.right) > 0) stripAppeared = true
                else if (probe.side(visible.left, visible.right) > 0) hostReportsSide = true
            }
            if (visibleArea.left < 0 || visibleArea.right > width || visibleArea.width() <= 0) visible.setEmpty()
            else visible.set(visibleArea)
        }
        if (stripAppeared) {
            stripTouched()
            watchSilentTouch()
        }
        areaChanged()
        panelInvalid = true
        requestFrame()
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        synchronized(visible) {
            if (stableArea.left < 0 || stableArea.right > width || stableArea.width() <= 0) stable.setEmpty()
            else stable.set(stableArea)
        }
        areaChanged()
        panelInvalid = true
        requestFrame()
    }

    // 画面を触ると Android Auto は右上のボタンを出す（隠れるまでの時間を数え直す）
    private fun noteGesture() {
        gestureAt = SystemClock.uptimeMillis()
        stripTouched()
        requestFrame()
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        dragCount++
        noteGesture()
    }

    override fun onFling(velocityX: Float, velocityY: Float) = noteGesture()

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        zoomCount++
        noteGesture()
        // ダブルタップは「2 倍に拡大」として届く。続けて押したボタンも効くように、タップとして数える（v2.28）
        val taps = tapFilter.onScale(focusX, focusY, scaleFactor, SystemClock.uptimeMillis())
        if (taps == 2) tap(focusX, focusY, again = false)
        if (taps > 0) tap(focusX, focusY, again = true)
    }

    override fun onClick(x: Float, y: Float) {
        tapCount++
        noteGesture()
        tap(x, y, tapFilter.onClick(x, y, SystemClock.uptimeMillis()))
    }

    /** @param again すばやく続けて同じ所を押した 2 回目以降 */
    private fun tap(x: Float, y: Float, again: Boolean) {
        // 押したときの処理で例外が出ると、アプリごと落とされる（CarTemplates の決まり 5）
        try {
            lastTap = "${x.toInt()},${y.toInt()}"
            val host = hostButtons
            noteTouch()
            if (host && !hostButtons) {
                // この車で初めてタップが届いた: 画面のボタンで操作する表示に替えるだけにする（押した所にボタンは無かった。v2.31）
                lastTap += " → 画面のボタンに切り替え"
                panelInvalid = true
                requestFrame()
                return
            }
            handleClick(x, y, again)
        } catch (e: Exception) {
            Log.w(TAG, "click failed: ${e.message}")
            CrashLog.note("車の画面: タップの処理", e)
        }
    }

    /**
     * 押した場所の操作。すばやく続けて押した 2 回目以降（[again]）は、押した分だけ効くもの（ページ送り・曲送り）で、
     * 1 回目と同じ物に当たったときだけ使う。画面の切替は 1 回目で並びが変わるので、2 回目が別のボタンに当たることがあり、
     * メニューは二重に開くため
     */
    private fun handleClick(tapX: Float, tapY: Float, again: Boolean) {
        CarRuntime.ensure(carContext)
        val f = lastFrame ?: return
        // 画面の端の余白を触ったときは、すぐ内側を触ったことにする（v2.28）
        val x = f.snapX(tapX)
        val y = f.snapY(tapY)
        val b = f.bar
        if (b != null && b.contains(x, y)) {
            val target = bar.hitAt(x, y)
            lastTap += " → 下のバー（${target ?: "ボタンの外"}）"
            if (again) return
            repeatable = REPEAT_NONE
            when (target) {
                ModeBarRenderer.Target.MUSIC -> DualMode.select(DualLayout.MUSIC)
                ModeBarRenderer.Target.SPLIT, ModeBarRenderer.Target.OPEN_SPLIT -> DualMode.select(DualLayout.SPLIT)
                ModeBarRenderer.Target.HIGHWAY -> DualMode.select(DualLayout.HIGHWAY)
                ModeBarRenderer.Target.PLAY_PAUSE -> NowPlaying.playPause()
                ModeBarRenderer.Target.MENU -> open { CarMenuScreen(carContext) }
                else -> {}
            }
            requestFrame()
            return
        }
        val m = f.music
        if (m != null && m.contains(x, y)) {
            lastTap += " → 音楽"
            val skip = music.isSkipAt(x, y)
            if (again && !(skip && repeatable == REPEAT_SKIP)) return
            repeatable = if (skip) REPEAT_SKIP else REPEAT_NONE
            music.onTap(x, y)
            requestFrame()
            return
        }
        val h = f.highway
        if (h != null && h.contains(x, y)) {
            lastTap += " → ハイウェイ"
            // ハイウェイモードの画面の部品は、別のスレッドが描き直している最中のことがあるので、鍵を取ってから触る（v2.21）
            val hit = synchronized(panelLock) { panel.hitAt(x, y) } ?: return
            val fac = hit.facility
            if (again && (fac != null || hit.button != repeatable)) return
            repeatable = if (fac != null) REPEAT_NONE else hit.button
            if (fac != null) {
                open { FacilityDetailScreen(carContext, fac) }
                return
            }
            // ［︿ この先］［現在地へ］［﹀ 手前へ］: さらに先の施設・渋滞を見る / 戻る
            if (synchronized(panelLock) { panel.pageButton(hit.button) }) {
                panelInvalid = true
                requestFrame()
            }
        }
    }

    /** メニューなどの画面を開く（この画面が前に出ているときだけ。開く途中でもう一度押しても、二重に開かないように） */
    private fun open(make: () -> Screen) {
        if (screenManager.top === this) screenManager.push(make())
    }

    /** すぐ描き直す（タップ・画面構成の変更など。決まった時刻は、その後から数え直す） */
    private fun requestFrame() {
        val h = drawHandler ?: return
        frameRequests++
        h.removeCallbacks(frame)
        h.post(frame)
    }

    private fun stopDrawing() {
        main.removeCallbacks(heal)
        main.removeCallbacks(settleScreen)
        main.removeCallbacks(panTick)
        val h = drawHandler
        val t = drawThread
        drawHandler = null
        drawThread = null
        h?.removeCallbacksAndMessages(null)
        t?.quitSafely()
        try {
            t?.join(500)
        } catch (e: InterruptedException) {
            // そのまま後始末を続ける
        }
        // ハイウェイモードの画面を描き直すスレッドも止める（描きかけの記録は捨てる）
        val ph = panelHandler
        val pt = panelThread
        panelHandler = null
        panelThread = null
        ph?.removeCallbacksAndMessages(null)
        pt?.quitSafely()
        try {
            pt?.join(500)
        } catch (e: InterruptedException) {
            // そのまま後始末を続ける
        }
        com.example.spectrum.PlayerView.carScreenActive = false
        panelResult = null
        panelRecording = false
        panelFront = null
        panelBack = null
        barNode = null
        surface?.let { releaseSurface(it) }
        surface = null
        lastFrame = null
        main.removeCallbacks(releaseSpectrum)
        stopSpectrum()
    }

    private fun releaseSurface(s: Surface) {
        try {
            s.release()
        } catch (e: Exception) {
            // 解放済み
        }
    }

    // ================================================================== Spectrum の音声解析

    /** Spectrum が見えている間だけ音声を解析する */
    private fun updateSpectrumUse() {
        val showing = surface != null && DualMode.layout != DualLayout.HIGHWAY
        if (showing) {
            main.removeCallbacks(releaseSpectrum)
            if (!spectrumAcquired) {
                spectrumAcquired = true
                SpectrumEngine.listeners.add(specListener)
                SpectrumEngine.acquire(carContext.applicationContext)
            }
        } else if (spectrumAcquired) {
            main.removeCallbacks(releaseSpectrum)
            main.postDelayed(releaseSpectrum, SPECTRUM_RELEASE_DELAY_MS)
        }
    }

    private fun stopSpectrum() {
        if (!spectrumAcquired) return
        spectrumAcquired = false
        SpectrumEngine.listeners.remove(specListener)
        SpectrumEngine.release()
    }

    // ================================================================== 1 フレーム（描画スレッド）

    /**
     * テーマが変わった（描画スレッド。v2.29）: 3 つの部品の色を替え、ハイウェイ側と下のバーの記録を、このフレームで描き直す
     * （ハイウェイ側を別のスレッドで描き直している最中の記録は、前の色なので使わない。[drawPanel] が世代を進める）
     */
    private fun applyTheme(light: Boolean) {
        lightShown = light
        music.light = light
        bar.light = light
        synchronized(panelLock) { panel.light = light }
        dividerPaint.color = if (light) BarColors.LIGHT.edge else DARK_DIVIDER
        panelInvalid = true
        barNextAt = 0L
    }

    /**
     * @param targetNs 画面へ出す予定の時刻 [ns]（0 なら描けたらすぐ出す）
     * @return 次のフレームまでの時間 [ms]
     */
    private fun drawFrame(targetNs: Long): Double {
        val s = surface ?: return IDLE_FRAME_MS
        if (!s.isValid || width <= 0 || height <= 0) return IDLE_FRAME_MS
        val light = CarTheme.light
        if (light != lightShown) applyTheme(light)
        val w = width.toFloat()
        val h = height.toFloat()
        // 上下は画面いっぱいに描く。左右は Android Auto の表示範囲（横に並ぶカードなど、いつも出ているもの）に合わせる
        var spanL = 0f
        var spanR = w
        // 操作を Android Auto のボタンで行う車（v2.31）。この 1 フレームの間は同じ値で描く
        val host = hostButtons
        val side = host && templateKey?.side == true
        // 右端のボタンの列の分だけ知らせが狭くなっている間（外した直後も）は、入れる前の左右の端で描く
        val hold = templateKey?.side == true || SystemClock.uptimeMillis() < sideGoneUntil
        var sideNow = 0
        synchronized(visible) {
            vCopy.set(visible)
            sCopy.set(stable)
            val a = if (!stable.isEmpty) stable else visible
            if (!a.isEmpty) {
                spanL = probe.left(a.left, a.right, hold).toFloat()
                spanR = probe.right(a.left, a.right, hold).toFloat()
            }
            if (side && !visible.isEmpty) sideNow = probe.side(visible.left, visible.right)
        }
        val v = vCopy
        val layout = DualMode.layout
        // エンジンの最新の状態（画面の開始・停止の通知に頼らない）
        val latest = EngineHost.latest
        if (latest != null && latest !== snap) {
            snap = latest
            panelStale = true
        }
        music.large = layout == DualLayout.SPLIT
        // 下端は「安定した範囲」だけで決める（表示範囲は一時的な表示で上下するので、バーが跳ねないように）
        val bottom = if (sCopy.isEmpty) h else sCopy.bottom.toFloat()
        val reportedTop = max(v.top, if (sCopy.isEmpty) 0 else sCopy.top).toFloat()
        val f = if (host) {
            // いつも出ている右上のボタンの下端: 知らせてきた範囲の上端（この画面での最大。上下に動かないように）と見積もりの大きいほう
            if (reportedTop > hostStripH && reportedTop <= h * STRIP_MAX_PART) hostStripH = reportedTop
            DualGeometry.carHostButtons(
                w, h,
                left = spanL, right = spanR,
                layout = layout, density = density, bottom = bottom,
                stripW = stripWidthEstimate(StripKind.HOST), stripH = max(hostStripH, stripBottomEstimate()),
                ticker = DualMode.highwayActive
            )
        } else {
            // 下部の切替バーは、v2.17 から車の画面ではいつも出す（右上のボタンが出ない車でも、メニュー・画面の切替ができるように）
            DualGeometry.car(
                w, h,
                left = spanL,
                right = spanR,
                highwayTop = 0f,
                layout = layout, barVisible = true, density = density,
                bottom = bottom
            )
        }
        music.controls = !host
        // 2 画面のスペアナを、音楽だけの画面と同じ本数・段数で描く（v2.26）
        val freeH = f.stripOver(f.soloMusic)
        music.setSoloSize(f.soloMusic.w.toInt(), f.soloMusic.h.toInt(), if (freeH > 0f) f.soloMusic.r - f.strip!!.l else 0f, freeH)
        // 右上のボタン（Android Auto が描く）が出ている間だけ、その部分を空ける（ハイウェイ側の右上）。
        // ボタンは操作すると出て、約 10 秒操作が無いと隠れる。隠れても表示範囲を元に戻さない車があるので、
        // 最後の操作から STRIP_HIDE_MS たったら、知らせが無くても隠れたとみなす。
        //  - ボタンが隠れた（操作が無い・上端が 0 に戻った） → 画面いっぱい
        //  - 表示範囲の上端が下がっている = ボタン表示中 → 一覧の列をボタンの下へずらす
        //  - ボタンの位置を知らせてこない車 → ボタンが出ている間だけ、一番上の段の右側を空ける（下へはずらさない）
        //  - いつも出ているボタンで操作する車（v2.31） → いつもボタンの下から並べるので、ここでは何もしない
        val now = SystemClock.uptimeMillis()
        val stripUp = now - stripShownAt < STRIP_HIDE_MS
        val reserveW: Float
        val targetH: Float
        when {
            host || !stripUp -> {
                reserveW = 0f
                targetH = 0f
            }
            v.top > 0 -> {
                // ボタンの下端まで下げる: 知らせてきた表示範囲の上端・安定した範囲の上端・ボタンの大きさの見積もりの最大
                reserveW = stripWidthEstimate(StripKind.TOUCH_MUSIC)
                targetH = max(reportedTop, stripBottomEstimate())
            }
            hostReportsStrip -> {
                reserveW = 0f
                targetH = 0f
            }
            else -> {
                reserveW = stripWidthEstimate(StripKind.TOUCH_MUSIC)
                targetH = 0f
            }
        }
        val shiftH = shiftDown.to(targetH, now)
        // 右端のボタン（v2.31。操作した直後だけ）が出ている間は、一覧の右側を、その列の分だけ空ける
        val targetSide = when {
            !side || !stripUp || f.highway == null -> 0f
            sideNow > 0 -> sideNow.toFloat()
            // 左側が狭くなっている（右端ではなく左端に出る車）・隠れたと知らせてきた
            sideNow < 0 || hostReportsSide -> 0f
            else -> SIDE_DP * density
        }
        val sideW = shiftSide.to(targetSide, now)
        val shifting = shiftH != targetH || sideW != targetSide
        if (now - areaInfoAt > 1000L) {
            updateStats(now)
            areaInfoAt = now
            areaInfo = "画面 ${w.toInt()}×${h.toInt()}・密度 ${"%.2f".format(density)}・Car App API レベル ${if (hostApiLevel > 0) hostApiLevel else "不明"}・" +
                "Android Auto $autoVersion\n" +
                "表示範囲 ${if (v.isEmpty) "（知らせなし）" else "${v.left},${v.top},${v.right},${v.bottom}"}\n" +
                "安定した範囲 ${if (sCopy.isEmpty) "（知らせなし）" else "${sCopy.left},${sCopy.top},${sCopy.right},${sCopy.bottom}"}\n" +
                buttonReport(host) + "\n" +
                (if (host) "右上のボタンのために空ける高さ ${f.strip?.b?.toInt() ?: 0}px（見積もり ${stripBottomEstimate().toInt()}px）・右端 ${targetSide.toInt()}px"
                else "ボタン ${if (stripUp) "表示中" else "隠れている"}・一覧を下げる量 ${targetH.toInt()}px（見積もり ${stripBottomEstimate().toInt()}px）") + "\n" +
                CarTheme.report(carContext) + "\n" +
                touchReport() + "\n" +
                statText
        }
        // ボタンなどのための空き・一覧を下げる量が変わったら、ハイウェイモードの画面をその場で描き直す
        val hw = f.highway
        val fixedTop = if (hw != null) f.stripOver(hw) else 0f
        // 曲名の段が、ハイウェイモードの画面の中（左の欄の下）にあるとき
        val infoH = f.info?.let { if (hw != null && it.t < hw.b) hw.b - it.t else 0f } ?: 0f
        if (!panelSpace.same(reserveW, shiftH, sideW, fixedTop, infoH, f.form, !host)) {
            panelSpace = PanelSpace(reserveW, shiftH, sideW, fixedTop, infoH, f.form, !host)
            panelInvalid = true
        }
        bar.splitHint = if (DualMode.highwayActive && autoSwitch) "高速道路を出ると自動で音楽に戻ります" else null
        val canvas: Canvas = try {
            s.lockHardwareCanvas()
        } catch (e: Exception) {
            try {
                s.lockCanvas(null)
            } catch (e2: Exception) {
                return IDLE_FRAME_MS
            }
        }
        // 画面構成が変わった直後のフェード: 自動の切替だけ（利用者がボタンで選んだときは、すぐ切り替える。v2.21）
        val fadeMs = if (DualMode.changedByUser) 0L else AUTO_FADE_MS
        val sinceChange = now - DualMode.changedAtMs
        try {
            // 地: ダークは黒（3 つの部品が、それぞれの地を塗る）。ライトは画面全体に 1 枚のシート（部品は地を塗らない）
            if (light) sheet.draw(canvas, w, h) else canvas.drawColor(Color.BLACK)
            f.music?.let { m -> music.draw(canvas, m.l.toInt(), m.t.toInt(), m.w.toInt(), m.h.toInt()) }
            f.highway?.let { hb -> drawPanel(canvas, hb, now) }
            f.divider?.let { d -> canvas.drawRect(d.l, d.t, d.r, d.b, dividerPaint) }
            f.bar?.let { b -> drawBar(canvas, b, layout, now, info = false) }
            f.info?.let { b -> drawBar(canvas, b, layout, now, info = true) }
            if (sinceChange in 0 until fadeMs) {
                val x = 1f - sinceChange.toFloat() / fadeMs
                val a = (x * x * AUTO_FADE_ALPHA).toInt()
                fadePaint.color = if (light) Color.argb(a, 255, 255, 255) else Color.argb(a, 0, 0, 0)
                canvas.drawRect(0f, 0f, w, h, fadePaint)
            }
        } finally {
            // 描き終えた。決まった時刻まで待ってから画面へ出す（描くのにかかった時間によらず、出す時刻をそろえる）
            frameReadyNs = System.nanoTime()
            if (targetNs != 0L) waitUntil(targetNs)
            try {
                s.unlockCanvasAndPost(canvas)
            } catch (e: Exception) {
                // 描画面が破棄された
            }
        }
        lastFrame = f
        val fading = sinceChange in 0 until fadeMs
        return when {
            fading || shifting -> frameMs
            // ハイウェイだけ: 下のバー（曲名の段）の曲名を流している間は 30fps、止まっている間は 10fps
            f.music == null -> if (bar.marqueeMoving) FRAME_MS else IDLE_FRAME_MS
            NowPlaying.isPlaying || music.animating -> frameMs
            else -> PAUSED_FRAME_MS
        }
    }

    /** 確認用: 操作のボタンを誰が描いているか・Android Auto のボタンが押されたか（描画スレッド。1 秒に 1 回。v2.31） */
    private fun buttonReport(host: Boolean): String {
        val key = templateKey
        val names = when (key?.kind) {
            StripKind.HOST -> CarButtons.targets(key.layout ?: DualLayout.MUSIC).joinToString("・") { it.label } +
                "・再生・${if (key.menuOnTop) "メニュー" else "次の曲"}（隠さない指定 ${if (hostApiLevel >= 5) "あり" else "なし"}）" +
                if (key.side) "／右端 メニュー${if (key.layout == DualLayout.MUSIC) "・前の曲" else ""}${if (key.camera) "・オービス登録" else ""}" else ""
            StripKind.TOUCH_HIGHWAY -> "オービス登録"
            StripKind.TOUCH_MUSIC -> "スペアナの表示"
            null -> "まだ作っていない"
        }
        return "操作のボタン ${if (host) "Android Auto（画面の右上）" else "アプリ（画面の下）"}・設定 ${CarButtons.LABELS[buttonSetting]}\n" +
            "右上のボタン $names\n" +
            "Android Auto のボタンが押された回数 ${pressCount}${if (lastPress.isEmpty()) "" else "（最後 $lastPress）"}"
    }

    /** 確認用: スマホに入っている Android Auto の版（1 回だけ読む） */
    private val autoVersion: String by lazy {
        try {
            carContext.packageManager.getPackageInfo(AutoDiagnostics.ANDROID_AUTO_PACKAGE, 0).versionName ?: "不明"
        } catch (e: Exception) {
            "不明"
        }
    }

    private fun clockOf(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(Date(ms))

    /** 確認用: 画面のタッチがどう届いているか（描画スレッド。1 秒に 1 回） */
    private fun touchReport(): String {
        val input = when (val t = carContext.resources.configuration.touchscreen) {
            Configuration.TOUCHSCREEN_FINGER -> "あり"
            Configuration.TOUCHSCREEN_NOTOUCH -> "なし"
            else -> "不明（$t）"
        }
        return "画面の見分け ${screenKey ?: "（確認中）"}・タップ ${if (touchSeen) "届いたことがある" else "まだ届いていない"}\n" +
            "タッチを受け取る指定（PAN） ${probe.state.label}・Android Auto が知らせたタッチ画面 $input\n" +
            "届いた操作: タップ ${tapCount} 回・拡大（ダブルタップを含む） ${zoomCount} 回・ドラッグ ${dragCount} 回\n" +
            "触れたのに届かなかったとみられる回数 ${silentTouches}（右上のボタンが出直した回数。ダイヤル操作も数える）\n" +
            "最後のタップ ${lastTap.ifEmpty { "（なし）" }}"
    }

    /** 確認用: この 1 秒ほどの描画の様子を文字にする（描画スレッド。1 秒に 1 回） */
    private fun updateStats(now: Long) {
        val span = now - statSince
        if (statSince != 0L && span > 0L) {
            val fps = statFrames * 1000.0 / span
            val avg = if (statFrames > 0) statDrawSumNs / statFrames / 1e6 else 0.0
            statText = "描画 ${"%.1f".format(fps)}fps（目標 ${(1000.0 / frameMs).toInt()}）・遅れ ${statLate} 回・描く時間 平均 ${"%.1f".format(avg)}ms／最大 ${"%.1f".format(statDrawMaxNs / 1e6)}ms\n" +
                "ハイウェイ側の描き直し: その場 ${"%.1f".format(statPanelSyncNs / 1e6)}ms・別のスレッド ${"%.1f".format(statPanelBgNs / 1e6)}ms（最後の 1 回）"
        }
        statSince = now
        statFrames = 0
        statLate = 0
        statDrawSumNs = 0L
        statDrawMaxNs = 0L
    }

    private var areaInfoAt = 0L

    /** 右上のボタンの下端の見積もり [px]（設定で足す分を含む） */
    private fun stripBottomEstimate(): Float = (STRIP_BOTTOM_DP + stripExtraDp) * density

    /** 右上のボタンのおおよその幅 [px]（画面の端から。画面のボタンで操作できる車は 1 つ、ほかは 4 つ。v2.31） */
    private fun stripWidthEstimate(kind: StripKind): Float =
        density * if (kind == StripKind.HOST) 4 * STRIP_EACH_DP + STRIP_EDGE_DP else STRIP_ICON_DP

    /**
     * ハイウェイモードの画面。記録した描画（表）を再生する（Android 10 以降）。
     *  - 別のスレッドで描き直し終えた記録（裏）があれば、表と入れ替えて使う（同じ世代・同じ区画のときだけ。v2.21）
     *  - すぐ反映したいとき（操作・区画や画面の大きさの変更・記録がまだ無い）は、この場で表に描き直す
     *  - 約 1 秒ごとの描き直し（残り時間・新しい位置情報）は、フレームを出した直後に [schedulePanelRefresh] が別のスレッドへ頼む
     *
     * 2 枚の記録を交互に使うので、別のスレッドが描いている記録を、描画スレッドが同時に画面へ出すことは無い
     * （描画スレッドが描くのはいつも表。裏は、前のフレームで出し終えてから別のスレッドに渡す）
     */
    private fun drawPanel(c: Canvas, b: Box, now: Long) {
        if (Build.VERSION.SDK_INT >= 29 && c.isHardwareAccelerated) {
            takePanelResult(b)
            val node = (panelFront as? RenderNode) ?: RenderNode("highway-panel").also { panelFront = it }
            if (panelInvalid || !panelBoxMatches(b) || !node.hasDisplayList()) {
                // 別のスレッドで描き直している最中の記録は、古い世代として使わない
                panelGen++
                val sw = width
                val sh = height
                val t0 = System.nanoTime()
                recordPanel(node, b.l, b.t, b.r, b.b, sw, sh, snap, panelSpace)
                statPanelSyncNs = System.nanoTime() - t0
                panelInvalid = false
                panelStale = false
                panelDrawnAt = now
                panelBoxL = b.l
                panelBoxT = b.t
                panelBoxR = b.r
                panelBoxB = b.b
                panelSurfaceW = sw
                panelSurfaceH = sh
            }
            c.drawRenderNode(node)
        } else {
            panelInvalid = false
            panelStale = false
            synchronized(panelLock) {
                applySpace(panelSpace)
                panel.draw(c, b.l, b.t, b.r, b.b, snap, System.currentTimeMillis())
            }
        }
    }

    /** ボタンなどのための空きを、ハイウェイモードの画面の部品へ渡す（[panelLock] を取ってから） */
    private fun applySpace(sp: PanelSpace) {
        panel.headerRightReserve = sp.topW
        panel.topRightReserveH = sp.topH
        panel.rightReserve = sp.sideW
        panel.fixedTop = sp.fixedTop
        panel.infoReserve = sp.infoH
        panel.form = sp.form
        panel.pageButtons = sp.pages
    }

    /** 別のスレッドで描き直し終えた記録を受け取る（描画スレッド。Android 10 以降） */
    private fun takePanelResult(b: Box) {
        val r = panelResult ?: return
        panelResult = null
        panelRecording = false
        if (r.gen == panelGen && panelBoxMatches(b)) {
            // 出し終えた表を裏に回し、描き直した記録を表にする
            panelBack = panelFront
            panelFront = r.node
        } else {
            // 描き直している間に、その場で描き直した・区画が変わった: 古いので使わず、次の描き直しに使う
            panelBack = r.node
        }
    }

    private fun panelBoxMatches(b: Box): Boolean =
        b.l == panelBoxL && b.t == panelBoxT && b.r == panelBoxR && b.b == panelBoxB && width == panelSurfaceW && height == panelSurfaceH

    /**
     * ハイウェイモードの画面を記録に描く（描画スレッド・描き直し用のスレッドのどちらからも呼ぶ。Android 10 以降）。
     * 部品（PanelRenderer）は 1 つなので、鍵を取って 1 つのスレッドずつ使う
     */
    private fun recordPanel(
        node: RenderNode, l: Float, t: Float, r: Float, b: Float, sw: Int, sh: Int,
        s: HighwaySnapshot?, space: PanelSpace
    ) {
        if (Build.VERSION.SDK_INT < 29) return
        synchronized(panelLock) {
            applySpace(space)
            node.setPosition(0, 0, sw, sh)
            val rc = node.beginRecording(sw, sh)
            try {
                panel.draw(rc, l, t, r, b, s, System.currentTimeMillis())
            } finally {
                node.endRecording()
            }
        }
    }

    /**
     * ハイウェイモードの画面の記録が古くなっていたら（新しい位置情報・約 1 秒たった）、別のスレッドで裏の記録に描き直してもらう
     * （描画スレッド。フレームを出した直後に呼ぶ。描き直しの最中は重ねて頼まない。v2.21）。
     * 記録がまだ無い・区画が変わったときは [drawPanel] がその場で描くので、ここでは何もしない
     */
    private fun schedulePanelRefresh() {
        if (Build.VERSION.SDK_INT < 29) return
        if (panelRecording) return
        val front = panelFront as? RenderNode ?: return
        val b = lastFrame?.highway ?: return
        if (!front.hasDisplayList() || !panelBoxMatches(b)) return
        val now = SystemClock.uptimeMillis()
        if (!panelStale && now - panelDrawnAt < PANEL_REFRESH_MS) return
        panelStale = false
        panelDrawnAt = now
        val s = snap
        val sw = panelSurfaceW
        val sh = panelSurfaceH
        val l = b.l
        val t = b.t
        val r = b.r
        val bb = b.b
        val space = panelSpace
        val ph = panelHandler
        if (ph == null) {
            // 描き直し用のスレッドが無い（止めている途中）: これまでどおり、ここで表に描き直す
            recordPanel(front, l, t, r, bb, sw, sh, s, space)
            return
        }
        val node = (panelBack as? RenderNode) ?: RenderNode("highway-panel").also { panelBack = it }
        val gen = panelGen
        panelRecording = true
        val posted = ph.post {
            val t0 = System.nanoTime()
            panelResult = try {
                recordPanel(node, l, t, r, bb, sw, sh, s, space)
                val cost = System.nanoTime() - t0
                statPanelBgNs = cost
                PanelResult(node, gen, cost)
            } catch (e: Exception) {
                Log.w(TAG, "panel record failed: ${e.message}")
                CrashLog.note("車の画面: ハイウェイ側の描き直し", e)
                // 使えない記録として返す（描画スレッドが裏に戻す）
                PanelResult(node, -1, 0L)
            }
        }
        if (!posted) panelRecording = false
    }

    /**
     * 下部の切替バー（v2.21）。記録（RenderNode）に描いておき、中身（区画・画面構成・エンジンの状態・案内の文・曲・再生中か）が
     * 変わったとき、1 秒ごと（到着予定の時刻など）、曲名を流している間（毎フレーム）だけ描き直す。
     * v2.20 までは毎フレーム描いていて、文字の幅を測る・文字列を作る処理が 1 秒に 30 回あった
     * @param info バーの代わりの、表示だけの段（再生中の曲・次の施設。v2.31。[DualFrame.info]）
     */
    private fun drawBar(c: Canvas, b: Box, layout: DualLayout, now: Long, info: Boolean) {
        if (Build.VERSION.SDK_INT < 29 || !c.isHardwareAccelerated) {
            if (info) bar.drawInfo(c, b.l, b.t, b.r, b.b, layout, snap) else bar.draw(c, b.l, b.t, b.r, b.b, layout, snap)
            return
        }
        val node = (barNode as? RenderNode) ?: RenderNode("mode-bar").also { barNode = it }
        val s = snap
        val hint = bar.splitHint
        val title = NowPlaying.title
        val artist = NowPlaying.artist
        val playing = NowPlaying.isPlaying
        val art = NowPlaying.art
        val sw = width
        val sh = height
        val changed = !node.hasDisplayList() || now >= barNextAt ||
            b.l != barL || b.t != barT || b.r != barR || b.b != barB || sw != barSurfaceW || sh != barSurfaceH ||
            info != barInfo || layout != barLayout || s !== barSnap || hint != barHint ||
            title != barTitle || artist != barArtist || playing != barPlaying || art !== barArt
        if (changed) {
            barL = b.l
            barT = b.t
            barR = b.r
            barB = b.b
            barSurfaceW = sw
            barSurfaceH = sh
            barInfo = info
            barLayout = layout
            barSnap = s
            barHint = hint
            barTitle = title
            barArtist = artist
            barPlaying = playing
            barArt = art
            node.setPosition(0, 0, sw, sh)
            val rc = node.beginRecording(sw, sh)
            try {
                if (info) bar.drawInfo(rc, b.l, b.t, b.r, b.b, layout, s) else bar.draw(rc, b.l, b.t, b.r, b.b, layout, s)
            } finally {
                node.endRecording()
            }
            // 曲名を流している間は毎フレーム、止まっている間は動き出す時刻か 1 秒後に描き直す
            barNextAt = if (bar.marqueeMoving) 0L else now + min(bar.marqueeWaitMs, BAR_REFRESH_MS)
        }
        c.drawRenderNode(node)
    }

    // ================================================================== Spectrum: 再生中のアプリを開く

    /**
     * Android Auto 上で、再生中の音楽アプリ(Spotify など)の画面へ切り替えを試みる（Spectrum と同じ）。
     * Android Auto は他のアプリを開く方法を公式には用意していないため、
     * 受け付けられる可能性のある指定を順に試し、すべて断られたら案内を出す。
     */
    private fun openPlayingAppOnCar() {
        val pkg = NowPlaying.controller?.packageName ?: NowPlaying.sourcePackage
        if (pkg.isEmpty()) {
            toast("再生中のアプリが分かりません")
            return
        }
        val label = appLabel(pkg)
        val comp = findMediaBrowserService(pkg)
        val candidates = mutableListOf<Intent>()
        if (comp != null) {
            // 車載 OS 向けの「音楽アプリを開く」指定
            candidates += Intent("android.car.intent.action.MEDIA_TEMPLATE")
                .putExtra("android.car.intent.extra.MEDIA_COMPONENT", comp.flattenToString())
            // 音楽アプリのサービスを直接指定
            candidates += Intent().setComponent(comp)
        }
        toast("${label}に切り替えます")
        for (i in candidates) {
            try {
                carContext.startCarApp(i)
                return
            } catch (e: Exception) {
                // 次の方法を試す
            }
        }
        toast("Android Auto の制限で切り替えできません。画面下の${label}のアイコンから開いてください")
    }

    private fun findMediaBrowserService(pkg: String): ComponentName? {
        val intent = Intent("android.media.browse.MediaBrowserService").setPackage(pkg)
        val info = try {
            carContext.packageManager.queryIntentServices(intent, 0).firstOrNull()
        } catch (e: Exception) {
            null
        } ?: return null
        return ComponentName(info.serviceInfo.packageName, info.serviceInfo.name)
    }

    private fun appLabel(pkg: String): String = try {
        val pm = carContext.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        pkg
    }

    private fun toast(msg: String) {
        CarToast.makeText(carContext, msg, CarToast.LENGTH_LONG).show()
    }
}
