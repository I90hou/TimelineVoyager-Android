// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

/** 日时间轴行程/地点分类配色：时间轴列表标记与地图高亮共用同一套颜色。 */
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

    /**
     * 地点编号对应分类色：与行程共用同一色板，但错开 3 位取色，
     * 避免同一天“地点 1”和“行程 1”使用相同颜色而难以区分。
     */
    fun placeHexFor(placeNumber: Int): String = hexFor(placeNumber + 3)
}
