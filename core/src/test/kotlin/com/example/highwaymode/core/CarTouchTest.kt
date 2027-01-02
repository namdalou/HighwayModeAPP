package com.example.highwaymode.core

import com.example.highwaymode.core.dual.CarButtons
import com.example.highwaymode.core.dual.CarScreenKey
import com.example.highwaymode.core.dual.DualGeometry
import com.example.highwaymode.core.dual.DualLayout
import com.example.highwaymode.core.dual.PanProbe
import com.example.highwaymode.core.dual.PanProbe.State
import com.example.highwaymode.core.dual.TapFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 車の画面（Android Auto）のタッチの受け取り方と、操作のボタンをどちらが描くか（v2.28・v2.31。DualCarScreen が使う判断） */
class CarTouchTest {

    /** 利用者の車（800×480、右に Android Auto の列。密度 1.125）の左右の端 */
    private val l = 14
    private val r = 696
    private val d = 1.125f

    @Test
    fun screenKey_tellsCarsApart() {
        val right = CarScreenKey.of(800, 480, 180, 14, 696, 452)
        val bottom = CarScreenKey.of(800, 480, 160, 0, 800, 383)
        assertEquals("800x480@180-R", right)
        assertEquals("800x480@160-B", bottom)
        assertNotEquals("同じ 800×480 でも、列の位置が違えば別の車", right, bottom)
        // 右ハンドルの車など、列が左にある
        assertEquals("1280x720@200-L", CarScreenKey.of(1280, 720, 200, 120, 1280, 720))
        // 表示範囲を知らせてこない車・小さな余白だけの車
        assertEquals("1920x720@160", CarScreenKey.of(1920, 720, 160, 0, 1920, 720))
        assertEquals("1920x720@160", CarScreenKey.of(1920, 720, 160, 12, 1908, 700))
    }

    @Test
    fun touchCar_keepsPan() {
        // タッチできる車: PAN のボタンは出ないので、左右の端は変わらない
        val p = PanProbe(d)
        assertFalse("最初は入れない", p.pan)
        assertTrue("入れて作り直す", p.start(null, l, r, 1000))
        assertEquals(State.CHECK, p.state)
        assertTrue(p.pan)
        // 右上のボタンが出た・隠れた（上端だけの変化）
        assertFalse(p.onArea(l, r, 1100))
        assertFalse(p.onTime(1000 + PanProbe.CHECK_MS - 1))
        assertEquals(State.CHECK, p.state)
        assertFalse(p.onTime(1000 + PanProbe.CHECK_MS))
        assertEquals(State.ON, p.state)
        // 決めたあとに端が変わっても（ほかのアプリのカードが出たなど）、外さない
        assertFalse(p.onArea(l, r - 90, 20_000))
        assertTrue(p.pan)
        assertEquals("端もそのまま使う", r - 90, p.right(l, r - 90))
        assertFalse(p.buttonFound)
    }

    @Test
    fun dialCar_removesPanAndHoldsTheLayout() {
        for (side in listOf("右", "左")) {
            // タッチできない車: PAN のボタンの列（約 84dp）の分だけ、片側が狭くなる
            val nl = if (side == "左") l + 94 else l
            val nr = if (side == "右") r - 94 else r
            val p = PanProbe(d)
            p.start(null, l, r, 0)
            assertTrue("$side: 外して作り直す", p.onArea(nl, nr, 50))
            assertEquals(State.BACK, p.state)
            assertFalse(p.pan)
            // 元に戻る知らせが来るまで、入れる前の端で描く（画面の並びが動いて見えないように）
            assertEquals(l, p.left(nl, nr))
            assertEquals(r, p.right(nl, nr))
            assertFalse("まだ決めない", p.buttonFound)
            // 外したら元に戻った → この画面では入れない
            assertFalse(p.onArea(l, r, 120))
            assertEquals(State.OFF, p.state)
            assertTrue(p.buttonFound)
            assertFalse(p.onTime(60_000))
            assertFalse(p.pan)
        }
    }

    @Test
    fun otherNarrowing_isNotMistakenForThePanButton() {
        // Android Auto の列が、つないだあとから出てきた（PAN を外しても戻らない）→ 入れ直す
        val p = PanProbe(d)
        p.start(null, l, 800, 0)
        assertTrue(p.onArea(l, 696, 500))
        assertFalse(p.pan)
        assertFalse(p.onArea(l, 696, 900))
        assertTrue("時間がたっても戻らない → 入れ直す", p.onTime(500 + PanProbe.CHECK_MS))
        assertEquals(State.ON, p.state)
        assertFalse(p.buttonFound)
        assertEquals("以後は、知らせてきた端をそのまま使う", 696, p.right(l, 696))
        // 両側が動いた（表示範囲が後から届いた）・大きく狭くなった（別のカードが横に並んだ）・ほんの少し → PAN のせいではない
        for ((nl, nr) in listOf(60 to 640, 0 to 400, 0 to 797)) {
            val q = PanProbe(d)
            q.start(null, 0, 800, 0)
            assertFalse("$nl〜$nr", q.onArea(nl, nr, 100))
            assertTrue(q.pan)
            assertEquals(nl, q.left(nl, nr))
        }
    }

    @Test
    fun settingAndUnknownArea() {
        // 決まっている（開発者向け設定・前に確かめた車）: 確かめずに従う
        val on = PanProbe(d)
        assertTrue(on.start(true, l, r, 0))
        assertEquals(State.ON, on.state)
        val off = PanProbe(d)
        assertFalse(off.start(false, l, r, 0))
        assertEquals(State.OFF, off.state)
        assertFalse("自分で決めた「入れない」は、ボタンが出たからではない", off.buttonFound)
        // 表示範囲を知らせてこない車: 比べられないので、入れたままにする
        val none = PanProbe(d)
        assertTrue(none.start(null, 0, 0, 0))
        assertEquals(State.ON, none.state)
        // 設定を変えた → 最初から
        on.reset()
        assertEquals(State.WAIT, on.state)
        assertFalse(on.pan)
    }

    @Test
    fun quickTaps_countTheSameHoweverTheyArrive() {
        // すばやく 2 回押した: どの届き方でも「1 回目・2 回目」と数える
        val scaleOnly = TapFilter(d)
        assertEquals("拡大だけが届く車（1 回目を知らせない）", 2, scaleOnly.onScale(480f, 420f, 2f, 1000))
        val clickThenScale = TapFilter(d)
        assertFalse("1 回目", clickThenScale.onClick(480f, 420f, 1000))
        assertEquals("1 回目のタップも届く車", 1, clickThenScale.onScale(482f, 421f, 2f, 1200))
        val clicks = TapFilter(d)
        assertFalse("1 回目", clicks.onClick(480f, 420f, 1000))
        assertTrue("2 回とも、ふつうのタップで届く車", clicks.onClick(478f, 423f, 1200))
        assertTrue("3 回目も続き", clicks.onClick(481f, 420f, 1450))
        // 離れた所・時間がたってからなら、別の操作の 1 回目
        assertFalse(clicks.onClick(660f, 420f, 1600))
        assertFalse(clicks.onClick(660f, 420f, 1600 + TapFilter.REPEAT_MS))
        assertEquals(2, clicks.onScale(480f, 420f, 2f, 9000))
        // 2 本指の拡大・縮小（少しずつ）・位置の分からないもの（拡大のボタン・ダイヤル）は、タップではない
        assertEquals(0, clicks.onScale(480f, 420f, 1.04f, 30_000))
        assertEquals(0, clicks.onScale(480f, 420f, 0.5f, 31_000))
        assertEquals(0, clicks.onScale(-1f, -1f, 2f, 32_000))
    }

    @Test
    fun tapsInTheMargin_goToTheNearestPart() {
        // 利用者の車: アプリの絵は 14〜696 × 0〜452。画面の下の端（452〜480）を触っても、すぐ上のボタンの段に入る
        val f = DualGeometry.car(800f, 480f, 14f, 696f, 0f, DualLayout.SPLIT, true, d, bottom = 452f)
        val bar = f.bar!!
        assertTrue(bar.contains(f.snapX(690f), f.snapY(478f)))
        assertTrue(bar.contains(f.snapX(705f), f.snapY(430f)))
        assertTrue("左の余白は音楽側", f.music!!.contains(f.snapX(3f), f.snapY(200f)))
        // 絵の中は、触った場所のまま
        for ((x, y) in listOf(14f to 0f, 300f to 200f, 500f to 420f, 694f to 450f)) {
            assertEquals(x, f.snapX(x), 0f)
            assertEquals(y, f.snapY(y), 0f)
        }
        // 上下の 2 画面・音楽だけ・ハイウェイだけでも、下の端はボタンの段
        for (g in listOf(
            DualGeometry.car(720f, 1280f, 0f, 720f, 0f, DualLayout.SPLIT, true, 1.5f, bottom = 1240f),
            DualGeometry.car(800f, 480f, 14f, 696f, 0f, DualLayout.MUSIC, true, d, bottom = 452f),
            DualGeometry.car(800f, 480f, 14f, 696f, 0f, DualLayout.HIGHWAY, true, d, bottom = 452f)
        )) assertTrue(g.bar!!.contains(g.snapX(600f), g.snapY(1279f)))
    }

    // ================================================================== 画面にさわっても届かない車（v2.31）

    @Test
    fun hostButtons_untilATapArrives() {
        // 自動: タップが一度も届いていない画面は、Android Auto のボタンで操作する
        assertTrue(CarButtons.useHost(CarButtons.AUTO, touchSeen = false))
        assertFalse(CarButtons.useHost(CarButtons.AUTO, touchSeen = true))
        // 設定で決めたときは、届いたかどうかによらない
        for (seen in listOf(false, true)) {
            assertTrue(CarButtons.useHost(CarButtons.HOST, seen))
            assertFalse(CarButtons.useHost(CarButtons.SCREEN, seen))
        }
        // 保存した番号と、設定画面の名前の並び
        assertEquals(listOf(0, 1, 2), listOf(CarButtons.AUTO, CarButtons.HOST, CarButtons.SCREEN))
        assertEquals(3, CarButtons.LABELS.size)
        // 右上に並べるのは、いまの画面を除いた 2 つ（並ぶ順は変えない）
        assertEquals(listOf(DualLayout.SPLIT, DualLayout.HIGHWAY), CarButtons.targets(DualLayout.MUSIC))
        assertEquals(listOf(DualLayout.MUSIC, DualLayout.HIGHWAY), CarButtons.targets(DualLayout.SPLIT))
        assertEquals(listOf(DualLayout.MUSIC, DualLayout.SPLIT), CarButtons.targets(DualLayout.HIGHWAY))
    }

    @Test
    fun guessTouch_beforeTheScreenIsKnown() {
        val deaf = "710x480@180"
        val front = "800x480@160-B"
        val seen = setOf(front, "1280x720@200")
        val size = CarScreenKey.size(800, 480, 160)
        // 最後に使った画面と同じ大きさ: その画面の記録のとおり
        assertTrue(CarButtons.guessTouch(size, front, seen))
        assertFalse(CarButtons.guessTouch("710x480@180", deaf, seen))
        // 別の車に乗り換えた: 同じ大きさの画面で、届いたことがあるか
        assertTrue(CarButtons.guessTouch(size, deaf, seen))
        assertFalse(CarButtons.guessTouch("710x480@180", front, seen))
        // 同じ 800×480 でも、最後に使った方（右に列のある、届かない車）を優先する
        assertFalse(CarButtons.guessTouch(size, "800x480@160-R", seen))
        // 入れたばかり（記録なし）
        assertFalse(CarButtons.guessTouch(size, "", emptySet()))
        // 大きさの部分が途中まで同じだけの名前と取り違えない
        assertFalse(CarScreenKey.sameSize("1280x720@2000-L", "1280x720@200"))
        assertTrue(CarScreenKey.sameSize("1280x720@200-L", "1280x720@200"))
    }

    @Test
    fun ownButtonsOnTheEdge_doNotMoveThePicture() {
        // 右端にメニューなどを入れると、その列（約 80dp）の分だけ、知らせてくる表示範囲が狭くなる
        val p = PanProbe(d)
        assertEquals("決める前は、知らせてきた端のまま", r - 90, p.right(l, r - 90, icons = true))
        assertEquals(0, p.side(l, r - 90))
        p.start(true, l, r, 0)
        for (col in listOf(70, 90, 200)) {
            assertEquals("$col: 描くのは入れる前の端", r, p.right(l, r - col, icons = true))
            assertEquals(l, p.left(l, r - col, icons = true))
            assertEquals("$col: 列の幅", col, p.side(l, r - col))
        }
        // 左端に出る車
        assertEquals(l, p.left(l + 90, r, icons = true))
        assertEquals(-90, p.side(l + 90, r))
        // ボタンが隠れた・右端にボタンを入れていないとき・別の理由で大きく狭くなったとき（カードが横に並んだなど）は、知らせてきた端のまま
        assertEquals(0, p.side(l, r))
        assertEquals(r - 90, p.right(l, r - 90))
        assertEquals(r - 300, p.right(l, r - 300, icons = true))
        assertEquals(0, p.side(l, r - 300))
        // 車の画面の見分けも、右端の自分のボタンで変わらない
        assertEquals("710x480@180", CarScreenKey.of(710, 480, 180, p.left(l, r - 90, true), p.right(l, r - 90, true), 452))
        assertNotEquals("710x480@180", CarScreenKey.of(710, 480, 180, l, r - 90, 452))
    }
}
