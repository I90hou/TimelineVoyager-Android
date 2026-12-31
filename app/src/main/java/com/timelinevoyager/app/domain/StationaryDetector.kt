// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

import kotlin.math.max

/** 内置静止识别的持久状态；速度不可靠时仍可凭时间与位移漂移容差判断。 */
data class StationaryDetectorState(
    val active: Boolean = false,
    val sinceMs: Long = 0L,
    val anchorLat: Double? = null,
    val anchorLng: Double? = null,
    val exitCount: Int = 0,
    val stillSinceMs: Long = 0L,
    val stillAnchorLat: Double? = null,
    val stillAnchorLng: Double? = null,
    val stillAnchorAccuracy: Double = 0.0,
    val outsideCount: Int = 0
)

data class StationaryDetectorResult(
    val state: StationaryDetectorState,
    val entered: Boolean = false,
    val exited: Boolean = false
)

/**
 * 静止识别纯状态机：
 * - 进入：持续至少 [enterDurationMs] 无明显位移（相对锚点位移不超过精度/漂移容差）且平滑速度不高于 [enterSpeedKmh]；
 * - 退出：连续 2 个定位显示可靠平滑速度不低于 [exitSpeedKmh]，或连续 2 个定位相对锚点位移超过退出容差；
 *   极大位移（超过 max(100m, 4×精度)）立即退出，避免离开静止后的第一点被确认窗口拖延；
 * - 普通单点坐标差不退出，容差随定位精度放大，避免 GPS 漂移导致误判或锁定。
 */
class StationaryDetector(
    private val enterDurationMs: Long = 120_000L,
    private val enterSpeedKmh: Double = 1.0,
    private val exitSpeedKmh: Double = 2.0,
    private val exitDistanceMeters: Double = 25.0,
    private val minToleranceMeters: Double = 15.0,
    private val confirmSamples: Int = 2,
    /** P2-4：速度不可用（无可靠 Doppler 且无位移速度）时的进入静止窗口，必须显著长于正常窗口。 */
    private val uncertainEnterDurationMs: Long = enterDurationMs * 2,
    /** 速度不可用时的容差系数，相比正常 1.5 收紧，避免慢速移动被宽容差吞掉。 */
    private val uncertainToleranceFactor: Double = 0.75,
    /** 静止中单点极大位移立即退出；同时按精度放大，避免低精度静止点误触发。 */
    private val immediateExitDistanceMeters: Double = 100.0,
    private val immediateExitAccuracyFactor: Double = 4.0
) {
    fun update(
        previous: StationaryDetectorState,
        timeMs: Long,
        lat: Double,
        lng: Double,
        accuracyMeters: Double?,
        smoothedSpeedKmh: Double?,
        speedReliable: Boolean
    ): StationaryDetectorResult {
        val accuracy = accuracyMeters?.takeIf { it.isFinite() && it > 0.0 } ?: 50.0
        val speedMoving = speedReliable && smoothedSpeedKmh != null && smoothedSpeedKmh >= exitSpeedKmh
        if (previous.active) {
            val aLat = previous.anchorLat ?: lat
            val aLng = previous.anchorLng ?: lng
            val dist = DynamicSamplingController.gpsDistanceMeters(aLat, aLng, lat, lng)
            val tolerance = max(exitDistanceMeters, max(accuracy, 20.0) * 1.5)
            val displaced = dist > tolerance
            val hardDisplaced = dist > max(immediateExitDistanceMeters, max(accuracy, 20.0) * immediateExitAccuracyFactor)
            if (hardDisplaced || speedMoving || displaced) {
                val count = if (hardDisplaced) confirmSamples else previous.exitCount + 1
                if (count >= confirmSamples) {
                    return StationaryDetectorResult(
                        state = StationaryDetectorState(
                            active = false,
                            stillSinceMs = timeMs,
                            stillAnchorLat = lat,
                            stillAnchorLng = lng,
                            stillAnchorAccuracy = accuracy,
                            outsideCount = 0,
                            exitCount = 0
                        ),
                        exited = true
                    )
                }
                return StationaryDetectorResult(previous.copy(exitCount = count))
            }
            return StationaryDetectorResult(previous.copy(exitCount = 0))
        }

        // 未处于静止：维护“疑似静止窗口”的起点锚点
        val speedKnown = speedReliable && smoothedSpeedKmh != null
        val requiredDurationMs = if (speedKnown) enterDurationMs else uncertainEnterDurationMs
        val toleranceFactor = if (speedKnown) 1.5 else uncertainToleranceFactor
        var stillSince = previous.stillSinceMs
        var stillLat = previous.stillAnchorLat
        var stillLng = previous.stillAnchorLng
        var stillAcc = previous.stillAnchorAccuracy
        var outside = previous.outsideCount
        if (stillSince <= 0L || stillLat == null || stillLng == null) {
            stillSince = timeMs
            stillLat = lat
            stillLng = lng
            stillAcc = accuracy
            outside = 0
        } else {
            val dist = DynamicSamplingController.gpsDistanceMeters(stillLat, stillLng, lat, lng)
            val tolerance = max(minToleranceMeters, max(accuracy, stillAcc) * toleranceFactor)
            val moving = speedKnown && smoothedSpeedKmh!! > enterSpeedKmh
            if (dist > tolerance) {
                outside += 1
                if (outside >= confirmSamples || moving) {
                    // 连续位移确认确实在移动：把静止候选窗口重锚到当前位置
                    stillSince = timeMs
                    stillLat = lat
                    stillLng = lng
                    stillAcc = accuracy
                    outside = 0
                }
            } else {
                outside = 0
                if (moving) {
                    stillSince = timeMs
                    stillLat = lat
                    stillLng = lng
                    stillAcc = accuracy
                }
            }
        }
        val stillLongEnough = timeMs - stillSince >= requiredDurationMs
        // P2-4：速度不可用时不能仅凭缺少速度直接进入静止；仍需严格窗口 + 收紧容差 + 零越界。
        val speedAllowsStill = !speedKnown || smoothedSpeedKmh!! < enterSpeedKmh
        if (stillLongEnough && speedAllowsStill && outside == 0) {
            return StationaryDetectorResult(
                state = StationaryDetectorState(
                    active = true,
                    sinceMs = timeMs,
                    anchorLat = stillLat,
                    anchorLng = stillLng,
                    exitCount = 0,
                    stillSinceMs = stillSince,
                    stillAnchorLat = stillLat,
                    stillAnchorLng = stillLng,
                    stillAnchorAccuracy = stillAcc,
                    outsideCount = 0
                ),
                entered = true
            )
        }
        return StationaryDetectorResult(
            previous.copy(
                active = false,
                sinceMs = 0L,
                anchorLat = null,
                anchorLng = null,
                exitCount = 0,
                stillSinceMs = stillSince,
                stillAnchorLat = stillLat,
                stillAnchorLng = stillLng,
                stillAnchorAccuracy = stillAcc,
                outsideCount = outside
            )
        )
    }
}