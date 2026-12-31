# 阶段四测试环境说明（GPS 活动热力图）

- 日期：2026-12-30
- 项目：TimelineVoyager Android 双数据源热力图（`feat/dual-source-heatmap`，阶段三提交基线 `168fcc7`）
- MapLibre：`org.maplibre.gl:android-sdk-opengl:13.1.0`（阶段二 Spike 基线为 11.13.5，阶段三因上游缺陷升级）
- 适用范围：阶段四 GPS 活动热力图单元测试、host GPU 模拟器设备/UI/渲染/性能测试，以及阶段三照片/H3 回归。

## 1. 强制测试环境与边界

### 1.1 软件 GPU 模拟器不兼容（阶段二遗留，已写入说明）

使用软件渲染（`-gpu off` / `swangle` 等）的模拟器运行 MapLibre `HeatmapLayer` 会出现原生崩溃（SIGSEGV），无法作为有效测试环境。**MapLibre 热力图 Spike、渲染、连续缩放截图与回归必须在 `-gpu host` 硬件加速模拟器或真机上执行**；软件 GPU 模拟器的任何热力图结果都不得计为通过。阶段四没有使用软件 GPU 模拟器，也没有把 host GPU 模拟器结果标记为真机通过。

### 1.2 模拟器（host GPU，仅代表模拟器）

- AVD：`Pixel_6_API_35`
- 系统：Android 15 / API 35，arm64-v8a，1080×2400，density 2.625
- 启动参数：`-gpu host -no-snapshot-save -no-boot-anim -no-audio`
- ADB 序列号：`emulator-5554`（所有 adb 命令显式 `-s emulator-5554`）
- 构建环境：`JAVA_HOME=/opt/homebrew/opt/openjdk@17`，`ANDROID_HOME=/Users/caohan/Library/Android/sdk`
- 隔离 debug 包：`com.timelinevoyager.app.heats3dev`，测试包 `com.timelinevoyager.app.heats3dev.test`。构建时临时将 `app/build.gradle` 的 `applicationIdSuffix` 设为 `".heats3dev"`，构建后恢复为 `""`；未回退 MapLibre 13.1.0 依赖。
- 测试数据：`/Users/caohan/Downloads/TimelineVoyager-backup-20261229-1436.json`（12,375,169 bytes，MD5 `92b589753bb4da677778ab85f9ca351a`，59,706 点，其中 photo 2,451、track 57,052）推送到隔离包外部目录 `/sdcard/Android/data/com.timelinevoyager.app.heats3dev/files/tv_backup.json`，MD5 已核验一致。

### 1.3 真机 PJE110（本轮 NOT RUN）

用户本轮要求：真机采用无线 ADB；遇到锁屏不得自行操作；必须明确操作的设备；必须使用新构建的 debug 隔离版本和指定备份；不得影响真机发布版的数据安全和软件安全。

本轮执行前与测试结束后多次检查 `adb devices -l`，结果只有：

```
emulator-5554          device
192.168.31.56:5555     offline
```

- 预期无线端点 `adb-6fd0c3a3-w1t0pi._adb-tls-connect._tcp` 未出现在 `adb devices`，`adb mdns services` 未发现服务；
- USB 序列号 `6fd0c3a3` 也不在线；
- `192.168.31.56:5555` 处于 `offline`，按既定约束**禁止触碰**，未执行 `adb connect/reconnect`、未安装/运行/截图、未触碰发布版 `com.timelinevoyager.app` 及 `.photodev`/`.gpsdev`，也未执行任何锁屏/解锁操作。

因此，**阶段四真机 PJE110 的 UI、性能、连续缩放、深浅主题截图与框架测试全部为 NOT RUN**；阶段四所有“已通过”结果均来自 `-gpu host` 模拟器 `emulator-5554`，不代表真机通过。真机阶段四需在无线端点在线且已解锁后，按同一隔离包与备份重跑。

## 2. 测试产物与复现命令

### 2.1 单元测试

```bash
cd /Users/caohan/Documents/TimelineVoyager-worktrees/dual-source-heatmap
export JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/Users/caohan/Library/Android/sdk
./gradlew :app:testDebugUnitTest --offline
```

### 2.2 隔离调试包构建

```bash
# 临时修改 app/build.gradle: applicationIdSuffix ".heats3dev"
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest --offline
# 立即恢复 applicationIdSuffix ""
```

产物：`app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`、`app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk`。

### 2.3 设备测试（host GPU 模拟器，显式 `-s emulator-5554`）

```bash
adb -s emulator-5554 install -r -t app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb -s emulator-5554 install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

# 阶段四真实备份 UI / 主题 / 年份 / 缓存 / 互斥 / 清除数据 / 重启
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.ui.Stage4GpsHeatDeviceTest#gpsRealBackupModeThemeYearCacheMutualExclusionAndPersistence' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner

# 阶段四 5k/20k/50k 聚合性能与内存
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.ui.Stage4GpsHeatDeviceTest#gpsPerformanceAggregationAndMemory5k20k50k' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner

# 阶段三回归
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.ui.Stage3UiModeAndCacheDeviceTest' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.domain.H3AndAdminDeviceTest' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.PhotoHeatRenderDeviceTest' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner
```

### 2.4 产物回收

```bash
adb -s emulator-5554 exec-out run-as com.timelinevoyager.app.heats3dev \
  sh -c 'cd files/stage4 && tar cf - .' > stage4.tar
```

本轮实际回收产物在本目录：

- `metrics/unit-tests.txt`
- `metrics/stage4_ui_emulator.txt`（最近一次通过运行）
- `metrics/stage4_perf_emulator.txt` / `stage4_perf_emulator_raw.txt`
- `metrics/h3_regression_instrumentation.txt`
- `metrics/stage3_ui_regression_instrumentation.txt`
- `metrics/stage3_photo_render_regression_instrumentation.txt`
- `screenshots/*.png`（16 张，均来自 `-gpu host` 模拟器）

## 3. 测试顺序说明

`Stage4GpsHeatDeviceTest` 末尾执行 `clearAllData` 验证删除数据与缓存失效，会把隔离包数据库清空；`H3AndAdminDeviceTest` 的真实数据用例依赖数据库已有备份数据。首次在清空状态下直接运行 H3 测试时，两项真实数据断言失败（`viewportMatchesFullOnRealData`、`adminBenchmarkAndCorrectness`）；恢复指定备份后复跑 **5/5 PASS**，未修改 H3 业务代码。最终轮按 `H3（已恢复数据）→ Stage4 UI（恢复后清空）→ Stage4 性能 → Stage3 UI（恢复后清空）→ PhotoHeatRenderDeviceTest（独立 Activity）` 顺序执行并全部通过。

## 4. 允许与禁止的结论表述

| 测试环境 | 阶段四结论表述 |
| --- | --- |
| `-gpu host` AVD `Pixel_6_API_35` | 实际执行并通过（单元 68、Stage4 UI 1、Stage4 性能 1、Stage3 UI 1、H3 5、照片渲染 6）；**不得标为真机通过** |
| 软件 GPU 模拟器 | 不兼容，不执行、不作为通过依据 |
| 真机 PJE110（无线 ADB，隔离 debug 包） | **NOT RUN**：无线端点与 USB 均不在线，未操作锁屏、未触碰发布版 |
| 真机发布版 `com.timelinevoyager.app` | 未触碰 |