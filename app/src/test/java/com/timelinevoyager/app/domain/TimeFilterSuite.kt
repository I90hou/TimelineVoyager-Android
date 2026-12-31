// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset

class TimeFilterSuite {
    private val utc = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 12, 30)

    private fun at(text: String): Long = Instant.parse(text).toEpochMilli()

    @Test
    fun yearMonthDaySelectionsFilterByLocalCalendarFields() {
        val t = at("2026-12-30T10:00:00Z")
        assertTrue(TimeSelection.All.matches(t, utc))
        assertTrue(TimeSelection.Year(2026).matches(t, utc))
        assertFalse(TimeSelection.Year(2025).matches(t, utc))
        assertTrue(TimeSelection.Month(2026, 12).matches(t, utc))
        assertFalse(TimeSelection.Month(2026, 11).matches(t, utc))
        assertTrue(TimeSelection.Day(LocalDate.of(2026, 12, 30)).matches(t, utc))
        assertFalse(TimeSelection.Day(LocalDate.of(2026, 12, 29)).matches(t, utc))
        assertFalse(TimeSelection.Day(LocalDate.of(2026, 12, 30)).matches(null, utc))
    }

    @Test
    fun monthAndDayWindowsAreHalfOpen() {
        val month = TimeSelection.Month(2026, 12).window(utc)!!
        assertEquals(at("2026-12-01T00:00:00Z"), month.startMs)
        assertEquals(at("2027-01-01T00:00:00Z"), month.endMs)
        assertTrue(month.contains(at("2026-12-31T23:59:59Z")))
        assertFalse(month.contains(at("2027-01-01T00:00:00Z")))

        val day = TimeSelection.Day(LocalDate.of(2026, 12, 30)).window(utc)!!
        assertEquals(at("2026-12-30T00:00:00Z"), day.startMs)
        assertEquals(at("2026-12-31T00:00:00Z"), day.endMs)
    }

    @Test
    fun labelsAndCacheTokensAreStable() {
        assertEquals("今日", TimeSelection.Day(today).displayLabel(today))
        assertEquals("12月29日", TimeSelection.Day(today.minusDays(1)).displayLabel(today))
        assertEquals("全部年份", TimeSelection.All.displayLabel(today))
        assertEquals("year=ALL", TimeSelection.All.cacheToken())
        assertEquals("year=2026", TimeSelection.Year(2026).cacheToken())
        assertEquals("month=2026-12", TimeSelection.Month(2026, 12).cacheToken())
        assertEquals("day=2026-12-30", TimeSelection.Day(today).cacheToken())
        assertNotEquals(
            TimeSelection.Month(2026, 12).cacheToken(),
            TimeSelection.Month(2025, 12).cacheToken()
        )
    }

    @Test
    fun timeOptionsCollectUniqueMonthsAndDaysDescending() {
        val points = listOf(
            TrackPoint(30.0, 104.0, at("2026-12-30T01:00:00Z"), kind = KIND_TRACK),
            TrackPoint(30.0, 104.0, at("2026-12-30T02:00:00Z"), kind = KIND_TRACK),
            TrackPoint(30.0, 104.0, at("2026-11-02T01:00:00Z"), kind = KIND_PHOTO),
            TrackPoint(30.0, 104.0, null, kind = KIND_PHOTO)
        )
        val options = buildTimeOptions(points, utc)
        assertEquals(listOf(YearMonth.of(2026, 12), YearMonth.of(2026, 11)), options.months)
        assertEquals(listOf(LocalDate.of(2026, 12, 30), LocalDate.of(2026, 11, 2)), options.days)
    }

    @Test
    fun heatScenesApplyMonthWindowAndExcludeUntimedPhotos() {
        val points = listOf(
            TrackPoint(30.0, 104.0, at("2026-12-30T01:00:00Z"), accuracy = 10.0, kind = KIND_TRACK),
            TrackPoint(30.1, 104.1, at("2026-11-30T01:00:00Z"), accuracy = 10.0, kind = KIND_TRACK),
            TrackPoint(30.0, 104.0, at("2026-12-30T01:00:00Z"), kind = KIND_PHOTO),
            TrackPoint(30.0, 104.0, null, kind = KIND_PHOTO)
        )
        val window = TimeSelection.Month(2026, 12).window(utc)
        val gps = GpsActivityHeatScene.build(points, year = null, zone = utc, window = window)
        assertEquals(1, gps.validRecordCount)
        val photo = PhotoHeatScene.build(points, year = null, zone = utc, window = window)
        assertEquals(1, photo.rawCount)
    }
}
