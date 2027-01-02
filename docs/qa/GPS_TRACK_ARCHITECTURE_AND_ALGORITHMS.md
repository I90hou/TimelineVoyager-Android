# TimelineVoyager GPS TRACK 完整架构与算法说明

> 审核用途：交付审核员评估 GPS 轨迹采集、动态采样、静止识别、围栏暂停、落库、轨迹渲染及时间轴（停留/行程/定位缺口）分析。
>
> 生成日期：2027-01-02  
> 代码快照：`feat/altitude-location-chip` 工作区，基于 `8d02ed0ac022e3a867c51497cc4ade44555fe4d7`（`release: 发布 TimelineVoyager Android 1.2.1`）加当前未提交改动。  
> 说明：本文不改变代码；所有“已实现”均以当前工作区文件为准。审核时请结合第 12 节“审核关注点与已知边界”，不要将实现约束误读为产品承诺。

---

## 0. 审核范围与文档约定

### 0.1 纳入范围

1. GPS TRACK 插件与前台服务生命周期；
2. 定位提供者选择、请求参数、前台实时刷新与后台采样；
3. 动态速度区间采样状态机、静止识别、异常定位过滤、质量退化与恢复、落库门控；
4. 地理围栏暂停记录及时间轴合成停留点；
5. 原始点位存储、事务提交、采样状态持久化；
6. 地图轨迹连线规则、漂移过滤、速度着色；
7. 时间轴独立分析层：
   - 停留事件（StayEvent）
   - 行程事件（TripEvent）
   - 定位缺口事件（GapEvent）
   - 同时间戳冲突、孤立/连续跳点、弱信号停留过滤、跨缺口续接、日视图缓冲分析与裁剪；
8. GPS TRACK 与界面/地图的接口边界及当前测试证据。

### 0.2 不纳入范围

以下模块与 GPS TRACK 共享部分模型或地图基础设施，但不是本次架构/算法审核主体：

- 照片 EXIF 解析、照片热力图、GPS 活动热力、H3 热力渲染；
- 行政区划边界、地点反向解析、地点库；
- WebDAV/本地自动同步、云备份调度；
- 语言、单位切换、主题、设置页整体布局。

上述功能只在接口边界处简要说明，例如 `TrackPoint.kind` 中照片/到访点的排除规则、`TvAppState` 对日时间轴的调用方式。

### 0.3 评审基准口径

- 参数默认值集中在 `TimelineParams` 与 `DynamicSamplingConfig` / `SamplingZones`，不在 UI 层散落阈值。
- 原始 GPS 点只追加，不因时间轴分析而修改、删除、压缩或重写。
- 时间轴结果纯内存实时计算，不写数据库；相同输入与参数得到确定性结果。
- 本文把“代码实际行为”和“已知限制/审核问题”分开写；限制不隐藏在实现描述中。

---

## 1. 一页架构结论

GPS TRACK 采用 **“采集与时间轴分析分离”** 的结构：

```text
┌────────────────────────────────────────────────────────────────────┐
│ UI / Host 层                                                       │
│  MapScreen / SettingsScreen / TvAppState                            │
│  GpsTrackerFeature 接口 ← DefaultGpsTrackerFeature                 │
│  - 启动/停止/配置/状态订阅                                          │
│  - 日视图调用 TimelineAnalyzer.analyzeDay                           │
│  - 把时间轴路线输出为 GeoJSON 交给 MapLibre                         │
└───────────────┬────────────────────────────────────────────────────┘
                │ Intent / Broadcast / SharedPreferences 状态
┌───────────────▼────────────────────────────────────────────────────┐
│ 前台服务层：LocationTrackingService                                 │
│  - TrackingLifecycleGate（generation + session token）             │
│  - LocationRequestManager（单次定位、超时、提供者回退）             │
│  - 监听回调 → GpsFix → SamplingSessionActor                         │
│  - 心跳 tick / watchdog 静默重检 / 围栏变化同步 / 通知栏状态        │
└───────────────┬────────────────────────────────────────────────────┘
                │ 串行命令队列（Fix / Tick / Configure / Sync）
┌───────────────▼────────────────────────────────────────────────────┐
│ 采样决策层                                                         │
│  SamplingSessionActor                                              │
│    - 生命周期 guard 校验                                            │
│    - 单一状态所有者，状态提交与落库串行                              │
│    - 围栏暂停门控、保存门控                                         │
│  DynamicSamplingController（纯函数状态机）                          │
│    - 合法性/精度过滤 → 跳点暂缓 → 速度估计/平滑                     │
│    - StationaryDetector 静止识别 → 速度区间迟滞切换                 │
│    - 质量退化/恢复 → 保存门控 → meta 诊断标记                       │
└───────────────┬────────────────────────────────────────────────────┘
                │ SamplingPointStore（事务）
┌───────────────▼────────────────────────────────────────────────────┐
│ 存储层：SQLite PointDatabase（v7）                                  │
│  points（gps_tracker 来源，含 altitude/velocity/segment/meta）      │
│  sampling_state（每来源一行，点位与采样状态同事务）                 │
│  geofences（围栏定义）                                              │
│  SharedPreferences：运行状态、心跳、围栏暂停时间段                  │
└───────────────┬────────────────────────────────────────────────────┘
                │ 读取原始点 + 围栏合成点
┌───────────────▼────────────────────────────────────────────────────┐
│ 轨迹渲染与时间轴分析层                                              │
│  LineRules + TrackMotionPolicy：地图连线与漂移过滤                  │
│  GeoJsonBuilder：轨迹折线、速度着色、时间轴高亮/灰色缺口              │
│  TimelineAnalyzer：质量过滤 → 去跳点 → 连续段 → 停留 → 行程 → 缺口  │
│  TimelineAnalyzer.analyzeDay：前后 4h 连续分析后裁剪到自然日         │
└────────────────────────────────────────────────────────────────────┘
```

核心设计判断：

- **采集层只负责“什么点值得保存”**：速度档位、静止识别、精度/跳点过滤、围栏暂停、保存间隔与距离门控；它不判断“这是停留还是行程”。
- **分析层只读原始点**：不修改采集策略、不补写原始点、不改变数据库结构；停留、行程、缺口都在展示时重算。
- **时间轴事件不做交通方式识别**：目前事件只有 `StayEvent`、`TripEvent`、`GapEvent`，不输出“驾车/步行/高铁/飞机”标签，也不拆分 `TripLeg`。
- **跨缺口续接是“行程级”能力，不是采集补点**：缺口只作为 `TripGap` 元数据挂在 `TripEvent.gaps`，地图用灰色直线渲染，原始数据库没有合成点。
- **所有状态写入遵循“先计算、后事务、成功后再提交内存状态”**：数据库失败时保留旧采样状态，不让 UI 与库内状态分裂。

---

## 2. 组件职责与代码入口

| 组件 | 文件 | 职责 |
|---|---|---|
| GPS TRACK 接口 | `app/src/main/java/com/timelinevoyager/app/feature/GpsTrackerFeature.kt` | 声明状态、操作、Intent Action 与打开应用时的自动恢复策略 `resolveOpenAction` |
| 默认实现 | `app/src/main/java/com/timelinevoyager/app/feature/gpstracker/DefaultGpsTrackerFeature.kt` | 权限检查、启动/停止/恢复、配置保存与重配、广播状态订阅、状态暴露给 Compose |
| 定位前台服务 | `app/src/main/java/com/timelinevoyager/app/LocationTrackingService.kt` | 定位监听、请求策略、心跳、看门狗、单次定位、状态广播、通知栏、重启恢复 |
| 生命周期门 | `domain/TrackingLifecycle.kt` | STOPPED/RUNNING/PAUSED/STOPPING/DESTROYED，generation/session token 校验 |
| 单次定位管理 | `domain/LocationRequestManager.kt` | 同一时刻只允许一个单次定位请求、超时/取消/重复请求拒绝、提供者策略、前台/围栏请求策略、看门狗退避 |
| 动态采样状态机 | `domain/DynamicSamplingController.kt` | 纯函数处理每个 Fix：合法性、精度、跳点、速度、静止、速度区间、质量、保存门控、meta 标记 |
| 静止识别器 | `domain/StationaryDetector.kt` | 独立纯状态机，进入/退出静止判定 |
| 采样配置与区间 | `domain/SamplingZones.kt` | 默认速度区间、校验、JSON 序列化、策略快照 `SamplingStrategy` |
| 采样会话 Actor | `domain/SamplingSessionActor.kt` | 串行命令队列、生命周期 guard、围栏 save gate、SQLite 点与状态同事务、快照发布 |
| 围栏暂停策略 | `domain/GeofencePausePolicy.kt` | 进入/退出围栏的连续点确认、暂停失效立即解除 |
| 围栏暂停历史 | `domain/GeofencePauseHistory.kt` | 暂停时间段 JSON 编解码、合成停留点生成 |
| 数据模型 | `data/Models.kt` | `TrackPoint`、`GeofenceZone`、`DataSummary`、点类型常量 |
| 数据库 | `data/PointDatabase.kt` | SQLite v7、points/geofences/sampling_state、事务写入、汇总 |
| 时间轴分析 | `domain/TimelineAnalysis.kt` | 参数、事件模型、过滤、异常处理、停留/行程/缺口、日视图裁剪 |
| 轨迹连线规则 | `domain/LineRules.kt` | 点是否可连线、默认/严格/宽松/全部连线规则、折线构建与抽样 |
| 轨迹运动策略 | `domain/TrackMotionPolicy.kt` | 高速漂移候选、连续性判断、高速跳点过滤 |
| 地图 GeoJSON | `domain/GeoJsonBuilder.kt` | 点/折线/速度着色/时间轴行程路线/灰色缺口段/起终点圆点输出 |
| 时间轴 UI 调用 | `ui/TvAppState.kt` | 日视图筛选、读取围栏暂停历史、按有效缓冲（默认 12h）构造窗口、调用 `analyzeDay`、地图高亮更新 |
| 地图控制器 | `ui/MapController.kt` | MapLibre source/layer 更新、轨迹/高亮/取景避让 |

---

## 3. 数据模型与持久化契约

### 3.1 `TrackPoint`（统一原始点位模型）

```kotlin
data class TrackPoint(
    val lat: Double,
    val lng: Double,
    val time: Long? = null,
    val name: String? = null,
    val accuracy: Double? = null,
    val altitude: Double? = null,
    val velocity: Double? = null,
    val kind: String = KIND_TRACK,
    val segment: String? = null,
    val meta: String? = null
)
```

- `time`：UTC epoch 毫秒；无时间点保留为离散点，不参与时间轴。
- `accuracy`：水平精度，单位米；缺失表示未知。
- `altitude`：海拔，单位米；采集链路持续保存，当前时间轴不展示海拔统计。
- `velocity`：由 GPS 保存的原始 `Location.speed`，单位 **m/s**（注意：`meta.gpsSampling.speedKmh` 是平滑后的 km/h，两者单位不同）。
- `kind`：`track` / `photo` / `waypoint` / `unknown`；另有仅用于时间轴分析、不写库的 `geofence_pause`。
- `segment`：轨迹分段标识；GPS TRACK 记录的 segment 为当前采样 session id，离开围栏暂停后生成新 segment；不同 segment 不跨段连线、不跨缺口续接。
- `meta`：JSON 扩展元数据；GPS TRACK 在 `meta.gpsSampling` 中保存采样上下文。
- 点去重键 `pointKey(lat,lng,time)`：`t:<time>:<lat7>:<lng7>`，坐标保留 7 位小数；无时间点为 `n:<lat7>:<lng7>`。

### 3.2 数据库 schema（`PointDatabase`，DB_VERSION = 7）

`points` 表：

| 列 | 类型/约束 | 说明 |
|---|---|---|
| `source_id` | TEXT NOT NULL | 来源，例如 `gps_tracker`、`manual_import`、`folder_import`、`legacy_unassigned` |
| `key` | TEXT NOT NULL | 去重键 |
| `time` | INTEGER | UTC 毫秒 |
| `lat` | REAL NOT NULL | 纬度 |
| `lng` | REAL NOT NULL | 经度 |
| `name` | TEXT | 名称（围栏合成点等可有名称，原始 GPS 通常为空） |
| `accuracy` | REAL | 精度（米） |
| `altitude` | REAL | 海拔（米） |
| `velocity` | REAL | 原始 GPS 速度（m/s） |
| `kind` | TEXT NOT NULL DEFAULT 'unknown' | 点类型 |
| `segment` | TEXT | 分段 |
| `meta` | TEXT | JSON 元数据 |
| `uploaded` | INTEGER NOT NULL DEFAULT 0 | 供“仅新增”备份使用；列名沿用旧版 |

主键 `PRIMARY KEY(source_id, key)`；索引 `idx_points_time(time)`、`idx_points_key(key)`。

`sampling_state` 表（每来源一行）：

| 列 | 说明 |
|---|---|
| `source_id` | 主键 |
| `session_id` | 采样状态所属 session |
| `state_json` | `SamplingRuntimeState` 的 JSON 编码 |
| `state_version` | 状态版本递增 |
| `updated_at` | 写入时间 |

`geofences` 表保存围栏 id、name、lat、lng、radius_meters、enabled、pause_recording、created_at。

### 3.3 GPS 点写入事务

`SamplingSessionActor.handleFix` 通过 `SamplingPointStore.commitFixState` 将 **点位 + 后置采样状态** 在同一个 SQLite 事务中提交：

1. `PointDatabase.insertGpsPointAndSamplingState(point, sourceId, sessionId, stateJson, stateVersion, nowMs)`；
2. 先查 `(source_id, key)` 是否存在；不存在才插入 points（存在则 `added = 0`，不覆盖旧点）；
3. 无论是否重复点，都 upsert `sampling_state`；
4. 任一步异常则事务回滚，抛给 Actor；
5. Actor 只有在事务成功后才提交 `nextState` / `lastSaved` / `savedCount` 到内存。

### 3.4 SharedPreferences 运行状态

`LocationTrackingService.STATUS_PREFS = "gps_tracker_state"` 保存：

- `active`、`service_heartbeat`（毫秒时间）、`last_fix`、`saved_count`；
- `desired`（用户期望记录开启）、`session_segment`、`user_stopped`、`user_paused`（历史兼容）；
- `paused_geofence_id`、`geofence_pause_periods`（围栏暂停历史）；
- `current_lat/current_lng/current_altitude/current_time`（当前显示位置，仅由接受的 Fix 更新）；
- `last_saved_lat/last_saved_lng/last_saved_time`；
- `sampling_state_json`（旧版兼容迁移）、`strategy_label`、`stationary`、`quality_degraded`、`provider_unavailable`、`hike_high_accuracy_active`。

> 注意：`sampling_state` 的权威恢复源是 SQLite `sampling_state` 表；仅当没有匹配 session 的 SQLite 行时才读取旧版 SharedPreferences JSON 并尝试迁移。

---

## 4. 采集生命周期与定位请求

### 4.1 打开应用/服务启动/恢复决策

`GpsTrackerFeature.resolveOpenAction(serviceLive, userStopped, desired, hasSession)`：

| 条件顺序 | 返回 |
|---|---|
| `serviceLive == true` | `null`（服务已运行，不重复发指令） |
| `userStopped == true` | `null`（用户明确停止后保持停止） |
| `desired == true && hasSession == true` | `ACTION_RESTORE` |
| 其他 | `ACTION_START` |

`DefaultGpsTrackerFeature.isServiceLive` 判定：

```text
isRunningInProcess == true
&& prefs.active == true
&& heartbeat > 0
&& now - heartbeat < 90_000 ms
```

服务心跳每 15 秒更新一次；90 秒容差用于避免短暂停顿误判服务死亡。

### 4.2 显式生命周期与 token

`TrackingLifecycleGate` 状态：

```text
STOPPED --START--> RUNNING（新 session，generation+1）
RUNNING --RESTORE(session)--> RUNNING（保留 session，generation+1）
RUNNING --pause()--> PAUSED（generation+1）
PAUSED --resume(newSession)--> RUNNING（新 session，generation+1）
任意非 STOPPING/DESTROYED --beginStopping()--> STOPPING（generation+1）
STOPPING --markStopped(stopGeneration)--> STOPPED（generation 匹配才成功）
任意 --destroy()--> DESTROYED（generation+1）
```

`LifecycleToken(generation, sessionId, requestId)`：

- 服务监听回调绑定注册时的 listener token；
- Actor 的 `SamplingGuard(generation, sessionId)` 在 Fix/Tick 处理前再次校验；
- 过期 generation/session 的定位回调、数据库回调、UI 更新一律丢弃；
- `LocationRequestManager` 的 requestId 保证只交付当前单次定位请求的回调；
- 这样避免停止/重启/切换配置后的迟到定位写入新会话。

### 4.3 启动与恢复入口

`LocationTrackingService.onStartCommand` 分发：

| Action | 行为 |
|---|---|
| `ACTION_STOP` | 写 `user_stopped=true`，进入停止流程，`START_NOT_STICKY` |
| `ACTION_START` | 校验权限；`lifecycle.startNewSession(newSession)`；重置采样状态/围栏/统计；应用配置并开始监听 |
| `ACTION_START_HIKE` | 等同 START，但 `hike_high_accuracy=true` |
| `ACTION_SET_HIKE` | 运行中切换会话级徒步高精度；未运行时开启则按 START_HIKE 启动 |
| `ACTION_RECONFIGURE` | 读取当前配置并应用到运行中的 Actor；未期望开启则停止 |
| `ACTION_GEOFENCES_CHANGED` | 运行中调用 `sampling.syncGeofences`，失效暂停立即解除并重算请求策略 |
| `ACTION_LANGUAGE_CHANGED` | 刷新通知栏语言 |
| `ACTION_DEBUG_MARK` | 仅 Debug 包写诊断日志，不改变记录状态 |
| `ACTION_RESTORE` / 其他 | 无存活 session 则新建；已有 session 则恢复（保留原 session，generation 递增）；不重置历史采样状态 |

启动/恢复时权限硬约束：

- 缺少位置权限：`beginStop(clearIntent=true, reason="permission_lost")`；
- Android Q+ 缺少后台定位权限且应用不在前台：心跳中检测后停止记录；
- 前台服务通知常驻，状态文本优先级：`providerUnavailable` > `geofencePaused`（“暂停中”）> `hikeHighAccuracy`（“高精度记录中”）> 默认“记录中”。

### 4.4 定位提供者选择

`LocationProviderPolicy` 只从系统 **available 且 enabled** 的 provider 中选择：

| `preferGps` | 候选顺序 |
|---|---|
| true | `gps`（需要 fine 权限）→ `fused`（Android S+ 且系统支持）→ `network` |
| false | `fused`（S+ 支持）→ `gps`（fine 权限）→ `network` |

当前 GPS TRACK 各策略的 `preferGpsProvider` 基本为 `false`（优先 fused / 系统统一调度）；围栏暂停期间仍为 `false`，但看门狗单次定位在暂停时用 `preferGps=true` 尝试 GPS，若不可用再回退当前 provider。

### 4.5 请求参数策略

`LocationTrackingService.desiredRequest` 组合三层策略：

1. **前台实时显示策略** `LiveRequestPolicy`：
   - 前台可见：`intervalMs = min(strategyIntervalMs, 5_000)`，`minDistance = 0`；
   - 后台：`intervalMs = strategyIntervalMs`，`minDistance = strategyMinDistance`；
   - 目的：前台当前定位点更新更顺滑，但落库与否仍由 Actor 的 `isSaveDue` 决定。
2. **围栏暂停策略** `PauseLocationPolicy`：
   - 暂停 + 前台：`5000 ms`，距离 0；
   - 暂停 + 后台：`60_000 ms`，距离 0；
   - 非暂停：走 `LiveRequestPolicy`；
   - `minDistance = 0`，`preferGps = false`；
   - `useHighAccuracy(geofencePaused)` 当前实现 **恒为 `true`**。
3. **系统请求注册**：
   - Android S+ 使用 `LocationRequest.Builder(intervalMs)`，`setQuality(QUALITY_HIGH_ACCURACY)`（因为 `useHighAccuracy` 恒为 true），`setMinUpdateDistanceMeters(minDistance)`，`setMinUpdateIntervalMillis(0)`（不额外限流系统投递）；
   - Android S 以下使用 `requestLocationUpdates(provider, intervalMs, minDistance, listener, Looper.getMainLooper())`；
   - 只有 `provider / interval / minDistance` 与当前请求确有变化或强制时，才移除旧监听并重新注册；请求变化会重置 `listenerSinceMs` 与 `watchdogFailureStreak`。

> 审核提示：名字叫 `LiveRequestPolicy` 和 `PauseLocationPolicy`，但系统层请求质量目前总是 `QUALITY_HIGH_ACCURACY`。这是当前实现的功耗/定位实时性取舍，详见第 12 节。

### 4.6 心跳、看门狗与单次重新检测

服务每 `15_000 ms` 启动一次心跳循环（`ensureHeartbeat`）：

1. 检查权限/后台权限；
2. 向 Actor 提交 `submitTick(now, guard)`：清理过期探针候选，获取 `requestStrategy`；
3. 通过 `applyRequest(force=false, tick.requestStrategy)` 应用策略变化；
4. `maybeRedetect(now, token)`：监听长时间没有回调时，触发一次单次定位；
5. `publishStatus(active=true)` 写状态并广播。

看门狗判定：

- `lastActivity = max(lastCallbackAtMs, listenerSinceMs)`；
- 暂停时：静默阈值 `90_000 ms`，单次探测最短间隔 `90_000 ms`；
- 非暂停时静默阈值 `DynamicSamplingController.redetectThresholdMs(stationary, intervalMs, noCallbackYet)`：
  - 尚未收到任何回调：`30_000 ms`；
  - 已静止：`120_000 ms`；
  - 其他：`max(intervalMs * 2 + 30_000, 90_000)`。
- `baseProbeGap = min(threshold, 120_000)`；
- `WatchdogBackoff.probeGapMs(base, failureStreak)`：失败次数 0 → base；1 → `max(base, 120_000)`；2 → `max(base, 300_000)`；≥3 → `max(base, 600_000)`；
- 触发条件：`silence >= threshold && now - lastSingleFixAtMs >= probeGap`；
- 单次定位由 `LocationRequestManager` 管理：同一时刻只允许一个 in-flight；默认超时由服务设为 `30_000 ms`；超时、无结果、后端异常都通过回调计数/记录；重复请求直接拒绝。

### 4.7 定位回调接收入口

`onLocation(location, token, source)`：

1. `lifecycle.accepts(token)` 失败 → 记录并丢弃；
2. 权限丢失 → 停止；
3. 更新 `lastCallbackAtMs = now`、`watchdogFailureStreak = 0`；
4. 构造 `GpsFix`：
   - `timeMs = location.time`
   - `lat / lng`
   - `accuracyMeters = hasAccuracy() ? accuracy : null`
   - `speedMps = hasSpeed() ? speed : null`
   - `speedAccuracyMps = API O+ && hasSpeedAccuracy() ? speedAccuracyMetersPerSecond : null`
   - `altitude = hasAltitude() ? altitude : null`
   - `provider = location.provider`
5. 提交 Actor：`sampling.submitFix(fix, now, guard=SamplingGuard(token.generation, token.sessionId))`；
6. 只有 Actor 返回 `ACCEPTED` 且无错误的 Fix 才更新 `currentLat/currentLng/currentAltitude/currentFixTime` 并触发状态广播；被拒收或重复时间戳的点不会移动界面当前位置标记。

---

## 5. 动态采样算法（`DynamicSamplingController`）

### 5.1 配置与默认速度区间

`DynamicSamplingConfig` 关键字段：

- `mode`：`DYNAMIC`（默认）或 `FIXED`；
- `zones`：速度区间列表，默认四档：
  
| 档位 | 速度区间 | 采样间隔 | 最小距离 | 最大精度 | 名称 |
|---|---:|---:|---:|---:|---|
| 0 | `[0, 3)` km/h | 60 s | 5 m | 50 m | 静止 |
| 1 | `[3, 8)` km/h | 30 s | 2 m | 30 m | 步行 |
| 2 | `[8, 80)` km/h | 10 s | 0 m | 30 m | 车辆 |
| 3 | `[80, +∞)` km/h | 5 s | 0 m | 50 m | 高铁飞机 |

- `hikeHighAccuracyMode`：会话级徒步高精度开关，不持久化；
- 固定档位字段 `fixedProfileId / fixedIntervalSeconds / fixedMinDistanceMeters / fixedMaxAccuracyMeters`。

`SamplingStrategy` 是请求/落库共用的策略快照，包含 `id/label/intervalSeconds/minDistanceMeters/maxAccuracyMeters/preferGpsProvider/zoneIndex/isProbe`。

特殊策略：

| 策略 | 间隔 | 最小距离 | 最大精度 | 说明 |
|---|---:|---:|---:|---|
| `high_accuracy` | 5 s | 0 m | 50 m | 徒步高精度移动档 |
| `stationary`（徒步静止） | 30 s | 0 m | 50 m | 徒步高精度静止降频 |
| `stationary`（普通动态） | 第一档 interval 限制到 60–300 s，默认 60 s | 0 m | 第一档精度（默认 50 m） | 静止优先于普通低速区间；不按距离过滤以保持轨迹连续性 |
| `probe:<targetZone>` | 3 s | 0 m | `max(当前策略精度, 目标区间精度)` | 速度区间切换/静止退出确认加速探针 |
| `hike_probe` | 5 s | 0 m | 50 m | 徒步静止时第一点疑似移动的确认探针 |
| 固定档位 | 设置值 clamp 1–3600 s | 设置值 ≥0 m | 设置值 ≥1 m | 不再做动态区间切换；仍可做跳点/精度/保存门控（`precise` 或 `fixedPreferGpsProvider` 走 high_accuracy 风格） |

`SamplingZones.validate` 校验：

- 至少 1 档、最多 12 档；
- 第一档 `minKmh = 0`；
- 每档间隔 1–3600 s，最小距离 0–1000 m，最大精度 1–1000 m；
- 只有最后一档允许 `maxKmh=null`；
- 相邻档必须连续且不重叠（前档 max 与后档 min 差不超过 EPS）。

配置损坏或校验失败时 `safeZones` 回退默认值，`fromStored` 也回退默认值，保证服务不崩溃。

### 5.2 运行时状态与策略选择

`SamplingRuntimeState` 包含：

- 当前速度档位 `currentZoneIndex`；
- 候选切换 `candidateZoneIndex/candidateSamples/candidateSinceMs/probeUntilMs/lastSwitchTimeMs`；
- 静止状态 `stationary/stationarySinceMs/anchor/exitCount` 以及“疑似静止窗口” `stillSinceMs/stillAnchorLatLng/stillAnchorAccuracy/outsideCount`；
- 最近接受点 `lastAccepted`、挂起跳点 `pendingSuspect`；
- 最近保存锚点 `lastSavedTimeMs/lastSavedLat/lastSavedLng`；
- 质量退化状态 `qualityDegraded/consecutiveQualityRejects/consecutiveGoodFixes/accuracyBaselineMeters/recoveryBaselineMeters/poorAccuracyStreak`；
- 速度历史 `speedHistory`（最多 5 条）；
- `lastStrategyId`。

策略选择函数：

```text
activeStrategyFor(state, config):
  FIXED                         -> fixedStrategy()
  hikeHighAccuracyMode == true  -> stationary ? hikeStationaryStrategy : highAccuracyStrategy
  stationary == true            -> stationaryStrategy
  else                          -> zoneStrategy(currentZoneIndex)

requestStrategyFor(state, config, nowMs):
  FIXED                         -> activeStrategy
  hike mode:
    stationary && exitCount > 0 -> highAccuracyStrategy(id="hike_probe", isProbe=true)
    else                        -> activeStrategy
  dynamic non-hike:
    stationary && exitCount > 0 -> probeStrategyFor(active, currentZoneIndex)
    candidate valid && candidateSamples > 0 && now <= probeUntil
                                -> probeStrategyFor(active, candidateZoneIndex)
    else                        -> activeStrategy
```

### 5.3 `advanceFix` 完整处理顺序

每次收到 `GpsFix`，`DynamicSamplingController.advanceFix(state, config, fix, nowMs)` 按以下 9 步处理。输入 `state`、`config` 不被原地修改，返回新状态与决策。

#### 步骤 1：基础合法性

`basicInvalidReasons(fix, lastAccepted, nowMs)`：

- 经纬度非有限或越界（lat ∈ [-90,90]，lng ∈ [-180,180]）→ `invalid_coordinates`；
- `timeMs <= 0` → `invalid_time`；
- `nowMs > 0` 且 `fix.timeMs > nowMs + 2 分钟` → `future_timestamp`；
- `nowMs > 0` 且 `nowMs - fix.timeMs > 5 分钟` → `stale_timestamp`；
- `lastAccepted != null` 且 `fix.timeMs <= lastAccepted.timeMs` → `non_increasing_time`。

#### 步骤 1.5：挂起跳点时间顺序保护

若存在 `pendingSuspect` 且 `fix.timeMs <= pending.timeMs`，直接以 `non_increasing_time` 拒收，保持 pending 可追踪，不确认迁移。

#### 步骤 2：精度存在性与全局硬上限

- `accuracyMeters == null`、非有限、`<= 0` → `missing_or_invalid_accuracy` 拒收；
- `accuracyMeters > config.maxAccuracyLimit` → `accuracy_exceeds_max_limit` 拒收。

`config.maxAccuracyLimit` 为以下策略精度上限的最大值：

- 所有启用速度区间中最大的 `maxAccuracyMeters`；
- `highAccuracyStrategy` 的 50 m；
- 若处于徒步高精度会话，`hikeStationaryStrategy` 的 50 m；
- 仅固定模式下加入当前 fixed 策略的 `maxAccuracyMeters`。

> 全局上限是硬过滤；具体策略上限在 Gate A/B 再做二次校验。

#### 步骤 3：Gate A（观察资格门控）

目的：避免精度不足的点污染速度历史、静止识别、候选切换与接受状态。

1. 用 `estimateRawSpeed(fix, lastAccepted, relocationConfirmed=false)` 估算 Gate A 速度（见 5.4）；只有 `reliable=true` 的估计才更新 `gateAHistory`；
2. 取得平滑速度 `gateASmoothed`；
3. 决定用于 Gate A 的目标档位：
   - 仅动态模式、非徒步、非静止、速度存在且当前未质量退化时，用 `targetZoneIndex(currentZoneIndex, gateA速度)`；
   - 否则用 `currentZoneIndex`；
4. 计算 Gate A 精度上限：
   - 动态模式：目标档位的 `maxAccuracyMeters`；若 `stationary=true` 取 `max(档位精度, stationaryStrategy精度)`；
   - 固定/徒步固定似模式：`activeStrategy.maxAccuracyMeters`；
5. 若 `fix.accuracyMeters > gateALimit` → 质量拒收，原因 `accuracy_exceeds_zone_limit`（普通）或 `accuracy_exceeds_strategy_limit`（固定/徒步固定似模式）。

Gate A 失败只累计质量统计，不推进 `lastAccepted`、速度历史、静止状态、候选状态、保存状态。

#### 步骤 4：不合理跳点暂缓确认

用 `isImplausibleJump(a,b)` 判定：

\[
v = \frac{\operatorname{haversineMeters}(a,b)}{(b.timeMs-a.timeMs)/1000}
\]

若 `dtMs <= 0` 或 `v > 350 m/s`（=1260 km/h），视为不合理跳点。350 m/s 常量 `MAX_PLAUSIBLE_SPEED_MPS` 为高空/民航顺风留出余量；时间轴层的 `maxPlausibleSpeedKmh` 默认是 1200 km/h，两处阈值并不完全相等，差异见第 12 节。

状态机如下（`oldLastAccepted` 存在时）：

| pending | 当前点与 pending 关系 | 当前点与 lastAccepted 关系 | 处理 |
|---|---|---|---|
| null | — | 正常 | 继续后续步骤 |
| null | — | 不合理 | 当前点记 `held_suspect`，挂起为 `pendingSuspect`，返回 `HELD_SUSPECT`（不保存） |
| 存在 | 与 pending 正常衔接 | 任意 | 认为发生真实迁移/重定位：pending 记 `jump_relocation_initial`；清 pending；`relocationConfirmed=true`；继续处理当前点 |
| 存在 | 与 pending 不合理 | 当前点与 lastAccepted 正常 | pending 记 `jump_glitch`；清 pending；当前点继续正常处理 |
| 存在 | 与 pending 不合理 | 当前点与 lastAccepted 也不合理 | pending 记 `jump_superseded`，当前点记 `held_suspect`，当前点成为新 pending；返回 `HELD_SUSPECT` |

`relocationConfirmed=true` 的作用：本次速度估算不再使用旧 `lastAccepted` 做位移速度（避免把重定位当移动），并清空速度历史。

#### 步骤 5：速度估计与平滑

见 5.4。只有 `raw != null`（可靠速度）才写入 `speedHistory`；冲突速度不进入历史；`speedReliable` 决定速度是否可用于静止与切档。

#### 步骤 6：静止识别

- 仅动态模式或徒步高精度会话运行 `StationaryDetector.update`；
- 固定模式且非徒步时，不运行静止识别，并清空静止状态字段；
- 进入/退出静止更新对应字段；`enteredStationary/exitedStationary` 用于 `stationaryChanged` 标记；
- 退出静止时：
  - 普通动态：若速度可靠，直接把 `currentZoneIndex` 设为 `zoneIndexForSpeed(smoothed)`，并清空候选/探针、更新 `lastSwitchTimeMs`；
  - 徒步高精度：不切速度区间，只清空候选/探针与更新 `lastSwitchTimeMs`。

#### 步骤 7：速度区间迟滞切换

仅在 `mode == DYNAMIC && !hikeHighAccuracyMode && !stationary && speedReliable && smoothed != null && !qualityDegraded` 时执行：

1. `target = targetZoneIndex(zones, currentZoneIndex, smoothed)`（迟滞见 5.6）；
2. `target == current`：清空候选/探针；
3. `target != current`：
   - 若候选目标相同：`candidateSamples++`；否则 `candidateZoneIndex=target`，`candidateSamples=1`，`candidateSinceMs=nowMs`，`probeUntilMs=nowMs+30s`；
   - `elapsed = nowMs - candidateSinceMs`，`sinceSwitch = nowMs - lastSwitchTimeMs`；
   - 当 `candidateSamples >= 3 && elapsed >= 3s && sinceSwitch >= 3s`：切换到目标档位，清空候选/探针，`lastSwitchTimeMs=nowMs`，`zoneChanged=true`；
   - 若尚未完成切换且 `nowMs <= probeUntilMs`：`probeUntilMs = max(probeUntilMs, nowMs + 30s)`，维持探针窗口。

其他情况（徒步、固定、静止、速度不可靠、质量退化）清空候选。

#### 步骤 8：Gate B（接受/保存资格）与质量状态

1. 以当前状态计算 `activeAfter = activeStrategyFor(next, config)`；
2. 若 `acc > activeAfter.maxAccuracyMeters`：
   - 还原接受状态与保存锚点（不推进 `lastAccepted`/`lastSaved`/pending 迁移）；
   - 记录 `accuracy_exceeds_strategy_limit`，质量拒收；
3. Gate B 通过后提交接受状态：
   - 更新质量退化/恢复状态（见 5.5）；
   - `lastAccepted = fix`、`pendingSuspect = pendingAfter`；
   - 清空 `consecutiveQualityRejects`；
   - 若质量退化则清空候选/探针。

#### 步骤 9：保存门控与元数据

- `shouldSave = isSaveDue(fix, activeAfter, next)`（见 5.7 前段）；
- `strategyChanged`：`state.lastStrategyId` 非空且与 `activeAfter.id` 不同；
- 生成 `metaJson`（`gpsSampling` 对象）；
- 返回 `FixOutcome.ACCEPTED`、策略快照、平滑速度、状态标记与日志记录。

### 5.4 速度估计、冲突与平滑

#### 5.4.1 Doppler 速度

`dopplerSpeedKmh(fix)`：

- `speedMps == null` → null；
- `speedMps` 非有限、`<0` 或 `>350 m/s` → null；
- `speedAccuracyMps != null` 时必须有限、`>=0` 且 `<= max(2.5, 0.25 * max(speedMps, 1.0))`，否则 null；
- 缺失 `speedAccuracyMps` 时 **不拒绝**，只标记 `lowConfidence`；
- 返回 `speedMps * 3.6` km/h。

#### 5.4.2 位移速度

`derivedSpeedKmh(fix, last)`：

- 需要 `last != null`，`dt = fix.time-last.time` 在 `[1000, 600000]` ms；
- 两端精度都必须是有限正数；
- 距离 `d = haversineMeters(last, fix)`；
- 不确定度 `uncertainty = accA + accB`，噪声速度 `noiseSpeed = uncertainty / dtSec`；
- 零速容差 `zeroTol = max(1.5, min(accA, accB) * 0.25)`：
  - 若 `d <= zeroTol`：只有 `noiseSpeed <= 1.5` 时返回 `0.0`，否则 null；
- 否则 `derivedMps = d / dtSec`：
  - 若 `derivedMps > 350 m/s` → null；
  - 若 `noiseSpeed > max(2.5, 0.30 * derivedMps)` → null；
  - 返回 `derivedMps * 3.6` km/h。

#### 5.4.3 速度来源融合与冲突

`estimateRawSpeed(fix, lastAccepted, relocationConfirmed)`：

1. 若 Doppler 可用：
   - 计算 `derived`（若 `relocationConfirmed=false` 且有 last）；
   - 若 derived 存在且 `speedsConflict(doppler, derived)` → 返回 `RawSpeed(doppler, source="doppler", reliable=false, conflict=true, lowConfidence=缺失speedAccuracy)`；
   - 否则返回可靠 Doppler（`reliable=true`，`lowConfidence=缺失speedAccuracy`）。
2. 若 Doppler 不可用且 `relocationConfirmed=true` → null；
3. 否则尝试 `derived`，有则返回 `RawSpeed(derived, source="displacement", reliable=true)`；
4. 都没有 → null。

冲突判据：

\[
|a-b| > \max(5.0,\ 0.35 \cdot \max(|a|, |b|)) \quad (\mathrm{km/h})
\]

冲突速度不进入历史、不用于静止/切档；但 `meta` 中仍标记 `speed_conflict`。

#### 5.4.4 速度历史与中位数平滑

- 历史最多 5 条 `SpeedObservation(timeMs, speedKmh)`；
- 新观测与上一观测时间差 `>60_000 ms` 时清空旧历史后再加入；
- 平滑时仅保留 `0 <= now - obs.time <= 60_000 ms` 的新鲜观测；
- 取最新 3 条，按速度排序：
  - 1 条：取该条；
  - 2 条：取平均；
  - 3 条：取中位数。
- 无新鲜观测返回 null。

### 5.5 质量退化与恢复

常量：

- `QUALITY_REJECT_THRESHOLD = 3`；
- `QUALITY_RECOVERY_SAMPLES = 3`。

**正常阶段**（`qualityDegraded=false`）每次 Gate B 通过时：

- `suddenlyWorse = baseline > 0 && consecutiveGoodFixes >= 3 && acc > max(20.0, baseline * 2.5)`；
- `poorStreakRaw = suddenlyWorse ? poorAccuracyStreak + 1 : 0`；
- `degraded = poorStreakRaw >= 3`；
- `goodThreshold = baseline > 0 ? max(20.0, baseline * 1.8) : acc`；
- `goodRaw = suddenlyWorse ? consecutiveGoodFixes : (acc <= goodThreshold ? consecutiveGoodFixes + 1 : 0)`；
- `goodFixes = degraded ? 0 : goodRaw.coerceAtMost(3)`；
- `poorStreak = degraded ? poorStreakRaw.coerceAtMost(2) : poorStreakRaw`；
- `newBaseline`：
  - `baseline <= 0` → `acc`；
  - `degraded || suddenlyWorse` → `baseline`（不更新基线）；
  - 否则 `baseline * 0.8 + acc * 0.2`。

**已退化阶段**（`qualityDegraded=true`）每次 Gate B 通过时：

- `recoveryBaseline = previousRecovery <= 0 ? acc : previousRecovery * 0.7 + acc * 0.3`；
- `recoveryLimit = max(30.0, recoveryBaseline * 1.5)`；
- `goodRaw = acc <= recoveryLimit ? consecutiveGoodFixes + 1 : 0`；
- 若 `goodRaw >= 3`：恢复 `degraded=false`，`goodFixes=0`，`poorStreak=0`，`newBaseline=recoveryBaseline`，`recoveryBaseline=0`；
- 否则保持 `degraded=true`，`goodFixes=goodRaw`，`newBaseline=baseline`（旧基线不更新）。

**质量拒收**（包括 Gate A/B 精度拒收与全局精度拒收）：

- `consecutiveQualityRejects++`；`consecutiveGoodFixes=0`；`poorAccuracyStreak=0`；`recoveryBaseline=0`；
- 若未退化且连续拒收 `>=3` → `qualityDegraded=true`，`consecutiveGoodFixes=0`，`recoveryBaseline=0`；
- 若退化 → 清空候选/探针。

退化期间冻结速度区间切换（候选清空），但已接受点仍可用于展示当前定位；恢复需要连续 3 个满足恢复阈值的 Gate B 通过点。

### 5.6 速度区间迟滞

`targetZoneIndex(zones, currentIndex, speedKmh)`：

```text
current = clamp(currentIndex, 0..lastIndex)
zone = zones[current]

up = zone.maxKmh
if up != null:
    upMargin = max(0.5, up * 0.10)
    if speedKmh >= up + upMargin:
        return zoneIndexForSpeed(zones, speedKmh)

if current > 0:
    down = zone.minKmh
    downMargin = max(0.5, down * 0.10)
    if speedKmh <= down - downMargin:
        return zoneIndexForSpeed(zones, speedKmh)

return current
```

即：

- 向上跨档需高于当前档上界至少 `max(0.5, 10% * 上界)`；
- 向下跨档需低于当前档下界至少 `max(0.5, 10% * 下界)`；
- 目标档本身使用半开区间 `[minKmh, maxKmh)`，最后一档无上限；
- 跨档确认仍需要连续 3 个样本、候选持续 ≥3 秒、距上次切换 ≥3 秒，并在确认期间将请求间隔缩短到 3 秒探针。

### 5.7 保存门控（`isSaveDue`）

对每个 `FixOutcome.ACCEPTED` 的 `fix`：

1. 若 `lastSavedTimeMs <= 0` → 保存；
2. `elapsed = fix.timeMs - lastSavedTimeMs`；若 `elapsed <= 0 || elapsed < strategy.intervalMs` → 不保存；
3. 若 `strategy.minDistanceMeters > 0` 且已有 `lastSavedLat/lastSavedLng`：
   - `dist = haversineMeters(lastSaved, fix)`；
   - 若 `dist < strategy.minDistanceMeters` → 不保存；
4. 否则保存。

要点：

- 间隔基于 **定位点时间戳差**，不是回调墙钟时间差；
- 当前策略为探针时，实际落库仍使用 `activeStrategy`（稳定策略），不是 `requestStrategy`（探针只改变请求频率）；
- 保存成功后通过 `confirmSaved` 更新 `lastSavedTimeMs/lastSavedLat/lastSavedLng`；
- 围栏暂停期间即使 `shouldSave=true` 也不写点（见第 6 节）。

### 5.8 `meta.gpsSampling` 结构

每个保存点的 `meta` 为 JSON：

```json
{
  "gpsSampling": {
    "strategy": "zone:2",
    "strategyLabel": "车辆",
    "zoneIndex": 2,
    "stationary": false,
    "speedKmh": 38.4,
    "speedSource": "doppler",
    "quality": "ok",
    "flags": []
  }
}
```

- `speedSource`：`doppler` / `displacement` / `unavailable`；
- `speedKmh`：平滑速度四舍五入到 0.1；不可用为 null；
- `quality`：`ok` 或 `degraded`；
- `flags` 可能包含：`quality_degraded`、`accuracy_deteriorated`、`speed_unavailable`、`speed_conflict`、`speed_accuracy_missing`、`stationary_entered`、`stationary_exited`。

### 5.9 静止识别状态机（`StationaryDetector`）

默认参数：

| 参数 | 默认值 |
|---|---:|
| `enterDurationMs` | 120 s |
| `enterSpeedKmh` | 1.0 km/h |
| `exitSpeedKmh` | 2.0 km/h |
| `exitDistanceMeters` | 25 m |
| `minToleranceMeters` | 15 m |
| `confirmSamples` | 2 |
| `uncertainEnterDurationMs` | 240 s（`enterDurationMs * 2`） |
| `uncertainToleranceFactor` | 0.75 |
| `immediateExitDistanceMeters` | 100 m |
| `immediateExitAccuracyFactor` | 4.0 |

输入：`previous` 状态、`timeMs`、`lat/lng`、`accuracyMeters`、`smoothedSpeedKmh`、`speedReliable`。

精度兜底：`accuracy = accuracyMeters(有限且>0) ?: 50.0`。

#### 已处于静止

- 锚点 `anchorLat/anchorLng`（缺失时取当前点）；
- `dist = haversine(anchor, current)`；
- `tolerance = max(25m, max(accuracy, 20) * 1.5)`；
- `hardTolerance = max(100m, max(accuracy, 20) * 4.0)`；
- `speedMoving = speedReliable && smoothedSpeedKmh >= 2 km/h`；
- `displaced = dist > tolerance`；`hardDisplaced = dist > hardTolerance`；
- 若 `hardDisplaced || speedMoving || displaced`：
  - `count = hardDisplaced ? confirmSamples : exitCount + 1`；
  - `count >= confirmSamples`（默认 2）→ 退出静止：返回 inactive 状态，重置“疑似静止窗口”到当前点，`exited=true`；
  - 否则维持 active，`exitCount=count`；
- 否则维持 active，`exitCount=0`。

#### 未处于静止

- `speedKnown = speedReliable && smoothedSpeedKmh != null`；
- `requiredDurationMs = speedKnown ? 120s : 240s`；
- `toleranceFactor = speedKnown ? 1.5 : 0.75`；
- 尚无“疑似静止窗口”或锚点缺失：以当前点建窗，`outside=0`；
- 否则：
  - `dist = haversine(stillAnchor, current)`；
  - `tol = max(15m, max(accuracy, stillAnchorAccuracy) * toleranceFactor)`；
  - `moving = speedKnown && smoothedSpeedKmh > 1 km/h`；
  - 若 `dist > tol`：
    - `outside++`；
    - 若 `outside >= 2 || moving`：把窗口重锚到当前点，`outside=0`；
  - 否则 `outside=0`；若 `moving` 则重锚到当前点；
- 判定进入静止：`timeMs - stillSince >= requiredDurationMs && (!speedKnown || smoothedSpeedKmh < 1 km/h) && outside == 0`；
  - 进入时状态 `active=true`，记录静止锚点与 `sinceMs`。
- 否则维持未静止，保留疑似窗口状态。

设计目的：

- 没有可靠速度时不能仅凭“缺失速度”快速进入静止，窗口加倍至 240 秒、容差收紧到 0.75 倍，必须零越界；
- 普通单点坐标差不退出，容差随精度放大；
- 大位移立即退出，避免离开静止后的第一个点被确认窗口拖延；
- 可靠速度 ≥2 km/h 连续确认也会退出。

---

## 6. 地理围栏暂停

### 6.1 暂停策略 `GeofencePausePolicy`

`GeofencePauseState`：

- `pausedZoneId`：当前已进入暂停的围栏；
- `pendingZoneId / pendingZoneFixes`：进入前连续确认；
- `outsideZoneFixes`：暂停中离开确认计数。

#### `reconcile(previous, zones)`

- 若 `pausedZoneId == null` → 不暂停；
- 若暂停围栏仍存在且 `enabled && pauseRecording` → 保持暂停；
- 否则（删除/禁用/关闭暂停属性）→ 立即清除暂停状态，返回 `shouldPause=false, didResume=true`；不等待下一次定位。

#### `update(previous, zones, lat, lng, accuracyMeters)`

1. 先执行 `reconcile` 合并失效围栏；
2. 若存在活动暂停围栏：
   - `margin = max(15.0, accuracyMeters ?: 0)`；
   - 若 `distance(current, zone) <= radiusMeters + margin`：保持暂停，`outsideZoneFixes=0`；
   - 否则 `outsideZoneFixes++`；若 `<2` 仍保持暂停；达到 2 次后退出暂停，`pausedZoneId=null`，`didResume=true`，记录 `departedName`；
3. 若当前不处于暂停，查找第一个 `enabled && pauseRecording && distance <= radiusMeters` 的围栏（进入判定不含精度外扩）；
   - 无匹配 → 清空 pending，不暂停；
   - 匹配：
     - 同 zone 连续计数 `pendingZoneFixes+1`；不同 zone 重置为 1；
     - 计数 `<2` → 不暂停，保持 pending；
     - 计数 `>=2` → 进入暂停：`pausedZoneId=zone.id`，清 pending，`didEnter=zone`，`shouldPause=true`。

要点：

- 进入需要 **连续 2 个 accepted fix** 落在围栏半径内；
- 离开需要 **连续 2 个 accepted fix** 超出 `半径 + max(15m, 精度)`；
- 暂停判定使用定位点本身，不用围栏中心合成点；
- 围栏删除/禁用/关闭暂停属性由 `syncGeofences` 立即解除暂停，不依赖新定位。

### 6.2 暂停期间的数据处理

`SamplingSessionActor.handleFix` 对 `ACCEPTED` 的 fix 调用 `evaluateSaveGate`：

- 调用 `GeofencePausePolicy.update` 更新围栏暂停状态；
- `geofencePaused = result.shouldPause`；
- 若此前暂停、现在离开 → 生成新的 `segmentFactory()`（当前默认 `"gps_tracker:${UUID.randomUUID()}"`），使暂停前后的轨迹不同段；
- 更新 `tracking.lastFixTimeMs = fix.timeMs`（即使暂停中）；
- 只有 `decision.shouldSave && !geofencePaused` 才构造 `TrackPoint` 并进入 SQLite 事务；
- 暂停中 `shouldSave=true` 时日志记录 `Save suppressed by pause geofence=...`，不写点、不推进 `lastSaved`。

也就是说：**围栏暂停期间不落库 GPS 点，但仍然会评估定位与暂停状态，以便发现离开围栏并恢复记录。**

### 6.3 暂停历史与时间轴合成点

`GeofencePauseHistory` 在 SharedPreferences 的 `geofence_pause_periods` 中保存 `GeofenceStayedPeriod` 列表：

```kotlin
data class GeofenceStayedPeriod(
    val zoneId: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val startTime: Long,
    val endTime: Long? = null
)
```

- `open(raw, zone, atMs)`：若已有未结束记录，同围栏则保持不变；换围栏则先给旧记录写 `endTime=max(atMs, startTime+1)`；再追加新的开放记录；
- `close(raw, atMs)`：给所有未结束记录写 `endTime=max(atMs, startTime+1)`；
- `encode` 只保留最后 `MAX_PERIODS = 300` 条；
- 服务 `updatePauseHistory(prefs, edit, newZoneId)` 在 `persistSnapshot` 时比较 `lastPersistedPausedZoneId` 与当前 `zoneId`：进入暂停则 `open`，离开则 `close`，时间使用 `System.currentTimeMillis()`（状态快照写入时刻），不是定位点时间。

`GeofencePauseHistory.syntheticPoints(periods, rangeStart, rangeEnd, nowMs=now)`：

- 对每个时间段：`rawEnd = endTime ?: nowMs`；`start = max(startTime, rangeStart)`；`end = min(rawEnd, rangeEnd)`；`end <= start` 跳过；
- 生成两个同一中心点坐标的合成点：
  - `lat/lng = zone center`；
  - `time = start` 和 `time = end`；
  - `accuracy = 10.0`；
  - `kind = KIND_GEOFENCE_PAUSE ("geofence_pause")`；
  - `segment = "geofence-pause:<zoneId>:<startTime>"`；
  - `name = zone name`（非空时）；
- 合成点不写数据库、不参与地图轨迹/热力/统计，仅供 `TimelineAnalyzer` 分析调用。

时间轴中的处理：

- `splitContinuity` 对 `prev.kind == geofence_pause && cur.kind == geofence_pause && prev.segment == cur.segment` 的情况 **不按时间空档切开**（即使暂停超过 15 分钟）；
- 合成两点位于同一位置、时长达到 15 分钟时被 `detectStays` 识别为普通 `StayEvent`（地点编号/质量按合成点计算）；
- 暂停不足 15 分钟时不会成为停留事件，且因同段不会被输出为 Gap，移动段包围盒为 0 被丢弃；
- 围栏合成点不参与 `mergeBridgedTrips`（`bridgeGap` 遇到 `KIND_GEOFENCE_PAUSE` 直接返回 null），因此围栏暂停不会被跨缺口续接进行程。

---

## 7. 轨迹连线、漂移过滤与地图渲染

### 7.1 `TrackMotionPolicy`

速度/漂移判定：

- `step(a,b)`：`dtMs = b.time - a.time`，要求 `dtMs > 0`；`distKm = haversineKm`；`speedKmh = distKm / (dtMs / 3_600_000)`；局部方向向量以中纬度为基准：`dx=(b.lng-a.lng)*cos(midLat)`，`dy=b.lat-a.lat`；
- `isDriftCandidate(step)`：`speedKmh > 300 km/h && distKm < 5 km`；
- `isExtreme(step)`：`speedKmh > 1200 km/h`；
- `continues(previous,next)`：
  - 两段速度均 >0；next ≤1200 km/h；
  - 速度比 `next/previous ∈ [0.4, 2.5]`；
  - 方向余弦 `>= 0.5`；
- `isDriftMiddle(a,b,c)`：
  - `incoming = step(a,b)`、`outgoing = step(b,c)`；任一缺失返回 false；
  - `incoming` 极速 >1200 → 返回 true；
  - 否则若 `incoming` 是漂移候选（>300 且 <5km）且 `continues(incoming,outgoing)` 为 false → 返回 true；
  - 否则 false。

`filterDrift(points, sameContext)`：

- 使用栈式回溯；每次加入一个点，当栈末尾三点同上下文（默认 `segment` 相同）且 `isDriftMiddle(a,b,c)` 时移除中间点 `b`；
- 末尾点没有后继确认时保留，避免误删真实高速段终点；
- 地图连线 `LineRules.buildRuns` 和统计 `StatsEngine` 都使用该过滤。

### 7.2 `LineRules.shouldConnect(a,b,rule)`

硬规则（优先于所有配置）：

1. 任一点是离散点（`photo`/`waypoint`）→ 不连线；
2. `a.segment != b.segment` → 不连线。

若 `rule.enabled == false`（全部连线预设）→ 返回 true（硬规则已先过滤）。

无时间点：

- 任一端 `time == null`：
  - `noTimeIsolated == true`（默认）→ 不连线；
  - 否则若 `maxDistKm > 0 && dist > maxDistKm` → 不连线；
  - 否则允许连线。

有时间点：

- `dtMin = max(0, (t2-t1)/60000)`；
- `speed = distKm / (dtMin/60)`（`dtMin > 0` 时）；
- `baseBreak` 为以下任一成立：
  - `maxGapMin > 0 && dtMin > maxGapMin`；
  - `maxDistKm > 0 && dist > maxDistKm`；
  - `maxSpeedKmh > 0 && speed != null && speed > maxSpeedKmh`；
- 若 `!baseBreak` → 返回 true；
- 若 `dtMin <= 0 || speed == null` → 返回 false；
- 长途例外（默认 `DEFAULTS`）：
  - 高铁 `allowRail`：`matchesBand(dist=0–600 km, dt≤240 min, speed=120–360 km/h)`；
  - 飞机 `allowFlight`：`matchesBand(dist=400–4000 km, dt≤480 min, speed=250–1200 km/h)`，或巡航短步进 `matchesCruiseFlightShortStep(dist>0, dtmin>0, dt≤480, dist≤4000, speed 700–1200 km/h)`；
  - 汽车长段 `allowCar`：`matchesBand(dist=30–600 km, dt≤240 min, speed=25–130 km/h)`；
- 都不满足 → false。

`matchesBand` 要求：`minKm >=0`，`maxKm >0 && maxKm >= minKm`，`minSpeed >=0 && maxSpeed >= minSpeed`，`maxGapMin >0`，且 `dist`、`dtMin`、`speed` 均在闭区间内（`dtMin >0`）。

预设规则：

| 预设 | 参数概要 |
|---|---|
| `default`（默认推荐） | maxGap 5 min，maxDist 80 km，maxSpeed 300 km/h，允许高铁/飞机/汽车长段，无时间点不连 |
| `strict` | maxGap 30 min，maxDist 20 km，maxSpeed 120 km/h，关闭全部长途例外 |
| `loose` | maxGap 240 min，maxDist 300 km，maxSpeed 350 km/h，保留全部例外 |
| `all` | `enabled=false, noTimeIsolated=false`，不做断线判断；离散点与不同 segment 仍不连 |

### 7.3 `LineRules.buildRuns`

1. 过滤掉离散点；
2. 若 `rule.enabled`，先执行 `TrackMotionPolicy.filterDrift`；
3. 按排序后的点顺序，用 `shouldConnect` 切分为若干 `runs`（每段至少 2 点）；
4. 若总点数超过 `maxPoints`（默认 30000），按全局步长 `step = ceil(total / limit)` 抽样，并保证每段首尾保留；
5. 返回适合地图渲染的折线列表。

### 7.4 `GeoJsonBuilder` 地图输出

- `pointsJson(points)`：离散点/无时间点输出 GeoJSON FeatureCollection Point；
- `runsJson(runs, zones, speedColor)`：
  - `speedColor=false`（非日视图）：每条 run 输出一条基础色 `LineString`，不按速度拆分；
  - `speedColor=true`（日视图）：
    - 每段速度优先取保存的 `TrackPoint.velocity`（m/s）两端均值；缺失则用相邻位移/时间计算 km/h；
    - 相邻段速度做 3 段滑动平均；
    - 调用 `SpeedTrackColors.colorForSpeed(zones, avgSpeed)` 得到颜色；
    - 相邻同色段合并为一条 LineString，用 properties.color 交由 MapLibre 渲染；
- `timelineTripsJson(trips)`：日时间轴所有行程路线，以行程编号分类色输出；缺口处拆线并用 `TRIP_GAP_COLOR = "#8E949E"` 输出 `kind="gap"` 灰色直线；
- `timelineTripJson(route, color, gaps)`：选中行程高亮，同样拆分缺口，额外输出起终点两个 `kind="point"` 小圆点；
- `timelineStayJson(lat,lng,color)`：选中停留点高亮；
- 坐标顺序统一 `[lng, lat]`。

---

## 8. 时间轴完整算法（`TimelineAnalyzer`）

### 8.1 时间轴事件模型

```kotlin
sealed interface TimelineEvent {
    val id: String
    val startTime: Long
    val endTime: Long
    val status: TimelineStatus      // CONFIRMED / INCOMPLETE / UNCERTAIN
    val confidence: TimelineConfidence // HIGH / MEDIUM / LOW
    val durationMs: Long get() = (endTime - startTime).coerceAtLeast(0L)
}
```

事件类型：

1. `StayEvent`
   - `id`、`placeNumber`、`lat/lng`（成员点质心）、`startTime/endTime`、`points`（原始点引用，不修改）、`linkedPhotos`、`quality`、`inferred`、`boundaryRestEvidence`；
   - 常规停留 `status = CONFIRMED`；同地缺口推断停留 `inferred = true`、`status = INCOMPLETE`、`confidence = LOW`，见 8.11.1；
2. `TripEvent`
   - `id`、`tripNumber`、`startLat/Lng`、`endLat/Lng`、`startTime/endTime`、`distanceMeters`、`avgSpeedKmh`、`route`、`quality`、`status`、`confidence`、`gaps: List<TripGap>`、`estimatedGapDistanceMeters`；
3. `GapEvent`
   - `id`、`startTime/endTime`、`reason = LOCATION_GAP`、`status = UNCERTAIN`、`confidence = LOW`。

`TripGap`：

```kotlin
data class TripGap(
    val fromTime: Long,
    val toTime: Long,
    val fromLat: Double,
    val fromLng: Double,
    val toLat: Double,
    val toLng: Double
)
```

`TimelineAnalysisStats` 包含输入/接受点数、各类排除计数、孤立跳点、连续性断点、丢弃短移动、停留/行程/缺口计数、`inferredStayCount`、`uncertainDurationMs`、`bridgedGapCount`、`demotedWeakSignalStayCount`。其中 `stayCount` 为最终展示停留总数（含推断停留），`uncertainDurationMs` 只统计剩余 `GapEvent`，不把推断停留算作未知缺口。

### 8.2 集中参数 `TimelineParams`

| 参数 | 默认值 | 语义 |
|---|---:|---|
| `minStayDurationMs` | 15 min | 停留最短持续时长 |
| `stayRadiusMeters` | 100 m | **半径**：成员点到当前簇质心的上限 |
| `stayMaxNetDisplacementMeters` | 50 m | 锚点净位移 / 首尾簇心净位移上限 |
| `maxAccuracyMeters` | 100 m | 精度过滤上限（非有限或 > 该值排除） |
| `maxGapMs` | 15 min | 连续数据断点阈值 |
| `minTripExtentMeters` | 100 m | 候选行程包围盒对角线的最小值，过滤原地漂移 |
| `maxPlausibleSpeedKmh` | 1200 km/h | 异常跳变上限（注：代码实际 `isImplausibleJump` 使用的是 `>1200 km/h` 阈值，和 `TrackMotionPolicy.MAX_SPEED_KMH` 一致；与采样层 350 m/s≈1260 km/h 的差异见第 12 节） |
| `stayMaxAverageSpeedKmh` | 2.0 km/h | 簇内累计路径平均速度上限 |
| `edgeTrimSpeedKmh` | 2.0 km/h | 首尾边界修剪速度阈值 |
| `placeMergeRadiusMeters` | 100 m | 地点编号复用半径 |
| `maxBridgeGapMs` | 60 min | 行程跨缺口续接的最大缺口 |
| `bridgeMinSpeedKmh` | 2.0 km/h | 续接缺口直线速度下限 |
| `bridgeMaxSpeedKmh` | 1200 km/h | 续接缺口直线速度上限 |
| `stayMaxMedianAccuracyMeters` | 50 m | 弱信号停留判定的精度中位数阈值 |
| `weakSignalContextWindowMs` | 120,000 ms | 弱信号周边移动证据窗口 |
| `weakSignalContextMinSpeedKmh` | 15.0 km/h | 周边移动速度阈值 |
| `weakSignalStationaryVelocityMps` | 1.0 m/s | Doppler 静止证据中位数上限 |
| `inferredStayEnabled` | true | 是否启用同地缺口推断停留；关闭后事件、ID、统计与旧版完全一致 |
| `inferredStayMaxGapMs` | 12 h | 单个缺口推断停留的最大时长 |
| `inferredStaySamePlaceMeters` | 100 m | 缺口两端同地点判定距离上限 |
| `inferredStayBoundaryAccuracyMeters` | 50 m | 推断边界点必须为有效精度且不超过该值 |

> 说明：上面 `maxPlausibleSpeedKmh` 注释写“异常跳变上限”，实际默认值 1200；采样层 `MAX_PLAUSIBLE_SPEED_MPS = 350` 等价 1260 km/h。两处不是同一个常量，但均覆盖民航巡航并留有差异余量；审核时可按“跨层阈值是否应统一”单独评估。

### 8.3 输入过滤与统计（`analyze` 第 1 步）

遍历 `rawPoints`：

- `kind == photo`：若有 time 加入 `photos`；所有 photo 都计入 `excludedDiscreteCount`；
- `kind == waypoint`：计入 `excludedDiscreteCount`，不进入分析；
- `time == null`：计入 `excludedUntimedCount`；
- 经纬度非有限或越界：计入 `excludedInvalidCount`；
- `accuracy != null && (!finite || accuracy > maxAccuracyMeters)`：计入 `excludedAccuracyCount`；
- 其余加入 `accepted`；`accepted.sortBy(time)`；`acceptedPointCount = accepted.size`。

注意：`accuracy == null` 不排除（视为精度未知，仍可分析，但置信度与弱信号判定采用 unknown 分支）；`accuracy <= 0` 在初始过滤中不单独排除，`qualityOf` 中会把 `null / 非有限 / <=0` 记为 unknown。

### 8.4 同时间戳冲突与孤立/连续跳点

#### 8.4.1 同时间戳冲突（`resolveSameTimestampConflicts`）

按 time 分组：

- 单点直接保留；
- 组内以第一个点为参考，计算到其他点的最大距离 `spread`；
- `spread <= stayRadiusMeters`（100m）：视为同刻漂移/重复采样，全部保留，后续空间聚簇处理；
- `spread > 100m`：计算每个候选的衔接代价：
  - 若 prev 存在：`score += distance(prev, candidate)`；
  - 若 next 存在：`score += distance(next, candidate)`；
  - 取代价最小者（并列取先出现者）；
- 其余点不进入 cleaned，统计为 `outliers` 的一部分（`accepted.size - cleaned.size`）。

#### 8.4.2 孤立/连续跳点（`removeSinglePointOutliers`）

1. 先做同时间戳冲突消解；
2. 顺序遍历，维护输出列表 `out`：
   - 若 prev → cur 不是不合理跳点，加入；
   - 否则从 `i+1` 向后找到第一个与 prev 合理衔接的点 `after`（扫描期间所有 cur..runEnd 都是相对 prev 不合理）；
   - `runEnd = afterIndex - 1`；
   - 若存在 `after`，且 `runEnd >= i`，且 `runEnd -> after` 仍然是不合理跳点：
     - 认为 `cur..runEnd` 是被 prev 与 after 两个正常点夹住的连续异常段，整体剔除（`i = nextIdx`）；
   - 否则：不猜测删除，保留当前 `cur`，`i++`（后续继续尝试衔接）。

`isImplausibleJump`：时间差 `dt<=0` 返回 false（注意：在时间轴清理阶段时间相同的点已合并；严格时间倒序在 split 阶段处理）；否则计算 `dist / dt` 是否 `> maxPlausibleSpeedKmh`（默认 1200 km/h）。

#### 8.4.3 室内弱信号单点往返漂移（`removeIsolatedDriftSpikes`）

在 `removeSinglePointOutliers` 之后、`splitContinuity` 之前执行，仅忽略分析点列中的孤立漂移点，不修改原始数据库与导出数据：

- 仅处理 `kind == track` 的孤立单点，且前后点都存在；相邻点已被删除时跳过，不连续删除；
- 时间递增，且与前、后点的时间差均不超过 `maxGapMs`，不跨越定位缺口；
- 该点到前后点距离均 ≥ `driftSpikeMinExcursionMeters`（默认 50m）；
- 前后点彼此距离 ≤ `driftSpikeMaxReturnGapMeters`（默认 30m），且不超过两侧跳出距离较小值的一半，形成“跳出去又跳回来”；
- 当前点有有效 Doppler 速度且 ≤ `driftSpikeMaxStationaryVelocityMps`（默认 1 m/s），相邻三点至少有 2 个有效速度且中位数 ≤ 该值；速度缺失或证据不足时保守保留。

2027-01-02 真机复算：剔除 18:17:39（跳出 123.9m / 回位 105.6m，前后点间距 21.0m）与 18:25:23（跳出 77.3m / 回位 78.4m，前后点间距 2.7m）两个零速度单点后，伪行程 3 消失，恢复 18:11–18:28 的 17.55 分钟停留；真实行程 1（2299.12m / 3.42km/h / 40 点）与行程 2（2306.45m / 3.50km/h / 44 点）保持不变。

### 8.5 连续段切分（`splitContinuity`）

输入 cleaned 有序点：

- 初始化 current 为第一个点；
- 对每对 `prev, cur`：
  - `dt = cur.time - prev.time`；
  - `jump = isImplausibleJump(prev, cur)`；
  - `samePausePeriod = prev.kind == geofence_pause && cur.kind == geofence_pause && prev.segment != null && prev.segment == cur.segment`；
  - 若 `(jump || dt >= maxGapMs) && !samePausePeriod`：
    - `dt > 0` 时 `continuityBreaks++`；
    - 结束当前段，开启新段；
  - 否则若 `dt < 0`（已排序理论上不会）：
    - 记为断点并切段，保留后续点；
  - 将 cur 加入当前段；
- 最后一段加入结果。

在 `analyze` 中，随后对每个 segment：

- 若 `segIndex > 0`，取上一段最后点 `prevEnd` 与当前段首点 `nextStart`；
- 若 `nextT - prevT >= maxGapMs`，生成 `RawGap(prevT, nextT)`；
- 注意：如果只因跳点（dt < maxGapMs）切段，不会生成 `GapEvent`；但后续 `canBridgeTrips`/`bridgeGap` 因速度或时间条件不通过时也不会补成 Gap。

### 8.6 停留识别（`detectStays`）

对每个连续 segment 独立执行：

1. `i = 0`；当 `i < n`：
2. 初始化当前簇：
   - `j = i`，`sumLat/sumLng = points[i]`，`count = 1`；
   - 当前质心 `c = points[i]`；
   - 锚点 = 起始最多 3 个点的经纬度均值（`anchorCount = min(3, n-i)`）；
3. 向后扩展 `j+1`：
   - 当前候选点必须同时满足：
     - 到当前簇质心 `c` 的距离 `<= stayRadiusMeters`（100m）；
     - 到锚点的距离 `<= stayMaxNetDisplacementMeters`（50m）；
   - 任一超限停止扩展；
   - 否则 `j++`，更新 `sum/count/c`；
4. `startT = points[i].time`，`endT = points[j].time`；若 `j > i && endT - startT >= minStayDurationMs`（15min）：
   - **边界修剪**（前后各最多剥离至仍满足 15min）：
     - 起点：`dt = t[s+1]-t[s]`；`d = dist(p[s], p[s+1])`；`speed = d / dt`；
       - 若 `d >= 10m && speed > 2 km/h && t[e] - t[s+1] >= 15min` → `s++`，继续；否则停；
     - 终点：`dt = t[e]-t[e-1]`；`d = dist(p[e-1], p[e])`；`speed = d / dt`；
       - 若 `d >= 10m && speed > 2 km/h && t[e-1] - t[s] >= 15min` → `e--`，继续；否则停；
     - `MIN_EDGE_FOR_TRIM_METERS = 10m`；
   - `keptDuration = t[e]-t[s]`；若 `e > s && keptDuration >= 15min`：
     - 调用 `isStationaryEnough(members, params)`；
     - 通过则计算成员质心 `lat = sumLat/members.size`、`lng = sumLng/members.size`，记录 `StayCandidate(startIndex=s, endIndex=e, points=members, lat, lng)`；
     - `i = e + 1`（跳过已确认停留）；
     - 否则 `i++`；
   - 不满足时长或未通过静止条件 → `i++`。

#### `isStationaryEnough(points, params)` 判据

- 点数 `<2` → false；
- 时长 `end-start < 15min` → false；
- 累计路径长度 `path = Σ haversine(p[k-1],p[k])`；
- 平均路径速度 `avg = path / (durationMs/3600000)`；
  - 若 `avg > stayMaxAverageSpeedKmh`（2 km/h）→ false；
- 首尾簇心净位移：
  - `k = minOf(3, points.size / 2).coerceAtLeast(1)`；
  - `head = mean(first k)`，`tail = mean(last k)`；
  - `net = haversine(head, tail)`；
  - 若 `net > stayMaxNetDisplacementMeters`（50m）→ false；
- 全部通过 → true。

设计意图：

- 用“质心半径 + 锚点净位移 + 路径平均速度 + 首尾净位移”多重约束，区分真实静止 GPS 抖动与慢速移动/堵车蠕行/商场慢走；
- 边界修剪剥离进入/离开簇的运动点，避免把刚到家或刚出发的点段算入停留；
- 锚点取起始最多 3 点均值，避免从停留中段开始扫描时被单点噪声当锚点（以及防止停留后缓慢驶离被吞入）。

### 8.7 弱信号停留过滤

在 `detectStays` 得到候选后，对每个候选判断：

```text
if !isWeakSignalStay(candidate.points): keep
else:
    keep = hasStationaryVelocityEvidence(candidate.points, params)
        || !hasMovingContext(cleaned, startT, endT, params)
    if !keep: stats.demotedWeakSignalStayCount++
```

#### `isWeakSignalStay(points)`

- 收集 `accuracy != null && finite && >0` 的已知精度；
- 无已知精度 → false（精度未知不走该降级分支，保持原逻辑）；
- 精度排序；中位数 `median`：
  - 奇数 n：第 n/2 个；
  - 偶数 n：中间两个平均；
- 若 `median > 50m` → true；
- 否则统计 `poor = count(accuracy > 50m)`；若 `poor * 2 > n`（超过半数）→ true；
- 否则 false。

#### `hasStationaryVelocityEvidence(points)`

- 收集有限且 `>=0` 的 `velocity`（原始 Doppler m/s）；
- 要求 `known.size >= 2 && known.size * 2 >= points.size`（至少一半点有速度）；
- 中位数 `<= 1.0 m/s` → true。

#### `hasMovingContext(sortedPoints, startTime, endTime)`

- 要求 `n >= 4`；
- 二分查找最后一个 `time < startTime` 的点下标 `beforeIdx`；
- 二分查找第一个 `time > endTime` 的点下标 `afterIdx`；
- 若 `beforeIdx < 1 || afterIdx + 1 >= n` → false（前后不足）；
- `beforeSpeed = contextSpeedBefore(beforeIdx, window=120s)`：
  - 从 beforeIdx 向前最多扫描 30 个点，直到与 beforeIdx 时间差 ≥120s 或到头；取所选较远点 `chosen` 与 `points[beforeIdx]` 的 `stepSpeedKmh`；
- `afterSpeed = contextSpeedAfter(afterIdx, window=120s)`：
  - 从 afterIdx 向后最多扫描 30 个点，直到时间差 ≥120s 或到尾；取 `points[afterIdx]` 与 `chosen` 的 `stepSpeedKmh`；
- 返回 `beforeSpeed != null && afterSpeed != null && beforeSpeed > 15 km/h && afterSpeed > 15 km/h`。

含义：

- 候选停留如果精度中位数/多数差于 50m，且前后 2 分钟窗口都存在 >15 km/h 的明显移动，则把它降级（不当作停留地点），用于隧道/高速路弱信号低速簇；
- 但如果簇内有足够多 Doppler 速度且中位数 ≤1 m/s，认定有静止证据，保留停留；
- 如果周边没有明显移动（例如山林里慢走包围的休息），`hasMovingContext=false`，保留停留。

### 8.8 移动段与原始行程（`movingRuns`）

- 对每个 segment 的 stay 候选：
  - 若 `next <= stay.startIndex - 1`：产出 `MovingRun(next, stay.startIndex - 1)`；
  - `next = stay.endIndex + 1`；
- 结束后若 `next <= lastIndex`：产出尾段 `MovingRun(next, lastIndex)`；
- 每个 moving run 生成 `RawTrip`：
  - `boundedBefore = run.fromIndex > 0 && 存在 stay.endIndex == run.fromIndex - 1`；
  - `boundedAfter = run.toIndex < segment.lastIndex && 存在 stay.startIndex == run.toIndex + 1`；
  - `points = segment.subList(fromIndex, toIndex+1)`；
  - `touchesStart = run.fromIndex == 0`；
  - `touchesEnd = run.toIndex == segment.lastIndex`；
  - `segmentIndex = segIndex`。

`RawTrip.status`：

- `boundedBefore && boundedAfter` → `CONFIRMED`；
- 仅一侧 bounded → `INCOMPLETE`；
- 两侧都无 → `UNCERTAIN`。

### 8.9 跨缺口续接（`mergeBridgedTrips`）

输入 `rawTrips` 按首点时间排序（再按末点时间）。顺序扫描，维护 `out`：

- 若 `prev = out.last()` 与当前 `trip` 满足 `canBridgeTrips`：
  - 计算 `gap = bridgeGap(prev.last, trip.first)`；
  - 合并为新的 `RawTrip`：
    - `points = prev.points + trip.points`；
    - `boundedBefore = prev.boundedBefore`；
    - `boundedAfter = trip.boundedAfter`；
    - `touchesStart = prev.touchesStart`；
    - `touchesEnd = trip.touchesEnd`；
    - `sourceRuns = prev.sourceRuns + trip.sourceRuns`；
    - `gaps = prev.gaps + gap`；
    - `segmentIndex = trip.segmentIndex`；
- 否则加入 `out`。

`canBridgeTrips(prev, next)` 全部条件：

1. `next.segmentIndex == prev.segmentIndex + 1`（只桥接相邻连续段）；
2. `prev.touchesEnd && next.touchesStart`（两段必须分别贴着缺口前后）；
3. `boundaryMoving(prev.points, atEnd=true)`：
   - 点数 `<2` 返回 true（单点碎段无法证明静止，交给 Gap 速度条件兜底）；
   - 取最后两个点 `stepSpeedKmh`，要求 `> edgeTrimSpeedKmh`（2 km/h）；
4. `boundaryMoving(next.points, atEnd=false)`：取前两个点，要求 `> 2 km/h`；
5. `bridgeGap(prev.last, next.first)` 非空。

`bridgeGap(a,b)` 条件：

- 任一端 `kind == geofence_pause` → null；
- `a.segment != b.segment` → null（不同 GPX/轨迹分段、围栏后新 session 均不续接）；
- 时间有效，`dt > 0 && dt <= maxBridgeGapMs`（60 min）；
- 直线速度：

\[
v_{\text{bridge}} = \frac{\operatorname{haversineKm}(a,b)}{dt/3600000}
\]

- `v_bridge` 有限且 `2.0 <= v_bridge <= 1200.0 km/h`；
- 返回 `TripGap(a.time, b.time, a.lat, a.lng, b.lat, b.lng)`。

合并后：

- `bridgedGaps = finalTrips.flatMap { it.gaps }`；
- `stats.bridgedGapCount = bridgedGaps.size`；
- `bridgedGapKeys = (fromTime,toTime)` 集合；
- `unbridgedGaps = rawGaps.filterNot { key in bridgedGapKeys }`；只有未桥接的原始 Gap 输出为 `GapEvent`；
- 被桥接的 Gap 只挂在 `TripEvent.gaps`，不生成 `GapEvent`。

> 里程/均速口径（2027-01-02 审查修复后）：合并后的 `TripEvent.route = prev.points + trip.points` 仍直接拼接用于渲染；但 `tripRouteMetrics(route, gaps)` 会按缺口边把路线切成连续记录切片：
> - `distanceMeters` 只累加各连续记录切片的 haversine 里程，**不包含缺口两端的直线弦长**；
> - `estimatedGapDistanceMeters` 单独汇总 `TripGap` 两端直线距离，仅作为估算信息，不进入正式里程、统计或后续汇总；
> - `avgSpeedKmh` 使用“记录片段里程 / 各连续记录切片内部首尾时间跨度之和”，**不包含缺口时间**；界面标注为“平均速度”（原“记录路段均速”）；
> - 日裁剪和跨午夜缺口沿用同一口径，跨午夜被裁掉的缺口不会在两天中重复累计估算距离或正式里程。

### 8.10 短移动过滤

对每个 `bridgedCandidates`：

- `points.size >= 2` 且 `extentMeters(points) >= minTripExtentMeters`（100m）→ 保留；
- 否则丢弃，`droppedShortMovementCount += candidate.sourceRuns`。

`extentMeters`：包围盒对角线的 haversine 距离：

- 遍历点求 `minLat/maxLat/minLng/maxLng`；
- `distanceMeters(minLat,minLng,maxLat,maxLng)`；
- 对原地 GPS 抖动稳健，避免把小幅抖动当短行程。

### 8.11 停留/地点编号、照片关联与置信度

#### 地点编号（非裁剪 `analyze`）

- 按停留开始时间排序；
- 维护 anchors 列表；
- 对每个停留质心，查找第一个距离 `<= placeMergeRadiusMeters`（100m）的 anchor：
  - 找到 → 复用 anchor 编号；
  - 否则新增 anchor，编号为 anchors.size；
- 同一个地点可产生多个 StayEvent（例如上午/下午各停留一次），但地点编号复用。

#### 停留事件字段

- `start/end` 取成员首尾点时间；
- `lat/lng = 成员经纬度均值`（质心，非球面质心，直接算术平均）；
- `linkedPhotos`：time 在 `[start,end]` 且到停留质心距离 `<= 100m` 的照片点；
- `quality = qualityOf(stay.points)`；
- `confidence`：
  - `points.size >= 3 && goodAccuracyPoints * 2 >= points.size` → `HIGH`；
  - `quality.unknownAccuracyPoints == points.size` → `LOW`；
  - 否则 `MEDIUM`；
- `status = CONFIRMED`；
- `id = "stay-$start-$placeNumber"`。

#### 行程事件字段

- 按首点时间排序；`tripNumber = index + 1`；
- `start/end` 取 route 首尾点；
- `distanceMeters = tripRouteMetrics(route, gaps).recordedDistanceMeters`：按缺口边切分连续路段，只累加缺口内路段里程，不含缺口弦长；
- `estimatedGapDistanceMeters = Σ haversine(gap.from, gap.to)`：缺口两端直线距离的估算值，不进入正式里程、统计或导出汇总；
- `avgSpeedKmh = recordedDistanceKm / (recordedDurationMs / 3600000)`：`recordedDurationMs` 为各连续记录切片内部 `lastTime - firstTime` 之和（时长需 >0，否则 0），不含缺口时间与跨缺口间隔；
- `quality = qualityOf(route)`；
- `confidence`：
  - `status == CONFIRMED && route.size >= 3 && goodAccuracyPoints > 0` → `HIGH`；
  - `status == CONFIRMED || route.size >= 3` → `MEDIUM`；
  - 否则 `LOW`；
- `id = "trip-$startMs-${index+1}"`。

#### `qualityOf(points)`

- `goodAccuracyPoints`：accuracy 非 null、有限、>0 且 `<= maxAccuracyMeters`（100m）；
- `unknownAccuracyPoints`：accuracy null、非有限或 `<=0`；
- 已知精度列表排序后计算中位数（与弱信号中位数规则一致）；
- 返回 `TimelinePointQuality(totalPoints, goodAccuracyPoints, unknownAccuracyPoints, medianAccuracyMeters)`。

### 8.11.1 同地缺口推断停留（G1–G4，2027-01-02）

在 `mergeBridgedTrips` 与短移动过滤之后独立执行 `resolveSamePlaceGapStays`，不修改既有行程桥接、`TripEvent.route`、正式里程、缺口估算距离或记录路段均速。仅当 `inferredStayEnabled=true` 时运行；关闭时直接回落到原有的“确认停留 + 剩余缺口”。

**共同条件 C0（G1–G4 复用）**：

1. 缺口时长 `15 min <= gap <= 12 h`；
2. 缺口左右边界所在事件各有至少 2 个原始点，边界点时间非空；
3. 边界点不是 `geofence_pause` 合成点；
4. 左右边界点 `segment` 均非空且相同（不同记录 Session/GPX 分段不推断）；
5. 左右边界点精度均有效（非 null、有限、>0、`<= 50 m`）；
6. 左右边界点距离 `<= 100 m`。

按缺口时间从左到右逐个判断；同一缺口若一侧同时贴着停留与行程（边界归属不唯一），保留为 `GapEvent` 不推断。

| 规则 | 边界组合 | 额外条件 | 输出 |
|---|---|---|---|
| G1 | 停留 → 停留 | 两个确认停留质心距离 `<= 100 m` | 合并为一个推断停留：时间覆盖两侧停留，points 为两侧原始点，中心取合并点质心；消费两侧原确认停留与缺口 |
| G2 | 停留 → 行程 | 左侧停留中心到右侧行程首点距离 `<= 100 m` | 推断停留结束时间延长到右侧行程首点，中心保持左侧停留中心，points 共享右侧行程边界原始点；行程不变 |
| G3 | 行程 → 停留 | 左侧行程末点到右侧停留中心距离 `<= 100 m` | 推断停留开始时间提前到左侧行程末点，中心保持右侧停留中心，points 共享左侧行程边界原始点；行程不变 |
| G4 | 行程 → 行程 | 至少一侧边界静止 | 推断停留覆盖整个缺口：时间等于缺口起止，中心取两侧边界点均值，points 仅引用两个边界原始点；记录 `boundaryRestEvidence=LEFT/RIGHT/BOTH` |

G4 边界静止判定复用 `edgeTrimSpeedKmh=2.0 km/h`：左侧取行程最后两点速度，右侧取行程最先两点速度；两侧都移动、边界点数不足或精度不满足时拒绝推断。

G1–G4 输出统一为 `inferred=true`、`status=INCOMPLETE`、`confidence=LOW`、稳定 ID `stay-inferred-<start>-<end>`。推断停留是终止节点，不会作为后续缺口端点；已被合并/延长的原确认停留退出 active，多个缺口不串联（G14 冲突按从左到右确定处理）。G10（仅稀疏原始点推断停留）明确暂缓，未实现。

跨午夜日视图：`analyzeDay` 的有效缓冲取 `max(4h, inferredStayMaxGapMs)`（默认 12h）；`clipToRange` 对推断停留保留稳定 ID、完整边界证据点与 `LOW` 置信度，仅裁剪自然日起止时间。`stats.stayCount` 计入推断停留，另有 `stats.inferredStayCount` 单独统计；推断停留消费的缺口不再生成 `GapEvent`。

### 8.12 Gap 事件

仅来自 `unbridgedGaps` 中未被 G1–G4 同地推断消费的缺口（即连续段断点且未被桥接/推断消费的原始 Gap）：

- `GapEvent(id="gap-${start}-${end}", startTime=start, endTime=end, reason=LOCATION_GAP, status=UNCERTAIN, confidence=LOW)`；
- `stats.uncertainDurationMs = gapEvents.sumOf { durationMs }`。

设计原则：**数据缺失不能被伪造成确认停留**；不能证明同地或有明确围栏暂停语义的缺口，只输出 `GapEvent` 或用于跨缺口续接，不生成 `StayEvent`。G1–G4 推断停留只是有边界证据的低置信度估计，`inferred=true / INCOMPLETE / LOW`，不补写原始点、不改变行程 route/里程/均速。

### 8.13 事件排序与不变量

最终 events：

- 包含停留、行程、缺口三类；
- 排序键：`startTime` → `endTime` → `id`；
- 分析过程中理论上互不重叠（停留与移动 run 互补，段间 Gap 位于段间空白）；测试覆盖非重叠断言、重复分析幂等（同输入同参数同输出）。

### 8.14 日视图：`analyzeDay` 与 `clipToRange`

#### 窗口

`analyzeDay(rawPoints, dayStart, dayEnd, params, zone, bufferMs=DAY_CONTEXT_BUFFER_MS)`（`DAY_CONTEXT_BUFFER_MS` 为 4h，实际有效缓冲见下）：

1. `dayEnd <= dayStart` → 返回空 `TimelineResult`；
2. 有效缓冲 `effectiveBufferMs = dayContextBufferMs(params, bufferMs)`：启用推断时取 `max(bufferMs, inferredStayMaxGapMs)`（默认 12h），关闭推断时为 `4h`；
3. `windowStart = dayStart - effectiveBufferMs`；`windowEnd = dayEnd + effectiveBufferMs`；
4. 过滤 `p.time != null && p.time in windowStart..windowEnd`；
5. 对窗口点执行完整 `analyze(...)`；
6. 调用 `clipToRange(result, dayStart, dayEnd, params, zone)`。

这样跨午夜停留/行程及最多 12 小时的跨午夜同地缺口推断都能先在完整窗口内识别，再裁剪到自然日，避免旧版“按天直接取点”把跨午夜事件生硬截断导致每天重新识别/重复或切断。

#### 停留裁剪

对 `result.stays`：

- 跳过 `startTime >= rangeEnd || endTime <= rangeStart`；
- `start = max(stay.startTime, rangeStart)`、`end = min(stay.endTime, rangeEnd)`；`end <= start` 跳过；
- `pts = stay.points.filter { time != null && time in rangeStart..rangeEnd }`（代码为闭区间）；**推断停留例外**：保留完整边界证据点，仅裁剪事件起止时间；
- `photos` 同理闭区间过滤；
- 按新的 `start` 排序；
- 重新执行地点编号（anchors 100m 复用）；
- 重新计算 quality 与 confidence（规则同 8.11，但使用裁剪后的 points）；推断停留固定保留 `LOW`；
- 常规停留重新生成 id `"stay-${newStart}-${placeNumber}"`；推断停留保留稳定 ID `stay-inferred-<原start>-<原end>`，保证跨午夜两天对应同一推断事件；
- `status` 与 `inferred`、`boundaryRestEvidence` 保留 base 值，`linkedPhotos` 为裁剪后的照片。

#### 行程裁剪

对 `result.trips`：

- 跳过 `startTime >= rangeEnd || endTime <= rangeStart`；
- `clipRouteToRange(trip.route, trip.gaps, rangeStart, rangeEnd)` 得到 `(route, gaps)`；
- `route.size < 2` 跳过；
- 取首尾点时间作为新的 start/end，`end <= start` 跳过；
- 重新计算 distance（不含缺口弦长）、estimatedGapDistance（仅保留完全落在范围内的缺口）、avgSpeed（记录路段里程/记录路段时长）、quality；
- 跨午夜缺口被日边界截断后 `clippedGaps` 为空：两天都不会累计该缺口的估算距离，也绝不会把跨缺口弦长算入当天正式里程，日期统计与完整行程口径一致；
- 按 new start 排序，`tripNumber = index + 1`，生成新 id `trip-${newStart}-${tripNumber}`；
- confidence 按裁剪后 route 重新计算；
- **status 保留 base status，不重新判定**（因为边界裁剪不改变原始事件是否由两侧停留锚定）。

#### `clipRouteToRange` 的边界插值与缺口保护

给定 `route`、`gaps`、`rangeStart`、`rangeEnd`：

1. `route.size < 2` → 空；
2. `gapPairs = gaps.map { it.fromTime to it.toTime }.toSet()`；
3. 加入所有 `time in rangeStart..rangeEnd` 的原始 route 点；
4. 若 `route.first().time < rangeStart`：
   - 找第一个 `time >= rangeStart` 的点 `bIdx`；取前一个点 `a = route[bIdx-1]`、`b = route[bIdx]`；
   - 若 `(a.time to b.time)` 不在 `gapPairs` 且 `interpolatePoint(a,b,rangeStart)` 非 null，且结果首点时间不是 `rangeStart`，则在开头插入插值点；
   - 若该间隔是 Gap，不做插值（不伪造跨缺口点）；
5. 若 `route.last().time > rangeEnd`：
   - 找最后一个 `time <= rangeEnd` 的 `aIdx` 和其后第一个 `> rangeEnd` 的 `bIdx`；
   - 若该间隔不在 `gapPairs`，则在末尾追加 `interpolatePoint(a,b,rangeEnd)`（若尾点时间不是 `rangeEnd`）；
   - 同样不跨 Gap 插值；
6. 若 points 为空 → 返回空；
7. `clippedGaps` 仅保留 **完全落在 [rangeStart, rangeEnd] 内** 且 from/to 端点在 points 中时间坐标匹配的 Gap：
   - `g.fromTime >= rangeStart && g.toTime <= rangeEnd`
   - 且 points 中存在 `(time==fromTime, lat==fromLat, lng==fromLng)`
   - 且 points 中存在 `(time==toTime, lat==toLat, lng==toLng)`；
   - 因此跨日边界的 Gap 被截断后不会保留半截灰线。

`interpolatePoint(a,b,t)`：

- 要求 time 有效、dt>0、`t in [ta,tb]`；
- `f = (t-ta)/dt`；
- 经纬度线性插值；
- 海拔：两端都有则线性插值；否则取非空一端；
- 精度：取两端有效值最小值；
- `velocity = null`；
- `kind = KIND_TRACK`；
- `segment = a.segment ?: b.segment`。

#### Gap 裁剪

对 `result.gaps`：

- 跳过 `startTime >= rangeEnd || endTime <= rangeStart`；
- `start = max(gap.startTime, rangeStart)`；`end = min(gap.endTime, rangeEnd)`；
- `end <= start` 跳过；
- 生成新 `GapEvent(id="gap-$start-$end", ...)`。

#### 裁剪后的 stats

- `stayCount / inferredStayCount / tripCount / gapCount / uncertainDurationMs / bridgedGapCount` 更新为裁剪后计数；`stayCount` 含推断停留，`inferredStayCount` 单列；
- 其余统计字段（`inputPointCount`、`acceptedPointCount`、排除计数、outliers、continuityBreaks、droppedShortMovement、demotedWeakSignalStayCount 等）保留窗口分析结果；
- 这意味着日视图展示的统计计数是“当天事件数”，但输入/过滤计数是有效缓冲窗口（默认 ±12h）口径；UI 若展示这些统计需注意口径（见第 12 节）。

#### 日视图 UI 调用链

`TvAppState.computeAndRender`：

- 仅 `selection is TimeSelection.Day` 时构建 `timelineDeferred`；
- `dayStart/dayEnd` 用设备时区 `ZoneId.systemDefault()` 计算自然日 `[00:00, 次日00:00)`；
- 读取 `gps_tracker_state` 的 `geofence_pause_periods`，按 `TimelineAnalyzer.dayContextBufferMs(TimelineParams.DEFAULT)`（默认 12h）计算窗口起点/终点，解码后调用
  `GeofencePauseHistory.syntheticPoints(periods, windowStart, windowEnd)`；
- `analysisInput = if (synthetic.isEmpty()) snapshot else snapshot + synthetic`；
- `TimelineAnalyzer.analyzeDay(analysisInput, dayStart, dayEnd, zone=zone)`；
- 地图的常规轨迹/统计仍使用当天 `filtered` 点；时间轴事件单独计算，选中事件的地图高亮来自 `GeoJsonBuilder.timelineTripJson` / `timelineStayJson`；
- 当日时间轴行程路线通过 `GeoJsonBuilder.timelineTripsJson` 写入地图源。

---

## 9. 场景覆盖矩阵

说明：以下为“代码按当前实现应产生的行为”，不等同于真实世界准确率；真实准确率需人工标注验证（当前测试为合成点 + 既有真实备份离线抽查，见第 11 节）。

| 场景 | 采集/落库行为 | 时间轴行为 | 主要依据/参数 |
|---|---|---|---|
| 家中/某地静止较久 | 静止识别进入后降频 60s（默认第一档），minDistance=0，持续保存 | 空间簇 + ≥15min + 平均速度≤2km/h + 净位移≤50m → StayEvent | `StationaryDetector`、`detectStays` |
| 红绿灯 1 分钟 | 不高频切静止；按车辆/步行策略记录 | 不足 15min，不生成停留；并入相邻行程 | `minStayDurationMs` |
| 堵车缓慢蠕行 | 速度可能落在低速档；静止识别要求持续无明显位移；不轻易进入静止 | 首尾净位移/平均路径速度可能阻止停留；若持续缓慢位移且形成非静止移动段，可能输出短行程或并入大行程 | `stayMaxAverageSpeedKmh`、`stayMaxNetDisplacementMeters` |
| 商场缓慢移动/绕圈 | 按低速档记录 | 路径平均速度或首尾净位移超限，不判停留；满足包围盒则可能形成 UNCERTAIN 行程 | 8.6 |
| GPS 漂移（真实静止） | 精度合格时仍保存；速度异常跳点可能暂挂/拒收或漂移过滤 | 簇内噪声被半径/净位移容忍；单点跳点剔除；超过阈值跳点切段或外包络过滤 | 8.4、8.6 |
| 开车长隧道（如 10km/80km/h≈7.5min，GPS 缺失） | 缺口内无点；出隧道后恢复记录 | 若缺口 <15min 且位于同一移动段内：不切段，整段 Trip；若缺口 ≥15min 且 ≤60min：两段行程在缺口两侧移动、直线速度 2–1200km/h 时续接为一趟，记录 TripGap 并在地图灰色显示；若 >60min 或速度不合理：不续接，保留 GapEvent/分段 | `splitContinuity`、`mergeBridgedTrips`、`bridgeGap` |
| 出隧道后延迟很久（缺口 ≥15min 且 ≤60min） | 同上 | 先切段，再由 `mergeBridgedTrips` 按条件续接；满足则同一行程 + TripGap，不误判停留 | 8.9 |
| 隧道内严重堵车/长时间低速蠕行 | 弱信号 + 低速簇 | 若精度中位数/多数差于 50m，且前后 2 分钟窗口都存在 >15km/h 移动，则弱信号停留被降级；若簇内有 ≥半数 Doppler 且中位数≤1m/s，保留停留；若真实停车 20min，可能输出 StayEvent（真实停车） | 8.7 |
| 高铁（300–360km/h） | 默认 5s 档（80+ 档）；采样层允许 350m/s≈1260km/h；`TrackMotionPolicy` 保留连续高速段 | 缺口 ≤60min、两端移动、直线速度 2–1200km/h → 可续接；地图连线规则保留高铁（120–360km/h, gap≤240min, dist≤600km）；不同段不续接 | 8.9、7.2 |
| 飞机巡航（约 900km/h） | 5s 档；单步位移 1–2km，不触发 `dist<5km` 漂移候选 | 直线速度 2–1200km/h、缺口 ≤60min 可续接；地图连线保留飞机（250–1200km/h 或巡航短步进 700–1200km/h，gap≤480min, dist≤4000km）；超过 1200km/h 视为异常跳点 | 8.9、7.1、7.2 |
| 徒步穿越山林弱信号休息 | 精度可能差；速度档位低；静止识别低频记录 | 若精度差但周边移动速度未同时超过 15km/h，`hasMovingContext=false` → 保留停留；避免真实休息被误杀 | 8.7 |
| 徒步慢速移动 + 隧道/弱信号缺口 | 低频点；缺口可能 15–60min | 缺口直线速度 ≥2km/h、两端 >2km/h → 可续接；2km/h 下限兼容徒步慢移 | 8.9 |
| 飞机/高铁/汽车长段地图连线 | — | `LineRules` 先判断 baseBreak，再按 rail/flight/car 例外恢复连线；`TrackMotionPolicy` 先剔除不连续高速跳点 | 7.2 |
| 跨午夜停留 | 两日都记录；跨日连续窗口看到完整停留 | `analyzeDay` 默认 ±12h 有效窗口识别，再分别裁剪：前一天事件到 23:59/次日边界，后一天从 00:00 开始；两天均可见，事件被自然日切成两个显示段（基于同一连续事件裁剪，不会在午夜被误判为新事件） | 8.14 |
| 跨午夜行程 | 同上 | 有效窗口识别整段，日裁剪时在日边界线性插值（非 Gap 处）；若跨午夜在 Gap 内则不伪造插值；前一天显示到边界、后一天从边界开始 | 8.14 |
| 跨午夜同地缺口推断 | 夜间长时间无定位，次日恢复 | 12h 上限内先由完整窗口生成推断停留，两日裁剪后保留同一稳定 ID 与证据点，按天分别计算展示时长、分别计入 `inferredStayCount` | 8.11.1、8.14 |
| 同一天多次出行 | 正常记录 | 多个停留锚点之间多个 Trip；每段独立编号与分类色 | 8.8、8.11 |
| 途中短暂停车（<15min） | 正常点 | 不形成 Stay，被并入相邻 Trip 路线；不丢点 | `minStayDurationMs` |
| 用户关闭 GPS / 关闭软件 / 强杀 / 系统断流 | 服务停止或系统无回调；无点写入 | 若缺口前后能证明同地且满足 G1–G4（15min–12h、边界精度/点数/同 segment/至少一侧静止或两侧已有停留/行程边界），可输出低置信度推断停留；否则保留 `GapEvent`。**不区分断流原因，不伪造轨迹点，不改变行程指标** | 8.11.1、8.12 |
| 室内停留导致定位中断（行程→行程） | 室内无 GNSS/系统不出点，缺口内无点；离开后恢复记录 | 两端行程边界同地（≤100m）、边界精度有效、同 segment、至少一侧边界静止（≤2km/h）→ G4 推断停留；两段行程保持独立，route/正式里程/缺口估算/记录路段均速不变 | 8.11.1 |
| 已有停留与同地缺口相邻 | 停留后长时间无定位，之后仍在该地出现行程/停留 | G1/G2/G3 按共同条件 + 停留中心/质心同地判断合并或延长为低置信度推断停留；不串联多个缺口（G14） | 8.11.1 |
| 进入围栏暂停（例如家/公司） | 连续 2 点确认进入；暂停期间不落库；离开连续 2 点确认，退出后新 segment | 暂停时间段通过合成两点生成 StayEvent（≥15min）；不作为 Gap；不跨缺口续接 | 第 6 节 |
| 删除/禁用围栏或关闭暂停属性 | `syncGeofences` 立即 reconcile，清除暂停并恢复常规请求 | 当前暂停历史在下次状态持久化时关闭；不再新增暂停合成点 | 6.1、6.2 |
| 不同 GPX `<trkseg>` / 不同 segment | 导入点保持 segment | 地图不跨段连线；时间轴 `splitContinuity` 仍会因时间/跳点断开，但 `bridgeGap` 因 `a.segment != b.segment` 不续接；不会错误合并不同轨迹段 | 7.2、8.9 |
| 照片/手动到访点 | 离散点不连线 | `excludedDiscreteCount`；只有带时间且在停留时空范围内的照片才关联为 `linkedPhotos`；不参与事件主体 | 8.3、8.11 |
| 无精度数据的历史数据 | 不因 accuracy 为 null 被过滤 | 停留置信度可能 LOW；弱信号过滤不启用（known empty）；仍可识别 | 8.3、8.7、8.11 |

---

## 10. 关键不变量与安全边界

1. **原始点只追加、不改写**：GPS TRACK 的 `points` 行不因分析结果被删除/更新；时间轴分析不写库。
2. **时间轴确定性**：`TimelineAnalyzer` 纯函数式读取输入列表并返回新事件；相同输入与 `TimelineParams` 输出一致（测试覆盖重复分析幂等）。
3. **时间轴事件不重叠**：停留、行程、缺口均由互斥区段推导；排序按 start/end/id。
4. **停留必须有真实持续时间证据**：≥15min，且通过路径平均速度与首尾净位移检查；边界修剪仍需维持 15min。
5. **数据缺失不伪装成确认停留**：连续段空档默认只生成 `GapEvent` 或用于跨缺口续接；只有满足 G1–G4 同地边界证据的缺口才生成 `inferred=true / INCOMPLETE / LOW` 推断停留，且不写原始点、不伪造 route（围栏暂停合成点是已知的“围栏内停留”语义，不是数据缺失）。
6. **跨缺口续接有物理与运动约束**：只相邻段、两端必须贴着缺口、边界移动 >2km/h、直线速度 2–1200km/h、缺口 ≤60min、非围栏暂停、同 segment。
7. **采样落库事务一致性**：点位与采样状态在同一 SQLite 事务，失败不提交内存状态；`lastAccepted`、`lastSaved` 不因失败推进。
8. **生命周期安全**：generation + session + requestId 三层校验，停止/重启后的迟到回调不能写入新会话。
9. **精度门控分层**：全局上限 → Gate A 观察资格 → Gate B 接受资格，避免精度差的点污染状态机。
10. **静止优先于低速区间**：`activeStrategyFor` 中 stationary 分支先于 zoneStrategy；静止时无距离门槛，保持低频轨迹连续性。
11. **围栏优先级最高**：通知状态、请求策略、保存门控均优先受 `geofencePaused` 约束；即使开启徒步高精度，暂停通知仍显示“暂停中”。
12. **离散点不伪装轨迹**：照片/到访点永不连线，时间轴不把照片作为轨迹事件来源。
13. **地图缺口不伪造点**：日裁剪插值仅在非 Gap 间隔执行；跨缺口只渲染灰色直线，不向原始 route 写合成点（`TripGap` 只是元数据）。
14. **同地缺口推断独立于行程**：G1–G4 在既有 `mergeBridgedTrips` 之后后处理，只消费缺口/调整停留，不修改任何 `TripEvent` 的 route、`distanceMeters`、`estimatedGapDistanceMeters`、`avgSpeedKmh`；关闭 `inferredStayEnabled` 时事件、ID 与统计与旧版完全一致；多个缺口不串联推断。

---

## 11. 当前测试证据与覆盖范围

### 11.1 最近一次本地验证（2027-01-02，G1–G4 同地缺口推断阶段）

- 单元测试：`app/build/test-results/testDebugUnitTest`
  - **48 个测试套件，433 个测试**
  - **0 失败，0 错误，1 跳过，432 通过**
  - 跳过项：`TimelineRealDataValidationSuite.validateRealBackupDays`（未设置真实备份环境变量时按设计跳过，不伪造真实数据验证）
- `lintDebug`：通过（**0 errors，35 warnings**；均为既有告警）
- `assembleDebug`：**BUILD SUCCESSFUL**（arm64-v8a / armeabi-v7a / x86 / x86_64 debug APK）
- 本轮未构建 Release、未提交/推送、未安装真机；之前的模拟器冒烟不属于本轮验证，不能当作推断停留的真机验收。

### 11.2 与 GPS TRACK/时间轴直接相关的测试套件

| 套件 | 测试数 | 覆盖重点 |
|---|---:|---|
| `TimelineAnalysisSuite` | 48 | 停留/行程/缺口主流程、同时间戳冲突、孤立/连续跳点、精度过滤、空输入/非法输入、短移动丢弃、多次出行、仅单侧停留、幂等、事件不重叠、照片关联、跨午夜等 |
| `TimelineIndoorDriftSuite` | 5 | 室内单点往返漂移剔除与停留恢复、低速连续步行保留、有速度证据急转保留、速度缺失保守保留、围栏暂停点/跨缺口不处理 |
| `TimelineInferredStaySuite` | 20 | G4 同地缺口推断：左右/双侧静止证据、两侧移动拒绝、单点/精度异常、99/101m、15min/12h 边界、行程 route/里程/均速不变、重复分析幂等、跨午夜稳定 ID、围栏暂停不吞并、不同/空 segment、关闭开关回退、关闭推断不影响隧道续接、真机模式 G1+G4 合成场景 |
| `TimelineStayGapInferenceSuite` | 13 | G1–G3 同地缺口：停留→停留合并、停留→行程/行程→停留延长、异地/超 12h/精度异常/分段不同不推断、行程指标不变、原始点引用保留、地点编号、G14 多缺口不串联、跨午夜 G1 稳定 ID、关闭开关回退 |
| `TunnelTimelineSuite` | 25 | 隧道/弱信号缺口续接：徒步慢速缺口、驾车、高铁、民航 900km/h、>1200km/h 不续接、缺口上限/下限、59:59/60:00/60:01 边界、停止后新 session 不续接、缺口正式里程与估算距离口径、弱信号停留降级、Doppler 静止证据保留、山林休息保留、双缺口估算分别累计等 |
| `CrossMidnightTimelineSuite` | 7 | 跨午夜短停留两天可见、8/12/14 小时跨午夜停留按天裁剪、跨午夜行程按天裁剪时长/里程/均速、跨午夜缺口不伪造插值且两天不计重复缺口距离、日内完整缺口只计一次、前一天晚事件不影响当日编号 |
| `TimelineGapMapJsonSuite` | 3 | 拼接过缺口路线时地图分段、灰色 gap LineString、起终点/路线坐标与属性 |
| `TimelineMapJsonSuite` | 4 | 停留/行程高亮 GeoJSON、坐标顺序、路线点顺序、少于 2 点回退 |
| `TimelinePerformanceSuite` | 4 | 规模/异常输入/重复分析性能（此前记录 60k 点约 404ms；以最新报告为准） |
| `TimelineRealDataValidationSuite` | 1 | 真实备份日离线验证（默认跳过，需要 `TIMELINE_REAL_DATA` 环境变量） |
| `DynamicSamplingSuite` | 22 | 采样状态机：速度档位、迟滞、探针、静止、质量退化/恢复、跳点暂挂、Doppler/位移速度等 |
| `SamplingRecoverySuite` | 18 | 采样状态恢复、故障恢复、pending drain 等 |
| `SamplingSessionActorSuite` | 16 | Actor 生命周期、事务失败回滚、围栏 save gate、点位/状态提交、海拔保留回归 |
| `GeofencePausePolicyTest` | 3 | 进入/退出连续确认、围栏删除/失效立即恢复 |
| `GeofencePauseHistorySuite` | 3 | 暂停历史编解码、开放/关闭、合成点生成 |
| `LocationRequestManagerTest` | 14 | 单次请求去重、超时、取消、迟到回调、提供者策略 |
| `TrackingLifecycleTest` | 10 | 生命周期状态机、generation/session token 校验 |
| `TrackMotionPolicySuite` | 3 | 高速漂移候选、连续性判断、过滤 |
| `StatsAndLineRulesSuite` | 12 | 地图连线规则、统计里程/速度、预设规则 |
| `SpeedTrackGeoJsonTest` | 4 | 速度着色 GeoJSON 分段与颜色 |
| `LocationTrackingServiceLifecycleTest` | 4 | 服务生命周期行为 |
| `Stage4ServicePersistenceTest` | 8 | 服务状态持久化 |
| `Stage5SamplingReliabilitySuite` | 12 | 采样可靠性阶段测试 |
| `GpsTrackerFeatureTest` | 3 | GPS TRACK 打开/停止/恢复策略 |

其余套件（数据备份/导入导出/热力/地图 UI 等）合计构成 47 套件总数；本表聚焦 GPS TRACK 相关覆盖。

### 11.3 已覆盖但需注意证据边界

- 上述大部分时间轴/采样测试使用 **合成点**，用于验证逻辑与边界条件，不等同真实世界准确率；
- 真实备份离线抽查此前记录为 59 天、59,706 点、56 停留/402 行程/440 Gap（该批数据的口径为工作区改动前/调整过程中的历史记录；本次文档生成时未重新执行真实备份验证，不能把其当作当前版本验收数字）；
- 真机尚未安装当前 Debug/Release 包；真机后台采集、长隧道、高铁/飞机真实信号、围栏进出真实 GNSS 行为仍需真机验收；
- 模拟器仅完成启动/弹窗/设置页/UI 冒烟，未完成真实底图下的长时间轨迹采集验收；
- 无人工标注真值，因此不能宣称准确率、召回率或误报率。

---

## 12. 审核关注点、已知边界与待确认问题

以下列出已按审查意见修复的项，以及仍需审核员关注的设计取舍/边界：

1. **系统请求质量恒为高精度**
   - `PauseLocationPolicy.useHighAccuracy()` 目前恒为 `true`，所有监听请求都使用 `QUALITY_HIGH_ACCURACY`；
   - 前后台只改变 `intervalMs/minDistance`；
   - 影响：功耗可能高于“按策略降低精度”的直觉；优势：确保 fused/GNSS 真实工作、围栏离开与弱信号场景更可靠；
   - 请审核该功耗/实时性取舍，以及后续是否需要按策略或电量模式区分。

2. **围栏暂停期间仍有 60s（后台）/5s（前台）定位流**
   - 暂停不是完全停止定位流，而是暂停落库；
   - 这是为了在无系统级 geofence 回调的情况下发现离开围栏；
   - 与“进入围栏后完全停掉定位流省电”的产品方向存在已知差距；若未来改系统 geofence，需要重新评估暂停历史与恢复流程。

3. **缺口里程与记录路段均速（已按审查意见修复）**
   - `distanceMeters` 已改为只统计连续记录路段，不含缺口两端直线弦长；
   - 新增 `estimatedGapDistanceMeters` 单独保存缺口直线估算，不进入正式里程、统计或后续汇总；
   - `avgSpeedKmh` 已改为“记录路段里程 / 各连续记录路段内部有效时间跨度之和”，不含缺口时间；
   - 地图时间轴文案已由“记录路段均速”统一为“平均速度”；
   - 日裁剪使用同一指标函数；跨午夜缺口不会在两天累计估算距离，两日正式里程之和与完整行程一致；同一行程多个缺口分别累计估算距离且正式里程不重复；
   - 已补测试：59:59/60:00/60:01 缺口边界、停止后新 session 不续接、双缺口估算分别累计、跨午夜缺口不重复计、日内完整缺口只计一次、8/12/14 小时跨午夜停留裁剪。

4. **`maxPlausibleSpeedKmh` 跨层阈值不完全统一**
   - 时间轴 `TimelineParams.maxPlausibleSpeedKmh = 1200 km/h`；
   - 采样层 `DynamicSamplingController.MAX_PLAUSIBLE_SPEED_MPS = 350 m/s ≈1260 km/h`；
   - `TrackMotionPolicy.MAX_SPEED_KMH = 1200 km/h`；
   - 差距来自单位/取整与不同层历史取值；请确认是否需要统一常量或明确文档化“采样层 1260、展示/分析层 1200”的意图。

5. **围栏暂停历史只存在 SharedPreferences，不进入 SQLite/备份导出**
   - `geofence_pause_periods` 不在 points 表，也未见备份导出/恢复逻辑的专门处理；
   - 最多保留最后 300 段（`MAX_PERIODS=300`）；
   - 开放中的时间段在 `syntheticPoints` 中以 `nowMs` 作为结束时间；服务暂停/重启期间若未触发状态差分，开放段可能仍保持 open 直至下一次变更；
   - 如跨设备恢复备份，时间轴中的围栏合成停留可能丢失或依赖当前设备 prefs；请确认是否需要把暂停历史纳入备份/数据库。

6. **日视图统计口径混合**
   - `analyzeDay` 使用默认 ±12h 有效窗口（关闭推断时 ±4h）分析后裁剪；
   - `stayCount/tripCount/gapCount/uncertainDurationMs/bridgedGapCount` 为裁剪后当天计数；`stayCount` 含推断停留，`inferredStayCount` 单独给出，`uncertainDurationMs` 只计剩余 Gap；
   - `inputPointCount/acceptedPointCount/排除计数/outliers/continuityBreaks/droppedShortMovement/demotedWeakSignalStayCount` 保留窗口分析计数；
   - 若未来在 UI 或报告中展示这些统计字段，需要明确“事件数=当天，过滤统计=有效窗口”的口径，避免误读。

7. **边界闭区间细节**
   - `analyzeDay` 的点过滤使用 `t in windowStart..windowEnd`（闭区间）；
   - `clipToRange` 的点/照片过滤使用 `in rangeStart..rangeEnd`（闭区间），而事件重叠判断使用 `start >= rangeEnd` / `end <= rangeStart` 的半开语义；
   - 恰好落在日边界的点可能同时进入相邻两天的窗口输入，但事件起止/裁剪仍按区间控制；审核可检查是否需要改成严格的 `[start,end)`。

8. **弱信号停留过滤是启发式策略**
   - 只有在有已知精度且中位数/多数 >50m 时才触发；
   - 触发后依赖“前后各有 >15km/h 移动”或“Doppler 中位数≤1m/s”；
   - 真实世界中隧道拥堵、停车等待、弱信号城市峡谷等场景可能出现边界判定差异；
   - 参数集中在 `TimelineParams`，可通过历史数据重算调参，无需数据迁移；
   - 无人工标注真值前不能声称准确率。

9. **不识别交通方式、不拆分 `TripLeg`**
   - 当前只输出停留/行程/缺口；高铁/飞机/驾车只影响采样策略、缺口续接与地图连线，不进入事件标签；
   - 如果审核关注“明确知道我这段行程走了多久、速度多少、什么方式”，当前能回答时长/里程/均速，但不能回答交通方式。

10. **海拔数据继续采集但不展示**
    - `LocationTrackingService` 仍从 `Location.altitude` 构造 `GpsFix.altitude`；
    - `SamplingSessionActor` 构造 `TrackPoint` 时继续写 `altitude`；
    - SQLite/导入导出保留海拔字段；
    - 时间轴当前不计算/不展示爬升、最高海拔、平均海拔；这是明确暂缓的需求，不属于本轮缺失。

11. **工作区状态**
    - 当前文档对应 `main`（HEAD `e308ebb`）工作区，含未提交改动：`TimelineAnalysis.kt`（G1–G4 推断）、`TvAppState.kt`（12h 合成点窗口）、`docs/qa/` 文档，以及新增测试 `TimelineInferredStaySuite.kt`、`TimelineStayGapInferenceSuite.kt`；
    - 尚未 commit / push / 发布 / 安装真机；本文第 13 节给出关键文件短哈希用于对齐快照。

12. **同地缺口推断停留是低置信度估计，不是确认事实**
    - G1–G4 只能利用缺口两侧有限的边界证据；尤其 G4 一侧静止并不能证明整个缺口期间一直停留，因此固定标记 `inferred=true / INCOMPLETE / LOW`，供内部审计与后续 UI 区分；
    - G10（稀疏原始点推断停留）按评审意见暂缓，当前不实现；G14 多缺口不串联，防止推断停留跨越多个缺口无限延长；
    - 真实 2027-01-02 数据复算只读：132 点中输出 2 个确认停留、1 个 G4 推断停留（98.4 分钟）、2 段行程、3 个剩余缺口；两段行程的 route/正式里程/缺口估算/记录路段均速与关闭推断时完全一致；
    - UI 尚未加“约/估计”标识，默认沿用现有停留行样式；是否展示由产品确认，且不得展示定位中断/边界不完整等诊断文案。

---

## 13. 文件索引与快照哈希

相关核心源码：

- `app/src/main/java/com/timelinevoyager/app/domain/TimelineAnalysis.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/DynamicSamplingController.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/StationaryDetector.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/SamplingZones.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/SamplingSessionActor.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/GeofencePausePolicy.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/GeofencePauseHistory.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/LocationRequestManager.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/TrackingLifecycle.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/TrackMotionPolicy.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/LineRules.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/GeoJsonBuilder.kt`
- `app/src/main/java/com/timelinevoyager/app/domain/SpeedTrackColors.kt`
- `app/src/main/java/com/timelinevoyager/app/LocationTrackingService.kt`
- `app/src/main/java/com/timelinevoyager/app/LocationManagerSingleFixBackend.kt`
- `app/src/main/java/com/timelinevoyager/app/feature/GpsTrackerFeature.kt`
- `app/src/main/java/com/timelinevoyager/app/feature/gpstracker/DefaultGpsTrackerFeature.kt`
- `app/src/main/java/com/timelinevoyager/app/data/Models.kt`
- `app/src/main/java/com/timelinevoyager/app/data/PointDatabase.kt`
- `app/src/main/java/com/timelinevoyager/app/data/PointRepository.kt`
- `app/src/main/java/com/timelinevoyager/app/ui/TvAppState.kt`
- `app/src/main/java/com/timelinevoyager/app/ui/MapController.kt`

关键文件 SHA-256 前 16 位（2027-01-02 快照）：

| 文件 | SHA-256 前 16 位 |
|---|---|
| `TimelineAnalysis.kt` | `fd304c790abad737` |
| `DynamicSamplingController.kt` | `1012fd283acc55d4` |
| `LocationTrackingService.kt` | `cf7ed378ee82ab48` |
| `SamplingSessionActor.kt` | `775faba0df7137d0` |
| `TvAppState.kt` | `cd21d86a9d5d4c73` |

测试与任务书：

- `docs/qa/TIMELINE_IMPROVEMENT_TASKBOOK.md`（时间轴改造任务书与执行记录）
- `docs/qa/TIMELINE_QA.md`（上一阶段 QA 记录，部分口径为旧版；如与本文冲突，以本文当前代码与测试报告为准）
- `docs/qa/TIMELINE_TEST_EXECUTION_REPORT.md`（上一阶段专项报告，可能早于当前工作区最新改动）
- `app/build/test-results/testDebugUnitTest/`（最近一轮 JUnit XML：47 套件、428 测试、0 失败/0 错误/1 跳过）

---

## 14. 建议审核员重点核对的清单

1. 时间轴 `detectStays` 的多重几何/速度约束是否满足产品对“停留”的定义，特别是缓慢移动与真实静止的区分。
2. 跨缺口续接的速度范围 `[2, 1200] km/h`、缺口上限 60 分钟、边界移动 >2km/h 是否合理覆盖驾车/高铁/飞机/徒步，同时不错误连接不相关事件。
3. 弱信号停留过滤的“精度 >50m + 前后 >15km/h + Doppler 静止证据”策略是否与目标场景一致，是否需要基于真实数据调整。
4. 日视图 ±12h 有效缓冲（关闭推断时 ±4h）与跨午夜裁剪、Gap 不插值、统计口径混合的影响。
5. 围栏暂停期间持续定位流、暂停历史不进入 SQLite/备份、暂停历史 300 条上限是否符合产品与隐私预期。
6. 已是修复项：缺口里程/记录路段均速口径已按审查意见落地，后续只需核对真实数据展示是否需要额外露出“缺口直线估算”。
7. 采样层/时间轴层 `maxPlausibleSpeed` 常量差异（1260 vs 1200 km/h）是否接受。
8. 测试覆盖是否足以覆盖真实场景；特别是真机、长隧道、高铁/飞机、山林弱信号、跨午夜真实数据验收尚未完成，不能把合成测试结果等同真实准确率。
9. G1–G4 同地缺口推断的边界证据、12h 上限、稳定 ID、关闭开关回退、不改变行程指标是否满足产品预期；G10 暂缓与 UI “约/估计”文案待确认项是否记录清楚。
