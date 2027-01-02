package com.example.highwaymode.core.hwdb

import com.example.highwaymode.core.facility.FacilityNameParser
import com.example.highwaymode.core.osm.OsmArea
import com.example.highwaymode.core.osm.OsmNode
import com.example.highwaymode.core.osm.OsmPoi
import com.example.highwaymode.core.osm.OsmTileData
import com.example.highwaymode.core.osm.OsmWay
import com.example.highwaymode.core.osm.TileId
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.cos
import kotlin.math.roundToLong

/**
 * 2 つの地図データ（HWDB）の中身の違いを調べる（v2.25）。
 *
 * 毎週の地図データの作成（build-hwdb）で、公開中のデータと比べて違いが無ければ公開しない・
 * 大きく減っていたら自動では公開しない・変わったところを記録とアプリの更新のお知らせに出す、のに使う。
 *
 * 中身だけを比べる: 作成日時などのメタ情報・タイルの中の並び順・タグの順は見ない。
 * 道路・出口分岐・料金所・オービスは OSM の ID ごと、SA/PA の区域と施設（店など）はキーごとに、
 * 座標（1e-7 度。HWDB の精度）・ノードの並び・アプリが使うタグ（[TileCodec] のキー）を比べる。
 * OpenStreetMap でウェイを分けただけ（形・タグは同じ）でも、ID が変わるので「変わった」に数える。
 *
 * **[TileCodec] に新しい項目を足したら、ここの指紋にも入れること**（入れないと、その項目だけが変わったタイルを
 * 「同じ」とみなし、[HwdbPatch.rebase] が前の版のバイト列を使ってしまう）。
 */
object HwdbDiff {

    /** 比べる要素の種類（表示の順） */
    enum class Kind(val label: String) {
        ROAD("道路"),
        JUNCTION("出口・分岐（IC・JCT）"),
        TOLL("料金所"),
        CAMERA("オービス"),
        REST_AREA("SA・PA などの区域"),
        POI("SA・PA の設備・店")
    }

    class Change(val added: Int, val removed: Int, val modified: Int) {
        val total: Int get() = added + removed + modified
        override fun toString(): String = "追加 $added・削除 $removed・変更 $modified"
    }

    /**
     * 名前のある要素の変化（type: '+' 追加, '-' 削除, '~' 変更）。
     * [redrawn]: 追加なら前の版に、削除なら新しい版に、同じ種類・同じ名前の地点が [SAME_PLACE_M] 以内にある
     * （OpenStreetMap で地点を描き直して ID が変わっただけ・同じ IC の地点が 1 つ増えた・減った）。お知らせの「新しい」「消えた」には出さない
     */
    class Named(
        val kind: Kind, val type: Char, val oldName: String?, val newName: String?, val lat: Double, val lon: Double,
        val redrawn: Boolean = false
    ) {
        val name: String get() = newName ?: oldName ?: "（名前なし）"
        val renamed: Boolean get() = type == '~' && oldName != null && newName != null && oldName != newName

        override fun toString(): String {
            val what = when (type) {
                '+' -> "追加"
                '-' -> "削除"
                else -> "変更"
            }
            val n = if (renamed) "$oldName → $newName" else name
            return String.format(Locale.US, "%s %s: %s（%.4f, %.4f）", what, kind.label, n, lat, lon) +
                if (redrawn) " ※同じ名前の地点が近くにある（描き直し）" else ""
        }
    }

    class Count(val old: Int, val new: Int) {
        /** 減った割合（0〜1。増えたら 0） */
        val dropRatio: Double get() = if (old <= 0 || new >= old) 0.0 else (old - new).toDouble() / old
    }

    /**
     * 自動では公開しない「減り方」の上限（種類ごと。毎週の自然な増減は 0.1% 未満。
     * 元データの取得の失敗・地図の荒らし・作成ツールの不具合でデータが欠けたときに、配布を止めるため）
     */
    val MAX_DROP: Map<Kind, Double> = mapOf(
        Kind.ROAD to 0.02,
        Kind.JUNCTION to 0.02,
        Kind.TOLL to 0.03,
        Kind.CAMERA to 0.10,
        Kind.REST_AREA to 0.03,
        Kind.POI to 0.10
    )

    /** データのあるタイルの減り方の上限 */
    const val MAX_TILE_DROP = 0.01

    class Result(
        val oldVersion: String,
        val newVersion: String,
        /** 元データ（OpenStreetMap）の時点（HWDB のメタ情報 [META_OSM_TIME]。無ければ null） */
        val oldOsmTime: String?,
        val newOsmTime: String?,
        /** 比べたタイルの数（両方のファイルの目録の和） */
        val tilesCompared: Int,
        /** 中身の変わったタイル（増えた・消えたタイルを含む） */
        val changedTiles: List<TileId>,
        val changes: Map<Kind, Change>,
        /** 要素の数（古い → 新しい） */
        val counts: Map<Kind, Count>,
        /** データのあるタイルの数（古い → 新しい） */
        val dataTiles: Count,
        /** 範囲（coverage・都道府県）の違い */
        val metaChanges: List<String>,
        /** 名前のある出口分岐・料金所・オービス・区域の変化（すべて） */
        val named: List<Named>
    ) {
        val identical: Boolean get() = changedTiles.isEmpty() && metaChanges.isEmpty()

        /** 変わったタイルの地方（[Prefectures.REGIONS] の名前） */
        val regions: List<String> get() = regionsOf(changedTiles)

        /** 元データが公開中のものより古い（予備の配布元の古いデータなど） */
        val sourceOlder: Boolean
            get() = oldOsmTime != null && newOsmTime != null && newOsmTime < oldOsmTime

        /** 大きく減ったもの（[MAX_DROP]・[MAX_TILE_DROP] を超えたもの）。空なら問題なし */
        fun dropWarnings(): List<String> {
            val out = ArrayList<String>()
            for (k in Kind.values()) {
                val c = counts[k] ?: continue
                val max = MAX_DROP[k] ?: continue
                if (c.dropRatio > max) out.add(String.format(Locale.US, "%sが %.1f%% 減りました（%,d → %,d）", k.label, c.dropRatio * 100, c.old, c.new))
            }
            if (dataTiles.dropRatio > MAX_TILE_DROP) {
                out.add(String.format(Locale.US, "データのあるタイルが %.1f%% 減りました（%,d → %,d）", dataTiles.dropRatio * 100, dataTiles.old, dataTiles.new))
            }
            return out
        }

        /** 一行のまとめ（例「道路 12・出口・分岐（IC・JCT） 3」） */
        fun shortSummary(): String {
            if (identical) return "変更なし"
            val parts = Kind.values().mapNotNull { k -> changes[k]?.takeIf { it.total > 0 }?.let { "${k.label} ${it.total}" } }
            return parts.joinToString("・").ifEmpty { "範囲の変更" }
        }

        /**
         * 利用者向けの短いお知らせ（目録の changes。アプリの「新しい地図データがあります」に出す）。
         * 変わった地方と、新しい・なくなった・名前の変わった IC・JCT・SA・PA など（各 3 つまで）、オービスの数。
         * 描き直しただけの地点（[Named.redrawn]）と、SA・PA・道の駅らしくない名前の区域（[isRestAreaName]）は出さない
         */
        fun notice(): String {
            if (identical) return ""
            val lines = ArrayList<String>()
            val reg = regions
            if (reg.isNotEmpty()) lines.add("変わった地方: " + if (reg.size >= Prefectures.REGIONS.size) "全国" else reg.joinToString("・"))
            fun names(kinds: Set<Kind>, pick: (Named) -> Boolean, show: (Named) -> String): String? {
                val list = named.filter { it.kind in kinds && pick(it) && (it.kind != Kind.REST_AREA || isRestAreaName(it.oldName) || isRestAreaName(it.newName)) }
                    .map(show).distinct()
                if (list.isEmpty()) return null
                val head = list.take(3).joinToString("・")
                return if (list.size > 3) "$head ほか ${list.size - 3} か所" else head
            }
            val exits = setOf(Kind.JUNCTION, Kind.TOLL)
            val rest = setOf(Kind.REST_AREA)
            names(exits, { it.type == '+' && it.newName != null && !it.redrawn }, { it.name })?.let { lines.add("新しい IC・JCT・料金所など: $it") }
            names(rest, { it.type == '+' && it.newName != null && !it.redrawn }, { it.name })?.let { lines.add("新しい SA・PA・道の駅など: $it") }
            names(exits + rest, { it.renamed }, { "${it.oldName} → ${it.newName}" })?.let { lines.add("名前の変わったところ: $it") }
            names(exits + rest, { it.type == '-' && it.oldName != null && !it.redrawn }, { it.name })?.let { lines.add("地図から消えたところ: $it") }
            // オービスは名前の無いものが多いので、数で出す（v2.30）
            changes[Kind.CAMERA]?.takeIf { it.total > 0 }?.let { c ->
                val parts = listOf("追加" to c.added, "削除" to c.removed, "修正" to c.modified).filter { it.second > 0 }.joinToString("・") { "${it.first} ${it.second}" }
                lines.add("オービス: $parts" + (counts[Kind.CAMERA]?.let { "（いま ${it.new} か所）" } ?: ""))
            }
            if (lines.size <= 1) lines.add("道路の形・設備などの修正")
            return lines.joinToString("\n")
        }

        /** 記録（実行結果・リリースの説明）用の詳しい一覧 */
        fun report(sampleLimit: Int = 60): List<String> {
            val out = ArrayList<String>()
            out.add("比べた地図データ: $oldVersion → $newVersion")
            if (oldOsmTime != null || newOsmTime != null) out.add("元データ（OpenStreetMap）の時点: ${oldOsmTime ?: "不明"} → ${newOsmTime ?: "不明"}")
            if (identical) {
                out.add("違いはありません（比べたタイル $tilesCompared）")
                return out
            }
            out.add("中身の変わったタイル: ${changedTiles.size} / $tilesCompared（1 タイル 約 22km 四方）")
            out.add("変わった地方: ${regions.joinToString("・").ifEmpty { "—" }}")
            for (m in metaChanges) out.add("範囲: $m")
            for (k in Kind.values()) {
                val c = changes[k] ?: continue
                val n = counts[k]
                out.add("${k.label}: $c" + (n?.let { "（${it.old} → ${it.new}）" } ?: ""))
            }
            out.add("データのあるタイル: ${dataTiles.old} → ${dataTiles.new}")
            if (named.isNotEmpty()) {
                out.add("名前のある IC・JCT・料金所・オービス・SA・PA などの変化（${named.size} 件" + (if (named.size > sampleLimit) "。最初の $sampleLimit 件" else "") + "）:")
                for (s in named.take(sampleLimit)) out.add("  $s")
            }
            return out
        }
    }

    /** HWDB のメタ情報: 元データ（OpenStreetMap）の時点（例 2026-12-11T20:21:47Z。build-hwdb が入れる） */
    const val META_OSM_TIME = "osmTimestamp"

    /**
     * 同じ名前の地点を「同じ場所」とみなす距離（m）。OpenStreetMap では IC の地点を描き直すと ID が変わり、
     * 同じ IC が「追加」と「削除」の両方に出る（2026-12 の確認: 八坂IC・六本松IC・道の駅かつら など）。
     * 1 つの IC の地点（上下線・入口・出口）は 2km ほど離れることがある
     */
    const val SAME_PLACE_M = 3000.0

    fun compare(old: HwdbFile, new: HwdbFile): Result {
        val keys = (old.tiles + new.tiles).sortedWith(compareBy({ it.iy }, { it.ix }))
        val changed = ArrayList<TileId>()
        val oldEl = Elements(true)
        val newEl = Elements(true)
        var oldData = 0
        var newData = 0
        for (t in keys) {
            val a = old.read(t) ?: HwdbFile.EMPTY
            val b = new.read(t) ?: HwdbFile.EMPTY
            if (!a.isEmptyTile()) oldData++
            if (!b.isEmptyTile()) newData++
            val ha = oldEl.addTile(a, old.hasPartial(t))
            val hb = newEl.addTile(b, new.hasPartial(t))
            if (ha != hb) changed.add(t)
        }
        val meta = ArrayList<String>()
        for (k in listOf(HwdbFile.META_COVERAGE, HwdbFile.META_PREFECTURES)) {
            val x = old.meta[k]
            val y = new.meta[k]
            if (x != y) meta.add("$k: ${x ?: "なし"} → ${y ?: "なし"}")
        }
        val changes = LinkedHashMap<Kind, Change>()
        val counts = LinkedHashMap<Kind, Count>()
        val named = ArrayList<Named>()
        for (k in Kind.values()) {
            val x = oldEl.map(k)
            val y = newEl.map(k)
            var add = 0
            var del = 0
            var mod = 0
            val withNames = k != Kind.ROAD && k != Kind.POI
            val oldNames = if (withNames) NameIndex(x.values) else null
            val newNames = if (withNames) NameIndex(y.values) else null
            for ((id, e) in y) {
                val o = x[id]
                val type = when {
                    o == null -> '+'
                    o.hash != e.hash -> '~'
                    else -> continue
                }
                if (type == '+') add++ else mod++
                if (withNames && (e.name != null || o?.name != null)) {
                    val redrawn = type == '+' && e.name != null && oldNames!!.near(e.name, e.lat, e.lon)
                    named.add(Named(k, type, o?.name, e.name, e.lat, e.lon, redrawn))
                }
            }
            for ((id, o) in x) {
                if (y.containsKey(id)) continue
                del++
                if (withNames && o.name != null) named.add(Named(k, '-', o.name, null, o.lat, o.lon, newNames!!.near(o.name, o.lat, o.lon)))
            }
            changes[k] = Change(add, del, mod)
            counts[k] = Count(x.size, y.size)
        }
        // 並びを決める（同じ入力なら同じ記録になるように）: 種類 → 追加・変更・削除 → 名前
        named.sortWith(compareBy<Named>({ it.kind.ordinal }, { "+~-".indexOf(it.type) }, { it.name }, { it.lat }, { it.lon }))
        return Result(
            old.dataVersion, new.dataVersion, old.meta[META_OSM_TIME], new.meta[META_OSM_TIME],
            keys.size, changed, changes, counts, Count(oldData, newData), meta, named
        )
    }

    /**
     * 区域の名前が SA・PA・道の駅・ハイウェイオアシスの名前か（アプリが休憩施設として出す名前。[FacilityNameParser.restPart]）。
     * OpenStreetMap の休憩所の区域には「新倉山菖蒲群生地」のような名所・駐車場もあり、お知らせには出さない
     */
    fun isRestAreaName(name: String?): Boolean =
        name != null && FacilityNameParser.restPart(FacilityNameParser.parseParts(name)) != null

    /** タイルの中身の指紋（並び順・タグの順によらない。[HwdbPatch.rebase] で同じ中身かを見るのに使う） */
    fun tileFingerprint(t: OsmTileData, partial: Boolean): Long = Elements(false).addTile(t, partial)

    /** タイルの中心が入る地方（範囲が重なるところは、範囲の小さい都道府県の地方） */
    fun regionsOf(tiles: Collection<TileId>): List<String> {
        val hit = HashSet<String>()
        for (t in tiles) {
            val p = Prefectures.ALL
                .filter { t.centerLat >= it.south && t.centerLat <= it.north && t.centerLon >= it.west && t.centerLon <= it.east }
                .minByOrNull { (it.north - it.south) * (it.east - it.west) }
                ?: Prefectures.ALL.filter { it.intersects(t) }.minByOrNull { (it.north - it.south) * (it.east - it.west) }
                ?: continue
            hit.add(p.region)
        }
        return Prefectures.REGIONS.filter { it.id in hit }.map { it.name }
    }

    private fun OsmTileData.isEmptyTile(): Boolean = roads.isEmpty() && restAreas.isEmpty() && cameras.isEmpty()

    /** 名前（空白を除く）ごとの地点。同じ名前の地点が [SAME_PLACE_M] 以内にあるかを調べる */
    private class NameIndex(list: Collection<El>) {
        private val map = HashMap<String, MutableList<El>>()

        init {
            for (e in list) {
                val n = e.name ?: continue
                map.getOrPut(key(n)) { ArrayList(2) }.add(e)
            }
        }

        fun near(name: String, lat: Double, lon: Double): Boolean {
            val list = map[key(name)] ?: return false
            val ky = 111_320.0
            val kx = ky * cos(Math.toRadians(lat))
            return list.any { e ->
                val dy = (e.lat - lat) * ky
                val dx = (e.lon - lon) * kx
                dx * dx + dy * dy <= SAME_PLACE_M * SAME_PLACE_M
            }
        }

        private fun key(s: String): String = s.filterNot { it.isWhitespace() }
    }

    // ------------------------------------------------------------------ 要素の指紋

    private class El(val hash: Long, val name: String?, val lat: Double, val lon: Double)

    /**
     * 片方のファイルの要素（ID・キーごと）。同じ要素は複数のタイルに入っているので、最初の 1 つを使う。
     * [collect] が false なら指紋だけ求める（要素を覚えない）
     */
    private class Elements(private val collect: Boolean) {
        val roads = HashMap<Long, El>()
        val junctions = HashMap<Long, El>()
        val tolls = HashMap<Long, El>()
        val cameras = HashMap<Long, El>()
        val areas = HashMap<String, El>()
        val pois = HashMap<String, El>()
        private val h = Hasher()

        fun map(k: Kind): Map<*, El> = when (k) {
            Kind.ROAD -> roads
            Kind.JUNCTION -> junctions
            Kind.TOLL -> tolls
            Kind.CAMERA -> cameras
            Kind.REST_AREA -> areas
            Kind.POI -> pois
        }

        /** @return タイルの指紋（並び順によらない） */
        fun addTile(t: OsmTileData, partial: Boolean): Long {
            val parts = ArrayList<Long>(t.roads.size + t.junctions.size + t.tollBooths.size + t.cameras.size + t.restAreas.size + t.pois.size)
            for (w in t.roads) {
                val x = way(w)
                parts.add(mix(1, x))
                if (collect) roads.putIfAbsent(w.id, El(x, w.tags.nameOf(), w.lat[0], w.lon[0]))
            }
            for ((list, map, salt) in listOf(Triple(t.junctions, junctions, 2), Triple(t.tollBooths, tolls, 3), Triple(t.cameras, cameras, 4))) {
                for (n in list) {
                    val x = node(n)
                    parts.add(mix(salt, x))
                    if (collect) map.putIfAbsent(n.id, El(x, n.tags.nameOf(), n.lat, n.lon))
                }
            }
            for (a in t.restAreas) {
                val x = area(a)
                parts.add(mix(5, x))
                if (collect) areas.putIfAbsent(a.key, El(x, a.tags.nameOf(), a.centerLat, a.centerLon))
            }
            for (p in t.pois) {
                val x = poi(p)
                parts.add(mix(6, x))
                if (collect) pois.putIfAbsent(p.key, El(x, p.tags.nameOf(), p.lat, p.lon))
            }
            parts.sort()
            h.start()
            h.long(if (partial) 1 else 0)
            h.long(parts.size.toLong())
            for (x in parts) h.long(x)
            // 信号・横断歩道・踏切のノード（判定済みの全国データには無い。あるときだけ入れるので、無いタイルの指紋は変わらない）
            if (t.barrierNodes.isNotEmpty()) {
                val ids = t.barrierNodes.sortedArray()
                h.long(-7L)
                h.long(ids.size.toLong())
                for (id in ids) h.long(id)
            }
            return h.finish()
        }

        /** 種類を混ぜる（同じ指紋の別の種類の要素と区別する） */
        private fun mix(salt: Int, x: Long): Long = x * 31 + salt

        private fun way(w: OsmWay): Long {
            h.start()
            h.long(w.id)
            h.long(w.nodeIds.size.toLong())
            for (i in w.nodeIds.indices) {
                h.long(w.nodeIds[i])
                h.long(q(w.lat[i]))
                h.long(q(w.lon[i]))
            }
            h.tags(w.tags, TileCodec.ROAD_KEYS)
            return h.finish()
        }

        private fun node(n: OsmNode): Long {
            h.start()
            h.long(n.id)
            h.long(q(n.lat))
            h.long(q(n.lon))
            h.tags(n.tags, TileCodec.NODE_KEYS)
            return h.finish()
        }

        private fun area(a: OsmArea): Long {
            h.start()
            h.string(a.key)
            h.long(a.id)
            h.long(q(a.centerLat))
            h.long(q(a.centerLon))
            h.long(a.rings.size.toLong())
            for (r in a.rings) {
                h.long(r.lat.size.toLong())
                for (i in r.lat.indices) {
                    h.long(q(r.lat[i]))
                    h.long(q(r.lon[i]))
                }
            }
            h.tags(a.tags, TileCodec.AREA_KEYS)
            return h.finish()
        }

        private fun poi(p: OsmPoi): Long {
            h.start()
            h.string(p.key)
            h.long(q(p.lat))
            h.long(q(p.lon))
            h.tags(p.tags, TileCodec.POI_KEYS)
            return h.finish()
        }
    }

    private fun Map<String, String>.nameOf(): String? =
        this["name:ja"] ?: this["name"] ?: this["official_name"] ?: this["exit_to"]?.let { "（出口 $it）" } ?: this["ref"]?.let { "（番号 $it）" }

    private fun q(v: Double): Long = (v * 1e7).roundToLong()

    /** SHA-256 の先頭 8 バイトを指紋にする（衝突は事実上起きない） */
    private class Hasher {
        private val md = MessageDigest.getInstance("SHA-256")
        private val buf = ByteArray(8)

        fun start() = md.reset()

        fun long(v: Long) {
            for (i in 0 until 8) buf[i] = (v ushr (56 - 8 * i)).toByte()
            md.update(buf, 0, 8)
        }

        fun string(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            long(b.size.toLong())
            md.update(b)
        }

        fun tags(m: Map<String, String>, keys: Set<String>) {
            val ks = m.keys.filter { it in keys }.sorted()
            long(ks.size.toLong())
            for (k in ks) {
                string(k)
                string(m[k]!!)
            }
        }

        fun finish(): Long {
            val d = md.digest()
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (d[i].toLong() and 0xff)
            return v
        }
    }
}
