# Third-Party Notices / 第三方组件与许可证清单

**TimelineVoyager Android（原 TimelineVoyager Android）** 以 **GNU General Public License v3.0 (GPL-3.0-only)** 发布，完整许可证见仓库根目录 [`LICENSE`](LICENSE)。本文件列出项目使用的上游源代码、第三方库、内置资源和运行时服务及其许可证；对应许可证全文保存在 [`licenses/`](licenses/) 目录，并随 APK 一并打包在 `assets/` 中。

> 本项目与原始 TimelineVoyager 作者、MapLibre、Uber、OpenFreeMap、OpenMapTiles 等第三方均无官方隶属或背书关系。

## 1. 上游项目与灵感来源

### TimelineVoyager（上游原项目）

- 仓库：https://github.com/gitstq/TimelineVoyager
- 许可证：MIT License
- 版权声明：`Copyright (c) 2026 TimelineVoyager`
- 许可证原文：`licenses/TimelineVoyager-Upstream-MIT.txt`（与上游 `LICENSE` 保持一致，未修改）
- 与本项目关系：本项目是 TimelineVoyager 的非官方 Android 移植版，早期版本包含其 Web 实现，后续在保留功能与设计思路的基础上用 Kotlin + Jetpack Compose + MapLibre + Uber H3 原生重写。原项目 MIT 许可允许再分发与再许可，MIT 的版权与许可声明已保留。

### google-timeline-visualizer（上游 README 声明的灵感来源）

- 仓库：https://github.com/mahlernim/google-timeline-visualizer
- 许可证：MIT License
- 版权声明：`Copyright (c) 2025 mahlernim`
- 许可证原文：`licenses/google-timeline-visualizer-MIT.txt`
- 与本项目关系：上游 TimelineVoyager 在 README 中声明受该项目启发；本项目未直接包含其源代码，但为尊重来源一并保留其 MIT 声明。

## 2. 本项目代码

- 新增与修改的 Android 原生代码：`Copyright (C) 2026 I90hou and TimelineVoyager Android contributors`
- 许可证：`SPDX-License-Identifier: GPL-3.0-only`
- 每个 Kotlin 源文件头部均带有 SPDX 与版权标记；详细修改记录见 Git 提交历史和 `README.md` 的“来源、修改说明与许可证”章节。

## 3. 随 APK 分发的第三方运行时依赖

| 组件 | 版本 | 许可证 | 用途 / 说明 |
| --- | --- | --- | --- |
| MapLibre Android SDK (`org.maplibre.gl:android-sdk`) | 11.13.5 | BSD-2-Clause | 原生矢量地图渲染、样式解析、瓦片缓存；许可证文本见 `licenses/MapLibre-BSD-2-Clause.txt` |
| MapLibre Android Gestures (`org.maplibre.gl:maplibre-android-gestures`) | 0.0.4 | BSD-2-Clause | MapLibre Android 手势依赖 |
| MapLibre GeoJSON / Turf (`org.maplibre.gl:android-sdk-geojson`, `android-sdk-turf`) | 6.0.1 | Apache-2.0 | MapLibre 的 GeoJSON / Turf 依赖 |
| Uber H3 Android (`com.uber:h3-android`) | 4.6.0 | Apache-2.0 | H3 六边形索引原生库 `libh3-java.so` 与 Java 绑定；https://github.com/uber/h3 、https://github.com/uber/h3-java |
| AndroidX / Jetpack Compose / Material 3 | 见附录 | Apache-2.0 | Activity、Compose UI/Foundation/Material3、Lifecycle、Core 等 |
| AndroidX WorkManager (`androidx.work:work-runtime-ktx`, `work-runtime`) | 2.10.0 | Apache-2.0 | 非精确本地定时任务调度、重试、重启恢复；随库合并 `WAKE_LOCK` / `RECEIVE_BOOT_COMPLETED` |
| AndroidX DocumentFile (`androidx.documentfile:documentfile`) | 1.0.1 | Apache-2.0 | 通过 SAF 访问用户授权的本地文件夹、列出目录、创建 `TimelineVoyagerBackup` 子文件夹与时间戳备份文件 |
| Kotlin stdlib / JetBrains annotations | 2.0.20 / 23.0.0 | Apache-2.0 | Kotlin 运行库与注解 |
| kotlinx.coroutines | 1.9.0 | Apache-2.0 | 协程 |
| OkHttp / Okio | 4.12.0 / 3.6.0 | Apache-2.0 | MapLibre 网络请求传递依赖 |
| Gson | 2.10.1 | Apache-2.0 | MapLibre 传递依赖 |
| Timber | 5.0.1 | Apache-2.0 | MapLibre 传递依赖的日志库 |
| Guava ListenableFuture | 1.0 | Apache-2.0 | AndroidX 传递依赖 |

Apache-2.0 许可证全文见 `licenses/Apache-2.0.txt`。所有运行时 Maven 坐标与版本见下方附录。

<details>
<summary>完整运行时依赖清单（按许可证分组）</summary>

**Apache-2.0**

- `androidx.activity:activity:1.9.3`
- `androidx.activity:activity-compose:1.9.3`
- `androidx.activity:activity-ktx:1.9.3`
- `androidx.annotation:annotation:1.8.2`
- `androidx.annotation:annotation-experimental:1.4.1`
- `androidx.annotation:annotation-jvm:1.8.2`
- `androidx.arch.core:core-common:2.2.0`
- `androidx.arch.core:core-runtime:2.2.0`
- `androidx.autofill:autofill:1.0.0`
- `androidx.collection:collection:1.4.4`
- `androidx.collection:collection-jvm:1.4.4`
- `androidx.collection:collection-ktx:1.4.4`
- `androidx.compose:compose-bom:2024.12.01`
- `androidx.compose.animation:animation:1.7.6`
- `androidx.compose.animation:animation-android:1.7.6`
- `androidx.compose.animation:animation-core:1.7.6`
- `androidx.compose.animation:animation-core-android:1.7.6`
- `androidx.compose.foundation:foundation:1.7.6`
- `androidx.compose.foundation:foundation-android:1.7.6`
- `androidx.compose.foundation:foundation-layout:1.7.6`
- `androidx.compose.foundation:foundation-layout-android:1.7.6`
- `androidx.compose.material:material-icons-core:1.7.6`
- `androidx.compose.material:material-icons-core-android:1.7.6`
- `androidx.compose.material:material-ripple:1.7.6`
- `androidx.compose.material:material-ripple-android:1.7.6`
- `androidx.compose.material3:material3:1.3.1`
- `androidx.compose.material3:material3-android:1.3.1`
- `androidx.compose.runtime:runtime:1.7.6`
- `androidx.compose.runtime:runtime-android:1.7.6`
- `androidx.compose.runtime:runtime-saveable:1.7.6`
- `androidx.compose.runtime:runtime-saveable-android:1.7.6`
- `androidx.compose.ui:ui:1.7.6`
- `androidx.compose.ui:ui-android:1.7.6`
- `androidx.compose.ui:ui-geometry:1.7.6`
- `androidx.compose.ui:ui-geometry-android:1.7.6`
- `androidx.compose.ui:ui-graphics:1.7.6`
- `androidx.compose.ui:ui-graphics-android:1.7.6`
- `androidx.compose.ui:ui-text:1.7.6`
- `androidx.compose.ui:ui-text-android:1.7.6`
- `androidx.compose.ui:ui-unit:1.7.6`
- `androidx.compose.ui:ui-unit-android:1.7.6`
- `androidx.compose.ui:ui-util:1.7.6`
- `androidx.compose.ui:ui-util-android:1.7.6`
- `androidx.concurrent:concurrent-futures:1.1.0`
- `androidx.core:core:1.15.0`
- `androidx.core:core-ktx:1.15.0`
- `androidx.customview:customview:1.0.0`
- `androidx.customview:customview-poolingcontainer:1.0.0`
- `androidx.documentfile:documentfile:1.0.1`
- `androidx.emoji2:emoji2:1.3.0`
- `androidx.fragment:fragment:1.8.2`
- `androidx.graphics:graphics-path:1.0.1`
- `androidx.interpolator:interpolator:1.0.0`
- `androidx.lifecycle:lifecycle-common:2.8.7`
- `androidx.lifecycle:lifecycle-common-java8:2.8.7`
- `androidx.lifecycle:lifecycle-common-jvm:2.8.7`
- `androidx.lifecycle:lifecycle-livedata:2.8.7`
- `androidx.lifecycle:lifecycle-livedata-core:2.8.7`
- `androidx.lifecycle:lifecycle-livedata-core-ktx:2.8.7`
- `androidx.lifecycle:lifecycle-process:2.8.7`
- `androidx.lifecycle:lifecycle-runtime:2.8.7`
- `androidx.lifecycle:lifecycle-runtime-android:2.8.7`
- `androidx.lifecycle:lifecycle-runtime-compose:2.8.7`
- `androidx.lifecycle:lifecycle-runtime-compose-android:2.8.7`
- `androidx.lifecycle:lifecycle-runtime-ktx:2.8.7`
- `androidx.lifecycle:lifecycle-runtime-ktx-android:2.8.7`
- `androidx.lifecycle:lifecycle-viewmodel:2.8.7`
- `androidx.lifecycle:lifecycle-viewmodel-android:2.8.7`
- `androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7`
- `androidx.lifecycle:lifecycle-viewmodel-savedstate:2.8.7`
- `androidx.loader:loader:1.0.0`
- `androidx.profileinstaller:profileinstaller:1.3.1`
- `androidx.savedstate:savedstate:1.2.1`
- `androidx.savedstate:savedstate-ktx:1.2.1`
- `androidx.startup:startup-runtime:1.1.1`
- `androidx.tracing:tracing:1.2.0`
- `androidx.versionedparcelable:versionedparcelable:1.1.1`
- `androidx.viewpager:viewpager:1.0.0`
- `com.google.code.gson:gson:2.10.1`
- `com.google.guava:listenablefuture:1.0`
- `com.jakewharton.timber:timber:5.0.1`
- `com.squareup.okhttp3:okhttp:4.12.0`
- `com.squareup.okio:okio:3.6.0`
- `com.squareup.okio:okio-jvm:3.6.0`
- `com.uber:h3-android:4.6.0`
- `org.jetbrains:annotations:23.0.0`
- `org.jetbrains.kotlin:kotlin-stdlib:2.0.20`
- `org.jetbrains.kotlin:kotlin-stdlib-common:2.0.20`
- `org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.9.10`
- `org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.9.10`
- `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0`
- `org.jetbrains.kotlinx:kotlinx-coroutines-bom:1.9.0`
- `org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0`
- `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.9.0`
- `org.maplibre.gl:android-sdk-geojson:6.0.1`
- `org.maplibre.gl:android-sdk-turf:6.0.1`

**BSD-2-Clause**

- `org.maplibre.gl:android-sdk:11.13.5`
- `org.maplibre.gl:maplibre-android-gestures:0.0.4`

</details>

## 4. 构建工具（不随 APK 分发）

| 工具 | 版本 / 文件 | 许可证 |
| --- | --- | --- |
| Android Gradle Plugin (AGP) | 8.7.3 | Apache-2.0 |
| Kotlin Gradle Plugin | 2.0.0 | Apache-2.0 |
| Gradle Wrapper (`gradlew`, `gradlew.bat`, `gradle-wrapper.jar`) | 仓库内 wrapper | Apache-2.0（脚本头部已保留原版权与 SPDX 声明） |

## 5. 随仓库 / APK 分发的内置资源

- **地图样式 JSON**（`app/src/main/assets/styles/dark/style.json`、`bright/style.json`）：基于 OpenMapTiles / OpenFreeMap 样式体系并修改了数据源与配置。OpenFreeMap 项目代码使用 MIT License；OSM Bright / Positron / Dark Matter 等 OpenMapTiles 样式代码使用 BSD-3-Clause，地图视觉设计使用 CC BY 4.0；地图数据来自 OpenStreetMap（ODbL）。样式源内已保留 `© OpenFreeMap`、`© OpenMapTiles`、`© OpenStreetMap contributors` 署名，App 地图页 `!` 按钮也展示版权说明。参考文本：`licenses/OpenFreeMap-LICENSE.md`、`licenses/OpenMapTiles-LICENSE.md`。
- **中国行政探索边界数据**（`app/src/main/assets/admin/china_admin.bin`，TVADMIN2 容器内的 gzip GeoJSON 分块）：来源为 CTAmap v2.0 (2026) 省级、地级与县级行政区划边界数据，许可证为 Creative Commons Attribution 4.0 International (CC BY 4.0)，DOI：https://doi.org/10.5281/zenodo.22179207 。边界在构建阶段经 `tools/build_admin_boundaries.py` 使用 `coverage_clean` + `coverage_simplify` 按共享边界弧进行拓扑保持的清理与简化，生成概览 / 中档 / 高档三套细节（容差约 0.012° / 0.0025° / 0.0008°，坐标保留 5 位小数），仅用于静态离线边界展示，不作为测绘或行政界线依据。许可证文本见 `licenses/CTAmap-CC-BY-4.0.txt`；App 地图页 `!` 版权说明中展示 CTAmap 署名与许可链接。
- **全球一级行政区边界数据**（`app/src/main/assets/admin/global_admin.bin`，TVADMIN2 容器内的 gzip GeoJSON 分块）：来源为 Natural Earth 1:10m Admin 1 – States, Provinces 与 Admin 0 – Countries，版本 5.1.1（2022），许可证为 Public Domain（公有领域，https://www.naturalearthdata.com/about/terms-of-use/ ）。覆盖 250 个国家/地区共 4,253 个一级行政单元（不含中国大陆，中国大陆由 CTAmap 层级覆盖；不包含 Natural Earth 的 7 个非国家/争议 indeterminate 区域）。法国按 `region_cod` 合并为 18 个大区，英国按 `gu_a3` 合并为 4 个构成国；香港 18 区、台湾 21 县市直接采用 Natural Earth admin-1，澳门仅有 1 个可靠单元（`MO-M`，已在文档中记录为覆盖局限）。数据在构建阶段经 `tools/build_global_admin.py` 使用 `coverage_clean` + `coverage_simplify` 进行拓扑保持的共享边界清理与简化，生成 locate / 低 / 中 / 高三套几何块（容差约 0.015° / 0.03° / 0.008° / 0.002°，坐标保留 5 位小数），仅用于静态离线边界展示，不作为测绘、国界或行政界线依据。**地理数据许可与代码许可分开说明**：本仓库源代码以 GPL-3.0-only 发布，但 CTAmap 数据仍按其 CC BY 4.0 署名要求使用，Natural Earth 数据为 Public Domain，二者均不因软件许可证而改变；如再分发数据请保留对应来源、版本与许可说明。
- **应用图标**：`res/drawable/ic_launcher_foreground.xml` 等为自绘矢量图形，无第三方图片素材。
- **字体**：界面使用 Android 系统字体；地图样式引用的 Noto Sans 字体由 OpenFreeMap 在运行时提供（SIL Open Font License 1.1），未随 APK 再分发。
- **Emoji**：由系统 Emoji 字体渲染，未随 APK 再分发。

## 6. 仅在运行时访问的第三方服务（未随仓库 / APK 再分发）

| 服务 | 说明 |
| --- | --- |
| OpenFreeMap 公共实例 | 提供矢量瓦片、字体与图标资源（`tiles.openfreemap.org`）；使用受其 Terms of Service 约束，见 https://openfreemap.org/tos/ |
| OpenStreetMap 数据 | 地图数据 © OpenStreetMap contributors，ODbL 许可，见 https://www.openstreetmap.org/copyright |
| OpenMapTiles schema | 地图风格/schema 署名 © OpenMapTiles，见 https://openmaptiles.org/ |
| 用户选择的本地文件夹与文件 | 用户通过系统文件选择器（SAF）自主选择的 GPX / KML / TCX / GeoJSON / JSON / CSV 文件夹与文件；App 不内置云服务，不自动上传任何数据 |

## 7. GPL-3.0 兼容性结论

- 上述上游代码（MIT）与第三方库（MIT / BSD-2-Clause / Apache-2.0）均与 **GPL-3.0** 兼容，可组合为 GPL-3.0 衍生作品；未发现 GPL-3.0 不兼容的许可证（如专有禁止再分发、附加非商业限制等）。
- Apache-2.0 的版权、许可与 NOTICE 要求通过保留本文件、`licenses/Apache-2.0.txt` 及许可证全文满足。
- BSD-2-Clause 的二进制分发署名与免责声明要求通过本文件和 `licenses/MapLibre-BSD-2-Clause.txt` 满足。
- MIT 上游声明完整保留在 `licenses/` 下，未删除或覆盖原作者版权声明。
- OpenStreetMap ODbL 与 OpenMapTiles CC BY 4.0 / BSD-3-Clause 的署名要求通过地图样式与 App 内版权按钮满足。
- 本文件是工程层面的许可证整理，不构成法律意见；如用于商业分发，请按 GPL-3.0 条款履行完整 Corresponding Source 与许可证提供义务。
