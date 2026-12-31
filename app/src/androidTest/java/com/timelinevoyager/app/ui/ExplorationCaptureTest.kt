package com.timelinevoyager.app.ui

import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.timelinevoyager.app.MainActivity
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.debugState
import com.timelinevoyager.app.domain.AdminDetailLevel
import com.timelinevoyager.app.domain.ExplorationIndex
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

/**
 * 全局行政探索体系（v0.18）实机截图与性能采集。
 * 不修改生产代码、不引入测试专用 UI；只操作模拟器内的测试数据。
 */
@RunWith(AndroidJUnit4::class)
class ExplorationCaptureTest {
    private val tag = "TVPerf"

    private fun waitReady(state: TvAppState) {
        var waited = 0
        while (waited < 240 && (debugState == null || state.initialLoading)) {
            SystemClock.sleep(250)
            waited++
        }
        assertNotNull("TvAppState not ready", debugState)
    }

    @Test
    fun measureExplorationPerformance() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sb = StringBuilder()
        fun line(s: String) {
            sb.append(s).append('\n')
            Log.i(tag, "EXPLOREPERF $s")
        }
        val t0 = System.nanoTime()
        val index = ExplorationIndex.load(context)
        val loadMs = (System.nanoTime() - t0) / 1_000_000.0
        val pts = PointRepository(context).loadAll()
        val t1 = System.nanoTime()
        val summary = index.summarize(pts)
        val sumMs = (System.nanoTime() - t1) / 1_000_000.0
        line("loadMs=${fmt(loadMs)} summarizeMs=${fmt(sumMs)} points=${pts.size} chinaUnits=${summary.chinaTotalUnits} chinaExplored=${summary.chinaExploredUnits} chinaPartial=${summary.chinaPartialUnits} chinaFull=${summary.chinaFullUnits} chinaProvinces=${summary.chinaProvinceStats.size} globalUnits=${summary.globalUnits.size} countries=${summary.countryStats.size}")
        val cases = listOf(
            Triple("world_china_view", null, AdminDetailLevel.OVERVIEW),
            Triple("yokohama_z8", com.timelinevoyager.app.domain.GeoBounds(35.2, 35.8, 139.3, 139.9), AdminDetailLevel.MEDIUM),
            Triple("tokyo_z11", com.timelinevoyager.app.domain.GeoBounds(35.55, 35.80, 139.55, 139.85), AdminDetailLevel.HIGH),
            Triple("newyork_z9", com.timelinevoyager.app.domain.GeoBounds(40.4, 41.0, -74.4, -73.6), AdminDetailLevel.MEDIUM),
            Triple("paris_z6", com.timelinevoyager.app.domain.GeoBounds(48.2, 49.5, 1.2, 3.6), AdminDetailLevel.OVERVIEW)
        )
        for ((name, vp, level) in cases) {
            val t = System.nanoTime()
            val json = index.renderGeoJson(level, summary, vp)
            val ms = (System.nanoTime() - t) / 1_000_000.0
            val features = json.split("\"type\":\"Feature\"").size - 1
            line("render case=$name level=${level.key} ms=${fmt(ms)} bytes=${json.length} features=$features")
        }
        val out = File(context.getExternalFilesDir(null), "exploration_perf.txt")
        out.writeText(sb.toString())
    }

    @Test
    fun captureGlobalAndExplorationUi() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(inst)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitReady(debugState!!)
            val state = debugState!!
            val dir = File(inst.targetContext.getExternalFilesDir(null), "explore_shots").apply {
                mkdirs()
                listFiles()?.forEach { it.delete() }
            }
            inst.runOnMainSync {
                state.sheetExpanded = false
                if (state.heatOn) state.toggleHeat()
                if (!state.adminOn) state.toggleAdmin()
            }
            SystemClock.sleep(3000)

            fun focusShot(name: String, lat: Double, lng: Double, zoom: Double, waitMs: Long = 6000) {
                inst.runOnMainSync { state.mapController.focus(lat, lng, zoom) }
                SystemClock.sleep(waitMs)
                val f = File(dir, "$name.png")
                device.takeScreenshot(f, 1.0f, 100)
                Log.i(tag, "EXPLORE_SHOT $name lat=$lat lng=$lng zoom=${String.format(Locale.US, "%.2f", state.mapController.currentZoom())}")
            }

            // 暗色/亮色中国全国与选中状态
            inst.runOnMainSync { state.setMapStyle("bright") }
            SystemClock.sleep(3000)
            focusShot("01_china_bright_national", 30.0, 106.5, 3.2)
            // 选中重庆九龙坡区（已完全探索的直辖市县级单元）
            inst.runOnMainSync { state.mapController.focus(29.5165, 106.4937, 11.0) }
            SystemClock.sleep(6000)
            device.click(device.displayWidth / 2, device.displayHeight / 2)
            SystemClock.sleep(4500)
            device.takeScreenshot(File(dir, "02_china_selected_municipality_district.png"), 1.0f, 100)
            Log.i(tag, "EXPLORE_SHOT 02_china_selected_municipality_district")
            inst.runOnMainSync { state.clearAdminSelection() }
            SystemClock.sleep(800)

            // 国际一级行政区：亮色美国、法国
            focusShot("03_usa_bright_z4.2", 39.5, -98.35, 4.2)
            focusShot("04_france_bright_z6.0", 46.6, 2.4, 6.0)
            // 点击美国州要素，验证全球选区卡片
            inst.runOnMainSync { state.mapController.focus(40.7128, -74.0060, 7.6) }
            SystemClock.sleep(6500)
            device.click(device.displayWidth / 2, device.displayHeight / 2)
            SystemClock.sleep(4000)
            var selCode: String? = null
            inst.runOnMainSync { selCode = state.adminSelection?.code }
            org.junit.Assert.assertTrue("应选中全球一级行政区，实际=$selCode", selCode != null && selCode!!.startsWith("G:USA:"))
            device.takeScreenshot(File(dir, "05_usa_selected_state.png"), 1.0f, 100)
            Log.i(tag, "EXPLORE_SHOT 05_usa_selected_state code=$selCode")
            inst.runOnMainSync { state.clearAdminSelection() }
            SystemClock.sleep(800)

            inst.runOnMainSync { state.setMapStyle("dark") }
            SystemClock.sleep(3000)
            focusShot("06_usa_dark_z4.2", 39.5, -98.35, 4.2)
            focusShot("07_japan_dark_z6.6", 36.0, 138.0, 6.6)
            focusShot("08_uk_dark_z5.4", 54.0, -2.0, 5.4)
            focusShot("09_hongkong_dark_z9.2", 22.35, 114.15, 9.2)
            device.click(device.displayWidth / 2, device.displayHeight / 2)
            SystemClock.sleep(3500)
            var hkCode: String? = null
            inst.runOnMainSync { hkCode = state.adminSelection?.code }
            Log.i(tag, "EXPLORE_SHOT 09b_hongkong_selected code=$hkCode")
            if (hkCode != null && hkCode!!.startsWith("G:HKG:")) {
                device.takeScreenshot(File(dir, "10_hongkong_selected_district.png"), 1.0f, 100)
            }
            inst.runOnMainSync { state.clearAdminSelection() }
            SystemClock.sleep(800)
            focusShot("11_japan_dark_z11_tokyo", 35.68, 139.76, 11.0)

            // 统计面板：中国探索单元 + 其他国家/地区一级行政区
            inst.runOnMainSync {
                state.mapController.focus(30.0, 106.5, 3.2)
                state.sheetExpanded = true
            }
            SystemClock.sleep(4500)
            device.takeScreenshot(File(dir, "12_stats_expanded_top.png"), 1.0f, 100)
            for (i in 1..5) {
                device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4, device.displayWidth / 2, device.displayHeight / 3, 24)
                SystemClock.sleep(1200)
                device.takeScreenshot(File(dir, "13_stats_scrolled_$i.png"), 1.0f, 100)
            }
        } finally {
            scenario.close()
        }
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.1f", v)
}