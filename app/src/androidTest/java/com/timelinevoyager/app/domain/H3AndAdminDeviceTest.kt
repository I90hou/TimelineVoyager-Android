package com.timelinevoyager.app.domain

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.data.TrackPoint
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class H3AndAdminDeviceTest {
    private val tag = "TVPerf"

    @Test
    fun resolutionMappingCoversNationalToStreet() {
        assertEquals(2, H3HeatScene.resolutionForZoom(1.5))
        assertEquals(3, H3HeatScene.resolutionForZoom(2.0)) // 默认中国国家范围拟合视图
        assertEquals(3, H3HeatScene.resolutionForZoom(2.8))
        assertEquals(4, H3HeatScene.resolutionForZoom(4.4))
        assertEquals(5, H3HeatScene.resolutionForZoom(5.6))
        assertEquals(6, H3HeatScene.resolutionForZoom(6.6))
        assertEquals(7, H3HeatScene.resolutionForZoom(8.0))
        assertEquals(8, H3HeatScene.resolutionForZoom(10.0))
        assertEquals(9, H3HeatScene.resolutionForZoom(11.8))
        assertEquals(10, H3HeatScene.resolutionForZoom(13.0))
        assertEquals(11, H3HeatScene.resolutionForZoom(13.5))
        Log.i(tag, "MAP resolution=ok z1.5->2 z2.8->3 z4.4->4 z5.6->5 z6.6->6 z8.0->7 z10.0->8 z11.8->9 z13.0->10 z13.5->11")
    }

    @Test
    fun syntheticTrackPreservesPassesAndDwell() {
        val base = 1_700_000_000_000L
        val lat = 29.5165
        val lng = 106.4937
        val points = listOf(
            TrackPoint(lat, lng, base, kind = KIND_TRACK, segment = "s1"),
            TrackPoint(lat, lng, base + 10 * 60_000L, kind = KIND_TRACK, segment = "s1"),
            TrackPoint(lat, lng, base + 20 * 60_000L, kind = KIND_TRACK, segment = "s1"),
            TrackPoint(lat, lng, base + 24 * 3_600_000L, kind = KIND_TRACK, segment = "s2"),
            TrackPoint(lat, lng, base + 24 * 3_600_000L + 15 * 60_000L, kind = KIND_TRACK, segment = "s2"),
            TrackPoint(lat, lng, base + 48 * 3_600_000L, kind = KIND_PHOTO, segment = "p1")
        )
        val scene = H3HeatScene.fromPoints(points)
        val view = GeoBounds(lat - 0.002, lat + 0.002, lng - 0.002, lng + 0.002)
        for (res in 3..11) {
            val full = scene.levelForResolution(res)
            val vp = scene.levelForResolution(res, view)
            assertEquals("res$res passes full vs viewport", full.maxPasses, vp.maxPasses)
            assertEquals("res$res dwell full vs viewport", full.maxDwellMs, vp.maxDwellMs)
            assertEquals("res$res cell count", full.visitedCells, vp.visitedCells)
            assertEquals("res$res max passes = 2 track runs + 1 photo run", 3, vp.maxPasses)
            assertEquals("res$res max dwell = 20min + 15min", 35 * 60_000L, vp.maxDwellMs)
        }
        Log.i(tag, "DWELL synthetic res3..11 passes=3 dwell=35min full==viewport")
    }

    @Test
    fun viewportMatchesFullOnRealData() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val points = PointRepository(context).loadAll()
        val timed = points.filter { it.time != null }
        Log.i(tag, "DATA total=${points.size} timed=${timed.size}")
        val scene = H3HeatScene.fromPoints(points)
        val view = GeoBounds(28.8, 30.2, 105.8, 107.2) // 成渝主要数据区
        for (res in 3..11) {
            val full = scene.levelForResolution(res)
            val vp = scene.levelForResolution(res, view)
            val fullMap = parseCellProps(full.json, view, interiorOnly = true)
            val vpMap = parseCellProps(vp.json, view, interiorOnly = true)
            var compared = 0
            for ((key, value) in fullMap) {
                val other = vpMap[key]
                if (other != null) {
                    assertEquals("res$res p mismatch at $key", value.first, other.first)
                    assertEquals("res$res d mismatch at $key", value.second, other.second, 0.001)
                    compared++
                }
            }
            val missing = fullMap.keys.count { it !in vpMap }
            Log.i(tag, "CONSISTENCY res=$res fullCells=${full.visitedCells} vpCells=${vp.visitedCells} interiorCompared=$compared missing=$missing")
            assertEquals("res$res interior cells missing in viewport", 0, missing)
            assertTrue("res$res expected interior cells", compared > 0)
        }
    }

    @Test
    fun realPerformanceBenchmark() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val points = PointRepository(context).loadAll()
        val view = GeoBounds(28.8, 30.2, 105.8, 107.2)
        for (res in 3..11) {
            val scene = H3HeatScene.fromPoints(points)
            val t0 = System.nanoTime()
            val full = scene.levelForResolution(res)
            val fullMs = (System.nanoTime() - t0) / 1_000_000.0
            val t1 = System.nanoTime()
            val vp = scene.levelForResolution(res, view)
            val vpMs = (System.nanoTime() - t1) / 1_000_000.0
            val t2 = System.nanoTime()
            val cached = scene.levelForResolution(res, view)
            val cacheMs = (System.nanoTime() - t2) / 1_000_000.0
            assertTrue(cached === vp)
            Log.i(tag, "H3PERF res=$res fullMs=${fmt(fullMs)} viewportMs=${fmt(vpMs)} cacheMs=${fmt(cacheMs)} fullCells=${full.visitedCells} vpCells=${vp.visitedCells} maxPasses=${vp.maxPasses} maxDwellMs=${vp.maxDwellMs}")
        }
    }

    @Test
    fun adminBenchmarkAndCorrectness() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val t0 = System.nanoTime()
        val index = AdminRegionIndex.load(context)
        val loadMs = (System.nanoTime() - t0) / 1_000_000.0
        assertEquals(34, index.provinces.size)
        assertEquals(2853, index.totalCounties)
        val points = PointRepository(context).loadAll()
        val t1 = System.nanoTime()
        val summary = index.summarize(points)
        val sumMs = (System.nanoTime() - t1) / 1_000_000.0
        assertTrue(summary.visitedCounties > 0)
        val t2 = System.nanoTime()
        val countyJson = index.countyGeoJson(summary)
        val jsonMs = (System.nanoTime() - t2) / 1_000_000.0
        val t3 = System.nanoTime()
        val provJson = index.provinceGeoJson()
        val provMs = (System.nanoTime() - t3) / 1_000_000.0
        assertTrue(countyJson.contains("\"type\":\"FeatureCollection\""))
        assertTrue(provJson.contains("\"type\":\"FeatureCollection\""))
        val cq = index.locate(29.5165, 106.4937)
        assertNotNull(cq)
        assertEquals("重庆市", cq!!.provinceName)
        assertEquals("九龙坡区", cq.name)
        assertTrue(summary.counties.containsKey(cq.code))
        Log.i(tag, "ADMINPERF loadMs=${fmt(loadMs)} summarizeMs=${fmt(sumMs)} countyJsonMs=${fmt(jsonMs)} countyBytes=${countyJson.length} provinceJsonMs=${fmt(provMs)} provinceBytes=${provJson.length} provinces=${index.provinces.size} counties=${index.totalCounties} visitedCounties=${summary.visitedCounties} visitedProvinces=${summary.visitedProvinces} top=${summary.provinces.take(3).joinToString(";") { "${it.name}:${it.visitedCounties}/${it.totalCounties}/${it.points}" }} point=${cq.provinceName}·${cq.name}")
    }

    private fun fmt(v: Double) = String.format(java.util.Locale.US, "%.1f", v)

    private fun parseCellProps(json: String, view: GeoBounds, interiorOnly: Boolean): Map<String, Pair<Int, Double>> {
        val root = JSONObject(json)
        val arr = root.getJSONArray("features")
        val map = HashMap<String, Pair<Int, Double>>()
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            val ring = f.getJSONObject("geometry").getJSONArray("coordinates").getJSONArray(0)
            var sumLat = 0.0
            var sumLng = 0.0
            for (j in 0 until ring.length() - 1) {
                sumLng += ring.getJSONArray(j).getDouble(0)
                sumLat += ring.getJSONArray(j).getDouble(1)
            }
            val n = ring.length() - 1
            val cLat = sumLat / n
            val cLng = sumLng / n
            if (interiorOnly && (cLat < view.minLat || cLat > view.maxLat || cLng < view.minLng || cLng > view.maxLng)) continue
            val props = f.getJSONObject("properties")
            val key = String.format(java.util.Locale.US, "%.5f,%.5f", cLat, cLng)
            map[key] = props.getInt("p") to props.getDouble("d")
        }
        return map
    }
}
