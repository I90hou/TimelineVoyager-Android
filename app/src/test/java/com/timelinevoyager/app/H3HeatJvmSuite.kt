// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.GeoBounds
import com.timelinevoyager.app.domain.H3HeatScene
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 阶段三补测：H3 分辨率映射与空数据/无时间点/边界输入的稳定行为。
 *
 * 说明：H3 聚合依赖 `com.uber:h3-android` 的 Android 原生库，JVM 单元测试环境无法加载该 .so，
 * 因此已知坐标编码、经过/停留权重、视口一致性与性能仍由 `androidTest/.../H3AndAdminDeviceTest`
 * 在设备/模拟器上验证（见 TEST_MATRIX.md）；本套件只覆盖不依赖原生库的确定逻辑，
 * 不把空结果当作聚合正确性证据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class H3HeatJvmSuite {

    @Test fun resolutionMappingBoundariesMatchDesign() {
        assertEquals(2, H3HeatScene.resolutionForZoom(0.0))
        assertEquals(2, H3HeatScene.resolutionForZoom(1.59))
        assertEquals(3, H3HeatScene.resolutionForZoom(1.6))
        assertEquals(3, H3HeatScene.resolutionForZoom(3.99))
        assertEquals(4, H3HeatScene.resolutionForZoom(4.0))
        assertEquals(4, H3HeatScene.resolutionForZoom(5.19))
        assertEquals(5, H3HeatScene.resolutionForZoom(5.2))
        assertEquals(5, H3HeatScene.resolutionForZoom(6.19))
        assertEquals(6, H3HeatScene.resolutionForZoom(6.2))
        assertEquals(6, H3HeatScene.resolutionForZoom(7.39))
        assertEquals(7, H3HeatScene.resolutionForZoom(7.4))
        assertEquals(7, H3HeatScene.resolutionForZoom(9.19))
        assertEquals(8, H3HeatScene.resolutionForZoom(9.2))
        assertEquals(8, H3HeatScene.resolutionForZoom(11.19))
        assertEquals(9, H3HeatScene.resolutionForZoom(11.2))
        assertEquals(9, H3HeatScene.resolutionForZoom(12.59))
        assertEquals(10, H3HeatScene.resolutionForZoom(12.6))
        assertEquals(10, H3HeatScene.resolutionForZoom(13.49))
        assertEquals(11, H3HeatScene.resolutionForZoom(13.5))
        assertEquals(11, H3HeatScene.resolutionForZoom(22.0))
        // 与现有设备测试的抽样点一致
        assertEquals(2, H3HeatScene.resolutionForZoom(1.5))
        assertEquals(3, H3HeatScene.resolutionForZoom(2.8))
        assertEquals(6, H3HeatScene.resolutionForZoom(6.6))
        assertEquals(8, H3HeatScene.resolutionForZoom(10.0))
        assertEquals(9, H3HeatScene.resolutionForZoom(11.8))
        assertEquals(10, H3HeatScene.resolutionForZoom(13.0))
    }

    @Test fun emptyAndUntimedPointsProduceEmptyLevelAndClampResolution() {
        val base = 1_700_000_000_000L
        val emptyScene = H3HeatScene.fromPoints(emptyList())
        for (res in 0..14) {
            val lvl = emptyScene.levelForResolution(res)
            assertEquals("分辨率应被夹取到 2..11", res.coerceIn(2, 11), lvl.resolution)
            assertEquals(0, lvl.visitedCells)
            assertEquals(0, lvl.maxPasses)
            assertEquals(0L, lvl.maxDwellMs)
            assertTrue(lvl.json.contains("\"features\":[]"))
        }
        // 仅无时间点：buildRuns 只保留带时间点 → 空场景，不产生任何蜂窝
        val untimed = listOf(
            TrackPoint(29.5, 106.5, null),
            TrackPoint(29.51, 106.5, null, kind = KIND_PHOTO, segment = null)
        )
        val untimedLevel = H3HeatScene.fromPoints(untimed).levelForResolution(9)
        assertEquals(0, untimedLevel.visitedCells)
        assertEquals(0, untimedLevel.maxPasses)
        // 带视口的空场景行为一致
        val view = GeoBounds(29.0, 30.0, 106.0, 107.0)
        val vp = emptyScene.levelForResolution(9, view)
        assertEquals(0, vp.visitedCells)
        assertTrue(vp.json.contains("\"features\":[]"))
    }

    @Test fun buildRunsKeepsHighSpeedSequencesAndDropsDriftSpike() {
        val base = 1_700_000_000_000L
        fun latStep(km: Double) = km * 0.01 / com.timelinevoyager.app.domain.haversineKm(29.5, 106.5, 29.51, 106.5)
        fun seq(kmPerStep: Double, n: Int) = (0 until n).map { i ->
            TrackPoint(29.5 + i * latStep(kmPerStep), 106.5, base + i * 5_000L)
        }
        val hsr = H3HeatScene.buildRuns(seq(350.0 * 5.0 / 3600.0, 6))
        assertEquals(1, hsr.size)
        assertEquals(6, hsr[0].size)
        val plane = H3HeatScene.buildRuns(seq(900.0 * 5.0 / 3600.0, 6))
        assertEquals(1, plane.size)
        assertEquals(6, plane[0].size)
        val windy = H3HeatScene.buildRuns(seq(1000.0 * 5.0 / 3600.0, 6))
        assertEquals(1, windy.size)
        assertEquals(6, windy[0].size)

        // 离开 2km / 5s 后回到原轨迹：中间漂移点剔除，不产生单点断段
        val drift = listOf(
            TrackPoint(29.5, 106.5, base),
            TrackPoint(29.5 + latStep(2.0), 106.5, base + 5_000L),
            TrackPoint(29.5, 106.5, base + 10_000L)
        )
        val driftRuns = H3HeatScene.buildRuns(drift)
        assertEquals(1, driftRuns.size)
        assertEquals(2, driftRuns[0].size)
        assertTrue(driftRuns[0].none { it.lat > 29.5 + 0.001 })
    }

    @Test fun emptySceneResultIsCachedPerResolutionAndViewport() {
        val scene = H3HeatScene.fromPoints(emptyList())
        val view = GeoBounds(29.0, 30.0, 106.0, 107.0)
        val a = scene.levelForResolution(8, view)
        val b = scene.levelForResolution(8, view)
        assertTrue("相同分辨率与视口应命中缓存返回同一实例", a === b)
        val c = scene.levelForResolution(8, null)
        assertTrue("全量计算与视口计算为不同缓存键", c !== a)
        assertTrue(a === scene.levelForResolution(8, view))
    }
}
