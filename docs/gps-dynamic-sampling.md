# 可配置动态 GPS 采样系统（`experiment/gps-tracker`）

实现日期：2026-12-30　基线：`experiment/gps-tracker`（HEAD `46a85f7` + 接手时工作区已有 GPS 前台服务/围栏/静止暂停改动）

本功能在既有 `LocationTrackingService`、`TrackPoint` 存储、连线与导出体系上做增量实现，不引入独立采集通道、不引入 Room、不做活动识别/机器学习/事后分段。动态采样的连续轨迹仍使用同一 `source_id = gps_tracker`、同一 `segment`、同一套 `(source_id, key)` 去重与既有 `kind` 类型隔离。

---

## 1. 修改文件清单

### 本次新增

| 文件 | 说明 |
| --- | --- |
| `app/src/main/java/com/timelinevoyager/app/domain/SamplingZones.kt` | 速度区间模型 `SpeedZone`（支持可选自定义名称，持久化到区间 JSON，旧配置缺省名回退速度范围标签）、策略模型 `SamplingStrategy`、`DynamicSamplingConfig`，默认区间、配置校验、增删、区间查找、JSON 编解码与损坏回退 |
| `app/src/main/java/com/timelinevoyager/app/domain/StationaryDetector.kt` | 静止识别纯状态机（进入/漂移容差/连续退出/定期复检状态） |
| `app/src/main/java/com/timelinevoyager/app/domain/DynamicSamplingController.kt` | 动态采样状态机：异常过滤、速度估计与平滑、迟滞切档与探针、连续质量恶化/恢复、记录门控、meta 生成、运行时状态快照与编解码 |
| `app/src/test/java/com/timelinevoyager/app/DynamicSamplingSuite.kt` | 20 个单元/集成测试（Robolectric + 仿真 GPS + 真实 `PointDatabase`） |
| `docs/gps-dynamic-sampling.md` | 本文档 |

### 本次修改

| 文件 | 说明 |
| --- | --- |
| `app/src/main/java/com/timelinevoyager/app/LocationTrackingService.kt` | 接入 `DynamicSamplingController`：恢复/持久化采样状态、按策略变更才重注册定位、看门狗单次复检、异常点 JSONL 日志、前后台/权限变化处理、进程重启恢复；状态栏/广播新增策略标签、静止、质量下降字段 |
| `app/src/main/java/com/timelinevoyager/app/data/SettingsStore.kt` | 新增 `gps_sampling_mode`（默认 `dynamic`）、`gps_high_accuracy_mode`、`gps_zones_json` 与 `gpsSamplingConfig()`，兼容保留原固定档位字段 |
| `app/src/main/java/com/timelinevoyager/app/ui/TvAppState.kt` | 动态采样/高精度/区间配置状态、`saveGpsDynamicSettings()`（校验+保存+RECONFIGURE）、`saveGpsTrackingSettings()` 走固定模式 |
| `app/src/main/java/com/timelinevoyager/app/ui/SettingsScreen.kt` | `GpsTrackingSettingsPage` 增加「动态速度区间 / 固定间隔」模式选择、区间卡片编辑器（可自定义区间名称，添加/删除/恢复默认/校验错误显示）、高精度模式开关；保留原固定档位与静止自动暂停开关 |
| `app/src/main/java/com/timelinevoyager/app/ui/MapScreen.kt` | `GlanceRow` 显示当前采样策略标签，质量下降时追加「定位质量下降」 |
| `README.md` | 更新「GPS 连续记录」功能说明（保留隐私、自动取景等既有断言文案） |

> 说明：`LocationTrackingService.kt` 在本分支接手时尚未被 Git 跟踪（属于上一轮 GPS 前台服务移植工作），本次在其上直接改造；`docs/gps-tracker-port-scope.md`、`docs/colota-technical-reference.md` 及围栏/暂停等旧改动未回退。为本地构建生成了被 `.gitignore` 忽略的 `local.properties`（指向本机 Android SDK），未纳入提交。

---

## 2. 动态采样状态机说明

### 2.1 策略与状态字段

策略 `SamplingStrategy`：`id`（`zone:i` / `probe:i` / `stationary` / `high_accuracy` / `fixed:*`）、`intervalSeconds`、`minDistanceMeters`、`maxAccuracyMeters`、`preferGpsProvider`、`zoneIndex`、`isProbe`。

运行时状态 `SamplingRuntimeState`（全量持久化到 `gps_tracker_state` SharedPreferences 的 `sampling_state_json`，损坏时回退初始态）：

- 档位：`currentZoneIndex`。
- 候选切档：`candidateZoneIndex`、`candidateSamples`、`candidateSinceMs`、`probeUntilMs`、`lastSwitchTimeMs`。
- 静止：`stationary`、`stationarySinceMs`、`stationaryAnchorLat/Lng`、`stationaryExitCount` 以及疑似静止窗口 `stillSinceMs`、`stillAnchorLat/Lng`、`stillAnchorAccuracy`、`outsideCount`。
- 记录与质量：`lastAccepted`、`lastSavedTimeMs/Lat/Lng`、`qualityDegraded`、`consecutiveQualityRejects`、`consecutiveGoodFixes`、`accuracyBaselineMeters`、`poorAccuracyStreak`。
- 速度：`speedHistory`（最多 5 个 `(timeMs, kmh)`）。
- 跳点暂缓：`pendingSuspect`；最近策略：`lastStrategyId`。

### 2.2 每条定位的处理流水线（`DynamicSamplingController.onFix(fix, nowMs)`）

1. **基础合法性**：经纬度有限且范围合法、时间戳 > 0、未来不超过 2 分钟、不早于 5 分钟前、时间严格晚于上一接受点；否则 `REJECTED` 并写日志（不计入质量恶化）。
2. **精度存在性与全局硬上限**：`accuracy` 为空/非法/≤0 拒收；超过 `maxAccuracyLimit` 拒收。`maxAccuracyLimit` 按当前模式取最宽松策略上限（动态模式 = 各区间与高精度策略最大值；固定模式才纳入自定义固定档位上限），避免未启用的固定档位放宽动态过滤。
3. **不合理跳点暂缓确认**：与 `lastAccepted` 的隐含速度 `距离/Δt > 350 m/s`（1260 km/h，高于民航巡航并留余量）时判为可疑跳点，返回 `HELD_SUSPECT` 并记入 `pendingSuspect`，不丢弃数据：
   - 下一点与待定点一致（两者之间不构成跳点）→ 确认位置迁移，待定点记 `rejected/jump_relocation_initial`，清空速度历史与待定状态，当前点继续正常评估；
   - 下一点与待定点不一致、但与旧锚点一致 → 待定点是离群跳点，记 `rejected/jump_glitch`，当前点正常接受；
   - 下一点与两者都不一致（仍为跳点）→ 旧待定点记 `rejected/jump_superseded`，新点成为待定点并继续 `HELD_SUSPECT`。
4. **速度估计与平滑**：
   - 多普勒速度：`speedMps` 有限且在 0–350 m/s；若提供 `speedAccuracyMps`，要求误差 `≤ max(2.5 m/s, 25% × max(speed, 1 m/s))`；
   - 回退位移推算：与上一接受点间隔 1–600 秒，`noiseSpeed = (accPrev + accNow) / Δt`；位移 `≤ max(8m, 0.5×误差和)` 时视为 0（若 `noiseSpeed ≤ 2.5 m/s`，否则不可用）；否则要求 `noiseSpeed ≤ max(2.5 m/s, 30% × 推算速度)` 且推算速度 ≤350 m/s；
   - 原始速度加入最多 5 条历史（与上一条间隔 >60 秒则清空重来）；平滑速度取最近 3 个新鲜样本的中位数（2 个取平均、1 个取原值）；原始速度不可用时 `speedReliable=false` 且不平滑、不切档、保持当前区间。
5. **精度门控**：动态模式下按「切档前目标区间」的精度门槛（静止时取当前区间与静止策略的较大值）过滤，避免不合格精度触发错误切档；固定/高精度模式按当前策略上限过滤。
6. **提交速度历史**。
7. **静止识别**（仅动态模式且未开启高精度模式，详见第 4 节）；退出静止时直接用平滑速度映射新档位并清空候选，同时把 `lastSwitchTimeMs` 置为当前时间。
8. **区间切换（迟滞 + 连续确认 + 探针）**：
   - 迟滞：当前档位上限 `up` 的边界，只有 `speed ≥ up + max(0.5, 10%×up)` 才考虑上调；下限 `down` 只有 `speed ≤ down - max(0.5, 10%×down)` 才考虑下调；在边界带内维持当前档位，避免反复抖动；
   - 与当前档不同时建立/累计候选：候选需连续 **3 个** 样本、持续 **≥3 秒**、距上次切档 **≥3 秒** 才真正切档；
   - 候选期间 `requestStrategy` 返回 3 秒探针 `probe:i`（仅用于请求更快回调确认，`activeStrategy` 与入库门控仍是旧档位）；探针窗口 `probeUntilMs = 当前时间 + 30 秒`，候选期间持续续期；`onTick` 发现 `now > probeUntilMs` 自动清除候选与探针，避免长期快采耗电；
   - 质量恶化期间冻结切档并清除候选；速度不可靠时清除候选。
9. **连续质量恶化与恢复**：
   - 质量拒收（精度超限等）连续 3 次 → `qualityDegraded=true`，清空候选；期间仍接受满足当前策略精度的定位，但冻结切档；
   - 正常接受点的精度基线采用 EMA（0.8/0.2）；在未恶化且已连续 3 个正常点时，若新点精度 `> max(20m, 2.5×baseline)` 视为「突然恶化」，连续 3 个这样的点 → `qualityDegraded=true`（恶化/突然恶化期间不改写基线）；
   - 恶化期间连续 3 个接受点精度 `≤ max(20m, 1.8×baseline)` → 解除恶化。
10. **记录门控与 meta**：
    - `elapsed = fix.time - lastSavedTime`；首次保存立即通过；否则要求 `elapsed ≥ strategy.intervalMs`；若策略 `minDistanceMeters > 0` 还要求距上次保存位置 ≥ 该距离；
    - 使用真实回调时间与真实坐标，不假设 Android 严格按 interval 回调；
    - 接受且 `shouldSave` 的点通过既有 `database.insertIncremental(..., "gps_tracker")` 写入，`kind=KIND_TRACK`、`segment=当前会话段`、`meta` 写入 `{"gpsSampling":{"strategy","strategyLabel","zoneIndex","stationary","speedKmh","speedSource","quality","flags"}}`；
    - 写库调用返回后 `confirmSave(fix)` 推进 `lastSaved` 基准，切换区间/修改配置都不会重置该基准，因此不会因采样间隔变化丢点或反复重复保存。

### 2.3 档位/策略总览

```
                 ┌────────────── 动态模式 & 非高精度 ──────────────┐
  zone:i（稳定） ──速度越界(迟滞外)──▶ 候选/探针 probe:target(3s, 最长30s) ──3样本&≥3s&距上次切档≥3s──▶ zone:target
        │                                   │ 超时/速度回落/质量恶化
        │                                   ▼
        │                               清候选，保持 zone:i
        ├──静止条件成立(≥120s无位移+平滑≤1km/h)──▶ stationary（区间=最低档interval夹在60–300s，minDistance=0）
        │                                              │ 可靠速度≥2km/h 或位移超容差，连续2次
        │                                              ▼
        └──────────────────────────────────── 退出静止，直接映射当前速度档位
 高精度模式 / 固定模式：直接使用 high_accuracy(5s/0m/50m, fused优先) 或 fixed 策略，清空静止与候选。
```

### 2.4 服务集成与生命周期（`LocationTrackingService`）

- `onCreate`：读取 `sampling_state_json` 恢复状态（损坏回退），注册 `PROVIDERS_CHANGED_ACTION` / `MODE_CHANGED_ACTION` 广播接收器。
- `onStartCommand`：处理 `START / RECONFIGURE / PAUSE / RESUME / RESTORE / STOP` 与空 intent：
  - `START`（或会话段为空）创建新 `gps_tracker:<UUID>` 段并 `resetSession()`，清空采样状态与统计；
  - `RECONFIGURE` 不新建段、不重置 `controller` 保存基准/最后接受点/当前档位，仅应用新配置；只有请求参数（provider / interval / minDistance）实际变化或监听为空时才重新 `requestLocationUpdates`；
  - `PAUSE` 移除监听但保留前台服务；`RESUME` 沿用原有「暂停恢复另起轨迹段」规则并重置会话；
  - `STOP` 等所有写入任务完成 → `drainPendingSuspect` 写回日志 → 清理采样状态并停止。
- Provider 选择：动态各档、探针、静止与高精度均 `preferGpsProvider=false`（优先系统 fused，缺失时回退 `gps`），避免锁屏/后台直连 `gps` 导致定位回调静默漏点；固定模式沿用同一回退策略。
- 每 15 秒心跳：检查定位权限被撤销则清理并 `stopSelf`；执行 `controller.onTick(now)` 后按需在主线程 `applyRequest`；执行静默看门狗 `maybeRedetect`：
  - 尚未收到任何回调 30 秒；
  - 静止状态 120 秒定期复检；
  - 普通状态 `max(2×当前策略间隔 + 30 秒, 90 秒)`；
  - 到阈值且未暂停时，以单个 `getCurrentLocation`（API 30+）或 `requestSingleUpdate` 请求一次即时定位（不重建服务）。这同时解决 Android 端 `minDistance > 0` 时静止不回调的问题（单次定位不受 distance 过滤）。
- 每次回调后持久化 `sampling_state_json` 与状态标签/静止/质量下降标记；通知与 `ACTION_STATUS` 广播同步新增 `strategy_label / stationary_detected / quality_degraded`。
- 进程被系统重建时：`START_STICKY`/空 intent 且 `desired=true` 时继续运行，`onCreate` 恢复状态与配置，沿用持久化的 `sessionSegment` 与保存基准；`START` 是唯一重置会话的入口。
- 异常点日志：`files/gps_tracker/rejected_fixes.jsonl`，每行一个 JSON（时间、坐标、精度、速度、速度精度、状态、原因、记录时间）；超过 512KB 轮转到 `rejected_fixes.1.jsonl`。`STOP` 时未决 `pendingSuspect` 以 `unresolved_suspect/session_ended_before_confirmation` 落盘，不静默丢失。

---

## 3. 速度区间配置说明

### 3.1 默认配置

| 区间名称 | 速度范围 | 采样间隔 | 最小移动距离 | 最大允许误差 |
| --- | --- | --- | --- | --- |
| 静止 | 0–3 km/h | 60 秒 | 5 米 | 50 米 |
| 步行 | 3–8 km/h | 30 秒 | 2 米 | 30 米 |
| 车辆 | 8–80 km/h | 10 秒 | 0 米 | 30 米 |
| 高铁飞机 | 80 km/h 以上（兜底） | 5 秒 | 0 米 | 50 米 |

速度单位统一 km/h；区间语义为 `[下限, 上限)`，最后一档 `maxKmh = null` 表示不设上限。高精度模式固定为 5 秒 / 0 米 / 50 米并优先系统 fused（GPS 仅回退）；静止策略间隔取最低档间隔夹在 60–300 秒、最小距离 0、精度上限取最低档精度。

### 3.2 校验规则（`SamplingZones.validate`，返回中文错误列表）

- 至少 1 档，最多 12 档；第 1 档下限必须为 0 km/h；最后一档必须是无上限兜底区间，且只有最后一档可为无上限；
- 相邻档位上限必须等于下一档下限：`upper > next.min` 报「重叠」，`upper < next.min` 报「缺口」；上限必须大于下限；
- 采样间隔 `1–3600` 秒（禁止 0 或负值）；最小移动距离 `0–1000` 米（禁止负值）；最大允许误差 `1–1000` 米；
- 设置页保存前校验，错误以红框与文字显示且不写入配置；已持久化 JSON 若损坏或校验失败，读取时回退默认配置，服务不会崩溃。

### 3.3 增删与恢复默认

- 添加：在兜底区间前拆分（`step = max(5, 下限×25%)`，四舍五入到 0.1 并保证 > 原下限 0.5），新旧档位继承原兜底档参数，保持 0 起始、连续、顶档无上限；
- 删除：仅剩 1 档时忽略；删除首档时下一档下限改为 0；删除中间档时由前一档继承上限并保留前一档参数；删除末档时前一档改为无上限；
- 恢复默认：一键恢复上表 4 档默认配置（静止 / 步行 / 车辆 / 高铁飞机）；
- 持久化：`tv_native_prefs.gps_zones_json`（`[{"minKmh","maxKmh","intervalSeconds","minDistanceMeters","maxAccuracyMeters","name"}]`，`name` 可选，旧配置缺省时回退显示速度范围）与 `gps_sampling_mode`、`gps_high_accuracy_mode`；固定模式字段保留用于兼容旧配置。

### 3.4 运行时应用

保存设置后通过 `ACTION_RECONFIGURE` 重配：`configure(newConfig, now)` 保留 `currentZoneIndex`（越界夹取）、`lastSaved` 与速度历史，立即重算当前策略并按需重注册定位请求；不清空轨迹、不新建 segment。修改后的采样间隔/距离/精度门槛立即用于后续记录门控与过滤。

---

## 4. 静止识别算法说明

纯状态机 `StationaryDetector`，输入为定位时间、坐标、精度、平滑速度与速度可靠性，不依赖单点坐标差：

- **疑似静止窗口（未激活时）**：无窗口锚点时以当前点建立 `stillSinceMs` 与锚点。每个新点计算与锚点距离 `dist`，容差 `tolerance = max(15m, max(当前精度, 锚点精度) × 1.5)`，用随精度放大的容差吸收 GPS 漂移：
  - `dist > tolerance` 时 `outsideCount++`；若连续 2 次超容差或可靠平滑速度 `> 1.0 km/h`，说明确实在移动，把静止窗口重锚到当前点并清 `outsideCount`；
  - `dist ≤ tolerance` 时 `outsideCount=0`；若可靠平滑速度 `> 1.0 km/h` 也重锚并重新计时；
  - 当 `now - stillSinceMs ≥ 120 秒` 且（速度不可靠或平滑速度 ≤ 1.0 km/h）且 `outsideCount == 0` → 进入静止：`stationary=true`，以当前窗口锚点为静止锚点。
- **静止期间**：退出容差 `max(25m, max(当前精度, 20m) × 1.5)`；若可靠平滑速度 `≥ 2.0 km/h` 或 `dist > 退出容差`，`stationaryExitCount++`；需要**连续 2 次**满足才退出（单个坐标差不退出、间歇漂移会清零计数）。退出后以当前点重新开始疑似静止窗口，并恢复当前平滑速度对应的速度区间（`zoneIndexForSpeed`），不新建轨迹段。
- **优先级**：静止识别优先级高于普通低速移动策略（静止时直接使用 `stationary` 策略，即使速度落在 0–3 档）；但高精度模式/固定模式下不参与，高精度模式启用时清空静止状态，固定 5 秒采样。原「静止时自动暂停记录」已移除；静止期间只做内置降频，不再额外停止保存或切段。
- **防锁死与复检**：静止时策略请求间隔为夹在 60–300 秒的最低档（静止档）间隔；服务看门狗固定每 120 秒请求一次单点即时定位，即使 `minDistance > 0` 或长时间无回调也会定期用新定位重新评估；一旦可靠速度 ≥2 km/h 或位移超容差即通过探针（3 秒）快速确认退出。
- **与真实定位的交互**：当用户把最低档 `minDistanceMeters` 设为 >0 时，部分 Android 设备/Provider 会过滤静止重复回调，此时由看门狗单次定位驱动静止进入/复检（默认 5 米时实际进入静止可能需要约 2–3 分钟）；设为 0 米则按请求间隔连续回调，约 2 分钟进入。

---

## 5. 异常 GPS 过滤规则

异常处理采用可解释的「拒收 / 暂缓确认 / 标记」策略，不把可疑数据不可逆删除：拒收与暂缓均写入 JSONL 日志（保留时间、坐标、精度、速度、速度精度），正常写入的点在 `meta.gpsSampling` 中标记质量与速度来源。

| 触发条件 | 结果/原因码 | 说明 |
| --- | --- | --- |
| 经纬度非有限或越界 | `REJECTED: invalid_coordinates` | `lat∉[-90,90]` 或 `lng∉[-180,180]` |
| 时间戳 ≤0 / 未来超过 2 分钟 / 早于 5 分钟前 / 不晚于上一接受点 | `REJECTED: invalid_time / future_timestamp / stale_timestamp / non_increasing_time` | 重复回调不会重复写库 |
| 精度为空、非有限或 ≤0 | `REJECTED: missing_or_invalid_accuracy` | 计入连续质量拒收 |
| 精度超过当前模式全局硬上限 | `REJECTED: accuracy_exceeds_max_limit` | 动态模式硬上限 = max(各区间精度, 高精度 50m)；固定模式才纳入固定档位上限 |
| 精度超过目标区间/当前策略上限 | `REJECTED: accuracy_exceeds_zone_limit / accuracy_exceeds_strategy_limit` | 切档按目标区间门槛，避免差精度触发切档；计入连续质量拒收 |
| 相对上一接受点隐含速度 > 350 m/s（1260 km/h） | `HELD_SUSPECT: implausible_jump` | 暂缓确认；下一点回原位则 `jump_glitch` 拒收旧跳点，下一点同样落在新位置则确认迁移（`jump_relocation_initial`），仍为跳点则替换待定点（`jump_superseded`） |
| 连续 3 次质量拒收，或正常精度基线连续 3 次突然 > `max(20m, 2.5×baseline)` | `qualityDegraded=true`，冻结切档、清候选；meta `flags` 追加 `quality_degraded / accuracy_deteriorated` | 不拒收满足当前精度的点；正常点连续 3 次 ≤ `max(20m, 1.8×baseline)` 后恢复 |
| 多普勒速度精度不足 | 速度标记 `speed_unavailable`，回退位移推算；不可用时保持档位 | 判定阈值 `speedAccuracy ≤ max(2.5 m/s, 25%×速度)` |
| 服务停止时仍有待定点 | 日志 `unresolved_suspect: session_ended_before_confirmation` | 不静默丢弃 |

**不会误伤真实高速交通**：过滤阈值只用于「相对时间不合理的瞬时跳点」，不是速度上限；高铁（300 km/h）、民航巡航（900 km/h）及 900 多 km/h 的测试速度均正常接受并进入 80+ 档。单个速度尖峰不会直接切档（最近 3 个新鲜样本中位数），必须连续样本与迟滞确认。质量恶化期间接受的定位在 meta 中明确标记，不冒充正常质量点。

---

## 6. 轨迹连续性与既有能力

- 不同速度区间、静止进入/退出、探针确认、配置修改、RECONFIGURE 均**不创建新 segment**；只有原有规则（手动暂停恢复、启停记录、围栏暂停恢复、静止自动暂停恢复）切段。
- 保留既有 `LineRules` 断线、长距离交通例外、照片点/到访点永不连线与不参与里程/回放/统计的隔离；动态采样点仍为 `KIND_TRACK` 普通轨迹点。
- 写入继续通过 `database.insertIncremental(listOf(point), "gps_tracker")`，`(source_id, key)` 去重不变；meta 仅追加 `gpsSampling` 字段，不改变既有字段与导出格式（JSON/GeoJSON/GPX/CSV 按原逻辑导出 meta）。
- 测试覆盖跨档位保存点在 `PointDatabase` 中同一 segment、全部 `LineRules.shouldConnect` 为真、重复插入返回 0、meta 可解析且 H3/回放/统计读取的 `velocity/accuracy/time` 正常保留。

---

## 7. 单元测试与集成测试结果

测试类：`app/src/test/java/com/timelinevoyager/app/DynamicSamplingSuite.kt`（Robolectric `sdk=34`）。仿真 `Sim` 使用与生产一致的 `DynamicSamplingController`、真实默认/自定义区间与坐标位移（米 → 经纬度），保存门控按真实回调时间计算，并把保存点写入真实 `PointDatabase` 验证集成。

20 个测试覆盖：

| 用户验收场景 | 测试方法 | 覆盖要点 |
| --- | --- | --- |
| 配置校验 / 默认 / 增删 / 恢复 | `defaultZonesAndValidation`、`addRemoveAndResetKeepCoverageContiguous`、`jsonRoundTripAndCorruptFallback` | 重叠、缺口、非 0 起始、零间隔、负距离、零精度、兜底档约束；添加拆分、删除合并、上限 12 档、恢复默认；JSON 往返与损坏回退 |
| 设置持久化 | `settingsStorePersistsDynamicConfigAndModes` | 动态/高精度/区间 JSON 写入读取、固定模式策略转换 |
| 静止状态 | `stationaryDetectionDriftPriorityAndResume` | 2 分钟进入静止、静止策略 300s/0m、静止 300s 无位移也保存、±8m 漂移与精度 20m 不误退、单个 60m 越界不退出、连续移动退出并恢复 zone:1 |
| 各速度档位真正采用对应配置 | `eachSpeedMapsToExpectedZoneStrategy` | 2/5/15/25/50/100/300/900 km/h 分别落入 zone:0/1/2/2/3/4/4/4，校验 interval/minDistance/maxAccuracy 与稳定请求；900 km/h 不被过滤 |
| 慢速/正常步行、骑行、电动车、城市/高速汽车、高铁 | 同上 + `longRunStaysBoundedWithoutDuplicatesOrFlapping` | 5、15/18、25、50、100、250/300 km/h；长时间 140 分钟（含静止 60 分钟）无重复、无漏保存、切换次数有界、静止段低频保存 |
| 实际回调时间与门控 | `saveGatingUsesActualCallbackTimingAndDistance` | 间隔 30s 档：29s 不保存、31s 保存；最小距离 2m 未达不保存 |
| 高精度模式 | `highAccuracyModeOverridesZonesAndStationary` | 高精度模式静止 200s 不进入静止、固定 5s/0m/50m/GPS 优先、41 个 5s 点全部保存；关闭后静止识别恢复 |
| 速度突然跳变 | `singleSpeedSpikeDoesNotSwitchAndSustainedChangeUsesProbe` | 走路中单帧 100km/h 尖峰不切档；持续 50km/h 先 3 秒探针（记录策略仍为旧档），连续确认后切 zone:3 |
| 档位边界反复波动 | `hysteresisPreventsBoundaryFlapping` | 3km/h 边界（2.8/3.2）与 8km/h 边界（7.8/8.2）各 30 点无切档 |
| 速度不可用回退 | `unreliableSpeedHoldsZoneAndDisplacementFallbackWorks` | 精度差且无多普勒：保持 zone:1、meta `speed_unavailable`；精度好无多普勒：位移推算 15km/h 切 zone:2 且 `speedSource=displacement`；多普勒速度精度不足判定 |
| 定位精度恶化 | `accuracyDegradationRejectsAndFreezesUntilRecovery` | 40m 对 zone:1 拒收 `accuracy_exceeds_zone_limit`；连续 100m 拒收并进入 `qualityDegraded`；3 个正常点解除后恢复切档；精度基线突然恶化（26m）触发降级标记 |
| 跳点/异常/重复 | `jumpOutlierHeldThenRejectedOrRelocationConfirmed`、`invalidCoordinatesTimeAndDuplicatesAreRejected` | 2.2km/5s 跳点暂缓；回原位判 glitch 拒收；再次跳且下一点留在新位置确认迁移；非法坐标、零时间、未来/过期、重复时间、缺失精度、精度异常 |
| GPS 暂时丢失后恢复 | `gpsLossThenRecoverySavesImmediately` | 丢失 10 分钟后恢复，首点因实际间隔足够立即保存，不产生重复 |
| 用户修改采样配置 | `midSessionConfigChangeAppliesWithoutResettingTrajectoryAnchor` | 修改 zone:1 间隔 30→20s 后不重置档位/保存基准/最后接受点，前 15s 不保存、20s 保存；损坏空配置回退默认不崩溃 |
| 后台服务重启/进程恢复 | `runtimeStateSnapshotRoundTripRestoresContinuity` | 快照 JSON 编解码往返、新 controller 恢复后档位/保存时间基准/速度历史一致，恢复后不重复保存且按原 30s 基准继续；损坏快照回退初始态 |
| 定期复检/探针超时 | `stationaryRedetectThresholdAndCandidateProbeExpires` | 看门狗阈值：静止 120s、普通 `max(2×interval+30s,90s)`、未回调 30s；探针窗口内保持探针，超时自动回稳定请求 |
| 数据库与轨迹连续性（集成） | `databaseKeepsSingleSegmentAndMetaAcrossZoneSwitches` | 步行→汽车→步行跨档位写入真实 `PointDatabase`：同一 segment、全部 `KIND_TRACK`、`velocity/accuracy/time` 保留、`meta.gpsSampling` 覆盖不同档位、重复插入返回 0、`LineRules.shouldConnect` 跨档位全为 true |

**验证命令与结果（2026-12-30，worktree 根目录）**

```
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew :app:testDebugUnitTest --offline
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew :app:assembleDebug --offline
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew :app:lintDebug --offline
git diff --check
```

- `:app:testDebugUnitTest`：全部测试通过（含既有 `DataSafetySuite`、`GeofencePausePolicyTest`、`ExplorationSuite`、`AdminBoundarySuite` 等，以及新增 `DynamicSamplingSuite` 20/20）。
- `:app:assembleDebug`：通过，生成 `app/build/outputs/apk/debug/app-*.apk`（debug 包名后缀 `.gpsdev`）。
- `:app:lintDebug`：通过（0 error；保留既有非阻断 warning，如 `MainActivity` 静态状态、主题 minSdk 提示等）。此前新增的 `MissingPermission` 错误已通过在 `requestSingleFix` 权限显式检查处加 `@SuppressLint("MissingPermission")` 注释解决。
- `git diff --check`：通过（无空白错误）。

---

## 8. 实际采集日志（Pixel 6 API 35 模拟器 `emulator-5554`）

> 仅操作模拟器；真机（一加 Ace 3）未连接/未写入任何命令。所有 adb 命令显式带 `-s emulator-5554`。
> 为在数分钟内覆盖全部档位，模拟器实测使用**压缩区间配置**（通过应用 SharedPreferences 的 `gps_zones_json` 写入，速度边界与默认一致，仅缩短间隔、全部最小距离 0、精度上限 50 米）：`0–3:10s/0m/50m；3–8:8s/0m/50m；8–30:6s/0m/50m；30–80:5s/0m/50m；80+:4s/0m/50m`。真实设备上直接使用设置页默认/自定义配置，逻辑相同。
> 位置通过模拟器控制台 `adb -s emulator-5554 emu geo fix <lng> <lat> 300 8 <knots>` 注入；Android GNSS 会按当前 `LocationRequest` 的 interval 节流回调，速度来自注入的 knots（日志 `speedKmh` 为平滑后的值）。

### 8.1 采集结果摘要

共进行了 3 段真实前台服务采集（Pixel 6 API 35 模拟器，`emulator-5554`，debug APK `app-arm64-v8a-debug.apk`，包名 `com.timelinevoyager.app.gpsdev`），数据库 `tv_native.db` 拉回后用 `sqlite3` 核对：

| 场次 | 时间（模拟器日志） | 注入场景 | 实际结果 |
| --- | --- | --- | --- |
| Session 1 | 12:35:56–12:38:10 | 0 km/h 静止不动约 132 秒 | 启动后先短暂使用缓存位置（speed 5 km/h）触发 `probe:1`，3 秒后第一帧真实静止定位取消候选回到 `zone:0`；随后每 ~10 秒保存一个 `zone:0` 点（meta `speedKmh=0`）；第 ~128 秒识别为静止，日志 `Location request updated provider=gps interval=120000ms distance=0.0m strategy=stationary label=静止 · 120秒`；静止后首帧与上一帧时间相同被 `REJECTED [non_increasing_time]` 去重，未重复写库；STOP 清理状态。本场 13 点，全部 `zone:0`。 |
| Session 2 | 12:38:13–12:41:37 | 步行 5 → 骑行 18 → 城市汽车 50 → 高速 100 → 高铁 250 km/h；随后跳点注入；再停止注入 25 秒后恢复 50 km/h | 单一 `segment = gps_tracker:f8cc2da9-629b-42f9-9e86-4ac9cfa666f6`，共 37 点；每次升档均先切 3 秒探针再按真实回调确认：`probe:1`→`zone:1(8s)`、`probe:2`→`zone:2(6s)`、`probe:3`→`zone:3(5s)`、`probe:4`→`zone:4(4s)`；高铁 250 km/h 稳定在 `zone:4` 每 4 秒落库，未被误判异常；跳点（+0.05°≈5.5km）返回 `Fix HELD_SUSPECT reasons=[implausible_jump]`，下一帧回到轨道后接受并在 `rejected_fixes.jsonl` 记录 `jump_glitch`；停止注入期间模拟器 GNSS 持续重发最后位置（速度仍为 250 km/h），恢复帧与最后接受点相距约 1.5km/4s 被 `HELD_SUSPECT`，下一帧一致后确认迁移并接受（journal `jump_relocation_initial`），随后 `probe:3`→`zone:3(5s)`；STOP 正常。 |
| Session 3 | 12:41:40–12:42:08 | 写入 `gps_high_accuracy_mode=true` 后启动，注入 0 km/h 静止约 26 秒 | 请求 `provider=gps interval=5000ms distance=0.0m strategy=high_accuracy label=高精度 · 5秒`；首帧缓存旧位置与下一帧构成跳点被暂缓并在下一点确认迁移；之后每 5 秒保存一点（12:41:50/55、12:42:00/05 共 4 个高精度点），`stationary=false`，未被静止降频覆盖；STOP 正常。 |

说明：上述“GPS 丢失”场次里模拟器在停止注入后仍重复回放最后位置并保留最后速度，因此没有得到“25 秒无任何回调后再恢复”的干净实机日志；干净的无回调丢失恢复由单元测试 `gpsLossThenRecoverySavesImmediately` 覆盖（丢失 10 分钟后首点立即保存）。另外 Session 1/2/3 启动时 `getCurrentLocation` 偶发返回约 9 秒前的缓存位置（日志 `Single fix (service_start) ageMs≈9000`），该点作为新会话首点保存，重复到达的同一时间戳回调被 `non_increasing_time` 拒绝。

### 8.2 关键日志摘录

**Session 1 — 静止识别（节选）**

```
12:35:56.392 [GpsTracker] GPS tracking start action=...START_GPS_TRACKING mode=DYNAMIC highAccuracy=false strategy=0–3 km/h · 10秒
12:35:56.420 [GpsTracker] Location request updated provider=gps interval=3000ms distance=0.0m strategy=probe:1 label=确认 3–8 km/h
12:35:59.995 [GpsTracker] Saved point ... lat=29.5 lng=106.5 acc=5.0 speedKmh=2.5 strategy=zone:0 zone=0 stationary=false degraded=false
12:35:59.998 [GpsTracker] Location request updated provider=gps interval=10000ms distance=0.0m strategy=zone:0 label=0–3 km/h · 10秒
12:36:13.866 [GpsTracker] Saved point ... lat=29.5 lng=106.5 acc=5.0 speedKmh=0.0 strategy=zone:0 zone=0 stationary=false degraded=false
...（每 ~10 秒一个 zone:0 静止点，speedKmh=0.0，共 13 点）...
12:38:04.385 [GpsTracker] Location request updated provider=gps interval=120000ms distance=0.0m strategy=stationary label=静止 · 120秒
12:38:04.386 [GpsTracker] Fix REJECTED reasons=[non_increasing_time] time=1798605484369 acc=5.0 speed=0.0 speedAcc=0.5
12:38:10.170 [GpsTracker] GPS tracking stopped
```

**Session 2 — 五档切换、跳点暂缓/拒收、恢复（节选）**

```
12:38:13.644 [GpsTracker] Location request updated provider=gps interval=10000ms distance=0.0m strategy=zone:0 label=0–3 km/h · 10秒
12:38:27.447 [GpsTracker] Saved point ... speedKmh=5.0 strategy=zone:0 zone=0
12:38:27.454 [GpsTracker] Location request updated ... interval=3000ms ... strategy=probe:1 label=确认 3–8 km/h
12:38:34.267 [GpsTracker] Location request updated ... interval=8000ms ... strategy=zone:1 label=3–8 km/h · 8秒
12:38:54.507 [GpsTracker] Saved point ... speedKmh=18.0 strategy=zone:1
12:38:54.524 [GpsTracker] Location request updated ... interval=3000ms ... strategy=probe:2 label=确认 8–30 km/h
12:39:01.540 [GpsTracker] Saved point ... speedKmh=18.0 strategy=zone:2
12:39:01.555 [GpsTracker] Location request updated ... interval=6000ms ... strategy=zone:2 label=8–30 km/h · 6秒
12:39:17.590 [GpsTracker] Saved point ... speedKmh=50.0 strategy=zone:2
12:39:17.605 [GpsTracker] Location request updated ... interval=3000ms ... strategy=probe:3 label=确认 30–80 km/h
12:39:24.274 [GpsTracker] Saved point ... speedKmh=50.0 strategy=zone:3
12:39:24.287 [GpsTracker] Location request updated ... interval=5000ms ... strategy=zone:3 label=30–80 km/h · 5秒
12:39:43.668 [GpsTracker] Saved point ... speedKmh=100.0 strategy=zone:3
12:39:43.686 [GpsTracker] Location request updated ... interval=3000ms ... strategy=probe:4 label=确认 80 km/h 以上
12:39:50.698 [GpsTracker] Saved point ... speedKmh=100.0 strategy=zone:4
12:39:50.717 [GpsTracker] Location request updated ... interval=4000ms ... strategy=zone:4 label=80 km/h 以上 · 4秒
12:40:06.755 [GpsTracker] Saved point ... speedKmh=250.0 strategy=zone:4
12:40:22.808 [GpsTracker] Saved point ... speedKmh=250.0 strategy=zone:4
12:40:30.842 [GpsTracker] Fix HELD_SUSPECT reasons=[implausible_jump] time=1798605630839 acc=5.0 speed=1.389 speedAcc=0.5
12:40:34.845 [GpsTracker] Saved point ... lat=29.528745 lng=106.51907 speedKmh=250.0 strategy=zone:4
...（停止注入 25 秒，模拟器重复回放最后位置：每 4 秒保存同一坐标、speedKmh=250）...
12:41:06.941 [GpsTracker] Fix HELD_SUSPECT reasons=[implausible_jump] time=1798605666938 acc=5.0 speed=13.89 speedAcc=0.5
12:41:10.955 [GpsTracker] Saved point ... lat=29.54589 lng=106.53045 speedKmh=50.0 strategy=zone:4
12:41:10.974 [GpsTracker] Location request updated ... interval=3000ms ... strategy=probe:3 label=确认 30–80 km/h
12:41:17.987 [GpsTracker] Location request updated ... interval=5000ms ... strategy=zone:3 label=30–80 km/h · 5秒
12:41:21.989 [GpsTracker] Saved point ... speedKmh=50.0 strategy=zone:3
12:41:37.048 [GpsTracker] Saved point ... speedKmh=50.0 strategy=zone:3
12:41:37.502 [GpsTracker] GPS tracking stopped
```

对应 `files/gps_tracker/rejected_fixes.jsonl` 实际内容（真实模拟器采集）：

```json
{"time":1798605484369,"lat":29.5,"lng":106.5,"accuracy":5,"speed":0,"speedAccuracy":0.5,"status":"rejected","reasons":["non_increasing_time"],"recordedAt":1798605484386}
{"time":1798605630839,"lat":29.573318333333333,"lng":106.51547,"accuracy":5,"speed":1.3889987468719482,"speedAccuracy":0.5,"status":"held_suspect","reasons":["implausible_jump"],"recordedAt":1798605630842}
{"time":1798605630839,"lat":29.573318333333333,"lng":106.51547,"accuracy":5,"speed":1.3889987468719482,"speedAccuracy":0.5,"status":"rejected","reasons":["jump_glitch"],"recordedAt":1798605634847}
{"time":1798605666938,"lat":29.545563333333334,"lng":106.53023,"accuracy":5,"speed":13.88998794555664,"speedAccuracy":0.5,"status":"held_suspect","reasons":["implausible_jump"],"recordedAt":1798605666941}
{"time":1798605666938,"lat":29.545563333333334,"lng":106.53023,"accuracy":5,"speed":13.88998794555664,"speedAccuracy":0.5,"status":"rejected","reasons":["jump_relocation_initial"],"recordedAt":1798605670959}
{"time":1798605705072,"lat":29.5,"lng":106.5,"accuracy":5,"speed":0,"speedAccuracy":0.5,"status":"held_suspect","reasons":["implausible_jump"],"recordedAt":1798605705076}
{"time":1798605705072,"lat":29.5,"lng":106.5,"accuracy":5,"speed":0,"speedAccuracy":0.5,"status":"rejected","reasons":["jump_relocation_initial"],"recordedAt":1798605710098}
```

**Session 3 — 高精度模式覆盖静止（节选）**

```
12:41:40.942 [GpsTracker] Location request updated provider=gps interval=5000ms distance=0.0m strategy=high_accuracy label=高精度 · 5秒
12:41:40.949 [GpsTracker] GPS tracking start action=...START_GPS_TRACKING mode=DYNAMIC highAccuracy=true strategy=高精度 · 5秒 hasListener=true
12:41:45.077 [GpsTracker] Fix HELD_SUSPECT reasons=[implausible_jump] time=1798605705072 acc=5.0 speed=0.0 speedAcc=0.5
12:41:50.111 [GpsTracker] Saved point ... lat=29.5 lng=106.5 acc=5.0 speedKmh=0.0 strategy=high_accuracy zone=0 stationary=false degraded=false
12:41:55.124 [GpsTracker] Saved point ... lat=29.5 lng=106.5 speedKmh=0.0 strategy=high_accuracy
12:42:00.141 [GpsTracker] Saved point ... lat=29.5 lng=106.5 speedKmh=0.0 strategy=high_accuracy
12:42:05.162 [GpsTracker] Saved point ... lat=29.5 lng=106.5 speedKmh=0.0 strategy=high_accuracy
12:42:08.651 [GpsTracker] GPS tracking stopped
```

### 8.3 数据库落库与持久化检查

从模拟器 `run-as com.timelinevoyager.app.gpsdev cat databases/tv_native.db` 拉回数据库（`/tmp/tv_native.db`）检查，三次显式 `START` 各产生一个独立 segment，会话内跨档位不换段：

- `SELECT count(*), count(distinct segment) FROM points` → `54 | 3`；`SELECT kind, count(*) GROUP BY kind` → `track | 54`（全部普通轨迹点）。
- Session 2 的单一 segment `gps_tracker:f8cc2da9-629b-42f9-9e86-4ac9cfa666f6` 共 37 点，按 `meta.gpsSampling.strategy` 分组：

| strategy | 点数 | speedKmh 范围（meta） |
| --- | --- | --- |
| `zone:0` | 3 | 0–5 |
| `zone:1` | 3 | 5–18 |
| `zone:2` | 3 | 18–50 |
| `zone:3` | 8 | 50–100 |
| `zone:4` | 20 | 50–250 |

- 示例落库 meta（Session 2 首点）：
  `{"gpsSampling":{"strategy":"zone:0","strategyLabel":"0–3 km\/h","zoneIndex":0,"stationary":false,"speedKmh":0,"speedSource":"doppler","quality":"ok","flags":[]}}`
- 速度/精度/时间列正常保留（示例 `velocity=1.39 m/s`、`accuracy=5.0`），`meta.gpsSampling.speedKmh` 为平滑后速度；跨档位相邻点时间递增，没有重复 `(source_id, key)` 记录（重复回调被 `non_increasing_time` 拒收且写日志）。
- Session 2 切换过程中档位滞后 1 个样本（如 18 km/h 先以 `zone:1` 记录再到 `zone:2`，50 km/h 先 `zone:2` 再到 `zone:3`，100 km/h 先 `zone:3` 再到 `zone:4`），符合「连续 3 样本 + ≥3 秒确认」的防抖设计，不是漏点。

---

## 9. 已知限制

1. **模拟器 `geo fix` 的精度固定为 5m**，无法注入精度突变/多普勒速度精度不足；这两类过滤由单元测试覆盖，真机弱信号/城市峡谷场景仍需实机长测。
2. **静止进入依赖 120 秒真实时间**；默认最低档最小距离 5m 时，多数设备会过滤原地重复回调，此时主要靠 90s/120s 看门狗单点定位推进静止识别（约 2–3 分钟进入静止），静止期间回调频率约每 120–300 秒一次。若需要更快进入静止可把最低档最小距离设为 0 或等待看门狗，但静止进入时间仍不会短于 2 分钟（由静止算法时长决定）。
3. **动态模式统一优先 `gps` provider**（缺失时回退 `fused`），以保留 GNSS 原始速度/速度精度；长期锁屏/无 GNSS 室内环境下可能只有看门狗单点定位，此时轨迹点会明显变稀（符合省电预期，但不是完整连续轨迹）。
4. **速度来源依赖设备 GNSS 多普勒速度字段**；部分设备/模拟器 `speedAccuracyMps` 缺失时仅按速度本身接受（不做精度拒绝），存在较大速度误差时会被平滑/连续确认/迟滞部分吸收，但仍可能延迟切档。
5. **位置迁移（relocation）**：连续两个点落在同一新位置会把该位置当作真实迁移并接受，可能把持续超过一个采样点的真实跳点当作迁移（但会记录 `jump_relocation_initial` 可追溯）。
6. **状态机参数为经验常量**（350m/s 跳点上限、3 样本/3 秒/3 秒确认、10% 迟滞带、3 次质量恶化/恢复、120 秒静止进入、2 次退出确认）；未针对不同厂商功耗策略做机型自适应，极端省电模式下系统可能进一步延迟回调。
7. **只对异常点写 JSONL 诊断文件**（512KB 轮转，不自动上传、不进入备份）；状态标签与数据仅保存在本机，不提供后台导出 UI，需要时通过既有备份/导出功能获取正常轨迹点。
8. **未引入活动类型识别与事后分段**（按需求不做）；速度区间只根据实时平滑速度切换，无法区分同速度的步行/骑行，也不解决隧道内无信号期间的推断。
9. **`gps_zones_json` 写坏后回退默认配置**，不会自动修复文件；设置页需重新保存以恢复持久化有效配置。
10. **未在真机验证**（按要求未操作真机）；模拟器已实测档位切换、静止进入、高精度覆盖、跳点暂缓/拒收、GPS 丢失恢复与长时运行单元测试，但真实 GNSS 漂移/弱信号下的阈值手感建议实机长测后微调。