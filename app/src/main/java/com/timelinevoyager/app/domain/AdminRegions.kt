// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import android.content.Context
import android.content.res.AssetManager
import android.util.JsonReader
import com.timelinevoyager.app.data.TrackPoint
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.time.Instant
import java.time.ZoneId
import java.util.zip.GZIPInputStream
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max

/** 行政区边界细节级别：按缩放级别切换，所有级别共享同一套行政区代码与拓扑。 */
enum class AdminDetailLevel(val key: String) {
    OVERVIEW("low"),
    MEDIUM("mid"),
    HIGH("high");

    companion object {
        /**
         * 缩放级别 -> 边界细节。带滞回阈值，避免在临界缩放附近来回切换造成闪烁。
         * 全国视图用概览（low），省市视图用中档（mid），县区与街道视图用高档（high）。
         */
        private const val MID_ENTER = 6.8
        private const val MID_EXIT = 6.4
        private const val HIGH_ENTER = 10.5
        private const val HIGH_EXIT = 10.1

        fun forZoom(zoom: Double, current: AdminDetailLevel?): AdminDetailLevel {
            return when (current) {
                null -> when {
                    zoom >= HIGH_ENTER -> HIGH
                    zoom >= MID_ENTER -> MEDIUM
                    else -> OVERVIEW
                }
                OVERVIEW -> when {
                    zoom >= HIGH_ENTER -> HIGH
                    zoom >= MID_ENTER -> MEDIUM
                    else -> OVERVIEW
                }
                MEDIUM -> when {
                    zoom >= HIGH_ENTER -> HIGH
                    zoom < MID_EXIT -> OVERVIEW
                    else -> MEDIUM
                }
                HIGH -> when {
                    zoom < MID_EXIT -> OVERVIEW
                    zoom < HIGH_EXIT -> MEDIUM
                    else -> HIGH
                }
            }
        }
    }
}

/** 单个行政区多边形环，ring 以 [lng, lat, lng, lat, ...] 存储。 */
data class AdminPolygon(val rings: Array<DoubleArray>, val bounds: GeoBounds)

data class AdminProvince(
    val code: String,
    val name: String,
    val type: String,
    val bounds: GeoBounds
)

data class AdminPrefecture(
    val code: String,
    val name: String,
    val provinceCode: String,
    val provinceName: String,
    val bounds: GeoBounds
)

data class AdminCounty(
    val code: String,
    val name: String,
    val provinceCode: String,
    val provinceName: String,
    val prefectureCode: String,
    val prefectureName: String,
    /** 亮色主题下该县是否作为县级要素显示（直辖市、特别行政区、省直辖县）；普通省份由地级市要素覆盖。 */
    val brightCounty: Boolean,
    val polygons: List<AdminPolygon>,
    val bounds: GeoBounds
)

data class AdminCountyVisit(
    val code: String,
    val name: String,
    val provinceName: String,
    val count: Int,
    val days: Int,
    val firstTime: Long?,
    val lastTime: Long?
)

data class AdminProvinceStat(
    val code: String,
    val name: String,
    val visitedCounties: Int,
    val totalCounties: Int,
    val points: Int
)

data class ChinaAdminSummary(
    val visitedProvinces: Int = 0,
    val visitedCounties: Int = 0,
    val totalCounties: Int = 0,
    val provinces: List<AdminProvinceStat> = emptyList(),
    val counties: Map<String, AdminCountyVisit> = emptyMap(),
    /** 地级市聚合到访统计（仅普通省份，用于亮色主题地级市要素与选区卡片）。 */
    val prefectures: Map<String, AdminCountyVisit> = emptyMap()
)

data class AdminSelection(
    val code: String,
    val name: String,
    val provinceName: String,
    val visited: Boolean,
    val count: Int,
    val days: Int,
    val firstTime: Long?,
    val lastTime: Long?,
    val state: ExplorationState = if (visited) ExplorationState.FULLY_EXPLORED else ExplorationState.NOT_EXPLORED,
    val levelLabel: String = "",
    val visitedChildren: Int = 0,
    val totalChildren: Int = 0
)

/** 香港、澳门、台湾在旧 CTAmap 县级数据中只有 1 个占位多边形；改由全球一级行政区资产提供更细层级。 */
internal fun isChinaGlobalHandledCounty(code: String): Boolean =
    code == "710000" || code == "810000" || code == "820000"

/**
 * 内置中国省/地级/县边界索引（CTAmap v2.0 2026，CC BY 4.0，WGS84）。
 *
 * 资产采用多细节级别容器：启动时只解析索引与中档（mid）县界用于落区统计；
 * 地图渲染按当前缩放级别、主题与视口按需从对应 gzip 块流式生成 GeoJSON，
 * 避免一次性解码全部高精度顶点。
 */
class AdminRegionIndex private constructor(
    private val assets: AssetManager,
    private val blocks: Map<String, BlockRef>,
    val provinces: List<AdminProvince>,
    val counties: List<AdminCounty>,
    val prefectures: List<AdminPrefecture>
) {
    private data class BlockRef(val offset: Long, val length: Int)

    private val countyByCode: Map<String, AdminCounty> = counties.associateBy { it.code }
    private val provinceByCode: Map<String, AdminProvince> = provinces.associateBy { it.code }
    private val prefectureByCode: Map<String, AdminPrefecture> = prefectures.associateBy { it.code }
    private val prefectureIndexByCode: Map<String, Int> = prefectures.withIndex().associate { it.value.code to it.index }
    private val countyTotalsByProvince: Map<String, Int> =
        counties.groupingBy { it.provinceCode }.eachCount()
    private val grid: Map<Long, IntArray> = buildGrid(counties)

    val totalCounties: Int get() = counties.size

    fun county(code: String): AdminCounty? = countyByCode[code]

    fun province(code: String): AdminProvince? = provinceByCode[code]

    fun prefecture(code: String): AdminPrefecture? = prefectureByCode[code]

    /** 根据经纬度定位县级行政区；不在中国县级边界内返回 null。 */
    fun locate(lat: Double, lng: Double): AdminCounty? {
        if (!lat.isFinite() || !lng.isFinite() || lat < -90 || lat > 90 || lng < -180 || lng > 180) return null
        val candidates = grid[cellKey(floor(lat).toInt(), floor(lng).toInt())] ?: return null
        for (idx in candidates) {
            val county = counties[idx]
            if (lat < county.bounds.minLat || lat > county.bounds.maxLat ||
                lng < county.bounds.minLng || lng > county.bounds.maxLng
            ) continue
            if (pointInCounty(county, lng, lat)) return county
        }
        return null
    }

    fun summarize(points: List<TrackPoint>, zone: ZoneId = ZoneId.systemDefault()): ChinaAdminSummary {
        class Agg(var count: Int = 0, var first: Long? = null, var last: Long? = null) {
            val days = HashSet<Long>()
        }
        val aggs = HashMap<String, Agg>()
        for (p in points) {
            val county = locate(p.lat, p.lng) ?: continue
            val agg = aggs.getOrPut(county.code) { Agg() }
            agg.count++
            val t = p.time
            if (t != null) {
                agg.days.add(Instant.ofEpochMilli(t).atZone(zone).toLocalDate().toEpochDay())
                val f = agg.first
                if (f == null || t < f) agg.first = t
                val l = agg.last
                if (l == null || t > l) agg.last = t
            }
        }
        val visits = HashMap<String, AdminCountyVisit>(aggs.size)
        val prefAggs = HashMap<String, Agg>()
        val pointsByProvince = HashMap<String, Int>()
        for ((code, agg) in aggs) {
            val county = countyByCode[code] ?: continue
            visits[code] = AdminCountyVisit(
                code = code,
                name = county.name,
                provinceName = county.provinceName,
                count = agg.count,
                days = agg.days.size,
                firstTime = agg.first,
                lastTime = agg.last
            )
            pointsByProvince[county.provinceCode] = (pointsByProvince[county.provinceCode] ?: 0) + agg.count
            if (!county.brightCounty && prefectureByCode.containsKey(county.prefectureCode)) {
                val pa = prefAggs.getOrPut(county.prefectureCode) { Agg() }
                pa.count += agg.count
                pa.days.addAll(agg.days)
                val f = pa.first
                if (f == null || (agg.first != null && agg.first!! < f)) pa.first = agg.first
                val l = pa.last
                if (l == null || (agg.last != null && agg.last!! > l)) pa.last = agg.last
            }
        }
        val prefVisits = HashMap<String, AdminCountyVisit>(prefAggs.size)
        for ((code, agg) in prefAggs) {
            val pref = prefectureByCode[code] ?: continue
            prefVisits[code] = AdminCountyVisit(
                code = code,
                name = pref.name,
                provinceName = pref.provinceName,
                count = agg.count,
                days = agg.days.size,
                firstTime = agg.first,
                lastTime = agg.last
            )
        }
        val visitedByProvince = HashMap<String, Int>()
        for (code in visits.keys) {
            val pc = countyByCode[code]?.provinceCode ?: continue
            visitedByProvince[pc] = (visitedByProvince[pc] ?: 0) + 1
        }
        val provinceStats = provinces.mapNotNull { prov ->
            val visited = visitedByProvince[prov.code] ?: 0
            if (visited == 0) null else AdminProvinceStat(
                code = prov.code,
                name = prov.name,
                visitedCounties = visited,
                totalCounties = countyTotalsByProvince[prov.code] ?: 0,
                points = pointsByProvince[prov.code] ?: 0
            )
        }.sortedWith(compareByDescending<AdminProvinceStat> { it.visitedCounties }
            .thenByDescending { it.points }
            .thenBy { it.name })
        return ChinaAdminSummary(
            visitedProvinces = provinceStats.size,
            visitedCounties = visits.size,
            totalCounties = counties.size,
            provinces = provinceStats,
            counties = visits,
            prefectures = prefVisits
        )
    }

    /**
     * 亮色显示模式下，普通省份点击到访县界时解析到其地级市要素代码；
     * 其他情况保持原代码。用于切换主题/缩放后维持选区不落到不可见要素上。
     */
    fun resolveDisplayCode(code: String?, bright: Boolean): String? {
        if (code == null) return null
        val county = countyByCode[code]
        if (county != null) {
            if (bright && isChinaGlobalHandledCounty(county.code)) return null
            if (!bright || county.brightCounty) return code
            if (prefectureByCode.containsKey(county.prefectureCode)) return county.prefectureCode
            return code
        }
        if (prefectureByCode.containsKey(code)) return code
        return if (bright) null else code
    }

    /**
     * 探索视图要素：普通省份显示地级行政区（地级市/自治州/地区/盟），直辖市/特别行政区及省直辖县显示县级；
     * 港澳台由全球一级行政区资产负责，不再显示 CTAmap 占位县。
     */
    fun isDisplayedCode(code: String, bright: Boolean): Boolean {
        if (bright) {
            if (isChinaGlobalHandledCounty(code)) return false
            val county = countyByCode[code]
            if (county != null) return county.brightCounty
            return prefectureByCode.containsKey(code)
        }
        return countyByCode.containsKey(code) || prefectureByCode.containsKey(code)
    }

    /**
     * 生成当前细节级别、显示模式与视口范围的县/地级要素 GeoJSON。
     * - bright=false：全部县级要素；
     * - bright=true：普通省份地级市要素 + 直辖市/特别行政区/省直辖县县级要素；
     * 视口外要素不写入 GeoJSON，高缩放时只上传当前城市/街区周围边界。
     */
    fun renderGeoJson(
        level: AdminDetailLevel,
        bright: Boolean,
        summary: ChinaAdminSummary,
        viewport: GeoBounds?,
        exploration: ExplorationSummary? = null,
        appendExtras: ((StringBuilder, Boolean, GeoBounds?) -> Boolean)? = null
    ): String {
        val vp = paddedViewport(viewport)
        var maxCount = 0
        if (exploration != null) {
            for (v in exploration.units.values) if (v.count > maxCount) maxCount = v.count
        } else if (bright) {
            for (v in summary.prefectures.values) if (v.count > maxCount) maxCount = v.count
            for ((code, v) in summary.counties) {
                if (countyByCode[code]?.brightCounty == true && !isChinaGlobalHandledCounty(code) && v.count > maxCount) maxCount = v.count
            }
        } else {
            for (v in summary.counties.values) if (v.count > maxCount) maxCount = v.count
        }
        val logMax = ln(1.0 + maxCount.coerceAtLeast(1))
        val sb = StringBuilder(if (level == AdminDetailLevel.HIGH) 1_600_000 else 480_000)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var first = true
        if (bright) {
            first = appendPrefFeatures(sb, level, summary, vp, logMax, first, exploration)
        }
        first = appendCountyFeatures(sb, level, bright, summary, vp, logMax, first, exploration)
        if (appendExtras != null) first = appendExtras(sb, first, vp)
        sb.append("]}")
        return sb.toString()
    }

    /** 兼容旧调用：默认生成概览级全部县界。 */
    fun countyGeoJson(summary: ChinaAdminSummary): String =
        renderGeoJson(AdminDetailLevel.OVERVIEW, false, summary, null)

    fun provinceGeoJson(level: AdminDetailLevel, viewport: GeoBounds?): String {
        val vp = paddedViewport(viewport)
        val sb = StringBuilder(if (level == AdminDetailLevel.HIGH) 260_000 else 96_000)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var first = true
        openBlockReader("geom:${level.key}:prov").use { raw ->
            JsonReader(raw).use { r ->
                r.beginArray()
                for (i in provinces.indices) {
                    val prov = provinces[i]
                    val include = vp == null || boundsIntersect(prov.bounds, vp)
                    if (include) {
                        if (!first) sb.append(',')
                        first = false
                        sb.append("{\"type\":\"Feature\",\"geometry\":{\"type\":\"MultiPolygon\",\"coordinates\":")
                        copyGeometryArray(r, sb)
                        sb.append("},\"properties\":{\"c\":\"").append(prov.code)
                        sb.append("\",\"n\":\"")
                        appendJsonEscaped(sb, prov.name)
                        sb.append("\"}}")
                    } else {
                        r.skipValue()
                    }
                }
                r.endArray()
            }
        }
        sb.append("]}")
        return sb.toString()
    }

    /** 兼容旧调用：默认生成概览级全部省界。 */
    fun provinceGeoJson(): String = provinceGeoJson(AdminDetailLevel.OVERVIEW, null)

    fun selectionGeoJson(code: String?, level: AdminDetailLevel, bright: Boolean): String? {
        if (code == null) return null
        if (bright && isChinaGlobalHandledCounty(code)) return null
        val county = countyByCode[code]
        val isCountyFeature = county != null && (!bright || (county.brightCounty && !isChinaGlobalHandledCounty(code)))
        val blockKey: String
        val targetIndex: Int
        val count: Int
        val name: String
        val provinceName: String
        val featureCode: String
        if (isCountyFeature) {
            val idx = counties.indexOfFirst { it.code == code }
            if (idx < 0) return null
            blockKey = "geom:${level.key}:county"
            targetIndex = idx
            count = counties.size
            name = county!!.name
            provinceName = county.provinceName
            featureCode = county.code
        } else {
            val pref = prefectureByCode[code] ?: return null
            blockKey = "geom:${level.key}:pref"
            targetIndex = prefectureIndexByCode[pref.code] ?: return null
            count = prefectures.size
            name = pref.name
            provinceName = pref.provinceName
            featureCode = pref.code
        }
        val sb = StringBuilder(8_192)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"geometry\":{\"type\":\"MultiPolygon\",\"coordinates\":")
        openBlockReader(blockKey).use { raw ->
            JsonReader(raw).use { r ->
                r.beginArray()
                for (i in 0 until count) {
                    if (i == targetIndex) {
                        copyGeometryArray(r, sb)
                        break
                    } else {
                        r.skipValue()
                    }
                }
            }
        }
        sb.append("},\"properties\":{\"c\":\"").append(featureCode)
        sb.append("\",\"n\":\"")
        appendJsonEscaped(sb, name)
        sb.append("\",\"p\":\"")
        appendJsonEscaped(sb, provinceName)
        sb.append("\"}}]}")
        return sb.toString()
    }

    private fun appendCountyFeatures(
        sb: StringBuilder,
        level: AdminDetailLevel,
        bright: Boolean,
        summary: ChinaAdminSummary,
        vp: GeoBounds?,
        logMax: Double,
        firstIn: Boolean,
        exploration: ExplorationSummary? = null
    ): Boolean {
        var first = firstIn
        openBlockReader("geom:${level.key}:county").use { raw ->
            JsonReader(raw).use { r ->
                r.beginArray()
                for (i in counties.indices) {
                    val county = counties[i]
                    val include = (!bright || (county.brightCounty && !isChinaGlobalHandledCounty(county.code))) &&
                        (vp == null || boundsIntersect(county.bounds, vp))
                    if (include) {
                        val visit = summary.counties[county.code]
                        val eu = exploration?.units?.get(county.code)
                        val count = eu?.count ?: visit?.count ?: 0
                        val days = eu?.days ?: visit?.days ?: 0
                        val st = when {
                            eu != null -> eu.state.ordinal
                            count > 0 -> ExplorationState.FULLY_EXPLORED.ordinal
                            else -> ExplorationState.NOT_EXPLORED.ordinal
                        }
                        val weight = if (count > 0) ln(1.0 + count) / logMax else 0.0
                        if (!first) sb.append(',')
                        first = false
                        sb.append("{\"type\":\"Feature\",\"geometry\":{\"type\":\"MultiPolygon\",\"coordinates\":")
                        copyGeometryArray(r, sb)
                        sb.append("},\"properties\":{\"c\":\"").append(county.code)
                        sb.append("\",\"n\":\"")
                        appendJsonEscaped(sb, county.name)
                        sb.append("\",\"p\":\"")
                        appendJsonEscaped(sb, county.provinceName)
                        sb.append("\",\"pc\":\"").append(county.provinceCode)
                        sb.append("\",\"cnt\":").append(count)
                        sb.append(",\"days\":").append(days)
                        sb.append(",\"st\":").append(st)
                        sb.append(",\"v\":").append(roundWeight(weight))
                        sb.append("}}")
                    } else {
                        r.skipValue()
                    }
                }
                r.endArray()
            }
        }
        return first
    }

    private fun appendPrefFeatures(
        sb: StringBuilder,
        level: AdminDetailLevel,
        summary: ChinaAdminSummary,
        vp: GeoBounds?,
        logMax: Double,
        firstIn: Boolean,
        exploration: ExplorationSummary? = null
    ): Boolean {
        var first = firstIn
        openBlockReader("geom:${level.key}:pref").use { raw ->
            JsonReader(raw).use { r ->
                r.beginArray()
                for (i in prefectures.indices) {
                    val pref = prefectures[i]
                    val include = vp == null || boundsIntersect(pref.bounds, vp)
                    if (include) {
                        val visit = summary.prefectures[pref.code]
                        val eu = exploration?.units?.get(pref.code)
                        val count = eu?.count ?: visit?.count ?: 0
                        val days = eu?.days ?: visit?.days ?: 0
                        val st = when {
                            eu != null -> eu.state.ordinal
                            count > 0 -> ExplorationState.FULLY_EXPLORED.ordinal
                            else -> ExplorationState.NOT_EXPLORED.ordinal
                        }
                        val weight = if (count > 0) ln(1.0 + count) / logMax else 0.0
                        if (!first) sb.append(',')
                        first = false
                        sb.append("{\"type\":\"Feature\",\"geometry\":{\"type\":\"MultiPolygon\",\"coordinates\":")
                        copyGeometryArray(r, sb)
                        sb.append("},\"properties\":{\"c\":\"").append(pref.code)
                        sb.append("\",\"n\":\"")
                        appendJsonEscaped(sb, pref.name)
                        sb.append("\",\"p\":\"")
                        appendJsonEscaped(sb, pref.provinceName)
                        sb.append("\",\"pc\":\"").append(pref.provinceCode)
                        sb.append("\",\"cnt\":").append(count)
                        sb.append(",\"days\":").append(days)
                        sb.append(",\"st\":").append(st)
                        sb.append(",\"v\":").append(roundWeight(weight))
                        sb.append("}}")
                    } else {
                        r.skipValue()
                    }
                }
                r.endArray()
            }
        }
        return first
    }

    private fun copyGeometryArray(reader: JsonReader, sb: StringBuilder) {
        // geometry = [polygon, ...]; polygon = [ring, ...]; ring = [[lng,lat], ...]
        reader.beginArray()
        sb.append('[')
        var firstPoly = true
        while (reader.hasNext()) {
            if (!firstPoly) sb.append(',')
            firstPoly = false
            reader.beginArray()
            sb.append('[')
            var firstRing = true
            while (reader.hasNext()) {
                if (!firstRing) sb.append(',')
                firstRing = false
                reader.beginArray()
                sb.append('[')
                var firstPoint = true
                while (reader.hasNext()) {
                    if (!firstPoint) sb.append(',')
                    firstPoint = false
                    reader.beginArray()
                    sb.append('[')
                    appendNum(sb, reader.nextDouble())
                    sb.append(',')
                    appendNum(sb, reader.nextDouble())
                    reader.endArray()
                    sb.append(']')
                }
                reader.endArray()
                sb.append(']')
            }
            reader.endArray()
            sb.append(']')
        }
        reader.endArray()
        sb.append(']')
    }

    private fun pointInCounty(county: AdminCounty, lng: Double, lat: Double): Boolean {
        for (polygon in county.polygons) {
            if (lng < polygon.bounds.minLng || lng > polygon.bounds.maxLng ||
                lat < polygon.bounds.minLat || lat > polygon.bounds.maxLat
            ) continue
            val rings = polygon.rings
            if (rings.isEmpty()) continue
            if (!pointInRing(rings[0], lng, lat)) continue
            var inHole = false
            for (i in 1 until rings.size) {
                if (pointInRing(rings[i], lng, lat)) { inHole = true; break }
            }
            if (!inHole) return true
        }
        return false
    }

    private fun pointInRing(ring: DoubleArray, lng: Double, lat: Double): Boolean {
        val n = ring.size / 2
        if (n < 3) return false
        var inside = false
        var j = n - 1
        for (i in 0 until n) {
            val xi = ring[i * 2]
            val yi = ring[i * 2 + 1]
            val xj = ring[j * 2]
            val yj = ring[j * 2 + 1]
            if (((yi > lat) != (yj > lat)) &&
                (lng < (xj - xi) * (lat - yi) / (yj - yi) + xi)
            ) inside = !inside
            j = i
        }
        return inside
    }

    private fun appendNum(sb: StringBuilder, value: Double) {
        val scaled = Math.round(value * 100000.0) / 100000.0
        sb.append(scaled)
    }

    private fun roundWeight(value: Double): Double = Math.round(value * 10000.0) / 10000.0

    private fun appendJsonEscaped(sb: StringBuilder, value: String) {
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
    }

    private fun paddedViewport(viewport: GeoBounds?): GeoBounds? {
        if (viewport == null) return null
        if (!viewport.minLat.isFinite() || !viewport.maxLat.isFinite() ||
            !viewport.minLng.isFinite() || !viewport.maxLng.isFinite()
        ) return null
        if (viewport.minLng > viewport.maxLng) return null // 跨越国际日期变更线时保守渲染全部
        val latSpan = viewport.latSpan
        val lngSpan = viewport.lngSpan
        if (latSpan > 60.0 || lngSpan > 80.0) return null
        val padLat = max(0.12, latSpan * 0.18)
        val padLng = max(0.12, lngSpan * 0.18)
        return GeoBounds(
            minLat = (viewport.minLat - padLat).coerceIn(-90.0, 90.0),
            maxLat = (viewport.maxLat + padLat).coerceIn(-90.0, 90.0),
            minLng = (viewport.minLng - padLng).coerceIn(-180.0, 180.0),
            maxLng = (viewport.maxLng + padLng).coerceIn(-180.0, 180.0)
        )
    }

    private fun boundsIntersect(a: GeoBounds, b: GeoBounds): Boolean =
        a.maxLat >= b.minLat && a.minLat <= b.maxLat && a.maxLng >= b.minLng && a.minLng <= b.maxLng

    private fun cellKey(latCell: Int, lngCell: Int): Long =
        (latCell + 90).toLong() * 360L + (lngCell + 180).toLong()

    private fun buildGrid(counties: List<AdminCounty>): Map<Long, IntArray> {
        val mutable = HashMap<Long, MutableList<Int>>(4096)
        for ((index, county) in counties.withIndex()) {
            val minLat = floor(county.bounds.minLat).toInt().coerceIn(-90, 89)
            val maxLat = floor(county.bounds.maxLat).toInt().coerceIn(-90, 89)
            val minLng = floor(county.bounds.minLng).toInt().coerceIn(-180, 179)
            val maxLng = floor(county.bounds.maxLng).toInt().coerceIn(-180, 179)
            for (latCell in minLat..maxLat) {
                for (lngCell in minLng..maxLng) {
                    mutable.getOrPut(cellKey(latCell, lngCell)) { ArrayList(8) }.add(index)
                }
            }
        }
        return mutable.mapValues { it.value.toIntArray() }
    }

    /**
     * 打开容器里指定的 gzip 块。资产在 build.gradle 中配置为 noCompress，
     * 因此可以直接 seek 到块偏移，只解压需要的细节级别。
     */
    private fun openBlockReader(key: String): Reader {
        val ref = blocks[key] ?: throw IOException("行政区资产缺少块: $key")
        val fis: InputStream = try {
            val afd = assets.openFd(ASSET_PATH)
            val s = afd.createInputStream()
            skipFully(s, ref.offset)
            s
        } catch (t: Throwable) {
            val s = assets.open(ASSET_PATH)
            skipFully(s, ref.offset)
            s
        }
        val limited = LimitedInputStream(fis, ref.length.toLong())
        return InputStreamReader(GZIPInputStream(limited, 16 * 1024), Charsets.UTF_8)
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                if (input.read() < 0) throw IOException("行政区资产偏移越界")
                remaining--
            }
        }
    }

    private class LimitedInputStream(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = super.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = super.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }

        override fun skip(n: Long): Long {
            val toSkip = minOf(n, remaining)
            val skipped = super.skip(toSkip)
            if (skipped > 0) remaining -= skipped
            return skipped
        }

        override fun available(): Int = minOf(super.available().toLong(), remaining).toInt()
    }

    private class DoubleList(initialCapacity: Int = 32) {
        private var data = DoubleArray(initialCapacity)
        var size: Int = 0
            private set

        fun add(value: Double) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }

        fun toArray(): DoubleArray = data.copyOf(size)
    }

    companion object {
        private const val ASSET_PATH = "admin/china_admin.bin"
        private val MAGIC = "TVADMIN2".toByteArray(Charsets.US_ASCII)
        private const val HEADER_VERSION = 2

        fun load(context: Context): AdminRegionIndex {
            val assets = context.applicationContext.assets
            val blocks = readHeader(assets)
            var provinces: List<AdminProvince> = emptyList()
            var countyMeta: List<CountyMeta> = emptyList()
            var prefectures: List<AdminPrefecture> = emptyList()
            openBlockReader(assets, blocks, "index").use { raw ->
                JsonReader(raw).use { r ->
                    r.beginObject()
                    while (r.hasNext()) {
                        when (r.nextName()) {
                            "provinces" -> {
                                val list = ArrayList<AdminProvince>(40)
                                r.beginArray()
                                while (r.hasNext()) {
                                    var code = ""
                                    var name = ""
                                    var type = ""
                                    var bounds: GeoBounds? = null
                                    r.beginObject()
                                    while (r.hasNext()) {
                                        when (r.nextName()) {
                                            "c" -> code = r.nextString()
                                            "n" -> name = r.nextString()
                                            "t" -> type = r.nextString()
                                            "bnd" -> bounds = readBounds(r)
                                            else -> r.skipValue()
                                        }
                                    }
                                    r.endObject()
                                    if (code.isNotBlank() && name.isNotBlank()) {
                                        list.add(AdminProvince(code, name, type, bounds ?: GeoBounds(0.0, 0.0, 0.0, 0.0)))
                                    }
                                }
                                r.endArray()
                                provinces = list
                            }
                            "counties" -> {
                                val list = ArrayList<CountyMeta>(2900)
                                r.beginArray()
                                while (r.hasNext()) {
                                    var code = ""
                                    var name = ""
                                    var province = ""
                                    var provinceCode = ""
                                    var prefCode = ""
                                    var prefName = ""
                                    var brightCounty = false
                                    var bounds: GeoBounds? = null
                                    r.beginObject()
                                    while (r.hasNext()) {
                                        when (r.nextName()) {
                                            "c" -> code = r.nextString()
                                            "n" -> name = r.nextString()
                                            "p" -> province = r.nextString()
                                            "pc" -> provinceCode = r.nextString()
                                            "g" -> prefCode = r.nextString()
                                            "gn" -> prefName = r.nextString()
                                            "b" -> brightCounty = r.nextBoolean()
                                            "bnd" -> bounds = readBounds(r)
                                            else -> r.skipValue()
                                        }
                                    }
                                    r.endObject()
                                    if (code.isNotBlank() && name.isNotBlank()) {
                                        list.add(CountyMeta(code, name, provinceCode, province, prefCode, prefName, brightCounty, bounds ?: GeoBounds(0.0, 0.0, 0.0, 0.0)))
                                    }
                                }
                                r.endArray()
                                countyMeta = list
                            }
                            "prefectures" -> {
                                val list = ArrayList<AdminPrefecture>(360)
                                r.beginArray()
                                while (r.hasNext()) {
                                    var code = ""
                                    var name = ""
                                    var province = ""
                                    var provinceCode = ""
                                    var bounds: GeoBounds? = null
                                    r.beginObject()
                                    while (r.hasNext()) {
                                        when (r.nextName()) {
                                            "c" -> code = r.nextString()
                                            "n" -> name = r.nextString()
                                            "p" -> province = r.nextString()
                                            "pc" -> provinceCode = r.nextString()
                                            "bnd" -> bounds = readBounds(r)
                                            else -> r.skipValue()
                                        }
                                    }
                                    r.endObject()
                                    if (code.isNotBlank() && name.isNotBlank()) {
                                        list.add(AdminPrefecture(code, name, provinceCode, province, bounds ?: GeoBounds(0.0, 0.0, 0.0, 0.0)))
                                    }
                                }
                                r.endArray()
                                prefectures = list
                            }
                            else -> r.skipValue()
                        }
                    }
                    r.endObject()
                }
            }
            // 只解析中档县界：用于点落区统计与边界定位，避免启动时解码高精度全量顶点。
            val midPolygons = ArrayList<List<AdminPolygon>>(countyMeta.size)
            openBlockReader(assets, blocks, "geom:mid:county").use { raw ->
                JsonReader(raw).use { r ->
                    r.beginArray()
                    for (i in countyMeta.indices) {
                        midPolygons.add(readPolygons(r))
                    }
                    r.endArray()
                }
            }
            val counties = ArrayList<AdminCounty>(countyMeta.size)
            for (i in countyMeta.indices) {
                val m = countyMeta[i]
                counties.add(AdminCounty(
                    code = m.code,
                    name = m.name,
                    provinceCode = m.provinceCode,
                    provinceName = m.provinceName,
                    prefectureCode = m.prefectureCode,
                    prefectureName = m.prefectureName,
                    brightCounty = m.brightCounty,
                    polygons = midPolygons.getOrElse(i) { emptyList() },
                    bounds = m.bounds
                ))
            }
            return AdminRegionIndex(
                assets = assets,
                blocks = blocks,
                provinces = provinces,
                counties = counties,
                prefectures = prefectures
            )
        }

        private data class CountyMeta(
            val code: String,
            val name: String,
            val provinceCode: String,
            val provinceName: String,
            val prefectureCode: String,
            val prefectureName: String,
            val brightCounty: Boolean,
            val bounds: GeoBounds
        )

        private fun readBounds(r: JsonReader): GeoBounds {
            val v = DoubleArray(4)
            r.beginArray()
            var i = 0
            while (r.hasNext() && i < 4) {
                v[i++] = r.nextDouble()
            }
            while (r.hasNext()) r.skipValue()
            r.endArray()
            // bnd = [minLng, minLat, maxLng, maxLat]
            return GeoBounds(minLat = v[1], maxLat = v[3], minLng = v[0], maxLng = v[2])
        }

        private fun readHeader(assets: AssetManager): Map<String, BlockRef> {
            assets.open(ASSET_PATH).use { raw ->
                val input = java.io.DataInputStream(java.io.BufferedInputStream(raw))
                val magic = ByteArray(MAGIC.size)
                input.readFully(magic)
                if (!magic.contentEquals(MAGIC)) throw IOException("行政区资产格式不匹配")
                val version = input.readInt()
                if (version != HEADER_VERSION) throw IOException("行政区资产版本不支持: $version")
                val count = input.readInt()
                if (count <= 0 || count > 64) throw IOException("行政区资产块数量异常: $count")
                val map = HashMap<String, BlockRef>(count * 2)
                for (i in 0 until count) {
                    val keyLen = input.readUnsignedShort()
                    val keyBytes = ByteArray(keyLen)
                    input.readFully(keyBytes)
                    val key = String(keyBytes, Charsets.UTF_8)
                    val offset = input.readInt().toLong() and 0xffffffffL
                    val length = input.readInt()
                    map[key] = BlockRef(offset, length)
                }
                return map
            }
        }

        private fun openBlockReader(assets: AssetManager, blocks: Map<String, BlockRef>, key: String): Reader {
            val ref = blocks[key] ?: throw IOException("行政区资产缺少块: $key")
            val fis: InputStream = try {
                val afd = assets.openFd(ASSET_PATH)
                val s = afd.createInputStream()
                skipFullyStatic(s, ref.offset)
                s
            } catch (t: Throwable) {
                val s = assets.open(ASSET_PATH)
                skipFullyStatic(s, ref.offset)
                s
            }
            val limited = LimitedInputStream(fis, ref.length.toLong())
            return InputStreamReader(GZIPInputStream(limited, 16 * 1024), Charsets.UTF_8)
        }

        private fun skipFullyStatic(input: InputStream, bytes: Long) {
            var remaining = bytes
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped > 0) {
                    remaining -= skipped
                } else {
                    if (input.read() < 0) throw IOException("行政区资产偏移越界")
                    remaining--
                }
            }
        }

        private fun readPolygons(reader: JsonReader): List<AdminPolygon> {
            val polygons = ArrayList<AdminPolygon>(2)
            reader.beginArray()
            while (reader.hasNext()) {
                val rings = ArrayList<DoubleArray>(2)
                reader.beginArray()
                while (reader.hasNext()) {
                    val points = DoubleList(64)
                    reader.beginArray()
                    while (reader.hasNext()) {
                        reader.beginArray()
                        points.add(reader.nextDouble())
                        points.add(reader.nextDouble())
                        reader.endArray()
                    }
                    reader.endArray()
                    if (points.size >= 6) rings.add(points.toArray())
                }
                reader.endArray()
                if (rings.isNotEmpty()) {
                    val array = rings.toTypedArray()
                    polygons.add(AdminPolygon(array, ringBounds(array)))
                }
            }
            reader.endArray()
            return polygons
        }

        private fun ringBounds(rings: Array<DoubleArray>): GeoBounds {
            var minLat = Double.MAX_VALUE
            var maxLat = -Double.MAX_VALUE
            var minLng = Double.MAX_VALUE
            var maxLng = -Double.MAX_VALUE
            for (ring in rings) {
                var i = 0
                while (i < ring.size) {
                    val lng = ring[i]
                    val lat = ring[i + 1]
                    if (lng < minLng) minLng = lng
                    if (lng > maxLng) maxLng = lng
                    if (lat < minLat) minLat = lat
                    if (lat > maxLat) maxLat = lat
                    i += 2
                }
            }
            return GeoBounds(minLat, maxLat, minLng, maxLng)
        }
    }
}