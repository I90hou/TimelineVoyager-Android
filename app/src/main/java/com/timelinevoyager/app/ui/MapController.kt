// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import com.timelinevoyager.app.domain.GeoBounds
import com.timelinevoyager.app.diagnostics.AppLog
import com.timelinevoyager.app.domain.GeoJsonBuilder
import com.timelinevoyager.app.domain.boundsOf
import com.timelinevoyager.app.data.TrackPoint
import kotlin.math.abs

/** 原生 MapLibre 地图控制器：暗色 OpenMapTiles 样式 + 轨迹/离散点/热力/回放图层。 */
class MapController(private val context: Context) {

    private var mapView: MapView? = null
    private var map: MapLibreMap? = null
    private var style: Style? = null
    private var styleUrl: String = STYLE_DARK
    private var brightStyle = false
    private var cameraInitialized = false
    private var pendingBounds: GeoBounds? = null
    private var pendingBoundsMinZoom: Double? = null
    private var pendingBoundsMaxZoom: Double? = null
    private var pendingFocus: Triple<Double, Double, Double>? = null
    /** 底部面板当前覆盖高度（像素），用于取景和定位时避开时间轴等底部内容。 */
    private var bottomOverlayPx: Int = 0
    var onBearingChanged: ((Float) -> Unit)? = null
    var onCameraSettled: ((Double, GeoBounds?) -> Unit)? = null
    var onUserZoomChanged: ((Double) -> Unit)? = null
    var onAdminSelected: ((String?) -> Unit)? = null
    var onGeofenceMapClick: ((Double, Double) -> Boolean)? = null
    var onMapTapped: (() -> Unit)? = null
    private var userCameraGestureActive = false
    private var lastGestureZoom = Double.NaN
    private var maxZoomPreference = 18.0

    private var tracksJson: String = GeoJsonBuilder.EMPTY
    private var dotsJson: String = GeoJsonBuilder.EMPTY
    private var cachedHeatJson: String = GeoJsonBuilder.EMPTY
    private var heatSourceShown: Boolean = false
    private var cachedPhotoHeatJson: String = GeoJsonBuilder.EMPTY
    private var photoHeatVisible: Boolean = false
    private var photoSourceShown: Boolean = false
    var lastPhotoHeatPlacement: String = ""
        private set
    private var cachedGpsHeatJson: String = GeoJsonBuilder.EMPTY
    private var gpsHeatVisible: Boolean = false
    private var gpsSourceShown: Boolean = false
    var lastGpsHeatPlacement: String = ""
        private set
    private var playbackJson: String = GeoJsonBuilder.EMPTY
    private var timelineHighlightJson: String = GeoJsonBuilder.EMPTY
    private var timelineTripsJson: String = GeoJsonBuilder.EMPTY
    private var heatVisible: Boolean = false
    private var adminCountyJson: String = EMPTY_ADMIN
    private var adminProvinceJson: String = EMPTY_ADMIN
    private var adminSelectionJson: String = EMPTY_ADMIN
    private var adminVisible: Boolean = false
    private var adminSelectionShown: Boolean = false
    private var geofencesJson: String = EMPTY_ADMIN
    private var currentLocationJson: String = GeoJsonBuilder.EMPTY
    private var currentLocationStale: Boolean = false
    private var adminCountyLoaded: Boolean = false
    // 地图样式与首屏轨迹都就绪前不切换热力图层显隐，规避 MapLibre 原生渲染并发崩溃
    private var heatGateReady: Boolean = false
    private var styleGate = false
    private var sceneGate = false
    private var styleLoadGeneration = 0
    private var heatGateToken = 0
    // 首屏样式+轨迹就绪后的 1400ms 保护门只执行一次；之后主题切换在新样式就绪时立即恢复缓存热力，避免 1.4s 空白。
    private var initialHeatGatePassed = false
    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        const val STYLE_DARK = "asset://styles/dark/style.json"
        const val STYLE_BRIGHT = "asset://styles/bright/style.json"

        private const val SRC_TRACKS = "tv-tracks-src"
        private const val SRC_DOTS = "tv-dots-src"
        private const val SRC_HEAT = "tv-heat-src"
        private const val SRC_PLAYBACK = "tv-playback-src"
        private const val SRC_TIMELINE_HIGHLIGHT = "tv-timeline-highlight-src"
        private const val SRC_TIMELINE_TRIPS = "tv-timeline-trips-src"
        private const val LAYER_TIMELINE_TRIPS_CASING = "tv-timeline-trips-casing"
        private const val LAYER_TIMELINE_TRIPS_LINE = "tv-timeline-trips-line"
        private const val LAYER_TIMELINE_TRIPS_GAP = "tv-timeline-trips-gap"
        private const val LAYER_TIMELINE_LINE_CASING = "tv-timeline-highlight-casing"
        private const val LAYER_TIMELINE_LINE = "tv-timeline-highlight-line"
        private const val LAYER_TIMELINE_GAP_CASING = "tv-timeline-highlight-gap-casing"
        private const val LAYER_TIMELINE_GAP = "tv-timeline-highlight-gap"
        private const val LAYER_TIMELINE_POINT = "tv-timeline-highlight-point"
        private const val SRC_GEOFENCES = "tv-geofences-src"
        private const val SRC_CURRENT_LOCATION = "tv-current-location-src"
        private const val LAYER_HEAT = "tv-heat-layer"
        private const val LAYER_HEAT_LINE = "tv-heat-line"
        private const val LAYER_TRACKS_CASING = "tv-tracks-casing-layer"
        private const val LAYER_TRACKS = "tv-tracks-layer"
        private const val LAYER_DOTS = "tv-dots-layer"
        private const val LAYER_DISCRETE = "tv-discrete-layer"
        private const val LAYER_PLAYBACK = "tv-playback-layer"
        private const val LAYER_GEOFENCES_FILL = "tv-geofences-fill-layer"
        private const val LAYER_GEOFENCES_LINE = "tv-geofences-line-layer"
        private const val LAYER_CURRENT_LOCATION = "tv-current-location-layer"

        private const val SRC_ADMIN_COUNTIES = "tv-admin-counties-src"
        private const val SRC_ADMIN_PROVINCES = "tv-admin-provinces-src"
        private const val SRC_ADMIN_SELECTED = "tv-admin-selected-src"
        private const val LAYER_ADMIN_FILL = "tv-admin-fill-layer"
        private const val LAYER_ADMIN_COUNTY_LINE = "tv-admin-county-line-layer"
        private const val LAYER_ADMIN_PROVINCE_LINE = "tv-admin-province-line-layer"
        private const val LAYER_ADMIN_SELECTED_FILL = "tv-admin-selected-fill-layer"
        private const val LAYER_ADMIN_SELECTED_LINE = "tv-admin-selected-line-layer"
        private const val EMPTY_ADMIN = "{\"type\":\"FeatureCollection\",\"features\":[]}"
    }

    fun attach(view: MapView) {
        mapView = view
        view.getMapAsync { m ->
            map = m
            m.addOnCameraMoveStartedListener { reason ->
                // 只在用户手势缩放时显示右侧缩放比例尺；程序动画/定位回调不触发。
                userCameraGestureActive = reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE
                lastGestureZoom = m.cameraPosition?.zoom ?: Double.NaN
            }
            m.addOnCameraMoveListener {
                val position = m.cameraPosition
                onBearingChanged?.invoke(((position?.bearing ?: 0.0)).toFloat())
                if (userCameraGestureActive) {
                    val zoom = position?.zoom ?: return@addOnCameraMoveListener
                    if (lastGestureZoom.isFinite() && abs(zoom - lastGestureZoom) >= 0.01) {
                        lastGestureZoom = zoom
                        onUserZoomChanged?.invoke(zoom)
                    }
                }
            }
            m.addOnCameraIdleListener {
                userCameraGestureActive = false
                lastGestureZoom = Double.NaN
                (m.cameraPosition?.zoom)?.let { z -> onCameraSettled?.invoke(z, viewportOf(m)) }
            }
            m.addOnMapClickListener { latLng ->
                if (onGeofenceMapClick?.invoke(latLng.latitude, latLng.longitude) == true) return@addOnMapClickListener true
                onMapTapped?.invoke()
                if (!adminVisible) return@addOnMapClickListener false
                val projection = m.projection ?: return@addOnMapClickListener false
                val screen = projection.toScreenLocation(latLng)
                val features = runCatching {
                    m.queryRenderedFeatures(PointF(screen.x, screen.y), LAYER_ADMIN_FILL)
                }.getOrNull().orEmpty()
                val code = features.firstOrNull()?.let { f ->
                    runCatching { f.getStringProperty("c") }.getOrNull()
                }
                onAdminSelected?.invoke(code)
                true
            }
            m.uiSettings.setAttributionEnabled(false)
            m.uiSettings.setLogoEnabled(false)
            m.uiSettings.setCompassEnabled(false)
            m.setMinZoomPreference(1.0)
            m.setMaxZoomPreference(maxZoomPreference)
            m.setCameraPosition(
                CameraPosition.Builder()
                    .target(LatLng(34.5, 108.0))
                    .zoom(3.2)
                    .build()
            )
            loadStyle(styleUrl)
        }
    }

    fun loadStyle(url: String) {
        styleUrl = url
        brightStyle = url.contains("/bright/")
        val generation = ++styleLoadGeneration
        val m = map ?: return
        m.setMaxZoomPreference(maxZoomPreference)
        style = null
        styleGate = false
        heatGateReady = false
        heatGateToken++
        heatSourceShown = false
        photoSourceShown = false
        gpsSourceShown = false
        val builder = try {
            if (url.startsWith("asset://")) {
                val json = context.assets.open(url.removePrefix("asset://")).bufferedReader().use { it.readText() }
                Style.Builder().fromJson(json)
            } else {
                Style.Builder().fromUri(url)
            }
        } catch (t: Throwable) {
            AppLog.e("MapStyle", "加载地图样式失败: $url", t)
            return
        }
        m.setStyle(builder) { loaded ->
            // 快速连续切换主题时，旧样式的异步回调可能晚于新样式到达；只接受最新一次 loadStyle。
            if (generation != styleLoadGeneration) return@setStyle
            style = loaded
            setupLayers(loaded)
            pushAllSources()
            applyBaseVisibility(loaded)
            if (!cameraInitialized) {
                val focus = pendingFocus
                if (focus != null) {
                    focusInternal(focus.first, focus.second, focus.third)
                } else {
                    pendingBounds?.let { bounds ->
                        val minZoom = pendingBoundsMinZoom
                        val maxZoom = pendingBoundsMaxZoom
                        if (minZoom != null && maxZoom != null) {
                            fitBoundsClampedInternal(bounds, minZoom, maxZoom)
                        } else {
                            fitBoundsInternal(bounds)
                        }
                    }
                }
            }
            styleGate = true
            if (sceneGate && initialHeatGatePassed) {
                heatGateReady = true
                applyHeatVisibility()
            } else {
                scheduleHeatGate(loaded, 1400L)
            }
        }
    }

    /** 首屏轨迹和相机拟合完成后由 TvAppState 调用，避免加载中切热力触发原生渲染崩溃。 */
    fun onInitialSceneReady() {
        sceneGate = true
        style?.let { scheduleHeatGate(it, 1400L) }
    }

    private fun scheduleHeatGate(st: Style, delayMs: Long) {
        if (!styleGate || !sceneGate) return
        val token = ++heatGateToken
        mainHandler.postDelayed({
            if (token == heatGateToken && style === st) {
                initialHeatGatePassed = true
                heatGateReady = true
                applyHeatVisibility()
            }
        }, delayMs)
    }

    private fun setupLayers(st: Style) {
        st.addSource(GeoJsonSource(SRC_ADMIN_PROVINCES, adminProvinceJson, adminSourceOptions()))
        st.addSource(GeoJsonSource(SRC_ADMIN_COUNTIES, if (adminVisible) adminCountyJson else EMPTY_ADMIN, adminSourceOptions()))
        st.addSource(GeoJsonSource(SRC_ADMIN_SELECTED, if (adminSelectionShown) adminSelectionJson else EMPTY_ADMIN, adminSourceOptions()))
        adminCountyLoaded = adminVisible
        st.addSource(GeoJsonSource(SRC_TRACKS, tracksJson))
        st.addSource(GeoJsonSource(SRC_DOTS, dotsJson))
        st.addSource(GeoJsonSource(
            SRC_HEAT, GeoJsonBuilder.EMPTY,
            // H3 高分辨率网格在高缩放下非常小，降低简化容差避免被 GeoJSON 瓦片简化丢弃
            GeoJsonOptions().withTolerance(0.05f).withBuffer(64).withMaxZoom(20)
        ))
        st.addSource(GeoJsonSource(
            PHOTO_HEAT_SOURCE_ID, GeoJsonBuilder.EMPTY,
            GeoJsonOptions().withTolerance(0.05f).withBuffer(64).withMaxZoom(20)
        ))
        st.addSource(GeoJsonSource(
            GPS_HEAT_SOURCE_ID, GeoJsonBuilder.EMPTY,
            GeoJsonOptions().withTolerance(0.05f).withBuffer(64).withMaxZoom(20)
        ))
        st.addSource(GeoJsonSource(SRC_PLAYBACK, playbackJson))
        st.addSource(GeoJsonSource(SRC_TIMELINE_HIGHLIGHT, timelineHighlightJson))
        st.addSource(GeoJsonSource(SRC_TIMELINE_TRIPS, timelineTripsJson))
        st.addSource(GeoJsonSource(SRC_GEOFENCES, geofencesJson))
        st.addSource(GeoJsonSource(SRC_CURRENT_LOCATION, currentLocationJson))

        // 行政区点亮：沿用暗色/亮色底图配色，不采用高饱和彩虹色；已到访按强度分层，未到访低对比度。
        st.addLayer(
            FillLayer(LAYER_ADMIN_FILL, SRC_ADMIN_COUNTIES).withProperties(
                PropertyFactory.fillColor(adminFillColor(brightStyle)),
                PropertyFactory.fillOpacity(1.0f),
                PropertyFactory.fillOutlineColor(Color.TRANSPARENT)
            )
        )
        st.addLayer(
            LineLayer(LAYER_ADMIN_COUNTY_LINE, SRC_ADMIN_COUNTIES).withProperties(
                PropertyFactory.lineColor(if (brightStyle) Color.rgb(47, 93, 140) else Color.rgb(168, 199, 250)),
                PropertyFactory.lineOpacity(Expression.interpolate(
                    Expression.linear(), Expression.zoom(),
                    Expression.stop(3.0, 0.20),
                    Expression.stop(6.0, 0.34),
                    Expression.stop(9.0, 0.46),
                    Expression.stop(14.0, 0.58)
                )),
                PropertyFactory.lineWidth(Expression.interpolate(
                    Expression.linear(), Expression.zoom(),
                    Expression.stop(3.0, 0.28),
                    Expression.stop(8.0, 0.56),
                    Expression.stop(14.0, 0.86)
                )),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND)
            )
        )
        st.addLayer(
            LineLayer(LAYER_ADMIN_PROVINCE_LINE, SRC_ADMIN_PROVINCES).withProperties(
                PropertyFactory.lineColor(if (brightStyle) Color.rgb(47, 93, 140) else Color.rgb(168, 199, 250)),
                PropertyFactory.lineOpacity(Expression.interpolate(
                    Expression.linear(), Expression.zoom(),
                    Expression.stop(3.0, 0.32),
                    Expression.stop(6.0, 0.48),
                    Expression.stop(10.0, 0.62)
                )),
                PropertyFactory.lineWidth(Expression.interpolate(
                    Expression.linear(), Expression.zoom(),
                    Expression.stop(3.0, 0.72),
                    Expression.stop(8.0, 1.02),
                    Expression.stop(14.0, 1.22)
                )),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND)
            )
        )
        st.addLayer(
            FillLayer(LAYER_ADMIN_SELECTED_FILL, SRC_ADMIN_SELECTED).withProperties(
                PropertyFactory.fillColor(if (brightStyle) Color.argb(64, 47, 93, 140) else Color.argb(70, 168, 199, 250)),
                PropertyFactory.fillOpacity(1.0f),
                PropertyFactory.fillOutlineColor(Color.TRANSPARENT)
            )
        )
        st.addLayer(
            LineLayer(LAYER_ADMIN_SELECTED_LINE, SRC_ADMIN_SELECTED).withProperties(
                PropertyFactory.lineColor(if (brightStyle) Color.parseColor("#2F5F93") else Color.parseColor("#A8C7FA")),
                PropertyFactory.lineWidth(2.1f),
                PropertyFactory.lineOpacity(0.96f),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND)
            )
        )

        st.addLayer(FillLayer(LAYER_GEOFENCES_FILL, SRC_GEOFENCES).withProperties(
            PropertyFactory.fillColor(if (brightStyle) Color.rgb(144, 238, 144) else Color.rgb(168, 230, 168)),
            PropertyFactory.fillOpacity(0.18f),
            PropertyFactory.fillOutlineColor(Color.TRANSPARENT)
        ))
        st.addLayer(LineLayer(LAYER_GEOFENCES_LINE, SRC_GEOFENCES).withProperties(
            PropertyFactory.lineColor(if (brightStyle) Color.rgb(110, 205, 120) else Color.rgb(152, 226, 154)),
            PropertyFactory.lineOpacity(0.95f),
            PropertyFactory.lineWidth(2.0f),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND)
        ))

        // 方案 B：热力图开启时，无时间戳离散点用青蓝描边小圆点精确定位，不做热力
        st.addLayer(
            CircleLayer(LAYER_DISCRETE, SRC_DOTS).withProperties(
                // 高空放大时缩小离散点环，避免密集点环遮住更细的 H3 蜂窝
                PropertyFactory.circleRadius(Expression.interpolate(
                    Expression.linear(), Expression.zoom(),
                    Expression.stop(8.0, 2.2),
                    Expression.stop(11.0, 1.55),
                    Expression.stop(13.5, 1.05)
                )),
                PropertyFactory.circleColor(Color.argb(150, 10, 20, 30)),
                PropertyFactory.circleStrokeWidth(Expression.interpolate(
                    Expression.linear(), Expression.zoom(),
                    Expression.stop(8.0, 1.0),
                    Expression.stop(13.5, 0.8)
                )),
                PropertyFactory.circleStrokeColor(Color.parseColor("#7CD4FD")),
                PropertyFactory.circleStrokeOpacity(1f)
            )
        )
        // H3 六边形聚合热力：每个网格一个 Polygon 聚合要素，属性 p=经过次数、d=停留分钟、v=足迹、w=综合热度
        // 图层在样式加载时固定，运行期只切换数据源，避免 MapLibre 11.13.5 运行期修改图层属性触发原生崩溃
        st.addLayer(
            FillLayer(LAYER_HEAT, SRC_HEAT).withProperties(
                PropertyFactory.fillColor(Expression.interpolate(
                    Expression.linear(), Expression.get("w"),
                    Expression.stop(0.0, Expression.rgba(90, 200, 255, 0.22)),
                    Expression.stop(0.14, Expression.rgba(96, 205, 255, 0.38)),
                    Expression.stop(0.30, Expression.rgba(105, 220, 255, 0.60)),
                    Expression.stop(0.46, Expression.rgba(96, 205, 255, 0.70)),
                    Expression.stop(0.58, Expression.rgba(255, 176, 64, 0.80)),
                    Expression.stop(0.72, Expression.rgba(255, 112, 60, 0.88)),
                    Expression.stop(0.86, Expression.rgba(255, 64, 78, 0.92)),
                    Expression.stop(1.0, Expression.rgba(255, 228, 196, 0.96))
                )),
                PropertyFactory.fillOpacity(0.94f),
                PropertyFactory.fillOutlineColor(Color.TRANSPARENT)
            )
        )
        st.addLayer(
            LineLayer(LAYER_HEAT_LINE, SRC_HEAT).withProperties(
                PropertyFactory.lineColor(Expression.rgba(190, 220, 255, 0.34f)),
                PropertyFactory.lineWidth(Expression.interpolate(
                    Expression.linear(), Expression.zoom(),
                    Expression.stop(3.0, 0.5),
                    Expression.stop(10.0, 0.6),
                    Expression.stop(13.5, 0.9)
                ))
            )
        )
        // 深色描边把彩色轨迹从底图道路（尤其同为暖色的道路）中分离出来
        st.addLayer(
            LineLayer(LAYER_TRACKS_CASING, SRC_TRACKS).withProperties(
                PropertyFactory.lineColor(Color.argb(135, 8, 10, 14)),
                PropertyFactory.lineOpacity(0.9f),
                PropertyFactory.lineWidth(5.0f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            )
        )
        st.addLayer(
            LineLayer(LAYER_TRACKS, SRC_TRACKS).withProperties(
                PropertyFactory.lineColor(Expression.get("color")),
                PropertyFactory.lineOpacity(0.96f),
                PropertyFactory.lineWidth(2.6f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            )
        )
        // 日时间轴所有行程：每条行程按分类色着色，沿用深色描边与底图/基础轨迹分离；缺口段单独灰色虚线
        val notGap = Expression.neq(Expression.get("kind"), Expression.literal("gap"))
        val isGap = Expression.eq(Expression.get("kind"), Expression.literal("gap"))
        st.addLayer(
            LineLayer(LAYER_TIMELINE_TRIPS_CASING, SRC_TIMELINE_TRIPS).withProperties(
                PropertyFactory.lineColor(Color.argb(135, 8, 10, 14)),
                PropertyFactory.lineOpacity(0.62f),
                PropertyFactory.lineWidth(5.2f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            ).withFilter(notGap)
        )
        st.addLayer(
            LineLayer(LAYER_TIMELINE_TRIPS_LINE, SRC_TIMELINE_TRIPS).withProperties(
                PropertyFactory.lineColor(Expression.get("color")),
                PropertyFactory.lineOpacity(0.88f),
                PropertyFactory.lineWidth(3.1f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            ).withFilter(notGap)
        )
        st.addLayer(
            LineLayer(LAYER_TIMELINE_TRIPS_GAP, SRC_TIMELINE_TRIPS).withProperties(
                PropertyFactory.lineColor(Expression.get("color")),
                PropertyFactory.lineOpacity(0.88f),
                PropertyFactory.lineWidth(2.4f),
                PropertyFactory.lineDasharray(arrayOf(2.0f, 2.0f)),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            ).withFilter(isGap)
        )
        // 时间轴选中的行程/停留高亮：颜色与对应行程分类色一致，不再使用实心大圆点
        st.addLayer(
            LineLayer(LAYER_TIMELINE_LINE_CASING, SRC_TIMELINE_HIGHLIGHT).withProperties(
                PropertyFactory.lineColor(Color.argb(150, 8, 10, 14)),
                PropertyFactory.lineOpacity(0.72f),
                PropertyFactory.lineWidth(7.0f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            ).withFilter(Expression.eq(Expression.get("kind"), Expression.literal("line")))
        )
        st.addLayer(
            LineLayer(LAYER_TIMELINE_LINE, SRC_TIMELINE_HIGHLIGHT).withProperties(
                PropertyFactory.lineColor(Expression.get("color")),
                PropertyFactory.lineOpacity(0.98f),
                PropertyFactory.lineWidth(4.6f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            ).withFilter(Expression.eq(Expression.get("kind"), Expression.literal("line")))
        )
        st.addLayer(
            LineLayer(LAYER_TIMELINE_GAP_CASING, SRC_TIMELINE_HIGHLIGHT).withProperties(
                PropertyFactory.lineColor(Color.argb(130, 8, 10, 14)),
                PropertyFactory.lineOpacity(0.60f),
                PropertyFactory.lineWidth(5.4f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            ).withFilter(isGap)
        )
        st.addLayer(
            LineLayer(LAYER_TIMELINE_GAP, SRC_TIMELINE_HIGHLIGHT).withProperties(
                PropertyFactory.lineColor(Expression.get("color")),
                PropertyFactory.lineOpacity(0.92f),
                PropertyFactory.lineWidth(3.2f),
                PropertyFactory.lineDasharray(arrayOf(2.0f, 2.0f)),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            ).withFilter(isGap)
        )
        st.addLayer(
            CircleLayer(LAYER_DOTS, SRC_DOTS).withProperties(
                PropertyFactory.circleRadius(3.2f),
                PropertyFactory.circleColor(Color.parseColor("#FFB020")),
                PropertyFactory.circleStrokeWidth(0.9f),
                PropertyFactory.circleStrokeColor(Color.parseColor("#141518")),
                PropertyFactory.circleStrokeOpacity(0.9f)
            )
        )
        // 圆点仅渲染 kind=point 的停留点/行程起终点，半透明且颜色跟随对应行程分类色；
        // 路线顶点 kind=line 被过滤，不再被 CircleLayer 画成大圆点。
        st.addLayer(
            CircleLayer(LAYER_TIMELINE_POINT, SRC_TIMELINE_HIGHLIGHT).withProperties(
                PropertyFactory.circleRadius(5.0f),
                PropertyFactory.circleColor(Expression.get("color")),
                PropertyFactory.circleOpacity(0.55f),
                PropertyFactory.circleStrokeWidth(1.0f),
                PropertyFactory.circleStrokeColor(Expression.get("color")),
                PropertyFactory.circleStrokeOpacity(0.45f)
            ).withFilter(Expression.eq(Expression.get("kind"), Expression.literal("point")))
        )
        st.addLayer(
            CircleLayer(LAYER_PLAYBACK, SRC_PLAYBACK).withProperties(
                PropertyFactory.circleRadius(7.5f),
                PropertyFactory.circleColor(Color.WHITE),
                PropertyFactory.circleStrokeWidth(3.2f),
                PropertyFactory.circleStrokeColor(Color.parseColor("#A8C7FA"))
            )
        )
        st.addLayer(
            CircleLayer(LAYER_CURRENT_LOCATION, SRC_CURRENT_LOCATION).withProperties(
                PropertyFactory.circleRadius(8.0f),
                PropertyFactory.circleColor(Color.parseColor("#4DA3FF")),
                PropertyFactory.circleStrokeWidth(3.0f),
                PropertyFactory.circleStrokeColor(Color.WHITE),
                PropertyFactory.circleStrokeOpacity(1.0f)
            )
        )
        applyCurrentLocationStyle(st)
        // 照片热力层固定创建在样式加载阶段，运行期只替换 GeoJsonSource；
        // 优先动态插到首个 SymbolLayer 之下，找不到/失败时使用显式 fallback，避免样式结构变化导致创建失败。
        val photoLayer = HeatStyle.createPhotoHeatLayer(brightStyle)
        val placement = HeatLayerPlacement.insert(
            st,
            photoLayer,
            listOf(LAYER_ADMIN_FILL, LAYER_DISCRETE, LAYER_HEAT, LAYER_TRACKS)
        )
        lastPhotoHeatPlacement = placement
        val photoIdx = st.layers.indexOfFirst { it.id == PHOTO_HEAT_LAYER_ID }
        val firstSymbolIdx = st.layers.indexOfFirst { it is SymbolLayer }
        AppLog.i(
            "PhotoHeat",
            "layer placement=$placement idx=$photoIdx firstSymbolIdx=$firstSymbolIdx bright=$brightStyle"
        )
        // GPS 活动热力层复用同一动态插入/fallback 策略，创建在照片热力层之上、首个 symbol 之下（两者互斥显示）。
        val gpsLayer = HeatStyle.createGpsHeatLayer(brightStyle)
        val gpsPlacement = HeatLayerPlacement.insert(
            st,
            gpsLayer,
            listOf(LAYER_ADMIN_FILL, LAYER_DISCRETE, LAYER_HEAT, LAYER_TRACKS)
        )
        lastGpsHeatPlacement = gpsPlacement
        val gpsIdx = st.layers.indexOfFirst { it.id == GPS_HEAT_LAYER_ID }
        AppLog.i(
            "GpsHeat",
            "layer placement=$gpsPlacement idx=$gpsIdx firstSymbolIdx=$firstSymbolIdx bright=$brightStyle"
        )
    }

    /** 行政区 GeoJSON 源：降低简化容差并保留缓冲区，避免高缩放下边界被瓦片简化出尖角或接缝。 */
    private fun adminSourceOptions(): GeoJsonOptions =
        GeoJsonOptions().withTolerance(0.18f).withBuffer(32).withMaxZoom(20)

    private fun adminFillColor(bright: Boolean): Expression = if (bright) {
        // st: 0 未探索 / 1 部分探索 / 2 完全探索 / 3 手动确认；沿用低饱和蓝灰配色。
        Expression.interpolate(
            Expression.linear(), Expression.get("st"),
            Expression.stop(0.0, Expression.rgba(70, 88, 108, 0.035)),
            Expression.stop(1.0, Expression.rgba(47, 93, 140, 0.16)),
            Expression.stop(2.0, Expression.rgba(47, 93, 140, 0.34)),
            Expression.stop(3.0, Expression.rgba(47, 93, 140, 0.44))
        )
    } else {
        Expression.interpolate(
            Expression.linear(), Expression.get("st"),
            Expression.stop(0.0, Expression.rgba(130, 155, 190, 0.035)),
            Expression.stop(1.0, Expression.rgba(124, 212, 253, 0.16)),
            Expression.stop(2.0, Expression.rgba(124, 212, 253, 0.36)),
            Expression.stop(3.0, Expression.rgba(168, 199, 250, 0.46))
        )
    }

    private fun pushAllSources() {
        val st = style ?: return
        st.getSourceAs<GeoJsonSource>(SRC_ADMIN_PROVINCES)?.setGeoJson(adminProvinceJson)
        st.getSourceAs<GeoJsonSource>(SRC_ADMIN_SELECTED)?.setGeoJson(if (adminSelectionShown) adminSelectionJson else EMPTY_ADMIN)
        if (adminVisible) {
            st.getSourceAs<GeoJsonSource>(SRC_ADMIN_COUNTIES)?.setGeoJson(adminCountyJson)
            adminCountyLoaded = true
        } else {
            st.getSourceAs<GeoJsonSource>(SRC_ADMIN_COUNTIES)?.setGeoJson(EMPTY_ADMIN)
            adminCountyLoaded = false
        }
        st.getSourceAs<GeoJsonSource>(SRC_TRACKS)?.setGeoJson(tracksJson)
        st.getSourceAs<GeoJsonSource>(SRC_DOTS)?.setGeoJson(dotsJson)
        // 热力源在 setupLayers 中刚以 EMPTY 创建；这里不重复写入 EMPTY。
        // 若当前有激活热力模式，applyHeatVisibility（主题切换时立即执行、首屏由 gate 调度）直接写入缓存 JSON，
        // 避免样式重载时先清空再回灌造成闪烁与额外大字符串拷贝。
        st.getSourceAs<GeoJsonSource>(SRC_PLAYBACK)?.setGeoJson(playbackJson)
        st.getSourceAs<GeoJsonSource>(SRC_TIMELINE_HIGHLIGHT)?.setGeoJson(timelineHighlightJson)
        st.getSourceAs<GeoJsonSource>(SRC_TIMELINE_TRIPS)?.setGeoJson(timelineTripsJson)
        st.getSourceAs<GeoJsonSource>(SRC_GEOFENCES)?.setGeoJson(geofencesJson)
        st.getSourceAs<GeoJsonSource>(SRC_CURRENT_LOCATION)?.setGeoJson(currentLocationJson)
        heatSourceShown = false
        photoSourceShown = false
        gpsSourceShown = false
    }

    /** 行政区统计更新：仅在行政区模式可见时更新大体积的县边界数据源。 */
    fun setAdminData(countyJson: String, provinceJson: String) {
        val provinceChanged = provinceJson != adminProvinceJson
        val countyChanged = countyJson != adminCountyJson
        adminCountyJson = countyJson
        adminProvinceJson = provinceJson
        val st = style ?: return
        if (provinceChanged) {
            st.getSourceAs<GeoJsonSource>(SRC_ADMIN_PROVINCES)?.setGeoJson(provinceJson)
        }
        if (adminVisible) {
            if (countyChanged || !adminCountyLoaded) {
                st.getSourceAs<GeoJsonSource>(SRC_ADMIN_COUNTIES)?.setGeoJson(countyJson)
                adminCountyLoaded = true
            }
        } else if (countyChanged) {
            adminCountyLoaded = false
        }
    }

    /**
     * 隐藏状态下预上传行政区边界源，避免首次点“已探索”时在主线程同步写入大体积县边界。
     * 数据仅写入 MapLibre source，图层仍保持隐藏，不改变可见性。
     */
    fun preloadAdminData(countyJson: String, provinceJson: String) {
        val provinceChanged = provinceJson != adminProvinceJson
        val countyChanged = countyJson != adminCountyJson || !adminCountyLoaded
        adminCountyJson = countyJson
        adminProvinceJson = provinceJson
        val st = style ?: return
        if (provinceChanged) {
            st.getSourceAs<GeoJsonSource>(SRC_ADMIN_PROVINCES)?.setGeoJson(provinceJson)
        }
        if (adminVisible) {
            if (countyChanged) {
                st.getSourceAs<GeoJsonSource>(SRC_ADMIN_COUNTIES)?.setGeoJson(countyJson)
                adminCountyLoaded = true
            }
        } else if (countyChanged) {
            st.getSourceAs<GeoJsonSource>(SRC_ADMIN_COUNTIES)?.setGeoJson(countyJson)
            adminCountyLoaded = true
        }
    }

    fun setAdminVisible(visible: Boolean) {
        if (adminVisible == visible) return
        adminVisible = visible
        val st = style ?: return
        if (visible && !adminCountyLoaded) {
            st.getSourceAs<GeoJsonSource>(SRC_ADMIN_COUNTIES)?.setGeoJson(adminCountyJson)
            adminCountyLoaded = true
        }
        applyAdminVisibility(st)
    }

    fun setAdminSelection(json: String?) {
        adminSelectionShown = json != null
        adminSelectionJson = json ?: EMPTY_ADMIN
        val st = style ?: return
        st.getSourceAs<GeoJsonSource>(SRC_ADMIN_SELECTED)?.setGeoJson(adminSelectionJson)
        applyAdminVisibility(st)
    }

    fun setTracksJson(json: String) {
        tracksJson = json
        style?.getSourceAs<GeoJsonSource>(SRC_TRACKS)?.setGeoJson(json)
    }

    fun setDotsJson(json: String) {
        dotsJson = json
        style?.getSourceAs<GeoJsonSource>(SRC_DOTS)?.setGeoJson(json)
    }

    /** 设置时间轴选中高亮（停留点位或行程路线）；null 清除。 */
    fun setTimelineHighlight(json: String?) {
        timelineHighlightJson = json ?: GeoJsonBuilder.EMPTY
        style?.getSourceAs<GeoJsonSource>(SRC_TIMELINE_HIGHLIGHT)?.setGeoJson(timelineHighlightJson)
    }

    /** 设置日视图全部行程路线（每条行程按分类色区分）；非日视图传 null/空清除。 */
    fun setTimelineTrips(json: String?) {
        timelineTripsJson = json ?: GeoJsonBuilder.EMPTY
        style?.getSourceAs<GeoJsonSource>(SRC_TIMELINE_TRIPS)?.setGeoJson(timelineTripsJson)
    }

    fun setGeofencesJson(json: String) {
        geofencesJson = json
        style?.getSourceAs<GeoJsonSource>(SRC_GEOFENCES)?.setGeoJson(json)
    }

    fun setCurrentLocation(lat: Double, lng: Double, stale: Boolean = false) {
        currentLocationStale = stale
        currentLocationJson = GeoJsonBuilder.pointJson(TrackPoint(lat = lat, lng = lng))
        val st = style
        st?.getSourceAs<GeoJsonSource>(SRC_CURRENT_LOCATION)?.setGeoJson(currentLocationJson)
        applyCurrentLocationStyle(st)
    }

    private fun applyCurrentLocationStyle(st: Style?) {
        val layer = st?.getLayer(LAYER_CURRENT_LOCATION) as? CircleLayer ?: return
        if (currentLocationStale) {
            // 上一次位置：灰色半透明，和实时蓝色定位点明确区分。
            layer.setProperties(
                PropertyFactory.circleRadius(7.0f),
                PropertyFactory.circleColor(Color.parseColor("#8E949E")),
                PropertyFactory.circleOpacity(0.58f),
                PropertyFactory.circleStrokeWidth(2.4f),
                PropertyFactory.circleStrokeColor(Color.parseColor("#D5DAE1")),
                PropertyFactory.circleStrokeOpacity(0.72f)
            )
        } else {
            layer.setProperties(
                PropertyFactory.circleRadius(8.0f),
                PropertyFactory.circleColor(Color.parseColor("#4DA3FF")),
                PropertyFactory.circleOpacity(1.0f),
                PropertyFactory.circleStrokeWidth(3.0f),
                PropertyFactory.circleStrokeColor(Color.WHITE),
                PropertyFactory.circleStrokeOpacity(1.0f)
            )
        }
    }

    fun setHeatJson(json: String) {
        cachedHeatJson = json
        if (heatVisible && heatGateReady) {
            style?.getSourceAs<GeoJsonSource>(SRC_HEAT)?.setGeoJson(json)
            heatSourceShown = true
        }
    }

    fun setPlayback(point: TrackPoint?) {
        playbackJson = GeoJsonBuilder.pointJson(point)
        style?.getSourceAs<GeoJsonSource>(SRC_PLAYBACK)?.setGeoJson(playbackJson)
    }

    fun setPhotoHeatJson(json: String) {
        cachedPhotoHeatJson = json
        if (photoHeatVisible && !heatVisible && !gpsHeatVisible && heatGateReady) {
            style?.getSourceAs<GeoJsonSource>(PHOTO_HEAT_SOURCE_ID)?.setGeoJson(json)
            photoSourceShown = true
        }
    }

    fun setGpsHeatJson(json: String) {
        cachedGpsHeatJson = json
        if (gpsHeatVisible && !heatVisible && !photoHeatVisible && heatGateReady) {
            style?.getSourceAs<GeoJsonSource>(GPS_HEAT_SOURCE_ID)?.setGeoJson(json)
            gpsSourceShown = true
        }
    }

    fun setHeatVisible(visible: Boolean) {
        if (visible) {
            photoHeatVisible = false
            gpsHeatVisible = false
        }
        heatVisible = visible
        if (!heatGateReady) return
        applyHeatVisibility()
    }

    fun setPhotoHeatVisible(visible: Boolean) {
        if (visible) {
            heatVisible = false
            gpsHeatVisible = false
        }
        photoHeatVisible = visible
        if (!heatGateReady) return
        applyHeatVisibility()
    }

    fun setGpsHeatVisible(visible: Boolean) {
        if (visible) {
            heatVisible = false
            photoHeatVisible = false
        }
        gpsHeatVisible = visible
        if (!heatGateReady) return
        applyHeatVisibility()
    }

    fun maxZoomPreference(): Double = maxZoomPreference

    // “源长度”只反映当前真实写入 MapLibre source 的 JSON；缓存字符串在图层隐藏时保留以加速再次切换。
    fun photoHeatSourceJsonLengthForTest(): Int = if (photoSourceShown) cachedPhotoHeatJson.length else 0
    fun isPhotoHeatSourceShownForTest(): Boolean = photoSourceShown
    fun isPhotoHeatVisibleForTest(): Boolean = photoHeatVisible
    fun gpsHeatSourceJsonLengthForTest(): Int = if (gpsSourceShown) cachedGpsHeatJson.length else 0
    fun isGpsHeatSourceShownForTest(): Boolean = gpsSourceShown
    fun isGpsHeatVisibleForTest(): Boolean = gpsHeatVisible
    fun h3HeatSourceJsonLengthForTest(): Int = if (heatSourceShown) cachedHeatJson.length else 0
    fun isH3HeatVisibleForTest(): Boolean = heatVisible
    fun isH3HeatSourceShownForTest(): Boolean = heatSourceShown
    fun isHeatGateReadyForTest(): Boolean = heatGateReady

    private fun applyAdminVisibility(st: Style) {
        val adminVis = if (adminVisible) Property.VISIBLE else Property.NONE
        val selectedVis = if (adminVisible && adminSelectionShown) Property.VISIBLE else Property.NONE
        (st.getLayer(LAYER_ADMIN_FILL) as? FillLayer)?.setProperties(PropertyFactory.visibility(adminVis))
        (st.getLayer(LAYER_ADMIN_COUNTY_LINE) as? LineLayer)?.setProperties(PropertyFactory.visibility(adminVis))
        (st.getLayer(LAYER_ADMIN_PROVINCE_LINE) as? LineLayer)?.setProperties(PropertyFactory.visibility(adminVis))
        (st.getLayer(LAYER_ADMIN_SELECTED_FILL) as? FillLayer)?.setProperties(PropertyFactory.visibility(selectedVis))
        (st.getLayer(LAYER_ADMIN_SELECTED_LINE) as? LineLayer)?.setProperties(PropertyFactory.visibility(selectedVis))
    }

    private fun applyBaseVisibility(st: Style) {
        applyAdminVisibility(st)
        // 热力层保持 VISIBLE，仅通过数据源开关：MapLibre 11.13.5 运行期改 HeatmapLayer 属性会让 RenderThread 崩溃
        val anyHeat = heatVisible || photoHeatVisible || gpsHeatVisible
        val baseVis = if (anyHeat) Property.NONE else Property.VISIBLE
        // H3 模式保留青蓝离散点；照片/GPS 热力模式保持干净的热力画布，不显示离散点环。
        val discreteVis = if (heatVisible) Property.VISIBLE else Property.NONE
        (st.getLayer(LAYER_DISCRETE) as? CircleLayer)?.setProperties(PropertyFactory.visibility(discreteVis))
        (st.getLayer(LAYER_TRACKS_CASING) as? LineLayer)?.setProperties(PropertyFactory.visibility(baseVis))
        (st.getLayer(LAYER_TRACKS) as? LineLayer)?.setProperties(PropertyFactory.visibility(baseVis))
        (st.getLayer(LAYER_DOTS) as? CircleLayer)?.setProperties(PropertyFactory.visibility(baseVis))
    }

    private fun applyHeatVisibility() {
        val st = style ?: return
        // 控制器级互斥保护：H3 / 照片热力 / GPS 活动热力三者不得同时显示数据。
        val h3On = heatVisible
        val photoOn = photoHeatVisible && !heatVisible && !gpsHeatVisible
        val gpsOn = gpsHeatVisible && !heatVisible && !photoHeatVisible
        val anyHeat = h3On || photoOn || gpsOn
        val baseVis = if (anyHeat) Property.NONE else Property.VISIBLE
        val discreteVis = if (h3On) Property.VISIBLE else Property.NONE
        if (heatSourceShown != h3On) {
            st.getSourceAs<GeoJsonSource>(SRC_HEAT)?.setGeoJson(if (h3On) cachedHeatJson else GeoJsonBuilder.EMPTY)
            heatSourceShown = h3On
        }
        if (photoSourceShown != photoOn) {
            st.getSourceAs<GeoJsonSource>(PHOTO_HEAT_SOURCE_ID)?.setGeoJson(
                if (photoOn) cachedPhotoHeatJson else GeoJsonBuilder.EMPTY
            )
            photoSourceShown = photoOn
        }
        if (gpsSourceShown != gpsOn) {
            st.getSourceAs<GeoJsonSource>(GPS_HEAT_SOURCE_ID)?.setGeoJson(
                if (gpsOn) cachedGpsHeatJson else GeoJsonBuilder.EMPTY
            )
            gpsSourceShown = gpsOn
        }
        (st.getLayer(LAYER_DISCRETE) as? CircleLayer)?.setProperties(PropertyFactory.visibility(discreteVis))
        (st.getLayer(LAYER_TRACKS_CASING) as? LineLayer)?.setProperties(PropertyFactory.visibility(baseVis))
        (st.getLayer(LAYER_TRACKS) as? LineLayer)?.setProperties(PropertyFactory.visibility(baseVis))
        (st.getLayer(LAYER_DOTS) as? CircleLayer)?.setProperties(PropertyFactory.visibility(baseVis))
    }

    /** 由界面在底部面板尺寸变化时更新，地图聚焦/取景时避开被面板遮住的区域。 */
    fun setBottomOverlayPx(px: Int) {
        bottomOverlayPx = px.coerceAtLeast(0)
    }

    fun fitPoints(points: List<TrackPoint>) {
        val b = boundsOf(points) ?: return
        fitBounds(b)
    }

    fun fitBounds(bounds: GeoBounds) {
        pendingFocus = null
        pendingBoundsMinZoom = null
        pendingBoundsMaxZoom = null
        pendingBounds = bounds
        val v = mapView ?: return
        if (style == null || v.width <= 0 || v.height <= 0) {
            if (v.width > 0 && v.height > 0) v.post { if (style != null && !cameraInitialized) fitBoundsInternal(bounds) }
            return
        }
        fitBoundsInternal(bounds)
    }

    /** 按范围自适应取景，并把缩放限制在 [minZoom, maxZoom]，避免过远或贴得过近。 */
    fun fitBoundsClamped(bounds: GeoBounds, minZoom: Double, maxZoom: Double) {
        pendingFocus = null
        pendingBounds = bounds
        pendingBoundsMinZoom = minZoom
        pendingBoundsMaxZoom = maxZoom
        val v = mapView ?: return
        if (style == null || v.width <= 0 || v.height <= 0) {
            if (v.width > 0 && v.height > 0) {
                v.post {
                    if (style != null && !cameraInitialized) {
                        fitBoundsClampedInternal(bounds, minZoom, maxZoom)
                    }
                }
            }
            return
        }
        fitBoundsClampedInternal(bounds, minZoom, maxZoom)
    }

    private fun fitBoundsClampedInternal(bounds: GeoBounds, minZoom: Double, maxZoom: Double) {
        val m = map ?: return
        val v = mapView ?: return
        val density = context.resources.displayMetrics.density
        val llb = LatLngBounds.Builder()
            .include(LatLng(bounds.maxLat, bounds.minLng))
            .include(LatLng(bounds.minLat, bounds.maxLng))
            .build()
        val width = v.width.takeIf { it > 0 } ?: 1080
        val height = v.height.takeIf { it > 0 } ?: 2200
        val left = (32 * density).toInt()
        val right = (32 * density).toInt()
        val top = (130 * density).toInt()
        val baseBottom = (height * 0.42f).toInt().coerceAtLeast((230 * density).toInt())
        val bottom = maxOf(baseBottom, bottomOverlayPx + (16 * density).toInt())
        val padding = if (left + right < width && top + bottom < height) {
            intArrayOf(left, top, right, bottom)
        } else {
            intArrayOf(80, 80, 80, 80)
        }
        val camera = runCatching { m.getCameraForLatLngBounds(llb, padding) }.getOrNull()
        val target = camera?.target
        if (target == null || !target.latitude.isFinite() || !target.longitude.isFinite() || !camera.zoom.isFinite()) {
            focusInternal(bounds.centerLat, bounds.centerLng, 15.0)
            return
        }
        val zoom = camera.zoom.coerceIn(minZoom, maxZoom)
        m.animateCamera(CameraUpdateFactory.newLatLngZoom(target, zoom), 700)
        pendingBounds = null
        pendingBoundsMinZoom = null
        pendingBoundsMaxZoom = null
        cameraInitialized = true
    }

    private fun fitBoundsInternal(bounds: GeoBounds) {
        val m = map ?: return
        val v = mapView ?: return
        val density = context.resources.displayMetrics.density
        if (bounds.latSpan < 0.0008 && bounds.lngSpan < 0.0008) {
            m.animateCamera(
                CameraUpdateFactory.newLatLngZoom(LatLng(bounds.centerLat, bounds.centerLng), 12.5),
                700
            )
        } else {
            val llb = LatLngBounds.Builder()
                .include(LatLng(bounds.maxLat, bounds.minLng))
                .include(LatLng(bounds.minLat, bounds.maxLng))
                .build()
            val width = v.width.takeIf { it > 0 } ?: 1080
            val height = v.height.takeIf { it > 0 } ?: 2200
            val left = (32 * density).toInt()
            val right = (32 * density).toInt()
            val top = (130 * density).toInt()
            val baseBottom = (height * 0.42f).toInt().coerceAtLeast((230 * density).toInt())
            val bottom = maxOf(baseBottom, bottomOverlayPx + (16 * density).toInt())
            val update = if (left + right < width && top + bottom < height) {
                CameraUpdateFactory.newLatLngBounds(llb, left, top, right, bottom)
            } else {
                CameraUpdateFactory.newLatLngBounds(llb, 80)
            }
            m.animateCamera(update, 700)
        }
        cameraInitialized = true
    }

    /** 缩放比例尺拖动/点击：保持当前地图中心，按比例尺等级调整缩放。 */
    fun setZoom(zoom: Double) {
        val m = map ?: return
        m.animateCamera(CameraUpdateFactory.zoomTo(zoom.coerceIn(1.0, 18.0)), 90)
    }

    /** 当前地图相机中心；用于地图选点开始时定位到用户正在查看的区域。 */
    fun currentCenter(): Pair<Double, Double>? {
        val target = map?.cameraPosition?.target ?: return null
        if (!target.latitude.isFinite() || !target.longitude.isFinite()) return null
        return target.latitude to target.longitude
    }

    fun focus(lat: Double, lng: Double, zoom: Double = 13.0) {
        pendingBounds = null
        pendingBoundsMinZoom = null
        pendingBoundsMaxZoom = null
        pendingFocus = Triple(lat, lng, zoom)
        if (style == null) return
        focusInternal(lat, lng, zoom)
    }

    private fun focusInternal(lat: Double, lng: Double, zoom: Double) {
        val m = map ?: return
        val v = mapView
        val density = context.resources.displayMetrics.density
        val height = v?.height ?: 2200
        val baseBottom = (height * 0.42f).toInt()
        // 仅当底部面板比既有安全区更高（如展开时间轴）时，把目标点放到地图可见区域中心，
        // 避免停留点或行程被面板遮住；未展开时保持原有居中聚焦行为。
        val overlayBottom = if (bottomOverlayPx > baseBottom) bottomOverlayPx + (16 * density).toInt() else 0
        val visibleHeight = if (overlayBottom > 0 && overlayBottom < height) height - overlayBottom else height
        val desiredY = visibleHeight / 2f
        val deltaPx = height / 2.0 - desiredY
        val target = if (deltaPx > 1.0) {
            // MapLibre 世界像素坐标：y 向南增大；把相机目标向南移动 deltaPx，目标点即上移到可见区中心。
            val world = 512.0 * Math.pow(2.0, zoom)
            val latRad = Math.toRadians(lat)
            val yNorm = 0.5 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / (2.0 * Math.PI)
            // MapLibre 世界像素以 dp 为基准，屏幕偏移需除以 density 再换算。
            val newYNorm = yNorm + (deltaPx / density) / world
            val newLat = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1.0 - 2.0 * newYNorm))))
            if (newLat.isFinite()) LatLng(newLat, lng) else LatLng(lat, lng)
        } else {
            LatLng(lat, lng)
        }
        m.animateCamera(CameraUpdateFactory.newLatLngZoom(target, zoom), 600)
        pendingFocus = null
        cameraInitialized = true
    }

    /** 回放镜头跟随：保持当前缩放/朝向，不强制拉回固定缩放。 */
    fun followPlayback(lat: Double, lng: Double, instant: Boolean = false) {
        val m = map ?: return
        val target = LatLng(lat, lng)
        if (instant) {
            m.moveCamera(CameraUpdateFactory.newLatLng(target))
        } else {
            m.animateCamera(CameraUpdateFactory.newLatLng(target), 650)
        }
        cameraInitialized = true
    }

    /** 回放标记是否接近或越出可见安全区（底部留出统计面板区域）。 */
    fun playbackNeedsFollow(lat: Double, lng: Double): Boolean {
        val m = map ?: return true
        val v = mapView ?: return true
        val w = v.width.toFloat()
        val h = v.height.toFloat()
        if (w <= 0f || h <= 0f) return true
        val p = m.projection.toScreenLocation(LatLng(lat, lng))
        val marginX = w * 0.16f
        val top = h * 0.20f
        val bottom = h * 0.62f
        return p.x < marginX || p.x > w - marginX || p.y < top || p.y > bottom
    }

    /** 罗盘回正：保持当前中心与缩放，恢复正北朝上并取消倾斜。 */
    fun resetOrientation() {
        val m = map ?: return
        val pos = m.cameraPosition ?: return
        val target = pos.target ?: return
        m.animateCamera(
            CameraUpdateFactory.newCameraPosition(
                CameraPosition.Builder()
                    .target(target)
                    .zoom(pos.zoom)
                    .bearing(0.0)
                    .tilt(0.0)
                    .build()
            ),
            320
        )
    }

    fun resetCamera() {
        cameraInitialized = false
    }

    fun currentZoom(): Double = map?.cameraPosition?.zoom ?: 3.2

    fun currentViewport(): GeoBounds? = map?.let { viewportOf(it) }

    private fun viewportOf(m: MapLibreMap): GeoBounds? {
        val b = m.projection?.visibleRegion?.latLngBounds ?: return null
        if (!b.latitudeNorth.isFinite() || !b.latitudeSouth.isFinite()) return null
        return GeoBounds(
            minLat = b.latitudeSouth,
            maxLat = b.latitudeNorth,
            minLng = b.longitudeWest,
            maxLng = b.longitudeEast
        )
    }
}
