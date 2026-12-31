// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import com.timelinevoyager.app.data.Importers
import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.KIND_WAYPOINT
import com.timelinevoyager.app.data.ParseOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.time.Instant

/**
 * 阶段三补测（A-11）：导入器多格式（GPX/KML/TCX/CSV/Google Records/Google Semantic/通用 JSON）
 * 正常、异常、空输入与边界用例。使用独立构造的参考夹具，不依赖导出器生成。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImporterFormatsSuite {

    private fun success(outcome: ParseOutcome): com.timelinevoyager.app.data.ParsedFile {
        assertTrue("应解析成功，实际：$outcome", outcome is ParseOutcome.Success)
        return (outcome as ParseOutcome.Success).file
    }

    // ---------------- GPX ----------------

    @Test fun gpxSupportsTracksWaypointsRoutesPhotoTypeAccuracyAndSegments() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1" creator="qa" xmlns="http://www.topografix.com/GPX/1/1" xmlns:tv="urn:timelinevoyager:gpx:extensions">
              <trk><name>日常</name><type>track</type><trkseg>
                <trkpt lat="29.5" lon="106.5"><ele>300</ele><time>2026-01-02T03:04:05Z</time><name>P1</name><extensions><tv:accuracy>8.5</tv:accuracy></extensions></trkpt>
                <trkpt lat="29.5005" lon="106.5005"><time>2026-01-02T03:05:05+00:00</time></trkpt>
              </trkseg><trkseg>
                <trkpt lat="29.51" lon="106.51"><time>2026-01-02T03:10:00Z</time></trkpt>
              </trkseg></trk>
              <trk><name>照片轨迹</name><type>photo-location-connection</type><trkseg>
                <trkpt lat="29.52" lon="106.52"><time>2026-01-02T04:00:00Z</time><name>IMG_1</name></trkpt>
              </trkseg></trk>
              <wpt lat="29.53" lon="106.53"><ele>310</ele><time>2026-01-02T05:00:00Z</time><name>到访点</name></wpt>
              <rte><rtept lat="29.54" lon="106.54"><time>2026-01-02T06:00:00Z</time></rtept></rte>
            </gpx>
        """.trimIndent()
        val pts = success(Importers.parseTextOutcome(gpx, "sample.gpx")).points
        assertEquals(6, pts.size)

        val p0 = pts[0]
        assertEquals(29.5, p0.lat, 0.0)
        assertEquals(106.5, p0.lng, 0.0)
        assertEquals(300.0, p0.altitude!!, 0.0)
        assertEquals(8.5, p0.accuracy!!, 0.0)
        assertEquals(Instant.parse("2026-01-02T03:04:05Z").toEpochMilli(), p0.time)
        assertEquals("P1", p0.name)
        assertEquals(KIND_TRACK, p0.kind)
        assertEquals("g:1:1", p0.segment)
        assertEquals("g:1:1", pts[1].segment)
        assertEquals("g:1:2", pts[2].segment)

        val photo = pts[3]
        assertEquals(KIND_PHOTO, photo.kind)
        assertTrue(photo.isDiscrete)
        assertEquals("IMG_1", photo.name)
        assertTrue(photo.meta!!.contains("photo-location-connection"))
        assertTrue(photo.meta!!.contains("照片轨迹"))

        val wp = pts[4]
        assertEquals(KIND_WAYPOINT, wp.kind)
        assertNull(wp.segment)
        assertEquals("到访点", wp.name)

        val rte = pts[5]
        assertEquals(KIND_TRACK, rte.kind)
        assertEquals("r:1", rte.segment)
    }

    @Test fun gpxRejectsInvalidRootMissingCoordsAndTruncatedXml() {
        assertTrue(Importers.parseTextOutcome("<foo/>", "bad.gpx") is ParseOutcome.ParseError)
        assertTrue(Importers.parseTextOutcome("<gpx><trk><trkseg><trkpt lat=\"95\" lon=\"106.5\"/></trkseg></trk></gpx>", "bad.gpx") is ParseOutcome.ParseError)
        assertTrue(Importers.parseTextOutcome("<gpx><trk><trkseg><trkpt lat=\"29.5\" lon=\"106.5\">", "bad.gpx") is ParseOutcome.ParseError)
        assertTrue(Importers.parseTextOutcome("<gpx></gpx>", "empty.gpx") is ParseOutcome.ValidEmpty)
    }

    // ---------------- KML ----------------

    @Test fun kmlParsesPointPlacemarksCoordinatesAltitudeDataTimeAndKinds() {
        val kml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <kml xmlns="http://www.opengis.net/kml/2.2"><Document>
              <Placemark><name>点1</name><Point><coordinates>106.5,29.5,300</coordinates></Point>
                <ExtendedData>
                  <Data name="accuracy"><value>12.5</value></Data>
                  <Data name="speed"><value>3.2</value></Data>
                  <Data name="kind"><value>photo</value></Data>
                  <Data name="segment"><value>k1</value></Data>
                  <Data name="time"><value>2026-01-02T03:04:05Z</value></Data>
                  <Data name="title"><value>A &amp; B</value></Data>
                </ExtendedData>
              </Placemark>
              <Placemark><Point><coordinates>106.6, 29.6</coordinates></Point>
                <when>2026-01-02T04:00:00Z</when>
                <ExtendedData><Data name="point_type"><value>waypoint</value></Data></ExtendedData>
              </Placemark>
              <Placemark><LineString><coordinates>106.5,29.5,0 106.6,29.6,0</coordinates></LineString></Placemark>
            </Document></kml>
        """.trimIndent()
        val pts = success(Importers.parseTextOutcome(kml, "sample.kml")).points
        assertEquals(2, pts.size) // LineString 无 Point 被跳过

        val p0 = pts[0]
        assertEquals(29.5, p0.lat, 0.0)
        assertEquals(106.5, p0.lng, 0.0)
        assertEquals(300.0, p0.altitude!!, 0.0)
        assertEquals(12.5, p0.accuracy!!, 0.0)
        assertEquals(3.2, p0.velocity!!, 0.0)
        assertEquals(KIND_PHOTO, p0.kind)
        assertEquals("k1", p0.segment)
        assertEquals("点1", p0.name)
        assertEquals(Instant.parse("2026-01-02T03:04:05Z").toEpochMilli(), p0.time)
        assertTrue(p0.meta!!.contains("A & B"))

        val p1 = pts[1]
        assertEquals(29.6, p1.lat, 0.0)
        assertEquals(106.6, p1.lng, 0.0)
        assertEquals(KIND_WAYPOINT, p1.kind)
        assertEquals(Instant.parse("2026-01-02T04:00:00Z").toEpochMilli(), p1.time)
    }

    @Test fun kmlRejectsInvalidXmlNonKmlRootBadCoordinatesAndTruncation() {
        assertTrue(Importers.parseTextOutcome("<notkml/>", "x.kml") is ParseOutcome.ParseError)
        assertTrue(Importers.parseTextOutcome("<kml><Document><Placemark><Point><coordinates>abc,29.5</coordinates></Point></Placemark></Document></kml>", "x.kml") is ParseOutcome.ParseError)
        assertTrue(Importers.parseTextOutcome("<kml><Document><Placemark>", "x.kml") is ParseOutcome.ParseError)
        assertTrue(Importers.parseTextOutcome("<kml><Document></Document></kml>", "x.kml") is ParseOutcome.ValidEmpty)
        val bom = "\uFEFF  " + "<kml><Document><Placemark><Point><coordinates>106.5,29.5</coordinates></Point></Placemark></Document></kml>"
        assertEquals(1, success(Importers.parseTextOutcome(bom, "noext")).points.size)
    }

    // ---------------- TCX ----------------

    @Test fun tcxParsesLapsTracksPositionTimeAltitudeAndSegments() {
        val tcx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <TrainingCenterDatabase xmlns="http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2">
              <Activities><Activity Sport="Biking">
                <Lap StartTime="2026-01-02T03:00:00Z"><Track>
                  <Trackpoint><Time>2026-01-02T03:00:00Z</Time><Position><LatitudeDegrees>29.5</LatitudeDegrees><LongitudeDegrees>106.5</LongitudeDegrees></Position><AltitudeMeters>300</AltitudeMeters></Trackpoint>
                  <Trackpoint><Time>2026-01-02T03:01:00Z</Time><Position><LatitudeDegrees>29.501</LatitudeDegrees><LongitudeDegrees>106.501</LongitudeDegrees></Position></Trackpoint>
                  <Trackpoint><Time>2026-01-02T03:02:00Z</Time></Trackpoint>
                </Track><Track>
                  <Trackpoint><Time>2026-01-02T03:03:00Z</Time><Position><LatitudeDegrees>29.502</LatitudeDegrees><LongitudeDegrees>106.502</LongitudeDegrees></Position></Trackpoint>
                </Track></Lap>
                <Lap StartTime="2026-01-02T04:00:00Z"><Track>
                  <Trackpoint><Time>2026-01-02T04:00:00Z</Time><Position><LatitudeDegrees>29.51</LatitudeDegrees><LongitudeDegrees>106.51</LongitudeDegrees></Position></Trackpoint>
                </Track></Lap>
              </Activity></Activities>
            </TrainingCenterDatabase>
        """.trimIndent()
        val pts = success(Importers.parseTextOutcome(tcx, "ride.tcx")).points
        assertEquals(4, pts.size) // 无 Position 的 Trackpoint 被跳过
        val p0 = pts[0]
        assertEquals(29.5, p0.lat, 0.0)
        assertEquals(106.5, p0.lng, 0.0)
        assertEquals(300.0, p0.altitude!!, 0.0)
        assertEquals(Instant.parse("2026-01-02T03:00:00Z").toEpochMilli(), p0.time)
        assertEquals(KIND_TRACK, p0.kind)
        assertEquals("tcx:1:1", p0.segment)
        assertEquals("tcx:1:1", pts[1].segment)
        assertEquals("tcx:1:2", pts[2].segment)
        assertEquals("tcx:2:1", pts[3].segment)
    }

    @Test fun tcxRejectsInvalidRootTruncationAndEmptyIsValidEmpty() {
        assertTrue(Importers.parseTextOutcome("<foo/>", "x.tcx") is ParseOutcome.ParseError)
        assertTrue(Importers.parseTextOutcome("<TrainingCenterDatabase><Activities>", "x.tcx") is ParseOutcome.ParseError)
        assertTrue(Importers.parseTextOutcome("<TrainingCenterDatabase></TrainingCenterDatabase>", "x.tcx") is ParseOutcome.ValidEmpty)
        // 流式入口（.tcx 扩展名）
        val streamOut = Importers.parseStreamOutcome(ByteArrayInputStream("<TrainingCenterDatabase></TrainingCenterDatabase>".toByteArray()), "empty.tcx")
        assertTrue(streamOut is ParseOutcome.ValidEmpty)
    }

    // ---------------- CSV ----------------

    @Test fun csvParsesHeaderAliasesQuotesBomCrlfAndSkipsInvalidRows() {
        val csv = "\uFEFF" +
            "y,x,timestamp,name,accuracy,altitude,speed,point_type,segment_id,meta\r\n" +
            "29.5,106.5,1767323045,\"含逗号, 与\"\"双引号\"\"\",8.5,300,1.5,photo,seg-a,\"{\"\"k\"\":1}\"\r\n" +
            "29.51,106.51,2026-01-02T03:05:05Z,普通点,,,,,,\r\n" +
            "abc,106.5,1767323045,坏坐标,,,,,,\r\n" +
            "29.52,106.52,not-a-time,坏时间,,,,,,\r\n" +
            "29.53,106.53,,无时间点,,,,,,\r\n"
        val outcome = Importers.parseTextOutcome(csv, "data.csv")
        val file = success(outcome)
        assertEquals(3, file.points.size) // 坏坐标、坏时间 2 行被跳过；无时间行保留
        assertEquals(2, file.skipped)

        val p0 = file.points[0]
        assertEquals(29.5, p0.lat, 0.0)
        assertEquals(106.5, p0.lng, 0.0)
        assertEquals(1767323045_000L, p0.time)
        assertEquals("含逗号, 与\"双引号\"", p0.name)
        assertEquals(8.5, p0.accuracy!!, 0.0)
        assertEquals(300.0, p0.altitude!!, 0.0)
        assertEquals(1.5, p0.velocity!!, 0.0)
        assertEquals(KIND_PHOTO, p0.kind)
        assertEquals("seg-a", p0.segment)
        assertEquals("{\"k\":1}", p0.meta)

        val p1 = file.points[1]
        assertEquals(Instant.parse("2026-01-02T03:05:05Z").toEpochMilli(), p1.time)
        assertEquals("普通点", p1.name)
        assertNull(p1.accuracy)
        assertNull(p1.segment)
        assertEquals(KIND_TRACK, p1.kind)

        assertNull(file.points[2].time) // 空时间列保留为无时间点
        assertEquals("无时间点", file.points[2].name)
    }

    @Test fun csvDetectsHeaderlessExtensionAndHandlesErrorsAndEmpty() {
        // 无 .csv 扩展名，由表头识别
        val auto = "lat,lon,time\n29.5,106.5,2026-01-02T03:04:05Z\n"
        assertEquals(1, success(Importers.parseTextOutcome(auto, "export.txt")).points.size)

        // iso_time 优先于 time 列
        val pref = "latitude,longitude,iso_time,time\n29.5,106.5,2026-01-02T03:04:05Z,garbage\n"
        val p = success(Importers.parseTextOutcome(pref, "p.csv")).points.single()
        assertEquals(Instant.parse("2026-01-02T03:04:05Z").toEpochMilli(), p.time)

        // 仅表头 → ValidEmpty
        assertTrue(Importers.parseTextOutcome("latitude,longitude\n", "e.csv") is ParseOutcome.ValidEmpty)
        // 全部坏行 → ParseError
        assertTrue(Importers.parseTextOutcome("latitude,longitude\nbad,106.5\n", "e.csv") is ParseOutcome.ParseError)
        // 缺坐标列 → ParseError
        assertTrue(Importers.parseTextOutcome("foo,bar\n1,2\n", "e.csv") is ParseOutcome.ParseError)
        // 引号未闭合（截断）→ ParseError
        assertTrue(Importers.parseTextOutcome("latitude,longitude,name\n29.5,106.5,\"未闭合\n", "e.csv") is ParseOutcome.ParseError)
        // 空文件 → ParseError（缺少表头）
        assertTrue(Importers.parseTextOutcome("   ", "e.csv") is ParseOutcome.ParseError)
    }

    // ---------------- Google Records / Semantic ----------------

    @Test fun googleRecordsJsonParsesE7CoordinatesTimestampsAndMetadata() {
        val json = """
            {"locations":[
              {"latitudeE7":295000000,"longitudeE7":1065000000,"timestamp":"2026-01-02T03:04:05Z","accuracy":10,"altitude":300,"velocity":5},
              {"latitudeE7":295010000,"longitudeE7":1065100000,"timestamp":1767323105000,"accuracy":20},
              {"latitudeE7":-900000001,"longitudeE7":0,"timestamp":1767323105000}
            ]}
        """.trimIndent()
        val pts = success(Importers.parseTextOutcome(json, "records.json")).points
        assertEquals(2, pts.size) // 越界（lat < -90）被过滤
        val p0 = pts[0]
        assertEquals(29.5, p0.lat, 1e-9)
        assertEquals(106.5, p0.lng, 1e-9)
        assertEquals(Instant.parse("2026-01-02T03:04:05Z").toEpochMilli(), p0.time)
        assertEquals(10.0, p0.accuracy!!, 0.0)
        assertEquals(300.0, p0.altitude!!, 0.0)
        assertEquals(5.0, p0.velocity!!, 0.0)
        assertEquals(1767323105000L, pts[1].time)

        assertTrue(Importers.parseTextOutcome("{\"locations\":[]}", "empty.json") is ParseOutcome.ValidEmpty)
    }

    @Test fun googleSemanticTimelineObjectsParsesSegmentsWaypointsAndPlaceVisits() {
        val json = """
            {"timelineObjects":[
              {"activitySegment":{
                "durationStartTimestamp":"2026-01-02T03:00:00Z",
                "durationEndTimestamp":"2026-01-02T03:10:00Z",
                "startLocation":{"latitudeE7":295000000,"longitudeE7":1065000000},
                "endLocation":{"latitudeE7":295010000,"longitudeE7":1065100000},
                "waypointPath":{"waypoints":[{"latE7":295005000,"lngE7":1065050000}]},
                "simplifiedRawPath":{"points":[{"latE7":295002000,"lngE7":1065020000,"timestamp":"2026-01-02T03:05:00Z"}]}
              }},
              {"placeVisit":{
                "location":{"latitudeE7":295020000,"longitudeE7":1065200000},
                "durationStartTimestamp":"2026-01-02T04:00:00Z"
              }},
              {"placeVisit":{"location":{"latitudeE7":999999999,"longitudeE7":1065200000},"durationStartTimestamp":"2026-01-02T04:00:00Z"}}
            ]}
        """.trimIndent()
        val pts = success(Importers.parseTextOutcome(json, "semantic.json")).points
        assertEquals(5, pts.size) // start/end/waypoint/raw/placeVisit；越界 placeVisit 丢弃
        assertEquals(29.5, pts[0].lat, 1e-9)
        assertEquals(Instant.parse("2026-01-02T03:00:00Z").toEpochMilli(), pts[0].time)
        assertEquals(Instant.parse("2026-01-02T03:10:00Z").toEpochMilli(), pts[1].time)
        assertEquals(Instant.parse("2026-01-02T03:00:00Z").toEpochMilli(), pts[2].time) // waypoint 用 durationStart
        assertEquals(Instant.parse("2026-01-02T03:05:00Z").toEpochMilli(), pts[3].time)
        assertEquals(Instant.parse("2026-01-02T04:00:00Z").toEpochMilli(), pts[4].time)
        assertEquals("timelineObjects 空数组应 ValidEmpty",
            true, Importers.parseTextOutcome("{\"timelineObjects\":[]}", "e.json") is ParseOutcome.ValidEmpty)
    }

    // ---------------- 通用 JSON 边界 ----------------

    @Test fun genericJsonArraysPointsSingleObjectAndErrors() {
        val arr = "[{\"lat\":29.5,\"lng\":106.5,\"time\":1767323045000},{\"lat\":95,\"lng\":106.5},{\"lat\":29.6,\"lng\":106.6,\"name\":\"ok\"}]"
        val file = success(Importers.parseTextOutcome(arr, "a.json"))
        assertEquals(2, file.points.size)
        assertEquals(1, file.skipped)
        assertEquals(1767323045000L, file.points[0].time)

        val points = "{\"points\":[{\"latitude\":29.5,\"longitude\":106.5,\"timestamp\":1767323045}]}"
        val p = success(Importers.parseTextOutcome(points, "p.json")).points.single()
        assertEquals(1767323045_000L, p.time)

        val single = "{\"lat\":29.5,\"lng\":106.5}"
        val sp = success(Importers.parseTextOutcome(single, "single.json")).points.single()
        assertNull(sp.time)

        assertTrue(Importers.parseTextOutcome("[]", "e.json") is ParseOutcome.ValidEmpty)
        assertTrue(Importers.parseTextOutcome("{\"points\":[]}", "e.json") is ParseOutcome.ValidEmpty)
        assertTrue(Importers.parseTextOutcome("{\"foo\":1}", "e.json") is ParseOutcome.ParseError)
        assertTrue(Importers.parseTextOutcome("[{\"lat\":95,\"lng\":106.5}]", "e.json") is ParseOutcome.ParseError)
        // 尾随多余内容
        assertTrue(Importers.parseTextOutcome("{\"lat\":29.5,\"lng\":106.5}\n{}", "e.json") is ParseOutcome.ParseError)
        // 截断 JSON
        assertTrue(Importers.parseTextOutcome("{\"lat\":29.5,\"lng\":", "e.json") is ParseOutcome.ParseError)
        // 不支持的 XML 与未知文本
        assertTrue(Importers.parseTextOutcome("<foo></foo>", "x.xml") is ParseOutcome.ParseError)
        assertTrue(Importers.parseTextOutcome("not a track file", "x.txt") is ParseOutcome.ParseError)
        // 非法数值/非有限值不会进入结果
        assertTrue(Importers.parseTextOutcome("[{\"lat\":\"NaN\",\"lng\":106.5}]", "e.json") is ParseOutcome.ParseError)
    }

    @Test fun dedupWithinFileKeepsFirstAndPrefersNonUnknownKind() {
        val a = com.timelinevoyager.app.data.TrackPoint(29.5, 106.5, 1000L, null, kind = "unknown", segment = "s1")
        val b = com.timelinevoyager.app.data.TrackPoint(29.5, 106.5, 1000L, "real", kind = KIND_TRACK, segment = "s2")
        val c = com.timelinevoyager.app.data.TrackPoint(29.5, 106.5, 1000L, "photo", kind = KIND_PHOTO, segment = null)
        val one = Importers.dedupWithinFile(listOf(a, c))
        assertEquals(1, one.size)
        assertEquals("unknown kind 应被非 unknown 记录替换", KIND_PHOTO, one[0].kind)
        val two = Importers.dedupWithinFile(listOf(b, c))
        assertEquals(1, two.size)
        assertEquals("首个有效记录保留", KIND_TRACK, two[0].kind)
        val same = Importers.dedupWithinFile(listOf(b, b.copy(name = "later")))
        assertEquals("首个记录不被后一条覆盖", "real", same.single().name)
    }

    @Test fun parseTimestampHandlesSecondsMillisIsoAndInvalid() {
        assertEquals(1767323045_000L, Importers.parseTimestamp(1767323045))
        assertEquals(1767323045_000L, Importers.parseTimestamp(1767323045_000L))
        assertEquals(1767323045_000L, Importers.parseTimestamp("1767323045"))
        assertEquals(1767323045_000L, Importers.parseTimestamp("2026-01-02T03:04:05Z"))
        assertEquals(1767323045_000L, Importers.parseTimestamp("2026-01-02T11:04:05+08:00"))
        assertNull(Importers.parseTimestamp(""))
        assertNull(Importers.parseTimestamp("not-a-time"))
        assertNull(Importers.parseTimestamp(-5))
        assertNull(Importers.parseTimestamp(Double.NaN))
        assertNotNull(Importers.parseTimestamp("2026-01-02 03:04:05"))
    }
}
