package com.example.highwaymode.core.route

import com.example.highwaymode.core.engine.EngineStatus
import com.example.highwaymode.core.engine.HighwaySnapshot
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs

/**
 * カーナビのアプリの通知から、いまの案内（帯に出す文・残りの距離）を決める（v2.29）。
 *
 * v2.28 までは、app の NavNotifications の中で判断していた。利用者の報告（「○○km 直進」「○○:○○ 着」を出している間に
 * Google マップの案内が進んでも、帯が変わらない）を受けて、通知の順番・時間・走った距離を変えて PC で確かめられるように
 * ここへ移し、次のように直した:
 *
 *  - **案内中のアプリの新しい案内は、知らない言い回しでも使う**。v2.28 までは、曲がる方向などの決まった言葉も距離も無い
 *    通知（道路の名前だけ など）を「案内ではない」とみなして、前の案内を出し続けていた
 *  - 到着予定時刻だけ・距離だけの更新も取り込む（前は捨てていた）
 *  - 渋滞・取締りなどのお知らせを、案内と取り違えない（距離があるだけで案内とみなしていた）
 *  - 「実行中」の通知の更新が止まったまま案内地点を過ぎたときも、古い案内を出し続けない
 *  - 案内地点を過ぎて次の案内の通知が届かない間は「道なり」と出すが、**案内が進んだのに通知が届いていないと分かったら**
 *    （音声の案内が流れた・交差点を曲がった・高速道路を降りた）、「道なり」とは言わない（[trusted]）。
 *    通知が届かない限り、次の案内そのものはこのアプリからは分からないため
 *
 * 時刻はすべて呼ぶ側が渡す（nowMs: 単調に増える時刻、wallMs: 時計の時刻）。1 つのスレッドから使う。
 */
class NavSession(
    private val zone: TimeZone = TimeZone.getDefault(),
    /** 確認用の記録（出し続ける・消すなどの判断） */
    private val log: (String) -> Unit = {}
) {

    /**
     * 通知 1 件
     * @param ongoing 「実行中」の通知
     * @param navCategory 通知の種類が「ナビ」
     * @param fromAuto Android Auto 自身が出した通知
     * @param known 知っているナビのアプリ
     * @param pieces 通知の文字（部品の名前, 文字）
     * @param postedMs 通知が出された時刻（時計の時刻。0 = 分からない）
     */
    class Post(
        val key: String,
        val pkg: String,
        val app: String,
        val ongoing: Boolean,
        val navCategory: Boolean,
        val fromAuto: Boolean,
        val known: Boolean,
        val pieces: List<Pair<String, String>>,
        val postedMs: Long = 0L
    ) {
        /** Android Auto 用の案内の情報（car:）が付いている */
        val car: Boolean = pieces.any { it.first.startsWith("car:") }
        /** 案内の通知らしい（種類が「ナビ」・Android Auto 用の情報つき） */
        val navLike: Boolean = navCategory || car
    }

    enum class Kind {
        /** 案内として使った */
        GUIDANCE,
        /** 到着予定時刻だけの更新 */
        PARTIAL,
        /** 目的地だけの案内（次の案内を通知に出さないアプリ） */
        STATUS,
        /** 使わなかった */
        IGNORED
    }

    /** 通知をどう扱ったか（理由は確認用） */
    class Verdict(val kind: Kind, val reason: String)

    /** 帯に出すもの。sub は小さく添える文、useIcon は通知の矢印の画像を使うか、waiting は「次の案内が届いていない」表示か */
    class Banner(
        val text: String, val distanceM: Double?, val sub: String?, val useIcon: Boolean,
        val waiting: Boolean, val following: Boolean, val app: String
    )

    /** ナビ中 */
    var active = false
        private set
    /** 目的地だけの案内（Yahoo!カーナビなど） */
    var statusOnly = false
        private set
    /** 案内の通知は消えたが、最後の案内を出し続けている */
    var held = false
        private set
    /** 案内の文 */
    var text: String? = null
        private set
    /** 案内を読んだときの、案内地点までの距離 [m]（分からなければ null） */
    var stepM: Double? = null
        private set
    /** 案内を読んでから走った距離 [m] */
    var traveledM = 0.0
        private set
    /** 到着予定時刻 [epoch ms]（0 = 分からない） */
    var etaWallMs = 0L
        private set
    var key: String? = null
        private set
    var pkg: String? = null
        private set
    var app = ""
        private set

    /**
     * 案内が進むと通知が届く、とみなしてよいか。案内が進んだはずなのに届かなかったら false
     * （切り替えたとき以外に新しい案内が届いたら true に戻す）
     */
    var trusted = true
        private set
    /** 確認用: 案内が進んだはずなのに、通知が届かなかった回数（つながっている間） */
    var missedCount = 0
        private set
    /** 確認用: 届いた案内の数（中身が変わったもの） */
    var updateCount = 0
        private set

    /**
     * 前方の経路合わせ（[NavGuide]）に使う案内。古くなったら null（古い案内で一覧を合わせ続けない）
     */
    val engineText: String? get() = if (active && !statusOnly && !staleNoted) text else null

    private var readAtMs = 0L
    /** いまの案内の通知が出された時刻（時計の時刻） */
    private var postedMs = 0L
    /** いまの案内の通知の文字 */
    private var pieces: List<Pair<String, String>> = emptyList()
    private var carLostAtMs = 0L
    private var lastTickMs = 0L
    /** この時刻までに新しい案内が来なければ消す（0 = 予定なし） */
    private var clearAtMs = 0L
    /** 消えても案内は続いているとみなす通知（実行中でない・Android Auto 用の情報つき。出してすぐ消す通知があるため） */
    private var transient = false
    /** 「0 m」の曲がる案内（いまがその地点） */
    private var atPoint = false
    private var staleNoted = false
    /** 距離の無い案内（「東に進む」など）のまま曲がった → その案内は終わった */
    private var ended = false
    /** 音声の案内が流れた時刻（通知が届くのを待っている。0 = 待っていない） */
    private var promptAtMs = 0L
    /** このアプリが車の画面の前に出た時刻（切り替えたときに届く案内を見分ける） */
    private var frontAtMs = Long.MIN_VALUE / 2
    private var wasOnHighway = false

    /** 曲がったかを見るための、最近の向き（走った距離, 向き） */
    private val headings = ArrayDeque<DoubleArray>()

    // ------------------------------------------------------------------ 通知

    fun onPost(p: Post, nowMs: Long, wallMs: Long, carConnected: Boolean): Verdict {
        if (active && p.postedMs > 0L && postedMs > 0L) {
            // 同じ通知をもう一度読んだ（出ている通知を読みに行ったとき・受け取りのつなぎ直し）: 走った距離を数え直さない
            if (p.key == key && p.postedMs == postedMs && p.pieces == pieces) return Verdict(Kind.IGNORED, "読み済みの案内")
            // いまの案内より前に出された通知（「運転モード」など、出たままのもの）で、案内を替えたり消したりしない
            if (!statusOnly && p.postedMs < postedMs && wallMs - p.postedMs > OLD_POST_MS) return Verdict(Kind.IGNORED, "いまの案内より前に出た通知")
        }
        val parsed = NavText.parse(p.pieces)
        val v = judge(p, parsed, nowMs)
        when (v.kind) {
            Kind.GUIDANCE -> accept(p, parsed, nowMs, wallMs)
            Kind.PARTIAL -> {
                // 到着予定時刻だけの更新: 案内の文はそのまま
                setEta(p, wallMs)
                clearAtMs = 0L
                if (p.key == key) {
                    postedMs = p.postedMs
                    pieces = p.pieces
                }
            }
            Kind.STATUS -> status(p, nowMs, wallMs)
            Kind.IGNORED -> ignored(p, parsed, nowMs, carConnected)
        }
        return v
    }

    private fun judge(p: Post, parsed: NavText.Parsed?, nowMs: Long): Verdict {
        // お知らせ・宣伝の誤読を防ぐ: 実行中でない通知（種類が「ナビ」でも Android Auto 用の情報つきでもない）と、
        // Android Auto 自身の通知は、距離と曲がる方向などの言葉の両方があるときだけ案内
        val strict = p.fromAuto || (!p.ongoing && !p.navLike)
        val current = active && !statusOnly && p.pkg == pkg && p.navLike && !p.fromAuto
        val distance = NavText.distanceIn(p.pieces)
        if (parsed == null) {
            return when {
                // 文字は距離だけ（曲がる方向は矢印の画像だけ）
                distance != null && p.navLike && p.known && !strict -> Verdict(Kind.GUIDANCE, "案内（距離だけ）")
                current && NavText.etaOf(p.pieces) != null -> Verdict(Kind.PARTIAL, "案内中（到着予定時刻だけの更新）")
                else -> Verdict(Kind.IGNORED, "案内ではない（文字が無い）")
            }
        }
        val dest = NavText.statusOf(p.pieces, p.app)
        if (dest != null && !parsed.guidance) {
            // 目的地だけを知らせる通知（次の案内を出さないナビのアプリ）。曲がる案内を出していないときだけ使う
            return if (!active || statusOnly) Verdict(Kind.STATUS, "目的地だけの案内（次の案内は通知に無い）")
            else Verdict(Kind.IGNORED, "目的地だけの案内（ほかの案内を表示中なので使わない）")
        }
        // 案内とは別の通知のお知らせ（案内の通知そのものに「渋滞」などが添えられているときは、案内として使う）
        if (NavText.isAlert(parsed.instruction) && !(active && p.key == key)) return Verdict(Kind.IGNORED, "案内ではない（渋滞・取締りなどのお知らせ）")
        if (!parsed.guidance) {
            return when {
                NavText.isNotGuidance(parsed.instruction) -> Verdict(Kind.IGNORED, "案内ではない（案内を始めていないときの通知）")
                // 案内中のアプリの案内の通知の中身が変わった: 決まった言葉が無くても、新しい案内として使う
                current -> Verdict(Kind.GUIDANCE, "案内（決まった言葉は無いが、案内中のアプリの新しい案内）")
                else -> Verdict(Kind.IGNORED, "案内ではない（距離も、曲がる方向・出口などの言葉も無い）")
            }
        }
        if (strict && (parsed.distanceM == null || !NavText.hasManeuver(parsed.instruction))) {
            return Verdict(Kind.IGNORED, "案内ではない（実行中でない通知で、距離と曲がる方向などの言葉の両方は無い）")
        }
        if (active && !statusOnly && p.key != key && p.pkg != pkg && !held && nowMs - readAtMs < KEEP_ACTIVE_MS) {
            return Verdict(Kind.IGNORED, "案内（ほかのアプリの案内を表示中なので使わない）")
        }
        return Verdict(
            Kind.GUIDANCE,
            (if (parsed.distanceM != null) "案内（距離あり）" else "案内（距離は読み取れず）") + if (p.ongoing) "" else "・実行中でない通知"
        )
    }

    private fun accept(p: Post, parsed: NavText.Parsed?, nowMs: Long, wallMs: Long) {
        val d = parsed?.distanceM ?: NavText.distanceIn(p.pieces)
        // 文字は距離だけ: いまの案内の続き（残りの距離とほぼ同じか、短くなった）なら、案内の文はそのまま。違えば次の案内
        val left = remainingM()
        val same = active && !statusOnly && p.pkg == pkg && !stale() && d != null && left != null && d <= left + SAME_STEP_M
        val t = parsed?.instruction?.takeIf { it.isNotBlank() } ?: if (same) text ?: STEP_TEXT else STEP_TEXT
        val changed = !active || statusOnly || t != text || followMode(nowMs)
        if (held) log("新しい案内を受け取りました")
        if (changed) updateCount++
        // 切り替えたとき以外に案内が進んだ通知が届いた → 案内が進むと通知が届く
        if (changed && active && !statusOnly && nowMs - frontAtMs > FRONT_MS) trusted = true
        active = true
        statusOnly = false
        held = false
        clearAtMs = 0L
        staleNoted = false
        ended = false
        promptAtMs = 0L
        headings.clear()
        key = p.key
        pkg = p.pkg
        app = p.app
        readAtMs = nowMs
        postedMs = p.postedMs
        pieces = p.pieces
        lastTickMs = nowMs
        transient = !p.ongoing || p.car
        text = t
        // 「0 m」（Android Auto の「東に進む」など）は距離なし。曲がる案内の「0 m」は、いまがその地点
        stepM = d?.takeIf { it >= MIN_DIST_M }
        atPoint = d != null && d < MIN_DIST_M && !NavFollow.isHeadingStep(t)
        traveledM = 0.0
        setEta(p, wallMs)
    }

    private fun status(p: Post, nowMs: Long, wallMs: Long) {
        val t = "目的地 " + NavText.statusOf(p.pieces, p.app)
        if (!active || !statusOnly || t != text) log("目的地だけの案内を出します: ${p.app}")
        active = true
        statusOnly = true
        held = false
        clearAtMs = 0L
        key = p.key
        pkg = p.pkg
        app = p.app
        readAtMs = nowMs
        postedMs = p.postedMs
        pieces = p.pieces
        lastTickMs = nowMs
        transient = false
        text = t
        stepM = null
        atPoint = false
        setEta(p, wallMs)
    }

    private fun ignored(p: Post, parsed: NavText.Parsed?, nowMs: Long, carConnected: Boolean) {
        if (!active) return
        val notGuidance = parsed != null && NavText.isNotGuidance(parsed.instruction)
        if (p.key == key) {
            // 案内中だった通知が案内でなくなった: 車につながっていれば案内は続いているとみなして出し続ける。
            // それ以外（スマホだけ・「運転モード」「ナビを開始」などに変わった）は、少し待ってから消す
            if (!statusOnly && !notGuidance && (carConnected || transient)) hold(nowMs, "案内の通知が案内でない内容に変わった")
            else clearSoon(nowMs, "案内の通知が案内でない内容に変わった")
        } else if (held && notGuidance && p.pkg == pkg) {
            clearSoon(nowMs, "${p.app}が案内中でない通知を出した")
        }
    }

    /**
     * 案内を読んでいる通知が消えた。
     *  - 車（Android Auto）につながっているとき・Android Auto 用の案内の通知だったとき: 案内は続いているとみなして出し続ける
     *  - スマホだけで案内しているとき: 少し待って、新しい案内が来なければナビが終わったとみなす
     */
    fun onRemoved(removedKey: String, nowMs: Long, carConnected: Boolean) {
        if (!active || removedKey != key || held) return
        if (!statusOnly && (carConnected || transient)) hold(nowMs, "案内の通知が消えた")
        else clearSoon(nowMs, "案内の通知が消えた")
    }

    /** このアプリが車の画面の前に出た（切り替えた直後に届く案内を見分ける） */
    fun onFront(nowMs: Long) {
        frontAtMs = nowMs
    }

    /** ナビのアプリの音声の案内が流れた（案内が進んだはず。通知が届くのを少し待つ） */
    fun onPrompt(nowMs: Long) {
        if (active && !statusOnly && promptAtMs == 0L && nowMs - readAtMs > PROMPT_WAIT_MS) promptAtMs = nowMs
    }

    private fun hold(nowMs: Long, why: String) {
        clearAtMs = 0L
        if (held) return
        held = true
        carLostAtMs = 0L
        log("案内を出し続けます: $why")
    }

    private fun clearSoon(nowMs: Long, why: String) {
        if (clearAtMs != 0L) return
        clearAtMs = nowMs + CLEAR_AFTER_MS
        log("${CLEAR_AFTER_MS / 1000} 秒後に案内を消す予定: $why")
    }

    fun clear(why: String?) {
        if (active && why != null) log("案内を消しました: $why")
        active = false
        statusOnly = false
        held = false
        clearAtMs = 0L
        text = null
        stepM = null
        traveledM = 0.0
        etaWallMs = 0L
        key = null
        atPoint = false
        staleNoted = false
        ended = false
        promptAtMs = 0L
        headings.clear()
    }

    /** 車とのつながりが新しくできた: 通知が届くかどうかの見立てを最初に戻す */
    fun onCarConnected() {
        trusted = true
        missedCount = 0
        updateCount = 0
    }

    // ------------------------------------------------------------------ 1 秒ごとの更新

    /**
     * @param speedMs 車の速さ [m/s]（分からなければ 0）
     * @param headingDeg 車の向き [度]（分からなければ null）
     * @param onHighway 高速道路を走行中
     */
    fun onTick(nowMs: Long, wallMs: Long, speedMs: Double, headingDeg: Double?, onHighway: Boolean, carConnected: Boolean) {
        val leftHighway = wasOnHighway && !onHighway
        wasOnHighway = onHighway
        if (!active) return
        val dt = ((nowMs - lastTickMs) / 1000.0).coerceIn(0.0, 5.0)
        lastTickMs = nowMs
        if (speedMs > 0.3) traveledM += speedMs * dt
        if (clearAtMs != 0L && nowMs >= clearAtMs) {
            clear("新しい案内が来ない")
            return
        }
        if (held) {
            val why = endOfHold(nowMs, wallMs, carConnected)
            if (why != null) {
                clear(why)
                return
            }
        }
        if (statusOnly) return
        // 目的地の案内のまま、その地点を過ぎた: ナビは終わった（道なりの表示にしない）
        if (followMode(nowMs) && destinationStep()) {
            clear("目的地を過ぎた")
            return
        }
        if (promptAtMs != 0L && nowMs - promptAtMs > PROMPT_WAIT_MS) {
            promptAtMs = 0L
            if (followMode(nowMs)) missed("音声の案内が流れた")
        }
        if (leftHighway && followMode(nowMs)) missed("高速道路を降りた")
        if (watchTurn(nowMs, speedMs, headingDeg)) {
            // 距離の無い案内（「東に進む」など）は、曲がったところまで
            if (stepM == null && !atPoint && (held || transient)) ended = true
            if (followMode(nowMs)) missed("曲がった")
        }
        if (followMode(nowMs) && !staleNoted) {
            staleNoted = true
            log("案内地点を過ぎました（次の案内の通知が来るまで、つなぎの表示を出します）")
        }
    }

    /** 案内が進んだはずなのに、新しい案内の通知が届いていない */
    private fun missed(why: String) {
        missedCount++
        trusted = false
        log("$why のに、新しい案内の通知が届いていません（$missedCount 回目）")
    }

    /**
     * 交差点などで曲がったか（[TURN_WINDOW_M] の間に向きが [TURN_DEG] 以上変わった）。
     * 距離の分かっている案内の途中は見ない（曲がりくねった道で、案内を捨てないように）
     */
    private fun watchTurn(nowMs: Long, speedMs: Double, headingDeg: Double?): Boolean {
        if (stepM != null && !stale()) {
            headings.clear()
            return false
        }
        if (headingDeg == null || headingDeg.isNaN() || speedMs < TURN_MIN_MS) return false
        while (headings.isNotEmpty() && traveledM - headings.first()[0] > TURN_WINDOW_M) headings.removeFirst()
        val turned = headings.any { abs(angle(it[1], headingDeg)) >= TURN_DEG }
        if (turned) headings.clear()
        headings.addLast(doubleArrayOf(traveledM, headingDeg))
        return turned
    }

    /** 出し続けるのをやめる理由（続けるなら null） */
    private fun endOfHold(nowMs: Long, wallMs: Long, carConnected: Boolean): String? {
        if (carConnected) carLostAtMs = 0L
        else if (carLostAtMs == 0L) carLostAtMs = nowMs
        val r = remainingM()
        return when {
            etaWallMs > 0L && wallMs > etaWallMs + HOLD_AFTER_ETA_MS -> "到着予定時刻を過ぎた"
            etaWallMs == 0L && nowMs - readAtMs > HOLD_MAX_MS -> "新しい案内が長く来ない"
            destinationStep() && ((r != null && r < -100.0) || (atPoint && traveledM > 100.0)) -> "目的地を過ぎた"
            carLostAtMs != 0L && nowMs - carLostAtMs > HOLD_AFTER_CAR_MS -> "車とのつながりが切れた"
            else -> null
        }
    }

    // ------------------------------------------------------------------ 表示

    /** 案内地点までの残りの距離 [m]（分からなければ null） */
    fun remainingM(): Double? = stepM?.let { it - traveledM }

    /** 案内が古くなった（案内地点を過ぎた・「0 m」の曲がる案内から離れた・距離の無い案内のまま長く走った・曲がった） */
    private fun stale(): Boolean {
        if (ended) return true
        val r = remainingM()
        return when {
            r != null -> r < -PASSED_M
            atPoint -> traveledM > PASSED_M
            else -> traveledM > NO_DIST_STALE_M
        }
    }

    /**
     * つなぎの表示にするか: 案内が古くなり、新しい案内の通知が来ていない。
     * スマホで案内しているときの「実行中」の通知は数秒ごとに出し直されるので、更新が [SILENT_MS] 止まったときだけ
     */
    fun followMode(nowMs: Long): Boolean =
        active && !statusOnly && stale() && (held || transient || nowMs - readAtMs > SILENT_MS)

    private fun destinationStep(): Boolean = text?.let { it.contains("目的地") || it.contains("到着") } == true

    /** 到着予定時刻の表示（「20:56 着」。分からなければ null） */
    fun etaText(): String? {
        if (etaWallMs <= 0L) return null
        val c = Calendar.getInstance(zone)
        c.timeInMillis = etaWallMs
        return String.format(java.util.Locale.US, "%d:%02d 着", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
    }

    /** いま帯に出すもの（案内が無ければ null）。[s] はエンジンの新しい状態（無ければ null） */
    fun banner(s: HighwaySnapshot?, nowMs: Long): Banner? {
        val t = text
        if (!active || t == null) return null
        if (statusOnly) return Banner(t, null, null, useIcon = false, waiting = false, following = false, app = app)
        if (!followMode(nowMs)) {
            return Banner(t, remainingM()?.let { round10(it) }, null, useIcon = true, waiting = false, following = false, app = app)
        }
        val b = NavFollow.banner(s, etaText(), trusted, app)
        return Banner(b.text, b.distanceM?.let { round10(it) }, b.sub, useIcon = false, waiting = !trusted, following = true, app = app)
    }

    /** 通知の「20:56 着」を時刻にする（日付をまたぐときは翌日） */
    private fun setEta(p: Post, wallMs: Long) {
        val hm = NavText.etaOf(p.pieces) ?: return
        val c = Calendar.getInstance(zone)
        c.timeInMillis = wallMs
        c.set(Calendar.HOUR_OF_DAY, hm[0])
        c.set(Calendar.MINUTE, hm[1])
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        var t = c.timeInMillis
        if (t < wallMs - 3 * 3600_000L) t += 24 * 3600_000L
        etaWallMs = t
    }

    companion object {
        /** 距離だけで、案内の文が無いとき（曲がる方向は矢印の画像で出る） */
        const val STEP_TEXT = "次の案内"

        /** 案内中だった通知が案内でなくなってから、消すまでの時間（経路を探し直している間などに、出たり消えたりしないように） */
        const val CLEAR_AFTER_MS = 6000L
        /** 距離だけの更新が、いまの案内の続きとみなせる残りの距離とのずれ [m] */
        const val SAME_STEP_M = 80.0
        /** 案内地点をこれだけ過ぎたら、その案内は古い [m] */
        const val PASSED_M = 150.0
        /** 距離の無い案内（「東に進む」など）のまま、これだけ走ったら古い [m] */
        const val NO_DIST_STALE_M = 800.0
        /** これより短い距離は「距離なし」とみなす（Android Auto の案内の「0 m」など）[m] */
        const val MIN_DIST_M = 5.0
        /** 「実行中」の案内の通知の更新が、これだけ止まっていて案内地点を過ぎたら、古いとみなす */
        const val SILENT_MS = 20_000L
        /** 到着予定時刻が分からないとき、新しい案内が来ないまま出し続ける上限 */
        const val HOLD_MAX_MS = 45 * 60_000L
        /** 到着予定時刻からこれだけ過ぎたら、出し続けるのをやめる */
        const val HOLD_AFTER_ETA_MS = 10 * 60_000L
        /** 車とのつながりが切れてから、出し続けるのをやめるまで */
        const val HOLD_AFTER_CAR_MS = 60_000L
        /** 案内中のアプリの通知がこの時間内に更新されていれば、ほかのアプリの案内には切り替えない */
        const val KEEP_ACTIVE_MS = 15_000L
        /** 車の画面をこのアプリに切り替えてから、これまでに届いた案内は「切り替えたときの案内」とみなす */
        const val FRONT_MS = 15_000L
        /** 音声の案内が流れてから、通知が届くのを待つ時間 */
        const val PROMPT_WAIT_MS = 4000L
        /** いまの案内より前に出された通知とみなすのは、出てからこれだけたったもの（端末の時計が直されたときのため） */
        const val OLD_POST_MS = 10_000L
        /** 曲がったとみなす向きの変化 [度] と、その間に走った距離の上限 [m]（道のカーブと区別するため、短い間だけを見る） */
        const val TURN_DEG = 65.0
        const val TURN_WINDOW_M = 60.0
        /** これより遅いときの向きは使わない [m/s]（GPS の向きが当てにならない） */
        const val TURN_MIN_MS = 3.0

        private fun angle(a: Double, b: Double): Double {
            var d = (b - a) % 360.0
            if (d > 180.0) d -= 360.0
            if (d < -180.0) d += 360.0
            return d
        }

        /** 残りの距離は 10m 単位（細かく変えて描き直しが増えないように） */
        fun round10(m: Double): Double = Math.round(m.coerceAtLeast(0.0) / 10.0) * 10.0

        /** 高速道路を走行中か（エンジンの新しい状態から） */
        fun onHighway(s: HighwaySnapshot?): Boolean = s != null && s.status == EngineStatus.ON_HIGHWAY
    }
}
