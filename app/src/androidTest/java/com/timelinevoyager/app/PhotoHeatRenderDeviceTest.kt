package com.timelinevoyager.app

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.timelinevoyager.app.data.Importers
import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.ParseOutcome
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.EARTH_RADIUS_KM
import com.timelinevoyager.app.domain.GeoBounds
import com.timelinevoyager.app.domain.HeatBand
import com.timelinevoyager.app.domain.HeatProfile
import com.timelinevoyager.app.domain.HeatViewport
import com.timelinevoyager.app.domain.PhotoHeatScene
import com.timelinevoyager.app.ui.HeatLayerPlacement
import com.timelinevoyager.app.ui.HeatStyle
import com.timelinevoyager.app.ui.PHOTO_HEAT_SOURCE_ID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class PhotoHeatRenderDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private lateinit var scenario: ActivityScenario<HeatSpikeActivity>
    private lateinit var map: MapLibreMap
    private lateinit var outDir: File
    private val metrics = StringBuilder()

    private val lat = 30.5728
    private val lng = 104.0668

    @Before
    fun setUp() {
        scenario = ActivityScenario.launch(HeatSpikeActivity::class.java)
        assertTrue("MapLibre map did not become ready", HeatSpikeActivity.mapReadyLatch.await(40, TimeUnit.SECONDS))
        map = HeatSpikeActivity.map!!
        outDir = File(ctx.filesDir, "stage3").apply { mkdirs() }
        log("=== ${inst.hashCode()} ${System.currentTimeMillis()} device=${android.os.Build.MODEL} sdk=${android.os.Build.VERSION.SDK_INT} ===")
        log("device model=${android.os.Build.MODEL} hardware=${android.os.Build.HARDWARE} qemu=${isEmulator()}")
    }

    @After
    fun tearDown() {
        log("rssKbEnd=${rssKb()}")
        File(outDir, "stage3_render_metrics.txt").appendText(metrics.toString())
        scenario.close()
    }

    private fun isEmulator(): Boolean =
        android.os.Build.HARDWARE.contains("goldfish") || android.os.Build.HARDWARE.contains("ranchu") ||
            android.os.Build.PRODUCT.contains("sdk")

    private fun log(msg: String) {
        val line = "[${SystemClock.elapsedRealtime()}] $msg"
        Log.i("PhotoHeatDevice", line)
        metrics.appendLine(line)
    }

    private fun rssKb(): Long = try {
        val parts = File("/proc/self/statm").readText().trim().split(" ")
        parts[1].toLong() * 4L
    } catch (_: Throwable) {
        0L
    }

    private fun styleJson(name: String): String =
        ctx.assets.open("styles/$name/style.json").bufferedReader().use { it.readText() }

    private fun installProductionLayer(bright: Boolean, initialJson: String): String {
        val latch = CountDownLatch(1)
        val err = AtomicReference<Throwable?>()
        var placement = ""
        inst.runOnMainSync {
            map.setStyle(Style.Builder().fromJson(styleJson(if (bright) "bright" else "dark"))) { st ->
                try {
                    st.addSource(
                        GeoJsonSource(
                            PHOTO_HEAT_SOURCE_ID, initialJson,
                            GeoJsonOptions().withTolerance(0.05f).withBuffer(64).withMaxZoom(20)
                        )
                    )
                    val layer = HeatStyle.createPhotoHeatLayer(bright)
                    placement = HeatLayerPlacement.insert(
                        st, layer,
                        listOf("tv-admin-fill-layer", "tv-discrete-layer", "tv-heat-layer", "tv-tracks-layer")
                    )
                } catch (t: Throwable) {
                    err.set(t)
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue("style load timeout", latch.await(30, TimeUnit.SECONDS))
        err.get()?.let { throw it }
        SystemClock.sleep(600)
        return placement
    }

    private fun setGeoJson(json: String): Long {
        var ms = 0L
        inst.runOnMainSync {
            val t0 = SystemClock.elapsedRealtime()
            map.style?.getSourceAs<GeoJsonSource>(PHOTO_HEAT_SOURCE_ID)?.setGeoJson(json)
            ms = SystemClock.elapsedRealtime() - t0
        }
        return ms
    }

    private fun moveTo(zoom: Double, cLat: Double = lat, cLng: Double = lng, settleMs: Long = 1800) {
        inst.runOnMainSync {
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(cLat, cLng), zoom))
        }
        SystemClock.sleep(settleMs)
    }

    private fun screenshot(name: String): Bitmap {
        val bmp = inst.uiAutomation.takeScreenshot()
        FileOutputStream(File(outDir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bmp
    }

    private fun project(cLat: Double = lat, cLng: Double = lng): Pair<Float, Float> {
        var p: Pair<Float, Float> = 0f to 0f
        inst.runOnMainSync {
            val pt = map.projection.toScreenLocation(LatLng(cLat, cLng))
            val loc = IntArray(2)
            HeatSpikeActivity.mapViewRef?.getLocationOnScreen(loc)
            p = (pt.x + loc[0]) to (pt.y + loc[1])
        }
        return p
    }

    private fun avgRgb(bmp: Bitmap, x: Int, y: Int, r: Int = 3): IntArray {
        var sr = 0; var sg = 0; var sb = 0; var n = 0
        for (dy in -r..r) for (dx in -r..r) {
            val px = x + dx; val py = y + dy
            if (px in 0 until bmp.width && py in 0 until bmp.height) {
                val c = bmp.getPixel(px, py)
                sr += Color.red(c); sg += Color.green(c); sb += Color.blue(c); n++
            }
        }
        return intArrayOf(sr / n, sg / n, sb / n)
    }

    private fun rgbDiff(a: IntArray, b: IntArray): Int =
        abs(a[0] - b[0]) + abs(a[1] - b[1]) + abs(a[2] - b[2])

    private fun isHeatPixel(c: Int): Boolean {
        val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
        val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
        return mx > 70 && (mx - mn) > 40
    }

    private fun countHeatPixels(bmp: Bitmap, cx: Int, cy: Int, radius: Int = 500, step: Int = 4): Int {
        var n = 0
        for (y in (cy - radius).coerceAtLeast(0) until (cy + radius).coerceAtMost(bmp.height) step step) {
            for (x in (cx - radius).coerceAtLeast(0) until (cx + radius).coerceAtMost(bmp.width) step step) {
                if (isHeatPixel(bmp.getPixel(x, y))) n++
            }
        }
        return n
    }

    private fun photoAt(cLat: Double = lat, cLng: Double = lng): TrackPoint =
        TrackPoint(cLat, cLng, null, kind = KIND_PHOTO)

    private fun photoListSameLocation(n: Int): List<TrackPoint> = List(n) { photoAt() }

    private fun zoomNow(): Double {
        var z = -1.0
        inst.runOnMainSync { z = map.cameraPosition?.zoom ?: -1.0 }
        return z
    }

    private fun viewportFromMap(): GeoBounds? {
        var b: GeoBounds? = null
        inst.runOnMainSync {
            val llb = map.projection?.visibleRegion?.latLngBounds
            if (llb != null && llb.latitudeNorth.isFinite() && llb.latitudeSouth.isFinite()) {
                b = GeoBounds(llb.latitudeSouth, llb.latitudeNorth, llb.longitudeWest, llb.longitudeEast)
            }
        }
        return b
    }

    @Test
    fun placementUsesFirstSymbolAndFallbackWhenNoSymbolLayer() {
        val placement = installProductionLayer(false, "{\"type\":\"FeatureCollection\",\"features\":[]}")
        var idx = -1
        var symIdx = -1
        var layerCount = 0
        inst.runOnMainSync {
            val st = map.style!!
            idx = st.layers.indexOfFirst { it.id == "tv-photo-heat-layer" }
            symIdx = st.layers.indexOfFirst { it is SymbolLayer }
            layerCount = st.layers.size
        }
        log("PLACEMENT real=$placement idx=$idx firstSymbolIdx=$symIdx layers=$layerCount")
        assertEquals(HeatLayerPlacement.BELOW_FIRST_SYMBOL, placement)
        assertTrue("photo heat layer must exist", idx >= 0)
        assertTrue("photo heat layer must be below first symbol", symIdx > idx)

        // 无 SymbolLayer 的最小样式，验证 fallbackAnchor 与 top fallback
        val minimal = """
            {"version":8,"name":"minimal-no-symbol",
             "sources":{"dot-src":{"type":"geojson","data":{"type":"FeatureCollection","features":[]}}},
             "layers":[
               {"id":"bg","type":"background","paint":{"background-color":"#101010"}},
               {"id":"app-anchor","type":"circle","source":"dot-src","paint":{"circle-radius":2,"circle-color":"#ffffff"}}
             ]}
        """.trimIndent()
        val latch = CountDownLatch(1)
        val err = AtomicReference<Throwable?>()
        var fallbackPlacement = ""
        var topPlacement = ""
        var fbIdx = -1
        var anchorIdx = -1
        var topIdx = -1
        var minimalLayers = -1
        var minimalBefore = ""
        var minimalAfter = ""
        inst.runOnMainSync {
            map.setStyle(Style.Builder().fromJson(minimal)) { st ->
                try {
                    minimalBefore = st.layers.joinToString(" | ") { "${it.id}:${it.javaClass.simpleName}" }
                    st.layers.filterIsInstance<SymbolLayer>().forEach { st.removeLayer(it.id) }
                    st.addSource(GeoJsonSource(PHOTO_HEAT_SOURCE_ID, "{\"type\":\"FeatureCollection\",\"features\":[]}"))
                    val layer = HeatStyle.createPhotoHeatLayer(false)
                    fallbackPlacement = HeatLayerPlacement.insert(st, layer, listOf("missing-anchor", "app-anchor"))
                    fbIdx = st.layers.indexOfFirst { it.id == "tv-photo-heat-layer" }
                    anchorIdx = st.layers.indexOfFirst { it.id == "app-anchor" }
                    val topLayer = HeatmapLayer("tv-photo-heat-top-test", PHOTO_HEAT_SOURCE_ID).withProperties(
                        PropertyFactory.heatmapColor(HeatStyle.photoColorExpression(false)),
                        PropertyFactory.heatmapRadius(16f),
                        PropertyFactory.heatmapWeight(Expression.get("w"))
                    )
                    topPlacement = HeatLayerPlacement.insert(st, topLayer, emptyList())
                    topIdx = st.layers.indexOfFirst { it.id == "tv-photo-heat-top-test" }
                    minimalLayers = st.layers.size
                    minimalAfter = st.layers.joinToString(" | ") { "${it.id}:${it.javaClass.simpleName}" }
                } catch (t: Throwable) {
                    err.set(t)
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue("minimal style load timeout", latch.await(30, TimeUnit.SECONDS))
        err.get()?.let { throw it }
        log("PLACEMENT fallback=$fallbackPlacement fbIdx=$fbIdx anchorIdx=$anchorIdx top=$topPlacement topIdx=$topIdx total=$minimalLayers")
        log("PLACEMENT minimalBefore=[$minimalBefore] minimalAfter=[$minimalAfter]")
        assertEquals(HeatLayerPlacement.BELOW_FALLBACK_ANCHOR, fallbackPlacement)
        assertTrue(fbIdx >= 0 && fbIdx < anchorIdx)
        assertEquals(HeatLayerPlacement.TOP_FALLBACK, topPlacement)
        assertTrue(topIdx >= 0)
    }

    @Test
    fun saturationSameLocationCountsAndSpatialDistributionDarkBright() {
        val placement = installProductionLayer(false, "{\"type\":\"FeatureCollection\",\"features\":[]}")
        assertEquals(HeatLayerPlacement.BELOW_FIRST_SYMBOL, placement)
        moveTo(13.5, settleMs = 1600)
        val center = project()
        val cx = center.first.toInt(); val cy = center.second.toInt()
        log("SAT centerScreen=($cx,$cy)")

        val darkBase = screenshot("sat_dark_base")
        val baseColor = avgRgb(darkBase, cx, cy, 3)
        log("SAT darkBase rgb=${baseColor.joinToString(",")}")

        val colors = LinkedHashMap<Int, IntArray>()
        for (n in listOf(1, 10, 100, 1000)) {
            val scene = PhotoHeatScene.build(photoListSameLocation(n), null)
            val res = scene.renderForViewport(HeatBand.STREET, null, "sat$n")
            assertEquals(1, res.featureCount)
            val bytes = res.json.length
            setGeoJson(res.json)
            SystemClock.sleep(1800)
            val bmp = screenshot("sat_dark_n$n")
            val c = avgRgb(bmp, cx, cy, 3)
            colors[n] = c
            val heatPx = countHeatPixels(bmp, cx, cy, 420, 4)
            log("SAT dark n=$n w=$bytes feature=${res.featureCount} centerRgb=${c.joinToString(",")} diffBase=${rgbDiff(c, baseColor)} heatPx=$heatPx")
            assertTrue("n=$n heat must be visible at center", rgbDiff(c, baseColor) >= 5)
            assertTrue("n=$n heat pixels should exist", heatPx > 0)
        }
        val c1 = colors[1]!!
        val c10 = colors[10]!!
        val c100 = colors[100]!!
        val c1000 = colors[1000]!!
        val d1_10 = rgbDiff(c1, c10)
        val d10_100 = rgbDiff(c10, c100)
        val d100_1000 = rgbDiff(c100, c1000)
        log("SAT progression diff(1,10)=$d1_10 diff(10,100)=$d10_100 diff(100,1000)=$d100_1000")
        assertTrue("1 vs 10 photos should differ visibly, was $d1_10", d1_10 >= 25)
        assertTrue("10 vs 100 photos should still differ (no premature clamp), was $d10_100", d10_100 >= 20)
        assertTrue("100 vs 1000 identical under soft cap, was $d100_1000", d100_1000 <= 15)

        // 空间分布：3x3 网格每点 1 张 + 中心点 6 张，验证多点叠加与局部热斑
        val latStep = Math.toDegrees(300.0 / (EARTH_RADIUS_KM * 1000.0))
        val lngStep = 300.0 / (EARTH_RADIUS_KM * 1000.0 * Math.PI / 180.0)
        val spatial = ArrayList<TrackPoint>()
        val gridPoints = ArrayList<Pair<Double, Double>>()
        for (dy in -1..1) for (dx in -1..1) {
            val pLat = lat + dy * latStep
            val pLng = lng + dx * lngStep
            gridPoints.add(pLat to pLng)
            val count = if (dx == 0 && dy == 0) 6 else 1
            repeat(count) { spatial.add(photoAt(pLat, pLng)) }
        }
        val spatialScene = PhotoHeatScene.build(spatial, null)
        val spatialRes = spatialScene.renderForViewport(HeatBand.STREET, null, "spatial")
        setGeoJson(spatialRes.json)
        SystemClock.sleep(2000)
        val spatialShot = screenshot("sat_spatial_dark")
        var visiblePoints = 0
        for ((pLat, pLng) in gridPoints) {
            val p = project(pLat, pLng)
            val px = p.first.toInt(); val py = p.second.toInt()
            val c = avgRgb(spatialShot, px, py, 2)
            val b = avgRgb(darkBase, px, py, 2)
            val d = rgbDiff(c, b)
            if (d > 5) visiblePoints++
            log("SAT spatial lat=$pLat lng=$pLng screen=($px,$py) rgb=${c.joinToString(",")} diff=$d")
        }
        log("SAT spatial visible=$visiblePoints/${gridPoints.size} features=${spatialRes.featureCount} raw=${spatialRes.stats.rawCount}")
        assertTrue("at least 8/9 spatial grid hotspots visibly rendered, got $visiblePoints", visiblePoints >= 8)

        // 浅色主题：使用同一生产样式工厂重新创建图层，验证颜色对比与热斑存在
        val brightPlacement = installProductionLayer(true, "{\"type\":\"FeatureCollection\",\"features\":[]}")
        assertEquals(HeatLayerPlacement.BELOW_FIRST_SYMBOL, brightPlacement)
        SystemClock.sleep(1200)
        moveTo(13.5, settleMs = 2200)
        val brightCenter = project()
        val bx = brightCenter.first.toInt(); val by = brightCenter.second.toInt()
        val brightBase = screenshot("sat_bright_base")
        val brightBaseColor = avgRgb(brightBase, bx, by, 3)
        val dark100Scene = PhotoHeatScene.build(photoListSameLocation(100), null)
        val brightJson = dark100Scene.renderForViewport(HeatBand.STREET, null, "satBright100").json
        setGeoJson(brightJson)
        SystemClock.sleep(2200)
        val bright100 = screenshot("sat_bright_n100")
        val bc = avgRgb(bright100, bx, by, 3)
        log("SAT bright n=100 base=${brightBaseColor.joinToString(",")} center=${bc.joinToString(",")} diff=${rgbDiff(bc, brightBaseColor)}")
        assertTrue("bright theme heat should be visible", rgbDiff(bc, brightBaseColor) > 20)
    }

    private fun hueBucket(c: Int): String {
        val hsv = FloatArray(3)
        Color.colorToHSV(c, hsv)
        val h = hsv[0]
        val s = hsv[1]
        val v = hsv[2]
        if (s < 0.18f || v < 0.18f) return "gray"
        return when {
            h < 20f || h >= 345f -> "red"
            h < 45f -> "orange"
            h < 70f -> "yellow"
            h < 165f -> "green"
            h < 260f -> "blue"
            else -> "purple"
        }
    }

    private data class LowZoomColorStats(val heatPx: Int, val buckets: Map<String, Int>, val redFraction: Double, val distinct: Int)

    private fun analyzeLowZoom(base: Bitmap, heat: Bitmap): LowZoomColorStats {
        val counts = LinkedHashMap<String, Int>()
        var total = 0
        var red = 0
        val w = minOf(base.width, heat.width)
        val h = minOf(base.height, heat.height)
        for (y in 0 until h step 2) {
            for (x in 0 until w step 2) {
                val b = base.getPixel(x, y)
                val c = heat.getPixel(x, y)
                val br = Color.red(b); val bg = Color.green(b); val bb = Color.blue(b)
                val cr = Color.red(c); val cg = Color.green(c); val cb = Color.blue(c)
                val d = abs(cr - br) + abs(cg - bg) + abs(cb - bb)
                if (d < 14) continue
                val bucket = hueBucket(c)
                if (bucket == "gray") continue
                counts[bucket] = (counts[bucket] ?: 0) + 1
                total++
                if (bucket == "red") red++
            }
        }
        val distinct = counts.count { it.value >= maxOf(10, total / 200) }
        return LowZoomColorStats(total, counts, if (total > 0) red.toDouble() / total else 0.0, distinct)
    }

    @Test
    fun lowZoomRealBackupHasColorLayering() {
        val backup = File(ctx.getExternalFilesDir(null), "tv_backup.json")
        assertTrue("backup missing at ${backup.absolutePath}", backup.isFile)
        val outcome = FileInputStream(backup).use { Importers.parseBackupStream(it) }
        assertTrue("backup parse failed: $outcome", outcome is ParseOutcome.Success)
        val points = (outcome as ParseOutcome.Success).file.points
        val scene = PhotoHeatScene.build(points, null)
        assertEquals(2451, scene.rawCount)
        val placement = installProductionLayer(false, "{\"type\":\"FeatureCollection\",\"features\":[]}")
        assertEquals(HeatLayerPlacement.BELOW_FIRST_SYMBOL, placement)

        // 国家级默认取景与省级取景：黑底/底图相同相机下先拍无热力基线，再拍热力渲染
        val views = listOf(
            Triple("lowzoom_nat_z3.2", 3.2, 30.0 to 106.5),
            Triple("lowzoom_nat_z4.5", 4.5, 32.0 to 108.0),
            Triple("lowzoom_prov_z6.8", 6.8, 30.57 to 104.07)
        )
        for ((name, z, center) in views) {
            setGeoJson("{\"type\":\"FeatureCollection\",\"features\":[]}")
            moveTo(z, center.first, center.second, settleMs = 2200)
            val base = screenshot("${name}_base")
            val vp = viewportFromMap()
            val band = HeatBand.forZoom(z)
            val res = scene.renderForViewport(band, vp, name)
            setGeoJson(res.json)
            SystemClock.sleep(1800)
            val heat = screenshot(name)
            val st = analyzeLowZoom(base, heat)
            val bucketText = st.buckets.entries.sortedByDescending { it.value }
                .joinToString(",") { "${it.key}=${it.value}" }
            log(
                "LOWZOOM $name zoom=$z band=${band.key} effAggM=${res.effectiveAggM} clusters=${res.clusterTotal} " +
                    "features=${res.featureCount} raw=${res.stats.rawCount} heatPx=${st.heatPx} " +
                    "distinct=${st.distinct} redFrac=${String.format(java.util.Locale.US, "%.3f", st.redFraction)} " +
                    "buckets=[$bucketText]"
            )
            assertTrue("$name must render heat pixels", st.heatPx > 200)
            assertTrue("$name must not be dominated by red, redFrac=${st.redFraction}", st.redFraction < 0.35)
            assertTrue("$name must show at least 3 distinct color buckets, got ${st.distinct} [$bucketText]", st.distinct >= 3)
        }

        // 连续缩放：WORLD 档 3.2→4.8 与 REGION 档 5.2→7.8 相机动画中途逐帧检查热力颜色分布
        for ((from, to) in listOf(3.2 to 4.8, 5.2 to 7.8)) {
            setGeoJson("{\"type\":\"FeatureCollection\",\"features\":[]}")
            moveTo(from, 31.0, 105.0, settleMs = 1000)
            val res = scene.renderForViewport(HeatBand.forZoom(from), viewportFromMap(), "anim-$from")
            setGeoJson(res.json)
            SystemClock.sleep(1200)
            val t0 = SystemClock.elapsedRealtime()
            inst.runOnMainSync {
                map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(31.0, 105.0), to), 1800)
            }
            for ((i, targetMs) in listOf(200L, 600L, 1100L, 1600L).withIndex()) {
                val wait = targetMs - (SystemClock.elapsedRealtime() - t0)
                if (wait > 0) SystemClock.sleep(wait)
                val zNow = zoomNow()
                val bmp = screenshot("lowzoom_anim_${from}_${to}_f${i + 1}")
                val st = screenColorStats(bmp)
                val text = st.buckets.entries.sortedByDescending { it.value }.joinToString(",") { "${it.key}=${it.value}" }
                log(
                    "LOWZOOM_ANIM ${from}->${to} frame=${i + 1} zoom=${String.format(java.util.Locale.US, "%.3f", zNow)} " +
                        "heatPx=${st.heatPx} distinct=${st.distinct} redFrac=${String.format(java.util.Locale.US, "%.3f", st.redFraction)} buckets=[$text]"
                )
                assertTrue("anim $from->$to frame ${i + 1} must render heat", st.heatPx > 150)
                assertTrue("anim $from->$to frame ${i + 1} must show layered colors", st.distinct >= 2)
                assertTrue("anim $from->$to frame ${i + 1} redFrac must stay bounded", st.redFraction < 0.55)
            }
            SystemClock.sleep(500)
        }

        // 浅色主题低缩放：同样需要颜色分层，不能整片红色
        val brightPlacement = installProductionLayer(true, "{\"type\":\"FeatureCollection\",\"features\":[]}")
        assertEquals(HeatLayerPlacement.BELOW_FIRST_SYMBOL, brightPlacement)
        for ((name, z, center) in listOf(
            Triple("lowzoom_bright_nat_z4.5", 4.5, 32.0 to 108.0),
            Triple("lowzoom_bright_prov_z6.8", 6.8, 30.57 to 104.07)
        )) {
            setGeoJson("{\"type\":\"FeatureCollection\",\"features\":[]}")
            moveTo(z, center.first, center.second, settleMs = 2200)
            val base = screenshot("${name}_base")
            val res = scene.renderForViewport(HeatBand.forZoom(z), viewportFromMap(), name)
            setGeoJson(res.json)
            SystemClock.sleep(1800)
            val heat = screenshot(name)
            val st = analyzeLowZoom(base, heat)
            val text = st.buckets.entries.sortedByDescending { it.value }.joinToString(",") { "${it.key}=${it.value}" }
            log(
                "LOWZOOM $name zoom=$z band=${HeatBand.forZoom(z).key} heatPx=${st.heatPx} " +
                    "distinct=${st.distinct} redFrac=${String.format(java.util.Locale.US, "%.3f", st.redFraction)} buckets=[$text]"
            )
            assertTrue("$name must render heat pixels", st.heatPx > 200)
            assertTrue("$name must not be dominated by red, redFrac=${st.redFraction}", st.redFraction < 0.35)
            assertTrue("$name must show at least 3 distinct color buckets, got ${st.distinct}", st.distinct >= 3)
        }
    }

    private fun rgbBucket(r: Int, g: Int, b: Int): String {
        val hsv = FloatArray(3)
        Color.colorToHSV(Color.rgb(r, g, b), hsv)
        if (hsv[1] < 0.18f || hsv[2] < 0.18f) return "gray"
        val h = hsv[0]
        return when {
            h < 20f || h >= 345f -> "red"
            h < 45f -> "orange"
            h < 70f -> "yellow"
            h < 165f -> "green"
            h < 260f -> "blue"
            else -> "purple"
        }
    }

    /** 仅依据屏幕高饱和发光像素统计（用于动画中途帧，无法同时取同机位底图对照）。 */
    private fun screenColorStats(bmp: Bitmap): LowZoomColorStats {
        val counts = LinkedHashMap<String, Int>()
        var total = 0
        var red = 0
        for (y in 0 until bmp.height step 4) {
            for (x in 0 until bmp.width step 4) {
                val c = bmp.getPixel(x, y)
                val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
                val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
                if (mx <= 95 || mx - mn <= 45) continue
                val bucket = rgbBucket(r, g, b)
                if (bucket == "gray") continue
                counts[bucket] = (counts[bucket] ?: 0) + 1
                total++
                if (bucket == "red") red++
            }
        }
        val distinct = counts.count { it.value >= maxOf(8, total / 200) }
        return LowZoomColorStats(total, counts, if (total > 0) red.toDouble() / total else 0.0, distinct)
    }

    /** 在热斑中心附近选取与底图差异最大的像素，避免城市文字图层遮挡中心采样。 */
    private fun maxHeatSample(base: Bitmap, heat: Bitmap, x: Int, y: Int, radius: Int = 22): Triple<IntArray, IntArray, Int> {
        var bestDiff = -1
        var bestC = intArrayOf(0, 0, 0)
        var bestB = intArrayOf(0, 0, 0)
        for (dy in -radius..radius step 2) for (dx in -radius..radius step 2) {
            val px = x + dx; val py = y + dy
            if (px < 0 || py < 0 || px >= heat.width || py >= heat.height) continue
            val c = intArrayOf(Color.red(heat.getPixel(px, py)), Color.green(heat.getPixel(px, py)), Color.blue(heat.getPixel(px, py)))
            val b = intArrayOf(Color.red(base.getPixel(px, py)), Color.green(base.getPixel(px, py)), Color.blue(base.getPixel(px, py)))
            val d = rgbDiff(c, b)
            if (d > bestDiff) { bestDiff = d; bestC = c; bestB = b }
        }
        return Triple(bestC, bestB, bestDiff)
    }

    private data class LadderSpot(val lat: Double, val lng: Double, val n: Int)

    private fun renderLadder(
        tag: String, band: HeatBand, zoom: Double, cLat: Double, cLng: Double,
        spots: List<LadderSpot>, profile: HeatProfile = HeatProfile.DEFAULT
    ) {
        val pts = ArrayList<TrackPoint>()
        var totalRaw = 0
        for (sp in spots) { totalRaw += sp.n; repeat(sp.n) { pts.add(photoAt(sp.lat, sp.lng)) } }
        val scene = PhotoHeatScene.build(pts, null, profile = profile)
        assertEquals(totalRaw, scene.rawCount)
        assertEquals(spots.size, scene.clusterCount(band))
        val placement = installProductionLayer(false, "{\"type\":\"FeatureCollection\",\"features\":[]}")
        assertEquals(HeatLayerPlacement.BELOW_FIRST_SYMBOL, placement)
        moveTo(zoom, cLat, cLng, settleMs = 1200)
        val base = screenshot("${tag}_base")
        val vp = viewportFromMap()
        val res = scene.renderForViewport(band, vp, tag)
        assertEquals("$tag feature count", spots.size, res.featureCount)
        assertEquals("$tag raw count", totalRaw, res.stats.rawCount)
        // 原始数量与聚合权重分离：每个簇 weight = min(n, softCap)，再次渲染不改原始数据
        val clusters = scene.clustersSnapshot(band)
        assertEquals(totalRaw, clusters.sumOf { it.rawCount })
        assertEquals(spots.sumOf { minOf(it.n, profile.photoSoftCap).toDouble() }, clusters.sumOf { it.weight }, 1e-9)
        for (sp in spots) {
            val c = clusters.first { kotlin.math.abs(it.lat - sp.lat) < 1e-6 && kotlin.math.abs(it.lng - sp.lng) < 1e-6 }
            assertEquals("$tag centroid lat n=${sp.n}", sp.lat, c.lat, 1e-6)
            assertEquals("$tag centroid lng n=${sp.n}", sp.lng, c.lng, 1e-6)
            assertEquals("$tag cluster raw n=${sp.n}", sp.n, c.rawCount)
            assertEquals("$tag cluster weight n=${sp.n}", minOf(sp.n, profile.photoSoftCap).toDouble(), c.weight, 1e-9)
        }
        setGeoJson(res.json)
        SystemClock.sleep(1800)
        val heat = screenshot(tag)
        val results = ArrayList<String>()
        for (sp in spots) {
            val p = project(sp.lat, sp.lng)
            val (c, b, d) = maxHeatSample(base, heat, p.first.toInt(), p.second.toInt())
            val bucket = rgbBucket(c[0], c[1], c[2])
            results.add("n=${sp.n}:$bucket:rgb=${c[0]},${c[1]},${c[2]}:diff=$d")
            log("LOWZOOM_LADDER $tag band=${band.key} zoom=$zoom n=${sp.n} bucket=$bucket rgb=${c[0]},${c[1]},${c[2]} diff=$d")
        }
        // 用参数间比较做断言（单独函数返回结果用于断言）
        ladderResults = results
    }

    private var ladderResults: List<String> = emptyList()

    @Test
    fun lowZoomSameLocationCountLadderAvoidsPrematureSaturation() {
            // 国家级（WORLD）：1/10/100/1000 张同地点照片分散在非标签密集区域
            val worldSpots = listOf(
                LadderSpot(33.0, 97.0, 1),
                LadderSpot(36.5, 101.0, 10),
                LadderSpot(29.5, 108.5, 100),
                LadderSpot(25.5, 114.5, 1000)
            )
            renderLadder("lowzoom_ladder_world_z3.2", HeatBand.WORLD, 3.2, 31.0, 106.0, worldSpots)
            val w = ladderResults.map { it.split(":") } // [n=..., bucket, rgb=..., diff=...]
            val wBuckets = w.map { it[1] }
            val wDiffs = w.map { it[3].removePrefix("diff=").toInt() }
            log("LOWZOOM_LADDER summary world buckets=$wBuckets diffs=$wDiffs")
            assertTrue("world n=10 hotspot must be visible, diffs=$wDiffs", wDiffs[1] >= 10)
            assertTrue("world n=100 hotspot must be visible, diffs=$wDiffs", wDiffs[2] >= 10)
            assertTrue("world n=1000 hotspot must be visible, diffs=$wDiffs", wDiffs[3] >= 10)
            assertTrue("world typical hotspots 10/100/1000 must not saturate red: $wBuckets", wBuckets.drop(1).none { it == "red" })
            assertTrue("world n=10 and soft-capped n=100 must differ in rendered intensity: $wDiffs", wDiffs[2] > wDiffs[1])
            // n=100 与 n=1000 超过软上限 12，显示权重相同；在同一档位下渲染结果应一致（按桶/强度比较）
            assertEquals("world soft-capped 100 and 1000 must render same bucket", wBuckets[2], wBuckets[3])

            // 省级（REGION）：典型 100 张热点应为绿/黄层级而非红色饱和；10 张与 100 张色阶不同
            val regionSpots = listOf(
                LadderSpot(30.0, 103.4, 1),
                LadderSpot(30.6, 104.0, 10),
                LadderSpot(31.2, 104.6, 100),
                LadderSpot(30.3, 105.2, 1000)
            )
            renderLadder("lowzoom_ladder_region_z6.8", HeatBand.REGION, 6.8, 30.6, 104.3, regionSpots)
            val r = ladderResults.map { it.split(":") }
            val rBuckets = r.map { it[1] }
            val rDiffs = r.map { it[3].removePrefix("diff=").toInt() }
            log("LOWZOOM_LADDER summary region buckets=$rBuckets diffs=$rDiffs")
            assertTrue("region n=10 hotspot must be visible, diffs=$rDiffs", rDiffs[1] >= 30)
            assertTrue("region n=100 hotspot must be visible, diffs=$rDiffs", rDiffs[2] >= 30)
            assertTrue("region 10/100/1000 hotspots must not be red: $rBuckets", rBuckets.drop(1).none { it == "red" })
            assertTrue("region n=10 (${r[1][1]}) and n=100 (${r[2][1]}) must show different hue layers", r[1][1] != r[2][1])
        assertTrue("region n=100 and n=1000 exceed soft cap so share display intensity", rDiffs[2] == rDiffs[3] || rBuckets[2] == rBuckets[3])
    }

    @Test
    fun continuousZoomAndBandBoundaryScreenshots() {
        val placement = installProductionLayer(false, "{\"type\":\"FeatureCollection\",\"features\":[]}")
        assertEquals(HeatLayerPlacement.BELOW_FIRST_SYMBOL, placement)
        val latStep = Math.toDegrees(60.0 / (EARTH_RADIUS_KM * 1000.0))
        val lngStep = 60.0 / (EARTH_RADIUS_KM * 1000.0 * Math.PI / 180.0)
        val pts = ArrayList<TrackPoint>()
        for (dy in -2..2) for (dx in -2..2) {
            val pLat = lat + dy * latStep
            val pLng = lng + dx * lngStep
            val count = 1 + ((dx + 2) + (dy + 2)) % 6
            repeat(count) { pts.add(photoAt(pLat, pLng)) }
        }
        val scene = PhotoHeatScene.build(pts, null)
        val raw = scene.rawCount

        val zooms = listOf(4.9, 5.0, 7.9, 8.0, 10.9, 11.0, 13.5)
        for (z in zooms) {
            moveTo(z, settleMs = 1500)
            val vp = viewportFromMap()
            val band = HeatBand.forZoom(z)
            val bucket = HeatViewport.quantize(vp, band, HeatProfile.DEFAULT.viewportPadRatio)
            val key = "z$z"
            val res = scene.renderForViewport(band, vp, key)
            setGeoJson(res.json)
            SystemClock.sleep(1500)
            val bmp = screenshot("cont_z$z")
            val p = project()
            val heatPx = countHeatPixels(bmp, p.first.toInt(), p.second.toInt(), 520, 4)
            log(
                "CONT zoom=$z band=${band.key} effAggM=${res.effectiveAggM} clusters=${res.clusterTotal} " +
                    "features=${res.featureCount} raw=${res.stats.rawCount} viewportRaw=${res.stats.rawCount} bucket=${HeatViewport.key(bucket)} heatPx=$heatPx"
            )
            assertEquals("zoom $z stats raw must stay $raw", raw, res.stats.rawCount)
            assertTrue("zoom $z features must be >0", res.featureCount > 0)
            assertTrue("zoom $z heat must render", heatPx > 0)
        }

        // 同一 STREET 档位内 11.0 → 13.0 连续相机动画，动画中途帧验证半径连续插值且无闪烁/空白
        moveTo(11.0, settleMs = 1500)
        val vp = viewportFromMap()
        val res = scene.renderForViewport(HeatBand.STREET, vp, "animStart")
        setGeoJson(res.json)
        SystemClock.sleep(1400)
        val t0 = SystemClock.elapsedRealtime()
        inst.runOnMainSync {
            map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(lat, lng), 13.0), 1000)
        }
        val frameTimes = listOf(120L, 320L, 560L, 900L)
        for ((i, targetMs) in frameTimes.withIndex()) {
            val wait = targetMs - (SystemClock.elapsedRealtime() - t0)
            if (wait > 0) SystemClock.sleep(wait)
            val elapsed = SystemClock.elapsedRealtime() - t0
            val zoom = zoomNow()
            val bmp = screenshot("cont_anim_frame${i + 1}")
            val p = project()
            val heatPx = countHeatPixels(bmp, p.first.toInt(), p.second.toInt(), 500, 4)
            log("CONT anim frame=${i + 1} elapsedMs=$elapsed zoom=${String.format(java.util.Locale.US, "%.3f", zoom)} heatPx=$heatPx")
            assertTrue("anim frame ${i + 1} must still render heat", heatPx > 0)
        }
        SystemClock.sleep(900)
        val finalBmp = screenshot("cont_anim_final")
        val fp = project()
        val finalHeat = countHeatPixels(finalBmp, fp.first.toInt(), fp.second.toInt(), 500, 4)
        val finalZoom = zoomNow()
        log("CONT anim final zoom=${String.format(java.util.Locale.US, "%.3f", finalZoom)} heatPx=$finalHeat")
        assertTrue("final zoom frame heat must render", finalHeat > 0)
        assertEquals(13.0, finalZoom, 0.1)
    }

    @Test
    fun performanceAggregated5k20k50k() {
        val placement = installProductionLayer(false, "{\"type\":\"FeatureCollection\",\"features\":[]}")
        assertEquals(HeatLayerPlacement.BELOW_FIRST_SYMBOL, placement)
        moveTo(11.5, settleMs = 1200)

        for (n in listOf(5_000, 20_000, 50_000)) {
            System.gc()
            SystemClock.sleep(600)
            val rss0 = rssKb()
            val tList0 = SystemClock.elapsedRealtime()
            val points = makeGrid(n)
            val listMs = SystemClock.elapsedRealtime() - tList0
            val rssList = rssKb()

            val tScene0 = SystemClock.elapsedRealtime()
            val scene = PhotoHeatScene.build(points, null)
            val sceneMs = SystemClock.elapsedRealtime() - tScene0
            val rssScene = rssKb()

            val tRender0 = SystemClock.elapsedRealtime()
            val band = HeatBand.STREET
            val res = scene.renderForViewport(band, null, "perf$n")
            val renderMs = SystemClock.elapsedRealtime() - tRender0
            val features = res.clusterTotal
            val emitted = res.featureCount
            val effectiveAggM = res.effectiveAggM
            assertEquals(n, res.stats.rawCount)
            assertTrue("n=$n must aggregate to <=20k features, got $features", features <= 20_000)
            assertTrue("n=$n features must not be empty", features > 0)
            assertTrue("n=$n json must stay bounded, got ${res.json.length}", res.json.length < 2_500_000)

            val rssBeforeSet = rssKb()
            val setMs = setGeoJson(res.json)
            SystemClock.sleep(2500)
            val bmp = screenshot("perf_${n / 1000}k")
            val rssAfter = rssKb()
            val p = project()
            val heatPx = countHeatPixels(bmp, p.first.toInt(), p.second.toInt(), 520, 4)
            val peak = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
            log(
                "PERF n=$n features=$features emitted=$emitted effAggM=$effectiveAggM " +
                    "listMs=$listMs sceneMs=$sceneMs renderMs=$renderMs jsonBytes=${res.json.length} " +
                    "setGeoJsonMs=$setMs rss0=${rss0}KB rssList=${rssList}KB rssScene=${rssScene}KB rssBeforeSet=${rssBeforeSet}KB rssAfter=${rssAfter}KB " +
                    "rssDeltaVs0=${rssAfter - rss0}KB javaHeapBytes=$peak heatPx=$heatPx"
            )
            assertTrue("n=$n heat must render after setGeoJson", heatPx > 0)
        }
    }

    private fun makeGrid(n: Int): List<TrackPoint> {
        val cols = 100
        val rows = n / cols
        val latStep = Math.toDegrees(10.0 / (EARTH_RADIUS_KM * 1000.0))
        val lngStep = 10.0 / (EARTH_RADIUS_KM * 1000.0 * Math.PI / 180.0)
        val list = ArrayList<TrackPoint>(n)
        val lat0 = lat - rows / 2.0 * latStep
        val lng0 = lng - cols / 2.0 * lngStep
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                list.add(photoAt(lat0 + r * latStep, lng0 + c * lngStep))
            }
        }
        return list
    }
}