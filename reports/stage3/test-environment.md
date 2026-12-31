# 阶段三测试环境说明（主机 GPU 模拟器与真机边界）

- 日期：2026-12-30
- 项目：TimelineVoyager Android 双数据源热力图（`feat/dual-source-heatmap`）
- MapLibre：`org.maplibre.gl:android-sdk-opengl:13.1.0`（阶段二 Spike 基线为 11.13.5，阶段三因上游缺陷升级）
- 适用范围：阶段二 HeatmapLayer Spike、阶段三照片热力图单元 / 设备 / UI / 渲染 / 性能测试，以及后续阶段五回归。

## 1. 强制测试设备与启动方式

### 1.1 模拟器（host GPU，仅代表模拟器）

- AVD：`Pixel_6_API_35`
- 系统：Android 15 / API 35，arm64-v8a，1080×2400，density 2.625
- 设备属性：`model=sdk_gphone64_arm64`，`hardware=ranchu`，`qemu=true`
- ADB 序列号：`emulator-5554`（所有 adb 命令必须显式带 `-s emulator-5554`）
- 启动参数（必须使用 host GPU）：

```bash
~/Library/Android/sdk/emulator/emulator -avd Pixel_6_API_35 \
  -gpu host -no-snapshot-save -no-boot-anim -no-audio
```

- 构建环境：

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
export ANDROID_HOME=/Users/caohan/Library/Android/sdk
```

### 1.2 真机 PJE110（阶段三已实际运行）

- 真机：一加 Ace 3 / PJE110，物理序列号 `6fd0c3a3`，Android 17/API37，qcom/Adreno 740，1264×2780。
- 无线 ADB 序列号：`adb-6fd0c3a3-w1t0pi._adb-tls-connect._tcp`（期间曾出现 `192.168.31.56:5555 offline`，该入口禁止触碰）。
- **所有真机 adb 命令必须显式 `-s <设备序列号>`**：无线端点可用时使用无线序列号；2026-12-30 低缩放修复最终轮中无线端点未出现在 `adb devices`，实际使用同一台设备的 USB 序列号 `6fd0c3a3`（不得使用其他设备序列号）。执行前必须检查 `dumpsys power | grep mWakefulness=`，锁屏时不得自行操作，只能告知用户；本轮所有测试前均为 `Awake`，未执行任何锁屏/解锁操作。
- 无线通道验收说明：若要求“必须无线 ADB 通道”，本轮真机无线通道运行标记 **NOT RUN**；功能结果来自同一台 PJE110 隔离 debug 包通过 USB 序列号 `6fd0c3a3` 的实际运行，不标记为无线通过。
- **隔离包要求**：只允许安装/测试隔离 debug 包 `com.timelinevoyager.app.heats3dev` 与测试包 `com.timelinevoyager.app.heats3dev.test`；发布版 `com.timelinevoyager.app`、`.photodev`、`.gpsdev` 禁止触碰，不得影响发布版数据与软件安全。
- 测试构建方式：在 worktree 中临时将 `app/build.gradle` 的 `applicationIdSuffix` 设为 `".heats3dev"`，执行 `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest`，构建后必须改回 `""`；不要用 `git checkout -- app/build.gradle`（会回退 MapLibre 13.1.0 依赖）。
- 测试数据：`/Users/caohan/Downloads/TimelineVoyager-backup-20261229-1436.json`（12,375,169 bytes，59,706 点，其中 photo 2,451）推送到隔离包外部目录 `/sdcard/Android/data/com.timelinevoyager.app.heats3dev/files/tv_backup.json`。
- 真机结果只能来自实际运行的隔离包；host GPU 模拟器结果不得标为真机通过。

## 2. 软件 GPU 模拟器不兼容（阶段二遗留，已确认）

- 使用软件渲染（`-gpu off` / `swangle` 等）启动的模拟器运行 MapLibre `HeatmapLayer` 时，首帧渲染即出现 SIGSEGV，无法作为有效测试环境。
- 自阶段二起规定：**MapLibre HeatmapLayer Spike 与热力图回归必须在 `-gpu host` 硬件加速模拟器或真机上执行**。软件 GPU 模拟器的任何热力图结果都不得计为通过。
- 模拟器 host GPU 的实际渲染后端日志为 `Android Emulator OpenGL ES Translator (Apple M5)`。
- 该限制已写入本测试环境说明，并在阶段三报告“阶段二遗留落实”逐项记录。

## 3. MapLibre 版本与稳定性风险

- 阶段二/阶段三首版使用 `org.maplibre.gl:android-sdk:11.13.5`。真机 PJE110 饱和测试发现同地点所有照片数量均饱和为最大红；源码审计确认 11.13.5 `RenderHeatmapLayer::update()` 使用错误的 `layerGroup` 更新 tile（继承 `RenderLayer::updateTile` 的 `static_cast<TileLayerGroup*>`，对应上游 #3812/#4069），导致同一 tile 的 drawable 被重复添加到渲染目标并随更新累积。
- 阶段三已升级为 `org.maplibre.gl:android-sdk-opengl:13.1.0`（13.1.0 起 `render_heatmap_layer.cpp` 使用 `updateTile(tileLayerGroup, ...)`，含 #4217 crash fix）；13.x 默认 artifact 为 Vulkan，本构建显式使用 OpenGL ES 变体。Kotlin 插件/Compose 插件随之升至 2.2.10。
- host GPU 模拟器在阶段三开发期间曾出现间歇性 `RenderThread` 原生崩溃：`SIGSEGV`，栈指向 `libmaplibre.so`，且 `heatmapIntensity=2.0f` 可稳定复现；实现保持 `heatmapIntensity=1.0f`。重启 AVD 后最终轮测试全部通过，但仍未量化崩溃率，阶段五需真机多轮压力回归。
- 低缩放颜色分层验证同样必须在 `-gpu host` 模拟器或真机执行：`lowZoomRealBackupHasColorLayering`、`lowZoomSameLocationCountLadderAvoidsPrematureSaturation` 已纳入 `PhotoHeatRenderDeviceTest`，不得在软件 GPU 模拟器上运行或采信其结果。

## 4. 允许与禁止的结论表述

| 测试环境 | 阶段三结果表述 |
| --- | --- |
| `-gpu host` AVD `Pixel_6_API_35` | 已实际执行且通过（功能/渲染/性能结果见阶段三报告）；**不得标为真机通过** |
| 软件 GPU 模拟器 | 不兼容，不执行、不作为通过依据 |
| 真机 PJE110 `com.timelinevoyager.app.heats3dev`（隔离包） | 最终轮渲染 6 项（含低缩放 2 项）分项 PASS、真实备份 UI 测试 PASS（37.491s，初始 59,706 点/深色）；空数据起步 + 初始亮色 UI 复跑仍 **NOT RUN**（该路径由 host GPU 模拟器 PASS，不标为真机通过）；最终轮经 USB 序列号 `6fd0c3a3`，无线通道 NOT RUN |
| 真机发布版 `com.timelinevoyager.app` | 未触碰；本轮安装前后 `lastUpdateTime` 保持 `2026-12-29 20:39:00` |

## 5. 测试产物回收方式

设备测试日志、指标与截图写入应用私有目录 `files/stage3/`。

```bash
# 模拟器
adb -s emulator-5554 exec-out run-as com.timelinevoyager.app.heats3dev sh -c 'cd files/stage3 && tar cf - .' > stage3.tar

# 真机（显式设备序列号；无线可用时用无线序列号，本轮实际为 USB 序列号 6fd0c3a3）
adb -s 6fd0c3a3 exec-out \
  run-as com.timelinevoyager.app.heats3dev sh -c 'cd files/stage3 && tar cf - .' > phone_stage3.tar
```

UI 真实备份测试需先准备（隔离包）：

```bash
adb -s emulator-5554 push /Users/caohan/Downloads/TimelineVoyager-backup-20261229-1436.json \
  /sdcard/Android/data/com.timelinevoyager.app.heats3dev/files/tv_backup.json
# 真机同理，显式使用设备序列号（无线可用时用无线序列号，本轮实际为 6fd0c3a3）与 .heats3dev 路径
```