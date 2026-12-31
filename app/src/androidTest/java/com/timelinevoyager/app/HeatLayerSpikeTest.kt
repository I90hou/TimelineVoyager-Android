// SPDX-License-Identifier: GPL-3.0-only
// Spike-only instrumentation test: validates MapLibre 11.13.5 HeatmapLayer capabilities.
package com.timelinevoyager.app

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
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
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class HeatLayerSpikeTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private lateinit var scenario: ActivityScenario<HeatSpikeActivity>
    private lateinit var map: MapLibreMap
    private lateinit var outDir: File
    private val metrics = StringBuilder()

    private val centerLat = 30.5728
    private val centerLng = 104.0668

    @Before
    fun setUp() {
        scenario = ActivityScenario.launch(HeatSpikeActivity::class.java)
        assertTrue("MapLibre map did not become ready", HeatSpikeActivity.mapReadyLatch.await(40, TimeUnit.SECONDS))
        map = HeatSpikeActivity.map!!
        outDir = File(ctx.filesDir, "spike").apply { mkdirs() }
        log("device=${android.os.Build.MODEL} sdk=${android.os.Build.VERSION.SDK_INT} density=${ctx.resources.displayMetrics.density}")
    }

    @After
    fun tearDown() {
        metrics.appendLine("rssKbEnd=${rssKb()}")
        File(outDir, "metrics.txt").writeText(metrics.toString())
        scenario.close()
    }

    private fun log(msg: String) {
        val line = "[${SystemClock.elapsedRealtime()}] $msg"
        Log.i("HeatSpike", line)
        metrics.appendLine(line)
    }

    private fun rssKb(): Long {
        return try {
            val parts = File("/proc/self/statm").readText().trim().split(" ")
            parts[1].toLong() * 4L // pages * 4KB
        } catch (_: Throwable) {
            0L
        }
    }

    private fun styleJson(name: String): String =
        ctx.assets.open("styles/$name/style.json").bufferedReader().use { it.readText() }

    private fun densityColor(bright: Boolean): Expression {
        val stops: List<Triple<Double, IntArray, Double>> = if (bright) listOf(
            Triple(0.00, intArrayOf(0, 0, 0), 0.0),
            Triple(0.08, intArrayOf(92, 48, 158), 0.22),
            Triple(0.18, intArrayOf(92, 58, 185), 0.52),
            Triple(0.30, intArrayOf(50, 86, 205), 0.62),
            Triple(0.42, intArrayOf(0, 132, 190), 0.68),
            Triple(0.52, intArrayOf(0, 150, 110), 0.72),
            Triple(0.62, intArrayOf(52, 150, 55), 0.78),
            Triple(0.72, intArrayOf(204, 160, 0), 0.84),
            Triple(0.84, intArrayOf(225, 105, 20), 0.90),
            Triple(0.93, intArrayOf(205, 40, 35), 0.94),
            Triple(1.00, intArrayOf(180, 20, 40), 0.96)
        ) else listOf(
            Triple(0.00, intArrayOf(0, 0, 0), 0.0),
            Triple(0.08, intArrayOf(106, 62, 200), 0.12),
            Triple(0.18, intArrayOf(110, 72, 225), 0.45),
            Triple(0.30, intArrayOf(76, 110, 235), 0.60),
            Triple(0.42, intArrayOf(38, 165, 225), 0.68),
            Triple(0.52, intArrayOf(45, 195, 150), 0.74),
            Triple(0.62, intArrayOf(90, 205, 95), 0.80),
            Triple(0.72, intArrayOf(240, 210, 60), 0.86),
            Triple(0.84, intArrayOf(250, 145, 50), 0.90),
            Triple(0.93, intArrayOf(235, 65, 55), 0.94),
            Triple(1.00, intArrayOf(230, 40, 60), 0.96)
        )
        val stopsExpr = stops.map { (d, c, a) ->
            Expression.stop(d, Expression.rgba(c[0], c[1], c[2], a))
        }.toTypedArray()
        return Expression.interpolate(Expression.linear(), Expression.heatmapDensity(), *stopsExpr)
    }

    private fun radiusExpr(): Expression = Expression.interpolate(
        Expression.linear(), Expression.zoom(),
        Expression.stop(1.0, 36f),
        Expression.stop(3.2, 32f),
        Expression.stop(6.0, 26f),
        Expression.stop(9.0, 20f),
        Expression.stop(11.0, 16f),
        Expression.stop(13.5, 11f),
        Expression.stop(16.0, 8f)
    )

    private fun installLayer(st: Style, bright: Boolean, initialJson: String): HeatmapLayer {
        st.addSource(
            GeoJsonSource(
                SRC, initialJson,
                GeoJsonOptions().withTolerance(0.05f).withBuffer(64).withMaxZoom(20)
            )
        )
        val layer = HeatmapLayer(LAYER, SRC).withProperties(
            PropertyFactory.heatmapColor(densityColor(bright)),
            PropertyFactory.heatmapRadius(radiusExpr()),
            PropertyFactory.heatmapWeight(Expression.get("w")),
            PropertyFactory.heatmapIntensity(1.0f),
            PropertyFactory.heatmapOpacity(if (bright) 0.78f else 0.82f)
        )
        val firstSymbol = st.layers.firstOrNull { it is SymbolLayer }
        assertNotNull("style has no symbol layer", firstSymbol)
        st.addLayerBelow(layer, firstSymbol!!.id)
        val heatIdx = st.layers.indexOfFirst { it.id == LAYER }
        val symIdx = st.layers.indexOfFirst { it is SymbolLayer }
        log("installLayer sourceCount=${st.sources.size} totalLayers=${st.layers.size} heatIdx=$heatIdx firstSymbol=${firstSymbol.id} symIdx=$symIdx")
        return layer
    }

    private fun loadStyleAndInstall(name: String, initialJson: String) {
        val bright = name == "bright"
        val latch = CountDownLatch(1)
        val err = AtomicReference<Throwable?>()
        val json = styleJson(name)
        inst.runOnMainSync {
            map.setStyle(Style.Builder().fromJson(json)) { st ->
                try {
                    installLayer(st, bright, initialJson)
                } catch (t: Throwable) {
                    err.set(t)
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue("style load timeout for $name", latch.await(30, TimeUnit.SECONDS))
        err.get()?.let { throw it }
    }

    private fun updateData(json: String): Long {
        var ms = 0L
        inst.runOnMainSync {
            val t0 = SystemClock.elapsedRealtime()
            map.style?.getSourceAs<GeoJsonSource>(SRC)?.setGeoJson(json)
            ms = SystemClock.elapsedRealtime() - t0
        }
        return ms
    }

    private fun moveTo(zoom: Double, lat: Double = centerLat, lng: Double = centerLng, settleMs: Long = 2200) {
        inst.runOnMainSync {
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(lat, lng), zoom))
        }
        SystemClock.sleep(settleMs)
    }

    private fun screenshot(name: String): Bitmap {
        val bmp = inst.uiAutomation.takeScreenshot()
        FileOutputStream(File(outDir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bmp
    }

    private fun project(lat: Double = centerLat, lng: Double = centerLng): Pair<Float, Float> {
        var p: Pair<Float, Float> = 0f to 0f
        inst.runOnMainSync {
            val pt = map.projection.toScreenLocation(LatLng(lat, lng))
            val loc = IntArray(2)
            HeatSpikeActivity.mapViewRef?.getLocationOnScreen(loc)
            p = (pt.x + loc[0]) to (pt.y + loc[1])
        }
        return p
    }

    private fun avgRgb(bmp: Bitmap, x: Int, y: Int, r: Int = 4): IntArray {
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

    private fun isHeatPixel(c: Int): Boolean {
        val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
        val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
        return mx > 70 && (mx - mn) > 40
    }

    private fun heatWidth(bmp: Bitmap, cx: Int, cy: Int, maxRadius: Int = 450): Int {
        if (!isHeatPixel(bmp.getPixel(cx, cy))) return 0
        var l = cx; var r = cx
        while (l > 0 && cx - l < maxRadius && isHeatPixel(bmp.getPixel(l - 1, cy))) l--
        while (r < bmp.width - 1 && r - cx < maxRadius && isHeatPixel(bmp.getPixel(r + 1, cy))) r++
        return r - l + 1
    }

    private fun diffPixels(a: Bitmap, b: Bitmap, cx: Int, cy: Int, radius: Int = 120): Int {
        var n = 0
        for (y in (cy - radius).coerceAtLeast(0) until (cy + radius).coerceAtMost(minOf(a.height, b.height))) {
            for (x in (cx - radius).coerceAtLeast(0) until (cx + radius).coerceAtMost(minOf(a.width, b.width))) {
                val c1 = a.getPixel(x, y); val c2 = b.getPixel(x, y)
                val d = kotlin.math.abs(Color.red(c1) - Color.red(c2)) +
                    kotlin.math.abs(Color.green(c1) - Color.green(c2)) +
                    kotlin.math.abs(Color.blue(c1) - Color.blue(c2))
                if (d > 30) n++
            }
        }
        return n
    }


    private fun diffWidth(base: Bitmap, heat: Bitmap, cx: Int, cy: Int, maxRadius: Int = 480, threshold: Int = 25): Int {
        var minX = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var count = 0
        val y0 = (cy - maxRadius).coerceAtLeast(0)
        val y1 = (cy + maxRadius).coerceAtMost(minOf(base.height, heat.height) - 1)
        val x0 = (cx - maxRadius).coerceAtLeast(0)
        val x1 = (cx + maxRadius).coerceAtMost(minOf(base.width, heat.width) - 1)
        for (y in y0..y1) for (x in x0..x1) {
            val c1 = base.getPixel(x, y); val c2 = heat.getPixel(x, y)
            val d = kotlin.math.abs(Color.red(c1) - Color.red(c2)) +
                kotlin.math.abs(Color.green(c1) - Color.green(c2)) +
                kotlin.math.abs(Color.blue(c1) - Color.blue(c2))
            if (d > threshold) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                count++
            }
        }
        return if (count == 0) 0 else maxX - minX + 1
    }

    private fun pointJson(lat: Double, lng: Double, w: Double): String =
        "{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[" +
            String.format(Locale.US, "%.6f,%.6f", lng, lat) +
            "]},\"properties\":{\"w\":" + String.format(Locale.US, "%.4f", w) + "}}"

    private fun clusterJson(count: Int, weight: Double, lat: Double = centerLat, lng: Double = centerLng, jitter: Double = 0.004, seed: Long = 1L): String {
        val rnd = Random(seed)
        val sb = StringBuilder(count * 100 + 80)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        for (i in 0 until count) {
            if (i > 0) sb.append(',')
            val la = lat + (rnd.nextDouble() - 0.5) * jitter
            val ln = lng + (rnd.nextDouble() - 0.5) * jitter
            sb.append(pointJson(la, ln, weight))
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun multiClusterJson(count: Int, seed: Long = 7L): String {
        val rnd = Random(seed)
        val centers = listOf(
            30.5728 to 104.0668,
            30.62 to 104.10,
            30.52 to 104.02,
            29.56 to 106.55,
            39.90 to 116.40
        )
        val sb = StringBuilder(count * 100 + 80)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        for (i in 0 until count) {
            if (i > 0) sb.append(',')
            val c = centers[rnd.nextInt(centers.size)]
            val la = c.first + (rnd.nextDouble() - 0.5) * 0.05
            val ln = c.second + (rnd.nextDouble() - 0.5) * 0.05
            val w = 0.2 + rnd.nextDouble() * 2.0
            sb.append(pointJson(la, ln, w))
        }
        sb.append("]}")
        return sb.toString()
    }

    @Test
    fun spikeAll() {
        val empty = "{\"type\":\"FeatureCollection\",\"features\":[]}"

        // ---- S1: weight expression ["get","w"] ----
        val dataW1 = clusterJson(200, 1.0)
        val dataW0 = clusterJson(200, 0.0)
        val dataW005 = clusterJson(200, 0.05)
        var st = loadStyleAndInstall("dark", dataW1)
        moveTo(11.5)
        val shotW1 = screenshot("s1_w1")
        val p = project()
        val rgbW1 = avgRgb(shotW1, p.first.toInt(), p.second.toInt())
        log("S1 w=1 center=${rgbW1.toList()}")

        updateData(dataW0)
        SystemClock.sleep(1800)
        val shotW0 = screenshot("s1_w0")
        val rgbW0 = avgRgb(shotW0, p.first.toInt(), p.second.toInt())
        val diffW = diffPixels(shotW1, shotW0, p.first.toInt(), p.second.toInt())
        log("S1 w=0 center=${rgbW0.toList()} diffPixels=$diffW")
        assertTrue("weight expression seems not applied: w1=$rgbW1 w0=$rgbW0 diff=$diffW", diffW > 500)

        updateData(dataW005)
        SystemClock.sleep(1800)
        val shotW005 = screenshot("s1_w005")
        val rgbW005 = avgRgb(shotW005, p.first.toInt(), p.second.toInt())
        log("S1 w=0.05 center=${rgbW005.toList()}")

        // ---- S2: zoom radius interpolation ----
        val dataS2 = clusterJson(100, 1.0, jitter = 0.0002)
        updateData(dataS2)
        SystemClock.sleep(1500)
        val zooms = listOf(3.2, 6.0, 11.0, 13.5)
        val widths = ArrayList<Pair<Double, Int>>()
        val emptyData = "{\"type\":\"FeatureCollection\",\"features\":[]}"
        for (z in zooms) {
            moveTo(z)
            updateData(emptyData)
            SystemClock.sleep(900)
            val baseBmp = screenshot("s2_z${z}_base")
            updateData(dataS2)
            SystemClock.sleep(1100)
            val bmp = screenshot("s2_z${z}_heat")
            val pt = project()
            val cx = pt.first.toInt(); val cy = pt.second.toInt()
            val w = diffWidth(baseBmp, bmp, cx, cy)
            widths.add(z to w)
            log("S2 zoom=$z heatWidthPx=$w center=${avgRgb(bmp, cx, cy).toList()} baseCenter=${avgRgb(baseBmp, cx, cy).toList()}")
        }
        assertTrue("heat not visible at any zoom: $widths", widths.all { it.second > 0 })
        val w32 = widths.first { it.first == 3.2 }.second
        val w135 = widths.first { it.first == 13.5 }.second
        log("S2 width z3.2=$w32 z13.5=$w135 all=$widths")
        assertTrue("radius should shrink monotonically with zoom: $widths", widths.zipWithNext().all { it.first.second >= it.second.second })
        assertTrue("radius should shrink meaningfully z3.2=$w32 z13.5=$w135", w32 > w135 * 1.5)

        // ---- S3: layer order below first symbol ----
        moveTo(11.0)
        var idxHeat = -1
        var idxSymbol = -1
        var totalLayers = 0
        inst.runOnMainSync {
            val styleNow = map.style!!
            totalLayers = styleNow.layers.size
            idxHeat = styleNow.layers.indexOfFirst { it.id == LAYER }
            idxSymbol = styleNow.layers.indexOfFirst { it is SymbolLayer }
        }
        log("S3 indexHeat=$idxHeat indexFirstSymbol=$idxSymbol totalLayers=$totalLayers")
        assertTrue("heat layer must be below first symbol: heat=$idxHeat symbol=$idxSymbol", idxHeat in 0 until idxSymbol)
        screenshot("s3_layer_order")

        // ---- S4: dark/bright theme reload with cached data ----
        val cached = dataW1
        val darkShot = screenshot("s4_dark")
        val sPt = project()
        val sx = (sPt.first.toInt() - 400).coerceAtLeast(50)
        val sy = (sPt.second.toInt() - 450).coerceAtLeast(300)
        val darkCorner = avgRgb(darkShot, sx, sy, 4)
        loadStyleAndInstall("bright", cached)
        moveTo(11.5, settleMs = 2400)
        val brightShot = screenshot("s4_bright")
        val brightCorner = avgRgb(brightShot, sx, sy, 4)
        val pt2 = project()
        val brightCenter = avgRgb(brightShot, pt2.first.toInt(), pt2.second.toInt())
        log("S4 darkCorner=${darkCorner.toList()} brightCorner=${brightCorner.toList()} brightCenter=${brightCenter.toList()}")
        assertTrue("bright background should differ from dark", kotlin.math.abs(darkCorner[0] - brightCorner[0]) + kotlin.math.abs(darkCorner[2] - brightCorner[2]) > 80)
        assertTrue("bright heat center should be heat-like: ${brightCenter.toList()}", isHeatPixel(Color.rgb(brightCenter[0], brightCenter[1], brightCenter[2])))
        var brightOrderOk = false
        inst.runOnMainSync {
            val ls = map.style!!.layers
            brightOrderOk = ls.indexOfFirst { it.id == LAYER } in 0 until ls.indexOfFirst { it is SymbolLayer }
        }
        assertTrue("bright style layer order ok", brightOrderOk)

        // ---- S5: source update loop + theme reload loop stability ----
        val rssStart = rssKb()
        var styleSwap = 0
        for (i in 0 until 30) {
            updateData(if (i % 2 == 0) cached else empty)
            if (i % 5 == 0) {
                inst.runOnMainSync {
                    map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(centerLat + 0.001 * (i % 3), centerLng), 11.0 + (i % 4) * 0.5))
                }
            }
            SystemClock.sleep(120)
        }
        updateData(cached)
        SystemClock.sleep(1000)
        var rssMid = rssKb()
        log("S5 sourceToggle30 ok rssStartKb=$rssStart rssMidKb=$rssMid")
        val latch = CountDownLatch(1)
        val errRef = AtomicReference<Throwable?>()
        for (i in 0 until 10) {
            val name = if (i % 2 == 0) "dark" else "bright"
            val bright = name == "bright"
            val latchI = CountDownLatch(1)
            val json = styleJson(name)
            inst.runOnMainSync {
                map.setStyle(Style.Builder().fromJson(json)) { s ->
                    try {
                        installLayer(s, bright, cached)
                        styleSwap++
                    } catch (t: Throwable) {
                        errRef.set(t)
                    } finally {
                        latchI.countDown()
                    }
                }
            }
            assertTrue("theme reload timeout at $i", latchI.await(30, TimeUnit.SECONDS))
            errRef.get()?.let { throw it }
            SystemClock.sleep(600)
        }
        latch.countDown()
        val rssAfterReloads = rssKb()
        val afterLoop = screenshot("s5_after_loops")
        val pt3 = project()
        val afterRgb = avgRgb(afterLoop, pt3.first.toInt(), pt3.second.toInt())
        log("S5 themeReload10 styleSwap=$styleSwap rssAfterReloadsKb=$rssAfterReloads center=${afterRgb.toList()}")
        assertTrue("style swap count should be 10", styleSwap == 10)
        assertTrue("heat should render after loops", isHeatPixel(Color.rgb(afterRgb[0], afterRgb[1], afterRgb[2])))

        // ---- S6: performance baseline 5k / 20k / 50k features ----
        loadStyleAndInstall("dark", empty)
        moveTo(11.5, settleMs = 1500)
        for (n in listOf(5000, 20000, 50000)) {
            val tGen0 = SystemClock.elapsedRealtime()
            val json = multiClusterJson(n)
            val genMs = SystemClock.elapsedRealtime() - tGen0
            val rssBefore = rssKb()
            val callMs = updateData(json)
            // wait until any heat appears at center
            var elapsed = callMs
            val t0 = SystemClock.elapsedRealtime()
            var visible = false
            while (!visible && SystemClock.elapsedRealtime() - t0 < 20000) {
                SystemClock.sleep(180)
                val bmp = inst.uiAutomation.takeScreenshot()
                val pt = project()
                val c = avgRgb(bmp, pt.first.toInt(), pt.second.toInt(), 2)
                visible = isHeatPixel(Color.rgb(c[0], c[1], c[2]))
            }
            elapsed = SystemClock.elapsedRealtime() - t0
            val rssAfter = rssKb()
            log("S6 features=$n genJsonMs=$genMs setGeoJsonCallMs=$callMs visible=$visible renderWaitMs=$elapsed rssBeforeKb=$rssBefore rssAfterKb=$rssAfter")
            assertTrue("large dataset $n failed to render within 20s", visible)
        }

        // ---- S7: final screenshot + done ----
        screenshot("s7_final")
        log("SPIKE_ALL_DONE")
    }


    private fun loadStyleRaw(name: String, block: (Style) -> Unit): Style {
        val latch = CountDownLatch(1)
        val err = AtomicReference<Throwable?>()
        val json = styleJson(name)
        inst.runOnMainSync {
            map.setStyle(Style.Builder().fromJson(json)) { st ->
                try {
                    block(st)
                } catch (t: Throwable) {
                    err.set(t)
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue("style load timeout for $name", latch.await(30, TimeUnit.SECONDS))
        err.get()?.let { throw it }
        return map.style!!
    }

    @Test
    fun diagnoseLayer() {
        val data = clusterJson(50, 1.0, jitter = 0.0005)
        val opts = GeoJsonOptions().withTolerance(0.05f).withBuffer(64).withMaxZoom(20)

        fun logCenter(tag: String) {
            val bmp = screenshot("diag_$tag")
            val p = project()
            val c = avgRgb(bmp, p.first.toInt(), p.second.toInt())
            val w = heatWidth(bmp, p.first.toInt(), p.second.toInt())
            log("DIAG $tag center=${c.toList()} width=$w")
        }

        log("DIAG stage0 circle install")
        loadStyleRaw("dark") { st ->
            st.addSource(GeoJsonSource(SRC, data, opts))
            val c = CircleLayer("spike-circle", SRC).withProperties(
                PropertyFactory.circleRadius(18f),
                PropertyFactory.circleColor("#3b82f6")
            )
            st.addLayerBelow(c, st.layers.first { it is SymbolLayer }.id)
        }
        moveTo(11.5, settleMs = 3000)
        logCenter("circle")

        log("DIAG stage1 default heat install")
        loadStyleRaw("dark") { st ->
            st.addSource(GeoJsonSource(SRC, data, opts))
            val l = HeatmapLayer(LAYER, SRC)
            st.addLayerBelow(l, st.layers.first { it is SymbolLayer }.id)
        }
        moveTo(11.5, settleMs = 3000)
        logCenter("default_heat")

        log("DIAG stage2 fixed radius install")
        loadStyleRaw("dark") { st ->
            st.addSource(GeoJsonSource(SRC, data, opts))
            val l = HeatmapLayer(LAYER, SRC).withProperties(PropertyFactory.heatmapRadius(16f))
            st.addLayerBelow(l, st.layers.first { it is SymbolLayer }.id)
        }
        moveTo(11.5, settleMs = 3000)
        logCenter("fixed_radius")

        log("DIAG stage3 fixed radius+color install")
        loadStyleRaw("dark") { st ->
            st.addSource(GeoJsonSource(SRC, data, opts))
            val l = HeatmapLayer(LAYER, SRC).withProperties(
                PropertyFactory.heatmapRadius(16f),
                PropertyFactory.heatmapColor(densityColor(false))
            )
            st.addLayerBelow(l, st.layers.first { it is SymbolLayer }.id)
        }
        moveTo(11.5, settleMs = 3000)
        logCenter("radius_color")

        log("DIAG stage4 fixed radius+weight install")
        loadStyleRaw("dark") { st ->
            st.addSource(GeoJsonSource(SRC, data, opts))
            val l = HeatmapLayer(LAYER, SRC).withProperties(
                PropertyFactory.heatmapRadius(16f),
                PropertyFactory.heatmapWeight(Expression.get("w"))
            )
            st.addLayerBelow(l, st.layers.first { it is SymbolLayer }.id)
        }
        moveTo(11.5, settleMs = 3000)
        logCenter("radius_weight")

        log("DIAG stage5 radius zoom expr standalone install")
        loadStyleRaw("dark") { st ->
            st.addSource(GeoJsonSource(SRC, data, opts))
            val l = HeatmapLayer(LAYER, SRC).withProperties(PropertyFactory.heatmapRadius(radiusExpr()))
            st.addLayerBelow(l, st.layers.first { it is SymbolLayer }.id)
        }
        moveTo(11.5, settleMs = 3000)
        logCenter("radius_zoom_expr")

        log("DIAG stage6 full with fixed radius install")
        loadStyleRaw("dark") { st ->
            st.addSource(GeoJsonSource(SRC, data, opts))
            val l = HeatmapLayer(LAYER, SRC).withProperties(
                PropertyFactory.heatmapColor(densityColor(false)),
                PropertyFactory.heatmapRadius(16f),
                PropertyFactory.heatmapWeight(Expression.get("w")),
                PropertyFactory.heatmapIntensity(1.0f),
                PropertyFactory.heatmapOpacity(0.82f)
            )
            st.addLayerBelow(l, st.layers.first { it is SymbolLayer }.id)
        }
        moveTo(11.5, settleMs = 3000)
        logCenter("full_fixed_radius")
        log("DIAG_DONE")
    }


    @Test
    fun diagnoseMinimal() {
        val data = clusterJson(50, 1.0, jitter = 0.0005)
        val json = """
        {"version":8,"name":"minimal-heat","sources":{"spike-src":{"type":"geojson","data":$data}},
         "layers":[{"id":"bg","type":"background","paint":{"background-color":"#16161e"}},
         {"id":"spike-heat","type":"heatmap","source":"spike-src","paint":{"heatmap-radius":16,"heatmap-weight":["get","w"]}}]}
        """.trimIndent()
        val latch = CountDownLatch(1)
        val err = AtomicReference<Throwable?>()
        log("MIN stage1 minimal style inline heatmap install")
        inst.runOnMainSync {
            map.setStyle(Style.Builder().fromJson(json)) { st ->
                err.set(null)
                latch.countDown()
            }
        }
        assertTrue(latch.await(20, TimeUnit.SECONDS))
        moveTo(11.5, settleMs = 2500)
        screenshot("min_inline")
        val p = project()
        val bmp = screenshot("min_inline2")
        val c = avgRgb(bmp, p.first.toInt(), p.second.toInt())
        log("MIN inline_heat center=${c.toList()} width=${heatWidth(bmp, p.first.toInt(), p.second.toInt())}")

        log("MIN stage2 dynamic addLayer after settled")
        loadStyleRaw("dark") { st ->
            st.addSource(GeoJsonSource(SRC, data, GeoJsonOptions().withTolerance(0.05f).withBuffer(64).withMaxZoom(20)))
        }
        moveTo(11.5, settleMs = 2500)
        inst.runOnMainSync {
            map.style?.addLayer(HeatmapLayer(LAYER, SRC).withProperties(
                PropertyFactory.heatmapRadius(16f),
                PropertyFactory.heatmapWeight(Expression.get("w"))
            ))
        }
        SystemClock.sleep(2500)
        val bmp2 = screenshot("min_top_add")
        val p2 = project()
        val c2 = avgRgb(bmp2, p2.first.toInt(), p2.second.toInt())
        log("MIN top_add center=${c2.toList()} width=${heatWidth(bmp2, p2.first.toInt(), p2.second.toInt())}")
        log("MIN_DONE")
    }

    companion object {
        private const val SRC = "spike-src"
        private const val LAYER = "spike-heat"
    }
}