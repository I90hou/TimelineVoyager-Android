package com.timelinevoyager.app.ui

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.timelinevoyager.app.MainActivity
import com.timelinevoyager.app.debugState
import com.timelinevoyager.app.domain.HeatMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 阶段三真实备份数据 UI/状态集成测试：
 * - 真实备份恢复（59,706 点，2,451 张照片）
 * - 模式选择 OFF/H3/PHOTO，H3 与照片互斥，GPS 不接入
 * - 照片统计数量与真实原始数据一致，年份筛选重建场景
 * - 主题切换复用场景/GeoJSON 缓存，不重算视图
 * - reloadFromDisk 数据变化使缓存失效并重建
 * - 清除数据停用热力并清空状态
 * - 记住上次模式但下次启动仍默认关闭
 */
@RunWith(AndroidJUnit4::class)
class Stage3UiModeAndCacheDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val metrics = StringBuilder()
    private val outDir by lazy { File(ctx.filesDir, "stage3").apply { mkdirs() } }

    private fun log(msg: String) {
        val line = "[${SystemClock.elapsedRealtime()}] $msg"
        Log.i("Stage3UiTest", line)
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
        FileOutputStream(File(outDir, "$name.png")).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        log("SHOT $name ${bmp.width}x${bmp.height}")
    }

    private fun yearOf(ms: Long?): Int? {
        if (ms == null) return null
        return SimpleDateFormat("yyyy", Locale.US).format(Date(ms)).toInt()
    }

    @Test
    fun realBackupModeYearThemeCacheAndPersistence() {
        val backupFile = File(ctx.getExternalFilesDir(null), "tv_backup.json")
        assertTrue("backup file missing: ${backupFile.absolutePath}", backupFile.isFile)
        log("backup file=${backupFile.absolutePath} bytes=${backupFile.length()} model=${android.os.Build.MODEL} qemu=${android.os.Build.HARDWARE}")

        var scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            var state = waitReady()
            log("initial heatMode=${state.heatMode} heatLastMode=${state.heatLastMode} mapBright=${state.mapBright} points=${state.allPoints.size}")
            assertEquals("app must start with heatmap OFF", HeatMode.OFF, state.heatMode)
            // 回归：快速连续切换亮色→深色（含启动时持久化亮色→立即归一化深色的竞态），
            // 旧样式异步回调可能晚于新样式到达，必须只接受最新一次 loadStyle。
            onMain { state.setMapStyle("bright") }
            onMain { state.setMapStyle("dark") }
            assertTrue("dark style applied", waitUntil(8_000, "mapBright false") { !state.mapBright })
            SystemClock.sleep(3000)
            log("theme normalized to dark mapBright=${state.mapBright}")

            // 恢复真实备份
            onMain { state.restoreBackupUri(Uri.fromFile(backupFile), allowEmptySnapshot = true) }
            assertTrue(
                "restore backup timeout",
                waitUntil(60_000, "restoreBackup allPoints=59706") {
                    state.allPoints.size == 59_706 && state.busyText == null
                }
            )
            assertTrue("years should include 2020..2026", state.yearOptions.containsAll(listOf(2020, 2024, 2026)))
            log("restored points=${state.allPoints.size} years=${state.yearOptions} busy=${state.busyText}")
            // 恢复后把相机拟合到全部点位，保证测试视口包含全部 2,451 张有效照片（不依赖启动时是否已有数据）。
            // 先等恢复流程自身的相机动画（700ms）结束，避免连续 animateCamera 竞态。
            SystemClock.sleep(1200)
            onMain { state.mapController.fitPoints(state.allPoints) }
            SystemClock.sleep(1800)

            // 选择照片热力
            onMain { state.selectHeatMode(HeatMode.PHOTO) }
            assertTrue(
                "photo heat render timeout",
                waitUntil(40_000, "PHOTO ready raw=2451") {
                    state.heatMode == HeatMode.PHOTO && state.photoSceneReady &&
                        state.photoStats.rawCount == 2451 && state.photoFeatureCount > 0 &&
                        onMain { state.mapController.isPhotoHeatSourceShownForTest() }
                }
            )
            val vp0 = onMain { state.mapController.photoHeatSourceJsonLengthForTest() }
            val sceneBuild0 = state.photoSceneBuildCount
            val compute0 = state.photoViewportComputeCount
            val key0 = state.photoRenderedKey
            val stats0 = state.photoStats
            log(
                "PHOTO ALL mode=${state.heatMode} raw=${stats0.rawCount} earliest=${stats0.earliestMs} latest=${stats0.latestMs} " +
                    "features=${state.photoFeatureCount} aggM=${state.photoEffectiveAggM} key=$key0 " +
                    "jsonLen=$vp0 sceneBuilds=$sceneBuild0 computes=$compute0 " +
                    "photoVisible=${onMain { state.mapController.isPhotoHeatVisibleForTest() }} " +
                    "h3Visible=${onMain { state.mapController.isH3HeatVisibleForTest() }} " +
                    "h3SourceShown=${onMain { state.mapController.isH3HeatSourceShownForTest() }} " +
                    "photoSourceShown=${onMain { state.mapController.isPhotoHeatSourceShownForTest() }} " +
                    "placement=${onMain { state.mapController.lastPhotoHeatPlacement }}"
            )
            assertTrue(vp0 > 0)
            assertEquals(2451, stats0.rawCount)
            assertNotNull(stats0.earliestMs)
            assertNotNull(stats0.latestMs)
            assertEquals(2020, yearOf(stats0.earliestMs))
            assertEquals(2026, yearOf(stats0.latestMs))
            assertTrue("photo source must be placed via symbol/fallback", onMain { state.mapController.lastPhotoHeatPlacement }.isNotBlank())
            assertFalse(onMain { state.mapController.isH3HeatSourceShownForTest() })
            assertFalse(onMain { state.mapController.isGpsHeatSourceShownForTest() })
            assertTrue(onMain { state.mapController.isPhotoHeatVisibleForTest() })

            // H3 与照片互斥
            onMain { state.selectHeatMode(HeatMode.H3) }
            assertTrue(
                "H3 ready timeout",
                waitUntil(15_000, "H3 source shown or heat visible") {
                    state.heatMode == HeatMode.H3 &&
                        onMain { state.mapController.isH3HeatVisibleForTest() } &&
                        !onMain { state.mapController.isPhotoHeatVisibleForTest() } &&
                        !onMain { state.mapController.isGpsHeatVisibleForTest() } &&
                        state.photoStats.rawCount == 0
                }
            )
            SystemClock.sleep(2500)
            val h3Shown = onMain { state.mapController.isH3HeatSourceShownForTest() }
            val photoShownDuringH3 = onMain { state.mapController.isPhotoHeatSourceShownForTest() }
            log("H3 mode=${state.heatMode} h3SourceShown=$h3Shown photoSourceShown=$photoShownDuringH3 photoVisible=${onMain { state.mapController.isPhotoHeatVisibleForTest() }} photoJsonLen=${onMain { state.mapController.photoHeatSourceJsonLengthForTest() }}")
            assertTrue("H3 source must be shown in H3 mode", h3Shown)
            assertFalse("photo source must not be shown in H3 mode", photoShownDuringH3)
            assertFalse("gps source must not be shown in H3 mode", onMain { state.mapController.isGpsHeatSourceShownForTest() })
            assertTrue(
                "photo source JSON must be empty in H3 mode",
                onMain { state.mapController.photoHeatSourceJsonLengthForTest() } < 100
            )
            assertFalse(onMain { state.mapController.isPhotoHeatVisibleForTest() })

            // 返回照片模式 + 定位到真实照片密集点
            onMain { state.selectHeatMode(HeatMode.PHOTO) }
            assertTrue(
                "return PHOTO timeout",
                waitUntil(25_000, "PHOTO return scene ready") {
                    state.heatMode == HeatMode.PHOTO && state.photoSceneReady &&
                        state.photoStats.rawCount > 0 && state.photoFeatureCount > 0
                }
            )
            onMain {
                state.sheetExpanded = false
                state.mapController.focus(29.5397, 106.5091, 12.2)
            }
            log("focus requested zoom=${onMain { state.mapController.currentZoom() }} key=${state.photoRenderedKey}")
            val focusOk = waitUntil(15_000, "photo street render after focus") {
                state.heatMode == HeatMode.PHOTO && state.photoSceneReady &&
                    state.photoRenderedKey.contains("band=street") &&
                    state.photoFeatureCount > 0 && state.photoStats.rawCount > 0
            }
            if (!focusOk) {
                log(
                    "focus diag zoom=${onMain { state.mapController.currentZoom() }} key=${state.photoRenderedKey} " +
                        "vp=${onMain { state.mapController.currentViewport() }} heat=${state.heatMode} sceneReady=${state.photoSceneReady} " +
                        "raw=${state.photoStats.rawCount} feat=${state.photoFeatureCount}"
                )
            }
            assertTrue("focus render timeout", focusOk)
            // 等待 focus 相机动画完全结束并确认视口计算稳定，避免把相机移动误判为主题切换缓存失效
            SystemClock.sleep(2500)
            val stableCompute = state.photoViewportComputeCount
            SystemClock.sleep(700)
            assertEquals("camera should settle before theme snapshot", stableCompute, state.photoViewportComputeCount)
            val beforeTheme = onMain {
                ThemeSnapshot(
                    scene = state.photoSceneBuildCount,
                    compute = state.photoViewportComputeCount,
                    key = state.photoRenderedKey,
                    raw = state.photoStats.rawCount,
                    features = state.photoFeatureCount,
                    jsonLen = state.mapController.photoHeatSourceJsonLengthForTest(),
                    sourceShown = state.mapController.isPhotoHeatSourceShownForTest()
                )
            }
            SystemClock.sleep(500)
            shot("ui_photo_dark")
            log("THEME before dark snapshot=$beforeTheme")

            // 主题切换：应复用场景与 GeoJSON 缓存，不重算密度
            onMain { state.setMapStyle("bright") }
            assertTrue("bright style applied", waitUntil(8_000, "mapBright true") { state.mapBright })
            assertTrue(
                "bright style photo source re-pushed",
                waitUntil(10_000, "photo source shown after bright reload") {
                    state.heatMode == HeatMode.PHOTO &&
                        state.mapController.photoHeatSourceJsonLengthForTest() == beforeTheme.jsonLen &&
                        state.mapController.isPhotoHeatSourceShownForTest()
                }
            )
            SystemClock.sleep(1200)
            shot("ui_photo_bright")
            val afterTheme = onMain {
                ThemeSnapshot(
                    scene = state.photoSceneBuildCount,
                    compute = state.photoViewportComputeCount,
                    key = state.photoRenderedKey,
                    raw = state.photoStats.rawCount,
                    features = state.photoFeatureCount,
                    jsonLen = state.mapController.photoHeatSourceJsonLengthForTest(),
                    sourceShown = state.mapController.isPhotoHeatSourceShownForTest()
                )
            }
            log("THEME after bright snapshot=$afterTheme mapBright=${state.mapBright}")
            assertEquals("theme switch must not rebuild photo scene", beforeTheme.scene, afterTheme.scene)
            assertEquals("theme switch must not recompute viewport density", beforeTheme.compute, afterTheme.compute)
            assertEquals("theme switch must keep cached GeoJSON", beforeTheme.jsonLen, afterTheme.jsonLen)
            assertEquals("theme switch must keep rendered key", beforeTheme.key, afterTheme.key)
            assertEquals("theme switch must keep raw stats", beforeTheme.raw, afterTheme.raw)
            assertEquals("theme switch must keep feature count", beforeTheme.features, afterTheme.features)
            assertTrue("photo source must remain shown after bright style", afterTheme.sourceShown)

            // 年份筛选：2024 应有 589 张（真实备份统计）
            val sceneBeforeYear = state.photoSceneBuildCount
            val computeBeforeYear = state.photoViewportComputeCount
            onMain { state.selectYear(2024) }
            assertTrue(
                "year 2024 timeout",
                waitUntil(25_000, "PHOTO year=2024 raw=589") {
                    state.selectedYear == 2024 && state.photoSceneReady &&
                        state.photoStats.rawCount == 589 && state.photoFeatureCount > 0 &&
                        state.photoRenderedKey.contains("year=2024")
                }
            )
            log(
                "YEAR 2024 raw=${state.photoStats.rawCount} features=${state.photoFeatureCount} aggM=${state.photoEffectiveAggM} " +
                    "key=${state.photoRenderedKey} sceneBuilds ${sceneBeforeYear}->${state.photoSceneBuildCount} " +
                    "computes ${computeBeforeYear}->${state.photoViewportComputeCount} " +
                    "earliestYear=${yearOf(state.photoStats.earliestMs)} latestYear=${yearOf(state.photoStats.latestMs)}"
            )
            assertEquals(589, state.photoStats.rawCount)
            assertTrue("year change must rebuild scene", state.photoSceneBuildCount > sceneBeforeYear)
            assertTrue("year change must recompute viewport", state.photoViewportComputeCount > computeBeforeYear)
            assertEquals(2024, yearOf(state.photoStats.earliestMs))
            assertEquals(2024, yearOf(state.photoStats.latestMs))

            // 回到全部年份后执行 reloadFromDisk（模拟导入/数据变化），缓存失效并重建
            onMain { state.selectYear(null) }
            assertTrue(
                "year ALL timeout",
                waitUntil(20_000, "year ALL restored raw=2451") {
                    state.selectedYear == null && state.photoSceneReady && state.photoStats.rawCount == 2451
                }
            )
            val sceneBeforeReload = state.photoSceneBuildCount
            val computeBeforeReload = state.photoViewportComputeCount
            onMain { state.reloadFromDisk() }
            assertTrue(
                "reloadFromDisk timeout",
                waitUntil(25_000, "reload rebuild scene raw=2451") {
                    state.photoSceneReady && state.photoStats.rawCount == 2451 &&
                        state.photoSceneBuildCount > sceneBeforeReload && state.photoFeatureCount > 0
                }
            )
            log(
                "RELOAD sceneBuilds ${sceneBeforeReload}->${state.photoSceneBuildCount} " +
                    "computes ${computeBeforeReload}->${state.photoViewportComputeCount} key=${state.photoRenderedKey} raw=${state.photoStats.rawCount}"
            )
            assertTrue("reload must rebuild scene", state.photoSceneBuildCount > sceneBeforeReload)
            assertTrue("reload must invalidate/recompute viewport cache", state.photoViewportComputeCount > computeBeforeReload)

            // 记住 PHOTO，然后清除数据：热力停用、状态清空
            assertEquals(HeatMode.PHOTO, state.heatLastMode)
            var cleared = false
            onMain { state.clearAllData { cleared = true } }
            assertTrue("clearAllData timeout", waitUntil(20_000, "clearAllData done") { cleared && state.allPoints.isEmpty() })
            SystemClock.sleep(1500)
            log(
                "CLEAR points=${state.allPoints.size} heatMode=${state.heatMode} photoReady=${state.photoSceneReady} " +
                    "raw=${state.photoStats.rawCount} features=${state.photoFeatureCount} " +
                    "photoShown=${onMain { state.mapController.isPhotoHeatSourceShownForTest() }} " +
                    "h3Shown=${onMain { state.mapController.isH3HeatSourceShownForTest() }} lastMode=${state.heatLastMode}"
            )
            assertEquals(HeatMode.OFF, state.heatMode)
            assertFalse(state.photoSceneReady)
            assertEquals(0, state.photoStats.rawCount)
            assertEquals(0, state.photoFeatureCount)
            assertFalse(onMain { state.mapController.isPhotoHeatSourceShownForTest() })
            assertFalse(onMain { state.mapController.isH3HeatSourceShownForTest() })
            assertFalse(onMain { state.mapController.isGpsHeatSourceShownForTest() })
            assertEquals(0, state.gpsStats.rawCount)
            assertEquals(HeatMode.PHOTO, state.heatLastMode)

            // 重启 Activity：记住上次 PHOTO 但不得自动开启
            scenario.close()
            scenario = ActivityScenario.launch(MainActivity::class.java)
            state = waitReady()
            SystemClock.sleep(1500)
            log("RELAUNCH heatMode=${state.heatMode} heatLastMode=${state.heatLastMode} photoVisible=${onMain { state.mapController.isPhotoHeatVisibleForTest() }}")
            assertEquals("relaunch must default to OFF", HeatMode.OFF, state.heatMode)
            assertEquals("relaunch should remember last mode PHOTO", HeatMode.PHOTO, state.heatLastMode)
            assertFalse(onMain { state.mapController.isPhotoHeatVisibleForTest() })
            assertFalse(onMain { state.mapController.isH3HeatVisibleForTest() })
        } finally {
            runCatching { scenario.close() }
            File(outDir, "stage3_ui_metrics.txt").appendText(metrics.toString())
        }
    }

    private data class ThemeSnapshot(
        val scene: Int,
        val compute: Int,
        val key: String,
        val raw: Int,
        val features: Int,
        val jsonLen: Int,
        val sourceShown: Boolean
    )
}