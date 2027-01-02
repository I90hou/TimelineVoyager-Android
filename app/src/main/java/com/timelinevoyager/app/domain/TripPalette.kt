// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

/** 日时间轴行程分类配色：时间轴列表圆点与地图行程路线共用同一套颜色。 */
object TripPalette {
    const val STAY_COLOR = "#A8C7FA"
    private val COLORS = listOf(
        "#A8C7FA", // 蓝
        "#7CD4FD", // 青
        "#8BE28B", // 绿
        "#FFB020", // 琥珀
        "#CE93D8", // 紫
        "#FF8A80"  // 珊瑚
    )

    fun hexFor(tripNumber: Int): String {
        val index = ((tripNumber - 1) % COLORS.size + COLORS.size) % COLORS.size
        return COLORS[index]
    }
}
