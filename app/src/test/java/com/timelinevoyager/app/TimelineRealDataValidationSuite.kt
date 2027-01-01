package com.timelinevoyager.app

import com.timelinevoyager.app.data.Importers
import com.timelinevoyager.app.data.ParseOutcome
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.TimelineAnalyzer
import com.timelinevoyager.app.domain.TimelineParams
import com.timelinevoyager.app.domain.TimelineStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 真实历史轨迹离线验证：仅在设置环境变量 TIMELINE_REAL_DATA 指向 TimelineVoyager 备份 JSON 时运行。
 * 只读原始备份，不写回、不修改任何点；按本地日期（Asia/Shanghai）分组后输出验证统计。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TimelineRealDataValidationSuite {

    @Test
    fun validateRealBackupDays() {
        val path = System.getenv("TIMELINE_REAL_DATA")
        assumeTrue("未设置 TIMELINE_REAL_DATA，跳过真实数据验证", !path.isNullOrBlank())
        val file = File(path!!)
        assumeTrue("真实数据文件不存在：$path", file.exists())

        val outcome = Importers.parseBackupText(file.readText())
        assertTrue("真实备份解析结果：$outcome", outcome is ParseOutcome.Success)
        val parsed = (outcome as ParseOutcome.Success).file
        val points: List<TrackPoint> = parsed.backup?.points?.map { it.point } ?: parsed.points
        assertTrue("真实数据点过少", points.size > 1000)

        val zone = ZoneId.of("Asia/Shanghai")
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        val grouped = points.filter { it.time != null }.groupBy {
            Instant.ofEpochMilli(it.time!!).atZone(zone).toLocalDate().format(fmt)
        }

        // 覆盖全部 >=100 点的有轨迹日期，另固定抽查用户最近三天高密度数据
        val denseDays = grouped.filterValues { it.size >= 100 }.keys.sorted()
        val targetDays = (denseDays + listOf("2026-12-26", "2026-12-27", "2026-12-28")).distinct()
        // 详细抽查日：高密度/多停留/多次出行/定位中断/全照片/近期三天，共 10 天
        val focusDays = linkedSetOf(
            "2026-12-26", "2026-12-27", "2026-12-28",
            "2023-08-14", "2023-08-18", "2023-08-29", "2023-08-31",
            "2023-09-03", "2023-09-09", "2024-03-23"
        )
        val detailTimeFmt = DateTimeFormatter.ofPattern("MM-dd HH:mm")
        fun fmtTime(t: Long): String = Instant.ofEpochMilli(t).atZone(zone).format(detailTimeFmt)
        var analyzedDays = 0
        var totalStays = 0
        var totalTrips = 0
        var totalGaps = 0
        var totalExcluded = 0
        var totalOutliers = 0
        var totalDropped = 0
        var totalMs = 0L
        for (day in targetDays) {
            val dayPoints = grouped[day].orEmpty()
            if (dayPoints.size < 50) continue
            analyzedDays++
            val t0 = System.nanoTime()
            val r = TimelineAnalyzer.analyze(dayPoints, TimelineParams.DEFAULT, zone)
            val ms = (System.nanoTime() - t0) / 1_000_000L
            totalMs += ms
            val excluded = r.stats.excludedDiscreteCount + r.stats.excludedUntimedCount +
                r.stats.excludedInvalidCount + r.stats.excludedAccuracyCount
            totalStays += r.stays.size
            totalTrips += r.trips.size
            totalGaps += r.gaps.size
            totalExcluded += excluded
            totalOutliers += r.stats.outlierCount
            totalDropped += r.stats.droppedShortMovementCount
            val maxStayMin = r.stays.maxOfOrNull { it.durationMs }?.div(60_000L) ?: 0L
            val tripKm = r.trips.sumOf { it.distanceMeters } / 1000.0
            println(
                "REALDATA day=$day input=${dayPoints.size} accepted=${r.stats.acceptedPointCount} " +
                    "stays=${r.stays.size} trips=${r.trips.size} gaps=${r.gaps.size} " +
                    "excluded=$excluded outliers=${r.stats.outlierCount} dropped=${r.stats.droppedShortMovementCount} " +
                    "maxStayMin=$maxStayMin tripKm=${"%.1f".format(tripKm)} ms=$ms"
            )
            if (day in focusDays) {
                val timedRaw = dayPoints.filter { it.time != null }.sortedBy { it.time }
                val largestRawGapMs = timedRaw.zipWithNext().maxOfOrNull { (a, b) -> (b.time ?: 0L) - (a.time ?: 0L) } ?: 0L
                val first = timedRaw.firstOrNull()
                val last = timedRaw.lastOrNull()
                println(
                    "FOCUS day=$day raw=${dayPoints.size} first=${fmtTime(first?.time ?: 0L)}@${first?.lat},${first?.lng} " +
                        "last=${fmtTime(last?.time ?: 0L)}@${last?.lat},${last?.lng} " +
                        "largestRawGapMin=${largestRawGapMs / 60_000L} excludedRatio=${"%.2f".format(excluded.toDouble() / dayPoints.size)}"
                )
                r.stays.forEach { s ->
                    println(
                        "DETAIL_STAY day=$day id=${s.id} ${fmtTime(s.startTime)}~${fmtTime(s.endTime)} " +
                            "durMin=${s.durationMs / 60_000L} lat=${"%.6f".format(s.lat)} lng=${"%.6f".format(s.lng)} " +
                            "points=${s.points.size} goodAcc=${s.quality.goodAccuracyPoints} medianAcc=${s.quality.medianAccuracyMeters} " +
                            "place=${s.placeNumber} photos=${s.linkedPhotos.size} status=${s.status} conf=${s.confidence}"
                    )
                }
                r.trips.forEach { t ->
                    val suspicious = t.avgSpeedKmh > 300.0 || t.distanceMeters > 300_000.0
                    val note = if (suspicious) " SUSPECT_TRIP" else ""
                    println(
                        "DETAIL_TRIP day=$day id=${t.id} ${fmtTime(t.startTime)}~${fmtTime(t.endTime)} " +
                            "durMin=${t.durationMs / 60_000L} km=${"%.2f".format(t.distanceMeters / 1000.0)} " +
                            "avgKmh=${"%.1f".format(t.avgSpeedKmh)} " +
                            "start=${"%.6f".format(t.startLat)},${"%.6f".format(t.startLng)} " +
                            "end=${"%.6f".format(t.endLat)},${"%.6f".format(t.endLng)} " +
                            "routePts=${t.route.size} status=${t.status} conf=${t.confidence}$note"
                    )
                    if (suspicious) {
                        val a = t.route.first()
                        val b = t.route.last()
                        println(
                            "EVIDENCE_TRIP day=$day id=${t.id} rawStart=${a.time}@${a.lat},${a.lng} " +
                                "rawEnd=${b.time}@${b.lat},${b.lng}"
                        )
                    }
                }
                r.gaps.forEach { g ->
                    val suspicious = g.durationMs > 4 * 3_600_000L
                    val prev = timedRaw.lastOrNull { (it.time ?: Long.MIN_VALUE) <= g.startTime }
                    val next = timedRaw.firstOrNull { (it.time ?: Long.MAX_VALUE) >= g.endTime }
                    println(
                        "DETAIL_GAP day=$day ${fmtTime(g.startTime)}~${fmtTime(g.endTime)} " +
                            "durMin=${g.durationMs / 60_000L} " +
                            "prevRaw=${prev?.time}@${prev?.lat},${prev?.lng} " +
                            "nextRaw=${next?.time}@${next?.lat},${next?.lng}" +
                            if (suspicious) " SUSPECT_LONG_GAP" else ""
                    )
                }
            }
            // 不变量检查：事件有序、不重叠、停留达到最短阈值、分析结果可重复
            for (i in 0 until r.events.lastIndex) {
                assertTrue("事件时间重叠 ${day}: ${r.events[i].id} / ${r.events[i + 1].id}",
                    r.events[i].endTime <= r.events[i + 1].startTime)
            }
            assertTrue("停留时长低于阈值 $day", r.stays.all { it.durationMs >= TimelineParams.DEFAULT.minStayDurationMs })
            assertTrue("行程状态非法 $day", r.trips.all { it.status == TimelineStatus.CONFIRMED || it.status == TimelineStatus.INCOMPLETE || it.status == TimelineStatus.UNCERTAIN })
            assertTrue("行程距离非正 $day", r.trips.all { it.distanceMeters > 0.0 && it.distanceMeters.isFinite() })
            val again = TimelineAnalyzer.analyze(dayPoints, TimelineParams.DEFAULT, zone)
            assertEquals("重分析结果不一致 $day", r.events.map { it.id to it.startTime to it.endTime }, again.events.map { it.id to it.startTime to it.endTime })
        }
        println("REALDATA total points=${points.size} days=$analyzedDays stays=$totalStays trips=$totalTrips gaps=$totalGaps excluded=$totalExcluded outliers=$totalOutliers dropped=$totalDropped totalMs=$totalMs")
        assertTrue("真实数据未产生任何停留/行程事件", totalStays + totalTrips > 0)
    }
}
