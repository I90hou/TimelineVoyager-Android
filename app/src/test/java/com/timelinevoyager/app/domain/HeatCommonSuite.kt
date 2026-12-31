package com.timelinevoyager.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeatCommonSuite {

    @Test
    fun bandBoundariesFollowV2() {
        assertEquals(HeatBand.WORLD, HeatBand.forZoom(1.0))
        assertEquals(HeatBand.WORLD, HeatBand.forZoom(4.999))
        assertEquals(HeatBand.REGION, HeatBand.forZoom(5.0))
        assertEquals(HeatBand.REGION, HeatBand.forZoom(7.999))
        assertEquals(HeatBand.CITY, HeatBand.forZoom(8.0))
        assertEquals(HeatBand.CITY, HeatBand.forZoom(10.999))
        assertEquals(HeatBand.STREET, HeatBand.forZoom(11.0))
        assertEquals(HeatBand.STREET, HeatBand.forZoom(18.0))
    }

    @Test
    fun haversineHandlesHighLatitudeAndAntimeridian() {
        val highLat = haversineMeters(80.0, 179.9999, 80.0, -179.9999)
        assertTrue("80N across dateline should be ~3.86m, was $highLat", highLat in 3.5..4.2)

        val equator = haversineMeters(0.0, 179.9999, 0.0, -179.9999)
        assertTrue("equator across dateline should be ~22.2m, was $equator", equator in 21.5..23.0)
        assertTrue(highLat < 8.0)
        assertTrue(equator > 8.0)
    }

    @Test
    fun viewportLongitudeRangeSupportsWrappingAndUnwrappedBounds() {
        assertTrue(lngInRange(-179.5, 170.0, -170.0))
        assertTrue(lngInRange(179.9, 170.0, -170.0))
        assertTrue(lngInRange(170.0, 170.0, -170.0))
        assertFalse(lngInRange(0.0, 170.0, -170.0))
        // MapLibre 展开经度形式：170..190
        assertTrue(lngInRange(-179.5, 170.0, 190.0))
        assertFalse(lngInRange(100.0, 170.0, 190.0))
        // 全球
        assertTrue(lngInRange(123.0, -200.0, 200.0))
    }

    @Test
    fun quantizeViewportPadsOutwardAndIsStableWithinBucket() {
        val vp = GeoBounds(30.0, 31.0, 104.0, 105.0)
        val q = HeatViewport.quantize(vp, HeatBand.STREET, 0.25)!!
        assertTrue("padded minLat ${q.minLat}", q.minLat <= 29.75)
        assertTrue("padded maxLat ${q.maxLat}", q.maxLat >= 31.25)
        assertTrue("padded minLng ${q.minLng}", q.minLng <= 103.75)
        assertTrue("padded maxLng ${q.maxLng}", q.maxLng >= 105.25)
        assertTrue(HeatViewport.contains(30.0, 104.0, q))
        assertTrue(HeatViewport.contains(31.0, 105.0, q))
        // 同一缓冲区内轻微移动命中同一缓存键
        val near = GeoBounds(30.001, 31.001, 104.001, 105.001)
        assertEquals(HeatViewport.key(q), HeatViewport.key(HeatViewport.quantize(near, HeatBand.STREET, 0.25)))
        // 跨出量化边界后变化
        val far = GeoBounds(31.5, 32.5, 104.0, 105.0)
        assertNotEquals(HeatViewport.key(q), HeatViewport.key(HeatViewport.quantize(far, HeatBand.STREET, 0.25)))
        // 很小视口/全球视口返回 null（全球）
        assertEquals(null, HeatViewport.quantize(null, HeatBand.WORLD, 0.25))
        assertEquals(null, HeatViewport.quantize(GeoBounds(-80.0, 80.0, -179.0, 179.0), HeatBand.WORLD, 0.25))
    }

    @Test
    fun quantizeViewportAcrossDatelineStaysContinuous() {
        val vp = GeoBounds(-5.0, 5.0, 179.0, -179.0)
        val q = HeatViewport.quantize(vp, HeatBand.CITY, 0.25)!!
        assertTrue("crossing viewport should cover 179E", HeatViewport.contains(0.0, 179.5, q))
        assertTrue("crossing viewport should cover 179W", HeatViewport.contains(0.0, -179.5, q))
        assertFalse("crossing viewport should not cover 0E", HeatViewport.contains(0.0, 0.0, q))
        assertTrue(q.maxLng > 180.0)
    }

    @Test
    fun cacheKeyIncludesSourceYearBandVersionViewportButNoTheme() {
        val bucket = GeoBounds(29.0, 31.0, 103.0, 105.0)
        val k1 = HeatCacheKey.photo(2024, 7L, HeatBand.STREET, bucket)
        assertTrue(k1.startsWith("PHOTO|"))
        assertTrue(k1.contains("year=2024"))
        assertTrue(k1.contains("band=street"))
        assertTrue(k1.contains("v=7"))
        assertTrue(k1.contains("vp=29.0000,31.0000,103.0000,105.0000"))
        assertFalse(k1.contains("bright"))
        assertFalse(k1.contains("dark"))
        assertNotEquals(k1, HeatCacheKey.photo(2025, 7L, HeatBand.STREET, bucket))
        assertNotEquals(k1, HeatCacheKey.photo(2024, 8L, HeatBand.STREET, bucket))
        assertNotEquals(k1, HeatCacheKey.photo(2024, 7L, HeatBand.CITY, bucket))
        assertNotEquals(k1, HeatCacheKey.photo(2024, 7L, HeatBand.STREET, null))
        assertNotEquals(k1, HeatCacheKey.photo(2024, 7L, HeatBand.STREET, GeoBounds(29.0, 31.0, 104.0, 106.0)))
    }

    @Test
    fun weightedGeoJsonFormatAndFilter() {
        val lat = doubleArrayOf(30.5728, 30.6, 30.7)
        val lng = doubleArrayOf(104.0668, 104.1, 104.2)
        val w = doubleArrayOf(0.083333, 1.0, 0.5)
        val (json, emitted) = HeatJson.buildWeightedGeoJson(lat, lng, w, 3) { it != 1 }
        assertEquals(2, emitted)
        assertTrue(json.contains("\"coordinates\":[104.0668000,30.5728000]"))
        assertTrue(json.contains("\"w\":0.083333"))
        assertTrue(json.contains("\"w\":0.500000"))
        assertFalse(json.contains("30.6000000"))
        val (empty, n) = HeatJson.buildWeightedGeoJson(lat, lng, w, 3) { false }
        assertEquals(0, n)
        assertEquals("{\"type\":\"FeatureCollection\",\"features\":[]}", empty)
    }

    @Test
    fun mergeDeterministicConservesWeightAndRawCount() {
        val source = ClusterArrays(
            lat = doubleArrayOf(30.0, 30.0001, 30.0002),
            lng = doubleArrayOf(104.0, 104.0, 104.0),
            weight = doubleArrayOf(12.0, 5.0, 1.0),
            rawCount = intArrayOf(20, 5, 1),
            size = 3
        )
        val merged = HeatClusterer.mergeDeterministic(source, 15.0)
        assertTrue("expected merging to reduce features", merged.size < 3)
        var w = 0.0
        var c = 0
        for (i in 0 until merged.size) {
            w += merged.weight[i]
            c += merged.rawCount[i]
        }
        assertEquals("weight must be conserved on budget merge", 18.0, w, 1e-9)
        assertEquals("raw count must be conserved on budget merge", 26, c)
    }
}