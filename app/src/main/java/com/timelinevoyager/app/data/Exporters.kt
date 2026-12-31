// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.data

import org.json.JSONObject
import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.time.Instant
import java.util.Locale

/** 导出格式标识：json（完整/增量备份）、geojson、gpx、csv。 */
object ExportFormat {
    const val JSON = "json"
    const val GEOJSON = "geojson"
    const val GPX = "gpx"
    const val CSV = "csv"

    const val MODE_FULL = "full"
    const val MODE_INCREMENTAL = "incremental"

    val ALL = listOf(JSON, GEOJSON, GPX, CSV)

    fun label(format: String): String = when (format) {
        JSON -> "JSON"
        GEOJSON -> "GeoJSON"
        GPX -> "GPX"
        CSV -> "CSV"
        else -> format.uppercase(Locale.US)
    }

    fun mime(format: String): String = when (format) {
        JSON -> "application/json"
        GEOJSON -> "application/geo+json"
        GPX -> "application/gpx+xml"
        CSV -> "text/csv"
        else -> "application/octet-stream"
    }

    fun extension(format: String): String = when (format) {
        JSON -> "json"
        GEOJSON -> "geojson"
        GPX -> "gpx"
        CSV -> "csv"
        else -> "txt"
    }
}

data class ExportWriteResult(val count: Int, val maxRowId: Long)

/**
 * 通用导出器：全部复用 PointDatabase 的流式遍历与既有数据模型，不重复实现解析逻辑。
 * 只有 JSON 备份会返回有效 maxRowId，调用方据此把已成功写入的点位标记为“已备份”，以支持“仅新增”增量备份。
 */
object Exporters {

    private fun iso(time: Long?): String? = time?.let { Instant.ofEpochMilli(it).toString() }

    fun write(format: String, out: OutputStream, db: PointDatabase, onlyNew: Boolean): ExportWriteResult {
        if (format == ExportFormat.JSON && onlyNew) {
            throw IllegalArgumentException("增量 JSON 备份已停用，请使用完整快照备份")
        }
        return when (format) {
            ExportFormat.JSON -> writeJsonBackup(out, db)
            ExportFormat.GEOJSON -> writeGeoJson(out, db)
            ExportFormat.GPX -> writeGpx(out, db)
            ExportFormat.CSV -> writeCsv(out, db)
            else -> throw IllegalArgumentException("不支持的导出格式：$format")
        }
    }

    /**
     * JSON 完整快照 v3：
     * - 每条记录保留 sourceId 与稳定 key，完整恢复可原样写回；
     * - 同时保存地图围栏配置并纳入语义 SHA-256；
     * - 第一遍统计记录数并计算语义 SHA-256，第二遍流式写出点位，避免大库全部载入内存；
     * - 写入前后记录数不一致时抛异常，由调用方删除临时文件并保留旧备份。
     */
    fun writeJsonBackup(out: OutputStream, db: PointDatabase): ExportWriteResult {
        val md = BackupFormat.newDigest()
        var expected = 0
        db.forEachRecord { rec ->
            BackupFormat.digestPoint(md, BackupPoint(rec.point, rec.sourceId, rec.key))
            expected++
        }
        val geofences = db.geofences()
        geofences.sortedBy { it.id }.forEach { BackupFormat.digestGeofence(md, it) }
        val checksum = BackupFormat.finishDigest(md)
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8), 64 * 1024)
        val exportedAt = Instant.now().toString()
        writer.write("{\"format\":\"${BackupFormat.FORMAT}\",\"version\":${BackupFormat.VERSION},\"exportedAt\":")
        writer.write(JSONObject.quote(exportedAt))
        writer.write(",\"scope\":\"${BackupFormat.FULL}\",\"recordCount\":")
        writer.write(expected.toString())
        writer.write(",\"checksum\":")
        writer.write(JSONObject.quote(checksum))
        writer.write(",\"points\":[")
        var first = true
        var count = 0
        db.forEachRecord { rec ->
            val p = rec.point
            if (!first) writer.write(",")
            first = false
            count++
            writer.write("{\"lat\":")
            writer.write(p.lat.toString())
            writer.write(",\"lng\":")
            writer.write(p.lng.toString())
            writer.write(",\"time\":")
            if (p.time != null) writer.write(p.time.toString()) else writer.write("null")
            writer.write(",\"name\":")
            if (p.name != null) writer.write(JSONObject.quote(p.name)) else writer.write("null")
            writer.write(",\"accuracy\":")
            if (p.accuracy != null) writer.write(p.accuracy.toString()) else writer.write("null")
            writer.write(",\"altitude\":")
            if (p.altitude != null) writer.write(p.altitude.toString()) else writer.write("null")
            writer.write(",\"velocity\":")
            if (p.velocity != null) writer.write(p.velocity.toString()) else writer.write("null")
            writer.write(",\"kind\":")
            writer.write(JSONObject.quote(p.kind))
            writer.write(",\"segment\":")
            if (p.segment != null) writer.write(JSONObject.quote(p.segment)) else writer.write("null")
            writer.write(",\"meta\":")
            if (p.meta != null) writer.write(JSONObject.quote(p.meta)) else writer.write("null")
            writer.write(",\"sourceId\":")
            writer.write(JSONObject.quote(rec.sourceId))
            writer.write(",\"key\":")
            writer.write(JSONObject.quote(rec.key))
            writer.write("}")
        }
        writer.write("],\"geofences\":[")
        geofences.forEachIndexed { index, zone ->
            if (index > 0) writer.write(",")
            writer.write("{\"id\":${JSONObject.quote(zone.id)},\"name\":${JSONObject.quote(zone.name)},\"lat\":${zone.lat},\"lng\":${zone.lng},\"radiusMeters\":${zone.radiusMeters},\"enabled\":${zone.enabled},\"pauseRecording\":${zone.pauseRecording},\"createdAt\":${zone.createdAt}}")
        }
        writer.write("]}")
        writer.flush()
        if (count != expected) throw IllegalStateException("导出期间数据发生变化：期望 $expected 条，实际写出 $count 条")
        return ExportWriteResult(count, 0L)
    }

    fun writeGeoJson(out: OutputStream, db: PointDatabase): ExportWriteResult {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8), 64 * 1024)
        writer.write("{\"type\":\"FeatureCollection\",\"name\":\"TimelineVoyager\",\"exportedAt\":")
        writer.write(JSONObject.quote(Instant.now().toString()))
        writer.write(",\"features\":[")
        var first = true
        var count = 0
        db.forEachPoint { p ->
            if (!first) writer.write(",")
            first = false
            count++
            writer.write("{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[")
            writer.write(p.lng.toString()); writer.write(","); writer.write(p.lat.toString())
            if (p.altitude != null) { writer.write(","); writer.write(p.altitude.toString()) }
            writer.write("]},\"properties\":{\"time\":")
            if (p.time != null) writer.write(JSONObject.quote(iso(p.time)!!)) else writer.write("null")
            writer.write(",\"timestamp\":")
            if (p.time != null) writer.write(p.time.toString()) else writer.write("null")
            writer.write(",\"name\":")
            if (p.name != null) writer.write(JSONObject.quote(p.name)) else writer.write("null")
            writer.write(",\"accuracy\":")
            if (p.accuracy != null) writer.write(p.accuracy.toString()) else writer.write("null")
            writer.write(",\"altitude\":")
            if (p.altitude != null) writer.write(p.altitude.toString()) else writer.write("null")
            writer.write(",\"speed\":")
            if (p.velocity != null) writer.write(p.velocity.toString()) else writer.write("null")
            writer.write(",\"kind\":")
            writer.write(JSONObject.quote(p.kind))
            writer.write(",\"segment\":")
            if (p.segment != null) writer.write(JSONObject.quote(p.segment)) else writer.write("null")
            writer.write(",\"meta\":")
            if (p.meta != null) writer.write(JSONObject.quote(p.meta)) else writer.write("null")
            writer.write("}}")
        }
        writer.write("]}")
        writer.flush()
        return ExportWriteResult(count, 0L)
    }

    private fun xmlEscape(s: String): String = buildString(s.length + 8) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun writeGpxPoint(writer: BufferedWriter, tag: String, p: TrackPoint, indent: String) {
        writer.write(indent); writer.write("<"); writer.write(tag)
        writer.write(" lat=\""); writer.write(String.format(Locale.US, "%.7f", p.lat))
        writer.write("\" lon=\""); writer.write(String.format(Locale.US, "%.7f", p.lng)); writer.write("\">")
        if (p.altitude != null) writer.write("<ele>${p.altitude}</ele>")
        if (p.time != null) writer.write("<time>${iso(p.time)}</time>")
        if (!p.name.isNullOrBlank()) writer.write("<name>${xmlEscape(p.name)}</name>")
        if (p.accuracy != null) {
            // GPX 1.1 不允许在 trkpt/wpt 直接放 accuracy；放进标准 extensions 以保持严格 schema 兼容。
            writer.write("<extensions><tv:accuracy>${p.accuracy}</tv:accuracy></extensions>")
        }
        writer.write("</$tag>")
        writer.write("\n")
    }

    /** GPX 1.1 导出：离散点导出为 wpt 或单点 photo 轨迹，普通轨迹按相邻分段切分为独立 trkseg，避免误连线。 */
    fun writeGpx(out: OutputStream, db: PointDatabase): ExportWriteResult {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8), 64 * 1024)
        writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        writer.write("<gpx version=\"1.1\" creator=\"TimelineVoyager\" xmlns=\"http://www.topografix.com/GPX/1/1\" xmlns:tv=\"urn:timelinevoyager:gpx:extensions\">\n")
        writer.write("<metadata><name>TimelineVoyager</name><time>${Instant.now()}</time></metadata>\n")
        var count = 0
        var openTrk = false
        var openSeg = false
        var currentSegKey: String? = null

        fun closeSeg() {
            if (openSeg) { writer.write("</trkseg>\n"); openSeg = false }
        }
        fun closeTrk() {
            closeSeg()
            if (openTrk) { writer.write("</trk>\n"); openTrk = false; currentSegKey = null }
        }

        db.forEachPoint { p ->
            count++
            if (p.isDiscrete) {
                closeTrk()
                when {
                    p.kind == KIND_PHOTO -> {
                        writer.write("<trk><name>${xmlEscape(p.name ?: "Photo")}</name><type>photo-location-connection</type><trkseg>\n")
                        writeGpxPoint(writer, "trkpt", p, "  ")
                        writer.write("</trkseg></trk>\n")
                    }
                    p.kind == KIND_WAYPOINT -> writeGpxPoint(writer, "wpt", p, "")
                    else -> {
                        // 无时间的普通轨迹点：单点轨迹保留为 track 类型，不误标为 waypoint
                        writer.write("<trk><name>TimelineVoyager</name><trkseg>\n")
                        writeGpxPoint(writer, "trkpt", p, "  ")
                        writer.write("</trkseg></trk>\n")
                    }
                }
            } else {
                val key = p.segment ?: ""
                if (!openTrk || currentSegKey != key) {
                    closeTrk()
                    writer.write("<trk><name>TimelineVoyager</name><trkseg>\n")
                    openTrk = true
                    openSeg = true
                    currentSegKey = key
                }
                writeGpxPoint(writer, "trkpt", p, "  ")
            }
        }
        closeTrk()
        writer.write("</gpx>\n")
        writer.flush()
        return ExportWriteResult(count, 0L)
    }

    private fun csvField(s: String?): String {
        if (s == null) return ""
        val needsQuote = s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuote) "\"" + s.replace("\"", "\"\"") + "\"" else s
    }

    /** CSV 导出：列名与 Importers.parseCsv 对齐，可直接再次导入。 */
    fun writeCsv(out: OutputStream, db: PointDatabase): ExportWriteResult {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8), 64 * 1024)
        writer.write("latitude,longitude,iso_time,time,name,accuracy,altitude,velocity,kind,segment,meta\n")
        var count = 0
        db.forEachPoint { p ->
            count++
            writer.write(String.format(Locale.US, "%.7f", p.lat)); writer.write(",")
            writer.write(String.format(Locale.US, "%.7f", p.lng)); writer.write(",")
            writer.write(csvField(iso(p.time))); writer.write(",")
            writer.write(p.time?.toString() ?: ""); writer.write(",")
            writer.write(csvField(p.name)); writer.write(",")
            writer.write(p.accuracy?.toString() ?: ""); writer.write(",")
            writer.write(p.altitude?.toString() ?: ""); writer.write(",")
            writer.write(p.velocity?.toString() ?: ""); writer.write(",")
            writer.write(csvField(p.kind)); writer.write(",")
            writer.write(csvField(p.segment)); writer.write(",")
            writer.write(csvField(p.meta)); writer.write("\n")
        }
        writer.flush()
        return ExportWriteResult(count, 0L)
    }
}
