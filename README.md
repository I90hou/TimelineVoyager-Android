# TimeTrek Android

TimeTrek 是基于 [TimelineVoyager](https://github.com/gitstq/TimelineVoyager) 的非官方 Android 原生移植与持续演进版：本地优先的 GPS 轨迹、热力图与年度回顾工具。

An unofficial, local-first **native Android** app **TimeTrek**, based on [TimelineVoyager](https://github.com/gitstq/TimelineVoyager).

[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)

## 架构与现状

当前版本（1.0）采用 **Kotlin + Jetpack Compose + MapLibre Native + Uber H3 + SQLite + WorkManager** 全原生实现：

- **不再使用 WebView、本地 Web 服务、Leaflet 或旧 Web 前端**；历史 Web 架构已在 0.03 中彻底清理。
- 地图样式 JSON 内置于 APK，矢量瓦片 / 字体 / 图标来自 OpenFreeMap 公共实例（免 Key）。
- 地图图层面板在「普通 → 蜂窝图（H3 六边形热力）→ 热力图（GPS 活动热力）」之间循环切换；照片热力仅保留为内部兼容模式，不出现在图层面板中。照片与 GPS 使用带权 MapLibre HeatmapLayer、四档缩放空间聚合（超过 20,000 特征强制聚合不截断）、连续缩放半径与主题色表，主题切换复用场景与缓存。
- 数据库为 SQLite v7（`points` 以 `(source_id, key)` 为唯一约束）：`key` 按时间与 7 位小数坐标生成；手动导入只在同一来源内去重，不同来源的同 key 记录并存，重复导入不会重复增加或改写已有轨迹点；`kind` 区分轨迹点 / 照片 EXIF 定位点 / 手动到访点，`segment` 保留轨迹分段边界，`meta` 保存扩展元数据；`uploaded` 列仅作旧库兼容保留，0.16 起备份流程不再依赖该列或 rowid 标记。
- 定时任务统一使用 Android 官方推荐的 **WorkManager**（非精确后台调度），不申请精确闹钟权限，不依赖 AlarmManager 或 JobScheduler 双调度。
- 应用是独立的本地地理轨迹数据管理工具：不内置任何云服务、账号系统或第三方同步工具绑定，不上传轨迹数据；位置数据与日志只保存在本机，导出位置由用户通过系统文件选择器（SAF）自主选择。

## 原项目、来源与修改说明 / Origin & Modifications

### 上游项目

- **原项目**：[gitstq/TimelineVoyager](https://github.com/gitstq/TimelineVoyager)
- **原项目许可证**：MIT License（`Copyright (c) 2026 TimelineVoyager`）
- **原项目 README 声明的灵感来源**：[mahlernim/google-timeline-visualizer](https://github.com/mahlernim/google-timeline-visualizer)（MIT License，`Copyright (c) 2025 mahlernim`）
- 本项目与上述原作者没有官方隶属、授权或背书合作关系。

本项目的早期 Android 版本直接基于上游 TimelineVoyager 的 Web 实现做了 Android 移植；从 0.03 起在保留上游功能思路与部分算法/交互设计的基础上，用原生 Android 重新实现了界面、地图渲染、导入解析、热力聚合、轨迹连线、回放、统计、同步和日志等功能。上游的 MIT 版权与许可声明已完整保留在 [`licenses/TimelineVoyager-Upstream-MIT.txt`](licenses/TimelineVoyager-Upstream-MIT.txt)，灵感来源项目的 MIT 声明保留在 [`licenses/google-timeline-visualizer-MIT.txt`](licenses/google-timeline-visualizer-MIT.txt)。

### 本仓库的主要修改与新增

- **应用内语言与品牌**：应用名与项目名改为 **TimeTrek**；设置页新增语言选择（默认跟随系统，可选中文 / English），界面、操作提示与通知支持即时切换；包名、数据库与 JSON 备份格式标识保持兼容，旧 `TimelinevoyagerBackup` 备份可手动导入，新定时备份写入 `TimeTrekBackup`。
- **原生重构**：Kotlin + Jetpack Compose 替换原有 WebView / 本地 HTTP 服务 / Java 旧代码，彻底清理 Web 资源与旧后端。
- **地图**：MapLibre Native 渲染；内置暗色 / 亮色样式；OpenFreeMap 公共瓦片；罗盘回正与统一尺寸版权按钮；移除高德与密钥依赖。
- **热力图**：地图图层面板提供 H3 六边形（蜂窝图）与 GPS 活动热力（热力图）两种互斥热力模式，照片热力仅作为内部兼容模式保留，默认关闭并记住上次选择；H3 使用 Resolution 2–11 并在高分辨率按视口聚合并缓存，同网格连续轨迹不因高频采样重复计数，停留时间与经过次数分开统计。照片/GPS 热力使用四档空间聚合（800/150/20/8 m），超过 20,000 特征确定性聚合且不截断数据；原始统计与聚合权重完全分离。照片按有效照片数与日期统计；GPS 将 `accuracy=0/null` 识别为未知精度并保留，已知精度上限 150 m，区分已知/未知精度质量权重，移动与停留分离计权，统计仅展示当前视野有效定位数与时间跨度并注明「时间跨度 ≠ 活动时长」。两种热力共享主题色表、动态查找首个 SymbolLayer 的插入与 fallback 策略，以及不重建场景的缓存复用；详见 [`docs/HEATMAP_MODES.md`](docs/HEATMAP_MODES.md)。
- **轨迹连线与回放**：可配置断线规则；回放只播放连续轨迹，过滤孤立点、碎片段、时间断点与异常漂移，保持缩放并平滑跟随镜头。
- **GPS 连续记录**：用户主动启动原生定位前台服务，支持「动态速度区间」与保留的「低频 / 平衡 / 高精度 / 自定义固定档位」两种模式。动态模式默认内置「静止」0–3 /「步行」3–8 /「车辆」8–80 /「高铁飞机」80+ km/h 四档速度区间，用户可在设置页自行添加、删除、编辑每个区间的名称、采样间隔、最小移动距离与最大允许定位误差（校验重叠、缺口、零间隔与负距离，可一键恢复默认）；运行中实时按平滑速度与迟滞确认自动切换采样策略，并内置静止状态识别（降频但持续定期复检）与异常定位可解释过滤（拒收或暂缓确认的可疑点写入 `files/gps_tracker/rejected_fixes.jsonl`，保留坐标、时间、精度与速度信息）；高精度模式固定 5 秒 / 0 米并优先系统 fused（裸 GPS 仅作为回退），优先级高于静止降频。不同速度区间切换保持同一轨迹段，不改变原有照片点隔离、断线规则、H3 热力图、回放、统计与导出。运行中保存新配置会即时应用。地图控制面板提供开始 / 停止，设置「轨迹」提供围栏入口，持续通知仅显示简短状态（`TimeTrek 记录中` / `TimeTrek 暂停中` 或 `TimeTrek Recording` / `TimeTrek Paused`，不显示角标；Debug 通知不再提供测试标记按钮）。启停记录与地图围栏恢复会分开轨迹段。用户可从设置「轨迹 → 围栏」进入地图创建 / 编辑 / 启停本地围栏，进入后自动暂停、离开后恢复；位置只写本机数据库并纳入 v3 完整备份。用户主动开启连续记录后，需要授予位置（含后台定位）、通知及忽略电池优化权限以维持锁屏记录，不申请精确闹钟。
- **通用导入**：支持 GPX / KML / TCX / GeoJSON / JSON / CSV（含 Google Records、Google Semantic JSON 与 JSON 备份文件），复用统一解析器与数据模型，增量合并并按 `source_id + key` 同来源去重；解析结果区分成功 / 合法空文件 / 解析失败，允许合法文件尾随空白与换行，截断或损坏文件明确报错，存在跳过记录的部分导入会提示有效与跳过数量，且不能用于全量替换。
- **通用导出与本地备份**：手动导出通过下拉菜单选择格式，支持 JSON 完整快照、GeoJSON、GPX 1.1、CSV。当前 JSON 备份为 v3 格式，除点位全部字段外也包含地图围栏并纳入 SHA-256；仍兼容 v2 点位校验和 v1 旧备份。导出先写临时文件并回读校验记录数、结构与 SHA-256，全部通过后才登记成功，写入失败不会覆盖已有备份。0.16 起停用内部 JSON 增量备份，每次生成独立完整快照。新增「从 JSON 完整备份恢复」：先校验并预览导出时间、点数、类型、时间范围与完整性，确认后自动创建预恢复数据库备份，再以事务完整替换点位与围栏并核对记录数。KML 与 TCX 仅支持导入，KMZ 不支持，TCX 不提供导出。
- **本地定时任务**：在「导入导出」一级页面内配置独立的「备份计划」与可选的「导入计划」（关闭 / 每天 / 每周 / 每月 + 24 小时制时间），均通过系统文件选择器（SAF）授权本地文件夹。
  - **备份计划**：下拉选择定时备份格式（JSON 完整 / GeoJSON / GPX / CSV），选择导出文件夹；执行时自动在导出文件夹内创建或复用 `TimeTrekBackup` 子文件夹，并按时间生成 `TimeTrek-backup-yyyyMMdd-HHmmss-SSS.json`（JSON）或 `TimeTrek-yyyyMMdd-HHmmss-SSS.<ext>`。新文件不覆盖历史备份；写入期间使用 `.tv-<文件名>.part` 临时文件，校验通过后再复制为正式文件并再次回读校验，失败会删除临时文件并保留旧备份；下次备份会清理遗留的本应用临时文件。
  - **导入计划**：默认关闭；启用后选择导入文件夹，支持 `.gpx .kml .tcx .json .geojson .csv`，自动忽略本应用生成的 `TimeTrekBackup` 子目录与临时文件，导入目录与导出目录相同也不会误导入自身备份。全量模式优先按 JSON 备份内的 `exportedAt`（其余按修改时间）选择最新一份文件；时间缺失或并列无法判定时拒绝猜测并提示手动选择。文件必须完整解析且无跳过记录，替换前自动备份数据库并校验替换后条数，合法空快照默认保留本地数据、需人工确认。增量模式按修改时间升序逐个处理文件，文件身份按 SHA-256 判定（大小与 mtime 相同但内容不同会重新导入）；坏文件记录 `failed` 状态与原因、不阻塞后续文件，同一失败内容不会无限重试，消息会列出失败文件名与跳过数量。
  - 后台统一由 WorkManager 非精确调度，设备重启后由 WorkManager 恢复，失败采用指数退避重试（最多 2 次），页面分别显示计划时间、实际开始时间、完成时间、结果与失败原因。
- **移除 WebDAV 与精确闹钟**：0.14 起彻底移除 WebDAV 配置 / 拉取 / 备份 / 入口 / 凭据与相关调度，并移除 `SCHEDULE_EXACT_ALARM`、`USE_EXACT_ALARM`、AlarmManager 与 JobScheduler 双调度；升级时清理旧 WebDAV 偏好键，不删除本地点位，不操作用户远程服务器上的任何文件。
- **数据库迁移**：升级前在全局数据操作锁内对 SQLite 执行 `PRAGMA wal_checkpoint(TRUNCATE)` 后做一致性复制，校验 `PRAGMA integrity_check`、`user_version` 与 `points` 行数并写入 `.sha256` 校验文件，备份到应用私有目录 `files/db_backups`（JSON 备份默认保留最近 6 份）；备份或校验失败会中止迁移并明确报错，不会在无可靠备份时升级数据库。v1 → v2 旧数据迁移为 `legacy_unassigned`；v2 → v3 旧数据标记为 `unknown`，新增 `kind` / `segment` / `meta`；v3 → v4 新增 `uploaded` 字段；v4 → v5 清理旧同步元数据表 `sync_state` / `webdav_files`，保留全部点位；v5 → v6 新增全局去重键索引 `idx_points_key`；v6 → v7 新增本地 GPS 地图围栏表。
- **照片 EXIF 定位点与到访点**：导入时识别 GPX `<trk><type>photo-location-connection</type>`（兼容 `photo` / `photo-exif`）与 `<wpt>`，并在 GeoJSON / JSON / CSV / KML 中识别 `kind` 字段；照片点与到访点永不连线（即使速度落在飞机区间）、不打断普通轨迹、不计入里程、速度和回放，只作为离散点显示并参与热力图、记录数和活跃天统计；同时保留 `<trkseg>` 分段、照片 `trk` 元数据与 `photogps` 扩展。
- **诊断与数据安全**：隐藏诊断日志（设置页底部版本信息长按进入，保留 7 天，可预览、复制、导出 txt）；手动导入、导出、文件夹导入、定时备份、清空数据库与完整恢复共用进程级互斥锁 `DataOperationLock`；文本解析超过 48MB 拒绝并提示拆分（GPX/TCX 为流式解析）；数据库升级前先备份并校验，失败即中止迁移；导出或恢复失败不会破坏旧数据与旧备份。
- **许可证合规**：从 0.05 起整体项目改为 GPL-3.0-only；新增 SPDX 版权头、保留上游 MIT 声明、内置 `licenses/` 文本并打包进 APK。
- 完整修改记录见 Git 提交历史；逐条修改也体现在仓库源码中。

> 关于历史版本：0.05 之前的已发布版本/提交在其发布时以 MIT License 提供。MIT 许可不可撤销，已获得的旧副本仍可按 MIT 使用；0.05 起的新版本及后续提交以 GPL-3.0-only 发布。

## 许可证 / License

**本项目采用 GNU General Public License v3.0（GPL-3.0-only）**，完整且未经修改的许可证全文见根目录 [`LICENSE`](LICENSE)。

- 新增与修改的 Android 原生代码：`Copyright (C) 2026 I90hou and TimelineVoyager Android contributors`，以 `GPL-3.0-only` 发布；每个 Kotlin 源文件头部带有 SPDX 与版权标记，详见 [`NOTICE`](NOTICE)。
- 上游原文与灵感来源的 MIT 版权声明完整保留在 [`licenses/`](licenses/)，未删除或覆盖。
- 第三方依赖、内置地图样式与运行时服务清单见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)；Apache-2.0、BSD-2-Clause、MapLibre、OpenFreeMap、OpenMapTiles 等许可文本见 [`licenses/`](licenses/)。
- 许可证兼容性：MIT、BSD-2-Clause、Apache-2.0 均与 GPL-3.0 兼容，未发现不兼容的第三方依赖。
- **商业使用**：GPL-3.0 允许商业使用。分发本项目或其衍生作品时，请遵守 GPL-3.0 关于版权声明、许可证提供、对应源代码提供等义务；本项目未附加任何禁止商用或与 GPL-3.0 冲突的附加条款。
- 本仓库的说明与清单是工程层面的许可证整理，不构成法律意见。

## 功能

- **直接进入地图，无独立首页**：没有数据时显示空底图和 0 统计；导入后数据保存在 App 私有 SQLite 数据库，下次打开直接进入地图。
- **设置页一级入口**：设置首页平铺「导入导出」一级入口；手动导入、手动导出、导入计划与备份计划集中在同一页面。「清除本机数据」位于设置页最下方、TimeTrek 标志上方。
- **手动导入**：通过系统文件选择器选择一个或多个 GPX / KML / TCX / GeoJSON / JSON / CSV 文件；统一解析后增量合并到本机数据库，按时间戳（毫秒）与 7 位小数坐标在同一来源内去重；不覆盖或删除已有数据。损坏或截断文件会明确提示失败；含无法解析记录的部分文件会提示有效与跳过数量，仅合并有效记录。
- **手动导出格式下拉**：手动导出卡片只保留一个格式下拉（JSON / GeoJSON / GPX / CSV）；选择 JSON 时为完整快照备份，说明会列出待备份条数；其他格式显示对应范围说明；点击「选择位置并导出」后通过系统文件选择器选择保存位置。
- **从 JSON 完整备份恢复**：在「导入导出」选择「从 JSON 完整备份恢复」，系统文件选择器选中备份后先显示预览（导出时间、记录数、类型计数、时间范围、版本与 SHA-256 校验结果）；校验失败不会修改本地数据。确认后自动在 `files/db_backups` 创建并校验 `pre-restore` 数据库备份，再以单事务替换全部点位（保留 `source_id`、`key`、时间、类型、分段与元数据）并核对记录数，失败整体回滚。合法空备份默认拒绝直接清空，需再次确认；旧版 v1 完整备份经结构校验后同样可用于完整恢复（无内嵌校验和），但增量备份会被拒绝恢复。
- **JSON 完整备份**：导出全部点位与地图围栏为 `timelinevoyager-backup` v3 JSON（点位含坐标、时间、名称、精度、海拔、速度、类型、分段、元数据、`sourceId`、`key`；围栏含名称、中心、半径及启停状态；包含 `recordCount` 与 SHA-256 `checksum`）；导出后回读校验成功才显示成功。每次备份生成独立完整快照，不依赖也不维护增量链。
- **旧版 JSON 兼容**：v1 完整/增量 JSON 仍可手动导入或由增量计划合并读取（缺少 `sourceId` 时归为 `backup_v1`），完整恢复入口接受 v2 完整快照（强制 SHA-256 校验）与旧版 v1 完整备份（结构校验），增量备份仅可合并、不能完整替换；0.16 起不再生成增量 JSON。
- **GeoJSON 导出**：导出全部点位为 FeatureCollection（含 `kind` / `segment` / `meta` 等属性），可再次导入。
- **GPX 导出**：导出 GPX 1.1；照片点导出为单点 `photo-location-connection` 轨迹，到访点导出为 `<wpt>`，普通轨迹按相邻分段切分 `<trkseg>`，避免误连线；兼容常见 GPS 软件。
- **CSV 导出**：列与导入器对齐（纬度、经度、ISO 时间、毫秒时间、名称、精度、海拔、速度、类型、分段、元数据），可直接被表格工具打开或再次导入。
- **格式能力评估**：GPX / KML / TCX / GeoJSON / JSON / CSV 支持导入；JSON / GeoJSON / GPX / CSV 支持手动导出与定时备份；KML 仅支持导入（不支持 `gx:Track`），KMZ 与 TCX 导出不在支持范围。
- **本地备份计划与可选导入计划**：通过系统文件夹选择器分别选择导出文件夹与可选的导入文件夹，并持久保存授权，不强制固定目录结构。
  - **备份计划**：定时备份格式通过下拉选择（JSON 完整 / GeoJSON / GPX / CSV）；执行时自动在所选导出文件夹中新建或复用 `TimeTrekBackup` 子文件夹，并按时间生成新文件；JSON 每次生成独立完整快照并校验成功后，才记录成功结果。
  - **导入计划**：默认关闭；选择导入文件夹后自动发现支持的文件并忽略本应用备份子目录与临时文件。全量模式按 JSON 内部导出时间（其他格式按修改时间）选择最新一份文件，时间无法判定时拒绝猜测；文件必须完整解析，替换前自动备份数据库，遇到合法空快照默认不自动清空，需人工确认。增量模式按时间顺序处理尚未导入的文件并追加新点，按 SHA-256 判断文件是否变化，坏文件隔离记录并继续处理后续文件。
  - 两类计划独立，可设置关闭 / 每天 / 每周 / 每月与 24 小时制时间，也可立即导入 / 立即备份 / 保存计划。后台统一使用 WorkManager 非精确调度，系统可能按省电策略适当延后；任务状态分别显示计划时间、实际开始时间、完成时间、结果与失败原因。
- **内置地图样式**：暗色 / 亮色样式 JSON 内置于 App；矢量瓦片、字体与图标来自 OpenFreeMap 公共实例（免 Key，基于 OpenStreetMap / OpenMapTiles）；浏览过的瓦片由 MapLibre 自动缓存。
- **轨迹连线**：默认推荐、严格断线、宽松连城际、全部连线及自定义规则；内置高铁 / 飞机 / 汽车长途例外；没有时间戳的离散点默认独立显示、不与其它点连线。照片定位点与手动到访点永不连线，且不同轨迹分段之间不跨段连线。
- **轨迹展示与统计**：热力图、时间轴回放、年份筛选、更多统计（记录 / 距离 / 活跃天 / 区域、常去地点、最活跃一天等）；底部「热力图」「回放」「全部年份」「更多统计」四个按钮等宽。总里程、每日/年度里程与速度只统计符合连线规则的连续轨迹段，照片点与到访点不计里程和速度。
- **连续轨迹回放**：只回放连续轨迹，过滤孤立点和碎片段、时间断点与异常漂移；照片点/到访点不参与回放；按时间推进并压缩空闲间隔，保持当前缩放，仅在标记接近视野边缘时平滑跟随镜头。
- **H3 六边形热力**：基于 Uber H3 按地图缩放级别自适应选择 Resolution 2–11（全国视图约 3–5、省市 6–8、城区 9、街道/步行 10–11），放大后使用真正更高精度的 H3 单元格；同一连续轨迹在同一网格只计 1 次经过，不同轨迹/日期分别累加；停留时间与经过次数分开统计，长断点与异常跳跃不累计停留，并记录去重后的足迹覆盖网格；高分辨率按当前地图视口聚合并缓存，避免对全部历史点无条件计算。
- **「已探索」全球行政探索地图**：原「行政区」按钮已更名为「已探索」。中国大陆使用 CTAmap v2.0 (2026) 省级/地级/县级边界（CC BY 4.0），其他国家和地区使用离线内置的 Natural Earth 1:10m Admin 1 v5.1.1（Public Domain，4,253 个一级行政单元 / 250 个国家与地区）；香港 18 区、台湾 21 县市、澳门 1 个可靠单元，法国按 18 个大区、英国按 4 个构成国。探索粒度由国家配置驱动：普通省/自治区按地级行政区加省直辖县级单元，直辖市按区县；其他国家默认按一级行政区。探索状态区分未探索、部分探索、完全探索与手动确认（预留）：普通省份里到访一个区县只让所属地级市显示部分探索，不会把整省或地级市误标为完全探索；直辖市区县/省直辖县与国际一级行政区为叶级单元，到访即完全探索。提供概览 / 中档 / 高档三套拓扑一致的细节级别（共享边界清理与简化），按缩放级别和视口懒加载、缓存。地图保持低饱和蓝灰配色、暗/亮主题与现有底部卡片样式，点击区域显示状态、探索层级、到访点数、天数与首末时间；「更多统计」按配置分母显示中国各省探索进度、部分/完全探索数量和已到访的其他国家/地区一级行政区进度，不把父子单元重复计入同一分母。
- **默认取景与地图主题**：多数点位位于中国时，打开应用默认取景为中国国家范围（窄屏适配底部面板）；地图底图与界面均支持亮色/暗色主题，地图服务可选「跟随系统 / 暗色 / 亮色」，默认跟随系统。
- **界面主题**：Wear OS / Material 3 Expressive 风格，大圆角胶囊与底部卡片面板，提供统一的暗色与亮色配色。
- **清除本机数据**：位于设置页最下方、Timeline 标志上方；二次确认后清空本机全部点位、围栏与采样状态，并一并删除数据库外仍可能包含位置信息的应用私有残留（首屏场景快照 `startup_scene_v1.bin`、异常定位日志 `files/gps_tracker/rejected_fixes*.jsonl`、升级/恢复前数据库备份 `files/db_backups`、诊断日志 `files/logs/tv-*.log`）；清除后回到空数据地图状态；不删除用户通过系统文件选择器已导出的本地文件。
- **数据安全与恢复**：手动导入与增量导入只追加合并、不删除已有数据；全量导入只接受完整解析且零跳过记录的单份文件，替换前自动备份数据库，空快照需人工确认，解析失败、文件未变化或数据库备份失败时保留旧数据；完整恢复先预览校验、创建预恢复备份、事务替换并核对条数；数据库升级前自动备份到应用私有目录 `files/db_backups`（保留最近 6 份，含 `integrity_check` 与 `.sha256`）；所有数据修改入口共用全局互斥锁，失败不会推进成功状态。
- **任务状态面板**：导入计划与备份计划卡片分别显示当前导入/导出文件夹、定时备份格式、计划摘要、下次执行时间、计划时间、开始时间、完成时间与执行结果/失败原因。
- **诊断日志**：隐藏入口，长按设置页底部版本信息打开；记录启动、定时调度与执行、文件选择、导入导出结果与异常信息；日志中的点位坐标已脱敏（经纬度圆整到 2 位小数，约 1 km 网格）；日志保存在本机私有目录，保留最近 7 天并自动清理，可预览、复制并导出为 txt。
- **版权信息**：地图页右下角圆圈 `!` 按钮打开版权说明，保留 `© OpenStreetMap contributors` 署名和 openstreetmap.org/copyright 链接。
- **开源地址**：设置页底部显示 GitHub 入口，点按可直接打开项目仓库。

## 照片 EXIF 坐标导入规范（给 AI / 其他工具）

**`<type>photo-location-connection</type>` 是否通用？** `type` 是 GPX 1.1 的标准元素，但 `photo-location-connection` 这个值**不是通用标准或行业约定**，而是本项目的自定义值。其他工具或 AI 直接导出普通的单点 GPX、或把照片坐标混进连续轨迹，本 App 无法自动判断它们是照片点，会按普通轨迹点处理并可能连线、计入里程。请按下面字段要求输出，或直接把提示词复制给 AI：

- 每张有 GPS 的照片单独输出一条 `<trk>`，其中仅一个 `<trkseg>` 和一个 `<trkpt>`；不要把多张照片放在同一条 `<trk>` / `<trkseg>`，也不要与连续 GPS 轨迹混在同一条 `<trk>`。
- `<trk>` 直接子元素 `<type>` 写 `photo-location-connection`（同时兼容 `photo` / `photo-exif`）；`<trk><name>` / `<desc>` 保留原文件名、相对路径、拍摄时间与来源说明。
- 时区明确时才写 UTC `<time>`（ISO 8601，如 `2019-08-18T06:23:10Z`）；时区不确定时**省略 `<time>`**，用 `photogps:photoTimeLocal`、`photogps:timezoneStatus` 记录本地时间与时区状态，避免被当成 UTC 误算。
- 可保留 `photogps:*` 扩展（`relativePath`、`photoTimeLocal`、`timezoneStatus`、`timeSource`、`kind`、`segmentId` 等）与海拔 `<ele>`；没有 GPS 或坐标为 0,0 的照片跳过。
- 手动到访点用 `<wpt>`；不要与照片混用。其他格式：GeoJSON 使用 `properties.kind = "photo"`（到访点 `"waypoint"`），JSON 使用 `"kind":"photo"`，CSV 增加 `kind` 列填 `photo`，KML 使用 `ExtendedData` 的 `<Data name="kind"><value>photo</value></Data>`。
- 导入后照片点与到访点永久作为离散点：无论两点间速度是否像飞机都不连线，只显示点位并参与热力图、记录数和活跃天，不计入里程、速度和回放；普通 `track` 点（包括旧的无类型 `unknown` 数据）继续按轨迹连线规则处理，飞机 / 高铁 / 汽车例外保留。

### 可直接复制给 AI 的字段要求

```text
请把照片 EXIF 中的 GPS 坐标导出为符合 TimeTrek Android「照片定位点」规范的 GPX 1.1 文件：
1. 只导出带 GPS 的照片；每张照片单独一条 <trk>，每条 <trk> 内仅有一个 <trkseg> 和一个 <trkpt>；照片之间、照片与连续轨迹之间不能混在同一条 <trk> 或 <trkseg> 中。
2. 每条照片 <trk> 的 <type> 写 photo-location-connection（这是本项目的约定值，不是通用标准）；<name> 写“照片定位点 · 原文件名”，<desc> 保留相对路径、拍摄时间（当地）、时区状态、时间来源。
3. 只有时区明确时才写 UTC <time>（ISO 8601，带 Z）；时区不确定时不要写 <time>，改写本地时间到 <photogps:photoTimeLocal> 和 <photogps:timezoneStatus>未确定</photogps:timezoneStatus>。
4. 在 <trkpt><extensions> 中保留 <photogps:relativePath>、<photogps:photoTimeLocal>、<photogps:timezoneStatus>、<photogps:timeSource>、<photogps:kind>photo</photogps:kind>、<photogps:segmentId>（每张照片唯一即可）。
5. 不要输出 <wpt>（手动到访点是另一类离散点）；不要用普通连续 <trk> 输出照片；没有 GPS 或坐标为 0,0 的照片跳过。
6. 如改用 GeoJSON，每个点的 properties 写 "kind":"photo"；CSV 增加 kind 列填 photo；KML 在 ExtendedData 中写 kind=photo。
7. 生成后校验 XML 合法，并报告：照片总数、带时间数量、无时间数量、因无 GPS 跳过的数量。
```

最小示例（每条照片 `<trk>` 结构相同）：

```xml
<gpx version="1.1" creator="PhotoGPS Export" xmlns="http://www.topografix.com/GPX/1/1" xmlns:photogps="urn:photogps:extensions:1">
  <trk>
    <name>照片定位点 · IMG_0001.jpg</name>
    <desc>相对路径: DCIM/Camera/IMG_0001.jpg；拍摄时间（当地）: 2019-08-18 14:23:10；时区状态: 未确定</desc>
    <type>photo-location-connection</type>
    <trkseg>
      <trkpt lat="12.3456789" lon="123.4567890">
        <ele>0.00</ele>
        <extensions>
          <photogps:relativePath>DCIM/Camera/IMG_0001.jpg</photogps:relativePath>
          <photogps:photoTimeLocal>2019-08-18T14:23:10</photogps:photoTimeLocal>
          <photogps:timezoneStatus>未确定</photogps:timezoneStatus>
          <photogps:timeSource>DateTimeOriginal</photogps:timeSource>
          <photogps:kind>photo</photogps:kind>
        </extensions>
      </trkpt>
    </trkseg>
  </trk>
</gpx>
```

> 说明：同一来源内坐标与时间（精确到 7 位小数 / 毫秒）完全相同的记录只保留一条；同一文件内重复记录保留首条有效记录（仅旧 `unknown` 会被非 `unknown` 替换），已入库的轨迹点不会被离散点改写。不同来源的同坐标同时间记录分别保留，避免跨来源静默丢失。

## 隐私说明

- **本地优先**：本 App 没有开发者远程后端、账号系统、广告 SDK、埋点或统计分析；不会上传轨迹数据，也不内置云同步。所有文件导入导出均由用户通过系统文件选择器（SAF）指定本地位置后在本机完成。
- **轨迹数据不会上传**：本地点位、照片定位点、导入文件内容、导入导出计划、任务状态与诊断日志均只保存在本机，不会发送到开发者或任何第三方服务。
- **自动调整地图视野**：应用加载已有轨迹后，可能根据点位分布自动调整地图视野与缩放级别（默认多数点位位于中国时打开即取景中国国家范围）；这是纯本地计算，不会上传点位或将视野发送给地图服务。
- **地图瓦片请求会访问第三方公共服务**：地图浏览会按当前视野向 OpenFreeMap 公共实例（`tiles.openfreemap.org`，及其提供的字体、图标资源）发起 HTTPS 请求；这是使用在线底图所必需的联网访问。
- **地图浏览区域可能被服务提供方推断**：瓦片请求包含当前地图视野对应的瓦片坐标，OpenFreeMap 等服务提供方可能从请求中推断用户正在浏览的地理区域。这不属于上传轨迹数据，但属于使用在线地图时无法完全避免的第三方网络暴露；本 App 不会向地图服务发送本地点位、轨迹或账号信息。
- **降低地图请求暴露**：已浏览过的瓦片会由 MapLibre 自动缓存，减少重复请求；后续可评估离线地图/离线瓦片方案，进一步降低对在线第三方地图服务的依赖与浏览区域暴露。
- **数据存储**：位置数据、导入导出计划、本地文件授权 URI、任务状态与日志仅保存在 App 私有目录与 SharedPreferences；不保存任何 WebDAV 或云服务凭据。`allowBackup="false"`。诊断日志（`files/logs/tv-*.log`，保留 7 天）会记录保存点与被拒定位点，但经纬度已脱敏为 2 位小数（约 1 km 网格），仅用于本机排障与用户主动导出；原始精确坐标仍保存在本机数据库与异常定位日志 `files/gps_tracker/rejected_fixes*.jsonl` 中，不随日志导出；执行「清除本机数据」时一并清除。
- **权限**：
  - `INTERNET`、`ACCESS_NETWORK_STATE`：用于 MapLibre 加载 OpenFreeMap 公共瓦片、字体与图标；不使用网络同步或上传轨迹数据。
  - `ACCESS_FINE_LOCATION`、`ACCESS_COARSE_LOCATION`、`ACCESS_BACKGROUND_LOCATION`：仅在你主动开启「GPS 连续记录」时由定位前台服务采集位置并写入本机数据库；不开启记录或未授权时不采集位置。
  - `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_LOCATION`、`POST_NOTIFICATIONS`：用于 GPS 连续记录的前台服务及常驻通知（Android 13+ 需通知权限才显示通知）；不开启记录不启动前台服务。
  - `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`：仅由设置页「权限与后台」中的电池优化入口在你手动点击后调用系统授权弹窗，用于降低锁屏记录被系统中断的概率；可拒绝。
  - `WAKE_LOCK`、`RECEIVE_BOOT_COMPLETED`：由 WorkManager 合并引入，用于在设备休眠/重启后继续或恢复后台定时任务。
  - `ACCESS_WIFI_STATE`：由 MapLibre SDK 合并引入（网络状态检测）。
  - 不申请存储权限（SAF 不需要）；不申请 `SCHEDULE_EXACT_ALARM`、`USE_EXACT_ALARM` 或任何精确闹钟权限。
- **联网访问**：仅访问 OpenFreeMap 瓦片 / 字体 / 图标服务（HTTPS），不放开明文流量；不访问其他远程服务。
- **仓库隐私审查**：当前仓库跟踪文件中不含真实坐标、设备序列号、服务器地址/账号密码、本机路径或 API 密钥；`local.properties` 已被 `.gitignore` 忽略且未进入 Git 历史；提交作者邮箱为 GitHub noreply 地址。

## 构建 / Building

环境要求：JDK 17、Android SDK（`compileSdk 35`、`buildToolsVersion 36.0.0`、`minSdk 26`、`targetSdk 34`）。

```bash
export JAVA_HOME=/path/to/jdk17
export PATH="$JAVA_HOME/bin:$PATH"

# 单元测试（JUnit + Robolectric，使用临时目录/临时数据库）
./gradlew --no-daemon --console=plain testDebugUnitTest

# Debug APK
./gradlew --no-daemon --console=plain assembleDebug
# 输出：app/build/outputs/apk/debug/app-debug.apk

# Release APK（使用仓库外独立 Release Keystore，配置见下方「Release 签名」）
./gradlew --no-daemon --console=plain assembleRelease
# 按 ABI 分包输出（无 universal APK）：
# app/build/outputs/apk/release/app-arm64-v8a-release.apk
# app/build/outputs/apk/release/app-armeabi-v7a-release.apk
# app/build/outputs/apk/release/app-x86_64-release.apk
# app/build/outputs/apk/release/app-x86-release.apk

# 校验全部 Release APK 的包名、版本号、签名有效性与证书指纹（与仓库外 Keystore 比对）
for apk in app/build/outputs/apk/release/app-*-release.apk; do
  ./tools/verify_release_apk.sh "$apk"
done
```

- GitHub Actions CI（`.github/workflows/android.yml`）在 push / pull request 时运行 `./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug`。

- 仓库已包含 Gradle Wrapper（`gradlew`、`gradle/wrapper/`）与全部构建脚本；`local.properties` 不需要提交，Android Studio 会自动生成，或设置 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 环境变量。
- `licenses/` 目录通过 `app/build.gradle` 的 `sourceSets` 配置自动打入 APK `assets/`，因此安装包内同样携带 GPL-3.0 与第三方许可文本。
- 发布物对应源码：每个 GitHub Release 标签指向与 APK 对应的源码提交，Release 附件同时提供 APK、完整源码归档与许可证文件；任何人都可按 GPL-3.0 条款从对应源码重新构建。

## Release 签名

Release 构建使用独立的发布密钥，不复用 `debug.keystore`，也不会在构建时自动生成新密钥。密钥与口令保存在仓库外，不进入 Git：

- 在仓库外的安全目录保存 `keystore.properties`（建议权限 `600`），包含 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`。
- 在 `local.properties`（已被 `.gitignore` 忽略）中添加 `tv.release.signingProperties=/absolute/path/to/keystore.properties`；也可通过环境变量 `TV_RELEASE_SIGNING_PROPERTIES` 指定同一文件。
- 缺少有效签名配置时，`assembleRelease` 会直接失败并提示原因，不会回退到 debug 签名或临时生成密钥。

> 注意：v0.15 及更早的 Release 使用 debug 证书签名；v0.16 起改用独立 Release 证书，二者签名不同，不能直接覆盖安装。从 v0.15 升级前请先在旧版「导入导出」中导出 JSON 完整备份并验证可读取，卸载旧版后安装 v0.16（或保持同一 Release 证书签名的 v0.17 / v0.18 / v1.0），再通过「从 JSON 完整备份恢复」恢复数据（旧版 v1 完整备份经结构校验后可直接用于完整恢复；增量备份只能手动合并）。请长期离线备份 Release Keystore 与口令；密钥丢失后，将无法再发布可覆盖升级的新版本。

## 使用说明

1. 从 [Releases](https://github.com/I90hou/TimelineVoyager-Android/releases) 下载对应设备 ABI 的 v1.0 APK 安装（Android 8.0 及以上）：
   - 绝大多数近年手机（arm64-v8a）：`TimeTrek-Android-v1.0-arm64-v8a.apk`；
   - 较旧 32 位手机（armeabi-v7a）：`TimeTrek-Android-v1.0-armeabi-v7a.apk`；
   - Android 模拟器：`TimeTrek-Android-v1.0-x86_64.apk`（64 位）或 `TimeTrek-Android-v1.0-x86.apk`（32 位）。
   - 每个 APK 仅包含对应 ABI 的原生库，避免手机安装桌面模拟器架构的冗余库；同一设备只需安装其中一个，版本号均为 `versionCode 20` / `versionName 1.0`，无需也无法在同一设备叠加安装多个 ABI 包。
   - v0.16 起使用独立 Release 证书签名，v0.15 旧版为 debug 证书，不能直接覆盖安装；v0.15 迁移步骤见上方「Release 签名」。
2. 打开 App 直接进入地图。左上角是 `TimeTrek` LOGO，右上角齿轮进入设置；没有数据时显示空地图与 0 统计。
3. 在「设置」中按需配置：
   - **语言**：默认跟随系统，可选「中文」或「English」，切换后立即生效并同步通知文案。
   - **数据**：查看当前记录数、离散点数、来源与时间范围；「导入导出」进入格式导入、手动导出、导入计划与备份计划；「清除本机数据」位于设置页最下方、TimeTrek 标志上方，二次确认后清空本机点位。
   - **地图服务**：内置暗色 / 亮色样式与 OpenFreeMap 公共瓦片，无需 Key，不上传轨迹数据；在线浏览地图时，瓦片请求仍会访问 OpenFreeMap 第三方服务，地图浏览区域可能被服务提供方从请求中推断，详见下方「隐私说明」。
   - **导入导出**：
     - **手动导入**：从系统文件选择器选择一个或多个 GPX / KML / TCX / GeoJSON / JSON / CSV 文件；导入后在相同来源内增量合并，跳过重复记录并提示新增 / 跳过 / 解析失败数量。照片定位点的类型标记与字段规范见下方「照片 EXIF 坐标导入规范」。
     - **手动导出**：通过下拉菜单选择导出格式（JSON / GeoJSON / GPX / CSV）；JSON 为完整快照并显示待备份条数，其他格式显示对应范围说明；点击「选择位置并导出」后由系统文件选择器选择保存位置，写入并回读校验成功后才提示成功。
     - **从 JSON 完整备份恢复**：选择 v2 完整备份（旧版 v1 完整备份也可），先预览导出时间、记录数、类型计数、时间范围与校验结果，确认后自动创建预恢复备份并事务替换全部数据；空备份默认不直接清空，需要再次确认；校验失败或增量备份会被拒绝。
     - **导入计划**：默认关闭；选择导入文件夹后，全量模式按 JSON 内部导出时间（其他格式按修改时间）选择最新一份文件，无法判定时拒绝猜测；替换前自动备份数据库，空快照需人工确认，增量模式逐个处理尚未导入的文件并追加新点，坏文件隔离并继续后续文件；导入计划的频率（关闭 / 每天 / 每周 / 每月）与时间独立设置；页面提供「选择导入文件夹」「立即导入」。
     - **备份计划**：通过下拉菜单选择定时备份格式（JSON / GeoJSON / GPX / CSV）；选择导出文件夹后，执行时自动在文件夹内新建或复用 `TimeTrekBackup` 子文件夹并按时间生成独立新文件；页面提供「选择导出文件夹」「立即备份」。
     - **计划保存与状态**：页面底部提供「保存计划」，并显示下次导入/下次备份时间；任务卡片分别显示计划时间、开始时间、完成时间与执行结果。
   - **诊断日志**：不在设置页显示入口；在设置页底部“TimeTrek · 版本信息”区域长按打开，可查看最近日志、复制或导出 txt。日志记录定时调度、执行结果、导入导出与异常信息。
   - **轨迹连线**：选择预设或自己调整时间间隔、距离、速度阈值，以及高铁 / 飞机 / 汽车例外和无时间戳点的处理方式；保存后地图立即生效。
4. 地图页底部面板：四格概览 + 「热力图」「回放」「全部年份」「更多统计」四个等宽按钮；展开「更多统计」可看区域分布、常去地点等。右下角 `!` 可查看当前底图的版权与署名。
5. 本 App 不包含任何地图 Key、云账号或第三方同步工具绑定；你可以自行选择任意软件与 TimeTrek 配合，并决定文件存放、同步或备份方式。
6. 推荐工作流：
   - **导入**：由任意轨迹软件导出 GPX / KML / TCX / GeoJSON / JSON / CSV 文件，保存到本机任意位置，在「导入导出 → 手动导入」中选择即可增量合并；也可在导入计划中选择一个本地文件夹自动发现最新文件。文件如何到达本机由你自行决定。
   - **备份**：在「导入导出」中手动导出 JSON 完整备份，或设置备份计划定时将 JSON / GeoJSON / GPX / CSV 备份到本地导出文件夹的 `TimeTrekBackup` 子文件夹；每次 JSON 备份均为独立完整快照，可长期保留历史版本。TimeTrek 只在用户选择本地文件夹后写入，不判断也不执行任何同步或上传流程。

## 项目结构

```
.
├─ LICENSE                       GNU GPL-3.0 完整原文（未经修改）
├─ NOTICE                        本项目版权、上游来源与许可证声明
├─ THIRD_PARTY_NOTICES.md        第三方依赖、资源与服务许可证清单
├─ licenses/                     上游 MIT、Apache-2.0、BSD、OpenFreeMap/OpenMapTiles 许可文本
└─ app/
   ├─ build.gradle               版本配置、依赖声明、licenses/ 打包进 APK assets
   └─ src/main/
      ├─ AndroidManifest.xml
      ├─ assets/styles/          内置暗色 / 亮色 MapLibre 样式 JSON
      ├─ java/com/timelinevoyager/app/
      │  ├─ MainActivity.kt      Compose 入口
      │  ├─ TvApplication.kt     应用初始化、日志与调度恢复检查
      │  ├─ WorkScheduler.kt     WorkManager 非精确本地定时调度
      │  ├─ LocalTaskWorker.kt   定时导入/导出执行器与退避重试
      │  ├─ ScheduleChangeReceiver.kt 系统时间/时区变化后重排
      │  ├─ LocalAutoSync.kt     本地 SAF 文件夹导入、手动导出、定时备份、备份标记与状态
      │  ├─ data/                导入解析、导出器、SQLite 存储、设置、数据库备份
      │  ├─ diagnostics/AppLog.kt 诊断日志（7 天自动清理，可导出）
      │  ├─ domain/              H3 热力、轨迹连线规则、统计、回放路径、GeoJSON
      │  └─ ui/                  MapLibre 地图控制器与 Compose 页面
      └─ res/                    图标、主题、颜色
```

## 版权与地图数据

- 地图页右下角 `!` 按钮内保留当前底图的署名和版权链接：`© OpenStreetMap contributors`、`© OpenMapTiles`、`© OpenFreeMap`、ODbL 说明及 <https://www.openstreetmap.org/copyright>。
- OpenMapTiles 样式与 OpenFreeMap 公共瓦片服务的条款归各自提供方所有，请遵守对应服务的使用政策。
- 原项目 TimelineVoyager 的版权与 MIT 许可声明见 [`licenses/TimelineVoyager-Upstream-MIT.txt`](licenses/TimelineVoyager-Upstream-MIT.txt)。

## 免责声明

本项目为个人开源项目，与原始 TimelineVoyager 作者及任何第三方公司无隶属或授权关系；软件按“现状”提供，不附带任何明示或默示担保。许可证条款以根目录 [`LICENSE`](LICENSE) 为准。
