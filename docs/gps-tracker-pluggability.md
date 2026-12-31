# GPS TRACK 可插拔改造说明

## 目标

把 GPS 连续记录从核心地图/设置中抽成可选插件：核心只依赖 `GpsTrackerFeature` 接口，不再直接引用定位服务、GPS 状态字段或 GPS 权限请求。默认开启，行为与改造前一致。

## 结构

- `app/src/main/java/com/timelinevoyager/app/feature/GpsTrackerFeature.kt`
  - `GpsTrackerFeature`：插件对外契约（状态、采样设置、启动/停止/恢复、权限摘要）。
  - `GpsTrackerHost`：插件回调核心的最小接口（消息、当前定位、轨迹刷新）。
  - 动作常量与打开应用时的自动记录决策 `resolveOpenAction` 集中放在这里。
- `app/src/main/java/com/timelinevoyager/app/feature/gpstracker/DefaultGpsTrackerFeature.kt`
  - 默认实现：封装 `LocationTrackingService` 启动/恢复/停止、状态广播解析、固定/动态采样配置保存。
- `app/src/main/java/com/timelinevoyager/app/feature/FeatureRegistry.kt`
  - 插件装配入口；关闭时返回 `null`。
- 核心改动：
  - `TvAppState` 只暴露 `gpsTracker: GpsTrackerFeature?`，仍负责地图轨迹加载与当前定位显示。
  - `MapScreen`：定位按钮保留；围栏按钮、记录开始/停止按钮、记录状态行仅在插件存在时显示。
  - `SettingsScreen`：GPS 连续记录页、电池优化卡片仅在插件存在时显示；设置页只通过接口读写采样配置。
  - `MainActivity`：仅插件存在时自动请求定位/通知权限、引导后台定位/电池优化并监听 `GpsTrackerFeature.STATUS_ACTION` 状态广播。

## 开关方式

默认 `GPS_TRACKER_ENABLED=true`。需要关闭 GPS TRACK 入口时：

```bash
./gradlew :app:assembleDebug -PgpsTracker=false
```

关闭后：
- 不创建 `DefaultGpsTrackerFeature`，页面不显示 GPS 记录、围栏、电池优化入口；
- 不自动请求定位/通知/后台定位权限，不监听 GPS 状态广播；
- 地图定位按钮、历史轨迹查看、热力图/行政区、导入导出等核心功能仍可用；
- 已保存的 `gps_tracker` 轨迹点仍在通用 `points` 表中，不会丢历史。

## 当前边界

- 目前是运行时插件开关 + 单模块内接口隔离；关闭时 `LocationTrackingService` 类与清单声明仍会被打包，只是不会创建或启动。若后续要彻底不打包服务/权限，可再拆独立 Gradle 模块或 product flavor。
- 围栏管理方法暂留在 `TvAppState`（围栏数据同时用于地图显示）；插件关闭时相关入口隐藏，不触发 GPS 记录逻辑。
- 未使用的 `NEARBY_WIFI_DEVICES` 授权已从清单、权限请求和权限摘要中移除（Colota 的“附近设备”仅用于蓝牙设备条件，不用于定位）。

## 回归测试

- `GpsTrackerFeatureTest`：关闭时 Registry 返回 `null`；开启时通过接口保存动态采样配置并同步状态。
- `./gradlew :app:testDebugUnitTest`：168 tests，0 failures。
