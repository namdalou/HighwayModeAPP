package com.example.highwaymode.core

import com.example.highwaymode.core.route.NavSession
import com.example.highwaymode.core.route.NavText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * カーナビの通知から、帯に出す案内を決める（v2.29。利用者の報告: 「○○km 直進」「○○:○○ 着」を出している間に
 * Google マップの案内が進んでも、帯が変わらない）。通知の文字は、利用者の実機の記録（2026-12-01）に合わせてある
 */
class NavSessionTest {

    private val zone = TimeZone.getTimeZone("Asia/Tokyo")
    private val maps = "com.google.android.apps.maps"

    /** 20:45 から始める */
    private val wall0: Long = Calendar.getInstance(zone).apply {
        set(2026, Calendar.DECEMBER, 1, 20, 45, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private inner class Drive(var car: Boolean = true) {
        val events = ArrayList<String>()
        val s = NavSession(zone) { events += it }
        var now = 1_000_000L
        val wall get() = wall0 + (now - 1_000_000L)
        var heading: Double? = 90.0
        var highway = false

        fun post(vararg pieces: Pair<String, String>, key: String = "maps|1", pkg: String = maps, app: String = "Google マップ",
                 ongoing: Boolean = true, nav: Boolean = true, auto: Boolean = false, known: Boolean = true, posted: Long = wall) =
            s.onPost(NavSession.Post(key, pkg, app, ongoing, nav, auto, known, pieces.toList(), posted), now, wall, car)

        /** Android Auto で切り替えたときに出る形（実機の記録） */
        fun auto(title: String, distance: String?, eta: String = "20:56") = if (distance != null) {
            post("title" to title, "subText" to "$eta 着", "car:text" to distance, "car:sub_text" to "到着時刻: $eta", ongoing = false)
        } else post("title" to title, "subText" to "$eta 着", "car:sub_text" to "到着時刻: $eta", ongoing = false)

        fun gone(key: String = "maps|1") = s.onRemoved(key, now, car)

        fun wait(sec: Int, kmh: Double = 0.0) = repeat(sec) {
            now += 1000L
            s.onTick(now, wall, kmh / 3.6, heading, highway, car)
        }

        /** 速さ kmh で m だけ走る */
        fun run(m: Double, kmh: Double = 50.0) = wait((m / (kmh / 3.6)).toInt() + 1, kmh)

        /** 交差点を曲がる（約 5 秒） */
        fun turn(by: Double, kmh: Double = 18.0) = repeat(5) {
            heading = ((heading ?: 0.0) + by / 5 + 360.0) % 360.0
            wait(1, kmh)
        }

        val banner get() = s.banner(null, now)
        val text get() = banner?.text
    }

    @Test
    fun newGuidanceReplacesTheFollowBanner() {
        val d = Drive()
        assertEquals(NavSession.Kind.GUIDANCE, d.auto("東に進む", "0 m").kind)
        assertEquals("東に進む", d.text)
        assertNull("0 m は距離なし", d.banner!!.distanceM)
        d.wait(6, 30.0)
        d.gone()
        assertTrue("車につながっている間は出し続ける", d.s.held)
        assertEquals("東に進む", d.text)
        d.run(900.0)
        // 案内地点を過ぎて、次の通知がまだ来ない
        assertEquals("道なりに進む・20:56 着", d.text)
        assertTrue(d.banner!!.following)
        assertNull("古い案内で経路を合わせ続けない", d.s.engineText)
        // Google マップの案内が進んだ通知 → すぐ替わる
        d.auto("国道257号 を右折", "300 m", eta = "20:57")
        assertEquals("国道257号 を右折", d.text)
        assertEquals(300.0, d.banner!!.distanceM!!, 0.1)
        assertEquals("国道257号 を右折", d.s.engineText)
        assertEquals("20:57 着", d.s.etaText())
        d.gone()
        d.run(100.0, 36.0)
        assertEquals("残りの距離は、走った分だけ減る", 190.0, d.banner!!.distanceM!!, 15.0)
    }

    @Test
    fun wordsUnknownToTheAppStillReplaceTheOldGuidance() {
        val d = Drive()
        d.auto("東に進む", "0 m")
        d.gone()
        d.run(900.0)
        assertEquals("道なりに進む・20:56 着", d.text)
        // 道路の名前だけ（曲がる方向の言葉も距離も無い）。v2.28 までは「案内ではない」とみなし、前の表示のままだった
        assertFalse(NavText.parse(listOf("title" to "国道257号"))!!.guidance)
        val v = d.auto("国道257号", null)
        assertEquals(v.reason, NavSession.Kind.GUIDANCE, v.kind)
        assertEquals("国道257号", d.text)
        // 出ている通知の中身が変わったとき（消えずに更新）も同じ
        d.auto("雄踏街道", null)
        assertEquals("雄踏街道", d.text)
        // 距離だけ（曲がる方向は矢印の画像）
        d.post("title" to "150 m", "subText" to "20:56 着", ongoing = false)
        assertEquals(NavSession.STEP_TEXT, d.text)
        assertEquals(150.0, d.banner!!.distanceM!!, 0.1)
        // 距離だけの更新が、いまの案内の続きなら、文はそのまま。増えたら次の案内
        d.post("title" to "600 m", "text" to "雄踏街道 を左折")
        d.wait(2, 36.0)
        d.post("title" to "570 m")
        assertEquals("雄踏街道 を左折", d.text)
        assertEquals(570.0, d.banner!!.distanceM!!, 0.1)
        d.post("title" to "1.4 km")
        assertEquals(NavSession.STEP_TEXT, d.text)
    }

    @Test
    fun arrivalTimeOnlyUpdateKeepsTheStep() {
        val d = Drive()
        d.auto("国道257号 を右折", "2.0 km")
        d.gone()
        d.run(500.0)
        assertEquals(NavSession.Kind.PARTIAL, d.post("title" to "21:03 着", ongoing = false).kind)
        assertEquals("国道257号 を右折", d.text)
        assertEquals("21:03 着", d.s.etaText())
        assertEquals("距離は数え直さない", 1500.0, d.banner!!.distanceM!!, 30.0)
    }

    @Test
    fun turningWithoutANotificationIsNotCalledStraight() {
        val d = Drive()
        d.s.onFront(d.now)
        d.auto("東に進む", "0 m")
        d.wait(8, 30.0)
        d.gone()
        d.run(1000.0)
        assertEquals("道なりに進む・20:56 着", d.text)
        assertTrue(d.s.trusted)
        // 交差点を曲がった（案内は進んだはず）のに、通知が来ない
        d.turn(90.0)
        d.run(100.0)
        assertFalse(d.s.trusted)
        assertEquals("次の案内を待っています", d.text)
        assertEquals("20:56 着・Google マップを開くと更新", d.banner!!.sub)
        assertTrue(d.banner!!.waiting)
        // 切り替えて戻ると届く（切り替えたときの案内なので、見立ては変えない）
        d.s.onFront(d.now)
        d.wait(1)
        d.auto("浜松環状線 を直進", "1.2 km")
        assertEquals("浜松環状線 を直進", d.text)
        d.gone()
        d.run(1500.0)
        assertEquals("次の案内を待っています", d.text)
        // 切り替えていないのに届いた → 案内が進めば届く端末とみなす
        d.auto("左折", "200 m")
        assertTrue(d.s.trusted)
        d.gone()
        d.run(500.0)
        assertEquals("道なりに進む・20:56 着", d.text)
    }

    @Test
    fun headingStepEndsAtTheFirstTurn() {
        // 「東に進む」は、どこまで進むか通知に無い。曲がったら終わり（800m 走るのを待たない）
        val d = Drive()
        d.auto("東に進む", "0 m")
        d.gone()
        d.run(200.0)
        assertEquals("東に進む", d.text)
        d.turn(-90.0)
        assertFalse("東に進む のままにしない", d.text == "東に進む")
        // 距離の分かっている案内の途中では、曲がりくねった道で案内を捨てない
        val e = Drive()
        e.auto("天竜川 を渡る", "5.0 km")
        e.gone()
        e.run(500.0)
        e.turn(80.0)
        e.turn(-80.0)
        assertEquals("天竜川 を渡る", e.text)
        assertTrue(e.s.trusted)
    }

    @Test
    fun voicePromptWithoutANotification() {
        val d = Drive()
        d.auto("右折", "100 m")
        d.gone()
        d.run(600.0)
        assertEquals("道なりに進む・20:56 着", d.text)
        // 音声の案内が流れて、少したっても通知が来ない
        d.s.onPrompt(d.now)
        d.wait(3, 40.0)
        assertTrue("少し待つ", d.s.trusted)
        d.wait(3, 40.0)
        assertFalse(d.s.trusted)
        assertEquals(1, d.s.missedCount)
        // 音声と一緒に通知が来たときは、届いている
        val e = Drive()
        e.auto("右折", "100 m")
        e.gone()
        e.run(600.0)
        e.s.onPrompt(e.now)
        e.wait(2, 40.0)
        e.auto("左折", "700 m")
        e.wait(10, 40.0)
        assertTrue(e.s.trusted)
        assertEquals("左折", e.text)
        // 案内地点までの途中の音声（「1 キロ先…」など）では疑わない
        e.s.onPrompt(e.now)
        e.wait(10, 40.0)
        assertTrue(e.s.trusted)
    }

    @Test
    fun trafficAlertsAreNotGuidance() {
        val d = Drive()
        d.auto("国道257号 を右折", "2.0 km")
        // Google マップの、案内とは別の通知（番号 1532 など）
        val v = d.post("title" to "1 km 先で渋滞", "text" to "5 分の遅れ", key = "maps|1532", ongoing = false)
        assertEquals(v.reason, NavSession.Kind.IGNORED, v.kind)
        assertEquals("国道257号 を右折", d.text)
        assertTrue(NavText.isAlert("この先 3 km 速度取締り"))
        assertFalse("渋滞を避けて曲がる案内は案内", NavText.isAlert("渋滞を避けて 右折"))
        // 案内の通知そのものに渋滞の情報が添えられているときは案内
        assertEquals(NavSession.Kind.GUIDANCE, d.post("title" to "1.8 km", "text" to "国道257号", "subText" to "渋滞中 20:58 着").kind)
        // お知らせだけでは、ナビ中にならない
        val e = Drive()
        assertEquals(NavSession.Kind.IGNORED, e.post("title" to "この先で事故", "text" to "800 m 先", key = "maps|1532").kind)
        assertFalse(e.s.active)
    }

    @Test
    fun phoneGuidanceIsClearedWhenItEnds() {
        // スマホだけで案内（実行中の通知が数秒ごとに更新される）
        val d = Drive(car = false)
        for (i in 0 until 60) {
            d.post("title" to "東に進む", "subText" to "20:55 着")
            d.wait(3, 60.0)
        }
        assertEquals("何 km 走っても、更新されている間はそのまま", "東に進む", d.text)
        d.gone()
        d.wait(5, 40.0)
        assertTrue(d.s.active)
        d.wait(3, 40.0)
        assertFalse("終わったら消す", d.s.active)
        assertNull(d.banner)
    }

    @Test
    fun ongoingNotificationThatStopsUpdatingDoesNotStay() {
        // 「実行中」の通知は残っているのに、更新が止まった（案内地点を過ぎても同じ案内のまま）
        val d = Drive()
        d.post("title" to "300 m", "text" to "国道1号 を右折", "subText" to "20:55 着")
        d.wait(10, 40.0)
        assertEquals("国道1号 を右折", d.text)
        d.run(500.0, 40.0)
        assertEquals("道なりに進む・20:55 着", d.text)
        // 更新が再開したら、その案内
        d.post("title" to "1.0 km", "text" to "左折", "subText" to "20:55 着")
        assertEquals("左折", d.text)
        assertEquals(1000.0, d.banner!!.distanceM!!, 0.1)
    }

    @Test
    fun drivingModeEndsTheHeldGuidance() {
        val d = Drive()
        d.auto("東に進む", "0 m")
        d.gone()
        d.wait(30, 40.0)
        val v = d.post("title" to "Google マップは運転モードです", "text" to "タップしてナビを開始", key = "maps|9")
        assertEquals(NavSession.Kind.IGNORED, v.kind)
        d.wait(5)
        assertTrue(d.s.active)
        d.wait(3)
        assertFalse(d.s.active)
        // すぐ案内に戻れば消さない
        val e = Drive()
        e.post("title" to "右折", "subText" to "20:55 着")
        e.post("title" to "ナビを開始します…")
        e.wait(3)
        e.post("title" to "左折", "subText" to "20:55 着")
        e.wait(10, 20.0)
        assertEquals("左折", e.text)
    }

    @Test
    fun rereadingDoesNotDisturb() {
        // いま出ている通知を自分でも読みに行く（v2.29）: 同じ通知・前から出ている通知で、案内を戻したり消したりしない
        val d = Drive()
        val old = d.wall
        d.wait(60)
        val at = d.wall
        d.post("title" to "国道257号 を右折", "car:text" to "800 m", ongoing = false)
        d.run(300.0)
        d.post("title" to "国道257号 を右折", "car:text" to "800 m", ongoing = false, posted = at)
        assertEquals("走った距離を数え直さない", 500.0, d.banner!!.distanceM!!, 25.0)
        d.gone()
        // つないだときから出たままの「運転モード」を、あとから読んだ
        d.post("title" to "Google マップは運転モードです", key = "maps|9", posted = old)
        d.wait(20)
        assertTrue("前から出ている通知で消さない", d.s.active)
        d.post("title" to "左折", "text" to "200 m", key = "maps|7", posted = old)
        assertEquals("古い案内に戻さない", "国道257号 を右折", d.text)
        // 端末の時計が直されて、新しい通知の時刻が前より小さいとき
        d.post("title" to "左折", "car:text" to "200 m", ongoing = false)
        assertEquals("左折", d.text)
    }

    @Test
    fun heldGuidanceEnds() {
        // 目的地に着いた
        val d = Drive()
        d.auto("目的地 は右側です", "200 m")
        d.gone()
        d.run(320.0)
        assertFalse(d.s.active)
        // 車とのつながりが切れて 1 分
        val e = Drive()
        e.auto("右折", "5.0 km")
        e.gone()
        e.car = false
        e.wait(55, 40.0)
        assertTrue(e.s.active)
        e.wait(10, 40.0)
        assertFalse(e.s.active)
        // 到着予定時刻を 10 分過ぎた（20:45 → 21:06）
        val f = Drive()
        f.auto("右折", "50 km")
        f.gone()
        f.wait(20 * 60, 40.0)
        assertTrue(f.s.active)
        f.wait(2 * 60, 40.0)
        assertFalse(f.s.active)
    }

    @Test
    fun otherAppsAndDestinationOnly() {
        val d = Drive()
        // 次の案内を出さないアプリ（Yahoo!カーナビ）: 目的地だけ
        val yahoo = "jp.co.yahoo.android.apps.navi"
        assertEquals(NavSession.Kind.STATUS, d.post("title" to "スズキ浜松工場", "text" to "バックグランド時の案内：ON", key = "y|1", pkg = yahoo, app = "Yahoo!カーナビ", nav = false).kind)
        assertEquals("目的地 スズキ浜松工場", d.text)
        assertNull("経路合わせには使わない", d.s.engineText)
        // 曲がる案内が来たら、そちら
        d.post("title" to "500 m", "text" to "右折", "subText" to "20:55 着")
        assertEquals("右折", d.text)
        assertEquals(NavSession.Kind.IGNORED, d.post("title" to "スズキ浜松工場", "text" to "バックグランド時の案内：ON", key = "y|1", pkg = yahoo, app = "Yahoo!カーナビ", nav = false).kind)
        assertEquals("右折", d.text)
        // 2 つのナビを同時に動かしているとき: 更新されている方のまま
        assertEquals(NavSession.Kind.IGNORED, d.post("title" to "300m先 左折", key = "c|1", pkg = "com.navitime.local.carnavitime", app = "カーナビタイム").kind)
        // 種類も情報も無い、実行中でない通知は、距離と曲がる方向の両方があるときだけ
        assertEquals(NavSession.Kind.IGNORED, Drive().post("title" to "週末のおすすめ", "text" to "1 km 先の店", ongoing = false, nav = false).kind)
        assertEquals(NavSession.Kind.IGNORED, Drive().post("title" to "国道1号", "text" to "お気に入りに追加しました", ongoing = false, nav = false).kind)
        // 知らないアプリの、案内の言葉が無い通知では始めない
        assertEquals(NavSession.Kind.IGNORED, Drive().post("title" to "国道257号", pkg = "x.y", app = "x", known = false).kind)
    }

    @Test
    fun sameGuidanceDoesNotCountAsMissed() {
        // 曲がる案内（距離あり）どおりに曲がったときは、届いていないとは言わない
        val d = Drive()
        d.auto("国道257号 を右折", "300 m")
        d.gone()
        d.run(290.0, 40.0)
        d.turn(90.0)
        d.run(300.0, 40.0)
        assertTrue(d.s.trusted)
        assertEquals("道なりに進む・20:56 着", d.text)
        assertNotNull(d.events.firstOrNull { it.contains("案内地点を過ぎました") })
    }
}
