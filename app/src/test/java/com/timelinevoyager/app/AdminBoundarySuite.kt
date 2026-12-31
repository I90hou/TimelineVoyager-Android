package com.timelinevoyager.app.domain

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdminBoundarySuite {

    private fun featureCodes(json: String): Set<String> {
        val root = JSONObject(json)
        val arr = root.getJSONArray("features")
        val out = HashSet<String>(arr.length() * 2)
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            val geom = f.getJSONObject("geometry")
            assertEquals("MultiPolygon", geom.getString("type"))
            val coords = geom.getJSONArray("coordinates")
            assertTrue(coords.length() > 0)
            val ring = coords.getJSONArray(0).getJSONArray(0)
            assertTrue(ring.length() >= 4)
            assertEquals(2, ring.getJSONArray(0).length())
            out.add(f.getJSONObject("properties").getString("c"))
        }
        return out
    }

    @Test
    fun detailLevelMappingAndHysteresis() {
        assertEquals(AdminDetailLevel.OVERVIEW, AdminDetailLevel.forZoom(3.2, null))
        assertEquals(AdminDetailLevel.MEDIUM, AdminDetailLevel.forZoom(7.5, null))
        assertEquals(AdminDetailLevel.HIGH, AdminDetailLevel.forZoom(11.2, null))
        // 临界值滞回：避免缩放停在阈值附近时反复切换细节级别
        assertEquals(AdminDetailLevel.MEDIUM, AdminDetailLevel.forZoom(6.5, AdminDetailLevel.MEDIUM))
        assertEquals(AdminDetailLevel.OVERVIEW, AdminDetailLevel.forZoom(6.3, AdminDetailLevel.MEDIUM))
        assertEquals(AdminDetailLevel.HIGH, AdminDetailLevel.forZoom(10.6, AdminDetailLevel.MEDIUM))
        assertEquals(AdminDetailLevel.MEDIUM, AdminDetailLevel.forZoom(10.0, AdminDetailLevel.HIGH))
    }

    @Test
    fun loadsMultiDetailAssetAndBrightDisplayLevels() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val t0 = System.nanoTime()
        val index = AdminRegionIndex.load(context)
        val loadMs = (System.nanoTime() - t0) / 1_000_000.0
        assertEquals(34, index.provinces.size)
        assertEquals(2853, index.totalCounties)
        assertEquals(333, index.prefectures.size)
        assertEquals(120, index.counties.count { it.brightCounty })

        // 点落区仍使用中档县界
        val cq = index.locate(29.5165, 106.4937)
        assertNotNull(cq)
        assertEquals("重庆市", cq!!.provinceName)
        assertEquals("九龙坡区", cq.name)

        val points = listOf(
            TrackPoint(30.2590, 120.1300, 1_700_000_000_000L, kind = KIND_TRACK, segment = "s1"),
            TrackPoint(30.2590, 120.1300, 1_700_000_060_000L, kind = KIND_TRACK, segment = "s2"),
            TrackPoint(29.5165, 106.4937, 1_700_100_000_000L, kind = KIND_TRACK, segment = "s3")
        )
        val summary = index.summarize(points)
        assertEquals(2, summary.visitedCounties)
        // 杭州西湖区落在普通省份，亮色模式下按地级市（杭州市）聚合统计
        val hangzhou = summary.prefectures["330100"]
        assertNotNull(hangzhou)
        assertEquals(2, hangzhou!!.count)
        assertEquals(1, hangzhou.days)

        val dark = index.renderGeoJson(AdminDetailLevel.OVERVIEW, false, summary, null)
        val darkCodes = featureCodes(dark)
        assertEquals(2853, darkCodes.size)
        assertTrue("510107" in darkCodes) // 成都市武侯区，暗色按县级显示
        assertTrue(dark.contains("\"type\":\"FeatureCollection\""))

        val bright = index.renderGeoJson(AdminDetailLevel.OVERVIEW, true, summary, null)
        val brightCodes = featureCodes(bright)
        assertEquals(333 + 117, brightCodes.size) // 港澳台 3 个占位县由全球一级行政区资产提供
        assertTrue("330100" in brightCodes) // 杭州市地级市要素
        assertFalse("330106" in brightCodes) // 西湖区不再单独作为县级要素
        assertTrue("500107" in brightCodes) // 重庆市九龙坡区，直辖市保留到县级
        assertTrue(bright.contains("\"c\":\"330100\""))
        assertTrue(bright.contains("\"cnt\":2"))

        val prov = index.provinceGeoJson(AdminDetailLevel.OVERVIEW, null)
        assertEquals(34, featureCodes(prov).size)

        val selection = index.selectionGeoJson("330100", AdminDetailLevel.MEDIUM, true)
        assertNotNull(selection)
        assertEquals(setOf("330100"), featureCodes(selection!!))
        assertTrue(selection.contains("\"n\":\"杭州市\""))
        assertEquals("330100", index.resolveDisplayCode("330106", true))
        assertEquals("330106", index.resolveDisplayCode("330106", false))
        println(String.format(Locale.US, "AdminBoundarySuite loadMs=%.1f darkBytes=%d brightBytes=%d", loadMs, dark.length, bright.length))
    }

    @Test
    fun highDetailViewportFilteringOnlyLoadsVisibleRegions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val index = AdminRegionIndex.load(context)
        val summary = ChinaAdminSummary(totalCounties = index.totalCounties)
        val cityView = GeoBounds(30.10, 30.40, 120.00, 120.35)
        val t0 = System.nanoTime()
        val local = index.renderGeoJson(AdminDetailLevel.HIGH, false, summary, cityView)
        val localMs = (System.nanoTime() - t0) / 1_000_000.0
        val codes = featureCodes(local)
        assertTrue(codes.isNotEmpty())
        assertTrue("viewport 过滤后要素数量应远小于全国", codes.size < 80)
        assertFalse("viewport 内不应包含北京要素", "110101" in codes)
        assertTrue("viewport 内应包含杭州城区要素", codes.any { it.startsWith("3301") })
        println(String.format(Locale.US, "AdminBoundarySuite highViewport features=%d bytes=%d ms=%.1f", codes.size, local.length, localMs))
    }
}
