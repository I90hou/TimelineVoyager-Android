// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

/** 开屏与回到前台定位使用的缩放级别：定位到当前位置并缩放到 12 级。 */
const val STARTUP_DISTRICT_ZOOM = 12.0

/** 启动或回到前台时的首屏取景计划：有周边轨迹时框选范围，否则只定位到当前位置。 */
data class StartupMapFit(
    val bounds: GeoBounds?,
    val fallbackZoom: Double,
    val nearbyCount: Int
)

fun planStartupMapFit(
    currentLat: Double,
    currentLng: Double,
    points: Collection<com.timelinevoyager.app.data.TrackPoint>,
    radiusKm: Double = 2.0,
    fallbackZoom: Double = 15.0
): StartupMapFit {
    if (!currentLat.isFinite() || !currentLng.isFinite()) {
        return StartupMapFit(bounds = null, fallbackZoom = fallbackZoom, nearbyCount = 0)
    }
    var minLat = currentLat
    var maxLat = currentLat
    var minLng = currentLng
    var maxLng = currentLng
    var count = 0
    for (point in points) {
        if (!point.lat.isFinite() || !point.lng.isFinite()) continue
        if (haversineKm(currentLat, currentLng, point.lat, point.lng) > radiusKm) continue
        count++
        if (point.lat < minLat) minLat = point.lat
        if (point.lat > maxLat) maxLat = point.lat
        if (point.lng < minLng) minLng = point.lng
        if (point.lng > maxLng) maxLng = point.lng
    }
    return if (count == 0) {
        StartupMapFit(bounds = null, fallbackZoom = fallbackZoom, nearbyCount = 0)
    } else {
        StartupMapFit(
            bounds = GeoBounds(minLat = minLat, maxLat = maxLat, minLng = minLng, maxLng = maxLng),
            fallbackZoom = fallbackZoom,
            nearbyCount = count
        )
    }
}
