# TimelineVoyager 双数据源热力图 —— 阶段三报告：照片热力图

- 日期：2026-12-30
- 分支：`feat/dual-source-heatmap`（独立 worktree：`/Users/caohan/Documents/TimelineVoyager-worktrees/dual-source-heatmap`）
- 基线：`46a85f7`；阶段二 Spike：`0480828`；阶段三首版提交：`66bc184`
- 构建：AGP 8.7.3 / Gradle 8.11 / Kotlin 2.2.10
- MapLibre：`org.maplibre.gl:android-sdk-opengl:13.1.0`（OpenGL ES 变体；13.x 默认 artifact 为 Vulkan）
- 结论：**阶段三照片热力图已完成（含本轮国家级/省级低缩放红色饱和修复）；49 项单元测试、host GPU 模拟器渲染 6 项 + UI 1 项、真机 PJE110 渲染 6 项（分项运行）+ UI 1 项均已实际运行并通过。阶段四 GPS 未实现，仅完成遗留问题登记。**

> 说明：阶段三期间发现 MapLibre 11.13.5 的 HeatmapLayer 重复累加热力 drawable 的上游缺陷，导致真机所有照片数量均饱和为最大红。已验证升级到 13.1.0（`android-sdk-opengl` 变体）后修复，本报告所有最终数据均来自 13.1.0 构建。
>
> 低缩放修复补充：MapLibre 13.1.0 修复后，国家级/省级缩放仍因大量低档位簇在屏幕空间重叠、密度累加而出现整片红色（无分层）。本轮新增按档位的固定显示权重增益（`WORLD 0.25 / REGION 0.7 / CITY 0.8 / STREET 1.0`），仅缩放显示归一化权重、不改原始数量/簇权重/聚合距离/20k 预算；详见 §3.2 校准 3 与 §5.7。

---

## 1. 交付范围与修改文件清单

### 1.1 生产代码（新增，`66bc184` 已提交）

| 文件 | 作用 |
| --- | --- |
| `app/src/main/java/com/timelinevoyager/app/domain/HeatModels.kt` | `HeatMode`（OFF/H3/PHOTO/GPS 预留）、`HeatBand`、`HeatViewportStats` |
| `app/src/main/java/com/timelinevoyager/app/domain/HeatProfile.kt` | 集中参数：照片软上限、四档聚合距离、全局参考权重、20k 预算、视口缓冲、半径表、按档位显示权重增益（本轮新增 `photoWorldGain/photoRegionGain/photoCityGain/photoStreetGain` 与 `photoGain(band)`） |
| `app/src/main/java/com/timelinevoyager/app/domain/HeatCommon.kt` | haversine、跨日期变更线经度处理、视口量化/缓存键、确定性球面质心聚类、预算再聚合、带权 GeoJSON、`HeatCacheKey` |
| `app/src/main/java/com/timelinevoyager/app/domain/PhotoHeatScene.kt` | 紧凑原始数组、本地时区年份筛选、确定性排序、档位惰性缓存、>20k 逐级再聚合、精确视口原始统计、视口裁剪渲染；本轮在归一化权重上乘固定档位增益（不改簇权重与原始数） |
| `app/src/main/java/com/timelinevoyager/app/ui/HeatStyle.kt` | MapLibre 照片热力颜色/半径/透明度/图层工厂、共享色表；`DENSITY_SCALE=0.44` 校准 |
| `app/src/main/java/com/timelinevoyager/app/ui/HeatLayerPlacement.kt` | 动态查找首个 `SymbolLayer` 插入其下，失败时 fallback 到锚点层之下再失败到顶层；不因样式异常阻断创建 |

### 1.2 生产代码（修改）

| 文件 | 修改内容 |
| --- | --- |
| `app/src/main/java/com/timelinevoyager/app/ui/MapController.kt` | 创建照片热力源/图层；`PhotoHeat` 与 H3 互斥可见性；主题样式重载后重新推送缓存 GeoJSON；图层插入使用 `HeatLayerPlacement`；样式加载代数守卫（只接受最新一次 `setStyle` 回调，修复 MapLibre 13 异步回调乱序）；只读测试接口 |
| `app/src/main/java/com/timelinevoyager/app/ui/TvAppState.kt` | `heatMode`/`heatLastMode`、默认 OFF、选择/记忆模式；照片场景构建与视口渲染缓存；主题切换不重算密度；年份/数据版本/清空失效；精确视口统计 |
| `app/src/main/java/com/timelinevoyager/app/ui/MapScreen.kt` | 热力菜单改为“关闭热力图 / H3 蜂窝图 / 照片热力图”；照片热力图图例与统计面板；保持现有 UI 风格，未增加未经确认的设置项 |
| `app/src/main/java/com/timelinevoyager/app/data/SettingsStore.kt` | 持久化 `heatLastMode`（键 `heat_last_mode`，默认 `"h3"`），启动仍强制 OFF |
| `build.gradle` | `kotlin.android` / `plugin.compose` 2.0.0 → 2.2.10（MapLibre 13.1.0 Kotlin metadata 2.2 所需） |
| `app/build.gradle` | `org.maplibre.gl:android-sdk:11.13.5` → `org.maplibre.gl:android-sdk-opengl:13.1.0` |

### 1.3 测试代码

| 文件 | 内容 |
| --- | --- |
| `app/src/test/java/com/timelinevoyager/app/domain/HeatCommonSuite.kt` | 8 项：档位边界、haversine 高纬/跨日期线、经度范围/量化缓冲/跨日期线、缓存键不含主题、带权 GeoJSON、确定性合并权重守恒 |
| `app/src/test/java/com/timelinevoyager/app/domain/PhotoHeatSuite.kt` | **12 项**：单张、同地点 10/100/1000、8/20/150/800m 聚合边界、质心限制链式、顺序随机、高纬/跨日期线、无效坐标/缺失时间/年份、>20k 空间聚合、原始视口统计、档位切换质心/权重、场景缓存/删除语义；本轮新增 `bandDisplayGainOnlyScalesNormalizedWeightNotRawOrClusterWeight`（档位增益只影响显示归一化权重，原始数/簇权重/总权重/视口统计不变），并同步更新单点/同地点归一化期望 |
| `app/src/androidTest/java/com/timelinevoyager/app/PhotoHeatRenderDeviceTest.kt` | **6 项**：图层插入与 fallback、同地点饱和与空间分布（深/浅色）、连续缩放与截图、5k/20k/50k 性能内存；本轮新增 `lowZoomRealBackupHasColorLayering`（真实备份国家级/省级低缩放颜色分层、连续缩放动画帧、深/浅主题）与 `lowZoomSameLocationCountLadderAvoidsPrematureSaturation`（WORLD/REGION 下 1/10/100/1000 张同地点照片原始数、聚合特征数、质心、权重和实际渲染分层） |
| `app/src/androidTest/java/com/timelinevoyager/app/ui/Stage3UiModeAndCacheDeviceTest.kt` | 真实备份 UI/状态测试；含亮色→深色快速连续切换回归、恢复后等待恢复动画结束再拟合全部点位、40s PHOTO 等待上限、主题缓存复用、年份/数据版本失效、清空与重启 |

开发期间的临时诊断测试（`RealDeviceProbeTest.kt`、`GlClearProbeTest.kt` 等）均已删除，不包含在提交中。

### 1.4 报告与产物

| 路径 | 内容 |
| --- | --- |
| `reports/stage3/stage3-photo-heatmap.md` | 本报告 |
| `reports/stage3/test-environment.md` | 测试环境说明（软件 GPU 不兼容、host GPU、真机 PJE110 实际测试方式与隔离要求） |
| `reports/stage3/gps-stage4-legacy.md` | 阶段四 GPS `accuracy=0.0` 遗留问题登记 |
| `reports/stage3/stage3_render_metrics.txt` | host GPU 模拟器渲染/性能最终通过指标（13.1.0） |
| `reports/stage3/stage3_ui_metrics.txt` | host GPU 模拟器真实备份 UI 测试最终通过指标（13.1.0） |
| `reports/stage3/screenshots/` | host GPU 模拟器 47 张 13.1.0 截图（含本轮 `lowzoom_*` 低缩放颜色分层/阶梯/连续缩放/浅色截图） |
| `reports/stage3/phone/` | 真机 PJE110 指标（13.1.0 最终轮与历史诊断对照记录，含 `stage3_render_metrics.txt`、`stage3_ui_metrics.txt`） |
| `reports/stage3/screenshots/phone/` | 真机 PJE110 47 张 13.1.0 截图（含本轮 `lowzoom_*`；不展示诊断用 probe10_* 截图） |

### 1.5 本轮低缩放修复实际修改文件

| 文件 | 本轮修改 |
| --- | --- |
| `app/src/main/java/com/timelinevoyager/app/domain/HeatProfile.kt` | 新增 `photoWorldGain=0.25`、`photoRegionGain=0.7`、`photoCityGain=0.8`、`photoStreetGain=1.0` 与 `photoGain(band)`；仅作为档位显示归一化常量 |
| `app/src/main/java/com/timelinevoyager/app/domain/PhotoHeatScene.kt` | `bandResult()` 中 `normalized[i] = clamp((weight[i] / wRef) * profile.photoGain(band), 0, 1)`；`weight`、`rawCount`、`totalWeight`、聚合距离与 20k 预算完全不变 |
| `app/src/test/java/com/timelinevoyager/app/domain/PhotoHeatSuite.kt` | 同步单点/10/100/1000 测试的归一化期望；新增档位增益单测（49 项总计，`PhotoHeatSuite` 12 项） |
| `app/src/androidTest/java/com/timelinevoyager/app/PhotoHeatRenderDeviceTest.kt` | 新增低缩放真实备份颜色分层测试（含连续缩放动画帧、浅色主题）与同地点 1/10/100/1000 热点饱和阶梯测试；新增颜色桶/差异采样辅助函数；不改产品 UI 或设置项 |
| `reports/stage3/stage3-photo-heatmap.md`、`reports/stage3/test-environment.md`、指标与 `screenshots/`、`screenshots/phone/` | 更新本轮实现说明、测试数据、截图与真机/模拟器指标；新增 `lowzoom_*` 截图 |

未改动的边界：`HeatStyle.kt` 颜色停止点/`DENSITY_SCALE=0.44`/半径/透明度未变；`HeatCommon.kt` 聚类与序列化未变；`MapController.kt`/`TvAppState.kt`/`MapScreen.kt` 产品交互、缓存键、主题复用、H3 互斥逻辑未变；未新增任何设置项；未实现任何 GPS 算法/入口。

---

## 2. 实现架构与 V2 对照

### 2.1 数据流

```
allPoints (原始 TrackPoint，不修改、不复制为多份)
  └─ PhotoHeatScene.build(snapshot, year, ZoneId, HeatProfile)
        ├─ 有效照片过滤（经纬度有限、范围合法；按本地时区年份筛选）
        ├─ 紧凑数组 rawLat/rawLng/rawTime（按 lat/lng/time 确定性排序）
        ├─ 全局参考权重 wRef = min(maxRawCount?, wRefMinPhoto)（仅由当前场景决定）
        └─ 档位惰性缓存 bandCache[WORLD/REGION/CITY/STREET]
              ├─ HeatClusterer 质心聚类（确定性；按档位 D_agg）
              ├─ 若特征数 > 20,000：effAggM ×2 逐次合并（权重守恒，不截断）
              ├─ 归一化 w = min(clusterWeight / wRef, 1.0)
              └─ renderForViewport(band, exactViewport, key)
                    ├─ 量化外扩视口裁剪 → 带权 GeoJSON（每个簇 1 Feature，属性 w）
                    └─ 精确视口原始二分统计 → HeatViewportStats(rawCount/earliestMs/latestMs)
  └─ TvAppState: scene 缓存（当前模式仅 1 份）+ 视口 GeoJSON LRU(8)
        └─ MapController: 样式加载时固定创建照片热力图层，运行期只替换 GeoJsonSource
```

### 2.2 与 V2 方案逐项对照

| V2 要求 | 阶段三实现 | 状态 |
| --- | --- | --- |
| 每张有效照片等权 | 每个有效照片原始权重 1，聚合前不修改原始数据 | 已实现 |
| 同一位置采用软权重上限 | 簇权重 `min(簇内原始照片数, photoSoftCap=12)`；超上限不再增强 | 已实现 |
| 独立照片数据源/密度计算 | `tv-photo-heat-src` 独立 GeoJSON 源，独立 `PhotoHeatScene` 与缓存 | 已实现 |
| 空间邻近聚合而非仅坐标相等 | haversine 球面距离 + 3D 单位球向量质心；按档位 `D_agg` 贪心质心聚类，不做无限链式合并 | 已实现 |
| 原始照片数量不受权重上限影响 | `rawCount` 与 `clusterWeight` 分离；视口统计直接走原始排序索引 | 已实现；真机/模拟器实测 2,451 原始照片 |
| 四档 WORLD/REGION/CITY/STREET | zoom <5 / <8 / <11 / ≥11；`D_agg=800/150/20/8m` | 已实现并测试边界 |
| 热力半径连续插值 | `heatmapRadius = interpolate(linear, zoom, 1→36dp … 16→8dp)` | 已实现；采集 7 个离散 zoom + 4 个动画帧 |
| 视口缓冲、避免闪烁 | 视口先按 25% 外扩，再按档位网格向外量化；`vp` 进入缓存键 | 已实现；同桶平移不重复计算 |
| 不做每视口独立最大值归一化 | 全局参考权重 `wRef=12.0`；密度映射不随视口变化 | 已校准；见 3.2 |
| 不截断 >20k，必须空间聚合 | 超过 `maxFeatures=20,000` 时 `effAggM ×2` 合并，权重守恒；50k 实测聚合为 8,297 特征 | 已实现并测试 |
| 缓存考虑数据源/时间/缩放/版本/视口/主题 | `PHOTO|year=…|band=…|v=…|vp=…`，主题不参与键；主题重用 scene/GeoJSON | 已实现；真实备份 UI 验证 |
| 模式入口与默认关闭 | 菜单：关闭热力图 / H3 蜂窝图 / 照片热力图；默认 OFF；记住上次选择但启动不自动开启 | 已实现 |
| GPS 阶段三不实现 | `HeatMode.GPS` 仅预留枚举，`selectHeatMode(GPS)` 直接返回，无菜单项 | 已遵守 |
| 图层插入动态首个 SymbolLayer + fallback | `HeatLayerPlacement`：`below-first-symbol` → `below-fallback-anchor` → `top-fallback` → `failed` | 已实现；真实样式与无 Symbol 最小样式实测 |

---

## 3. 算法、参数依据与校准

### 3.1 照片有效性与原始统计

- 有效坐标：`lat/lng` 有限且 `lat ∈ [-90,90]`、`lng ∈ [-180,180]`（打开数据时已过滤）。
- 年份筛选按设备本地时区 `ZoneId.systemDefault()` 的日历年；无拍摄时间的照片在 `ALL` 下保留并计入原始统计，但在 `YYYY` 筛选下不匹配该年（与 V2 年份规则一致）。
- `PhotoHeatScene` 只保存 `DoubleArray` 紧凑坐标/时间，不复制 `TrackPoint` 列表；`viewportStats` 使用按纬度排序的原始索引二分统计，不使用聚合权重。

### 3.2 照片权重公式与校准

- 原始每照片权重 `1`。
- 聚类后簇原始数 `N_c = Σ 成员原始照片数`（不因软上限改变）。
- 热力簇权重：`W_c = min(N_c, C)`，`C = photoSoftCap = 12`。
- 全局归一化：`w_c = clamp(W_c / W_ref, 0, 1)`，默认 `W_ref = wRefMinPhoto = 12.0`。
- **校准 1（`wRefMinPhoto: 8 → 12`）**：避免 10 张与 1,000 张在同点提前 clamp 到 1.0：
  - 1 张：`W=1`，`w=0.0833`
  - 10 张：`W=10`，`w=0.8333`
  - 12 张及以上：`W=12`，`w=1.0`
  参考值只由“照片数据源 + 年份筛选 + 数据集版本”决定，不随视口、缩放档位、主题变化。
- **校准 2（颜色停止点密度缩放 `DENSITY_SCALE=0.44`）**：
  - 将颜色表达式的密度停止点整体乘以 `0.44`，保持 `heatmapIntensity=1.0f`；`w=1.0` 约映射到 0.80（橙色），相邻空间簇叠加可继续进入红区，不使所有典型热点提前饱和。
  - 图例沿用原色表顺序（`photoStops` 不缩放），仅用于定性表示冷暖梯度。
- **校准 3（低缩放档位显示增益，本轮新增）**：
  - 问题：国家级（zoom 3.2–4.9，`WORLD` 800m）与省级（5–7.9，`REGION` 150m）下，真实备份在当前视口内仍分别有约 475 / 745 个聚合簇；MapLibre 以屏幕 32–26dp 半径的热力核叠加相邻簇，照片密集区几十个簇在同一像素区域叠加，`heatmapDensity` 很快超过红色停止点（约 `0.93 × 0.44 = 0.409`），形成整片红色、丢失分层；这不是单簇真的达到最高热度，而是原显示权重按单簇标定、未校正低档位多簇重叠。
  - 公式：显示归一化权重 `w_display = clamp(W_c / W_ref, 0, 1) × G(band)`，固定增益 `G(WORLD)=0.25`、`G(REGION)=0.70`、`G(CITY)=0.80`、`G(STREET)=1.00`。增益只由数据源+年份+档位决定，不随视口、相机移动、主题或缩放连续帧变化；不修改 `W_c`、`N_c`、原始统计、聚类结果或 GeoJSON 之外的任何结构。
  - 选值依据（真实备份、host GPU 模拟器扫档）：`WORLD` 0.25/0.35/0.45 时国家 z3.2 红色像素占比 19.0%/23.7%/26.8%；选定 0.25 兼顾红色占比明显下降与典型独立热点仍可见。`REGION` 0.5/0.7/0.9 时省 z6.8 红色占比 10.7%/20.9%/27.7%，且 0.5 时 10 张与 100 张同地点热点均为蓝色、层级不易区分，0.7 时 10 张蓝色/100–1000 张绿色，故选定 0.7。`CITY` 0.8、`STREET` 1.0 保持既有中高缩放校准不变。
  - 效果与限制：真实备份国家 z3.2 红色占比从 34.5% 降至 19.0%（6 个颜色桶全部保留）；单张照片在国家级低缩放仅极弱可见（不属于典型热点）；100 与 1000 张同地点仍因 `photoSoftCap=12` 共享显示权重，原始统计仍分别保留 100/1000。

### 3.3 空间邻近聚合与确定性

- haversine 球面距离（米）+ 单位球面 3D 向量质心；支持高纬度与跨日期变更线。
- 确定性：有效照片按 `(lat, lng, time, name/key)` 确定性排序；弦长网格仅加速邻域搜索；遍历顺序确定；只与已有簇质心比较，不做 A-B、B-C 链式传递合并；距离相同取较小簇 id；预算再聚合按 `(lat, lng, weight, rawCount)` 排序合并，权重守恒。
- 四档边界与聚合距离：

| 档位 | zoom 范围 | `D_agg` | 视口量化网格 |
| --- | --- | --- | --- |
| WORLD | `zoom < 5` | 800 m | 10° |
| REGION | `5 ≤ zoom < 8` | 150 m | 2° |
| CITY | `8 ≤ zoom < 11` | 20 m | 0.25° |
| STREET | `zoom ≥ 11` | 8 m | 0.02° |

### 3.4 半径、视口缓冲与缓存

- 半径表（dp）：`1→36, 3.2→32, 6→26, 9→20, 11→16, 13.5→11, 16→8`，`interpolate(linear, zoom)` 连续插值。
- 视口量化：先向外扩展 `viewportPadRatio=0.25`，再按档位网格向外对齐；跨全球或跨度 ≥359.5° 返回 `null` 表示全球，不裁剪。
- 缓存键：`PHOTO|year=<ALL|YYYY>|band=<world|region|city|street>|v=<dataVersion>|vp=<minLat,maxLat,minLng,maxLng>`；主题不参与键。
- LRU 8 仅保存视口 GeoJSON 字符串，不保存完整点集副本；当前场景只保留 1 个 `PhotoHeatScene`。
- 缓存命中/同键返回时按当前精确视口用原始索引重算 `photoStats`，避免同桶平移后统计面板残留旧值。

### 3.5 图层插入策略

- 样式加载时调用 `HeatLayerPlacement.insert`：
  1. 动态遍历 `st.layers` 找首个 `SymbolLayer`，`addLayerBelow(photoLayer, firstSymbol.id)`；成功返回 `below-first-symbol`；
  2. 找不到或抛异常时按锚点顺序 `tv-admin-fill-layer`、`tv-discrete-layer`、`tv-heat-layer`、`tv-tracks-layer` 尝试 `addLayerBelow`，返回 `below-fallback-anchor`；
  3. 仍失败则 `addLayer(layer)` 到顶层，返回 `top-fallback`；
  4. 全失败返回 `failed`（不抛出阻断热力图创建）。
- 实测：真实样式 `below-first-symbol idx=100 firstSymbolIdx=101 layers=127`；移除自动注解 SymbolLayer 的最小样式 `below-fallback-anchor fbIdx=1 anchorIdx=2`；空锚点样式 `top-fallback topIdx=3 total=4`。

### 3.6 MapLibre 11.13.5 饱和缺陷与升级 13.1.0

- **真机现象**：在 PJE110 上使用 11.13.5 时，同地点 N=1/10/100/1000 中心均为 `185,36,53`（最大红），`diff(1,10)=diff(10,100)=diff(100,1000)=0`；灰阶 probe 显示密度随 map 更新累积（每次 pan/缩放约 +whiteness；模拟器同 probe 为 0）。
- **根因**：阅读 MapLibre android-v11.13.5 源码，`RenderHeatmapLayer::update()` 调用继承的 `updateTile(renderPass, tileID, ...)`；`RenderLayer::updateTile` 使用普通 color pass 的 `RenderLayer::layerGroup` 并 `static_cast<TileLayerGroup*>`（对于 heatmap 实际是普通 LayerGroup），导致在 renderTarget 的 TileLayerGroup 中找不到 drawable 并每轮再 `addDrawable` 同一 tile，重复 drawable 累积；对应上游崩溃 #3812/#4069。
- **修复**：升级到 `org.maplibre.gl:android-sdk-opengl:13.1.0`（13.1.0 的 `render_heatmap_layer.cpp` 使用 `updateTile(tileLayerGroup, renderPass, tileID, ...)`，含 #4217 crash fix；13.0 仍为旧逻辑；13.x 默认 artifact 为 Vulkan，因此显式使用 `-opengl` 后缀保持 OpenGL ES 路径），并将 Kotlin 插件/Compose 插件升至 2.2.10 以满足 Kotlin metadata 2.2 / stdlib 2.2.10。
- **真机复核**：13.1.0 下灰阶 probe 不再随 source/pan 累积（0→0）；同地点 N=1 `36,33,58`（diff 18）、N=10 `134,151,64`（diff 240）、N=100/1000 `189,121,50`（diff 251），递进 222/99/0；浅色 N=100 中心 `226,152,83`（diff 257）；空间 9/9 点可见。

---

## 4. 阶段二遗留落实

| 阶段二遗留 | 阶段三落实结果 |
| --- | --- |
| 软件 GPU 模拟器不兼容写入测试环境说明 | 已写入 `reports/stage3/test-environment.md`：`-gpu off/swangle` 首帧 SIGSEGV，Spike/热力回归必须 `-gpu host` 或真机；不得把 host GPU 结果标为真机通过 |
| 50k GeoJSON +220MB RSS 作为性能风险 | 已登记 R4；不截断；阶段五独立进程/真机复测聚合后内存 |
| >20k 必须空间聚合、禁止截断 | `effAggM ×2` 迭代合并；单元 25k → 4,137 特征，设备 50k → 8,297 特征；无截断 |
| 避免多份完整点集/JSON 副本 | `PhotoHeatScene` 紧凑数组；场景仅 1 份；视口 JSON LRU(8)；不复制 `allPoints` |
| 热力密度饱和、不只单点权重 | 同地点 N=1/10/100/1000 与 3×3 空间分布，深/浅色双主题实测（真机 + 模拟器），见 5.3 |
| 连续缩放不只离散 zoom | 离散 zoom 4.9/5.0/7.9/8.0/10.9/11.0/13.5 + zoom 11→13 动画 4 帧，真机 + 模拟器均实测 |
| 聚合档位切换质心/权重/热斑连续性 | 单元验证总权重/质心守恒；设备缩放/动画截图无空白；观察项 R5 |
| 首个 SymbolLayer 动态查找 + fallback | 已实现并经真实样式、无 SymbolLayer、空锚点三种情况实测（真机 + 模拟器） |

---

## 5. 测试结果

测试环境分三类，结果严格区分：
- **单元测试**：Mac JVM（Gradle `testDebugUnitTest`）。
- **host GPU 模拟器**：`emulator-5554`，Pixel_6_API_35（Android 15/API35，arm64，1080×2400），`-gpu host`；**仅代表模拟器，不代表真机**。
- **真机 PJE110**：序列号 `6fd0c3a3`，Android 17/API37，qcom/Adreno 740，1264×2780；隔离 debug 包 `com.timelinevoyager.app.heats3dev`（测试包 `.heats3dev.test`），真实备份 `/Users/caohan/Downloads/TimelineVoyager-backup-20261229-1436.json`（12,375,169 bytes，59,706 点，2,451 照片）；未触碰发布版 `com.timelinevoyager.app`。

### 5.1 单元测试

命令：

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
export ANDROID_HOME=/Users/caohan/Library/Android/sdk
./gradlew :app:testDebugUnitTest
```

结果：**BUILD SUCCESSFUL；49 项测试，0 失败，0 错误，0 跳过**（5 个测试类）。

| 测试套件 | 数量 | 结果 | 覆盖 |
| --- | --- | --- | --- |
| `DataSafetySuite` | 25 | PASS | 工程既有数据安全测试 |
| `PhotoHeatSuite` | 12 | PASS | 单张；同地点 10/100/1000 原始数与软上限分离；8/20/150/800m 聚合边界；链式邻近不误合并；输入顺序随机化；高纬/跨日期线；无效坐标/缺失时间/年份；>20k（25k）聚合不截断且权重守恒；原始视口统计；档位切换质心/总权重；删除/缓存失效语义；档位显示增益只缩放归一化权重（本轮新增） |
| `HeatCommonSuite` | 8 | PASS | 档位边界；haversine 高纬/跨日期线；经度范围/量化/跨日期线；缓存键不含主题；带权 GeoJSON；确定性合并权重守恒 |
| `AdminBoundarySuite` | 3 | PASS | 工程既有行政区边界 |
| `ExplorationSuite` | 1 | PASS | 工程既有探索统计 |

### 5.2 MapLibre 集成测试（设备渲染）

| 方法 | 真机 PJE110（13.1.0，最终轮） | host GPU 模拟器（13.1.0，最终轮） | 要点 |
| --- | --- | --- | --- |
| `placementUsesFirstSymbolAndFallbackWhenNoSymbolLayer` | **PASS**（1.401s） | **PASS** | 真实样式 `below-first-symbol idx=100 firstSymbolIdx=101 layers=127`；无 Symbol `below-fallback-anchor`；空锚点 `top-fallback` |
| `saturationSameLocationCountsAndSpatialDistributionDarkBright` | **PASS**（20.669s） | **PASS** | zoom 13.5 同地点 N=1/10/100/1000 与 9 空间点、深/浅色；增益 `STREET=1.0` 后结果与阶段三首版一致 |
| `lowZoomRealBackupHasColorLayering`（本轮新增） | **PASS**（38.644s） | **PASS** | 真实备份国家级 z3.2/z4.5、省级 z6.8 颜色桶与红色占比；WORLD 3.2→4.8、REGION 5.2→7.8 连续缩放动画中途帧；浅色 z4.5/z6.8 |
| `lowZoomSameLocationCountLadderAvoidsPrematureSaturation`（本轮新增） | **PASS**（9.045s） | **PASS** | WORLD/REGION 下 1/10/100/1000 张同地点照片：原始数、特征数、质心、簇权重、实际渲染色阶；100/1000 软上限封顶相同显示权重 |
| `continuousZoomAndBandBoundaryScreenshots` | **PASS**（29.861s） | **PASS** | zoom 4.9/5.0/7.9/8.0/10.9/11.0/13.5 与 zoom 11→13 动画帧 |
| `performanceAggregated5k20k50k` | **PASS**（14.950s） | **PASS** | 5k/20k/50k 聚合与 RSS/GeoJSON/heatPx（最新数据见 §5.5） |

- **host GPU 模拟器**：`PhotoHeatRenderDeviceTest` 完整类一次运行 **6 项 PASS，108.77s，OK (6 tests)**；`Stage3UiModeAndCacheDeviceTest` **PASS，30.701s**（从 `points=0`、初始 `mapBright=true` 起步，覆盖亮→暗快速连续切换）。
- **真机 PJE110**：6 项分项运行全部 **PASS**（总耗时约 114.6s；分项执行便于每次运行前检查 `mWakefulness=Awake`，本轮未在锁屏状态执行任何操作）；`Stage3UiModeAndCacheDeviceTest` **PASS，37.491s**（初始 `points=59706`、`mapBright=false`，真实备份）。
- **真机连接通道说明**：本轮 `adb devices` 中未出现无线端点 `adb-6fd0c3a3-w1t0pi._adb-tls-connect._tcp`，实际通过同一设备序列号 `6fd0c3a3` 的 USB 调试通道执行；所有命令均显式 `-s 6fd0c3a3`，只安装/运行 `com.timelinevoyager.app.heats3dev` 与 `.heats3dev.test`，发布版 `com.timelinevoyager.app` 的 `lastUpdateTime` 保持 `2026-12-29 20:39:00` 未变。若验收严格要求“无线 ADB 通道”，本轮无线通道运行标记 **NOT RUN**（功能结果来自同一 PJE110 隔离包实际运行）。
- 完整指标：真机 `reports/stage3/phone/stage3_render_metrics.txt`、`stage3_ui_metrics.txt`（包含历史 11.13.5 失败对照、阶段三首版与最终轮记录；最终轮位于文件末尾）；模拟器 `reports/stage3/stage3_render_metrics.txt`、`stage3_ui_metrics.txt`。

### 5.3 照片数量热力饱和与空间分布

**真机 PJE110（13.1.0，zoom 13.5，屏幕中心 `(633,1420)`）：**

| 同地点 N | 中心 RGB | 相对底图 diff | 说明 |
| --- | --- | --- | --- |
| 底图 | `31,31,47` | — | 深色 |
| 1 | `36,33,58` | 18 | 淡紫弱热斑 |
| 10 | `134,151,64` | 240 | 黄绿 |
| 100 | `189,121,50` | 251 | 橙色 |
| 1000 | `189,121,50` | 251 | 同 N=100（软上限封顶），原始数仍为 1000 |

- 递进：真机 `diff(1→10)=222`、`diff(10→100)=99`、`diff(100→1000)=0`。
- 空间分布：9/9 网格点可见（`features=9 raw=14`），中心聚集点 `35,103,144`（diff 173），其余点 diff 18，无整体过饱和。
- 浅色：真机 `base=243,240,235`、N=100 中心 `226,152,83`（diff 257）。
- 说明：真机首次升级后浅色段曾因样式切换后首帧时序出现一次测量失败（`center 248,244,240 diff 14`，截图为旧/偏移地图内容）；在测试中增加浅色切换后等待（sleep1200、moveTo settle2200、setGeoJson 后 sleep2200）后复测通过（diff 257）；该 flake 与重跑结果均透明记录于 `reports/stage3/phone/stage3_render_metrics.txt`。
- 模拟器（13.1.0）：深色底图 `28,28,40`；N=1 `33,30,52`（diff 19）、N=10 `136,151,62`（diff 253）、N=100/1000 `188,119,48`（diff 259）；空间 9/9 中心 `34,102,141`（diff 181）；浅色 N=100 `228,149,80`（diff 248）。
- 截图：模拟器 `screenshots/sat_*.png`；真机 `screenshots/phone/sat_*.png`（不展示 probe10 诊断图）。

### 5.4 连续缩放与档位边界

**模拟器（13.1.0）**（合成测试点 raw=89，成都区域）：

| zoom | 档位 | 有效 D_agg | 簇总数/emitted | heatPx |
| --- | --- | --- | --- | --- |
| 4.9 | WORLD | 800 m | 1/1 | 785 |
| 5.0 | REGION | 150 m | 3/3 | 1,786 |
| 7.9 | REGION | 150 m | 3/3 | 6,274 |
| 8.0 | CITY | 20 m | 25/25 | 6,281 |
| 10.9 | CITY | 20 m | 25/25 | 6,227 |
| 11.0 | STREET | 8 m | 25/25 | 8,298 |
| 13.5 | STREET | 8 m | 25/25 | 10,286 |

动画 zoom 11→13：frame1 120ms zoom11.437 heatPx8176；frame2 378ms 12.242/8024；frame3 623ms 12.734/8843；frame4 900ms 12.969/9683；final zoom13.000/9535。

**真机 PJE110（13.1.0）**：

| zoom | 档位 | D_agg | clusters/features | heatPx |
| --- | --- | --- | --- | --- |
| 4.9 | WORLD | 800 m | 1/1 | 611 |
| 5.0 | REGION | 150 m | 3/3 | 2,295 |
| 7.9 | REGION | 150 m | 3/3 | 7,498 |
| 8.0 | CITY | 20 m | 25/25 | 7,575 |
| 10.9 | CITY | 20 m | 25/25 | 5,420 |
| 11.0 | STREET | 8 m | 25/25 | 5,315 |
| 13.5 | STREET | 8 m | 25/25 | 3,650 |

真机动画 zoom 11→13：frame1 120ms 11.570/4416；frame2 321ms 12.263/3225；frame3 560ms 12.709/2698；frame4 901ms 12.985/3091；final zoom13.000/2881。

- 所有离散缩放与动画中间帧均渲染出热力像素，无空白帧；质心/总权重守恒由单元测试验证。
- 观察项 R5：真机 10.9→11.0 因聚合距离变细，热斑细节变化（heatPx 5,420→5,315）属 V2 档位参数预期细节变化；阶段五可评估过渡平滑。
- 截图：模拟器 `screenshots/cont_*.png`；真机 `screenshots/phone/cont_*.png`。

### 5.5 5k / 20k / 50k 聚合性能与内存

测试方式：设备测试进程内依次生成 5,000 / 20,000 / 50,000 个网格合成照片点，执行 `PhotoHeatScene.build`、街区分档聚类、视口渲染、GeoJSON 生成与 `setGeoJson`。RSS 为进程总体（`/proc/self/statm`），三行 delta 不直接相加。

**真机 PJE110（13.1.0，Adreno 740，本轮最终数据）：**

| 原始 N | 聚合特征 | 有效 D_agg | listMs | sceneMs | renderMs | GeoJSON bytes | setMs | Java heap | beforeSet RSS | afterSet RSS | 本次 ΔRSS（vs rss0） |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 5,000 | 5,000 | 8 m | 51 | 92 | 104 | 570,041 | 15 | 23,394,816 | 307,956 KB | 356,356 KB | +61,684 KB |
| 20,000 | 20,000 | 8 m | 41 | 229 | 192 | 2,280,041 | 10 | 8,548,272 | 396,828 KB | 520,760 KB | +164,396 KB |
| 50,000 | **8,297** | **16 m** | 71 | 424 | 573 | 945,899 | 13 | 49,971,120 | 558,264 KB | 490,352 KB | -30,436 KB（GC 回收后） |

- 本轮真机 20k 行 `beforeSet→afterSet` 为 **+123,932 KB（约 +121.0MB）**，高于阶段三首版的 +88.8MB（与进程历史/GC 时机有关）；50k 仍满足“>20k 必须空间聚合、禁止截断”：聚合后 8,297 特征（≤20,000），GeoJSON 945,899 bytes。50k 行 RSS 下降是因为测试进程 GC；20k 附近仍存在约百 MB 级 RSS 增长，**内存风险 R4 保持开启**，不得据此认为问题已关闭。
- 阶段二 50k raw GeoJSON 约 +220MB RSS 作为风险保留；本阶段聚合后 50k JSON 0.95MB。阶段五必须在独立进程/真机对聚合后内存复测（避免同进程前序测试历史影响）。

**host GPU 模拟器（13.1.0，本轮最终数据）：**

| 原始 N | 聚合特征 | 有效 D_agg | listMs | sceneMs | renderMs | GeoJSON bytes | setMs | beforeSet RSS | afterSet RSS | 本次 ΔRSS |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 5,000 | 5,000 | 8 m | 7 | 61 | 30 | 570,041 | 1 | 293,032 KB | 326,516 KB | +33,484 KB |
| 20,000 | 20,000 | 8 m | 23 | 151 | 90 | 2,280,041 | 3 | 335,592 KB | 422,664 KB | +87,072 KB |
| 50,000 | **8,297** | **16 m** | 18 | 330 | 246 | 945,899 | 1 | 435,492 KB | 430,788 KB | -4,704 KB（GC 后） |

- 截图：`screenshots/perf_*.png`（模拟器）、`screenshots/phone/perf_*.png`（真机）。

### 5.6 真实备份 UI/状态集成测试

数据：`/Users/caohan/Downloads/TimelineVoyager-backup-20261229-1436.json`（12,375,169 bytes，59,706 点，2,451 张照片，57,052 track）。
- 模拟器：推送到 `/sdcard/Android/data/com.timelinevoyager.app.heats3dev/files/tv_backup.json`。
- 真机：同一备份已推送至真机隔离包外部目录，未触碰发布版数据。

结果：
- **host GPU 模拟器**：**PASS**（最终轮 30.701s，OK 1 test），且从空数据 `points=0`、初始持久化亮色 `mapBright=true` 起步，覆盖快速亮→暗切换回归。
- **真机 PJE110**：**PASS**（最终轮 37.491s，OK 1 test；首版阶段三为 34.176s），最终运行指标见下；测试开始时数据已为 59,706 点、初始 `mapBright=false`。真机“空数据起步”第二次复跑因无线 ADB 连接在 Mac 休眠后断开而 **NOT RUN**；同样的空数据 + 初始亮色路径由 host GPU 模拟器测试实际通过，不得标为真机通过。

最终通过指标（真机 PJE110 13.1.0，摘录自终端实际运行）：

| 检查项 | 实测结果 |
| --- | --- |
| 启动默认 | `heatMode=OFF`，`heatLastMode=PHOTO`（记住上次），启动不自动开启 |
| 恢复真实备份 | `points=59706`，`years=[2026,2025,2024,2023,2022,2021,2020]` |
| 照片 ALL 模式 | `raw=2451`（原始有效数完整）、`features=475`（WORLD 800m 聚合）、`earliest=1596288931000`、`latest=1797246306000`、`jsonLen=54101`、`placement=below-first-symbol` |
| 照片/H3 互斥 | PHOTO：`photoSourceShown=true`、`h3SourceShown=false`；切 H3：`h3SourceShown=true`、`photoSourceShown=false`、`photoJsonLen=42`；H3 原有功能正常 |
| GPS 未接入 | 选择 `HeatMode.GPS` 后保持 PHOTO，无效果 |
| 定位照片密集点 | `focus(29.5397,106.5091,12.2)` → STREET 8m：`raw=330`、`features=175`、`jsonLen=19991`、`key=PHOTO|year=ALL|band=street|v=2|vp=29.4200,29.6200,106.4600,106.5600` |
| 主题切换（深→浅） | 前后 `scene=3`、`compute=5`、`key`、`jsonLen=19991`、`raw=330`、`features=175` 一致，`sourceShown=true`；不重算密度 |
| 年份筛选 2024 | `raw=589`、`features=64`、`aggM=800`；`sceneBuilds 3→4`、`computes 5→7`，日期均为 2024 |
| `reloadFromDisk` 数据版本变化 | `dataVersion` 变化使缓存失效：`sceneBuilds 5→6`、`computes 9→10`、`v=3`、重建后 `raw=2451` |
| 清除数据 | `points=0`、`heatMode=OFF`、`photoSceneReady=false`、`raw=0`、`features=0`、照片/H3 source 均隐藏、`lastMode=PHOTO` |
| Activity 重启 | `heatMode=OFF`、`heatLastMode=PHOTO`、`photoVisible=false` |
| 截图 | 真机 `screenshots/phone/ui_photo_dark.png`、`ui_photo_bright.png`；模拟器 `screenshots/ui_photo_dark.png`、`ui_photo_bright.png` |

模拟器最终通过指标（13.1.0，30.701s，空数据起步 + 快速亮→暗）：
- `initial heatMode=OFF heatLastMode=PHOTO mapBright=true points=0`
- PHOTO ALL `raw=2451 features=475 aggM=800 jsonLen=54101 sceneBuilds=1 computes=1 placement=below-first-symbol`
- THEME 前后 `scene=2 compute=3 raw=327 features=175 jsonLen=19991 sourceShown=true`
- YEAR 2024 `raw=589 features=64`；RELOAD `v=3 raw=2451`；CLEAR 与 RELAUNCH 同真机；完整见 `reports/stage3/stage3_ui_metrics.txt`。

**故障排查记录（透明保留）：**
1. 首版 13.1.0 升级后，真机 UI 测试曾在一个前置条件为“上次测试留下亮色样式、初始 `mapBright=true`，测试立即切 dark”时 40s 超时（`restored points=59706` 后 PHOTO wait timeout）。定位为两个问题叠加：
   - MapLibre 13.1.0 样式加载异步回调在快速连续 `setStyle(bright)`→`setStyle(dark)` 时可乱序到达，旧回调覆盖新 `style` 状态，导致热力门控/图层绑定到旧样式。已在 `MapController.loadStyle` 增加 `styleLoadGeneration` 递增代数，只接受最新回调；并在 UI 测试中加入“亮→暗快速连续切换”回归步骤。
   - 测试自身两处假设不稳定：(a) 从空数据恢复备份时首次取景按产品逻辑聚焦中国范围，默认视口只覆盖 2,402 张照片（并非原始总数 2,451），测试却要求 2,451；修复为恢复后显式把相机拟合到全部点位再断言；(b) 恢复流程自身 `animateCamera(700ms)` 尚未结束时立即再次 `fitPoints` 会与后续 `focus` 产生相机动画竞态，导致 focus 不生效；测试等待恢复动画结束后再拟合。两处仅修改测试，不改产品取景/相机逻辑。
2. 真机升级 13.1.0 后首次浅色 saturation 测量出现一次偏移/失败，加等待后重跑通过，见 5.3；记录为测试首帧时序 flake，未将其计入通过结果。
3. 真机在 13.1.0 前所有 N 均饱和为最大红的问题已定位为 MapLibre 11.13.5 上游 drawable 累积缺陷并修复，见 3.6。

### 5.7 低缩放（国家级/省级）颜色分层修复结果

**根因确认**：国家级/省级下低档位聚合簇数量仍多，MapLibre 在固定屏幕半径内核叠加密度，密集区几十个簇重量叠加超过红色阈值 → 整片红盘（详见 §3.2 校准 3）。修复采用按档位固定显示权重增益，不改原始数据/聚合/权重/结构。

**真实备份（2,451 张照片）颜色分布（修复前 vs 修复后，host GPU 模拟器；`base` 同机位对照，采样步长 2px）**：

| 视图 | 修复前 heatPx / 红色占比 / 颜色桶 | 修复后（WORLD 0.25 / REGION 0.7） heatPx / 红色占比 / 颜色桶 |
| --- | --- | --- |
| 国家 z3.2 `lowzoom_nat_z3.2` | 77,593 / 34.5% / 6 桶（蓝41,646 红26,758 绿4,605 橙2,399 黄1,450 紫735） | **46,033 / 19.0% / 6 桶**（蓝30,850 红8,730 绿3,407 橙1,699 黄1,115 紫232） |
| 国家 z4.5 `lowzoom_nat_z4.5` | 59,161 / 29.3% / 6 桶 | **29,959 / 20.9% / 6 桶** |
| 省 z6.8 `lowzoom_prov_z6.8` | 9,042 / 29.3% / 6 桶 | **7,641 / 20.9% / 6 桶**（蓝4,210 红1,594 绿684 橙642 紫265 黄246） |

**真机 PJE110（隔离 debug 包，最终轮）真实备份颜色分布**：

| 视图 | heatPx | 红色占比 | 颜色桶 |
| --- | --- | --- | --- |
| 国家 z3.2（深色） | 61,067 | **18.9%** | 6 桶：蓝41,137 红11,523 绿4,373 橙2,242 黄1,465 紫327 |
| 国家 z4.5（深色） | 40,104 | **20.5%** | 6 桶：蓝27,043 红8,224 绿2,159 橙1,113 紫932 黄633 |
| 省 z6.8（深色） | 11,306 | **25.1%** | 6 桶：蓝5,983 红2,839 绿929 橙869 紫352 黄334 |
| 浅色国家 z4.5 | 28,183 | 29.0% | 6 桶：蓝14,321 红8,163 绿2,038 紫1,807 橙1,261 黄593 |
| 浅色省 z6.8 | 9,721 | 31.3% | 6 桶：红3,039 蓝2,863 橙2,272 绿908 紫334 黄305 |

> 注：颜色占比统计基于“热力图相对同机位底图有差异的高饱和像素”，含底图蓝/橙要素时会有一定混入，主要用于回归约束“红色不再压倒全部色阶”；目视截图同时保留。

**同地点数量阶梯（WORLD z3.2 / REGION z6.8 各 4 个独立热点，1/10/100/1000 张；`maxHeatSample` 在中心 ±22px 取最大差异像素避免城市标签遮挡）**：
| 档位 | 1 张 | 10 张 | 100 张 | 1000 张 | 结论 |
| --- | --- | --- | --- | --- | --- |
| WORLD 3.2（模拟器 & 真机一致） | 灰/极弱（diff=4/5） | 蓝（diff=123） | 蓝（diff=139） | 蓝（diff=139） | 10/100/1000 均可见且**无红色**；100 与 1000 同权重同像素；原始数仍分别 100/1000 |
| REGION 6.8（模拟器 & 真机一致） | 灰（diff=17/16） | 蓝（diff=197） | 绿（diff=209/212） | 绿（diff=209/212） | 10 张与 100 张出现蓝色→绿色色阶；100/1000 软上限封顶同权，未进入红色饱和 |

- 该设备测试同时断言：各簇 `rawCount`、`weight=min(n,12)`、球面质心、`featureCount`、`res.stats.rawCount`；确认聚合不改原始照片数据。
- 单张照片在 `WORLD` 3.2 仅极弱可见（diff 4/5），在 `REGION` 6.8 也为弱可见（diff 16/17）；这是低缩放档位增益的已知取舍（避免单簇在低缩放占满色阶），阶段五可结合观感再评估。

**连续缩放（真实备份，相机动画中途逐帧；屏幕高饱和像素统计）**：
- WORLD 3.2→4.8（4 帧，zoom 约 3.6–4.8）：模拟器/真机每帧 `heatPx` 约 6k–11k，`distinct=5`，红色占比 22.4%–24.7%，无空白/闪烁帧；对应截图 `lowzoom_anim_3.2_4.8_f1..f4.png`。
- REGION 5.2→7.8（4 帧，zoom 约 5.9–7.8）：每帧 `heatPx` 递减约 11k→0.5k，`distinct=4–5`，红色占比 21.1%–38.7%，始终保有蓝/绿/黄/橙层次；对应截图 `lowzoom_anim_5.2_7.8_f1..f4.png`。
- 既有合成点连续缩放与档位边界（4.9/5.0/7.9/8.0/10.9/11.0/13.5 与 11→13 动画）仍 PASS，见 §5.4。

**深浅主题与截图**：
- 深色：`lowzoom_nat_z3.2.png`、`lowzoom_nat_z4.5.png`、`lowzoom_prov_z6.8.png`
- 浅色：`lowzoom_bright_nat_z4.5.png`、`lowzoom_bright_prov_z6.8.png`
- 热点阶梯：`lowzoom_ladder_world_z3.2.png`、`lowzoom_ladder_region_z6.8.png`
- 连续缩放：`lowzoom_anim_3.2_4.8_f1..f4.png`、`lowzoom_anim_5.2_7.8_f1..f4.png`
- 以上模拟器位于 `reports/stage3/screenshots/`，真机位于 `reports/stage3/screenshots/phone/`；各视图 `*_base.png` 为同机位无热力底图对照。
- UI 状态/缓存/H3 互斥测试（`Stage3UiModeAndCacheDeviceTest`）双端最终轮 PASS：主题切换不重算密度、年份/数据版本失效、清空恢复、H3 切换后照片 source 隐藏、重启 OFF；未改 H3 代码。

---

## 6. 未完成与 NOT RUN 项目

| 项目 | 状态 | 说明 |
| --- | --- | --- |
| 真机 PJE110 渲染 6 项（含低缩放 2 项，分项运行） | **PASS** | 13.1.0 最终轮 6/6 PASS（约 114.6s）；host GPU 模拟器 6 项一次运行 PASS 108.77s |
| 真机 PJE110 真实备份 UI 测试 | **PASS** | 37.491s；初始 59,706 点、`mapBright=false`；H3 互斥/主题/年份/清空/重启通过 |
| 真机 PJE110 “空数据起步 + 初始亮色” UI 复跑 | **NOT RUN** | 真机仅跑“已有 59,706 点、初始深色”；同路径由 host GPU 模拟器 PASS（30.701s），不得标真机通过 |
| 真机无线 ADB 通道运行（本轮） | **NOT RUN** | 本轮无线端点未出现在 `adb devices`；实际通过同一设备序列号 `6fd0c3a3` 的 USB 调试通道运行隔离包，锁屏检查均为 Awake 且未操作锁屏，发布版未触碰 |
| 最新真机 UI/渲染截图与指标文件回收 | **已回收（最终轮）** | `reports/stage3/phone/stage3_render_metrics.txt`、`stage3_ui_metrics.txt`、`screenshots/phone/` 已补充最终轮与 `lowzoom_*` 截图（含 47 张 PNG） |
| 真机发布版 `com.timelinevoyager.app` 回归 | **NOT RUN（按规则禁止触碰）** | 仅使用隔离 debug 包 `.heats3dev` |
| host GPU 模拟器长时间重复稳定性 | 风险未关闭 | 开发期间曾出现间歇性 RenderThread SIGSEGV；本轮最终测试全部通过，未量化崩溃率 |
| 其他厂商 GPU / 其他 Android 版本 | **NOT RUN** | 仅 PJE110（Adreno 740/API37）与 Pixel_6_API_35 AVD（host GPU） |
| GPS 活动热力图与统计面板 | 未实现（阶段四） | 阶段三仅登记 `accuracy=0.0` 遗留，未提前实现 GPS 算法/入口 |
| 50k 真实照片数据性能/内存 | **NOT RUN** | 真实备份 2,451 张照片；5k/20k/50k 为合成网格；阶段五独立进程复测 |
| 50k 以上（如 100k） | **NOT RUN** | 未要求；即使 >20k 也继续空间聚合不截断 |
| 其他屏幕密度/真机 DENSITY_SCALE 复核 | **部分验证** | 真机 1264×2780 与模拟器 1080×2400 均呈现层次递进、未提前全红；仍列入阶段五复核 |
| 连续缩放录屏/长时拖动稳定性 | **NOT RUN** | 已测离散 zoom + zoom 11→13 动画帧；未录屏/长时压力 |
| 档位切换视觉平滑（10.9→11.0 细节跳变） | 未调整 | 按 V2 档位策略验证连续性/守恒；阶段五评估平滑 |

---

## 7. 风险清单

| ID | 风险 | 影响 | 当前状态/缓解 | 责任阶段 |
| --- | --- | --- | --- | --- |
| R1 | MapLibre 11.13.5 HeatmapLayer 重复累加热力 drawable（上游 #3812/#4069 关联） | 真机密度累积、所有 N 饱和最大红；与上游崩溃相关 | 已升级 `android-sdk-opengl:13.1.0`（含 updateTile 修复/#4217）；真机 probe 不再累积，saturation PASS | 已关闭（版本固定需策略确认） |
| R2 | 软件 GPU 模拟器（`-gpu off/swangle`）首帧 SIGSEGV | 测试无效/误判 | 强制 `-gpu host` 或真机；写入 `test-environment.md` | 已落实 |
| R3 | MapLibre 13.1.0 偏离阶段二基线 11.13.5，且 13.x 默认 Vulkan、最新已至 13.9.0 | 后续升级/行为差异 | 显式使用 OpenGL ES 变体；13.1.0 为最早含修复版本；是否跟随更新版本需用户/阶段五权衡 | 阶段五 |
| R4 | 50k/20k 内存压力（阶段二 raw 50k 约 +220MB RSS；本轮真机 20k JSON 2.28MB、beforeSet→afterSet +121.0MB；模拟器 20k +85.0MB） | 高内存/卡顿 | >20k 必须空间聚合不截断；紧凑数组+LRU8；阶段五独立进程/真机聚合后复测；不得通过截断数据解决 | 阶段五 |
| R5 | 档位边界 10.9→11.0 热斑细节跳变 | 缩放瞬间细节变化，非空白/丢数据 | 单元验证质心/总权重守恒；真机/模拟器截图无空白；阶段五评估过渡 | 阶段五 |
| R6 | 真机/模拟器颜色饱和与 `DENSITY_SCALE=0.44` / 档位显示增益校准 | 不同屏幕/GPU 观感差异；单张照片在国家级仅极弱可见 | 已加 `WORLD 0.25/REGION 0.7/CITY 0.8/STREET 1.0` 固定增益，真实备份国家 z3.2 红色占比 34.5%→19.0%（模拟器）/18.9%（PJE110），6 色阶保留，典型 10/100/1000 不再全红；浅色通过；阶段五继续复核观感与屏幕密度差异 | 阶段五 |
| R7 | 视口量化桶内统计复用旧值 | 统计面板显示旧视口数量/日期 | 已修复：按当前精确视口重算原始统计；UI 测试通过 raw=2451 | 已关闭（保留回归） |
| R8 | 主题快速切换时 `setStyle` 异步回调乱序 | 热力层/源绑定旧样式，门控不生效 | 已修复：`styleLoadGeneration` 只接受最新回调；UI 测试含亮→暗快速切换回归并在真机/模拟器 PASS | 已关闭（保留回归） |
| R9 | 测试相机动画重叠 / 首帧样式切换时序 flake | 测试误判/偶发超时 | 测试等待恢复动画后拟合、focus 前稳定等待、浅色等待；真机/模拟器最终 PASS；记录 flake 透明 | 已缓解（测试稳定性） |
| R10 | 真机空数据起步+初始亮色 UI 用例未复跑；本轮真机经 USB 通道而非无线通道运行 | 验收证据完整性 | 本报告明确标 NOT RUN / 通道说明；真机最新渲染/UI 指标与 `lowzoom_*` 截图已回收；不得将模拟器结果标真机通过 | 阶段五/交付前 |
| R11 | GPS `accuracy=0.0` 占 94.8%；若误用 V2 `accuracy<=0` 剔除 | 阶段四丢失绝大部分真实轨迹 | 已登记 `gps-stage4-legacy.md`；阶段四重定义未知精度/质量权重/诊断 | 阶段四进入条件 |
| R12 | host GPU 模拟器间歇性 RenderThread SIGSEGV（历史） | 稳定性未量化 | 保持 `heatmapIntensity=1.0f`；最终轮全通过；阶段五多轮压力回归 | 阶段五 |
| R13 | 低缩放档位增益为固定标定值（0.25/0.7），真实数据分布变化/高密度城市圈可能仍需细调；单张照片国家级极弱可见 | 低缩放观感/单点可见性 | 已用真实备份与 1/10/100/1000 阶梯双端验证；不引入视口相关自适应/额外设置项；阶段五结合更多真实数据评估 | 阶段五 |

---

## 8. 阶段四进入条件

1. **GPS 遗留规则确认**：`accuracy=0.0` 与 `accuracy=null/缺失` 识别为未知精度；保留满足其他有效条件的记录；区分已知/未知精度；不将未知精度描述为高精度；确认未知精度质量权重、已知精度分段与阈值、异常时间/跳点/最长间隔边界。
2. **重定义质量权重与诊断统计**：公式、参数依据、边界与测试矩阵覆盖真实备份 57,052 条 track / 54,085 条 `accuracy=0.0`。
3. **真实备份测试**：未知精度参与、已知低质量过滤、无时间/异常时间剔除、移动/停留统计分离、与 H3/照片互斥、缓存键与数据版本失效。
4. **沿用 V2 算法约束**：移动贡献按连续有效轨迹段时间/空间插值，限制长间隔/跳点/低质量，禁止跨 segment 插值，采样频率不无限增权；停留贡献 80m/10min 初始可配置、精度与连续序列识别、避免漂移环、空间聚合、真实停留时长、取消 240min 硬截断、饱和函数；移动/停留时间归属不重复；>20k 空间聚合不截断；四档缩放连续半径与稳定密度映射；缓存键包含源/时间/缩放/版本/视口且主题不参与；阶段三统计修复同样适用于 GPS。
5. **验收环境**：明确阶段四是否要求真机 PJE110 实际运行并标注通过；在此之前不得将 host GPU 模拟器结果标为真机通过。
6. **范围控制**：独立分支开发，不破坏 H3 与照片热力图；本项目不经过 Trae，不生成 Trae 交接提示词。

---

## 9. 复现命令与产物

```bash
# 单元测试
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
export ANDROID_HOME=/Users/caohan/Library/Android/sdk
cd /Users/caohan/Documents/TimelineVoyager-worktrees/dual-source-heatmap
./gradlew :app:testDebugUnitTest

# 隔离调试包构建（测试期间临时将 app/build.gradle 的 applicationIdSuffix 改为 ".heats3dev"，构建后恢复为 ""）
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest

# host GPU 模拟器（显式 -s emulator-5554；不得标真机通过）
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb -s emulator-5554 install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5554 shell am instrument -w -r \
  -e class com.timelinevoyager.app.PhotoHeatRenderDeviceTest \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner
adb -s emulator-5554 shell am instrument -w -r \
  -e class com.timelinevoyager.app.ui.Stage3UiModeAndCacheDeviceTest \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner

# 真机 PJE110（必须显式指定设备序列号；有无线端点时用无线序列号；本轮无线端点未出现，实际使用 USB 序列号 6fd0c3a3）
# 每次操作前检查 dumpsys power，锁屏不得操作
SER=6fd0c3a3   # 无线可用时改为 adb-6fd0c3a3-w1t0pi._adb-tls-connect._tcp
adb -s "$SER" shell 'dumpsys power | grep mWakefulness='
adb -s "$SER" install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb -s "$SER" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$SER" shell am instrument -w -r \
  -e class com.timelinevoyager.app.PhotoHeatRenderDeviceTest \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SER" shell am instrument -w -r \
  -e class com.timelinevoyager.app.ui.Stage3UiModeAndCacheDeviceTest \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner
```

- 截图目录：`reports/stage3/screenshots/`（模拟器 13.1.0）、`reports/stage3/screenshots/phone/`（真机 13.1.0；probe10 诊断图不展示）
  - 主题：`ui_photo_dark.png`、`ui_photo_bright.png`
  - 饱和：`sat_dark_base.png`、`sat_dark_n1.png`、`sat_dark_n10.png`、`sat_dark_n100.png`、`sat_dark_n1000.png`、`sat_spatial_dark.png`、`sat_bright_base.png`、`sat_bright_n100.png`
  - 连续缩放：`cont_z4.9.png`、`cont_z5.0.png`、`cont_z7.9.png`、`cont_z8.0.png`、`cont_z10.9.png`、`cont_z11.0.png`、`cont_z13.5.png`、`cont_anim_frame1.png`–`frame4.png`、`cont_anim_final.png`
  - 性能：`perf_5k.png`、`perf_20k.png`、`perf_50k.png`
  - 低缩放修复（模拟器 `screenshots/` 与真机 `screenshots/phone/` 均有）：`lowzoom_nat_z3.2.png`、`lowzoom_nat_z4.5.png`、`lowzoom_prov_z6.8.png`、`lowzoom_bright_nat_z4.5.png`、`lowzoom_bright_prov_z6.8.png`、`lowzoom_ladder_world_z3.2.png`、`lowzoom_ladder_region_z6.8.png`、`lowzoom_anim_3.2_4.8_f1..f4.png`、`lowzoom_anim_5.2_7.8_f1..f4.png`（对应 `*_base.png` 为无热力底图对照）
- 指标：模拟器 `reports/stage3/stage3_render_metrics.txt`、`stage3_ui_metrics.txt`；真机 `reports/stage3/phone/`
- 环境说明：`reports/stage3/test-environment.md`
- 阶段四遗留：`reports/stage3/gps-stage4-legacy.md`