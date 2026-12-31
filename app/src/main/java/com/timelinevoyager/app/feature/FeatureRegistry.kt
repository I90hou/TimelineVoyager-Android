// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.feature

import com.timelinevoyager.app.BuildConfig
import com.timelinevoyager.app.feature.gpstracker.DefaultGpsTrackerFeature

/**
 * 功能插件装配入口。
 * 通过 Gradle 属性 `-PgpsTracker=false`（或 BuildConfig.GPS_TRACKER_ENABLED=false）可整体关闭 GPS TRACK：
 * 核心仍能查看地图/历史轨迹，但不会创建 GPS 控制器、显示记录按钮或启动前台定位服务。
 */
object FeatureRegistry {
    fun createGpsTracker(host: GpsTrackerHost): GpsTrackerFeature? =
        createGpsTracker(host, BuildConfig.GPS_TRACKER_ENABLED)

    fun createGpsTracker(host: GpsTrackerHost, enabled: Boolean): GpsTrackerFeature? =
        if (enabled) DefaultGpsTrackerFeature(host) else null
}
