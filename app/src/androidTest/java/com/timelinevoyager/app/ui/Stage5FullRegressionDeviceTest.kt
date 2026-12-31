package com.timelinevoyager.app.ui

import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.timelinevoyager.app.MainActivity
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.debugState
import com.timelinevoyager.app.domain.GeoBounds
import com.timelinevoyager.app.domain.GpsActivityHeatScene
import com.timelinevoyager.app.domain.HeatBand
import com.timelinevoyager.app.domain.HeatMode
import com.timelinevoyager.app.domain.HeatProfile
import com.timelinevoyager.app.domain.HeatViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 阶段五回归与压力测试（host GPU 模拟器）：
 * - 视口缓冲内平移不重算 GeoJSON，但统计必须跟随精确视口；
 * - 视口结果缓存 LRU<=8，第 9 个桶淘汰最早桶，返回旧桶重新计算；
 * - 连续相机变更取消旧请求，最终渲染键必须匹配最终视口，过渡期间旧源不清空；
 * - 20k/50k 多轮聚合与四档渲染的内存压力基线（不截断、特征<=20k、JSON 有界）。
 */
@RunWith(AndroidJUnit4::class)
class Stage5FullRegressionDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val metrics = StringBuilder()
    private val outDir by lazy { File(ctx.filesDir, "stage5").apply { mkdirs() } }

    private fun log(msg: String) {
        val line = "[${SystemClock.elapsedRealtime()}] $msg"
        Log.i("Stage5FullRegression", line)
        metrics.appendLine(line)
    }

    private fun <T> onMain(block: () -> T): T {
        var result: T? = null
        inst.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun waitUntil(timeoutMs: Long, desc: String, cond: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching(cond).getOrDefault(false)) return true
            SystemClock.sleep(100)
        }
        log("WAIT TIMEOUT: $desc")
        return false
    }

    private fun waitReady(): TvAppState {
        var waited = 0
        while (waited < 240 && (debugState == null || debugState!!.initialLoading)) {
            SystemClock.sleep(250)
            waited++
        }
        val state = debugState
        assertNotNull("TvAppState not ready", state)
        return state!!
    }

    private fun ensureBackupData(state: TvAppState) {
        if (state.selectedYear != null) {
            onMain { state.selectYear(null) }
            SystemClock.sleep(1500)
        }
        if (state.allPoints.size != REAL_BACKUP_POINTS || state.busyText != null) {
            val backupFile = File(ctx.getExternalFilesDir(null), "tv_backup.json")
            assertTrue("backup file missing: ${backupFile.absolutePath}", backupFile.isFile)
            onMain { state.restoreBackupUri(android.net.Uri.fromFile(backupFile), allowEmptySnapshot = true) }
            assertTrue(
                "restore backup timeout",
                waitUntil(60_000, "restoreBackup allPoints=$REAL_BACKUP_POINTS") {
                    state.allPoints.size == REAL_BACKUP_POINTS && state.busyText == null
                }
            )
            SystemClock.sleep(1200)
        }
    }

    private fun waitStreetSettled(state: TvAppState, timeoutMs: Long = 35_000): Boolean =
        waitUntil(timeoutMs, "street render settled") {
            state.heatMode == HeatMode.GPS &&
                state.gpsSceneReady &&
                abs(state.mapController.currentZoom() - 13.5) < 0.25 &&
                state.gpsRenderedKey.contains("band=street") &&
                !onMain { state.isGpsRenderPendingForTest() } &&
                onMain { state.mapController.isGpsHeatSourceShownForTest() }
        }

    @Test
    fun viewportBufferStatsLruCancelAndMemoryStress() {
        var scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            val state = waitReady()
            onMain { state.setMapStyle("dark") }
            assertTrue(
                "dark style ready",
                waitUntil(10_000, "style gate") {
                    state.mapStyleKey == "dark" && !state.mapBright &&
                        onMain { state.mapController.isHeatGateReadyForTest() }
                }
            )
            SystemClock.sleep(2000)
            ensureBackupData(state)
            val gpsPoints = state.allPoints.filter { it.kind == KIND_TRACK }
            val pair = gpsPoints.map { it.lat }.sorted().let { it[it.size / 2] } to
                gpsPoints.map { it.lng }.sorted().let { it[it.size / 2] }
            val lat = pair.first
            val lng = pair.second
            log("GPS_CENTER lat=$lat lng=$lng tracks=${gpsPoints.size}")

            onMain { state.selectHeatMode(HeatMode.GPS) }
            assertTrue(
                "GPS mode ready",
                waitUntil(45_000, "GPS ready") {
                    state.heatMode == HeatMode.GPS && state.gpsSceneReady &&
                        state.gpsStats.rawCount > 0 && state.gpsFeatureCount > 0 &&
                        onMain { state.mapController.isGpsHeatSourceShownForTest() }
                }
            )
            onMain { state.mapController.focus(lat, lng, 13.5) }
            assertTrue("GPS street ready", waitStreetSettled(state))
            SystemClock.sleep(900)

            val key0 = state.gpsRenderedKey
            val compute0 = state.gpsViewportComputeCount
            val cache0 = onMain { state.gpsRenderCacheSizeForTest() }
            val bounds0 = onMain { state.mapController.currentViewport() }
            val bucket0 = HeatViewport.quantize(bounds0, HeatBand.STREET, HeatProfile.DEFAULT.viewportPadRatio)
            val raw0 = state.gpsStats.rawCount
            log(
                "BUFFER start key=$key0 computes=$compute0 cache=$cache0 raw=$raw0 " +
                    "bucket=${HeatViewport.key(bucket0)}"
            )

            // 缓冲区内微小平移：键不变、不重算 GeoJSON，但统计必须按精确视口更新（即使数值偶然相同也校验等价）。
            var shift = 0.0005
            var sameBucket = false
            var bounds1: GeoBounds? = null
            for (attempt in 0 until 4) {
                onMain { state.mapController.focus(lat + shift, lng + shift, 13.5) }
                assertTrue("pan settle", waitUntil(8_000, "pan settle") {
                    abs(state.mapController.currentZoom() - 13.5) < 0.2
                })
                SystemClock.sleep(1200)
                bounds1 = onMain { state.mapController.currentViewport() }
                val b1 = HeatViewport.quantize(bounds1, HeatBand.STREET, HeatProfile.DEFAULT.viewportPadRatio)
                if (HeatViewport.key(b1) == HeatViewport.key(bucket0)) {
                    sameBucket = true
                    break
                }
                shift = -shift / 2.0
            }
            assertTrue("test pan must remain inside same quantized bucket", sameBucket)
            assertEquals("same bucket must reuse rendered key", key0, state.gpsRenderedKey)
            assertEquals("same bucket must not recompute GeoJSON", compute0, state.gpsViewportComputeCount)
            val expectedStats = onMain { state.gpsStatsAtBoundsForTest(bounds1) }
            assertEquals("stats must follow exact viewport within same bucket", expectedStats, state.gpsStats)
            log(
                "BUFFER sameBucket key=${state.gpsRenderedKey} computes=${state.gpsViewportComputeCount} " +
                    "rawBefore=$raw0 rawAfter=${state.gpsStats.rawCount} statsUpdated=${raw0 != state.gpsStats.rawCount}"
            )

            // 连续访问 9 个不同量化桶：LRU 上限 8，最早桶必须被淘汰；返回最早桶应重新计算。
            onMain { state.mapController.focus(lat, lng, 13.5) }
            assertTrue("return original bucket", waitStreetSettled(state))
            assertTrue(
                "return original key",
                waitUntil(10_000, "return original key") { state.gpsRenderedKey == key0 }
            )
            val seen = linkedSetOf(key0)
            var prevKey = state.gpsRenderedKey
            for (i in 1..8) {
                val tl = lat + i * 0.12
                val tg = lng + i * 0.12
                onMain { state.mapController.focus(tl, tg, 13.5) }
                val changed = waitUntil(25_000, "LRU bucket $i new key") {
                    state.heatMode == HeatMode.GPS && abs(state.mapController.currentZoom() - 13.5) < 0.25 &&
                        state.gpsRenderedKey.contains("band=street") &&
                        state.gpsRenderedKey != prevKey &&
                        !onMain { state.isGpsRenderPendingForTest() } &&
                        onMain { state.mapController.isGpsHeatSourceShownForTest() }
                }
                assertTrue("LRU bucket $i must render new key (prev=$prevKey now=${state.gpsRenderedKey})", changed)
                seen.add(state.gpsRenderedKey)
                prevKey = state.gpsRenderedKey
                val cacheSize = onMain { state.gpsRenderCacheSizeForTest() }
                log("LRU i=$i key=${state.gpsRenderedKey} cacheSize=$cacheSize computes=${state.gpsViewportComputeCount}")
                assertTrue("LRU cache size must stay <= 8, was $cacheSize", cacheSize <= 8)
            }
            val cacheAfter = onMain { state.gpsRenderCacheSizeForTest() }
            log("LRU summary uniqueKeys=${seen.size} cacheSize=$cacheAfter computes=${state.gpsViewportComputeCount}")
            assertTrue("expected at least 9 distinct keys, got ${seen.size}", seen.size >= 9)
            assertEquals("LRU should hold exactly 8 entries after 9 buckets", 8, cacheAfter)

            val computeBeforeReturn = state.gpsViewportComputeCount
            onMain { state.mapController.focus(lat, lng, 13.5) }
            assertTrue("return evicted bucket render", waitStreetSettled(state))
            assertTrue(
                "evicted bucket key restored",
                waitUntil(15_000, "evicted key restored") { state.gpsRenderedKey == key0 }
            )
            log(
                "LRU evictedReturn key=${state.gpsRenderedKey} computes $computeBeforeReturn->${state.gpsViewportComputeCount} " +
                    "cacheSize=${onMain { state.gpsRenderCacheSizeForTest() }}"
            )
            assertTrue("evicted bucket must recompute", state.gpsViewportComputeCount > computeBeforeReturn)
            assertEquals("cache stays at 8", 8, onMain { state.gpsRenderCacheSizeForTest() })

            // 快速连续相机变更：旧请求取消、最终键匹配最终视口；过渡期间缓存源不清空。
            val rapid = listOf(
                lat + 0.30 to lng + 0.30,
                lat - 0.32 to lng + 0.18,
                lat + 0.22 to lng - 0.28,
                lat - 0.25 to lng - 0.20,
                lat + 0.28 to lng + 0.26
            )
            var minJsonLen = Int.MAX_VALUE
            for ((i, t) in rapid.withIndex()) {
                onMain { state.mapController.focus(t.first, t.second, 13.5) }
                SystemClock.sleep(if (i < rapid.lastIndex) 120 else 50)
                minJsonLen = minOf(minJsonLen, onMain { state.mapController.gpsHeatSourceJsonLengthForTest() })
            }
            val finalTarget = rapid.last()
            // 先等待相机实际到达最后一个目标，再等待该视口对应的渲染键；避免旧键在动画完成前误判为最终结果。
            assertTrue(
                "rapid camera final position timeout",
                waitUntil(12_000, "rapid final camera position") {
                    val vp = onMain { state.mapController.currentViewport() } ?: return@waitUntil false
                    abs(state.mapController.currentZoom() - 13.5) < 0.25 &&
                        abs(vp.centerLat - finalTarget.first) < 0.03 &&
                        abs(vp.centerLng - finalTarget.second) < 0.03
                }
            )
            val finalBounds = onMain { state.mapController.currentViewport() }
            val finalBucket = HeatViewport.quantize(finalBounds, HeatBand.STREET, HeatProfile.DEFAULT.viewportPadRatio)
            val finalVp = HeatViewport.key(finalBucket)
            val finalOk = waitUntil(25_000, "rapid final viewport settled") {
                state.gpsRenderedKey.contains("band=street") &&
                    state.gpsRenderedKey.contains("vp=$finalVp") &&
                    !onMain { state.isGpsRenderPendingForTest() } &&
                    onMain { state.mapController.isGpsHeatSourceShownForTest() }
            }
            assertTrue("rapid camera final render timeout key=${state.gpsRenderedKey} expectedVp=$finalVp", finalOk)
            minJsonLen = minOf(minJsonLen, onMain { state.mapController.gpsHeatSourceJsonLengthForTest() })
            log(
                "CANCEL minJsonLen=$minJsonLen finalCenter=${finalTarget.first},${finalTarget.second} " +
                    "key=${state.gpsRenderedKey} expectedVp=$finalVp pending=${onMain { state.isGpsRenderPendingForTest() }}"
            )
            assertTrue("old cached source must remain non-empty during rapid camera changes", minJsonLen > 10)
            assertTrue(
                "final rendered key must match final viewport: key=${state.gpsRenderedKey} expectedVp=$finalVp",
                state.gpsRenderedKey.contains("vp=$finalVp")
            )
            assertFalse("no pending render after settle", onMain { state.isGpsRenderPendingForTest() })
            assertTrue("source JSON non-empty after settle", onMain { state.mapController.gpsHeatSourceJsonLengthForTest() } > 10)
        } finally {
            runCatching { scenario.close() }
            File(outDir, "stage5_regression_metrics.txt").appendText(metrics.toString())
        }
    }

    private fun rssKb(): Long = runCatching {
        File("/proc/self/status").readLines()
            .firstOrNull { it.startsWith("VmRSS:") }
            ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull() ?: 0L
    }.getOrDefault(0L)

    private fun makeGpsRoute(n: Int): List<TrackPoint> {
        val baseTime = 1_735_689_600_000L // 2025-01-01T00:00:00Z
        val list = ArrayList<TrackPoint>(n)
        val startLat = 30.0
        val startLng = 104.0
        for (i in 0 until n) {
            val s = i.toDouble()
            val lat = startLat + s * 0.000012 + sin(s / 600.0) * 0.0004
            val lng = startLng + s * 0.000014 + cos(s / 800.0) * 0.0004
            list.add(
                TrackPoint(
                    lat = lat, lng = lng, time = baseTime + i * 1000L,
                    accuracy = 10.0, kind = KIND_TRACK, segment = "stress"
                )
            )
        }
        return list
    }

    @Test
    fun aggregatedMemoryStress20k50k() {
        for (n in listOf(20_000, 50_000)) {
            val points = makeGpsRoute(n)
            System.gc()
            SystemClock.sleep(500)
            val rss0 = rssKb()
            var peakRss = rss0
            var maxFeatures = 0
            var maxJsonBytes = 0
            var totalWeightMin = Double.MAX_VALUE
            for (round in 1..3) {
                val scene = GpsActivityHeatScene.build(points, null, ZoneOffset.UTC)
                for (band in HeatBand.values()) {
                    val t0 = SystemClock.elapsedRealtime()
                    val res = scene.renderForViewport(band, null, "stage5Mem-$n-$round-${band.key}")
                    val ms = SystemClock.elapsedRealtime() - t0
                    peakRss = maxOf(peakRss, rssKb())
                    maxFeatures = maxOf(maxFeatures, res.featureCount)
                    maxJsonBytes = maxOf(maxJsonBytes, res.json.length)
                    val totalW = scene.totalWeight(band)
                    totalWeightMin = minOf(totalWeightMin, totalW)
                    log(
                        "STAGE5_MEM_ROUND n=$n round=$round band=${band.key} valid=${res.sceneValidCount} " +
                            "beforeBudget=${res.contributionCountBeforeBudget} features=${res.featureCount} " +
                            "effAggM=${res.effectiveAggM} jsonBytes=${res.json.length} renderMs=$ms " +
                            "rss=${rssKb()}KB totalW=${String.format(java.util.Locale.US, "%.4f", totalW)}"
                    )
                    assertEquals(n, res.sceneValidCount)
                    assertEquals(n, res.stats.rawCount)
                    assertTrue("features must be <=20000 for n=$n band=${band.key}", res.featureCount in 1..20_000)
                    assertTrue("contribution total must be <=20000 for n=$n", res.contributionTotal in 1..20_000)
                    assertTrue("json must stay bounded for n=$n", res.json.length < 2_500_000)
                    assertTrue("weight must stay positive", totalW > 0.0)
                }
            }
            System.gc()
            SystemClock.sleep(600)
            val rssEnd = rssKb()
            log(
                "STAGE5_MEM_SUMMARY n=$n rounds=3 rss0=${rss0}KB peak=${peakRss}KB end=${rssEnd}KB " +
                    "deltaPeak=${peakRss - rss0}KB deltaEnd=${rssEnd - rss0}KB maxFeatures=$maxFeatures " +
                    "maxJsonBytes=$maxJsonBytes minTotalWeight=$totalWeightMin"
            )
            assertTrue("memory growth should stay bounded for n=$n: peak delta=${peakRss - rss0}KB", peakRss - rss0 < 180_000)
        }
        File(outDir, "stage5_regression_metrics.txt").appendText(metrics.toString())
    }

    companion object {
        private const val REAL_BACKUP_POINTS = 59_706
    }
}