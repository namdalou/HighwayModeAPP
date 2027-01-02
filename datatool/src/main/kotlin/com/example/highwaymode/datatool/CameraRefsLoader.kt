package com.example.highwaymode.datatool

import com.example.highwaymode.core.camera.CameraCatalog
import com.example.highwaymode.core.geo.LatLon
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants

/**
 * オービスのまわりの情報（オービスを通る道路・取締りのリレーション）を読む（v2.30）。
 *
 * 地図データには一般道が入っていないので、「オービスがどの道路の上にあるか」を、元データ全体から別に取り出しておく:
 *
 *   osmium tags-filter japan.osm.pbf n/highway=speed_camera r/type=enforcement -o cams.osm.pbf
 *   osmium getparents japan.osm.pbf -I cams.osm.pbf --add-self -o cameras.osm.gz
 *
 * 1 行目でオービスのノードと取締りのリレーション（と、そのメンバー）、2 行目でそれらを通るウェイを足す。
 */
object CameraRefsLoader {

    /** 車の通らない道（歩道・階段・自転車道など） */
    private val NOT_FOR_CARS = setOf(
        "footway", "path", "steps", "cycleway", "pedestrian", "bridleway", "corridor", "platform", "elevator",
        "construction", "proposed", "abandoned", "razed", "disused", "services", "rest_area"
    )

    fun load(file: File, log: (String) -> Unit = { println(it) }): CameraCatalog.Refs {
        val points = HashMap<Long, LatLon>()
        val cameras = HashSet<Long>()
        class Way(val id: Long, val nodes: List<Long>)
        val ways = ArrayList<Way>()
        class Rel(val members: List<Pair<String, Long>>, val tags: Map<String, String>)
        val rels = ArrayList<Rel>()

        open(file).use { input ->
            val f = XMLInputFactory.newInstance()
            f.setProperty(XMLInputFactory.IS_COALESCING, false)
            f.setProperty(XMLInputFactory.SUPPORT_DTD, false)
            f.setProperty("javax.xml.stream.isSupportingExternalEntities", false)
            val r = f.createXMLStreamReader(input, "UTF-8")
            var kind = ""
            var id = 0L
            var tags = HashMap<String, String>()
            var refs = ArrayList<Long>()
            var members = ArrayList<Pair<String, Long>>()
            while (r.hasNext()) {
                when (r.next()) {
                    XMLStreamConstants.START_ELEMENT -> when (r.localName) {
                        "node", "way", "relation" -> {
                            kind = r.localName
                            id = r.getAttributeValue(null, "id").toLong()
                            tags = HashMap()
                            refs = ArrayList()
                            members = ArrayList()
                            if (kind == "node") {
                                val la = r.getAttributeValue(null, "lat")?.toDoubleOrNull()
                                val lo = r.getAttributeValue(null, "lon")?.toDoubleOrNull()
                                if (la != null && lo != null) points[id] = LatLon(la, lo)
                            }
                        }
                        "nd" -> refs.add(r.getAttributeValue(null, "ref").toLong())
                        "member" -> if (r.getAttributeValue(null, "type") == "node") {
                            members.add((r.getAttributeValue(null, "role") ?: "") to r.getAttributeValue(null, "ref").toLong())
                        }
                        "tag" -> tags[r.getAttributeValue(null, "k")] = r.getAttributeValue(null, "v")
                    }
                    XMLStreamConstants.END_ELEMENT -> when (r.localName) {
                        "node" -> if (tags["highway"] == "speed_camera") cameras.add(id)
                        "way" -> {
                            val hw = tags["highway"]
                            if (hw != null && hw !in NOT_FOR_CARS) ways.add(Way(id, refs))
                        }
                        "relation" -> if (tags["type"] == "enforcement") rels.add(Rel(members, tags))
                    }
                }
            }
            r.close()
        }

        val roads = HashMap<Long, MutableSet<Long>>()
        for (w in ways) for (n in w.nodes) if (n in cameras) roads.getOrPut(n) { HashSet() }.add(w.id)
        val enforcements = ArrayList<CameraCatalog.Enforcement>()
        for (rel in rels) {
            // 信号無視・重さなどの取締りは使わない
            val what = rel.tags["enforcement"]
            if (what != null && what != "maxspeed" && what != "average_speed") continue
            fun point(role: String): LatLon? = rel.members.firstOrNull { it.first == role }?.let { points[it.second] }
            for ((role, n) in rel.members) {
                if (role == "device" && n in cameras) enforcements.add(CameraCatalog.Enforcement(n, point("from"), point("to"), rel.tags["maxspeed"]))
            }
        }
        // 1 つも読めないのは、取り出し方のまちがい（一般道のオービスが高速道路に付いてしまうので、止める）
        if (cameras.isEmpty() || roads.isEmpty()) throw IllegalStateException("オービスのまわりの情報が空です: ${file.path}（osmium の取り出し方を確かめてください）")
        log("オービスのまわりの情報: オービス ${cameras.size}（道路の上 ${roads.size}）・取締りのリレーション ${rels.size}（使うもの ${enforcements.size}）")
        return CameraCatalog.Refs(roads, enforcements)
    }

    private fun open(file: File): InputStream {
        val raw = BufferedInputStream(FileInputStream(file), 1 shl 16)
        raw.mark(2)
        val b0 = raw.read()
        val b1 = raw.read()
        raw.reset()
        return if (b0 == 0x1f && b1 == 0x8b) GZIPInputStream(raw, 1 shl 16) else raw
    }
}
