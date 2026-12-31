// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.PointDatabase
import com.timelinevoyager.app.data.SettingsStore
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.DynamicSamplingConfig
import com.timelinevoyager.app.domain.DynamicSamplingController
import com.timelinevoyager.app.domain.FixOutcome
import com.timelinevoyager.app.domain.GpsFix
import com.timelinevoyager.app.domain.LineRules
import com.timelinevoyager.app.domain.LiveRequestPolicy
import com.timelinevoyager.app.domain.SamplingDecision
import com.timelinevoyager.app.domain.SamplingMode
import com.timelinevoyager.app.domain.SamplingRuntimeState
import com.timelinevoyager.app.domain.SamplingStateCodec
import com.timelinevoyager.app.domain.SamplingStrategy
import com.timelinevoyager.app.domain.RejectedFixRecord
import com.timelinevoyager.app.domain.SamplingZones
import com.timelinevoyager.app.domain.SpeedZone
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.cos
import kotlin.math.sin

/** 测试专用可变驱动：仅组合纯转换器，生产代码不使用。 */
private class TestSamplingDriver(
    var config: DynamicSamplingConfig = DynamicSamplingConfig(),
    initialState: SamplingRuntimeState = SamplingRuntimeState()
) {
    private val engine = DynamicSamplingController()
    var state: SamplingRuntimeState = initialState
        private set

    fun snapshot(): SamplingRuntimeState = state
    fun snapshotJson(): String = SamplingStateCodec.encode(state)
    fun isStationaryActive(): Boolean = state.stationary
    fun resetSession() { state = engine.resetSession() }
    fun configure(newConfig: DynamicSamplingConfig, nowMs: Long) {
        state = engine.applyConfigure(state, config, newConfig, nowMs).state
        config = newConfig
    }
    fun activeStrategy(nowMs: Long = 0L): SamplingStrategy = engine.activeStrategy(state, config)
    fun requestStrategy(nowMs: Long): SamplingStrategy = engine.requestStrategy(state, config, nowMs)
    fun onTick(nowMs: Long): SamplingStrategy {
        val transition = engine.advanceTick(state, config, nowMs)
        state = transition.state
        return transition.requestStrategy
    }
    fun confirmSave(fix: GpsFix) { state = engine.confirmSaved(state, fix) }
    fun drainPendingSuspect(nowMs: Long): RejectedFixRecord? {
        val transition = engine.drainPending(state, nowMs)
        state = transition.state
        return transition.record
    }
    fun onFix(fix: GpsFix, nowMs: Long): SamplingDecision {
        val transition = engine.advanceFix(state, config, fix, nowMs)
        state = transition.state
        return transition.decision
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DynamicSamplingSuite {
    private val baseMs = 1_700_000_000_000L
    private val lat0 = 29.5
    private val lng0 = 106.5

    @Before
    fun setUp() {
        context().getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context().getSharedPreferences(LocationTrackingService.STATUS_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        context().deleteDatabase("tv_native.db")
    }

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    // ---------------- 仿真辅助 ----------------

    private inner class Sim(
        config: DynamicSamplingConfig = DynamicSamplingConfig(),
        startLat: Double = lat0,
        startLng: Double = lng0
    ) {
        val controller = TestSamplingDriver(config)
        var lat = startLat
        var lng = startLng
        var headingRad = 0.0 // 0 = 正北
        var lastTime: Long? = null
        val saved = ArrayList<GpsFix>()
        val decisions = ArrayList<SamplingDecision>()
        val fixes = ArrayList<GpsFix>()

        fun fix(
            speedKmh: Double,
            dtSec: Double = 5.0,
            accuracy: Double? = 10.0,
            speedAcc: Double? = 0.5,
            doppler: Boolean = true,
            speedMpsOverride: Double? = null,
            jumpNorthMeters: Double = 0.0,
            jumpEastMeters: Double = 0.0
        ): SamplingDecision {
            val time = if (lastTime == null) baseMs else lastTime!! + (dtSec * 1000).toLong()
            if (lastTime != null) {
                val dist = speedKmh / 3.6 * dtSec
                moveMeters(dist * cos(headingRad), dist * sin(headingRad))
            }
            if (jumpNorthMeters != 0.0 || jumpEastMeters != 0.0) moveMeters(jumpNorthMeters, jumpEastMeters)
            lastTime = time
            val speedMps = speedMpsOverride ?: if (doppler) speedKmh / 3.6 else null
            val fix = GpsFix(
                timeMs = time, lat = lat, lng = lng,
                accuracyMeters = accuracy, speedMps = speedMps,
                speedAccuracyMps = if (doppler && speedMps != null) speedAcc else null
            )
            return process(fix)
        }

        fun rawFix(
            timeMs: Long,
            lat: Double,
            lng: Double,
            speedKmh: Double? = null,
            accuracy: Double? = 10.0,
            speedAcc: Double? = 0.5,
            nowMs: Long = timeMs + 500
        ): SamplingDecision {
            val fix = GpsFix(
                timeMs = timeMs, lat = lat, lng = lng, accuracyMeters = accuracy,
                speedMps = speedKmh?.div(3.6),
                speedAccuracyMps = if (speedKmh != null) speedAcc else null
            )
            return process(fix, nowMs)
        }

        fun process(fix: GpsFix, nowMs: Long = fix.timeMs + 500): SamplingDecision {
            val d = controller.onFix(fix, nowMs)
            decisions.add(d)
            fixes.add(fix)
            if (d.outcome == FixOutcome.ACCEPTED && d.shouldSave) {
                saved.add(fix)
                controller.confirmSave(fix)
            }
            return d
        }

        fun moveMeters(north: Double, east: Double) {
            lat += north / 111_320.0
            lng += east / (111_320.0 * cos(Math.toRadians(lat)))
        }

        fun timeNow(): Long = lastTime ?: baseMs
    }

    // ---------------- 配置与校验 ----------------

    @Test fun defaultZonesAndValidation() {
        val defaults = SamplingZones.defaults()
        assertEquals(4, defaults.size)
        assertEquals(listOf("静止", "步行", "车辆", "高铁飞机"), defaults.map { it.name })
        assertTrue(SamplingZones.validate(defaults).isEmpty())
        assertEquals(0.0, defaults.first().minKmh, 0.0)
        assertNull(defaults.last().maxKmh)
        assertEquals(60, defaults[0].intervalSeconds); assertEquals(5, defaults[0].minDistanceMeters); assertEquals(50, defaults[0].maxAccuracyMeters)
        assertEquals(30, defaults[1].intervalSeconds); assertEquals(2, defaults[1].minDistanceMeters); assertEquals(30, defaults[1].maxAccuracyMeters)
        assertEquals(10, defaults[2].intervalSeconds); assertEquals(0, defaults[2].minDistanceMeters); assertEquals(30, defaults[2].maxAccuracyMeters)
        assertEquals(5, defaults[3].intervalSeconds); assertEquals(0, defaults[3].minDistanceMeters); assertEquals(50, defaults[3].maxAccuracyMeters)

        // 重叠
        val overlap = listOf(
            SpeedZone(0.0, 5.0, 30, 0, 30),
            SpeedZone(4.0, 10.0, 15, 0, 30),
            SpeedZone(10.0, null, 5, 0, 30)
        )
        assertTrue(SamplingZones.validate(overlap).any { it.contains("重叠") })
        // 缺口
        val gap = listOf(
            SpeedZone(0.0, 5.0, 30, 0, 30),
            SpeedZone(6.0, 10.0, 15, 0, 30),
            SpeedZone(10.0, null, 5, 0, 30)
        )
        assertTrue(SamplingZones.validate(gap).any { it.contains("缺口") })
        // 不是从 0 开始
        assertTrue(SamplingZones.validate(listOf(SpeedZone(1.0, null, 5, 0, 30))).any { it.contains("0 km/h") })
        // 非法参数
        val bad = listOf(
            SpeedZone(0.0, 10.0, 0, -1, 0),
            SpeedZone(10.0, null, 5, 0, 30)
        )
        val errors = SamplingZones.validate(bad)
        assertTrue(errors.any { it.contains("采样间隔") })
        assertTrue(errors.any { it.contains("最小移动距离") })
        assertTrue(errors.any { it.contains("最大允许误差") })
        // 最后一档必须兜底
        assertTrue(SamplingZones.validate(listOf(SpeedZone(0.0, 10.0, 5, 0, 30))).any { it.contains("兜底") })
        // 中间档不能 unbounded
        val midUnbounded = listOf(SpeedZone(0.0, null, 30, 0, 30), SpeedZone(10.0, null, 5, 0, 30))
        assertTrue(SamplingZones.validate(midUnbounded).isNotEmpty())
        // 区间重叠与缺口之外的零宽区间
        val zeroWidth = listOf(SpeedZone(0.0, 0.0, 10, 0, 30), SpeedZone(0.0, null, 5, 0, 30))
        assertTrue(SamplingZones.validate(zeroWidth).any { it.contains("上限必须大于下限") || it.contains("重叠") })
    }

    @Test fun addRemoveAndResetKeepCoverageContiguous() {
        var zones = SamplingZones.defaults()
        zones = SamplingZones.addZone(zones)
        assertEquals(5, zones.size)
        assertTrue("添加后应连续：${SamplingZones.validate(zones)}", SamplingZones.validate(zones).isEmpty())
        assertEquals(0.0, zones.first().minKmh, 0.0)
        assertNull(zones.last().maxKmh)
        assertEquals(80.0, zones[3].minKmh, 0.0)
        assertEquals(100.0, zones[3].maxKmh!!, 0.0)
        assertEquals(100.0, zones[4].minKmh, 0.0)
        assertEquals("高铁飞机", zones[3].name)
        assertEquals("", zones[4].name)

        var removed = SamplingZones.removeZone(zones, 2) // 删除 8-80，合并到 3-80
        assertTrue("删除中间后应连续：${SamplingZones.validate(removed)}", SamplingZones.validate(removed).isEmpty())
        assertEquals(3.0, removed[1].minKmh, 0.0)
        assertEquals(80.0, removed[1].maxKmh!!, 0.0)
        assertEquals(30, removed[1].intervalSeconds) // 保留前一档参数，范围继承被删档上限

        removed = SamplingZones.removeZone(removed, 0)
        assertTrue(SamplingZones.validate(removed).isEmpty())
        assertEquals(0.0, removed.first().minKmh, 0.0)

        removed = SamplingZones.removeZone(removed, removed.lastIndex)
        assertTrue(SamplingZones.validate(removed).isEmpty())
        assertNull(removed.last().maxKmh)

        var single = listOf(SamplingZones.defaults().first().copy(maxKmh = null))
        single = SamplingZones.removeZone(single, 0)
        assertEquals(1, single.size)
        assertTrue(SamplingZones.validate(single).isEmpty())

        // 无法删除最后一档
        val onlyOne = listOf(SpeedZone(0.0, null, 60, 0, 30))
        assertEquals(onlyOne, SamplingZones.removeZone(onlyOne, 0))
        // 达到上限后不再增加
        var many = SamplingZones.defaults()
        repeat(20) { many = SamplingZones.addZone(many) }
        assertEquals(SamplingZones.MAX_ZONES, many.size)
        assertTrue(SamplingZones.validate(many).isEmpty())
        // 恢复默认
        assertEquals(SamplingZones.DEFAULT_ZONES, SamplingZones.defaults())
    }

    @Test fun jsonRoundTripAndCorruptFallback() {
        val custom = listOf(
            SpeedZone(0.0, 6.0, 45, 3, 40, name = "慢走"),
            SpeedZone(6.0, null, 10, 0, 25, name = "飞驰")
        )
        val json = SamplingZones.toJson(custom)
        assertEquals(custom, SamplingZones.fromStored(json))
        assertEquals("慢走", SpeedZone(0.0, 6.0, 45, 3, 40, name = "慢走").label)
        assertEquals("0–6 km/h", SpeedZone(0.0, 6.0, 45, 3, 40).label)
        assertEquals(SamplingZones.defaults(), SamplingZones.fromStored(null))
        assertEquals(SamplingZones.defaults(), SamplingZones.fromStored(""))
        assertEquals(SamplingZones.defaults(), SamplingZones.fromStored("{bad json"))
        // 损坏/非法配置回退默认，不会让服务崩溃
        val invalid = SamplingZones.toJson(listOf(SpeedZone(0.0, 10.0, 0, -5, 30), SpeedZone(10.0, null, 5, 0, 30)))
        assertEquals(SamplingZones.defaults(), SamplingZones.fromStored(invalid))
    }

    @Test fun settingsStorePersistsDynamicConfigAndModes() {
        val settings = SettingsStore(context())
        assertEquals("dynamic", settings.gpsSamplingMode)
        assertEquals(SamplingZones.defaults(), settings.gpsSamplingConfig().zones)
        val zones = listOf(SpeedZone(0.0, 4.0, 120, 5, 40), SpeedZone(4.0, null, 12, 0, 25))
        settings.gpsSamplingMode = "dynamic"
        settings.gpsZonesJson = SamplingZones.toJson(zones)
        val cfg = SettingsStore(context()).gpsSamplingConfig()
        assertEquals(SamplingMode.DYNAMIC, cfg.mode)
        assertFalse(cfg.hikeHighAccuracyMode)
        assertEquals(zones, cfg.zones)
        settings.gpsSamplingMode = "fixed"
        settings.gpsProfileId = "precise"
        settings.gpsIntervalSeconds = 7
        val fixed = SettingsStore(context()).gpsSamplingConfig()
        assertEquals(SamplingMode.FIXED, fixed.mode)
        val strategy = fixed.fixedStrategy()
        assertEquals("high_accuracy", strategy.id)
        assertEquals(7 * 1000L, strategy.intervalMs)
        assertFalse(strategy.preferGpsProvider) // 动态/高精度统一 fused 优先，GPS 回退
    }

    // ---------------- 各速度场景 ----------------

    @Test fun liveRequestPolicyOnlyAcceleratesInForeground() {
        // 前台可见：低速 60s 档也按 5s 回调刷新当前位置；后台恢复 60s，避免额外耗电。
        assertEquals(5_000L, LiveRequestPolicy.requestIntervalMs(60_000L, appInForeground = true))
        assertEquals(5_000L, LiveRequestPolicy.requestIntervalMs(30_000L, appInForeground = true))
        assertEquals(3_000L, LiveRequestPolicy.requestIntervalMs(3_000L, appInForeground = true))
        assertEquals(60_000L, LiveRequestPolicy.requestIntervalMs(60_000L, appInForeground = false))
        assertEquals(0f, LiveRequestPolicy.requestMinDistanceMeters(5f, appInForeground = true), 0f)
        assertEquals(5f, LiveRequestPolicy.requestMinDistanceMeters(5f, appInForeground = false), 0f)
    }

    @Test fun dynamicStrategiesPreferFusedProvider() {
        // 实机验证：直连 gps 提供者在锁屏/后台会静默超时；动态各档、静止、高精度都必须 fused 优先（GPS 仅作回退）。
        val cfg = DynamicSamplingConfig()
        cfg.safeZones.indices.forEach { i ->
            assertFalse("zone:$i 应 fused 优先", cfg.zoneStrategy(i).preferGpsProvider)
        }
        assertFalse("静止策略应 fused 优先", cfg.stationaryStrategy.preferGpsProvider)
        assertFalse("高精度策略应 fused 优先", cfg.highAccuracyStrategy.preferGpsProvider)
    }

    @Test fun eachSpeedMapsToExpectedZoneStrategy() {
        // 默认区间：静止 0-3 / 步行 3-8 / 车辆 8-80 / 高铁飞机 80+
        val cases = listOf(
            Triple(2.0, 0, 60),
            Triple(5.0, 1, 30),
            Triple(15.0, 2, 10),
            Triple(25.0, 2, 10),
            Triple(50.0, 2, 10),
            Triple(100.0, 3, 5),
            Triple(300.0, 3, 5),  // 高铁
            Triple(900.0, 3, 5)   // 飞机
        )
        cases.forEach { (speed, zoneIdx, interval) ->
            val sim = Sim()
            var last: SamplingDecision? = null
            repeat(6) {
                last = sim.fix(speed, dtSec = 5.0, accuracy = 10.0, speedAcc = 1.0)
            }
            val d = last!!
            assertEquals("速度 $speed km/h 应进入 zone:$zoneIdx", FixOutcome.ACCEPTED, d.outcome)
            assertEquals("速度 $speed km/h", "zone:$zoneIdx", d.strategy.id)
            assertEquals(interval, d.strategy.intervalSeconds)
            assertEquals("$speed 最终请求也应是稳定档位", "zone:$zoneIdx", d.requestStrategy.id)
            assertFalse("$speed 不应因高速被过滤", sim.decisions.any { it.outcome != FixOutcome.ACCEPTED })
            val zone = SamplingZones.defaults()[zoneIdx]
            assertEquals(zone.minDistanceMeters, d.strategy.minDistanceMeters)
            assertEquals(zone.maxAccuracyMeters, d.strategy.maxAccuracyMeters)
        }
    }

    @Test fun saveGatingUsesActualCallbackTimingAndDistance() {
        val sim = Sim()
        // 正常步行 5km/h，每 5 秒回调一次
        repeat(7) { sim.fix(5.0, dtSec = 5.0) } // t0..t30，t20 左右切到 zone:1
        val t0 = sim.saved.first().timeMs
        assertTrue(sim.controller.activeStrategy().id == "zone:1")
        // 30 秒档位：t0 保存后，t0+30 保存；t0+25 不应保存
        assertEquals(listOf(t0, t0 + 30_000L), sim.saved.map { it.timeMs })

        // 实际回调时间不严格：29 秒（距上次保存 29s）不保存
        val tBefore = sim.lastTime!!
        val before = sim.fix(5.0, dtSec = 29.0) // t = t30 + 29 = t59，距上次保存 29s
        assertFalse(before.shouldSave)
        assertEquals(2, sim.saved.size)
        // 再 2 秒后（距上次保存 31s）应保存
        val after = sim.fix(5.0, dtSec = 2.0)
        assertTrue(after.shouldSave)
        assertEquals(3, sim.saved.size)
        assertEquals(tBefore + 31_000L, sim.saved.last().timeMs)

        // 最小移动距离：zone:1 要求 2m。即使时间超过 30s，移动不足 2m 不保存
        val sim2 = Sim()
        repeat(7) { sim2.fix(5.0, dtSec = 5.0) }
        val lastSavedTime = sim2.saved.last().timeMs
        val posLat = sim2.lat; val posLng = sim2.lng
        // 40 秒后仍在原地附近 0.5m
        val d = sim2.rawFix(lastSavedTime + 40_000L, posLat + 0.5 / 111_320.0, posLng, speedKmh = 5.0)
        assertTrue(d.outcome == FixOutcome.ACCEPTED)
        assertFalse("移动不足 2m 不应保存", d.shouldSave)
    }

    // ---------------- 静止识别 ----------------

    @Test fun stationaryDetectionDriftPriorityAndResume() {
        val sim = Sim()
        // 静止 0km/h 每 30s 一个点，从 t0 到 t330
        var last: SamplingDecision? = null
        repeat(12) { // (330/30)+1 = 12 个点
            last = sim.fix(0.0, dtSec = 30.0, accuracy = 10.0)
        }
        val t0 = baseMs
        // 2 分钟静止识别生效：t120 起 stationary
        assertTrue(last!!.stationary)
        assertEquals("stationary", last!!.strategy.id)
        assertEquals(60, last!!.strategy.intervalSeconds) // 默认低速/静止最长间隔 60s
        assertEquals(0, last!!.strategy.minDistanceMeters)
        assertEquals("stationary", last!!.requestStrategy.id)
        // 静止优先级高于低速区间：60s 时即使距离为 0 也会保存（zone0 需要 5m）
        assertEquals(listOf(t0, t0 + 120_000L, t0 + 180_000L, t0 + 240_000L, t0 + 300_000L), sim.saved.map { it.timeMs })
        assertEquals("stationary", sim.decisions.first { it.shouldSave && it.strategy.id == "stationary" }.strategy.id)
        // 静止期间的漂移点也带有静止策略元数据
        val savedMeta = JSONObject(sim.decisions.first { it.shouldSave && it.strategy.id == "stationary" }.metaJson!!)
        assertEquals(true, savedMeta.getJSONObject("gpsSampling").getBoolean("stationary"))

        // GPS 漂移 ±8m（精度 20m）：仍在容差内，保持静止
        val anchorLat = sim.lat; val anchorLng = sim.lng
        sim.lastTime = t0 + 330_000L
        repeat(4) { i ->
            sim.moveMeters(if (i % 2 == 0) 8.0 else -8.0, 0.0)
            val d = sim.rawFix(sim.lastTime!! + 30_000L, sim.lat, sim.lng, speedKmh = 0.0, accuracy = 20.0)
            sim.lastTime = d.let { sim.lastTime!! + 30_000L }
            sim.lat = anchorLat; sim.lng = anchorLng
            assertTrue("漂移不应退出静止", d.stationary)
        }

        // 单个坐标差超过容差，不立即退出
        val singleOut = sim.rawFix(sim.lastTime!! + 30_000L, anchorLat + 60.0 / 111_320.0, anchorLng, speedKmh = 0.0, accuracy = 10.0)
        assertTrue("单个坐标差不退出静止", singleOut.stationary)
        val back = sim.rawFix(sim.lastTime!! + 60_000L, anchorLat, anchorLng, speedKmh = 0.0, accuracy = 10.0)
        assertTrue(back.stationary)

        // 真正移动：5km/h 连续回调，平滑速度确认后退出并恢复 zone:1
        sim.lastTime = sim.lastTime!! + 60_000L
        var exited: SamplingDecision? = null
        repeat(5) {
            val d = sim.fix(5.0, dtSec = 5.0, accuracy = 10.0)
            if (d.strategy.id != "stationary" && exited == null) exited = d
        }
        assertNotNull("检测到移动后应退出静止", exited)
        assertTrue(exited!!.stationaryChanged)
        assertFalse(exited!!.stationary)
        assertEquals("zone:1", exited!!.strategy.id)
    }

    @Test fun hikeHighAccuracyUses5sMovingAndStationary30sAfterTwoMinutes() {
        val cfg = DynamicSamplingConfig(hikeHighAccuracyMode = true)
        val sim = Sim(cfg)
        var last: SamplingDecision? = null
        repeat(12) { // 移动中：徒步高精度固定 5 秒，不参与速度区间切换
            last = sim.fix(5.0, dtSec = 5.0, accuracy = 10.0)
        }
        assertFalse(last!!.stationary)
        assertEquals("high_accuracy", last!!.strategy.id)
        assertEquals(5, last!!.strategy.intervalSeconds)
        assertEquals(0, last!!.strategy.minDistanceMeters)
        assertFalse(last!!.strategy.preferGpsProvider) // fused 优先，避免直连 gps 在后台静默
        assertEquals(0, last!!.zoneIndex) // 不因速度切到其它速度区间

        repeat(26) { // 静止超过 2 分钟（130 秒）后进入静止降频
            last = sim.fix(0.0, dtSec = 5.0, accuracy = 10.0)
        }
        assertTrue(last!!.stationary)
        assertEquals("stationary", last!!.strategy.id)
        assertEquals(30, last!!.strategy.intervalSeconds)
        assertEquals(0, last!!.strategy.minDistanceMeters)
        assertEquals(30, last!!.requestStrategy.intervalSeconds)

        // 静止后疑似移动：第一点保留静止待确认，但立即临时恢复 5 秒探测
        val move1 = sim.fix(5.0, dtSec = 30.0, accuracy = 10.0)
        assertTrue(move1.stationary)
        assertEquals("hike_probe", move1.requestStrategy.id)
        assertEquals(5, move1.requestStrategy.intervalSeconds)
        val move2 = sim.fix(5.0, dtSec = 5.0, accuracy = 10.0)
        assertFalse(move2.stationary)
        assertEquals("high_accuracy", move2.strategy.id)
        assertEquals(5, move2.strategy.intervalSeconds)

        // 关闭徒步高精度后回到动态采样，静止识别重新按普通策略生效
        sim.controller.configure(cfg.copy(hikeHighAccuracyMode = false), sim.timeNow())
        repeat(30) {
            last = sim.fix(0.0, dtSec = 30.0, accuracy = 10.0)
        }
        assertTrue(last!!.stationary)
        assertEquals("stationary", last!!.strategy.id)
        assertEquals(60, last!!.strategy.intervalSeconds)
    }

    // ---------------- 切档平滑/迟滞/回退 ----------------

    @Test fun singleSpeedSpikeDoesNotSwitchAndSustainedChangeUsesProbe() {
        val sim = Sim()
        repeat(6) { sim.fix(5.0, dtSec = 5.0) }
        assertEquals("zone:1", sim.controller.activeStrategy().id)

        // 单个 100km/h 速度尖峰：平滑中位数过滤，不切档
        val spike = sim.fix(100.0, dtSec = 5.0)
        assertTrue(spike.outcome == FixOutcome.ACCEPTED)
        assertEquals("zone:1", spike.strategy.id)
        assertFalse(spike.zoneChanged)
        assertFalse(spike.requestStrategy.isProbe)

        // 恢复正常步行几个点，清空窗口
        repeat(4) { sim.fix(5.0, dtSec = 5.0) }
        assertEquals("zone:1", sim.controller.activeStrategy().id)

        // 持续 50km/h：先探针快采，连续确认后才切换，并且探针期间记录策略仍为稳定档位
        var sawProbe = false
        var switched: SamplingDecision? = null
        repeat(8) { i ->
            val d = sim.fix(50.0, dtSec = 5.0)
            if (d.outcome == FixOutcome.ACCEPTED) {
                if (d.requestStrategy.isProbe) {
                    sawProbe = true
                    assertFalse("探针不得改变记录策略", d.strategy.id.startsWith("probe"))
                    assertEquals(3, d.requestStrategy.intervalSeconds)
                    assertEquals(0, d.requestStrategy.minDistanceMeters)
                }
                if (d.zoneChanged && switched == null) switched = d
            }
        }
        assertTrue("切换到高速区间前应出现探针确认", sawProbe)
        assertNotNull("持续高速应完成切换", switched)
        assertEquals("zone:2", switched!!.strategy.id)
        assertEquals("zone:2", sim.controller.activeStrategy().id)
        assertEquals("zone:2", sim.controller.requestStrategy(sim.timeNow() + 1000).id)
    }

    @Test fun hysteresisPreventsBoundaryFlapping() {
        val sim = Sim()
        repeat(6) { sim.fix(5.0, dtSec = 5.0) }
        assertEquals("zone:1", sim.controller.activeStrategy().id)
        val before = sim.controller.snapshot()

        // 在 3km/h 边界附近上下波动（上下迟滞带 2.5..3.5）
        repeat(30) { i ->
            val d = sim.fix(if (i % 2 == 0) 2.8 else 3.2, dtSec = 5.0)
            assertEquals("zone:1", d.strategy.id)
            assertFalse(d.zoneChanged)
        }
        // 在 8km/h 边界附近上下波动（迟滞带 7.2..8.8）
        repeat(30) { i ->
            val d = sim.fix(if (i % 2 == 0) 7.8 else 8.2, dtSec = 5.0)
            assertEquals("zone:1", d.strategy.id)
            assertFalse(d.zoneChanged)
        }
        assertFalse(sim.decisions.drop(6).any { it.zoneChanged })
        assertEquals(1, sim.controller.snapshot().currentZoneIndex)
        assertEquals(before.currentZoneIndex, sim.controller.snapshot().currentZoneIndex)
    }

    @Test fun unreliableSpeedHoldsZoneAndDisplacementFallbackWorks() {
        val sim = Sim()
        repeat(6) { sim.fix(5.0, dtSec = 5.0) }
        assertEquals("zone:1", sim.controller.activeStrategy().id)

        // 无多普勒速度且精度差，位移推算误差太大：速度不可用，保持当前档位
        val d = sim.fix(5.0, dtSec = 5.0, accuracy = 30.0, doppler = false)
        assertTrue(d.outcome == FixOutcome.ACCEPTED)
        assertFalse(d.speedReliable)
        assertEquals("zone:1", d.strategy.id)
        assertFalse(d.requestStrategy.isProbe)
        assertTrue(d.metaJson!!.contains("speed_unavailable"))

        // 之后关闭多普勒但精度良好，靠位移推算得出 15km/h，连续确认后切到 zone:2
        var last: SamplingDecision? = null
        repeat(8) { last = sim.fix(15.0, dtSec = 10.0, accuracy = 4.0, doppler = false, speedAcc = null) }
        assertTrue(last!!.speedReliable)
        assertEquals("displacement", JSONObject(last!!.metaJson!!).getJSONObject("gpsSampling").getString("speedSource"))
        assertEquals("zone:2", sim.controller.activeStrategy().id)

        // 多普勒速度精度不足的判定
        val accurate = GpsFix(1L, 29.5, 106.5, 5.0, speedMps = 10.0, speedAccuracyMps = 1.0)
        assertNotNull(DynamicSamplingController.dopplerSpeedKmh(accurate))
        val badSpeedAcc = accurate.copy(speedAccuracyMps = 8.0)
        assertNull(DynamicSamplingController.dopplerSpeedKmh(badSpeedAcc))
    }

    // ---------------- 异常过滤 ----------------

    @Test fun accuracyDegradationRejectsAndFreezesUntilRecovery() {
        val sim = Sim()
        repeat(6) { sim.fix(5.0, dtSec = 5.0) }
        assertEquals("zone:1", sim.controller.activeStrategy().id)
        val savedBefore = sim.saved.size

        // 精度 40m：未超过全局最宽松 50m，但超过目标区间 zone:1 的 30m
        val zoneReject = sim.fix(5.0, dtSec = 5.0, accuracy = 40.0)
        assertEquals(FixOutcome.REJECTED, zoneReject.outcome)
        assertTrue(zoneReject.reasons.contains("accuracy_exceeds_zone_limit"))

        // 连续 3 次精度 100m（超过全局硬上限）：触发定位质量恶化
        val rejects = (1..3).map { sim.fix(5.0, dtSec = 5.0, accuracy = 100.0) }
        rejects.forEach {
            assertEquals(FixOutcome.REJECTED, it.outcome)
            assertTrue(it.reasons.contains("accuracy_exceeds_max_limit"))
        }
        assertTrue(rejects.last().qualityDegraded)
        assertTrue(sim.controller.snapshot().qualityDegraded)
        assertEquals("被拒收点不得写入", savedBefore, sim.saved.size)

        // 质量恢复：3 个正常精度点后解除恶化
        val recover = (1..3).map { sim.fix(5.0, dtSec = 5.0, accuracy = 10.0) }
        assertTrue(recover[0].qualityDegraded)
        assertTrue(recover[1].qualityDegraded)
        assertFalse(recover[2].qualityDegraded)
        assertFalse(sim.controller.snapshot().qualityDegraded)

        // 恢复后继续加速可正常切换到车辆区间
        repeat(8) { sim.fix(50.0, dtSec = 5.0, accuracy = 10.0) }
        assertEquals("zone:2", sim.controller.activeStrategy().id)

        // 连续定位质量突然恶化（仍能通过精度门槛时也要标记）
        val sim2 = Sim()
        repeat(8) { sim2.fix(5.0, dtSec = 5.0, accuracy = 6.0, speedAcc = 0.2) }
        assertEquals("zone:1", sim2.controller.activeStrategy().id)
        var sudden: SamplingDecision? = null
        repeat(4) {
            sudden = sim2.fix(5.0, dtSec = 5.0, accuracy = 26.0, speedAcc = 0.2)
        }
        assertTrue(sudden!!.qualityDegraded)
        assertTrue(sim2.decisions.drop(8).any { it.metaJson?.contains("accuracy_deteriorated") == true })
    }

    @Test fun jumpOutlierHeldThenRejectedOrRelocationConfirmed() {
        val sim = Sim()
        val baseLat = lat0; val baseLng = lng0
        val d0 = sim.rawFix(baseMs, baseLat, baseLng, speedKmh = 5.0)
        assertEquals(FixOutcome.ACCEPTED, d0.outcome)
        val d1 = sim.rawFix(baseMs + 5_000L, baseLat + 7.0 / 111_320.0, baseLng, speedKmh = 5.0)
        assertEquals(FixOutcome.ACCEPTED, d1.outcome)
        val savedBefore = sim.saved.size

        // 5 秒后跳到 2.2km 外：非物理速度 > 1260km/h，暂缓确认
        val jumpLat = baseLat + 0.02
        val held = sim.rawFix(baseMs + 10_000L, jumpLat, baseLng, speedKmh = 5.0)
        assertEquals(FixOutcome.HELD_SUSPECT, held.outcome)
        assertTrue(held.reasons.contains("implausible_jump"))
        assertEquals(savedBefore, sim.saved.size)
        assertTrue(held.journalRecords.any { it.status == "held_suspect" })

        // 下一点回到原位置附近：确认刚才为跳点异常，拒收并继续正常记录
        val back = sim.rawFix(baseMs + 15_000L, baseLat + 21.0 / 111_320.0, baseLng, speedKmh = 5.0)
        assertEquals(FixOutcome.ACCEPTED, back.outcome)
        assertTrue(back.journalRecords.any { it.status == "rejected" && it.reasons.contains("jump_glitch") })
        assertEquals("回到原位后的点受 zone:1 的 30 秒门控约束，不提前保存", savedBefore, sim.saved.size)

        // 再次跳到远处，并且下一点同样落在远处：确认位置迁移，不永久锁死
        val held2 = sim.rawFix(baseMs + 20_000L, jumpLat, baseLng, speedKmh = 5.0)
        assertEquals(FixOutcome.HELD_SUSPECT, held2.outcome)
        val relocated = sim.rawFix(baseMs + 25_000L, jumpLat + 7.0 / 111_320.0, baseLng, speedKmh = 5.0)
        assertEquals(FixOutcome.ACCEPTED, relocated.outcome)
        assertTrue(relocated.journalRecords.any { it.reasons.contains("jump_relocation_initial") })
        assertEquals(jumpLat + 7.0 / 111_320.0, sim.controller.snapshot().lastAccepted!!.lat, 1e-9)
    }

    @Test fun invalidCoordinatesTimeAndDuplicatesAreRejected() {
        val sim = Sim()
        val valid = sim.rawFix(baseMs, lat0, lng0, speedKmh = 5.0)
        assertEquals(FixOutcome.ACCEPTED, valid.outcome)
        val saved = sim.saved.size

        val badCoord = sim.rawFix(baseMs + 1000, 95.0, lng0, speedKmh = 5.0)
        assertEquals(FixOutcome.REJECTED, badCoord.outcome)
        assertTrue(badCoord.reasons.contains("invalid_coordinates"))
        val nan = sim.rawFix(baseMs + 1000, Double.NaN, lng0, speedKmh = 5.0)
        assertEquals(FixOutcome.REJECTED, nan.outcome)
        assertTrue(nan.reasons.contains("invalid_coordinates"))
        val zeroTime = sim.rawFix(0L, lat0, lng0, speedKmh = 5.0, nowMs = baseMs + 1000)
        assertEquals(FixOutcome.REJECTED, zeroTime.outcome)
        assertTrue(zeroTime.reasons.contains("invalid_time"))
        val future = sim.rawFix(baseMs + 10 * 60_000L, lat0, lng0, speedKmh = 5.0, nowMs = baseMs + 1000)
        assertEquals(FixOutcome.REJECTED, future.outcome)
        assertTrue(future.reasons.contains("future_timestamp"))
        val stale = sim.rawFix(baseMs - 10 * 60_000L, lat0, lng0, speedKmh = 5.0, nowMs = baseMs + 1000)
        assertEquals(FixOutcome.REJECTED, stale.outcome)
        assertTrue(stale.reasons.contains("stale_timestamp"))
        val duplicate = sim.rawFix(baseMs, lat0, lng0, speedKmh = 5.0)
        assertEquals(FixOutcome.REJECTED, duplicate.outcome)
        assertTrue(duplicate.reasons.contains("non_increasing_time"))
        val missingAcc = sim.rawFix(baseMs + 2000, lat0, lng0, speedKmh = 5.0, accuracy = null)
        assertEquals(FixOutcome.REJECTED, missingAcc.outcome)
        assertTrue(missingAcc.reasons.contains("missing_or_invalid_accuracy"))
        assertEquals(saved, sim.saved.size)
    }

    @Test fun gpsLossThenRecoverySavesImmediately() {
        val sim = Sim()
        repeat(8) { sim.fix(5.0, dtSec = 5.0) }
        assertEquals("zone:1", sim.controller.activeStrategy().id)
        val savedBefore = sim.saved.size
        val lastSavedAt = sim.controller.snapshot().lastSavedTimeMs
        val lastLat = sim.lat; val lastLng = sim.lng
        // 丢失 10 分钟后恢复：位置沿原方向移动 833m（5km/h * 600s）
        val recoveredLat = lastLat + 833.0 / 111_320.0
        val d = sim.rawFix(lastSavedAt + 600_000L, recoveredLat, lastLng, speedKmh = 5.0)
        assertEquals(FixOutcome.ACCEPTED, d.outcome)
        assertTrue("恢复后首点应因实际间隔足够而保存", d.shouldSave)
        assertEquals(savedBefore + 1, sim.saved.size)
        assertEquals(lastSavedAt + 600_000L, sim.saved.last().timeMs)
    }

    // ---------------- 配置修改 / 进程恢复 ----------------

    @Test fun midSessionConfigChangeAppliesWithoutResettingTrajectoryAnchor() {
        val sim = Sim()
        repeat(8) { sim.fix(5.0, dtSec = 5.0) }
        assertEquals("zone:1", sim.controller.activeStrategy().id)
        val before = sim.controller.snapshot()
        val lastSavedT = before.lastSavedTimeMs
        assertTrue(lastSavedT > 0)

        // 修改 zone:1 采样间隔为 20 秒、距离 2 米（其余默认）
        val newZones = SamplingZones.defaults().mapIndexed { i, z -> if (i == 1) z.copy(intervalSeconds = 20) else z }
        val newConfig = DynamicSamplingConfig(zones = newZones)
        sim.controller.configure(newConfig, sim.timeNow())
        val afterCfg = sim.controller.snapshot()
        assertEquals("切配置不得重置区间", 1, afterCfg.currentZoneIndex)
        assertEquals("切配置不得重置保存时间基准", lastSavedT, afterCfg.lastSavedTimeMs)
        assertEquals("切配置不得重置最后接受点", before.lastAccepted, afterCfg.lastAccepted)
        assertEquals(20_000L, sim.controller.activeStrategy().intervalMs)
        assertEquals(20, sim.controller.requestStrategy(sim.timeNow() + 1000).intervalSeconds)

        // 距上次保存不足 20s 不保存
        val d1 = sim.fix(5.0, dtSec = 5.0)
        assertFalse(d1.shouldSave)
        val d2 = sim.fix(5.0, dtSec = 5.0)
        assertFalse(d2.shouldSave)
        val d3 = sim.fix(5.0, dtSec = 5.0) // 距上次保存 20s
        assertTrue(d3.shouldSave)
        assertEquals("zone:1", d3.strategy.id)

        // 损坏配置也安全回退到默认区间，不崩溃
        sim.controller.configure(DynamicSamplingConfig(zones = emptyList()), sim.timeNow())
        assertEquals("zone:1", sim.controller.activeStrategy().id)
        assertNotNull(sim.fix(5.0, dtSec = 5.0))
    }

    @Test fun runtimeStateSnapshotRoundTripRestoresContinuity() {
        val sim = Sim()
        repeat(8) { sim.fix(5.0, dtSec = 5.0) }
        val snap = sim.controller.snapshot()
        val json = SamplingStateCodec.encode(snap)
        val decoded = SamplingStateCodec.decode(json)
        assertEquals(snap.currentZoneIndex, decoded.currentZoneIndex)
        assertEquals(snap.lastSavedTimeMs, decoded.lastSavedTimeMs)
        assertEquals(snap.lastAccepted, decoded.lastAccepted)
        assertEquals(snap.speedHistory, decoded.speedHistory)
        assertEquals(snap.stationary, decoded.stationary)
        assertEquals("zone:1", decoded.lastStrategyId)

        // 模拟进程重建：新 controller 使用恢复状态 + 相同配置
        val restored = TestSamplingDriver(DynamicSamplingConfig(), decoded)
        val snapBefore = restored.snapshot()
        val nextLat = sim.lat + 7.0 / 111_320.0
        val fix1 = GpsFix(snapBefore.lastAccepted!!.timeMs + 5_000L, nextLat, sim.lng, 10.0, 5.0 / 3.6, 0.5)
        val d1 = restored.onFix(fix1, fix1.timeMs + 500)
        assertEquals(FixOutcome.ACCEPTED, d1.outcome)
        assertEquals("zone:1", d1.strategy.id)
        assertFalse("恢复后仍按原保存时间门控，不重复保存", d1.shouldSave)
        // 30 秒档：再推进 25 秒（累计30秒）保存
        val fix2 = fix1.copy(timeMs = fix1.timeMs + 25_000L, lat = nextLat + 35.0 / 111_320.0)
        val d2 = restored.onFix(fix2, fix2.timeMs + 500)
        assertTrue(d2.shouldSave)
        restored.confirmSave(fix2)
        assertEquals("zone:1", restored.activeStrategy().id)
        // 损坏快照回退初始状态
        val bad = SamplingStateCodec.decode("\"not a json\"")
        assertEquals(SamplingRuntimeState(), bad)
    }

    @Test fun stationaryRedetectThresholdAndCandidateProbeExpires() {
        assertEquals(120_000L, DynamicSamplingController.redetectThresholdMs(stationary = true, intervalMs = 300_000L, noCallbackYet = false))
        assertEquals(90_000L, DynamicSamplingController.redetectThresholdMs(stationary = false, intervalMs = 5_000L, noCallbackYet = false))
        assertEquals(30_000L, DynamicSamplingController.redetectThresholdMs(stationary = false, intervalMs = 5_000L, noCallbackYet = true))

        val sim = Sim()
        val first = sim.fix(5.0, dtSec = 5.0) // zone0 -> candidate zone1 -> probe
        assertTrue(first.requestStrategy.isProbe)
        assertEquals("probe:1", first.requestStrategy.id)
        assertEquals(1, first.requestStrategy.zoneIndex)
        val tickBefore = sim.controller.onTick(baseMs + 10_000L)
        assertTrue("探针窗口内保持探针", tickBefore.isProbe)
        val tickAfter = sim.controller.onTick(baseMs + DynamicSamplingController.PROBE_WINDOW_MS + 1_000L)
        assertFalse("探针超时后应恢复稳定请求，不长期快采", tickAfter.isProbe)
        assertEquals("zone:0", tickAfter.id)
        assertEquals(-1, sim.controller.snapshot().candidateZoneIndex)
    }

    // ---------------- 长时间运行 ----------------

    @Test fun longRunStaysBoundedWithoutDuplicatesOrFlapping() {
        val sim = Sim()
        val profile = listOf(
            0 to 0.0,       // 0-20min 静止
            20 to 5.0,      // 20-40min 步行
            40 to 50.0,     // 40-60min 城市道路
            60 to 100.0,    // 60-80min 高速
            80 to 0.0       // 80-140min 静止
        )
        var zoneChanges = 0
        var rejected = 0
        val dtSec = 10.0
        val totalSec = 140 * 60
        var minutesDone = 0
        for (segment in profile.indices) {
            val startMin = profile[segment].first
            val endMin = if (segment + 1 < profile.size) profile[segment + 1].first else 140
            val speed = profile[segment].second
            val steps = ((endMin - startMin) * 60 / dtSec).toInt()
            repeat(steps) {
                val d = sim.fix(speed, dtSec = dtSec, accuracy = 10.0, speedAcc = 0.8)
                if (d.outcome != FixOutcome.ACCEPTED) rejected++
                if (d.zoneChanged) zoneChanges++
            }
            minutesDone = endMin
        }
        assertEquals(totalSec, minutesDone * 60)
        assertEquals("合法匀速场景不应有拒收", 0, rejected)
        // 所有保存时间严格递增且无重复（按 key 去重）
        val times = sim.saved.map { it.timeMs }
        assertEquals("不得出现重复时间戳", times.size, times.toSet().size)
        assertTrue(times.zipWithNext().all { (a, b) -> b > a })
        // 区间切换次数有界（5 段速度画像，含静止进出/探针确认不会反复抖动）
        assertTrue("区间切换次数过多：$zoneChanges", zoneChanges <= 12)
        // 末段静止 60 分钟：按 60 秒静止策略约 60 个点（不含切换过渡期的少量档位点）
        val stationaryStartTime = baseMs + 80 * 60_000L
        val stationarySavesInTail = sim.decisions.indices.count { i ->
            sim.fixes[i].timeMs >= stationaryStartTime && sim.decisions[i].shouldSave && sim.decisions[i].strategy.id == "stationary"
        }
        assertTrue("静止 60 分钟静止策略保存点过多：$stationarySavesInTail", stationarySavesInTail <= 62)
        assertTrue("静止 60 分钟应至少有保底点：$stationarySavesInTail", stationarySavesInTail >= 55)
        assertTrue(sim.decisions.any { it.stationary })
        assertTrue(sim.controller.isStationaryActive())
    }

    // ---------------- 数据库与轨迹连续性 ----------------

    @Test fun databaseKeepsSingleSegmentAndMetaAcrossZoneSwitches() {
        context().deleteDatabase("tv_native.db")
        val db = PointDatabase(context())
        try {
            val sim = Sim()
            val segment = "gps_tracker:test-session"
            val insertedPoints = ArrayList<TrackPoint>()
            // 步行 5km/h 30s，再加速到 100km/h 60s，再减速回 5km/h
            val plan = (0 until 6).map { 5.0 to 5.0 } +
                (0 until 12).map { 100.0 to 5.0 } +
                (0 until 10).map { 5.0 to 5.0 }
            var lastIndex = -1
            plan.forEach { (speed, dt) ->
                val fix = sim.let {
                    // 使用 Sim 的控制器决策，保存时写入数据库
                    val before = it.saved.size
                    it.fix(speed, dtSec = dt)
                    if (it.saved.size > before) {
                        val f = it.saved.last()
                        val d = it.decisions.last()
                        val point = TrackPoint(
                            lat = f.lat, lng = f.lng, time = f.timeMs,
                            accuracy = f.accuracyMeters, altitude = f.altitude,
                            velocity = f.speedMps, kind = KIND_TRACK,
                            segment = segment, meta = d.metaJson
                        )
                        val added = db.insertIncremental(listOf(point), "gps_tracker")
                        if (added > 0) insertedPoints.add(point)
                        // 重复插入同一 key 必须被忽略
                        assertEquals(0, db.insertIncremental(listOf(point), "gps_tracker"))
                        lastIndex = it.decisions.size - 1
                    }
                }
            }
            val loaded = db.readAll()
            assertEquals(insertedPoints.size, loaded.size)
            assertTrue("应跨多个速度区间产生记录", insertedPoints.size >= 5)
            assertTrue("必须保持同一 segment", loaded.all { it.segment == segment })
            assertTrue(loaded.all { it.kind == KIND_TRACK })
            assertTrue(loaded.all { it.velocity != null && it.accuracy != null })
            val strategies = loaded.mapNotNull { p ->
                p.meta?.let { runCatching { JSONObject(it).getJSONObject("gpsSampling").getString("strategy") }.getOrNull() }
            }
            assertEquals(loaded.size, strategies.size)
            assertTrue("应覆盖不同速度区间策略：$strategies", strategies.any { it.startsWith("zone:1") } || strategies.any { it.startsWith("zone:0") })
            assertTrue("应出现高速区间策略：$strategies", strategies.any { it.startsWith("zone:3") })
            // 跨档位相邻点仍按原有连线规则连续连接
            for (i in 1 until loaded.size) {
                assertTrue("跨档位轨迹应保持连续", LineRules.shouldConnect(loaded[i - 1], loaded[i]))
            }
            // db 去重键保持唯一
            assertEquals(loaded.size, loaded.map { it.key }.toSet().size)
        } finally {
            db.close()
        }
    }
}