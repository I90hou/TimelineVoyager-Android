// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Global administrative exploration model: hierarchy-independent exploration
// levels, direct visits, derived parent aggregation and country statistics.
package com.timelinevoyager.app.domain

import android.content.Context
import android.util.Log
import com.timelinevoyager.app.data.TrackPoint
import java.time.Instant
import java.time.ZoneId

/** Exploration state for an administrative unit or aggregated parent. */
enum class ExplorationState {
    NOT_EXPLORED,
    PARTIALLY_EXPLORED,
    FULLY_EXPLORED,
    MANUALLY_CONFIRMED;

    val isExplored: Boolean get() = this != NOT_EXPLORED
}

/**
 * Country-specific default exploration configuration.
 *
 * The administrative hierarchy is stored by each dataset (China: province →
 * prefecture → county; global: country → admin-1). This configuration only
 * maps a country/region to the granularity and unit label used for exploration
 * statistics and rendering. Unknown countries fall back to first-level
 * administrative divisions (admin-1); no conditionals are scattered through
 * rendering or statistics code.
 */
object ExplorationConfig {
    data class CountryConfig(
        val code: String,
        val explorationRule: String,
        val unitLabel: String,
        val displayNameZh: String? = null
    )

    const val RULE_ADMIN1 = "admin1"
    const val RULE_CHINA_HIERARCHY = "china_hierarchy"

    private val overrides: Map<String, CountryConfig> = mapOf(
        "CN" to CountryConfig("CN", RULE_CHINA_HIERARCHY, "地级市/区县"),
        "USA" to CountryConfig("USA", RULE_ADMIN1, "州"),
        "JPN" to CountryConfig("JPN", RULE_ADMIN1, "都道府县"),
        "DEU" to CountryConfig("DEU", RULE_ADMIN1, "联邦州"),
        "FRA" to CountryConfig("FRA", RULE_ADMIN1, "大区"),
        "AUS" to CountryConfig("AUS", RULE_ADMIN1, "州/领地"),
        "CAN" to CountryConfig("CAN", RULE_ADMIN1, "省/地区"),
        "GBR" to CountryConfig("GBR", RULE_ADMIN1, "构成国"),
        "KOR" to CountryConfig("KOR", RULE_ADMIN1, "道/广域市"),
        "HKG" to CountryConfig("HKG", RULE_ADMIN1, "区", "中国香港"),
        "MAC" to CountryConfig("MAC", RULE_ADMIN1, "区", "中国澳门"),
        "TWN" to CountryConfig("TWN", RULE_ADMIN1, "县/市", "中国台湾")
    )

    fun forCountry(code: String): CountryConfig =
        overrides[code] ?: CountryConfig(code, RULE_ADMIN1, "一级行政区")

    fun displayCountryName(code: String, dataNameZh: String): String =
        overrides[code]?.displayNameZh ?: dataNameZh

    /**
     * China granularity follows the actual administrative structure:
     * - ordinary provinces / autonomous regions → prefecture-level units;
     * - direct-administered municipalities → county-level districts/counties;
     * - SARs → district level (provided by the global asset for HK/Macao);
     * - province-administered county-level units without a prefecture keep county level.
     */
    fun chinaProvinceUnitLabel(provinceType: String, brightCountyCount: Int): String = when (provinceType) {
        "直辖市" -> "区县"
        "特别行政区" -> "区"
        else -> if (brightCountyCount > 0) "地级 + 省直辖县" else "地级行政区"
    }

    fun chinaCountyUnitLabel(provinceType: String): String = when (provinceType) {
        "直辖市" -> "区县"
        "特别行政区" -> "区"
        else -> "省直辖县级行政区"
    }

    fun explorationStateLabel(state: ExplorationState, visitedChildren: Int, totalChildren: Int): String = when (state) {
        ExplorationState.NOT_EXPLORED -> "尚未探索"
        ExplorationState.PARTIALLY_EXPLORED -> "部分探索（$visitedChildren/$totalChildren 个子区县）"
        ExplorationState.FULLY_EXPLORED -> "完全探索"
        ExplorationState.MANUALLY_CONFIRMED -> "手动确认"
    }
}

/** One exploration unit (the configured granularity, not necessarily a legal province). */
data class ExplorationUnitStat(
    val id: String,
    val countryCode: String,
    val parentCode: String? = null,
    val name: String,
    val intlName: String? = null,
    val parentName: String = "",
    val levelLabel: String = "",
    val state: ExplorationState = ExplorationState.NOT_EXPLORED,
    val directVisited: Boolean = false,
    val count: Int = 0,
    val days: Int = 0,
    val firstTime: Long? = null,
    val lastTime: Long? = null,
    val visitedChildren: Int = 0,
    val totalChildren: Int = 0
)

data class ChinaProvinceExplorationStat(
    val code: String,
    val name: String,
    val totalUnits: Int,
    val exploredUnits: Int,
    val partialUnits: Int,
    val fullUnits: Int,
    val points: Int,
    val unitLabel: String,
    val firstTime: Long? = null,
    val lastTime: Long? = null
)

data class CountryExplorationStat(
    val code: String,
    val nameZh: String,
    val nameEn: String,
    val totalUnits: Int,
    val exploredUnits: Int,
    val directUnits: Int,
    val partialUnits: Int,
    val fullUnits: Int,
    val percent: Double,
    val state: ExplorationState,
    val unitLabel: String,
    val firstTime: Long? = null,
    val lastTime: Long? = null,
    val points: Int = 0
)

data class ExplorationSummary(
    /** Directly visited mainland China county visits (excluding HK/Macao/Taiwan placeholders). */
    val chinaCounties: Map<String, AdminCountyVisit> = emptyMap(),
    /** China exploration units (prefecture-level + municipality/SAR/province-direct county level) with any visit. */
    val units: Map<String, ExplorationUnitStat> = emptyMap(),
    val chinaTotalUnits: Int = 0,
    val chinaExploredUnits: Int = 0,
    val chinaPartialUnits: Int = 0,
    val chinaFullUnits: Int = 0,
    val chinaDirectCountyVisits: Int = 0,
    val chinaPoints: Int = 0,
    val chinaProvinceStats: List<ChinaProvinceExplorationStat> = emptyList(),
    /** Global admin-1 units with direct visits (includes HK/Macao/Taiwan). */
    val globalUnits: Map<String, ExplorationUnitStat> = emptyMap(),
    val countryStats: List<CountryExplorationStat> = emptyList()
) {
    val totalChinaProvinceCount: Int get() = chinaProvinceStats.size
}

/**
 * Unified exploration index combining:
 * - CTAmap v2.0 (2026) China hierarchy for mainland China;
 * - Natural Earth 1:10m Admin 1 v5.1.1 for every other country/territory,
 *   including Hong Kong (18 districts), Macao (1 reliable unit) and Taiwan
 *   (21 county/city units).
 */
class ExplorationIndex private constructor(
    val china: AdminRegionIndex,
    val global: GlobalAdminIndex?
) {
    private val prefChildrenByPref: Map<String, List<AdminCounty>> =
        china.counties.filter { !it.brightCounty && china.prefecture(it.prefectureCode) != null }
            .groupBy { it.prefectureCode }
    private val eligibleUnitsByProvince: Map<String, List<String>> = buildMap<String, MutableList<String>> {
        for (pref in china.prefectures) getOrPut(pref.provinceCode) { ArrayList() }.add(pref.code)
        for (county in china.counties) {
            if (county.brightCounty && !isChinaGlobalHandledCounty(county.code)) {
                getOrPut(county.provinceCode) { ArrayList() }.add(county.code)
            }
        }
    }
    private val mainlandProvinces: List<AdminProvince> =
        china.provinces.filter { !isChinaGlobalHandledCounty(it.code) }

    fun totalEligibleChinaUnits(): Int =
        mainlandProvinces.sumOf { eligibleUnitsByProvince[it.code]?.size ?: 0 }

    fun globalUnit(id: String): GlobalAdminUnit? = global?.unit(id)

    fun resolveDisplayCode(code: String?): String? {
        if (code == null) return null
        if (code.startsWith("G:")) return if (global?.unit(code) != null) code else null
        val resolved = china.resolveDisplayCode(code, true) ?: return null
        if (isChinaGlobalHandledCounty(resolved)) return null
        return resolved
    }

    fun isDisplayedCode(code: String): Boolean =
        resolveDisplayCode(code) != null && (if (code.startsWith("G:")) true else china.isDisplayedCode(code, true))

    fun summarize(points: List<TrackPoint>, zone: ZoneId = ZoneId.systemDefault()): ExplorationSummary {
        class Agg {
            var count = 0
            val days = HashSet<Long>()
            var first: Long? = null
            var last: Long? = null
            val children = HashSet<String>()
        }

        val rawChina = china.summarize(points, zone)
        val chinaCounties = rawChina.counties.filterKeys { !isChinaGlobalHandledCounty(it) }

        val visitedChinaUnits = HashMap<String, ExplorationUnitStat>()
        val prefAggs = HashMap<String, Agg>()
        for ((countyCode, visit) in chinaCounties) {
            val county = china.county(countyCode) ?: continue
            if (county.brightCounty || china.prefecture(county.prefectureCode) == null) {
                val provType = china.province(county.provinceCode)?.type ?: ""
                visitedChinaUnits[county.code] = ExplorationUnitStat(
                    id = county.code,
                    countryCode = "CN",
                    parentCode = county.provinceCode,
                    name = county.name,
                    parentName = county.provinceName,
                    levelLabel = ExplorationConfig.chinaCountyUnitLabel(provType),
                    state = ExplorationState.FULLY_EXPLORED,
                    directVisited = true,
                    count = visit.count,
                    days = visit.days,
                    firstTime = visit.firstTime,
                    lastTime = visit.lastTime,
                    visitedChildren = 1,
                    totalChildren = 1
                )
            } else {
                val prefCode = county.prefectureCode
                val agg = prefAggs.getOrPut(prefCode) { Agg() }
                agg.count += visit.count
                if (visit.firstTime != null && (agg.first == null || visit.firstTime < agg.first!!)) agg.first = visit.firstTime
                if (visit.lastTime != null && (agg.last == null || visit.lastTime > agg.last!!)) agg.last = visit.lastTime
                agg.children.add(county.code)
            }
        }
        for ((prefCode, agg) in prefAggs) {
            val pref = china.prefecture(prefCode) ?: continue
            val totalChildren = prefChildrenByPref[prefCode]?.size ?: agg.children.size
            val visitedChildren = agg.children.size
            val state = if (visitedChildren >= totalChildren && totalChildren > 0) {
                ExplorationState.FULLY_EXPLORED
            } else {
                ExplorationState.PARTIALLY_EXPLORED
            }
            val visit = rawChina.prefectures[prefCode]
            visitedChinaUnits[prefCode] = ExplorationUnitStat(
                id = pref.code,
                countryCode = "CN",
                parentCode = pref.provinceCode,
                name = pref.name,
                parentName = pref.provinceName,
                levelLabel = "地级行政区",
                state = state,
                directVisited = true,
                count = agg.count,
                days = visit?.days ?: 0,
                firstTime = agg.first,
                lastTime = agg.last,
                visitedChildren = visitedChildren,
                totalChildren = totalChildren
            )
        }

        // Province-level aggregation (mainland only; HK/Macao/Taiwan are in global countries).
        var chinaTotalUnits = 0
        var chinaExploredUnits = 0
        var chinaPartialUnits = 0
        var chinaFullUnits = 0
        var cFirst: Long? = null
        var cLast: Long? = null
        var chinaPoints = 0
        val provinceStats = ArrayList<ChinaProvinceExplorationStat>()
        for (prov in mainlandProvinces) {
            val codes = eligibleUnitsByProvince[prov.code].orEmpty()
            val total = codes.size
            chinaTotalUnits += total
            var explored = 0
            var partial = 0
            var full = 0
            var points = 0
            var pFirst: Long? = null
            var pLast: Long? = null
            for (code in codes) {
                val stat = visitedChinaUnits[code] ?: continue
                explored++
                if (stat.state == ExplorationState.PARTIALLY_EXPLORED) partial++
                if (stat.state == ExplorationState.FULLY_EXPLORED || stat.state == ExplorationState.MANUALLY_CONFIRMED) full++
                points += stat.count
                if (stat.firstTime != null && (pFirst == null || stat.firstTime < pFirst)) pFirst = stat.firstTime
                if (stat.lastTime != null && (pLast == null || stat.lastTime > pLast)) pLast = stat.lastTime
            }
            chinaExploredUnits += explored
            chinaPartialUnits += partial
            chinaFullUnits += full
            chinaPoints += points
            if (pFirst != null && (cFirst == null || pFirst < cFirst)) cFirst = pFirst
            if (pLast != null && (cLast == null || pLast > cLast)) cLast = pLast
            if (explored > 0) {
                val brightCount = china.counties.count {
                    it.provinceCode == prov.code && it.brightCounty && !isChinaGlobalHandledCounty(it.code)
                }
                val label = ExplorationConfig.chinaProvinceUnitLabel(prov.type, brightCount)
                provinceStats.add(ChinaProvinceExplorationStat(
                    code = prov.code,
                    name = prov.name,
                    totalUnits = total,
                    exploredUnits = explored,
                    partialUnits = partial,
                    fullUnits = full,
                    points = points,
                    unitLabel = label,
                    firstTime = pFirst,
                    lastTime = pLast
                ))
            }
        }
        provinceStats.sortWith(compareByDescending<ChinaProvinceExplorationStat> { it.exploredUnits }
            .thenByDescending { it.points }
            .thenBy { it.name })

        // Global admin-1 direct visits, skipping points already inside mainland China.
        val globalVisits: Map<String, ExplorationUnitStat> = global?.aggregateDirect(points, zone) { p ->
            val c = china.locate(p.lat, p.lng)
            c != null && !isChinaGlobalHandledCounty(c.code)
        } ?: emptyMap()

        val countries = ArrayList<CountryExplorationStat>()
        if (global != null) countries.addAll(global.countryStatsFrom(globalVisits))
        val chinaPercent = if (chinaTotalUnits > 0) chinaExploredUnits * 100.0 / chinaTotalUnits else 0.0
        val chinaState = when {
            chinaExploredUnits == 0 -> ExplorationState.NOT_EXPLORED
            chinaExploredUnits >= chinaTotalUnits -> ExplorationState.FULLY_EXPLORED
            else -> ExplorationState.PARTIALLY_EXPLORED
        }
        countries.add(CountryExplorationStat(
            code = "CN",
            nameZh = "中国",
            nameEn = "China",
            totalUnits = chinaTotalUnits,
            exploredUnits = chinaExploredUnits,
            directUnits = chinaExploredUnits,
            partialUnits = chinaPartialUnits,
            fullUnits = chinaFullUnits,
            percent = chinaPercent,
            state = chinaState,
            unitLabel = "地级/区县单元",
            firstTime = cFirst,
            lastTime = cLast,
            points = chinaPoints
        ))
        countries.sortWith(compareByDescending<CountryExplorationStat> { it.code == "CN" }
            .thenByDescending { it.exploredUnits }
            .thenByDescending { it.percent }
            .thenBy { it.nameZh })

        return ExplorationSummary(
            chinaCounties = chinaCounties,
            units = visitedChinaUnits,
            chinaTotalUnits = chinaTotalUnits,
            chinaExploredUnits = chinaExploredUnits,
            chinaPartialUnits = chinaPartialUnits,
            chinaFullUnits = chinaFullUnits,
            chinaDirectCountyVisits = chinaCounties.size,
            chinaPoints = chinaPoints,
            chinaProvinceStats = provinceStats,
            globalUnits = globalVisits,
            countryStats = countries
        )
    }

    fun renderGeoJson(
        level: AdminDetailLevel,
        summary: ExplorationSummary,
        viewport: GeoBounds?
    ): String {
        val legacy = ChinaAdminSummary(
            visitedProvinces = summary.chinaProvinceStats.size,
            visitedCounties = summary.chinaCounties.size,
            totalCounties = china.totalCounties,
            provinces = emptyList(),
            counties = summary.chinaCounties,
            prefectures = emptyMap()
        )
        return china.renderGeoJson(
            level = level,
            bright = true,
            summary = legacy,
            viewport = viewport,
            exploration = summary,
            appendExtras = { sb, first, vp ->
                global?.appendFeatures(sb, level, summary, vp, first) ?: first
            }
        )
    }

    fun provinceGeoJson(level: AdminDetailLevel, viewport: GeoBounds?): String =
        china.provinceGeoJson(level, viewport)

    fun selectionGeoJson(code: String?, level: AdminDetailLevel): String? {
        if (code == null) return null
        if (code.startsWith("G:")) return global?.selectionGeoJson(code, level)
        val resolved = resolveDisplayCode(code) ?: return null
        return china.selectionGeoJson(resolved, level, true)
    }

    fun buildSelection(code: String, summary: ExplorationSummary): AdminSelection? {
        if (code.startsWith("G:")) {
            val unit = global?.unit(code) ?: return null
            val stat = summary.globalUnits[code]
            return AdminSelection(
                code = code,
                name = unit.displayName,
                provinceName = ExplorationConfig.displayCountryName(unit.countryCode, unit.countryNameZh),
                visited = stat?.directVisited == true,
                count = stat?.count ?: 0,
                days = stat?.days ?: 0,
                firstTime = stat?.firstTime,
                lastTime = stat?.lastTime,
                state = stat?.state ?: ExplorationState.NOT_EXPLORED,
                levelLabel = ExplorationConfig.forCountry(unit.countryCode).unitLabel,
                visitedChildren = stat?.visitedChildren ?: 0,
                totalChildren = stat?.totalChildren ?: 0
            )
        }
        val resolved = resolveDisplayCode(code) ?: return null
        val county = china.county(resolved)
        if (county != null && county.brightCounty && !isChinaGlobalHandledCounty(resolved)) {
            val stat = summary.units[resolved]
            val provType = china.province(county.provinceCode)?.type ?: ""
            return AdminSelection(
                code = resolved,
                name = county.name,
                provinceName = county.provinceName,
                visited = stat?.directVisited == true,
                count = stat?.count ?: 0,
                days = stat?.days ?: 0,
                firstTime = stat?.firstTime,
                lastTime = stat?.lastTime,
                state = stat?.state ?: ExplorationState.NOT_EXPLORED,
                levelLabel = ExplorationConfig.chinaCountyUnitLabel(provType),
                visitedChildren = stat?.visitedChildren ?: 0,
                totalChildren = stat?.totalChildren ?: 0
            )
        }
        val pref = china.prefecture(resolved) ?: return null
        val stat = summary.units[resolved]
        return AdminSelection(
            code = resolved,
            name = pref.name,
            provinceName = pref.provinceName,
            visited = stat?.directVisited == true,
            count = stat?.count ?: 0,
            days = stat?.days ?: 0,
            firstTime = stat?.firstTime,
            lastTime = stat?.lastTime,
            state = stat?.state ?: ExplorationState.NOT_EXPLORED,
            levelLabel = "地级行政区",
            visitedChildren = stat?.visitedChildren ?: 0,
            totalChildren = stat?.totalChildren ?: (prefChildrenByPref[pref.code]?.size ?: 0)
        )
    }

    companion object {
        fun load(context: Context): ExplorationIndex {
            val china = AdminRegionIndex.load(context)
            val global = try {
                GlobalAdminIndex.load(context)
            } catch (t: Throwable) {
                Log.w("ExplorationIndex", "global admin asset unavailable", t)
                null
            }
            return ExplorationIndex(china, global)
        }
    }
}