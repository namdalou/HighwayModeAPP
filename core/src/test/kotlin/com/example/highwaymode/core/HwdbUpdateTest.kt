package com.example.highwaymode.core

import com.example.highwaymode.core.hwdb.DatasetBuilder
import com.example.highwaymode.core.hwdb.HwdbDiff
import com.example.highwaymode.core.hwdb.HwdbDownloader
import com.example.highwaymode.core.hwdb.HwdbFile
import com.example.highwaymode.core.hwdb.HwdbManifest
import com.example.highwaymode.core.hwdb.HwdbPatch
import com.example.highwaymode.core.osm.OsmArea
import com.example.highwaymode.core.osm.OsmNode
import com.example.highwaymode.core.osm.OsmPoi
import com.example.highwaymode.core.osm.OsmTileData
import com.example.highwaymode.core.osm.OsmWay
import com.example.highwaymode.core.osm.TileId
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files

/**
 * 地図データの更新（v2.25）: 公開中のデータとの比べ方（[HwdbDiff]）・変わったところだけの配布（[HwdbPatch]）・
 * 目録の差分ファイルと、差分を使ったダウンロード（[HwdbDownloader]）。
 */
class HwdbUpdateTest {

    private val net = TestNetwork().build()

    private fun tmpDir(): File = Files.createTempDirectory("hwdb-upd").toFile().also { it.deleteOnExit() }

    /** テスト道路網のタイル（全国版として書く） */
    private fun tiles(data: OsmTileData = net.tileData()): Map<TileId, OsmTileData> {
        val b = DatasetBuilder()
        b.add(data)
        return b.splitTiles(null)
    }

    private fun write(dir: File, name: String, version: String, tiles: Map<TileId, OsmTileData>, osmTime: String? = null): File {
        val f = File(dir, name)
        val meta = linkedMapOf(HwdbFile.META_DATA_VERSION to version, HwdbFile.META_COVERAGE to "all")
        if (osmTime != null) meta[HwdbDiff.META_OSM_TIME] = osmTime
        HwdbFile.write(f, meta, tiles)
        return f
    }

    /** 中身は同じで、並び順・タグの順だけ違うタイル */
    private fun shuffled(t: Map<TileId, OsmTileData>): Map<TileId, OsmTileData> {
        fun <K, V> rev(m: Map<K, V>): Map<K, V> = LinkedHashMap<K, V>().also { r -> m.entries.reversed().forEach { r[it.key] = it.value } }
        val out = LinkedHashMap<TileId, OsmTileData>()
        for ((k, d) in t.entries.reversed()) {
            out[k] = OsmTileData(
                d.roads.reversed().map { OsmWay(it.id, it.nodeIds, it.lat, it.lon, rev(it.tags)) },
                d.junctions.reversed().map { OsmNode(it.id, it.lat, it.lon, rev(it.tags)) },
                d.tollBooths.reversed(),
                d.restAreas.reversed().map { OsmArea(it.key, it.id, it.centerLat, it.centerLon, it.rings, rev(it.tags)) },
                d.pois.reversed().map { OsmPoi(it.key, it.lat, it.lon, rev(it.tags)) },
                d.cameras.reversed()
            )
        }
        return out
    }

    /** 道路網を少し変えたもの: IC の名前を変える・IC を 1 つ足す・SA の区域を 1 つ消す */
    private fun edited(): OsmTileData {
        val d = net.tileData()
        val j = d.junctions.map { n -> if (n.tags["name"] == "テスト北IC") OsmNode(n.id, n.lat, n.lon, n.tags + ("name" to "テスト北スマートIC")) else n }
        val w = d.roads.first { it.nodeIds.size > 40 }
        val k = w.nodeIds.size / 2
        val added = OsmNode(w.nodeIds[k], w.lat[k], w.lon[k], mapOf("highway" to "motorway_junction", "name" to "新設IC"))
        val areas = d.restAreas.filter { it.key != "w9002" }
        return OsmTileData(d.roads, j + added, d.tollBooths, areas, d.pois, d.cameras)
    }

    @Test
    fun sameContentInDifferentOrderIsIdentical() {
        val dir = tmpDir()
        val t = tiles()
        val a = write(dir, "a.hwdb", "20261207-0929", t)
        val b = write(dir, "b.hwdb", "20261214-0317", shuffled(t))
        HwdbFile.open(a).use { x ->
            HwdbFile.open(b).use { y ->
                assertTrue("並びが違うので、バイト列の違うタイルがある", x.tiles.any { x.entry(it)?.crc != y.entry(it)?.crc })
                val r = HwdbDiff.compare(x, y)
                r.report().forEach { println(it) }
                assertTrue(r.identical)
                assertEquals("変更なし", r.shortSummary())
                assertEquals("", r.notice())
                assertTrue(r.dropWarnings().isEmpty())
                // 中身が同じなら、書き直したファイルは前の版のタイルをそのまま使う → 差分は先頭だけ
                val out = File(dir, "rebased.hwdb")
                val rb = HwdbPatch.rebase(x, y, out)
                assertEquals(0, rb.newTiles)
                assertTrue(rb.reused > 0)
                HwdbFile.open(out).use { z ->
                    assertEquals("20261214-0317", z.dataVersion)
                    assertTrue(HwdbDiff.compare(y, z).identical)
                    for (tile in z.tiles) assertEquals(x.entry(tile)?.crc, z.entry(tile)?.crc)
                }
                val p = File(dir, "p.hwdp")
                val info = HwdbPatch.create(x, HwdbManifest.sha256(a), out, p)
                assertEquals(0, info.tiles)
                assertTrue("差分は先頭（目録）だけ: ${p.length()} / ${out.length()}", p.length() < out.length() / 3)
            }
        }
    }

    @Test
    fun changesAreFoundAndPatchRebuildsTheNewVersion() {
        val dir = tmpDir()
        val oldF = write(dir, "old.hwdb", "20261207-0929", tiles(), "2026-12-06T20:00:00Z")
        val built = write(dir, "built.hwdb", "20261214-0317", shuffled(tiles(edited())), "2026-12-13T20:00:00Z")
        HwdbFile.open(oldF).use { old ->
            HwdbFile.open(built).use { nb ->
                val r = HwdbDiff.compare(old, nb)
                r.report().forEach { println(it) }
                println(r.notice())
                assertFalse(r.identical)
                assertFalse(r.sourceOlder)
                val ch = r.changes[HwdbDiff.Kind.JUNCTION]!!
                assertEquals(1, ch.added)
                assertEquals("テスト北IC は上下線の 2 か所", 2, ch.modified)
                assertEquals(1, r.changes[HwdbDiff.Kind.REST_AREA]!!.removed)
                assertEquals(0, r.changes[HwdbDiff.Kind.ROAD]!!.total)
                assertTrue(r.changedTiles.isNotEmpty())
                assertTrue(r.changedTiles.size < old.tileCount)
                val notice = r.notice()
                assertTrue(notice, notice.contains("新設IC"))
                assertTrue(notice, notice.contains("テスト北IC → テスト北スマートIC"))
                assertTrue(notice, notice.contains("テストSA（上り線）"))
                assertTrue(notice, notice.startsWith("変わった地方: "))
                assertTrue(r.shortSummary(), r.shortSummary().contains("出口・分岐（IC・JCT） 3"))
                // 上下線の同じ名前は 1 つにまとめて出す
                assertEquals(1, Regex("テスト北IC → テスト北スマートIC").findAll(notice).count())

                // 公開するファイル: 変わっていないタイルは前の版のバイト列
                val pub = File(dir, "japan-highways.hwdb")
                val rb = HwdbPatch.rebase(old, nb, pub)
                assertEquals(r.changedTiles.count { nb.entry(it)?.compLen ?: 0 > 0 }, rb.newTiles)
                HwdbFile.open(pub).use { z -> assertTrue(HwdbDiff.compare(nb, z).identical) }

                // 前の版 → 公開するファイルの差分
                val p = File(dir, "japan-highways-from-20261207-0929.hwdp")
                val info = HwdbPatch.create(old, HwdbManifest.sha256(oldF), pub, p)
                assertEquals(rb.newTiles, info.tiles)
                assertEquals("20261207-0929", info.fromVersion)
                assertEquals("20261214-0317", info.toVersion)
                val ri = HwdbPatch.readInfo(p)
                assertEquals(info.toSha256, ri.toSha256)
                assertEquals(info.tiles, ri.tiles)
                assertTrue(p.length() < pub.length())

                // 端末で組み立てる
                val outF = File(dir, "rebuilt.hwdb")
                HwdbPatch.apply(old, p, outF, HwdbManifest.sha256(pub))
                assertArrayEquals(pub.readBytes(), outF.readBytes())

                // 中身は同じでもバイト列の違う前の版（作り直したものなど）からは組み立てられない（できかけのファイルは残さない）
                val wrong = write(dir, "wrong.hwdb", "20261207-0929", shuffled(tiles()))
                val bad = File(dir, "bad.hwdb")
                try {
                    HwdbFile.open(wrong).use { HwdbPatch.apply(it, p, bad, HwdbManifest.sha256(pub)) }
                    fail("前の版が違えば失敗する")
                } catch (e: IOException) {
                    println("期待どおり失敗: ${e.message}")
                }
                assertFalse(bad.exists())
                // 目録の SHA-256 と違う差分ファイルは使わない
                try {
                    HwdbPatch.apply(old, p, bad, "0".repeat(64))
                    fail("目録と合わない差分は使わない")
                } catch (e: IOException) {
                    assertTrue(e.message!!.contains("目録"))
                }
            }
        }
    }

    @Test
    fun bigDropsAndOlderSourcesAreFlagged() {
        val dir = tmpDir()
        val d = net.tileData()
        val oldF = write(dir, "old.hwdb", "20261207-0929", tiles(), "2026-12-06T20:00:00Z")
        // 道路の半分・SA の区域が消えた（元データの取得の失敗・荒らしなど）
        val half = OsmTileData(d.roads.take(d.roads.size / 2), d.junctions, d.tollBooths, emptyList(), emptyList(), d.cameras)
        val newF = write(dir, "new.hwdb", "20261214-0317", tiles(half), "2026-12-01T20:00:00Z")
        HwdbFile.open(oldF).use { old ->
            HwdbFile.open(newF).use { nb ->
                val r = HwdbDiff.compare(old, nb)
                val w = r.dropWarnings()
                w.forEach { println(it) }
                assertTrue(w.any { it.startsWith("道路が") })
                assertTrue(w.any { it.startsWith("SA・PA などの区域が") })
                assertTrue("元データの時点が古い", r.sourceOlder)
            }
        }
    }

    @Test
    fun manifestKeepsPatchesAndChanges() {
        val p = HwdbManifest.PatchEntry("20261207-0929", "a".repeat(64), "japan-highways-from-20261207-0929.hwdp", "japan-highways-from-20261207-0929.hwdp", 1234, "b".repeat(64))
        val f = HwdbManifest.FileEntry("japan-highways.hwdb", "japan-highways.hwdb", 7_000_000, "c".repeat(64), "all", null, listOf(p))
        val m = HwdbManifest(1, "20261214-0317", "2026-12-13T18:17:00Z", "全国", listOf(f), "2026-12-13T20:00:00Z", "変わった地方: 関東\n新しい IC・JCT・料金所など: 新設IC")
        val json = m.toJson()
        println(json)
        val r = HwdbManifest.parse(json, "https://example.com/dl/hwdb-20261214-0317/hwdb-manifest.json")
        assertEquals("2026-12-13T20:00:00Z", r.osmTimestamp)
        assertEquals("変わった地方: 関東\n新しい IC・JCT・料金所など: 新設IC", r.changes)
        val pp = r.files[0].patches.single()
        assertEquals("https://example.com/dl/hwdb-20261214-0317/japan-highways-from-20261207-0929.hwdp", pp.url)
        assertEquals(1234L, pp.bytes)
        assertEquals(pp, r.patchFor(r.files[0], "20261207-0929"))
        assertNull(r.patchFor(r.files[0], "20261130-0300"))
        assertEquals(1234L, r.downloadBytes("20261207-0929"))
        assertEquals(7_000_000L, r.downloadBytes(null))
        // 端末に版がいくつかあるとき（アプリ同梱の古い版・ダウンロードした版）は、合う版の差分を使う
        assertEquals(1234L, r.downloadBytes(listOf("20261130-0300", "20261207-0929")))
        assertEquals(7_000_000L, r.downloadBytes(listOf("20261130-0300")))
        // 差分ファイルの項目がおかしくても、目録は使える（全体のダウンロードはできる）
        val broken = json.replace("\"sha256\": \"" + "b".repeat(64) + "\"", "\"sha256\": \"xyz\"")
        val r2 = HwdbManifest.parse(broken, null)
        assertTrue(r2.files[0].patches.isEmpty())
        // 前の版の目録（差分の項目なし）も読める
        val plain = HwdbManifest(1, "20261207-0929", null, null, listOf(HwdbManifest.FileEntry("japan-highways.hwdb", "u", 1, "c".repeat(64), "all", null))).toJson()
        assertFalse(plain.contains("patches"))
        assertNull(HwdbManifest.parse(plain, null).changes)
    }

    @Test
    fun downloaderUsesPatchAndFallsBackToFullFile() {
        val dir = tmpDir()
        val oldF = write(dir, "old.hwdb", "20261207-0929", tiles())
        val built = write(dir, "built.hwdb", "20261214-0317", tiles(edited()))
        val pub = File(dir, "japan-highways.hwdb")
        val patch = File(dir, "japan-highways-from-20261207-0929.hwdp")
        HwdbFile.open(oldF).use { old ->
            HwdbFile.open(built).use { HwdbPatch.rebase(old, it, pub) }
            HwdbPatch.create(old, HwdbManifest.sha256(oldF), pub, patch)
        }
        val pubBytes = pub.readBytes()
        val patchBytes = patch.readBytes()
        val served = HashMap<String, Int>()
        var corruptPatch = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dl/") { ex ->
            val name = ex.requestURI.path.substringAfterLast('/')
            served[name] = (served[name] ?: 0) + 1
            val body = when (name) {
                "japan-highways.hwdb" -> pubBytes
                patch.name -> if (corruptPatch) patchBytes.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() } else patchBytes
                else -> null
            }
            if (body == null) {
                ex.sendResponseHeaders(404, -1)
                ex.close()
            } else {
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/dl/"
            val m = HwdbManifest(
                1, "20261214-0317", null, null,
                listOf(
                    HwdbManifest.FileEntry(
                        "japan-highways.hwdb", base + "japan-highways.hwdb", pubBytes.size.toLong(), HwdbManifest.sha256(pub), "all", null,
                        listOf(HwdbManifest.PatchEntry("20261207-0929", HwdbManifest.sha256(oldF), patch.name, base + patch.name, patchBytes.size.toLong(), HwdbManifest.sha256(patch)))
                    )
                )
            )
            // 端末に前の版（同梱のデータなど）がある → 差分だけを取る
            val out1 = File(dir, "dev1").also { it.mkdirs() }
            HwdbFile.open(oldF).use { old ->
                val res = HwdbDownloader(out1).download(m, bases = listOf(old))
                assertTrue(res.patched)
                assertEquals(patchBytes.size.toLong(), res.downloadedBytes)
                assertArrayEquals(pubBytes, res.files[0].readBytes())
            }
            assertEquals(1, served[patch.name])
            assertNull(served["japan-highways.hwdb"])
            assertTrue(out1.listFiles()!!.none { it.name.endsWith(".part") || it.name.endsWith(HwdbPatch.EXT) })

            // 差分ファイルが壊れていた → 全体を取る
            corruptPatch = true
            val out2 = File(dir, "dev2").also { it.mkdirs() }
            HwdbFile.open(oldF).use { old ->
                val res = HwdbDownloader(out2).download(m, bases = listOf(old))
                assertFalse(res.patched)
                assertEquals(pubBytes.size.toLong(), res.downloadedBytes)
                assertArrayEquals(pubBytes, res.files[0].readBytes())
            }
            assertEquals(1, served["japan-highways.hwdb"])

            // 端末の版に合う差分が無い → 全体を取る
            val out3 = File(dir, "dev3").also { it.mkdirs() }
            HwdbFile.open(pub).use { other ->
                val m2 = HwdbManifest(1, m.dataVersion, null, null, listOf(m.files[0]))
                assertNotNull(m2.files[0].patches.firstOrNull())
                val res = HwdbDownloader(out3).download(m2, bases = listOf(other))
                assertFalse(res.patched)
            }
            assertEquals(2, served["japan-highways.hwdb"])
        } finally {
            server.stop(0)
        }
    }
}
