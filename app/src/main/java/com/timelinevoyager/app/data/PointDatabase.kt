// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.timelinevoyager.app.diagnostics.AppLog

data class StoredPoint(
    val point: TrackPoint,
    val sourceId: String,
    val key: String
)

/** SQLite 中的当前采样状态行（每个 source 一行）。 */
data class SamplingStateRecord(
    val sourceId: String,
    val sessionId: String,
    val stateJson: String,
    val stateVersion: Long,
    val updatedAt: Long
)

data class SamplingInsertOutcome(
    val added: Int,
    val duplicate: Boolean
)

/**
 * 本地轨迹数据库 v7：
 * - points 保存全部轨迹与离散点，以 (source_id, key) 为主键去重；
 * - kind 记录点位类型（track/photo/waypoint/unknown），segment 保留分段，meta 保存扩展元数据；
 * - uploaded 记录点位是否已被 JSON 备份（供“仅新增”增量备份使用，列名沿用旧版本以兼容升级）；
 * - v5 移除旧版同步状态表与远端文件处理表，不删除任何点位。
 */
class PointDatabase(private val context: Context) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private var preUpgradeBackupError: Throwable? = null

    init {
        backupBeforeUpgradeIfNeeded()
    }

    private fun backupBeforeUpgradeIfNeeded() {
        val file = context.getDatabasePath(DB_NAME)
        if (!file.isFile || file.length() <= 0L) return
        val version = try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
        } catch (t: Throwable) {
            preUpgradeBackupError = t
            AppLog.e("DB", "读取数据库版本失败，中止升级", t)
            return
        }
        if (version in 1 until DB_VERSION) {
            try {
                DatabaseBackup.backup(context, "pre-migration-v$version")
            } catch (t: Throwable) {
                preUpgradeBackupError = t
                AppLog.e("DB", "升级前数据库备份失败，将阻止数据库迁移", t)
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        createPointsTable(db)
        db.execSQL("CREATE INDEX idx_points_time ON points(time)")
        db.execSQL("CREATE INDEX idx_points_key ON points(key)")
        createGeofencesTable(db)
        createSamplingStateTable(db)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (db.isReadOnly) return
        createSamplingStateTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        preUpgradeBackupError?.let { throw IllegalStateException("数据库升级前备份失败，已中止迁移", it) }
        if (oldVersion < 2) {
            // v1: points(key PRIMARY KEY, ...) 无 source_id；迁移为 legacy_unassigned，不丢失旧数据
            db.execSQL("ALTER TABLE points RENAME TO points_v1")
            createPointsTable(db)
            db.execSQL(
                "INSERT INTO points(source_id,key,time,lat,lng,name,accuracy,altitude,velocity) " +
                    "SELECT ?, key,time,lat,lng,name,accuracy,altitude,velocity FROM points_v1",
                arrayOf(SOURCE_LEGACY)
            )
            db.execSQL("DROP TABLE points_v1")
            db.execSQL("CREATE INDEX idx_points_time ON points(time)")
        }
        if (oldVersion >= 2 && oldVersion < 3) {
            db.execSQL("ALTER TABLE points ADD COLUMN kind TEXT NOT NULL DEFAULT 'unknown'")
            db.execSQL("ALTER TABLE points ADD COLUMN segment TEXT")
            db.execSQL("ALTER TABLE points ADD COLUMN meta TEXT")
        }
        if (oldVersion >= 2 && oldVersion < 4) {
            db.execSQL("ALTER TABLE points ADD COLUMN uploaded INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 5) {
            // 仅清理旧版同步元数据表，保留 points 全部本地轨迹与离散点
            db.execSQL("DROP TABLE IF EXISTS sync_state")
            db.execSQL("DROP TABLE IF EXISTS webdav_files")
        }
        if (oldVersion < 6) {
            // 全局去重键索引：让后续导入可跨历史来源判断重复点位，不修改已有数据
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_points_key ON points(key)")
        }
        if (oldVersion < 7) createGeofencesTable(db)
        createSamplingStateTable(db)
    }

    private fun createPointsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE points (
                source_id TEXT NOT NULL,
                key TEXT NOT NULL,
                time INTEGER,
                lat REAL NOT NULL,
                lng REAL NOT NULL,
                name TEXT,
                accuracy REAL,
                altitude REAL,
                velocity REAL,
                kind TEXT NOT NULL DEFAULT 'unknown',
                segment TEXT,
                meta TEXT,
                uploaded INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(source_id, key)
            )
            """.trimIndent()
        )
    }

    private fun createGeofencesTable(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS geofences (
                id TEXT PRIMARY KEY NOT NULL,
                name TEXT NOT NULL,
                lat REAL NOT NULL,
                lng REAL NOT NULL,
                radius_meters INTEGER NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                pause_recording INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL
            )
        """.trimIndent())
    }

    private fun createSamplingStateTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sampling_state (
                source_id TEXT PRIMARY KEY NOT NULL,
                session_id TEXT NOT NULL,
                state_json TEXT NOT NULL,
                state_version INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    fun geofences(): List<GeofenceZone> {
        val out = ArrayList<GeofenceZone>()
        readableDatabase.rawQuery(
            "SELECT id,name,lat,lng,radius_meters,enabled,pause_recording,created_at FROM geofences ORDER BY created_at,id", null
        ).use { c ->
            while (c.moveToNext()) out += GeofenceZone(
                id = c.getString(0), name = c.getString(1), lat = c.getDouble(2), lng = c.getDouble(3),
                radiusMeters = c.getInt(4), enabled = c.getInt(5) != 0,
                pauseRecording = c.getInt(6) != 0, createdAt = c.getLong(7)
            )
        }
        return out
    }

    fun upsertGeofence(zone: GeofenceZone) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO geofences(id,name,lat,lng,radius_meters,enabled,pause_recording,created_at) VALUES(?,?,?,?,?,?,?,?)",
            arrayOf(zone.id, zone.name, zone.lat, zone.lng, zone.radiusMeters.coerceIn(30, 2000),
                if (zone.enabled) 1 else 0, if (zone.pauseRecording) 1 else 0, zone.createdAt)
        )
    }

    fun deleteGeofence(id: String) {
        writableDatabase.delete("geofences", "id=?", arrayOf(id))
    }

    fun replaceGeofences(zones: List<GeofenceZone>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("geofences", null, null)
            zones.forEach { zone ->
                db.execSQL(
                    "INSERT INTO geofences(id,name,lat,lng,radius_meters,enabled,pause_recording,created_at) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(zone.id, zone.name, zone.lat, zone.lng, zone.radiusMeters.coerceIn(30, 2000),
                        if (zone.enabled) 1 else 0, if (zone.pauseRecording) 1 else 0, zone.createdAt)
                )
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun count(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM points", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun countSource(sourceId: String): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM points WHERE source_id=?", arrayOf(sourceId)).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun readAll(): List<TrackPoint> {
        // 同一物理点位可能因备份恢复/文件夹导入与手动导入来自不同 source_id（key/kind 相同）。
        // 存储层保留各来源记录以满足导出/备份完整性；界面、统计与普通轨迹连线只读取去重后的物理点位，
        // 直接由 SQLite 按 (key,kind) 取最早 rowid 代表，避免把重复行读入 JVM 后再丢弃导致启动缓慢。
        val out = ArrayList<TrackPoint>()
        readableDatabase.rawQuery(
            "SELECT p.source_id,p.key,p.lat,p.lng,p.time,p.name,p.accuracy,p.altitude,p.velocity,p.kind,p.segment,p.meta " +
                "FROM points p JOIN (SELECT MIN(rowid) AS rid FROM points GROUP BY key, kind) g ON p.rowid = g.rid " +
                "ORDER BY CASE WHEN p.time IS NULL THEN 1 ELSE 0 END ASC, p.time ASC, p.source_id ASC, p.key ASC",
            null
        ).use { c ->
            val iLat = c.getColumnIndexOrThrow("lat")
            val iLng = c.getColumnIndexOrThrow("lng")
            val iTime = c.getColumnIndexOrThrow("time")
            val iName = c.getColumnIndexOrThrow("name")
            val iAcc = c.getColumnIndexOrThrow("accuracy")
            val iAlt = c.getColumnIndexOrThrow("altitude")
            val iVel = c.getColumnIndexOrThrow("velocity")
            val iKind = c.getColumnIndexOrThrow("kind")
            val iSeg = c.getColumnIndexOrThrow("segment")
            val iMeta = c.getColumnIndexOrThrow("meta")
            while (c.moveToNext()) {
                out.add(
                    TrackPoint(
                        lat = c.getDouble(iLat),
                        lng = c.getDouble(iLng),
                        time = if (c.isNull(iTime)) null else c.getLong(iTime),
                        name = if (c.isNull(iName)) null else c.getString(iName),
                        accuracy = if (c.isNull(iAcc)) null else c.getDouble(iAcc),
                        altitude = if (c.isNull(iAlt)) null else c.getDouble(iAlt),
                        velocity = if (c.isNull(iVel)) null else c.getDouble(iVel),
                        kind = if (c.isNull(iKind)) KIND_UNKNOWN else c.getString(iKind),
                        segment = if (c.isNull(iSeg)) null else c.getString(iSeg),
                        meta = if (c.isNull(iMeta)) null else c.getString(iMeta)
                    )
                )
            }
        }
        return out
    }
    /** 逐条遍历，避免导出或大文件处理时一次性把全部点载入内存。 */
    fun forEachPoint(action: (TrackPoint) -> Unit) = forEachRecord { action(it.point) }

    /** 备份/恢复用遍历：同时带出来源与稳定键，不依赖可能被复用的 rowid。 */
    fun forEachRecord(action: (StoredPoint) -> Unit) {
        readableDatabase.rawQuery(
            "SELECT source_id,key,lat,lng,time,name,accuracy,altitude,velocity,kind,segment,meta FROM points " +
                "ORDER BY CASE WHEN time IS NULL THEN 1 ELSE 0 END ASC, time ASC, source_id ASC, key ASC",
            null
        ).use { c ->
            val iSource = c.getColumnIndexOrThrow("source_id")
            val iKey = c.getColumnIndexOrThrow("key")
            val iLat = c.getColumnIndexOrThrow("lat")
            val iLng = c.getColumnIndexOrThrow("lng")
            val iTime = c.getColumnIndexOrThrow("time")
            val iName = c.getColumnIndexOrThrow("name")
            val iAcc = c.getColumnIndexOrThrow("accuracy")
            val iAlt = c.getColumnIndexOrThrow("altitude")
            val iVel = c.getColumnIndexOrThrow("velocity")
            val iKind = c.getColumnIndexOrThrow("kind")
            val iSeg = c.getColumnIndexOrThrow("segment")
            val iMeta = c.getColumnIndexOrThrow("meta")
            while (c.moveToNext()) {
                val p = TrackPoint(
                    lat = c.getDouble(iLat),
                    lng = c.getDouble(iLng),
                    time = if (c.isNull(iTime)) null else c.getLong(iTime),
                    name = if (c.isNull(iName)) null else c.getString(iName),
                    accuracy = if (c.isNull(iAcc)) null else c.getDouble(iAcc),
                    altitude = if (c.isNull(iAlt)) null else c.getDouble(iAlt),
                    velocity = if (c.isNull(iVel)) null else c.getDouble(iVel),
                    kind = if (c.isNull(iKind)) KIND_UNKNOWN else c.getString(iKind),
                    segment = if (c.isNull(iSeg)) null else c.getString(iSeg),
                    meta = if (c.isNull(iMeta)) null else c.getString(iMeta)
                )
                action(StoredPoint(p, c.getString(iSource), c.getString(iKey)))
            }
        }
    }

    /**
     * 手动导入增量写入：去重范围限定为同一 source_id + key。
     * 不同来源的同 key 记录并存；同来源重复导入直接跳过，绝不改写已有轨迹点的类型或字段。
     */
    fun insertIncremental(
        points: List<TrackPoint>,
        sourceId: String = SOURCE_MANUAL,
        skipExistingAcrossSources: Boolean = false
    ): Int {
        if (points.isEmpty()) return 0
        val db = writableDatabase
        var added = 0
        db.beginTransaction()
        try {
            val existsStmt = if (skipExistingAcrossSources) {
                db.compileStatement("SELECT COUNT(*) FROM points WHERE key=? AND kind=?")
            } else {
                db.compileStatement("SELECT COUNT(*) FROM points WHERE source_id=? AND key=?")
            }
            val insertStmt = db.compileStatement(
                "INSERT OR IGNORE INTO points(source_id,key,time,lat,lng,name,accuracy,altitude,velocity,kind,segment,meta) " +
                    "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)"
            )
            for (p in points) {
                existsStmt.clearBindings()
                if (skipExistingAcrossSources) {
                    existsStmt.bindString(1, p.key)
                    existsStmt.bindString(2, p.kind)
                } else {
                    existsStmt.bindString(1, sourceId)
                    existsStmt.bindString(2, p.key)
                }
                if (existsStmt.simpleQueryForLong() > 0L) continue
                insertStmt.clearBindings()
                insertStmt.bindString(1, sourceId)
                insertStmt.bindString(2, p.key)
                if (p.time != null) insertStmt.bindLong(3, p.time) else insertStmt.bindNull(3)
                insertStmt.bindDouble(4, p.lat)
                insertStmt.bindDouble(5, p.lng)
                if (p.name != null) insertStmt.bindString(6, p.name) else insertStmt.bindNull(6)
                if (p.accuracy != null) insertStmt.bindDouble(7, p.accuracy) else insertStmt.bindNull(7)
                if (p.altitude != null) insertStmt.bindDouble(8, p.altitude) else insertStmt.bindNull(8)
                if (p.velocity != null) insertStmt.bindDouble(9, p.velocity) else insertStmt.bindNull(9)
                insertStmt.bindString(10, p.kind)
                if (p.segment != null) insertStmt.bindString(11, p.segment) else insertStmt.bindNull(11)
                if (p.meta != null) insertStmt.bindString(12, p.meta) else insertStmt.bindNull(12)
                val rowId = insertStmt.executeInsert()
                if (rowId != -1L) added++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return added
    }

    /**
     * 单事务提交 GPS 点位与采样状态：同 key 已存在时点位不重复写入（added=0），
     * 但 sampling_state 仍 upsert 为 postState；任一步失败整体回滚。
     */
    fun insertGpsPointAndSamplingState(
        point: TrackPoint,
        sourceId: String,
        sessionId: String,
        stateJson: String,
        stateVersion: Long,
        nowMs: Long
    ): SamplingInsertOutcome {
        val db = writableDatabase
        var added = 0
        db.beginTransaction()
        try {
            val existsStmt = db.compileStatement("SELECT COUNT(*) FROM points WHERE source_id=? AND key=?")
            existsStmt.bindString(1, sourceId)
            existsStmt.bindString(2, point.key)
            val exists = existsStmt.simpleQueryForLong() > 0L
            if (!exists) {
                val insertStmt = db.compileStatement(
                    "INSERT OR IGNORE INTO points(source_id,key,time,lat,lng,name,accuracy,altitude,velocity,kind,segment,meta) " +
                        "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)"
                )
                insertStmt.bindString(1, sourceId)
                insertStmt.bindString(2, point.key)
                if (point.time != null) insertStmt.bindLong(3, point.time) else insertStmt.bindNull(3)
                insertStmt.bindDouble(4, point.lat)
                insertStmt.bindDouble(5, point.lng)
                if (point.name != null) insertStmt.bindString(6, point.name) else insertStmt.bindNull(6)
                if (point.accuracy != null) insertStmt.bindDouble(7, point.accuracy) else insertStmt.bindNull(7)
                if (point.altitude != null) insertStmt.bindDouble(8, point.altitude) else insertStmt.bindNull(8)
                if (point.velocity != null) insertStmt.bindDouble(9, point.velocity) else insertStmt.bindNull(9)
                insertStmt.bindString(10, point.kind)
                if (point.segment != null) insertStmt.bindString(11, point.segment) else insertStmt.bindNull(11)
                if (point.meta != null) insertStmt.bindString(12, point.meta) else insertStmt.bindNull(12)
                val rowId = insertStmt.executeInsert()
                if (rowId != -1L) added = 1
            }
            val stateStmt = db.compileStatement(
                "INSERT OR REPLACE INTO sampling_state(source_id,session_id,state_json,state_version,updated_at) VALUES(?,?,?,?,?)"
            )
            stateStmt.bindString(1, sourceId)
            stateStmt.bindString(2, sessionId)
            stateStmt.bindString(3, stateJson)
            stateStmt.bindLong(4, stateVersion)
            stateStmt.bindLong(5, nowMs)
            val stateRow = stateStmt.executeInsert()
            if (stateRow == -1L) throw IllegalStateException("采样状态写入失败")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return SamplingInsertOutcome(added = added, duplicate = added == 0)
    }

    fun updateSamplingState(
        sessionId: String,
        stateJson: String,
        stateVersion: Long,
        nowMs: Long,
        sourceId: String = SOURCE_GPS_TRACKER
    ) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO sampling_state(source_id,session_id,state_json,state_version,updated_at) VALUES(?,?,?,?,?)",
            arrayOf(sourceId, sessionId, stateJson, stateVersion, nowMs)
        )
    }

    fun readSamplingState(sourceId: String = SOURCE_GPS_TRACKER): SamplingStateRecord? {
        readableDatabase.rawQuery(
            "SELECT source_id,session_id,state_json,state_version,updated_at FROM sampling_state WHERE source_id=?",
            arrayOf(sourceId)
        ).use { c ->
            if (!c.moveToFirst()) return null
            return SamplingStateRecord(
                sourceId = c.getString(0),
                sessionId = c.getString(1),
                stateJson = c.getString(2),
                stateVersion = c.getLong(3),
                updatedAt = c.getLong(4)
            )
        }
    }

    fun clearSamplingState(sourceId: String = SOURCE_GPS_TRACKER) {
        writableDatabase.delete("sampling_state", "source_id=?", arrayOf(sourceId))
    }

    /** 全量替换：在单个事务内清空 points 并写入完整快照；失败整体回滚，不破坏原数据。 */
    fun replaceAll(points: List<TrackPoint>, sourceId: String) {
        val records = points.map { BackupPoint(it, sourceId, it.key) }
        replaceAllRecords(records)
    }

    /** 完整恢复：保留原 source_id/key/segment/meta 写入，事务内核对记录数，任何失败整体回滚。 */
    fun replaceAllRecords(records: List<BackupPoint>, restoredGeofences: List<GeofenceZone>? = null) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM points")
            db.execSQL("DELETE FROM sampling_state")
            if (restoredGeofences != null) db.delete("geofences", null, null)
            if (records.isNotEmpty()) {
                val insertStmt = db.compileStatement(
                    "INSERT INTO points(source_id,key,time,lat,lng,name,accuracy,altitude,velocity,kind,segment,meta) " +
                        "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)"
                )
                for (bp in records) {
                    val p = bp.point
                    insertStmt.clearBindings()
                    insertStmt.bindString(1, bp.sourceId)
                    insertStmt.bindString(2, bp.key)
                    if (p.time != null) insertStmt.bindLong(3, p.time) else insertStmt.bindNull(3)
                    insertStmt.bindDouble(4, p.lat)
                    insertStmt.bindDouble(5, p.lng)
                    if (p.name != null) insertStmt.bindString(6, p.name) else insertStmt.bindNull(6)
                    if (p.accuracy != null) insertStmt.bindDouble(7, p.accuracy) else insertStmt.bindNull(7)
                    if (p.altitude != null) insertStmt.bindDouble(8, p.altitude) else insertStmt.bindNull(8)
                    if (p.velocity != null) insertStmt.bindDouble(9, p.velocity) else insertStmt.bindNull(9)
                    insertStmt.bindString(10, p.kind)
                    if (p.segment != null) insertStmt.bindString(11, p.segment) else insertStmt.bindNull(11)
                    if (p.meta != null) insertStmt.bindString(12, p.meta) else insertStmt.bindNull(12)
                    val rowId = insertStmt.executeInsert()
                    if (rowId == -1L) throw IllegalStateException("恢复写入点位失败")
                }
            }
            val actual = db.rawQuery("SELECT COUNT(*) FROM points", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            if (actual != records.size) throw IllegalStateException("恢复后记录数不一致：期望 ${records.size}，实际 $actual")
            restoredGeofences?.forEach { zone ->
                db.execSQL(
                    "INSERT INTO geofences(id,name,lat,lng,radius_meters,enabled,pause_recording,created_at) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(zone.id, zone.name, zone.lat, zone.lng, zone.radiusMeters.coerceIn(30, 2000),
                        if (zone.enabled) 1 else 0, if (zone.pauseRecording) 1 else 0, zone.createdAt)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    data class DbSummary(
        val count: Int,
        val untimed: Int,
        val discrete: Int,
        val start: Long?,
        val end: Long?
    )

    fun summary(): DbSummary {
        readableDatabase.rawQuery(
            "SELECT COUNT(*), " +
                "SUM(CASE WHEN time IS NULL THEN 1 ELSE 0 END), " +
                "SUM(CASE WHEN time IS NULL OR kind IN ('photo','waypoint') THEN 1 ELSE 0 END), " +
                "MIN(time), MAX(time) FROM points",
            null
        ).use { c ->
            if (!c.moveToFirst()) return DbSummary(0, 0, 0, null, null)
            return DbSummary(
                count = c.getInt(0),
                untimed = if (c.isNull(1)) 0 else c.getInt(1),
                discrete = if (c.isNull(2)) 0 else c.getInt(2),
                start = if (c.isNull(3)) null else c.getLong(3),
                end = if (c.isNull(4)) null else c.getLong(4)
            )
        }
    }

    fun years(): List<Int> {
        val out = ArrayList<Int>()
        readableDatabase.rawQuery(
            "SELECT DISTINCT CAST(strftime('%Y', time / 1000, 'unixepoch', 'localtime') AS INTEGER) AS y " +
                "FROM points WHERE time IS NOT NULL ORDER BY y DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                if (!c.isNull(0)) out.add(c.getInt(0))
            }
        }
        return out
    }

    fun clear() {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.execSQL("DELETE FROM points")
            writableDatabase.execSQL("DELETE FROM geofences")
            writableDatabase.execSQL("DELETE FROM sampling_state")
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    companion object {
        const val DB_NAME = "tv_native.db"
        const val DB_VERSION = 7
        const val SOURCE_GPS_TRACKER = "gps_tracker"
    }
}
