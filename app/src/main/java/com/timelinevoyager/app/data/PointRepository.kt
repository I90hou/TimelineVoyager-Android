// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.data

import android.content.Context
import java.io.OutputStream

class PointRepository(private val context: Context) {

    internal val db = DataOperationLock.withLock { PointDatabase(context) }
    private val prefs = context.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE)
    val settings = SettingsStore(context)

    fun loadAll(): List<TrackPoint> = db.readAll()

    fun years(): List<Int> = db.years()

    fun countAll(): Int = db.count()

    fun geofencesForExport(): List<GeofenceZone> = db.geofences()

    fun datasetUpdatedAt(): Long = prefs.getLong("dataset_updated_at", 0L)

    fun forEachRecord(action: (StoredPoint) -> Unit) = db.forEachRecord(action)

    fun summary(): DataSummary {
        val s = db.summary()
        return DataSummary(
            pointCount = s.count,
            label = prefs.getString("dataset_label", null),
            fileCount = prefs.getInt("dataset_file_count", 0),
            updatedAt = prefs.getLong("dataset_updated_at", 0L).takeIf { it > 0 },
            untimedCount = s.untimed,
            discreteCount = s.discrete,
            timeStart = s.start,
            timeEnd = s.end
        )
    }

    /** 导入增量合并：写入 manual_import 来源，按 (source_id, key) 去重；不覆盖既有来源的数据。 */
    fun merge(
        rawPoints: List<TrackPoint>,
        label: String? = null,
        countFiles: Int = 1,
        sourceId: String = SOURCE_MANUAL,
        skipExistingAcrossSources: Boolean = false
    ): MergeResult {
        val deduped = Importers.dedupWithinFile(rawPoints)
        val points = prefixSegments(deduped, "m:" + System.nanoTime().toString(36))
        val added = db.insertIncremental(points, sourceId, skipExistingAcrossSources)
        val skipped = points.size - added
        val now = System.currentTimeMillis()
        if (points.isNotEmpty()) {
            val edit = prefs.edit()
            if (added > 0) {
                val oldLabel = prefs.getString("dataset_label", null)
                val newLabel = when {
                    label.isNullOrBlank() -> oldLabel
                    oldLabel.isNullOrBlank() -> label
                    oldLabel == label -> oldLabel
                    else -> label
                }
                edit.putString("dataset_label", newLabel)
                edit.putInt("dataset_file_count", prefs.getInt("dataset_file_count", 0) + countFiles)
                edit.putLong("dataset_updated_at", now)
            }
            edit.apply()
        }
        return MergeResult(total = points.size, added = added, skipped = skipped)
    }

    private fun prefixSegments(points: List<TrackPoint>, token: String): List<TrackPoint> {
        if (points.none { it.segment != null }) return points
        return points.map { if (it.segment != null) it.copy(segment = "$token|${it.segment}") else it }
    }

    /** 文件夹全量导入：用最新完整快照整体替换本地全部点位，写入独立的文件夹导入来源。 */
    fun replaceAll(rawPoints: List<TrackPoint>, label: String? = null): Int {
        val deduped = Importers.dedupWithinFile(rawPoints)
        val points = prefixSegments(deduped, "f:" + System.nanoTime().toString(36))
        db.replaceAll(points, SOURCE_FOLDER)
        val now = System.currentTimeMillis()
        val edit = prefs.edit()
        if (points.isEmpty()) {
            edit.remove("dataset_label").remove("dataset_file_count").remove("dataset_updated_at")
        } else {
            if (!label.isNullOrBlank()) edit.putString("dataset_label", label)
            edit.putInt("dataset_file_count", 1)
            edit.putLong("dataset_updated_at", now)
        }
        edit.apply()
        return points.size
    }

    /** 从完整 JSON 备份恢复：保留原 source_id/key/segment/meta 等全部字段，事务内校验记录数。 */
    fun restoreBackup(document: BackupDocument): Int {
        db.replaceAllRecords(document.points, document.geofences)
        val meta = document.metadata
        val edit = prefs.edit()
        if (document.points.isEmpty()) {
            edit.remove("dataset_label").remove("dataset_file_count").remove("dataset_updated_at")
        } else {
            if (meta.exportedAt != null) edit.putString("dataset_label", "备份恢复 ${meta.exportedAt}")
            edit.putInt("dataset_file_count", 1)
            edit.putLong("dataset_updated_at", System.currentTimeMillis())
        }
        edit.apply()
        return document.points.size
    }

    fun clearAll() {
        db.clear()
        LocalDataResidue.clear(context)
        prefs.edit()
            .remove("dataset_label")
            .remove("dataset_file_count")
            .remove("dataset_updated_at")
            .apply()
    }

    /** 通用导出入口：复用同一流式数据访问与格式实现。 */
    fun export(format: String, out: OutputStream, onlyNew: Boolean = false): ExportWriteResult =
        Exporters.write(format, out, db, onlyNew)

    /** 兼容原有调用：导出全部点位为 GeoJSON。 */
    fun writeGeoJson(out: OutputStream): Int = Exporters.writeGeoJson(out, db).count
}
