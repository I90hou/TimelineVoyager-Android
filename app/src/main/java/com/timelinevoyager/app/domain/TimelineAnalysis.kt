// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_PHOTO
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
    val maxPlausibleSpeedKmh: Double = 1000.0,
    val stayMaxAverageSpeedKmh: Double = 2.0,
    val edgeTrimSpeedKmh: Double = 2.0,
    val placeMergeRadiusMeters: Double = 100.0
) {
    companion object {
        val DEFAULT = TimelineParams()
    }
}

enum class TimelineStatus { CONFIRMED, INCOMPLETE, UNCERTAIN }
enum class TimelineConfidence { HIGH, MEDIUM, LOW }
enum class GapReason { LOCATION_GAP }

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
    override val confidence: TimelineConfidence = TimelineConfidence.MEDIUM
) : TimelineEvent

/** 行程事件：包含起点、终点、起止时间、路线原始点、里程与整体平均速度。 */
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
    override val confidence: TimelineConfidence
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
    val tripCount: Int = 0,
    val gapCount: Int = 0,
    val uncertainDurationMs: Long = 0L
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

        val cleaned = removeSinglePointOutliers(accepted, params)
        stats.outliers = accepted.size - cleaned.size

        val segments = splitContinuity(cleaned, params) { stats.continuityBreaks++ }

        val rawStays = ArrayList<RawStay>()
        val rawTrips = ArrayList<RawTrip>()
        val rawGaps = ArrayList<RawGap>()

        for ((segIndex, segment) in segments.withIndex()) {
            val stays = detectStays(segment, params)
            for (s in stays) {
                rawStays.add(RawStay(segIndex, s.points, s.lat, s.lng))
            }
            val runs = movingRuns(segment, stays, params) { stats.droppedShortMovement++ }
            for (run in runs) {
                val boundedBefore = run.fromIndex > 0 && stays.any { it.endIndex == run.fromIndex - 1 }
                val boundedAfter = run.toIndex < segment.lastIndex && stays.any { it.startIndex == run.toIndex + 1 }
                val points = segment.subList(run.fromIndex, run.toIndex + 1)
                val status = when {
                    boundedBefore && boundedAfter -> TimelineStatus.CONFIRMED
                    boundedBefore || boundedAfter -> TimelineStatus.INCOMPLETE
                    else -> TimelineStatus.UNCERTAIN
                }
                rawTrips.add(RawTrip(segIndex, points, status))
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

        // 地点编号：按开始时间排序，100 米内复用首次出现的地点编号（与停留事件分开编号）。
        val sortedStays = rawStays.sortedBy { it.points.first().time ?: 0L }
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
            val confidence = when {
                stay.points.size >= 3 && quality.goodAccuracyPoints * 2 >= stay.points.size -> TimelineConfidence.HIGH
                quality.unknownAccuracyPoints == stay.points.size -> TimelineConfidence.LOW
                else -> TimelineConfidence.MEDIUM
            }
            val linked = photos.filter { photo ->
                val pt = photo.time ?: return@filter false
                pt in start..end && distanceMeters(stay.lat, stay.lng, photo.lat, photo.lng) <= params.stayRadiusMeters
            }
            stayEvents.add(
                StayEvent(
                    id = "stay-$start-$placeNumber",
                    placeNumber = placeNumber,
                    lat = stay.lat,
                    lng = stay.lng,
                    startTime = start,
                    endTime = end,
                    points = stay.points.toList(),
                    linkedPhotos = linked.toList(),
                    quality = quality,
                    status = TimelineStatus.CONFIRMED,
                    confidence = confidence
                )
            )
        }

        val sortedTrips = rawTrips.sortedBy { it.points.first().time ?: 0L }
        val tripEvents = ArrayList<TripEvent>()
        for ((index, trip) in sortedTrips.withIndex()) {
            val pts = trip.points
            val start = pts.first()
            val end = pts.last()
            val startMs = start.time ?: 0L
            val endMs = end.time ?: 0L
            val dist = routeDistanceMeters(pts)
            val hours = (endMs - startMs).toDouble() / 3_600_000.0
            val avgKmh = if (hours > 0.0) dist / 1000.0 / hours else 0.0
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
                    confidence = confidence
                )
            )
        }

        val gapEvents = rawGaps.map { gap ->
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
        stats.tripCount = tripEvents.size
        stats.gapCount = gapEvents.size
        stats.uncertainMs = gapEvents.sumOf { it.durationMs }

        return TimelineResult(events.toList(), stats.build(), params, zone)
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
            if (jump || dt >= params.maxGapMs) {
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
        val lng: Double
    )

    private data class RawTrip(
        val segmentIndex: Int,
        val points: List<TrackPoint>,
        val status: TimelineStatus
    )

    private data class RawGap(val start: Long, val end: Long)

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
        stays: List<StayCandidate>,
        params: TimelineParams,
        onDropped: () -> Unit
    ): List<MovingRun> {
        val runs = ArrayList<MovingRun>()
        var next = 0
        for (stay in stays) {
            if (next <= stay.startIndex - 1) addRun(points, next, stay.startIndex - 1, params, runs, onDropped)
            next = stay.endIndex + 1
        }
        if (next <= points.lastIndex) addRun(points, next, points.lastIndex, params, runs, onDropped)
        return runs
    }

    private fun addRun(
        points: List<TrackPoint>,
        from: Int,
        to: Int,
        params: TimelineParams,
        out: MutableList<MovingRun>,
        onDropped: () -> Unit
    ) {
        if (to - from + 1 < 2) {
            if (from <= to) onDropped()
            return
        }
        val sub = points.subList(from, to + 1)
        if (extentMeters(sub) < params.minTripExtentMeters) {
            onDropped()
            return
        }
        out.add(MovingRun(from, to))
    }

    // ---------------- 几何与统计 ----------------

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
        var tripCount = 0
        var gapCount = 0
        var uncertainMs = 0L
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
            tripCount = tripCount,
            gapCount = gapCount,
            uncertainDurationMs = uncertainMs
        )
    }
}

/** 球面距离（米），复用现有 haversine 口径。 */
internal fun timelineDistanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double =
    haversineKm(lat1, lng1, lat2, lng2) * 1000.0

private fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double =
    timelineDistanceMeters(lat1, lng1, lat2, lng2)
