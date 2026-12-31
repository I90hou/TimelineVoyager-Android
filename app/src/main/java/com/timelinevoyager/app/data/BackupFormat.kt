// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.data

import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant

/** 完整备份中的一个点位，保留来源与存储键，供完整恢复原样写回。 */
data class BackupPoint(
    val point: TrackPoint,
    val sourceId: String,
    val key: String
)

data class BackupMetadata(
    val version: Int = 1,
    val exportedAt: String? = null,
    val scope: String = "full",
    val recordCount: Int? = null,
    val checksum: String? = null,
    val checksumVerified: Boolean = false,
    val source: String = "timelinevoyager-backup"
)

data class BackupDocument(
    val points: List<BackupPoint>,
    val metadata: BackupMetadata,
    val geofences: List<GeofenceZone> = emptyList()
)

data class BackupPreview(
    val exportedAt: String?,
    val total: Int,
    val kindCounts: Map<String, Int>,
    val timeStart: Long?,
    val timeEnd: Long?,
    val scope: String,
    val version: Int,
    val integrityOk: Boolean,
    val integrityNote: String
)

sealed class ParseOutcome {
    data class Success(val file: ParsedFile) : ParseOutcome()
    data class ValidEmpty(val file: ParsedFile = ParsedFile(emptyList())) : ParseOutcome()
    data class ParseError(val reason: String) : ParseOutcome()
}

/** TimelineVoyager JSON 备份的规范序列化与完整性摘要。 */
object BackupFormat {
    const val FORMAT = "timelinevoyager-backup"
    const val VERSION = 3
    const val CHECKSUM_VERSION = 2
    const val LEGACY_VERSION = 1
    const val FULL = "full"
    const val INCREMENTAL = "incremental"

    fun canonicalPoint(bp: BackupPoint): String {
        val p = bp.point
        return buildString(256) {
            append("sourceId=").append(JSONObject.quote(bp.sourceId)).append('|')
            append("key=").append(JSONObject.quote(bp.key)).append('|')
            append("lat=").append(p.lat.toString()).append('|')
            append("lng=").append(p.lng.toString()).append('|')
            append("time=").append(p.time?.toString() ?: "null").append('|')
            append("name=").append(p.name?.let { JSONObject.quote(it) } ?: "null").append('|')
            append("accuracy=").append(p.accuracy?.toString() ?: "null").append('|')
            append("altitude=").append(p.altitude?.toString() ?: "null").append('|')
            append("velocity=").append(p.velocity?.toString() ?: "null").append('|')
            append("kind=").append(JSONObject.quote(p.kind)).append('|')
            append("segment=").append(p.segment?.let { JSONObject.quote(it) } ?: "null").append('|')
            append("meta=").append(p.meta?.let { JSONObject.quote(it) } ?: "null")
        }
    }

    fun newDigest(): MessageDigest = MessageDigest.getInstance("SHA-256")

    fun digestPoint(md: MessageDigest, p: BackupPoint) {
        md.update(canonicalPoint(p).toByteArray(Charsets.UTF_8))
        md.update('\n'.code.toByte())
    }

    fun finishDigest(md: MessageDigest): String =
        md.digest().joinToString("") { "%02x".format(it) }

    fun checksum(points: Iterable<BackupPoint>): String {
        val md = newDigest()
        for (p in points) digestPoint(md, p)
        return finishDigest(md)
    }

    fun checksum(points: Iterable<BackupPoint>, geofences: Iterable<GeofenceZone>): String {
        val md = newDigest()
        for (p in points) digestPoint(md, p)
        geofences.sortedBy { it.id }.forEach { digestGeofence(md, it) }
        return finishDigest(md)
    }

    fun digestGeofence(md: MessageDigest, zone: GeofenceZone) {
        val row = listOf(zone.id, zone.name, zone.lat.toString(), zone.lng.toString(), zone.radiusMeters.toString(),
            zone.enabled.toString(), zone.pauseRecording.toString(), zone.createdAt.toString()).joinToString("|")
        md.update("geofence=$row\n".toByteArray(Charsets.UTF_8))
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun isoNow(): String = Instant.now().toString()

    fun preview(points: List<BackupPoint>, meta: BackupMetadata): BackupPreview {
        val kinds = points.groupingBy { it.point.kind }.eachCount().toSortedMap()
        val times = points.mapNotNull { it.point.time }
        val integrityOk = when {
            meta.version >= CHECKSUM_VERSION -> meta.checksumVerified
            else -> true
        }
        val note = when {
            meta.version >= CHECKSUM_VERSION && meta.checksumVerified -> "SHA-256 摘要校验通过"
            meta.version >= CHECKSUM_VERSION -> "SHA-256 摘要校验失败"
            else -> "旧版 v${meta.version} 备份无完整性摘要，仅完成结构校验"
        }
        return BackupPreview(
            exportedAt = meta.exportedAt,
            total = points.size,
            kindCounts = kinds,
            timeStart = times.minOrNull(),
            timeEnd = times.maxOrNull(),
            scope = meta.scope,
            version = meta.version,
            integrityOk = integrityOk,
            integrityNote = note
        )
    }
}
