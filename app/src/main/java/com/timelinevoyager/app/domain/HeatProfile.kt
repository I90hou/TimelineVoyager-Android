// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

/**
 * 热力算法初始参数，全部集中于此，可调整不改架构。
 *
 * 阶段三校准说明（记录在阶段三报告）：
 * - 原始 V2 默认 `W_REF_MIN_PHOTO = 8` 小于软上限 12，会使 10 张与 1000 张同点簇都先被 clamp 到 1.0，
 *   在进入软上限前就失去区分度并过早颜色饱和。阶段三经实际 MapLibre 渲染对照后，将默认全局参考值
 *   调整为与软上限一致的 12：1 张=0.083、10 张=0.833、12 张=1.0，>12 张由软上限封顶为 1.0。
 *   该参考值仍只由数据源（照片）+ 时间筛选 + 数据集版本决定，不随视口/缩放档位/主题变化。
 * - 其余默认值（D_agg 800/150/20/8 m、软上限 12、特征预算 20,000、缓冲 0.25、半径表）保持 V2。
 */
data class HeatProfile(
    val photoSoftCap: Int = 12,
    val photoAggWorldM: Double = 800.0,
    val photoAggRegionM: Double = 150.0,
    val photoAggCityM: Double = 20.0,
    val photoAggStreetM: Double = 8.0,
    val wRefMinPhoto: Double = 12.0,
    // ---------- GPS 活动热力图初始参数（阶段四；全部集中、可调不改架构） ----------
    /** 已知精度过滤上限：阶段四按遗留登记采用 150 m（V2 原默认 100 m 作对照参数保留可调）。 */
    val accuracyMaxM: Double = 150.0,
    /** 已知精度质量参考：15 m 内满质量，30 m=0.5，>=50 m 降至此下限。 */
    val accuracyRefM: Double = 15.0,
    val accuracyQMin: Double = 0.35,
    /** 未知精度（accuracy=0/null/非正/非有限）使用保守中性权重，不归零也不当作高精度。 */
    val unknownAccuracyQ: Double = 0.5,
    /** 未知精度在停留半径估算中的参考误差（米）。 */
    val accuracyUnknownFallbackM: Double = 80.0,
    val stayRadiusM: Double = 80.0,
    val stayRadiusMaxM: Double = 140.0,
    val stayMinDurationMin: Double = 10.0,
    val stayMaxGapMin: Double = 10.0,
    val linkMaxGapMin: Double = 30.0,
    val moveLinkCapMin: Double = 10.0,
    val staySMaxMin: Double = 120.0,
    val stayTauMin: Double = 60.0,
    val sampleMaxPerLink: Int = 64,
    val tStepSec: Double = 60.0,
    val isolatedWeightMin: Double = 0.25,
    val wRefMinGps: Double = 15.0,
    val stayClusterRadiusM: Double = 80.0,
    // 保留旧档位字段（兼容历史配置/诊断），GPS 正式渲染改用 gpsAggStops：随连续 zoom 选择空间聚合尺度。
    val gpsAggWorldM: Double = 20_000.0,
    val gpsAggRegionM: Double = 3_000.0,
    val gpsAggCityM: Double = 350.0,
    val gpsAggStreetM: Double = 50.0,
    /**
     * GPS 空间聚合尺度锚点（代表 zoom -> 聚合半径米）。GPS 是连续高频采样的时间/轨迹数据，不是离散照片；
     * 低缩放用公里级网格压掉重复采样并减少核内重叠，放大后逐级细化到街区/道路尺度；所有尺度共享同一原始
     * 贡献池，聚合只合并空间特征并保持总权重守恒，不做截断。
     */
    val gpsAggStops: List<Pair<Double, Double>> = listOf(
        3.2 to 20_000.0,
        5.0 to 8_000.0,
        6.5 to 3_000.0,
        8.0 to 1_000.0,
        9.5 to 350.0,
        11.0 to 150.0,
        13.0 to 50.0,
        15.0 to 20.0
    ),
    /**
     * GPS 显示权重指数：所有缩放级别固定使用。权重按当前尺度 P95 参考值归一化后，再做 gamma 压缩，
     * 抬升中低强度层次并保持强弱差异；颜色强度最终由屏幕空间核密度 P95 相对归一化决定（见 [gpsDensityP95Target]）。
     */
    val gpsWeightGamma: Double = 0.6,
    /**
     * GPS 屏幕空间核密度 P95 目标：把每个聚合点在当前 zoom 下的核邻域加权密度按 P95 归一化，
     * 使热力颜色表达“相对于整体数据最热的 5% 区域”，而不是绝对权重累加；避免高重叠区域整片饱和成红色，
     * 也避免缩放/换尺度后颜色忽淡忽浓。
     */
    val gpsDensityP95Target: Double = 1.4,
    /**
     * GPS 专用热力核半径（dp）：与照片解耦。低缩放只保留很小的像素核，避免公里级网格在屏幕上膨胀成
     * 一大片红；随缩放增大增加像素半径以衔接真实道路/街区，但其地面半径随 zoom 增大而持续缩小。
     */
    val gpsRadiusStopsDp: List<Pair<Double, Float>> = listOf(
        1.0 to 3.0f,
        3.2 to 5.5f,
        5.0 to 6.0f,
        6.5 to 5.5f,
        8.0 to 5.5f,
        9.5 to 6.5f,
        11.0 to 8.5f,
        13.0 to 13.0f,
        14.0 to 13.8f,
        15.0 to 14.5f,
        16.0 to 15.5f,
        16.5 to 20.0f,
        17.0 to 30.0f,
        18.0 to 34.0f,
        20.0 to 38.0f
    ),
    /** 原始贡献池移动采样步长使用的固定参考核半径(dp)，与显示半径解耦，避免调显示半径改变原始池。 */
    val gpsSampleRadiusDp: Double = 2.25,
    val maxFeatures: Int = 20_000,
    val viewportPadRatio: Double = 0.25,
    /**
     * 档位显示权重增益：低缩放档位在屏幕上大量簇重叠，MapLibre 密度会被迅速累加并顶到红色；
     * 以固定增益压低低档位单簇贡献（仅影响显示归一化权重，不改聚合权重与原始照片数量），
     * 增益只由数据源+年份+档位决定，不随视口/主题变化。
     */
    val photoWorldGain: Double = 0.25,
    val photoRegionGain: Double = 0.7,
    val photoCityGain: Double = 0.8,
    val photoStreetGain: Double = 1.0,
    val radiusStopsDp: List<Pair<Double, Float>> = listOf(
        1.0 to 36f,
        3.2 to 32f,
        6.0 to 26f,
        9.0 to 20f,
        11.0 to 16f,
        13.5 to 11f,
        16.0 to 8f
    )
) {
    fun photoGain(band: HeatBand): Double = when (band) {
        HeatBand.WORLD -> photoWorldGain
        HeatBand.REGION -> photoRegionGain
        HeatBand.CITY -> photoCityGain
        HeatBand.STREET -> photoStreetGain
    }.coerceIn(0.0, 1.0)

    fun photoAggM(band: HeatBand): Double = when (band) {
        HeatBand.WORLD -> photoAggWorldM
        HeatBand.REGION -> photoAggRegionM
        HeatBand.CITY -> photoAggCityM
        HeatBand.STREET -> photoAggStreetM
    }

    fun gpsAggM(band: HeatBand): Double = gpsAggStops[gpsAggIndexForZoom(gpsRepZoom(band))].second

    fun gpsRepZoom(band: HeatBand): Double = when (band) {
        HeatBand.WORLD -> 3.2
        HeatBand.REGION -> 6.5
        HeatBand.CITY -> 9.5
        HeatBand.STREET -> 13.0
    }

    /** 选择与当前 zoom 最接近的 GPS 聚合尺度锚点（按对数 zoom 距离，保证连续缩放不频繁抖动）。 */
    fun gpsAggIndexForZoom(zoom: Double): Int {
        val stops = gpsAggStops
        if (stops.isEmpty()) return 0
        val z = if (zoom.isFinite() && zoom > 0.01) zoom else 3.2
        var best = 0
        var bestD = Double.MAX_VALUE
        for (i in stops.indices) {
            val d = kotlin.math.abs(kotlin.math.ln(z) - kotlin.math.ln(stops[i].first))
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        return best
    }

    fun gpsAggForZoom(zoom: Double): Double {
        val stops = gpsAggStops
        if (stops.isEmpty()) return gpsAggCityM
        return stops[gpsAggIndexForZoom(zoom)].second
    }

    fun gpsRadiusAtZoom(zoom: Double): Double {
        val stops = gpsRadiusStopsDp
        if (stops.isEmpty()) return 8.0
        if (zoom <= stops.first().first) return stops.first().second.toDouble()
        for (i in 1 until stops.size) {
            val (z1, r1) = stops[i - 1]
            val (z2, r2) = stops[i]
            if (zoom <= z2) {
                val t = (zoom - z1) / (z2 - z1)
                return r1 + (r2 - r1) * t
            }
        }
        return stops.last().second.toDouble()
    }

    /** 已知精度质量系数；未知/非正/非有限精度返回保守中性系数。 */
    fun gpsQuality(accuracy: Double?): Double {
        if (accuracy == null || !accuracy.isFinite() || accuracy <= 0.0) return unknownAccuracyQ
        return (accuracyRefM / maxOf(accuracy, accuracyRefM)).coerceIn(accuracyQMin, 1.0)
    }

    fun isUnknownAccuracy(accuracy: Double?): Boolean =
        accuracy == null || !accuracy.isFinite() || accuracy <= 0.0

    fun isAccuracyExcluded(accuracy: Double?): Boolean =
        accuracy != null && accuracy.isFinite() && accuracy > accuracyMaxM

    /** 停留半径估算所用误差：未知精度使用 80 m 参考值，clamp(1.5×acc, 80, 140)。 */
    fun stayRadiusForAccuracy(accuracy: Double?): Double {
        val ref = if (isUnknownAccuracy(accuracy)) accuracyUnknownFallbackM else accuracy!!
        return (1.5 * ref).coerceIn(stayRadiusM, stayRadiusMaxM)
    }

    companion object {
        val DEFAULT = HeatProfile()
    }
}