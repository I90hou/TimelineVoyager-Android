// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Global first-level administrative exploration index (Natural Earth 1:10m Admin 1 v5.1.1).
package com.timelinevoyager.app.domain

import android.content.Context
import android.content.res.AssetManager
import android.util.JsonReader
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.util.zip.GZIPInputStream
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt

/** One global first-level administrative unit (admin-1 state/province/region). */
data class GlobalAdminUnit(
    val id: String,
    val countryCode: String,
    val sourceCode: String,
    val kind: String,
    val name: String,
    val intlName: String,
    val nameZh: String?,
    val nameLocal: String?,
    val parentCountryCode: String,
    val countryNameZh: String,
    val countryNameEn: String,
    val levelLabel: String,
    val dataSource: String,
    val datasetVersion: String,
    val geometryRef: String,
    val bounds: GeoBounds,
    val polygons: List<AdminPolygon>
) {
    val displayName: String get() = nameZh?.takeIf { it.isNotBlank() } ?: intlName.ifBlank { name }
}

data class GlobalCountryInfo(
    val code: String,
    val nameZh: String,
    val nameEn: String,
    val iso2: String,
    val totalUnits: Int
)

/**
 * Offline global admin-1 index.
 *
 * The asset uses the same TVADMIN2 container as the China boundary asset with
 * independent blocks: `index`, `geom:locate`, `geom:low`, `geom:mid`, `geom:high`.
 * Only metadata + the simplified locate geometry are decoded at startup;
 * rendering blocks are streamed lazily by detail level and viewport.
 */
class GlobalAdminIndex private constructor(
    private val assets: AssetManager,
    private val blocks: Map<String, BlockRef>,
    val units: List<GlobalAdminUnit>,
    val countries: List<GlobalCountryInfo>,
    val metaSource: String,
    val metaVersion: String,
    val metaLicense: String
) {
    private data class BlockRef(val offset: Long, val length: Int)
    private data class VisitAgg(var count: Int = 0, var first: Long? = null, var last: Long? = null) {
        val days = HashSet<Long>()
    }

    private val unitById: Map<String, GlobalAdminUnit> = units.associateBy { it.id }
    private val unitIndexById: Map<String, Int> = units.withIndex().associate { it.value.id to it.index }
    private val countryByCode: Map<String, GlobalCountryInfo> = countries.associateBy { it.code }
    private val grid: Map<Long, IntArray> = buildGrid(units)

    fun unit(id: String): GlobalAdminUnit? = unitById[id]
    fun country(code: String): GlobalCountryInfo? = countryByCode[code]
    val totalUnits: Int get() = units.size

    /** Locate the global admin-1 unit containing a WGS84 point. */
    fun locate(lat: Double, lng: Double): GlobalAdminUnit? {
        if (!lat.isFinite() || !lng.isFinite() || lat < -90 || lat > 90 || lng < -180 || lng > 180) return null
        val candidates = grid[cellKey(floor(lat).toInt(), floor(lng).toInt())] ?: return null
        for (idx in candidates) {
            val unit = units[idx]
            if (lat < unit.bounds.minLat || lat > unit.bounds.maxLat ||
                lng < unit.bounds.minLng || lng > unit.bounds.maxLng
            ) continue
            if (pointInUnit(unit, lng, lat)) return unit
        }
        return null
    }

    /** Direct visit aggregation for points that are not handled by the China mainland hierarchy. */
    fun aggregateDirect(points: List<com.timelinevoyager.app.data.TrackPoint>,
                        zone: java.time.ZoneId,
                        skip: (com.timelinevoyager.app.data.TrackPoint) -> Boolean): Map<String, ExplorationUnitStat> {
        val aggs = HashMap<String, VisitAgg>()
        for (p in points) {
            if (skip(p)) continue
            val unit = locate(p.lat, p.lng) ?: continue
            val agg = aggs.getOrPut(unit.id) { VisitAgg() }
            agg.count++
            val t = p.time
            if (t != null) {
                agg.days.add(java.time.Instant.ofEpochMilli(t).atZone(zone).toLocalDate().toEpochDay())
                val f = agg.first
                if (f == null || t < f) agg.first = t
                val l = agg.last
                if (l == null || t > l) agg.last = t
            }
        }
        val out = HashMap<String, ExplorationUnitStat>(aggs.size)
        for ((id, agg) in aggs) {
            val unit = unitById[id] ?: continue
            out[id] = ExplorationUnitStat(
                id = id,
                countryCode = unit.countryCode,
                parentCode = unit.parentCountryCode,
                name = unit.displayName,
                intlName = unit.intlName,
                parentName = ExplorationConfig.displayCountryName(unit.countryCode, unit.countryNameZh),
                levelLabel = unit.levelLabel,
                state = ExplorationState.FULLY_EXPLORED,
                directVisited = true,
                count = agg.count,
                days = agg.days.size,
                firstTime = agg.first,
                lastTime = agg.last
            )
        }
        return out
    }

    /** Country-level totals for all countries/territories in the global asset. */
    fun countryStatsFrom(visitedUnits: Map<String, ExplorationUnitStat>): List<CountryExplorationStat> {
        val byCountry = units.groupBy { it.countryCode }
        val visitedByCountry = visitedUnits.values.groupBy { it.countryCode }
        val out = ArrayList<CountryExplorationStat>(byCountry.size)
        for ((code, list) in byCountry) {
            val info = countryByCode[code]
            val visited = visitedByCountry[code].orEmpty()
            val total = list.size
            val explored = visited.size
            var first: Long? = null
            var last: Long? = null
            var points = 0
            for (v in visited) {
                points += v.count
                if (v.firstTime != null && (first == null || v.firstTime < first)) first = v.firstTime
                if (v.lastTime != null && (last == null || v.lastTime > last)) last = v.lastTime
            }
            val state = when {
                explored == 0 -> ExplorationState.NOT_EXPLORED
                explored >= total -> ExplorationState.FULLY_EXPLORED
                else -> ExplorationState.PARTIALLY_EXPLORED
            }
            out.add(CountryExplorationStat(
                code = code,
                nameZh = ExplorationConfig.displayCountryName(code, info?.nameZh ?: code),
                nameEn = info?.nameEn ?: code,
                totalUnits = total,
                exploredUnits = explored,
                directUnits = explored,
                partialUnits = 0,
                fullUnits = explored,
                percent = if (total > 0) explored * 100.0 / total else 0.0,
                state = state,
                unitLabel = ExplorationConfig.forCountry(code).unitLabel,
                firstTime = first,
                lastTime = last,
                points = points
            ))
        }
        return out.sortedWith(compareByDescending<CountryExplorationStat> { it.exploredUnits }
            .thenByDescending { it.percent }
            .thenBy { it.nameZh })
    }

    /**
     * Append global exploration features to a GeoJSON FeatureCollection.
     * Features use the same property keys as China features:
     * c=stable id, n=display name, p=country display name, st=state ordinal, cnt/days, v=weight.
     */
    fun appendFeatures(
        sb: StringBuilder,
        level: AdminDetailLevel,
        summary: ExplorationSummary,
        viewport: GeoBounds?,
        firstIn: Boolean
    ): Boolean {
        var first = firstIn
        val blockKey = "geom:${level.key}"
        val stats = summary.globalUnits
        var maxCount = 1
        for (v in stats.values) if (v.count > maxCount) maxCount = v.count
        val logMax = ln(1.0 + maxCount)
        openBlockReader(blockKey).use { raw ->
            JsonReader(raw).use { r ->
                r.beginArray()
                for (i in units.indices) {
                    val unit = units[i]
                    val include = viewport == null || boundsIntersect(unit.bounds, viewport)
                    if (include) {
                        val visit = stats[unit.id]
                        val count = visit?.count ?: 0
                        val days = visit?.days ?: 0
                        val st = (visit?.state ?: ExplorationState.NOT_EXPLORED).ordinal
                        val weight = if (count > 0) ln(1.0 + count) / logMax else 0.0
                        if (!first) sb.append(',')
                        first = false
                        sb.append("{\"type\":\"Feature\",\"geometry\":{\"type\":\"MultiPolygon\",\"coordinates\":")
                        copyGeometryArray(r, sb)
                        sb.append("},\"properties\":{\"c\":\"")
                        appendJsonEscaped(sb, unit.id)
                        sb.append("\",\"n\":\"")
                        appendJsonEscaped(sb, unit.displayName)
                        sb.append("\",\"p\":\"")
                        appendJsonEscaped(sb, ExplorationConfig.displayCountryName(unit.countryCode, unit.countryNameZh))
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

    /** Single-unit selection GeoJSON, streamed from the appropriate detail block. */
    fun selectionGeoJson(id: String, level: AdminDetailLevel): String? {
        val target = unitIndexById[id] ?: return null
        val unit = units[target]
        val sb = StringBuilder(8_192)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"geometry\":{\"type\":\"MultiPolygon\",\"coordinates\":")
        openBlockReader("geom:${level.key}").use { raw ->
            JsonReader(raw).use { r ->
                r.beginArray()
                for (i in units.indices) {
                    if (i == target) {
                        copyGeometryArray(r, sb)
                        break
                    } else {
                        r.skipValue()
                    }
                }
            }
        }
        sb.append("},\"properties\":{\"c\":\"")
        appendJsonEscaped(sb, unit.id)
        sb.append("\",\"n\":\"")
        appendJsonEscaped(sb, unit.displayName)
        sb.append("\",\"p\":\"")
        appendJsonEscaped(sb, ExplorationConfig.displayCountryName(unit.countryCode, unit.countryNameZh))
        sb.append("\"}}]}")
        return sb.toString()
    }

    private fun copyGeometryArray(reader: JsonReader, sb: StringBuilder) {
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

    private fun pointInUnit(unit: GlobalAdminUnit, lng: Double, lat: Double): Boolean {
        for (polygon in unit.polygons) {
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

    private fun boundsIntersect(a: GeoBounds, b: GeoBounds): Boolean =
        a.maxLat >= b.minLat && a.minLat <= b.maxLat && a.maxLng >= b.minLng && a.minLng <= b.maxLng

    private fun cellKey(latCell: Int, lngCell: Int): Long =
        (latCell + 90).toLong() * 360L + (lngCell + 180).toLong()

    private fun buildGrid(units: List<GlobalAdminUnit>): Map<Long, IntArray> {
        val mutable = HashMap<Long, MutableList<Int>>(8192)
        for ((index, unit) in units.withIndex()) {
            val minLat = floor(unit.bounds.minLat).toInt().coerceIn(-90, 89)
            val maxLat = floor(unit.bounds.maxLat).toInt().coerceIn(-90, 89)
            val minLng = floor(unit.bounds.minLng).toInt().coerceIn(-180, 179)
            val maxLng = floor(unit.bounds.maxLng).toInt().coerceIn(-180, 179)
            for (latCell in minLat..maxLat) {
                for (lngCell in minLng..maxLng) {
                    mutable.getOrPut(cellKey(latCell, lngCell)) { ArrayList(8) }.add(index)
                }
            }
        }
        return mutable.mapValues { it.value.toIntArray() }
    }

    private fun openBlockReader(key: String): Reader {
        val ref = blocks[key] ?: throw IOException("全球行政区资产缺少块: $key")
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
                if (input.read() < 0) throw IOException("全球行政区资产偏移越界")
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

    companion object {
        private const val ASSET_PATH = "admin/global_admin.bin"
        private val MAGIC = "TVADMIN2".toByteArray(Charsets.US_ASCII)
        private const val HEADER_VERSION = 2

        fun load(context: Context): GlobalAdminIndex {
            val assets = context.applicationContext.assets
            val blocks = readHeader(assets)
            var source = "Natural Earth 1:10m Admin 1"
            var version = "5.1.1"
            var license = "Public Domain"
            var countryMeta: List<Triple<String, String, String>> = emptyList()
            var countryIso2: Map<String, String> = emptyMap()
            data class UnitMeta(
                val id: String, val c: String, val sc: String, val kind: String,
                val n: String, val en: String, val zh: String, val na: String,
                val parent: String, val src: String, val ver: String, val lv: String,
                val bounds: GeoBounds
            )
            var metaList: List<UnitMeta> = emptyList()
            openBlockReader(assets, blocks, "index").use { raw ->
                JsonReader(raw).use { r ->
                    r.beginObject()
                    while (r.hasNext()) {
                        when (r.nextName()) {
                            "meta" -> {
                                r.beginObject()
                                while (r.hasNext()) {
                                    when (r.nextName()) {
                                        "source" -> source = r.nextString()
                                        "version" -> version = r.nextString()
                                        "license" -> license = r.nextString()
                                        else -> r.skipValue()
                                    }
                                }
                                r.endObject()
                            }
                            "countries" -> {
                                val list = ArrayList<Triple<String, String, String>>(260)
                                val iso = HashMap<String, String>(260)
                                r.beginArray()
                                while (r.hasNext()) {
                                    var c = ""; var zh = ""; var en = ""; var i2 = ""
                                    r.beginObject()
                                    while (r.hasNext()) {
                                        when (r.nextName()) {
                                            "c" -> c = r.nextString()
                                            "zh" -> zh = r.nextString()
                                            "en" -> en = r.nextString()
                                            "iso2" -> i2 = r.nextString()
                                            else -> r.skipValue()
                                        }
                                    }
                                    r.endObject()
                                    if (c.isNotBlank()) {
                                        list.add(Triple(c, zh, en))
                                        iso[c] = i2
                                    }
                                }
                                r.endArray()
                                countryMeta = list
                                countryIso2 = iso
                            }
                            "units" -> {
                                val list = ArrayList<UnitMeta>(4300)
                                r.beginArray()
                                while (r.hasNext()) {
                                    var id = ""; var c = ""; var sc = ""; var kind = ""; var n = ""; var en = ""
                                    var zh = ""; var na = ""; var parent = ""; var src = ""; var ver = ""; var lv = ""
                                    var bnd: GeoBounds? = null
                                    r.beginObject()
                                    while (r.hasNext()) {
                                        when (r.nextName()) {
                                            "i" -> id = r.nextString()
                                            "c" -> c = r.nextString()
                                            "sc" -> sc = r.nextString()
                                            "k" -> kind = r.nextString()
                                            "n" -> n = r.nextString()
                                            "en" -> en = r.nextString()
                                            "zh" -> zh = r.nextString()
                                            "na" -> na = r.nextString()
                                            "p" -> parent = r.nextString()
                                            "src" -> src = r.nextString()
                                            "ver" -> ver = r.nextString()
                                            "lv" -> lv = r.nextString()
                                            "bnd" -> bnd = readBounds(r)
                                            else -> r.skipValue()
                                        }
                                    }
                                    r.endObject()
                                    if (id.isNotBlank()) {
                                        list.add(UnitMeta(id, c, sc, kind, n, en, zh, na, parent, src, ver, lv,
                                            bnd ?: GeoBounds(0.0, 0.0, 0.0, 0.0)))
                                    }
                                }
                                r.endArray()
                                metaList = list
                            }
                            else -> r.skipValue()
                        }
                    }
                    r.endObject()
                }
            }
            val countryNames = HashMap<String, Pair<String, String>>(countryMeta.size)
            for ((c, zh, en) in countryMeta) countryNames[c] = zh to en
            val countryCounts = IntArray(0)
            val countsByCode = HashMap<String, Int>(countryMeta.size)
            for (m in metaList) countsByCode[m.c] = (countsByCode[m.c] ?: 0) + 1
            // Locate polygons: decode geom:locate in units order.
            val locatePolys = ArrayList<List<AdminPolygon>>(metaList.size)
            openBlockReader(assets, blocks, "geom:locate").use { raw ->
                JsonReader(raw).use { r ->
                    r.beginArray()
                    for (i in metaList.indices) locatePolys.add(readPolygons(r))
                    r.endArray()
                }
            }
            val units = ArrayList<GlobalAdminUnit>(metaList.size)
            for (i in metaList.indices) {
                val m = metaList[i]
                val names = countryNames[m.c]
                val unit = GlobalAdminUnit(
                    id = m.id,
                    countryCode = m.c,
                    sourceCode = m.sc,
                    kind = m.kind,
                    name = m.n,
                    intlName = m.en,
                    nameZh = m.zh.takeIf { it.isNotBlank() },
                    nameLocal = m.na.takeIf { it.isNotBlank() },
                    parentCountryCode = m.parent.ifBlank { m.c },
                    countryNameZh = names?.first?.takeIf { it.isNotBlank() } ?: m.c,
                    countryNameEn = names?.second?.takeIf { it.isNotBlank() } ?: m.c,
                    levelLabel = m.lv.ifBlank { "一级行政区" },
                    dataSource = m.src.ifBlank { source },
                    datasetVersion = m.ver.ifBlank { version },
                    geometryRef = "geom:locate#${m.id}",
                    bounds = m.bounds,
                    polygons = locatePolys.getOrElse(i) { emptyList() }
                )
                units.add(unit)
            }
            val countries = countryMeta.map { (c, zh, en) ->
                GlobalCountryInfo(c, zh.ifBlank { c }, en.ifBlank { c }, countryIso2[c] ?: "", countsByCode[c] ?: 0)
            }.filter { it.totalUnits > 0 }
            return GlobalAdminIndex(assets, blocks, units, countries, source, version, license)
        }

        private fun readBounds(r: JsonReader): GeoBounds {
            val v = DoubleArray(4)
            r.beginArray()
            var i = 0
            while (r.hasNext() && i < 4) v[i++] = r.nextDouble()
            while (r.hasNext()) r.skipValue()
            r.endArray()
            return GeoBounds(minLat = v[1], maxLat = v[3], minLng = v[0], maxLng = v[2])
        }

        private fun readHeader(assets: AssetManager): Map<String, BlockRef> {
            assets.open(ASSET_PATH).use { raw ->
                val input = java.io.DataInputStream(java.io.BufferedInputStream(raw))
                val magic = ByteArray(MAGIC.size)
                input.readFully(magic)
                if (!magic.contentEquals(MAGIC)) throw IOException("全球行政区资产格式不匹配")
                val version = input.readInt()
                if (version != HEADER_VERSION) throw IOException("全球行政区资产版本不支持: $version")
                val count = input.readInt()
                if (count <= 0 || count > 64) throw IOException("全球行政区资产块数量异常: $count")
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
            val ref = blocks[key] ?: throw IOException("全球行政区资产缺少块: $key")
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
                if (skipped > 0) remaining -= skipped else {
                    if (input.read() < 0) throw IOException("全球行政区资产偏移越界")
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