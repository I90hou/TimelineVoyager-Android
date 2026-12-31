# TimelineVoyager 双数据源热力图 —— 阶段四报告：GPS 活动热力图

- 日期：2026-12-30
- 分支：`feat/dual-source-heatmap`（阶段三基线 `168fcc7`）
- MapLibre：`org.maplibre.gl:android-sdk-opengl:13.1.0`
- 本阶段范围：只实现阶段四 GPS 活动热力图、入口/图例/统计条、缓存与互斥、自动化测试与报告；未提前扩展无关模块，不生成 Trae 交接提示词。
- 测试结论：单元测试 **68/68 PASS**（其中 GPS 19 项）；`-gpu host` 模拟器 阶段四 UI **PASS**、性能/内存 **PASS**、阶段三 UI/H3/照片渲染回归 **PASS**；**真机 PJE110 阶段四全部 NOT RUN**（无线端点与 USB 均不在线，详见第 8、9 节）。

## 1. 实际修改文件列表

### 1.1 生产代码（新增）

- `app/src/main/java/com/timelinevoyager/app/domain/GpsActivityHeatScene.kt`
  - GPS 候选过滤/精度分类、确定排序去重、跳点与段断连、停留识别与饱和权重、移动沿线插值、>20k 确定性空间聚合、稳定归一化、连续 zoom 显示增益、视口 GeoJSON 与原始记录统计。

### 1.2 生产代码（修改）

- `app/src/main/java/com/timelinevoyager/app/domain/HeatProfile.kt`：GPS 全部初始参数、精度质量函数、停留半径、聚合档位距离、连续缩放显示增益锚点。
- `app/src/main/java/com/timelinevoyager/app/domain/HeatModels.kt`：`HeatMode.remembered` 支持 `gps`。
- `app/src/main/java/com/timelinevoyager/app/domain/HeatCommon.kt`：`HeatCacheKey.gps` 增加缩放 z 键。
- `app/src/main/java/com/timelinevoyager/app/ui/HeatStyle.kt`：`GPS_HEAT_SOURCE_ID` / `GPS_HEAT_LAYER_ID` / `createGpsHeatLayer` / `activityLegendColors`，与照片共用主题色表、半径、密度缩放与透明度。
- `app/src/main/java/com/timelinevoyager/app/ui/MapController.kt`：GPS source/layer 创建与动态插入、可见性三态互斥、`setGpsHeatJson` / `setGpsHeatVisible` 与测试读取接口。
- `app/src/main/java/com/timelinevoyager/app/ui/TvAppState.kt`：GPS 状态/场景/缓存/渲染/年份重建/主题复用/删除与清空/互斥/相机调度。
- `app/src/main/java/com/timelinevoyager/app/ui/MapScreen.kt`：菜单“GPS 活动热力图”、按钮“热力 · 活动”、图例“活动密度”、GPS 统计条。
- `app/src/main/java/com/timelinevoyager/app/data/SettingsStore.kt`：模式记忆注释更新为 h3/photo/gps。

### 1.3 测试代码

- 新增 `app/src/test/java/com/timelinevoyager/app/domain/GpsActivityHeatSuite.kt`（19 项）
- 新增 `app/src/androidTest/java/com/timelinevoyager/app/ui/Stage4GpsHeatDeviceTest.kt`（2 项：真实备份 UI 全流程、5k/20k/50k 性能与内存）
- 修改 `app/src/androidTest/java/com/timelinevoyager/app/ui/Stage3UiModeAndCacheDeviceTest.kt`：增加 GPS source/visible 与 photo/h3 互斥断言，移除“GPS 无效果”的旧断言。

### 1.4 报告与本轮产物

- `reports/stage4/stage4-gps-heatmap.md`（本报告）
- `reports/stage4/test-environment.md`（测试环境；明确软件 GPU 不兼容与真机 NOT RUN）
- `reports/stage4/gps-stage4-legacy.md`（阶段四遗留规则归档副本）
- `reports/stage4/metrics/`：单测清单、阶段四 UI 指标、性能日志、H3/照片/阶段三 UI 回归 instrumentation 结果
- `reports/stage4/screenshots/`：16 张 `-gpu host` 模拟器截图

## 2. 实现架构与 V2 对照

### 2.1 数据流

```
allPoints
  -> GpsActivityHeatScene.build(points, year, ZoneId)
     * 仅 KIND_TRACK / KIND_UNKNOWN；精度分类与过滤、有效坐标/时间检查、年份过滤
     * 确定性排序、精确重复/同时间去重、segment/30min 断段、跳点剔除
     * 停留滑动窗口 + 双堆中位数检测；停留饱和权重与 80m 聚类
     * 非停留移动链接按步长/时间采样插值；孤立点淡显
     * 全局参考权重 wRef（CITY 档聚合前 P95，下限 15）
  -> 按档位懒构建 raw 贡献（WORLD/REGION/CITY/STREET）
     * >20,000 贡献时 HeatClusterer.mergeDeterministic 空间聚合，距离逐轮翻倍直至 <=20,000，权重守恒、不截断
  -> renderForViewport(band, bounds, key, zoom=量化 zoom)
     * 归一化 ratio=clamp(weight/wRef,0,1) × 连续 zoom 显示增益 gpsGainAt(zoom)
     * 视口量化桶裁剪并生成带 w 的 GeoJSON
     * 原始记录统计 viewportStats(bounds) 独立于聚合/归一化
  -> MapController GPS HeatmapLayer（首个 SymbolLayer 之前或经验证的 fallback）
```

### 2.2 与 V2 方案逐项对照

| V2 约束 | 阶段四实现 | 说明 |
| --- | --- | --- |
| 精度 `<=0` 剔除（V2 原文） | **不剔除**：`accuracy=null`/非有限 → `unknownNull`；`accuracy<=0` → `unknownZero`；未知精度保留，质量系数 `0.5` | 按阶段三遗留登记与用户指令执行；真实备份 54,085/57,052 条为 `accuracy=0.0` |
| 已知精度上限 | `>150m` 剔除（`accuracyExcludedCount`）；`0<acc<=150m` 参与，质量 `q=clamp(15/max(acc,15),0.35,1.0)` | 阈值 150m 为遗留登记要求；质量曲线/下限为集中可调初始参数 |
| 未知精度权重 | 不归零、不按高精度：`q=0.5`，停留半径按估算误差 80m → `R_eff=120m` | `0.5` 为保守中性初值，**未逐项获得用户确认**，见第 10 节 |
| 有效行与确定性 | 仅 track/unknown；坐标有限、`|lat|<=90`、`|lng|<=180`、非 (0,0)；必须有时间；按 `ZoneId` 年份过滤；排序键 `(time,lat,lng,accuracySort,segment,name,key,meta)`；精确重复去重，同时间不同坐标保留排序首条 | 输入顺序随机化测试通过 |
| 断段/跳点 | segment 变化或 `dt>30min` 断段；速度 `>950km/h` 或（`>300km/h` 且位移 `<5km`）剔除后端点并断连 | 修复过速度单位 bug；保留诊断计数 |
| 停留识别（先于权重） | 滑动窗口 + `MedianTracker`（经纬度/无界经度/精度/质量）；相邻 `dt<=10min`、距窗口中位点 `<=R_eff`；首尾时长 `>=10min` 记为停留 | 进入/离开连接仍归移动，内部连接归停留；无环状点堆叠 |
| 停留权重与饱和 | `S(T)=120*(1-exp(-T_min/60))*q_median`，保留真实 `durationMs` 诊断；80m 贪心聚类权重求和 | 取消 240min 硬截断；12h vs 24h 软饱和测试通过 |
| 移动贡献 | 非停留链接权重 `min(dtMin,10)*min(qA,qB)`；步长 `clamp(kernel_ground_m(band)/2.5,8,2000m)`，时间步 60s；`n=max(ceil(dist/D),ceil(dt/60),1).min(64)`，沿线中点采样 `w/n`；经度插值按日期变更线最短路径 wrap | 1Hz vs 30s 路线总权重/质心/分箱峰值一致；不跨段/不跨断点插值 |
| 孤立点 | `0.25*q` 淡显 | 单点 segment |
| 全局归一化 | `wRef=max(15, P95(CITY 档聚合前基础贡献权重))`，不随视口/主题变化；`ratio=clamp(w/wRef,0,1)` | `clustersSnapshot` 保留原始/归一化权重供测试；原始统计独立 |
| 缩放/增益 | 四档聚合距离 800/150/20/8m；半径沿用连续 camera 表达式；**新增连续 zoom 对数线性显示增益** `gpsGainAt(zoom)`（锚点 `3.2→0.0020, 5.0→0.0028, 6.5→0.0060, 8.0→0.0100, 9.5→0.0350, 11.0→0.0800, 13.0→0.2000, 16.0→0.4500`） | 只改显示权重，不改原始记录/聚合权重/质心/诊断；解决低缩放红斑与档位边界突变，见第 3.3 节 |
| >20k 特征 | 基础贡献 >20,000 从档位距离起步翻倍聚类直至 `<=20,000`，权重守恒、不截断 | 单元 20,500 项与设备 50k 项均验证；预算内 `effectiveAggM=0.0` |
| 缓存键 | `GPS|year=...|band=...|z=...|v=...|vp=...`（z 为 0.1 量化缩放）；主题不参与；场景按 `version|year` 重建 | 渲染使用与键一致的量化 zoom 计算增益，保证键完整决定结果；主题切换复用 scene/GeoJSON；LRU 8 |
| 图层插入 fallback | 复用 `HeatLayerPlacement` 动态查找首个 SymbolLayer；找不到时使用已验证备用插入策略；记录 `lastGpsHeatPlacement` | 阶段二遗留要求，真实备份测试 `placement=below-first-symbol` |
| 主题 | 深/浅色共用共享色表与 DENSITY_SCALE，仅 opacity 不同；主题切换只重推 source，不重建 scene/缓存 | 真实备份断言 scene/compute/key/jsonLen/raw/features/diagnostics 全部不变 |
| UI | 保持现有 App UI 风格；菜单“GPS 活动热力图”，按钮“热力 · 活动”，图例“活动密度”，底部统计条“{N} 条有效定位”、当前视野/年份、起止日期或“单日/无有效时间”、提示“时间跨度 ≠ 活动时长”，空数据“当前视野内暂无活动记录” | 不增加未经确认设置项；模式默认 OFF，记住上次模式但不自动开启 |
| 互斥 | `applyHeatVisibility` 保证 H3 / PHOTO / GPS 同时只允许一个数据源显示；切换模式清空旧状态/source；删除/清空数据清 GPS 状态 | 真实备份 UI 与 Stage3Ui 回归断言 |
| 统计口径 | `gpsStats` 来自原始有效记录按纬度排序二分统计；只表示当前视野有效定位数量与时间跨度，不把时间跨度当活动时长 | 与热力权重/聚合完全分离 |

### 2.3 关键实现细节

- **聚合确定性**：`HeatClusterer.mergeDeterministic` 不使用随机或并发不稳定顺序；输入打乱后簇坐标、权重、质心、总权重一致（单测 `inputOrderRandomizationIsDeterministic`）。
- **空间距离**：统一用 haversine，考虑纬度缩放与全球经度跨日期变更线（`haversineHandlesHighLatitudeAndAntimeridian`、`quantizeViewportAcrossDatelineStaysContinuous`、`highLatitudeAndDatelineInterpolationStaysNearDateLineAndUsesLatitudeScaledStep`）。
- **避免长期保留多个完整点集/JSON 副本**：场景只持有过滤后的原始记录数组和已构建档位缓存；`renderForViewport` 即时生成 GeoJSON；缓存上限 8；无额外持久化点集副本。原 `allPoints` 仍由现有 App 数据层持有，未新增第二份全量列表副本。
- **真数据诊断字段**：`inputTrackCount / knownAccuracyCount / unknownAccuracyZeroCount / unknownAccuracyNullCount / accuracyExcludedCount / invalidCoordinateCount / untimedCount / yearExcludedCount / duplicateExactCount / duplicateTimeCount / jumpExcludedCount / validRecordCount / segmentCount / stayCount / stayClusterCount / isolatedPointCount / movementLinkCount / stayTotalDurationMs / stayMaxDurationMs`。

## 3. 算法参数、校准与低缩放颜色分层

### 3.1 参数总表（全部集中在 `HeatProfile`，初始可调）

| 参数 | 默认值 | 依据/备注 |
| --- | --- | --- |
| `accuracyMaxM` | 150.0m | 阶段三遗留登记要求（V2 原 100m 保留可调） |
| `accuracyRefM` / `accuracyQMin` | 15.0m / 0.35 | 已知精度 `q=clamp(15/max(acc,15),0.35,1.0)` |
| `unknownAccuracyQ` | 0.5 | **保守中性初值，待用户确认**；不归零、不当作高精度 |
| `accuracyUnknownFallbackM` | 80.0m | 未知精度停留半径估算；`R_eff=clamp(1.5*80,80,140)=120m` |
| `stayRadiusM` / `stayRadiusMaxM` | 80m / 140m | V2 初始参数 |
| `stayMinDurationMin` / `stayMaxGapMin` | 10min / 10min | V2 初始参数；9min59s vs 10min 单测 |
| `linkMaxGapMin` | 30min | segment/时间断连 |
| `moveLinkCapMin` | 10min | 单条移动链接时间封顶 |
| `staySMaxMin` / `stayTauMin` | 120min / 60min | 软饱和 `120*(1-exp(-T/60))` |
| `sampleMaxPerLink` / `tStepSec` | 64 / 60s | 移动采样上限与时间步长 |
| `isolatedWeightMin` | 0.25 | 孤立点淡显系数 |
| `wRefMinGps` | 15.0 | 全局参考值下限 |
| `stayClusterRadiusM` | 80m | 停留代表点贪心聚类半径 |
| `gpsAggWorldM / Region / City / Street` | 800 / 150 / 20 / 8m | 超预算时聚类起始距离 |
| `maxFeatures` | 20,000 | 超过必须聚合，不截断 |
| `gpsGainStops` | 3.2:0.0020, 5.0:0.0028, 6.5:0.0060, 8.0:0.0100, 9.5:0.0350, 11.0:0.0800, 13.0:0.2000, 16.0:0.4500 | 连续缩放显示增益，阶段四真实备份渲染校准；待真机复核 |

> 透明度说明：`accuracyMaxM=150` 来自遗留规则；`unknownAccuracyQ=0.5`、`accuracyQMin=0.35`、`accuracyRefM=15`、停留饱和参数与连续增益锚点为阶段四实现自定的初始默认值，已集中配置但**尚未逐项经用户拍板**，不应当作已确认产品规则。

### 3.2 真实备份 GPS 诊断（模拟器实测）

数据：`TimelineVoyager-backup-20261229-1436.json`（59,706 点；track 57,052）。

| 指标 | 数值 |
| --- | --- |
| `inputTrackCount` | 57,052 |
| `knownAccuracyCount` | 2,940 |
| `unknownAccuracyZeroCount` | 54,085 |
| `unknownAccuracyNullCount` | 0 |
| `accuracyExcludedCount` | 27 |
| `invalidCoordinateCount` / `untimedCount` / `yearExcludedCount` | 0 / 0 / 0 |
| `duplicateExactCount` / `duplicateTimeCount` | 0 / 145 |
| `jumpExcludedCount` | 93 |
| `validRecordCount` | 56,787 |
| `segmentCount` / `stayCount` / `stayClusterCount` | 626 / 133 / 59 |
| `isolatedPointCount` / `movementLinkCount` | 191 / 53,294 |
| `stayTotalDurationMs` / `stayMaxDurationMs` | 164,698,000ms（≈45.75h）/ 8,678,000ms（≈2.41h） |

诊断不变量在 UI 测试中断言：

- `inputTrackCount == knownAccuracyCount + unknownAccuracyZeroCount + unknownAccuracyNullCount + accuracyExcludedCount`
- `knownAccuracyCount + unknownAccuracyZeroCount + unknownAccuracyNullCount == invalidCoordinateCount + untimedCount + yearExcludedCount + duplicateExactCount + duplicateTimeCount + jumpExcludedCount + validRecordCount`

真实备份按年份：GPS 轨迹集中在 2023（54,066 条输入）和 2026（2,986 条输入），2024/2025 无轨迹。`selectYear(2023)` 后 `valid=53,976, yearExcluded=2,959`，场景重建 `sceneBuilds 1→2`、`computes 15→16`；`selectYear(2024)` 空年份 `valid=0, raw=0, features=0` 且不残留旧年份渲染。

### 3.3 颜色停止点、归一化与低缩放红色问题

阶段三已确认照片低缩放红色问题；阶段四初次真实备份验证时，GPS 在 `z3.2` 全国视野也出现整块红色（`heatPx=5563, redPct=33`），原因是 GPS 活动点高度集中在常住区域且数据量远大于照片，低缩放时大量贡献点落在同一屏幕核内。

处理过程：

1. 先引入按档位固定显示增益（WORLD/REGION/CITY/STREET），世界视图红色占比降到 2%，但发现：
   - 省级固定增益在档位边界（z5.0、z8.0、z11.0）出现明显亮度和饱和跳变，`z8.0` 城市档甚至出现大片红斑（`redPct=17`）；
   - 固定档位增益无法覆盖同一档位内从低端到高端的缩放变化。
2. 改为**连续 zoom 对数线性显示增益** `gpsGainAt(zoom)`，并纳入 GPS 缓存键 `z`（0.1 量化，渲染使用同一量化 zoom）；不改原始数量/聚合权重/质心。
3. 校准后典型截图指标（4px 采样，`redPct` 为红色热度像素占饱和热度像素比例，非概率）：

| 视图 | zoom / 档位 | heatPx | distinct 色相桶 | redPct |
| --- | --- | ---: | ---: | ---: |
| 全国 | 3.2 / world | 3,369 | 5 | 2 |
| 全国→省级边界前 | 4.9 / world | 3,062 | 5 | 3 |
| 省级边界后 | 5.0 / region | 2,998 | 5 | 1 |
| 省级 | 5.2 / region | 3,030 | 5 | 2 |
| 省级 | 6.8 / region | 3,407 | 5 | 4 |
| 省级→城市边界前 | 7.9 / region | 3,550 | 5 | 4 |
| 城市边界后 | 8.0 / city | 3,305 | 5 | 4 |
| 城市 | 9.5 / city | 3,764 | 6 | 4 |
| 城市→街道边界前 | 10.9 / city | 4,076 | 6 | 4 |
| 街道边界后 | 11.0 / street | 3,899 | 6 | 5 |
| 街道 | 13.5 / street | 3,419 | 6 | 1 |
| 街道 | 15.0 / street | 3,790 | 5 | 1 |
| 浅色全国 | 3.2 / world | 20,572 | 2 | 0 |
| 浅色省级 | 6.8 / region | 14,144 | 5 | 1 |

目视检查：全国视图由原来的整块红色变为蓝色/绿色/黄色/橙色到小范围红色核心的分层热斑；省级视图主热点仍有红色核心但周围有连续过渡层，次级热点保持黄色/绿色；城市与街道视图可见紫/蓝/绿路径与局部黄红热点；档位边界两侧 `redPct` 从 3→1、4→4、4→5，未出现档位级突变。真实备份中最高密度主城区热点仍会进入红色（属于全局最高密度归一化下的合理饱和），但不再整片所有热点饱和。

> 浅色全国 `distinct=2` 是因为白底上低密度淡蓝/淡绿与底图浅色混合后仅高饱和区域被统计为热度像素；目视仍可见完整分层，不能仅凭该统计推断只有两层。

## 4. 阶段二遗留与阶段四遗留落实

| 要求 | 落实 |
| --- | --- |
| 软件 GPU 模拟器不兼容写入测试环境说明 | 已写入 `reports/stage4/test-environment.md` 第 1.1 节；本阶段未使用软件 GPU 模拟器 |
| Spike/热力图回归使用 `-gpu host` 或真机，不标真机通过 | 本轮全部运行在 `-gpu host` AVD，明确不标真机通过；真机 NOT RUN |
| 50k GeoJSON 约 +220MB RSS 作为性能风险，不截断数据，>20k 必须空间聚合，避免保留多份点集/JSON 副本，阶段五预留聚合内存复测 | 已写入第 7/10 节；实现强制 >20k 聚合、不截断、LRU 8、无新增完整点集副本；阶段五复测已预留 |
| MapLibre 热力密度饱和作为阶段三重点，验证同位置不同数量、不同权重、空间分布、颜色停止点、全局归一化、连续缩放、档位切换质心/权重/热斑连续性 | 阶段三照片已覆盖并本轮回归通过；阶段四 GPS 新增连续 zoom 增益与边界测试，真实备份截图与单测验证；详见第 3.3、5 节 |
| 图层插入 fallback，动态查找首个 SymbolLayer，找不到用明确备用策略 | `MapController` 复用 `HeatLayerPlacement`；真实备份 `placement=below-first-symbol`；单元/阶段三测试保留 fallback 覆盖 |
| 照片原始有效数量与聚合权重完全分离，聚合不改原始照片，不截断 >20k，聚类确定性，高纬/跨日期线，主题复用缓存，删除/年份/导入缓存失效，不破坏 H3，照片/GPS 不共存，不加未经确认设置项 | 阶段四保留阶段三实现未改动照片算法；新增 GPS 同样遵守；回归测试 PASS |
| 阶段四 GPS 遗留：accuracy=0/null 未知精度保留，区分已知/未知，不把未知当高精度，重定义质量权重与诊断，真实备份测试，不提前实现 GPS 以外 | 已实现并记录：未知 0/null 分开计数、`q=0.5` 保守中性、诊断输出完整、真实备份验证；未实现其他无关模块 |

## 5. 自动化测试结果

### 5.1 单元测试（JVM）

命令：`./gradlew :app:testDebugUnitTest --offline` → **BUILD SUCCESSFUL，68 tests / 0 failures / 0 errors**：

- `GpsActivityHeatSuite` 19
- `PhotoHeatSuite` 12（阶段三照片回归）
- `HeatCommonSuite` 8
- `DataSafetySuite` 25
- `AdminBoundarySuite` 3
- `ExplorationSuite` 1

GPS 单测逐项（全部 PASS）：

1. `unknownAccuracyZeroAndNullArePreservedAsUnknownNotHighPrecision`
2. `accuracyThresholdAndQualityBandsBoundary`
3. `diagnosticsCoverInvalidTimeYearDuplicateAndJumpWithInvariant`
4. `duplicateCoordinateAndTimestampDoNotAddRawCountOrWeight`
5. `movementInterpolationSumsLinkWeightAndCapsSamplesAndTime`
6. `oneHzVsThirtySecondRouteKeepsTotalMovementWeightCentroidAndBinnedPeak`
7. `stayDurationBoundaryNineMinutesFiftyNineSecondsVsTenMinutes`
8. `stayTwoHoursWithThirtyMeterJitterIsOneStayAndNoRingPoints`
9. `staySaturationTwelveHoursVsTwentyFourHoursKeepsRealDurationAndSublinearWeight`
10. `stayTimeAttributionEntryExitMovementNotDoubleCounted`
11. `twoStaysAt120mAwayStaySeparateBut70mAwayClusterWithWeightSum`
12. `segmentBreakLongGapAndJumpRules`
13. `inputOrderRandomizationIsDeterministic`
14. `yearFilterUsesProvidedTimeZoneAndFallsBackToNullTimeDiagnostics`
15. `highLatitudeAndDatelineInterpolationStaysNearDateLineAndUsesLatitudeScaledStep`
16. `over20kFeaturesAggregatesWithoutTruncationAndConservesTotalWeight`
17. `viewportStatsUseRawValidRecordsNotNormalizedAggregatedWeights`
18. `normalizationStableAcrossViewportAndBandsAndCacheKeyIncludesGpsFields`
19. `displayGainIsContinuousAcrossBandBoundariesAndScalesRenderWeightsByZoom`

覆盖用户要求对照：

- 单张照片/同地点 10、100、1000 张：阶段三 `PhotoHeatSuite` / 渲染回归保留并通过；GPS 同地点不同记录数、停留边界与 1Hz/30s 路线覆盖。
- 8m/20m/150m/800m 聚合边界：`PhotoHeatSuite` 与 `HeatCommonSuite` 覆盖；GPS 档位聚合距离与 20k 预算覆盖。
- 链式邻近聚类：`mergeDeterministic` / 停留 120m 分离与 70m 合并覆盖。
- 输入顺序随机化：GPS 单测明确验证。
- 高纬度与跨日期变更线：`HeatCommonSuite` 与 GPS 单测验证。
- 无效坐标和缺失时间：`GpsActivityHeatSuite` 诊断与质量测试；照片无效坐标回归。
- 年份筛选：GPS 时区边界 + 真实备份 2023/2024 UI。
- 20k 以上数据聚合：GPS 20,500 单测 + 模拟器 50k 性能测试。
- 主题切换：Stage4 UI 断言 scene/compute/jsonLen/key/raw/features/diagnostics 全部不变。
- 连续缩放：新增单测 `displayGainIsContinuousAcrossBandBoundariesAndScalesRenderWeightsByZoom` + 模拟器 12 档 ladder 截图 + 边界连续指标。
- 删除数据与缓存失效：Stage4 UI `clearAllData` 后 `mode=OFF, gpsReady=false, raw=0, features=0, sourceShown=false, heatVisible=false`，仍记住 lastMode=GPS；Stage3Ui 重新导入 v3 缓存失效 PASS。
- 同地点不同照片数量饱和行为：阶段三照片渲染回归通过（本轮在模拟器重跑 `PhotoHeatRenderDeviceTest` 6/6 PASS）；GPS 停留饱和用 12h vs 24h 软饱和验证，不硬截断。

### 5.2 MapLibre 集成测试（`-gpu host` 模拟器 `emulator-5554`）

| 测试 | 结果 | 关键实测 |
| --- | --- | --- |
| `Stage4GpsHeatDeviceTest#gpsRealBackupModeThemeYearCacheMutualExclusionAndPersistence` | **PASS**（1 test，1080×2400） | 见 5.3、5.4 |
| `Stage4GpsHeatDeviceTest#gpsPerformanceAggregationAndMemory5k20k50k` | **PASS**（1 test） | 见第 6 节 |
| `Stage3UiModeAndCacheDeviceTest#realBackupModeYearThemeCacheAndPersistence` | **PASS**（1 test） | PHOTO raw=2451 features=475 aggM=800；H3/PHOTO/GPS 互斥断言通过；reload v3 raw=2451；clear/relaunch 通过 |
| `H3AndAdminDeviceTest`（5 tests） | **PASS**（5/5） | 恢复备份后 real points=59,706；`res=3 fullCells=40 vpCells=7 interiorCompared=2 missing=0`；ADMIN visitedCounties=146/provinces=21；H3 业务代码未改 |
| `PhotoHeatRenderDeviceTest`（6 tests） | **PASS**（6/6） | 阶段三照片渲染/低缩放/饱和/fallback 回归全部通过 |

### 5.3 真实备份 UI / 缓存 / 互斥 / 删除 / 重启流程

`Stage4GpsHeatDeviceTest` 实测（host GPU 模拟器）：

- 初始深色启动竞态（bright→dark）后恢复备份：`59,706` 点；`selectHeatMode(GPS)` 就绪：
  - `mode=GPS raw=56,787 earliest=1689070497000 latest=1798463802000 features=720 aggM=800.0 key=GPS|year=ALL|band=world|z=2.9|v=2|vp=-50.0000,80.0000,70.0000,140.0000 jsonLen=82121 placement=below-first-symbol sceneBuilds=1 computes=1`
  - `rawCount == validRecordCount == 56,787`
  - GPS source shown；photo/H3 visible=false；photo/H3 source shown=false；`photoStats.rawCount=0`；photoSceneReady=false。
- 主题切换 dark→bright：
  - 断言 `sceneBuildCount`、`viewportComputeCount`、`gpsRenderedKey`、`gpsStats.rawCount`、`gpsFeatureCount`、`geoJson length`、`diagnostics` 全部不变；
  - bright source 重推成功且可见；截图 `gps_bright_all.png`、`gps_bright_region.png`。
- 年份筛选：
  - 2023：`raw=53,976 valid=53,976 yearExcluded=2,959 features=4,822 key=GPS|year=2023|band=region|z=5.2|v=2|... sceneBuilds 1→2 computes 15→16`；最早/最晚时间均在 2023；截图 `gps_year2023.png`。
  - 2024 空年份：`valid=0 raw=0 features=0 key=GPS|year=2024|band=region|z=5.2|...`，不残留旧年份。
  - 恢复 ALL：`raw` 回到 56,787。
- 三态互斥：
  - GPS→PHOTO：photoSceneReady，raw=2451、features>0，photo source shown；`gpsSceneReady=false, gpsStats.rawCount=0`，gps source shown=false、visible=false。
  - PHOTO→H3：H3 source shown；GPS/photo source 均 false，GPS/photo visible=false。
  - H3→GPS：GPS scene ready、raw=56,787、source shown；H3/photo source false；`heatLastMode=GPS`。
- `clearAllData`：`points=0, mode=OFF, gpsReady=false, raw=0, features=0, gpsShown=false, lastMode=GPS`。
- 关闭并重启 Activity：`mode=OFF, lastMode=GPS, gpsVisible=false`，H3/photo visible=false → 默认 OFF、记住上次模式但不自动开启。

### 5.4 连续缩放、深浅主题与饱和对照

连续缩放梯子（深色，模拟器 1080×2400，全部位于 `reports/stage4/screenshots/`）：

- 国家/全国：`gps_dark_all.png`（初始 fit）、`gps_dark_z3.2_world.png`
- 连续过渡与档位边界：`gps_dark_z4.9_world.png` → `gps_dark_z5.0_region.png` → `gps_dark_z5.2_region.png` → `gps_dark_z6.8_region.png` → `gps_dark_z7.9_region.png` → `gps_dark_z8.0_city.png` → `gps_dark_z9.5_city.png` → `gps_dark_z10.9_city.png` → `gps_dark_z11.0_street.png` → `gps_dark_z13.5_street.png` → `gps_dark_z15.0_street.png`
- 深浅主题：`gps_dark_all.png` / `gps_bright_all.png`；`gps_dark_z6.8_region.png` / `gps_bright_region.png`
- 年份：`gps_year2023.png`

各档位像素指标见 3.3 节表；档位边界前后指标连续，无固定档位增益造成的突变。深浅主题均能看清色阶分层，非红块覆盖。

GPS 饱和/权重对照（单测与 UI 证据）：

- 12h vs 24h 同点停留：真实时长保留，软饱和权重比远小于 2，不把 24h 直接翻倍成无限热点；
- 2h 30m 抖动：识别为 1 个停留且不产生环形点列；
- 1Hz vs 30s 同路线：总权重均为 10min 封顶贡献，质心一致，100m 分箱峰值相对差 <35%；
- 9m59s vs 10min 边界：低于阈值不记为停留，达到阈值记为停留；
- 真实备份 56,787 有效记录：世界档聚合至 720 特征，`aggM=800`；城市/街道档更高空间分辨率；原始数量始终由 `raw=56,787` 统计，不随热力权重/归一化变化。
- 照片数量饱和对照（1/10/100/1000 张）沿用阶段三实现与截图，本轮 `PhotoHeatRenderDeviceTest` 6/6 回归通过，未重新生成新目录截图。

## 6. 5k / 20k / 50k 聚合后性能与内存

测试方法：`Stage4GpsHeatDeviceTest#gpsPerformanceAggregationAndMemory5k20k50k`（`-gpu host` 模拟器，1080×2400，合成连续路线；每次测量前尽量释放前轮引用并记录 `VmRSS`）。

| 规模 | valid / 预算前贡献 | 聚合后 features / emitted | effectiveAggM | listMs | sceneMs | renderMs | JSON bytes | RSS 变化 |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | --- |
| 5k | 5,000 / 4,999 | 4,999 / 4,999 | 0.0（未触发） | 5 | 387 | 22 | 569,927 | `rss0=168,444KB → rssRender=227,068KB`，**+58,624KB** |
| 20k | 20,000 / 19,999 | 19,999 / 19,999 | 0.0（未触发） | 23 | 1,225 | 60 | 2,279,927 | 跨轮 GC 影响：`rss0=227,068KB → rssRender=189,216KB`（负差值不代表节省，仅记录 RSS 采样） |
| 50k | 50,000 / 49,999 | **6,250 / 6,250** | **8.0m** | 13 | 3,092 | 126 | 712,541 | `rss0=175,848KB → rssRender=195,204KB`，+19,356KB |

结论与风险：

- 50k 输入在预算前 49,999 贡献时触发空间聚合，距离从 street 8m 起步，聚合到 6,250 特征，权重守恒，**未截断任何数据**；
- 20k 输入因去重/孤立点等实际贡献 19,999，未超过预算阈值，按规则不聚合（预算边界以内允许）；
- 单次 5k 测试 RSS 增幅约 **58.6MB**，说明场景构建/GeoJSON 缓冲存在瞬时内存峰值风险；后续仍禁止通过截断数据“解决性能”，必须依赖 >20k 空间聚合与阶段五聚合后内存复测/优化；
- 所有单次场景构建 < 3.1s，渲染 GeoJSON < 130ms（模拟器 host GPU 环境）；真机数据未测。

## 7. 未完成与 NOT RUN 项目

| 项目 | 状态 | 原因/说明 |
| --- | --- | --- |
| 真机 PJE110 阶段四全部测试（UI/主题/缓存/互斥/连续缩放截图/性能） | **NOT RUN** | `adb devices -l` 仅见 `emulator-5554` 与 `192.168.31.56:5555 offline`；预期无线端点 `adb-6fd0c3a3-w1t0pi._adb-tls-connect._tcp` 与 USB `6fd0c3a3` 均不在线；未触碰 offline 入口、未操作锁屏、未触碰发布版 |
| 真机无线 ADB 新 debug 隔离包 + 指定备份验收 | **NOT RUN** | 同上；当前 `.heats3dev` 安装与测试只在模拟器执行 |
| 软件 GPU 模拟器结果 | 不适用/禁止 | 与 MapLibre HeatmapLayer 不兼容，不作为通过依据 |
| 阶段五聚合后内存复测与性能优化 | 未开始 | 按计划留待阶段五；阶段四仅记录 5k/20k/50k 基线 |
| 用户逐项确认 GPS 初始参数 | **待确认** | `unknownAccuracyQ=0.5`、`accuracyQMin=0.35`、停留饱和参数、连续增益锚点等为自定初始值 |

## 8. 阶段二/阶段四遗留风险清单

1. **内存峰值风险**：5k 规模观测到约 +58.6MB RSS（场景+GeoJSON 瞬时）；50k 已强制聚合到 6,250 特征但不截断原始数据；禁止用截断数据规避；阶段五必须做聚合后内存与重复构建/连续缩放压力复测，并继续避免长期保留多份完整点集/JSON 副本。
2. **GPS 低缩放增益为经验校准**：连续 `gpsGainAt(zoom)` 锚点来自真实备份模拟器渲染；全国/省级已从整块红斑变为分层热斑，档位边界连续；仍可能有极端数据分布（全国多城市均匀分布或单点超大权重）导致局部热点偏红，需真机与更多数据集复核，必要时只调 `HeatProfile` 参数不改架构。
3. **未知精度权重 0.5 未拍板**：已按保守中性实现并单测；若用户期望其他系数（如 1.0 或更低），需在进入阶段五前确认并同步更新参数说明与测试期望。
4. **真机未验证**：Adreno 740 上实际 GPU 性能、颜色观感、连续缩放、主题切换缓存复用、内存与崩溃率均未运行；不得将模拟器结果表述为真机通过。
5. **MapLibre 13.1.0 稳定性**：阶段三曾观察到 host GPU `heatmapIntensity != 1` 崩溃风险；阶段四继续固定 `heatmapIntensity=1.0`、使用色表密度缩放与显示权重增益；阶段五需真机多轮压力回归。
6. **测试顺序副作用**：`clearAllData` 类 UI 测试会清空隔离包数据库；H3 真实数据测试需先恢复备份，本轮已在测试环境说明记录，不代表 H3 回归失败。
7. **Cache key 量化 zoom**：`z` 使用 0.1 精度并让渲染使用同一量化 zoom，保证缓存键完整决定结果；连续缩放视觉平滑（0.1 zoom 内增益变化很小），但极端快速缩放下每 0.1 zoom 可能触发一次重新生成 GeoJSON，真机需关注性能。

## 9. 阶段四进入条件核对与阶段五进入条件

### 9.1 阶段四进入条件核对

- 阶段三已提交基线 `168fcc7`，阶段三报告、测试环境说明与 `gps-stage4-legacy.md` 已归档；
- 阶段四按 V2 与遗留登记实施：未知精度 `accuracy=0/null` 保留、150m 已知精度上限、质量/诊断重定义、>20k 不截断空间聚合、H3/照片/GPS 互斥、不新增未经确认设置项；
- 阶段三照片/H3 回归在本轮模拟器通过；
- 真机阶段四因无线通道不在线未执行，已明确标 NOT RUN，未影响发布版。

### 9.2 阶段五进入条件

1. 用户确认或调整 GPS 初始参数（至少 `unknownAccuracyQ`、已知精度质量分段、连续增益锚点、停留饱和参数）；
2. 真机 PJE110 无线 ADB 在线且解锁后，安装新构建 `.heats3dev` 隔离 debug 包，使用指定备份补跑 `Stage4GpsHeatDeviceTest` 全流程与性能测试，补齐真机深/浅色、连续缩放与饱和截图；
3. 阶段五开展聚合后内存复测、连续缩放/长会话压力与 MapLibre 13.1.0 真机稳定性回归；
4. 保持“不截断数据、>20k 必须空间聚合、主题不参与缓存键、三态互斥、默认 OFF 记住模式”的约束。

## 10. 复现与产物索引

- 测试环境与命令：`reports/stage4/test-environment.md`
- 单元结果：`reports/stage4/metrics/unit-tests.txt`（68 PASS）
- 阶段四 UI 指标：`reports/stage4/metrics/stage4_ui_emulator.txt`
- 性能原始日志：`reports/stage4/metrics/stage4_perf_emulator.txt` / `stage4_perf_emulator_raw.txt`
- 回归：`reports/stage4/metrics/h3_regression_instrumentation.txt`、`stage3_ui_regression_instrumentation.txt`、`stage3_photo_render_regression_instrumentation.txt`
- 截图：`reports/stage4/screenshots/`（16 张，全部为 `-gpu host` 模拟器；无真机截图）
- 遗留规则：`reports/stage4/gps-stage4-legacy.md`