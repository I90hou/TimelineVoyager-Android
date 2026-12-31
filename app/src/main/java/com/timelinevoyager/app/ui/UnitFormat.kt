// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.ui

import androidx.compose.runtime.compositionLocalOf
import java.text.NumberFormat
import java.util.Locale

/** 显示单位制：metric（公制 km、m）/ imperial（英制 mi、ft）；速度单位跟随距离单位自动切换。 */
const val UNIT_SYSTEM_METRIC = "metric"
const val UNIT_SYSTEM_IMPERIAL = "imperial"

val LocalUnitSystem = compositionLocalOf { UNIT_SYSTEM_METRIC }

fun isImperialUnit(unitSystem: String): Boolean = unitSystem == UNIT_SYSTEM_IMPERIAL

private const val KM_PER_MILE = 1.609344
private const val METERS_PER_FOOT = 0.3048

/** 距离显示：公里值按单位制转成 km（公制）或 mi（英制）；<100 保留 1 位小数，≥100 取整。 */
fun formatDistance(km: Double, unitSystem: String): String {
    if (!km.isFinite() || km <= 0.0) return "0"
    val v = if (isImperialUnit(unitSystem)) km / KM_PER_MILE else km
    return if (v >= 100.0) NumberFormat.getIntegerInstance(Locale.US).format(Math.round(v))
    else String.format(Locale.US, "%.1f", v)
}

fun distanceUnitLabel(unitSystem: String): String = if (isImperialUnit(unitSystem)) "mi" else "km"

/** 速度显示：km/h 值按单位制转成 km/h（公制）或 mph（英制），始终跟随距离单位。 */
fun formatSpeed(kmh: Double, unitSystem: String): String {
    if (!kmh.isFinite() || kmh <= 0.0) return "0"
    val v = if (isImperialUnit(unitSystem)) kmh / KM_PER_MILE else kmh
    return String.format(Locale.US, "%.1f", v)
}

fun speedUnitLabel(unitSystem: String): String = if (isImperialUnit(unitSystem)) "mph" else "km/h"

/** 小长度显示：米值按单位制转成 m（公制）或 ft（英制），取整。 */
fun formatLength(meters: Double, unitSystem: String): String {
    if (!meters.isFinite() || meters <= 0.0) return "0"
    val v = if (isImperialUnit(unitSystem)) meters / METERS_PER_FOOT else meters
    return String.format(Locale.US, "%.0f", v)
}

fun lengthUnitLabel(unitSystem: String): String = if (isImperialUnit(unitSystem)) "ft" else "m"
