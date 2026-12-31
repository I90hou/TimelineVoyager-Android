// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.PointDatabase
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.GpsFix
import com.timelinevoyager.app.domain.InitialSamplingTracking
import com.timelinevoyager.app.domain.RejectedFixRecord
import com.timelinevoyager.app.domain.SamplingFixResult
import com.timelinevoyager.app.domain.SamplingPointStore
import com.timelinevoyager.app.domain.SamplingResetResult
import com.timelinevoyager.app.domain.SamplingRuntimeState
import com.timelinevoyager.app.domain.SamplingSessionActor
import com.timelinevoyager.app.domain.SamplingStateCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 阶段 4：sampling_state 与 GPS 点位同事务一致性协议测试。 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Stage4SamplingPersistenceSuite {
    private lateinit var app: Application
    private lateinit var db: PointDatabase
    private val baseMs = 1_700_000_000_000L
    private val lat0 = 29.5
    private val lng0 = 106.5

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.deleteDatabase(PointDatabase.DB_NAME)
        db = PointDatabase(app)
    }

    @After fun tearDown() {
        runCatching { db.close() }
    }

    private fun fix(
        index: Int,
        dtSec: Double = 5.0,
        speedKmh: Double = 5.0,
        sameLocation: Boolean = false
    ): GpsFix {
        val t = baseMs + (index * dtSec * 1000.0).toLong()
        val dist = if (sameLocation) 0.0 else (speedKmh / 3.6) * (index * dtSec)
        return GpsFix(
            timeMs = t,
            lat = lat0 + dist / 111_320.0,
            lng = lng0,
            accuracyMeters = 10.0,
            speedMps = speedKmh / 3.6,
            speedAccuracyMps = 0.5
        )
    }

    private fun trackPoint(fix: GpsFix, segment: String = "seg"): TrackPoint = TrackPoint(
        lat = fix.lat,
        lng = fix.lng,
        time = fix.timeMs,
        accuracy = fix.accuracyMeters,
        velocity = fix.speedMps,
        kind = "track",
        segment = segment,
        meta = "{}"
    )

    private fun dbStore(database: PointDatabase): SamplingPointStore = object : SamplingPointStore {
        override fun insertIncremental(points: List<TrackPoint>, sourceId: String): Int =
            database.insertIncremental(points, sourceId)

        override fun commitFixState(
            point: TrackPoint?,
            sourceId: String,
            sessionId: String,
            stateJson: String,
            stateVersion: Long,
            nowMs: Long
        ): Int = if (point == null) {
            database.updateSamplingState(sessionId, stateJson, stateVersion, nowMs, sourceId)
            0
        } else {
            database.insertGpsPointAndSamplingState(
                point, sourceId, sessionId, stateJson, stateVersion, nowMs
            ).added
        }

        override fun persistSamplingState(
            sourceId: String,
            sessionId: String,
            stateJson: String,
            stateVersion: Long,
            nowMs: Long
        ) = database.updateSamplingState(sessionId, stateJson, stateVersion, nowMs, sourceId)

        override fun clearSamplingState(sourceId: String) = database.clearSamplingState(sourceId)
    }

    @Test fun oldV7DatabaseGainsSamplingStateWithoutChangingPointsOrGeofences() {
        db.close()
        app.deleteDatabase(PointDatabase.DB_NAME)
        val file = app.getDatabasePath(PointDatabase.DB_NAME)
        file.parentFile?.mkdirs()
        val raw = SQLiteDatabase.openOrCreateDatabase(file, null)
        raw.execSQL(
            """
            CREATE TABLE points (
                source_id TEXT NOT NULL, key TEXT NOT NULL, time INTEGER,
                lat REAL NOT NULL, lng REAL NOT NULL, name TEXT, accuracy REAL,
                altitude REAL, velocity REAL, kind TEXT NOT NULL DEFAULT 'unknown',
                segment TEXT, meta TEXT, uploaded INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(source_id, key)
            )
            """.trimIndent()
        )
        raw.execSQL(
            """
            CREATE TABLE geofences (
                id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, lat REAL NOT NULL,
                lng REAL NOT NULL, radius_meters INTEGER NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1, pause_recording INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        raw.execSQL("INSERT INTO points(source_id,key,time,lat,lng,kind) VALUES('gps_tracker','k1',100,29.5,106.5,'track')")
        raw.execSQL("INSERT INTO geofences(id,name,lat,lng,radius_meters,enabled,pause_recording,created_at) VALUES('g1','fence',29.5,106.5,100,1,1,1)")
        raw.version = 7
        raw.close()

        db = PointDatabase(app)
        val tables = mutableSetOf<String>()
        db.readableDatabase.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
            while (c.moveToNext()) tables += c.getString(0)
        }
        assertTrue("onOpen 必须幂等创建 sampling_state", tables.contains("sampling_state"))
        assertEquals(1, db.count())
        assertEquals(1, db.geofences().size)
        assertNull(db.readSamplingState())
    }

    private fun tableColumns(database: SQLiteDatabase, table: String): List<String> {
        val out = ArrayList<String>()
        database.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) out += "${c.getString(1)}:${c.getString(2)}:${c.getInt(3)}:${c.getString(4)}:${c.getString(5)}"
        }
        return out
    }

    private fun indexSchema(database: SQLiteDatabase, table: String): Map<String, String?> {
        val out = LinkedHashMap<String, String?>()
        database.rawQuery(
            "SELECT name,sql FROM sqlite_master WHERE type='index' AND tbl_name=? ORDER BY name",
            arrayOf(table)
        ).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = if (c.isNull(1)) null else c.getString(1)
        }
        return out
    }

    private fun hasTable(database: SQLiteDatabase, table: String): Boolean =
        database.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use { c ->
            c.moveToFirst() && c.getInt(0) > 0
        }

    @Test fun oldAndNewVersionAlternateOnSameV7DatabaseFileWithoutDataLoss() {
        db.close()
        app.deleteDatabase(PointDatabase.DB_NAME)
        val file = app.getDatabasePath(PointDatabase.DB_NAME)
        file.parentFile?.mkdirs()

        // 1) 真实旧版 v7 SQLite 文件：完整 points/geofences 表与原有索引，不含 sampling_state。
        val legacyCreate = SQLiteDatabase.openOrCreateDatabase(file, null)
        legacyCreate.execSQL(
            """
            CREATE TABLE points (
                source_id TEXT NOT NULL, key TEXT NOT NULL, time INTEGER,
                lat REAL NOT NULL, lng REAL NOT NULL, name TEXT, accuracy REAL,
                altitude REAL, velocity REAL, kind TEXT NOT NULL DEFAULT 'unknown',
                segment TEXT, meta TEXT, uploaded INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(source_id, key)
            )
            """.trimIndent()
        )
        legacyCreate.execSQL(
            """
            CREATE TABLE geofences (
                id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, lat REAL NOT NULL,
                lng REAL NOT NULL, radius_meters INTEGER NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1, pause_recording INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        legacyCreate.execSQL("CREATE INDEX idx_points_time ON points(time)")
        legacyCreate.execSQL("CREATE INDEX idx_points_key ON points(key)")
        legacyCreate.execSQL(
            "INSERT INTO points(source_id,key,time,lat,lng,name,accuracy,altitude,velocity,kind,segment,meta,uploaded) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf("gps_tracker", "legacy-track", 1001L, 29.5, 106.5, "start", 5.0, 300.0, 1.2, "track", "seg-old", "{\"old\":1}", 1)
        )
        legacyCreate.execSQL(
            "INSERT INTO points(source_id,key,time,lat,lng,kind,meta) VALUES(?,?,?,?,?,?,?)",
            arrayOf("gps_tracker", "legacy-photo", 1002L, 29.5001, 106.5001, "photo", "{\"photo\":true}")
        )
        legacyCreate.execSQL(
            "INSERT INTO geofences(id,name,lat,lng,radius_meters,enabled,pause_recording,created_at) VALUES('g-old','fence',29.5,106.5,100,1,0,900)"
        )
        assertFalse(hasTable(legacyCreate, "sampling_state"))
        legacyCreate.version = 7
        val pointsColumnsBefore = tableColumns(legacyCreate, "points")
        val pointIndexesBefore = indexSchema(legacyCreate, "points")
        assertTrue(pointIndexesBefore.keys.containsAll(setOf("idx_points_key", "idx_points_time")))
        legacyCreate.close()

        // 2) 新版 PointDatabase 打开同一 v7 文件：onOpen 幂等建 sampling_state，写入真实状态与点位事务。
        db = PointDatabase(app)
        val openedNew = db.readableDatabase
        assertEquals(7, openedNew.version)
        assertTrue("新版打开旧 v7 库必须补建 sampling_state", hasTable(openedNew, "sampling_state"))
        assertEquals(pointsColumnsBefore, tableColumns(openedNew, "points"))
        assertEquals(pointIndexesBefore, indexSchema(openedNew, "points"))
        assertNull(db.readSamplingState())
        assertEquals(2, db.count())
        assertEquals(1, db.geofences().size)

        val newFix = fix(0)
        val newPoint = trackPoint(newFix, "seg-new")
        val firstState = SamplingRuntimeState(
            currentZoneIndex = 2,
            lastAccepted = newFix,
            lastSavedTimeMs = newFix.timeMs,
            lastSavedLat = newFix.lat,
            lastSavedLng = newFix.lng
        )
        val firstOutcome = db.insertGpsPointAndSamplingState(
            newPoint, "gps_tracker", "session-a", SamplingStateCodec.encode(firstState), 7L, newFix.timeMs + 1
        )
        assertEquals(1, firstOutcome.added)
        assertEquals(3, db.count())
        val stateRowBeforeClose = db.readSamplingState()!!
        assertEquals("session-a", stateRowBeforeClose.sessionId)
        assertEquals(7L, stateRowBeforeClose.stateVersion)
        val stateJsonBeforeClose = stateRowBeforeClose.stateJson
        db.close()

        // 3) 模拟旧版 v7 应用再次打开同一 SQLite 文件：只访问原有 points/geofences，不认识 sampling_state。
        val legacyReader = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        assertEquals(7, legacyReader.version)
        assertEquals(3, legacyReader.rawQuery("SELECT COUNT(*) FROM points", null).use { c -> c.moveToFirst(); c.getInt(0) })
        assertEquals(1, legacyReader.rawQuery("SELECT COUNT(*) FROM geofences", null).use { c -> c.moveToFirst(); c.getInt(0) })
        legacyReader.execSQL(
            "INSERT INTO points(source_id,key,time,lat,lng,kind,meta) VALUES(?,?,?,?,?,?,?)",
            arrayOf("gps_tracker", "legacy-added", 1003L, 29.5002, 106.5002, "track", "{}")
        )
        assertEquals(4, legacyReader.rawQuery("SELECT COUNT(*) FROM points", null).use { c -> c.moveToFirst(); c.getInt(0) })
        legacyReader.close()

        // 4) 新版再次打开：旧应用忽略新增表后，原数据、索引、schema 与 sampling_state 完整保留。
        db = PointDatabase(app)
        val reopenedNew = db.readableDatabase
        assertEquals(7, reopenedNew.version)
        assertTrue(hasTable(reopenedNew, "sampling_state"))
        assertEquals("points 表结构不得变化", pointsColumnsBefore, tableColumns(reopenedNew, "points"))
        assertEquals("原有 points 索引不得变化", pointIndexesBefore, indexSchema(reopenedNew, "points"))
        assertEquals(4, db.count())
        assertEquals(1, db.geofences().size)
        val surviving = db.readAll().map { it.name to it.lat }.toSet()
        assertTrue(surviving.contains("start" to 29.5))
        assertTrue(surviving.any { it.second == 29.5002 })
        val stateRowAfterReopen = db.readSamplingState()!!
        assertEquals("session-a", stateRowAfterReopen.sessionId)
        assertEquals(7L, stateRowAfterReopen.stateVersion)
        assertEquals(stateJsonBeforeClose, stateRowAfterReopen.stateJson)

        // 5) 新版再次执行采样状态读写与点位同事务写入。
        val nextFix = fix(1)
        val nextPoint = trackPoint(nextFix, "seg-new")
        val nextState = firstState.copy(
            lastAccepted = nextFix,
            lastSavedTimeMs = nextFix.timeMs,
            lastSavedLat = nextFix.lat,
            lastSavedLng = nextFix.lng
        )
        val nextOutcome = db.insertGpsPointAndSamplingState(
            nextPoint, "gps_tracker", "session-a", SamplingStateCodec.encode(nextState), 8L, nextFix.timeMs + 1
        )
        assertEquals(1, nextOutcome.added)
        assertEquals(5, db.count())
        val finalRow = db.readSamplingState()!!
        assertEquals(8L, finalRow.stateVersion)
        assertEquals(nextFix.timeMs, SamplingStateCodec.decode(finalRow.stateJson).lastSavedTimeMs)
        assertEquals(7, reopenedNew.version)
        assertEquals(pointIndexesBefore, indexSchema(reopenedNew, "points"))
    }

    @Test fun sqliteTransactionCommitsPointAndStateTogetherAndRollsBackOnFailure() {
        val fix0 = fix(0)
        val point = trackPoint(fix0)
        val state1 = SamplingRuntimeState(currentZoneIndex = 2, lastSavedTimeMs = fix0.timeMs)
        val first = db.insertGpsPointAndSamplingState(
            point, "gps_tracker", "s1", SamplingStateCodec.encode(state1), 1L, fix0.timeMs + 1
        )
        assertEquals(1, first.added)
        assertFalse(first.duplicate)
        assertEquals(1, db.count())
        val rec = db.readSamplingState()!!
        assertEquals("s1", rec.sessionId)
        assertEquals(1L, rec.stateVersion)
        assertEquals(2, SamplingStateCodec.decode(rec.stateJson).currentZoneIndex)

        // 重复 key：点位不新增，但 sampling_state 仍推进。
        val state2 = state1.copy(lastSavedTimeMs = fix0.timeMs + 5_000)
        val second = db.insertGpsPointAndSamplingState(
            point, "gps_tracker", "s1", SamplingStateCodec.encode(state2), 2L, fix0.timeMs + 5_001
        )
        assertEquals(0, second.added)
        assertTrue(second.duplicate)
        assertEquals(1, db.count())
        val rec2 = db.readSamplingState()!!
        assertEquals(2L, rec2.stateVersion)
        assertEquals(fix0.timeMs + 5_000, SamplingStateCodec.decode(rec2.stateJson).lastSavedTimeMs)

        // 事务中途失败：先插入新点、后写 sampling_state 失败时，点也必须回滚且旧状态保持不变。
        val oldStateJson = rec2.stateJson
        db.writableDatabase.execSQL(
            "CREATE TRIGGER fail_sampling_state BEFORE INSERT ON sampling_state " +
                "BEGIN SELECT RAISE(ABORT, 'simulated state failure'); END"
        )
        val fix1 = fix(1, speedKmh = 20.0)
        var failed = false
        try {
            db.insertGpsPointAndSamplingState(
                trackPoint(fix1), "gps_tracker", "s1", "{}", 3L, fix1.timeMs + 1
            )
        } catch (_: Throwable) {
            failed = true
        }
        db.writableDatabase.execSQL("DROP TRIGGER fail_sampling_state")
        assertTrue("状态 upsert 失败时事务必须抛异常", failed)
        assertEquals("事务失败后新点不得残留", 1, db.count())
        val recAfterFailure = db.readSamplingState()!!
        assertEquals("回滚不得改动旧状态", oldStateJson, recAfterFailure.stateJson)
        assertEquals(2L, recAfterFailure.stateVersion)
    }

    @Test fun actorCommitsPostStateAtomicallyAndReconstructedActorDoesNotResaveSameLocation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = dbStore(db)
        val fix0 = fix(0)
        val actor1 = SamplingSessionActor(
            initialSessionId = "s1",
            pointStore = store,
            dispatcher = dispatcher
        )
        val r1 = CompletableDeferred<SamplingFixResult>()
        assertTrue(actor1.submitFix(fix0, fix0.timeMs + 500) { r1.complete(it) })
        advanceUntilIdle()
        val res1 = r1.await()
        assertNull(res1.error)
        assertTrue(res1.saved)
        assertEquals(1, res1.added)
        assertEquals(1, db.count())
        val row = db.readSamplingState()!!
        assertEquals("gps_tracker", row.sourceId)
        assertEquals("s1", row.sessionId)
        val persisted = SamplingStateCodec.decode(row.stateJson)
        assertEquals(fix0.timeMs, persisted.lastSavedTimeMs)
        assertEquals(fix0, persisted.lastAccepted)
        assertEquals(1L, row.stateVersion)
        actor1.shutdown()
        advanceUntilIdle()

        // 模拟进程重启：仅从 SQLite sampling_state 解码恢复，再收到同位置下一帧。
        val restoredState = SamplingStateCodec.decode(row.stateJson)
        val actor2 = SamplingSessionActor(
            initialState = restoredState,
            initialSessionId = row.sessionId,
            pointStore = store,
            dispatcher = dispatcher
        )
        val fix1 = fix(0, dtSec = 10.0)
        val r2 = CompletableDeferred<SamplingFixResult>()
        assertTrue(actor2.submitFix(fix1, fix1.timeMs + 500) { r2.complete(it) })
        advanceUntilIdle()
        val res2 = r2.await()
        assertNull(res2.error)
        assertFalse("恢复 lastSaved 后同位置间隔内不得重复保存", res2.saved)
        assertEquals(1, db.count())
        val updated = db.readSamplingState()!!
        assertEquals(fix0.timeMs, SamplingStateCodec.decode(updated.stateJson).lastSavedTimeMs)
        assertNotNull(SamplingStateCodec.decode(updated.stateJson).lastAccepted)
        assertEquals(res2.snapshot.state.lastSavedTimeMs, SamplingStateCodec.decode(updated.stateJson).lastSavedTimeMs)
    }

    @Test fun duplicateKeyStillConfirmsLastSavedWithoutIncreasingSavedCount() = runTest {
        val fix0 = fix(0)
        // 预先插入同 key 点位（模拟外部导入/此前已落盘的同点位），但当前状态没有 lastSaved。
        db.insertGpsPointAndSamplingState(
            trackPoint(fix0), "gps_tracker", "s0", SamplingStateCodec.encode(SamplingRuntimeState()), 1L, fix0.timeMs
        )
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = dbStore(db)
        val actor = SamplingSessionActor(initialSessionId = "s1", pointStore = store, dispatcher = dispatcher)
        val done = CompletableDeferred<SamplingFixResult>()
        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500) { done.complete(it) })
        advanceUntilIdle()
        val result = done.await()
        assertNull(result.error)
        assertTrue("重复 key 仍视为数据库成功", result.saved)
        assertEquals(0, result.added)
        assertEquals(1, db.count())
        assertEquals(0, result.snapshot.tracking.savedCount)
        assertEquals(fix0.timeMs, result.snapshot.state.lastSavedTimeMs)
        val row = db.readSamplingState()!!
        assertEquals("s1", row.sessionId)
        assertEquals(fix0.timeMs, SamplingStateCodec.decode(row.stateJson).lastSavedTimeMs)
    }

    @Test fun commitFailureLeavesMemoryAndLastSavedUnchangedAndRetrySucceeds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var failCommit = true
        var commitCalls = 0
        val store = object : SamplingPointStore {
            override fun insertIncremental(points: List<TrackPoint>, sourceId: String): Int = 0
            override fun commitFixState(
                point: TrackPoint?, sourceId: String, sessionId: String,
                stateJson: String, stateVersion: Long, nowMs: Long
            ): Int {
                commitCalls++
                if (failCommit) throw IllegalStateException("simulated db full")
                return db.insertGpsPointAndSamplingState(point!!, sourceId, sessionId, stateJson, stateVersion, nowMs).added
            }
        }
        val actor = SamplingSessionActor(initialSessionId = "s1", pointStore = store, dispatcher = dispatcher)
        val fix0 = fix(0)
        val failedResult = CompletableDeferred<SamplingFixResult>()
        assertTrue(actor.submitFix(fix0, fix0.timeMs + 100) { failedResult.complete(it) })
        advanceUntilIdle()
        val failed = failedResult.await()
        assertNotNull(failed.error)
        assertFalse(failed.saved)
        assertEquals(0L, actor.snapshot().state.lastSavedTimeMs)
        assertNull(actor.snapshot().state.lastAccepted)
        assertEquals(0, actor.snapshot().tracking.savedCount)
        assertEquals(0L, db.readSamplingState()?.stateVersion ?: 0L)

        failCommit = false
        val retry = CompletableDeferred<SamplingFixResult>()
        assertTrue(actor.submitFix(fix0, fix0.timeMs + 200) { retry.complete(it) })
        advanceUntilIdle()
        val ok = retry.await()
        assertNull(ok.error)
        assertTrue(ok.saved)
        assertEquals(1, ok.added)
        assertEquals(2, commitCalls)
        assertEquals(1, db.count())
        assertEquals(1L, db.readSamplingState()!!.stateVersion)
    }

    @Test fun nonSaveStatePersistenceFailureDoesNotAdvanceMemoryOrLastSaved() = runTest {
        val fix0 = fix(0)
        db.insertGpsPointAndSamplingState(
            trackPoint(fix0), "gps_tracker", "s1", SamplingStateCodec.encode(SamplingRuntimeState()), 1L, fix0.timeMs
        )
        val savedState = SamplingRuntimeState(
            currentZoneIndex = 0,
            lastAccepted = fix0,
            lastSavedTimeMs = fix0.timeMs,
            lastSavedLat = fix0.lat,
            lastSavedLng = fix0.lng
        )
        var failPersist = true
        val store = object : SamplingPointStore {
            override fun insertIncremental(points: List<TrackPoint>, sourceId: String): Int = 1
            override fun persistSamplingState(
                sourceId: String, sessionId: String, stateJson: String, stateVersion: Long, nowMs: Long
            ) {
                if (failPersist) throw IllegalStateException("state write failed")
                db.updateSamplingState(sessionId, stateJson, stateVersion, nowMs, sourceId)
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val actor = SamplingSessionActor(
            initialState = savedState,
            initialSessionId = "s1",
            pointStore = store,
            dispatcher = dispatcher
        )
        val fix1 = fix(1)
        val r = CompletableDeferred<SamplingFixResult>()
        assertTrue(actor.submitFix(fix1, fix1.timeMs + 100) { r.complete(it) })
        advanceUntilIdle()
        val res = r.await()
        assertNotNull(res.error)
        assertFalse(res.saved)
        assertEquals("非保存 Fix 的状态持久化失败后不得推进 lastAccepted", fix0, actor.snapshot().state.lastAccepted)
        assertEquals(fix0.timeMs, actor.snapshot().state.lastSavedTimeMs)
        assertEquals(1L, db.readSamplingState()!!.stateVersion)
    }

    @Test fun resetSessionPersistsNewSessionAndClearRemovesState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = dbStore(db)
        val actor = SamplingSessionActor(initialSessionId = "s1", pointStore = store, dispatcher = dispatcher)
        val fix0 = fix(0)
        val first = CompletableDeferred<SamplingFixResult>()
        assertTrue(actor.submitFix(fix0, fix0.timeMs + 100) { first.complete(it) })
        advanceUntilIdle()
        assertTrue(first.await().saved)
        assertEquals("s1", db.readSamplingState()!!.sessionId)

        val reset = CompletableDeferred<SamplingResetResult>()
        assertTrue(
            actor.resetSession(
                sessionId = "s2", nowMs = fix0.timeMs + 60_000, resetStats = true, lifecycleGeneration = 5L
            ) { reset.complete(it) }
        )
        advanceUntilIdle()
        val resetResult = reset.await()
        val row = db.readSamplingState()!!
        assertEquals("reset 必须 upsert 新 session 的状态行", "s2", row.sessionId)
        assertEquals(2L, row.stateVersion)
        val decoded = SamplingStateCodec.decode(row.stateJson)
        assertNull(decoded.lastAccepted)
        assertEquals(0L, decoded.lastSavedTimeMs)
        assertEquals("s2", resetResult.snapshot.lifecycleSessionId)

        val cleared = CompletableDeferred<Unit>()
        assertTrue(actor.clearPersistedState { cleared.complete(Unit) })
        advanceUntilIdle()
        cleared.await()
        assertNull("clearPersistedState 必须删除 sampling_state 行", db.readSamplingState())
    }

    @Test fun stopStyleDrainPendingThenClearLeavesNoPendingOrStateRow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = dbStore(db)
        var drainedRecord: RejectedFixRecord? = null
        val pending = GpsFix(baseMs + 5_000, lat0 + 0.02, lng0, 10.0, 90.0 / 3.6, 0.5)
        val initial = SamplingRuntimeState(
            currentZoneIndex = 1,
            lastAccepted = fix(0),
            pendingSuspect = pending,
            lastStrategyId = "zone:1"
        )
        val actor = SamplingSessionActor(
            initialState = initial,
            initialSessionId = "s1",
            initialTracking = InitialSamplingTracking(),
            pointStore = store,
            dispatcher = dispatcher,
            initialLifecycleGeneration = 1L
        )
        val drained = CompletableDeferred<Boolean>()
        assertTrue(
            actor.drainPendingSuspect(baseMs + 10_000) {
                drainedRecord = it.record
                drained.complete(true)
            }
        )
        advanceUntilIdle()
        assertTrue(drained.await())
        val record = drainedRecord!!
        assertTrue(record.reasons.contains("session_ended_before_confirmation"))
        assertNull(actor.snapshot().state.pendingSuspect)
        val rowAfterDrain = db.readSamplingState()!!
        assertNull("drain 后的状态行不应残留 pendingSuspect", SamplingStateCodec.decode(rowAfterDrain.stateJson).pendingSuspect)

        val cleared = CompletableDeferred<Unit>()
        assertTrue(actor.clearPersistedState { cleared.complete(Unit) })
        advanceUntilIdle()
        cleared.await()
        assertNull(db.readSamplingState())
        assertNull(actor.snapshot().state.pendingSuspect)
    }

    @Test fun stopStyleDrainWithNoPendingLeavesNoJournalAndClearsState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = dbStore(db)
        val initial = SamplingRuntimeState(currentZoneIndex = 1, lastSavedTimeMs = baseMs, lastStrategyId = "zone:1")
        db.updateSamplingState("no-pending", SamplingStateCodec.encode(initial), 1L, baseMs)
        val journals = ArrayList<RejectedFixRecord>()
        val actor = SamplingSessionActor(
            initialState = initial,
            initialSessionId = "no-pending",
            pointStore = store,
            dispatcher = dispatcher,
            onJournal = { journals += it }
        )
        val drained = CompletableDeferred<RejectedFixRecord?>()
        assertTrue(actor.drainPendingSuspect(baseMs + 10_000) { drained.complete(it.record) })
        advanceUntilIdle()
        assertNull("没有 pending 时 drain 不应产生记录", drained.await())
        assertTrue("没有 pending 时不得追加诊断日志", journals.isEmpty())
        assertNull(actor.snapshot().state.pendingSuspect)
        assertEquals(initial, actor.snapshot().state)

        val cleared = CompletableDeferred<Unit>()
        assertTrue(actor.clearPersistedState { cleared.complete(Unit) })
        advanceUntilIdle()
        cleared.await()
        assertNull("STOP 清理必须删除 sampling_state 行", db.readSamplingState())
    }

    @Test fun stopStyleMultipleUnconfirmedSuspectsOnlyDrainLatestAndNeverSaveThem() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = dbStore(db)
        val journals = ArrayList<RejectedFixRecord>()
        val actor = SamplingSessionActor(
            initialSessionId = "multi-suspect",
            pointStore = store,
            dispatcher = dispatcher,
            onJournal = { journals += it }
        )
        suspend fun submit(fix: GpsFix): SamplingFixResult {
            val done = CompletableDeferred<SamplingFixResult>()
            assertTrue(actor.submitFix(fix, fix.timeMs + 500) { done.complete(it) })
            advanceUntilIdle()
            return done.await()
        }
        val accepted = GpsFix(baseMs, lat0, lng0, 10.0, 0.0, 0.5)
        val first = submit(accepted)
        assertNull(first.error)
        assertTrue(first.saved)
        assertEquals(1, db.count())

        val suspectB = GpsFix(baseMs + 10_000, lat0 + 0.05, lng0, 10.0, 0.0, 0.5)
        val suspectC = GpsFix(baseMs + 20_000, lat0 + 0.10, lng0, 10.0, 0.0, 0.5)
        val suspectD = GpsFix(baseMs + 30_000, lat0 + 0.15, lng0, 10.0, 0.0, 0.5)
        for ((index, suspect) in listOf(suspectB, suspectC, suspectD).withIndex()) {
            val result = submit(suspect)
            assertNull(result.error)
            assertFalse("第 ${index + 1} 个未确认 suspect 不得写入点位", result.saved)
            assertEquals(com.timelinevoyager.app.domain.FixOutcome.HELD_SUSPECT, result.decision!!.outcome)
        }
        assertEquals("连续未确认 suspect 都不得落盘点位", 1, db.count())
        val pendingBeforeStop = actor.snapshot().state.pendingSuspect
        assertEquals("状态中只保留最新一个未确认 suspect", suspectD, pendingBeforeStop)
        assertTrue("被替换的旧 suspect 必须有诊断记录", journals.any {
            it.status == "rejected" && it.reasons.contains("jump_superseded") && it.timeMs == suspectB.timeMs
        })
        assertTrue(journals.any { it.status == "rejected" && it.reasons.contains("jump_superseded") && it.timeMs == suspectC.timeMs })

        // STOP：drain 最新 pending -> 记录日志 -> 清理持久化采样状态。
        val drainedRecord = CompletableDeferred<RejectedFixRecord?>()
        assertTrue(actor.drainPendingSuspect(baseMs + 40_000) { drainedRecord.complete(it.record) })
        advanceUntilIdle()
        val record = drainedRecord.await()!!
        assertEquals(suspectD.timeMs, record.timeMs)
        assertEquals("unresolved_suspect", record.status)
        assertTrue(record.reasons.contains("session_ended_before_confirmation"))
        assertNull(actor.snapshot().state.pendingSuspect)
        val rowAfterDrain = db.readSamplingState()!!
        assertNull(SamplingStateCodec.decode(rowAfterDrain.stateJson).pendingSuspect)

        val cleared = CompletableDeferred<Unit>()
        assertTrue(actor.clearPersistedState { cleared.complete(Unit) })
        advanceUntilIdle()
        cleared.await()
        assertNull("STOP 后必须清理整个 sampling_state 行", db.readSamplingState())
        assertEquals("未确认 suspect 绝不能变成有效点位", 1, db.count())
    }

    @Test fun stopStyleDrainPersistenceFailureStillDiscardsPendingAndClearsRow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pending = GpsFix(baseMs + 5_000, lat0 + 0.02, lng0, 10.0, 25.0, 0.5)
        val initial = SamplingRuntimeState(currentZoneIndex = 1, pendingSuspect = pending, lastStrategyId = "zone:1")
        db.updateSamplingState("fail-drain", SamplingStateCodec.encode(initial), 1L, baseMs)
        val errors = ArrayList<String>()
        val store = object : SamplingPointStore {
            override fun insertIncremental(points: List<TrackPoint>, sourceId: String): Int = 0
            override fun persistSamplingState(
                sourceId: String, sessionId: String, stateJson: String, stateVersion: Long, nowMs: Long
            ) {
                throw IllegalStateException("simulated drain state persistence failure")
            }
            override fun clearSamplingState(sourceId: String) = db.clearSamplingState(sourceId)
        }
        var drainedRecord: RejectedFixRecord? = null
        val actor = SamplingSessionActor(
            initialState = initial,
            initialSessionId = "fail-drain",
            pointStore = store,
            dispatcher = dispatcher,
            onError = { stage, _ -> errors += stage }
        )
        val drained = CompletableDeferred<Boolean>()
        assertTrue(actor.drainPendingSuspect(baseMs + 10_000) {
            drainedRecord = it.record
            drained.complete(true)
        })
        advanceUntilIdle()
        assertTrue("drain 持久化失败也必须完成回调，不能阻塞 STOP", drained.await())
        assertTrue("应上报 drain_state_write_failed", errors.contains("drain_state_write_failed"))
        assertNotNull("drain 仍应返回被丢弃 pending 的诊断记录", drainedRecord)
        assertTrue(drainedRecord!!.reasons.contains("session_ended_before_confirmation"))
        assertNull("内存 pending 仍必须被显式丢弃", actor.snapshot().state.pendingSuspect)

        val cleared = CompletableDeferred<Unit>()
        assertTrue(actor.clearPersistedState { cleared.complete(Unit) })
        advanceUntilIdle()
        cleared.await()
        assertNull("drain 状态回写失败时仍由 STOP 清理删除 sampling_state 行", db.readSamplingState())
    }

    @Test fun clearAndFullRestoreAlsoClearSamplingStateRow() {
        val fix0 = fix(0)
        val point = trackPoint(fix0)
        db.insertGpsPointAndSamplingState(
            point, "gps_tracker", "s1", SamplingStateCodec.encode(SamplingRuntimeState(lastSavedTimeMs = fix0.timeMs)), 1L, fix0.timeMs
        )
        assertNotNull(db.readSamplingState())
        db.clear()
        assertNull("清除轨迹必须同步清除 sampling_state", db.readSamplingState())
        assertEquals(0, db.count())

        db.insertGpsPointAndSamplingState(
            point, "gps_tracker", "s2", SamplingStateCodec.encode(SamplingRuntimeState(lastSavedTimeMs = fix0.timeMs)), 1L, fix0.timeMs
        )
        assertEquals(1, db.count())
        val record = com.timelinevoyager.app.data.BackupPoint(
            point = point,
            sourceId = "gps_tracker",
            key = point.key
        )
        db.replaceAllRecords(listOf(record), null)
        assertNull("全量恢复也必须清除旧采样状态行", db.readSamplingState())
        assertEquals(1, db.count())
    }
}
