// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * 回放路径规划：只保留带时间戳且连续的轨迹段。
 * - 相邻点时间间隔超过 30 分钟、速度超过 950km/h 或异常漂移视为断点；
 * - 单点断段及少于 [MIN_RUN_POINTS] 个点的碎片段不参与回放，避免回放在多个离散点之间闪跳；
 * - 长空闲间隔在回放时间轴上压缩，段内按时间连续插值，避免位置突然跳动。
 */
object PlaybackPath {
    private const val MAX_GAP_MS = 30 * 60 * 1000L
    private const val MAX_SPEED_KMH = 950.0
    private const val DRIFT_SPEED_KMH = 300.0
    private const val DRIFT_DIST_KM = 5.0
    private const val SAME_TIME_MAX_DIST_KM = 0.05
    private const val MAX_EFFECTIVE_GAP_MS = 120_000L
    private const val MIN_EFFECTIVE_STEP_MS = 50L
    private const val TOTAL_MS_PER_POINT = 1.5
    private const val MIN_TOTAL_MS = 8_000L
    private const val MAX_TOTAL_MS = 90_000L
    private const val MIN_RUN_MS = 350L
    private const val MAX_RUN_MS = 12_000L
    private const val MIN_RUN_POINTS = 5
    private const val MAX_RUNS = 800

    data class PlaybackRun(
        val points: List<TrackPoint>,
        val cumulativeMs: LongArray,
        val durationMs: Long
    ) {
        val effectiveSpanMs: Long get() = cumulativeMs.lastOrNull() ?: 0L

        /** fraction 0..1 映射到按有效时间推进的路径位置。 */
        fun sample(fraction: Double): TrackPoint {
            if (points.size == 1) return points[0]
            val f = fraction.coerceIn(0.0, 1.0)
            val target = effectiveSpanMs * f
            var lo = 0
            var hi = points.size - 1
            while (lo + 1 < hi) {
                val mid = (lo + hi) ushr 1
                if (cumulativeMs[mid] <= target) lo = mid else hi = mid
            }
            val a = points[lo]
            val b = points[lo + 1]
            val span = cumulativeMs[lo + 1] - cumulativeMs[lo]
            val t = if (span > 0L) ((target - cumulativeMs[lo]).toDouble() / span).coerceIn(0.0, 1.0) else 0.0
            val ta = a.time
            val tb = b.time
            val time = if (ta != null && tb != null) ta + ((tb - ta) * t).roundToLong() else ta
            return TrackPoint(
                lat = a.lat + (b.lat - a.lat) * t,
                lng = a.lng + (b.lng - a.lng) * t,
                time = time
            )
        }
    }

    fun build(points: List<TrackPoint>): List<PlaybackRun> {
        // 只回放真实轨迹；照片 EXIF 定位点与手动到访点不参与回放
        val timed = points.filter { it.time != null && !it.isDiscrete }.sortedBy { it.time }
        if (timed.size < 2) return emptyList()
        val rawRuns = ArrayList<List<TrackPoint>>()
        var cur = ArrayList<TrackPoint>()
        cur.add(timed[0])
        for (i in 1 until timed.size) {
            if (isContinuous(timed[i - 1], timed[i])) {
                cur.add(timed[i])
            } else {
                if (cur.size >= MIN_RUN_POINTS) rawRuns.add(cur)
                cur = ArrayList<TrackPoint>()
                cur.add(timed[i])
            }
        }
        if (cur.size >= MIN_RUN_POINTS) rawRuns.add(cur)
        if (rawRuns.isEmpty()) return emptyList()

        val runs = if (rawRuns.size <= MAX_RUNS) rawRuns else {
            val selected = ArrayList<List<TrackPoint>>(MAX_RUNS)
            for (i in 0 until MAX_RUNS) {
                val idx = (i.toLong() * (rawRuns.size - 1) / (MAX_RUNS - 1)).toInt()
                selected.add(rawRuns[idx])
            }
            selected
        }

        val effSpans = LongArray(runs.size) { idx ->
            val run = runs[idx]
            var s = 0L
            for (i in 1 until run.size) {
                val dt = (run[i].time ?: 0L) - (run[i - 1].time ?: 0L)
                s += dt.coerceIn(MIN_EFFECTIVE_STEP_MS, MAX_EFFECTIVE_GAP_MS)
            }
            max(s, MIN_EFFECTIVE_STEP_MS)
        }
        val totalEff = effSpans.sum().coerceAtLeast(1L)
        val target = (timed.size * TOTAL_MS_PER_POINT).roundToLong().coerceIn(MIN_TOTAL_MS, MAX_TOTAL_MS)
        val budget = max(target, runs.size * MIN_RUN_MS)

        return runs.mapIndexed { idx, run ->
            val cumulative = LongArray(run.size)
            var acc = 0L
            for (i in 1 until run.size) {
                val dt = (run[i].time ?: 0L) - (run[i - 1].time ?: 0L)
                acc += dt.coerceIn(MIN_EFFECTIVE_STEP_MS, MAX_EFFECTIVE_GAP_MS)
                cumulative[i] = acc
            }
            val share = (budget.toDouble() * effSpans[idx] / totalEff).roundToLong()
            val duration = share.coerceIn(MIN_RUN_MS, min(MAX_RUN_MS, max(MIN_RUN_MS, budget)))
            PlaybackRun(points = run, cumulativeMs = cumulative, durationMs = duration)
        }
    }

    private fun isContinuous(a: TrackPoint, b: TrackPoint): Boolean {
        if (a.isDiscrete || b.isDiscrete) return false
        if (a.segment != b.segment) return false
        val t1 = a.time ?: return false
        val t2 = b.time ?: return false
        if (t2 < t1) return false
        val dist = haversineKm(a.lat, a.lng, b.lat, b.lng)
        val dt = t2 - t1
        if (dt == 0L) return dist <= SAME_TIME_MAX_DIST_KM
        if (dt > MAX_GAP_MS) return false
        val speed = dist / (dt / 3600000.0)
        if (speed > MAX_SPEED_KMH) return false
        if (speed > DRIFT_SPEED_KMH && dist < DRIFT_DIST_KM) return false
        return true
    }
}
