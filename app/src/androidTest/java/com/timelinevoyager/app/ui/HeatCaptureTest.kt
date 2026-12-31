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
import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.debugState
import com.timelinevoyager.app.domain.GeoBounds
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
import java.util.Locale
import kotlin.math.abs

/**
 * 阶段五设备截图与完整回归（host GPU 模拟器）：
 * - 三种热力模式 × 深/浅主题 × 四档缩放（world/region/city/street）截图矩阵；
 * - 主题切换不重建场景、不重算视口、复用 GeoJSON，并在新样式就绪时立即恢复热力源（不再等待首屏 1.4s 保护门）；
 * - H3 / 照片 / GPS 互斥与状态保持；
 * - H3 原有功能回归。
 */
@RunWith(AndroidJUnit4::class)
class HeatCaptureTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val metrics = StringBuilder()
    private val outDir by lazy { File(ctx.filesDir, "stage5").apply { mkdirs() } }

    private fun log(msg: String) {
        val line = "[${SystemClock.elapsedRealtime()}] $msg"
        Log.i("Stage5HeatCapture", line)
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

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun ensureBackupData(state: TvAppState) {
        if (state.selectedYear != null) {
            onMain { state.selectYear(null) }
            SystemClock.sleep(1500)
        }
        if (state.allPoints.size != REAL_BACKUP_POINTS || state.busyText != null) {
            val backupFile = File(ctx.getExternalFilesDir(null), "tv_backup.json")
            assertTrue("backup file missing: ${backupFile.absolutePath}", backupFile.isFile)
            log("restoring backup file=${backupFile.absolutePath} bytes=${backupFile.length()}")
            onMain { state.restoreBackupUri(Uri.fromFile(backupFile), allowEmptySnapshot = true) }
            assertTrue(
                "restore backup timeout",
                waitUntil(60_000, "restoreBackup allPoints=$REAL_BACKUP_POINTS") {
                    state.allPoints.size == REAL_BACKUP_POINTS && state.busyText == null
                }
            )
            SystemClock.sleep(1200)
        } else {
            log("backup data already loaded points=${state.allPoints.size}")
        }
    }

    private fun sourceShownFor(mode: HeatMode, state: TvAppState): Boolean = onMain {
        when (mode) {
            HeatMode.H3 -> state.mapController.isH3HeatVisibleForTest() &&
                state.mapController.isH3HeatSourceShownForTest() &&
                state.mapController.h3HeatSourceJsonLengthForTest() > 10
            HeatMode.PHOTO -> state.mapController.isPhotoHeatVisibleForTest() &&
                state.mapController.isPhotoHeatSourceShownForTest() &&
                state.mapController.photoHeatSourceJsonLengthForTest() > 10
            HeatMode.GPS -> state.mapController.isGpsHeatVisibleForTest() &&
                state.mapController.isGpsHeatSourceShownForTest() &&
                state.mapController.gpsHeatSourceJsonLengthForTest() > 10
            else -> false
        }
    }

    private fun jsonLenFor(mode: HeatMode, state: TvAppState): Int = onMain {
        when (mode) {
            HeatMode.H3 -> state.mapController.h3HeatSourceJsonLengthForTest()
            HeatMode.PHOTO -> state.mapController.photoHeatSourceJsonLengthForTest()
            HeatMode.GPS -> state.mapController.gpsHeatSourceJsonLengthForTest()
            else -> 0
        }
    }

    private fun modeReady(mode: HeatMode, state: TvAppState): Boolean = state.heatMode == mode && when (mode) {
        HeatMode.H3 -> onMain {
            state.mapController.isHeatGateReadyForTest() &&
                state.mapController.isH3HeatSourceShownForTest()
        }
        HeatMode.PHOTO -> state.photoSceneReady && state.photoStats.rawCount > 0 &&
            state.photoFeatureCount > 0 && onMain { state.mapController.isPhotoHeatSourceShownForTest() }
        HeatMode.GPS -> state.gpsSceneReady && state.gpsStats.rawCount > 0 &&
            state.gpsFeatureCount > 0 && onMain { state.mapController.isGpsHeatSourceShownForTest() }
        else -> false
    }

    private fun ensureTheme(state: TvAppState, theme: String) {
        val wantBright = theme == "bright"
        if (state.mapStyleKey != theme) {
            onMain { state.setMapStyle(theme) }
        }
        assertTrue(
            "theme $theme applied",
            waitUntil(10_000, "theme $theme applied style+gate") {
                state.mapStyleKey == theme && state.mapBright == wantBright &&
                    onMain { state.mapController.isHeatGateReadyForTest() }
            }
        )
    }

    private fun captureZoom(
        state: TvAppState,
        mode: HeatMode,
        theme: String,
        zoomName: String,
        zoom: Double,
        lat: Double,
        lng: Double,
        prevH3Len: Int
    ): Int {
        onMain { state.mapController.focus(lat, lng, zoom) }
        val band = HeatBand.forZoom(zoom)
        val ok = waitUntil(35_000, "${mode.key}/$theme/$zoomName z=$zoom ready") {
            if (state.heatMode != mode) return@waitUntil false
            if (abs(state.mapController.currentZoom() - zoom) > 0.2) return@waitUntil false
            when (mode) {
                HeatMode.H3 -> onMain {
                    state.mapController.isHeatGateReadyForTest() &&
                        state.mapController.isH3HeatSourceShownForTest() &&
                        state.mapController.h3HeatSourceJsonLengthForTest() > 10 &&
                        state.mapController.h3HeatSourceJsonLengthForTest() != prevH3Len
                }
                HeatMode.PHOTO -> state.photoSceneReady &&
                    state.photoRenderedKey.contains("band=${band.key}") &&
                    !onMain { state.isPhotoRenderPendingForTest() } &&
                    onMain {
                        state.mapController.isPhotoHeatSourceShownForTest() &&
                            state.mapController.photoHeatSourceJsonLengthForTest() > 10
                    }
                HeatMode.GPS -> state.gpsSceneReady &&
                    state.gpsRenderedKey.contains("band=${band.key}") &&
                    !onMain { state.isGpsRenderPendingForTest() } &&
                    onMain {
                        state.mapController.isGpsHeatSourceShownForTest() &&
                            state.mapController.gpsHeatSourceJsonLengthForTest() > 10
                    }
                else -> false
            }
        }
        assertTrue("mode=${mode.key} theme=$theme zoom=$zoomName render timeout key=" +
            "${if (mode == HeatMode.PHOTO) state.photoRenderedKey else state.gpsRenderedKey}", ok)
        SystemClock.sleep(900)
        val name = "${mode.key}_${theme}_${zoomName}"
        shot(name)
        val stats = heatPixelStats(inst.uiAutomation.takeScreenshot())
        val key = when (mode) {
            HeatMode.PHOTO -> state.photoRenderedKey
            HeatMode.GPS -> state.gpsRenderedKey
            else -> "H3|res"
        }
        val jlen = jsonLenFor(mode, state)
        log("CAPTURE $name zoom=$zoom band=${band.key} heatPx=${stats.first} distinct=${stats.second} redPct=${stats.third} key=$key jsonLen=$jlen")
        assertTrue("$name must render heat pixels, got ${stats.first}", stats.first > 50)
        return jlen
    }

    private data class ModeSnapshot(
        val mode: HeatMode,
        val year: Int?,
        val scene: Int,
        val compute: Int,
        val key: String,
        val raw: Int,
        val features: Int,
        val jsonLen: Int,
        val zoom: Double,
        val viewport: GeoBounds?
    )

    private fun snapshot(state: TvAppState): ModeSnapshot {
        val mode = state.heatMode
        return ModeSnapshot(
            mode = mode,
            year = state.selectedYear,
            scene = if (mode == HeatMode.PHOTO) state.photoSceneBuildCount else state.gpsSceneBuildCount,
            compute = if (mode == HeatMode.PHOTO) state.photoViewportComputeCount else state.gpsViewportComputeCount,
            key = if (mode == HeatMode.PHOTO) state.photoRenderedKey else state.gpsRenderedKey,
            raw = if (mode == HeatMode.PHOTO) state.photoStats.rawCount else state.gpsStats.rawCount,
            features = if (mode == HeatMode.PHOTO) state.photoFeatureCount else state.gpsFeatureCount,
            jsonLen = jsonLenFor(mode, state),
            zoom = onMain { state.mapController.currentZoom() },
            viewport = onMain { state.mapController.currentViewport() }
        )
    }

    @Test
    fun fullModeThemeZoomCaptureMatrix() {
        var scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            var state = waitReady()
            onMain { state.setMapStyle("dark") }
            assertTrue(
                "dark style ready",
                waitUntil(10_000, "initial style gate ready") {
                    state.mapStyleKey == "dark" && !state.mapBright &&
                        onMain { state.mapController.isHeatGateReadyForTest() }
                }
            )
            SystemClock.sleep(2000)
            ensureBackupData(state)
            onMain { state.mapController.fitPoints(state.allPoints) }
            SystemClock.sleep(1800)

            val photos = state.allPoints.filter { it.kind == KIND_PHOTO }
            val tracks = state.allPoints.filter { it.kind == KIND_TRACK }
            // 照片取最密集 0.02° 网格内的平均位置，避免街道缩放只落在单张照片上；轨迹取中位位置。
            val photoCells = HashMap<Pair<Int, Int>, MutableList<com.timelinevoyager.app.data.TrackPoint>>()
            for (p in photos) {
                if (!p.lat.isFinite() || !p.lng.isFinite()) continue
                val k = Math.round(p.lat / 0.02).toInt() to Math.round(p.lng / 0.02).toInt()
                photoCells.getOrPut(k) { ArrayList() }.add(p)
            }
            val densest = photoCells.values.maxByOrNull { it.size }.orEmpty()
            val photoCenter = densest.map { it.lat }.average() to densest.map { it.lng }.average()
            val trackCenter = median(tracks.map { it.lat }) to median(tracks.map { it.lng })
            log(
                "DATA points=${state.allPoints.size} photos=${photos.size} tracks=${tracks.size} " +
                    "photoCenter=$photoCenter densestPhotos=${densest.size} trackCenter=$trackCenter"
            )
            assertTrue("real backup photos expected 2451", photos.size == 2451)

            val zooms = listOf(
                Triple("world", 3.2, 0.0),
                Triple("region", 6.8, 0.0),
                Triple("city", 9.5, 0.0),
                Triple("street", 13.5, 0.0)
            )
            val modes = listOf(
                Triple(HeatMode.H3, trackCenter.first, trackCenter.second),
                Triple(HeatMode.PHOTO, photoCenter.first, photoCenter.second),
                Triple(HeatMode.GPS, trackCenter.first, trackCenter.second)
            )

            for ((mode, cLat, cLng) in modes) {
                ensureTheme(state, "dark")
                onMain { state.selectHeatMode(mode) }
                assertTrue(
                    "select mode ${mode.key} ready",
                    waitUntil(45_000, "mode ${mode.key} initial ready") { modeReady(mode, state) }
                )
                when (mode) {
                    HeatMode.H3 -> {
                        assertTrue(onMain { state.mapController.isH3HeatVisibleForTest() })
                        assertFalse(onMain { state.mapController.isPhotoHeatVisibleForTest() })
                        assertFalse(onMain { state.mapController.isGpsHeatVisibleForTest() })
                    }
                    HeatMode.PHOTO -> {
                        assertTrue(onMain { state.mapController.isPhotoHeatVisibleForTest() })
                        assertFalse(onMain { state.mapController.isH3HeatVisibleForTest() })
                        assertFalse(onMain { state.mapController.isGpsHeatVisibleForTest() })
                    }
                    HeatMode.GPS -> {
                        assertTrue(onMain { state.mapController.isGpsHeatVisibleForTest() })
                        assertFalse(onMain { state.mapController.isH3HeatVisibleForTest() })
                        assertFalse(onMain { state.mapController.isPhotoHeatVisibleForTest() })
                    }
                    else -> {}
                }

                var prevH3 = jsonLenFor(HeatMode.H3, state)
                for ((zn, z, _) in zooms) {
                    prevH3 = captureZoom(state, mode, "dark", zn, z, cLat, cLng, prevH3)
                }

                // 主题切换状态保持 + 立即恢复（新样式就绪后不等待 1.4s 首屏保护门）
                val before = snapshot(state)
                val t0 = SystemClock.elapsedRealtime()
                onMain { state.setMapStyle("bright") }
                assertTrue(
                    "theme switch immediate restore ${mode.key}",
                    waitUntil(8_000, "bright style restored ${mode.key}") {
                        state.mapBright && state.heatMode == mode && sourceShownFor(mode, state) &&
                            onMain { state.mapController.isHeatGateReadyForTest() }
                    }
                )
                val restoreMs = SystemClock.elapsedRealtime() - t0
                val after = snapshot(state)
                log(
                    "THEME_RESTORE mode=${mode.key} restoreMs=$restoreMs key=${after.key} jsonLen=${after.jsonLen} " +
                        "scene=${after.scene} compute=${after.compute} raw=${after.raw} features=${after.features}"
                )
                assertTrue("theme restore must not wait 1.4s gate: ${restoreMs}ms", restoreMs < 1400)
                assertEquals("mode must persist across theme", before.mode, after.mode)
                assertEquals("year must persist across theme", before.year, after.year)
                assertEquals("GeoJSON must be reused across theme", before.jsonLen, after.jsonLen)
                assertTrue("heat source must be shown immediately", sourceShownFor(mode, state))
                assertTrue(
                    "camera zoom must persist across theme",
                    abs(before.zoom - after.zoom) < 0.08
                )
                if (before.viewport != null && after.viewport != null) {
                    assertTrue(
                        "camera center must persist across theme",
                        abs(before.viewport.centerLat - after.viewport.centerLat) < 0.02 &&
                            abs(before.viewport.centerLng - after.viewport.centerLng) < 0.02
                    )
                }
                if (mode != HeatMode.H3) {
                    assertEquals("scene must not rebuild on theme switch", before.scene, after.scene)
                    assertEquals("viewport must not recompute on theme switch", before.compute, after.compute)
                    assertEquals("rendered key must persist across theme", before.key, after.key)
                    assertEquals("raw stats must persist across theme", before.raw, after.raw)
                    assertEquals("feature count must persist across theme", before.features, after.features)
                }
                SystemClock.sleep(120)
                shot("${mode.key}_bright_restore_immediate")
                val immediate = heatPixelStats(inst.uiAutomation.takeScreenshot())
                log("THEME_RESTORE pixels mode=${mode.key} heatPx=${immediate.first} distinct=${immediate.second} redPct=${immediate.third}")
                assertTrue("heat must be visible right after theme restore mode=${mode.key}: ${immediate.first}", immediate.first > 50)

                prevH3 = jsonLenFor(HeatMode.H3, state)
                for ((zn, z, _) in zooms) {
                    prevH3 = captureZoom(state, mode, "bright", zn, z, cLat, cLng, prevH3)
                }
            }

            // 关闭热力后所有热力源必须清空
            onMain { state.selectHeatMode(HeatMode.OFF) }
            assertTrue(
                "OFF clears all heat sources",
                waitUntil(10_000, "all heat off") {
                    state.heatMode == HeatMode.OFF &&
                        onMain {
                            !state.mapController.isH3HeatVisibleForTest() &&
                                !state.mapController.isPhotoHeatVisibleForTest() &&
                                !state.mapController.isGpsHeatVisibleForTest()
                        }
                }
            )
            SystemClock.sleep(500)
            log("MATRIX DONE modes=3 themes=2 zooms=4 shots=24 + restore immediate shots=3")
        } finally {
            runCatching { scenario.close() }
            File(outDir, "heat_capture_metrics.txt").appendText(metrics.toString())
        }
    }

    companion object {
        private const val REAL_BACKUP_POINTS = 59_706
    }
}