# TimelineVoyager Android v0.16 发布说明（数据安全专项）

版本号：`versionCode 17` / `versionName 0.16`。本版本不新增轨迹采集、地图、热力图或云同步功能，重点是数据安全、备份恢复与自动化测试。

## 主要变更

- **修复备份漏备与增量链风险**：停用依赖 `uploaded` 标记和 rowid 的内部 JSON 增量备份，改为每次生成独立完整快照（新文件名、不覆盖历史快照），删除旧备份、更换导出目录或删除中间文件均不会导致静默漏备份。旧版 v1 与旧增量 JSON 仍可读取合并。
- **完整 JSON 备份 v2**：`timelinevoyager-backup` v2 包含 `exportedAt`、`scope=full`、`recordCount`、SHA-256 `checksum` 及每个点位的全部字段（`sourceId`、`key`、经纬度、时间、名称、精度、海拔、速度、类型、分段、元数据）。导出先写临时文件并回读校验记录数、JSON 结构与摘要，校验成功后才记录成功；失败不覆盖旧备份。
- **完整恢复流程**：新增「从 JSON 完整备份恢复」，先校验并预览导出时间、点数、类型计数、时间范围与完整性，再创建并校验预恢复数据库备份，事务替换并核对记录数，失败回滚。空备份默认保护现有数据，需二次确认；增量备份不能用于完整替换。
- **解析器三态与全量导入保护**：解析结果区分成功、合法空文件、解析失败；GPX / KML / TCX / CSV / GeoJSON / JSON 的截断、损坏或结构错误不再静默成功；含跳过记录的部分导入会提示有效/跳过数量且不能用于全量替换。文本解析设置 48MB 上限，GPX/TCX 流式解析。
- **数据库升级前备份与全局并发控制**：升级前在进程级互斥锁内执行 WAL checkpoint、一致性复制、`PRAGMA integrity_check`、版本/记录数核对与 `.sha256` 生成；备份失败阻止迁移。手动导入、导出、文件夹导入、定时备份、清库、完整恢复统一串行互斥。
- **增量导入与去重**：坏文件按内容指纹记录失败并隔离，不阻塞后续文件、不无限重试；文件身份按 SHA-256 判断，大小与 mtime 相同但内容不同会重新导入。去重限定为同一 `source_id + key`，跨来源同 key 记录并存，重复导入不改写既有轨迹点。
- **测试与 CI**：新增 JUnit + Robolectric 自动化测试套件与 GitHub Actions 工作流（`testDebugUnitTest` + `assembleDebug`）。
- **Release 校验**：新增 `tools/verify_release_apk.sh`，校验 APK 包名、版本号、签名有效性与 Release 证书指纹。

## 升级与签名注意事项

- v0.15 及更早的 Release 使用 **debug 证书**签名；v0.16 起使用**独立 Release Keystore** 签名，二者不能直接覆盖安装。
- 推荐迁移流程：
  1. 在旧版（v0.15）中导出 JSON 完整备份（v1 完整备份，保留全部点位字段）。
  2. 卸载旧版，安装 v0.16（会使用新的独立签名）。
  3. 在 v0.16 的「设置 → 导入导出 → 从 JSON 完整备份恢复」选择该备份并确认恢复；旧版 v1 完整备份经结构校验后可直接完整恢复，恢复前会自动创建预恢复数据库备份。
  4. 恢复完成后建议重新导出一次 v2 完整备份，获得内嵌 `recordCount` 与 SHA-256 校验和。
- 请长期离线保存 Release Keystore 与口令；不要将 `keystore.properties`、`local.properties` 或任何密钥提交到 Git。

## 验证与未覆盖范围

- 已在本地通过：25 项数据安全单元测试、`assembleDebug`、`assembleRelease`，以及 Release APK 包名/版本/签名证书指纹校验（与仓库外 Keystore 一致）。
- 本轮专项约束禁止使用 ADB、真机或模拟器，因此真实 SAF 云盘 Provider、断电/进程被杀恢复、设备重启后 WorkManager 调度与不同 Android 版本的实机行为未验证，需后续在真实环境确认。
- 数据库 schema 保持 v6 未变，历史 v1→v6 迁移路径保留；完整修复细节见仓库外 `TIMELINEVOYAGER_V016_FIX_REPORT.md`。
