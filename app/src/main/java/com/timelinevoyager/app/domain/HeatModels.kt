// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

/** 热力模式：默认 OFF；H3 / 照片 / GPS 活动三种。 */
enum class HeatMode(val key: String) {
    OFF("off"),
    H3("h3"),
    PHOTO("photo"),
    GPS("gps");

    companion object {
        fun fromKey(raw: String?): HeatMode = entries.firstOrNull { it.key == raw } ?: OFF

        /** 启动时不自动开启，只记住用户上次选择过的可用模式（H3 / PHOTO / GPS），默认 H3。 */
        fun remembered(raw: String?): HeatMode = when (raw) {
            H3.key -> H3
            PHOTO.key -> PHOTO
            GPS.key -> GPS
            else -> H3
        }
    }
}

/** 缩放聚合档位：WORLD z<5，REGION 5≤z<8，CITY 8≤z<11，STREET z≥11。 */
enum class HeatBand(val key: String) {
    WORLD("world"),
    REGION("region"),
    CITY("city"),
    STREET("street");

    companion object {
        fun forZoom(zoom: Double): HeatBand = when {
            zoom < 5.0 -> WORLD
            zoom < 8.0 -> REGION
            zoom < 11.0 -> CITY
            else -> STREET
        }
    }
}

/** 当前视野照片统计：原始有效照片数量与日期跨度；不受聚合、软权重上限影响。 */
data class HeatViewportStats(
    val rawCount: Int = 0,
    val earliestMs: Long? = null,
    val latestMs: Long? = null
)