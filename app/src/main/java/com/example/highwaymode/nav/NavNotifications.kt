package com.example.highwaymode.nav

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import com.example.highwaymode.core.engine.HighwaySnapshot
import com.example.highwaymode.core.route.NavSession
import com.example.highwaymode.core.route.NavText
import com.example.highwaymode.data.Prefs
import com.example.highwaymode.engine.EngineHost
import com.example.spectrum.Guidance
import com.example.spectrum.MediaListenerService
import com.example.spectrum.NotificationHooks

/**
 * カーナビのアプリ（Google マップなど）のナビの通知を読み取り、次の案内（案内地点までの距離・案内の文）をエンジンへ渡す。
 * エンジンは、案内に出てくる JCT・IC の名前、分岐の先の路線名・路線番号・方面で照合して、
 * 前方の経路（JCT の乗り換え先）と降りる IC を合わせる（[com.example.highwaymode.core.route.NavGuide]）。
 *
 * v2.6 から、音楽の画面にも次の案内（矢印・距離・案内の文）を出す（[Guidance]。高速道路の外の一般道でも）。
 *
 * v2.16 から:
 *  - **案内をしているときだけ**出す。カーナビのアプリは、案内を始めていなくても「実行中」の通知を出すことがある
 *    （Android Auto につなぐと出る Google マップの「運転モード」など）。距離か、曲がる方向・出口・分岐などの言葉がある
 *    通知だけを案内として扱う（[NavText.Parsed.guidance]）。案内中だった通知が案内でなくなったら、少し待って消す。
 *  - Google マップ以外のカーナビのアプリ（[APPS]。Yahoo!カーナビ・moviLink・カーナビタイムなど）と、
 *    通知の種類が「ナビ」（CATEGORY_NAVIGATION）のアプリの通知も同じ読み方で読む。
 *    通知に次の案内（距離・曲がる方向）を出さないアプリでは、何も出ない（実機では未確認）。
 *
 * v2.23 から（利用者の報告: スマホの Google マップで案内しているときは出るが、Android Auto の画面の Google マップで
 * 案内しているときは出ない）:
 *  - **「実行中」でない通知も読む**（知っているナビのアプリ・Android Auto・通知の種類が「ナビ」のもの）。車の画面で案内して
 *    いるとき、スマホには「運転モード」などの実行中の通知だけが出て、次の案内は別の通知（車の画面に出す案内の通知など）に
 *    なることがある。実行中でない通知は、距離と曲がる方向などの言葉の両方があるときだけ案内として扱う（お知らせの誤読を防ぐ）。
 *  - **通知の中の入れ子の情報も読む**: Android Auto 用の案内（Car App Library の CarAppExtender の content_title・content_text）、
 *    車・腕時計向けの拡張、ヘッドアップ表示の独自の表示、ロック画面用の文字（ほかに文字が無いとき）。
 *  - 案内の通知が消えても、すぐには消さない（[CLEAR_AFTER_MS]。曲がるたびに出し直すアプリのため）。
 *  - 確認用に、最近受け取った通知を [RECENT_MAX] 件まで覚える（開発者向け設定。どの通知に何が入っているかを確かめる）。
 *
 * v2.24 から（利用者の報告: Google マップで案内中、数 km の直進の間は「案内中」とだけ出て、残りの距離も出ない。
 * Google マップに切り替えて戻ると「○○まで直進」と距離が出た）:
 *  - 案内地点を過ぎても次の案内の通知が来ないときは、「案内中」ではなく、次の案内が来るまで道なりの表示にする
 *    （[NavFollow]: 高速道路では「○○IC まで道なり」と次の JCT・IC までの道のり、一般道では「道なりに進む」と到着予定）。
 *  - 「0 m」の案内は、出発のときの「東に進む」なら距離なし（どこまで進むか分からない）、曲がる案内ならいまがその地点として扱う。
 *  - 残りの距離を減らすのに使う車の速さは、エンジンの新しい状態だけ（エンジンが止まったあとの古い速さで減らし続けない）。
 *
 * v2.29 から（利用者の報告: 「○○km 直進」「○○:○○ 着」を出している間に Google マップの案内が進んでも、帯が変わらない）:
 *  - どの案内を出すか・いつやめるかの判断は core の [NavSession] に移した（通知の順番や走った距離を変えて PC で確かめるため）。
 *    案内中のアプリの新しい案内は、知らない言い回し・到着予定時刻だけの更新でも取り込む
 *  - **通知の受け取りだけに頼らず、いま出ている通知を自分でも読みに行く**（[poll]）: 案内を出し続けている間は 3 秒ごと、
 *    車の画面がこのアプリに替わったとき・ナビの音声案内が流れたとき（[PromptWatch]）は、その直後に何度か。
 *    取り寄せるのは、ナビのアプリの通知だけ（位置情報・センサーの使い方は変えない）
 *  - 通知の受け取りが切れたら、つなぎ直しを頼む（[MediaListenerService]。切れている間の通知は届かないため）
 *  - Android 16 からの「ライブ アップデート」の短い文字（ステータスバーの「300 m」など）も読む
 *
 * 通知へのアクセス（曲情報と同じ許可）を使う。カーナビのアプリは案内を通知の文字欄ではなく独自の表示（RemoteViews）で
 * 出すことがあるので、その表示も組み立てて文字を集める。読み取った内容は端末の中だけで使い、保存・送信しない。
 */
object NavNotifications {

    private const val TAG = "NavNotifications"
    /** カーナビのアプリ（パッケージ名 → 表示する名前）。ここに無くても、通知の種類が「ナビ」のアプリは読む */
    val APPS: Map<String, String> = linkedMapOf(
        "com.google.android.apps.maps" to "Google マップ",
        "com.google.android.apps.mapslite" to "Google マップ Go",
        "jp.co.yahoo.android.apps.navi" to "Yahoo!カーナビ",
        "jp.co.toyotaconnected.tlbsapp" to "moviLink",
        "com.navitime.local.carnavitime" to "カーナビタイム",
        "com.navitime.local.navitimedrive" to "ドライブサポーター",
        "com.navitime.local.navitimetruck" to "トラックカーナビ",
        "jp.pioneer.cocchi.android" to "COCCHi",
        "jp.co.yahoo.android.apps.map" to "Yahoo!マップ",
        "com.waze" to "Waze",
        // v2.23: 海外のナビのアプリ（Android Auto に対応したもの）
        "com.here.app.maps" to "HERE WeGo",
        "com.sygic.aura" to "Sygic",
        "com.tomtom.gplay.navapp" to "TomTom GO",
        "net.osmand" to "OsmAnd",
        "net.osmand.plus" to "OsmAnd+",
        "com.generalmagic.magicearth" to "Magic Earth"
    )
    /** Android Auto（車の画面に出すナビの案内を、スマホの通知としても出すことがある） */
    const val AUTO_PKG = "com.google.android.projection.gearhead"
    /** 「ライブ アップデート」の短い文字（Notification.EXTRA_SHORT_CRITICAL_TEXT。Android 16 から） */
    private const val EXTRA_SHORT_TEXT = "android.shortCriticalText"
    /** 確認用に覚えておく通知の数（同じ内容が続くものは 1 件にまとめる） */
    private const val RECENT_MAX = 30
    /** 案内の帯の更新の間隔（残りの距離を自分の車の速さで減らす） */
    private const val TICK_MS = 1000L
    /** エンジンの状態がこれより古ければ使わない（エンジンが止まったあとの速さで残りの距離を減らし続けないように）[ms] */
    private const val SNAPSHOT_FRESH_MS = 10_000L
    /** いま出ている通知を読みに行く間隔: 案内の通知が消えて出し続けている間など（新しい案内を待っている） */
    private const val POLL_WAITING_MS = 3000L
    /** いま出ている通知を読みに行く間隔: 案内の通知が更新されている間（受け取りの取りこぼしに備える。車につないでいるとき・いないとき） */
    private const val POLL_CAR_MS = 5000L
    private const val POLL_NORMAL_MS = 15_000L
    /** 車の画面がこのアプリに替わった・音声の案内が流れたときに、続けて読みに行く時刻（きっかけからの時間） */
    private val POLL_SOON_MS = longArrayOf(250L, 1200L, 3000L, 6000L, 10_000L)
    /** 通知の受け取りが切れているとき、つなぎ直しを頼む間隔 */
    private const val REBIND_MS = 30_000L
    /** 読み取りの間隔（通知は頻繁に更新されるので、まとめて読む） */
    private const val MIN_INTERVAL_MS = 1500L

    /** ナビの通知を受け取っている（ナビ中） */
    @Volatile
    var active = false
        private set

    /** 最後に読んだ案内（表示・確認用） */
    @Volatile
    var lastText: String? = null
        private set

    @Volatile
    var lastDistanceM: Double? = null
        private set

    /** 確認用（開発者向け設定）: 最後に読んだ通知の文字（部品の名前つき）と時刻 */
    @Volatile
    var lastPieces: List<String> = emptyList()
        private set

    @Volatile
    var lastReadWallMs = 0L
        private set

    /** ナビの通知を出しているアプリ（帯を押したときに開く） */
    @Volatile
    var activePackage: String? = null
        private set

    /** 確認用: 矢印の画像を読み取れたか */
    @Volatile
    var lastIconOk = false
        private set

    /** 確認用: 最後に読んだ通知のアプリの名前と、案内として扱ったか（理由つき） */
    @Volatile
    var lastApp: String? = null
        private set

    @Volatile
    var lastVerdict: String? = null
        private set

    /**
     * 案内の通知が消えたあとも、最後の案内を出し続けている（v2.23.2）。Android Auto の画面で Google マップが案内しているとき、
     * スマホには案内の通知が少しの間だけ出て消える（このアプリに切り替えたときなど）。消えても案内は続いているので、
     * 残りの距離を自分の車の速さで減らしながら出し続け、案内地点を過ぎたら「案内中」の表示に替える
     */
    @Volatile
    var held = false
        private set

    /** 目的地だけの案内（次の案内を通知に出さないナビのアプリ。Yahoo!カーナビなど。v2.23.2） */
    @Volatile
    var statusOnly = false
        private set

    /**
     * 案内地点を過ぎて次の案内が来ないので、道なりの表示（「○○IC まで道なり」など。[NavFollow]）を出している（v2.24）。
     * 確認用の表示に使う
     */
    @Volatile
    var following = false
        private set

    /** 確認用: 道なりの表示の文（出していなければ null） */
    @Volatile
    var followText: String? = null
        private set

    /** 案内の距離を読んでから走った距離 [m]（車の速さを足していく） */
    @Volatile
    var traveledM = 0.0
        private set

    /** 到着予定時刻 [epoch ms]（通知の「20:56 着」から。0 = 分からない） */
    @Volatile
    var etaWallMs = 0L
        private set

    /** 確認用: 案内が進めば通知が届く、とみなしているか・届かなかった回数・届いた案内の数・ナビの音声案内の回数（v2.29） */
    @Volatile
    var trusted = true
        private set
    @Volatile
    var missedCount = 0
        private set
    @Volatile
    var updateCount = 0
        private set
    @Volatile
    var promptCount = 0
        private set

    /** エンジンに案内を渡してある（古くなったら外す） */
    private var engineSynced = false

    /** 確認用: 最近受け取った通知・消えた通知・出し続けた／消した理由（新しい順。同じ内容が続くものはまとめる） */
    private class Recent(val key: String, val sig: String, var firstMs: Long, var lastMs: Long, var count: Int, val body: String)
    private val recent = ArrayDeque<Recent>()

    /** 確認用: 最近受け取った通知の一覧（新しい順） */
    fun recentReport(): String {
        val f = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.JAPAN)
        synchronized(recent) {
            if (recent.isEmpty()) return "（まだありません）"
            return recent.joinToString("\n\n") { e ->
                val time = if (e.count > 1) f.format(java.util.Date(e.firstMs)) + "〜" + f.format(java.util.Date(e.lastMs)) + "（同じ内容 ${e.count} 回）"
                else f.format(java.util.Date(e.lastMs))
                "$time ${e.body}"
            }
        }
    }

    private fun addRecent(key: String, sig: String, body: String) {
        val now = System.currentTimeMillis()
        synchronized(recent) {
            // 少し前（新しい方から 6 件）に同じ通知・同じ内容があれば、回数を増やして先頭へ
            val same = recent.asSequence().take(6).firstOrNull { it.key == key && it.sig == sig }
            if (same != null) {
                recent.remove(same)
                same.lastMs = now
                same.count++
                recent.addFirst(same)
                return
            }
            recent.addFirst(Recent(key, sig, now, now, 1, body))
            while (recent.size > RECENT_MAX) recent.removeLast()
        }
    }

    /** 確認用: 出し続ける・消すなどの判断を記録する */
    private fun event(text: String) = addRecent("event", text, "（$text）")

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    /**
     * 読み取り待ちの通知（通知ごとに最新の 1 件）。1 つの枠だけだと、同じアプリが「運転モード」と「案内」の 2 つの通知を
     * 出していて交互に更新されたとき、案内の通知がいつも後から来た方に上書きされて読まれないことがある
     */
    private val pending = LinkedHashMap<String, StatusBarNotification>()
    @Volatile
    private var lastProcessed = 0L
    @Volatile
    private var appCtx: Context? = null
    /** 読み取り待ちのうちに消えた通知（読んでから「消えた」の扱いをする。出してすぐ消す案内の通知を読み落とさないように） */
    private val removedWhilePending = HashSet<String>()
    private var activeIcon: Bitmap? = null
    @Volatile
    private var ticking = false
    private var lastPollMs = 0L
    private var lastRebindMs = 0L
    /** 読み終えた通知の時刻（通知ごと）。読みに行ったとき、同じ通知を読み直して距離を数え直さないように */
    private val seen = HashMap<String, Long>()

    /** いまの案内（どの通知を案内として使うか・いつまで出すか）。nav-notify スレッドだけで使う */
    private val session = NavSession(log = { event(it) })
    private val prompts = PromptWatch { onPrompt() }

    /** 通知の受け取り口に登録し、いま出ているナビの通知を読む（アプリ・車の画面・エンジンの起動時に呼ぶ。何度呼んでもよい） */
    fun install(ctx: Context) {
        appCtx = ctx.applicationContext
        NotificationHooks.onPosted = { c, sbn -> onPosted(c, sbn) }
        NotificationHooks.onRemoved = { sbn -> onRemoved(sbn) }
        NotificationHooks.onConnection = { connected ->
            event(if (connected) "通知の受け取りがつながりました" else "通知の受け取りが切れました（つなぎ直しを頼みます）")
        }
        try {
            MediaListenerService.instance?.activeNotifications?.forEach { sbn ->
                if (candidate(ctx, sbn)) onPosted(ctx, sbn)
            }
        } catch (e: Exception) {
            // 通知へのアクセスが未許可・未接続
        }
    }

    @Synchronized
    private fun handler(): Handler {
        handler?.let { return it }
        val t = HandlerThread("nav-notify").also { it.start() }
        thread = t
        return Handler(t.looper).also { handler = it }
    }

    /**
     * 読む通知か: 知っているナビのアプリ・Android Auto・通知の種類が「ナビ」の通知（このアプリ自身の通知は除く）。
     * v2.22 までは「実行中」の通知だけを読んでいた（車の画面で案内しているときの案内の通知を読めないことがあった）
     */
    private fun candidate(ctx: Context, sbn: StatusBarNotification): Boolean {
        val pkg = sbn.packageName ?: return false
        if (pkg == ctx.packageName) return false
        val n = sbn.notification ?: return false
        return pkg in APPS || pkg == AUTO_PKG || n.category == Notification.CATEGORY_NAVIGATION
    }

    /** アプリの名前（知っているアプリは決まった名前、ほかは端末に入っている名前） */
    private fun appName(ctx: Context, pkg: String): String = APPS[pkg] ?: if (pkg == AUTO_PKG) "Android Auto" else try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().ifBlank { "カーナビ" }
    } catch (e: Exception) {
        "カーナビ"
    }

    private fun enabled(ctx: Context): Boolean = Prefs(ctx).let { it.navSync || it.navBanner }

    fun onPosted(ctx: Context, sbn: StatusBarNotification) {
        if (!candidate(ctx, sbn)) return
        if (appCtx == null) appCtx = ctx.applicationContext
        if (!enabled(ctx)) {
            if (active) clear()
            return
        }
        synchronized(pending) {
            pending.remove(sbn.key)
            pending[sbn.key] = sbn
            // 消えたあと、読む前にまた出た: 消えた扱いはしない
            removedWhilePending.remove(sbn.key)
        }
        val h = handler()
        h.removeCallbacks(process)
        val wait = (MIN_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastProcessed)).coerceAtLeast(0L)
        h.postDelayed(process, wait)
    }

    fun onRemoved(sbn: StatusBarNotification) {
        val key = sbn.key ?: return
        val ctx = appCtx
        if (ctx != null && candidate(ctx, sbn)) {
            val name = appName(ctx, sbn.packageName)
            addRecent(key, "removed", "消えた: $name（${sbn.packageName}）・番号 ${sbn.id}")
        }
        // 読み取り待ちのうちに消えた通知も読む（出してすぐ消す案内の通知を読み落とさないように。v2.22 までは捨てていた）
        val stillPending = synchronized(pending) {
            if (pending.containsKey(key)) {
                removedWhilePending.add(key)
                true
            } else false
        }
        if (!stillPending) handler().post { removed(key) }
    }

    private fun removed(key: String) {
        session.onRemoved(key, SystemClock.elapsedRealtime(), EngineHost.carConnected)
        publish()
    }

    /** ナビが終わった（または連携をオフにした） */
    fun clear() {
        // 読み取り待ちの通知（終わる前のもの）で、ナビ中に戻らないように
        synchronized(pending) {
            pending.clear()
            removedWhilePending.clear()
        }
        handler().post {
            session.clear(null)
            publish()
        }
        Guidance.clear()
    }

    /** 設定を変えたとき: 両方オフなら消す。経路合わせだけオフならエンジンへの案内だけ、帯だけオフなら帯だけ消す */
    fun settingsChanged(ctx: Context) {
        val p = Prefs(ctx)
        when {
            !p.navSync && !p.navBanner -> clear()
            !p.navSync -> EngineHost.setNavInstruction(null, null)
            !p.navBanner -> Guidance.clear()
        }
    }

    /** ナビのアプリ（案内を出しているアプリ）を開く（スマホの音楽の画面の案内の帯を押したとき） */
    fun openNavApp(ctx: Context) {
        val pkg = activePackage ?: APPS.keys.first()
        try {
            val launch = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(launch)
        } catch (e: Exception) {
            Log.i(TAG, "open nav app: ${e.message}")
        }
    }

    private val process = Runnable {
        val (list, removed) = synchronized(pending) {
            // 出された順に読む（受け取りのつなぎ直しでは、前から出ている通知もまとめて届く）
            val l = pending.values.sortedBy { it.postTime }
            pending.clear()
            val r = HashSet(removedWhilePending)
            removedWhilePending.clear()
            l to r
        }
        if (list.isEmpty()) return@Runnable
        lastProcessed = SystemClock.elapsedRealtime()
        val ctx = appCtx ?: return@Runnable
        for (sbn in list) {
            readSafely(ctx, sbn)
            if (sbn.key in removed) removed(sbn.key)
        }
    }

    private fun readSafely(ctx: Context, sbn: StatusBarNotification) {
        try {
            read(ctx, sbn)
        } catch (t: Throwable) {
            // 読めない通知があっても、ほかの通知の読み取りは続ける。記録に残す（確認用）
            Log.w(TAG, "read failed: ${t.message}")
            event("通知を読めませんでした: ${t.javaClass.simpleName}${t.message?.let { " " + it.take(60) } ?: ""}")
        }
    }

    // ------------------------------------------------------------------ いま出ている通知を読みに行く（v2.29）

    /**
     * いま出ているナビのアプリの通知を取り寄せて、まだ読んでいないものを読む。案内を出し続けているのに、
     * 受け取りの取りこぼし・つなぎ直しで新しい案内を読めていないことに備える。nav-notify スレッドで呼ぶ
     */
    private fun poll(ctx: Context) {
        lastPollMs = SystemClock.elapsedRealtime()
        val svc = MediaListenerService.instance
        if (svc == null) {
            rebind(ctx)
            return
        }
        val current = activePackage
        val list = svc.activeOf { pkg -> pkg in APPS || pkg == current } ?: return
        var read = false
        for (sbn in list.sortedBy { it.postTime }) {
            if (!candidate(ctx, sbn) || sbn.postTime <= (seen[sbn.key] ?: 0L)) continue
            // 受け取った分がこれから読まれるところなら、そちらに任せる
            if (synchronized(pending) { pending.containsKey(sbn.key) }) continue
            event("出ている通知を読みに行って見つけました（受け取りの知らせは無し）: ${appName(ctx, sbn.packageName)}・番号 ${sbn.id}")
            readSafely(ctx, sbn)
            read = true
        }
        // 案内の通知が、知らせの無いまま消えていた
        val key = session.key
        if (!read && session.active && !session.held && key != null && list.none { it.key == key } &&
            synchronized(pending) { !pending.containsKey(key) }
        ) removed(key)
    }

    /** 通知の受け取りが切れている: つなぎ直しを頼む（許可されていなければ何も起きない） */
    private fun rebind(ctx: Context) {
        val now = SystemClock.elapsedRealtime()
        if (lastRebindMs != 0L && now - lastRebindMs < REBIND_MS) return
        lastRebindMs = now
        MediaListenerService.requestRebind(ctx)
    }

    private val pollLater = Runnable { appCtx?.let { if (enabled(it)) poll(it) } }

    /** これから少しの間、続けて読みに行く（ナビのアプリが案内の通知を出しそうなとき） */
    private fun pollSoon() {
        val h = handler()
        h.removeCallbacks(pollLater)
        for (d in POLL_SOON_MS) h.postDelayed(pollLater, d)
    }

    /**
     * 車の画面がこのアプリに替わった（ほかのアプリから戻った）。Google マップは、このとき、いまの案内を通知で出す
     * （利用者の実機の記録。出して数秒で消える）ので、続けて読みに行く
     */
    fun onCarScreenShown(ctx: Context) {
        if (appCtx == null) appCtx = ctx.applicationContext
        if (!enabled(ctx)) return
        handler().post { session.onFront(SystemClock.elapsedRealtime()) }
        pollSoon()
    }

    /** Android Auto につながった */
    fun onCarConnected() {
        handler().post {
            promptCount = 0
            session.onCarConnected()
        }
    }

    /** ナビのアプリの音声の案内が流れた（このアプリの音声案内は除く）: 案内が進んだはずなので、続けて読みに行く */
    private fun onPrompt() {
        handler().post {
            promptCount++
            session.onPrompt(SystemClock.elapsedRealtime())
        }
        pollSoon()
    }

    // ------------------------------------------------------------------ 1 秒ごとの更新

    /** 案内の帯を 1 秒ごとに更新する（残りの距離を自分の車の速さで減らす・出し続けるのをやめるかを確かめる） */
    private val tick = object : Runnable {
        override fun run() {
            val ctx = appCtx
            if (!session.active || ctx == null) {
                ticking = false
                prompts.stop()
                return
            }
            val now = SystemClock.elapsedRealtime()
            val s = freshSnapshot()
            session.onTick(
                now, System.currentTimeMillis(), s?.speedKmh?.let { it / 3.6 } ?: 0.0, s?.headingDeg,
                NavSession.onHighway(s), EngineHost.carConnected
            )
            // 新しい案内を待っているとき（通知が消えて出し続けている・案内地点を過ぎた）は、こまめに読みに行く
            val waiting = session.held || session.followMode(now)
            val every = if (waiting) POLL_WAITING_MS else if (EngineHost.carConnected) POLL_CAR_MS else POLL_NORMAL_MS
            if (now - lastPollMs >= every) poll(ctx)
            // 車の画面で案内しているときは、音声の案内を「案内が進んだ」きっかけに使う
            if (EngineHost.carConnected && session.active && !session.statusOnly) prompts.start(ctx, handler()) else prompts.stop()
            publish()
            handler().postDelayed(this, TICK_MS)
        }
    }

    private fun ensureTick() {
        if (ticking) return
        ticking = true
        val h = handler()
        h.removeCallbacks(tick)
        h.postDelayed(tick, TICK_MS)
    }

    /** エンジンの新しい状態（[SNAPSHOT_FRESH_MS] より古い・エンジンが動いていなければ null） */
    private fun freshSnapshot(): HighwaySnapshot? {
        val s = EngineHost.latest ?: return null
        return if (Math.abs(System.currentTimeMillis() - s.wallTimeMs) < SNAPSHOT_FRESH_MS) s else null
    }

    /** いまの案内を、音楽の画面の帯・エンジン（前方の経路合わせ）・確認用の表示に反映する。nav-notify スレッドで呼ぶ */
    private fun publish() {
        val now = SystemClock.elapsedRealtime()
        val b = session.banner(freshSnapshot(), now)
        active = session.active
        held = session.held
        statusOnly = session.statusOnly
        lastText = session.text
        lastDistanceM = session.stepM
        traveledM = session.traveledM
        etaWallMs = session.etaWallMs
        trusted = session.trusted
        missedCount = session.missedCount
        updateCount = session.updateCount
        following = b?.following == true
        followText = if (b?.following == true) b.text else null
        if (session.active) activePackage = session.pkg
        // 案内地点を過ぎた・ナビが終わった: 古い案内でハイウェイの一覧を合わせ続けない
        if (engineSynced && session.engineText == null) {
            engineSynced = false
            EngineHost.setNavInstruction(null, null)
        }
        val ctx = appCtx
        if (b == null || ctx == null) {
            if (!session.active) activeIcon = null
            Guidance.clear()
            return
        }
        if (Prefs(ctx).navBanner) {
            Guidance.set(
                b.text, b.distanceM, if (b.useIcon) activeIcon else null, b.app,
                // 次の案内が届いていないとき（距離も分からない）は、進む向きの矢印を出さない
                if (b.waiting && b.distanceM == null) Guidance.ARROW_INFO else null, b.sub
            )
        }
        ensureTick()
    }

    private fun read(ctx: Context, sbn: StatusBarNotification) {
        val notes = ArrayList<String>()
        val pieces = texts(ctx, sbn, notes)
        val name = appName(ctx, sbn.packageName)
        val n = sbn.notification
        val ongoing = n.flags and Notification.FLAG_ONGOING_EVENT != 0
        val before = session.key
        val wasActive = session.active
        val v = session.onPost(
            NavSession.Post(
                key = sbn.key, pkg = sbn.packageName, app = name, ongoing = ongoing,
                navCategory = n.category == Notification.CATEGORY_NAVIGATION, fromAuto = sbn.packageName == AUTO_PKG,
                known = sbn.packageName in APPS, pieces = pieces, postedMs = sbn.postTime
            ),
            SystemClock.elapsedRealtime(), System.currentTimeMillis(), EngineHost.carConnected
        )
        seen[sbn.key] = sbn.postTime
        if (seen.size > 40) seen.keys.firstOrNull { it != session.key && it != sbn.key }?.let { seen.remove(it) }
        val used = v.kind != NavSession.Kind.IGNORED
        // 「ほかの通知」の内容で、案内中の確認用の表示を上書きしない（案内中は案内の通知か、同じアプリの通知だけ）
        if (!wasActive || used || sbn.key == before || sbn.packageName == activePackage) {
            lastPieces = pieces.map { "${it.first}: ${it.second}" } + notes.map { "（$it）" }
            lastReadWallMs = System.currentTimeMillis()
            lastApp = "$name（${sbn.packageName}）"
            lastVerdict = v.reason
        }
        remember(sbn, name, ongoing, v.reason, pieces, notes)
        when (v.kind) {
            NavSession.Kind.GUIDANCE -> {
                val p = Prefs(ctx)
                // 前方の経路（JCT の乗り換え先・降りる IC）をナビに合わせる
                if (p.navSync) {
                    engineSynced = true
                    EngineHost.setNavInstruction(session.engineText, session.stepM, name)
                }
                // 音楽の画面の案内の帯（一般道でも）
                if (p.navBanner) {
                    val icon = maneuverIcon(ctx, n)
                    lastIconOk = icon != null
                    activeIcon = icon
                }
            }
            NavSession.Kind.STATUS -> activeIcon = null
            else -> {}
        }
        publish()
    }

    /**
     * 曲がる方向の矢印の画像（通知の大きなアイコン）を、白い矢印にして返す。
     * 1 色の図形（矢印）でなければ（アプリのアイコンなど）使わない（null。帯には案内の文から推定した矢印を描く）
     */
    private fun maneuverIcon(ctx: Context, n: Notification): Bitmap? = try {
        val d = n.getLargeIcon()?.loadDrawable(ctx)
        if (d == null) null else {
            val size = 96
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            d.setBounds(0, 0, size, size)
            d.draw(Canvas(bmp))
            val px = IntArray(size * size)
            bmp.getPixels(px, 0, size, 0, 0, size, size)
            var clear = 0
            var opaque = 0
            var colorful = 0
            val hsv = FloatArray(3)
            for (c in px) {
                val a = Color.alpha(c)
                if (a < 40) {
                    clear++
                    continue
                }
                if (a < 160) continue
                opaque++
                Color.colorToHSV(c, hsv)
                if (hsv[1] > 0.35f && hsv[2] > 0.25f) colorful++
            }
            // 透明な地に 1 色の図形 → 矢印。白く塗り直す（形は透明度のまま）
            if (clear >= px.size / 4 && opaque > 0 && colorful <= opaque / 5) {
                for (i in px.indices) px[i] = (px[i] and 0xFF000000.toInt()) or 0x00FFFFFF
                bmp.setPixels(px, 0, size, 0, 0, size, size)
                bmp
            } else {
                bmp.recycle()
                null
            }
        }
    } catch (t: Throwable) {
        null
    }

    /** 確認用に通知を覚える（新しい順に [RECENT_MAX] 件。同じ通知・同じ内容が続くものは回数だけ増やす） */
    private fun remember(sbn: StatusBarNotification, name: String, ongoing: Boolean, verdict: String, pieces: List<Pair<String, String>>, notes: List<String>) {
        val n = sbn.notification
        val body = buildString {
            append(name).append("（").append(sbn.packageName).append("）\n")
            append("  ").append(if (ongoing) "実行中" else "実行中でない")
            n.category?.let { append("・種類 ").append(it) }
            if (android.os.Build.VERSION.SDK_INT >= 26) n.channelId?.let { append("・チャンネル ").append(it) }
            append("・番号 ").append(sbn.id).append("\n")
            append("  判定: ").append(verdict)
            for ((k, v) in pieces) append("\n  ").append(k).append(": ").append(v.take(80))
            n.actions?.mapNotNull { it?.title?.toString()?.trim()?.take(20) }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }
                ?.let { append("\n  ボタン: ").append(it.joinToString("・")) }
            for (t in notes) append("\n  （").append(t).append("）")
        }
        addRecent(sbn.key ?: "", body, body)
    }

    /**
     * 通知の文字を集める（部品の名前, 文字）。文字欄 → 入れ子の情報（Android Auto・車・腕時計向け）→ 流れる文字 →
     * 独自の表示（RemoteViews: 大きい表示・通常の表示・ヘッドアップ表示）→（ほかに文字が無いときだけ）ロック画面用の文字。
     * [notes] には確認用の補足（独自の表示を組み立てられなかった など）を入れる
     */
    private fun texts(ctx: Context, sbn: StatusBarNotification, notes: MutableList<String>): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val n = sbn.notification
        val ex = n.extras
        fun add(name: String, cs: CharSequence?) {
            val t = cs?.toString()?.replace('\n', ' ')?.trim()
            if (!t.isNullOrEmpty() && out.none { it.second == t }) out.add(name to t)
        }
        if (ex != null) {
            add("title", ex.getCharSequence(Notification.EXTRA_TITLE))
            add("title", ex.getCharSequence(Notification.EXTRA_TITLE_BIG))
            add("text", ex.getCharSequence(Notification.EXTRA_TEXT))
            add("bigText", ex.getCharSequence(Notification.EXTRA_BIG_TEXT))
            add("subText", ex.getCharSequence(Notification.EXTRA_SUB_TEXT))
            add("infoText", ex.getCharSequence(Notification.EXTRA_INFO_TEXT))
            add("summary", ex.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
            ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { add("line", it) }
            // 入れ子の情報（Android Auto の案内の通知の content_title・content_text など）
            try {
                nested(ex, "", 0, ::add)
            } catch (t: Throwable) {
                notes.add("入れ子の情報を読めませんでした: ${t.javaClass.simpleName}")
            }
        }
        add("ticker", n.tickerText)
        // Android 16 からの「ライブ アップデート」の短い文字（ステータスバーの「300 m」など）。距離のときだけ使う（ほかは確認用）
        ex?.getCharSequence(EXTRA_SHORT_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { chip ->
            if (NavText.isDistanceOnly(chip)) add("chip", chip) else notes.add("短い文字: ${chip.take(30)}")
        }
        @Suppress("DEPRECATION")
        val views = listOfNotNull("big" to n.bigContentView, "content" to n.contentView, "headsUp" to n.headsUpContentView)
            .filter { it.second != null }
        for ((label, rv) in views) collect(ctx, sbn.packageName, rv!!, out)?.let { notes.add("独自の表示（$label）を組み立てられませんでした: $it") }
        if (views.isNotEmpty() && notes.none { it.startsWith("独自の表示") }) notes.add("独自の表示: " + views.joinToString("・") { it.first })
        // ロック画面用の文字（中身を隠した通知の代わり）。ほかに文字が無いときだけ（「ナビ中」などの決まり文句が多いため）
        if (out.isEmpty()) n.publicVersion?.extras?.let { pe ->
            add("public:title", pe.getCharSequence(Notification.EXTRA_TITLE))
            add("public:text", pe.getCharSequence(Notification.EXTRA_TEXT))
        }
        return out
    }

    /** 入れ子の Bundle を 3 段までたどって、文字らしい項目を集める（標準の文字欄は読み済みなので、2 段目から） */
    @Suppress("DEPRECATION")
    private fun nested(b: android.os.Bundle, prefix: String, depth: Int, add: (String, CharSequence?) -> Unit) {
        if (depth > 3) return
        for (key in b.keySet().sorted()) {
            val v = try {
                b.get(key)
            } catch (t: Throwable) {
                continue
            } ?: continue
            val lk = key.lowercase()
            if (SKIP_KEYS.any { lk.contains(it) }) continue
            when (v) {
                is android.os.Bundle -> nested(v, prefix + shortKey(key) + ":", depth + 1, add)
                is CharSequence -> if (depth > 0 && TEXT_KEYS.any { lk.contains(it) }) add(prefix + shortKey(key), v)
                is Array<*> -> for (e in v) when (e) {
                    is android.os.Bundle -> nested(e, prefix + shortKey(key) + ":", depth + 1, add)
                    is Notification -> e.extras?.let { nested(it, prefix + shortKey(key) + ":", depth + 1, add) }
                    is CharSequence -> if (depth > 0 && TEXT_KEYS.any { lk.contains(it) }) add(prefix + shortKey(key), e)
                }
                is java.util.ArrayList<*> -> for (e in v) when (e) {
                    is android.os.Bundle -> nested(e, prefix + shortKey(key) + ":", depth + 1, add)
                    is CharSequence -> if (depth > 0 && TEXT_KEYS.any { lk.contains(it) }) add(prefix + shortKey(key), e)
                }
            }
        }
    }

    /** 部品の名前を短く（「androidx.car.app.EXTENSIONS」→「car」、「android.wearable.EXTENSIONS」→「wear」） */
    private fun shortKey(key: String): String {
        val lk = key.lowercase()
        return when {
            lk.contains("car") && lk.contains("extensions") -> "car"
            lk.contains("wearable") -> "wear"
            lk == "android.pages" || lk == "pages" -> "page"
            else -> key.substringAfterLast('.')
        }
    }

    /** 文字として読む項目の名前（の一部） */
    private val TEXT_KEYS = listOf(
        "title", "text", "content", "summary", "info", "message", "line", "instruction", "maneuver", "distance", "cue",
        "road", "street", "direction", "description"
    )

    /** 読まない項目（操作のボタン・画像・識別子など） */
    private val SKIP_KEYS = listOf(
        "action", "intent", "icon", "bitmap", "image", "picture", "uri", "color", "channel", "template", "class", "package",
        "person", "people", "sender", "importance", "group", "sort", "remote", "substname", "progress", "chronometer",
        "showwhen", "appinfo", "_id", "res_id", "background", "gravity", "dismissal", "bridge", "custom"
    )

    /** 独自の表示（RemoteViews）を、このアプリの中で組み立てて、見えている文字を集める。組み立てられなければその理由 */
    private fun collect(ctx: Context, pkg: String, rv: RemoteViews, out: MutableList<Pair<String, String>>): String? {
        return try {
            val pctx = ctx.createPackageContext(pkg, Context.CONTEXT_IGNORE_SECURITY)
            val root = rv.apply(pctx, FrameLayout(pctx))
            walk(root, pctx, out)
            null
        } catch (t: Throwable) {
            Log.i(TAG, "remote views: ${t.javaClass.simpleName} ${t.message}")
            "${t.javaClass.simpleName}${t.message?.let { " " + it.take(60) } ?: ""}"
        }
    }

    private fun walk(v: View, pctx: Context, out: MutableList<Pair<String, String>>) {
        if (v.visibility != View.VISIBLE) return
        if (v is TextView) {
            val t = v.text?.toString()?.replace('\n', ' ')?.trim()
            if (!t.isNullOrEmpty() && out.none { it.second == t }) out.add(entryName(pctx, v.id) to t)
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), pctx, out)
    }

    private fun entryName(pctx: Context, id: Int): String = try {
        if (id > 0) pctx.resources.getResourceEntryName(id) else "view"
    } catch (e: Exception) {
        "view"
    }
}
