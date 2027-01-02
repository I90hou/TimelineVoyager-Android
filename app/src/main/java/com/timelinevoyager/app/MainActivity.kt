// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import com.timelinevoyager.app.ui.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.timelinevoyager.app.feature.GpsTrackerFeature
import com.timelinevoyager.app.ui.LocalAppLanguage
import com.timelinevoyager.app.ui.LocalUnitSystem
import com.timelinevoyager.app.ui.MapScreen
import com.timelinevoyager.app.ui.SettingsScreen
import com.timelinevoyager.app.ui.TvAppState
import com.timelinevoyager.app.ui.TvColors
import com.timelinevoyager.app.ui.TvTheme
import org.maplibre.android.MapLibre

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(applicationContext)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        setContent {
            val scope = rememberCoroutineScope()
            val appContext = LocalContext.current.applicationContext
            val state = remember { TvAppState(appContext, scope) }
            val lifecycleOwner = LocalLifecycleOwner.current
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (state.mapStyleKey) {
                "dark" -> true
                "bright" -> false
                else -> systemDark
            }
            LaunchedEffect(systemDark, state.mapStyleKey) { state.setSystemDark(systemDark) }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
            TvTheme(darkTheme = darkTheme) {
                CompositionLocalProvider(LocalAppLanguage provides state.languageTag, LocalUnitSystem provides state.unitSystem) {
                LaunchedEffect(Unit) { state.init() }
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            state.gpsTracker?.ensureOnOpen()
                            state.reframeOnAppOpen()
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }
                DisposableEffect(appContext) {
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(c: Context?, i: Intent?) {
                            when (i?.action) {
                                WorkScheduler.ACTION_LOCAL_TASK_DONE -> state.onLocalTaskDone(
                                    i.getStringExtra(WorkScheduler.EXTRA_DIRECTION) ?: WorkScheduler.DIRECTION_EXPORT,
                                    i.getBooleanExtra(WorkScheduler.EXTRA_OK, false),
                                    i.getBooleanExtra(WorkScheduler.EXTRA_CHANGED, false),
                                    i.getIntExtra(WorkScheduler.EXTRA_COUNT, 0),
                                    i.getStringExtra(WorkScheduler.EXTRA_MESSAGE) ?: ""
                                )
                                GpsTrackerFeature.STATUS_ACTION -> state.gpsTracker?.onStatusIntent(i)
                            }
                        }
                    }
                    ContextCompat.registerReceiver(
                        appContext, receiver,
                        IntentFilter().apply {
                            addAction(WorkScheduler.ACTION_LOCAL_TASK_DONE)
                            if (state.gpsTracker != null) addAction(GpsTrackerFeature.STATUS_ACTION)
                        },
                        ContextCompat.RECEIVER_NOT_EXPORTED
                    )
                    onDispose { runCatching { appContext.unregisterReceiver(receiver) } }
                }
                TvApp(state)
                }
            }
        }
    }
}

internal var debugState: TvAppState? = null

@Composable
fun TvApp(state: TvAppState) {
    SideEffect { debugState = state }
    var showSettings by remember { mutableStateOf(false) }
    var locateAfterPermission by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val gpsTracker = state.gpsTracker
    var showBackgroundGuide by remember { mutableStateOf(false) }
    var showBatteryGuide by remember { mutableStateOf(false) }
    val appSettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        gpsTracker?.ensureOnOpen()
        if (gpsTracker != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !gpsTracker.hasBackgroundLocationPermission()) {
                showBackgroundGuide = true
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !gpsTracker.isIgnoringBatteryOptimizations()) {
                showBatteryGuide = true
            }
        }
    }
    val batterySettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (gpsTracker != null && state.hasGpsPermission() && gpsTracker.hasBackgroundLocationPermission()) {
            gpsTracker.ensureOnOpen()
        }
    }
    val gpsPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true || grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true) {
            if (locateAfterPermission) state.locateCurrentLocation { }
            else gpsTracker?.start()
        } else state.showMessage("未授予位置权限，无法使用当前位置或 GPS 记录")
        if (gpsTracker != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !gpsTracker.hasBackgroundLocationPermission()) {
            showBackgroundGuide = true
        }
    }
    val permissionSetupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        gpsTracker?.ensureOnOpen()
        if (gpsTracker != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !gpsTracker.hasBackgroundLocationPermission()) {
                showBackgroundGuide = true
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !gpsTracker.isIgnoringBatteryOptimizations()) {
                showBatteryGuide = true
            }
        }
    }
    fun openAppSettings() {
        runCatching {
            appSettingsLauncher.launch(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            )
        }.onFailure { state.showMessage("无法打开系统应用设置") }
    }
    fun requestBatteryExemption() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                batterySettingsLauncher.launch(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                )
            }
        }.onFailure { state.showMessage("无法打开电池优化设置") }
    }
    LaunchedEffect(Unit) {
        if (gpsTracker == null) return@LaunchedEffect
        val needed = ArrayList<String>()
        if (!state.hasGpsPermission()) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !gpsTracker.hasNotificationPermission()) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionSetupLauncher.launch(needed.toTypedArray())
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !gpsTracker.hasBackgroundLocationPermission()) {
            showBackgroundGuide = true
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !gpsTracker.isIgnoringBatteryOptimizations()) {
            showBatteryGuide = true
        }
    }

    LaunchedEffect(state.geofenceReturnRequested) {
        if (state.geofenceReturnRequested) {
            showSettings = true
            state.consumeGeofenceReturnRequest()
        }
    }

    BackHandler(enabled = showSettings || state.geofencePickMode || state.sheetExpanded || state.playbackActive) {
        when {
            state.geofencePickMode -> {
                state.cancelGeofencePick()
                showSettings = true
            }
            showSettings -> {
                showSettings = false
                state.onSettingsClosed()
            }
            state.sheetExpanded -> state.sheetExpanded = false
            state.playbackActive -> state.stopPlayback()
        }
    }

    Box(Modifier.fillMaxSize().background(TvColors.bg)) {
        MapScreen(
            state,
            onOpenSettings = {
                if (state.geofencePickMode) state.cancelGeofencePick()
                showSettings = true
            },
            onRequestGpsPermission = { locateOnly ->
                locateAfterPermission = locateOnly
                gpsPermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            },
            onCancelGeofencePick = {
                state.cancelGeofencePick()
                showSettings = true
            }
        )

        AnimatedVisibility(
            visible = showSettings,
            enter = slideInHorizontally(tween(240)) { it } + fadeIn(tween(180)),
            exit = slideOutHorizontally(tween(200)) { it } + fadeOut(tween(140))
        ) {
            SettingsScreen(
                state,
                onClose = { showSettings = false; state.onSettingsClosed() },
                onHideForMapPick = { showSettings = false }
            )
        }

        if (showBackgroundGuide) {
            AlertDialog(
                onDismissRequest = { showBackgroundGuide = false },
                containerColor = TvColors.surface2,
                titleContentColor = TvColors.text,
                textContentColor = TvColors.text2,
                title = { Text("开启“始终允许”定位", fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
                text = { Text("为了锁屏和切到后台后仍能持续记录不漏点：打开设置 → 权限 → 位置信息 → 选择“始终允许”。", fontSize = 13.5.sp) },
                confirmButton = {
                    TextButton(onClick = { showBackgroundGuide = false; openAppSettings() }) {
                        Text("打开设置", color = TvColors.accent)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showBackgroundGuide = false }) { Text("稍后", color = TvColors.text2) }
                }
            )
        }
        if (showBatteryGuide) {
            AlertDialog(
                onDismissRequest = { showBatteryGuide = false },
                containerColor = TvColors.surface2,
                titleContentColor = TvColors.text,
                textContentColor = TvColors.text2,
                title = { Text("关闭后台省电限制", fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
                text = { Text("为保证锁屏后台持续定位：允许忽略电池优化（或把应用电池策略设为“不受限制”）。", fontSize = 13.5.sp) },
                confirmButton = {
                    TextButton(onClick = { showBatteryGuide = false; requestBatteryExemption() }) {
                        Text("去设置", color = TvColors.accent)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showBatteryGuide = false }) { Text("稍后", color = TvColors.text2) }
                }
            )
        }
    }
}
