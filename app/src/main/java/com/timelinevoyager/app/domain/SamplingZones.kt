// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.round

/** 采样模式：动态速度区间（默认）或保留的固定档位。 */
enum class SamplingMode { DYNAMIC, FIXED }

/**
 * 一个速度区间及其采样参数。速度单位统一为 km/h。
 * 区间语义为 [minKmh, maxKmh)；maxKmh 为 null 表示不设上限的兜底区间（只允许出现在最后一档）。
 */
data class SpeedZone(
    val minKmh: Double,
    val maxKmh: Double?,
    val intervalSeconds: Int,
    val minDistanceMeters: Int,
    val maxAccuracyMeters: Int,
    val name: String = ""
) {
    val intervalMs: Long get() = intervalSeconds * 1000L
    val upperKmh: Double get() = maxKmh ?: Double.POSITIVE_INFINITY
    val isTop: Boolean get() = maxKmh == null
    val rangeLabel: String
        get() = if (maxKmh == null) "${SamplingZones.fmt(minKmh)} km/h 以上"
        else "${SamplingZones.fmt(minKmh)}–${SamplingZones.fmt(maxKmh)} km/h"
    val label: String
        get() = name.trim().takeIf { it.isNotEmpty() } ?: rangeLabel

    fun contains(kmh: Double): Boolean = kmh >= minKmh && kmh < upperKmh
}

/** 一次定位请求与记录过滤实际使用的策略快照。 */
data class SamplingStrategy(
    val id: String,
    val label: String,
    val intervalSeconds: Int,
    val minDistanceMeters: Int,
    val maxAccuracyMeters: Int,
    val preferGpsProvider: Boolean = false,
    val zoneIndex: Int? = null,
    val isProbe: Boolean = false
) {
    val intervalMs: Long get() = intervalSeconds * 1000L
    val summary: String
        get() = when {
            isProbe -> "确认 $label"
            id == "stationary" -> "静止 · ${intervalSeconds}秒"
            id == "high_accuracy" -> "高精度 · ${intervalSeconds}秒"
            else -> "$label · ${intervalSeconds}秒"
        }
}

data class DynamicSamplingConfig(
    val mode: SamplingMode = SamplingMode.DYNAMIC,
    val zones: List<SpeedZone> = SamplingZones.defaults(),
    /** 徒步高精度会话开关（仅会话期生效，不随设置持久化）。 */
    val hikeHighAccuracyMode: Boolean = false,
    val fixedProfileId: String = "balanced",
    val fixedIntervalSeconds: Int = 10,
    val fixedMinDistanceMeters: Int = 10,
    val fixedMaxAccuracyMeters: Int = 100,
    val fixedPreferGpsProvider: Boolean = false
) {
    val safeZones: List<SpeedZone>
        get() = zones.takeIf { SamplingZones.validate(it).isEmpty() } ?: SamplingZones.defaults()

    val highAccuracyStrategy: SamplingStrategy
        get() = SamplingStrategy(
            id = "high_accuracy", label = "高精度",
            intervalSeconds = 5, minDistanceMeters = 0, maxAccuracyMeters = 50,
            preferGpsProvider = false // fused 优先：后台/锁屏由系统统一调度，GPS 作为回退
        )

    /** 徒步高精度会话中的静止策略：仍保持高精度，但降频到 30 秒。 */
    val hikeStationaryStrategy: SamplingStrategy
        get() = SamplingStrategy(
            id = "stationary", label = "静止",
            intervalSeconds = 30, minDistanceMeters = 0, maxAccuracyMeters = highAccuracyStrategy.maxAccuracyMeters,
            preferGpsProvider = false
        )

    fun zoneStrategy(index: Int): SamplingStrategy {
        val zones = safeZones
        val i = index.coerceIn(0, zones.lastIndex)
        val zone = zones[i]
        return SamplingStrategy(
            id = "zone:$i", label = zone.label,
            intervalSeconds = zone.intervalSeconds,
            minDistanceMeters = zone.minDistanceMeters,
            maxAccuracyMeters = zone.maxAccuracyMeters,
            // 实机验证：直接向 gps 提供者注册监听时，锁屏/后台会长时间收不到回调；改为 fused 优先
            //（Android 12+ 的 fused 由系统/GMS 调度，并从 GNSS 透传速度与速度精度），fused 不可用时回退 GPS。
            preferGpsProvider = false,
            zoneIndex = i
        )
    }

    /** 静止策略：优先级高于普通低速区间，固定不按最小距离过滤以低频维持轨迹连续性。 */
    val stationaryStrategy: SamplingStrategy
        get() {
            val base = safeZones.first()
            val interval = base.intervalSeconds.coerceIn(
                SamplingZones.MIN_STATIONARY_INTERVAL_SECONDS,
                SamplingZones.MAX_STATIONARY_INTERVAL_SECONDS
            )
            return SamplingStrategy(
                id = "stationary", label = "静止",
                intervalSeconds = interval,
                minDistanceMeters = 0,
                maxAccuracyMeters = base.maxAccuracyMeters,
                preferGpsProvider = false // 静止/后台场景尤其不能直连 gps 提供者
            )
        }

    fun fixedStrategy(): SamplingStrategy {
        if (fixedProfileId == "precise" || fixedPreferGpsProvider) {
            return highAccuracyStrategy.copy(
                id = "high_accuracy",
                intervalSeconds = fixedIntervalSeconds.coerceIn(1, 3600),
                minDistanceMeters = fixedMinDistanceMeters.coerceAtLeast(0),
                maxAccuracyMeters = fixedMaxAccuracyMeters.coerceAtLeast(1)
            )
        }
        val label = when (fixedProfileId) {
            "sparse" -> "低频"
            "custom" -> "自定义"
            else -> "平衡"
        }
        return SamplingStrategy(
            id = "fixed:$fixedProfileId", label = label,
            intervalSeconds = fixedIntervalSeconds.coerceIn(1, 3600),
            minDistanceMeters = fixedMinDistanceMeters.coerceAtLeast(0),
            maxAccuracyMeters = fixedMaxAccuracyMeters.coerceAtLeast(1)
        )
    }

    /** 当前模式下全部可能策略里最宽松的精度上限，用于第一道硬过滤（不会因未启用的固定档位而放宽动态模式）。 */
    val maxAccuracyLimit: Int
        get() = maxOf(
            safeZones.maxOf { it.maxAccuracyMeters },
            highAccuracyStrategy.maxAccuracyMeters,
            if (hikeHighAccuracyMode) hikeStationaryStrategy.maxAccuracyMeters else 0,
            if (mode == SamplingMode.FIXED) fixedStrategy().maxAccuracyMeters else 0
        )
}

/** 速度区间配置的默认值、校验、增删与 JSON 持久化。 */
object SamplingZones {
    const val MAX_ZONES = 12
    const val MIN_STATIONARY_INTERVAL_SECONDS = 60
    const val MAX_STATIONARY_INTERVAL_SECONDS = 300
    const val MAX_INTERVAL_SECONDS = 3600
    const val MAX_MIN_DISTANCE_METERS = 1000
    const val MAX_ACCURACY_LIMIT_METERS = 1000
    private const val EPS = 1e-6

    val DEFAULT_ZONES: List<SpeedZone> = listOf(
        SpeedZone(0.0, 3.0, 60, 5, 50, name = "静止"),
        SpeedZone(3.0, 8.0, 30, 2, 30, name = "步行"),
        SpeedZone(8.0, 80.0, 10, 0, 30, name = "车辆"),
        SpeedZone(80.0, null, 5, 0, 50, name = "高铁飞机")
    )

    fun defaults(): List<SpeedZone> = DEFAULT_ZONES.toList()

    fun fmt(v: Double): String {
        if (!v.isFinite()) return "不限"
        val rounded = round(v * 100.0) / 100.0
        return if (abs(rounded - rounded.toLong().toDouble()) < 1e-9) rounded.toLong().toString() else rounded.toString()
    }

    /** 校验配置，返回面向用户的中文错误列表；空列表表示有效。 */
    fun validate(zones: List<SpeedZone>): List<String> {
        val errors = ArrayList<String>()
        if (zones.isEmpty()) {
            errors.add("至少需要配置 1 个速度区间")
            return errors
        }
        if (zones.size > MAX_ZONES) errors.add("速度区间最多 $MAX_ZONES 个")
        val first = zones.first()
        if (!first.minKmh.isFinite() || abs(first.minKmh) > EPS) {
            errors.add("第 1 档速度下限必须为 0 km/h，以覆盖完整速度范围")
        }
        zones.forEachIndexed { i, z ->
            val n = i + 1
            if (!z.minKmh.isFinite() || z.minKmh < 0.0) errors.add("第 $n 档速度下限必须为不小于 0 的有限数字")
            if (z.intervalSeconds !in 1..MAX_INTERVAL_SECONDS) {
                errors.add("第 $n 档采样间隔必须在 1–$MAX_INTERVAL_SECONDS 秒之间")
            }
            if (z.minDistanceMeters < 0 || z.minDistanceMeters > MAX_MIN_DISTANCE_METERS) {
                errors.add("第 $n 档最小移动距离必须在 0–$MAX_MIN_DISTANCE_METERS 米之间")
            }
            if (z.maxAccuracyMeters !in 1..MAX_ACCURACY_LIMIT_METERS) {
                errors.add("第 $n 档最大允许误差必须在 1–$MAX_ACCURACY_LIMIT_METERS 米之间")
            }
            val isLast = i == zones.lastIndex
            if (isLast) {
                if (z.maxKmh != null) errors.add("最后一档必须是不设上限的兜底区间")
            } else {
                val maxKmh = z.maxKmh
                if (maxKmh == null) {
                    errors.add("只有最后一档可以是不设上限的兜底区间")
                } else if (!maxKmh.isFinite() || maxKmh <= z.minKmh + EPS) {
                    errors.add("第 $n 档速度上限必须大于下限")
                }
            }
        }
        for (i in 0 until zones.lastIndex) {
            val curMax = zones[i].maxKmh ?: continue
            val nextMin = zones[i + 1].minKmh
            if (!curMax.isFinite() || !nextMin.isFinite()) continue
            if (curMax > nextMin + EPS) {
                errors.add("第 ${i + 1} 档与第 ${i + 2} 档速度区间重叠")
            } else if (curMax < nextMin - EPS) {
                errors.add("第 ${i + 1} 档与第 ${i + 2} 档之间存在速度区间缺口")
            }
        }
        return errors
    }

    /** 速度落在哪个区间；下限包含、上限不包含。 */
    fun zoneIndexForSpeed(zones: List<SpeedZone>, kmh: Double): Int {
        if (zones.isEmpty()) return 0
        for (i in zones.indices) {
            val z = zones[i]
            if (kmh < z.upperKmh) return i
        }
        return zones.lastIndex
    }

    fun toJson(zones: List<SpeedZone>): String {
        val arr = JSONArray()
        zones.forEach { z ->
            arr.put(JSONObject().apply {
                put("minKmh", z.minKmh)
                if (z.maxKmh == null) put("maxKmh", JSONObject.NULL) else put("maxKmh", z.maxKmh)
                put("intervalSeconds", z.intervalSeconds)
                put("minDistanceMeters", z.minDistanceMeters)
                put("maxAccuracyMeters", z.maxAccuracyMeters)
                put("name", z.name.trim())
            })
        }
        return arr.toString()
    }

    /** 读取持久化配置；空值、损坏或校验失败时回退到默认配置，保证服务不会崩溃。 */
    fun fromStored(raw: String?): List<SpeedZone> {
        if (raw.isNullOrBlank()) return defaults()
        val parsed = parse(raw) ?: return defaults()
        return if (validate(parsed).isEmpty()) parsed else defaults()
    }

    fun parse(raw: String?): List<SpeedZone>? {
        if (raw.isNullOrBlank()) return null
        return try {
            val arr = JSONArray(raw)
            if (arr.length() == 0) return null
            val out = ArrayList<SpeedZone>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val maxRaw = if (o.isNull("maxKmh")) null else o.optDouble("maxKmh", Double.NaN).takeIf { it.isFinite() }
                out.add(
                    SpeedZone(
                        minKmh = o.getDouble("minKmh"),
                        maxKmh = maxRaw,
                        intervalSeconds = o.getInt("intervalSeconds"),
                        minDistanceMeters = o.getInt("minDistanceMeters"),
                        maxAccuracyMeters = o.getInt("maxAccuracyMeters"),
                        name = o.optString("name", "").trim().take(24)
                    )
                )
            }
            out
        } catch (_: Throwable) {
            null
        }
    }

    /** 在兜底区间前拆分出一个新区间，保持 0 起始与连续覆盖。 */
    fun addZone(zones: List<SpeedZone>): List<SpeedZone> {
        if (zones.isEmpty()) return defaults()
        if (zones.size >= MAX_ZONES) return zones
        val last = zones.last()
        val boundary = if (last.minKmh <= 0.0) 5.0 else {
            val step = max(5.0, last.minKmh * 0.25)
            round((last.minKmh + step) * 10.0) / 10.0
        }
        val splitAt = max(boundary, last.minKmh + 0.5)
        val newZone = last.copy(minKmh = last.minKmh, maxKmh = splitAt)
        val newTop = last.copy(minKmh = splitAt, maxKmh = null, name = "")
        return zones.dropLast(1) + newZone + newTop
    }

    /** 删除一个区间并把速度范围合并到相邻区间，保持连续覆盖。 */
    fun removeZone(zones: List<SpeedZone>, index: Int): List<SpeedZone> {
        if (zones.size <= 1 || index !in zones.indices) return zones
        val list = zones.toMutableList()
        when {
            index == 0 -> {
                val next = list[1]
                list[1] = next.copy(minKmh = 0.0)
                list.removeAt(0)
            }
            index == list.lastIndex -> {
                val prev = list[index - 1]
                list[index - 1] = prev.copy(maxKmh = null)
                list.removeAt(index)
            }
            else -> {
                val prev = list[index - 1]
                val removed = list[index]
                list[index - 1] = prev.copy(maxKmh = removed.maxKmh)
                list.removeAt(index)
            }
        }
        return list
    }
}