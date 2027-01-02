// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_GEOFENCE_PAUSE
import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.KIND_WAYPOINT
import com.timelinevoyager.app.data.TrackPoint
import java.time.ZoneId

/**
 * 时间轴分析参数（集中管理，不得散落到业务 UI）。
 *
 * 空间口径说明：
 * - [stayRadiusMeters] 是**半径**，不是直径。以停留点簇质心为圆心，所有成员点到圆心的
 *   球面距离不得超过该半径；100 米即覆盖直径 200 米的圆形区域。
 * - [minTripExtentMeters] 是候选行程包围盒对角线长度，用于过滤原地漂移，不是半径。
 * - [placeMergeRadiusMeters] 是地点编号复用的中心距离阈值（半径语义）。
 */
data class TimelineParams(
    val minStayDurationMs: Long = 15 * 60_000L,
    val stayRadiusMeters: Double = 100.0,
    val stayMaxNetDisplacementMeters: Double = 50.0,
    val maxAccuracyMeters: Double = 100.0,
    val maxGapMs: Long = 15 * 60_000L,
    val minTripExtentMeters: Double = 100.0,
    /** 异常跳变上限：需要容纳民航巡航及高空强顺风。 */
    val maxPlausibleSpeedKmh: Double = 1200.0,
    val stayMaxAverageSpeedKmh: Double = 2.0,
    val edgeTrimSpeedKmh: Double = 2.0,
    val placeMergeRadiusMeters: Double = 100.0,
    /** 跨缺口续接行程：缺口上限、缺口两端直线速度合理区间（覆盖徒步慢移到民航巡航）。 */
    val maxBridgeGapMs: Long = 60 * 60_000L,
    val bridgeMinSpeedKmh: Double = 2.0,
    val bridgeMaxSpeedKmh: Double = 1200.0,
    /** 缺口两侧同地推断停留：仅作为低置信度推断，不修改原始点、不伪造轨迹。 */
    val inferredStayEnabled: Boolean = true,
    val inferredStayMaxGapMs: Long = 12 * 60 * 60_000L,
    val inferredStaySamePlaceMeters: Double = 100.0,
    val inferredStayBoundaryAccuracyMeters: Double = 50.0,
    /** 弱信号停留判定：已知定位精度的中位数超过该值且周边有明显高速移动时，不把低速簇判为地点。 */
    val stayMaxMedianAccuracyMeters: Double = 50.0,
    val weakSignalContextWindowMs: Long = 120_000L,
    val weakSignalContextMinSpeedKmh: Double = 15.0,
    /** 簇内 Doppler 速度中位数不超过该值（m/s）时，视为有静止速度证据，保留停留。 */
    val weakSignalStationaryVelocityMps: Double = 1.0,
    /** 室内弱信号单点往返漂移：单点离前后点均超过此距离，且前后点彼此靠近、速度接近静止时剔除。 */
    val driftSpikeMinExcursionMeters: Double = 50.0,
    val driftSpikeMaxReturnGapMeters: Double = 30.0,
    val driftSpikeMaxStationaryVelocityMps: Double = 1.0
) {
    companion object {
        val DEFAULT = TimelineParams()
    }
}

enum class TimelineStatus { CONFIRMED, INCOMPLETE, UNCERTAIN }
enum class TimelineConfidence { HIGH, MEDIUM, LOW }
enum class GapReason { LOCATION_GAP }
enum class StayBoundaryRestEvidence { LEFT, RIGHT, BOTH }

data class TimelinePointQuality(
    val totalPoints: Int = 0,
    val goodAccuracyPoints: Int = 0,
    val unknownAccuracyPoints: Int = 0,
    val medianAccuracyMeters: Double? = null
)

sealed interface TimelineEvent {
    val id: String
    val startTime: Long
    val endTime: Long
    val status: TimelineStatus
    val confidence: TimelineConfidence
    val durationMs: Long get() = (endTime - startTime).coerceAtLeast(0L)
}

/**
 * 停留事件。坐标是成员点质心；[points] 只引用原始点，不修改原始数据。
 * 这是分析结果，重新分析时可完整重建。
 */
data class StayEvent(
    override val id: String,
    val placeNumber: Int,
    val lat: Double,
    val lng: Double,
    override val startTime: Long,
    override val endTime: Long,
    val points: List<TrackPoint>,
    val linkedPhotos: List<TrackPoint>,
    val quality: TimelinePointQuality,
    override val status: TimelineStatus = TimelineStatus.CONFIRMED,
    override val confidence: TimelineConfidence = TimelineConfidence.MEDIUM,
    /** true 表示由缺口两侧同地证据推断出的低置信度停留，不是从停留点簇直接确认。 */
    val inferred: Boolean = false,
    /** G4 推断停留的边界静止证据来源，仅用于测试与内部审计，不展示给用户。 */
    val boundaryRestEvidence: StayBoundaryRestEvidence? = null
) : TimelineEvent

/** 行程中被定位缺口桥接的一段直线；仅用于渲染灰色缺口，不向原始数据写入合成点。 */
data class TripGap(
    val fromTime: Long,
    val toTime: Long,
    val fromLat: Double,
    val fromLng: Double,
    val toLat: Double,
    val toLng: Double
) {
    val durationMs: Long get() = (toTime - fromTime).coerceAtLeast(0L)
}

/**
 * 行程事件：包含起点、终点、起止时间、路线原始点、里程与记录路段均速。
 * [distanceMeters] 只统计有原始点记录的连续路段，不包含缺口两端直线弦长；
 * [estimatedGapDistanceMeters] 是缺口两端直线距离之和，仅为估算，不参与正式里程与统计；
 * [avgSpeedKmh] 使用已记录里程除以各连续记录路段内部有效时间跨度之和（不含缺口时间）。
 */
data class TripEvent(
    override val id: String,
    val tripNumber: Int,
    val startLat: Double,
    val startLng: Double,
    val endLat: Double,
    val endLng: Double,
    override val startTime: Long,
    override val endTime: Long,
    val distanceMeters: Double,
    val avgSpeedKmh: Double,
    val route: List<TrackPoint>,
    val quality: TimelinePointQuality,
    override val status: TimelineStatus,
    override val confidence: TimelineConfidence,
    val gaps: List<TripGap> = emptyList(),
    val estimatedGapDistanceMeters: Double = 0.0
) : TimelineEvent

/** 无法确定的区间：定位中断，不伪装成停留。 */
data class GapEvent(
    override val id: String,
    override val startTime: Long,
    override val endTime: Long,
    val reason: GapReason = GapReason.LOCATION_GAP,
    override val status: TimelineStatus = TimelineStatus.UNCERTAIN,
    override val confidence: TimelineConfidence = TimelineConfidence.LOW
) : TimelineEvent

data class TimelineAnalysisStats(
    val inputPointCount: Int = 0,
    val acceptedPointCount: Int = 0,
    val excludedDiscreteCount: Int = 0,
    val excludedUntimedCount: Int = 0,
    val excludedInvalidCount: Int = 0,
    val excludedAccuracyCount: Int = 0,
    val outlierCount: Int = 0,
    val continuityBreaks: Int = 0,
    val droppedShortMovementCount: Int = 0,
    val stayCount: Int = 0,
    val inferredStayCount: Int = 0,
    val tripCount: Int = 0,
    val gapCount: Int = 0,
    val uncertainDurationMs: Long = 0L,
    val bridgedGapCount: Int = 0,
    val demotedWeakSignalStayCount: Int = 0
)

data class TimelineResult(
    val events: List<TimelineEvent> = emptyList(),
    val stats: TimelineAnalysisStats = TimelineAnalysisStats(),
    val params: TimelineParams = TimelineParams.DEFAULT,
    val zone: ZoneId = ZoneId.systemDefault()
) {
    val stays: List<StayEvent> get() = events.filterIsInstance<StayEvent>()
    val trips: List<TripEvent> get() = events.filterIsInstance<TripEvent>()
    val gaps: List<GapEvent> get() = events.filterIsInstance<GapEvent>()
}

/**
 * 独立的时间轴分析层：
 * 原始 GPS 点 → 数据质量过滤 → 停留识别（空间聚集 + 持续时间 + 移动/漂移判定）→
 * 行程切分（停留之间的移动段，应用包围盒过滤与时间断点）→ 有序时间轴事件。
 *
 * 只读输入，不写数据库、不修改原始点；相同输入与参数总是得到相同结果。
 */
object TimelineAnalyzer {

    /** 日视图分析窗口在自然日前后各扩展 4 小时，保证跨午夜停留/行程能连续识别后再裁剪。 */
    const val DAY_CONTEXT_BUFFER_MS = 4 * 60 * 60_000L

    /**
     * 日视图有效上下文缓冲：启用缺口同地推断时，必须至少覆盖单次推断上限，
     * 否则在日视图里拿不到 12 小时跨午夜缺口两侧的完整证据。
     */
    fun dayContextBufferMs(
        params: TimelineParams = TimelineParams.DEFAULT,
        baseBufferMs: Long = DAY_CONTEXT_BUFFER_MS
    ): Long = if (params.inferredStayEnabled) {
        maxOf(baseBufferMs, params.inferredStayMaxGapMs)
    } else {
        baseBufferMs
    }

    private const val MIN_EDGE_FOR_TRIM_METERS = 10.0
    private const val MIN_TIME_STEP_MS = 1L

    fun analyze(
        rawPoints: List<TrackPoint>,
        params: TimelineParams = TimelineParams.DEFAULT,
        zone: ZoneId = ZoneId.systemDefault()
    ): TimelineResult {
        val stats = StatsBuilder(rawPoints.size)
        val photos = ArrayList<TrackPoint>()
        val accepted = ArrayList<TrackPoint>(rawPoints.size)

        for (p in rawPoints) {
            if (p.kind == KIND_PHOTO) {
                if (p.time != null) photos.add(p)
                stats.excludedDiscrete++
                continue
            }
            if (p.kind == KIND_WAYPOINT) {
                stats.excludedDiscrete++
                continue
            }
            val t = p.time
            if (t == null) {
                stats.excludedUntimed++
                continue
            }
            if (!p.lat.isFinite() || !p.lng.isFinite() || p.lat !in -90.0..90.0 || p.lng !in -180.0..180.0) {
                stats.excludedInvalid++
                continue
            }
            val acc = p.accuracy
            if (acc != null && (!acc.isFinite() || acc > params.maxAccuracyMeters)) {
                stats.excludedAccuracy++
                continue
            }
            accepted.add(p)
        }
        accepted.sortBy { it.time ?: Long.MIN_VALUE }
        stats.accepted = accepted.size

        val cleaned = removeIsolatedDriftSpikes(removeSinglePointOutliers(accepted, params), params)
        stats.outliers = accepted.size - cleaned.size

        val segments = splitContinuity(cleaned, params) { stats.continuityBreaks++ }

        val rawStays = ArrayList<RawStay>()
        val rawTrips = ArrayList<RawTrip>()
        val rawGaps = ArrayList<RawGap>()

        for ((segIndex, segment) in segments.withIndex()) {
            val detectedStays = detectStays(segment, params).filter { candidate ->
                if (!isWeakSignalStay(candidate.points, params)) {
                    true
                } else {
                    val startT = candidate.points.first().time ?: 0L
                    val endT = candidate.points.last().time ?: 0L
                    val keep = hasStationaryVelocityEvidence(candidate.points, params) ||
                        !hasMovingContext(cleaned, startT, endT, params)
                    if (!keep) stats.demotedWeakSignalStayCount++
                    keep
                }
            }
            val stays = mergeAdjacentSamePlaceStays(segment, detectedStays, params)
            for (s in stays) {
                rawStays.add(RawStay(segIndex, s.points, s.lat, s.lng))
            }
            val runs = movingRuns(segment, stays)
            for (run in runs) {
                val boundedBefore = run.fromIndex > 0 && stays.any { it.endIndex == run.fromIndex - 1 }
                val boundedAfter = run.toIndex < segment.lastIndex && stays.any { it.startIndex == run.toIndex + 1 }
                val points = segment.subList(run.fromIndex, run.toIndex + 1).toList()
                rawTrips.add(
                    RawTrip(
                        segmentIndex = segIndex,
                        points = points,
                        boundedBefore = boundedBefore,
                        boundedAfter = boundedAfter,
                        touchesStart = run.fromIndex == 0,
                        touchesEnd = run.toIndex == segment.lastIndex
                    )
                )
            }
            if (segIndex > 0) {
                val prevEnd = segments[segIndex - 1].last()
                val nextStart = segment.first()
                val prevT = prevEnd.time ?: 0L
                val nextT = nextStart.time ?: 0L
                if (nextT - prevT >= params.maxGapMs) {
                    rawGaps.add(RawGap(prevT, nextT))
                }
            }
        }

        val bridgedCandidates = mergeBridgedTrips(rawTrips, params)
        val finalTrips = ArrayList<RawTrip>(bridgedCandidates.size)
        for (candidate in bridgedCandidates) {
            val valid = candidate.points.size >= 2 &&
                extentMeters(candidate.points) >= params.minTripExtentMeters
            if (valid) finalTrips.add(candidate)
            else stats.droppedShortMovement += candidate.sourceRuns
        }
        val bridgedGaps = finalTrips.flatMap { it.gaps }
        stats.bridgedGapCount = bridgedGaps.size
        val bridgedGapKeys = bridgedGaps.map { it.fromTime to it.toTime }.toSet()
        val unbridgedGaps = rawGaps.filterNot { (it.start to it.end) in bridgedGapKeys }
        val gapResolution = if (params.inferredStayEnabled) {
            resolveSamePlaceGapStays(rawStays, finalTrips, unbridgedGaps, params)
        } else {
            GapInferenceResult(rawStays.toList(), unbridgedGaps)
        }
        val remainingGaps = gapResolution.remainingGaps

        // 地点编号：按开始时间排序，100 米内复用首次出现的地点编号（与停留事件分开编号）。
        val sortedStays = gapResolution.stays.sortedBy { it.points.first().time ?: 0L }
        val anchors = ArrayList<Pair<Double, Double>>()
        val stayEvents = ArrayList<StayEvent>()
        for (stay in sortedStays) {
            var placeNumber = -1
            for (i in anchors.indices) {
                if (distanceMeters(anchors[i].first, anchors[i].second, stay.lat, stay.lng) <= params.placeMergeRadiusMeters) {
                    placeNumber = i + 1
                    break
                }
            }
            if (placeNumber < 0) {
                anchors.add(stay.lat to stay.lng)
                placeNumber = anchors.size
            }
            val start = stay.points.first().time ?: 0L
            val end = stay.points.last().time ?: 0L
            val quality = qualityOf(stay.points, params)
            val confidence = if (stay.inferred) {
                TimelineConfidence.LOW
            } else {
                when {
                    stay.points.size >= 3 && quality.goodAccuracyPoints * 2 >= stay.points.size -> TimelineConfidence.HIGH
                    quality.unknownAccuracyPoints == stay.points.size -> TimelineConfidence.LOW
                    else -> TimelineConfidence.MEDIUM
                }
            }
            val linked = photos.filter { photo ->
                val pt = photo.time ?: return@filter false
                pt in start..end && distanceMeters(stay.lat, stay.lng, photo.lat, photo.lng) <= params.stayRadiusMeters
            }
            stayEvents.add(
                StayEvent(
                    id = stay.inferredId ?: "stay-$start-$placeNumber",
                    placeNumber = placeNumber,
                    lat = stay.lat,
                    lng = stay.lng,
                    startTime = start,
                    endTime = end,
                    points = stay.points.toList(),
                    linkedPhotos = linked.toList(),
                    quality = quality,
                    status = if (stay.inferred) TimelineStatus.INCOMPLETE else TimelineStatus.CONFIRMED,
                    confidence = confidence,
                    inferred = stay.inferred,
                    boundaryRestEvidence = stay.boundaryRestEvidence
                )
            )
        }

        val sortedTrips = finalTrips.sortedBy { it.points.first().time ?: 0L }
        val tripEvents = ArrayList<TripEvent>()
        for ((index, trip) in sortedTrips.withIndex()) {
            val pts = trip.points
            val start = pts.first()
            val end = pts.last()
            val startMs = start.time ?: 0L
            val endMs = end.time ?: 0L
            val metrics = tripRouteMetrics(pts, trip.gaps)
            val dist = metrics.recordedDistanceMeters
            val avgKmh = metrics.avgSpeedKmh
            val quality = qualityOf(pts, params)
            val confidence = when {
                trip.status == TimelineStatus.CONFIRMED && pts.size >= 3 && quality.goodAccuracyPoints > 0 -> TimelineConfidence.HIGH
                trip.status == TimelineStatus.CONFIRMED || pts.size >= 3 -> TimelineConfidence.MEDIUM
                else -> TimelineConfidence.LOW
            }
            tripEvents.add(
                TripEvent(
                    id = "trip-$startMs-${index + 1}",
                    tripNumber = index + 1,
                    startLat = start.lat,
                    startLng = start.lng,
                    endLat = end.lat,
                    endLng = end.lng,
                    startTime = startMs,
                    endTime = endMs,
                    distanceMeters = dist,
                    avgSpeedKmh = avgKmh,
                    route = pts.toList(),
                    quality = quality,
                    status = trip.status,
                    confidence = confidence,
                    gaps = trip.gaps,
                    estimatedGapDistanceMeters = metrics.estimatedGapDistanceMeters
                )
            )
        }

        val gapEvents = remainingGaps.map { gap ->
            GapEvent(
                id = "gap-${gap.start}-${gap.end}",
                startTime = gap.start,
                endTime = gap.end,
                reason = GapReason.LOCATION_GAP
            )
        }

        val events = ArrayList<TimelineEvent>(stayEvents.size + tripEvents.size + gapEvents.size)
        events.addAll(stayEvents)
        events.addAll(tripEvents)
        events.addAll(gapEvents)
        events.sortWith(compareBy<TimelineEvent> { it.startTime }.thenBy { it.endTime }.thenBy { it.id })

        stats.stayCount = stayEvents.size
        stats.inferredStayCount = stayEvents.count { it.inferred }
        stats.tripCount = tripEvents.size
        stats.gapCount = gapEvents.size
        stats.uncertainMs = gapEvents.sumOf { it.durationMs }

        return TimelineResult(events.toList(), stats.build(), params, zone)
    }

    /**
     * 日视图入口：取自然日前后缓冲窗口做连续分析，再裁剪到 [dayStart, dayEnd)。
     * UI 仍按自然日展示，不把跨午夜事件生硬切断成两个独立事件。
     */
    fun analyzeDay(
        rawPoints: List<TrackPoint>,
        dayStart: Long,
        dayEnd: Long,
        params: TimelineParams = TimelineParams.DEFAULT,
        zone: ZoneId = ZoneId.systemDefault(),
        bufferMs: Long = DAY_CONTEXT_BUFFER_MS
    ): TimelineResult {
        if (dayEnd <= dayStart) {
            return TimelineResult(emptyList(), TimelineAnalysisStats(), params, zone)
        }
        val effectiveBufferMs = dayContextBufferMs(params, bufferMs)
        val windowStart = dayStart - effectiveBufferMs
        val windowEnd = dayEnd + effectiveBufferMs
        val windowPoints = rawPoints.filter { p ->
            val t = p.time
            t != null && t in windowStart..windowEnd
        }
        return clipToRange(analyze(windowPoints, params, zone), dayStart, dayEnd, params, zone)
    }

    /**
     * 将连续分析结果裁剪到 [rangeStart, rangeEnd)。
     * 停留/行程只保留与当天重叠的部分；行程路线在自然日边界插值，但不会跨已知缺口伪造点；
     * 地点与行程按当天重新编号，事件 id 也按当天重新生成。
     */
    fun clipToRange(
        result: TimelineResult,
        rangeStart: Long,
        rangeEnd: Long,
        params: TimelineParams = result.params,
        zone: ZoneId = result.zone
    ): TimelineResult {
        if (rangeEnd <= rangeStart) {
            return TimelineResult(
                emptyList(),
                result.stats.copy(
                    stayCount = 0,
                    inferredStayCount = 0,
                    tripCount = 0,
                    gapCount = 0,
                    uncertainDurationMs = 0L,
                    bridgedGapCount = 0
                ),
                params,
                zone
            )
        }

        val preparedStays = ArrayList<ClippedStay>()
        for (stay in result.stays) {
            if (stay.startTime >= rangeEnd || stay.endTime <= rangeStart) continue
            val start = maxOf(stay.startTime, rangeStart)
            val end = minOf(stay.endTime, rangeEnd)
            if (end <= start) continue
            // 推断停留的原始点只是缺口两侧证据点；跨午夜裁剪时保留完整证据点，
            // 仅按自然日裁剪事件时间范围，保证两天使用同一事件身份与证据。
            val pts = if (stay.inferred) {
                stay.points
            } else {
                stay.points.filter { p -> val t = p.time; t != null && t in rangeStart..rangeEnd }
            }
            val photos = stay.linkedPhotos.filter { p -> val t = p.time; t != null && t in rangeStart..rangeEnd }
            preparedStays.add(ClippedStay(stay, start, end, pts, photos, qualityOf(pts, params)))
        }
        preparedStays.sortBy { it.start }

        val anchors = ArrayList<Pair<Double, Double>>()
        val stayEvents = ArrayList<StayEvent>(preparedStays.size)
        for (item in preparedStays) {
            var placeNumber = -1
            for (i in anchors.indices) {
                if (distanceMeters(anchors[i].first, anchors[i].second, item.base.lat, item.base.lng) <= params.placeMergeRadiusMeters) {
                    placeNumber = i + 1
                    break
                }
            }
            if (placeNumber < 0) {
                anchors.add(item.base.lat to item.base.lng)
                placeNumber = anchors.size
            }
            val confidence = if (item.base.inferred) {
                TimelineConfidence.LOW
            } else {
                when {
                    item.points.size >= 3 && item.quality.goodAccuracyPoints * 2 >= item.points.size -> TimelineConfidence.HIGH
                    item.quality.unknownAccuracyPoints == item.points.size -> TimelineConfidence.LOW
                    else -> TimelineConfidence.MEDIUM
                }
            }
            stayEvents.add(
                StayEvent(
                    id = if (item.base.inferred) item.base.id else "stay-${item.start}-$placeNumber",
                    placeNumber = placeNumber,
                    lat = item.base.lat,
                    lng = item.base.lng,
                    startTime = item.start,
                    endTime = item.end,
                    points = item.points,
                    linkedPhotos = item.linkedPhotos,
                    quality = item.quality,
                    status = item.base.status,
                    confidence = confidence,
                    inferred = item.base.inferred,
                    boundaryRestEvidence = item.base.boundaryRestEvidence
                )
            )
        }

        val preparedTrips = ArrayList<ClippedTrip>()
        for (trip in result.trips) {
            if (trip.startTime >= rangeEnd || trip.endTime <= rangeStart) continue
            val clipped = clipRouteToRange(trip.route, trip.gaps, rangeStart, rangeEnd)
            val route = clipped.first
            if (route.size < 2) continue
            val start = route.first().time ?: continue
            val end = route.last().time ?: continue
            if (end <= start) continue
            val metrics = tripRouteMetrics(route, clipped.second)
            preparedTrips.add(
                ClippedTrip(
                    trip, route, clipped.second, start, end,
                    metrics.recordedDistanceMeters,
                    metrics.estimatedGapDistanceMeters,
                    metrics.avgSpeedKmh,
                    qualityOf(route, params)
                )
            )
        }
        preparedTrips.sortBy { it.start }

        val tripEvents = ArrayList<TripEvent>(preparedTrips.size)
        for ((index, item) in preparedTrips.withIndex()) {
            val tripNumber = index + 1
            val confidence = when {
                item.base.status == TimelineStatus.CONFIRMED && item.route.size >= 3 && item.quality.goodAccuracyPoints > 0 -> TimelineConfidence.HIGH
                item.base.status == TimelineStatus.CONFIRMED || item.route.size >= 3 -> TimelineConfidence.MEDIUM
                else -> TimelineConfidence.LOW
            }
            tripEvents.add(
                TripEvent(
                    id = "trip-${item.start}-$tripNumber",
                    tripNumber = tripNumber,
                    startLat = item.route.first().lat,
                    startLng = item.route.first().lng,
                    endLat = item.route.last().lat,
                    endLng = item.route.last().lng,
                    startTime = item.start,
                    endTime = item.end,
                    distanceMeters = item.distance,
                    avgSpeedKmh = item.avgSpeed,
                    route = item.route,
                    quality = item.quality,
                    status = item.base.status,
                    confidence = confidence,
                    gaps = item.gaps,
                    estimatedGapDistanceMeters = item.estimatedGapDistance
                )
            )
        }

        val gapEvents = ArrayList<GapEvent>()
        for (gap in result.gaps) {
            if (gap.startTime >= rangeEnd || gap.endTime <= rangeStart) continue
            val start = maxOf(gap.startTime, rangeStart)
            val end = minOf(gap.endTime, rangeEnd)
            if (end <= start) continue
            gapEvents.add(
                GapEvent(
                    id = "gap-$start-$end",
                    startTime = start,
                    endTime = end,
                    reason = gap.reason,
                    status = gap.status,
                    confidence = gap.confidence
                )
            )
        }

        val events = ArrayList<TimelineEvent>(stayEvents.size + tripEvents.size + gapEvents.size)
        events.addAll(stayEvents)
        events.addAll(tripEvents)
        events.addAll(gapEvents)
        events.sortWith(compareBy<TimelineEvent> { it.startTime }.thenBy { it.endTime }.thenBy { it.id })
        val stats = result.stats.copy(
            stayCount = stayEvents.size,
            inferredStayCount = stayEvents.count { it.inferred },
            tripCount = tripEvents.size,
            gapCount = gapEvents.size,
            uncertainDurationMs = gapEvents.sumOf { it.durationMs },
            bridgedGapCount = tripEvents.sumOf { it.gaps.size }
        )
        return TimelineResult(events, stats, params, zone)
    }

    private fun clipRouteToRange(
        route: List<TrackPoint>,
        gaps: List<TripGap>,
        rangeStart: Long,
        rangeEnd: Long
    ): Pair<List<TrackPoint>, List<TripGap>> {
        if (route.size < 2) return emptyList<TrackPoint>() to emptyList()
        val gapPairs = gaps.map { it.fromTime to it.toTime }.toSet()
        val points = ArrayList<TrackPoint>()
        for (p in route) {
            val t = p.time ?: continue
            if (t in rangeStart..rangeEnd) points.add(p)
        }
        val firstT = route.first().time
        if (firstT != null && firstT < rangeStart) {
            val bIdx = route.indexOfFirst { (it.time ?: Long.MIN_VALUE) >= rangeStart }
            if (bIdx > 0) {
                val a = route[bIdx - 1]
                val b = route[bIdx]
                if ((a.time to b.time) !in gapPairs) {
                    val ip = interpolatePoint(a, b, rangeStart)
                    if (ip != null && (points.isEmpty() || points.first().time != rangeStart)) {
                        points.add(0, ip)
                    }
                }
            }
        }
        val lastT = route.last().time
        if (lastT != null && lastT > rangeEnd) {
            var aIdx = -1
            var bIdx = -1
            for (i in route.indices) {
                val t = route[i].time ?: continue
                if (t <= rangeEnd) {
                    aIdx = i
                } else {
                    bIdx = i
                    break
                }
            }
            if (aIdx >= 0 && bIdx > aIdx) {
                val a = route[aIdx]
                val b = route[bIdx]
                if ((a.time to b.time) !in gapPairs) {
                    val ip = interpolatePoint(a, b, rangeEnd)
                    if (ip != null && (points.isEmpty() || points.last().time != rangeEnd)) {
                        points.add(ip)
                    }
                }
            }
        }
        if (points.isEmpty()) return emptyList<TrackPoint>() to emptyList()
        val clippedGaps = gaps.filter { g ->
            g.fromTime >= rangeStart && g.toTime <= rangeEnd &&
                points.any { it.time == g.fromTime && it.lat == g.fromLat && it.lng == g.fromLng } &&
                points.any { it.time == g.toTime && it.lat == g.toLat && it.lng == g.toLng }
        }
        return points to clippedGaps
    }

    private fun interpolatePoint(a: TrackPoint, b: TrackPoint, t: Long): TrackPoint? {
        val ta = a.time ?: return null
        val tb = b.time ?: return null
        val dt = tb - ta
        if (dt <= 0L || t < ta || t > tb) return null
        val f = (t - ta).toDouble() / dt.toDouble()
        val lat = a.lat + (b.lat - a.lat) * f
        val lng = a.lng + (b.lng - a.lng) * f
        val alt = if (a.altitude != null && b.altitude != null) {
            a.altitude + (b.altitude - a.altitude) * f
        } else {
            a.altitude ?: b.altitude
        }
        val acc = listOfNotNull(a.accuracy, b.accuracy).minOrNull()
        return TrackPoint(
            lat = lat,
            lng = lng,
            time = t,
            accuracy = acc,
            altitude = alt,
            velocity = null,
            kind = KIND_TRACK,
            segment = a.segment ?: b.segment
        )
    }

    // ---------------- 数据质量 ----------------

    private fun isImplausibleJump(a: TrackPoint, b: TrackPoint, params: TimelineParams): Boolean {
        val ta = a.time ?: return false
        val tb = b.time ?: return false
        val dtMs = tb - ta
        if (dtMs <= 0) return false
        val distM = distanceMeters(a.lat, a.lng, b.lat, b.lng)
        val speedKmh = distM / 1000.0 / (dtMs.toDouble() / 3_600_000.0)
        return speedKmh > params.maxPlausibleSpeedKmh
    }

    /** 去除孤立跳点：剔除被前后正常点夹住的异常跳点或连续跳点段，避免切断停留/制造伪行程。 */
    private fun removeSinglePointOutliers(points: List<TrackPoint>, params: TimelineParams): List<TrackPoint> {
        if (points.size < 2) return points
        val resolved = resolveSameTimestampConflicts(points, params)
        if (resolved.size < 3) return resolved
        val out = ArrayList<TrackPoint>(resolved.size)
        var i = 0
        while (i < resolved.size) {
            if (out.isEmpty()) {
                out.add(resolved[i])
                i++
                continue
            }
            val prev = out.last()
            val cur = resolved[i]
            if (!isImplausibleJump(prev, cur, params)) {
                out.add(cur)
                i++
                continue
            }
            // prev→cur 不合理：向后寻找第一个重新与 prev 合理衔接的点 after。
            var nextIdx = i + 1
            while (nextIdx < resolved.size && isImplausibleJump(prev, resolved[nextIdx], params)) {
                nextIdx++
            }
            val runEnd = nextIdx - 1
            if (nextIdx < resolved.size &&
                runEnd >= i &&
                isImplausibleJump(resolved[runEnd], resolved[nextIdx], params)
            ) {
                // cur..runEnd 被 prev 与 after 两个正常点夹住，且最后跳点也无法合理回到 after，整体剔除。
                i = nextIdx
                continue
            }
            // 找不到合理回接点时不猜测删除，保留当前点，避免误删末尾真实位置。
            out.add(cur)
            i++
        }
        return out
    }

    /**
     * 剔除室内弱信号造成的单点往返漂移：
     * 中间点离前后点都较远，但前后点彼此靠近，形成“跳出去又跳回来”，
     * 且相邻点有接近静止的 Doppler 速度证据时，仅忽略该分析点，不修改原始数据。
     * 只处理孤立单点，不跨定位缺口/围栏暂停点，速度证据不足时保守保留。
     */
    private fun removeIsolatedDriftSpikes(points: List<TrackPoint>, params: TimelineParams): List<TrackPoint> {
        if (points.size < 3) return points
        val out = ArrayList<TrackPoint>(points.size)
        var lastDropped = -2
        for (i in points.indices) {
            if (i == 0 || i == points.lastIndex || i == lastDropped + 1) {
                out.add(points[i])
                continue
            }
            if (isIsolatedDriftSpike(points[i - 1], points[i], points[i + 1], params)) {
                lastDropped = i
            } else {
                out.add(points[i])
            }
        }
        return out
    }

    private fun isIsolatedDriftSpike(
        prev: TrackPoint,
        cur: TrackPoint,
        next: TrackPoint,
        params: TimelineParams
    ): Boolean {
        if (prev.kind != KIND_TRACK || cur.kind != KIND_TRACK || next.kind != KIND_TRACK) return false
        val tp = prev.time ?: return false
        val tc = cur.time ?: return false
        val tn = next.time ?: return false
        if (tp >= tc || tc >= tn) return false
        if (tc - tp > params.maxGapMs || tn - tc > params.maxGapMs) return false
        val incoming = distanceMeters(prev.lat, prev.lng, cur.lat, cur.lng)
        val outgoing = distanceMeters(cur.lat, cur.lng, next.lat, next.lng)
        if (incoming < params.driftSpikeMinExcursionMeters || outgoing < params.driftSpikeMinExcursionMeters) {
            return false
        }
        val returnGap = distanceMeters(prev.lat, prev.lng, next.lat, next.lng)
        if (returnGap > params.driftSpikeMaxReturnGapMeters) return false
        if (returnGap > minOf(incoming, outgoing) * 0.5) return false
        val curVelocity = cur.velocity
        if (curVelocity == null || !curVelocity.isFinite() || curVelocity < 0.0) return false
        if (curVelocity > params.driftSpikeMaxStationaryVelocityMps) return false
        val knownSpeeds = ArrayList<Double>(3)
        for (p in listOf(prev, cur, next)) {
            val v = p.velocity
            if (v != null && v.isFinite() && v >= 0.0) knownSpeeds.add(v)
        }
        if (knownSpeeds.size < 2) return false
        knownSpeeds.sort()
        val n = knownSpeeds.size
        val median = if (n % 2 == 1) knownSpeeds[n / 2] else (knownSpeeds[n / 2 - 1] + knownSpeeds[n / 2]) / 2.0
        return median <= params.driftSpikeMaxStationaryVelocityMps
    }

    /**
     * 同一时间戳存在多个相距超过停留半径的候选点时，只保留最接近前后正常点的那个；
     * 相距在半径内则视为同刻漂移/重复采样，全部保留由后续空间聚簇处理。
     */
    private fun resolveSameTimestampConflicts(points: List<TrackPoint>, params: TimelineParams): List<TrackPoint> {
        if (points.size < 2) return points
        val out = ArrayList<TrackPoint>(points.size)
        var i = 0
        while (i < points.size) {
            val t = points[i].time
            var j = i + 1
            while (j < points.size && points[j].time == t) j++
            if (j - i == 1) {
                out.add(points[i])
                i = j
                continue
            }
            var spread = 0.0
            for (k in i + 1 until j) {
                spread = maxOf(
                    spread,
                    distanceMeters(points[i].lat, points[i].lng, points[k].lat, points[k].lng)
                )
            }
            if (spread <= params.stayRadiusMeters) {
                for (k in i until j) out.add(points[k])
            } else {
                val prev = out.lastOrNull()
                val next = if (j < points.size) points[j] else null
                var best = i
                var bestScore = Double.POSITIVE_INFINITY
                for (k in i until j) {
                    var score = 0.0
                    if (prev != null) score += distanceMeters(prev.lat, prev.lng, points[k].lat, points[k].lng)
                    if (next != null) score += distanceMeters(next.lat, next.lng, points[k].lat, points[k].lng)
                    if (score < bestScore) {
                        bestScore = score
                        best = k
                    }
                }
                out.add(points[best])
            }
            i = j
        }
        return out
    }

    private fun splitContinuity(
        points: List<TrackPoint>,
        params: TimelineParams,
        onBreak: () -> Unit
    ): List<List<TrackPoint>> {
        if (points.isEmpty()) return emptyList()
        val segments = ArrayList<List<TrackPoint>>()
        var current = ArrayList<TrackPoint>()
        current.add(points.first())
        for (i in 1 until points.size) {
            val prev = points[i - 1]
            val cur = points[i]
            val dt = (cur.time ?: 0L) - (prev.time ?: 0L)
            val jump = isImplausibleJump(prev, cur, params)
            // 围栏暂停期间没有保存定位点；同一次暂停的起止合成点属于同一个停留地点，不能按时间空档切开。
            val samePausePeriod = prev.kind == KIND_GEOFENCE_PAUSE &&
                cur.kind == KIND_GEOFENCE_PAUSE &&
                prev.segment != null && prev.segment == cur.segment
            if ((jump || dt >= params.maxGapMs) && !samePausePeriod) {
                if (dt > 0) onBreak()
                segments.add(current)
                current = ArrayList()
            } else if (dt < 0) {
                // 已排序，理论上不会发生；保险起见视为断点并保留后续点。
                onBreak()
                segments.add(current)
                current = ArrayList()
            }
            current.add(cur)
        }
        if (current.isNotEmpty()) segments.add(current)
        return segments
    }

    // ---------------- 停留识别 ----------------

    private data class StayCandidate(
        val startIndex: Int,
        val endIndex: Int,
        val points: List<TrackPoint>,
        val lat: Double,
        val lng: Double
    )

    private data class RawStay(
        val segmentIndex: Int,
        val points: List<TrackPoint>,
        val lat: Double,
        val lng: Double,
        val inferred: Boolean = false,
        val inferredId: String? = null,
        val boundaryRestEvidence: StayBoundaryRestEvidence? = null
    )

    private data class GapInferenceResult(
        val stays: List<RawStay>,
        val remainingGaps: List<RawGap>
    )

    private data class RawTrip(
        val segmentIndex: Int,
        val points: List<TrackPoint>,
        val boundedBefore: Boolean,
        val boundedAfter: Boolean,
        val touchesStart: Boolean,
        val touchesEnd: Boolean,
        val sourceRuns: Int = 1,
        val gaps: List<TripGap> = emptyList()
    ) {
        val status: TimelineStatus
            get() = when {
                boundedBefore && boundedAfter -> TimelineStatus.CONFIRMED
                boundedBefore || boundedAfter -> TimelineStatus.INCOMPLETE
                else -> TimelineStatus.UNCERTAIN
            }
    }

    private data class RawGap(val start: Long, val end: Long)

    private data class ClippedStay(
        val base: StayEvent,
        val start: Long,
        val end: Long,
        val points: List<TrackPoint>,
        val linkedPhotos: List<TrackPoint>,
        val quality: TimelinePointQuality
    )

    private data class ClippedTrip(
        val base: TripEvent,
        val route: List<TrackPoint>,
        val gaps: List<TripGap>,
        val start: Long,
        val end: Long,
        val distance: Double,
        val estimatedGapDistance: Double,
        val avgSpeed: Double,
        val quality: TimelinePointQuality
    )

    private data class MovingRun(val fromIndex: Int, val toIndex: Int)

    /**
     * 候选停留扫描：
     * 1) 从起始点开始扩展空间簇，成员必须位于当前质心 [TimelineParams.stayRadiusMeters] 半径内；
     * 2) 簇持续时间达到 [TimelineParams.minStayDurationMs]；
     * 3) 簇内累计路径平均速度不超过 [TimelineParams.stayMaxAverageSpeedKmh]，防止慢速移动/绕圈被当成停留；
     * 4) 回溯修正首尾运动点：靠近边缘且相邻位移速度明显大于静止阈值时剥离出停留；
     * 5) 一个簇通过后再跳过已确认的停留点，避免重复事件。
     */
    private fun detectStays(points: List<TrackPoint>, params: TimelineParams): List<StayCandidate> {
        if (points.size < 2) return emptyList()
        val result = ArrayList<StayCandidate>()
        var i = 0
        val n = points.size
        while (i < n) {
            var j = i
            var sumLat = points[i].lat
            var sumLng = points[i].lng
            var count = 1
            var cLat = points[i].lat
            var cLng = points[i].lng
            // 锚点取起始最多 3 个点的均值，后续扩张不得离锚点超过净位移上限，
            // 避免把「停留后缓慢驶离」的轨迹整段吞进簇里导致真正停留被推翻。
            val anchorCount = minOf(3, n - i)
            var anchorLat = 0.0
            var anchorLng = 0.0
            for (k in 0 until anchorCount) {
                anchorLat += points[i + k].lat
                anchorLng += points[i + k].lng
            }
            anchorLat /= anchorCount
            anchorLng /= anchorCount
            while (j + 1 < n) {
                val p = points[j + 1]
                if (distanceMeters(cLat, cLng, p.lat, p.lng) > params.stayRadiusMeters) break
                if (distanceMeters(anchorLat, anchorLng, p.lat, p.lng) > params.stayMaxNetDisplacementMeters) break
                j++
                sumLat += p.lat
                sumLng += p.lng
                count++
                cLat = sumLat / count
                cLng = sumLng / count
            }
            val startT = points[i].time ?: 0L
            val endT = points[j].time ?: 0L
            if (j > i && endT - startT >= params.minStayDurationMs) {
                var s = i
                var e = j
                // 边界修正：剥离首尾以明显速度进入/离开簇的点，但修正后仍须满足最短停留时长。
                while (e - s >= 1) {
                    val dt = (points[s + 1].time ?: 0L) - (points[s].time ?: 0L)
                    if (dt <= 0) break
                    val dist = distanceMeters(points[s].lat, points[s].lng, points[s + 1].lat, points[s + 1].lng)
                    val speed = dist / 1000.0 / (dt.toDouble() / 3_600_000.0)
                    if (dist >= MIN_EDGE_FOR_TRIM_METERS && speed > params.edgeTrimSpeedKmh &&
                        (points[e].time ?: 0L) - (points[s + 1].time ?: 0L) >= params.minStayDurationMs
                    ) s++ else break
                }
                while (e - s >= 1) {
                    val dt = (points[e].time ?: 0L) - (points[e - 1].time ?: 0L)
                    if (dt <= 0) break
                    val dist = distanceMeters(points[e - 1].lat, points[e - 1].lng, points[e].lat, points[e].lng)
                    val speed = dist / 1000.0 / (dt.toDouble() / 3_600_000.0)
                    if (dist >= MIN_EDGE_FOR_TRIM_METERS && speed > params.edgeTrimSpeedKmh &&
                        (points[e - 1].time ?: 0L) - (points[s].time ?: 0L) >= params.minStayDurationMs
                    ) e-- else break
                }
                val keptDuration = (points[e].time ?: 0L) - (points[s].time ?: 0L)
                if (e > s && keptDuration >= params.minStayDurationMs) {
                    val members = points.subList(s, e + 1)
                    if (isStationaryEnough(members, params)) {
                        var latSum = 0.0
                        var lngSum = 0.0
                        for (m in members) { latSum += m.lat; lngSum += m.lng }
                        result.add(
                            StayCandidate(
                                startIndex = s,
                                endIndex = e,
                                points = members.toList(),
                                lat = latSum / members.size,
                                lng = lngSum / members.size
                            )
                        )
                        i = e + 1
                        continue
                    }
                }
            }
            i++
        }
        return result
    }

    /**
     * 事后合并同地点的相邻停留片段，避免 GPS 漂移越过锚点后把同一地点拆成多个停留。
     * 只在连续性分段内部合并，不跨越已断开的定位缺口；中间若是真实行程或明显移动也不合并。
     */
    private fun mergeAdjacentSamePlaceStays(
        points: List<TrackPoint>,
        stays: List<StayCandidate>,
        params: TimelineParams
    ): List<StayCandidate> {
        if (stays.size < 2) return stays
        val merged = ArrayList<StayCandidate>(stays.size)
        var current = stays.first()
        for (next in stays.drop(1)) {
            if (canMergeSamePlaceStays(points, current, next, params)) {
                val combined = points.subList(current.startIndex, next.endIndex + 1).toList()
                var latSum = 0.0
                var lngSum = 0.0
                for (p in combined) {
                    latSum += p.lat
                    lngSum += p.lng
                }
                current = StayCandidate(
                    startIndex = current.startIndex,
                    endIndex = next.endIndex,
                    points = combined,
                    lat = latSum / combined.size,
                    lng = lngSum / combined.size
                )
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    private fun canMergeSamePlaceStays(
        points: List<TrackPoint>,
        current: StayCandidate,
        next: StayCandidate,
        params: TimelineParams
    ): Boolean {
        if (next.startIndex <= current.endIndex) return false
        if (distanceMeters(current.lat, current.lng, next.lat, next.lng) > params.placeMergeRadiusMeters) {
            return false
        }
        val bridge = points.subList(current.endIndex, next.startIndex + 1)
        val bridgeStart = bridge.first().time ?: return false
        val bridgeEnd = bridge.last().time ?: return false
        val bridgeDuration = bridgeEnd - bridgeStart
        if (bridgeDuration <= 0L || bridgeDuration > params.maxGapMs) return false
        if (extentMeters(bridge) >= params.minTripExtentMeters) return false
        // 中间已有足够 Doppler 速度且中位数高于静止阈值，说明在真正移动而不是坐标抖动。
        val knownSpeeds = ArrayList<Double>(bridge.size)
        for (p in bridge) {
            val v = p.velocity
            if (v != null && v.isFinite() && v >= 0.0) knownSpeeds.add(v)
        }
        if (knownSpeeds.size >= 2) {
            knownSpeeds.sort()
            val n = knownSpeeds.size
            val median = if (n % 2 == 1) knownSpeeds[n / 2] else (knownSpeeds[n / 2 - 1] + knownSpeeds[n / 2]) / 2.0
            if (median > params.weakSignalStationaryVelocityMps) return false
        }
        return true
    }

    private fun isStationaryEnough(points: List<TrackPoint>, params: TimelineParams): Boolean {
        if (points.size < 2) return false
        val start = points.first().time ?: return false
        val end = points.last().time ?: return false
        val durationMs = end - start
        if (durationMs < params.minStayDurationMs) return false
        var path = 0.0
        for (k in 1 until points.size) {
            path += distanceMeters(points[k - 1].lat, points[k - 1].lng, points[k].lat, points[k].lng)
        }
        val hours = durationMs.toDouble() / 3_600_000.0
        val avgSpeed = if (hours > 0.0) path / 1000.0 / hours else Double.POSITIVE_INFINITY
        if (avgSpeed > params.stayMaxAverageSpeedKmh) return false
        // 净位移判据：缓慢单向移动（堵车蠕行、商场缓慢步行）虽然速度低，但首尾簇心会明显漂移；
        // 真正静止的 GPS 抖动是围绕同一点的随机往返，首尾均值漂移很小。
        val k = minOf(3, points.size / 2).coerceAtLeast(1)
        val headLat = points.take(k).sumOf { it.lat } / k
        val headLng = points.take(k).sumOf { it.lng } / k
        val tailLat = points.takeLast(k).sumOf { it.lat } / k
        val tailLng = points.takeLast(k).sumOf { it.lng } / k
        val net = distanceMeters(headLat, headLng, tailLat, tailLng)
        return net <= params.stayMaxNetDisplacementMeters
    }

    private fun movingRuns(
        points: List<TrackPoint>,
        stays: List<StayCandidate>
    ): List<MovingRun> {
        val runs = ArrayList<MovingRun>()
        var next = 0
        for (stay in stays) {
            if (next <= stay.startIndex - 1) runs.add(MovingRun(next, stay.startIndex - 1))
            next = stay.endIndex + 1
        }
        if (next <= points.lastIndex) runs.add(MovingRun(next, points.lastIndex))
        return runs
    }

    /**
     * 弱信号停留过滤：已知精度点的中位数或多半数差于阈值时，若该低速簇前后都有明显移动，
     * 它更可能是隧道/信号差环境中的低速蠕行，不判定为停留地点。精度未知时保持旧逻辑。
     */
    private fun isWeakSignalStay(points: List<TrackPoint>, params: TimelineParams): Boolean {
        val known = ArrayList<Double>(points.size)
        for (p in points) {
            val a = p.accuracy
            if (a != null && a.isFinite() && a > 0.0) known.add(a)
        }
        if (known.isEmpty()) return false
        known.sort()
        val n = known.size
        val median = if (n % 2 == 1) known[n / 2] else (known[n / 2 - 1] + known[n / 2]) / 2.0
        if (median > params.stayMaxMedianAccuracyMeters) return true
        val poor = known.count { it > params.stayMaxMedianAccuracyMeters }
        return poor * 2 > n
    }

    /** 簇内已有足够多 Doppler 速度且中位数接近静止时，不因位置噪声降级真实休息。 */
    private fun hasStationaryVelocityEvidence(points: List<TrackPoint>, params: TimelineParams): Boolean {
        if (points.isEmpty()) return false
        val known = ArrayList<Double>(points.size)
        for (p in points) {
            val v = p.velocity
            if (v != null && v.isFinite() && v >= 0.0) known.add(v)
        }
        if (known.size < 2 || known.size * 2 < points.size) return false
        known.sort()
        val n = known.size
        val median = if (n % 2 == 1) known[n / 2] else (known[n / 2 - 1] + known[n / 2]) / 2.0
        return median <= params.weakSignalStationaryVelocityMps
    }

    /** 停留簇之外前后是否都存在明显移动证据：用约 2 分钟窗口位移速度，避免单步噪声误判。 */
    private fun hasMovingContext(
        sortedPoints: List<TrackPoint>,
        startTime: Long,
        endTime: Long,
        params: TimelineParams
    ): Boolean {
        val n = sortedPoints.size
        if (n < 4) return false
        // 最后一个时间小于 startTime 的点。
        var lo = 0
        var hi = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if ((sortedPoints[mid].time ?: Long.MIN_VALUE) < startTime) lo = mid + 1 else hi = mid
        }
        val beforeIdx = lo - 1
        // 第一个时间大于 endTime 的点。
        lo = 0
        hi = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if ((sortedPoints[mid].time ?: Long.MIN_VALUE) <= endTime) lo = mid + 1 else hi = mid
        }
        val afterIdx = lo
        if (beforeIdx < 1 || afterIdx + 1 >= n) return false
        val beforeSpeed = contextSpeedBefore(sortedPoints, beforeIdx, params.weakSignalContextWindowMs)
        val afterSpeed = contextSpeedAfter(sortedPoints, afterIdx, params.weakSignalContextWindowMs)
        return beforeSpeed != null && beforeSpeed > params.weakSignalContextMinSpeedKmh &&
            afterSpeed != null && afterSpeed > params.weakSignalContextMinSpeedKmh
    }

    private fun contextSpeedBefore(points: List<TrackPoint>, endIdx: Int, windowMs: Long): Double? {
        val end = points[endIdx]
        val endT = end.time ?: return null
        var idx = endIdx - 1
        if (idx < 0) return null
        var chosen = idx
        var scanned = 0
        while (idx >= 0 && scanned < 30) {
            val t = points[idx].time ?: break
            chosen = idx
            if (endT - t >= windowMs) break
            idx--
            scanned++
        }
        return stepSpeedKmh(points[chosen], end)
    }

    private fun contextSpeedAfter(points: List<TrackPoint>, startIdx: Int, windowMs: Long): Double? {
        val start = points[startIdx]
        val startT = start.time ?: return null
        var idx = startIdx + 1
        if (idx >= points.size) return null
        var chosen = idx
        var scanned = 0
        while (idx < points.size && scanned < 30) {
            val t = points[idx].time ?: break
            chosen = idx
            if (t - startT >= windowMs) break
            idx++
            scanned++
        }
        return stepSpeedKmh(start, points[chosen])
    }

    /**
     * 长缺口续接：相邻两段移动行程分别贴着连续性断点两侧，且两端都在移动、缺口的速度合理时，
     * 视为同一段行程被隧道/弱信号打断，合并并记录缺口供地图画灰色直线。围栏合成点与不同 GPX 分段不续接。
     */
    private fun mergeBridgedTrips(rawTrips: List<RawTrip>, params: TimelineParams): List<RawTrip> {
        if (rawTrips.size < 2) return rawTrips
        val sorted = rawTrips.sortedWith(
            compareBy<RawTrip> { it.points.first().time ?: Long.MIN_VALUE }
                .thenBy { it.points.last().time ?: Long.MIN_VALUE }
        )
        val out = ArrayList<RawTrip>(sorted.size)
        for (trip in sorted) {
            val prev = out.lastOrNull()
            if (prev != null && canBridgeTrips(prev, trip, params)) {
                val a = prev.points.last()
                val b = trip.points.first()
                val gap = bridgeGap(a, b, params)!!
                out[out.lastIndex] = RawTrip(
                    segmentIndex = trip.segmentIndex,
                    points = prev.points + trip.points,
                    boundedBefore = prev.boundedBefore,
                    boundedAfter = trip.boundedAfter,
                    touchesStart = prev.touchesStart,
                    touchesEnd = trip.touchesEnd,
                    sourceRuns = prev.sourceRuns + trip.sourceRuns,
                    gaps = prev.gaps + gap
                )
            } else {
                out.add(trip)
            }
        }
        return out
    }

    private fun canBridgeTrips(prev: RawTrip, next: RawTrip, params: TimelineParams): Boolean {
        if (next.segmentIndex != prev.segmentIndex + 1) return false
        if (!prev.touchesEnd || !next.touchesStart) return false
        if (!boundaryMoving(prev.points, atEnd = true, params)) return false
        if (!boundaryMoving(next.points, atEnd = false, params)) return false
        return bridgeGap(prev.points.last(), next.points.first(), params) != null
    }

    private fun bridgeGap(a: TrackPoint, b: TrackPoint, params: TimelineParams): TripGap? {
        if (a.kind == KIND_GEOFENCE_PAUSE || b.kind == KIND_GEOFENCE_PAUSE) return null
        if (a.segment != b.segment) return null
        val ta = a.time ?: return null
        val tb = b.time ?: return null
        val dt = tb - ta
        if (dt <= 0L || dt > params.maxBridgeGapMs) return null
        val dist = distanceMeters(a.lat, a.lng, b.lat, b.lng)
        val speedKmh = dist / 1000.0 / (dt.toDouble() / 3_600_000.0)
        if (!speedKmh.isFinite() || speedKmh < params.bridgeMinSpeedKmh || speedKmh > params.bridgeMaxSpeedKmh) return null
        return TripGap(
            fromTime = ta,
            toTime = tb,
            fromLat = a.lat,
            fromLng = a.lng,
            toLat = b.lat,
            toLng = b.lng
        )
    }

    /**
     * 同地缺口推断统一入口（G1–G4）。
     *
     * 在既有 mergeBridgedTrips 之后独立执行，不修改行程 route、里程与均速。
     * 每个缺口按时间从左到右独立判断；推断停留是终止节点，不会作为后续缺口端点；
     * 被合并/延长后原确认停留不再参与其他推断，保证多缺口冲突结果确定。
     */
    private fun resolveSamePlaceGapStays(
        confirmedStays: List<RawStay>,
        trips: List<RawTrip>,
        gaps: List<RawGap>,
        params: TimelineParams
    ): GapInferenceResult {
        if (gaps.isEmpty()) return GapInferenceResult(confirmedStays, gaps)

        val active = BooleanArray(confirmedStays.size) { true }
        val stayByStart = HashMap<Long, MutableList<Int>>()
        val stayByEnd = HashMap<Long, MutableList<Int>>()
        for ((index, stay) in confirmedStays.withIndex()) {
            val start = stay.points.firstOrNull()?.time ?: continue
            val end = stay.points.lastOrNull()?.time ?: continue
            stayByStart.getOrPut(start) { ArrayList() }.add(index)
            stayByEnd.getOrPut(end) { ArrayList() }.add(index)
        }
        val tripsByStart = trips.groupBy { it.points.firstOrNull()?.time }
        val tripsByEnd = trips.groupBy { it.points.lastOrNull()?.time }
        val inferredStays = ArrayList<RawStay>()
        val remainingGaps = ArrayList<RawGap>(gaps.size)
        val sortedGaps = gaps.sortedWith(compareBy<RawGap> { it.start }.thenBy { it.end })

        for (gap in sortedGaps) {
            val gapMs = gap.end - gap.start
            val leftStayIndex = stayByEnd[gap.start]?.singleOrNull()?.takeIf { active[it] }
            val rightStayIndex = stayByStart[gap.end]?.singleOrNull()?.takeIf { active[it] }
            val leftTrip = tripsByEnd[gap.start]?.singleOrNull()
            val rightTrip = tripsByStart[gap.end]?.singleOrNull()
            if ((leftStayIndex != null && leftTrip != null) ||
                (rightStayIndex != null && rightTrip != null)
            ) {
                remainingGaps.add(gap)
                continue
            }
            when {
                leftStayIndex != null && rightStayIndex != null -> {
                    val leftStay = confirmedStays[leftStayIndex]
                    val rightStay = confirmedStays[rightStayIndex]
                    val boundary = commonSamePlaceBoundary(leftStay.points, rightStay.points, gapMs, params)
                    if (boundary == null ||
                        distanceMeters(leftStay.lat, leftStay.lng, rightStay.lat, rightStay.lng) >
                        params.inferredStaySamePlaceMeters
                    ) {
                        remainingGaps.add(gap)
                        continue
                    }
                    val combined = leftStay.points + rightStay.points
                    val (lat, lng) = centroid(combined)
                    val start = combined.first().time ?: gap.start
                    val end = combined.last().time ?: gap.end
                    active[leftStayIndex] = false
                    active[rightStayIndex] = false
                    inferredStays.add(
                        RawStay(
                            segmentIndex = leftStay.segmentIndex,
                            points = combined,
                            lat = lat,
                            lng = lng,
                            inferred = true,
                            inferredId = "stay-inferred-$start-$end"
                        )
                    )
                }
                leftStayIndex != null && rightTrip != null -> {
                    val leftStay = confirmedStays[leftStayIndex]
                    val boundary = commonSamePlaceBoundary(leftStay.points, rightTrip.points, gapMs, params)
                    if (boundary == null) {
                        remainingGaps.add(gap)
                        continue
                    }
                    val rightBoundary = boundary.second
                    if (distanceMeters(leftStay.lat, leftStay.lng, rightBoundary.lat, rightBoundary.lng) >
                        params.inferredStaySamePlaceMeters
                    ) {
                        remainingGaps.add(gap)
                        continue
                    }
                    val points = leftStay.points + rightBoundary
                    val start = points.first().time ?: gap.start
                    val end = rightBoundary.time ?: gap.end
                    active[leftStayIndex] = false
                    inferredStays.add(
                        RawStay(
                            segmentIndex = leftStay.segmentIndex,
                            points = points,
                            lat = leftStay.lat,
                            lng = leftStay.lng,
                            inferred = true,
                            inferredId = "stay-inferred-$start-$end"
                        )
                    )
                }
                leftTrip != null && rightStayIndex != null -> {
                    val rightStay = confirmedStays[rightStayIndex]
                    val boundary = commonSamePlaceBoundary(leftTrip.points, rightStay.points, gapMs, params)
                    if (boundary == null) {
                        remainingGaps.add(gap)
                        continue
                    }
                    val leftBoundary = boundary.first
                    if (distanceMeters(leftBoundary.lat, leftBoundary.lng, rightStay.lat, rightStay.lng) >
                        params.inferredStaySamePlaceMeters
                    ) {
                        remainingGaps.add(gap)
                        continue
                    }
                    val points = listOf(leftBoundary) + rightStay.points
                    val start = leftBoundary.time ?: gap.start
                    val end = points.last().time ?: gap.end
                    active[rightStayIndex] = false
                    inferredStays.add(
                        RawStay(
                            segmentIndex = rightStay.segmentIndex,
                            points = points,
                            lat = rightStay.lat,
                            lng = rightStay.lng,
                            inferred = true,
                            inferredId = "stay-inferred-$start-$end"
                        )
                    )
                }
                leftTrip != null && rightTrip != null -> {
                    val boundary = commonSamePlaceBoundary(leftTrip.points, rightTrip.points, gapMs, params)
                    if (boundary == null) {
                        remainingGaps.add(gap)
                        continue
                    }
                    val leftRest = boundaryRestState(leftTrip.points, atEnd = true, params)
                    val rightRest = boundaryRestState(rightTrip.points, atEnd = false, params)
                    if (leftRest == null || rightRest == null || (!leftRest && !rightRest)) {
                        remainingGaps.add(gap)
                        continue
                    }
                    val evidence = when {
                        leftRest && rightRest -> StayBoundaryRestEvidence.BOTH
                        leftRest -> StayBoundaryRestEvidence.LEFT
                        else -> StayBoundaryRestEvidence.RIGHT
                    }
                    val start = boundary.first.time ?: gap.start
                    val end = boundary.second.time ?: gap.end
                    inferredStays.add(
                        RawStay(
                            segmentIndex = -1,
                            // 只引用缺口两侧原始边界点，允许与行程共享引用，不修改行程点列表。
                            points = listOf(boundary.first, boundary.second),
                            lat = (boundary.first.lat + boundary.second.lat) / 2.0,
                            lng = (boundary.first.lng + boundary.second.lng) / 2.0,
                            inferred = true,
                            inferredId = "stay-inferred-$start-$end",
                            boundaryRestEvidence = evidence
                        )
                    )
                }
                else -> {
                    remainingGaps.add(gap)
                }
            }
        }
        val stays = ArrayList<RawStay>(confirmedStays.size + inferredStays.size)
        for (i in confirmedStays.indices) if (active[i]) stays.add(confirmedStays[i])
        stays.addAll(inferredStays)
        return GapInferenceResult(stays, remainingGaps)
    }

    /**
     * G1–G4 共同条件 C0：缺口时长、边界点数、精度、同非空 segment、边界距离。
     * 返回缺口两侧原始边界点；任一条不满足返回 null。
     */
    private fun commonSamePlaceBoundary(
        leftPoints: List<TrackPoint>,
        rightPoints: List<TrackPoint>,
        gapMs: Long,
        params: TimelineParams
    ): Pair<TrackPoint, TrackPoint>? {
        if (gapMs < params.maxGapMs || gapMs < params.minStayDurationMs ||
            gapMs > params.inferredStayMaxGapMs
        ) return null
        if (leftPoints.size < 2 || rightPoints.size < 2) return null
        val leftBoundary = leftPoints.last()
        val rightBoundary = rightPoints.first()
        if (leftBoundary.time == null || rightBoundary.time == null) return null
        if (leftBoundary.kind == KIND_GEOFENCE_PAUSE || rightBoundary.kind == KIND_GEOFENCE_PAUSE) return null
        val segment = leftBoundary.segment
        if (segment.isNullOrBlank() || rightBoundary.segment != segment) return null
        if (!hasValidInferenceAccuracy(leftBoundary, params) ||
            !hasValidInferenceAccuracy(rightBoundary, params)
        ) return null
        if (distanceMeters(leftBoundary.lat, leftBoundary.lng, rightBoundary.lat, rightBoundary.lng) >
            params.inferredStaySamePlaceMeters
        ) return null
        return leftBoundary to rightBoundary
    }

    private fun centroid(points: List<TrackPoint>): Pair<Double, Double> {
        if (points.isEmpty()) return 0.0 to 0.0
        var lat = 0.0
        var lng = 0.0
        for (p in points) {
            lat += p.lat
            lng += p.lng
        }
        return lat / points.size to lng / points.size
    }

    private fun hasValidInferenceAccuracy(point: TrackPoint, params: TimelineParams): Boolean {
        val accuracy = point.accuracy ?: return false
        return accuracy.isFinite() && accuracy > 0.0 &&
            accuracy <= params.inferredStayBoundaryAccuracyMeters
    }

    /**
     * 边界静止状态：true=静止，false=移动，null=无法计算（单点、时间无效等）。
     */
    private fun boundaryRestState(points: List<TrackPoint>, atEnd: Boolean, params: TimelineParams): Boolean? {
        if (points.size < 2) return null
        val a: TrackPoint
        val b: TrackPoint
        if (atEnd) {
            a = points[points.size - 2]
            b = points[points.size - 1]
        } else {
            a = points[0]
            b = points[1]
        }
        val speed = stepSpeedKmh(a, b) ?: return null
        return speed <= params.edgeTrimSpeedKmh
    }

    /** 缺口边界是否仍在移动：单点碎段无法证明静止，交给缺口速度条件兜底。 */
    private fun boundaryMoving(points: List<TrackPoint>, atEnd: Boolean, params: TimelineParams): Boolean {
        if (points.size < 2) return true
        val a: TrackPoint
        val b: TrackPoint
        if (atEnd) {
            a = points[points.size - 2]
            b = points[points.size - 1]
        } else {
            a = points[0]
            b = points[1]
        }
        val speed = stepSpeedKmh(a, b) ?: return false
        return speed > params.edgeTrimSpeedKmh
    }

    private fun stepSpeedKmh(a: TrackPoint, b: TrackPoint): Double? {
        val ta = a.time ?: return null
        val tb = b.time ?: return null
        val dt = tb - ta
        if (dt <= 0L) return null
        val dist = distanceMeters(a.lat, a.lng, b.lat, b.lng)
        val speed = dist / 1000.0 / (dt.toDouble() / 3_600_000.0)
        return speed.takeIf { it.isFinite() }
    }

    // ---------------- 几何与统计 ----------------

    private data class TripRouteMetrics(
        val recordedDistanceMeters: Double,
        val estimatedGapDistanceMeters: Double,
        val avgSpeedKmh: Double
    )

    /**
     * 行程里程/均速口径：
     * - 正式里程只累加缺口之外的连续记录路段，跨缺口两端直线弦长不计入；
     * - 记录路段时长只累加各连续记录切片内部首尾时间差，不包含缺口时间；
     * - 缺口两端直线距离单独汇总为估算值，供展示/审计参考，不进入正式里程。
     */
    private fun tripRouteMetrics(route: List<TrackPoint>, gaps: List<TripGap>): TripRouteMetrics {
        val slices = ArrayList<List<TrackPoint>>()
        if (route.isNotEmpty()) {
            var sliceStart = 0
            for (i in 1 until route.size) {
                if (isGapEdge(route[i - 1], route[i], gaps)) {
                    if (i > sliceStart) slices.add(route.subList(sliceStart, i))
                    sliceStart = i
                }
            }
            if (sliceStart < route.size) slices.add(route.subList(sliceStart, route.size))
        }
        var recordedDistance = 0.0
        var recordedDurationMs = 0L
        for (slice in slices) {
            recordedDistance += routeDistanceMeters(slice)
            val first = slice.firstOrNull()?.time
            val last = slice.lastOrNull()?.time
            if (first != null && last != null && last > first) {
                recordedDurationMs += last - first
            }
        }
        val gapDistance = gaps.sumOf { gap ->
            distanceMeters(gap.fromLat, gap.fromLng, gap.toLat, gap.toLng)
        }
        val hours = recordedDurationMs.toDouble() / 3_600_000.0
        val avgSpeed = if (hours > 0.0) recordedDistance / 1000.0 / hours else 0.0
        return TripRouteMetrics(recordedDistance, gapDistance, avgSpeed)
    }

    private fun isGapEdge(a: TrackPoint, b: TrackPoint, gaps: List<TripGap>): Boolean {
        if (gaps.isEmpty()) return false
        val ta = a.time ?: return false
        val tb = b.time ?: return false
        return gaps.any { gap ->
            gap.fromTime == ta && gap.toTime == tb &&
                gap.fromLat == a.lat && gap.fromLng == a.lng &&
                gap.toLat == b.lat && gap.toLng == b.lng
        }
    }

    private fun routeDistanceMeters(points: List<TrackPoint>): Double {
        if (points.size < 2) return 0.0
        var total = 0.0
        for (i in 1 until points.size) {
            total += distanceMeters(points[i - 1].lat, points[i - 1].lng, points[i].lat, points[i].lng)
        }
        return total
    }

    /** 包围盒对角线（米），对原地 GPS 抖动鲁棒。 */
    private fun extentMeters(points: List<TrackPoint>): Double {
        if (points.isEmpty()) return 0.0
        var minLat = points[0].lat
        var maxLat = points[0].lat
        var minLng = points[0].lng
        var maxLng = points[0].lng
        for (p in points) {
            if (p.lat < minLat) minLat = p.lat
            if (p.lat > maxLat) maxLat = p.lat
            if (p.lng < minLng) minLng = p.lng
            if (p.lng > maxLng) maxLng = p.lng
        }
        return distanceMeters(minLat, minLng, maxLat, maxLng)
    }

    private fun qualityOf(points: List<TrackPoint>, params: TimelineParams): TimelinePointQuality {
        var good = 0
        var unknown = 0
        val known = ArrayList<Double>(points.size)
        for (p in points) {
            val a = p.accuracy
            if (a == null || !a.isFinite() || a <= 0.0) unknown++ else {
                known.add(a)
                if (a <= params.maxAccuracyMeters) good++
            }
        }
        known.sort()
        val median = if (known.isEmpty()) null else if (known.size % 2 == 1) known[known.size / 2] else (known[known.size / 2 - 1] + known[known.size / 2]) / 2.0
        return TimelinePointQuality(points.size, good, unknown, median)
    }

    private class StatsBuilder(private val input: Int) {
        var accepted = 0
        var excludedDiscrete = 0
        var excludedUntimed = 0
        var excludedInvalid = 0
        var excludedAccuracy = 0
        var outliers = 0
        var continuityBreaks = 0
        var droppedShortMovement = 0
        var stayCount = 0
        var inferredStayCount = 0
        var tripCount = 0
        var gapCount = 0
        var uncertainMs = 0L
        var demotedWeakSignalStayCount = 0
        var bridgedGapCount = 0
        fun build() = TimelineAnalysisStats(
            inputPointCount = input,
            acceptedPointCount = accepted,
            excludedDiscreteCount = excludedDiscrete,
            excludedUntimedCount = excludedUntimed,
            excludedInvalidCount = excludedInvalid,
            excludedAccuracyCount = excludedAccuracy,
            outlierCount = outliers,
            continuityBreaks = continuityBreaks,
            droppedShortMovementCount = droppedShortMovement,
            stayCount = stayCount,
            inferredStayCount = inferredStayCount,
            tripCount = tripCount,
            gapCount = gapCount,
            uncertainDurationMs = uncertainMs,
            bridgedGapCount = bridgedGapCount,
            demotedWeakSignalStayCount = demotedWeakSignalStayCount
        )
    }
}

/** 球面距离（米），复用现有 haversine 口径。 */
internal fun timelineDistanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double =
    haversineKm(lat1, lng1, lat2, lng2) * 1000.0

private fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double =
    timelineDistanceMeters(lat1, lng1, lat2, lng2)
