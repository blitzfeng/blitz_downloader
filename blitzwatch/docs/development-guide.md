# 东看看开发与交接指南

[模块约定](../AGENTS.md) · [实施计划](implementation-plan.md) · [进度](progress.md) · [接口](api-contract.md) · [换电脑接续](computer-handoff.md)

## 主会话和实施会话

用户已授权当前主会话统一管理东看看相关实施会话。P0.1 的准备基线为 `3ba3920`。进入实施后，主会话按工作包创建或复用实施会话、下达范围、检查输出、要求修正并验收。默认一个变更由一个实施会话负责，必要时另做只读审查。授权限于东看看与其必要的公共改造，不包含远程推送、生产部署或对真实媒体的删除操作。

| 工作 | 主会话 | 实施会话 |
| --- | --- | --- |
| 开始前 | 选依赖已满足的工作包，准备近期 OpenSpec，登记基准、范围和验收条件 | 确认路径、分支、任务和已有改动，对照文档复述交付边界 |
| 开发中 | 协调接口与共享文件，处理产品歧义，检查阻塞和回归风险 | 按任务实施、测试、逐条更新本变更的 `tasks.md`，报告范围外依赖 |
| 完成后 | 复核差异、测试与截图，按需退回修正，安排集成、归档和下一包 | 交接可复现结果，标明实际提交或未提交差异、未测项，不自行扩大范围 |

主会话是[进度表](progress.md)的唯一维护者。通过当前环境提供的会话能力进行调度，只有拿到实际会话标识后才登记。上下文中断时从 Git、进度和 OpenSpec 恢复，不靠口头推断某项已完成。没有运行中的工作或已配置的自动化时，不假设会话会持续在后台轮询。

## 工作区和改动边界

- 从仓库根目录执行 `git status --short --branch`、`git rev-parse HEAD`、`git worktree list`。核对交接的基准是否为当前分支祖先。保留已有工作和本机配置，不用全量暂存或重置清理工作区。
- 串行实施可复用干净的独立工作树。并行时主会话给每个变更分配独立工作树和分支，例如 `bw/p0-1-foundation`。若环境只提供同一文件树，安排单一写入者，其他会话只读复核。分支名与工作树以实际登记为准。
- 公共文件一次只分配给一个实施会话。包括 `settings.gradle.kts`、版本目录、共享主题、`WatchDatabase` 版本与迁移、导航入口、协议样例和全局规范。需要共同修改时，先合入前置改动再基于新提交继续，核对迁移链与接口使用者。
- 在干净的集成工作树按依赖顺序复核、合入并执行联合回归。保留未集成分支和失败证据，避免覆盖用户本机的其他改动。

## 每个变更怎样推进

1. **定范围。** 在[实施计划](implementation-plan.md)定位依赖与 A 编号。按需阅读[需求](requirements.md)、[架构](architecture.md)、[数据模型](data-model.md)、[交互稿](ui.md)和相关专项文档。需求变化先同步决策和受影响的变更。
2. **准备。** 主会话检查 `openspec list` 与 `openspec list --specs`，按仓库提案流程形成 proposal、specs、design、tasks。检查 `openspec status --change <变更名>` 和 `openspec validate <变更名> --strict`。规划完成只表示可以进入实施。
3. **派发。** 主会话给出工作包编号、变更名、基准、分支、允许修改的区域、禁止扩展的功能和验收样例。实施会话从 `openspec instructions apply --change <变更名> --json` 读取上下文，按仓库应用流程完成任务。
4. **验证。** 逐组执行验证，勾选有证据支持的任务。状态分为通过、失败和未执行，未执行时写明原因和复测步骤。发现冲突时先回报影响范围，继续无依赖部分。
5. **交接。** 主会话核对差异与任务、复现关键路径，验证通过后记录提交并安排集成。归档时按仓库 OpenSpec 流程同步正式规范，更新进度与指向活动变更的链接。后续会话从已集成提交开始。

## 验证清单

P3.1 已完成[播放任务](../../openspec/changes/archive/2026-12-25-blitzwatch-video-playback/tasks.md)，P3.2 已完成[交互与媒体控制任务](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-controls/tasks.md)。P3.3 已完成[队列、历史与续播任务](../../openspec/changes/archive/2026-12-25-blitzwatch-queue-history-resume/tasks.md)。使用合成站点和专用模拟器，分别记录真实出帧、数据库升级与重开、冷启动、历史清理及跨库隔离。自建列表观看点留给 P5。

P4 已完成[缓存任务](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-cache/tasks.md)，见[流量验收方案](playback-cache.md)。使用合成媒体、受限回环站点和指定模拟器，分别核算分遍媒体字节、预加载、拖动、断网重开和清理。P6 接入正式离线文件与混合队列联调。

P5 已完成[本机列表任务](../../openspec/changes/archive/2026-12-25-blitzwatch-local-playlists/tasks.md)。P5 负责 Room v4、列表编辑和待提交记录。最近实际播放目标和各表观看点保留在本机，服务确认前不启动回收站计时。

P6.1 已完成[离线任务](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-downloads/tasks.md)，见[验收记录](verification/p6.1/README.md)。P6.2 已完成[离线页和空间管理任务](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-management/tasks.md)，见[验收记录](verification/p6.2/README.md)。复用 OfflineRepository 和本机副本读取保护，验证离线队列、批量取消与失败重试、排除记录、配额和分类清理。仅使用合成数据、回环服务与主会话指定的专用模拟器。

P7.1 已按[独立列表服务任务](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-server/tasks.md)和[服务契约](api-contract.md)完成，见[服务验收](verification/p7.1/README.md)。仅限 `server/blitzwatch-server/` 与本变更的任务和验证记录。使用本机回环身份替身、合成双端、可控时钟、临时 SQLite 和临时备份目录。复核双向并发、权限隔离、丢响应重发、快照增量衔接、30 天回收与隔离恢复。交付部署说明，禁止实际部署或接触真实网盘。Android 联调留给 P7.2。

P7.2 已按[Android 同步任务](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/tasks.md)接入[列表服务](../../server/blitzwatch-server/README.md)，见[Debug 验收](verification/p7.2/README.md)。独占东看看 Room v7 迁移、同步流程与双端接入点。使用两套独立客户端状态、合成数据、回环服务和专用模拟器，分别记录实际设备数、逻辑客户端数及回放证据。覆盖两种重连顺序、服务停止与恢复、备份换代、删除周期、重放和观看点隔离。无需改服务、扫码、下载器、公共模块或媒体 v1。

P8.1 已按[扫码配置任务](../../openspec/changes/archive/2026-12-26-blitzwatch-device-pairing/tasks.md)和[配对 v1](api-contract.md)完成，见[双应用验收](verification/p8.1/README.md)。独占新增 `:core:pairing`、必要的模块注册与依赖、下载器浅色发送入口和可选相机权限、东看看接收和验证接入点、相关测试。两款应用均仅构建 Debug。仅用合成账号、不可用截图样例、临时回环 TLS、模拟网盘和指定专用模拟器。不得修改公共主题、媒体 v1、Room、备份格式或服务。分别说明图像解码、回环传递、实际应用接入、真机光学扫码和热点可达性的验证范围。

P8.2 已按[双端设置任务](../../openspec/changes/archive/2026-12-27-blitzwatch-settings/tasks.md)及[接口](api-contract.md)完成设置整合，见[集成验收](verification/p8.2/README.md)。仅限东看看设置、导航、相关状态与测试接入点和本变更交接材料。复核当前库与两路同步、偏好读写异常、播放及空间一致性、日夜布局、返回与 Debug 隐藏检测。仅在专用 WatchP61 使用合成数据与本机回环，P8.1 只需回归入口和手动回退，不启动真实扫码或对外监听。

P8.3 已按[综合验收任务](../../openspec/changes/archive/2026-12-27-blitzwatch-integration-acceptance/tasks.md)逐项回填[验收矩阵](../../openspec/changes/archive/2026-12-27-blitzwatch-integration-acceptance/acceptance.md)。验收沿用正式规范，OpenSpec 声明跳过规范增量。初交后由主会话协调修正下载器自带工具栏页面及兼容测试。见[综合验收](verification/p8.3/README.md)。两应用仅 Debug，普通下载器只构建，设备仅限专用 WatchP61 和隔离包。遇生产代码缺陷向主会话报告复现与影响，缺设备时交付实测清单。

P2.2 按[筛选任务](../../openspec/changes/archive/2026-12-25-blitzwatch-video-filtering/tasks.md)推进。对照车机作者侧栏和手机标签弹层，验证组合计数、离线排序、已看隔离、换库和完整 ID 序列。有 Room 变化时保留旧 schema，验证升级。仅用合成库和指定模拟器。

从 P2.1 起，每阶段仅构建 Debug，禁用会连带打 Release 包的聚合命令。Release 统一到最终收尾。两款应用的 Debug 和 Release 对应复用下载器现有签名。可用 `:app:signingReport :blitzwatch:signingReport` 核对证书，只记录指纹比对结果。P1.2 旧 Debug 包证书不同，不能直接覆盖安装，需先妥善保存重要本机数据。

P2.1 按[首页任务](../../openspec/changes/archive/2026-12-25-blitzwatch-video-home/tasks.md)推进。使用合成数据、回环站点和指定模拟器，对照双端日夜稿，验证真实取图、断网复用、更新位置和大库分页。

下列命令用于相应模块和测试任务落地后。Windows 若 PowerShell 禁用脚本，可直接使用 `openspec.cmd`。

| 改动 | 至少验证什么 |
| --- | --- |
| 东看看基础能力 | `.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:testDebugUnitTest`。有设备时运行 `.\gradlew.bat :blitzwatch:connectedDebugAndroidTest` |
| 公共设计系统 | 两端构建，加 `.\gradlew.bat :app:assembleDebug :core:designsystem:testDebugUnitTest`，检查下载器原设置和弹窗在深色系统中仍为浅色 |
| 页面 | 360 × 800 dp 手机、720 × 1100 dp 车机竖屏、1024 × 600 dp 横屏，深浅两色。320 × 640 dp 强制车机、字体放大、输入法和系统栏作为边界用例。保存设备、密度、系统版本和截图 |
| v1 与 Room | 复用仓库 [commit](../../docs/cloud-v1/commit.json) 和 [catalog](../../docs/cloud-v1/catalog.json) 样例。验证发布、标签增量、备份恢复、网页读取、同版跳过、失败保留旧库及从旧数据库升级 |
| 播放与空间 | 使用获授权测试媒体，分开统计当前作品、下一条、封面和索引流量。三遍、快切、清理、断网和网络恢复对照[缓存方案](playback-cache.md) |
| 列表服务 | 隔离测试账号和临时 SQLite，双设备断网编辑、并发删除和恢复、重复操作、重放增量、越权、备份还原。不得将测试请求发往未授权的生产库 |
| 实车 | 按[媒体键实测](steering-wheel.md)和[验收清单](decisions.md)在停车环境验证。记录真实事件来源、屏幕旋转、唤醒、焦点、网络和可触达性 |

## 首次派发内容

P0.1 交给 `blitzwatch-foundation` 实施会话。允许修改东看看外壳、公共设计系统、下载器主题与通用设置行适配、必要构建配置、UI 规范和该变更任务。按[任务清单](../../openspec/changes/archive/2026-12-24-blitzwatch-foundation/tasks.md)提交证据。媒体协议、真实播放、车机方控、数据库、同步服务和扫码留在后续工作包。本次派发和验收均已完成，后续工作包沿用以上边界划分方式。

## P0.2 派发内容

`blitzwatch-cloud-contract` 按[任务清单](../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/tasks.md)实施。可修改必要的 Gradle 配置、公共协议模块、下载器云端协议适配、东看看只读入口及对应测试和本变更交接材料。三方复用原始 v1 样例，网页只做回归。主会话复核格式兼容、损坏数据拒绝、私有边界和两端构建。本阶段无需设备或真实网盘。后续连接、入库和播放另行派发。

## P0.3 派发内容

`blitzwatch-vehicle-playback-probe` 按[任务清单](../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/tasks.md)实施。可修改东看看及必要版本目录、测试与[实车验证表](steering-wheel.md)，公共样式如需调整先协调。测试版样片只读取仓库现有合成素材。测试仅定向到主会话指定的专用模拟器，实车验证单独记录。主会话复核标准媒体键、控制器、前后台、方向与正式包隔离情况。

P0.3 审查时已协调最小扩展 `:core:designsystem` 的设置行及全局 UI 规范，统一开关与原有行的样式。见[集成验收](verification/p0.3/README.md)。后续验证需继续区分前台按键、控制器、系统全局分发及实车事件。

## P1.2 派发内容

`blitzwatch-local-video-library` 按[任务清单](../../openspec/changes/archive/2026-12-25-blitzwatch-local-video-library/tasks.md)实施。仅限东看看模块代码、测试、构建、Room schema、必要版本目录与交接材料。使用合成账号、回环站点和专用模拟器。主会话核对差量实际写入、旧响应隔离、断网重开和三档规模数据。P2 的封面网格与筛选页面留到后续派发。

## P1.1 派发内容

`blitzwatch-openlist-connection` 按[任务清单](../../openspec/changes/archive/2026-12-25-blitzwatch-openlist-connection/tasks.md)实施。允许修改东看看代码与测试、必要版本目录及变更交接材料。只用隔离的本地模拟服务、合成账号和主会话指定模拟器验证。主会话复核同源代理前缀、只读权限、原始索引校验、令牌保护、迟到结果与双端可用性。保持下载器、网页和 v1 协议不变。

## 交接记录格式

| 字段 | 内容 |
| --- | --- |
| 标识 | 工作包、变更名、会话标识、工作树、分支、基准 → 交付提交或差异 |
| 交付 | 已完成任务、可复现入口、涉及路径、公共接口或迁移变化 |
| 验证 | 命令、结果、设备与网络条件、场景编号、脱敏证据位置 |
| 遗留 | 未完成与未测项、原因、复测步骤、依赖和建议下一步 |
| 主会话复核 | 通过或退回原因、集成提交、归档位置、进度更新时间 |
