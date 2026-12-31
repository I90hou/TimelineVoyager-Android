// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.data

import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlin.math.abs

data class ParsedFile(
    val points: List<TrackPoint>,
    val label: String? = null,
    val skipped: Int = 0,
    val metadata: BackupMetadata? = null,
    val backup: BackupDocument? = null
)

/** 原生解析器：GPX / KML / GeoJSON / Google Records / CSV。 */
object Importers {

    private val NUMERIC_TIME = Regex("^\\d{9,13}$")

    fun parseTimestamp(value: Any?): Long? {
        if (value == null || value == JSONObject.NULL) return null
        if (value is Number) {
            val d = value.toDouble()
            if (!d.isFinite() || d <= 0) return null
            return if (d > 1e8 && d < 1e11) Math.round(d * 1000) else Math.round(d)
        }
        val s = value.toString().trim()
        if (s.isEmpty() || s == "null") return null
        if (NUMERIC_TIME.matches(s)) {
            val n = s.toLongOrNull() ?: return null
            return if (n < 1e11) n * 1000 else n
        }
        // ISO-8601（带 Z 或时区偏移）
        try { return Instant.parse(s).toEpochMilli() } catch (_: DateTimeParseException) {}
        try { return OffsetDateTime.parse(s).toInstant().toEpochMilli() } catch (_: DateTimeParseException) {}
        try { return Instant.parse(s.replace(" ", "T")).toEpochMilli() } catch (_: DateTimeParseException) {}
        try {
            val ldt = LocalDateTime.parse(s.replace(" ", "T"))
            return ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {}
        for (pattern in listOf("yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy/MM/dd HH:mm")) {
            try {
                val fmt = DateTimeFormatter.ofPattern(pattern, Locale.US)
                val ldt = LocalDateTime.parse(s, fmt)
                return ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {}
        }
        return null
    }

    private fun JSONObject.doubleOrNull(name: String): Double? {
        if (!has(name) || isNull(name)) return null
        val v = opt(name) ?: return null
        val d = when (v) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        return d.takeIf { it.isFinite() }
    }

    private fun JSONObject.stringOrNull(name: String): String? {
        if (!has(name) || isNull(name)) return null
        return optString(name).takeIf { it.isNotBlank() && it != "null" }
    }

    private fun jsonPoint(raw: JSONObject): TrackPoint? {
        var lat: Double? = null
        var lng: Double? = null
        if (raw.has("latitudeE7") || raw.has("longitudeE7")) {
            lat = raw.doubleOrNull("latitudeE7")?.div(1e7)
            lng = raw.doubleOrNull("longitudeE7")?.div(1e7)
        }
        if (lat == null || lng == null) {
            lat = raw.doubleOrNull("latitude") ?: raw.doubleOrNull("lat")
            lng = raw.doubleOrNull("longitude") ?: raw.doubleOrNull("lng") ?: raw.doubleOrNull("lon")
        }
        val time = parseTimestamp(
            when {
                raw.has("timestamp") -> raw.opt("timestamp")
                raw.has("time") -> raw.opt("time")
                raw.has("durationStartTimestamp") -> raw.opt("durationStartTimestamp")
                else -> null
            }
        )
        val kind = parsePointKind(raw.stringOrNull("kind") ?: raw.stringOrNull("type")) ?: KIND_TRACK
        val segment = raw.stringOrNull("segment") ?: raw.stringOrNull("segment_id")
        val meta = raw.optJSONObject("meta")?.toString() ?: raw.stringOrNull("meta")
        return normalizePoint(
            lat, lng, time,
            raw.optString("name").takeIf { it.isNotBlank() && it != "null" },
            raw.doubleOrNull("accuracy"),
            raw.doubleOrNull("altitude"),
            raw.doubleOrNull("velocity") ?: raw.doubleOrNull("speed"),
            kind, segment, meta
        )
    }

    private fun parseGeoJson(json: JSONObject): List<TrackPoint> {
        val features = json.optJSONArray("features") ?: return emptyList()
        val out = ArrayList<TrackPoint>(features.length())
        for (i in 0 until features.length()) {
            val f = features.optJSONObject(i) ?: continue
            val geom = f.optJSONObject("geometry") ?: continue
            if (!geom.optString("type").equals("Point", true)) continue
            val coords = geom.optJSONArray("coordinates") ?: continue
            if (coords.length() < 2) continue
            val lng = coords.optDouble(0, Double.NaN).takeIf { it.isFinite() }
            val lat = coords.optDouble(1, Double.NaN).takeIf { it.isFinite() }
            val props = f.optJSONObject("properties") ?: JSONObject()
            val time = parseTimestamp(
                props.opt("iso_time") ?: props.opt("time") ?: props.opt("timestamp")
                    ?: props.opt("tst") ?: props.opt("datetime") ?: props.opt("date")
            )
            val altitude = props.doubleOrNull("altitude")
                ?: if (coords.length() > 2) coords.optDouble(2, Double.NaN).takeIf { it.isFinite() } else null
            val kind = parsePointKind(props.stringOrNull("kind") ?: props.stringOrNull("type")) ?: KIND_TRACK
            val segment = props.stringOrNull("segment") ?: props.stringOrNull("segment_id")
            val meta = props.optJSONObject("meta")?.toString() ?: props.stringOrNull("meta")
            val p = normalizePoint(
                lat, lng, time,
                props.stringOrNull("name") ?: props.stringOrNull("title"),
                props.doubleOrNull("accuracy"),
                altitude,
                props.doubleOrNull("speed") ?: props.doubleOrNull("velocity"),
                kind, segment, meta
            )
            if (p != null) out.add(p)
        }
        return out
    }

    private fun parseGenericArray(arr: JSONArray): List<TrackPoint> {
        val out = ArrayList<TrackPoint>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            jsonPoint(o)?.let { out.add(it) }
        }
        return out
    }

    private fun parseGoogleRecords(json: JSONObject): List<TrackPoint> {
        val locs = json.optJSONArray("locations") ?: return emptyList()
        val out = ArrayList<TrackPoint>(locs.length())
        for (i in 0 until locs.length()) {
            val o = locs.optJSONObject(i) ?: continue
            jsonPoint(o)?.let { out.add(it) }
        }
        return out
    }

    private fun parseGoogleSemantic(json: JSONObject): List<TrackPoint> {
        val objs = json.optJSONArray("timelineObjects") ?: return emptyList()
        val out = ArrayList<TrackPoint>()
        for (i in 0 until objs.length()) {
            val obj = objs.optJSONObject(i) ?: continue
            obj.optJSONObject("activitySegment")?.let { seg ->
                val t0 = parseTimestamp(seg.opt("durationStartTimestamp"))
                val t1 = parseTimestamp(seg.opt("durationEndTimestamp"))
                fun addE7(loc: JSONObject?, t: Long?) {
                    loc ?: return
                    val p = normalizePoint(
                        loc.doubleOrNull("latitudeE7")?.div(1e7),
                        loc.doubleOrNull("longitudeE7")?.div(1e7),
                        t
                    )
                    if (p != null) out.add(p)
                }
                addE7(seg.optJSONObject("startLocation"), t0)
                addE7(seg.optJSONObject("endLocation"), t1)
                seg.optJSONObject("waypointPath")?.optJSONArray("waypoints")?.let { wps ->
                    for (j in 0 until wps.length()) {
                        val wp = wps.optJSONObject(j) ?: continue
                        val p = normalizePoint(
                            wp.doubleOrNull("latE7")?.div(1e7),
                            wp.doubleOrNull("lngE7")?.div(1e7),
                            t0
                        )
                        if (p != null) out.add(p)
                    }
                }
                seg.optJSONObject("simplifiedRawPath")?.optJSONArray("points")?.let { rps ->
                    for (j in 0 until rps.length()) {
                        val rp = rps.optJSONObject(j) ?: continue
                        val p = normalizePoint(
                            rp.doubleOrNull("latE7")?.div(1e7),
                            rp.doubleOrNull("lngE7")?.div(1e7),
                            parseTimestamp(rp.opt("timestamp")) ?: t0
                        )
                        if (p != null) out.add(p)
                    }
                }
            }
            obj.optJSONObject("placeVisit")?.let { pv ->
                val loc = pv.optJSONObject("location") ?: return@let
                val p = normalizePoint(
                    loc.doubleOrNull("latitudeE7")?.div(1e7),
                    loc.doubleOrNull("longitudeE7")?.div(1e7),
                    parseTimestamp(pv.opt("durationStartTimestamp"))
                )
                if (p != null) out.add(p)
            }
        }
        return out
    }

    private val PHOTO_EXT_KEYS = setOf(
        "relativePath", "photoTimeLocal", "timezoneStatus", "timeSource",
        "kind", "segmentId", "dedupKept", "sourceSet", "sourceRecordId", "dataSource"
    )

    private fun buildPointMeta(
        trackName: String?,
        trackDesc: String?,
        trackType: String?,
        ext: Map<String, String>,
        includeTrackMeta: Boolean
    ): String? {
        if (ext.isEmpty() && !includeTrackMeta) return null
        val o = JSONObject()
        if (includeTrackMeta) {
            if (!trackName.isNullOrBlank()) o.put("trackName", trackName)
            if (!trackDesc.isNullOrBlank()) o.put("trackDesc", trackDesc)
            if (!trackType.isNullOrBlank()) o.put("trackType", trackType)
        }
        for ((k, v) in ext) o.put(k, v)
        return if (o.length() == 0) null else o.toString()
    }

    /**
     * GPX 流式解析：支持 trkpt / wpt / rtept，保留 `<trkseg>` 分段边界、trk 元数据与 photogps 扩展。
     * trk 的 type 为 photo-location-connection / photo / photo-exif（或 photogps:kind=photo）时标记为照片点；
     * wpt 标记为手动到访点；其余 trkpt/rtept 标记为普通轨迹点。
     */
    private fun parseGpxInternal(input: InputStream, strict: Boolean = false): List<TrackPoint> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, "UTF-8")
        val out = ArrayList<TrackPoint>()
        var rootSeen = false
        var depth = 0
        var inside = false
        var lat: Double? = null
        var lon: Double? = null
        var timeStr: String? = null
        var eleStr: String? = null
        var accStr: String? = null
        var nameStr: String? = null
        var activeTag: String? = null
        val sb = StringBuilder()
        val pointTags = setOf("trkpt", "wpt", "rtept")

        var inTrk = false
        var trkLevel = 0
        var trkSeq = 0
        var segSeq = 0
        var trkType: String? = null
        var trkName: String? = null
        var trkDesc: String? = null
        var trkMetaTag: String? = null
        val trkMetaSb = StringBuilder()
        var currentSeg: String? = null
        var rteSeq = 0
        var currentRteSeg: String? = null
        var pointKind = KIND_TRACK
        val ext = LinkedHashMap<String, String>()

        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                val rawName = parser.name ?: ""
                val tag = rawName.substringAfter(':')
                when (event) {
                    XmlPullParser.START_TAG -> {
                        if (depth == 0) {
                            if (strict) {
                                if (rootSeen) throw IllegalArgumentException("不是有效的 GPX 文件：存在多个根节点")
                                rootSeen = true
                                if (!tag.equals("gpx", true)) {
                                    throw IllegalArgumentException("不是有效的 GPX 文件：根节点为 <$tag>")
                                }
                            } else {
                                rootSeen = true
                            }
                        }
                        depth++
                        if (!inside) {
                            when {
                                tag == "trk" && !inTrk -> {
                                    inTrk = true
                                    trkLevel = depth
                                    trkType = null; trkName = null; trkDesc = null
                                    trkMetaTag = null; trkMetaSb.setLength(0)
                                    trkSeq++; segSeq = 0; currentSeg = null
                                }
                                tag == "trkseg" && inTrk -> {
                                    segSeq++
                                    currentSeg = "g:$trkSeq:$segSeq"
                                }
                                tag == "rte" -> {
                                    rteSeq++
                                    currentRteSeg = "r:$rteSeq"
                                }
                                inTrk && depth == trkLevel + 1 && (tag == "name" || tag == "desc" || tag == "type") -> {
                                    trkMetaTag = tag
                                    trkMetaSb.setLength(0)
                                }
                                tag in pointTags -> {
                                    inside = true
                                    val latV = parser.getAttributeValue(null, "lat")?.trim()?.toDoubleOrNull()
                                    val lonV = parser.getAttributeValue(null, "lon")?.trim()?.toDoubleOrNull()
                                    if (strict && (latV == null || lonV == null || !latV.isFinite() || !lonV.isFinite() ||
                                            latV < -90.0 || latV > 90.0 || lonV < -180.0 || lonV > 180.0)
                                    ) {
                                        throw IllegalArgumentException("GPX 点位坐标无效（第 ${out.size + 1} 个点）")
                                    }
                                    lat = latV; lon = lonV
                                    timeStr = null; eleStr = null; accStr = null; nameStr = null
                                    activeTag = null
                                    sb.setLength(0)
                                    ext.clear()
                                    pointKind = when (tag) {
                                        "wpt" -> KIND_WAYPOINT
                                        "trkpt" -> if (parsePointKind(trkType) == KIND_PHOTO) KIND_PHOTO else KIND_TRACK
                                        else -> KIND_TRACK
                                    }
                                }
                            }
                        } else {
                            activeTag = tag
                            sb.setLength(0)
                        }
                    }
                    XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                        if (inside && activeTag != null) sb.append(parser.text ?: "")
                        else if (!inside && trkMetaTag != null) trkMetaSb.append(parser.text ?: "")
                    }
                    XmlPullParser.END_TAG -> {
                        depth--
                        if (depth < 0 && strict) throw IllegalArgumentException("GPX XML 结构错误：多余的结束标签 </$tag>")
                        if (inside && tag in pointTags) {
                            val extKind = ext["kind"]?.let { parsePointKind(it) }
                            val kind = if (pointKind == KIND_PHOTO || extKind == KIND_PHOTO) KIND_PHOTO else pointKind
                            val segment = when (tag) {
                                "wpt" -> null
                                "rtept" -> currentRteSeg
                                else -> currentSeg ?: "g:$trkSeq:0"
                            }
                            val meta = buildPointMeta(
                                trkName, trkDesc, trkType, ext,
                                includeTrackMeta = kind == KIND_PHOTO
                            )
                            val p = normalizePoint(
                                lat, lon, parseTimestamp(timeStr),
                                nameStr,
                                accStr?.trim()?.toDoubleOrNull(),
                                eleStr?.trim()?.toDoubleOrNull(),
                                null,
                                kind, segment, meta
                            )
                            if (p != null) out.add(p)
                            else if (strict) throw IllegalArgumentException("GPX 点位无效（第 ${out.size + 1} 个点）")
                            inside = false; activeTag = null
                        } else if (inside && tag == activeTag) {
                            val text = sb.toString().trim()
                            when (tag) {
                                "time" -> timeStr = text
                                "ele" -> eleStr = text
                                "accuracy" -> accStr = text
                                "name" -> nameStr = text
                                else -> if (tag in PHOTO_EXT_KEYS && text.isNotEmpty()) ext[tag] = text
                            }
                            activeTag = null
                        } else if (!inside && trkMetaTag == tag) {
                            val text = trkMetaSb.toString().trim()
                            when (tag) {
                                "name" -> trkName = text
                                "desc" -> trkDesc = text
                                "type" -> trkType = text
                            }
                            trkMetaTag = null
                        }
                        if (!inside) {
                            if (tag == "trkseg" && inTrk) currentSeg = null
                            if (tag == "trk" && inTrk) {
                                inTrk = false
                                currentSeg = null
                                trkMetaTag = null
                            }
                            if (tag == "rte") currentRteSeg = null
                        }
                    }
                }
                event = parser.next()
            }
        } catch (t: Throwable) {
            if (t is IllegalArgumentException) throw t
            throw IllegalArgumentException("GPX XML 不完整或格式错误：${t.message ?: "解析失败"}", t)
        }
        if (strict) {
            if (!rootSeen) throw IllegalArgumentException("GPX 文件为空或缺少根节点")
            if (depth != 0) throw IllegalArgumentException("GPX XML 不完整：存在未闭合的标签")
        }
        return out
    }

    /** GPX 流式解析：支持 trkpt / wpt / rtept，保留无 <time> 的点。 */
    fun parseGpx(input: InputStream): List<TrackPoint> = parseGpxInternal(input, strict = false)

    private fun decodeXmlEntities(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&amp;", "&")

    /** 校验 XML 是否完整且根节点为 kml；截断、乱码或非 KML 根节点直接抛出异常。 */
    private fun validateKmlXml(xml: String) {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(xml.byteInputStream(Charsets.UTF_8), "UTF-8")
        var rootSeen = false
        var depth = 0
        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = (parser.name ?: "").substringAfter(':')
                        if (depth == 0) {
                            if (rootSeen) throw IllegalArgumentException("KML 存在多个根节点")
                            rootSeen = true
                            if (!tag.equals("kml", true)) throw IllegalArgumentException("不是有效的 KML：根节点为 <$tag>")
                        }
                        depth++
                    }
                    XmlPullParser.END_TAG -> {
                        depth--
                        if (depth < 0) throw IllegalArgumentException("KML XML 结构错误")
                    }
                }
                event = parser.next()
            }
            if (!rootSeen) throw IllegalArgumentException("KML 文件为空或缺少根节点")
            if (depth != 0) throw IllegalArgumentException("KML XML 不完整：存在未闭合标签")
        } catch (t: Throwable) {
            if (t is IllegalArgumentException) throw t
            throw IllegalArgumentException("KML XML 不完整或格式错误：${t.message ?: "解析失败"}", t)
        }
    }

    fun parseKml(xml: String): List<TrackPoint> {
        validateKmlXml(xml)
        val out = ArrayList<TrackPoint>()
        var placemarksWithPoint = 0
        val placemarkRe = Regex("<Placemark\\b[^>]*>([\\s\\S]*?)</Placemark>", RegexOption.IGNORE_CASE)
        for (m in placemarkRe.findAll(xml)) {
            val block = m.groupValues[1]
            val coordMatch = Regex("<Point\\b[^>]*>[\\s\\S]*?<coordinates>\\s*([^<]+?)\\s*</coordinates>", RegexOption.IGNORE_CASE)
                .find(block) ?: continue
            placemarksWithPoint++
            val parts = coordMatch.groupValues[1].trim().split(',')
            if (parts.size < 2) throw IllegalArgumentException("KML 第 $placemarksWithPoint 个点位坐标无效")
            val lng = parts[0].trim().toDoubleOrNull()
            val lat = parts[1].trim().toDoubleOrNull()
            if (lat == null || lng == null || !lat.isFinite() || !lng.isFinite()) {
                throw IllegalArgumentException("KML 第 $placemarksWithPoint 个点位坐标无效")
            }
            val coordAlt = parts.getOrNull(2)?.trim()?.toDoubleOrNull()
            val ext = HashMap<String, String>()
            val dataRe = Regex("<Data\\b[^>]*\\bname=[\"']([^\"']+)[\"'][^>]*>[\\s\\S]*?<value>([\\s\\S]*?)</value>", RegexOption.IGNORE_CASE)
            for (dm in dataRe.findAll(block)) {
                ext[dm.groupValues[1].trim().lowercase(Locale.US)] = decodeXmlEntities(dm.groupValues[2].trim())
            }
            val whenMatch = Regex("<when>\\s*([^<]+?)\\s*</when>", RegexOption.IGNORE_CASE).find(block)
            val time = parseTimestamp(
                whenMatch?.groupValues?.get(1)?.trim()
                    ?: ext["time"] ?: ext["timestamp"] ?: ext["tst"] ?: ext["iso_time"]
            )
            val kind = parsePointKind(ext["kind"] ?: ext["point_type"]) ?: KIND_TRACK
            val segment = ext["segment"]?.takeIf { it.isNotBlank() } ?: ext["segment_id"]?.takeIf { it.isNotBlank() }
            val meta = if (ext.isNotEmpty()) JSONObject(ext as Map<*, *>).toString() else null
            // 标准 KML 的 <Placemark><name> 才是点位名称；ExtendedData 的 name 作为兼容回退
            val placemarkName = Regex("<name\\b[^>]*>([\\s\\S]*?)</name>", RegexOption.IGNORE_CASE)
                .find(block)?.groupValues?.get(1)?.let { decodeXmlEntities(it.trim()) }?.takeIf { it.isNotEmpty() }
            val p = normalizePoint(
                lat, lng, time,
                ext["name"]?.takeIf { it.isNotBlank() } ?: placemarkName,
                ext["accuracy"]?.toDoubleOrNull(),
                coordAlt ?: ext["altitude"]?.toDoubleOrNull(),
                ext["speed"]?.toDoubleOrNull() ?: ext["velocity"]?.toDoubleOrNull(),
                kind, segment, meta
            ) ?: throw IllegalArgumentException("KML 第 $placemarksWithPoint 个点位字段无效")
            out.add(p)
        }
        return out
    }

    private fun csvRows(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val field = StringBuilder()
        var inQuotes = false
        val src = text.removePrefix("\uFEFF")
        var i = 0
        while (i < src.length) {
            val ch = src[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < src.length && src[i + 1] == '"') { field.append('"'); i++ } else inQuotes = false
                } else field.append(ch)
            } else if (ch == '"') {
                inQuotes = true
            } else if (ch == ',') {
                row.add(field.toString()); field.setLength(0)
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < src.length && src[i + 1] == '\n') i++
                row.add(field.toString()); field.setLength(0)
                if (row.size > 1 || row[0].isNotEmpty()) rows.add(row)
                row = ArrayList()
            } else field.append(ch)
            i++
        }
        if (inQuotes) throw IllegalArgumentException("CSV 引号未闭合，文件可能被截断")
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            if (row.size > 1 || row[0].isNotEmpty()) rows.add(row)
        }
        return rows
    }

    private fun looksLikeCsv(text: String): Boolean {
        val first = text.lineSequence().firstOrNull()?.lowercase(Locale.US) ?: return false
        if (!first.contains(',')) return false
        val hasLat = Regex("(^|,)\\s*(latitude|lat|y)\\s*(,|$)").containsMatchIn(first)
        val hasLng = Regex("(^|,)\\s*(longitude|lng|lon|x)\\s*(,|$)").containsMatchIn(first)
        return hasLat && hasLng
    }

    private data class CsvParse(val points: List<TrackPoint>, val skipped: Int, val dataRows: Int)

    private fun parseCsvDetailed(text: String): CsvParse {
        val rows = csvRows(text)
        if (rows.isEmpty()) throw IllegalArgumentException("CSV 缺少表头")
        val header = rows[0].map { it.trim().lowercase(Locale.US) }
        fun col(names: List<String>): Int {
            for (n in names) header.indexOf(n).let { if (it >= 0) return it }
            return -1
        }
        val iLat = col(listOf("latitude", "lat", "y"))
        val iLng = col(listOf("longitude", "lng", "lon", "long", "x"))
        val iTime = col(listOf("iso_time", "time", "timestamp", "tst", "datetime", "date"))
        if (iLat < 0 || iLng < 0) throw IllegalArgumentException("CSV 表头缺少纬度/经度列")
        val iAcc = col(listOf("accuracy"))
        val iAlt = col(listOf("altitude", "ele", "elevation"))
        val iSpeed = col(listOf("speed", "velocity"))
        val iKind = col(listOf("kind", "point_type"))
        val iSegment = col(listOf("segment", "segment_id"))
        val iName = col(listOf("name", "title"))
        val iMeta = col(listOf("meta", "metadata"))
        val out = ArrayList<TrackPoint>(rows.size - 1)
        var skipped = 0
        val maxNeeded = maxOf(iLat, iLng, iTime, 0)
        for (r in 1 until rows.size) {
            val cols = rows[r]
            if (cols.size <= maxNeeded) { skipped++; continue }
            val lat = cols[iLat].trim().toDoubleOrNull()
            val lng = cols[iLng].trim().toDoubleOrNull()
            if (lat == null || lng == null || !lat.isFinite() || !lng.isFinite()) { skipped++; continue }
            val time = if (iTime >= 0) parseTimestamp(cols[iTime].trim()) else null
            if (iTime >= 0 && cols[iTime].trim().isNotEmpty() && !cols[iTime].trim().equals("null", true) && time == null) {
                skipped++; continue
            }
            val acc = if (iAcc >= 0) cols.getOrNull(iAcc)?.trim()?.toDoubleOrNull() else null
            val alt = if (iAlt >= 0) cols.getOrNull(iAlt)?.trim()?.toDoubleOrNull() else null
            val spd = if (iSpeed >= 0) cols.getOrNull(iSpeed)?.trim()?.toDoubleOrNull() else null
            val kind = if (iKind >= 0) parsePointKind(cols.getOrNull(iKind)) else null
            val segment = if (iSegment >= 0) cols.getOrNull(iSegment)?.trim()?.takeIf { it.isNotEmpty() } else null
            val name = if (iName >= 0) cols.getOrNull(iName)?.trim()?.takeIf { it.isNotEmpty() } else null
            val meta = if (iMeta >= 0) cols.getOrNull(iMeta)?.trim()?.takeIf { it.isNotEmpty() } else null
            val p = normalizePoint(lat, lng, time, name, acc, alt, spd, kind ?: KIND_TRACK, segment, meta)
            if (p != null) out.add(p) else skipped++
        }
        return CsvParse(out, skipped, rows.size - 1)
    }

    fun parseCsv(text: String): List<TrackPoint> = parseCsvDetailed(text).points

    /**
     * TCX 导入：解析 TrainingCenterDatabase 中的 Trackpoint（Position/Time/Altitude），
     * 按 Activity/Lap 组织，保留分段信息。TCX 是只读交换格式，本应用不提供 TCX 导出。
     */
    fun parseTcx(input: InputStream): List<TrackPoint> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, "UTF-8")
        val out = ArrayList<TrackPoint>()
        var depth = 0
        var inTrackpoint = false
        var trackpointDepth = 0
        var activeTag: String? = null
        val sb = StringBuilder()
        var lat: Double? = null
        var lng: Double? = null
        var timeStr: String? = null
        var altStr: String? = null
        var segment: String? = null
        var lapSeq = 0
        var trackSeq = 0
        var rootSeen = false
        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                val rawName = parser.name ?: ""
                val tag = rawName.substringAfter(':')
                when (event) {
                    XmlPullParser.START_TAG -> {
                        if (depth == 0) {
                            if (rootSeen) throw IllegalArgumentException("TCX 存在多个根节点")
                            rootSeen = true
                            if (!tag.equals("TrainingCenterDatabase", true)) throw IllegalArgumentException("不是有效的 TCX：根节点为 <$tag>")
                        }
                        if (tag == "Lap") { lapSeq++; trackSeq = 0 }
                        if (tag == "Track") { trackSeq++; segment = "tcx:$lapSeq:$trackSeq" }
                        if (tag == "Trackpoint") {
                            inTrackpoint = true
                            trackpointDepth = depth
                            lat = null; lng = null; timeStr = null; altStr = null
                        } else if (inTrackpoint) {
                            activeTag = tag
                            sb.setLength(0)
                        }
                        depth++
                    }
                    XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                        if (inTrackpoint && activeTag != null) sb.append(parser.text ?: "")
                    }
                    XmlPullParser.END_TAG -> {
                        depth--
                        if (inTrackpoint && tag == activeTag) {
                            val text = sb.toString().trim()
                            when (tag) {
                                "LatitudeDegrees" -> lat = text.toDoubleOrNull()
                                "LongitudeDegrees" -> lng = text.toDoubleOrNull()
                                "Time" -> if (timeStr == null) timeStr = text
                                "AltitudeMeters" -> if (altStr == null) altStr = text
                            }
                            activeTag = null
                        }
                        if (tag == "Trackpoint" && inTrackpoint) {
                            normalizePoint(
                                lat, lng, parseTimestamp(timeStr), null, null,
                                altStr?.toDoubleOrNull(), null, KIND_TRACK, segment, null
                            )?.let { out.add(it) }
                            inTrackpoint = false
                        }
                    }
                }
                event = parser.next()
            }
            if (!rootSeen) throw IllegalArgumentException("TCX 文件为空或缺少根节点")
            if (depth != 0) throw IllegalArgumentException("TCX XML 不完整：存在未闭合标签")
        } catch (t: Throwable) {
            if (t is IllegalArgumentException) throw t
            throw IllegalArgumentException("TCX XML 不完整或格式错误：${t.message ?: "解析失败"}", t)
        }
        return out
    }

    private const val MAX_TEXT_BYTES = 48 * 1024 * 1024

    private fun readLimitedText(input: InputStream): String {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            total += n
            if (total > MAX_TEXT_BYTES) throw IllegalArgumentException("文件过大（超过 48MB 文本解析上限），请拆分后导入")
            buf.write(chunk, 0, n)
        }
        return String(buf.toByteArray(), Charsets.UTF_8).removePrefix("\uFEFF")
    }

    private fun parseBackupObject(root: JSONObject): ParseOutcome {
        val version = root.optInt("version", -1)
        if (version <= 0) return ParseOutcome.ParseError("备份缺少有效的 version 字段")
        if (version > BackupFormat.VERSION) return ParseOutcome.ParseError("不支持更高版本的备份文件（v$version）")
        val arr = root.optJSONArray("points") ?: return ParseOutcome.ParseError("备份缺少 points 数组")
        val scope = root.optString("scope", BackupFormat.FULL).ifBlank { BackupFormat.FULL }
        if (scope != BackupFormat.FULL && scope != BackupFormat.INCREMENTAL) {
            return ParseOutcome.ParseError("备份 scope 无效：$scope")
        }
        val exportedAt = root.optString("exportedAt", "").takeIf { it.isNotBlank() && it != "null" }
        val out = ArrayList<BackupPoint>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: return ParseOutcome.ParseError("备份第 ${i + 1} 个点位不是对象")
            val lat = o.doubleOrNull("lat") ?: o.doubleOrNull("latitude")
            val lng = o.doubleOrNull("lng") ?: o.doubleOrNull("longitude") ?: o.doubleOrNull("lon")
            if (lat == null || lng == null || lat !in -90.0..90.0 || lng !in -180.0..180.0) {
                return ParseOutcome.ParseError("备份第 ${i + 1} 个点位坐标无效")
            }
            val time: Long? = if (!o.has("time") || o.isNull("time")) {
                null
            } else {
                val raw = o.opt("time")
                val t = when (raw) {
                    is Number -> raw.toLong()
                    is String -> raw.trim().toLongOrNull()
                    else -> null
                } ?: return ParseOutcome.ParseError("备份第 ${i + 1} 个点位时间无效")
                if (t <= 0L) return ParseOutcome.ParseError("备份第 ${i + 1} 个点位时间无效") else t
            }
            val kindRaw = o.stringOrNull("kind") ?: KIND_TRACK
            val kind = parsePointKind(kindRaw)
                ?: return ParseOutcome.ParseError("备份第 ${i + 1} 个点位 kind 无效：$kindRaw")
            val meta = o.optJSONObject("meta")?.toString() ?: o.stringOrNull("meta")
            val p = normalizePoint(
                lat, lng, time,
                o.stringOrNull("name"),
                o.doubleOrNull("accuracy"),
                o.doubleOrNull("altitude"),
                o.doubleOrNull("velocity") ?: o.doubleOrNull("speed"),
                kind,
                o.stringOrNull("segment") ?: o.stringOrNull("segment_id"),
                meta
            ) ?: return ParseOutcome.ParseError("备份第 ${i + 1} 个点位字段无效")
            val sourceId = (o.optString("sourceId", "").ifBlank { o.optString("source_id", "") })
                .ifBlank { "backup_v$version" }
            val key = o.optString("key", "").ifBlank { p.key }
            out.add(BackupPoint(p, sourceId, key))
        }
        val recordCount = if (root.has("recordCount") && !root.isNull("recordCount")) root.optInt("recordCount", -1) else null
        if (recordCount != null && recordCount != out.size) {
            return ParseOutcome.ParseError("备份记录数不一致：声明 $recordCount，实际 ${out.size}")
        }
        val fences = ArrayList<GeofenceZone>()
        val fenceArray = root.optJSONArray("geofences")
        if (fenceArray != null) {
            for (i in 0 until fenceArray.length()) {
                val o = fenceArray.optJSONObject(i) ?: return ParseOutcome.ParseError("备份第 ${i + 1} 个围栏不是对象")
                val id = o.stringOrNull("id") ?: return ParseOutcome.ParseError("备份第 ${i + 1} 个围栏缺少 id")
                val name = o.stringOrNull("name") ?: return ParseOutcome.ParseError("备份第 ${i + 1} 个围栏缺少名称")
                val lat = o.doubleOrNull("lat")
                val lng = o.doubleOrNull("lng")
                val radius = o.optInt("radiusMeters", -1)
                if (lat == null || lng == null || lat !in -90.0..90.0 || lng !in -180.0..180.0 || radius !in 30..2000) {
                    return ParseOutcome.ParseError("备份第 ${i + 1} 个围栏坐标或半径无效")
                }
                fences += GeofenceZone(id, name, lat, lng, radius,
                    enabled = o.optBoolean("enabled", true),
                    pauseRecording = o.optBoolean("pauseRecording", true),
                    createdAt = o.optLong("createdAt", 0L))
            }
            if (fences.map { it.id }.distinct().size != fences.size) return ParseOutcome.ParseError("备份围栏 id 重复")
        }
        val checksumRaw = root.optString("checksum", "").takeIf { it.isNotBlank() && it != "null" }
        var checksumVerified = false
        if (version >= BackupFormat.VERSION) {
            if (recordCount == null) return ParseOutcome.ParseError("v$version 备份缺少 recordCount")
            if (checksumRaw == null) return ParseOutcome.ParseError("v$version 备份缺少 checksum")
            val actual = BackupFormat.checksum(out, fences)
            if (!actual.equals(checksumRaw, ignoreCase = true)) {
                return ParseOutcome.ParseError("备份 SHA-256 摘要校验失败，文件可能损坏或被修改")
            }
            checksumVerified = true
        } else if (checksumRaw != null) {
            val actual = BackupFormat.checksum(out)
            if (!actual.equals(checksumRaw, ignoreCase = true)) {
                return ParseOutcome.ParseError("旧版备份摘要校验失败")
            }
            checksumVerified = true
        }
        val meta = BackupMetadata(version, exportedAt, scope, recordCount ?: out.size, checksumRaw, checksumVerified)
        val doc = BackupDocument(out, meta, fences)
        val parsed = ParsedFile(out.map { it.point }, metadata = meta, backup = doc)
        return if (out.isEmpty()) ParseOutcome.ValidEmpty(parsed) else ParseOutcome.Success(parsed)
    }

    private fun parseJsonOutcome(clean: String): ParseOutcome {
        val root = try {
            val tokener = JSONTokener(clean)
            val value = tokener.nextValue()
            // 合法 GeoJSON 常以换行结尾；nextClean() 会跳过空白并在 EOF 返回 0，
            // 仅当仍有非空白字符时才判定为尾部多余内容。
            if (tokener.nextClean() != '\u0000') throw IllegalArgumentException("JSON 尾部存在多余内容或文件不完整")
            value
        } catch (t: Throwable) {
            return ParseOutcome.ParseError("JSON 解析失败（可能被截断）：${t.message ?: "格式错误"}")
        }
        if (root is JSONArray) {
            val out = ArrayList<TrackPoint>()
            var skipped = 0
            for (i in 0 until root.length()) {
                val p = root.optJSONObject(i)?.let { jsonPoint(it) }
                if (p != null) out.add(p) else skipped++
            }
            if (out.isEmpty() && root.length() == 0) return ParseOutcome.ValidEmpty()
            if (out.isEmpty()) return ParseOutcome.ParseError("JSON 数组中没有有效点位（跳过 $skipped 条）")
            return ParseOutcome.Success(ParsedFile(out, skipped = skipped))
        }
        if (root !is JSONObject) return ParseOutcome.ParseError("无法识别的 JSON 结构")
        if (root.optString("format") == BackupFormat.FORMAT) return parseBackupObject(root)
        if (root.has("version") && root.has("points") && root.has("format")) {
            return ParseOutcome.ParseError("不支持的备份格式：${root.optString("format")}")
        }
        if (root.optString("type") == "FeatureCollection" || root.has("features")) {
            val features = root.optJSONArray("features")
                ?: return ParseOutcome.ParseError("GeoJSON 缺少 features 数组")
            val out = ArrayList<TrackPoint>()
            var skipped = 0
            for (i in 0 until features.length()) {
                val f = features.optJSONObject(i)
                val geom = f?.optJSONObject("geometry")
                val coords = if (geom != null && geom.optString("type").equals("Point", true)) geom.optJSONArray("coordinates") else null
                if (f == null || geom == null || coords == null || coords.length() < 2) { skipped++; continue }
                val lng = coords.optDouble(0, Double.NaN).takeIf { it.isFinite() }
                val lat = coords.optDouble(1, Double.NaN).takeIf { it.isFinite() }
                val props = f.optJSONObject("properties") ?: JSONObject()
                val time = parseTimestamp(
                    props.opt("iso_time") ?: props.opt("time") ?: props.opt("timestamp")
                        ?: props.opt("tst") ?: props.opt("datetime") ?: props.opt("date")
                )
                val altitude = props.doubleOrNull("altitude")
                    ?: if (coords.length() > 2) coords.optDouble(2, Double.NaN).takeIf { it.isFinite() } else null
                val kind = parsePointKind(props.stringOrNull("kind") ?: props.stringOrNull("type")) ?: KIND_TRACK
                val segment = props.stringOrNull("segment") ?: props.stringOrNull("segment_id")
                val meta = props.optJSONObject("meta")?.toString() ?: props.stringOrNull("meta")
                val p = normalizePoint(
                    lat, lng, time,
                    props.stringOrNull("name") ?: props.stringOrNull("title"),
                    props.doubleOrNull("accuracy"), altitude,
                    props.doubleOrNull("speed") ?: props.doubleOrNull("velocity"),
                    kind, segment, meta
                )
                if (p != null) out.add(p) else skipped++
            }
            if (features.length() == 0) return ParseOutcome.ValidEmpty()
            if (out.isEmpty()) return ParseOutcome.ParseError("GeoJSON 中没有有效点位（跳过 $skipped 条）")
            return ParseOutcome.Success(ParsedFile(out, skipped = skipped))
        }
        root.optJSONArray("points")?.let { arr ->
            val out = ArrayList<TrackPoint>()
            var skipped = 0
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i)?.let { jsonPoint(it) }
                if (p != null) out.add(p) else skipped++
            }
            if (arr.length() == 0) return ParseOutcome.ValidEmpty()
            if (out.isEmpty()) return ParseOutcome.ParseError("JSON points 中没有有效点位（跳过 $skipped 条）")
            return ParseOutcome.Success(ParsedFile(out, skipped = skipped))
        }
        if (root.optJSONArray("locations") != null || root.optJSONArray("timelineObjects") != null) {
            val out = if (root.optJSONArray("locations") != null) parseGoogleRecords(root) else parseGoogleSemantic(root)
            return if (out.isEmpty()) ParseOutcome.ValidEmpty() else ParseOutcome.Success(ParsedFile(out))
        }
        val looksPoint = root.has("lat") || root.has("latitude") || root.has("latitudeE7") || root.has("lng") || root.has("longitude")
        if (looksPoint) {
            val single = jsonPoint(root) ?: return ParseOutcome.ParseError("单个点位对象字段无效")
            return ParseOutcome.Success(ParsedFile(listOf(single)))
        }
        return ParseOutcome.ParseError("无法识别的 JSON 结构")
    }

    fun parseTextOutcome(text: String, fileName: String): ParseOutcome {
        val name = fileName.lowercase(Locale.US)
        val clean = text.removePrefix("\uFEFF").trimStart()
        try {
            return when {
                name.endsWith(".gpx") || clean.startsWith("<gpx", true) -> {
                    val points = parseGpxInternal(clean.byteInputStream(Charsets.UTF_8), strict = true)
                    if (points.isEmpty()) ParseOutcome.ValidEmpty() else ParseOutcome.Success(ParsedFile(points))
                }
                name.endsWith(".kml") || clean.startsWith("<kml", true) -> {
                    val points = parseKml(clean)
                    if (points.isEmpty()) ParseOutcome.ValidEmpty() else ParseOutcome.Success(ParsedFile(points))
                }
                name.endsWith(".tcx") || clean.startsWith("<TrainingCenterDatabase", true) -> {
                    val points = parseTcx(clean.byteInputStream(Charsets.UTF_8))
                    if (points.isEmpty()) ParseOutcome.ValidEmpty() else ParseOutcome.Success(ParsedFile(points))
                }
                name.endsWith(".csv") || looksLikeCsv(clean) -> {
                    val parsed = parseCsvDetailed(clean)
                    if (parsed.dataRows == 0) ParseOutcome.ValidEmpty()
                    else if (parsed.points.isEmpty()) ParseOutcome.ParseError("CSV 中没有有效点位（跳过 ${parsed.skipped} 行）")
                    else ParseOutcome.Success(ParsedFile(parsed.points, skipped = parsed.skipped))
                }
                clean.startsWith("{") || clean.startsWith("[") -> parseJsonOutcome(clean)
                clean.startsWith("<") -> ParseOutcome.ParseError("不支持的 XML 轨迹格式")
                else -> ParseOutcome.ParseError("不支持或无法识别的文件格式")
            }
        } catch (t: Throwable) {
            return ParseOutcome.ParseError(t.message ?: "文件解析失败")
        }
    }

    fun parseStreamOutcome(input: InputStream, fileName: String): ParseOutcome {
        val name = fileName.lowercase(Locale.US)
        try {
            if (name.endsWith(".gpx")) {
                val points = parseGpxInternal(input, strict = true)
                return if (points.isEmpty()) ParseOutcome.ValidEmpty() else ParseOutcome.Success(ParsedFile(points))
            }
            if (name.endsWith(".tcx")) {
                val points = parseTcx(input)
                return if (points.isEmpty()) ParseOutcome.ValidEmpty() else ParseOutcome.Success(ParsedFile(points))
            }
            val text = readLimitedText(input)
            return parseTextOutcome(text, fileName)
        } catch (t: Throwable) {
            return ParseOutcome.ParseError(t.message ?: "文件解析失败")
        }
    }

    fun parseBackupText(text: String): ParseOutcome = parseJsonOutcome(text.removePrefix("\uFEFF").trimStart())

    fun parseBackupStream(input: InputStream): ParseOutcome {
        return try {
            parseBackupText(readLimitedText(input))
        } catch (t: Throwable) {
            ParseOutcome.ParseError(t.message ?: "读取备份失败")
        }
    }

    /** 进程内去重，避免同一文件内重复坐标；保留首个有效记录，轨迹点不会被离散点覆盖。 */
    fun dedupWithinFile(points: List<TrackPoint>): List<TrackPoint> {
        val byKey = LinkedHashMap<String, TrackPoint>(points.size * 2)
        for (p in points) {
            val old = byKey[p.key]
            if (old == null) {
                byKey[p.key] = p
            } else if (old.kind == KIND_UNKNOWN && p.kind != KIND_UNKNOWN) {
                byKey[p.key] = p
            }
        }
        return ArrayList(byKey.values)
    }
}
