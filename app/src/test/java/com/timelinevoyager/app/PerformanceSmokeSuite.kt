// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.Exporters
import com.timelinevoyager.app.data.Importers
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.ParseOutcome
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.LineRule
import com.timelinevoyager.app.domain.LineRules
import com.timelinevoyager.app.domain.PlaybackPath
import com.timelinevoyager.app.domain.StatsEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.Locale

/**
 * 阶段四专项：JVM 主机侧性能冒烟（PERF-002 / 大文件解析与核心算法容量）。
 *
 * 预算为宽松上限（防抖、防 CI 慢机误报），用于发现数量级退化；吞吐实测值记录在测试输出
 * 与 `QA/PHASE4_SPECIAL_TESTS.md`，不作为真机 UI 帧率/渲染性能（PERF-001/A-05）的替代证据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PerformanceSmokeSuite {
    private lateinit var context: Context
    private lateinit var repo: PointRepository
    private val base = 1_767_323_045_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("tv_native.db")
        repo = PointRepository(context)
    }

    @After
    fun tearDown() {
        context.deleteDatabase("tv_native.db")
    }

    private inline fun <T> timed(label: String, budgetMs: Long = 15_000L, block: () -> T): T {
        val t0 = System.nanoTime()
        val r = block()
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        println(String.format(Locale.US, "PERF %-40s %8.1f ms (budget %d ms)", label, ms, budgetMs))
        assertTrue(String.format(Locale.US, "%s 超出预算 %d ms（实测 %.1f ms）", label, budgetMs, ms), ms <= budgetMs)
        return r
    }

    @Test fun csvParse100kRowsWithinBudget() {
        val sb = StringBuilder(8_000_000)
        sb.append("latitude,longitude,iso_time,name,accuracy,altitude,velocity,kind,segment,meta\n")
        for (i in 0 until 100_000) {
            sb.append(String.format(Locale.US, "%.6f,%.6f,%d,p%d,8.5,300,1.5,track,seg%d,\n",
                29.5 + (i % 1000) * 0.00001, 106.5 + (i % 500) * 0.00001, (base + i * 1000L) / 1000L, i, i / 1000))
        }
        val text = sb.toString()
        val outcome = timed("CSV parse 100,000 rows (${text.length / 1024} KB)") {
            Importers.parseTextOutcome(text, "perf-100k.csv")
        }
        assertTrue("应解析成功", outcome is ParseOutcome.Success)
        val file = (outcome as ParseOutcome.Success).file
        assertEquals(100_000, file.points.size)
        assertEquals(0, file.skipped)
    }

    @Test fun databaseAndExport20kPointsWithinBudget() {
        val points = (0 until 20_000).map { i ->
            TrackPoint(29.5 + (i % 1000) * 0.00002, 106.5 + (i % 700) * 0.00002,
                base + i * 1000L, "p$i", 8.0, 300.0, 1.2, KIND_TRACK, "seg${i / 500}", null)
        }
        val added = timed("SQLite insert 20,000 points") {
            repo.db.insertIncremental(points, "perf", skipExistingAcrossSources = false)
        }
        assertEquals(20_000, added)

        val sink = object : OutputStream() {
            var bytes = 0L
            override fun write(b: Int) { bytes++ }
            override fun write(b: ByteArray, off: Int, len: Int) { bytes += len }
        }
        val csvBytes = timed("CSV export 20,000 points") {
            assertEquals(20_000, Exporters.writeCsv(sink, repo.db).count); sink.bytes
        }
        assertTrue(csvBytes > 500_000)
        val gpBytes = timed("GPX export 20,000 points") {
            val out = ByteArrayOutputStream(4_000_000)
            Exporters.writeGpx(out, repo.db)
            out.size().toLong()
        }
        assertTrue(gpBytes > 500_000)
        val geoBytes = timed("GeoJSON export 20,000 points") {
            val out = ByteArrayOutputStream(4_000_000)
            Exporters.writeGeoJson(out, repo.db)
            out.size().toLong()
        }
        assertTrue(geoBytes > 500_000)
        val jsonText = timed("JSON backup export 20,000 points") {
            val out = ByteArrayOutputStream(4_000_000)
            Exporters.writeJsonBackup(out, repo.db)
            out.toString("UTF-8")
        }
        assertTrue(jsonText.length > 500_000)
        val parsed = timed("JSON backup parse+checksum 20,000 points") {
            Importers.parseBackupText(jsonText)
        }
        assertTrue("备份解析应成功", parsed is ParseOutcome.Success)
        assertEquals(20_000, (parsed as ParseOutcome.Success).file.points.size)
    }

    @Test fun coreAlgorithmsOnLargeSeriesWithinBudget() {
        val n = 100_000
        val pts = (0 until n).map { i ->
            TrackPoint(29.5 + i * 0.0001, 106.5 + i * 0.0001, base + i * 10_000L, null, null, null, null,
                KIND_TRACK, "s1", null)
        }
        val runs = timed("PlaybackPath.build 100,000 points") { PlaybackPath.build(pts) }
        assertEquals(1, runs.size)
        assertEquals(n, runs[0].points.size)
        val run = runs[0]
        val sample = timed("PlaybackPath sample x100,000") {
            var acc = 0.0
            repeat(n) { i -> acc += run.sample(i.toDouble() / (n - 1)).lat }
            acc
        }
        assertTrue(sample.isFinite())

        val lineRuns = timed("LineRules.buildRuns 100,000 points") {
            LineRules.buildRuns(pts, LineRule(), maxPoints = 30_000)
        }
        assertTrue(lineRuns.isNotEmpty())
        assertTrue("抽样后总点数受 maxPoints 约束", lineRuns.sumOf { it.size } <= 30_010)

        val stats = timed("StatsEngine.compute 100,000 points") { StatsEngine.compute(pts) }
        assertEquals(n, stats.totalPoints)
        assertTrue(stats.totalDistanceKm > 0.0)
    }
}
