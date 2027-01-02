// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.timelinevoyager.app.R
import com.timelinevoyager.app.domain.AdminSelection
import com.timelinevoyager.app.domain.ExplorationConfig
import com.timelinevoyager.app.domain.HeatMode
import com.timelinevoyager.app.domain.LocationPlace
import com.timelinevoyager.app.domain.TimeDimension
import com.timelinevoyager.app.domain.TimeSelection
import com.timelinevoyager.app.domain.TimelineEvent
import com.timelinevoyager.app.domain.StayEvent
import com.timelinevoyager.app.domain.TripEvent
import com.timelinevoyager.app.domain.TripPalette
import com.timelinevoyager.app.feature.GpsTrackerFeature
import org.maplibre.android.maps.MapView
import java.text.NumberFormat
import java.time.Instant
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/* ============================== MapLibre View ============================== */

@Composable
fun TvMapView(controller: MapController, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val mapView = remember(context) {
        MapView(context).apply { onCreate(null) }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (!mapView.isDestroyed) mapView.onDestroy()
        }
    }
    AndroidView(
        factory = {
            controller.attach(mapView)
            mapView
        },
        modifier = modifier
    )
}

/* ============================== Map Screen ============================== */

@Composable
fun MapScreen(
    state: TvAppState,
    onOpenSettings: () -> Unit,
    onRequestGpsPermission: (Boolean) -> Unit,
    onCancelGeofencePick: () -> Unit = {}
) {
    var showAttribution by remember { mutableStateOf(false) }
    var showLocationInfo by remember { mutableStateOf(false) }
    var bottomChromeHeightPx by remember { mutableIntStateOf(0) }
    var bottomOverlayHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val uriHandler = LocalUriHandler.current

    Box(Modifier.fillMaxSize().background(TvColors.bg)) {
        TvMapView(state.mapController, Modifier.fillMaxSize())

        // 顶部：LOGO + 海拔胶囊；右侧图层、罗盘、设置齿轮
        Column(
            Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 14.dp, end = 12.dp, top = 10.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TopLogo()
                Spacer(Modifier.weight(1f))
                LayerButton(state)
                Spacer(Modifier.width(8.dp))
                CompassButton(bearing = state.mapBearing) { state.resetOrientation() }
                Spacer(Modifier.width(8.dp))
                TvPressSurface(
                    onClick = onOpenSettings,
                    shape = CircleShape,
                    color = TvColors.surface.copy(alpha = 0.88f),
                    borderColor = TvColors.outline,
                    modifier = Modifier.size(42.dp)
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Settings, contentDescription = localized("设置"), tint = TvColors.text, modifier = Modifier.size(20.dp))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            AltitudeChip(
                altitudeMeters = state.gpsCurrentAltitude,
                onClick = { showLocationInfo = true }
            )
        }

        // 地图选点提示：从围栏三级编辑页进入，轻点地图后返回三级编辑页。
        AnimatedVisibility(
            visible = state.geofencePickMode,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(120)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 68.dp, start = 16.dp, end = 16.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = TvColors.surface.copy(alpha = 0.96f),
                border = BorderStroke(1.dp, TvColors.accent),
                shadowElevation = 6.dp
            ) {
                Row(
                    Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("轻点地图选择围栏中心", color = TvColors.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onCancelGeofencePick) { Text("取消", color = TvColors.accent) }
                }
            }
        }

        // 回放信息胶囊
        AnimatedVisibility(
            visible = state.playbackText != null,
            enter = fadeIn(tween(180)) + expandVertically(tween(180)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(140)),
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 64.dp)
        ) {
            InfoPill(state.playbackText ?: "")
        }

        // 手势缩放比例尺：捏合缩放时在右侧显示当前缩放等级，停止缩放 3 秒后淡出。
        AnimatedVisibility(
            visible = state.mapZoomScaleVisible,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(280)),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 10.dp)
        ) {
            ZoomScaleIndicator(
                zoom = state.mapZoomLevel,
                maxZoom = 18.0,
                onZoomChange = state::onMapZoomScaleDrag,
                onInteractionEnd = state::onMapZoomScaleInteractionEnd
            )
        }

        LaunchedEffect(bottomOverlayHeightPx, state.sheetExpanded) {
            state.mapController.setBottomOverlayPx(bottomOverlayHeightPx)
        }

        // 空数据提示
        if (!state.initialLoading && state.allPoints.isEmpty() && state.busyText == null) {
            Surface(
                onClick = onOpenSettings,
                shape = RoundedCornerShape(18.dp),
                color = TvColors.surface.copy(alpha = 0.92f),
                border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline),
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 32.dp).padding(bottom = 110.dp)
            ) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.LocationOn, null, tint = TvColors.accent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("还没有位置数据，点这里导入", color = TvColors.text, fontSize = 13.5.sp)
                }
            }
        }

        // 地图左下角：定位、开始/停止记录
        MapActionButtons(
            state = state,
            onRequestGpsPermission = onRequestGpsPermission,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(
                    start = 14.dp,
                    bottom = with(density) { bottomChromeHeightPx.toDp() } + 12.dp
                )
        )

        // 底部：热力图图例 + 版权按钮 + 面板
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged {
                    bottomOverlayHeightPx = it.height
                    state.mapController.setBottomOverlayPx(it.height)
                    if (!state.sheetExpanded) bottomChromeHeightPx = it.height
                }
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (state.heatMode) {
                    HeatMode.H3 -> HeatLegend()
                    HeatMode.PHOTO -> PhotoHeatLegend(state.mapBright)
                    HeatMode.GPS -> ActivityHeatLegend(state.mapBright)
                    else -> GpsStatusCapsule(state.gpsTracker)
                }
                Spacer(Modifier.weight(1f))
                AttributionButton { showAttribution = true }
            }
            BottomSheetPanel(state)
        }

        // Toast
        state.message?.let { msg ->
            TvToastPill(
                text = msg,
                onClick = state::dismissMessage,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = if (state.playbackText != null) 112.dp else 68.dp)
                    .padding(horizontal = 18.dp)
            )
        }

        state.busyText?.let { TvBusyOverlay(it) }

        if (showLocationInfo) {
            LocationInfoOverlay(state = state, onDismiss = { showLocationInfo = false })
        }
    }

    if (showAttribution) {
        AttributionDialog(
            onDismiss = { showAttribution = false },
            onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } }
        )
    }

}

@Composable
private fun MapActionButtons(
    state: TvAppState,
    onRequestGpsPermission: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val tracker = state.gpsTracker
        if (tracker != null) {
            val hikeActive = tracker.trackingActive && tracker.hikeHighAccuracyActive
            TvPressSurface(
                onClick = {
                    if (state.hasGpsPermission()) tracker.toggleHighAccuracyHike()
                    else onRequestGpsPermission(false)
                },
                shape = CircleShape,
                color = if (hikeActive) TvColors.accent.copy(alpha = 0.24f) else TvColors.surface.copy(alpha = 0.90f),
                borderColor = if (hikeActive) TvColors.accent else TvColors.outline,
                modifier = Modifier.size(48.dp).semantics {
                    contentDescription = if (hikeActive) "关闭徒步高精度记录" else "开启徒步高精度记录"
                }
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    HikingGlyph(if (hikeActive) TvColors.accent else TvColors.text, Modifier.size(24.dp))
                }
            }
        }
        val locating = state.locateInProgress
        val staleLocation = state.gpsCurrentLocationStale && state.gpsCurrentLocation != null
        val locateLabel = localized("定位到当前位置")
        val locateStateLabel = localized(
            when {
                locating -> "正在定位"
                staleLocation -> "上次位置"
                state.gpsCurrentLocation != null -> "已定位"
                else -> "尚未定位"
            }
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvPressSurface(
                onClick = {
                    if (state.hasGpsPermission()) state.locateCurrentLocation(onPermissionRequired = { onRequestGpsPermission(true) })
                    else onRequestGpsPermission(true)
                },
                enabled = !locating,
                shape = CircleShape,
                color = if (locating) TvColors.accent.copy(alpha = 0.16f) else TvColors.surface.copy(alpha = 0.90f),
                borderColor = if (locating) TvColors.accent else TvColors.outline,
                modifier = Modifier.size(48.dp).semantics {
                    contentDescription = locateLabel
                    stateDescription = locateStateLabel
                }
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (locating) {
                        CircularProgressIndicator(
                            color = TvColors.accent,
                            strokeWidth = 2.4.dp,
                            modifier = Modifier.size(22.dp)
                        )
                    } else {
                        CurrentLocationGlyph(
                            if (staleLocation) TvColors.text2 else TvColors.text,
                            Modifier.size(22.dp)
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = staleLocation && !locating,
                enter = fadeIn(tween(160)),
                exit = fadeOut(tween(120))
            ) {
                StaleLocationPill(Modifier.padding(start = 8.dp))
            }
        }
        if (tracker == null) return@Column
        val active = tracker.trackingActive
        TvPressSurface(
            onClick = {
                when {
                    active -> tracker.stop()
                    state.hasGpsPermission() -> tracker.start()
                    else -> onRequestGpsPermission(false)
                }
            },
            shape = CircleShape,
            color = TvColors.surface.copy(alpha = 0.90f),
            borderColor = TvColors.outline,
            modifier = Modifier.size(48.dp).semantics {
                contentDescription = if (active) "停止记录" else "开始记录"
            }
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (active) StopGlyph(TvColors.text)
                else Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = TvColors.text,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

@Composable
private fun StopGlyph(tint: Color) {
    Box(Modifier.size(14.dp).clip(RoundedCornerShape(3.dp)).background(tint))
}

/**
 * 徒步高精度按钮图标：Material 3 扁平填充风格。
 * 保持直背站姿、分离式背包与手持登山杖的识别特征，使用粗圆角轮廓，
 * 在 24dp 小尺寸下仍能与地图其它按钮图标保持统一视觉语言。
 */
@Composable
private fun HikingGlyph(tint: Color, modifier: Modifier = Modifier.size(24.dp)) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val limb = (w * 0.105f).coerceAtLeast(2.0f)
        val pole = (w * 0.040f).coerceAtLeast(1.1f)

        // 头部
        drawCircle(tint, radius = w * 0.088f, center = Offset(w * 0.55f, h * 0.17f))
        // 分离式背包
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.24f, h * 0.29f),
            size = Size(w * 0.12f, h * 0.24f),
            cornerRadius = CornerRadius(w * 0.048f, w * 0.048f)
        )
        // 直背躯干与迈步双腿
        drawLine(tint, Offset(w * 0.52f, h * 0.34f), Offset(w * 0.50f, h * 0.55f), strokeWidth = limb, cap = StrokeCap.Round)
        drawLine(tint, Offset(w * 0.50f, h * 0.54f), Offset(w * 0.60f, h * 0.86f), strokeWidth = limb, cap = StrokeCap.Round)
        drawLine(tint, Offset(w * 0.44f, h * 0.56f), Offset(w * 0.33f, h * 0.87f), strokeWidth = limb, cap = StrokeCap.Round)
        // 前伸手臂与登山杖
        drawLine(tint, Offset(w * 0.53f, h * 0.36f), Offset(w * 0.64f, h * 0.46f), strokeWidth = limb * 0.86f, cap = StrokeCap.Round)
        drawLine(tint, Offset(w * 0.64f, h * 0.46f), Offset(w * 0.75f, h * 0.46f), strokeWidth = limb * 0.86f, cap = StrokeCap.Round)
        drawLine(tint, Offset(w * 0.80f, h * 0.34f), Offset(w * 0.80f, h * 0.92f), strokeWidth = pole, cap = StrokeCap.Round)
    }
}

/** 普通图层底部的只读记录状态胶囊；不提供点击交互。 */
@Composable
private fun GpsStatusCapsule(tracker: GpsTrackerFeature?) {
    if (tracker == null || !tracker.trackingActive) return
    val (text, dotColor) = when {
        tracker.geofencePaused -> "暂停中" to Color(0xFFFFB040)
        tracker.providerUnavailable -> "异常" to Color(0xFFFF5C5C)
        tracker.hikeHighAccuracyActive -> "高精度记录中" to Color(0xFF4ADE80)
        else -> "记录中" to Color(0xFF5AC8FF)
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = TvColors.surface.copy(alpha = 0.90f),
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
            Spacer(Modifier.width(6.dp))
            Text(text, color = TvColors.text, fontSize = 12.sp)
        }
    }
}

@Composable
private fun TopLogo() {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = TvColors.surface.copy(alpha = 0.88f),
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline)
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(TvColors.accent))
            Spacer(Modifier.width(8.dp))
            Text(
                localizedBrand(),
                color = TvColors.text,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.8.sp
            )
        }
    }
}

@Composable
private fun AltitudeChip(altitudeMeters: Double?, onClick: () -> Unit) {
    val altitudeText = if (altitudeMeters != null && altitudeMeters.isFinite()) {
        String.format(Locale.US, "%.0f m", altitudeMeters)
    } else {
        "--"
    }
    val altitudeDescription = "${localized("海拔")} $altitudeText，${localized("经纬度与地点")}"
    TvPressSurface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = TvColors.surface.copy(alpha = 0.88f),
        borderColor = TvColors.outline,
        modifier = Modifier.semantics {
            contentDescription = altitudeDescription
        }
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AltitudeGlyph(TvColors.accent, Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                "${localized("海拔")} $altitudeText",
                color = TvColors.text,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun AltitudeGlyph(tint: Color, modifier: Modifier = Modifier.size(14.dp)) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.06f, h * 0.86f)
            lineTo(w * 0.38f, h * 0.28f)
            lineTo(w * 0.58f, h * 0.60f)
            lineTo(w * 0.72f, h * 0.42f)
            lineTo(w * 0.94f, h * 0.86f)
            close()
        }
        drawPath(path, tint)
    }
}

/**
 * 海拔胶囊点击后的地点信息浮层：位于顶部海拔胶囊下方并留出间距，三行展示经纬度、海拔与地点链。
 * 地点链不显示层级标题，用中间圆点分隔；缺失的层级直接省略。
 * 全屏透明遮罩拦截点击，点击弹窗外任意位置或返回键关闭。
 */
@Composable
private fun LocationInfoOverlay(state: TvAppState, onDismiss: () -> Unit) {
    BackHandler(onBack = onDismiss)
    val fix = state.gpsCurrentLocation
    var place by remember(fix) { mutableStateOf<LocationPlace?>(null) }
    var loading by remember(fix) { mutableStateOf(fix != null) }
    LaunchedEffect(fix) {
        if (fix == null) {
            place = null
            loading = false
            return@LaunchedEffect
        }
        loading = true
        // 先快速给出离线行政区结果，再等待系统地理编码补齐乡级（可能受网络影响）。
        val offline = runCatching { state.resolveOfflineLocationPlace(fix.first, fix.second) }.getOrNull()
        if (offline != null) {
            place = offline
            loading = false
        }
        val full = runCatching { state.resolveLocationPlace(fix.first, fix.second) }.getOrNull()
        if (full != null) place = full
        loading = false
    }

    val lngText = fix?.let { String.format(Locale.US, "%.6f°", it.second) }
    val latText = fix?.let { String.format(Locale.US, "%.6f°", it.first) }
    val altitude = state.gpsCurrentAltitude
    val altitudeText = if (altitude != null && altitude.isFinite()) {
        String.format(Locale.US, "%.0f m", altitude)
    } else {
        "--"
    }
    val placeParts = place?.let { p ->
        val raw = listOf(p.country, p.province, p.prefecture, p.county, p.township)
            .mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
        raw.filterIndexed { index, value -> index == 0 || value != raw[index - 1] }
    }.orEmpty()
    val placeText = when {
        placeParts.isNotEmpty() -> placeParts.joinToString(" · ")
        loading -> "…"
        else -> ""
    }

    Box(
        Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = TvColors.surface.copy(alpha = 0.97f),
            border = BorderStroke(1.dp, TvColors.outline),
            shadowElevation = 18.dp,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 112.dp, start = 14.dp, end = 12.dp)
                .fillMaxWidth()
                .pointerInput(Unit) { detectTapGestures { } }
        ) {
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                if (fix != null && lngText != null && latText != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        LocationInfoLabel("经度")
                        Spacer(Modifier.width(4.dp))
                        LocationInfoValue(lngText)
                        Text(" · ", color = TvColors.text3, fontSize = 12.5.sp, lineHeight = 16.sp)
                        LocationInfoLabel("纬度")
                        Spacer(Modifier.width(4.dp))
                        LocationInfoValue(latText)
                    }
                } else {
                    Text(localized("尚未定位"), color = TvColors.text2, fontSize = 12.5.sp)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    LocationInfoLabel("海拔")
                    Spacer(Modifier.width(4.dp))
                    LocationInfoValue(altitudeText)
                }
                if (placeText.isNotEmpty()) {
                    Text(
                        placeText,
                        color = if (placeParts.isEmpty()) TvColors.text2 else TvColors.text,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                        fontWeight = if (placeParts.isEmpty()) FontWeight.Normal else FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
private fun LocationInfoLabel(text: String) {
    Text(
        localized(text),
        color = TvColors.text2,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        maxLines = 1
    )
}

@Composable
private fun LocationInfoValue(text: String) {
    Text(
        text,
        color = TvColors.text,
        fontSize = 12.5.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun HeatLegend() {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = TvColors.surface.copy(alpha = 0.90f),
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .width(22.dp)
                    .height(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Brush.horizontalGradient(listOf(
                        Color(0xFF5AC8FF), Color(0xFF5AC8FF), Color(0xFFFFB040), Color(0xFFFF404E)
                    )))
            )
            Spacer(Modifier.width(6.dp))
            Text("轨迹热度", color = TvColors.text, fontSize = 12.sp)
            Spacer(Modifier.width(12.dp))
            Box(
                Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(Color(0xCC101A24))
                    .border(1.5.dp, Color(0xFF7CD4FD), CircleShape)
            )
            Spacer(Modifier.width(6.dp))
            Text("离散点", color = TvColors.text, fontSize = 12.sp)
        }
    }
}

@Composable
private fun PhotoHeatLegend(bright: Boolean) {
    val colors = HeatStyle.photoLegendColors(bright).map { Color(it) }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = TvColors.surface.copy(alpha = 0.90f),
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .width(58.dp)
                    .height(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Brush.horizontalGradient(colors))
            )
            Spacer(Modifier.width(7.dp))
            Text("照片密度", color = TvColors.text, fontSize = 12.sp)
        }
    }
}

/** 地图当前缩放等级比例尺：与地图控制按钮一致的半透明胶囊、细描边和强调色指示点。 */
@Composable
private fun ZoomScaleIndicator(
    zoom: Double,
    maxZoom: Double,
    onZoomChange: (Double) -> Unit,
    onInteractionEnd: () -> Unit
) {
    val clamped = zoom.coerceIn(1.0, maxZoom)
    val fraction = ((clamped - 1.0) / (maxZoom - 1.0)).toFloat()
    val label = String.format(Locale.US, "%.1f", zoom)
    val trackColor = TvColors.outline
    val tickColor = TvColors.text3.copy(alpha = 0.55f)
    val accentColor = TvColors.accent
    val density = LocalDensity.current
    val trackHeightPx = with(density) { 216.dp.toPx() }
    val topPaddingPx = with(density) { 10.dp.toPx() }
    Box(
        modifier = Modifier
            .width(60.dp)
            .semantics { contentDescription = "当前缩放等级 $label，可上下拖动调整缩放" }
            .pointerInput(trackHeightPx, topPaddingPx, maxZoom) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    fun updateFromY(y: Float) {
                        val withinTrack = (y - topPaddingPx).coerceIn(0f, trackHeightPx)
                        onZoomChange(1.0 + (1f - withinTrack / trackHeightPx) * (maxZoom - 1.0))
                    }
                    down.consume()
                    updateFromY(down.position.y)
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            change.consume()
                            updateFromY(change.position.y)
                        }
                    } finally {
                        onInteractionEnd()
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = TvColors.surface.copy(alpha = 0.90f),
            border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline)
        ) {
            Column(
                Modifier.width(48.dp).padding(vertical = 10.dp, horizontal = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(Modifier.width(22.dp).height(216.dp)) {
                    Canvas(Modifier.fillMaxSize()) {
                        val cx = size.width / 2f
                        drawLine(
                            color = trackColor,
                            start = Offset(cx, 0f),
                            end = Offset(cx, size.height),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        for (level in 2..18 step 2) {
                            val y = size.height * (1f - (level - 1) / 17f)
                            val major = level % 4 == 0
                            drawLine(
                                color = tickColor,
                                start = Offset(cx - 2.dp.toPx(), y),
                                end = Offset(cx + (if (major) 7.dp.toPx() else 4.dp.toPx()), y),
                                strokeWidth = 1.dp.toPx(),
                                cap = StrokeCap.Round
                            )
                        }
                        val indicatorY = size.height * (1f - fraction)
                        drawCircle(
                            color = accentColor.copy(alpha = 0.24f),
                            radius = 6.5.dp.toPx(),
                            center = Offset(cx, indicatorY)
                        )
                        drawCircle(
                            color = accentColor,
                            radius = 3.5.dp.toPx(),
                            center = Offset(cx, indicatorY)
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    label,
                    color = TvColors.text,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun ActivityHeatLegend(bright: Boolean) {
    val colors = HeatStyle.activityLegendColors(bright).map { Color(it) }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = TvColors.surface.copy(alpha = 0.90f),
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .width(58.dp)
                    .height(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Brush.horizontalGradient(colors))
            )
            Spacer(Modifier.width(7.dp))
            Text("活动密度", color = TvColors.text, fontSize = 12.sp)
        }
    }
}

/** 地图图层入口：点击在普通 / 蜂窝图 / 热力图之间循环切换，不再弹出选择面板。 */
@Composable
private fun LayerButton(state: TvAppState) {
    val nextMode = when (state.heatMode) {
        HeatMode.OFF -> HeatMode.H3
        HeatMode.H3 -> HeatMode.GPS
        else -> HeatMode.OFF
    }
    TvPressSurface(
        onClick = { state.selectHeatMode(nextMode) },
        shape = CircleShape,
        color = TvColors.surface.copy(alpha = 0.88f),
        borderColor = TvColors.outline,
        modifier = Modifier
            .size(42.dp)
            .semantics { contentDescription = "图层选择" }
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(R.drawable.ic_layers),
                contentDescription = null,
                tint = TvColors.text,
                modifier = Modifier.size(21.dp)
            )
        }
    }
}

@Composable
private fun CompassButton(bearing: Float, onClick: () -> Unit) {
    TvPressSurface(
        onClick = onClick,
        shape = CircleShape,
        color = TvColors.surface.copy(alpha = 0.88f),
        borderColor = TvColors.outline,
        modifier = Modifier.size(42.dp)
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(22.dp).graphicsLayer { rotationZ = -bearing }) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                val h = size.minDimension * 0.46f
                val w = size.minDimension * 0.21f
                val north = Path().apply {
                    moveTo(cx, cy - h)
                    lineTo(cx + w, cy)
                    lineTo(cx - w, cy)
                    close()
                }
                val south = Path().apply {
                    moveTo(cx, cy + h)
                    lineTo(cx + w, cy)
                    lineTo(cx - w, cy)
                    close()
                }
                drawPath(south, Color(0xFF8FA3BF))
                drawPath(north, Color(0xFFFF6842))
                drawCircle(Color(0xFF141518), radius = size.minDimension * 0.085f, center = Offset(cx, cy))
            }
        }
    }
}

@Composable
private fun AttributionButton(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = TvColors.surface.copy(alpha = 0.88f),
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline),
        modifier = Modifier.size(42.dp)
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("!", color = TvColors.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun AttributionDialog(onDismiss: () -> Unit, onOpenUrl: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TvColors.surface2,
        titleContentColor = TvColors.text,
        textContentColor = TvColors.text2,
        shape = RoundedCornerShape(24.dp),
        title = { Text("地图数据与版权", fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("样式 JSON 与基础配置内置于 App；矢量瓦片由 OpenFreeMap 公共实例提供。", fontSize = 13.sp, color = TvColors.text2)
                AttributionLink("© OpenStreetMap contributors", "https://www.openstreetmap.org/copyright", onOpenUrl)
                AttributionLink("© OpenMapTiles · CC-BY 4.0", "https://openmaptiles.org", onOpenUrl)
                AttributionLink("© OpenFreeMap · 公共瓦片实例", "https://openfreemap.org", onOpenUrl)
                Text("中国行政探索边界：CTAmap v2.0 (2026)，CC BY 4.0；全球一级行政区：Natural Earth 1:10m Admin 1 v5.1.1（Public Domain）；均已简化并离线内置。", fontSize = 13.sp, color = TvColors.text2)
                AttributionLink("© CTAmap · CC BY 4.0", "https://doi.org/10.5281/zenodo.22179207", onOpenUrl)
                AttributionLink("© Natural Earth · Public Domain", "https://www.naturalearthdata.com", onOpenUrl)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = TvColors.accent) }
        }
    )
}

@Composable
private fun AttributionLink(label: String, url: String, onOpenUrl: (String) -> Unit) {
    Text(
        label,
        color = TvColors.accent,
        fontSize = 13.5.sp,
        modifier = Modifier.clickable { onOpenUrl(url) }.padding(vertical = 2.dp)
    )
}

/* ============================== Bottom Sheet ============================== */

@Composable
private fun BottomSheetPanel(state: TvAppState) {
    val drag = remember { mutableFloatStateOf(0f) }
    val statsScroll = rememberScrollState()
    val statsNestedScroll = remember {
        object : NestedScrollConnection {
            private var acc = 0f
            override fun onPostScroll(consumed: Offset, available: Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): Offset {
                if (!state.sheetExpanded) { acc = 0f; return Offset.Zero }
                // 展开状态下内容已滚到顶部继续下拉，或直接从顶部下拉：累计后收起面板
                if (available.y > 0f && statsScroll.value == 0) {
                    acc += available.y
                    if (acc > 42f) {
                        state.updateSheetExpanded(false)
                        acc = 0f
                    }
                    return Offset(0f, available.y)
                }
                acc = 0f
                return Offset.Zero
            }
        }
    }
    val arrowRotation by animateFloatAsState(
        targetValue = if (state.sheetExpanded) 180f else 0f,
        animationSpec = spring(dampingRatio = 0.8f, stiffness = 500f),
        label = "arrow"
    )

    LaunchedEffect(state.sheetExpanded) {
        if (state.sheetExpanded) state.ensureAdminIndex()
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = TvColors.surface.copy(alpha = 0.97f),
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline),
        shadowElevation = 18.dp
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            // 可拖拽头部：把手、摘要、按钮
            Column(
                Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragStart = { drag.floatValue = 0f },
                            onVerticalDrag = { change, amount ->
                                change.consume()
                                drag.floatValue += amount
                            },
                            onDragEnd = {
                                if (state.adminOn && state.adminSelection != null && drag.floatValue > 28f) {
                                    // 行政区划卡片优先通过下滑收起，再下一次下滑才收起统计面板
                                    state.clearAdminSelection()
                                } else if (state.sheetExpanded) {
                                    if (drag.floatValue > 28f) state.updateSheetExpanded(false)
                                } else {
                                    if (drag.floatValue < -24f) state.updateSheetExpanded(true)
                                }
                                drag.floatValue = 0f
                            },
                            onDragCancel = { drag.floatValue = 0f }
                        )
                    }
            ) {
                // 把手
                Box(
                    Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp).clickable { state.updateSheetExpanded(!state.sheetExpanded) },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier
                            .width(if (state.sheetExpanded) 28.dp else 38.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (state.sheetExpanded) TvColors.text3 else TvColors.surface4)
                    )
                }

                val adminSelection = state.adminSelection.takeIf { state.adminOn }
                var shownAdminSelection by remember { mutableStateOf<AdminSelection?>(null) }
                LaunchedEffect(adminSelection) {
                    if (adminSelection != null) shownAdminSelection = adminSelection
                }
                AnimatedVisibility(
                    visible = adminSelection != null,
                    enter = expandVertically(
                        animationSpec = spring(dampingRatio = 0.84f, stiffness = 320f),
                        expandFrom = Alignment.Top
                    ) + fadeIn(tween(220)),
                    exit = shrinkVertically(animationSpec = tween(160), shrinkTowards = Alignment.Top) + fadeOut(tween(120))
                ) {
                    shownAdminSelection?.let { selection ->
                        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 6.dp)) {
                            AdminSelectionCard(selection)
                        }
                    }
                }

                if (state.heatMode == HeatMode.PHOTO) PhotoHeatStatsBar(state)

                GlanceRow(state)

                ControlGrid(state, arrowRotation, onMoreClick = { state.updateSheetExpanded(!state.sheetExpanded) })

                Spacer(Modifier.height(8.dp))
            }

            AnimatedVisibility(
                visible = state.sheetExpanded,
                enter = expandVertically(
                    animationSpec = spring(dampingRatio = 0.88f, stiffness = 360f),
                    expandFrom = Alignment.Top
                ) + fadeIn(tween(180)),
                exit = shrinkVertically(animationSpec = tween(160), shrinkTowards = Alignment.Top) + fadeOut(tween(120))
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 352.dp)
                        .nestedScroll(statsNestedScroll)
                        .verticalScroll(statsScroll)
                        .padding(horizontal = 16.dp)
                        .padding(top = 4.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StatsContent(state)
                }
            }
        }
    }
}

@Composable
private fun PhotoHeatStatsBar(state: TvAppState) {
    val s = state.photoStats
    val scope = "当前视野 · " + state.timeFilterLabel
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = TvColors.surface2,
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 2.dp)
    ) {
        if (s.rawCount <= 0) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("当前视野内暂无照片", color = TvColors.text2, fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                Text(scope, color = TvColors.text3, fontSize = 11.sp)
            }
        } else {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${formatInt(s.rawCount)} 张照片", color = TvColors.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    Text(scope, color = TvColors.text3, fontSize = 11.sp)
                }
                Spacer(Modifier.height(2.dp))
                val first = s.earliestMs
                val last = s.latestMs
                val dateLine = when {
                    first == null || last == null -> "无拍摄时间"
                    formatDate(first) == formatDate(last) -> formatDate(first)
                    else -> "${formatDate(first)} – ${formatDate(last)}"
                }
                Text(dateLine, color = TvColors.text2, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun GlanceRow(state: TvAppState) {
    val s = state.stats
    val unitSystem = LocalUnitSystem.current
    // 首屏快照命中时统计已有值，直接显示，不再等本机全量加载完成
    val loading = state.initialLoading && s.totalPoints == 0
    Column(Modifier.fillMaxWidth()) {
        val tracker = state.gpsTracker
        if (tracker != null && tracker.trackingActive) {
            val pausedText = if (tracker.geofencePaused) "围栏暂停中" else null
            if (pausedText != null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(TvColors.accent))
                    Spacer(Modifier.width(7.dp))
                    Text(pausedText, color = TvColors.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            GlanceMetric(if (loading) "…" else formatInt(s.totalPoints), "记录", Modifier.weight(1f))
            GlanceMetric(if (loading) "…" else formatDistance(s.totalDistanceKm, unitSystem), if (isImperialUnit(unitSystem)) "mi" else "公里", Modifier.weight(1f))
            GlanceMetric(if (loading) "…" else formatInt(s.activeDays), "活跃天", Modifier.weight(1f))
            GlanceMetric(if (loading) "…" else formatInt(s.regionCount), "区域", Modifier.weight(1f))
        }
    }
}

@Composable
private fun GlanceMetric(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = TvColors.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(label, color = TvColors.text2, fontSize = 11.5.sp, modifier = Modifier.padding(top = 1.dp))
    }
}

@Composable
private fun ControlGrid(state: TvAppState, arrowRotation: Float, onMoreClick: () -> Unit) {
    var yearMenu by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelButton(
                label = if (state.playbackActive) "停止" else "回放",
                active = state.playbackActive,
                modifier = Modifier.weight(1f),
                icon = { tint ->
                    if (state.playbackActive) {
                        PauseGlyph(tint)
                    } else {
                        Icon(Icons.Filled.PlayArrow, null, tint = tint, modifier = Modifier.size(18.dp))
                    }
                },
                onClick = { state.togglePlayback() }
            )
            PanelButton(
                label = "探索",
                active = state.adminOn,
                modifier = Modifier.weight(1f),
                onClick = { state.toggleAdmin() }
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            YearFilterControl(state, yearMenu, { yearMenu = it }, Modifier.weight(1f))
            PanelButton(
                label = "更多",
                active = state.sheetExpanded,
                modifier = Modifier.weight(1f),
                trailing = { tint -> Icon(Icons.Filled.KeyboardArrowDown, null, tint = tint, modifier = Modifier.size(18.dp).rotate(arrowRotation)) },
                onClick = onMoreClick
            )
        }
    }
}

@Composable
private fun YearFilterControl(state: TvAppState, expanded: Boolean, onExpandedChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val today = LocalDate.now()
    val initialSelection = state.timeSelection
    val initialYear = when (initialSelection) {
        is TimeSelection.Year -> initialSelection.year
        is TimeSelection.Month -> initialSelection.year
        is TimeSelection.Day -> initialSelection.date.year
        TimeSelection.All -> today.year
    }
    var browseYear by remember(expanded) { mutableStateOf(initialYear) }
    var browseMonth by remember(expanded) {
        mutableStateOf(
            when (initialSelection) {
                is TimeSelection.Month -> initialSelection.month
                is TimeSelection.Day -> initialSelection.date.monthValue
                else -> if (initialYear == today.year) today.monthValue
                else state.timeOptions.months.firstOrNull { it.year == initialYear }?.monthValue ?: 1
            }
        )
    }
    val years = remember(state.yearOptions, today) {
        (state.yearOptions + today.year).distinct().sortedDescending()
    }
    val menuTimeOptions = if (expanded) state.timeOptions else null
    val monthsWithData = remember(menuTimeOptions) { menuTimeOptions?.months?.toSet() ?: emptySet() }
    val daysWithData = remember(menuTimeOptions) { menuTimeOptions?.days?.toSet() ?: emptySet() }
    fun defaultMonthFor(year: Int): Int {
        if (year == today.year) return today.monthValue
        monthsWithData.firstOrNull { it.year == year }?.let { return it.monthValue }
        return 1
    }
    fun monthAvailable(year: Int, month: Int): Boolean =
        YearMonth.of(year, month) in monthsWithData ||
            (year == today.year && month == today.monthValue)

    Box(modifier) {
        PanelButton(
            label = state.timeFilterLabel,
            // 仅日期弹窗展开时高亮；显示“今日/某月/某年”本身不持续着色
            active = expanded,
            modifier = Modifier.fillMaxWidth(),
            onClick = { onExpandedChange(true) }
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
            modifier = Modifier.width(292.dp)
        ) {
            // 维度页签
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TimeDimension.values().forEach { dim ->
                    val selected = state.timeDimension == dim
                    Surface(
                        onClick = { state.selectTimeDimension(dim) },
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) TvColors.accent else TvColors.surface3,
                        modifier = Modifier.weight(1f).height(34.dp)
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                dim.label,
                                color = if (selected) TvColors.onAccent else TvColors.text2,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(TvColors.outline))
            when (state.timeDimension) {
                TimeDimension.YEAR -> {
                    TimeFilterMenuItem(
                        label = "全部年份",
                        selected = state.timeSelection is TimeSelection.All,
                        onClick = { onExpandedChange(false); state.selectTimeSelection(TimeSelection.All) }
                    )
                    state.yearOptions.forEach { y ->
                        val sel = TimeSelection.Year(y)
                        TimeFilterMenuItem(
                            label = "${y}年",
                            selected = state.timeSelection == sel,
                            onClick = { onExpandedChange(false); state.selectTimeSelection(sel) }
                        )
                    }
                }
                TimeDimension.MONTH -> {
                    FilterYearChips(years, browseYear) { browseYear = it }
                    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
                        (1..12).toList().chunked(3).forEach { rowMonths ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                rowMonths.forEach { month ->
                                    val available = monthAvailable(browseYear, month)
                                    val selected = state.timeSelection == TimeSelection.Month(browseYear, month)
                                    FilterGridCell(
                                        label = "${month}月",
                                        selected = selected,
                                        enabled = available,
                                        modifier = Modifier.weight(1f).height(40.dp),
                                        onClick = {
                                            onExpandedChange(false)
                                            state.selectTimeSelection(TimeSelection.Month(browseYear, month))
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                TimeDimension.DAY -> {
                    FilterYearChips(years, browseYear) { year ->
                        browseYear = year
                        browseMonth = defaultMonthFor(year)
                    }
                    // 月份逐级选择：横向滚动，仅可选有数据（或当月）的月份
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        (1..12).forEach { month ->
                            val available = monthAvailable(browseYear, month)
                            FilterSmallPill(
                                label = "${month}月",
                                selected = browseMonth == month,
                                enabled = available,
                                onClick = { browseMonth = month }
                            )
                        }
                    }
                    // 日期网格：一 二 三 四 五 六 日
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("一", "二", "三", "四", "五", "六", "日").forEach { wd ->
                            Box(Modifier.weight(1f).height(22.dp), contentAlignment = Alignment.Center) {
                                Text(wd, color = TvColors.text3, fontSize = 10.5.sp)
                            }
                        }
                    }
                    val ym = YearMonth.of(browseYear, browseMonth)
                    val offset = ym.atDay(1).dayOfWeek.value - DayOfWeek.MONDAY.value
                    val cells: List<Int?> = List(offset) { null } + (1..ym.lengthOfMonth()).toList()
                    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp)) {
                        cells.chunked(7).forEach { week ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                week.forEach { day ->
                                    Box(Modifier.weight(1f).height(34.dp), contentAlignment = Alignment.Center) {
                                        if (day != null) {
                                            val date = LocalDate.of(browseYear, browseMonth, day)
                                            val available = date == today || date in daysWithData
                                            val selected = state.timeSelection == TimeSelection.Day(date)
                                            val bg = when {
                                                selected -> TvColors.accent
                                                available -> TvColors.surface3
                                                else -> Color.Transparent
                                            }
                                            val fg = when {
                                                selected -> TvColors.onAccent
                                                date == today -> TvColors.accent
                                                available -> TvColors.text
                                                else -> TvColors.text3
                                            }
                                            Surface(
                                                onClick = {
                                                    onExpandedChange(false)
                                                    state.selectTimeSelection(TimeSelection.Day(date))
                                                },
                                                enabled = available,
                                                shape = CircleShape,
                                                color = bg,
                                                border = if (date == today && !selected) BorderStroke(1.dp, TvColors.accent) else null,
                                                modifier = Modifier.size(32.dp)
                                            ) {
                                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                                    Text("$day", color = fg, fontSize = 12.sp, fontWeight = if (selected || date == today) FontWeight.SemiBold else FontWeight.Normal)
                                                }
                                            }
                                        }
                                    }
                                }
                                repeat(7 - week.size) { Box(Modifier.weight(1f).height(34.dp), contentAlignment = Alignment.Center) {} }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterYearChips(years: List<Int>, selectedYear: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        years.forEach { year ->
            FilterSmallPill(
                label = "${year}年",
                selected = selectedYear == year,
                enabled = true,
                onClick = { onSelect(year) }
            )
        }
    }
}

@Composable
private fun FilterSmallPill(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) TvColors.accent else TvColors.surface3,
        modifier = Modifier.height(32.dp)
    ) {
        Box(Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                color = when {
                    selected -> TvColors.onAccent
                    enabled -> TvColors.text2
                    else -> TvColors.text3
                },
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
        }
    }
}

@Composable
private fun FilterGridCell(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) TvColors.accent else TvColors.surface3,
        modifier = modifier
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                label,
                color = when {
                    selected -> TvColors.onAccent
                    enabled -> TvColors.text
                    else -> TvColors.text3
                },
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
        }
    }
}

@Composable
private fun TimeFilterMenuItem(label: String, selected: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Text(
                if (selected) "$label  ✓" else label,
                color = if (selected) TvColors.accent else TvColors.text,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
        },
        onClick = onClick
    )
}

@Composable
private fun PauseGlyph(tint: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(3.dp).height(12.dp).clip(RoundedCornerShape(1.dp)).background(tint))
        Box(Modifier.width(3.dp).height(12.dp).clip(RoundedCornerShape(1.dp)).background(tint))
    }
}

@Composable
private fun PanelButton(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    icon: (@Composable (Color) -> Unit)? = null,
    trailing: (@Composable (Color) -> Unit)? = null,
    onClick: () -> Unit
) {
    val bg by animateColorAsState(if (active) TvColors.accent else TvColors.surface2, tween(220), label = "btnBg")
    val fg by animateColorAsState(if (active) TvColors.onAccent else TvColors.text, tween(220), label = "btnFg")
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, spring(dampingRatio = 0.55f, stiffness = 650f), label = "press")
    Surface(
        onClick = onClick,
        interactionSource = interaction,
        shape = RoundedCornerShape(18.dp),
        color = bg,
        modifier = modifier.height(50.dp).graphicsLayer { scaleX = scale; scaleY = scale }
    ) {
        Box(Modifier.fillMaxSize().padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                color = fg,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 1
            )
            if (icon != null) Box(Modifier.align(Alignment.CenterStart)) { icon(fg) }
            if (trailing != null) Box(Modifier.align(Alignment.CenterEnd)) { trailing(fg) }
        }
    }
}

/* ============================== Stats Content ============================== */

@Composable
private fun StatsContent(state: TvAppState) {
    val s = state.stats
    val unitSystem = LocalUnitSystem.current
    val distUnit = distanceUnitLabel(unitSystem)
    val speedUnit = speedUnitLabel(unitSystem)
    if (state.allPoints.isEmpty()) {
        StatCard(title = "更多统计") {
            Text("还没有位置数据。导入 GPX / GeoJSON 后，这里会显示区域分布、常去地点与年度概览。", color = TvColors.text2, fontSize = 13.sp)
        }
        return
    }

    val isDay = state.timeSelection is TimeSelection.Day
    if (isDay) {
        // 日维度：数据概览不再单列（折叠前已展示记录/里程等），有用的统计并入时间轴卡片
        TimelineCard(state)
    } else {
        // 月度 / 年度 / 全部年份：保留数据概览；隐藏移动速度；常去地点放在区域分布、年度概览下面
        StatCard(title = "数据概览") {
            if (s.startTime != null && s.endTime != null) {
                InfoLine("时间范围", "${formatDate(s.startTime)} 至 ${formatDate(s.endTime)}")
            }
            InfoLine("有时间的记录", "${formatInt(s.timedPoints)} 条")
            if (s.untimedPoints > 0) InfoLine("离散点（无时间戳）", "${formatInt(s.untimedPoints)} 条")
            if (s.photoPoints > 0) InfoLine("照片定位点", "${formatInt(s.photoPoints)} 条")
            if (s.waypointPoints > 0) InfoLine("手动到访点", "${formatInt(s.waypointPoints)} 条")
            if (s.mostActiveDay != null) {
                InfoLine("最活跃一天", "${s.mostActiveDay.date} · ${formatDistance(s.mostActiveDay.distanceKm, unitSystem)} $distUnit")
            }
        }
    }

    // 区域分布（原有世界区域统计保持原样；中国省份复用同一个进度条组件）
    StatCard(title = "区域分布") {
        if (s.regions.isEmpty()) {
            Text("暂无区域数据", color = TvColors.text2, fontSize = 13.sp)
        } else {
            s.regions.take(4).forEach { r ->
                RegionProgressRow(
                    label = "${r.region} · ${r.subregion}",
                    value = "${formatInt(r.count)} 点 · ${"%.1f".format(Locale.US, r.percent)}%",
                    fraction = (r.percent / 100.0).toFloat()
                )
            }
        }
        ChinaProvinceStats(state)
    }

    // 年度概览
    if (s.years.isNotEmpty()) {
        StatCard(title = "年度概览") {
            s.years.sortedByDescending { it.year }.forEach { y ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { state.selectYear(y.year) }
                        .padding(vertical = 7.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("${y.year} 年", color = if (state.selectedYear == y.year) TvColors.accent else TvColors.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(76.dp))
                    Text("${formatInt(y.points)} 点 · ${formatDistance(y.distanceKm, unitSystem)} $distUnit · ${y.activeDays} 天", color = TvColors.text2, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
                    Text("查看", color = TvColors.accent, fontSize = 12.sp)
                }
            }
        }
    }

    if (!isDay) {
        // 常去地点：月度 / 年度 / 全部年份放在区域分布、年度概览之后
        StatCard(title = "常去地点 · ${formatLength(500.0, unitSystem)} ${lengthUnitLabel(unitSystem)} 聚类") {
            if (s.frequentPlaces.isEmpty()) {
                Text("暂无（同一区域访问至少 10 次后会出现在这里）", color = TvColors.text2, fontSize = 13.sp)
            } else {
                s.frequentPlaces.take(5).forEach { place ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { state.focusPlace(place.lat, place.lng, 13.5) }
                            .padding(vertical = 7.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.LocationOn, null, tint = TvColors.accent, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                place.name ?: formatCoord(place.lat, place.lng),
                                color = TvColors.text,
                                fontSize = 13.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (place.name != null) {
                                Text(formatCoord(place.lat, place.lng), color = TvColors.text3, fontSize = 11.sp)
                            }
                        }
                        Text("${formatInt(place.count)} 次", color = TvColors.accent, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
private fun TimelineCard(state: TvAppState) {
    val result = state.dayTimeline
    val unitSystem = LocalUnitSystem.current
    val distUnit = distanceUnitLabel(unitSystem)
    val speedUnit = speedUnitLabel(unitSystem)
    val s = state.stats
    StatCard(title = "时间轴") {
        val events = result?.events.orEmpty().filter { it is StayEvent || it is TripEvent }
        if (result == null || events.isEmpty()) {
            Text("当日暂无可分析的活动记录", color = TvColors.text2, fontSize = 13.sp)
        } else {
            val trips = result.trips
            val totalTripKm = trips.sumOf { it.distanceMeters } / 1000.0
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    buildString {
                        append("${result.stays.size} 个停留 · ${trips.size} 段行程")
                        if (trips.isNotEmpty()) append(" · ${formatDistance(totalTripKm, unitSystem)} $distUnit")
                    },
                    color = TvColors.text2,
                    fontSize = 11.5.sp,
                    modifier = Modifier.weight(1f)
                )
                if (state.selectedTimelineEventId != null) {
                    Text(
                        "取消选中",
                        color = TvColors.accent,
                        fontSize = 11.5.sp,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { state.selectTimelineEvent(null) }.padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }
            events.forEachIndexed { index, event ->
                if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(TvColors.outline))
                TimelineEventRow(
                    event = event,
                    selected = state.selectedTimelineEventId == event.id,
                    distUnit = distUnit,
                    speedUnit = speedUnit,
                    unitSystem = unitSystem,
                    onClick = { state.selectTimelineEvent(if (state.selectedTimelineEventId == event.id) null else event) }
                )
            }
            // 不参与时间轴分析的离散点/无时间点，在卡片底部用一行小字交代，不再占用独立“数据概览”
            val extras = ArrayList<String>()
            if (s.photoPoints > 0) extras.add("${formatInt(s.photoPoints)} 个照片定位点")
            if (s.waypointPoints > 0) extras.add("${formatInt(s.waypointPoints)} 个手动到访点")
            if (s.untimedPoints > 0) extras.add("${formatInt(s.untimedPoints)} 个无时间点")
            if (extras.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text("另含 ${extras.joinToString(" · ")}", color = TvColors.text3, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun TimelineEventRow(
    event: TimelineEvent,
    selected: Boolean,
    distUnit: String,
    speedUnit: String,
    unitSystem: String,
    onClick: () -> Unit
) {
    val bg = if (selected) TvColors.accentDim else Color.Transparent
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
            when (event) {
                is StayEvent -> {
                    val color = Color(android.graphics.Color.parseColor(TripPalette.placeHexFor(event.placeNumber)))
                    Box(
                        Modifier.size(24.dp).clip(CircleShape)
                            .background(color.copy(alpha = if (selected) 0.28f else 0.14f))
                            .border(1.5.dp, color.copy(alpha = 0.92f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("${event.placeNumber}", color = color, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                is TripEvent -> {
                    val color = Color(android.graphics.Color.parseColor(TripPalette.hexFor(event.tripNumber)))
                    Box(Modifier.size(9.dp).clip(CircleShape).background(color.copy(alpha = 0.78f)))
                }
                else -> Unit
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (event) {
                        is StayEvent -> "地点 ${event.placeNumber}"
                        is TripEvent -> "行程 ${event.tripNumber}"
                        else -> ""
                    },
                    color = TvColors.text,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    formatTimelineRange(event.startTime, event.endTime),
                    color = TvColors.text2,
                    fontSize = 11.sp
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                when (event) {
                    is StayEvent -> buildString {
                        append(formatTimelineDuration(event.durationMs))
                        if (event.linkedPhotos.isNotEmpty()) append(" · ${event.linkedPhotos.size} 张照片")
                    }
                    is TripEvent -> buildString {
                        append("${formatDistance(event.distanceMeters / 1000.0, unitSystem)} $distUnit")
                        append(" · ${formatTimelineDuration(event.durationMs)}")
                        append(" · 平均速度 ${formatSpeed(event.avgSpeedKmh, unitSystem)} $speedUnit")
                    }
                    else -> ""
                },
                color = TvColors.text2,
                fontSize = 11.5.sp
            )
        }
    }
}

private fun formatTimelineRange(startTime: Long, endTime: Long): String {
    val zone = ZoneId.systemDefault()
    val s = Instant.ofEpochMilli(startTime).atZone(zone)
    val e = Instant.ofEpochMilli(endTime).atZone(zone)
    val hm = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    return if (s.toLocalDate() == e.toLocalDate()) {
        "${s.format(hm)}–${e.format(hm)}"
    } else {
        val mdhm = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.US)
        "${s.format(mdhm)}–${e.format(mdhm)}"
    }
}

private fun formatTimelineDuration(ms: Long): String {
    val totalMinutes = (ms.coerceAtLeast(0L) / 60_000L)
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return when {
        hours > 0 && minutes > 0 -> "${hours}小时 ${minutes}分钟"
        hours > 0 -> "${hours}小时"
        minutes > 0 -> "${minutes}分钟"
        else -> "不足1分钟"
    }
}

/**
 * 复用现有「区域分布」进度条视觉：Column(vertical 4dp)、13sp 标签 + 12sp 数值、
 * 5dp 间距、5dp 高 999 圆角 surface3 背景 + accent2 填充，无动画。
 * 原有世界区域进度条与中国省份进度条均通过此组件绘制。
 */
@Composable
private fun RegionProgressRow(
    label: String,
    value: String,
    fraction: Float,
    modifier: Modifier = Modifier
) {
    Column(modifier.padding(vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                color = TvColors.text,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(value, color = TvColors.text2, fontSize = 12.sp)
        }
        Spacer(Modifier.height(5.dp))
        Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(999.dp)).background(TvColors.surface3)) {
            Box(
                Modifier
                    .fillMaxWidth(fraction.coerceIn(0.03f, 1f))
                    .height(5.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(TvColors.accent2)
            )
        }
    }
}

@Composable
private fun ChinaProvinceStats(state: TvAppState) {
    val summary = state.adminSummary
    Box(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 6.dp).height(1.dp).background(TvColors.outline))
    if (summary.chinaTotalUnits <= 0) {
        Text(
            if (state.adminIndexLoading) "正在加载行政区数据…" else "行政探索数据不可用",
            color = TvColors.text2, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp)
        )
        return
    }
    val china = summary.countryStats.firstOrNull { it.code == "CN" }
    val chinaPercent = china?.percent ?: 0.0
    Row(Modifier.fillMaxWidth().padding(bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("中国 · 已探索单元", color = TvColors.text, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        Text(
            "${formatInt(summary.chinaExploredUnits)}/${formatInt(summary.chinaTotalUnits)} · ${"%.1f".format(Locale.US, chinaPercent)}%",
            color = TvColors.accent2,
            fontSize = 12.sp
        )
    }
    Text(
        "部分探索 ${formatInt(summary.chinaPartialUnits)} · 完全探索 ${formatInt(summary.chinaFullUnits)} · 直接到访 ${formatInt(summary.chinaDirectCountyVisits)} 个县级单元",
        color = TvColors.text2,
        fontSize = 11.5.sp,
        modifier = Modifier.padding(bottom = 4.dp)
    )
    if (summary.chinaProvinceStats.isEmpty()) {
        Text("尚未探索中国行政单元", color = TvColors.text2, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))
    } else {
        summary.chinaProvinceStats.forEach { prov ->
            val fraction = if (prov.totalUnits > 0) prov.exploredUnits.toFloat() / prov.totalUnits else 0f
            RegionProgressRow(
                label = prov.name,
                value = "${prov.exploredUnits}/${prov.totalUnits} ${prov.unitLabel} · ${formatInt(prov.points)} 点",
                fraction = fraction
            )
        }
    }
    val others = summary.countryStats.filter { it.code != "CN" && it.exploredUnits > 0 }
    if (others.isNotEmpty()) {
        Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp).height(1.dp).background(TvColors.outline))
        val otherExplored = others.sumOf { it.exploredUnits }
        val otherTotal = others.sumOf { it.totalUnits }
        Row(Modifier.fillMaxWidth().padding(bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("其他国家和地区 · 已探索一级行政区", color = TvColors.text, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text("${formatInt(otherExplored)}/${formatInt(otherTotal)}", color = TvColors.accent2, fontSize = 12.sp)
        }
        others.forEach { c ->
            RegionProgressRow(
                label = c.nameZh,
                value = "${c.exploredUnits}/${c.totalUnits} ${c.unitLabel} · ${"%.1f".format(Locale.US, c.percent)}%",
                fraction = (c.percent / 100.0).toFloat()
            )
        }
    }
}

@Composable
private fun AdminSelectionCard(selection: AdminSelection) {
    StatCard(title = "${selection.provinceName} · ${selection.name}") {
        InfoLine(
            "状态",
            ExplorationConfig.explorationStateLabel(selection.state, selection.visitedChildren, selection.totalChildren)
        )
        if (selection.levelLabel.isNotBlank()) InfoLine("探索层级", selection.levelLabel)
        if (selection.visited) {
            InfoLine("到访", "${formatInt(selection.count)} 点 · ${formatInt(selection.days)} 天")
            val first = selection.firstTime
            val last = selection.lastTime
            when {
                first != null && last != null -> InfoLine("时间", "${formatDate(first)} 至 ${formatDate(last)}")
                first != null -> InfoLine("首次到访", formatDate(first))
                last != null -> InfoLine("最近到访", formatDate(last))
            }
        } else {
            Text("尚未探索，暂无轨迹或照片定位点", color = TvColors.text2, fontSize = 12.5.sp, modifier = Modifier.padding(vertical = 3.dp))
        }
    }
}

@Composable
private fun SpeedItem(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = TvColors.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        Text(label, color = TvColors.text2, fontSize = 11.5.sp)
    }
}

@Composable
private fun StatCard(title: String, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = TvColors.surface2,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(title, color = TvColors.text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = TvColors.text2, fontSize = 12.5.sp)
        Spacer(Modifier.weight(1f))
        Text(value, color = TvColors.text, fontSize = 12.5.sp, textAlign = TextAlign.End)
    }
}

/* ============================== Overlays ============================== */

@Composable
private fun CurrentLocationGlyph(color: Color, modifier: Modifier = Modifier.size(20.dp)) {
    Canvas(modifier) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val radius = size.minDimension * 0.34f
        val stroke = (size.minDimension * 0.10f).coerceAtLeast(1.5f)
        drawCircle(color, radius = radius, center = center, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
        drawCircle(color, radius = size.minDimension * 0.10f, center = center)
        drawLine(color, Offset(center.x, 0f), Offset(center.x, size.height * 0.16f), strokeWidth = stroke)
        drawLine(color, Offset(center.x, size.height * 0.84f), Offset(center.x, size.height), strokeWidth = stroke)
        drawLine(color, Offset(0f, center.y), Offset(size.width * 0.16f, center.y), strokeWidth = stroke)
        drawLine(color, Offset(size.width * 0.84f, center.y), Offset(size.width, center.y), strokeWidth = stroke)
    }
}

@Composable
private fun InfoPill(text: String) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = TvColors.surface.copy(alpha = 0.92f),
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline)
    ) {
        Row(Modifier.padding(horizontal = 13.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(TvColors.accent))
            Spacer(Modifier.width(7.dp))
            Text(text, color = TvColors.text, fontSize = 12.sp, maxLines = 1)
        }
    }
}

@Composable
private fun StaleLocationPill(modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = TvColors.surface.copy(alpha = 0.92f),
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline),
        modifier = modifier
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(TvColors.text2.copy(alpha = 0.75f)))
            Spacer(Modifier.width(6.dp))
            Text(localized("上次位置"), color = TvColors.text2, fontSize = 11.5.sp, maxLines = 1)
        }
    }
}

@Composable
fun TvToastPill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = TvColors.surface3.copy(alpha = 0.97f),
        border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline),
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite }
    ) {
        Text(
            text,
            color = TvColors.text,
            fontSize = 12.5.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)
        )
    }
}

@Composable
private fun LoadingOverlay(text: String) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            .clickable(enabled = true) { /* 加载中拦截点击 */ },
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = TvColors.accent, strokeWidth = 2.5.dp, modifier = Modifier.size(30.dp))
            Spacer(Modifier.height(12.dp))
            Text(text, color = TvColors.text2, fontSize = 13.sp)
        }
    }
}

@Composable
fun TvBusyOverlay(text: String) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f))
            .clickable(enabled = true) { /* 拦截操作 */ },
        contentAlignment = Alignment.Center
    ) {
        Surface(shape = RoundedCornerShape(22.dp), color = TvColors.surface2) {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(color = TvColors.accent, strokeWidth = 2.5.dp, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(14.dp))
                Text(text, color = TvColors.text, fontSize = 13.5.sp)
            }
        }
    }
}

/* ============================== Helpers ============================== */

@Composable
fun TvPressSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(18.dp),
    color: Color = TvColors.surface2,
    borderColor: Color? = null,
    content: @Composable () -> Unit
) {
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.975f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 650f),
        label = "pressScale"
    )
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interaction,
        shape = shape,
        color = color,
        border = borderColor?.let { androidx.compose.foundation.BorderStroke(1.dp, it) },
        modifier = modifier.graphicsLayer { scaleX = scale; scaleY = scale }
    ) {
        content()
    }
}

fun formatInt(n: Int): String = NumberFormat.getIntegerInstance(Locale.US).format(n)

fun formatCoord(lat: Double, lng: Double): String = String.format(Locale.US, "%.4f, %.4f", lat, lng)

private val shortDateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
private fun formatDate(ms: Long): String =
    Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().format(shortDateFmt)
