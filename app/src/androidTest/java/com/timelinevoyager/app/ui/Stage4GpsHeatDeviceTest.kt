package com.timelinevoyager.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.timelinevoyager.app.MainActivity
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.debugState
import com.timelinevoyager.app.domain.GpsActivityHeatScene
import com.timelinevoyager.app.domain.HeatBand
import com.timelinevoyager.app.domain.HeatMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.ZoneOffset
import kotlin.math.cos
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class Stage4GpsHeatDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val metrics = StringBuilder()
    private val outDir by lazy { File(ctx.filesDir, "stage4").apply { mkdirs() } }

    private fun log(msg: String) {
        val line = "[${SystemClock.elapsedRealtime()}] $msg"
        Log.i("Stage4GpsTest", line)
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

    private fun shot(name: String) {
        val bmp = inst.uiAutomation.takeScreenshot()
        FileOutputStream(File(outDir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        log("SHOT $name ${bmp.width}x${bmp.height}")
    }

    private fun heatPixelStats(bmp: Bitmap): Triple<Int, Int, Int> {
        var total = 0
        var red = 0
        val buckets = HashMap<String, Int>()
        for (y in 0 until bmp.height step 4) {
            for (x in 0 until bmp.width step 4) {
                val c = bmp.getPixel(x, y)
                val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
                val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
                if (mx <= 95 || mx - mn <= 45) continue
                val hsv = FloatArray(3)
                Color.colorToHSV(c, hsv)
                val h = hsv[0]
                val bucket = when {
                    h < 20f || h >= 345f -> "red"
                    h < 45f -> "orange"
                    h < 70f -> "yellow"
                    h < 165f -> "green"
                    h < 260f -> "blue"
                    else -> "purple"
                }
                buckets[bucket] = (buckets[bucket] ?: 0) + 1
                total++
                if (bucket == "red") red++
            }
        }
        val distinct = buckets.count { it.value >= maxOf(8, total / 200) }
        return Triple(total, distinct, if (total > 0) red * 100 / total else 0)
    }

    private data class GpsThemeSnapshot(
        val scene: Int,
        val compute: Int,
        val key: String,
        val raw: Int,
        val features: Int,
        val jsonLen: Int,
        val sourceShown: Boolean,
        val diagnostics: String
    )

    @Test
    fun gpsRealBackupModeThemeYearCacheMutualExclusionAndPersistence() {
        val backupFile = File(ctx.getExternalFilesDir(null), "tv_backup.json")
        assertTrue("backup file missing: ${backupFile.absolutePath}", backupFile.isFile)
        log("backup file=${backupFile.absolutePath} bytes=${backupFile.length()} model=${android.os.Build.MODEL} qemu=${android.os.Build.HARDWARE}")

        var scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            var state = waitReady()
            // 同样覆盖亮色→深色启动竞态
            onMain { state.setMapStyle("bright") }
            onMain { state.setMapStyle("dark") }
            assertTrue("dark style applied", waitUntil(8_000, "mapBright false") { !state.mapBright })
            SystemClock.sleep(2500)

            onMain { state.restoreBackupUri(Uri.fromFile(backupFile), allowEmptySnapshot = true) }
            assertTrue(
                "restore backup timeout",
                waitUntil(60_000, "restoreBackup allPoints=59706") {
                    state.allPoints.size == 59_706 && state.busyText == null
                }
            )
            SystemClock.sleep(1200)
            onMain { state.mapController.fitPoints(state.allPoints) }
            SystemClock.sleep(1800)

            onMain { state.selectHeatMode(HeatMode.GPS) }
            assertTrue(
                "GPS heat render timeout",
                waitUntil(60_000, "GPS scene and render ready") {
                    state.heatMode == HeatMode.GPS && state.gpsSceneReady &&
                        state.gpsStats.rawCount > 0 && state.gpsFeatureCount > 0 &&
                        onMain { state.mapController.isGpsHeatSourceShownForTest() }
                }
            )
            val d0 = state.gpsDiagnostics
            val gpsJsonLen0 = onMain { state.mapController.gpsHeatSourceJsonLengthForTest() }
            val placement = onMain { state.mapController.lastGpsHeatPlacement }
            val stats0 = state.gpsStats
            log(
                "GPS REAL_ALL mode=${state.heatMode} raw=${stats0.rawCount} earliest=${stats0.earliestMs} latest=${stats0.latestMs} " +
                    "features=${state.gpsFeatureCount} aggM=${state.gpsEffectiveAggM} key=${state.gpsRenderedKey} " +
                    "jsonLen=$gpsJsonLen0 placement=$placement sceneBuilds=${state.gpsSceneBuildCount} computes=${state.gpsViewportComputeCount}"
            )
            log("GPS DIAG ALL $d0")
            run {
                val cal = GpsActivityHeatScene.build(state.allPoints, null, java.time.ZoneId.systemDefault())
                val bands = HeatBand.values().joinToString(" | ") { b ->
                    val list = cal.clustersSnapshot(b)
                    "${b.key}:cnt=${list.size} raw=${String.format(java.util.Locale.US, "%.2f", list.sumOf { it.rawWeight })} " +
                        "norm=${String.format(java.util.Locale.US, "%.3f", list.sumOf { it.normalizedWeight })} " +
                        "maxNorm=${String.format(java.util.Locale.US, "%.3f", list.maxOfOrNull { it.normalizedWeight } ?: 0.0)}"
                }
                log("GPS CAL wRef=${String.format(java.util.Locale.US, "%.3f", cal.wRef)} $bands")
            }
            assertEquals(57_052, d0.inputTrackCount)
            assertEquals(54_085, d0.unknownAccuracyZeroCount)
            assertEquals(0, d0.unknownAccuracyNullCount)
            assertEquals(27, d0.accuracyExcludedCount)
            assertEquals(2_940, d0.knownAccuracyCount)
            assertTrue("valid GPS records should be preserved in tens of thousands: ${d0.validRecordCount}", d0.validRecordCount > 56_000)
            assertEquals(
                d0.inputTrackCount,
                d0.knownAccuracyCount + d0.unknownAccuracyZeroCount + d0.unknownAccuracyNullCount + d0.accuracyExcludedCount
            )
            assertEquals(
                d0.knownAccuracyCount + d0.unknownAccuracyZeroCount + d0.unknownAccuracyNullCount,
                d0.invalidCoordinateCount + d0.untimedCount + d0.yearExcludedCount + d0.duplicateExactCount +
                    d0.duplicateTimeCount + d0.jumpExcludedCount + d0.validRecordCount
            )
            assertEquals("fitPoints viewport should include all valid GPS records", d0.validRecordCount, stats0.rawCount)
            assertTrue(gpsJsonLen0 > 0)
            assertTrue("GPS layer placement must use symbol/fallback", placement.isNotBlank())
            assertTrue(onMain { state.mapController.isGpsHeatVisibleForTest() })
            assertFalse(onMain { state.mapController.isPhotoHeatVisibleForTest() })
            assertFalse(onMain { state.mapController.isH3HeatVisibleForTest() })
            assertFalse(onMain { state.mapController.isPhotoHeatSourceShownForTest() })
            assertFalse(onMain { state.mapController.isH3HeatSourceShownForTest() })
            assertEquals(0, state.photoStats.rawCount)
            assertFalse(state.photoSceneReady)
            SystemClock.sleep(1800)
            shot("gps_dark_all")
            val darkBmp = inst.uiAutomation.takeScreenshot()
            val darkStats = heatPixelStats(darkBmp)
            log("GPS RENDER dark heatPx=${darkStats.first} distinct=${darkStats.second} redPct=${darkStats.third}")
            assertTrue("GPS dark heat must render visible pixels", darkStats.first > 500)

            // 多档位与连续缩放截图（深色）：覆盖国家/省级/城市/街道及档位切换边界
            val ladder = listOf(
                Triple("z3.2_world", 3.2, doubleArrayOf(30.0, 106.5)),
                Triple("z4.9_world", 4.9, doubleArrayOf(29.8, 106.5)),
                Triple("z5.0_region", 5.0, doubleArrayOf(29.7, 106.5)),
                Triple("z5.2_region", 5.2, doubleArrayOf(29.7, 106.5)),
                Triple("z6.8_region", 6.8, doubleArrayOf(29.6, 106.5)),
                Triple("z7.9_region", 7.9, doubleArrayOf(29.6, 106.5)),
                Triple("z8.0_city", 8.0, doubleArrayOf(29.6, 106.5)),
                Triple("z9.5_city", 9.5, doubleArrayOf(29.55, 106.5)),
                Triple("z10.9_city", 10.9, doubleArrayOf(29.55, 106.5)),
                Triple("z11.0_street", 11.0, doubleArrayOf(29.52, 106.49)),
                Triple("z13.5_street", 13.5, doubleArrayOf(29.52, 106.49)),
                Triple("z15.0_street", 15.0, doubleArrayOf(29.52, 106.49))
            )
            for ((name, z, ll) in ladder) {
                onMain { state.mapController.focus(ll[0], ll[1], z) }
                val expectBand = HeatBand.forZoom(z).key
                waitUntil(8_000, "ladder $name band=$expectBand") {
                    state.gpsSceneReady && state.gpsRenderedKey.contains("band=$expectBand")
                }
                SystemClock.sleep(1500)
                shot("gps_dark_$name")
                val st = heatPixelStats(inst.uiAutomation.takeScreenshot())
                log("GPS LADDER dark $name zoom=$z band=$expectBand heatPx=${st.first} distinct=${st.second} redPct=${st.third} key=${state.gpsRenderedKey}")
            }

            // 恢复全国视野再验证主题切换缓存复用
            onMain { state.mapController.focus(30.0, 106.5, 3.2) }
            waitUntil(8_000, "reset national view") {
                state.gpsSceneReady && state.gpsRenderedKey.contains("band=world")
            }
            SystemClock.sleep(1800)

            // 主题切换复用场景与 GeoJSON 缓存
            val beforeTheme = onMain {
                GpsThemeSnapshot(
                    scene = state.gpsSceneBuildCount,
                    compute = state.gpsViewportComputeCount,
                    key = state.gpsRenderedKey,
                    raw = state.gpsStats.rawCount,
                    features = state.gpsFeatureCount,
                    jsonLen = state.mapController.gpsHeatSourceJsonLengthForTest(),
                    sourceShown = state.mapController.isGpsHeatSourceShownForTest(),
                    diagnostics = state.gpsDiagnostics.toString()
                )
            }
            onMain { state.setMapStyle("bright") }
            assertTrue("bright style applied", waitUntil(8_000, "mapBright true") { state.mapBright })
            assertTrue(
                "bright style GPS source re-pushed",
                waitUntil(10_000, "gps source shown after bright reload") {
                    state.heatMode == HeatMode.GPS &&
                        state.mapController.gpsHeatSourceJsonLengthForTest() == beforeTheme.jsonLen &&
                        state.mapController.isGpsHeatSourceShownForTest()
                }
            )
            SystemClock.sleep(1500)
            shot("gps_bright_all")
            val brightBmp = inst.uiAutomation.takeScreenshot()
            val brightStats = heatPixelStats(brightBmp)
            log("GPS RENDER bright heatPx=${brightStats.first} distinct=${brightStats.second} redPct=${brightStats.third}")
            assertTrue("GPS bright heat must render visible pixels", brightStats.first > 500)
            val afterTheme = onMain {
                GpsThemeSnapshot(
                    scene = state.gpsSceneBuildCount,
                    compute = state.gpsViewportComputeCount,
                    key = state.gpsRenderedKey,
                    raw = state.gpsStats.rawCount,
                    features = state.gpsFeatureCount,
                    jsonLen = state.mapController.gpsHeatSourceJsonLengthForTest(),
                    sourceShown = state.mapController.isGpsHeatSourceShownForTest(),
                    diagnostics = state.gpsDiagnostics.toString()
                )
            }
            assertEquals("theme switch must not rebuild GPS scene", beforeTheme.scene, afterTheme.scene)
            assertEquals("theme switch must not recompute GPS viewport", beforeTheme.compute, afterTheme.compute)
            assertEquals("theme switch must keep GPS GeoJSON", beforeTheme.jsonLen, afterTheme.jsonLen)
            assertEquals("theme switch must keep GPS rendered key", beforeTheme.key, afterTheme.key)
            assertEquals("theme switch must keep raw GPS stats", beforeTheme.raw, afterTheme.raw)
            assertEquals("theme switch must keep GPS feature count", beforeTheme.features, afterTheme.features)
            assertEquals("theme switch must keep GPS diagnostics", beforeTheme.diagnostics, afterTheme.diagnostics)
            assertTrue(afterTheme.sourceShown)

            // 浅色主题省级视图
            onMain { state.mapController.focus(29.6, 106.5, 6.8) }
            waitUntil(8_000, "bright region") { state.gpsRenderedKey.contains("band=region") }
            SystemClock.sleep(1500)
            shot("gps_bright_region")
            val brightRegion = heatPixelStats(inst.uiAutomation.takeScreenshot())
            log("GPS RENDER bright_region heatPx=${brightRegion.first} distinct=${brightRegion.second} redPct=${brightRegion.third}")

            // 年份筛选：真实备份的 GPS 轨迹集中在 2023/2026；2023 年重建场景并使缓存失效
            val sceneBeforeYear = state.gpsSceneBuildCount
            val computeBeforeYear = state.gpsViewportComputeCount
            onMain { state.selectYear(2023) }
            val yearOk = waitUntil(40_000, "GPS year 2023 ready") {
                state.selectedYear == 2023 && state.gpsSceneReady &&
                    state.gpsRenderedKey.contains("year=2023") && state.gpsFeatureCount > 0 &&
                    state.gpsStats.rawCount > 0
            }
            if (!yearOk) {
                log(
                    "YEAR TIMEOUT DEBUG selectedYear=${state.selectedYear} mode=${state.heatMode} ready=${state.gpsSceneReady} " +
                        "key=${state.gpsRenderedKey} raw=${state.gpsStats.rawCount} feat=${state.gpsFeatureCount} " +
                        "sceneBuilds=${state.gpsSceneBuildCount} computes=${state.gpsViewportComputeCount} " +
                        "busy=${state.busyText} loading=${state.initialLoading} gen=$sceneBeforeYear/$computeBeforeYear"
                )
            }
            assertTrue("GPS year 2023 timeout", yearOk)
            val d2023 = state.gpsDiagnostics
            log(
                "GPS YEAR 2023 raw=${state.gpsStats.rawCount} valid=${d2023.validRecordCount} yearExcluded=${d2023.yearExcludedCount} " +
                    "features=${state.gpsFeatureCount} key=${state.gpsRenderedKey} " +
                    "sceneBuilds ${sceneBeforeYear}->${state.gpsSceneBuildCount} computes ${computeBeforeYear}->${state.gpsViewportComputeCount}"
            )
            assertTrue("year change must rebuild GPS scene", state.gpsSceneBuildCount > sceneBeforeYear)
            assertTrue("year change must recompute GPS viewport", state.gpsViewportComputeCount > computeBeforeYear)
            assertEquals("2023 fitPoints viewport should include all 2023 valid records", d2023.validRecordCount, state.gpsStats.rawCount)
            assertTrue("2023 yearExcluded should contain only 2026 tracks", d2023.yearExcludedCount > 0)
            assertEquals(2023, java.time.Instant.ofEpochMilli(state.gpsStats.earliestMs!!).atZone(java.time.ZoneId.systemDefault()).year)
            assertEquals(2023, java.time.Instant.ofEpochMilli(state.gpsStats.latestMs!!).atZone(java.time.ZoneId.systemDefault()).year)
            SystemClock.sleep(1200)
            shot("gps_year2023")

            // 空年份（2024 无 GPS 轨迹）：场景仍就绪但 0 有效定位、0 特征，不留旧年份渲染
            onMain { state.selectYear(2024) }
            assertTrue(
                "GPS year 2024 empty timeout",
                waitUntil(30_000, "GPS year 2024 empty") {
                    state.selectedYear == 2024 && state.gpsSceneReady &&
                        state.gpsRenderedKey.contains("year=2024") &&
                        state.gpsStats.rawCount == 0 && state.gpsFeatureCount == 0
                }
            )
            val d2024 = state.gpsDiagnostics
            log("GPS YEAR 2024 EMPTY valid=${d2024.validRecordCount} yearExcluded=${d2024.yearExcludedCount} key=${state.gpsRenderedKey}")
            assertEquals(0, d2024.validRecordCount)
            assertEquals(0, state.gpsStats.rawCount)
            assertEquals(0, state.gpsFeatureCount)
            onMain { state.selectYear(null) }
            assertTrue(
                "GPS year ALL restore timeout",
                waitUntil(30_000, "GPS year ALL ready") {
                    state.selectedYear == null && state.gpsSceneReady &&
                        state.gpsRenderedKey.contains("year=ALL") && state.gpsStats.rawCount == d0.validRecordCount
                }
            )

            // H3 / PHOTO / GPS 互斥
            onMain { state.selectHeatMode(HeatMode.PHOTO) }
            assertTrue(
                "switch to PHOTO timeout",
                waitUntil(40_000, "PHOTO ready after GPS") {
                    state.heatMode == HeatMode.PHOTO && state.photoSceneReady &&
                        state.photoStats.rawCount == 2451 && state.photoFeatureCount > 0 &&
                        onMain { state.mapController.isPhotoHeatSourceShownForTest() }
                }
            )
            assertFalse("GPS must be cleared when switching to PHOTO", state.gpsSceneReady)
            assertEquals(0, state.gpsStats.rawCount)
            assertFalse(onMain { state.mapController.isGpsHeatSourceShownForTest() })
            assertFalse(onMain { state.mapController.isGpsHeatVisibleForTest() })

            onMain { state.selectHeatMode(HeatMode.H3) }
            assertTrue(
                "switch to H3 timeout",
                waitUntil(20_000, "H3 ready after GPS") {
                    state.heatMode == HeatMode.H3 && onMain { state.mapController.isH3HeatSourceShownForTest() }
                }
            )
            assertFalse(onMain { state.mapController.isGpsHeatSourceShownForTest() })
            assertFalse(onMain { state.mapController.isGpsHeatVisibleForTest() })
            assertFalse(onMain { state.mapController.isPhotoHeatSourceShownForTest() })

            onMain { state.selectHeatMode(HeatMode.GPS) }
            assertTrue(
                "return to GPS timeout",
                waitUntil(40_000, "GPS ready after H3") {
                    state.heatMode == HeatMode.GPS && state.gpsSceneReady &&
                        state.gpsStats.rawCount == d0.validRecordCount &&
                        onMain { state.mapController.isGpsHeatSourceShownForTest() }
                }
            )
            assertFalse(onMain { state.mapController.isH3HeatSourceShownForTest() })
            assertFalse(onMain { state.mapController.isPhotoHeatSourceShownForTest() })
            assertEquals(HeatMode.GPS, state.heatLastMode)

            var cleared = false
            onMain { state.clearAllData { cleared = true } }
            assertTrue("clearAllData timeout", waitUntil(20_000, "clearAllData done") { cleared && state.allPoints.isEmpty() })
            SystemClock.sleep(1500)
            log(
                "GPS CLEAR points=${state.allPoints.size} mode=${state.heatMode} gpsReady=${state.gpsSceneReady} " +
                    "raw=${state.gpsStats.rawCount} features=${state.gpsFeatureCount} " +
                    "gpsShown=${onMain { state.mapController.isGpsHeatSourceShownForTest() }} lastMode=${state.heatLastMode}"
            )
            assertEquals(HeatMode.OFF, state.heatMode)
            assertFalse(state.gpsSceneReady)
            assertEquals(0, state.gpsStats.rawCount)
            assertEquals(0, state.gpsFeatureCount)
            assertFalse(onMain { state.mapController.isGpsHeatSourceShownForTest() })
            assertFalse(onMain { state.mapController.isGpsHeatVisibleForTest() })
            assertEquals(HeatMode.GPS, state.heatLastMode)

            scenario.close()
            scenario = ActivityScenario.launch(MainActivity::class.java)
            state = waitReady()
            SystemClock.sleep(1500)
            log("GPS RELAUNCH mode=${state.heatMode} lastMode=${state.heatLastMode} gpsVisible=${onMain { state.mapController.isGpsHeatVisibleForTest() }}")
            assertEquals("relaunch must default to OFF", HeatMode.OFF, state.heatMode)
            assertEquals("relaunch should remember GPS", HeatMode.GPS, state.heatLastMode)
            assertFalse(onMain { state.mapController.isGpsHeatVisibleForTest() })
            assertFalse(onMain { state.mapController.isH3HeatVisibleForTest() })
            assertFalse(onMain { state.mapController.isPhotoHeatVisibleForTest() })
        } finally {
            runCatching { scenario.close() }
            File(outDir, "stage4_ui_metrics.txt").appendText(metrics.toString())
        }
    }

    private fun rssKb(): Long {
        return runCatching {
            File("/proc/self/status").readLines()
                .firstOrNull { it.startsWith("VmRSS:") }
                ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull() ?: 0L
        }.getOrDefault(0L)
    }

    private fun makeGpsRoute(n: Int): List<TrackPoint> {
        val baseTime = 1_735_689_600_000L // 2025-01-01T00:00:00Z
        val list = ArrayList<TrackPoint>(n)
        val startLat = 30.0
        val startLng = 104.0
        for (i in 0 until n) {
            // 1Hz 沿折线路径移动，避免停留；末端缓慢转向形成真实路径形状
            val s = i.toDouble()
            val lat = startLat + s * 0.000012 + sin(s / 600.0) * 0.0004
            val lng = startLng + s * 0.000014 + cos(s / 800.0) * 0.0004
            list.add(
                TrackPoint(
                    lat = lat, lng = lng, time = baseTime + i * 1000L,
                    accuracy = 10.0, kind = KIND_TRACK, segment = "perf"
                )
            )
        }
        return list
    }

    @Test
    fun gpsPerformanceAggregationAndMemory5k20k50k() {
        val band = HeatBand.STREET
        for (n in listOf(5_000, 20_000, 50_000)) {
            System.gc()
            SystemClock.sleep(600)
            val rss0 = rssKb()
            val tList0 = SystemClock.elapsedRealtime()
            val points = makeGpsRoute(n)
            val listMs = SystemClock.elapsedRealtime() - tList0
            val rssList = rssKb()
            val tScene0 = SystemClock.elapsedRealtime()
            val scene = GpsActivityHeatScene.build(points, null, ZoneOffset.UTC)
            val sceneMs = SystemClock.elapsedRealtime() - tScene0
            val rssScene = rssKb()
            val tRender0 = SystemClock.elapsedRealtime()
            val res = scene.renderForViewport(band, null, "gpsPerf$n")
            val renderMs = SystemClock.elapsedRealtime() - tRender0
            val rssAfterRender = rssKb()
            val peakHeap = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
            log(
                "GPS PERF n=$n valid=${res.sceneValidCount} beforeBudget=${res.contributionCountBeforeBudget} " +
                    "features=${res.contributionTotal} emitted=${res.featureCount} effAggM=${res.effectiveAggM} " +
                    "listMs=$listMs sceneMs=$sceneMs renderMs=$renderMs jsonBytes=${res.json.length} " +
                    "rss0=${rss0}KB rssList=${rssList}KB rssScene=${rssScene}KB rssRender=${rssAfterRender}KB " +
                    "rssDeltaVs0=${rssAfterRender - rss0}KB javaHeapBytes=$peakHeap diag=${res.diagnostics}"
            )
            assertEquals(n, res.sceneValidCount)
            assertEquals(n, res.stats.rawCount)
            assertTrue("GPS n=$n must not truncate features", res.contributionTotal <= 20_000 && res.contributionTotal > 0)
            assertTrue("GPS n=$n json bounded", res.json.length < 2_500_000)
            assertEquals("GPS n=$n weight must equal sum of accepted movement/isolated records", n.toDouble() / 60.0, scene.totalWeight(band), 0.2)
        }
    }
}
