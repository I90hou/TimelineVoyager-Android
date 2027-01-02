// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.ui

import com.timelinevoyager.app.feature.GpsTrackerFeature
import com.timelinevoyager.app.BackupInspection
import com.timelinevoyager.app.LocalAutoSync
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.timelinevoyager.app.BuildConfig
import com.timelinevoyager.app.WorkScheduler
import com.timelinevoyager.app.data.ExportFormat
import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.data.WebDavEntry
import com.timelinevoyager.app.diagnostics.AppLog
import com.timelinevoyager.app.domain.Band
import com.timelinevoyager.app.domain.LineRule
import com.timelinevoyager.app.domain.LineRules
import com.timelinevoyager.app.domain.SamplingZones
import com.timelinevoyager.app.domain.SpeedZone
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(state: TvAppState, onClose: () -> Unit, onHideForMapPick: () -> Unit = {}) {
    val subPage = state.settingsPage
    BackHandler(enabled = subPage != null && !state.geofencePickMode) {
        if (subPage == "geofence_edit") {
            state.closeGeofenceEditor()
            state.openSettingsPage("geofence")
        } else {
            state.openSettingsPage(null)
        }
    }

    Box(Modifier.fillMaxSize().background(TvColors.bg)) {
        AnimatedContent(
            targetState = subPage,
            transitionSpec = {
                (fadeIn(tween(200)) + slideInHorizontally(tween(220)) { it / 8 }) togetherWith
                    (fadeOut(tween(120)) + slideOutHorizontally(tween(160)) { -it / 12 })
            },
            label = "settingsPage"
        ) { page ->
            when (page) {
                null -> SettingsHome(state, onBack = onClose, onOpenPage = { state.openSettingsPage(it) })
                "impexp" -> ImportExportPage(state, onBack = { state.openSettingsPage(null) })
                "rules" -> RulesPage(state, onBack = { state.openSettingsPage(null) })
                "gps" -> state.gpsTracker?.let { tracker ->
                    GpsTrackingSettingsPage(tracker, onBack = { state.openSettingsPage(null) })
                } ?: SettingsHome(state, onBack = onClose, onOpenPage = { state.openSettingsPage(it) })
                "language" -> LanguageSettingsPage(state, onBack = { state.openSettingsPage(null) })
                "units" -> UnitSettingsPage(state, onBack = { state.openSettingsPage(null) })
                "geofence" -> GeofenceSettingsPage(
                    state = state,
                    onBack = { state.openSettingsPage(null) },
                    onAdd = { state.startNewGeofenceDraft() },
                    onEdit = { zone -> state.startEditGeofence(zone) }
                )
                "geofence_edit" -> {
                    val draft = state.geofenceEditor
                    if (draft != null) {
                        GeofenceEditorPage(
                            state = state,
                            draft = draft,
                            onBack = {
                                state.closeGeofenceEditor()
                                state.openSettingsPage("geofence")
                            },
                            onPickLocation = {
                                state.requestGeofenceMapPick()
                                onHideForMapPick()
                            }
                        )
                    } else {
                        GeofenceSettingsPage(
                            state = state,
                            onBack = { state.openSettingsPage(null) },
                            onAdd = { state.startNewGeofenceDraft() },
                            onEdit = { zone -> state.startEditGeofence(zone) }
                        )
                    }
                }
                "logs" -> LogsPage(state, onBack = { state.openSettingsPage(null) })
                else -> SettingsHome(state, onBack = onClose, onOpenPage = { state.openSettingsPage(it) })
            }
        }

        state.message?.let { msg ->
            TvToastPill(
                text = msg,
                onClick = state::dismissMessage,
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(horizontal = 18.dp).padding(top = 6.dp)
            )
        }
        state.busyText?.let { TvBusyOverlay(it) }
    }
}

/* ============================== Settings Home ============================== */

@Composable
private fun SettingsHome(state: TvAppState, onBack: () -> Unit, onOpenPage: (String) -> Unit) {
    var showClearConfirm by remember { mutableStateOf(false) }
    val summary = remember(state.allPoints, state.stats.totalPoints, state.selectedYear) { state.repo.summary() }
    val uriHandler = LocalUriHandler.current
    val ctx = LocalContext.current

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding()
    ) {
        PageHeader("设置", "${localizedBrand()} 原生版", onBack)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SectionLabel("数据")
            DataSummaryCard(summary)

            ActionCard(
                "导入导出",
                "格式导入 · 手动导出 · 自动备份"
            ) { onOpenPage("impexp") }

            SectionLabel("轨迹")
            val gpsTracker = state.gpsTracker
            if (gpsTracker != null) {
                ActionCard("地理围栏", "进入启用围栏后暂停保存 GPS 点") {
                    onOpenPage("geofence")
                }
                ActionCard("记录配置", "速度区间动态采样、静止识别与异常过滤") { onOpenPage("gps") }
            }
            ActionCard("轨迹连线", state.rule.describe()) { onOpenPage("rules") }

            SectionLabel("地图服务")
            MapServiceCard(state)

            SectionLabel("权限与后台")
            ActionCard("权限状态", state.permissionSummary()) {
                runCatching {
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
                }
            }
            if (gpsTracker != null) {
                ActionCard(
                    "电池优化",
                    if (gpsTracker.isIgnoringBatteryOptimizations()) "已设为不受限制，锁屏后台可持续定位"
                    else "当前受系统省电限制，建议设为不受限制"
                ) {
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !gpsTracker.isIgnoringBatteryOptimizations()) {
                            ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
                        } else {
                            ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }
                }
            }

            SectionLabel("语言与单位")
            ActionCard("语言", languageLabel(state.languageChoice)) { onOpenPage("language") }
            ActionCard("单位", unitLabel(state.unitSystem)) { onOpenPage("units") }

            Spacer(Modifier.height(8.dp))
            ActionCard(
                "清除本机数据",
                "清空本机保存的全部位置记录，无法恢复",
                danger = true
            ) { showClearConfirm = true }

            Spacer(Modifier.height(6.dp))
            Column(
                Modifier.fillMaxWidth()
                    .pointerInput(Unit) { detectTapGestures(onLongPress = { onOpenPage("logs") }) }
                    .padding(top = 18.dp, bottom = 26.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(localizedBrand(), color = TvColors.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp)
                Spacer(Modifier.height(5.dp))
                Text("你的足迹，一目了然", color = TvColors.text2, fontSize = 12.sp)
                Spacer(Modifier.height(11.dp))
                Text(
                    "GitHub",
                    color = TvColors.accent,
                    fontSize = 12.sp,
                    modifier = Modifier.clickable {
                        runCatching { uriHandler.openUri("https://github.com/I90hou/TimelineVoyager-Android") }
                    }.padding(vertical = 4.dp, horizontal = 8.dp)
                )
                Spacer(Modifier.height(2.dp))
                Text("GPL-3.0 开源 · 原生分支 · ${BuildConfig.VERSION_NAME}", color = TvColors.text3, fontSize = 11.sp)
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = TvColors.surface2,
            titleContentColor = TvColors.text,
            textContentColor = TvColors.text2,
            shape = RoundedCornerShape(24.dp),
            title = { Text("清除本机数据？", fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
            text = { Text("将清空本机保存的全部位置记录，且无法恢复。", fontSize = 13.5.sp) },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    state.clearAllData()
                }) { Text("清除", color = TvColors.danger) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消", color = TvColors.text2) }
            }
        )
    }
}

@Composable
private fun PageHeader(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.Filled.ArrowBack, contentDescription = localized("返回"), tint = TvColors.text)
        }
        Column(Modifier.padding(start = 2.dp).weight(1f)) {
            Text(title, color = TvColors.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, color = TvColors.text2, fontSize = 11.5.sp, lineHeight = 16.sp, maxLines = 2)
            }
        }
        trailing?.invoke()
    }
}

@Composable
private fun LogsPage(state: TvAppState, onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportedHint by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        preview = withContext(Dispatchers.IO) { AppLog.readPreview(ctx, 8000) }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            scope.launch {
                exporting = true
                val ok = withContext(Dispatchers.IO) { AppLog.exportTo(ctx, uri) }
                exporting = false
                exportedHint = if (ok) "导出完成，所选位置已生成 txt 日志文件" else "导出失败"
                state.showMessage(if (ok) "诊断日志已导出" else "日志导出失败")
            }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding()
    ) {
        PageHeader("诊断日志", "同步与异常记录 · 自动保留最近 7 天", onBack)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Surface(shape = RoundedCornerShape(20.dp), color = TvColors.surface) {
                Text(
                    "日志仅保存在本机 App 私有目录，用于记录定时任务调度与执行、导入导出和异常信息。超过 7 天的日志会在启动或跨天写入时自动清理。",
                    color = TvColors.text2,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.fillMaxWidth().padding(15.dp)
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
            Button(
                onClick = { exportLauncher.launch(AppLog.exportFileName()) },
                enabled = !exporting,
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = TvColors.accent,
                    contentColor = TvColors.onAccent,
                    disabledContainerColor = TvColors.surface2,
                    disabledContentColor = TvColors.text2
                ),
                modifier = Modifier.weight(1f).height(50.dp)
            ) {
                Text(if (exporting) "正在导出…" else "导出日志", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
            TextButton(
                onClick = {
                    val text = preview ?: "暂无诊断日志"
                    runCatching {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("TimelineVoyager logs", text))
                    }
                    state.showMessage("诊断日志已复制")
                },
                modifier = Modifier.height(50.dp)
            ) { Text("复制日志", color = TvColors.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
            }
            exportedHint?.let {
                Text(it, color = TvColors.text2, fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
            }
            Text(
                "最近日志预览",
                color = TvColors.text2,
                fontSize = 12.sp,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp)
            )
            Surface(shape = RoundedCornerShape(18.dp), color = TvColors.surface) {
                Box(
                    Modifier.fillMaxWidth().height(340.dp).verticalScroll(rememberScrollState()).padding(12.dp)
                ) {
                    Text(
                        preview ?: "正在读取…",
                        color = TvColors.text2,
                        fontSize = 10.5.sp,
                        lineHeight = 14.sp,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        color = TvColors.text2,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.4.sp,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 1.dp)
    )
}

@Composable
private fun DataSummaryCard(summary: com.timelinevoyager.app.data.DataSummary) {
    Surface(shape = RoundedCornerShape(22.dp), color = TvColors.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SummaryMetric("记录", formatInt(summary.pointCount), Modifier.weight(1f))
                SummaryMetric("文件", formatInt(summary.fileCount), Modifier.weight(1f))
                SummaryMetric("离散点", formatInt(summary.discreteCount), Modifier.weight(1f))
            }
            if (summary.timeStart != null && summary.timeEnd != null) {
                Spacer(Modifier.height(10.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(TvColors.surface3))
                Spacer(Modifier.height(9.dp))
                SmallLine("时间范围", "${TvAppState.formatDateTime(summary.timeStart).take(10)} 至 ${TvAppState.formatDateTime(summary.timeEnd).take(10)}")
            }
        }
    }
}

@Composable
private fun SummaryMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = TvColors.text, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
        Text(label, color = TvColors.text2, fontSize = 11.5.sp)
    }
}

@Composable
private fun SmallLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.5.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = TvColors.text2, fontSize = 12.sp)
        Spacer(Modifier.weight(1f))
        Text(value, color = TvColors.text, fontSize = 12.sp)
    }
}

@Composable
private fun ActionCard(title: String, subtitle: String, danger: Boolean = false, onClick: () -> Unit) {
    TvPressSurface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = TvColors.surface,
        borderColor = TvColors.outline,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = if (danger) TvColors.danger else TvColors.text, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(2.dp))
                Text(subtitle, color = TvColors.text2, fontSize = 12.sp, lineHeight = 17.sp)
            }
            Icon(
                Icons.Filled.KeyboardArrowDown,
                null,
                tint = TvColors.text3,
                modifier = Modifier.size(20.dp).rotate(-90f)
            )
        }
    }
}

@Composable
private fun MapServiceCard(state: TvAppState) {
    Surface(shape = RoundedCornerShape(22.dp), color = TvColors.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(7.dp).background(TvColors.accent, RoundedCornerShape(999.dp)))
                Spacer(Modifier.width(8.dp))
                Text("OpenMapTiles · OpenFreeMap", color = TvColors.text, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(5.dp))
            Text(
                "样式 JSON 与基础配置内置于 App；矢量瓦片来自 OpenFreeMap 公共实例，由 App 自动缓存。地图外观默认跟随系统暗色/亮色。",
                color = TvColors.text2, fontSize = 12.sp, lineHeight = 17.sp
            )
            Spacer(Modifier.height(11.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StyleChip("跟随系统", state.mapStyleKey == "system", Modifier.weight(1f)) { state.setMapStyle("system") }
                StyleChip("暗色", state.mapStyleKey == "dark", Modifier.weight(1f)) { state.setMapStyle("dark") }
                StyleChip("亮色", state.mapStyleKey == "bright", Modifier.weight(1f)) { state.setMapStyle("bright") }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "© OpenStreetMap contributors · © OpenMapTiles · © OpenFreeMap",
                color = TvColors.text3, fontSize = 11.sp, lineHeight = 15.sp
            )
        }
    }
}

private fun languageLabel(choice: String): String = when (choice) {
    "zh" -> "中文"
    "en" -> "English"
    else -> "跟随系统"
}

private fun unitLabel(system: String): String =
    if (system == UNIT_SYSTEM_IMPERIAL) "英制（mi、ft）" else "公制（km、m）"

@Composable
private fun ChoiceOptionCard(label: String, selected: Boolean, onClick: () -> Unit) {
    TvPressSurface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = TvColors.surface,
        borderColor = if (selected) TvColors.accent else TvColors.outline,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                label,
                color = if (selected) TvColors.accent else TvColors.text,
                fontSize = 15.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier.weight(1f)
            )
            if (selected) {
                Icon(Icons.Filled.Check, contentDescription = "已选择", tint = TvColors.accent, modifier = Modifier.size(19.dp))
            }
        }
    }
}

@Composable
private fun LanguageSettingsPage(state: TvAppState, onBack: () -> Unit) {
    val options = listOf("system" to "跟随系统", "zh" to "中文", "en" to "English")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding()) {
        PageHeader("语言", "界面显示语言", onBack)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            options.forEach { (value, label) ->
                ChoiceOptionCard(label, state.languageChoice == value) {
                    state.setLanguage(value)
                    onBack()
                }
            }
        }
    }
}

@Composable
private fun UnitSettingsPage(state: TvAppState, onBack: () -> Unit) {
    val options = listOf(
        UNIT_SYSTEM_METRIC to "公制（km、m）",
        UNIT_SYSTEM_IMPERIAL to "英制（mi、ft）"
    )
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding()) {
        PageHeader("单位", "距离与速度显示单位", onBack)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            options.forEach { (value, label) ->
                ChoiceOptionCard(label, state.unitSystem == value) {
                    state.selectUnitSystem(value)
                    onBack()
                }
            }
        }
    }
}

/* ============================== Geofence Pages ============================== */

@Composable
private fun GeofenceSettingsPage(
    state: TvAppState,
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (GeofenceZone) -> Unit
) {
    val unitSystem = LocalUnitSystem.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding()) {
        PageHeader(
            title = "地理围栏",
            subtitle = "进入启用围栏后暂停保存 GPS 点",
            onBack = onBack,
            trailing = {
                IconButton(onClick = onAdd) {
                    Icon(Icons.Filled.Add, contentDescription = "新建地理围栏", tint = TvColors.text)
                }
            }
        )
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = TvColors.surface,
                border = BorderStroke(1.dp, TvColors.outline)
            ) {
                Text(
                    "进入已启用并开启“区内暂停记录”的围栏后，连续定位确认会暂停保存 GPS 点；离开围栏后恢复记录并开启新的轨迹段。",
                    color = TvColors.text2,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp)
                )
            }
            if (state.geofences.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = TvColors.surface,
                    border = BorderStroke(1.dp, TvColors.outline)
                ) {
                    Text(
                        "还没有围栏。点击右上角 + 新建地理围栏。",
                        color = TvColors.text2,
                        fontSize = 13.sp,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 18.dp)
                    )
                }
            } else {
                state.geofences.forEach { zone ->
                    val status = when {
                        !zone.enabled -> "已关闭"
                        zone.pauseRecording -> "区内暂停记录"
                        else -> "仅显示"
                    }
                    ActionCard(
                        title = zone.name,
                        subtitle = "半径 ${formatLength(zone.radiusMeters.toDouble(), unitSystem)} ${lengthUnitLabel(unitSystem)} · $status"
                    ) { onEdit(zone) }
                }
            }
        }
    }
}

@Composable
private fun GeofenceEditorPage(
    state: TvAppState,
    draft: GeofenceEditorDraft,
    onBack: () -> Unit,
    onPickLocation: () -> Unit
) {
    val unitSystem = LocalUnitSystem.current
    var showDeleteConfirm by remember(draft.zoneId) { mutableStateOf(false) }
    val hasCenter = draft.lat != null && draft.lng != null
    val isNew = draft.zoneId == null
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding()) {
        PageHeader(
            title = if (isNew) "新建地理围栏" else "编辑地理围栏",
            subtitle = "修改后点击保存生效",
            onBack = onBack
        )
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp)
        ) {
            SectionLabel("常规")
            Surface(shape = RoundedCornerShape(20.dp), color = TvColors.surface, border = BorderStroke(1.dp, TvColors.outline)) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    RuleField(
                        label = "名称",
                        value = draft.name,
                        onChange = { value ->
                            state.updateGeofenceDraft { it.copy(name = value.take(40)) }
                        },
                        keyboardType = KeyboardType.Text
                    )
                    ToggleRow(
                        title = "启用",
                        subtitle = "关闭后围栏不参与进入判断与暂停记录",
                        checked = draft.enabled,
                        onChange = { checked ->
                            state.updateGeofenceDraft { it.copy(enabled = checked) }
                        }
                    )
                    ToggleRow(
                        title = "区内暂停记录",
                        subtitle = "进入围栏并经连续定位确认后暂停保存 GPS 点",
                        checked = draft.pauseRecording,
                        onChange = { checked ->
                            state.updateGeofenceDraft { it.copy(pauseRecording = checked) }
                        }
                    )
                }
            }

            SectionLabel("位置")
            Surface(shape = RoundedCornerShape(20.dp), color = TvColors.surface, border = BorderStroke(1.dp, TvColors.outline)) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Text(
                        if (hasCenter) String.format(Locale.US, "%.5f, %.5f", draft.lat, draft.lng) else "尚未选择中心点",
                        color = if (hasCenter) TvColors.accent else TvColors.text2,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        if (hasCenter) "当前为围栏中心坐标；可在地图上重新选择。" else "需要在地图上选择围栏中心点后才能保存。",
                        color = TvColors.text3,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp
                    )
                    Button(
                        onClick = onPickLocation,
                        enabled = !state.geofenceSaving,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp)
                    ) { Text(if (hasCenter) "在地图上重新选择" else "在地图上选择中心点") }
                }
            }

            SectionLabel("半径")
            Surface(shape = RoundedCornerShape(20.dp), color = TvColors.surface, border = BorderStroke(1.dp, TvColors.outline)) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("围栏半径", color = TvColors.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "${formatLength(draft.radiusMeters.toDouble(), unitSystem)} ${lengthUnitLabel(unitSystem)}",
                        color = TvColors.accent,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Slider(
                        value = draft.radiusMeters.toFloat(),
                        onValueChange = { raw ->
                            state.updateGeofenceDraft { it.copy(radiusMeters = raw.roundToInt().coerceIn(30, 2000)) }
                        },
                        valueRange = 30f..2000f
                    )
                    Text("拖动滑块调整半径，范围 30–2000 米。", color = TvColors.text3, fontSize = 11.5.sp)
                }
            }

            Button(
                onClick = { state.saveGeofenceDraft() },
                enabled = hasCenter && !state.geofenceSaving,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp)
            ) { Text(if (state.geofenceSaving) "保存中…" else "保存") }

            if (isNew) {
                Text("保存后会出现在地理围栏列表中，可随时修改名称、位置和半径。", color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp)
            } else {
                Spacer(Modifier.height(4.dp))
                TextButton(
                    onClick = { showDeleteConfirm = true },
                    enabled = !state.geofenceSaving,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("删除围栏", color = TvColors.danger) }
            }
            Spacer(Modifier.height(12.dp))
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = TvColors.surface2,
            titleContentColor = TvColors.text,
            textContentColor = TvColors.text2,
            shape = RoundedCornerShape(24.dp),
            title = { Text("删除围栏？", fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "删除“${draft.name.trim().ifBlank { "未命名围栏" }}”后，该围栏范围和区内暂停记录规则都会移除。",
                    fontSize = 13.5.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    state.deleteGeofenceDraft()
                }) { Text("删除", color = TvColors.danger) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消", color = TvColors.text2) }
            }
        )
    }
}

@Composable
private fun StyleChip(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    TvPressSurface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (selected) TvColors.accent else TvColors.surface2,
        borderColor = if (selected) TvColors.accent else TvColors.outline,
        modifier = modifier
    ) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
            Text(label, color = if (selected) TvColors.onAccent else TvColors.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/* ============================== Sync & Backup Hub ============================== */

@Composable
private fun ImportExportPage(state: TvAppState, onBack: () -> Unit) {
    val version = state.localIoVersion
    val summary = remember(version, state.allPoints, state.stats.totalPoints, state.selectedYear) { state.repo.summary() }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) state.importUris(uris)
    }
    var restoreCandidate by remember { mutableStateOf<Pair<android.net.Uri, BackupInspection>?>(null) }
    val restoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            state.inspectBackupUri(uri) { inspection -> restoreCandidate = uri to inspection }
        }
    }

    var manualIncludeLocations by remember { mutableStateOf(true) }
    var manualIncludeConfig by remember { mutableStateOf(false) }
    var manualFormat by remember { mutableStateOf(ExportFormat.JSON) }
    var pendingManual by remember { mutableStateOf<PendingExport?>(null) }
    var pendingFolderStamp by remember { mutableStateOf<String?>(null) }

    // 单文件导出（只选位置数据或只选配置数据时）
    val manualPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pending = pendingManual
        pendingManual = null
        if (result.resultCode == Activity.RESULT_OK && result.data?.data != null && pending != null) {
            val uri = result.data!!.data!!
            if (pending.kind == "config") state.exportConfigTo(uri)
            else state.exportTo(uri, pending.format, pending.mode)
        }
    }
    // 两项都选：只选择一个文件夹，在同一个文件夹中写入位置文件与配置文件
    val manualFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val stamp = pendingFolderStamp
        pendingFolderStamp = null
        if (result.resultCode == Activity.RESULT_OK && result.data?.data != null && stamp != null) {
            state.exportBothToFolder(result.data!!.data!!, manualFormat, stamp, result.data?.flags ?: 0)
        }
    }

    val exportFolderUri = remember(version) { state.settings.localExportFolderUri }
    val exportFolderName = remember(version) {
        state.settings.localExportFolderName.ifBlank { if (exportFolderUri.isBlank()) "未选择" else "已选择" }
    }
    val exportBackend = remember(version) { state.settings.localExportBackend }
    val savedWebDavUrl = remember(version) { state.settings.webDavUrl }
    val remoteExportPath = remember(version) { state.settings.webDavExportFolderPath }
    val webDavStatus = remember(version) { state.settings.webDavStatus }

    // 输入草稿不随 localIoVersion 重置：保存 WebDAV 配置或切换来源时不会丢掉尚未保存的计划时间等输入
    var webDavUrl by remember { mutableStateOf(state.settings.webDavUrl) }
    var webDavUser by remember { mutableStateOf(state.settings.webDavUsername) }
    var webDavPass by remember { mutableStateOf(state.settings.webDavPassword) }

    // WebDAV 云端导出目录选择弹窗
    var pickerOpen by remember { mutableStateOf(false) }
    var pickerPath by remember { mutableStateOf("/") }
    var pickerEntries by remember { mutableStateOf<List<WebDavEntry>>(emptyList()) }
    var pickerLoading by remember { mutableStateOf(false) }
    var pickerError by remember { mutableStateOf<String?>(null) }
    var pickerReload by remember { mutableStateOf(0) }
    LaunchedEffect(pickerOpen, pickerPath, pickerReload) {
        if (!pickerOpen) return@LaunchedEffect
        val requestedPath = pickerPath
        pickerLoading = true
        pickerError = null
        state.listWebDavEntries(requestedPath) { result ->
            if (!pickerOpen || pickerPath != requestedPath) return@listWebDavEntries
            pickerLoading = false
            result.onSuccess { entries ->
                pickerEntries = entries.filter { it.isDirectory }.sortedBy { it.name.lowercase(Locale.ROOT) }
            }.onFailure { t ->
                pickerEntries = emptyList()
                pickerError = t.message ?: "读取云端目录失败"
            }
        }
    }

    var exportFreq by remember { mutableStateOf(state.settings.localExportFreq) }
    var exportTime by remember { mutableStateOf(WorkScheduler.formatTime(state.settings.localExportTime)) }
    var exportWeekday by remember { mutableStateOf(state.settings.localExportWeekday) }
    var exportMonthDay by remember { mutableStateOf(state.settings.localExportMonthDay.coerceIn(1, 28).toString()) }
    var exportFormat by remember {
        mutableStateOf(state.settings.localExportFormat.takeIf { it in ExportFormat.ALL } ?: ExportFormat.JSON)
    }

    val weekOptions = listOf(
        Calendar.MONDAY to "周一", Calendar.TUESDAY to "周二", Calendar.WEDNESDAY to "周三",
        Calendar.THURSDAY to "周四", Calendar.FRIDAY to "周五", Calendar.SATURDAY to "周六", Calendar.SUNDAY to "周日"
    )

    val exportFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val uri = data?.data
            if (uri != null) state.bindLocalExportFolder(uri, data.flags)
        }
    }

    fun launchManualExport() {
        if (state.busyText != null) return
        if (!manualIncludeLocations && !manualIncludeConfig) {
            state.showMessage("请至少选择位置数据或配置数据")
            return
        }
        if (manualIncludeLocations && summary.pointCount <= 0) {
            state.showMessage("没有可导出的位置数据")
            return
        }
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.US).format(LocalDateTime.now())
        when {
            manualIncludeLocations && manualIncludeConfig -> {
                pendingFolderStamp = stamp
                manualFolderPicker.launch(folderPickerIntent())
            }
            manualIncludeLocations -> {
                pendingManual = PendingExport(manualFormat, ExportFormat.MODE_FULL, "location", false, stamp)
                manualPicker.launch(exportIntent(manualFormat, "location", stamp))
            }
            else -> {
                pendingManual = PendingExport("json", ExportFormat.MODE_FULL, "config", false, stamp)
                manualPicker.launch(exportIntent("json", "config", stamp))
            }
        }
    }

    val statusText: String
    val statusColor: androidx.compose.ui.graphics.Color
    when {
        savedWebDavUrl.isBlank() -> {
            statusText = "未配置"
            statusColor = TvColors.text3
        }
        webDavStatus == "connected" -> {
            statusText = "已连接"
            statusColor = TvColors.success
        }
        webDavStatus == "disconnected" -> {
            statusText = "已断开"
            statusColor = TvColors.danger
        }
        else -> {
            statusText = "未连接"
            statusColor = TvColors.text3
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding()) {
        PageHeader("导入导出", "格式导入 · 手动导出 · 定时导出", onBack)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SectionLabel("手动导入")
            ActionCard(
                "导入位置文件",
                "GPX / KML / TCX / GeoJSON / JSON / CSV · 多选 · 增量合并，重复记录跳过"
            ) { importLauncher.launch(arrayOf("*/*")) }
            ActionCard(
                "备份恢复",
                "预览完整备份的记录数、类型、时间范围与 SHA-256 校验结果；确认前不修改数据，恢复前自动备份当前数据库"
            ) { restoreLauncher.launch(arrayOf("application/json", "application/octet-stream", "*/*")) }

            SectionLabel("手动导出")
            Surface(shape = RoundedCornerShape(20.dp), color = TvColors.surface) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("导出内容", color = TvColors.text3, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StyleChip("位置数据", manualIncludeLocations, Modifier.weight(1f)) {
                            if (manualIncludeLocations && !manualIncludeConfig) {
                                state.showMessage("至少保留一项导出内容")
                            } else manualIncludeLocations = !manualIncludeLocations
                        }
                        StyleChip("配置数据", manualIncludeConfig, Modifier.weight(1f)) {
                            if (manualIncludeConfig && !manualIncludeLocations) {
                                state.showMessage("至少保留一项导出内容")
                            } else manualIncludeConfig = !manualIncludeConfig
                        }
                    }
                    if (manualIncludeLocations) {
                        FormatDropdown(
                            label = "位置数据格式",
                            selected = manualFormat,
                            onSelect = { f -> manualFormat = f }
                        )
                        Text(
                            manualExportDescription(manualFormat, ExportFormat.MODE_FULL, summary.pointCount, 0),
                            color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp
                        )
                    } else {
                        Text(
                            "本次仅导出配置数据，固定为 JSON 文件。",
                            color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp
                        )
                    }
                    if (manualIncludeConfig && manualIncludeLocations) {
                        Text(
                            "配置数据导出为 TimelineVoyager-config-时间.json，包含应用设置、轨迹规则、采样配置与地理围栏；不含位置记录和 WebDAV 密码。",
                            color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp
                        )
                    }
                    Text(
                        if (manualIncludeLocations && manualIncludeConfig) {
                            "位置数据文件名为 TimelineVoyager-location-时间，配置数据为 TimelineVoyager-config-时间；两项都选时只需选择一个文件夹，两份文件会一起保存在该文件夹内。"
                        } else {
                            "位置数据文件名为 TimelineVoyager-location-时间，配置数据为 TimelineVoyager-config-时间。"
                        },
                        color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp
                    )
                    Button(
                        onClick = { launchManualExport() },
                        enabled = (manualIncludeLocations || manualIncludeConfig) &&
                            (!manualIncludeLocations || summary.pointCount > 0) && state.busyText == null,
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TvColors.accent, contentColor = TvColors.onAccent),
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        Text(
                            when {
                                manualIncludeLocations && manualIncludeConfig -> "选择文件夹并导出"
                                manualIncludeLocations -> "选择位置并导出"
                                else -> "选择位置并导出配置"
                            },
                            fontSize = 14.sp, fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            SectionLabel("WebDAV 云端")
            Surface(shape = RoundedCornerShape(20.dp), color = TvColors.surface) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "供导出计划选择云端目录。支持 Nextcloud、坚果云及标准 WebDAV 服务；建议使用 HTTPS，HTTP 仅限可信局域网。",
                        color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp
                    )
                    TvTextField(
                        label = "WebDAV 服务器地址",
                        value = webDavUrl,
                        onChange = { webDavUrl = it },
                        placeholder = "https://dav.example.com/dav/",
                        keyboardType = KeyboardType.Uri
                    )
                    TvTextField(label = "用户名", value = webDavUser, onChange = { webDavUser = it })
                    TvTextField(
                        label = "密码 / 应用密码",
                        value = webDavPass,
                        onChange = { webDavPass = it },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardType = KeyboardType.Password
                    )
                    SyncInfoRow("连接状态", statusText, statusColor)
                    Button(
                        onClick = {
                            state.saveWebDavConfig(webDavUrl, webDavUser, webDavPass)
                            state.testWebDavConnection { }
                        },
                        enabled = state.busyText == null && webDavUrl.isNotBlank(),
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TvColors.surface2, contentColor = TvColors.text),
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text("保存并测试连接", fontSize = 13.sp, fontWeight = FontWeight.Medium) }
                    Text(
                        "账号与密码只保存在本机，不写入手动导出的配置文件，也不随配置数据导出。",
                        color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp
                    )
                }
            }

            SectionLabel("定时任务")
            Text(
                "后台任务由系统统一调度，可能因省电策略适当延后；任务状态会记录计划时间、实际开始时间与完成时间。",
                color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(horizontal = 6.dp)
            )

            Surface(shape = RoundedCornerShape(20.dp), color = TvColors.surface) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ScheduleEditor(
                        title = "导出计划",
                        description = "定时将本地数据以完整快照导出到本地文件夹或 WebDAV 云端目录；每次写入其下 TimelineVoyagerBackup 子文件夹。",
                        freq = exportFreq, onFreq = { exportFreq = it },
                        time = exportTime, onTime = { exportTime = it },
                        weekday = exportWeekday, onWeekday = { exportWeekday = it },
                        monthDay = exportMonthDay, onMonthDay = { exportMonthDay = it },
                        weekOptions = weekOptions
                    )
                    SectionLabel("导出目标")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StyleChip("本地文件夹", exportBackend == "local", Modifier.weight(1f)) {
                            state.setExportBackend("local")
                        }
                        StyleChip("WebDAV 云端", exportBackend == "webdav", Modifier.weight(1f)) {
                            state.setExportBackend("webdav")
                        }
                    }
                    FormatDropdown(
                        label = "定时导出格式",
                        selected = exportFormat,
                        onSelect = { f ->
                            if (exportFormat != f) {
                                exportFormat = f
                                state.setLocalExportFormat(f, ExportFormat.MODE_FULL)
                            }
                        }
                    )
                    Text(
                        "每次导出都会生成一份独立的完整快照；JSON 快照包含记录数与 SHA-256 摘要，写入后自动回读校验。",
                        color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp
                    )
                    Text(
                        "导出时会自动在所选位置中创建 TimelineVoyagerBackup 子文件夹，并按时间生成新文件。",
                        color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp
                    )
                    if (exportBackend == "webdav") {
                        SyncInfoRow("WebDAV 服务器", savedWebDavUrl.ifBlank { "未配置" })
                        SyncInfoRow("当前云端导出目录", if (remoteExportPath.isBlank()) "未选择" else remoteExportPath)
                    } else {
                        SyncInfoRow("当前本地导出文件夹", exportFolderName)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (exportBackend == "webdav") {
                            Button(
                                onClick = {
                                    if (webDavUrl.isBlank()) {
                                        state.showMessage("请先在上方填写 WebDAV 服务器地址")
                                    } else {
                                        val sameUrl = webDavUrl.trim() == savedWebDavUrl
                                        state.saveWebDavConfig(webDavUrl, webDavUser, webDavPass)
                                        pickerEntries = emptyList()
                                        pickerError = null
                                        pickerPath = if (sameUrl) remoteExportPath.ifBlank { "/" } else "/"
                                        pickerOpen = true
                                    }
                                },
                                shape = RoundedCornerShape(18.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = TvColors.surface2, contentColor = TvColors.text),
                                modifier = Modifier.weight(1f).height(46.dp)
                            ) { Text("选择云端目录", fontSize = 13.sp, fontWeight = FontWeight.Medium) }
                        } else {
                            Button(
                                onClick = { exportFolderPicker.launch(folderPickerIntent()) },
                                shape = RoundedCornerShape(18.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = TvColors.surface2, contentColor = TvColors.text),
                                modifier = Modifier.weight(1f).height(46.dp)
                            ) { Text("选择导出文件夹", fontSize = 13.sp, fontWeight = FontWeight.Medium) }
                        }
                        val exportReady = if (exportBackend == "webdav") WorkScheduler.hasTarget(state.settings) else exportFolderUri.isNotBlank()
                        Button(
                            onClick = { state.localExportNow() },
                            enabled = exportReady && state.busyText == null,
                            shape = RoundedCornerShape(18.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = TvColors.accent, contentColor = TvColors.onAccent),
                            modifier = Modifier.weight(1f).height(46.dp)
                        ) { Text("立即导出", fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
                    }
                    TaskStatusLines(
                        plannedAt = state.settings.localExportPlannedAt,
                        startedAt = state.settings.localExportStartedAt,
                        finishedAt = state.settings.localExportLastAt,
                        result = state.settings.localExportLastResult,
                        message = state.settings.localExportLastMessage
                    )
                }
            }

            Button(
                onClick = {
                    val normalizedExportTime = exportTime.trim()
                    if (exportFreq != "off") {
                        if (exportBackend == "webdav") {
                            if (savedWebDavUrl.isBlank()) {
                                state.showMessage("请先配置 WebDAV 连接")
                                return@Button
                            }
                            if (remoteExportPath.isBlank()) {
                                state.showMessage("请先选择云端导出目录")
                                return@Button
                            }
                        } else if (exportFolderUri.isBlank()) {
                            state.showMessage("请先选择导出文件夹")
                            return@Button
                        }
                    }
                    if (exportFreq != "off" && !WorkScheduler.isValidTime(normalizedExportTime)) {
                        state.showMessage("导出时间格式应为 HH:mm，例如 09:00")
                        return@Button
                    }
                    val exportDay = exportMonthDay.toIntOrNull()?.coerceIn(1, 28) ?: 1
                    state.saveLocalPlan(exportFreq, normalizedExportTime, exportWeekday, exportDay)
                    exportMonthDay = exportDay.toString()
                    exportTime = WorkScheduler.formatTime(normalizedExportTime)
                    state.showMessage("定时计划已保存")
                },
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = TvColors.accent, contentColor = TvColors.onAccent),
                modifier = Modifier.fillMaxWidth().height(50.dp)
            ) { Text("保存计划", fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }

            Spacer(Modifier.height(18.dp))
        }
    }

    restoreCandidate?.let { pair ->
        val uri = pair.first
        val inspection = pair.second
        val preview = inspection.preview
        AlertDialog(
            onDismissRequest = { restoreCandidate = null },
            containerColor = TvColors.surface2,
            titleContentColor = TvColors.text,
            textContentColor = TvColors.text2,
            shape = RoundedCornerShape(24.dp),
            title = { Text(if (preview == null || !inspection.ok) "无法恢复此备份" else "确认从完整备份恢复？", fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                if (preview == null || !inspection.ok) {
                    Text("校验失败：${inspection.error.ifBlank { "未知错误" }}\n本地数据未修改。", fontSize = 13.5.sp, lineHeight = 19.sp)
                } else {
                    val kinds = preview.kindCounts.entries.joinToString(" / ") { "${it.key} ${it.value}" }
                    Text(
                        "导出时间：${preview.exportedAt ?: "未知"}\n" +
                            "记录数：${formatInt(preview.total)} 条" + if (preview.total == 0 && summary.pointCount > 0) "（空备份，将清空当前 ${formatInt(summary.pointCount)} 条数据）" else "" + "\n" +
                            "类型：${kinds.ifBlank { "—" }}\n" +
                            "时间范围：${formatTimestamp(preview.timeStart)} ~ ${formatTimestamp(preview.timeEnd)}\n" +
                            "原始备份版本：v${preview.version} · ${preview.scope}\n" +
                            "完整性：${preview.integrityNote}\n" +
                            "恢复将整体替换本地数据（保留来源、时间、类型、分段与元数据），并在替换前自动备份当前数据库。",
                        fontSize = 13.sp, lineHeight = 18.sp
                    )
                }
            },
            confirmButton = {
                if (preview != null && inspection.ok) {
                    TextButton(onClick = {
                        restoreCandidate = null
                        state.restoreBackupUri(uri, allowEmptySnapshot = preview.total == 0)
                    }) { Text(if (preview.total == 0) "确认清空并恢复" else "恢复并替换", color = TvColors.accent) }
                }
            },
            dismissButton = { TextButton(onClick = { restoreCandidate = null }) { Text("取消", color = TvColors.text2) } }
        )
    }

    if (pickerOpen) {
        WebDavDirectoryDialog(
            title = "选择云端导出目录",
            path = pickerPath,
            entries = pickerEntries,
            loading = pickerLoading,
            error = pickerError,
            onPathChange = { pickerPath = it },
            onRefresh = { pickerReload++ },
            onSelect = {
                state.setWebDavExportFolder(pickerPath)
                pickerOpen = false
            },
            onDismiss = { pickerOpen = false }
        )
    }
}

@Composable
private fun WebDavDirectoryDialog(
    title: String,
    path: String,
    entries: List<WebDavEntry>,
    loading: Boolean,
    error: String?,
    onPathChange: (String) -> Unit,
    onRefresh: () -> Unit,
    onSelect: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TvColors.surface2,
        titleContentColor = TvColors.text,
        textContentColor = TvColors.text2,
        shape = RoundedCornerShape(24.dp),
        title = { Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.fillMaxWidth().height(340.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("当前目录：${if (path == "/") "根目录" else path}", color = TvColors.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onPathChange(parentWebDavPath(path)) }, enabled = path != "/") { Text("上一级", color = if (path != "/") TvColors.accent else TvColors.text3) }
                    TextButton(onClick = onRefresh) { Text("刷新", color = TvColors.accent) }
                }
                when {
                    loading -> Text("正在读取云端目录…", color = TvColors.text2, fontSize = 13.sp)
                    !error.isNullOrBlank() -> Text("读取云端目录失败：$error", color = TvColors.danger, fontSize = 13.sp, lineHeight = 18.sp)
                    entries.isEmpty() -> Text("当前目录下没有子目录，可直接选择当前目录。", color = TvColors.text3, fontSize = 12.5.sp, lineHeight = 18.sp)
                    else -> entries.forEach { entry ->
                        TvPressSurface(
                            onClick = { onPathChange(entry.path) },
                            shape = RoundedCornerShape(14.dp),
                            color = TvColors.surface,
                            borderColor = TvColors.outline,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(entry.name, color = TvColors.text, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                                Text("进入", color = TvColors.text3, fontSize = 12.sp)
                            }
                        }
                    }
                }
                if (!error.isNullOrBlank()) {
                    Text("可点“刷新”重试，或返回上一级。", color = TvColors.text3, fontSize = 11.5.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = onSelect) { Text("选择当前目录", color = TvColors.accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = TvColors.text2) } }
    )
}

private fun parentWebDavPath(path: String): String {
    val clean = path.trim().trimEnd('/')
    if (clean.isBlank() || clean == "/") return "/"
    val idx = clean.lastIndexOf('/')
    return if (idx <= 0) "/" else clean.substring(0, idx)
}

private data class PendingExport(val format: String, val mode: String, val kind: String = "location", val thenConfig: Boolean = false, val stamp: String = "")

@Composable
private fun FormatDropdown(label: String, selected: String, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label.isNotBlank()) {
            Text(label, color = TvColors.text3, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
        Box(Modifier.fillMaxWidth()) {
            TvPressSurface(
                onClick = { expanded = true },
                shape = RoundedCornerShape(16.dp),
                color = TvColors.surface2,
                borderColor = TvColors.outline,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        ExportFormat.label(selected),
                        color = TvColors.text,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        Icons.Filled.KeyboardArrowDown,
                        null,
                        tint = TvColors.text2,
                        modifier = Modifier.size(20.dp).rotate(if (expanded) 180f else 0f)
                    )
                }
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                ExportFormat.ALL.forEach { format ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                ExportFormat.label(format),
                                color = if (format == selected) TvColors.accent else TvColors.text
                            )
                        },
                        onClick = {
                            expanded = false
                            onSelect(format)
                        }
                    )
                }
            }
        }
    }
}

private fun manualExportDescription(format: String, mode: String, count: Int, pending: Int): String {
    if (count <= 0) return "暂无可导出的数据"
    return when {
        format == ExportFormat.JSON && mode == ExportFormat.MODE_INCREMENTAL ->
            if (pending > 0) "待备份 ${formatInt(pending)} 条 · 仅导出上次 JSON 备份后新增的点位"
            else "待备份 0 条 · 暂无新增点位"
        format == ExportFormat.JSON -> "全部 ${formatInt(count)} 条 · 含类型、分段与元数据，可用于完整恢复"
        format == ExportFormat.GEOJSON -> "全部 ${formatInt(count)} 条记录"
        format == ExportFormat.GPX -> "全部 ${formatInt(count)} 条 · 兼容常见 GPS 软件"
        format == ExportFormat.CSV -> "全部 ${formatInt(count)} 条 · 表格工具可直接打开"
        else -> "全部 ${formatInt(count)} 条记录"
    }
}

private fun exportFormatSummary(s: com.timelinevoyager.app.data.SettingsStore): String {
    val format = s.localExportFormat
    return if (format == ExportFormat.JSON && s.localExportMode == ExportFormat.MODE_INCREMENTAL) {
        "JSON（仅新增）"
    } else {
        ExportFormat.label(format)
    }
}

private fun folderPickerIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
    addFlags(
        Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
    )
}

private fun exportIntent(format: String, kind: String = "location", stamp: String? = null): Intent {
    val ts = stamp ?: DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.US).format(LocalDateTime.now())
    val ext = ExportFormat.extension(format)
    val prefix = if (kind == "config") "TimelineVoyager-config" else "TimelineVoyager-location"
    return Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = ExportFormat.mime(format)
        putExtra(Intent.EXTRA_TITLE, "$prefix-$ts.$ext")
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
    }
}

private val taskTimeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

private fun formatTimestamp(ms: Long?): String =
    if (ms == null) "—" else java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))

private fun formatTaskTime(ms: Long): String {
    if (ms <= 0L) return "—"
    return java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).format(taskTimeFmt)
}

@Composable
private fun TaskStatusLines(plannedAt: Long, startedAt: Long, finishedAt: Long, result: String, message: String) {
    val label = when (result) {
        "SUCCESS" -> "成功"
        "UNCHANGED" -> "无变化"
        "FAILED" -> "失败"
        "EMPTY_SNAPSHOT" -> "空快照待确认"
        else -> "尚未执行"
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("计划时间：${formatTaskTime(plannedAt)}", color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp)
        Text("开始时间：${formatTaskTime(startedAt)}", color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp)
        Text("完成时间：${formatTaskTime(finishedAt)}", color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp)
        Text(
            "执行结果：$label" + if (message.isNotBlank()) " · $message" else "",
            color = if (result == "FAILED") TvColors.danger else TvColors.text2,
            fontSize = 11.5.sp, lineHeight = 16.sp
        )
    }
}

@Composable
private fun SyncInfoRow(label: String, value: String, valueColor: androidx.compose.ui.graphics.Color = TvColors.text) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
        Text(label, color = TvColors.text3, fontSize = 12.sp, modifier = Modifier.width(98.dp))
        Text(value, color = valueColor, fontSize = 12.5.sp, lineHeight = 18.sp, modifier = Modifier.weight(1f))
    }
}

/* ============================== Auto Sync Plan Page ============================== */

@Composable
private fun ScheduleEditor(
    title: String,
    description: String,
    freq: String,
    onFreq: (String) -> Unit,
    time: String,
    onTime: (String) -> Unit,
    weekday: Int,
    onWeekday: (Int) -> Unit,
    monthDay: String,
    onMonthDay: (String) -> Unit,
    weekOptions: List<Pair<Int, String>>
) {
    SectionLabel(title)
    Text(description, color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(horizontal = 6.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("off" to "关闭", "daily" to "每天", "weekly" to "每周", "monthly" to "每月").forEach { (key, label) ->
            StyleChip(label, freq == key, Modifier.weight(1f)) { onFreq(key) }
        }
    }
    if (freq == "weekly") {
        SectionLabel("每周执行日")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            weekOptions.take(4).forEach { (dow, label) ->
                StyleChip(label, weekday == dow, Modifier.weight(1f)) { onWeekday(dow) }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            weekOptions.drop(4).forEach { (dow, label) ->
                StyleChip(label, weekday == dow, Modifier.weight(1f)) { onWeekday(dow) }
            }
        }
    }
    if (freq == "monthly") {
        RuleField("每月执行日（1–28）", monthDay, { onMonthDay(it.filter(Char::isDigit).take(2)) })
    }
    if (freq != "off") {
        RuleField("执行时间（24 小时制 HH:mm）", time, { onTime(it.take(5)) })
    }
}

/* ============================== Line Rules Page ============================== */

@Composable
private fun GpsTrackingSettingsPage(state: GpsTrackerFeature, onBack: () -> Unit) {
    var mode by remember { mutableStateOf(state.samplingMode) }
    // 固定档位（兼容保留）
    var interval by remember { mutableFloatStateOf(state.intervalSeconds.toFloat()) }
    var distance by remember { mutableFloatStateOf(state.minDistanceMeters.toFloat()) }
    var accuracy by remember { mutableFloatStateOf(state.maxAccuracyMeters.toFloat()) }
    var profile by remember { mutableStateOf(state.profileId) }
    // 动态速度区间
    var drafts by remember { mutableStateOf(state.zones.map { it.toZoneDraft() }) }
    var editingZone by remember { mutableStateOf<Int?>(null) }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }
    val profiles = listOf(
        Triple("sparse", "低频", Triple(60, 50, 200)),
        Triple("balanced", "平衡", Triple(10, 10, 100)),
        Triple("precise", "高精度", Triple(5, 0, 50)),
        Triple("custom", "自定义", null)
    )
    val editingIndex = editingZone
    if (editingIndex != null && editingIndex in drafts.indices) {
        BackHandler { editingZone = null }
        ZoneEditorPage(
            index = editingIndex,
            isLast = editingIndex == drafts.lastIndex,
            canDelete = drafts.size > 1,
            draft = drafts[editingIndex],
            onChange = { updated ->
                drafts = drafts.toMutableList().also { it[editingIndex] = updated }
                errors = emptyList()
            },
            onDelete = {
                val parsed = parseZoneDrafts(drafts)
                if (parsed.error != null) errors = listOf(parsed.error)
                else {
                    drafts = SamplingZones.removeZone(parsed.zones!!, editingIndex).map { it.toZoneDraft() }
                    errors = emptyList()
                    editingZone = null
                }
            },
            onDone = { editingZone = null }
        )
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding()) {
        PageHeader("记录配置", "仅保存在本机 · 动态采样配置", onBack)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel("采样模式")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StyleChip("动态速度区间", mode == "dynamic", Modifier.weight(1f)) { mode = "dynamic"; errors = emptyList() }
                StyleChip("固定间隔", mode == "fixed", Modifier.weight(1f)) { mode = "fixed"; errors = emptyList() }
            }
            if (mode == "dynamic") {
                Text("系统根据实时 GPS 速度在以下区间间自动切换采样策略；区间从 0 km/h 连续覆盖，最后一个区间不设上限作为兜底。", color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp)
                SectionLabel("速度区间（km/h）")
                drafts.forEachIndexed { index, draft ->
                    val isLast = index == drafts.lastIndex
                    ActionCard(
                        zoneMenuTitle(draft, index, isLast),
                        zoneDraftSummary(draft, isLast)
                    ) { editingZone = index }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val parsed = parseZoneDrafts(drafts)
                            if (parsed.error != null) errors = listOf(parsed.error)
                            else {
                                drafts = SamplingZones.addZone(parsed.zones!!).map { it.toZoneDraft() }
                                errors = emptyList()
                            }
                        },
                        enabled = drafts.size < SamplingZones.MAX_ZONES,
                        modifier = Modifier.weight(1f), shape = RoundedCornerShape(16.dp)
                    ) { Text("添加区间") }
                    TextButton(
                        onClick = { drafts = SamplingZones.defaults().map { it.toZoneDraft() }; errors = emptyList() },
                        modifier = Modifier.weight(1f)
                    ) { Text("恢复默认", color = TvColors.accent) }
                }
                Text("静止识别内置启用：持续静止后自动降频至 ${SamplingZones.MIN_STATIONARY_INTERVAL_SECONDS}–${SamplingZones.MAX_STATIONARY_INTERVAL_SECONDS} 秒复检一次，并按最低速度区间的精度上限过滤。", color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp)
                if (errors.isNotEmpty()) {
                    Surface(shape = RoundedCornerShape(16.dp), color = TvColors.surface, border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFFF6B6B))) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("配置校验未通过", color = Color(0xFFFF6B6B), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            errors.forEach { err -> Text("• $err", color = Color(0xFFFF6B6B), fontSize = 12.sp, lineHeight = 17.sp) }
                        }
                    }
                }
                Text(if (state.trackingActive) "保存后立即应用到当前记录，不重置整条轨迹或当前轨迹段。" else "保存后用于下一次 GPS 记录。", color = TvColors.text3, fontSize = 12.sp)
                Button(
                    onClick = {
                        val parsed = parseZoneDrafts(drafts)
                        val parseError = parsed.error
                        if (parseError != null) {
                            errors = listOf(parseError)
                        } else {
                            val validation = SamplingZones.validate(parsed.zones!!)
                            if (validation.isNotEmpty()) errors = validation
                            else {
                                val saveErrors = state.saveDynamicSettings(parsed.zones)
                                if (saveErrors.isEmpty()) onBack() else errors = saveErrors
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)
                ) { Text("保存动态采样配置") }
            } else {
                SectionLabel("固定档位（兼容模式）")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    profiles.forEach { (id, label, values) ->
                        StyleChip(label, profile == id, Modifier.weight(1f)) {
                            profile = id
                            if (values != null) {
                                interval = values.first.toFloat()
                                distance = values.second.toFloat()
                                accuracy = values.third.toFloat()
                            }
                        }
                    }
                }
                Text(
                    when (profile) {
                        "sparse" -> "每分钟请求一次，适合长时间低频记录。"
                        "precise" -> "高精度模式：5 秒 / 0 米 / 50 米并请求高精度定位，不参与静止降频与动态切档。"
                        "custom" -> "按下方参数保存为自定义配置。"
                        else -> "适合日常连续记录的默认固定配置。"
                    },
                    color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp
                )
                GpsSettingCard("采样间隔", "${interval.toInt()} 秒", "间隔越短，轨迹越细，定位请求越频繁。", interval, 5f..300f, 58) { interval = it; profile = "custom" }
                GpsSettingCard("最小移动距离", "${distance.toInt()} 米", "移动不足此距离的定位更新由系统过滤。", distance, 0f..500f, 9) { distance = it; profile = "custom" }
                GpsSettingCard("精度过滤", "${accuracy.toInt()} 米", "精度半径超过此值的点不保存。", accuracy, 10f..1000f, 98) { accuracy = it; profile = "custom" }
                Text(if (state.trackingActive) "保存后立即应用到当前记录，并保留当前轨迹段。" else "保存后用于下一次 GPS 记录。", color = TvColors.text3, fontSize = 12.sp)
                Button(onClick = { state.saveFixedSettings(interval.toInt(), distance.toInt(), accuracy.toInt(), profile); onBack() },
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text("保存固定采样配置") }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

private data class ZoneDraft(
    val name: String,
    val min: String,
    val max: String,
    val interval: String,
    val distance: String,
    val accuracy: String
)

private fun SpeedZone.toZoneDraft(): ZoneDraft = ZoneDraft(
    name = name,
    min = SamplingZones.fmt(minKmh),
    max = maxKmh?.let { SamplingZones.fmt(it) }.orEmpty(),
    interval = intervalSeconds.toString(),
    distance = minDistanceMeters.toString(),
    accuracy = maxAccuracyMeters.toString()
)

private data class ParsedZoneDrafts(val zones: List<SpeedZone>? = null, val error: String? = null)

private fun parseZoneDrafts(drafts: List<ZoneDraft>): ParsedZoneDrafts {
    if (drafts.isEmpty()) return ParsedZoneDrafts(error = "至少需要配置 1 个速度区间")
    val zones = ArrayList<SpeedZone>(drafts.size)
    drafts.forEachIndexed { i, d ->
        val n = i + 1
        val min = d.min.trim().toDoubleOrNull()
        if (min == null || !min.isFinite()) return ParsedZoneDrafts(error = "区间 $n：速度下限必须为数字")
        val isLast = i == drafts.lastIndex
        val max: Double? = if (isLast) null else {
            val m = d.max.trim().toDoubleOrNull()
            if (m == null || !m.isFinite()) return ParsedZoneDrafts(error = "区间 $n：速度上限必须为数字")
            m
        }
        val interval = d.interval.trim().toIntOrNull() ?: return ParsedZoneDrafts(error = "区间 $n：采样间隔必须为整数秒")
        val distance = d.distance.trim().toIntOrNull() ?: return ParsedZoneDrafts(error = "区间 $n：最小移动距离必须为整数米")
        val accuracy = d.accuracy.trim().toIntOrNull() ?: return ParsedZoneDrafts(error = "区间 $n：最大允许误差必须为整数米")
        zones.add(SpeedZone(min, max, interval, distance, accuracy, d.name.trim().take(24)))
    }
    return ParsedZoneDrafts(zones = zones)
}

private fun zoneMenuTitle(draft: ZoneDraft, index: Int, isLast: Boolean): String =
    draft.name.trim().ifBlank { if (isLast) "兜底区间" else "区间 ${index + 1}" }

private fun zoneDraftSummary(draft: ZoneDraft, isLast: Boolean): String {
    val min = draft.min.trim().ifBlank { "?" }
    val max = draft.max.trim().ifBlank { "?" }
    val range = if (isLast) "$min km/h 以上" else "$min–$max km/h"
    val interval = draft.interval.trim().ifBlank { "?" }
    val distance = draft.distance.trim().ifBlank { "?" }
    val accuracy = draft.accuracy.trim().ifBlank { "?" }
    return "$range · 每 $interval 秒 · 移动 ≥$distance 米 · 误差 ≤$accuracy 米"
}

@Composable
private fun ZoneEditorPage(
    index: Int,
    isLast: Boolean,
    canDelete: Boolean,
    draft: ZoneDraft,
    onChange: (ZoneDraft) -> Unit,
    onDelete: () -> Unit,
    onDone: () -> Unit
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding()) {
        PageHeader(zoneMenuTitle(draft, index, isLast), "速度区间配置", onDone)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            RuleField("区间名称（可选）", draft.name, { onChange(draft.copy(name = it.take(24))) }, keyboardType = KeyboardType.Text)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RuleField("速度下限 km/h", draft.min, { onChange(draft.copy(min = it)) }, Modifier.weight(1f))
                if (isLast) RuleField("速度上限", "不限", {}, Modifier.weight(1f))
                else RuleField("速度上限 km/h", draft.max, { onChange(draft.copy(max = it)) }, Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RuleField("采样间隔 秒", draft.interval, { onChange(draft.copy(interval = it)) }, Modifier.weight(1f))
                RuleField("最小距离 米", draft.distance, { onChange(draft.copy(distance = it)) }, Modifier.weight(1f))
                RuleField("最大误差 米", draft.accuracy, { onChange(draft.copy(accuracy = it)) }, Modifier.weight(1f))
            }
            Text("修改后点击完成返回区间列表；在记录配置页保存后才会正式生效。", color = TvColors.text3, fontSize = 11.5.sp, lineHeight = 16.sp)
            if (canDelete) {
                TextButton(onClick = onDelete, modifier = Modifier.fillMaxWidth()) { Text("删除此区间", color = Color(0xFFFF6B6B)) }
            }
            Button(onClick = onDone, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text("完成") }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun GpsSettingCard(title: String, value: String, description: String, position: Float, range: ClosedFloatingPointRange<Float>, steps: Int, onChange: (Float) -> Unit) {
    Surface(shape = RoundedCornerShape(20.dp), color = TvColors.surface, border = androidx.compose.foundation.BorderStroke(1.dp, TvColors.outline)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, color = TvColors.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(value, color = TvColors.accent, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Slider(value = position, onValueChange = onChange, valueRange = range, steps = steps)
            Text(description, color = TvColors.text3, fontSize = 11.5.sp)
        }
    }
}

@Composable
private fun RulesPage(state: TvAppState, onBack: () -> Unit) {
    val editor = remember { RuleEditor(state.rule) }
    var selectedPreset by remember {
        mutableStateOf(settingsPresetId(state))
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding()) {
        PageHeader("轨迹连线", state.rule.describe(), onBack)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SectionLabel("快速预设")
            LineRules.PRESETS.forEach { preset ->
                val selected = selectedPreset == preset.id
                TvPressSurface(
                    onClick = {
                        editor.load(preset.rule)
                        selectedPreset = preset.id
                        state.applyRule(preset.rule, preset.id)
                        state.showMessage("已应用「${preset.name}」")
                    },
                    shape = RoundedCornerShape(20.dp),
                    color = if (selected) TvColors.accentDim else TvColors.surface,
                    borderColor = if (selected) TvColors.accent else TvColors.outline,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(horizontal = 15.dp, vertical = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(preset.name, color = if (selected) TvColors.accent else TvColors.text, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            if (selected) Text("当前", color = TvColors.accent, fontSize = 11.5.sp)
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(preset.description, color = TvColors.text2, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                }
            }

            SectionLabel("自定义参数")
            Surface(shape = RoundedCornerShape(22.dp), color = TvColors.surface) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToggleRow("启用断线规则", "关闭后所有相邻点依次连线", editor.enabled) { editor.enabled = it }
                    ToggleRow("无时间戳的点不连线", "离散点只单独显示，不与前后点相连", editor.noTime) { editor.noTime = it }

                    if (editor.enabled) {
                        Text("基础阈值（填 0 表示不按该项断线）", color = TvColors.text2, fontSize = 11.5.sp, modifier = Modifier.padding(top = 4.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            RuleField("最大时间间隔（分钟）", editor.gap, { editor.gap = it }, Modifier.weight(1f))
                            RuleField("最大单段距离（km）", editor.dist, { editor.dist = it }, Modifier.weight(1f))
                        }
                        RuleField("最大推算速度（km/h）", editor.speed, { editor.speed = it })

                        Text("长途例外（命中距离、速度、耗时区间则保留连线）", color = TvColors.text2, fontSize = 11.5.sp, modifier = Modifier.padding(top = 6.dp))

                        ToggleRow("保留高铁 / 动车长段", "服务区隧道或弱信号造成的长间隔", editor.allowRail) { editor.allowRail = it }
                        if (editor.allowRail) {
                            BandFields(
                                "高铁 / 动车",
                                editor.railMinKm, { editor.railMinKm = it },
                                editor.railMaxKm, { editor.railMaxKm = it },
                                editor.railMinSpeed, { editor.railMinSpeed = it },
                                editor.railMaxSpeed, { editor.railMaxSpeed = it },
                                editor.railGap, { editor.railGap = it }
                            )
                        }

                        ToggleRow("保留飞机长段", "飞行途中无信号造成的大跨度跳跃", editor.allowFlight) { editor.allowFlight = it }
                        if (editor.allowFlight) {
                            BandFields(
                                "飞机",
                                editor.flightMinKm, { editor.flightMinKm = it },
                                editor.flightMaxKm, { editor.flightMaxKm = it },
                                editor.flightMinSpeed, { editor.flightMinSpeed = it },
                                editor.flightMaxSpeed, { editor.flightMaxSpeed = it },
                                editor.flightGap, { editor.flightGap = it }
                            )
                        }

                        ToggleRow("保留汽车长段", "长途自驾、堵车或低速路段不被误断", editor.allowCar) { editor.allowCar = it }
                        if (editor.allowCar) {
                            BandFields(
                                "汽车",
                                editor.carMinKm, { editor.carMinKm = it },
                                editor.carMaxKm, { editor.carMaxKm = it },
                                editor.carMinSpeed, { editor.carMinSpeed = it },
                                editor.carMaxSpeed, { editor.carMaxSpeed = it },
                                editor.carGap, { editor.carGap = it }
                            )
                        }
                    }
                }
            }

            Button(
                onClick = {
                    val r = editor.toRule()
                    if (r == null) {
                        state.showMessage("请输入有效的非负数字")
                    } else {
                        selectedPreset = "custom"
                        state.applyRule(r, "custom")
                        state.showMessage("自定义轨迹连线配置已应用")
                    }
                },
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = TvColors.accent, contentColor = TvColors.onAccent),
                modifier = Modifier.fillMaxWidth().height(50.dp)
            ) { Text("应用自定义配置", fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }

            TextButton(
                onClick = {
                    editor.load(LineRules.DEFAULTS)
                    selectedPreset = "default"
                    state.applyRule(LineRules.DEFAULTS, "default")
                    state.showMessage("已恢复默认配置")
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("恢复默认配置", color = TvColors.accent, fontSize = 13.sp) }
            Spacer(Modifier.height(14.dp))
        }
    }
}

private fun settingsPresetId(state: TvAppState): String {
    val id = state.settings.linePresetId
    return if (LineRules.PRESETS.any { it.id == id }) id else "custom"
}

@Composable
private fun BandFields(
    title: String,
    minKm: String, onMinKm: (String) -> Unit,
    maxKm: String, onMaxKm: (String) -> Unit,
    minSpeed: String, onMinSpeed: (String) -> Unit,
    maxSpeed: String, onMaxSpeed: (String) -> Unit,
    maxGap: String, onMaxGap: (String) -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(TvColors.surface2, RoundedCornerShape(16.dp))
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(title, color = TvColors.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RuleField("最小距离（km）", minKm, onMinKm, Modifier.weight(1f))
            RuleField("最大距离（km）", maxKm, onMaxKm, Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RuleField("最低速度（km/h）", minSpeed, onMinSpeed, Modifier.weight(1f))
            RuleField("最高速度（km/h）", maxSpeed, onMaxSpeed, Modifier.weight(1f))
        }
        RuleField("最大时间间隔（分钟）", maxGap, onMaxGap)
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = TvColors.text, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = TvColors.text2, fontSize = 11.5.sp, lineHeight = 16.sp)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = TvColors.onAccent,
                checkedTrackColor = TvColors.accent,
                uncheckedThumbColor = TvColors.text2,
                uncheckedTrackColor = TvColors.surface3,
                uncheckedBorderColor = TvColors.surface4
            )
        )
    }
}

@Composable
private fun RuleField(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, keyboardType: KeyboardType = KeyboardType.Decimal) {
    Column(modifier) {
        Text(label, color = TvColors.text2, fontSize = 10.5.sp, lineHeight = 13.sp, maxLines = 2)
        Spacer(Modifier.height(3.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(color = TvColors.text, fontSize = 13.sp),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            shape = RoundedCornerShape(13.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = TvColors.text,
                unfocusedTextColor = TvColors.text,
                focusedBorderColor = TvColors.accent,
                unfocusedBorderColor = TvColors.outline,
                cursorColor = TvColors.accent,
                focusedContainerColor = TvColors.surface2,
                unfocusedContainerColor = TvColors.surface2
            ),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private class RuleEditor(initial: LineRule) {
    var enabled by mutableStateOf(initial.enabled)
    var gap by mutableStateOf(numText(initial.maxGapMin))
    var dist by mutableStateOf(numText(initial.maxDistKm))
    var speed by mutableStateOf(numText(initial.maxSpeedKmh))
    var noTime by mutableStateOf(initial.noTimeIsolated)
    var allowRail by mutableStateOf(initial.allowRail)
    var railMinKm by mutableStateOf(numText(initial.rail.minKm))
    var railMaxKm by mutableStateOf(numText(initial.rail.maxKm))
    var railMinSpeed by mutableStateOf(numText(initial.rail.minSpeed))
    var railMaxSpeed by mutableStateOf(numText(initial.rail.maxSpeed))
    var railGap by mutableStateOf(numText(initial.rail.maxGapMin))
    var allowFlight by mutableStateOf(initial.allowFlight)
    var flightMinKm by mutableStateOf(numText(initial.flight.minKm))
    var flightMaxKm by mutableStateOf(numText(initial.flight.maxKm))
    var flightMinSpeed by mutableStateOf(numText(initial.flight.minSpeed))
    var flightMaxSpeed by mutableStateOf(numText(initial.flight.maxSpeed))
    var flightGap by mutableStateOf(numText(initial.flight.maxGapMin))
    var allowCar by mutableStateOf(initial.allowCar)
    var carMinKm by mutableStateOf(numText(initial.car.minKm))
    var carMaxKm by mutableStateOf(numText(initial.car.maxKm))
    var carMinSpeed by mutableStateOf(numText(initial.car.minSpeed))
    var carMaxSpeed by mutableStateOf(numText(initial.car.maxSpeed))
    var carGap by mutableStateOf(numText(initial.car.maxGapMin))

    fun load(r: LineRule) {
        enabled = r.enabled
        gap = numText(r.maxGapMin); dist = numText(r.maxDistKm); speed = numText(r.maxSpeedKmh)
        noTime = r.noTimeIsolated
        allowRail = r.allowRail
        railMinKm = numText(r.rail.minKm); railMaxKm = numText(r.rail.maxKm)
        railMinSpeed = numText(r.rail.minSpeed); railMaxSpeed = numText(r.rail.maxSpeed); railGap = numText(r.rail.maxGapMin)
        allowFlight = r.allowFlight
        flightMinKm = numText(r.flight.minKm); flightMaxKm = numText(r.flight.maxKm)
        flightMinSpeed = numText(r.flight.minSpeed); flightMaxSpeed = numText(r.flight.maxSpeed); flightGap = numText(r.flight.maxGapMin)
        allowCar = r.allowCar
        carMinKm = numText(r.car.minKm); carMaxKm = numText(r.car.maxKm)
        carMinSpeed = numText(r.car.minSpeed); carMaxSpeed = numText(r.car.maxSpeed); carGap = numText(r.car.maxGapMin)
    }

    fun toRule(): LineRule? {
        val g = parseNonNeg(gap) ?: return null
        val d = parseNonNeg(dist) ?: return null
        val s = parseNonNeg(speed) ?: return null
        val rail = Band(
            parseNonNeg(railMinKm) ?: return null, parseNonNeg(railMaxKm) ?: return null,
            parseNonNeg(railMinSpeed) ?: return null, parseNonNeg(railMaxSpeed) ?: return null,
            parseNonNeg(railGap) ?: return null
        )
        val flight = Band(
            parseNonNeg(flightMinKm) ?: return null, parseNonNeg(flightMaxKm) ?: return null,
            parseNonNeg(flightMinSpeed) ?: return null, parseNonNeg(flightMaxSpeed) ?: return null,
            parseNonNeg(flightGap) ?: return null
        )
        val car = Band(
            parseNonNeg(carMinKm) ?: return null, parseNonNeg(carMaxKm) ?: return null,
            parseNonNeg(carMinSpeed) ?: return null, parseNonNeg(carMaxSpeed) ?: return null,
            parseNonNeg(carGap) ?: return null
        )
        return LineRule(
            enabled = enabled, maxGapMin = g, maxDistKm = d, maxSpeedKmh = s,
            noTimeIsolated = noTime,
            allowRail = allowRail, rail = rail,
            allowFlight = allowFlight, flight = flight,
            allowCar = allowCar, car = car
        )
    }

    companion object {
        private fun numText(v: Double): String = if (v == Math.floor(v) && Math.abs(v) < 1e12) v.toLong().toString() else v.toString()
        private fun parseNonNeg(s: String): Double? {
            val v = s.trim().toDoubleOrNull() ?: return null
            return v.takeIf { it.isFinite() && it >= 0.0 }
        }
    }
}

@Composable
private fun TvTextField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, fontSize = 12.sp) },
        placeholder = if (placeholder != null) ({ Text(placeholder, color = TvColors.text3, fontSize = 13.sp) }) else null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        visualTransformation = visualTransformation,
        trailingIcon = trailing,
        shape = RoundedCornerShape(16.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = TvColors.text,
            unfocusedTextColor = TvColors.text,
            focusedBorderColor = TvColors.accent,
            unfocusedBorderColor = TvColors.outline,
            focusedLabelColor = TvColors.accent,
            unfocusedLabelColor = TvColors.text2,
            cursorColor = TvColors.accent,
            focusedContainerColor = TvColors.surface,
            unfocusedContainerColor = TvColors.surface
        ),
        modifier = Modifier.fillMaxWidth()
    )
}
