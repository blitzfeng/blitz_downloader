# 东看看总体架构与代码复用

[模块概览](../README.md) · [产品需求](requirements.md) · [双端 UI](ui.md) · [网盘与同步](sync.md) · [播放与缓存](playback-cache.md) · [验收场景](decisions.md)

当前[工程配置](../../settings.gradle.kts)包含两个应用 `:app` 与 `:blitzwatch`，以及三个公共模块 `:core:designsystem`、`:core:cloud-contract` 与 `:core:pairing`。P0.2 已覆盖本地 v1 字节读取。P1.1 在东看看内部接入 OpenList 授权和只读验证，沿用公共 v1 校验器，凭据与下载器分开。P1.2 起使用东看看独立的 Room 数据库保存已核验的视频资料。P7.1 的[列表服务](../../server/blitzwatch-server/README.md)使用独立 Python 进程和 SQLite，未加入 Android 构建。P7.2 在东看看内部接入列表 HTTP v1，Room 维护本地编辑和服务确认状态。每个库独立拉取和补交，播放和离线状态留在设备。P8.1 通过[配对 v1](api-contract.md)传递临时配置，东看看独立核验并保存。视频库采用本机优先、检查版本、下载完整索引后差量写入 Room 的方案，详见[数据模型和更新流程](data-model.md)。

## 1. 四项架构决定

| 事项 | 选择 | 实施约束 |
| --- | --- | --- |
| 改动原应用的范围 | B · 按需抽取公共代码 | 两个 App 独立安装、运行和升级。保留 BlitzDownloader 现有功能、外观、数据库和 v1 文件兼容性。每次抽取分别验证两个应用 |
| 主题与视觉 | B · 共用组件和样式规范 | 共用 Material Design 3 与 `BlitzTheme`。允许不同品牌色、日夜模式和尺寸配置。原应用继续固定浅色，东看看默认跟随系统，可选深色、浅色 |
| 播放器 | B · 东看看先独立使用 Media3 | 原应用保留现有 `MediaPlayer`。东看看完成实车、弱网和缓存验证后，再评估是否有值得共享的播放能力。此次不迁移原播放器 |
| 列表服务 | A · 同仓库、独立部署 | 在仓库根目录规划 `server/blitzwatch-server/`，使用独立进程和独立 SQLite 数据库，不改 OpenList 内部表，不并入现有校验服务 |

## 2. 工程依赖与共享边界

构建时 `:blitzwatch` 先让 Gradle 配置 `:app`，通过 Android DSL 的 `initWith` 复用对应的 Debug 和 Release 签名配置。两款应用的包名、编译依赖、安装产物、私有数据和运行生命周期仍然独立。该方案依赖同一工程的配置顺序，未来拆仓或启用项目隔离时需统一迁移签名来源。

两个应用分别依赖公共库，应用之间没有 Gradle 依赖。手机可以同时安装两个 App，车机只需安装东看看。卸载或清理一个应用不影响另一个应用的本机数据。

| 模块 | 抽取内容 | 继续由各应用负责 |
| --- | --- | --- |
| `:core:designsystem` · Android Library | 主题、颜色角色、字阶、圆角、间距、通用按钮、输入框、设置行和纯 Compose 弹窗。按页面需求逐步抽取 | 原应用的 XML、Fragment 和业务操作。东看看的车机侧栏、视频卡片、播放控件、列表及离线管理页面 |
| `:core:cloud-contract` · Kotlin Library | v1 展示索引的 `Catalog`、`Item`、`Label`、`Member`、`Ref`、`Digest`，公开完成标记的读取字段和通用校验 | 发布与恢复、私有备份加解密、备份增量依赖留在下载器。东看看自行处理只读连接、索引落库、媒体取址 |
| [`:core:pairing`](../../core/pairing/) · Android Library | 二维码格式、协议版本、临时会话约定、配置消息、校验和错误定义 | 下载器负责扫码、确认和发送。东看看负责展示、接收、验证和保存。手动登录独立可用 |

**抽取主题。** 从 [BlitzTheme](../../app/src/main/java/com/blitz/downloader/ui/theme/BlitzTheme.kt)、[通用弹窗](../../app/src/main/java/com/blitz/downloader/dialog/ComposeDialogFragment.kt)和[设置行](../../app/src/main/java/com/blitz/downloader/ui/SettingsRow.kt)中提取无业务依赖的部分。保留原应用主题入口和默认配色，避免原有 XML 页面与弹窗出现明暗差异。开发公共组件时同步维护[项目 UI 规范](../../docs/ui-design.md)。

**共享媒体库协议。** [公共协议库](../../core/cloud-contract/README.md)提供展示模型和 `CloudV1` 读取入口。`PublicCommit` 仅包含展示所需的发布信息。下载器在 [Protocol.kt](../../app/src/main/java/com/blitz/downloader/cloud/Protocol.kt) 保留完整发布和恢复模型、密钥与私有依赖校验。东看看在整版校验后按原序选取视频。使用同一组[完成标记](../../docs/cloud-v1/commit.json)和[索引样例](../../docs/cloud-v1/catalog.json)验证下载器、东看看与网页的兼容性，既有有效视频库无需重新备份。

**局域网配对。** [下载器](../../app/src/main/java/com/blitz/downloader/cloud/PairingActivity.kt)仅在扫码时使用相机，保留备份存储边界。[东看看](../src/main/java/com/blitzfeng/blitzwatch/ui/ReceiveScreen.kt)仅在接收页前台开启局域网临时会话。每次刷新更换凭据与证书，两端核对后单次传递。本机既有身份校验、建库和列表授权逻辑继续生效，手动配置可独立使用。

**沿用规则，分别实现客户端。** 下载器保留 [WebDAV](../../app/src/main/java/com/blitz/downloader/cloud/WebDav.kt) 写入和恢复能力。东看看参考网页的 [OpenList 登录与取址](../../web/src/openlist.ts)和[筛选排序](../../web/src/catalog.ts)，使用 Kotlin 实现只读客户端。抽取公共模型时不把上传、恢复或文件管理权限带入东看看。依赖版本集中管理，暂不额外拆出网络、数据库或播放器公共模块。

## 3. 东看看内部职责

首版在 `:blitzwatch` 内按职责分包。车机与手机共用数据仓库、业务规则、ViewModel 和播放状态，界面根据窗口及布局设置选择导航、网格与弹层。

| 位置 | 职责 |
| --- | --- |
| `app`、`ui` | 单 Activity、Navigation Compose、页面和公共业务组件。界面发送操作，观察 ViewModel 暴露的 StateFlow。应用级容器统一管理长寿命依赖 |
| `domain`、`data` | 业务模型、筛选和排序规则、OpenList 登录与取址、Room、偏好、数据仓库。区分网盘协议对象、数据库实体和界面状态 |
| `playback` | 统一处理播放命令、队列、遍数、续播、Media3 ExoPlayer、MediaSession、缓存和下一条预加载 |
| `download` | 管理手动和自动离线、排队、断点续传、校验、空间与清理。复用同版播放缓存，完整离线文件独立保存 |
| `sync` | 列表操作、待提交记录、版本与变更位置、冲突处理和回收站。视频库更新与列表同步分别报告结果 |
| `car`、`pairing` | 旋转请求、车机设备差异、按键诊断及配对接收。标准媒体键和页面操作走相同的播放命令，专有适配按[实车结果](steering-wheel.md)决定 |

原应用的 [VideoPlayerActivity](../../app/src/main/java/com/blitz/downloader/activity/VideoPlayerActivity.kt) 和 [CloudVideo](../../app/src/main/java/com/blitz/downloader/cloud/CloudVideo.kt) 依赖下载记录、WebDAV 和自定义分块缓存。东看看沿用分段响应校验、文件一致性和缓存失败降级的经验，独立实现 Media3 数据源。触屏、滑动、方向盘切换共同遵守手动暂停、剩余遍数和预加载取消规则。

## 4. 数据流与持久化

| 数据 | 来源和去向 | 断网或更新失败时 |
| --- | --- | --- |
| 视频库 | 下载器通过 WebDAV 发布 v1 文件。东看看从 OpenList 读取完成标记和展示索引，校验通过后更新本机 Room。首页从本机查询 | 有有效索引就先展示，保留上次可用版本及筛选。没有本机数据时显示连接或重试入口 |
| 视频及封面 | 作品引用按需换取临时地址。播放和预加载共用 Media3 缓存，封面由 Coil 单独缓存。离线任务完成校验后保存持久副本 | 播放按[断网规则](playback-cache.md)选择本地资源，缺失封面用占位图 |
| 自建播放列表 | 本机保存列表变更及待提交操作，由独立服务与其他设备双向同步，服务可另导出列表备份 | 保留本机编辑，恢复后核对并补交。服务故障不阻塞 OpenList 播放 |
| 观看行为 | 首页、各列表观看点、最近临时队列、历史、最近播放和最近成功添加视频的目标由东看看本机独立管理 | 不进入列表同步或列表备份。更新视频资料不重排正在播放的队列 |
| 设置与授权 | 普通偏好采用 DataStore。授权凭据由各应用独立保护。东看看使用车机或手机自己的只读网盘身份，列表编辑权由服务另行授予 | 换站点、账号或库前提示待同步变更，隔离原有数据。配对不传递下载器的备份写入凭据或恢复密钥 |

东看看使用独立的 Room 数据库 `WatchDatabase`，不读取或迁移下载器的 `AppDatabase`。P2.1 起首页按版本分页浏览并独立缓存封面，详见[读取接口](api-contract.md)。文件和数据库分别管理。P4 由 Media3 维护播放缓存片段，P6 再由业务层维护独立离线文件、任务及可用状态。播放缓存默认 3 GB，封面磁盘缓存默认 256 MB。

### 三类标识各有用途

- **作品引用。** 授权库中的字符串作品 ID 用于导航、历史与列表成员。作者和标签按各自的稳定键关联。设备私有记录再按站点、账号及库隔离，共享列表按服务授权空间关联。
- **文件内容。** 在站点、账号和库范围内按文件摘要及大小认定同版内容。标签、说明、所属列表、签名变化不使视频缓存失效。原件内容变化时按[离线更新规则](requirements.md)处理。
- **临时地址。** 仅用于取流或读取资源。地址过期可以重新取址，不写入播放列表，不用作作品、缓存或续播标识。

### 发布与同步的边界

当前 v1 的[标签增量发布](../../app/src/main/java/com/blitz/downloader/cloud/TagDelta.kt)仍生成包含全部已发布作品的展示索引。[发布端](../../app/src/main/java/com/blitz/downloader/cloud/Publication.kt)限制展示索引为 16 MiB，最后写入完成标记。加密标签补丁用于下载器恢复，东看看只读取展示所需资料。列表服务的变更序号只表示共享列表的变化，不能代替视频库版本检查。后续可扩展视频库读取方式，首版不要求发布端提供逐条变化记录，详见[容量测算与备选方案](catalog-capacity.md)。

站点、WebDAV 根路径、OpenList API 和列表服务地址的关系要在配置时核对，兼容反向代理前缀。列表服务独立部署，不代理媒体流。现有[同站部署建议](sync.md)与家庭媒体库直连试验（可选资料 `docs/home-media-storage.md`，不随本基线交付）分别记录。家庭方案仍待实测，两个站点的资料和授权不能假定可以互换。

## 5. 实施与回归

主会话维护整体决策，按阶段准备近期 OpenSpec 变更。独立实施会话按变更范围开发、验证和交接，完成一阶段后再细化后续变更。先抽取主题和公开媒体库协议，尽早验证真实取址、基本播放、竖屏与媒体键。车机暂时不可测时分别记录手机验证结果和待实车项目。

每次抽取公共模块都要回归原应用的对应能力。主题变更验证原 App 浅色页面与弹窗，协议变更验证 v1 发布、标签增量、备份恢复和网页读取。东看看独立验证启动、读库与播放。具体通过条件见[验收场景](decisions.md)。
