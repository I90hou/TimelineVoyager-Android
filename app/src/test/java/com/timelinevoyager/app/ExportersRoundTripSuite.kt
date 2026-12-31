// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.ExportFormat
import com.timelinevoyager.app.data.Exporters
import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.data.Importers
import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.KIND_WAYPOINT
import com.timelinevoyager.app.data.ParseOutcome
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.data.TrackPoint
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * 阶段三补测（A-11）：导出器四格式（JSON v3 备份 / GeoJSON / GPX / CSV）真实写出后回读校验，
 * 覆盖字段保真、空库、离散点、特殊字符与异常参数。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExportersRoundTripSuite {
    private lateinit var context: Context
    private lateinit var repo: PointRepository

    private val t0 = 1_767_323_045_000L // 2026-01-02T03:04:05Z

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("tv_native.db")
        context.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        repo = PointRepository(context)
    }

    @After
    fun tearDown() {
        context.deleteDatabase("tv_native.db")
    }

    private fun samplePoints(): List<TrackPoint> = listOf(
        TrackPoint(29.4640508, 106.4796341, t0, "起点", 8.0, 300.0, 1.5, KIND_TRACK, "seg1", "{\"src\":\"qa\"}"),
        TrackPoint(29.4650508, 106.4806341, t0 + 60_000L, "A&B <\"x\"> 'y', 逗号", 12.5, 310.0, 4.25, KIND_TRACK, "seg1", null),
        TrackPoint(29.4660508, 106.4816341, t0 + 120_000L, null, null, null, null, KIND_TRACK, "seg2", null),
        TrackPoint(29.4670508, 106.4826341, t0 + 180_000L, "照片 \"双引号\"", 5.0, null, null, KIND_PHOTO, null, "{\"photo\":1}"),
        TrackPoint(29.4680508, 106.4836341, null, "到访点\n换行", null, 320.0, null, KIND_WAYPOINT, null, null)
    )

    private fun seed() {
        repo.db.insertIncremental(samplePoints(), "manual", skipExistingAcrossSources = false)
        repo.db.upsertGeofence(GeofenceZone("g-1", "家 & \"窝\"", 29.4650508, 106.4806341, 150, enabled = true, pauseRecording = true, createdAt = 1_700_000_000_000L))
    }

    @Test fun jsonBackupRoundTripPreservesPointsSourcesKeysAndGeofences() {
        seed()
        val bytes = ByteArrayOutputStream().use { out ->
            val res = Exporters.writeJsonBackup(out, repo.db)
            assertEquals(5, res.count)
            out.toByteArray()
        }
        val text = bytes.toString(StandardCharsets.UTF_8)
        val root = JSONObject(text)
        assertEquals("timelinevoyager-backup", root.getString("format"))
        assertEquals(3, root.getInt("version"))
        assertEquals("full", root.getString("scope"))
        assertEquals(5, root.getInt("recordCount"))
        assertTrue(root.getString("checksum").matches(Regex("[0-9a-f]{64}")))

        val outcome = Importers.parseBackupText(text)
        assertTrue("应解析成功: $outcome", outcome is ParseOutcome.Success)
        val file = (outcome as ParseOutcome.Success).file
        val doc = file.backup ?: error("backup missing")
        assertEquals(5, doc.points.size)
        assertEquals(1, doc.geofences.size)
        assertTrue(doc.metadata.checksumVerified)

        // 逐条与数据库记录比对（含 sourceId / key）
        val expected = ArrayList<com.timelinevoyager.app.data.StoredPoint>()
        repo.forEachRecord { expected.add(it) }
        assertEquals(expected.size, doc.points.size)
        for (i in expected.indices) {
            val e = expected[i]
            val a = doc.points[i]
            assertEquals(e.sourceId, a.sourceId)
            assertEquals(e.key, a.key)
            assertEquals(e.point, a.point)
        }
        val zone = doc.geofences.single()
        assertEquals("g-1", zone.id)
        assertEquals("家 & \"窝\"", zone.name)
        assertEquals(150, zone.radiusMeters)
        assertEquals(29.4650508, zone.lat, 0.0)
        assertEquals(1_700_000_000_000L, zone.createdAt)

        // 篡改任一点位后摘要必须校验失败
        val tampered = text.replaceFirst("29.4640508", "29.4640509")
        assertTrue(tampered != text)
        assertTrue(Importers.parseBackupText(tampered) is ParseOutcome.ParseError)
    }

    @Test fun jsonBackupEmptyDatabaseIsValidEmptyAndIncrementalRejected() {
        val bytes = ByteArrayOutputStream().use { out ->
            val res = Exporters.writeJsonBackup(out, repo.db)
            assertEquals(0, res.count)
            out.toByteArray()
        }
        val outcome = Importers.parseBackupText(bytes.toString(StandardCharsets.UTF_8))
        assertTrue("空库导出应可解析为 ValidEmpty: $outcome", outcome is ParseOutcome.ValidEmpty)

        try {
            Exporters.write(ExportFormat.JSON, ByteArrayOutputStream(), repo.db, onlyNew = true)
            fail("增量 JSON 备份应被拒绝")
        } catch (expected: IllegalArgumentException) {
            // ok
        }
        try {
            Exporters.write("unknown", ByteArrayOutputStream(), repo.db, onlyNew = false)
            fail("未知格式应抛异常")
        } catch (expected: IllegalArgumentException) {
            // ok
        }
    }

    @Test fun geojsonExportRoundTripKeepsCoordinatesOrderAndProperties() {
        seed()
        val bytes = ByteArrayOutputStream().use { out ->
            val res = Exporters.writeGeoJson(out, repo.db)
            assertEquals(5, res.count)
            out.toByteArray()
        }
        val root = JSONObject(bytes.toString(StandardCharsets.UTF_8))
        assertEquals("FeatureCollection", root.getString("type"))
        assertEquals("TimelineVoyager", root.getString("name"))
        val features = root.getJSONArray("features")
        assertEquals(5, features.length())
        // 坐标顺序固定 [lng, lat, altitude]
        val firstCoords = features.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(106.4796341, firstCoords.getDouble(0), 1e-12)
        assertEquals(29.4640508, firstCoords.getDouble(1), 1e-12)
        assertEquals(300.0, firstCoords.getDouble(2), 1e-12)

        val outcome = Importers.parseTextOutcome(bytes.toString(StandardCharsets.UTF_8), "export.geojson")
        assertTrue("GeoJSON 回读应成功: $outcome", outcome is ParseOutcome.Success)
        val parsed = (outcome as ParseOutcome.Success).file.points
        assertEquals(5, parsed.size)
        val expected = repo.loadAll()
        assertEquals(expected.size, parsed.size)
        for (i in expected.indices) {
            val e = expected[i]
            val a = parsed[i]
            assertEquals(e.lat, a.lat, 1e-9)
            assertEquals(e.lng, a.lng, 1e-9)
            assertEquals(e.time, a.time)
            assertEquals(e.name, a.name)
            assertEquals(e.accuracy, a.accuracy)
            assertEquals(e.altitude, a.altitude)
            assertEquals(e.velocity, a.velocity)
            assertEquals(e.kind, a.kind)
            assertEquals(e.segment, a.segment)
            assertEquals(e.meta, a.meta)
        }
    }

    @Test fun gpxExportRoundTripPreservesKindsSegmentsAccuracyAndXmlEscaping() {
        seed()
        val bytes = ByteArrayOutputStream().use { out ->
            val res = Exporters.writeGpx(out, repo.db)
            assertEquals(5, res.count)
            out.toByteArray()
        }
        val xml = bytes.toString(StandardCharsets.UTF_8)
        assertTrue(xml.contains("<gpx version=\"1.1\""))
        assertTrue(xml.contains("xmlns:tv=\"urn:timelinevoyager:gpx:extensions\""))
        assertTrue("XML 特殊字符应转义", xml.contains("A&amp;B &lt;&quot;x&quot;&gt; &apos;y&apos;, 逗号"))
        assertTrue("照片轨迹应带类型标记", xml.contains("<type>photo-location-connection</type>"))
        assertTrue("到访点应导出为 wpt", xml.contains("<wpt lat=\"29.4680508\" lon=\"106.4836341\">"))
        assertTrue("精度应放入标准 extensions", xml.contains("<extensions><tv:accuracy>8.0</tv:accuracy></extensions>"))

        val outcome = Importers.parseStreamOutcome(ByteArrayInputStream(bytes), "export.gpx")
        assertTrue("GPX 回读应成功: $outcome", outcome is ParseOutcome.Success)
        val pts = (outcome as ParseOutcome.Success).file.points
        assertEquals(5, pts.size)

        val p0 = pts[0]
        assertEquals(29.4640508, p0.lat, 1e-7)
        assertEquals(106.4796341, p0.lng, 1e-7)
        assertEquals(t0, p0.time)
        assertEquals("起点", p0.name)
        assertEquals(8.0, p0.accuracy!!, 0.0)
        assertEquals(300.0, p0.altitude!!, 0.0)
        assertEquals(KIND_TRACK, p0.kind)
        assertEquals("A&B <\"x\"> 'y', 逗号", pts[1].name)

        // 不同 segment 的行保留为不同 trkseg → 解析出的 segment 不同，不会跨段连线
        assertNotNull(p0.segment)
        assertTrue("不同分段应保持不同", p0.segment != pts[2].segment)
        assertEquals(p0.segment, pts[1].segment)

        // 照片点：kind=photo，永不连线；保留名称与扩展元数据
        val photo = pts[3]
        assertEquals(KIND_PHOTO, photo.kind)
        assertTrue(photo.isDiscrete)
        assertEquals("照片 \"双引号\"", photo.name)
        assertEquals(5.0, photo.accuracy!!, 0.0)
        assertTrue(photo.meta!!.contains("photo-location-connection"))

        // 到访点：wpt → waypoint，无 segment，无时间也被保留
        val wp = pts[4]
        assertEquals(KIND_WAYPOINT, wp.kind)
        assertTrue(wp.isDiscrete)
        assertNull(wp.time)
        assertNull(wp.segment)
        assertEquals(320.0, wp.altitude!!, 0.0)
        assertEquals("到访点\n换行", wp.name)

        // GPX 不导出速度字段
        assertNull(p0.velocity)
    }

    @Test fun csvExportRoundTripKeepsQuotingAndAllColumns() {
        seed()
        val bytes = ByteArrayOutputStream().use { out ->
            val res = Exporters.writeCsv(out, repo.db)
            assertEquals(5, res.count)
            out.toByteArray()
        }
        val csv = bytes.toString(StandardCharsets.UTF_8)
        assertTrue(csv.startsWith("latitude,longitude,iso_time,time,name,accuracy,altitude,velocity,kind,segment,meta\n"))
        assertTrue(csv.contains("\"A&B <\"\"x\"\"> 'y', 逗号\""))

        val outcome = Importers.parseCsv(csv)
        assertEquals(5, outcome.size)
        val expected = repo.loadAll()
        for (i in expected.indices) {
            val e = expected[i]
            val a = outcome[i]
            assertEquals(e.lat, a.lat, 1e-7)
            assertEquals(e.lng, a.lng, 1e-7)
            assertEquals(e.time, a.time)
            assertEquals(e.name, a.name)
            assertEquals(e.accuracy, a.accuracy)
            assertEquals(e.altitude, a.altitude)
            assertEquals(e.velocity, a.velocity)
            assertEquals(e.kind, a.kind)
            assertEquals(e.segment, a.segment)
            assertEquals(e.meta, a.meta)
        }
    }

    @Test fun exportFormatMetadataAndWriteDispatcherUseSameFormats() {
        seed()
        assertEquals("gpx", ExportFormat.extension(ExportFormat.GPX))
        assertEquals("text/csv", ExportFormat.mime(ExportFormat.CSV))
        assertEquals("GPX", ExportFormat.label(ExportFormat.GPX))
        assertEquals(listOf("json", "geojson", "gpx", "csv"), ExportFormat.ALL)
        for ((fmt, ext) in listOf(ExportFormat.GEOJSON to ".geojson", ExportFormat.GPX to ".gpx", ExportFormat.CSV to ".csv")) {
            val bytes = ByteArrayOutputStream().use { out ->
                val r = Exporters.write(fmt, out, repo.db, onlyNew = false)
                assertEquals(5, r.count)
                out.toByteArray()
            }
            assertTrue(bytes.isNotEmpty())
            assertTrue(ext.isNotEmpty())
        }
    }
}
