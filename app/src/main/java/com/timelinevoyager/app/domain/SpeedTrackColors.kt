// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

import kotlin.math.max

/**
 * 轨迹速度着色：以用户自定义速度区间为边界，区间内再按速度细分 3 档渐变。
 * 例如默认“车辆 8–80 km/h”会从琥珀过渡到橙红，避免整段驾驶只有一种颜色。
 * 调色板固定，不随主题或壁纸变化；[ZONE_STEPS] 预计算避免逐段创建颜色字符串。
 */
object SpeedTrackColors {
    /** 无法判断速度或没有可用速度区间时的常规轨迹颜色。 */
    const val BASE = "#A8C7FA"

    private val PALETTE = listOf(
        "#8FA3B8", // 低速 / 静止：灰蓝，避免把停留画成高亮
        "#57D68D", // 步行 / 慢行：绿
        "#FFC857", // 常规车辆：琥珀
        "#FF6B6B", // 高铁 / 飞机：珊瑚红
        "#4DD0E1",
        "#FF9F43",
        "#E879F9",
        "#A3E635",
        "#60A5FA",
        "#FB7185",
        "#FACC15",
        "#2DD4BF"
    )

    private const val STEPS_PER_ZONE = 3

    /** 每个区间 3 个渐变步进：区间色 → 下一档区间色；最后一个区间用同色提亮。 */
    private val ZONE_STEPS: List<List<String>> = PALETTE.indices.map { i ->
        val start = hexToRgb(PALETTE[i])
        val end = if (i < PALETTE.lastIndex) hexToRgb(PALETTE[i + 1]) else lighten(start, 0.42)
        (0 until STEPS_PER_ZONE).map { step ->
            blendRgb(start, end, step.toDouble() / (STEPS_PER_ZONE - 1))
        }
    }

    fun colorForSpeed(zones: List<SpeedZone>, kmh: Double): String {
        if (zones.isEmpty()) return BASE
        val zi = SamplingZones.zoneIndexForSpeed(zones, kmh).coerceIn(0, zones.lastIndex)
        val zone = zones[zi]
        val span = when {
            zone.maxKmh != null && zone.maxKmh > zone.minKmh -> zone.maxKmh - zone.minKmh
            // 最后一档不设上限：以区间下限的 1.5 倍作为渐变跨度（至少 20 km/h），避免高速全部同色。
            else -> max(20.0, zone.minKmh * 1.5)
        }
        val t = if (span > 0.0) ((kmh - zone.minKmh) / span).coerceIn(0.0, 1.0) else 0.0
        val step = (t * STEPS_PER_ZONE).toInt().coerceIn(0, STEPS_PER_ZONE - 1)
        return ZONE_STEPS[zi % ZONE_STEPS.size][step]
    }

    fun colorForZone(index: Int): String {
        if (index < 0) return BASE
        return PALETTE[index % PALETTE.size]
    }

    private fun hexToRgb(hex: String): IntArray {
        val v = hex.removePrefix("#").toInt(16)
        return intArrayOf((v shr 16) and 0xFF, (v shr 8) and 0xFF, v and 0xFF)
    }

    private fun blendRgb(a: IntArray, b: IntArray, t: Double): String {
        val r = (a[0] + (b[0] - a[0]) * t).toInt().coerceIn(0, 255)
        val g = (a[1] + (b[1] - a[1]) * t).toInt().coerceIn(0, 255)
        val bl = (a[2] + (b[2] - a[2]) * t).toInt().coerceIn(0, 255)
        return "#" + toHex(r) + toHex(g) + toHex(bl)
    }

    private fun lighten(c: IntArray, amount: Double): IntArray = intArrayOf(
        (c[0] + (255 - c[0]) * amount).toInt().coerceIn(0, 255),
        (c[1] + (255 - c[1]) * amount).toInt().coerceIn(0, 255),
        (c[2] + (255 - c[2]) * amount).toInt().coerceIn(0, 255)
    )

    private fun toHex(v: Int): String = v.toString(16).padStart(2, '0')
}
