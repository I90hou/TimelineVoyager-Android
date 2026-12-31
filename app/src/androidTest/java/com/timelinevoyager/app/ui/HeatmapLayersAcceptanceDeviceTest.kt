package com.timelinevoyager.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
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
import kotlin.math.abs

/**
 * 本次任务验收（host GPU 模拟器，非真机）：图层按钮三选一面板、H3/GPS/OFF 互斥切换、
 * GPS 多尺度连续缩放与主题重建恢复、年份筛选、深/浅主题截图与热区占屏断言。
 */
@RunWith(AndroidJUnit4::class)
class HeatmapLayersAcceptanceDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val device by lazy { UiDevice.getInstance(inst) }
    private val outDir by lazy { File(ctx.filesDir, "layers_final").apply { mkdirs() } }
    private val metrics = StringBuilder()

    private fun log(msg: String) {
        val line = "[${SystemClock.elapsedRealtime()}] $msg"
        Log.i("HeatLayersFinal", line)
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
        log("TIMEOUT $desc")
        return false
    }

    private fun waitReady(): TvAppState {
        var waited = 0
        while (waited < 240 && (debugState == null || debugState!!.initialLoading)) {
            SystemClock.sleep(250); waited++
        }
        val s = debugState
        assertNotNull("TvAppState not ready", s)
        return s!!
    }

    private fun shot(name: String): Bitmap {
        val bmp = inst.uiAutomation.takeScreenshot()
        FileOutputStream(File(outDir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bmp
    }

    private fun saveMetrics() {
        File(outDir, "metrics.txt").writeText(metrics.toString())
    }

    private fun ensureDark(state: TvAppState) {
        onMain { state.setMapStyle("dark") }
        assertTrue(waitUntil(10_000, "dark style") {
            state.mapStyleKey == "dark" && !state.mapBright &&
                onMain { state.mapController.isHeatGateReadyForTest() }
        })
        SystemClock.sleep(1400)
    }

    private fun ensureBackup(state: TvAppState) {
        if (state.selectedYear != null) {
            onMain { state.selectYear(null) }
            assertTrue(waitUntil(15_000, "year null") { state.selectedYear == null && state.busyText == null })
            SystemClock.sleep(800)
        }
        if (state.allPoints.size != 59706 || state.busyText != null) {
            val backupFile = File(ctx.getExternalFilesDir(null), "tv_backup.json")
            assertTrue("missing backup ${backupFile.absolutePath}", backupFile.isFile)
            onMain { state.restoreBackupUri(Uri.fromFile(backupFile), allowEmptySnapshot = true) }
            assertTrue(waitUntil(60_000, "restore backup") { state.allPoints.size == 59706 && state.busyText == null })
            SystemClock.sleep(1200)
        }
    }

    private fun gpsOnly(state: TvAppState): Boolean = onMain {
        state.heatMode == HeatMode.GPS &&
            state.mapController.isGpsHeatVisibleForTest() &&
            state.mapController.isGpsHeatSourceShownForTest() &&
            !state.mapController.isH3HeatSourceShownForTest() &&
            !state.mapController.isH3HeatVisibleForTest() &&
            !state.mapController.isPhotoHeatSourceShownForTest() &&
            !state.mapController.isPhotoHeatVisibleForTest() &&
            state.mapController.photoHeatSourceJsonLengthForTest() <= 64 &&
            state.mapController.h3HeatSourceJsonLengthForTest() <= 64
    }

    private fun h3Only(state: TvAppState): Boolean = onMain {
        state.heatMode == HeatMode.H3 &&
            state.mapController.isH3HeatVisibleForTest() &&
            state.mapController.isH3HeatSourceShownForTest() &&
            !state.mapController.isGpsHeatSourceShownForTest() &&
            !state.mapController.isGpsHeatVisibleForTest() &&
            state.mapController.gpsHeatSourceJsonLengthForTest() <= 64 &&
            !state.mapController.isPhotoHeatSourceShownForTest() &&
            !state.mapController.isPhotoHeatVisibleForTest()
    }

    private fun normalOnly(state: TvAppState): Boolean = onMain {
        state.heatMode == HeatMode.OFF &&
            !state.mapController.isH3HeatVisibleForTest() &&
            !state.mapController.isH3HeatSourceShownForTest() &&
            !state.mapController.isGpsHeatVisibleForTest() &&
            !state.mapController.isGpsHeatSourceShownForTest() &&
            !state.mapController.isPhotoHeatVisibleForTest() &&
            !state.mapController.isPhotoHeatSourceShownForTest()
    }

    private fun openLayerMenu() {
        val btn = device.wait(Until.findObject(By.desc("图层选择")), 5_000)
        assertNotNull("layer button not found", btn)
        btn.click()
        assertTrue("layer menu did not open", device.wait(Until.hasObject(By.text("热力图")), 3_000))
        SystemClock.sleep(350)
    }

    private fun clickMenu(text: String) {
        val item = device.wait(Until.findObject(By.text(text)), 3_000)
        assertNotNull("menu item $text not found", item)
        item.click()
        SystemClock.sleep(500)
    }

    private fun mapGrid(bmp: Bitmap): IntArray =
        intArrayOf((bmp.width * 0.10).toInt(), (bmp.width * 0.90).toInt(),
            (bmp.height * 0.12).toInt(), (bmp.height * 0.56).toInt())

    private fun redMetrics(bmp: Bitmap): String {
        var red = 0; var minX = Int.MAX_VALUE; var maxX = -1; var minY = Int.MAX_VALUE; var maxY = -1
        var sampled = 0
        // 仅统计地图主视区（排除状态栏、图例色带、右下角控件与底部抽屉）
        val (x0, x1, y0, y1) = mapGrid(bmp).toList()
        for (y in y0 until y1 step 2) {
            for (x in x0 until x1 step 2) {
                sampled++
                val c = bmp.getPixel(x, y)
                if (Color.red(c) >= 155 && Color.green(c) <= 130 && Color.blue(c) <= 115) {
                    red++
                    if (x < minX) minX = x; if (x > maxX) maxX = x
                    if (y < minY) minY = y; if (y > maxY) maxY = y
                }
            }
        }
        val w = if (red > 0) maxX - minX + 1 else 0
        val h = if (red > 0) maxY - minY + 1 else 0
        return "redPx=$red redFrac=${"%.4f".format(red.toDouble() / maxOf(1, sampled))} bbox=${w}x$h wRatio=${"%.3f".format(w.toDouble() / bmp.width)}"
    }

    /** 与同视口普通地图做像素差，统计热力覆盖与最大连通分量占比，用来判断“连续路网/街区”还是“稀疏孤立点”。 */
    private fun diffHeatMetrics(gps: Bitmap, base: Bitmap): String {
        val (x0, x1, y0, y1) = mapGrid(gps).toList()
        val cols = (x1 - x0) / 2
        val rows = (y1 - y0) / 2
        val heat = BooleanArray(cols * rows)
        var heatPx = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val x = x0 + c * 2
                val y = y0 + r * 2
                val a = gps.getPixel(x, y)
                val b = base.getPixel(x, y)
                val d = abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) +
                    abs(Color.blue(a) - Color.blue(b))
                if (d >= 45) {
                    heat[r * cols + c] = true
                    heatPx++
                }
            }
        }
        val seen = BooleanArray(cols * rows)
        var comps = 0; var maxComp = 0; var smallBlobs = 0
        val queue = java.util.ArrayDeque<Int>()
        for (i in heat.indices) {
            if (!heat[i] || seen[i]) continue
            comps++
            var size = 0
            seen[i] = true; queue.add(i)
            while (queue.isNotEmpty()) {
                val cur = queue.poll()
                size++
                val r = cur / cols; val c = cur % cols
                fun visit(n: Int) {
                    if (!seen[n] && heat[n]) { seen[n] = true; queue.add(n) }
                }
                if (r > 0) visit(cur - cols)
                if (r + 1 < rows) visit(cur + cols)
                if (c > 0) visit(cur - 1)
                if (c + 1 < cols) visit(cur + 1)
            }
            if (size > maxComp) maxComp = size
            if (size <= 3) smallBlobs++
        }
        val heatCover = heatPx.toDouble() / maxOf(1, cols * rows)
        val maxRatio = if (heatPx > 0) maxComp.toDouble() / heatPx else 0.0
        val smallRatio = if (heatPx > 0) smallBlobs.toDouble() / maxOf(1, comps) else 1.0
        return "heatCover=${"%.4f".format(heatCover)} maxCompRatio=${"%.3f".format(maxRatio)} blobs=$comps smallBlobFrac=${"%.3f".format(smallRatio)}"
    }

    @Test
    fun layerPanelModesGpsMultiscaleThemeYearAndPlaceholder() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            val state = waitReady()
            ensureDark(state)
            ensureBackup(state)

            // 1) 首次默认普通地图
            assertTrue("initial mode must be OFF", normalOnly(state))
            shot("00_default_normal_dark")

            // 1b) 同视口普通地图基线，供高缩放 GPS 热力做像素连续性对比
            val highViews = listOf(
                Triple("z13.0_street", 13.0, doubleArrayOf(29.52, 106.49)),
                Triple("z15.0_street", 15.0, doubleArrayOf(29.52, 106.49)),
                Triple("z17.0_detail", 17.0, doubleArrayOf(29.5190, 106.4940))
            )
            for ((name, z, ll) in highViews) {
                onMain { state.mapController.focus(ll[0], ll[1], z) }
                assertTrue(waitUntil(10_000, "baseline camera $name") {
                    abs(onMain { state.mapController.currentZoom() } - z) < 0.15
                })
                SystemClock.sleep(1600)
                assertTrue("baseline must stay normal", normalOnly(state))
                shot("base_normal_$name")
            }

            // 2) 打开图层按钮：仅三选项，无“照片热力”、无“关闭附加图层”；打开/关闭面板本身不轮换模式
            openLayerMenu()
            assertEquals("opening layer panel must not change mode", HeatMode.OFF, state.heatMode)
            assertTrue(device.hasObject(By.text("普通")))
            assertTrue(device.hasObject(By.text("蜂窝图")))
            assertTrue(device.hasObject(By.text("热力图")))
            assertFalse("legacy PHOTO option must not be shown", device.hasObject(By.text("照片热力")))
            assertFalse("no extra close option", device.hasObject(By.text("关闭附加图层")))
            assertTrue("selected row must have a single current marker", device.findObjects(By.text("当前")).size == 1)
            shot("01_layer_panel_dark_off")
            device.pressBack()
            assertTrue(waitUntil(3_000, "panel dismissed") { !device.hasObject(By.text("热力图")) })
            assertEquals("closing panel must not change mode", HeatMode.OFF, state.heatMode)
            assertTrue("OFF mode must stay normal after panel close", normalOnly(state))
            openLayerMenu()
            assertEquals("reopening panel must not cycle mode", HeatMode.OFF, state.heatMode)

            // 3) 选择蜂窝图（保留现有 H3 实现）
            clickMenu("蜂窝图")
            SystemClock.sleep(1200)
            assertTrue("H3 not ready", waitUntil(30_000, "H3 mode") {
                state.heatMode == HeatMode.H3 && h3Only(state) &&
                    onMain { state.mapController.h3HeatSourceJsonLengthForTest() > 0 }
            })
            onMain { state.mapController.focus(30.0, 106.5, 3.2) }
            SystemClock.sleep(1600)
            assertTrue("H3 exclusivity after zoom", h3Only(state))
            shot("02_h3_dark_world")
            log("H3 mode verified h3Json=${onMain { state.mapController.h3HeatSourceJsonLengthForTest() }} gpsJson=${onMain { state.mapController.gpsHeatSourceJsonLengthForTest() }}")

            // 4) 面板再次打开应正确显示当前选择（蜂窝图）；再次点同一项不轮换到下一模式
            openLayerMenu()
            assertTrue(device.hasObject(By.text("蜂窝图")) && device.hasObject(By.text("当前")))
            assertTrue(device.findObjects(By.text("当前")).size == 1)
            shot("03_layer_panel_dark_h3")
            clickMenu("蜂窝图")
            SystemClock.sleep(500)
            assertEquals("clicking current item must keep H3", HeatMode.H3, state.heatMode)
            assertTrue("H3 must remain visible after same-item click", h3Only(state))

            // 5) 切到 GPS 热力图
            openLayerMenu()
            clickMenu("热力图")
            assertTrue("GPS not ready", waitUntil(60_000, "GPS ready") {
                state.heatMode == HeatMode.GPS && state.gpsSceneReady && state.gpsFeatureCount > 0 && gpsOnly(state)
            })
            log("GPS scene ready valid=${state.gpsStats.rawCount} validRecords=${state.gpsDiagnostics.validRecordCount} unknownAcc=${state.gpsDiagnostics.unknownAccuracyCount} knownAcc=${state.gpsDiagnostics.knownAccuracyCount}")

            // 6) 连续缩放阶梯（含档位边界 5.0 / 8.0 / 11.0）：聚合档位、特征数、渲染键与截图
            val ladder = listOf(
                Triple("z3.2_world", 3.2, doubleArrayOf(30.0, 106.5)),
                Triple("z4.9_world_edge", 4.9, doubleArrayOf(29.9, 106.5)),
                Triple("z5.0_region_edge", 5.0, doubleArrayOf(29.8, 106.5)),
                Triple("z6.5_region", 6.5, doubleArrayOf(29.6, 106.5)),
                Triple("z8.0_city_edge", 8.0, doubleArrayOf(29.6, 106.5)),
                Triple("z9.5_city", 9.5, doubleArrayOf(29.55, 106.5)),
                Triple("z11.0_street_edge", 11.0, doubleArrayOf(29.52, 106.49)),
                Triple("z13.0_street", 13.0, doubleArrayOf(29.52, 106.49)),
                Triple("z15.0_street", 15.0, doubleArrayOf(29.52, 106.49)),
                Triple("z17.0_detail", 17.0, doubleArrayOf(29.5190, 106.4940))
            )
            for ((name, z, ll) in ladder) {
                onMain { state.mapController.focus(ll[0], ll[1], z) }
                SystemClock.sleep(900)
                val ok = waitUntil(15_000, "render $name") {
                    gpsOnly(state) && state.gpsRenderedKey.contains("z=$z") &&
                        !state.isGpsRenderPendingForTest() &&
                        abs(onMain { state.mapController.currentZoom() } - z) < 0.15
                }
                assertTrue("GPS render failed at $name key=${state.gpsRenderedKey}", ok)
                SystemClock.sleep(1600)
                assertTrue("exclusivity at $name", gpsOnly(state))
                val bmp = shot("04_gps_dark_$name")
                val rm = redMetrics(bmp)
                assertTrue("feature budget exceeded at $name: ${state.gpsFeatureCount}", state.gpsFeatureCount in 1..20_000)
                var extra = ""
                if (z >= 13.0) {
                    val baseFile = File(outDir, "base_normal_$name.png")
                    assertTrue("missing baseline $baseFile", baseFile.isFile)
                    val base = BitmapFactory.decodeFile(baseFile.absolutePath)
                    assertNotNull("baseline decode failed $name", base)
                    val dm = diffHeatMetrics(bmp, base)
                    val redFrac = Regex("redFrac=([0-9.]+)").find(rm)!!.groupValues[1].toDouble()
                    val cover = Regex("heatCover=([0-9.]+)").find(dm)!!.groupValues[1].toDouble()
                    val maxComp = Regex("maxCompRatio=([0-9.]+)").find(dm)!!.groupValues[1].toDouble()
                    // 高缩放不得被 20k 全局预算粗化：z13 目标 50m，z15/z17 目标 20m
                    val maxAgg = if (z < 14.0) 50.5 else 20.5
                    assertTrue("high zoom over-coarsened at $name agg=${state.gpsEffectiveAggM}", state.gpsEffectiveAggM <= maxAgg)
                    assertTrue("high zoom red too large at $name redFrac=$redFrac", redFrac < 0.12)
                    assertTrue("high zoom heat missing at $name cover=$cover", cover > 0.005)
                    assertTrue("high zoom heat fragmented at $name maxCompRatio=$maxComp dm=$dm", maxComp > 0.12)
                    extra = " $dm"
                }
                log("LADDER $name key=${state.gpsRenderedKey} agg=${state.gpsEffectiveAggM} feat=${state.gpsFeatureCount} raw=${state.gpsStats.rawCount} $rm$extra")
                if (z == 3.2) {
                    val redPx = Regex("redPx=(\\d+)").find(rm)!!.groupValues[1].toInt()
                    val wRatio = Regex("wRatio=([0-9.]+)").find(rm)!!.groupValues[1].toDouble()
                    // 全国视图必须是局部小热点，而非整城/整省染红
                    assertTrue("z3.2 heat not visible redPx=$redPx", redPx >= 8)
                    assertTrue("z3.2 hotspot too wide wRatio=$wRatio (must stay local)", wRatio < 0.20)
                }
            }

            // 7) 年份筛选：保持热力模式，缓存/数据刷新，统计与渲染键包含年份
            onMain { state.selectYear(2026) }
            assertTrue("year 2026 GPS render", waitUntil(30_000, "year 2026") {
                state.selectedYear == 2026 && state.heatMode == HeatMode.GPS &&
                    state.gpsRenderedKey.contains("year=2026") && gpsOnly(state) && state.gpsFeatureCount > 0
            })
            SystemClock.sleep(1000)
            shot("05_gps_dark_z15_year2026")
            log("YEAR 2026 key=${state.gpsRenderedKey} raw=${state.gpsStats.rawCount} feat=${state.gpsFeatureCount}")
            onMain { state.selectYear(null) }
            assertTrue(waitUntil(30_000, "year all") {
                state.selectedYear == null && state.gpsRenderedKey.contains("year=ALL") && gpsOnly(state)
            })
            SystemClock.sleep(800)

            // 8) 浅色主题：主题切换复用场景与缓存，立即恢复当前图层，不残留其它图层
            onMain { state.mapController.focus(29.55, 106.5, 9.5) }
            assertTrue(waitUntil(15_000, "z9.5 before theme") { gpsOnly(state) && state.gpsRenderedKey.contains("z=9.5") })
            SystemClock.sleep(1200)
            val keyBeforeTheme = state.gpsRenderedKey
            val sceneReadyBefore = state.gpsSceneReady
            onMain { state.setMapStyle("bright") }
            assertTrue("bright GPS restore", waitUntil(12_000, "bright restore") {
                state.mapBright && gpsOnly(state) && state.gpsSceneReady &&
                    state.mapController.gpsHeatSourceJsonLengthForTest() > 0
            })
            SystemClock.sleep(1500)
            assertTrue("theme switch must reuse scene", sceneReadyBefore && state.gpsSceneReady)
            assertEquals("theme switch should keep same viewport key", keyBeforeTheme, state.gpsRenderedKey)
            assertTrue("bright exclusivity", gpsOnly(state))
            shot("06_gps_bright_z9.5")
            onMain { state.mapController.focus(30.0, 106.5, 3.2) }
            assertTrue(waitUntil(12_000, "bright z3.2") { gpsOnly(state) && state.gpsRenderedKey.contains("z=3.2") })
            SystemClock.sleep(1500)
            shot("07_gps_bright_z3.2")
            openLayerMenu()
            shot("08_layer_panel_bright_gps")
            clickMenu("蜂窝图")
            assertTrue("bright H3", waitUntil(15_000, "bright H3") { state.heatMode == HeatMode.H3 && h3Only(state) })
            onMain { state.mapController.focus(30.0, 106.5, 3.2) }
            SystemClock.sleep(1500)
            shot("09_h3_bright_world")
            openLayerMenu()
            clickMenu("普通")
            assertTrue("bright normal", waitUntil(10_000, "bright normal") { normalOnly(state) })
            SystemClock.sleep(1000)
            shot("10_normal_bright")

            // 9) 样式重建（切回深色）后恢复当前选择：先选回 GPS，再重建样式
            ensureDark(state)
            openLayerMenu()
            clickMenu("热力图")
            assertTrue(waitUntil(60_000, "GPS after dark rebuild") {
                state.heatMode == HeatMode.GPS && state.gpsSceneReady && state.gpsFeatureCount > 0 && gpsOnly(state)
            })
            onMain { state.mapController.focus(29.55, 106.5, 9.5) }
            assertTrue(waitUntil(15_000, "z9.5 before rebuild") { gpsOnly(state) && state.gpsRenderedKey.contains("z=9.5") })
            SystemClock.sleep(1200)
            val keyBeforeReload = state.gpsRenderedKey
            // 触发同 key 样式重载（先切浅色再切深色并立即检查恢复）
            onMain { state.setMapStyle("bright") }
            assertTrue(waitUntil(10_000, "bright transient") { state.mapBright && gpsOnly(state) })
            onMain { state.setMapStyle("dark") }
            assertTrue(waitUntil(12_000, "dark rebuild restore GPS") {
                !state.mapBright && gpsOnly(state) && state.gpsSceneReady &&
                    onMain { state.mapController.gpsHeatSourceJsonLengthForTest() > 0 }
            })
            SystemClock.sleep(1500)
            assertTrue("rebuild exclusivity", gpsOnly(state))
            assertEquals("style reload viewport key stable", keyBeforeReload, state.gpsRenderedKey)
            shot("11_gps_dark_after_style_reload")

            // 10) 面板重新打开显示 GPS 当前态；关闭再打开也不轮换
            openLayerMenu()
            assertTrue("GPS row current marker", device.findObjects(By.text("当前")).size == 1)
            shot("12_layer_panel_dark_gps")
            device.pressBack()
            assertTrue(waitUntil(3_000, "GPS panel dismissed") { !device.hasObject(By.text("热力图")) })
            assertEquals("closing GPS panel must keep GPS", HeatMode.GPS, state.heatMode)
            openLayerMenu()
            assertEquals("reopening GPS panel must keep GPS", HeatMode.GPS, state.heatMode)
            clickMenu("普通")
            assertTrue(waitUntil(10_000, "final normal") { normalOnly(state) })
            SystemClock.sleep(900)
            shot("13_normal_dark_placeholder_row")

            saveMetrics()
        } finally {
            scenario.close()
        }
    }
}
