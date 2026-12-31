package com.timelinevoyager.app.ui

import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.timelinevoyager.app.MainActivity
import com.timelinevoyager.app.debugState
import com.timelinevoyager.app.domain.AdminDetailLevel
import com.timelinevoyager.app.domain.AdminRegionIndex
import com.timelinevoyager.app.domain.GeoBounds
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import android.os.SystemClock

/**
 * 行政区几何修复的实机（模拟器）截图与性能采集。
 * 通过 instrumentation 直接调用真实 MainActivity 中的 MapController 相机与行政区渲染，
 * 不修改生产代码、不引入测试专用 UI。
 */
@RunWith(AndroidJUnit4::class)
class AdminCaptureTest {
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
    fun captureAdminScalesAndPerformance() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(inst)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitReady(debugState!!)
            val state = debugState!!
            val dir = File(inst.targetContext.getExternalFilesDir(null), "admin_shots").apply {
                mkdirs()
                listFiles()?.forEach { it.delete() }
            }
            inst.runOnMainSync {
                state.sheetExpanded = false
                if (state.heatOn) state.toggleHeat()
                if (!state.adminOn) state.toggleAdmin()
            }
            SystemClock.sleep(3000)

            fun shot(name: String, lat: Double, lng: Double, zoom: Double, staleLevel: Boolean = false) {
                inst.runOnMainSync {
                    state.mapController.focus(lat, lng, zoom)
                }
                SystemClock.sleep(if (staleLevel) 7500 else 5000)
                val f = File(dir, "$name.png")
                device.takeScreenshot(f, 1.0f, 100)
                val curZoom = state.mapController.currentZoom()
                Log.i(tag, "ADMIN_SHOT $name lat=$lat lng=$lng zoom=${String.format(Locale.US, "%.2f", curZoom)}")
            }

            // 亮色：普通省份按地级市显示；直辖市/特别行政区按县级显示
            inst.runOnMainSync { state.setMapStyle("bright") }
            SystemClock.sleep(2500)
            shot("bright_01_national_z3.2", 30.0, 106.5, 3.2)
            shot("bright_02_province_z7.0", 30.3, 120.2, 7.0, true)
            shot("bright_03_prefecture_z8.2", 30.25, 120.15, 8.2, true)
            shot("bright_04_municipality_z8.0", 29.56, 106.55, 8.0, true)
            shot("bright_05_urban_district_z11.0", 29.55, 106.51, 11.0, true)
            shot("bright_06_street_z12.5", 29.5165, 106.4937, 12.5, true)
            shot("bright_07_coastal_z8.8", 30.0, 122.2, 8.8, true)
            shot("bright_08_mountain_z9.0", 31.95, 108.66, 9.0, true)

            // 暗色：全国仍按县级显示；多尺度验证高精度几何
            inst.runOnMainSync { state.setMapStyle("dark") }
            SystemClock.sleep(2500)
            shot("dark_01_national_z3.2", 30.0, 106.5, 3.2)
            shot("dark_02_province_z7.0", 30.3, 120.2, 7.0, true)
            shot("dark_03_prefecture_z8.2", 30.25, 120.15, 8.2, true)
            shot("dark_04_urban_county_z10.0", 30.26, 120.13, 10.0, true)
            shot("dark_05_urban_county_z11.0", 30.26, 120.13, 11.0, true)
            shot("dark_06_street_z12.5", 29.5165, 106.4937, 12.5, true)
            shot("dark_07_coastal_z9.0", 30.0, 122.2, 9.0, true)
            shot("dark_08_mountain_z9.0", 30.05, 101.96, 9.0, true)
            shot("dark_09_adjacent_counties_z11.0", 29.5165, 106.4937, 11.0, true)
        } finally {
            scenario.close()
        }
    }

    @Test
    fun measureAdminRenderPerformance() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sb = StringBuilder()
        fun line(s: String) {
            sb.append(s).append('\n')
            Log.i(tag, "ADMINPERF2 $s")
        }
        val t0 = System.nanoTime()
        val index = AdminRegionIndex.load(context)
        val loadMs = (System.nanoTime() - t0) / 1_000_000.0
        val pts = com.timelinevoyager.app.data.PointRepository(context).loadAll()
        val t1 = System.nanoTime()
        val summary = index.summarize(pts)
        val sumMs = (System.nanoTime() - t1) / 1_000_000.0
        line("loadMs=${fmt(loadMs)} summarizeMs=${fmt(sumMs)} points=${pts.size} visitedCounties=${summary.visitedCounties} visitedProvinces=${summary.visitedProvinces}")

        // 仅测试真实交互会出现的 (级别, 视口) 组合：全国视口只用概览 low；中/高档只加载当前视口。
        val cases = listOf(
            Triple("national", null, listOf(AdminDetailLevel.OVERVIEW)),
            Triple("zhejiang", GeoBounds(27.0, 32.0, 118.0, 123.0), listOf(AdminDetailLevel.OVERVIEW, AdminDetailLevel.MEDIUM)),
            Triple("hangzhou", GeoBounds(29.8, 30.6, 119.6, 120.8), listOf(AdminDetailLevel.MEDIUM, AdminDetailLevel.HIGH)),
            Triple("chongqing_urban", GeoBounds(29.3, 29.8, 106.2, 106.8), listOf(AdminDetailLevel.MEDIUM, AdminDetailLevel.HIGH))
        )
        for ((case, vp, levels) in cases) {
            for (bright in listOf(true, false)) {
                for (level in levels) {
                    val ta = System.nanoTime()
                    val cj = index.renderGeoJson(level, bright, summary, vp)
                    val ca = (System.nanoTime() - ta) / 1_000_000.0
                    val tb = System.nanoTime()
                    val pj = index.provinceGeoJson(level, vp)
                    val pb = (System.nanoTime() - tb) / 1_000_000.0
                    val features = cj.split("\"type\":\"Feature\"").size - 1
                    line("render case=$case bright=$bright level=${level.key} countyMs=${fmt(ca)} countyBytes=${cj.length} features=$features provinceMs=${fmt(pb)} provinceBytes=${pj.length}")
                }
            }
        }
        // 选择几何（单个行政区流式读取）耗时
        val tc = System.nanoTime()
        val sel1 = index.selectionGeoJson("330106", AdminDetailLevel.HIGH, false)
        val tcMs = (System.nanoTime() - tc) / 1_000_000.0
        val td = System.nanoTime()
        val sel2 = index.selectionGeoJson("500107", AdminDetailLevel.MEDIUM, true)
        val tdMs = (System.nanoTime() - td) / 1_000_000.0
        line("selection 330106_high=${fmt(tcMs)}ms bytes=${(sel1?.length ?: 0)} | 500107_mid=${fmt(tdMs)}ms bytes=${(sel2?.length ?: 0)}")
        val out = File(context.getExternalFilesDir(null), "admin_perf.txt")
        out.writeText(sb.toString())
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.1f", v)
}