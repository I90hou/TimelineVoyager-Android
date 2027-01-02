// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.GeofencePauseHistory
import com.timelinevoyager.app.domain.TimelineAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
class GeofencePauseHistorySuite {
    private val zone = GeofenceZone(
        id = "z1", name = "家", lat = 29.56301, lng = 106.55164, radiusMeters = 150, pauseRecording = true
    )

    @Test fun openAndClosePersistsPeriod() {
        val t0 = 1_700_000_000_000L
        val opened = GeofencePauseHistory.open(null, zone, t0)
        val afterOpen = GeofencePauseHistory.decode(opened)
        assertEquals(1, afterOpen.size)
        assertEquals(null, afterOpen[0].endTime)
        assertEquals("家", afterOpen[0].name)

        // 同一围栏重复打开不产生重复记录
        val reopened = GeofencePauseHistory.open(opened, zone, t0 + 60_000L)
        assertEquals(1, GeofencePauseHistory.decode(reopened).size)

        val closed = GeofencePauseHistory.decode(GeofencePauseHistory.close(reopened, t0 + 2 * 3_600_000L))
        assertEquals(1, closed.size)
        assertEquals(t0, closed[0].startTime)
        assertEquals(t0 + 2 * 3_600_000L, closed[0].endTime)
    }

    @Test fun pausePeriodBecomesStayInsteadOfGap() {
        val zoneId = ZoneId.of("Asia/Shanghai")
        val day = java.time.LocalDate.of(2026, 1, 1)
        val dayStart = day.atStartOfDay(zoneId).toInstant().toEpochMilli()
        fun at(min: Int) = dayStart + min * 60_000L
        val period = GeofencePauseHistory.decode(
            GeofencePauseHistory.close(GeofencePauseHistory.open(null, zone, at(9 * 60)), at(11 * 60 + 30))
        )
        val synthetic = GeofencePauseHistory.syntheticPoints(
            period,
            dayStart,
            day.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli(),
            nowMs = at(12 * 60)
        )
        assertEquals(2, synthetic.size)
        val raw = listOf(
            TrackPoint(lat = 29.5620, lng = 106.5500, time = at(8 * 60 + 50), accuracy = 8.0, kind = KIND_TRACK),
            TrackPoint(lat = 29.5628, lng = 106.5510, time = at(8 * 60 + 59), accuracy = 8.0, kind = KIND_TRACK)
        ) + synthetic + listOf(
            TrackPoint(lat = 29.5640, lng = 106.5525, time = at(11 * 60 + 35), accuracy = 8.0, kind = KIND_TRACK),
            TrackPoint(lat = 29.5650, lng = 106.5535, time = at(11 * 60 + 45), accuracy = 8.0, kind = KIND_TRACK)
        )
        val result = TimelineAnalyzer.analyze(raw.sortedBy { it.time }, zone = zoneId)
        assertTrue("不应再出现定位中断", result.gaps.isEmpty())
        val stay = result.stays.firstOrNull { kotlin.math.abs(it.lat - zone.lat) < 1e-6 && kotlin.math.abs(it.lng - zone.lng) < 1e-6 }
        assertNotNull("围栏暂停应识别为地点停留", stay)
        assertEquals(at(9 * 60), stay!!.startTime)
        assertEquals(at(11 * 60 + 30), stay.endTime)
    }

    @Test fun syntheticPointsOnlyIncludeOverlappingDay() {
        val dayId = ZoneId.of("Asia/Shanghai")
        val day = java.time.LocalDate.of(2026, 1, 2)
        val dayStart = day.atStartOfDay(dayId).toInstant().toEpochMilli()
        val dayEnd = day.plusDays(1).atStartOfDay(dayId).toInstant().toEpochMilli()
        val before = dayStart - 3_600_000L
        val period = GeofencePauseHistory.decode(
            GeofencePauseHistory.open(null, zone, before + 1_000_000L) // still open into 1月2日
        )
        val points = GeofencePauseHistory.syntheticPoints(period, dayStart, dayEnd, nowMs = dayStart + 3_600_000L)
        assertEquals(2, points.size)
        assertEquals(dayStart, points[0].time)
        assertEquals(dayStart + 3_600_000L, points[1].time)
    }
}
