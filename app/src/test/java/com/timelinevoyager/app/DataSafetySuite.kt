// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.BackupDocument
import com.timelinevoyager.app.data.BackupFormat
import com.timelinevoyager.app.data.BackupPoint
import com.timelinevoyager.app.data.DataOperationLock
import com.timelinevoyager.app.data.DatabaseBackup
import com.timelinevoyager.app.data.ExportFormat
import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.data.Importers
import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.KIND_WAYPOINT
import com.timelinevoyager.app.data.ParseOutcome
import com.timelinevoyager.app.data.PointDatabase
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.data.SOURCE_FOLDER
import com.timelinevoyager.app.data.SOURCE_MANUAL
import com.timelinevoyager.app.data.FileSyncStorage
import com.timelinevoyager.app.data.TrackPoint
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DataSafetySuite {
    private lateinit var context: Context
    private lateinit var repo: PointRepository
    private lateinit var workDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("tv_native.db")
        File(context.filesDir, "db_backups").deleteRecursively()
        context.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.cacheDir.listFiles()?.forEach { it.delete() }
        workDir = File(context.cacheDir, "ds_${System.nanoTime()}").apply { mkdirs() }
        repo = PointRepository(context)
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    private fun pt(
        lat: Double = 29.5, lng: Double = 106.5, time: Long? = 1_700_000_000_000L,
        kind: String = KIND_TRACK, segment: String? = "seg1", meta: String? = null,
        name: String? = null
    ) = TrackPoint(lat, lng, time, name, 5.0, 300.0, 1.5, kind, segment, meta)

    private fun jsonFile(name: String, content: String): File =
        File(workDir, name).apply { parentFile?.mkdirs(); writeText(content) }

    private fun exportPath(name: String = "TimelineVoyager-backup-test.json"): String =
        File(workDir, exportSubdirName()).let { it.mkdirs(); File(it, name).toURI().toString() }

    private fun exportSubdirName() = "out"

    private fun setupExport(storage: FileSyncStorage, outDir: File = File(workDir, "out")) {
        outDir.mkdirs()
        repo.settings.localExportFolderUri = storage.uriFor(outDir)
        repo.settings.localExportFormat = ExportFormat.JSON
        repo.settings.localExportMode = ExportFormat.MODE_FULL
    }

    private fun backupFile(outDir: File): File {
        val dir = File(outDir, LocalAutoSync.BACKUP_SUBDIR_NAME)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name } ?: emptyList()
        return files.lastOrNull() ?: error("no backup file in ${dir.listFiles()?.map { it.name }}")
    }

    private fun parseFile(file: File): ParseOutcome =
        file.inputStream().buffered().use { Importers.parseStreamOutcome(it, file.name) }

    // T-01
    @Test fun t01_newDatabaseCreatesSchemaAndAcceptsPoints() {
        assertEquals(0, repo.countAll())
        assertEquals(1, repo.merge(listOf(pt()), "t").added)
        assertEquals(1, repo.countAll())
        val db = SQLiteDatabase.openDatabase(context.getDatabasePath("tv_native.db").path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            assertEquals(PointDatabase.DB_VERSION, db.version)
            val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            assertTrue(tables.contains("points"))
            assertTrue(tables.contains("geofences"))
            val indexes = db.rawQuery("SELECT name FROM sqlite_master WHERE type='index'", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            assertTrue(indexes.any { it.contains("points_time") })
        } finally { db.close() }
    }

    // T-02
    @Test fun t02_v1MigrationPreservesExistingPoints() {
        val file = context.getDatabasePath("tv_native.db").apply { parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE points(key TEXT PRIMARY KEY, time INTEGER, lat REAL NOT NULL, lng REAL NOT NULL, name TEXT, accuracy REAL, altitude REAL, velocity REAL, kind TEXT NOT NULL DEFAULT 'track')")
            db.execSQL("INSERT INTO points(key,time,lat,lng,name) VALUES('old1',1700000000000,29.5,106.5,'legacy')")
            db.version = 1
        }
        val loaded = PointRepository(context).loadAll()
        assertEquals(1, loaded.size)
        assertEquals("legacy", loaded[0].name)
        assertEquals(29.5, loaded[0].lat, 1e-9)
        val db2 = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        try { assertEquals(PointDatabase.DB_VERSION, db2.version) } finally { db2.close() }
    }

    // T-03
    @Test fun t03_migrationBlockedWhenPreUpgradeBackupFails() {
        val file = context.getDatabasePath("tv_native.db").apply { parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE points(key TEXT PRIMARY KEY, time INTEGER, lat REAL NOT NULL, lng REAL NOT NULL, name TEXT, accuracy REAL, altitude REAL, velocity REAL, kind TEXT NOT NULL DEFAULT 'track')")
            db.execSQL("INSERT INTO points(key,time,lat,lng,name) VALUES('old1',1700000000000,29.5,106.5,'legacy')")
            db.version = 1
        }
        // 让备份目录不可创建：以同名文件占用 db_backups 路径
        File(context.filesDir, "db_backups").writeText("block")
        val helper = PointDatabase(context)
        try {
            helper.writableDatabase
            fail("升级前备份失败时不应完成迁移")
        } catch (e: Exception) {
            assertTrue(e.message.orEmpty().contains("备份") || e.cause?.message.orEmpty().contains("备份") || e is IllegalStateException)
        }
        val check = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            assertEquals(1, check.version)
            check.rawQuery("SELECT COUNT(*) FROM points", null).use { c -> assertTrue(c.moveToFirst()); assertEquals(1, c.getInt(0)) }
        } finally { check.close() }
    }

    // T-04
    @Test fun t04_reimportDoesNotDuplicateOrMutateOriginalTrack() {
        val track = pt(time = 1_700_000_000_000L, kind = KIND_TRACK, segment = "orig", meta = "m1")
        assertEquals(1, repo.merge(listOf(track), "a").added)
        val again = repo.merge(listOf(track), "a")
        assertEquals(0, again.added)
        assertEquals(1, repo.countAll())
        // 同来源同键的离散点不得把原轨迹改成 photo/waypoint
        val discrete = track.copy(kind = KIND_PHOTO, meta = "photo")
        assertEquals(0, repo.merge(listOf(discrete), "a").added)
        val loaded = repo.loadAll().single()
        assertEquals(KIND_TRACK, loaded.kind)
        assertEquals("m1", loaded.meta)
    }

    // T-05 truncated / invalid files must be rejected as ParseError
    @Test fun t05_truncatedFilesAreRejected() {
        val cases = mapOf(
            "trunc.json" to """{"format":"timelinevoyager-backup","version":2,"points":[{"lat":29.5,"lng":106.5""",
            "trunc.gpx" to """<?xml version="1.0"?><gpx><trk><trkseg><trkpt lat="29.5" lon="106.5"><time>2024-01-01T00:00:00Z</time></trkpt>""",
            "trunc.kml" to """<?xml version="1.0"?><kml><Document><Placemark><Point><coordinates>106.5,29.5</coordinates></Point></Placemark>""",
            "trunc.csv" to "latitude,longitude,time\n29.5,106.5,1700000000000\n29.6,",
            "trunc.tcx" to """<TrainingCenterDatabase><Activities><Activity><Lap><Track><Trackpoint><Time>2024-01-01T00:00:00Z</Time></Trackpoint></Track></Lap></Activity></Activities>"""
        )
        for ((name, content) in cases) {
            val f = jsonFile(name, content)
            val outcome = f.inputStream().use { Importers.parseStreamOutcome(it, name) }
            if (name == "trunc.csv") {
                // 截断行会被计为 skipped，全量导入拒绝；解析器三态保留有效行与跳过计数
                assertTrue(outcome is ParseOutcome.Success && outcome.file.skipped == 1)
            } else {
                assertTrue("$name 应解析失败，实际 $outcome", outcome is ParseOutcome.ParseError)
            }
        }
        // 全量导入损坏文件不得清空数据库
        repo.merge(listOf(pt()), "seed")
        val inDir = File(workDir, "in").apply { mkdirs() }
        File(inDir, "bad.gpx").writeText("<?xml version=\"1.0\"?><gpx><trk><trkseg><trkpt lat=\"29.5\" lon=\"106.5\">")
        val inStorage = FileSyncStorage(workDir)
        repo.settings.localImportFolderUri = inStorage.uriFor(inDir)
        repo.settings.localImportMode = LocalAutoSync.IMPORT_MODE_FULL
        val result = LocalAutoSync.importNow(context, repo, storage = inStorage)
        assertFalse(result.ok)
        assertEquals(1, repo.countAll())
    }

    // T-06 full JSON backup round-trip preserves every field
    @Test fun t06_fullJsonBackupRestoreIsLossless() {
        val p1 = pt(lat = 29.1234567, lng = 106.7654321, time = 1_700_000_000_111L, kind = KIND_TRACK, segment = "seg-A", meta = """{"trackName":"a&b"}""", name = "点\"1")
        val p2 = pt(lat = 29.2, lng = 106.8, time = null, kind = KIND_PHOTO, segment = null, meta = "photo-meta")
        val p3 = pt(lat = 29.3, lng = 106.9, time = 1_700_000_100_000L, kind = KIND_WAYPOINT, segment = "w", meta = null)
        repo.merge(listOf(p1), "f1", sourceId = SOURCE_FOLDER)
        repo.merge(listOf(p2, p3), "f2", sourceId = SOURCE_MANUAL)
        val before = ArrayList<com.timelinevoyager.app.data.StoredPoint>()
        repo.forEachRecord { before.add(it) }
        assertEquals(3, before.size)
        val storage = FileSyncStorage(workDir)
        val outDir = File(workDir, "out").apply { mkdirs() }
        setupExport(storage, outDir)
        val res = LocalAutoSync.exportNow(context, repo, storage, 1_760_000_000_000L)
        assertTrue(res.message, res.ok)
        assertEquals(3, res.count)
        val file = backupFile(outDir)
        val parsed = parseFile(file) as ParseOutcome.Success
        assertTrue(parsed.file.metadata!!.checksumVerified)
        assertEquals(3, parsed.file.metadata!!.recordCount)
        val doc = parsed.file.backup!!
        // 清空后恢复
        repo.clearAll()
        assertEquals(0, repo.countAll())
        val beforeDbBackups = DatabaseBackup.list(context).size
        // restoreBackup 需要 ContentResolver URI；用 Robolectric ShadowContentResolver 注册文件流
        val uri = Uri.parse("content://test/backup.json")
        org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStream(uri, file.inputStream())
        val restored = LocalAutoSync.restoreBackup(context, repo, uri)
        assertTrue(restored.message, restored.ok)
        assertEquals(3, repo.countAll())
        val after = ArrayList<com.timelinevoyager.app.data.StoredPoint>()
        repo.forEachRecord { after.add(it) }
        assertEquals(before.map { Triple(it.sourceId, it.key, it.point) }, after.map { Triple(it.sourceId, it.key, it.point) })
        assertTrue(DatabaseBackup.list(context).size >= beforeDbBackups)
    }

    // T-07 deleting previous backup never disables future full snapshots
    @Test fun t07_deletingBackupStillCreatesFullSnapshots() {
        val storage = FileSyncStorage(workDir)
        val outDir = File(workDir, "out")
        setupExport(storage, outDir)
        repo.merge(listOf(pt(time = 1_700_000_000_000L)), "a")
        assertTrue(LocalAutoSync.exportNow(context, repo, storage, 1_760_000_000_000L).ok)
        val first = backupFile(outDir)
        assertTrue(first.delete())
        repo.merge(listOf(pt(lat = 29.6, time = 1_700_000_010_000L)), "b")
        val res = LocalAutoSync.exportNow(context, repo, storage, 1_760_000_001_000L)
        assertTrue(res.message, res.ok)
        assertEquals(LocalAutoSync.RESULT_SUCCESS, res.result)
        assertEquals(2, res.count)
        val parsed = parseFile(backupFile(outDir)) as ParseOutcome.Success
        assertEquals(2, parsed.file.points.size)
        assertTrue(parsed.file.metadata!!.checksumVerified)
    }

    // T-08 changed export folder still creates a full baseline
    @Test fun t08_changedDestinationCreatesFullBaseline() {
        val storage = FileSyncStorage(workDir)
        val out1 = File(workDir, "out1")
        setupExport(storage, out1)
        repo.merge(listOf(pt()), "a")
        assertTrue(LocalAutoSync.exportNow(context, repo, storage, 1_760_000_000_000L).ok)
        val out2 = File(workDir, "out2")
        setupExport(storage, out2)
        val res = LocalAutoSync.exportNow(context, repo, storage, 1_760_000_001_000L)
        assertTrue(res.ok)
        assertEquals(1, res.count)
        assertTrue(parseFile(backupFile(out2)) is ParseOutcome.Success)
    }

    // T-09 no incremental chain: deleting middle snapshot doesn't affect independent full snapshots
    @Test fun t09_eachSnapshotIsIndependentFullBackup() {
        val storage = FileSyncStorage(workDir)
        val outDir = File(workDir, "out")
        setupExport(storage, outDir)
        repo.merge(listOf(pt(time = 1_700_000_000_000L)), "a")
        LocalAutoSync.exportNow(context, repo, storage, 1_760_000_000_000L)
        val files1 = File(outDir, LocalAutoSync.BACKUP_SUBDIR_NAME).listFiles()!!.filter { it.name.endsWith(".json") }.sortedBy { it.name }
        repo.merge(listOf(pt(lat = 29.6, time = 1_700_000_010_000L)), "b")
        LocalAutoSync.exportNow(context, repo, storage, 1_760_000_001_000L)
        val files2 = File(outDir, LocalAutoSync.BACKUP_SUBDIR_NAME).listFiles()!!.filter { it.name.endsWith(".json") }.sortedBy { it.name }
        assertEquals(2, files2.size)
        assertTrue(files2[0].delete())
        val remaining = files2[1]
        val parsed = parseFile(remaining) as ParseOutcome.Success
        assertEquals(2, parsed.file.points.size)
        assertTrue(files1.isNotEmpty())
    }

    // T-10 valid empty snapshot protects existing data until explicit confirmation
    @Test fun t10_emptySnapshotProtectedUntilConfirmed() {
        repo.merge(listOf(pt()), "seed")
        val storage = FileSyncStorage(workDir)
        val inDir = File(workDir, "in").apply { mkdirs() }
        File(inDir, "empty.gpx").writeText("""<?xml version="1.0"?><gpx version="1.1" creator="t"><trk><trkseg></trkseg></trk></gpx>""")
        repo.settings.localImportFolderUri = storage.uriFor(inDir)
        repo.settings.localImportMode = LocalAutoSync.IMPORT_MODE_FULL
        val protectedRes = LocalAutoSync.importNow(context, repo, storage = storage)
        assertEquals(LocalAutoSync.RESULT_EMPTY_SNAPSHOT, protectedRes.result)
        assertEquals(1, repo.countAll())
        val confirmed = LocalAutoSync.importNow(context, repo, allowEmptySnapshot = true, storage = storage)
        assertTrue(confirmed.ok)
        assertEquals(0, repo.countAll())
    }

    // T-11 invalid / missing folder fails clearly
    @Test fun t11_missingFolderFailsClearly() {
        val storage = FileSyncStorage(workDir)
        repo.settings.localExportFolderUri = storage.uriFor(File(workDir, "missing"))
        val res = LocalAutoSync.exportNow(context, repo, storage)
        assertFalse(res.ok)
        assertTrue(res.message.contains("重新选择") || res.message.contains("不可用"))
        repo.settings.localImportFolderUri = ""
        repo.settings.localImportMode = LocalAutoSync.IMPORT_MODE_FULL
        val imp = LocalAutoSync.importNow(context, repo, storage = storage)
        assertFalse(imp.ok)
        assertTrue(imp.message.contains("尚未选择"))
    }

    // T-12 write failure keeps previous backups and reports failure
    @Test fun t12_writeFailureKeepsOldBackup() {
        val storage = FileSyncStorage(workDir)
        val outDir = File(workDir, "out")
        setupExport(storage, outDir)
        repo.merge(listOf(pt()), "a")
        assertTrue(LocalAutoSync.exportNow(context, repo, storage, 1_760_000_000_000L).ok)
        val old = backupFile(outDir)
        val oldText = old.readText()
        repo.merge(listOf(pt(lat = 29.7, time = 1_700_000_020_000L)), "b")
        storage.failAfterBytes = 10
        val res = LocalAutoSync.exportNow(context, repo, storage, 1_760_000_001_000L)
        assertFalse(res.ok)
        assertEquals(LocalAutoSync.RESULT_FAILED, res.result)
        assertEquals(oldText, old.readText())
        assertEquals(1, File(outDir, LocalAutoSync.BACKUP_SUBDIR_NAME).listFiles()!!.count { it.name.endsWith(".json") })
        assertFalse(repo.settings.localExportLastResult == LocalAutoSync.RESULT_SUCCESS)
    }

    // T-13 interrupted temp file is ignored by import and cleaned on next export
    @Test fun t13_tempFileIgnoredAndCleaned() {
        val storage = FileSyncStorage(workDir)
        val outDir = File(workDir, "out")
        setupExport(storage, outDir)
        val backupDir = File(outDir, LocalAutoSync.BACKUP_SUBDIR_NAME).apply { mkdirs() }
        File(backupDir, ".tv-leftover.json.part").writeText("""{"format":"timelinevoyager-backup","version":2,"points":[]}""")
        File(backupDir, "leftover.tmp").writeText("bad")
        repo.merge(listOf(pt()), "a")
        assertTrue(LocalAutoSync.exportNow(context, repo, storage, 1_760_000_000_000L).ok)
        assertFalse(File(backupDir, ".tv-leftover.json.part").exists())
        assertTrue(File(backupDir, "leftover.tmp").exists()) // 非本应用命名不擅自删除
        // 临时文件也不会被当作合法导入快照
        val inDir = File(workDir, "in").apply { mkdirs() }
        File(inDir, ".tv-x.json.part").writeText("""{"format":"timelinevoyager-backup","version":2,"points":[]}""")
        val inStorage = FileSyncStorage(workDir)
        repo.settings.localImportFolderUri = inStorage.uriFor(inDir)
        repo.settings.localImportMode = LocalAutoSync.IMPORT_MODE_FULL
        val imp = LocalAutoSync.importNow(context, repo, storage = inStorage)
        assertFalse(imp.ok)
        assertTrue(imp.message.contains("没有支持"))
        assertEquals(1, repo.countAll())
        storage.failAfterBytes = 5
        val failRes = LocalAutoSync.exportNow(context, repo, storage, 1_760_000_002_000L)
        assertFalse(failRes.ok)
        assertTrue(File(backupDir, "TimelineVoyager-backup-20260101").exists() == false)
    }

    // T-14 WorkScheduler pure trigger calculation & unique work-style naming remains deterministic
    @Test fun t14_nextTriggerCalculationIsStable() {
        val s = repo.settings
        s.localImportFreq = "daily"
        s.localImportTime = "09:30"
        s.localImportFolderUri = "content://test/folder"
        val now = java.time.ZonedDateTime.of(2026, 12, 29, 8, 0, 0, 0, java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val next = WorkScheduler.nextTrigger(s, WorkScheduler.DIRECTION_IMPORT, now)
        assertTrue(next > now)
        val next2 = WorkScheduler.nextTrigger(s, WorkScheduler.DIRECTION_IMPORT, now)
        assertEquals(next, next2)
        s.localImportFreq = "off"
        assertEquals(0L, WorkScheduler.nextTrigger(s, WorkScheduler.DIRECTION_IMPORT, now))
    }

    // T-15 global lock serializes concurrent operations even on exception and releases lock
    @Test fun t15_globalOperationLockSerializesAndReleases() {
        val events = java.util.Collections.synchronizedList(ArrayList<String>())
        val entered = CountDownLatch(1)
        val t1 = Thread {
            try {
                DataOperationLock.withLock {
                    events.add("A-in"); entered.countDown(); Thread.sleep(250); events.add("A-out")
                    throw RuntimeException("boom")
                }
            } catch (_: RuntimeException) {}
        }
        t1.start(); assertTrue(entered.await(2, TimeUnit.SECONDS))
        val t2 = Thread { DataOperationLock.withLock { events.add("B-in"); events.add("B-out") } }
        t2.start(); t1.join(3000); t2.join(3000)
        assertEquals(listOf("A-in", "A-out", "B-in", "B-out"), events.toList())
        assertFalse(DataOperationLock.isLocked())
    }

    // T-16 same import and export folder does not import own backups
    @Test fun t16_sameImportAndExportFolderDoesNotImportOwnBackup() {
        val storage = FileSyncStorage(workDir)
        val shared = File(workDir, "shared").apply { mkdirs() }
        repeat(2) { i ->
            val p = File(shared, "track$i.gpx")
            p.writeText("""<?xml version="1.0"?><gpx version="1.1"><trk><trkseg><trkpt lat="${29.5 + i * 0.1}" lon="106.5"><time>2024-01-0${i + 1}T00:00:00Z</time></trkpt></trkseg></trk></gpx>""")
            p.setLastModified(1_760_000_000_000L + i * 1000)
        }
        repo.settings.localImportFolderUri = storage.uriFor(shared)
        repo.settings.localImportMode = LocalAutoSync.IMPORT_MODE_FULL
        val first = LocalAutoSync.importNow(context, repo, storage = storage)
        assertTrue(first.message, first.ok)
        assertEquals(1, repo.countAll())
        setupExport(storage, shared)
        assertTrue(LocalAutoSync.exportNow(context, repo, storage, 1_760_000_100_000L).ok)
        // 再次全量导入同一目录：仍读取原 GPX，不会把子文件夹里的备份当作导入源
        val second = LocalAutoSync.importNow(context, repo, storage = storage)
        assertTrue(second.ok)
        assertEquals(1, repo.countAll())
        assertTrue(File(shared, LocalAutoSync.BACKUP_SUBDIR_NAME).isDirectory)
    }

    // T-17 legacy v1 & incremental JSON files remain readable
    @Test fun t17_legacyV1AndIncrementalJsonReadable() {
        val v1 = """{"format":"timelinevoyager-backup","version":1,"exportedAt":"2025-01-01T00:00:00Z","scope":"full","points":[{"lat":29.5,"lng":106.5,"time":1700000000000,"kind":"track","segment":null,"meta":null}]}"""
        val o1 = Importers.parseBackupText(v1)
        assertTrue(o1 is ParseOutcome.Success)
        val b1 = (o1 as ParseOutcome.Success).file.backup!!
        assertEquals(BackupFormat.LEGACY_VERSION, b1.metadata.version)
        assertEquals("backup_v1", b1.points[0].sourceId)
        val inc = """{"format":"timelinevoyager-backup","version":1,"exportedAt":"2025-01-02T00:00:00Z","scope":"incremental","points":[{"lat":29.6,"lng":106.6,"time":1700000001000}]}"""
        val o2 = Importers.parseBackupText(inc)
        assertTrue(o2 is ParseOutcome.Success)
        assertEquals("incremental", (o2 as ParseOutcome.Success).file.backup!!.metadata.scope)
        val merge = repo.merge(o2.file.points, "legacy-inc")
        assertEquals(1, merge.added)
        // 含非法字段的 v1 应整体报错
        val badV1 = """{"format":"timelinevoyager-backup","version":1,"points":[{"lat":"x","lng":106.5}]}"""
        assertTrue(Importers.parseBackupText(badV1) is ParseOutcome.ParseError)
    }

    // T-17b 旧版 v1 完整备份可直接用于完整恢复（结构校验路径）
    @Test fun t17b_legacyV1FullBackupCanBeRestored() {
        repo.merge(listOf(pt(lat = 28.0, lng = 105.0)), "current")
        val v1 = """{"format":"timelinevoyager-backup","version":1,"exportedAt":"2025-01-01T00:00:00Z","scope":"full","points":[{"lat":29.5,"lng":106.5,"time":1700000000000,"name":"legacy","kind":"track","segment":"s","meta":"m"}]}"""
        val f = jsonFile("v1full.json", v1)
        val uri = Uri.parse("content://test/v1full.json")
        org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStream(uri, f.inputStream())
        val result = LocalAutoSync.restoreBackup(context, repo, uri)
        assertTrue(result.message, result.ok)
        assertEquals(1, repo.countAll())
        val restored = repo.loadAll().single()
        assertEquals("legacy", restored.name)
        assertEquals("s", restored.segment)
        assertEquals("m", restored.meta)
        val stored = ArrayList<com.timelinevoyager.app.data.StoredPoint>()
        repo.forEachRecord { stored.add(it) }
        assertEquals("backup_v1", stored.single().sourceId)
    }

    // T-18 WAL mode database backup is consistent and verifiable
    @Test fun t18_walDatabaseBackupIsConsistentAndVerified() {
        repo.clearAll()
        val db = SQLiteDatabase.openDatabase(context.getDatabasePath("tv_native.db").path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            db.enableWriteAheadLogging()
            val stmt = db.compileStatement("INSERT OR REPLACE INTO points(source_id,key,time,lat,lng,kind) VALUES(?,?,?,?,?,?)")
            for (i in 0 until 600) {
                stmt.clearBindings(); stmt.bindString(1, "src"); stmt.bindString(2, "k$i"); stmt.bindLong(3, 1_700_000_000_000L + i)
                stmt.bindDouble(4, 29.0 + i * 1e-4); stmt.bindDouble(5, 106.0); stmt.bindString(6, KIND_TRACK)
                stmt.executeInsert()
            }
        } finally { db.close() }
        val backup = DatabaseBackup.backup(context, "wal-test")
        assertNotNull(backup)
        val shaFile = File(backup!!.path + ".sha256")
        assertTrue(shaFile.exists())
        val check = SQLiteDatabase.openDatabase(backup.path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            check.rawQuery("PRAGMA integrity_check", null).use { c -> assertTrue(c.moveToFirst()); assertEquals("ok", c.getString(0)) }
            check.rawQuery("SELECT COUNT(*) FROM points", null).use { c -> assertTrue(c.moveToFirst()); assertEquals(600, c.getInt(0)) }
        } finally { check.close() }
    }

    @Test fun t19b_readAllDeduplicatesCrossSourceExactPointsAndKeepsTrackConnectivity() {
        val p1 = pt(lat = 29.5, lng = 106.5, time = 1_700_000_000_000L, segment = "seg1")
        val p2 = pt(lat = 29.501, lng = 106.5, time = 1_700_000_060_000L, segment = "seg1")
        assertEquals(2, repo.merge(listOf(p1, p2), "folder", sourceId = SOURCE_FOLDER).added)
        assertEquals(2, repo.merge(listOf(p1, p2), "manual", sourceId = SOURCE_MANUAL).added)
        // 存储层保留两个来源的 4 条记录（导出/备份不丢来源），但读取层返回 2 个唯一物理点位。
        assertEquals(4, repo.countAll())
        val loaded = repo.loadAll()
        assertEquals(2, loaded.size)
        val runs = com.timelinevoyager.app.domain.LineRules.buildRuns(loaded, com.timelinevoyager.app.domain.LineRules.DEFAULTS, 30000)
        assertEquals(1, runs.size)
        val km = com.timelinevoyager.app.domain.StatsEngine.totalDistance(loaded)
        assertTrue("duplicate cross-source points must not zero out distance", km > 0.05)

        // UI 导入/文件夹自动导入启用跨来源跳过：不会把已有物理点位重复写入新来源。
        repo.clearAll()
        assertEquals(2, repo.merge(listOf(p1, p2), "folder", sourceId = SOURCE_FOLDER).added)
        val dupe = repo.merge(listOf(p1, p2), "manual", sourceId = SOURCE_MANUAL, skipExistingAcrossSources = true)
        assertEquals(0, dupe.added)
        assertEquals(2, dupe.skipped)
        assertEquals(2, repo.countAll())
        assertEquals(2, repo.loadAll().size)
    }

    // T-19 dedup semantics: source scoped, discrete never overwrites track, 7-decimal close coords documented
    @Test fun t19_dedupSemanticsSourceScopedAndExtremeCloseCoordinates() {
        val base = pt(lat = 29.50000001, lng = 106.50000001, time = 1_700_000_000_000L, kind = KIND_TRACK)
        assertEquals(1, repo.merge(listOf(base), "src1", sourceId = "s1").added)
        // 不同来源同 key 保留两条
        val other = base.copy(meta = "from-s2")
        assertEquals(1, repo.merge(listOf(other), "src2", sourceId = "s2").added)
        assertEquals(2, repo.countAll())
        // 同来源内极近坐标按 7 位小数 key 视为同一条（明确语义）
        val close = base.copy(lat = 29.50000002, lng = 106.50000002)
        assertEquals(base.key, close.key)
        assertEquals(0, repo.merge(listOf(close), "src1b", sourceId = "s1").added)
        assertEquals(2, repo.countAll())
        // 同文件内离散点不覆盖轨迹点
        val sameFile = Importers.dedupWithinFile(listOf(base, base.copy(kind = KIND_PHOTO)))
        assertEquals(1, sameFile.size)
        assertEquals(KIND_TRACK, sameFile[0].kind)
    }

    // T-20 checksum tamper / unknown version / partial import semantics
    @Test fun t20_checksumTamperAndPartialImport() {
        repo.merge(listOf(pt()), "seed")
        val storage = FileSyncStorage(workDir)
        val outDir = File(workDir, "out")
        setupExport(storage, outDir)
        assertTrue(LocalAutoSync.exportNow(context, repo, storage, 1_760_000_000_000L).ok)
        val file = backupFile(outDir)
        val text = file.readText()
        val tampered = text.replace("\"lat\":29.5", "\"lat\":29.6")
        assertTrue(Importers.parseBackupText(tampered) is ParseOutcome.ParseError)
        val unknown = JSONObject(text).put("version", 99).toString()
        assertTrue(Importers.parseBackupText(unknown) is ParseOutcome.ParseError)
        val truncated = text.dropLast(5)
        assertTrue(Importers.parseBackupText(truncated) is ParseOutcome.ParseError)
        // partial CSV is rejected for full replacement
        val inDir = File(workDir, "in").apply { mkdirs() }
        File(inDir, "partial.csv").writeText("latitude,longitude,time\n29.5,106.5,1700000000000\nbad,row\n")
        repo.settings.localImportFolderUri = storage.uriFor(inDir)
        repo.settings.localImportMode = LocalAutoSync.IMPORT_MODE_FULL
        val res = LocalAutoSync.importNow(context, repo, storage = storage)
        assertFalse(res.ok)
        assertTrue(res.message.contains("无法解析") || res.message.contains("跳过"))
        assertEquals(1, repo.countAll())
    }

    // T-21 incremental import isolates bad file and indexes by SHA-256 not size/mtime
    @Test fun t21_incrementalIsolationAndShaIndex() {
        val storage = FileSyncStorage(workDir)
        val inDir = File(workDir, "in").apply { mkdirs() }
        val good = File(inDir, "01-good.gpx")
        good.writeText("""<?xml version="1.0"?><gpx version="1.1"><trk><trkseg><trkpt lat="29.5" lon="106.5"><time>2024-01-01T00:00:00Z</time></trkpt></trkseg></trk></gpx>""")
        val bad = File(inDir, "02-bad.gpx")
        bad.writeText("""<?xml version="1.0"?><gpx version="1.1"><trk><trkseg><trkpt lat="29.6" lon="106.6">""")
        val good2 = File(inDir, "03-good.gpx")
        good2.writeText("""<?xml version="1.0"?><gpx version="1.1"><trk><trkseg><trkpt lat="29.7" lon="106.7"><time>2024-01-03T00:00:00Z</time></trkpt></trkseg></trk></gpx>""")
        val t = 1_760_000_000_000L
        good.setLastModified(t); bad.setLastModified(t + 1000); good2.setLastModified(t + 2000)
        repo.settings.localImportFolderUri = storage.uriFor(inDir)
        repo.settings.localImportMode = LocalAutoSync.IMPORT_MODE_INCREMENTAL
        val first = LocalAutoSync.importNow(context, repo, storage = storage)
        assertFalse(first.ok)
        assertEquals(2, repo.countAll()) // 坏文件不阻塞后面的好文件
        assertTrue(first.message.contains("02-bad") || first.message.contains("失败"))
        val processed = JSONObject(repo.settings.localImportProcessed)
        assertEquals("failed", processed.getJSONObject("02-bad.gpx").getString("status"))
        val shaBefore = processed.getJSONObject("01-good.gpx").getString("sha256")
        // 相同大小+相同 mtime 但内容不同：必须重新导入
        good.writeText("""<?xml version="1.0"?><gpx version="1.1"><trk><trkseg><trkpt lat="29.9" lon="106.9"><time>2024-01-04T00:00:00Z</time></trkpt></trkseg></trk></gpx>""")
        good.setLastModified(t)
        val second = LocalAutoSync.importNow(context, repo, storage = storage)
        assertEquals(3, repo.countAll())
        val processed2 = JSONObject(repo.settings.localImportProcessed)
        assertFalse(shaBefore == processed2.getJSONObject("01-good.gpx").getString("sha256"))
        // 同一坏内容不无限重试，但继续提示
        val third = LocalAutoSync.importNow(context, repo, storage = storage)
        assertFalse(third.ok)
        assertEquals(3, repo.countAll())
        assertTrue(third.message.contains("失败"))
    }

    // T-22 restore rejects incremental/empty without confirmation and creates pre-restore backup
    @Test fun t22_restoreGuardsAndPrestoreBackup() {
        repo.merge(listOf(pt()), "seed")
        val storage = FileSyncStorage(workDir)
        val inc = jsonFile("inc.json", """{"format":"timelinevoyager-backup","version":1,"scope":"incremental","points":[{"lat":29.5,"lng":106.5,"time":1700000000000}]}""")
        val incUri = Uri.parse("content://test/inc.json")
        org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStream(incUri, inc.inputStream())
        val r1 = LocalAutoSync.restoreBackup(context, repo, incUri)
        assertFalse(r1.ok)
        assertTrue(r1.message.contains("增量"))
        assertEquals(1, repo.countAll())
        // empty v2 valid backup
        val emptyJson = """{"format":"timelinevoyager-backup","version":2,"exportedAt":"2026-01-01T00:00:00Z","scope":"full","recordCount":0,"checksum":"${BackupFormat.checksum(emptyList())}","points":[]}"""
        val empty = jsonFile("empty.json", emptyJson)
        val emptyUri = Uri.parse("content://test/empty.json")
        org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStream(emptyUri, empty.inputStream())
        val inspect = LocalAutoSync.inspectBackup(context, emptyUri)
        assertTrue(inspect.ok)
        assertEquals(0, inspect.preview!!.total)
        org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStream(emptyUri, empty.inputStream())
        val r2 = LocalAutoSync.restoreBackup(context, repo, emptyUri)
        assertEquals(LocalAutoSync.RESULT_EMPTY_SNAPSHOT, r2.result)
        assertEquals(1, repo.countAll())
        org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStream(emptyUri, empty.inputStream())
        val r3 = LocalAutoSync.restoreBackup(context, repo, emptyUri, allowEmptySnapshot = true)
        assertTrue(r3.ok)
        assertEquals(0, repo.countAll())
        assertTrue(DatabaseBackup.list(context).any { it.name.contains("pre-restore") })
    }

    // T-22b v6-to-v7 migration keeps points and creates the geofence table
    @Test fun t22b_v6MigrationCreatesGeofencesWithoutLosingPoints() {
        val file = context.getDatabasePath(PointDatabase.DB_NAME).apply { parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            old.execSQL("""CREATE TABLE points (source_id TEXT NOT NULL, key TEXT NOT NULL, time INTEGER, lat REAL NOT NULL, lng REAL NOT NULL, name TEXT, accuracy REAL, altitude REAL, velocity REAL, kind TEXT NOT NULL DEFAULT 'unknown', segment TEXT, meta TEXT, uploaded INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(source_id,key))""")
            old.execSQL("CREATE INDEX idx_points_time ON points(time)")
            old.execSQL("CREATE INDEX idx_points_key ON points(key)")
            old.execSQL("INSERT INTO points(source_id,key,time,lat,lng,kind) VALUES('legacy','k1',1700000000000,35.0,120.0,'track')")
            old.version = 6
        }
        val upgraded = PointDatabase(context)
        try {
            assertEquals(1, upgraded.count())
            assertTrue(upgraded.geofences().isEmpty())
        } finally { upgraded.close() }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { assertEquals(7, it.version) }
    }

    // T-23 v2 checksums stay readable and v3 backups round-trip map geofences
    @Test fun t23_v2ChecksumCompatibilityAndV3GeofenceRoundTrip() {
        val v2 = """{"format":"timelinevoyager-backup","version":2,"scope":"full","recordCount":0,"checksum":"${BackupFormat.checksum(emptyList())}","points":[]}"""
        val oldOutcome = Importers.parseBackupText(v2)
        assertTrue(oldOutcome is ParseOutcome.ValidEmpty)
        assertTrue((oldOutcome as ParseOutcome.ValidEmpty).file.metadata!!.checksumVerified)

        repo.merge(listOf(pt()), "seed")
        val zone = GeofenceZone("test-fence", "测试围栏", 29.5, 106.5, 240, true, true, 1234L)
        repo.db.upsertGeofence(zone)
        val output = ByteArrayOutputStream()
        repo.export(ExportFormat.JSON, output)
        val text = output.toString(Charsets.UTF_8.name())
        val parsed = Importers.parseBackupText(text)
        assertTrue(parsed.toString(), parsed is ParseOutcome.Success)
        val document = (parsed as ParseOutcome.Success).file.backup!!
        assertEquals(BackupFormat.VERSION, document.metadata.version)
        assertEquals(listOf(zone), document.geofences)
        assertTrue(document.metadata.checksumVerified)
        assertTrue(Importers.parseBackupText(text.replace("\"radiusMeters\":240", "\"radiusMeters\":241")) is ParseOutcome.ParseError)

        repo.db.upsertGeofence(zone.copy(name = "被替换的名称"))
        repo.restoreBackup(document)
        assertEquals(listOf(zone), repo.db.geofences())
    }


    @Test fun gpxAccuracyUsesStandardExtensionsAndParsesBack() {
        repo.merge(listOf(pt()), "seed")
        val output = ByteArrayOutputStream()
        repo.export(ExportFormat.GPX, output)
        val text = output.toString(Charsets.UTF_8.name())
        assertTrue(text, text.contains("<extensions><tv:accuracy>5.0</tv:accuracy></extensions>"))
        assertFalse("trkpt/wpt 下不得直接写非标准 accuracy 元素", text.contains("<accuracy>"))
        val parsed = Importers.parseTextOutcome(text, "track.gpx")
        assertTrue(parsed.toString(), parsed is ParseOutcome.Success)
        val point = (parsed as ParseOutcome.Success).file.points.single()
        assertEquals(5.0, point.accuracy ?: 0.0, 0.001)
    }

    // T-20(隐私) GPS 仅在用户主动启动后持续记录，声明并说明前台/后台定位与电池优化相关权限
    @Test fun t20b_manifestAndPrivacyDisclosure() {
        val manifest = File("src/main/AndroidManifest.xml").let { if (it.exists()) it else File("app/src/main/AndroidManifest.xml") }
        if (manifest.exists()) {
            val text = manifest.readText()
            assertTrue(text.contains("android.permission.INTERNET"))
            assertTrue(text.contains("android.permission.ACCESS_FINE_LOCATION"))
            assertTrue(text.contains("android.permission.FOREGROUND_SERVICE_LOCATION"))
            assertTrue(text.contains("android.permission.ACCESS_BACKGROUND_LOCATION"))
            assertFalse(text.contains("android.permission.NEARBY_WIFI_DEVICES"))
            assertTrue(text.contains("android.permission.POST_NOTIFICATIONS"))
            assertFalse(text.contains("android.permission.SCHEDULE_EXACT_ALARM"))
        }
        val readme = listOf(File("README.md"), File("../../README.md"), File("../README.md")).firstOrNull { it.exists() }
        if (readme != null) {
            val text = readme.readText()
            assertTrue(text.contains("OpenFreeMap"))
            assertTrue(text.contains("自动调整地图视野") || text.contains("自动调整"))
            assertTrue(text.contains("推断"))
            assertTrue(text.contains("GPS 连续记录"))
            assertFalse(text.contains("WebDAV 客户端"))
        }
    }

    // T-23 privacy/README & version metadata static assertions
    @Test fun t23_readmeDocumentsPrivacyAutoFitAndVersion() {
        assertEquals("1.0", com.timelinevoyager.app.BuildConfig.VERSION_NAME)
        assertEquals(20, com.timelinevoyager.app.BuildConfig.VERSION_CODE)
        val readme = File("../../README.md").let { if (it.exists()) it else File("../README.md") }.let {
            if (it.exists()) it else File("README.md")
        }
        if (readme.exists()) {
            val text = readme.readText()
            assertTrue("README 应说明默认自动取景", text.contains("取景") || text.contains("自动"))
            assertTrue("README 应说明地图服务/隐私边界", text.contains("OpenFreeMap") || text.contains("隐私"))
        }
    }

    // T-24 valid GeoJSON with trailing newline must pass validation; trailing garbage must still fail
    @Test fun t24_geojsonTrailingWhitespaceAcceptedButTrailingGarbageRejected() {
        val geojson = """{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"Point","coordinates":[106.4796341,29.4640508]},"properties":{"time":"2026-12-30T07:51:24.000Z","accuracy":15.7,"altitude":228,"speed":0,"bearing":0}}]}"""
        for (suffix in listOf("", "\n", "\r\n  \n")) {
            val outcome = Importers.parseTextOutcome(geojson + suffix, "colota.geojson")
            assertTrue("合法 GeoJSON 不应校验失败: $outcome", outcome is ParseOutcome.Success)
            assertEquals(1, (outcome as ParseOutcome.Success).file.points.size)
        }
        val bad = Importers.parseTextOutcome(geojson + "\n{}", "bad.geojson")
        assertTrue(bad is ParseOutcome.ParseError)
    }
}
