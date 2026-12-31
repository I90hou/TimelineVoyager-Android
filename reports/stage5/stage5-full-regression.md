# 阶段五报告：性能优化、统计/主题完善与全量回归

- 日期：2026-12-30
- 分支：`feat/dual-source-heatmap`
- 阶段四基线：`5c32ea1`
- MapLibre：`org.maplibre.gl:android-sdk-opengl:13.1.0`
- 测试环境：AVD `Pixel_6_API_35`、Android 15 / API 35、arm64-v8a、1080×2400、**`-gpu host` 硬件加速模拟器 `emulator-5554`**；隔离包 `com.timelinevoyager.app.heats3dev`；备份 `tv_backup.json`（59,706 点：57,052 track + 2,451 photo，MD5 `92b589753bb4da677778ab85f9ca351a`）
- 结论：**阶段五 JVM 单测 68/68 PASS；`-gpu host` 模拟器设备测试 18/18 PASS；27 张截图全部生成并通过断言；真机 PJE110 全部 NOT RUN。** 所有结果仅代表 host GPU 模拟器，不标记真机通过。

## 1. 范围与 V2 对照

本轮按 V2 第 12 节与阶段一至四遗留风险（R8–R12）完成阶段五，不扩展 GPS 新算法、不重构无关模块、不新增设置项。

| V2 / 遗留要求 | 阶段五实现 | 验证结果 |
| --- | --- | --- |
| 主题切换复用场景与缓存，不重建 Scene、不重算全部 GeoJSON（R10） | `MapController` 引入 `initialHeatGatePassed`：仅首屏样式+轨迹就绪后的 1.4 s 保护门执行一次；之后 `loadStyle` 回调在 `sceneGate && initialHeatGatePassed` 时立即置 `heatGateReady=true` 并 `applyHeatVisibility()`，直接写入缓存 GeoJSON。`pushAllSources()` 不再对新建热力源重复写 `EMPTY` | `HeatCaptureTest` 三次主题切换：H3 11 ms、照片 11 ms、GPS 28 ms（均 `< 1400 ms`）；scene/compute 计数不变；key/raw/features/jsonLen/年份/相机缩放中心保持不变；切换后立即截图有可见热力像素（25,242 / 27,018 / 19,239）**PASS** |
| 视口缓存、LRU 上限、统计精确跟随、快速相机取消 | 已有量化桶缓冲 + LRU ≤ 8 保持；`TvAppState` 增加只读测试访问器用于精确断言；取消测试在最终相机视口到达后再断言渲染键 | `Stage5FullRegressionDeviceTest`：同桶平移 `raw 481→392` 且 `statsUpdated=true`、不重算几何；9 个街道桶 LRU 淘汰最早桶；快速相机变更后最终键匹配最终视口，过渡期间缓存源 JSON 不清空 **PASS** |
| 20k/50k 聚合后内存复测，不截断、不长期保留多份完整点集与 JSON 副本（R8） | 复用强制 >20k 空间聚合与 LRU 8 策略；测试每轮重建 Scene + 四档渲染，记录 `VmRSS` 峰值/结束值、特征数、JSON 字节、权重守恒 | 20k 三轮 `deltaPeak=+20,676 KB / deltaEnd=+11,796 KB`，`maxFeatures=19,999`；50k 三轮 `deltaPeak=+20,360 KB / deltaEnd=+12,488 KB`，`maxFeatures=6,250`（街道 8 m）；总权重守恒 **PASS** |
| 三模式 × 明暗 × 缩放回归、模式互斥、OFF 清空 | 新增 `HeatCaptureTest`，使用真实备份 59,706 点 | 24 张矩阵截图 + 3 张主题恢复截图；全部 24 个点位 `heatPx > 50`、`distinct ≥ 1`；模式互斥、OFF 清空所有热源 **PASS** |
| 全量回归（阶段二 Spike、H3、阶段三、照片渲染、阶段四） | 按依赖顺序重新执行全部 instrumentation | 阶段二 1、H3 5、阶段三 UI 1、照片渲染 6、阶段四 2 全部 **PASS** |
| 测试环境说明、模式文档、README | 新增 `reports/stage5/test-environment.md`、`docs/HEATMAP_MODES.md`，更新 `README.md` | 已写入；软件 GPU 不兼容说明保留；真机 NOT RUN 明示 |

**非目标确认**：本轮未新增用户设置项；未改变现有底部面板风格；未提前扩展 GPS 新逻辑；未改变照片/GPS 算法与默认参数；未截断任何 >20k 特征。

## 2. 实际修改文件列表（阶段五）

生产代码（2 个文件）：

- `app/src/main/java/com/timelinevoyager/app/ui/MapController.kt`：首屏保护门只执行一次；样式重载后立即回灌缓存热源；`pushAllSources()` 去掉对新建热力源重复写 `EMPTY`；新增 `h3HeatSourceJsonLengthForTest()`、`isHeatGateReadyForTest()`。
- `app/src/main/java/com/timelinevoyager/app/ui/TvAppState.kt`：新增只读测试访问器 `photoRenderCacheSizeForTest()`、`gpsRenderCacheSizeForTest()`、`isPhotoRenderPendingForTest()`、`isGpsRenderPendingForTest()`、`photoStatsAtBoundsForTest(bounds)`、`gpsStatsAtBoundsForTest(bounds)`。

新增设备测试（2 个文件）：

- `app/src/androidTest/java/com/timelinevoyager/app/ui/HeatCaptureTest.kt`：真实备份 59,706 点矩阵截图、主题切换立即恢复、模式互斥/OFF 断言、照片最密集区域取景。
- `app/src/androidTest/java/com/timelinevoyager/app/ui/Stage5FullRegressionDeviceTest.kt`：量化桶/精确统计、LRU 淘汰、快速相机取消、20k/50k 内存压力。

文档：

- `docs/HEATMAP_MODES.md`（新增）：三模式、默认参数、精度规则、缓存与主题策略、性能边界。
- `README.md`：更新热力图能力描述并链接模式文档。
- `reports/stage5/test-environment.md`（新增）
- `reports/stage5/stage5-full-regression.md`（新增，本报告）

测试产物（新增，`reports/stage5/`）：

- `screenshots/`：27 张 PNG
- `metrics/unit-tests.txt`、`metrics/heat_capture_metrics.txt`、`metrics/stage5_regression_metrics.txt`
- `metrics/heat_capture_instrumentation.txt`、`metrics/stage5_regression_instrumentation.txt`、`metrics/h3_regression_instrumentation.txt`、`metrics/stage4_regression_instrumentation.txt`、`metrics/stage3_ui_regression_instrumentation.txt`、`metrics/photo_render_regression_instrumentation.txt`、`metrics/stage2_spike_instrumentation.txt`

构建配置：`app/build.gradle` 仅在构建隔离包时临时把 `applicationIdSuffix` 改为 `".heats3dev"`，已恢复 `""`；MapLibre 依赖 `android-sdk-opengl:13.1.0` 未改。阶段五改动未触碰主工作区 `/Users/caohan/Downloads/TimelineVoyager-android`。

## 3. 实现架构与关键流程

### 3.1 主题切换即时恢复（修复 R10）

```text
首次启动：
loadStyle 完成 -> scheduleHeatGate(1400ms) -> 轨迹/场景就绪 -> initialHeatGatePassed=true -> heatGateReady=true -> applyHeatVisibility()

后续主题切换（initialHeatGatePassed 已为 true）：
setDarkTheme -> loadStyle 重载样式
loadStyle 回调 -> sceneGate 成立 -> 直接 heatGateReady=true
-> applyHeatVisibility() 用控制器缓存的热力 GeoJSON 直接写入激活源
-> 不重建 Scene、不重算视口 GeoJSON、不清空相机/缩放/年份/模式
```

- 新样式加载时热力源初始为空，`pushAllSources()` 不再对新建热力源额外写入 `EMPTY`，避免“先清空再回灌”的重复大字符串拷贝和闪烁窗口。
- 颜色、半径、强度仍由 `HeatStyle` 在 `Style.Builder` 中一次创建，切换主题只随整样式重建 paint；数据源内容与缓存键不含主题。
- 该流程由 `HeatCaptureTest#fullModeThemeZoomCaptureMatrix` 中三次主题切换（H3、照片、GPS）验证：恢复延迟 11/11/28 ms，`scene` 与 `compute` 不增加，`jsonLen` 前后一致，恢复后立即截图有可见热力像素。

### 3.2 视口缓存、统计与相机取消

- 数据侧按 `VIEWPORT_PAD_RATIO=0.25` 外扩后对齐到档位量化网格；同一量化桶内平移复用 GeoJSON，不重新计算特征。
- 统计面板独立按**精确视口**重新计算：`BUFFER sameBucket computes=2 raw 481→392 statsUpdated=true` 同时验证“几何不重算、统计随精确视口更新”。
- 视口缓存 LRU 上限 8：9 个不同街道桶依次加载后缓存仍为 8，回到最早桶触发重新计算（`computes 10→11`）。
- 快速连续相机变更使用 token 取消旧请求，只应用最新视口；最终渲染键 `vp=29.7800,29.8800,106.6800,106.7400` 与最终相机匹配，过渡期间采样到缓存源最小 JSON 长度 42（非空），不出现空白热力。

### 3.3 内存与聚合

- 场景仅保存紧凑原始类型数组，避免复制完整 `TrackPoint`/JSON 对象；视口结果 LRU 8 意味着同一时刻最多保留 8 个小体量视口 GeoJSON，主题切换不产生额外缓存副本。
- 50k 合成数据在街道档（8 m）聚合为 6,250 特征；WORLD/REGION/CITY/STREET 分别聚合为 60 / 317 / 2,428 / 6,250 特征，权重之和保持 833.3167，原始记录数仍为 50,000（不截断）。
- 20k 合成数据原始贡献 19,999（路径端点贡献），未触发额外再聚合，四档均 19,999 特征，权重之和 333.3167，JSON 固定 2,279,927 字节。

## 4. 自动化测试结果

### 4.1 JVM 单元测试（`./gradlew :app:testDebugUnitTest --offline`）

| 测试套件 | 数量 | failures | errors |
| --- | ---: | ---: | ---: |
| `DataSafetySuite` | 25 | 0 | 0 |
| `AdminBoundarySuite` | 3 | 0 | 0 |
| `ExplorationSuite` | 1 | 0 | 0 |
| `GpsActivityHeatSuite` | 19 | 0 | 0 |
| `HeatCommonSuite` | 8 | 0 | 0 |
| `PhotoHeatSuite` | 12 | 0 | 0 |
| **合计** | **68** | **0** | **0** |

明细：`metrics/unit-tests.txt`。该结果覆盖阶段三照片热力单元用例（单张、同地点 10/100/1000、8/20/150/800 m 边界、链式邻近、输入随机化、高纬/跨日期变更线、无效坐标/缺时间、年份、20k 聚合、销毁缓存、同地点饱和、确定性）与阶段四 GPS 未知精度/权重/停留/移动/聚合/三态/主题缓存等用例；阶段五未改动这些算法，单测作为回归全部通过。

### 4.2 `-gpu host` 模拟器设备测试（18 项，全部 PASS）

| 顺序 | 测试类 / 用例 | 通过数 | 耗时 | 关键断言 / 说明 |
| ---: | --- | ---: | ---: | --- |
| 1 | `HeatCaptureTest#fullModeThemeZoomCaptureMatrix` | 1 | 55.497 s | 真实备份 59,706 点；3 模式×2 主题×4 缩放共 24 张；3 次主题立即恢复；三模式互斥；OFF 清空所有源 |
| 2 | `H3AndAdminDeviceTest`（整套） | 5 | 8.429 s | H3 六边形/行政区既有功能回归，依赖备份数据；未破坏 H3 |
| 3 | `Stage5FullRegressionDeviceTest`（整套） | 2 | 36.187 s | 缓冲/统计/LRU/取消 + 20k/50k 内存压力 |
| 4 | `Stage4GpsHeatDeviceTest`（整套） | 2 | 63.885 s | 真实备份 GPS UI/主题/缓存/互斥/年份/多档缩放回归 + 5k/20k/50k 性能回归；末尾清空隔离包 DB |
| 5 | `Stage3UiModeAndCacheDeviceTest` | 1 | 27.838 s | 照片年份/缓存失效/模式互斥/主题切换回归；末尾清空隔离包 DB |
| 6 | `PhotoHeatRenderDeviceTest`（整套） | 6 | 108.405 s | 照片渲染、饱和度对照、连续缩放、性能与删除失效等回归 |
| 7 | `HeatLayerSpikeTest#spikeAll` | 1 | 45.783 s | 阶段二 MapLibre Spike 全套回归 |
| **合计** |  | **18** |  | **18/18 PASS（仅模拟器）** |

原始 instrumentation 输出见 `metrics/*_instrumentation.txt`。无任何未运行用例被标为 PASS。

### 4.3 阶段五回归指标摘录

`metrics/stage5_regression_metrics.txt`：

```text
BUFFER start key=GPS|year=ALL|band=street|z=13.5|v=1|vp=29.5000,29.6000,106.4200,106.4800 computes=2 cache=2 raw=481 bucket=29.5000,29.6000,106.4200,106.4800
BUFFER sameBucket key=GPS|year=ALL|band=street|z=13.5|v=1|vp=29.5000,29.6000,106.4200,106.4800 computes=2 rawBefore=481 rawAfter=392 statsUpdated=true
LRU i=8 ... cacheSize=8 computes=10
LRU evictedReturn key=GPS|year=ALL|band=street|z=13.5|v=1|vp=29.5000,29.6000,106.4200,106.4800 computes 10->11 cacheSize=8
CANCEL minJsonLen=42 finalCenter=29.827127,106.712511 key=GPS|year=ALL|band=street|z=13.5|v=1|vp=29.7800,29.8800,106.6800,106.7400 expectedVp=29.7800,29.8800,106.6800,106.7400 pending=false
```

## 5. 性能与内存数据（含 5k / 20k / 50k）

### 5.1 阶段五 20k / 50k 聚合后内存压力（三轮重复构建 + 四档渲染）

测试方法：`Stage5FullRegressionDeviceTest#aggregatedMemoryStress20k50k`，每个规模连续 3 轮重建 Scene 并依次执行 WORLD/REGION/CITY/STREET 渲染，每轮记录 `Debug.getPss`/`VmRSS`、特征数、JSON 字节、权重与渲染耗时。合成路线 20k/50k 有效点，未截断。

| 规模 | 有效原始点 | 轮数 | rss0 | peak | end | deltaPeak | deltaEnd | maxFeatures | maxJsonBytes | 最小总权重 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 20k | 20,000 | 3 | 170,600 KB | 191,276 KB | 182,396 KB | **+20,676 KB** | **+11,796 KB** | 19,999 | 2,279,927 | 333.3167 |
| 50k | 50,000 | 3 | 180,300 KB | 200,660 KB | 192,788 KB | **+20,360 KB** | **+12,488 KB** | 6,250 | 712,541 | 833.3167 |

50k 四档聚合与渲染（3 轮范围）：

| 档位 | 有效聚合距离 | 特征数 | JSON bytes | 渲染耗时（3 轮） | 权重之和 |
| --- | ---: | ---: | ---: | --- | ---: |
| WORLD | 800 m | 60 | 6,881 | 98–99 ms | 833.3167 |
| REGION | 150 m | 317 | 36,179 | 101–106 ms | 833.3167 |
| CITY | 20 m | 2,428 | 276,833 | 4–5 ms | 833.3167 |
| STREET | 8 m | 6,250 | 712,541 | 114–116 ms | 833.3167 |

20k 四档（3 轮范围）：`features=19,999`、`effAggM=0.0`、`jsonBytes=2,279,927`、渲染耗时 35–66 ms、总权重 333.3167。阶段五压力测试下，重建峰值增量约 20 MB 且三轮结束后回落/稳定在约 +12 MB，未出现每轮线性累积；这验证的是聚合/缓存路径的重复构建压力，不代表完整 50k JSON 导入全流程的峰值。

### 5.2 阶段四 5k / 20k / 50k 性能基线（本轮 Stage4 回归再次 PASS）

以下为阶段四已交付的同一 host GPU 模拟器性能测量（`reports/stage4/stage4-gps-heatmap.md` 第 6 节；阶段五重跑 `Stage4GpsHeatDeviceTest` 2 项 PASS，未修改测量代码）：

| 规模 | valid / 聚合前贡献 | 聚合后 features / emitted | effectiveAggM | listMs | sceneMs | renderMs | JSON bytes | RSS 采样变化 |
| --- | --- | --- | --- | ---: | ---: | ---: | ---: | --- |
| 5k | 5,000 / 4,999 | 4,999 / 4,999 | 0.0（未触发） | 5 | 387 | 22 | 569,927 | `168,444→227,068 KB`，**+58,624 KB** |
| 20k | 20,000 / 19,999 | 19,999 / 19,999 | 0.0（未触发） | 23 | 1,225 | 60 | 2,279,927 | 跨轮 GC 影响 `227,068→189,216 KB`（负差值非节省） |
| 50k | 50,000 / 49,999 | **6,250 / 6,250** | **8.0 m** | 13 | 3,092 | 126 | 712,541 | `175,848→195,204 KB`，**+19,356 KB** |

**50k GeoJSON 约 +220 MB RSS 风险**（阶段二遗留）：未观测到该量级的稳定常驻增量，但原始点集在导入/驻留期间仍存在，单次场景+GeoJSON 构建在 5k 基线观测到约 +58.6 MB 瞬时峰值，20k 场景构建约 1.2 s、50k 约 3.1 s（单次首次构建，包含分桶/插值等场景准备）。本阶段仍坚持：**不允许通过截断数据解决性能问题；>20k 必须空间聚合**；阶段五将重复构建的峰值增量控制在约 20 MB 量级（聚合后的视口缓存与场景重建），后续若引入更大数据或真机压力需继续用聚合与缓存容量控制，而非截断。

## 6. 截图矩阵、主题、连续缩放与饱和对照

### 6.1 阶段五 3 模式 × 2 主题 × 4 档缩放（24 张 + 3 张主题即时恢复）

全部截图位于 `reports/stage5/screenshots/`，命名：`{h3|photo|gps}_{dark|bright}_{world|region|city|street}.png`；恢复截图：`{h3|photo|gps}_bright_restore_immediate.png`。

指标说明（4 px 采样）：`heatPx` 为可识别的高饱和彩色热度像素数；`distinct` 为红/橙/黄/绿/蓝/紫 6 个色相桶中出现次数 ≥ max(8, 总数/200) 的桶数；`redPct` 为红色热度像素占全部热度像素百分比（非概率）。数值格式 `heatPx/distinct/redPct`：

| 模式 | 主题 | WORLD (z3.2) | REGION (z6.8) | CITY (z9.5) | STREET (z13.5) |
| --- | --- | --- | --- | --- | --- |
| H3 | dark | 6,647/3/1 | 8,034/3/7 | 24,564/4/5 | 10,597/1/0 |
| H3 | bright | 37,618/2/0 | 18,646/4/2 | 45,672/5/2 | 25,166/4/0 |
| PHOTO | dark | 10,766/5/20 | 9,622/5/23 | 7,851/6/9 | 3,282/5/4 |
| PHOTO | bright | 31,158/6/7 | 19,360/6/13 | 35,860/5/3 | 27,114/5/0 |
| GPS | dark | 3,426/5/2 | 3,421/5/4 | 3,890/6/4 | 2,768/5/2 |
| GPS | bright | 21,281/2/0 | 14,198/5/1 | 34,100/5/1 | 19,296/4/0 |

- 24/24 矩阵截图满足 `heatPx > 50` 且非空断言；所有 3 个模式、2 个主题与 4 个缩放档位均实际渲染并截图，无跳过项。
- 照片街道视图选取真实数据最密集 0.02° 网格中心（`29.516618,106.493885`，网格 175 张照片）：当前视野原始 `raw=207`、聚合后 `features=134`，证明原始数量与聚合特征数分离且街道级仍有可用热斑；GPS 中心取中位点（`29.547127,106.452511`）。
- 深/浅色主题共享色表与归一化；浅色 national `distinct=2` 现象与阶段四一致：白底上低密度淡色与底图混色，仅高饱和区域被统计为热度像素，目视仍可分辨完整色阶；不单凭该统计推断只有两层。
- 主题切换恢复：`h3` 11 ms、`photo` 11 ms、`gps` 28 ms；恢复后首张截图热像素 25,242 / 27,018 / 19,239；`jsonLen` 保持 800,896 / 15,317 / 83,489；`scene`/`compute` 不变。

> 说明：本报告第 6.1 节数据来自 host GPU 模拟器真实备份渲染，不能替代真机 GPU 观感/性能结论。

### 6.2 连续缩放、饱和度对照的跨阶段回归证据

阶段五按 V2 第 12 节完成三模式全矩阵回归；连续缩放视觉与照片饱和数量对照的专项产物已分别交付在阶段四和阶段三目录，本轮对应的自动化用例均再次实际 PASS：

- **连续缩放**（阶段四交付，`阶段四-GPS热力/screenshots/`）：GPS `z3.2 → 3.2/4.9/5.0/5.2/6.8/7.9/8.0/9.5/10.9/11.0/13.5/15.0` 共 12 档连续缩放截图，覆盖档位边界两侧；阶段三交付照片连续动画帧与 `z4.9/5.0/7.9/8.0/10.9/11.0/13.5` 截图。本轮 `PhotoHeatRenderDeviceTest#continuousZoomAndBandBoundaryScreenshots` 与 `Stage4GpsHeatDeviceTest` 连续缩放/档位切换断言全部 PASS。
- **不同照片数量的热力饱和对照**（阶段三交付，`阶段三-照片热力/screenshots/sat_*`）：同地点 1/10/100/1000 张与不同权重/空间分布照片的饱和对照，配套 `PhotoHeatRenderDeviceTest` 6 项在本轮再次 PASS；阶段五没有修改照片权重算法或色表。
- **阶段五新增缩放验证**：3 模式 × 2 主题 × 4 档（z3.2/6.8/9.5/13.5）24 张矩阵，与阶段三/四的细粒度连续缩放截图共同覆盖离散与连续缩放；4 档均为连续缩放锚点，不代替完整缩放动画的目视验收（真机仍 NOT RUN）。
- **颜色停止点与全局归一化**：阶段三已将低缩放红色整块问题修复为档位显示增益 + 全局峰值色表；阶段四 GPS 采用连续 zoom 增益后全国 `redPct` 已从 33% 降到 2%（dark），阶段五矩阵下三模式没有任何一档出现全屏单一红色。**但照片模式国家级/省级仍有明显红色核心**：`photo_dark_world redPct=20`、`photo_dark_region redPct=23`（`distinct=5` 有蓝/绿/黄/橙过渡，成都、重庆、贵阳、昆明等密集热点仍进入红色饱和区）。这是阶段三 R13 已登记的固定档位增益取舍，阶段五矩阵未修改照片算法；是否接受该国家级红色核心或进一步降低 WORLD/REGION 增益（需重新权衡单张照片可见性）留待用户确认，并在真机补跑前不得宣称照片国家级饱和问题已完全解决。

## 7. 未完成 / NOT RUN / 遗留风险

| 项目 | 状态 | 说明 |
| --- | --- | --- |
| 真机 PJE110 阶段五全部测试（矩阵、主题恢复、内存、LRU/取消、全量回归） | **NOT RUN** | 本轮按用户指令使用模拟器；`adb devices -l` 仅见 `emulator-5554` 与 `192.168.31.56:5555 offline`，预期无线端点与 USB 均不在线；未触碰 offline 入口、未操作锁屏、未触碰发布版 |
| 真机 PJE110 阶段四原有专项 | **NOT RUN** | 阶段四报告已登记真机未运行；本轮未在真机补跑。阶段三早期真机结果见 `阶段三-照片热力/stage3-photo-heatmap.md`（非本轮结果，本轮未重跑） |
| 真机 24 张矩阵/浅色主题观感、连续缩放动画流畅度、GPU 温度/功耗/颜色 | **NOT RUN** | 模拟器结果不代表真机通过 |
| 真机完整 50k 导入时的 RSS 峰值 | **NOT RUN** | 阶段五内存压力测试为聚合后重复构建/渲染（20k/50k 合成点已在 Scene 中），未测真机导入全链路；仍禁止截断 |
| 软件 GPU 模拟器 | 不兼容，不执行 | 继续禁止作为 MapLibre 热力图通过依据 |
| 阶段五代码提交 | 交付前完成 | 本轮提交仅包含阶段五 4 个 Kotlin 文件、文档与本报告/产物；不合并 main |
| GPS 初始参数待确认 | 待用户确认 | `unknownAccuracyQ=0.5`、`accuracyQMin=0.35`、`accuracyRefM=15`、停留饱和参数、连续显示增益锚点等阶段四初始值，不是在阶段五擅自定义；需用户后续逐项确认 |
| 阶段四遗留数据事实 | 已登记，持续有效 | 真实备份 57,052 条 track 中 54,085 条 `accuracy=0.0`，已按未知精度保留并区分质量统计；不得将未知精度描述为高精度 |
| 照片国家级/省级低缩放红色核心（R13，阶段五复核） | **待用户确认 / 未真机复跑** | 阶段五模拟器矩阵实测 `photo_dark_world redPct=20`、`photo_dark_region redPct=23`，虽有 5 个色相桶与连续过渡，但成都/重庆/贵阳/昆明等典型密集热点在国家级仍呈较大红色核心；固定增益（WORLD 0.25 / REGION 0.7）为阶段三为保留单张/少量照片可见性选定的折中；本轮未改算法，需用户确认是否接受或安排进一步调参并重跑渲染/真机矩阵 |

**R8 内存风险更新**：阶段二提出的「50k GeoJSON 约 +220 MB RSS」在当前聚合架构下未复现为长期常驻增量；阶段五聚合后重复重建峰值 +20.4 MB（50k）/+20.7 MB（20k）。但首次导入/场景准备仍有约 58.6 MB 级（5k 基线）瞬时峰值，20k/50k 首次场景构建约 1.2 s / 3.1 s；后续仍须遵守 >20k 必须聚合、不得截断、LRU 与主题缓存不长期保留多份完整点集/JSON 副本。

## 8. 阶段五验收结论与后续进入条件

阶段五完成条件逐项核对：

1. 实际修改文件列表：见第 2 节（4 个 Kotlin 文件 + README + 新增模式文档 + 新增阶段五报告/产物）。
2. 实现架构与 V2 对照：见第 1、3 节；主题即时恢复补上 R10，缓存/内存/矩阵回归按 V2 第 12 节完成。
3. 单元测试结果：68/68 PASS（第 4.1 节）。
4. MapLibre 集成测试结果：host GPU 模拟器 18/18 PASS（第 4.2 节），真机 NOT RUN。
5. 连续缩放截图：阶段五 4 档矩阵 + 阶段三/四已交付连续缩放截图，相关自动化回归 PASS；真机未跑。
6. 深色/浅色主题截图：阶段五 24 张矩阵（12 深 + 12 浅）+ 3 张主题恢复截图。
7. 不同照片数量热力饱和对照：阶段三已交付 `sat_*` 与 `PhotoHeatRenderDeviceTest` 6 项本轮回归 PASS；阶段五未改算法。
8. 5k/20k/50k 聚合后性能及内存：第 5 节（5k/20k/50k 基线 + 20k/50k 三轮压力）。
9. 未完成和 NOT RUN 项目：第 7 节。
10. 阶段四进入条件已满足并已在阶段四完成后交付；后续如继续真机阶段，进入条件为：真机 PJE110 无线 ADB 在线且解锁、仅使用隔离 debug 包与新构建、指定备份数据、经用户明确授权逐项执行；不得触碰发布版数据与软件。阶段五之后的下一次真机验证应优先补跑 `HeatCaptureTest` 矩阵/主题恢复、`Stage5FullRegressionDeviceTest` 与阶段三/四专项用例，再决定是否合并 main。

## 9. 产物索引

- 本报告：`reports/stage5/stage5-full-regression.md`
- 测试环境：`reports/stage5/test-environment.md`
- 模式文档：`docs/HEATMAP_MODES.md`
- 截图（27 张）：`reports/stage5/screenshots/`
- 指标与原始日志：`reports/stage5/metrics/`
- 阶段五主交付同步目录：`/Users/caohan/DoubaoWork/chats/2026-12-30/new-chat-1/阶段五-性能优化与回归/`
- 阶段二/三/四既有交付：同项目目录下 `阶段二-spike/`、`阶段三-照片热力/`、`阶段四-GPS热力/`

**一句话结论**：照片/GPS/H3 三模式、主题即时恢复、视口缓存/精确统计/LRU/取消与 20k/50k 聚合内存压力已在 `-gpu host` 模拟器全部实测通过，原始统计与聚合权重分离、不截断、三态互斥与缓存复用保持不变；真机 PJE110 与真机完整 50k 导入峰值仍未测试（NOT RUN），不得将模拟器结果表述为真机通过。