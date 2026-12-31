# TimelineVoyager 通用化重构计划

> 本文件记录本轮三项改造要求与执行进度，避免多轮沟通遗漏。按顺序推进，前一项确认后再进入下一项。

## 任务 1：审查并移除不必要的精确闹钟/过度调度

状态：已完成（0.14）

### 审查结论（基于当前代码）

- `AndroidManifest.xml` 同时声明：
  - `SCHEDULE_EXACT_ALARM`
  - `USE_EXACT_ALARM`
- 当前没有任何 `WorkManager` 依赖，也没有 WorkManager 任务。
- 使用了两套调度机制：
  - `AlarmManager`：`SyncScheduler` 负责 WebDAV 拉取/备份，`LocalSyncScheduler` 负责本地导入/导出；均为一次性闹钟，每次触发后重排下一次。
  - `JobScheduler`：`SyncJobService` 执行 WebDAV 拉取/备份（`NETWORK_TYPE_ANY`），`LocalSyncJobService` 执行本地导入/导出（`NETWORK_TYPE_NONE`）。
- 具体调用：
  - `SyncScheduler.scheduleAlarm`：`setExactAndAllowWhileIdle` / 回退 `setAndAllowWhileIdle`。
  - `LocalSyncScheduler.scheduleAlarm`：同上。
  - `SyncReceiver` 接收闹钟广播后重排下一次，并提交对应 JobScheduler 任务。
  - `BootReceiver` 开机后重排。
  - `TvApplication.onCreate`、`MainActivity.onResume`、计划保存时也会重排。
- 时间偏差的真实原因：
  1. v0.11 及之前 `SCHEDULE_EXACT_ALARM` 未授予，使用 `setAndAllowWhileIdle`，系统给 1 小时窗口；计划 00:30 实际 00:44 才触发。
  2. 闹钟触发后交给带网络约束的 JobScheduler，在 Doze 维护窗口才执行，实际 02:34 才跑完。
  3. `colota_export_2026-12-29_0014.gpx` 的 WebDAV 远端修改时间是 06:38（北京时间），所以 02:34 拉取时服务器上确实还没有该文件。
  4. 另外没有处理系统时间/时区变化后的重排；周期性依赖每次触发后自行重排。
- 结论：对 GPS 轨迹查看与本地文件备份工具而言，精确闹钟属于过度开发，不是核心功能；应移除精确闹钟权限与 AlarmManager 方案。

### 计划方案

- 移除 `SCHEDULE_EXACT_ALARM`、`USE_EXACT_ALARM`。
- 移除 `AlarmManager` 调度路径及相关 `SyncReceiver` 闹钟动作、`BootReceiver` 依赖。
- 统一使用 Android 官方 `WorkManager`：
  - 非精确、可持续的后台调度。
  - 用唯一工作名 + `ExistingWorkPolicy.REPLACE/UPDATE` 避免重复任务。
  - 每天/每周/每月按用户设定时间计算下一次触发，使用一次性工作并在完成后排下一次；不追求绝对准点，允许系统在 Doze/省电策略下适当延后。
  - 设备重启、应用升级后由 WorkManager 持久化恢复；应用启动及系统时间/时区变化时重排。
  - 失败使用 WorkManager 退避重试，但本地导出失败不能破坏现有数据。
- 状态展示拆分：计划时间、实际开始时间、完成时间、结果/失败原因。
- 与任务 2 合并实施：WebDAV 整体移除后，只保留本地自动导出（及可选的本地导入，默认关闭）的定时调度。

## 任务 2：移除 WebDAV，保留并完善通用导入导出

状态：已完成（0.14）

- 彻底移除 WebDAV 配置、上传/下载/同步逻辑、目录配置、界面入口、状态、权限、后台任务和相关代码。
- 不删除本地数据，不操作远程服务器文件，不替换成其他云服务。
- 保留并完善导入导出：
  - GPX、JSON、CSV 导入。
  - JSON 完整备份与恢复、JSON 增量备份（先核对现有机制）。
  - GPX、CSV、GeoJSON 导出。
  - 评估 KML/KMZ、TCX。
  - 复用现有解析器，不重复实现。
- 定时自动任务调整为本地自动导出/备份：
  - 支持用户通过 SAF 选择导出位置。
  - 优先支持 JSON 完整备份；评估 GPX、CSV 定时导出。
  - 使用 WorkManager 非精确调度。
  - 显示计划时间、实际执行时间、最近结果与失败原因。
  - 自动导入默认关闭，并检查重复导入、覆盖、错误合并风险。
- 通用文件管理：只使用 SAF，不绑定目录结构、不依赖第三方 App、不自动上传、不建立云同步。
- 实施前后核对 WebDAV 残留、数据兼容、格式导入导出、升级不丢数据、文档与权限说明。

## 任务 3：保持通用产品定位

状态：持续原则

- TimelineVoyager 是独立的地理轨迹数据管理工具：负责读取、导入、管理、分析、导出、定时本地备份。
- 不将 Colota、FolderSync、WebDAV 或任何个人工作流固化进产品逻辑。
- 不替用户决定文件如何同步、存储或传输。
- 文档和界面使用通用表述，不绑定特定第三方软件。

## 0.14 实施结果

### 调度
- 已移除 `SCHEDULE_EXACT_ALARM`、`USE_EXACT_ALARM`、`AlarmManager`、`SyncScheduler`、`LocalSyncScheduler`、`SyncReceiver`、`SyncJobService`、`LocalSyncJobService`。
- 统一使用 `androidx.work:work-runtime-ktx:2.10.0` 的 WorkManager 一次性任务链：`WorkScheduler` 按每天/每周/每月计算下一次触发时间，唯一任务名 + KEEP 去重；`LocalTaskWorker` 指数退避（最多重试 2 次），成功、无变化或最终失败后都会排下一次。
- WorkManager 自带设备重启恢复；`ScheduleChangeReceiver` 监听 `TIME_SET` / `TIMEZONE_CHANGED` 重排；应用启动仅补建缺失任务，不取消正在执行的任务。
- 页面分别显示计划时间、实际开始时间、完成时间、执行结果/失败原因；`plannedAt` 记录最近一次执行对应的计划触发时刻。

### WebDAV 移除与通用导入导出
- 已删除 WebDAV 客户端、快照同步、上传器、WebDAV 页面、SyncPlanPage 及其设置/状态/凭据；`SettingsStore.purgeRemovedKeys()` 清理旧 WebDAV 偏好；不操作任何远程文件。
- 数据库 `tv_native.db` 升至 v6：v5 清理 `sync_state` / `webdav_files`，v6 新增全局去重索引 `idx_points_key`；升级前自动备份数据库。`uploaded` 复用为 JSON 备份标记。
- 导入：GPX / KML / TCX / GeoJSON / JSON / CSV（含 JSON 备份与 Google Records/Semantic JSON），统一解析后增量合并、跨来源全局去重。
- 导出：JSON 完整备份（可回导恢复）、JSON 增量备份（仅 `uploaded=0` 新点，成功后推进标记）、GeoJSON、GPX 1.1（照片单点轨迹 / 到访点 wpt / 分段 trkseg）、CSV（列与导入对齐）。
- 定时任务：SAF 选择单个本地文件；导出格式可选 JSON 完整备份 / JSON 增量备份 / GeoJSON / GPX / CSV；自动导入默认关闭；导出无数据或增量无新点时返回 `UNCHANGED` 且不改文件；仅 JSON 导出成功后标记已备份。
- 权限：移除精确闹钟、旧开机广播声明、旧 JobService/Receiver；显式移除 MapLibre 合并的定位权限与 WorkManager 合并的 `FOREGROUND_SERVICE`；保留 `INTERNET` / `ACCESS_NETWORK_STATE` 以及合并产生的 `WAKE_LOCK` / `RECEIVE_BOOT_COMPLETED` / `ACCESS_WIFI_STATE`；删除明文流量配置。
- 产品定位：界面、文档与逻辑不绑定任何第三方同步工具或个人工作流，不内置云同步或自动上传。

### 模拟器验证记录（Pixel_6_API_35）
- 从 v0.11 覆盖安装 0.14：2664 条点位完整保留，数据库 v4→v5→v6 自动迁移并生成升级前备份；WebDAV 偏好清理，旧本地导出绑定自动迁移为 GeoJSON。
- 无 WebDAV 入口；手动导出 JSON 完整 / 增量 / GeoJSON / GPX / CSV 全部成功；JSON 完整导出 2664 条，导入 2 条新 GPX 后增量导出恰好 2 条，待备份数清零。
- 定时与格式回归（模拟器）：
  - 系统时间/时区变化广播后自动重排当天任务；将模拟器时间调到 08:58 后，09:00 定时导出由 WorkManager 于 09:00:00.136 触发（planned=09:00:00，actualStart=09:00:00.136），向旧绑定的 GeoJSON 文件写入 2666 条，状态更新为成功并自动续排次日 09:00。
  - 09:20 定时导入由 WorkManager 于 09:20:00.078 触发，文件仅含重复点时返回 UNCHANGED（跳过重复 1 条），状态记录计划/开始/完成时间并续排次日 09:20。
  - 手动导入 TCX 测试文件（2 个新轨迹点）后记录数 2666→2668，待备份 2 条，验证 TCX 解析与跨来源去重。
  - 手动导入 JSON 备份测试文件（1 个新点）后记录数 2668→2669，待备份 3 条，验证备份格式回导与增量标记。
  - 导入导出页状态四行（计划时间、开始时间、完成时间、执行结果）与下次执行摘要显示正常。
- 最终合并权限：`RECEIVE_BOOT_COMPLETED`、`INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`WAKE_LOCK` 及 AndroidX 动态接收器内部权限；无位置权限、无前台服务权限、无精确闹钟权限。

## 0.15 实施结果（基于 0.14 的交互调整）

### 功能调整
- **手动导出格式下拉**：手动导出卡片只保留一个格式下拉（JSON / GeoJSON / GPX / CSV）；JSON 时显示「JSON 备份范围」（完整备份 / 仅新增备份），其他格式显示对应范围说明；保留「选择位置并导出」单按钮。
- **导入计划改为文件夹**：引入 `androidx.documentfile:documentfile:1.0.1`，使用 SAF `ACTION_OPEN_DOCUMENT_TREE` 持久授权本地文件夹。
  - 全量模式：选择文件夹中最新修改的一份支持格式文件（`.gpx .kml .tcx .json .geojson .csv`），按 SHA 判断未变化则跳过；替换前自动备份数据库（`db_backups`），遇到空快照返回 `EMPTY_SNAPSHOT` 并在页面对话框人工确认，替换时使用事务 `replaceAll`，数据来源记为 `folder_import`。
  - 增量模式：按修改时间升序处理尚未处理的文件（名称/大小/修改时间/SHA 指纹表），逐个解析去重并追加新点，不删除已有数据；空文件夹或无新文件时跳过并保留本地数据。
  - 更换导入文件夹会清空已处理文件记录与快照标记。
- **备份计划（原导出计划）**：
  - 卡片标题与文案改为「备份计划」；定时备份格式为下拉（JSON / GeoJSON / GPX / CSV），`ExportFormat.JSON` 的显示名改为 `JSON`；选择导出文件夹。
  - 执行时自动在所选导出文件夹内新建 `TimelinevoyagerBackup` 子文件夹，生成唯一时间戳文件名：JSON 为 `TimelineVoyager-backup-yyyyMMdd-HHmmss.json`，其他格式为 `TimelineVoyager-yyyyMMdd-HHmmss.<ext>`；成功后消息带子目录/文件名。
  - 切换定时备份格式不再清空导出文件夹。
- **清除本机数据位置**：设置页的「清除本机数据」卡片移至最下方、`TimelineVoyager` 标志上方。
- **后台任务**：`LocalTaskWorker` 对 `EMPTY_SNAPSHOT`、未选择文件夹不重试；`WorkScheduler` 使用导入/导出文件夹 URI，文案更新为“本地备份”。

### 模拟器验证记录（Pixel_6_API_35，API 35，1080x2400）
- 覆盖安装 0.15 Debug APK，原有 2669 条点位正常加载；设置页底部「清除本机数据」位于 Timeline 标志上方。
- 手动导出：格式下拉从 JSON 切至 GPX，描述实时变为“全部 2,669 条 · 兼容常见 GPS 软件”，JSON 范围选项隐藏；切回 JSON 后选择文件夹 `Download/TVExportTest`，成功写出 `TimelineVoyager-backup-20261229-1251.json`（2,669 条，JSON 完整备份可解析）。
- 备份计划：格式下拉选择 JSON，选择导出文件夹 `Download/TVExportTest`，立即备份成功在 `TimelinevoyagerBackup/` 下生成 `TimelineVoyager-backup-20261229-125239.json`（2,669 条，与完整备份一致）。
- 导入计划：选择导入文件夹 `Download/TVImportTest`。
  - 全量：选中最新的 `newest.gpx`（2 个点）整体替换本地数据，数据库为 2 条 `folder_import`；重复导入返回“文件未变化，跳过重复导入”。
  - 增量：处理 `old1.gpx` 与 `newest.gpx`，新增 1 条（总 3 条）；重复导入返回“没有新的导出文件，跳过导入”；新增 `new2.gpx` 后新增 1 条（总 4 条）。
  - 空快照保护：最新 `empty.gpx` 触发「确认清空本地数据？」对话框，取消后数据库仍为 4 条；确认后清空为 0 条并提示“空快照已确认并清空本地数据”。
  - JSON 恢复：将完整备份放入导入文件夹作为最新文件执行全量导入，成功恢复 2,669 条点位。
- 保存计划：写入 daily 09:20 全量导入 / daily 09:00 JSON 全量备份，WorkManager 记录下次导入 2026-12-30 09:20、下次备份 2026-12-30 09:00，日志显示任务已安排。
