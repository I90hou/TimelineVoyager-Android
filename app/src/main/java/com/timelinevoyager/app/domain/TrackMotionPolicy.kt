// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import kotlin.math.cos
import kotlin.math.hypot

/**
 * 轨迹后处理共用的速度与漂移判据。
 *
 * 高速段（高铁 300–360 km/h、飞机约 900 km/h 及顺风巡航）在 5 秒采样下每步位移通常不足 5 km，
 * 不能仅凭“速度 > 300 且位移 < 5 km”就判为漂移。这里改为连续性判据：
 * 高速单步先保留，只有下一段无法延续（方向反转、速度明显不一致）时才剔除该点。
 */
object TrackMotionPolicy {
    const val HIGH_SPEED_KMH = 300.0
    const val DRIFT_MIN_DIST_KM = 5.0
    /** 民航强顺风巡航上限；高于此值视为不可能速度跳点。 */
    const val MAX_SPEED_KMH = 1200.0

    private const val MIN_CONTINUATION_SPEED_RATIO = 0.4
    private const val MAX_CONTINUATION_SPEED_RATIO = 2.5
    private const val MIN_CONTINUATION_COS = 0.5

    data class Step(
        val dtMs: Long,
        val distKm: Double,
        val speedKmh: Double,
        val dx: Double,
        val dy: Double
    )

    fun step(aLat: Double, aLng: Double, aTime: Long?, bLat: Double, bLng: Double, bTime: Long?): Step? {
        if (aTime == null || bTime == null || bTime <= aTime) return null
        val dtMs = bTime - aTime
        val distKm = haversineKm(aLat, aLng, bLat, bLng)
        val speedKmh = distKm / (dtMs / 3_600_000.0)
        val midLatRad = Math.toRadians((aLat + bLat) / 2.0)
        val dx = (bLng - aLng) * cos(midLatRad)
        val dy = bLat - aLat
        return Step(dtMs, distKm, speedKmh, dx, dy)
    }

    fun step(a: TrackPoint, b: TrackPoint): Step? =
        step(a.lat, a.lng, a.time, b.lat, b.lng, b.time)

    fun isDriftCandidate(step: Step): Boolean =
        step.speedKmh > HIGH_SPEED_KMH && step.distKm < DRIFT_MIN_DIST_KM

    fun isExtreme(step: Step): Boolean = step.speedKmh > MAX_SPEED_KMH

    /** 后一段是否延续了前一段的高速运动：方向大致一致且速度处于同一量级。 */
    fun continues(previous: Step, next: Step): Boolean {
        if (previous.speedKmh <= 0.0 || next.speedKmh <= 0.0) return false
        if (next.speedKmh > MAX_SPEED_KMH) return false
        val ratio = next.speedKmh / previous.speedKmh
        if (ratio < MIN_CONTINUATION_SPEED_RATIO || ratio > MAX_CONTINUATION_SPEED_RATIO) return false
        val n1 = hypot(previous.dx, previous.dy)
        val n2 = hypot(next.dx, next.dy)
        if (n1 <= 0.0 || n2 <= 0.0) return false
        val cosAngle = (previous.dx * next.dx + previous.dy * next.dy) / (n1 * n2)
        return cosAngle >= MIN_CONTINUATION_COS
    }

    /**
     * 判断中间点是否为应剔除的高速漂移点。
     * 前一步触发高速/极端速度风险，且后一步不能延续（方向反转、明显减速等）时剔除中间点。
     * 超过物理上限的跳点无论后一步如何都视为漂移。
     */
    fun isDriftMiddle(
        aLat: Double, aLng: Double, aTime: Long?,
        bLat: Double, bLng: Double, bTime: Long?,
        cLat: Double, cLng: Double, cTime: Long?
    ): Boolean {
        val incoming = step(aLat, aLng, aTime, bLat, bLng, bTime) ?: return false
        val outgoing = step(bLat, bLng, bTime, cLat, cLng, cTime) ?: return false
        if (isExtreme(incoming)) return true
        if (!isDriftCandidate(incoming)) return false
        return !continues(incoming, outgoing)
    }

    fun isDriftMiddle(a: TrackPoint, b: TrackPoint, c: TrackPoint): Boolean =
        isDriftMiddle(a.lat, a.lng, a.time, b.lat, b.lng, b.time, c.lat, c.lng, c.time)

    /**
     * 在不跨越分段（以及调用方指定的其他硬边界）的前提下剔除高速漂移点。
     * 末尾无法由下一步确认的高速点会保留，避免误删真实高速段的终点。
     */
    fun filterDrift(
        points: List<TrackPoint>,
        sameContext: (TrackPoint, TrackPoint) -> Boolean = { a, b -> a.segment == b.segment }
    ): List<TrackPoint> {
        if (points.size < 3) return points
        val out = ArrayList<TrackPoint>(points.size)
        for (p in points) {
            out.add(p)
            while (out.size >= 3) {
                val n = out.size
                val a = out[n - 3]
                val b = out[n - 2]
                val c = out[n - 1]
                if (!sameContext(a, b) || !sameContext(b, c)) break
                if (isDriftMiddle(a, b, c)) out.removeAt(n - 2) else break
            }
        }
        return out
    }
}
