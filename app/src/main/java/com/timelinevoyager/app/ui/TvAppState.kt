// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.timelinevoyager.app.LocalAutoSync
import com.timelinevoyager.app.WorkScheduler
import com.timelinevoyager.app.data.DataOperationLock
import com.timelinevoyager.app.data.ExportFormat
import com.timelinevoyager.app.data.ParseOutcome
import com.timelinevoyager.app.data.Importers
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.data.SettingsStore
import com.timelinevoyager.app.data.StartupSceneCache
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.data.WebDavEntry
import com.timelinevoyager.app.data.WebDavSyncStorage
import com.timelinevoyager.app.LocationTrackingService
import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.domain.GeofencePauseHistory
import com.timelinevoyager.app.feature.FeatureRegistry
import com.timelinevoyager.app.feature.GpsTrackerFeature
import com.timelinevoyager.app.feature.GpsTrackerHost
import com.timelinevoyager.app.i18n.TimelineVoyagerLocale
import com.timelinevoyager.app.domain.GeofenceGeoJson
import java.util.UUID
import com.timelinevoyager.app.diagnostics.AppLog
import com.timelinevoyager.app.domain.AdminDetailLevel
import com.timelinevoyager.app.domain.AdminSelection
import com.timelinevoyager.app.domain.ExplorationIndex
import com.timelinevoyager.app.domain.ExplorationSummary
import com.timelinevoyager.app.domain.GeoBounds
import com.timelinevoyager.app.domain.GeoJsonBuilder
import com.timelinevoyager.app.domain.GpsActivityHeatScene
import com.timelinevoyager.app.domain.GpsHeatDiagnostics
import com.timelinevoyager.app.domain.GpsHeatViewportResult
import com.timelinevoyager.app.domain.H3HeatScene
import com.timelinevoyager.app.domain.HeatBand
import com.timelinevoyager.app.domain.HeatCacheKey
import com.timelinevoyager.app.domain.HeatMode
import com.timelinevoyager.app.domain.HeatProfile
import com.timelinevoyager.app.domain.HeatViewport
import com.timelinevoyager.app.domain.HeatViewportStats
import com.timelinevoyager.app.domain.LineRule
import com.timelinevoyager.app.domain.LocationPlace
import com.timelinevoyager.app.domain.LocationPlaceResolver
import com.timelinevoyager.app.domain.LineRules
import com.timelinevoyager.app.domain.PhotoHeatScene
import com.timelinevoyager.app.domain.PhotoHeatViewportResult
import com.timelinevoyager.app.domain.PlaybackPath
import com.timelinevoyager.app.domain.STARTUP_DISTRICT_ZOOM
import com.timelinevoyager.app.domain.SamplingZones
import com.timelinevoyager.app.domain.SpeedZone
import com.timelinevoyager.app.domain.StatsEngine
import com.timelinevoyager.app.domain.TimelineAnalyzer
import com.timelinevoyager.app.domain.TimelineEvent
import com.timelinevoyager.app.domain.TimelineParams
import com.timelinevoyager.app.domain.TimelineResult
import com.timelinevoyager.app.domain.StayEvent
import com.timelinevoyager.app.domain.TripEvent
import com.timelinevoyager.app.domain.TripPalette
import com.timelinevoyager.app.domain.GapEvent
import com.timelinevoyager.app.domain.StatsSummary
import com.timelinevoyager.app.domain.TimeDimension
import com.timelinevoyager.app.domain.TimeOptions
import com.timelinevoyager.app.domain.TimeSelection
import com.timelinevoyager.app.domain.TimeWindow
import com.timelinevoyager.app.domain.buildTimeOptions
import com.timelinevoyager.app.domain.cacheToken
import com.timelinevoyager.app.domain.dimension
import com.timelinevoyager.app.domain.displayLabel
import com.timelinevoyager.app.domain.matches
import com.timelinevoyager.app.domain.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/** 地理围栏三级编辑页的草稿；位置从地图选点回填后才可保存。 */
data class GeofenceEditorDraft(
    val zoneId: String? = null,
    val name: String = "",
    val lat: Double? = null,
    val lng: Double? = null,
    val radiusMeters: Int = 150,
    val enabled: Boolean = true,
    val pauseRecording: Boolean = true
)

/** 页面状态与业务编排：数据加载、统计/连线计算、本地导入导出、回放。 */
class TvAppState(
    private val context: Context,
    private val scope: CoroutineScope
) {
    val repo = PointRepository(context)
    val settings: SettingsStore = repo.settings
    val mapController = MapController(context)

    // 数据
    var allPoints by mutableStateOf<List<TrackPoint>>(emptyList())
        private set
    var yearOptions by mutableStateOf<List<Int>>(emptyList())
        private set

    // 时间筛选：默认每日维度并选中今日，可切换年度 / 月度 / 每日。
    var timeSelection by mutableStateOf<TimeSelection>(TimeSelection.Day(LocalDate.now()))
        private set
    var timeDimension by mutableStateOf(TimeDimension.DAY)
        private set
    val timeOptions: TimeOptions by derivedStateOf { buildTimeOptions(allPoints) }
    val timeFilterLabel: String get() = timeSelection.displayLabel(LocalDate.now())
    /** 兼容既有按年筛选接口。 */
    val selectedYear: Int? get() = (timeSelection as? TimeSelection.Year)?.year
    var stats by mutableStateOf(StatsSummary())
        private set
    /** 每日时间轴分析结果（分析层派生数据，不写数据库）；非每日维度为 null。 */
    var dayTimeline by mutableStateOf<TimelineResult?>(null)
        private set
    var selectedTimelineEventId by mutableStateOf<String?>(null)
        private set
    var rule by mutableStateOf(LineRules.DEFAULTS)
        private set
    private var lastRenderedZonesJson: String = ""
    var mapStyleKey by mutableStateOf(settings.mapStyleKey)
        private set
    var languageChoice by mutableStateOf(settings.appLanguage)
        private set
    var languageTag by mutableStateOf(TimelineVoyagerLocale.resolveTag(context))
        private set
    var unitSystem by mutableStateOf(settings.unitSystem)
        private set
    var mapBearing by mutableStateOf(0f)
        private set
    var mapBright by mutableStateOf(false)
        private set

    // 热力模式：OFF / H3 / PHOTO / GPS（默认 OFF；记住上次模式但启动不自动开启）
    var heatMode by mutableStateOf(HeatMode.OFF)
        private set
    var heatLastMode by mutableStateOf(HeatMode.remembered(settings.heatLastMode))
        private set

    val heatOn: Boolean get() = heatMode != HeatMode.OFF
    val heatButtonLabel: String
        get() = when (heatMode) {
            HeatMode.OFF -> "普通"
            HeatMode.H3 -> "蜂窝图"
            HeatMode.PHOTO -> "照片热力"
            HeatMode.GPS -> "热力图"
        }

    // 照片热力统计与诊断（UI 只读状态）
    var photoStats by mutableStateOf(HeatViewportStats())
        private set
    var photoFeatureCount by mutableStateOf(0)
        private set
    var photoEffectiveAggM by mutableStateOf(0.0)
        private set
    var photoSceneReady by mutableStateOf(false)
        private set
    var photoRenderedKey by mutableStateOf("")
        private set
    var photoSceneBuildCount by mutableStateOf(0)
        private set
    var photoViewportComputeCount by mutableStateOf(0)
        private set

    // GPS 活动热力统计与诊断（UI 只展示有效记录数与时间跨度）
    var gpsStats by mutableStateOf(HeatViewportStats())
        private set
    var gpsFeatureCount by mutableStateOf(0)
        private set
    var gpsEffectiveAggM by mutableStateOf(0.0)
        private set
    var gpsSceneReady by mutableStateOf(false)
        private set
    var gpsRenderedKey by mutableStateOf("")
        private set
    var gpsSceneBuildCount by mutableStateOf(0)
        private set
    var gpsViewportComputeCount by mutableStateOf(0)
        private set
    var gpsDiagnostics by mutableStateOf(GpsHeatDiagnostics())
        private set

    // 行政区点亮与统计
    var adminOn by mutableStateOf(false)
        private set
    var adminSummary by mutableStateOf(ExplorationSummary())
        private set
    var adminSelection by mutableStateOf<AdminSelection?>(null)
        private set
    var adminIndexLoading by mutableStateOf(false)
        private set

    // 本地文件夹与定时任务状态版本号（发生变化时触发设置页刷新）
    var localIoVersion by mutableStateOf(0)
        private set

    // 界面
    var initialLoading by mutableStateOf(true)
        private set
    var busyText by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var sheetExpanded by mutableStateOf(false)
    var playbackActive by mutableStateOf(false)
        private set
    var playbackText by mutableStateOf<String?>(null)
        private set
    /** GPS TRACK 可选插件；为 null 时核心只保留地图、历史轨迹与当前位置定位。 */
    val gpsTracker: GpsTrackerFeature? = FeatureRegistry.createGpsTracker(object : GpsTrackerHost {
        override val context: Context get() = this@TvAppState.context
        override val scope: CoroutineScope get() = this@TvAppState.scope
        override fun showMessage(text: String, ms: Long) { this@TvAppState.showMessage(text, ms) }
        override fun onCurrentLocation(lat: Double, lng: Double, timeMs: Long, altitude: Double?) {
            gpsCurrentLocation = lat to lng
            gpsCurrentAltitude = altitude?.takeIf { it.isFinite() }
            gpsCurrentFixTime = timeMs
            gpsCurrentLocationStale = false
            mapController.setCurrentLocation(lat, lng, stale = false)
        }
        override fun onTrackPointSaved() { scheduleGpsTrackReload() }
    })
    var gpsCurrentLocation by mutableStateOf<Pair<Double, Double>?>(null)
        private set
    /** 当前定位海拔（米，WGS84）；定位源未提供海拔时为 null。 */
    var gpsCurrentAltitude by mutableStateOf<Double?>(null)
        private set
    var gpsCurrentFixTime by mutableStateOf(0L)
        private set
    /** 保留的上一次位置是否已经过时：地图标记变灰并标注“上次位置”。 */
    var gpsCurrentLocationStale by mutableStateOf(false)
        private set
    /** 点击定位按钮后的等待状态：按钮显示进度并禁用，避免重复请求。 */
    var locateInProgress by mutableStateOf(false)
        private set
    var geofencePickMode by mutableStateOf(false)
        private set
    var geofenceEditor by mutableStateOf<GeofenceEditorDraft?>(null)
        private set
    var geofenceSaving by mutableStateOf(false)
        private set
    var settingsPage by mutableStateOf<String?>(null)
        private set
    /** 地图选点完成后通知宿主重新打开设置覆盖层，并回到地理围栏三级编辑页。 */
    var geofenceReturnRequested by mutableStateOf(false)
        private set
    var geofences by mutableStateOf<List<GeofenceZone>>(emptyList())
        private set

    @Volatile
    private var visiblePoints: List<TrackPoint> = emptyList()
    private var sceneGeneration = 0
    private var playbackJob: Job? = null
    private var messageJob: Job? = null
    private val locationHandler = Handler(Looper.getMainLooper())
    private var locateRequestId = 0
    private var locateSearchHintJob: Job? = null
    private var locateCancellation: CancellationSignal? = null
    private var gpsStartRequestElapsedMs = 0L
    private var foregroundReframeRequestId = 0
    private var pendingForegroundLocation: Pair<Double, Double>? = null
    private var lastOpenReframeElapsedMs = 0L
    private var dataVersion: Long = 0L
    private var heatScene: H3HeatScene? = null
    private var h3SceneKey: String = ""
    private var h3SceneBuildKey: String? = null
    private var heatLevelRes: Int = -1
    private var heatLevelToken = 0
    private var heatLevelJob: Job? = null
    private var h3SceneBuildJob: Job? = null
    private var h3SceneToken = 0
    private var currentViewport: GeoBounds? = null
    private var lastHeatRequestKey: String = ""

    // 照片热力场景与视口结果缓存（LRU 8，主题不参与键）；切换图层时保留，仅隐藏原生 source
    private var photoScene: PhotoHeatScene? = null
    private var photoSceneKey: String = ""
    private var photoSceneBuildKey: String? = null
    private var photoSceneToken = 0
    private var photoSceneJob: Job? = null
    private var photoRenderToken = 0
    private var photoRenderJob: Job? = null
    private var photoDebounceJob: Job? = null
    private var lastPhotoRequestKey: String = ""
    private var photoPendingKey: String = ""
    private var photoLatestBounds: GeoBounds? = null
    private val photoRenderCache = object : LinkedHashMap<String, PhotoHeatViewportResult>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PhotoHeatViewportResult>?): Boolean = size > 8
    }

    // GPS 活动热力场景与视口结果缓存（LRU 8，主题不参与键）；切换图层时保留，仅隐藏原生 source
    private var gpsScene: GpsActivityHeatScene? = null
    private var gpsSceneKey: String = ""
    private var gpsSceneBuildKey: String? = null
    private var gpsSceneToken = 0
    private var gpsSceneJob: Job? = null
    private var gpsRenderToken = 0
    private var gpsRenderJob: Job? = null
    private var gpsDebounceJob: Job? = null
    private var lastGpsRequestKey: String = ""
    private var gpsPendingKey: String = ""
    private var gpsLatestBounds: GeoBounds? = null
    private val gpsRenderCache = object : LinkedHashMap<String, GpsHeatViewportResult>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, GpsHeatViewportResult>?): Boolean = size > 8
    }
    private var adminPrewarmOnLoad = false
    private var adminIndex: ExplorationIndex? = null
    private var selectedAdminCode: String? = null
    private var adminLevel: AdminDetailLevel? = null
    private var adminRenderedBright: Boolean? = null
    private var adminSummaryVersion = 0
    private var adminRenderToken = 0
    private var adminRenderJob: Job? = null
    private var adminSelectionToken = 0
    private var adminSelectionJob: Job? = null
    private var lastAdminRenderKey = ""
    private var lastAdminSelectionKey = ""
    private val adminRenderCache = object : LinkedHashMap<String, AdminRenderResult>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AdminRenderResult>?): Boolean = size > 3
    }
    private var systemDark: Boolean = true
    private var loadedStyleUrl: String? = null
    private var initialCameraApplied: Boolean = false

    // 地图手势缩放比例尺：右侧纵向显示当前缩放等级，最后一次缩放后 3 秒自动消失。
    var mapZoomScaleVisible by mutableStateOf(false)
        private set
    var mapZoomLevel by mutableStateOf(11.0)
        private set
    private var mapZoomScaleHideJob: Job? = null
    private var lastGpsLiveLevel = -1
    private var lastGpsLiveRenderMs = 0L

    fun init() {
        mapStyleKey = settings.mapStyleKey
        gpsTracker?.refreshStatus()
        gpsTracker?.ensureOnOpen()
        reframeOnAppOpen()
        mapController.onBearingChanged = { mapBearing = it }
        mapController.onCameraSettled = { zoom, bounds -> onMapCameraSettled(zoom, bounds) }
        mapController.onUserZoomChanged = { zoom -> onMapUserZoomChanged(zoom) }
        mapController.onAdminSelected = { code -> onAdminMapClick(code) }
        mapController.onMapTapped = {
            if (sheetExpanded) updateSheetExpanded(false)
        }
        mapController.onGeofenceMapClick = { lat, lng ->
            if (!geofencePickMode) false else {
                geofencePickMode = false
                val base = geofenceEditor ?: GeofenceEditorDraft(name = "围栏 ${geofences.size + 1}")
                geofenceEditor = base.copy(lat = lat, lng = lng)
                geofenceReturnRequested = true
                true
            }
        }
        scope.launch {
            while (isActive) {
                delay(30_000L)
                gpsTracker?.refreshStatus()
                gpsTracker?.restoreDesired()
            }
        }
        applyResolvedStyle()
        scope.launch {
            initialLoading = true
            val tInit = System.currentTimeMillis()
            try {
                val datasetUpdatedAt = withContext(Dispatchers.IO) { repo.datasetUpdatedAt() }
                val loadedRule = LineRule.fromJson(settings.lineRulesJson)
                val loadedZones = com.timelinevoyager.app.domain.SamplingZones.fromStored(settings.gpsZonesJson)
                val cacheStyleHash = sceneCacheHash(loadedRule, loadedZones)
                val cached = if (timeSelection is TimeSelection.All) {
                    withContext(Dispatchers.IO) {
                        StartupSceneCache.load(context, datasetUpdatedAt, cacheStyleHash)
                    }
                } else null
                if (cached != null) {
                    AppLog.i("AppInit", "首屏快照命中 ms=${System.currentTimeMillis() - tInit} tracks=${cached.tracksJson.length} dots=${cached.dotsJson.length}")
                    stats = StatsSummary(
                        totalPoints = cached.totalPoints,
                        totalDistanceKm = cached.totalDistanceKm,
                        activeDays = cached.activeDays,
                        regionCount = cached.regionCount
                    )
                    mapController.setTracksJson(cached.tracksJson)
                    mapController.setDotsJson(cached.dotsJson)
                }
                val loaded = withContext(Dispatchers.IO) { repo.loadAll() }
                val loadedFences = withContext(Dispatchers.IO) { repo.db.geofences() }
                val tLoad = System.currentTimeMillis()
                val years = withContext(Dispatchers.IO) { repo.years() }
                // 行政区探索索引约 43MB，首屏不阻塞加载；仅在打开“更多统计”或“已探索”时按需加载。
                rule = loadedRule
                allPoints = loaded
                geofences = loadedFences
                mapController.setGeofencesJson(GeofenceGeoJson.build(loadedFences))
                dataVersion++
                yearOptions = years
                computeAndRender(fit = true)
                AppLog.i("AppInit", "首屏就绪 points=${loaded.size} loadMs=${tLoad - tInit} totalMs=${System.currentTimeMillis() - tInit}")
                mapController.onInitialSceneReady()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("AppInit", "初始化加载本机数据失败", t)
                showMessage("加载本机数据失败：${t.message ?: "未知错误"}", 4500)
            } finally {
                initialLoading = false
            }
            launchLayerPrewarm()
        }
    }

    /** 首屏就绪后在后台预热各图层场景/索引，避免用户首次切换时长时间等待。 */
    private fun launchLayerPrewarm() {
        scope.launch {
            delay(700)
            var waited = 0
            while ((initialLoading || mapController.currentViewport() == null) && waited < 3000) {
                delay(100)
                waited += 100
            }
            delay(250)
            if (heatMode != HeatMode.OFF) return@launch
            ensureGpsSceneAndRender()
            ensureH3SceneAndRequest()
            ensurePhotoSceneAndRender()
        }
        scope.launch {
            delay(900)
            while (initialLoading) delay(100)
            if (!adminOn) ensureAdminIndex(prewarm = true)
        }
    }

    fun refresh(fit: Boolean = false) {
        scope.launch { computeAndRender(fit) }
    }

    /** 设置页关闭时，仅当速度区间发生变化才重算轨迹颜色，避免每次关闭设置都重建场景。 */
    fun onSettingsClosed() {
        settingsPage = null
        geofenceEditor = null
        geofencePickMode = false
        geofenceReturnRequested = false
        val zonesJson = com.timelinevoyager.app.domain.SamplingZones.toJson(
            com.timelinevoyager.app.domain.SamplingZones.fromStored(settings.gpsZonesJson)
        )
        if (zonesJson != lastRenderedZonesJson) refresh(false)
    }

    /** 后台本地导入/导出完成后，从本机数据库重新加载数据并刷新任务状态。 */
    fun reloadFromDisk() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { repo.loadAll() }
            val years = withContext(Dispatchers.IO) { repo.years() }
            localIoVersion++
            val wasEmpty = allPoints.isEmpty()
            allPoints = loaded
            dataVersion++
            yearOptions = years
            val sel = timeSelection
            if (sel is TimeSelection.Year && sel.year !in years) timeSelection = TimeSelection.All
            stopPlayback()
            computeAndRender(fit = wasEmpty && loaded.isNotEmpty())
        }
    }

    fun onLocalTaskDone(direction: String, ok: Boolean, changed: Boolean, count: Int, message: String) {
        reloadFromDisk()
        when {
            ok && message.isNotBlank() -> showMessage("后台自动备份：$message", 3600)
            ok -> showMessage("后台自动备份完成：$count 条", 3600)
            else -> showMessage("后台自动备份未完成：${message.ifBlank { "未知错误" }}", 4400)
        }
    }

    private suspend fun computeAndRender(fit: Boolean) {
        val tScene = System.currentTimeMillis()
        val gen = ++sceneGeneration
        val snapshot = allPoints
        val selection = timeSelection
        val currentRule = rule
        val currentZones = com.timelinevoyager.app.domain.SamplingZones.fromStored(settings.gpsZonesJson)
        val zone = ZoneId.systemDefault()
        val index = adminIndex
        val requestedHeatMode = heatMode
        val sceneVersion = dataVersion

        val computed = try {
            withContext(Dispatchers.Default) {
                val filtered: List<TrackPoint> = if (selection is TimeSelection.All) {
                    snapshot
                } else {
                    snapshot.filter { selection.matches(it.time, zone) }
                }
                val statsPoints = filtered
                val statsDeferred = async(Dispatchers.Default) {
                    StatsEngine.compute(statsPoints, currentRule)
                }
                val tracksDeferred = async(Dispatchers.Default) {
                    val runs = LineRules.buildRuns(filtered, currentRule, 30000)
                    // 仅按天查看时按速度着色；年度 / 月度 / 全部年份保持统一基础轨迹色
                    GeoJsonBuilder.runsJson(runs, currentZones, speedColor = selection is TimeSelection.Day)
                }
                val dotsDeferred = async(Dispatchers.Default) {
                    // 离散点：照片 EXIF 定位点、手动到访点（无论是否有时间）以及无时间戳的点；永不连线只显示点位
                    val dots = filtered.filter { it.isDiscrete || it.time == null }
                    GeoJsonBuilder.pointsJson(dots)
                }
                val h3Deferred = if (requestedHeatMode == HeatMode.H3) {
                    async(Dispatchers.Default) {
                        val timed = filtered.filter { it.time != null }
                        H3HeatScene.fromPoints(timed)
                    }
                } else null
                val adminDeferred = if (index != null) {
                    async(Dispatchers.Default) { index.summarize(filtered) }
                } else null
                val timelineDeferred = if (selection is TimeSelection.Day) {
                    async(Dispatchers.Default) {
                        // 围栏暂停期间没有保存定位点，但它是“停在围栏里”的地点，不是定位中断。
                        val dayStart = selection.date.atStartOfDay(zone).toInstant().toEpochMilli()
                        val dayEnd = selection.date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                        val buffer = TimelineAnalyzer.dayContextBufferMs(TimelineParams.DEFAULT)
                        val windowStart = dayStart - buffer
                        val windowEnd = dayEnd + buffer
                        val rawPause = runCatching {
                            context.getSharedPreferences(LocationTrackingService.STATUS_PREFS, Context.MODE_PRIVATE)
                                .getString(LocationTrackingService.KEY_GEOFENCE_PAUSE_PERIODS, null)
                        }.getOrNull()
                        val synthetic = GeofencePauseHistory.syntheticPoints(
                            GeofencePauseHistory.decode(rawPause), windowStart, windowEnd
                        )
                        val analysisInput = if (synthetic.isEmpty()) snapshot else snapshot + synthetic
                        TimelineAnalyzer.analyzeDay(analysisInput, dayStart, dayEnd, zone = zone)
                    }
                } else null
                SceneResult(
                    filtered,
                    statsDeferred.await(),
                    tracksDeferred.await(),
                    dotsDeferred.await(),
                    h3Deferred?.await(),
                    adminDeferred?.await() ?: ExplorationSummary(),
                    timelineDeferred?.await()
                )
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            AppLog.e("SceneCompute", "计算轨迹统计/热力数据失败", t)
            showMessage("计算轨迹数据失败：${t.message ?: "未知错误"}", 4200)
            return
        }
        val tComputed = System.currentTimeMillis()
        if (gen != sceneGeneration) return
        visiblePoints = computed.visible
        stats = computed.stats
        dayTimeline = computed.timeline
        val activeId = selectedTimelineEventId
        if (activeId != null && computed.timeline?.events?.none { it.id == activeId } != false) {
            selectedTimelineEventId = null
            mapController.setTimelineHighlight(null)
        }
        adminSummary = computed.adminSummary
        adminSummaryVersion++
        adminRenderCache.clear()
        heatLevelJob?.cancel()
        heatLevelJob = null
        heatLevelToken++
        h3SceneBuildJob?.cancel()
        h3SceneBuildJob = null
        h3SceneBuildKey = null
        h3SceneToken++
        heatScene = computed.heatScene
        h3SceneKey = if (computed.heatScene != null) "$sceneVersion|${selection.cacheToken()}" else ""
        heatLevelRes = -1
        lastHeatRequestKey = ""
        clearPhotoState(clearSource = true)
        clearGpsState(clearSource = true)
        lastRenderedZonesJson = com.timelinevoyager.app.domain.SamplingZones.toJson(currentZones)
        mapController.setTracksJson(computed.tracksJson)
        mapController.setDotsJson(computed.dotsJson)
        mapController.setHeatJson(GeoJsonBuilder.EMPTY)
        AppLog.i("SceneTiming", "computeMs=${tComputed - tScene} applyMs=${System.currentTimeMillis() - tComputed}")
        if (selection is TimeSelection.All && computed.visible.isNotEmpty()) {
            val cacheStats = computed.stats
            val cacheTracks = computed.tracksJson
            val cacheDots = computed.dotsJson
            val cacheUpdatedAt = repo.datasetUpdatedAt()
            val cacheRuleHash = sceneCacheHash(currentRule, currentZones)
            scope.launch(Dispatchers.IO) {
                StartupSceneCache.save(
                    context,
                    cacheUpdatedAt,
                    cacheRuleHash,
                    StartupSceneCache.Snapshot(
                        totalPoints = cacheStats.totalPoints,
                        totalDistanceKm = cacheStats.totalDistanceKm,
                        activeDays = cacheStats.activeDays,
                        regionCount = cacheStats.regionCount,
                        tracksJson = cacheTracks,
                        dotsJson = cacheDots
                    )
                )
            }
        }
        applyHeatModeAfterScene()
        updateAdminSelection()
        if (adminOn) requestAdminRender(force = true)
        if (fit) {
            val pendingLocation = pendingForegroundLocation
            if (pendingLocation != null) {
                pendingForegroundLocation = null
                initialCameraApplied = true
                applyForegroundReframe(pendingLocation.first, pendingLocation.second)
            } else {
                val target = if (computed.visible.isNotEmpty()) computed.visible else snapshot
                if (target.isNotEmpty()) {
                    if (!initialCameraApplied) {
                        initialCameraApplied = true
                        // 尚未取得当前位置时的兜底：默认取景为中国国家范围，避免异常点把首屏拉成世界地图
                        val inChina = target.count { it.lat in 18.0..54.0 && it.lng in 73.0..135.0 }
                        if (inChina * 5 >= target.size * 3) {
                            // 沿用应用内置的全国视图缩放（3.2），并把中国主体置于底部面板上方
                            mapController.focus(30.0, 106.5, 3.2)
                        } else {
                            mapController.fitPoints(target)
                        }
                    } else {
                        mapController.fitPoints(target)
                    }
                }
            }
        }
    }

    private data class SceneResult(
        val visible: List<TrackPoint>,
        val stats: StatsSummary,
        val tracksJson: String,
        val dotsJson: String,
        val heatScene: H3HeatScene?,
        val adminSummary: ExplorationSummary,
        val timeline: TimelineResult? = null
    )

    private data class AdminRenderResult(
        val level: AdminDetailLevel,
        val bright: Boolean,
        val countyJson: String,
        val provinceJson: String,
        val buildMs: Long
    )

    fun selectTimeDimension(dimension: TimeDimension) {
        timeDimension = dimension
    }

    fun selectTimeSelection(selection: TimeSelection) {
        timeDimension = selection.dimension
        if (timeSelection == selection) return
        stopPlayback()
        timeSelection = selection
        refresh(fit = true)
    }

    /** 兼容既有按年筛选接口。 */
    fun selectYear(year: Int?) {
        selectTimeSelection(year?.let { TimeSelection.Year(it) } ?: TimeSelection.All)
    }


    fun hasGpsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun isIgnoringBatteryOptimizations(): Boolean {
        val tracker = gpsTracker
        if (tracker != null) return tracker.isIgnoringBatteryOptimizations()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { power.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    fun permissionSummary(): String {
        val tracker = gpsTracker
        if (tracker != null) return tracker.permissionSummary()
        val location = if (hasGpsPermission()) "位置已授权" else "位置未授权"
        val battery = if (isIgnoringBatteryOptimizations()) "电池不受限制" else "受省电限制"
        return "$location · $battery"
    }

    fun locateCurrentLocation(onPermissionRequired: () -> Unit) {
        val fineGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted && !coarseGranted) {
            onPermissionRequired()
            return
        }
        if (locateInProgress) return
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val provider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.allProviders.contains(LocationManager.FUSED_PROVIDER)) {
            LocationManager.FUSED_PROVIDER
        } else LocationManager.GPS_PROVIDER
        foregroundReframeRequestId++
        val requestId = ++locateRequestId
        var completed = false
        locateSearchHintJob?.cancel()
        locateSearchHintJob = null
        locateCancellation = null
        locateInProgress = true
        locateSearchHintJob = scope.launch {
            delay(LOCATE_SLOW_HINT_MS)
            if (locateInProgress && requestId == locateRequestId && !completed) {
                showMessage("正在搜索 GPS 信号…", 4200)
            }
        }
        fun finishLocateUi() {
            locateSearchHintJob?.cancel()
            locateSearchHintJob = null
            locateCancellation = null
            locateInProgress = false
        }
        fun accept(location: Location) {
            if (requestId != locateRequestId || completed) return
            if (!location.latitude.isFinite() || !location.longitude.isFinite()) return
            completed = true
            finishLocateUi()
            gpsCurrentLocation = location.latitude to location.longitude
            gpsCurrentAltitude = location.altitude.takeIf { location.hasAltitude() && it.isFinite() }
            gpsCurrentFixTime = location.time
            gpsCurrentLocationStale = false
            mapController.setCurrentLocation(location.latitude, location.longitude, stale = false)
            mapController.focus(location.latitude, location.longitude, LOCATE_FOCUS_ZOOM)
            showMessage("已定位", 2400)
        }
        fun fail(text: String) {
            if (requestId != locateRequestId || completed) return
            completed = true
            finishLocateUi()
            val last = gpsCurrentLocation
            gpsCurrentLocationStale = last != null
            if (last != null) mapController.setCurrentLocation(last.first, last.second, stale = true)
            showMessage(text, 4200)
        }
        // 120 秒内的缓存定位可直接响应；更旧的缓存不直接采用，等待新定位并在失败后保留为“上次位置”。
        val cached = runCatching { manager.allProviders.mapNotNull { manager.getLastKnownLocation(it) }.maxByOrNull { it.time } }.getOrNull()
        if (cached != null && System.currentTimeMillis() - cached.time in 0..LOCATE_FRESH_CACHE_MS) {
            accept(cached)
            return
        }
        showMessage("正在定位…")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val signal = CancellationSignal()
                locateCancellation = signal
                manager.getCurrentLocation(provider, signal, ContextCompat.getMainExecutor(context)) { location ->
                    if (location != null) accept(location)
                    else fail("暂时无法取得新定位，请检查 GPS 信号")
                }
            }.onFailure { fail("无法取得当前位置：${it.message ?: "请检查定位服务"}") }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                lateinit var single: LocationListener
                single = LocationListener { location ->
                    runCatching { manager.removeUpdates(single) }
                    accept(location)
                }
                manager.requestLocationUpdates(provider, 0L, 0f, single, Looper.getMainLooper())
                locationHandler.postDelayed({
                    runCatching { manager.removeUpdates(single) }
                    fail("暂时无法取得新定位，请检查 GPS 信号")
                }, LOCATE_REQUEST_TIMEOUT_MS)
            }.onFailure { fail("无法取得当前位置：${it.message ?: "请检查定位服务"}") }
        }
    }

    private suspend fun locationAdminIndex(): ExplorationIndex? {
        adminIndex?.let { return it }
        val loaded = withContext(Dispatchers.IO) {
            runCatching { ExplorationIndex.load(context) }.getOrNull()
        }
        if (loaded != null) adminIndex = loaded
        return loaded
    }

    /** 仅使用离线行政区索引解析国家/省/地级/县级；首次调用时加载索引。 */
    suspend fun resolveOfflineLocationPlace(lat: Double, lng: Double): LocationPlace {
        val idx = locationAdminIndex()
        return withContext(Dispatchers.IO) { LocationPlaceResolver.resolveOffline(idx, lat, lng) }
    }

    /** 解析当前定位点对应的五级地点；系统地理编码不可用时保留离线行政区结果。 */
    suspend fun resolveLocationPlace(lat: Double, lng: Double): LocationPlace {
        val idx = locationAdminIndex()
        return withContext(Dispatchers.IO) { LocationPlaceResolver.resolve(context, idx, lat, lng) }
    }

    /** 每次打开或回到前台时重新取景：通过相机动画缩放到区级缩放并居中当前位置。 */
    fun reframeOnAppOpen() {
        if (!hasGpsPermission()) return
        val now = SystemClock.elapsedRealtime()
        if (lastOpenReframeElapsedMs > 0L && now - lastOpenReframeElapsedMs in 0 until 800L) return
        lastOpenReframeElapsedMs = now
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val provider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.allProviders.contains(LocationManager.FUSED_PROVIDER)) {
            LocationManager.FUSED_PROVIDER
        } else LocationManager.GPS_PROVIDER
        val requestId = ++foregroundReframeRequestId
        var completed = false
        var legacyListener: LocationListener? = null
        var lastAppliedLat: Double? = null
        var lastAppliedLng: Double? = null
        fun applyFix(lat: Double, lng: Double, timeMs: Long, altitude: Double?) {
            val moved = lastAppliedLat == null || lastAppliedLng == null ||
                foregroundDistanceMeters(lastAppliedLat!!, lastAppliedLng!!, lat, lng) >= 100.0
            lastAppliedLat = lat
            lastAppliedLng = lng
            applyForegroundReframeFix(lat, lng, timeMs, altitude = altitude, reframe = moved)
        }
        fun finish(location: Location?) {
            if (completed || requestId != foregroundReframeRequestId) return
            completed = true
            legacyListener?.let { listener -> runCatching { manager.removeUpdates(listener) } }
            val valid = location != null &&
                location.latitude.isFinite() && location.longitude.isFinite() &&
                location.latitude in -90.0..90.0 && location.longitude in -180.0..180.0
            if (valid) {
                applyFix(
                    location!!.latitude,
                    location.longitude,
                    location.time,
                    location.altitude.takeIf { location.hasAltitude() && it.isFinite() }
                )
                return
            }
            val lastKnown = runCatching {
                manager.allProviders.mapNotNull { manager.getLastKnownLocation(it) }
                    .filter { it.latitude.isFinite() && it.longitude.isFinite() }
                    .maxByOrNull { it.time }
            }.getOrNull()
            val fallback = gpsCurrentLocation?.let {
                Triple(it.first, it.second, gpsCurrentAltitude)
            } ?: lastKnown?.let {
                Triple(
                    it.latitude,
                    it.longitude,
                    it.altitude.takeIf { alt -> it.hasAltitude() && alt.isFinite() }
                )
            }
            if (fallback != null) {
                applyFix(fallback.first, fallback.second, 0L, fallback.third)
            }
        }
        // 开屏先用较新的缓存定位立即启动相机动画，避免等待一次实时定位期间停留在全国视图。
        val cached = runCatching {
            manager.allProviders.mapNotNull { manager.getLastKnownLocation(it) }
                .filter {
                    it.latitude.isFinite() && it.longitude.isFinite() &&
                        it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0
                }
                .maxByOrNull { it.time }
        }.getOrNull()
        if (cached != null && System.currentTimeMillis() - cached.time in 0..300_000L) {
            applyFix(
                cached.latitude,
                cached.longitude,
                cached.time,
                cached.altitude.takeIf { cached.hasAltitude() && it.isFinite() }
            )
        }
        locationHandler.postDelayed({ finish(null) }, 8_000L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                manager.getCurrentLocation(provider, CancellationSignal(), ContextCompat.getMainExecutor(context)) { location ->
                    finish(location)
                }
            }.onFailure { finish(null) }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                lateinit var single: LocationListener
                single = LocationListener { location ->
                    if (completed || requestId != foregroundReframeRequestId) return@LocationListener
                    finish(location)
                }
                legacyListener = single
                manager.requestLocationUpdates(provider, 0L, 0f, single, Looper.getMainLooper())
            }.onFailure { finish(null) }
        }
    }

    private fun applyForegroundReframeFix(
        lat: Double,
        lng: Double,
        timeMs: Long,
        altitude: Double? = null,
        reframe: Boolean = true
    ) {
        if (timeMs > 0L) {
            gpsCurrentLocation = lat to lng
            gpsCurrentAltitude = altitude?.takeIf { it.isFinite() }
            gpsCurrentFixTime = timeMs
            gpsCurrentLocationStale = false
        } else {
            if (gpsCurrentLocation == null) {
                gpsCurrentLocation = lat to lng
                gpsCurrentAltitude = altitude?.takeIf { it.isFinite() }
            }
            gpsCurrentLocationStale = true
        }
        mapController.setCurrentLocation(lat, lng, stale = timeMs <= 0L)
        if (!reframe) return
        pendingForegroundLocation = lat to lng
        if (!initialLoading) {
            pendingForegroundLocation = null
            initialCameraApplied = true
            applyForegroundReframe(lat, lng)
        }
    }

    private fun applyForegroundReframe(lat: Double, lng: Double) {
        // 用户已展开时间轴或选中地点/行程时，迟到的前台定位回调不得把镜头抢回当前位置。
        if (sheetExpanded || selectedTimelineEventId != null) return
        mapController.focus(lat, lng, STARTUP_DISTRICT_ZOOM)
    }

    private fun foregroundDistanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val out = FloatArray(1)
        Location.distanceBetween(lat1, lng1, lat2, lng2, out)
        return out[0]
    }

    /** 兼容 MainActivity 状态广播入口；插件关闭时忽略。 */
    fun onGpsTrackerStatus(intent: Intent) {
        gpsTracker?.onStatusIntent(intent)
    }

    private var gpsTrackReloadJob: Job? = null
    private var gpsTrackReloadQueued: Boolean = false

    /** 实时记录有新点落库时，增量刷新地图上的轨迹线，避免必须重开 App 才看到新轨迹。 */
    private fun scheduleGpsTrackReload() {
        if (gpsTrackReloadJob?.isActive == true) {
            gpsTrackReloadQueued = true
            return
        }
        gpsTrackReloadJob = scope.launch {
            do {
                gpsTrackReloadQueued = false
                val loaded = withContext(Dispatchers.IO) { repo.loadAll() }
                val years = withContext(Dispatchers.IO) { repo.years() }
                val changed = loaded.size != allPoints.size || loaded.lastOrNull() != allPoints.lastOrNull()
                if (changed) {
                    allPoints = loaded
                    yearOptions = years
                    val sel = timeSelection
                    if (sel is TimeSelection.Year && sel.year !in years) timeSelection = TimeSelection.All
                    computeAndRender(fit = false)
                }
            } while (gpsTrackReloadQueued)
        }
    }

    /** 统一切换底部面板展开状态；收起时取消地图上选中的时间轴行程/停留高亮。 */
    fun updateSheetExpanded(expanded: Boolean) {
        if (sheetExpanded != expanded) sheetExpanded = expanded
        if (!expanded) selectTimelineEvent(null)
    }

    fun openSettingsPage(page: String?) {
        settingsPage = page
    }

    fun startNewGeofenceDraft() {
        geofenceEditor = GeofenceEditorDraft(
            name = "围栏 ${geofences.size + 1}",
            radiusMeters = 150,
            enabled = true,
            pauseRecording = true
        )
        settingsPage = "geofence_edit"
    }

    fun startEditGeofence(zone: GeofenceZone) {
        geofenceEditor = GeofenceEditorDraft(
            zoneId = zone.id,
            name = zone.name,
            lat = zone.lat,
            lng = zone.lng,
            radiusMeters = zone.radiusMeters,
            enabled = zone.enabled,
            pauseRecording = zone.pauseRecording
        )
        settingsPage = "geofence_edit"
    }

    fun updateGeofenceDraft(transform: (GeofenceEditorDraft) -> GeofenceEditorDraft) {
        geofenceEditor = geofenceEditor?.let(transform)
    }

    fun closeGeofenceEditor() {
        geofenceEditor = null
        geofencePickMode = false
    }

    /** 从三级编辑页进入地图选点；已有中心则直接定位过去，新建则从当前定位或当前地图中心开始。 */
    fun requestGeofenceMapPick() {
        val draft = geofenceEditor ?: return
        if (heatMode != HeatMode.OFF) deactivateHeat()
        if (adminOn) cancelAdminForHeat()
        updateSheetExpanded(false)
        geofencePickMode = true
        val target = when {
            draft.lat != null && draft.lng != null -> draft.lat!! to draft.lng!!
            gpsCurrentLocation != null -> gpsCurrentLocation!!
            else -> mapController.currentCenter()
        }
        target?.let { (lat, lng) -> mapController.focus(lat, lng, 15.0) }
        showMessage("轻点地图选择围栏中心", 2500)
    }

    fun cancelGeofencePick() {
        geofencePickMode = false
    }

    fun consumeGeofenceReturnRequest() {
        geofenceReturnRequested = false
    }

    fun saveGeofenceDraft() {
        val draft = geofenceEditor ?: return
        if (geofenceSaving) return
        val lat = draft.lat ?: return
        val lng = draft.lng ?: return
        val cleanName = draft.name.trim().ifBlank { "围栏 ${geofences.size + 1}" }.take(40)
        val radius = draft.radiusMeters.coerceIn(30, 2000)
        val prior = draft.zoneId?.let { id -> geofences.firstOrNull { it.id == id } }
        val zone = if (prior != null) {
            prior.copy(
                name = cleanName,
                lat = lat,
                lng = lng,
                radiusMeters = radius,
                enabled = draft.enabled,
                pauseRecording = draft.pauseRecording
            )
        } else {
            GeofenceZone(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                lat = lat,
                lng = lng,
                radiusMeters = radius,
                enabled = draft.enabled,
                pauseRecording = draft.pauseRecording
            )
        }
        geofenceSaving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { DataOperationLock.withLock { repo.db.upsertGeofence(zone) } }
                refreshGeofences()
                gpsTracker?.notifyGeofencesChanged()
                if (geofenceEditor == draft) geofenceEditor = null
                if (settingsPage == "geofence_edit") settingsPage = "geofence"
                mapController.focus(zone.lat, zone.lng, 13.0)
                showMessage(if (prior == null) "已添加围栏：${zone.name}" else "已更新围栏：${zone.name}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("Geofence", "保存围栏失败", t)
                showMessage("保存围栏失败：${t.message ?: "未知错误"}", 3500)
            } finally {
                geofenceSaving = false
            }
        }
    }

    fun deleteGeofenceDraft() {
        val draft = geofenceEditor ?: return
        val id = draft.zoneId ?: return
        if (geofenceSaving) return
        geofenceSaving = true
        scope.launch {
            try {
                val prior = geofences.firstOrNull { it.id == id }
                withContext(Dispatchers.IO) { DataOperationLock.withLock { repo.db.deleteGeofence(id) } }
                refreshGeofences()
                gpsTracker?.notifyGeofencesChanged()
                if (geofenceEditor == draft) geofenceEditor = null
                if (settingsPage == "geofence_edit") settingsPage = "geofence"
                showMessage("已删除围栏：${prior?.name ?: draft.name.ifBlank { "未命名围栏" }}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("Geofence", "删除围栏失败", t)
                showMessage("删除围栏失败：${t.message ?: "未知错误"}", 3500)
            } finally {
                geofenceSaving = false
            }
        }
    }

    private suspend fun refreshGeofences() {
        val loaded = withContext(Dispatchers.IO) { repo.db.geofences() }
        geofences = loaded
        mapController.setGeofencesJson(GeofenceGeoJson.build(loaded))
    }


    /** 兼容旧入口：仅切换 H3 蜂窝热力（现有测试/调用方仍可用）。 */
    fun toggleHeat() {
        if (initialLoading) return
        selectHeatMode(if (heatMode == HeatMode.H3) HeatMode.OFF else HeatMode.H3)
    }

    fun selectHeatMode(mode: HeatMode) {
        if (initialLoading) return
        if (mode == heatMode) return
        when (mode) {
            HeatMode.OFF -> deactivateHeat()
            HeatMode.H3 -> {
                cancelAdminForHeat()
                suspendPhotoState()
                suspendGpsState()
                mapController.setPhotoHeatVisible(false)
                mapController.setGpsHeatVisible(false)
                heatMode = HeatMode.H3
                rememberHeatMode(HeatMode.H3)
                mapController.setHeatVisible(true)
                if (heatScene != null && h3SceneKey == "${dataVersion}|${timeSelection.cacheToken()}") {
                    requestHeatLevel(H3HeatScene.resolutionForZoom(mapController.currentZoom()))
                } else {
                    ensureH3SceneAndRequest()
                }
            }
            HeatMode.PHOTO -> {
                cancelAdminForHeat()
                suspendH3()
                suspendGpsState()
                mapController.setGpsHeatVisible(false)
                heatMode = HeatMode.PHOTO
                rememberHeatMode(HeatMode.PHOTO)
                mapController.setPhotoHeatVisible(true)
                ensurePhotoSceneAndRender()
            }
            HeatMode.GPS -> {
                cancelAdminForHeat()
                suspendH3()
                suspendPhotoState()
                mapController.setPhotoHeatVisible(false)
                heatMode = HeatMode.GPS
                rememberHeatMode(HeatMode.GPS)
                mapController.setGpsHeatVisible(true)
                ensureGpsSceneAndRender()
            }
        }
    }

    private fun rememberHeatMode(mode: HeatMode) {
        if (mode == HeatMode.H3 || mode == HeatMode.PHOTO || mode == HeatMode.GPS) {
            heatLastMode = mode
            settings.heatLastMode = mode.key
        }
    }

    private fun cancelAdminForHeat() {
        if (!adminOn) return
        adminOn = false
        clearAdminSelection()
        cancelAdminRender()
        adminLevel = null
        adminRenderedBright = null
        lastAdminRenderKey = ""
        mapController.setAdminVisible(false)
    }

    /** 隐藏蜂窝热力但保留场景与层级缓存；原生 source 由 MapController 置空。 */
    private fun suspendH3() {
        heatLevelJob?.cancel()
        heatLevelJob = null
        heatLevelToken++
        lastHeatRequestKey = ""
        mapController.setHeatVisible(false)
    }

    private fun deactivateHeat() {
        heatMode = HeatMode.OFF
        suspendH3()
        suspendPhotoState()
        suspendGpsState()
        mapController.setHeatVisible(false)
        mapController.setPhotoHeatVisible(false)
        mapController.setGpsHeatVisible(false)
    }

    private fun applyHeatModeAfterScene() {
        when (heatMode) {
            HeatMode.H3 -> {
                suspendPhotoState()
                suspendGpsState()
                mapController.setPhotoHeatVisible(false)
                mapController.setGpsHeatVisible(false)
                mapController.setHeatVisible(true)
                if (heatScene != null && h3SceneKey == "${dataVersion}|${timeSelection.cacheToken()}") {
                    requestHeatLevel(H3HeatScene.resolutionForZoom(mapController.currentZoom()))
                } else {
                    ensureH3SceneAndRequest()
                }
            }
            HeatMode.PHOTO -> {
                suspendH3()
                suspendGpsState()
                mapController.setGpsHeatVisible(false)
                mapController.setPhotoHeatVisible(true)
                ensurePhotoSceneAndRender()
            }
            HeatMode.GPS -> {
                suspendH3()
                suspendPhotoState()
                mapController.setPhotoHeatVisible(false)
                mapController.setGpsHeatVisible(true)
                ensureGpsSceneAndRender()
            }
            else -> {
                suspendH3()
                suspendPhotoState()
                suspendGpsState()
                mapController.setHeatVisible(false)
                mapController.setPhotoHeatVisible(false)
                mapController.setGpsHeatVisible(false)
            }
        }
    }

    private fun ensureH3SceneAndRequest() {
        if (initialLoading) return
        val selection = timeSelection
        val version = dataVersion
        val sceneKey = "$version|${selection.cacheToken()}"
        val existing = heatScene
        if (existing != null && h3SceneKey == sceneKey) {
            if (heatMode == HeatMode.H3) {
                requestHeatLevel(H3HeatScene.resolutionForZoom(mapController.currentZoom()))
            }
            return
        }
        if (h3SceneBuildJob?.isActive == true && h3SceneBuildKey == sceneKey) return
        h3SceneBuildJob?.cancel()
        val token = ++h3SceneToken
        h3SceneBuildKey = sceneKey
        val pts = visiblePoints
        h3SceneBuildJob = scope.launch {
            val built = withContext(Dispatchers.Default) {
                H3HeatScene.fromPoints(pts.filter { it.time != null })
            }
            if (token != h3SceneToken || selection != timeSelection || version != dataVersion) return@launch
            h3SceneBuildKey = null
            heatScene = built
            h3SceneKey = sceneKey
            heatLevelRes = -1
            lastHeatRequestKey = ""
            if (heatMode == HeatMode.H3) {
                requestHeatLevel(H3HeatScene.resolutionForZoom(mapController.currentZoom()))
            } else {
                prewarmH3Level(built)
            }
        }
    }

    /** 后台预热当前视口 H3 层级，首次切到蜂窝图时可直接读缓存。 */
    private fun prewarmH3Level(scene: H3HeatScene) {
        val resolution = H3HeatScene.resolutionForZoom(mapController.currentZoom())
        val viewport = mapController.currentViewport() ?: currentViewport
        scope.launch {
            withContext(Dispatchers.Default) {
                runCatching { scene.levelForResolution(resolution, viewport) }
            }
        }
    }

    /** 加载行政区探索索引（约 43MB 内置资源）；启动后由后台预热，首次点击“已探索”可直接使用。 */
    fun ensureAdminIndex(prewarm: Boolean = false) {
        if (adminIndex != null) {
            if (prewarm && !adminOn) requestAdminRender(preloadOnly = true)
            return
        }
        if (adminIndexLoading) {
            if (prewarm) adminPrewarmOnLoad = true
            return
        }
        if (prewarm) adminPrewarmOnLoad = true
        adminIndexLoading = true
        val t0 = System.currentTimeMillis()
        scope.launch {
            val index = withContext(Dispatchers.IO) {
                runCatching { ExplorationIndex.load(context) }
                    .onFailure { AppLog.e("Exploration", "加载内置行政探索数据失败", it) }
                    .getOrNull()
            }
            if (index == null) {
                adminIndexLoading = false
                adminPrewarmOnLoad = false
                return@launch
            }
            val snapshot = visiblePoints
            val summary = withContext(Dispatchers.Default) {
                runCatching { index.summarize(snapshot) }
                    .onFailure { AppLog.e("Exploration", "计算行政区探索统计失败", it) }
                    .getOrNull()
            }
            adminIndex = index
            if (summary != null) {
                adminSummary = summary
                adminSummaryVersion++
                adminRenderCache.clear()
            }
            adminIndexLoading = false
            AppLog.i("Exploration", "按需加载行政区索引完成 ms=${System.currentTimeMillis() - t0}")
            val prewarmNeeded = adminPrewarmOnLoad && !adminOn
            adminPrewarmOnLoad = false
            if (adminOn) {
                requestAdminRender(force = true)
                updateAdminSelection()
            } else if (prewarmNeeded) {
                requestAdminRender(preloadOnly = true)
            }
        }
    }

    fun toggleAdmin() {
        if (initialLoading) return
        if (!adminOn && heatMode != HeatMode.OFF) deactivateHeat()
        adminOn = !adminOn
        if (!adminOn) {
            clearAdminSelection()
            cancelAdminRender()
            adminLevel = null
            adminRenderedBright = null
            lastAdminRenderKey = ""
        } else {
            ensureAdminIndex()
        }
        mapController.setAdminVisible(adminOn)
        if (adminOn) requestAdminRender(force = true)
    }

    private fun cancelAdminRender() {
        adminRenderToken++
        adminRenderJob?.cancel()
        adminRenderJob = null
    }

    private fun isBrightStyle(): Boolean = loadedStyleUrl?.contains("/bright/") == true

    /** 拖动或点击右侧缩放比例尺：更新等级与地图缩放，交互期间保持显示。 */
    fun onMapZoomScaleDrag(zoom: Double) {
        if (!zoom.isFinite()) return
        val clamped = zoom.coerceIn(1.0, mapController.maxZoomPreference())
        mapZoomLevel = clamped
        mapZoomScaleVisible = true
        mapZoomScaleHideJob?.cancel()
        mapController.setZoom(clamped)
    }

    /** 缩放比例尺操作结束：3 秒后自动隐藏。 */
    fun onMapZoomScaleInteractionEnd() {
        scheduleMapZoomScaleHide()
    }

    private fun scheduleMapZoomScaleHide() {
        mapZoomScaleHideJob?.cancel()
        mapZoomScaleHideJob = scope.launch {
            delay(3000L)
            mapZoomScaleVisible = false
        }
    }

    private fun onMapUserZoomChanged(zoom: Double) {
        if (!zoom.isFinite()) return
        mapZoomLevel = zoom
        mapZoomScaleVisible = true
        scheduleMapZoomScaleHide()
        // 捏合过程中跨越 GPS 聚合尺度边界时立即重算当前视口，避免旧尺度聚合点被拉散成散点后再跳成密集红色。
        if (heatMode == HeatMode.GPS) {
            val level = HeatProfile.DEFAULT.gpsAggIndexForZoom(zoom)
            if (lastGpsLiveLevel < 0) {
                lastGpsLiveLevel = level
            } else if (level != lastGpsLiveLevel) {
                lastGpsLiveLevel = level
                val now = SystemClock.elapsedRealtime()
                if (now - lastGpsLiveRenderMs >= 160L) {
                    lastGpsLiveRenderMs = now
                    val bounds = mapController.currentViewport() ?: currentViewport
                    requestGpsRender(zoom, bounds)
                }
            }
        }
    }

    private fun onMapCameraSettled(zoom: Double, bounds: GeoBounds?) {
        currentViewport = bounds ?: mapController.currentViewport()
        if (adminOn) requestAdminRender(zoom = zoom)
        when (heatMode) {
            HeatMode.H3 -> requestHeatLevel(H3HeatScene.resolutionForZoom(zoom))
            HeatMode.PHOTO -> schedulePhotoRender(zoom, currentViewport)
            HeatMode.GPS -> scheduleGpsRender(zoom, currentViewport)
            else -> {}
        }
    }

    /** 将视口向外量化到固定网格，拖动地图时同一网格内命中缓存，避免重复解码。 */
    private fun quantizeAdminViewport(viewport: GeoBounds?): GeoBounds? {
        if (viewport == null) return null
        if (viewport.minLng > viewport.maxLng) return null
        val span = maxOf(viewport.latSpan, viewport.lngSpan)
        val step = when {
            span > 4.0 -> 0.5
            span > 1.0 -> 0.1
            span > 0.2 -> 0.02
            else -> 0.005
        }
        return GeoBounds(
            minLat = (floor(viewport.minLat / step) * step).coerceIn(-90.0, 90.0),
            maxLat = (ceil(viewport.maxLat / step) * step).coerceIn(-90.0, 90.0),
            minLng = (floor(viewport.minLng / step) * step).coerceIn(-180.0, 180.0),
            maxLng = (ceil(viewport.maxLng / step) * step).coerceIn(-180.0, 180.0)
        )
    }

    /**
     * 按当前缩放级别、主题显示模式与视口请求行政区边界。
     * 渲染在后台执行并缓存；切换级别时旧数据保留至新 GeoJSON 就绪后原子替换，避免闪烁。
     */
    private fun requestAdminRender(
        force: Boolean = false,
        zoom: Double = mapController.currentZoom(),
        preloadOnly: Boolean = false
    ) {
        val idx = adminIndex ?: return
        if (!adminOn && !preloadOnly) return
        val nextLevel = AdminDetailLevel.forZoom(zoom, adminLevel)
        val bright = isBrightStyle()
        val rawViewport = mapController.currentViewport() ?: currentViewport
        val vp = if (nextLevel == AdminDetailLevel.OVERVIEW) null else quantizeAdminViewport(rawViewport)
        val vpKey = if (vp == null) "all" else String.format(
            Locale.US, "%.3f,%.3f,%.3f,%.3f", vp.minLat, vp.maxLat, vp.minLng, vp.maxLng
        )
        val key = "${nextLevel.key}|${if (bright) "bright" else "dark"}|$vpKey|$adminSummaryVersion"
        if (!force && key == lastAdminRenderKey) return
        lastAdminRenderKey = key
        val summary = adminSummary
        val cached = synchronized(adminRenderCache) { adminRenderCache[key] }
        if (cached != null) {
            if (adminOn) {
                applyAdminRender(cached, ++adminRenderToken)
            } else if (preloadOnly) {
                mapController.preloadAdminData(cached.countyJson, cached.provinceJson)
            }
            return
        }
        val token = ++adminRenderToken
        adminRenderJob?.cancel()
        adminRenderJob = scope.launch {
            val t0 = SystemClock.elapsedRealtime()
            val countyJson = withContext(Dispatchers.Default) {
                idx.renderGeoJson(nextLevel, summary, vp)
            }
            val provinceJson = withContext(Dispatchers.Default) {
                idx.provinceGeoJson(nextLevel, vp)
            }
            if (token != adminRenderToken) return@launch
            val result = AdminRenderResult(
                level = nextLevel,
                bright = bright,
                countyJson = countyJson,
                provinceJson = provinceJson,
                buildMs = SystemClock.elapsedRealtime() - t0
            )
            synchronized(adminRenderCache) { adminRenderCache[key] = result }
            if (adminOn) {
                applyAdminRender(result, token)
            } else if (preloadOnly) {
                mapController.preloadAdminData(result.countyJson, result.provinceJson)
            }
            AppLog.i(
                "AdminBoundary",
                "level=${nextLevel.key} bright=$bright viewport=$vpKey bytes=${countyJson.length}/${provinceJson.length} " +
                    "buildMs=${result.buildMs} zoom=${String.format(Locale.US, "%.2f", mapController.currentZoom())}"
            )
        }
    }

    private fun applyAdminRender(result: AdminRenderResult, token: Int) {
        if (token != adminRenderToken || !adminOn) return
        adminLevel = result.level
        adminRenderedBright = result.bright
        mapController.setAdminData(result.countyJson, result.provinceJson)
        val raw = selectedAdminCode ?: return
        val idx = adminIndex ?: return
        val resolved = idx.resolveDisplayCode(raw)
        if (resolved != null && idx.isDisplayedCode(resolved)) {
            selectedAdminCode = resolved
            updateAdminSelection()
            requestAdminSelection(resolved, result.level, result.bright)
        } else {
            clearAdminSelection()
        }
    }

    private fun requestHeatLevel(resolution: Int) {
        val scene = heatScene ?: return
        val viewport = mapController.currentViewport() ?: currentViewport
        currentViewport = viewport
        val requestKey = buildString {
            append(resolution).append('|')
            append(viewport?.minLat).append('|').append(viewport?.maxLat).append('|')
            append(viewport?.minLng).append('|').append(viewport?.maxLng)
        }
        if (requestKey == lastHeatRequestKey && resolution == heatLevelRes) return
        lastHeatRequestKey = requestKey
        val token = ++heatLevelToken
        heatLevelJob?.cancel()
        heatLevelJob = scope.launch {
            val level = withContext(Dispatchers.Default) { scene.levelForResolution(resolution, viewport) }
            if (token != heatLevelToken || scene !== heatScene) return@launch
            heatLevelRes = level.resolution
            mapController.setHeatJson(level.json)
            AppLog.i(
                "H3Heat",
                "res=${level.resolution} zoom=${String.format(java.util.Locale.US, "%.2f", mapController.currentZoom())} " +
                    "viewport=${viewport != null} cells=${level.visitedCells} " +
                    "maxPasses=${level.maxPasses} maxDwellMs=${level.maxDwellMs}"
            )
        }
    }

    fun clearAdminSelection() {
        selectedAdminCode = null
        adminSelection = null
        lastAdminSelectionKey = ""
        adminSelectionToken++
        adminSelectionJob?.cancel()
        adminSelectionJob = null
        mapController.setAdminSelection(null)
    }

    private fun onAdminMapClick(code: String?) {
        val idx = adminIndex ?: return
        if (code == null) {
            clearAdminSelection()
            return
        }
        val resolved = idx.resolveDisplayCode(code)
        if (resolved == null || !idx.isDisplayedCode(resolved)) {
            clearAdminSelection()
            return
        }
        selectedAdminCode = resolved
        updateAdminSelection()
        val level = adminLevel ?: AdminDetailLevel.forZoom(mapController.currentZoom(), null)
        requestAdminSelection(resolved, level, adminRenderedBright ?: isBrightStyle())
    }

    private fun requestAdminSelection(code: String, level: AdminDetailLevel, bright: Boolean) {
        val idx = adminIndex ?: return
        val key = "$code|${level.key}|$bright"
        if (key == lastAdminSelectionKey) return
        lastAdminSelectionKey = key
        val token = ++adminSelectionToken
        adminSelectionJob?.cancel()
        adminSelectionJob = scope.launch {
            val json = withContext(Dispatchers.Default) { idx.selectionGeoJson(code, level) }
            if (token != adminSelectionToken) return@launch
            mapController.setAdminSelection(json)
        }
    }

    private fun updateAdminSelection() {
        val code = selectedAdminCode
        val idx = adminIndex
        if (code == null || idx == null) {
            adminSelection = null
            return
        }
        val selection = idx.buildSelection(code, adminSummary)
        if (selection == null) {
            selectedAdminCode = null
            adminSelection = null
            mapController.setAdminSelection(null)
        } else {
            adminSelection = selection
        }
    }

    fun applyRule(newRule: LineRule, presetId: String) {
        rule = newRule
        settings.lineRulesJson = newRule.toJsonString()
        settings.linePresetId = presetId
        refresh(fit = false)
    }

    fun resetToDefaultRule() {
        applyRule(LineRules.DEFAULTS, "default")
    }

    fun resetOrientation() {
        mapController.resetOrientation()
    }

    fun setLanguage(choice: String) {
        val clean = if (choice == TimelineVoyagerLocale.ZH || choice == TimelineVoyagerLocale.EN) choice else TimelineVoyagerLocale.SYSTEM
        settings.appLanguage = clean
        TimelineVoyagerLocale.saveChoice(context, clean)
        languageChoice = clean
        languageTag = TimelineVoyagerLocale.resolveTag(context)
        gpsTracker?.onLanguageChanged()
    }

    fun selectUnitSystem(choice: String) {
        val clean = if (choice == UNIT_SYSTEM_IMPERIAL) UNIT_SYSTEM_IMPERIAL else UNIT_SYSTEM_METRIC
        settings.unitSystem = clean
        unitSystem = clean
    }

    fun setMapStyle(key: String) {
        val safe = if (key == "dark" || key == "bright" || key == "system") key else "system"
        if (safe == mapStyleKey) return
        mapStyleKey = safe
        settings.mapStyleKey = safe
        applyResolvedStyle()
    }

    /** 系统暗色模式变化时由 Compose 调用；固定暗色/亮色时保持用户选择。 */
    fun setSystemDark(dark: Boolean) {
        systemDark = dark
        applyResolvedStyle()
    }

    private fun resolvedStyleUrl(): String = when (mapStyleKey) {
        "dark" -> MapController.STYLE_DARK
        "bright" -> MapController.STYLE_BRIGHT
        else -> if (systemDark) MapController.STYLE_DARK else MapController.STYLE_BRIGHT
    }

    private fun applyResolvedStyle() {
        val url = resolvedStyleUrl()
        if (url == loadedStyleUrl) return
        loadedStyleUrl = url
        mapBright = url.contains("/bright/")
        mapController.loadStyle(url)
        // 亮/暗主题决定行政区显示层级（普通省份亮色到地级市），样式切换后重建边界数据。
        if (adminOn) requestAdminRender(force = true)
    }

    fun showMessage(text: String, ms: Long = 3200) {
        message = text
        messageJob?.cancel()
        messageJob = scope.launch {
            delay(ms)
            if (message == text) message = null
        }
    }

    /* ----------------------------- 导入 / 导出 ----------------------------- */

    fun importUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            busyText = "正在导入 ${uris.size} 个文件…"
            try {
                val summary = withContext(Dispatchers.IO) {
                    DataOperationLock.withLock {
                        var total = 0; var added = 0; var skipped = 0; var failed = 0
                        var partialSkipped = 0; var emptyFiles = 0
                        for (uri in uris) {
                            val name = displayName(uri)
                            try {
                                val outcome = context.contentResolver.openInputStream(uri)?.use {
                                    Importers.parseStreamOutcome(it, name)
                                } ?: throw java.io.IOException("无法读取文件")
                                when (outcome) {
                                    is ParseOutcome.ParseError -> {
                                        AppLog.w("Import", "文件校验失败: $name: ${outcome.reason}")
                                        failed++
                                    }
                                    is ParseOutcome.ValidEmpty -> emptyFiles++
                                    is ParseOutcome.Success -> {
                                        val parsed = outcome.file
                                        if (parsed.skipped > 0) partialSkipped += parsed.skipped
                                        if (parsed.points.isEmpty()) {
                                            emptyFiles++
                                        } else {
                                            val r = repo.merge(parsed.points, name, skipExistingAcrossSources = true)
                                            total += r.total; added += r.added; skipped += r.skipped
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                AppLog.w("Import", "导入文件失败: $name", t)
                                failed++
                            }
                        }
                        val loaded = repo.loadAll()
                        val years = repo.years()
                        ImportOutcome(loaded, years, total, added, skipped, failed, partialSkipped, emptyFiles)
                    }
                }
                allPoints = summary.loaded
                dataVersion++
                yearOptions = summary.years
                timeSelection = TimeSelection.All
                stopPlayback()
                computeAndRender(fit = true)
                val failPart = buildString {
                    if (summary.failed > 0) append("，${summary.failed} 个文件校验失败")
                    if (summary.partialSkipped > 0) append("，跳过无法解析记录 ${summary.partialSkipped} 条（部分导入）")
                    if (summary.emptyFiles > 0) append("，${summary.emptyFiles} 个文件为空")
                }
                if (summary.total == 0) {
                    showMessage("没有可导入的位置数据$failPart", 3600)
                } else if (summary.added == 0) {
                    showMessage("没有新增数据（${summary.skipped} 条重复已跳过）$failPart", 3800)
                } else {
                    showMessage("导入完成：新增 ${summary.added} 条，跳过重复 ${summary.skipped} 条$failPart", 4000)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("Import", "导入流程失败", t)
                showMessage("导入失败：${t.message ?: "未知错误"}", 4000)
            } finally {
                busyText = null
            }
        }
    }

    private data class ImportOutcome(
        val loaded: List<TrackPoint>,
        val years: List<Int>,
        val total: Int,
        val added: Int,
        val skipped: Int,
        val failed: Int,
        val partialSkipped: Int,
        val emptyFiles: Int
    )

    private fun displayName(uri: Uri): String {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        } catch (_: Throwable) { null } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "import.dat"
    }

    fun exportTo(
        uri: Uri,
        format: String,
        mode: String = ExportFormat.MODE_FULL,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        scope.launch {
            busyText = "正在导出 ${ExportFormat.label(format)}…"
            var ok = false
            try {
                val result = withContext(Dispatchers.IO) {
                    LocalAutoSync.exportToUri(context, repo, uri, format, ExportFormat.MODE_FULL)
                }
                ok = result.ok
                if (format == ExportFormat.JSON) localIoVersion++
                showMessage(
                    when {
                        result.ok -> result.message
                        else -> "导出失败：${result.message}"
                    },
                    4000
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("Export", "手动导出失败", t)
                showMessage("导出失败：${t.message ?: "未知错误"}", 4000)
            } finally {
                busyText = null
                onDone?.invoke(ok)
            }
        }
    }

    /** 手动导出配置数据到独立 JSON 文件（不包含位置点与 WebDAV 凭据）。 */
    fun exportConfigTo(uri: Uri) {
        scope.launch {
            busyText = "正在导出配置数据…"
            try {
                val result = withContext(Dispatchers.IO) {
                    LocalAutoSync.exportConfigToUri(context, repo, uri)
                }
                showMessage(if (result.ok) result.message else "配置数据导出失败：${result.message}", if (result.ok) 4200 else 4500)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("Export", "配置数据导出失败", t)
                showMessage("配置数据导出失败：${t.message ?: "未知错误"}", 4500)
            } finally {
                busyText = null
            }
        }
    }

    /** 手动导出：位置数据与配置数据都选时，只选一个文件夹，同文件夹写入两个独立文件。 */
    fun exportBothToFolder(uri: Uri, format: String, stamp: String, flags: Int = 0) {
        if (busyText != null) {
            showMessage("当前有任务正在进行，请稍候", 2200)
            return
        }
        scope.launch {
            busyText = "正在导出位置与配置数据…"
            try {
                runCatching {
                    val take = flags and (
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                    val mode = if (take != 0) take else (
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                    context.contentResolver.takePersistableUriPermission(uri, mode)
                }
                val result = withContext(Dispatchers.IO) {
                    LocalAutoSync.exportManualToFolder(context, repo, uri, format, stamp)
                }
                localIoVersion++
                showMessage(
                    if (result.ok) result.message else "导出失败：${result.message}",
                    if (result.ok) 4600 else 4800
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("Export", "同文件夹导出失败", t)
                showMessage("导出失败：${t.message ?: "未知错误"}", 4600)
            } finally {
                busyText = null
            }
        }
    }

    fun setExportBackend(backend: String) {
        settings.localExportBackend = backend
        WorkScheduler.reschedule(context)
        localIoVersion++
    }

    /** 保存 WebDAV 服务器与凭据（仅本机 SharedPreferences）；URL 改变时清空旧目录选择。 */
    fun saveWebDavConfig(url: String, username: String, password: String) {
        val cleanUrl = url.trim()
        val changed = settings.webDavUrl != cleanUrl ||
            settings.webDavUsername != username ||
            settings.webDavPassword != password
        settings.webDavUrl = cleanUrl
        settings.webDavUsername = username
        settings.webDavPassword = password
        if (changed) {
            settings.webDavExportFolderPath = ""
            settings.webDavStatus = "unknown"
        }
        WorkScheduler.reschedule(context)
        localIoVersion++
    }

    fun setWebDavExportFolder(path: String) {
        val clean = path.trim().ifBlank { "/" }.let { if (it.startsWith("/")) it else "/$it" }
            .replace(Regex("/+"), "/").trimEnd('/').ifBlank { "/" }
        settings.webDavExportFolderPath = clean
        WorkScheduler.reschedule(context)
        localIoVersion++
        showMessage("已选择云端目录：$clean", 2800)
    }

    fun testWebDavConnection(onDone: (String?) -> Unit) {
        scope.launch {
            busyText = "正在测试 WebDAV 连接…"
            val error = try {
                withContext(Dispatchers.IO) {
                    val config = settings.webDavConfig()
                    if (!config.isConfigured) throw IllegalArgumentException("请先填写 WebDAV 服务器地址")
                    WebDavSyncStorage(config, context.cacheDir).testConnection()
                    null
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.w("WebDav", "连接测试失败", t)
                t.message ?: "未知错误"
            } finally {
                busyText = null
            }
            settings.webDavStatus = if (error == null) "connected" else "disconnected"
            localIoVersion++
            onDone?.invoke(error)
        }
    }

    fun listWebDavEntries(path: String, onDone: (Result<List<WebDavEntry>>) -> Unit) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val config = settings.webDavConfig()
                    if (!config.isConfigured) throw IllegalArgumentException("尚未配置 WebDAV 连接")
                    WebDavSyncStorage(config, context.cacheDir).listEntries(path)
                }
            }
            onDone(result)
        }
    }

    fun bindLocalExportFolder(uri: Uri, flags: Int) {
        val take = flags and (android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val granted = runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                if (take != 0) take else android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.onFailure { AppLog.w("LocalExport", "无法保存导出文件夹长期写入权限", it) }.isSuccess
        if (!granted) {
            showMessage("无法保存文件夹长期访问权限，请重新选择并允许授权", 4500)
            return
        }
        val folderName = LocalAutoSync.folderName(context, uri).ifBlank { "导出文件夹" }
        settings.localExportFolderUri = uri.toString()
        settings.localExportFolderName = folderName
        WorkScheduler.reschedule(context)
        localIoVersion++
        showMessage("已选择导出文件夹：$folderName", 2800)
    }

    /** 切换定时备份格式/范围；导出文件夹保持不变，实际备份写入其下 TimelinevoyagerBackup 子文件夹。 */
    fun setLocalExportFormat(format: String, mode: String) {
        // 完整快照方案：无论旧设置或调用方传入什么，定时备份均使用完整快照
        settings.localExportFormat = format
        settings.localExportMode = ExportFormat.MODE_FULL
        localIoVersion++
    }

    fun saveLocalPlan(
        exportFreq: String, exportTime: String, exportWeekday: Int, exportMonthDay: Int
    ) {
        settings.localExportFreq = exportFreq
        settings.localExportTime = WorkScheduler.formatTime(exportTime)
        settings.localExportWeekday = exportWeekday
        settings.localExportMonthDay = exportMonthDay
        WorkScheduler.reschedule(context)
        val next = WorkScheduler.nextTrigger(settings)
        settings.localExportPlannedAt = if (exportFreq != "off" && next > 0L) next else 0L
        localIoVersion++
        AppLog.i(
            "LocalPlan",
            "保存定时导出计划 export=$exportFreq/${settings.localExportTime} format=${settings.localExportFormat}/${settings.localExportMode}"
        )
    }

    fun localExportNow() {
        if (busyText != null) {
            showMessage("当前有任务正在进行，请稍候", 2200)
            return
        }
        val backend = settings.localExportBackend
        scope.launch {
            busyText = if (backend == "webdav") "正在备份到 WebDAV…" else "正在备份到本地文件夹…"
            val plannedAt = System.currentTimeMillis()
            settings.localExportPlannedAt = plannedAt
            try {
                val result = withContext(Dispatchers.IO) { LocalAutoSync.exportNow(context, repo) }
                if (settings.localExportFreq != "off") {
                    val next = WorkScheduler.nextTrigger(settings)
                    if (next > 0L) settings.localExportPlannedAt = next
                }
                localIoVersion++
                showMessage(if (result.ok) result.message else if (backend == "webdav") "WebDAV 导出失败：${result.message}" else "本地导出失败：${result.message}", if (result.ok) 3600 else 4500)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("LocalExport", "本地导出流程失败", t)
                showMessage(if (backend == "webdav") "WebDAV 导出失败：${t.message ?: "未知错误"}" else "本地导出失败：${t.message ?: "未知错误"}", 4500)
            } finally {
                busyText = null
            }
        }
    }

    fun clearAllData(onDone: (() -> Unit)? = null) {
        scope.launch {
            busyText = "正在清除本机数据…"
            try {
                stopPlayback()
                withContext(Dispatchers.IO) { DataOperationLock.withLock { repo.clearAll() } }
                deactivateHeat()
                timeSelection = TimeSelection.All
                yearOptions = emptyList()
                allPoints = emptyList()
                dataVersion++
                computeAndRender(fit = false)
                showMessage("已清除本机数据")
                onDone?.invoke()
            } catch (t: Throwable) {
                AppLog.e("ClearData", "清除本机数据失败", t)
                showMessage("清除失败：${t.message ?: "未知错误"}", 4000)
            } finally {
                busyText = null
            }
        }
    }

    fun inspectBackupUri(uri: Uri, onDone: (com.timelinevoyager.app.BackupInspection) -> Unit) {
        scope.launch {
            busyText = "正在校验备份文件…"
            try {
                val result = withContext(Dispatchers.IO) { LocalAutoSync.inspectBackup(context, uri) }
                onDone(result)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("Restore", "读取备份预览失败", t)
                onDone(com.timelinevoyager.app.BackupInspection(false, null, t.message ?: "读取备份失败"))
            } finally {
                busyText = null
            }
        }
    }

    fun restoreBackupUri(uri: Uri, allowEmptySnapshot: Boolean = false) {
        if (busyText != null) {
            showMessage("当前有任务正在进行，请稍候", 2200)
            return
        }
        scope.launch {
            busyText = "正在从完整备份恢复…"
            try {
                val result = withContext(Dispatchers.IO) {
                    LocalAutoSync.restoreBackup(context, repo, uri, allowEmptySnapshot)
                }
                if (result.ok) {
                    val loaded = withContext(Dispatchers.IO) { repo.loadAll() }
                    val years = withContext(Dispatchers.IO) { repo.years() }
                    allPoints = loaded
                    dataVersion++
                    yearOptions = years
                    timeSelection = TimeSelection.All
                    stopPlayback()
                    computeAndRender(fit = true)
                    localIoVersion++
                    showMessage(result.message, 4200)
                } else {
                    localIoVersion++
                    showMessage("恢复失败：${result.message}", 4500)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("Restore", "备份恢复流程失败", t)
                showMessage("恢复失败：${t.message ?: "未知错误"}", 4500)
            } finally {
                busyText = null
            }
        }
    }

    private fun clearPhotoState(clearSource: Boolean) {
        photoSceneJob?.cancel()
        photoSceneJob = null
        photoSceneToken++
        photoSceneBuildKey = null
        photoRenderJob?.cancel()
        photoRenderJob = null
        photoRenderToken++
        photoDebounceJob?.cancel()
        photoDebounceJob = null
        photoScene = null
        photoSceneKey = ""
        photoRenderCache.clear()
        lastPhotoRequestKey = ""
        photoPendingKey = ""
        photoLatestBounds = null
        photoStats = HeatViewportStats()
        photoFeatureCount = 0
        photoEffectiveAggM = 0.0
        photoSceneReady = false
        photoRenderedKey = ""
        if (clearSource) mapController.setPhotoHeatJson(GeoJsonBuilder.EMPTY)
    }

    /** 切走图层时仅释放可见状态与渲染任务；保留场景和视口缓存，返回时可快速恢复。 */
    private fun suspendPhotoState() {
        photoRenderJob?.cancel()
        photoRenderJob = null
        photoRenderToken++
        photoDebounceJob?.cancel()
        photoDebounceJob = null
        lastPhotoRequestKey = ""
        photoPendingKey = ""
        photoLatestBounds = null
        photoStats = HeatViewportStats()
        photoFeatureCount = 0
        photoEffectiveAggM = 0.0
        photoSceneReady = false
        photoRenderedKey = ""
        mapController.setPhotoHeatVisible(false)
    }

    private fun ensurePhotoSceneAndRender() {
        if (initialLoading) return
        val selection = timeSelection
        val zone = ZoneId.systemDefault()
        val year = (selection as? TimeSelection.Year)?.year
        val window = selection.window(zone)
        val version = dataVersion
        val sceneKey = "$version|${selection.cacheToken()}"
        val existing = photoScene
        if (existing != null && photoSceneKey == sceneKey) {
            if (heatMode != HeatMode.PHOTO) return
            photoSceneReady = true
            requestPhotoRender(mapController.currentZoom(), mapController.currentViewport() ?: currentViewport)
            return
        }
        if (photoSceneJob?.isActive == true && photoSceneBuildKey == sceneKey) return
        val snapshot = allPoints
        photoSceneJob?.cancel()
        photoRenderJob?.cancel()
        photoRenderCache.clear()
        lastPhotoRequestKey = ""
        photoPendingKey = ""
        photoRenderedKey = ""
        photoStats = HeatViewportStats()
        photoFeatureCount = 0
        photoEffectiveAggM = 0.0
        photoSceneReady = false
        mapController.setPhotoHeatJson(GeoJsonBuilder.EMPTY)
        val token = ++photoSceneToken
        photoSceneBuildKey = sceneKey
        photoSceneJob = scope.launch {
            val t0 = SystemClock.elapsedRealtime()
            val built = withContext(Dispatchers.Default) {
                PhotoHeatScene.build(snapshot, year, zone, HeatProfile.DEFAULT, window)
            }
            if (token != photoSceneToken || selection != timeSelection || version != dataVersion) return@launch
            photoSceneBuildKey = null
            photoScene = built
            photoSceneKey = sceneKey
            photoSceneBuildCount++
            AppLog.i(
                "PhotoHeat",
                "scene raw=${built.rawCount} filter=${selection.cacheToken()} dataVersion=$version " +
                    "buildMs=${SystemClock.elapsedRealtime() - t0}"
            )
            if (heatMode == HeatMode.PHOTO) {
                photoSceneReady = true
                requestPhotoRender(mapController.currentZoom(), mapController.currentViewport() ?: currentViewport)
            } else {
                prewarmPhotoRender(built, selection, version)
            }
        }
    }

    private fun prewarmPhotoRender(scene: PhotoHeatScene, selection: TimeSelection, version: Long) {
        val zoom = mapController.currentZoom()
        val bounds = mapController.currentViewport() ?: currentViewport
        val band = HeatBand.forZoom(zoom)
        val bucket = HeatViewport.quantize(bounds, band, HeatProfile.DEFAULT.viewportPadRatio)
        val key = HeatCacheKey.photo(selection.cacheToken(), version, band, bucket)
        if (synchronized(photoRenderCache) { photoRenderCache.containsKey(key) }) return
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                scene.renderForViewport(band, bounds, key)
            }
            if (selection != timeSelection || version != dataVersion) return@launch
            synchronized(photoRenderCache) { photoRenderCache[key] = result }
        }
    }

    private fun schedulePhotoRender(zoom: Double, bounds: GeoBounds?) {
        if (heatMode != HeatMode.PHOTO) return
        photoDebounceJob?.cancel()
        photoDebounceJob = scope.launch {
            delay(120)
            if (heatMode != HeatMode.PHOTO) return@launch
            requestPhotoRender(zoom, bounds)
        }
    }

    private fun requestPhotoRender(zoom: Double, bounds: GeoBounds?) {
        val scene = photoScene ?: return
        if (heatMode != HeatMode.PHOTO) return
        photoSceneReady = true
        val selection = timeSelection
        val version = dataVersion
        val band = HeatBand.forZoom(zoom)
        val bucket = HeatViewport.quantize(bounds, band, HeatProfile.DEFAULT.viewportPadRatio)
        photoLatestBounds = bounds
        val key = HeatCacheKey.photo(selection.cacheToken(), version, band, bucket)
        if (key == lastPhotoRequestKey && (key == photoRenderedKey || key == photoPendingKey)) {
            // 同一量化桶内平移/缩放不重算 GeoJSON，但统计面板必须跟随精确视口更新
            if (key == photoRenderedKey) photoStats = scene.viewportStats(bounds)
            return
        }
        lastPhotoRequestKey = key
        photoPendingKey = key
        photoDebounceJob?.cancel()
        photoDebounceJob = null
        photoRenderJob?.cancel()
        val token = ++photoRenderToken
        val cached = synchronized(photoRenderCache) { photoRenderCache[key] }
        if (cached != null) {
            photoPendingKey = ""
            applyPhotoRender(cached, token, cached = true)
            return
        }
        photoViewportComputeCount++
        photoRenderJob = scope.launch {
            val result = withContext(Dispatchers.Default) {
                scene.renderForViewport(band, bounds, key)
            }
            if (token != photoRenderToken || scene !== photoScene || heatMode != HeatMode.PHOTO ||
                selection != timeSelection || dataVersion != version
            ) return@launch
            synchronized(photoRenderCache) { photoRenderCache[key] = result }
            if (photoPendingKey == key) photoPendingKey = ""
            applyPhotoRender(result, token, cached = false)
        }
    }

    private fun applyPhotoRender(result: PhotoHeatViewportResult, token: Int, cached: Boolean) {
        if (token != photoRenderToken || heatMode != HeatMode.PHOTO) return
        photoRenderedKey = result.cacheKey
        lastPhotoRequestKey = result.cacheKey
        // 缓存结果按量化视口生成，统计按当前精确视口重新计算，避免同桶复用旧数字
        photoStats = photoScene?.viewportStats(photoLatestBounds) ?: result.stats
        photoFeatureCount = result.featureCount
        photoEffectiveAggM = result.effectiveAggM
        mapController.setPhotoHeatJson(result.json)
        AppLog.i(
            "PhotoHeat",
            "render band=${result.band.key} effAggM=${result.effectiveAggM} clusters=${result.clusterTotal} " +
                "emitted=${result.featureCount} raw=${result.stats.rawCount} bytes=${result.json.length} cached=$cached"
        )
    }

    private fun clearGpsState(clearSource: Boolean) {
        gpsSceneJob?.cancel()
        gpsSceneJob = null
        gpsSceneToken++
        gpsSceneBuildKey = null
        gpsRenderJob?.cancel()
        gpsRenderJob = null
        gpsRenderToken++
        gpsDebounceJob?.cancel()
        gpsDebounceJob = null
        gpsScene = null
        gpsSceneKey = ""
        gpsRenderCache.clear()
        lastGpsRequestKey = ""
        gpsPendingKey = ""
        gpsLatestBounds = null
        gpsStats = HeatViewportStats()
        gpsFeatureCount = 0
        gpsEffectiveAggM = 0.0
        gpsSceneReady = false
        gpsRenderedKey = ""
        gpsDiagnostics = GpsHeatDiagnostics()
        lastGpsLiveLevel = -1
        if (clearSource) mapController.setGpsHeatJson(GeoJsonBuilder.EMPTY)
    }

    /** 切走图层时仅释放可见状态与渲染任务；保留场景和视口缓存，返回时可快速恢复。 */
    private fun suspendGpsState() {
        gpsRenderJob?.cancel()
        gpsRenderJob = null
        gpsRenderToken++
        gpsDebounceJob?.cancel()
        gpsDebounceJob = null
        lastGpsRequestKey = ""
        gpsPendingKey = ""
        gpsLatestBounds = null
        gpsStats = HeatViewportStats()
        gpsFeatureCount = 0
        gpsEffectiveAggM = 0.0
        gpsSceneReady = false
        gpsRenderedKey = ""
        gpsDiagnostics = GpsHeatDiagnostics()
        lastGpsLiveLevel = -1
        mapController.setGpsHeatVisible(false)
    }

    private fun ensureGpsSceneAndRender() {
        if (initialLoading) return
        val selection = timeSelection
        val zone = ZoneId.systemDefault()
        val year = (selection as? TimeSelection.Year)?.year
        val window = selection.window(zone)
        val version = dataVersion
        val sceneKey = "$version|${selection.cacheToken()}"
        val existing = gpsScene
        if (existing != null && gpsSceneKey == sceneKey) {
            if (heatMode != HeatMode.GPS) return
            gpsDiagnostics = existing.diagnostics
            gpsSceneReady = true
            requestGpsRender(mapController.currentZoom(), mapController.currentViewport() ?: currentViewport)
            return
        }
        if (gpsSceneJob?.isActive == true && gpsSceneBuildKey == sceneKey) return
        val snapshot = allPoints
        gpsSceneJob?.cancel()
        gpsRenderJob?.cancel()
        gpsRenderCache.clear()
        lastGpsRequestKey = ""
        gpsPendingKey = ""
        gpsRenderedKey = ""
        gpsStats = HeatViewportStats()
        gpsFeatureCount = 0
        gpsEffectiveAggM = 0.0
        gpsSceneReady = false
        gpsDiagnostics = GpsHeatDiagnostics()
        mapController.setGpsHeatJson(GeoJsonBuilder.EMPTY)
        val token = ++gpsSceneToken
        gpsSceneBuildKey = sceneKey
        gpsSceneJob = scope.launch {
            val t0 = SystemClock.elapsedRealtime()
            val built = withContext(Dispatchers.Default) {
                GpsActivityHeatScene.build(snapshot, year, zone, HeatProfile.DEFAULT, window)
            }
            if (token != gpsSceneToken || selection != timeSelection || version != dataVersion) return@launch
            gpsSceneBuildKey = null
            gpsScene = built
            gpsSceneKey = sceneKey
            gpsSceneBuildCount++
            gpsDiagnostics = built.diagnostics
            val d = built.diagnostics
            AppLog.i(
                "GpsHeat",
                "scene valid=${built.validRecordCount} filter=${selection.cacheToken()} dataVersion=$version " +
                    "tracks=${d.inputTrackCount} knownAcc=${d.knownAccuracyCount} unknown0=${d.unknownAccuracyZeroCount} " +
                    "unknownNull=${d.unknownAccuracyNullCount} accExcluded=${d.accuracyExcludedCount} " +
                    "invalidCoord=${d.invalidCoordinateCount} untimed=${d.untimedCount} yearExcluded=${d.yearExcludedCount} " +
                    "dupExact=${d.duplicateExactCount} dupTime=${d.duplicateTimeCount} jump=${d.jumpExcludedCount} " +
                    "segments=${d.segmentCount} stays=${d.stayCount} stayClusters=${d.stayClusterCount} " +
                    "isolated=${d.isolatedPointCount} links=${d.movementLinkCount} wRef=${built.wRef} " +
                    "buildMs=${SystemClock.elapsedRealtime() - t0}"
            )
            if (heatMode == HeatMode.GPS) {
                gpsSceneReady = true
                requestGpsRender(mapController.currentZoom(), mapController.currentViewport() ?: currentViewport)
            } else {
                prewarmGpsRender(built, selection, version)
            }
        }
    }

    private fun prewarmGpsRender(scene: GpsActivityHeatScene, selection: TimeSelection, version: Long) {
        val zoom = mapController.currentZoom()
        val bounds = mapController.currentViewport() ?: currentViewport
        val band = HeatBand.forZoom(zoom)
        val bucket = HeatViewport.quantize(bounds, band, HeatProfile.DEFAULT.viewportPadRatio)
        val zoomKey = String.format(java.util.Locale.US, "%.1f", zoom)
        val renderZoom = zoomKey.toDoubleOrNull() ?: zoom
        val key = HeatCacheKey.gps(selection.cacheToken(), version, band, bucket, zoomKey)
        if (synchronized(gpsRenderCache) { gpsRenderCache.containsKey(key) }) return
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                scene.renderForViewport(band, bounds, key, renderZoom)
            }
            if (selection != timeSelection || version != dataVersion) return@launch
            synchronized(gpsRenderCache) { gpsRenderCache[key] = result }
        }
    }

    private fun scheduleGpsRender(zoom: Double, bounds: GeoBounds?) {
        if (heatMode != HeatMode.GPS) return
        gpsDebounceJob?.cancel()
        gpsDebounceJob = scope.launch {
            delay(120)
            if (heatMode != HeatMode.GPS) return@launch
            requestGpsRender(zoom, bounds)
        }
    }

    private fun requestGpsRender(zoom: Double, bounds: GeoBounds?) {
        val scene = gpsScene ?: return
        if (heatMode != HeatMode.GPS) return
        gpsDiagnostics = scene.diagnostics
        gpsSceneReady = true
        val selection = timeSelection
        val version = dataVersion
        val band = HeatBand.forZoom(zoom)
        val bucket = HeatViewport.quantize(bounds, band, HeatProfile.DEFAULT.viewportPadRatio)
        gpsLatestBounds = bounds
        val zoomKey = String.format(java.util.Locale.US, "%.1f", zoom)
        val renderZoom = zoomKey.toDoubleOrNull() ?: zoom
        val key = HeatCacheKey.gps(selection.cacheToken(), version, band, bucket, zoomKey)
        if (key == lastGpsRequestKey && (key == gpsRenderedKey || key == gpsPendingKey)) {
            if (key == gpsRenderedKey) gpsStats = scene.viewportStats(bounds)
            return
        }
        lastGpsRequestKey = key
        gpsPendingKey = key
        gpsDebounceJob?.cancel()
        gpsDebounceJob = null
        gpsRenderJob?.cancel()
        val token = ++gpsRenderToken
        val cached = synchronized(gpsRenderCache) { gpsRenderCache[key] }
        if (cached != null) {
            gpsPendingKey = ""
            applyGpsRender(cached, token, cached = true)
            return
        }
        gpsViewportComputeCount++
        gpsRenderJob = scope.launch {
            val result = withContext(Dispatchers.Default) {
                scene.renderForViewport(band, bounds, key, renderZoom)
            }
            if (token != gpsRenderToken || scene !== gpsScene || heatMode != HeatMode.GPS ||
                selection != timeSelection || dataVersion != version
            ) return@launch
            synchronized(gpsRenderCache) { gpsRenderCache[key] = result }
            if (gpsPendingKey == key) gpsPendingKey = ""
            applyGpsRender(result, token, cached = false)
        }
    }

    fun photoRenderCacheSizeForTest(): Int = synchronized(photoRenderCache) { photoRenderCache.size }
    fun gpsRenderCacheSizeForTest(): Int = synchronized(gpsRenderCache) { gpsRenderCache.size }
    fun isPhotoRenderPendingForTest(): Boolean = photoPendingKey.isNotEmpty()
    fun isGpsRenderPendingForTest(): Boolean = gpsPendingKey.isNotEmpty()
    fun photoStatsAtBoundsForTest(bounds: GeoBounds?): HeatViewportStats =
        photoScene?.viewportStats(bounds) ?: HeatViewportStats()
    fun gpsStatsAtBoundsForTest(bounds: GeoBounds?): HeatViewportStats =
        gpsScene?.viewportStats(bounds) ?: HeatViewportStats()

    private fun applyGpsRender(result: GpsHeatViewportResult, token: Int, cached: Boolean) {
        if (token != gpsRenderToken || heatMode != HeatMode.GPS) return
        gpsRenderedKey = result.cacheKey
        lastGpsRequestKey = result.cacheKey
        gpsStats = gpsScene?.viewportStats(gpsLatestBounds) ?: result.stats
        gpsFeatureCount = result.featureCount
        gpsEffectiveAggM = result.effectiveAggM
        mapController.setGpsHeatJson(result.json)
        AppLog.i(
            "GpsHeat",
            "render band=${result.band.key} effAggM=${result.effectiveAggM} " +
                "beforeBudget=${result.contributionCountBeforeBudget} contributions=${result.contributionTotal} " +
                "emitted=${result.featureCount} valid=${result.stats.rawCount} bytes=${result.json.length} cached=$cached"
        )
    }

    /* ------------------------------- 回放 ------------------------------- */

    fun togglePlayback() {
        if (playbackActive) stopPlayback() else startPlayback()
    }

    private fun startPlayback() {
        val runs = PlaybackPath.build(visiblePoints)
        if (runs.isEmpty()) {
            showMessage("没有可回放的连续轨迹")
            return
        }
        val runPoints = runs.sumOf { it.points.size }
        val totalMs = runs.sumOf { it.durationMs + RUN_GAP_MS }
        AppLog.i("Playback", "连续轨迹回放开始 runs=${runs.size} points=$runPoints duration=${totalMs}ms")
        playbackActive = true
        playbackJob?.cancel()
        playbackJob = scope.launch {
            var lastFollowAt = SystemClock.uptimeMillis()
            var firstPointShown = false
            for (run in runs) {
                if (!isActive || !playbackActive) break
                val start = run.points.first()
                mapController.setPlayback(start)
                if (!firstPointShown) {
                    // 仅在回放开始时定位一次；之后仅在标记接近视野边缘时平滑跟随，避免镜头频繁抽动
                    mapController.followPlayback(start.lat, start.lng, instant = true)
                    lastFollowAt = SystemClock.uptimeMillis()
                    firstPointShown = true
                }
                playbackText = formatDateTime(start.time)
                val duration = run.durationMs.coerceAtLeast(1L)
                val startedAt = SystemClock.uptimeMillis()
                while (isActive && playbackActive) {
                    val elapsed = SystemClock.uptimeMillis() - startedAt
                    val f = (elapsed.toDouble() / duration).coerceIn(0.0, 1.0)
                    val p = run.sample(f)
                    mapController.setPlayback(p)
                    playbackText = formatDateTime(p.time)
                    val now = SystemClock.uptimeMillis()
                    if (now - lastFollowAt >= FOLLOW_COOLDOWN_MS &&
                        mapController.playbackNeedsFollow(p.lat, p.lng)
                    ) {
                        mapController.followPlayback(p.lat, p.lng, instant = false)
                        lastFollowAt = now
                    }
                    if (f >= 1.0) break
                    delay(PLAYBACK_TICK_MS)
                }
                if (!isActive || !playbackActive) break
                val end = run.points.last()
                mapController.setPlayback(end)
                playbackText = formatDateTime(end.time)
                delay(RUN_GAP_MS)
            }
            if (isActive && playbackActive) {
                playbackActive = false
                playbackText = "回放结束"
                delay(1600)
                if (!playbackActive && playbackText == "回放结束") {
                    playbackText = null
                    mapController.setPlayback(null)
                }
            }
        }
    }

    fun stopPlayback() {
        playbackJob?.cancel()
        playbackJob = null
        if (playbackActive) {
            playbackActive = false
            mapController.setPlayback(null)
            playbackText = null
        }
    }

    fun focusPlace(lat: Double, lng: Double, zoom: Double = 13.0) {
        mapController.focus(lat, lng, zoom)
    }

    /** 点击时间轴事件：停留定位到地点，行程高亮并适配路线范围，选中状态与地图保持一致。 */
    fun selectTimelineEvent(event: TimelineEvent?) {
        if (event == null) {
            selectedTimelineEventId = null
            mapController.setTimelineHighlight(null)
            return
        }
        selectedTimelineEventId = event.id
        when (event) {
            is StayEvent -> {
                mapController.setTimelineHighlight(GeoJsonBuilder.timelineStayJson(event.lat, event.lng, TripPalette.placeHexFor(event.placeNumber)))
                mapController.focus(event.lat, event.lng, 15.0)
            }
            is TripEvent -> {
                mapController.setTimelineHighlight(
                    GeoJsonBuilder.timelineTripJson(event.route, TripPalette.hexFor(event.tripNumber), event.gaps)
                )
                mapController.fitPoints(event.route)
            }
            is GapEvent -> {
                mapController.setTimelineHighlight(null)
            }
        }
    }

    fun dismissMessage() {
        message = null
    }

    companion object {

        /** 打开/回到应用时的自动记录决策：用户主动 STOP 后保持停止，恢复已有会话，否则首次自动开始。 */
        internal fun resolveGpsOpenAction(
            serviceLive: Boolean,
            userStopped: Boolean,
            desired: Boolean,
            hasSession: Boolean
        ): String? = GpsTrackerFeature.resolveOpenAction(serviceLive, userStopped, desired, hasSession)

        private fun sceneCacheHash(rule: LineRule, zones: List<com.timelinevoyager.app.domain.SpeedZone>): Int =
            (rule.toJsonString() + "|" + com.timelinevoyager.app.domain.SamplingZones.toJson(zones)).hashCode()

        private const val PLAYBACK_TICK_MS = 40L
        private const val RUN_GAP_MS = 60L
        private const val FOLLOW_COOLDOWN_MS = 950L
        private const val LOCATE_FRESH_CACHE_MS = 120_000L
        private const val LOCATE_FOCUS_ZOOM = 15.0
        private const val LOCATE_SLOW_HINT_MS = 8_000L
        private const val LOCATE_REQUEST_TIMEOUT_MS = 30_000L
        private val dtFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)
        fun formatDateTime(time: Long?): String {
            if (time == null) return ""
            return Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(dtFmt)
        }
    }
}
