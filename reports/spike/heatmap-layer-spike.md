# MapLibre HeatmapLayer 最小 Spike 报告（阶段二）

- 日期：2026-12-30
- 分支 / 基线：`feat/dual-source-heatmap` / `46a85f7`
- 测试设备：AVD `Pixel_6_API_35`（Android 15 / API 35，arm64-v8a，1080×2400，density 2.625）
- ADB 序列号：`emulator-5554`（未对真机 PJE110 执行任何安装或测试）
- MapLibre：`org.maplibre.gl:android-sdk:11.13.5`
- 渲染环境：模拟器以 `-gpu host` 启动（Apple M5，Metal / OpenGL ES 3.0）
- 结论：**阶段二 6 项验证全部通过**，可按 v2 方案进入阶段三（照片热力图）。前提是 spike/回归测试必须使用硬件加速（host GPU）模拟器或真机。

## 1. 测试入口与复现方式

新增文件（仅 debug / androidTest，不进入 release）：

- `app/src/debug/java/com/timelinevoyager/app/HeatSpikeActivity.kt`
- `app/src/debug/AndroidManifest.xml`
- `app/src/androidTest/java/com/timelinevoyager/app/HeatLayerSpikeTest.kt`

模拟器启动（host GPU）：

```bash
~/Library/Android/sdk/emulator/emulator -avd Pixel_6_API_35 -gpu host -no-snapshot-save -no-boot-anim -no-audio
```

运行 spike（固定 `ANDROID_SERIAL=emulator-5554`）：

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
export ANDROID_HOME=/Users/caohan/Library/Android/sdk
export ANDROID_SERIAL=emulator-5554
./gradlew :app:connectedDebugAndroidTest --offline \
  -Pandroid.testInstrumentationRunnerArguments.class=com.timelinevoyager.app.HeatLayerSpikeTest#spikeAll \
  -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true
```

基线 `46a85f7` 的 debug 包名为 `com.timelinevoyager.app`，测试包名为 `com.timelinevoyager.app.test`；`leaveApksInstalledAfterRun=true` 用于保留应用私有目录以便回收截图。测试内截图与 `metrics.txt` 写入应用 `filesDir/spike`，本报告的截图副本和原始指标位于 `reports/spike/screenshots/` 与 `reports/spike/metrics.txt`。

## 2. 验证结果

| 项 | 验证内容 | 结果 | 关键实测 |
|---|---|---|---|
| S1 | `PropertyFactory.heatmapWeight(Expression.get("w"))` | 通过 | 200 个同簇点：`w=1` 中心 RGB `[133,37,49]`；`w=0` 中心 `[38,36,40]`；两图差异 9,675 px（单次运行 12,091 px），证明 GeoJSON 属性 `w` 已被表达式读取并影响密度 |
| S2 | `heatmapRadius(interpolate(linear, zoom(), stops…))` | 通过 | 3.2/6/11/13.5 级热斑宽度：198 / 160 / 96 / 69 px，单调递减；3.2→13.5 缩至 34.8%，与 32dp→11dp 的参数方向一致（实测含 alpha 光晕，约为标称尺寸的 1.18 倍） |
| S3 | 图层创建顺序 | 通过 | `addLayerBelow(heat, firstSymbol.id)`：heat 层索引 100，首个 `SymbolLayer`（`road_oneway`）索引 101，总层数 127；截图中“桂溪街道”文字压在热斑之上，地名未被遮挡 |
| S4 | 浅色 / 深色主题切换 | 通过 | 从 dark 样式重载为 bright 后用缓存 GeoJSON 重新建层并回灌；暗色背景采样 `[46,41,35]`、亮色 `[242,206,161]`、亮色热斑中心 `[213,132,137]`，热力在两种主题下均可见 |
| S5 | 数据源更新与原生稳定性 | 通过 | 同一进程内 30 次 `GeoJsonSource.setGeoJson(数据 ↔ EMPTY)`（穿插移动相机）+ 10 次 dark↔bright 样式重载并重建图层：无崩溃、无 SIGSEGV；RSS 377,672 KB（起始）→ 396,124 KB（30 次更新后）→ 371,892 KB（10 次样式重载后）；循环结束后热斑仍正常渲染 |
| S6 | 5k / 20k / 50k 带权特征性能基线 | 通过 | 见下表；`setGeoJson` 调用本身仅 1–7 ms（异步），从提交到首帧可见约 194–206 ms；RSS 随特征数线性增长 |

S6 明细：

| 特征数 | JSON 生成（JVM） | `setGeoJson` 调用 | 首帧可见等待 | RSS 前 → 后（增量） |
|---|---|---|---|---|
| 5,000 | 69 ms | 1 ms | 194 ms | 373,720 → 411,072 KB（+37.4 MB） |
| 20,000 | 218 ms | 3 ms | 206 ms | 420,592 → 504,108 KB（+83.5 MB） |
| 50,000 | 476 ms | 7 ms | 198 ms | 511,872 → 731,348 KB（+219.5 MB） |

结束时进程 RSS 为 737,784 KB。注意：RSS 不是“泄漏”结论（含 GeoJSON 字符串、解析后瓦片索引与调试运行时），但它明确说明 **50k 级 GeoJSON 直接渲染的内存代价过高**，支持 v2 方案中“超过 2 万特征必须空间聚合、禁止截断数据”的硬约束；阶段五仍需在聚合后复测并确认旧 JSON 可被及时释放。

## 3. API 与实现结论

1. **权重表达式可用**：`heatmapWeight(Expression.get("w"))` 可用；GeoJSON Feature 的数字属性 `w` 能直接驱动权重，`w=0` 时该点不产生可见热力。
2. **zoom 半径插值可用**：`heatmapRadius(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(...)))` 在创建图层时完整生效，不需要运行期修改图层属性。
3. **颜色表达式可用**：`heatmapColor(Expression.interpolate(Expression.linear(), Expression.heatmapDensity(), stops…))`，配合 `Expression.rgba(r,g,b,a)`；`heatmapIntensity`、`heatmapOpacity` 正常。
4. **图层顺序**：在 `Style.Builder().fromJson(...)` 加载回调里，先 `addSource(GeoJsonSource)`，再 `addLayerBelow(heatLayer, firstSymbol.id)`；首个 `SymbolLayer` 用 `st.layers.firstOrNull { it is SymbolLayer }` 动态定位，不硬编码 `road_oneway`。热力层位于底图面要素之上、地名/道路标注之下。
5. **主题切换**：dark↔bright 使用整样式重载（与现有 `MapController.loadStyle()` 路径一致），在样式回调内用缓存 GeoJSON 重建 HeatmapLayer 和 GeoJsonSource；**不在运行期修改既有 HeatmapLayer 的 paint/visibility 属性**。
6. **数据更新**：只调用 `map.style?.getSourceAs<GeoJsonSource>(SRC)?.setGeoJson(json)`，不重建图层；这与既有 H3 热力层的稳定性做法一致。
7. **线程约束**：`Style.layers`、`map.style` 等 MapLibre 样式读取必须在主线程执行（测试进程直接读取会抛 `CalledFromWorkerThreadException`）；实际 App 代码都在主线程样式回调或主 Handler 中操作，满足该约束。
8. **权重饱和现象**：200 个同位置点、单点权重 0.05 时中心仍达到红色档（中心 RGB 与 `w=1` 相同，仅外围略收敛），说明 MapLibre 热力密度在累计值超过约 1 后即被颜色停止点截断。阶段三/四不能简单沿用“每点权重 1”或把颜色停止点设计得过于靠前，必须结合 v2 的全局归一化把典型热点映射到 0.6–0.95 区间，否则大面积区域都会撞色饱和。

## 4. 关键环境发现：软件渲染模拟器会原生崩溃

- 当前 AVD 的 `config.ini` 为 `hw.gpu.enabled=no`，默认以 `swangle/swiftshader` 软件渲染启动。
- 在该环境下，**只要 HeatmapLayer 进入首帧渲染，libmaplibre.so 的 RenderThread 即 SIGSEGV**（`SEGV_MAPERR`，PC 偏移约 `0x6f3414`，调用栈位于 `MapRenderer::render`）。最小复现：仅含 `background` + `heatmap` 两层的内联样式也会崩溃；同一环境下 `CircleLayer` 正常渲染（中心 `[59,130,246]`），且冷启动时偶发“未崩溃但热力不可见”。
- 改用 `-gpu host`（Metal）后同一 APK、同一测试代码全部通过，S5 连续 40 次更新/重载无崩溃。
- 结论：这是 **软件 GPU 模拟器 × MapLibre 11.13.5 HeatmapLayer** 的兼容性问题，不是本次业务代码缺陷。后续 spike、阶段三/四/五回归与 Trae 测试流水线必须使用 `-gpu host` 模拟器或硬件 GL 真机；若 CI 只有软件渲染模拟器，会导致误判为应用崩溃。真机 PJE110 本次未获授权安装，未做实机验证。

## 5. 风险清单与后续注意

1. **软件 GPU 环境崩溃**：已定位并绕过；需要写入 Trae 的测试环境说明（上述启动命令），避免在默认 AVD 上复现 SIGSEGV 后误判为代码问题。
2. **大特征集内存**：50k 特征约增加 220 MB RSS；阶段五必须落实 >20k 空间聚合、避免同时持有多个完整 points 副本、避免主题切换时复制点集。阶段三/四先按聚合后 <2 万特征的目标实现。
3. **权重标定**：S1 显示权重表达式有效，但也暴露累加饱和较快；阶段三/四需要按 v2 的稳定归一化公式先算每点权重/颜色停止点，并用真实备份数据校准，避免热点全部变红。
4. **缩放平滑**：当前 spike 只在离散 zoom 级验证半径单调缩小；阶段三需要补测连续缩放动画过程中（非 settle 状态）的视觉平滑性与热点闪烁。
5. **主题切换开销**：每次 bright/dark 切换是一次完整样式重载（测试中约 0.6 s/次含 600 ms 等待）；主题只重建图层、不重新执行密度计算，缓存 GeoJSON 的机制已在 S4/S5 验证成立。
6. **真实数据参数冲突（待处理）**：用户提供的 `TimelineVoyager-backup-20261229-1436.json` 中 57,052 条 track 有 54,085 条 `accuracy=0.0`（很可能是缺失哨兵而非真实 0 米）。v2 方案当前写“accuracy≤0 剔除”，若直接实现会过滤约 95% 轨迹；阶段四实现前需把 `accuracy<=0` 或空视为未知（质量系数 q=1）并同步修订方案参数说明。本次 spike 只用合成加权 GeoJSON，未改 v2 文档和 GPS 算法。
7. **测试数据**：本 spike 未直接加载 59.7k 点备份 JSON（避免在单测里引入 4 万级 GeoJSON 影响稳定性结论）；真实数据规模与精度分布的影响留待阶段三/四的算法测试矩阵覆盖。

## 6. 截图索引

- `screenshots/s1_w1.png`：w=1 热斑与地名叠加顺序（地名在上）。
- `screenshots/s2_z3.2_heat.png` / `s2_z6.0_heat.png` / `s2_z11.0_heat.png` / `screenshots/s2_z13.5_heat.png`：各缩放级热斑宽度对比（对应 `*_base.png` 为空数据基线）。
- `screenshots/s4_dark.png` / `screenshots/s4_bright.png`：深色 / 浅色主题同一数据渲染。
- `screenshots/s5_after_loops.png`：30 次数据源切换 + 10 次主题重载后热力仍正常。
- `screenshots/s7_final.png`：50k 特征性能基线后的最终画面。
- `screenshots/s3_layer_order.png`：图层顺序验证画面。