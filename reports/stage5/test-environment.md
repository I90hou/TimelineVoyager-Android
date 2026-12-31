# 阶段五测试环境说明（性能优化、统计/主题完善与全量回归）

- 日期：2026-12-30
- 项目：TimelineVoyager Android 双数据源热力图（分支 `feat/dual-source-heatmap`，阶段四提交 `5c32ea1`）
- MapLibre：`org.maplibre.gl:android-sdk-opengl:13.1.0`
- 适用范围：阶段五 host GPU 模拟器截图矩阵、主题立即恢复、视口缓冲/LRU/取消、20k/50k 内存压力，以及阶段二/三/四全量回归。

## 1. 强制环境与边界

### 1.1 软件 GPU 模拟器不兼容（阶段二遗留，继续适用）

使用软件渲染（`-gpu off` / `swangle` 等）的模拟器运行 MapLibre `HeatmapLayer` 会出现原生崩溃（SIGSEGV），不能作为有效测试环境。**阶段二 Spike、照片/GPS 热力图渲染、连续缩放截图与所有回归必须在 `-gpu host` 硬件加速模拟器或真机上执行**；软件 GPU 模拟器的任何热力图结果都不得计为通过。本轮全部在 `-gpu host` 模拟器运行，未使用软件 GPU，也未将模拟器结果标记为真机通过。

### 1.2 模拟器（host GPU，仅代表模拟器）

- AVD：`Pixel_6_API_35`
- 系统：Android 15 / API 35，arm64-v8a，1080×2400，density 2.625
- ADB 序列号：`emulator-5554`（全部 adb 命令显式 `-s emulator-5554`）
- 测试时状态：Awake、屏幕常亮；仅使用隔离包
- 构建环境：`JAVA_HOME=/opt/homebrew/opt/openjdk@17`，`ANDROID_HOME=/Users/caohan/Library/Android/sdk`
- 隔离 debug 包：`com.timelinevoyager.app.heats3dev`，测试包 `com.timelinevoyager.app.heats3dev.test`
- 构建方式：仅构建隔离包时临时将 `app/build.gradle` 的 `applicationIdSuffix` 从 `""` 改为 `".heats3dev"`，构建完成后立即恢复 `""`；未触碰 line132 的 MapLibre 13.1.0 依赖。
- 测试数据：`/Users/caohan/Downloads/TimelineVoyager-backup-20261229-1436.json`（12,375,169 bytes，MD5 `92b589753bb4da677778ab85f9ca351a`，59,706 点，其中 photo 2,451、track 57,052）位于隔离包外部目录 `/sdcard/Android/data/com.timelinevoyager.app.heats3dev/files/tv_backup.json`，MD5 已核验一致。

### 1.3 真机 PJE110 状态

本轮按用户指令使用模拟器完成全部阶段测试；执行期间与结束后只读检查 `adb devices -l` 仅见：

```
192.168.31.56:5555     offline
emulator-5554          device
```

`adb mdns services` 为空；预期无线端点和 USB 序列号 `6fd0c3a3` 均不在线；按既定约束未触碰 offline 端点、未操作锁屏、未触碰发布版 `com.timelinevoyager.app` 及其数据。**阶段五真机 PJE110 全部项目仍为 NOT RUN**，本报告所有通过结果均来自 `-gpu host` 模拟器，不代表真机通过。阶段三历史真机结果仅记录在阶段三报告，不属本轮阶段五结果，本轮未在真机重跑。

## 2. 构建与安装

```bash
cd /Users/caohan/Documents/TimelineVoyager-worktrees/dual-source-heatmap
export JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/Users/caohan/Library/Android/sdk

# 临时把 applicationIdSuffix 改为 ".heats3dev" 后：
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest --offline
# 立即恢复 applicationIdSuffix ""

adb -s emulator-5554 install -r -t app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb -s emulator-5554 install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

## 3. 最终测试顺序与复现命令

`Stage4GpsHeatDeviceTest` 与 `Stage3UiModeAndCacheDeviceTest` 末尾会清空隔离包数据库；`H3AndAdminDeviceTest` 的真实数据用例依赖数据库已有备份数据。最终顺序先运行 `HeatCaptureTest`（必要时恢复备份并在结束后保留数据），随后运行 H3 回归，再依次运行阶段五回归、阶段四回归、阶段三回归、照片渲染回归与阶段二 Spike；最后单独运行 JVM 单元测试。

```bash
# 1) 阶段五截图矩阵 + 主题立即恢复（恢复/确认 59,706 点备份）
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.ui.HeatCaptureTest#fullModeThemeZoomCaptureMatrix' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner

# 2) H3 与行政区回归（依赖备份数据仍未清空）
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.domain.H3AndAdminDeviceTest' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner

# 3) 阶段五视口缓冲/统计/LRU/取消 + 20k/50k 内存压力
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.ui.Stage5FullRegressionDeviceTest' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner

# 4) 阶段四 GPS UI/性能回归
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.ui.Stage4GpsHeatDeviceTest' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner

# 5) 阶段三 UI 缓存/年份/互斥回归
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.ui.Stage3UiModeAndCacheDeviceTest' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner

# 6) 照片渲染/饱和/连续缩放/性能回归
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.PhotoHeatRenderDeviceTest' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner

# 7) 阶段二 MapLibre Spike 回归
adb -s emulator-5554 shell am instrument -w -r \
  -e class 'com.timelinevoyager.app.HeatLayerSpikeTest#spikeAll' \
  com.timelinevoyager.app.heats3dev.test/androidx.test.runner.AndroidJUnitRunner

# 8) JVM 单元测试
./gradlew :app:testDebugUnitTest --offline
```

## 4. 产物回收与索引

```bash
adb -s emulator-5554 exec-out run-as com.timelinevoyager.app.heats3dev \
  sh -c 'cd files/stage5 && tar cf - .' > stage5.tar
```

最终产物已收录到 `reports/stage5/`：

- `screenshots/`：27 张 PNG（3 模式 × 2 主题 × 4 档缩放 = 24 张，加 3 张主题切换立即恢复截图），均来自 `-gpu host` 模拟器
- `metrics/unit-tests.txt`：68 项单测汇总（0 failures / 0 errors）
- `metrics/heat_capture_instrumentation.txt`、`metrics/heat_capture_metrics.txt`：截图矩阵与主题恢复延迟/像素/缓存断言
- `metrics/stage5_regression_instrumentation.txt`、`metrics/stage5_regression_metrics.txt`：缓冲/LRU/取消与内存压力
- `metrics/stage2_spike_instrumentation.txt`、`metrics/h3_regression_instrumentation.txt`、`metrics/stage3_ui_regression_instrumentation.txt`、`metrics/photo_render_regression_instrumentation.txt`、`metrics/stage4_regression_instrumentation.txt`：阶段二/三/四 instrumentation 结果
- `stage5-full-regression.md`：阶段五主报告

## 5. 允许与禁止的结论表述

| 测试环境 | 阶段五结论表述 |
| --- | --- |
| `-gpu host` AVD `Pixel_6_API_35` | 实际执行并通过：JVM 单测 68、设备测试 18 项（Stage5 2、HeatCapture 1、H3 5、Stage4 2、Stage3 UI 1、照片渲染 6、阶段二 Spike 1）；**不得标为真机通过** |
| 软件 GPU 模拟器 | 不兼容，不执行、不作为通过依据 |
| 真机 PJE110（无线 ADB，隔离 debug 包） | **NOT RUN**：无线端点与 USB 均不在线；未操作锁屏、未触碰发布版 |
| 真机发布版 `com.timelinevoyager.app` | 未触碰 |