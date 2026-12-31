// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.ui

import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.PropertyFactory
import com.timelinevoyager.app.domain.HeatProfile

const val PHOTO_HEAT_SOURCE_ID = "tv-photo-heat-src"
const val PHOTO_HEAT_LAYER_ID = "tv-photo-heat-layer"
const val GPS_HEAT_SOURCE_ID = "tv-gps-heat-src"
const val GPS_HEAT_LAYER_ID = "tv-gps-heat-layer"

data class HeatColorStop(
    val density: Double,
    val r: Int,
    val g: Int,
    val b: Int,
    val alpha: Double
)

/**
 * 照片热力图层样式唯一来源：MapLibre 颜色停止点、半径表、透明度与 Compose 图例共用同一份色表。
 * 图层在样式加载时固定创建，运行期只切换 GeoJsonSource，不改 HeatmapLayer 属性。
 */
object HeatStyle {

    private val DARK_STOPS = listOf(
        HeatColorStop(0.00, 0, 0, 0, 0.0),
        HeatColorStop(0.08, 106, 62, 200, 0.12),
        HeatColorStop(0.18, 110, 72, 225, 0.45),
        HeatColorStop(0.30, 76, 110, 235, 0.60),
        HeatColorStop(0.42, 38, 165, 225, 0.68),
        HeatColorStop(0.52, 45, 195, 150, 0.74),
        HeatColorStop(0.62, 90, 205, 95, 0.80),
        HeatColorStop(0.72, 240, 210, 60, 0.86),
        HeatColorStop(0.84, 250, 145, 50, 0.90),
        HeatColorStop(0.93, 235, 65, 55, 0.94),
        HeatColorStop(1.00, 230, 40, 60, 0.96)
    )

    private val BRIGHT_STOPS = listOf(
        HeatColorStop(0.00, 0, 0, 0, 0.0),
        HeatColorStop(0.08, 92, 48, 158, 0.22),
        HeatColorStop(0.18, 92, 58, 185, 0.52),
        HeatColorStop(0.30, 50, 86, 205, 0.62),
        HeatColorStop(0.42, 0, 132, 190, 0.68),
        HeatColorStop(0.52, 0, 150, 110, 0.72),
        HeatColorStop(0.62, 52, 150, 55, 0.78),
        HeatColorStop(0.72, 204, 160, 0, 0.84),
        HeatColorStop(0.84, 225, 105, 20, 0.90),
        HeatColorStop(0.93, 205, 40, 35, 0.94),
        HeatColorStop(1.00, 180, 20, 40, 0.96)
    )

    fun photoStops(bright: Boolean): List<HeatColorStop> = if (bright) BRIGHT_STOPS else DARK_STOPS

    /**
     * 阶段三实测校准：MapLibre 11.13.5 在 heatmapIntensity=1.0 时，单个权重 1.0 特征的核峰值密度约为
     * 0.35（zoom 13.5，1080px 屏幕）。若直接使用 0..1 停止点，单点簇在软上限处仅落在蓝/青区，色表上半段
     * 永远不可达。这里将色表密度按 0.44 缩放后与 MapLibre 实际密度对齐：w=1.0 峰值映射到约 0.80（橙），
     * w=0.833（10 张）映射到约 0.68（黄绿），w=0.083（1 张）约 0.07（淡紫）；单点不会在软上限直接撞红，
     * 多个相邻空间簇叠加时密度自然超过 0.44 进入红区。不修改 heatmapIntensity（非 1.0 在该版本模拟器
     * host GPU 下触发 RenderThread SIGSEGV，见阶段三风险清单）。
     */
    private const val DENSITY_SCALE = 0.44

    fun photoColorExpression(bright: Boolean): Expression {
        val stops = photoStops(bright).map { s ->
            Expression.stop(s.density * DENSITY_SCALE, Expression.rgba(s.r, s.g, s.b, s.alpha))
        }.toTypedArray()
        return Expression.interpolate(Expression.linear(), Expression.heatmapDensity(), *stops)
    }

    fun photoRadiusExpression(profile: HeatProfile = HeatProfile.DEFAULT): Expression {
        val stops = profile.radiusStopsDp.map { (z, r) -> Expression.stop(z, r) }.toTypedArray()
        return Expression.interpolate(Expression.linear(), Expression.zoom(), *stops)
    }

    /** GPS 专用连续半径：低缩放小像素核避免整城染红，放大后扩大像素核但地面核半径持续缩小。 */
    fun gpsRadiusExpression(profile: HeatProfile = HeatProfile.DEFAULT): Expression {
        val stops = profile.gpsRadiusStopsDp.map { (z, r) -> Expression.stop(z, r) }.toTypedArray()
        return Expression.interpolate(Expression.linear(), Expression.zoom(), *stops)
    }

    /** 保持默认 1.0；色表密度已在 photoColorExpression 内按实测核峰值缩放校准。 */
    fun photoIntensity(): Float = 1.0f

    fun photoOpacity(bright: Boolean): Float = if (bright) 0.78f else 0.82f

    fun createPhotoHeatLayer(bright: Boolean, profile: HeatProfile = HeatProfile.DEFAULT): HeatmapLayer =
        HeatmapLayer(PHOTO_HEAT_LAYER_ID, PHOTO_HEAT_SOURCE_ID).withProperties(
            PropertyFactory.heatmapColor(photoColorExpression(bright)),
            PropertyFactory.heatmapRadius(photoRadiusExpression(profile)),
            PropertyFactory.heatmapWeight(Expression.get("w")),
            PropertyFactory.heatmapIntensity(photoIntensity()),
            PropertyFactory.heatmapOpacity(photoOpacity(bright))
        )

    /** GPS 活动热力沿用主题色表与密度缩放，但使用独立的多尺度半径表；运行期只替换数据源。 */
    fun createGpsHeatLayer(bright: Boolean, profile: HeatProfile = HeatProfile.DEFAULT): HeatmapLayer =
        HeatmapLayer(GPS_HEAT_LAYER_ID, GPS_HEAT_SOURCE_ID).withProperties(
            PropertyFactory.heatmapColor(photoColorExpression(bright)),
            PropertyFactory.heatmapRadius(gpsRadiusExpression(profile)),
            PropertyFactory.heatmapWeight(Expression.get("w")),
            PropertyFactory.heatmapIntensity(photoIntensity()),
            PropertyFactory.heatmapOpacity(photoOpacity(bright))
        )

    /** Compose 图例色带：取共享色表中密度 ≥0.18 的颜色（不透明版本），顺序由低到高。 */
    fun photoLegendColors(bright: Boolean): List<Int> =
        photoStops(bright).filter { it.density >= 0.18 }.map { s ->
            (0xFF shl 24) or (s.r shl 16) or (s.g shl 8) or s.b
        }

    fun activityLegendColors(bright: Boolean): List<Int> = photoLegendColors(bright)
}