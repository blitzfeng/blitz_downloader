# 东看看实施计划

[进度](progress.md) · [开发与交接](development-guide.md) · [接口约定](api-contract.md) · [验收原文](decisions.md)

车机为首要交付目标，手机保留日常使用和先行验证能力。先在同一条路径上打通“手动配置 → 看见真实视频 → 连续播放 → 回到上次位置”，再加入缓存、离线、列表与配对。各阶段用可运行的结果验收，手机或模拟器的结果与实车结论分开记录。

## 交付节点

| 节点 | 需要完成 | 可重复演示的结果 |
| --- | --- | --- |
| 工程与设备验证 | P0.1–P0.3 | 两个 App 共存，车机与手机外壳可切换。读取 v1 样例，播放测试媒体，记录旋转和媒体键事件 |
| Alpha 1 · 在线可用 | 至 P3.3 | 手动登录测试库，按作者、标签和搜索筛选，点播第二条，默认三遍后切换，离开再接续。下载器发布与恢复仍正常 |
| Alpha 2 · 本机可用 | Alpha 1、P4、P5、P6.1、P6.2 | 创建列表并快捷加入，首遍完整缓存后复播不重复取流，断网按队列播放，独立清理临时缓存与离线文件 |
| Beta 1 · 双端联调 | Alpha 2、P7.1、P7.2、P8.1–P8.3 | 手机扫码配置车机或手动配置，两台设备离线编辑后同步、恢复与去重，观看点仍各自独立。交付实车实测结果或明确的待测清单 |

## 工作包和验收

Beta 1 共 19 个工作包，均已归档。首个变更为 [blitzwatch-foundation](../../openspec/changes/archive/2026-12-24-blitzwatch-foundation/proposal.md)。实际变更名、分支和负责人见[进度](progress.md)。A 编号引用 [43 个验收场景](decisions.md)。跨阶段场景在满足全部条件后才能通过。

| 编号 | 交付内容和边界 | 依赖 | 主要验收 |
| --- | --- | --- | --- |
| P0.1 | 工程初始化与公共设计系统。共享主题、设置行，东看看独立启动、双端空态与布局外观设置 | 初始基线 | A01、A24、A34 的布局与主题部分，下载器浅色回归 |
| [P0.2](../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/proposal.md) | 提取 `:core:cloud-contract` 的 v1 公开模型与校验。下载器保留私有恢复和发布流程 | P0.1 | 原库无需重备份。样例、混合索引、损坏引用、标签增量与恢复兼容 |
| [P0.3](../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/proposal.md) | 车机技术验证。用授权样片验证 Media3、竖屏请求、横屏回退、MediaSession 与按键诊断 | P0.2 | A01、A15 部分，[实车验证表](steering-wheel.md)。没有实车时记录未测项 |
| [P1.1](../../openspec/changes/archive/2026-12-25-blitzwatch-openlist-connection/proposal.md) | OpenList 手动登录、只读库发现与选择、连接检查、凭据保护和换库隔离 | P0.3 工程结果 | A17、A25 部分，单库、多库、无发布、会话失效和地址前缀 |
| [P1.2](../../openspec/changes/archive/2026-12-25-blitzwatch-local-video-library/proposal.md) | 独立 Room 库，检查发布版本、完整索引校验、本机差量事务和失败回退 | P1.1 | A17、A41、A42，首建、同版跳过、仅改标签、损坏与中断 |
| [P2.1](../../openspec/changes/archive/2026-12-25-blitzwatch-video-home/proposal.md) | 双端高保真首页，真实封面、发布日期、空态、刷新和滚动恢复 | P1.2 | A01、A39、A41、A42 对应部分，按[六张参考图](ui.md#home)核对 |
| [P2.2](../../openspec/changes/archive/2026-12-25-blitzwatch-video-filtering/proposal.md) | 作者、标签、关键词、网盘标志、已看与排序，车机侧栏和手机弹层，生成有序结果 | P2.1 | A02、A34、A39、A43，先用测试记录验证已看筛选 |
| [P3.1](../../openspec/changes/archive/2026-12-25-blitzwatch-video-playback/proposal.md) | 正式 Media3 取流、点播、手动上下条、全局遍数、失败与前后台处理 | P2.2 | A03–A05、A18、A32，点播直达，签名失效可恢复 |
| [P3.2](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-controls/proposal.md) | 播放页控件、左右定位、上下切片、完整与填充、焦点和统一媒体键分发 | P3.1 | A14、A15、A21、A24、A34，音频中断和常亮 |
| [P3.3](../../openspec/changes/archive/2026-12-25-blitzwatch-queue-history-resume/proposal.md) | 队列快照、随机、列表循环、首页与临时队列续播、历史和详情 | P3.2 | A03、A11、A19、A20、A22、A23、A31、A37–A39、A43 的本机部分 |
| [P4](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-cache/proposal.md) | Media3 共用缓存、下一条完整预加载、弱网调度、断网候选与安全清理 | P3.3 | A12、A26–A29、A32、A33，先测缓存，离线混合队列在 P6 回归 |
| [P5](../../openspec/changes/archive/2026-12-25-blitzwatch-local-playlists/proposal.md) | 本机自建列表、快加与撤销、整表观看点、失效引用、待同步操作和本机删除状态 | P3.3 | A06、A07、A16、A30、A35–A38，服务确认前不启动回收站倒计时 |
| [P6.1](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-downloads/proposal.md) | 手动下载、缓存复用、校验替换、断点恢复、按列表自动离线及手动排除 | P4，自动离线接入依赖 P5 | A08–A10、A13、A16、A25、A27–A29、A33 |
| [P6.2](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-management/proposal.md) | 离线页与空间管理，分项清理、更新、移除、批量重试 | P5、P6.1 | A08、A12、A13、A25、A33、A40，播放中清理、不同设备配额 |
| [P7.1](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-server/proposal.md) | `server/blitzwatch-server/` 独立服务与 SQLite、授权、操作幂等、增量拉取、冲突、30 天回收站和备份 | P3.3，先与 P5 对齐列表契约 | A07、A17 服务部分，拒绝越权，丢响应重发、并发删除、恢复与过期 |
| [P7.2](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/proposal.md) | Android 列表同步，提交与拉取、断点续传、冲突副本、恢复与独立状态展示 | P5、P7.1 | A07、A16、A17、A30、A31、A35–A37、A40、A43，双设备交叉编辑 |
| [P8.1](../../openspec/changes/archive/2026-12-26-blitzwatch-device-pairing/proposal.md) | `:core:pairing`、下载器扫码发送、东看看接收和独立验证，保留手动登录 | P1.1、P7.2 | 一次性配对、过期、取消、错误设备、热点隔离与重新配置 |
| [P8.2](../../openspec/changes/archive/2026-12-27-blitzwatch-settings/proposal.md) | 汇总网盘、同步、播放、空间、外观、车机设置与诊断入口 | P6.2、P7.2、P8.1 | A04、A12、A20、A22、A24、A31、A34、A40 及失败反馈 |
| [P8.3](../../openspec/changes/archive/2026-12-27-blitzwatch-integration-acceptance/proposal.md) | 综合回归、弱网与规模测试、双端安装联调和实车复测 | P8.2 | 逐项复核 A01–A43、实车专表、两款应用回归与服务备份恢复 |

## P9 联调与收尾

| 阶段 | 工作与验收条件 |
| --- | --- |
| [P9.1](../../openspec/changes/archive/2026-12-28-blitzwatch-windows-offline-tests/proposal.md) | 修复 Windows 测试地址与证书不匹配，复核下载、缓存、蜂窝提示和列表行为。验证默认解析环境下的 Debug 单测、构建和 Lint |
| [P9.2a](../../openspec/changes/archive/2026-12-29-blitzwatch-playlist-deployment/proposal.md) | 部署独立服务及只读入口，核实原有站点、身份拒绝、快照和隔离恢复。见[验收记录](verification/p9.2a/README.md) |
| [P9.2b](../../openspec/changes/blitzwatch-playlist-first-sync/proposal.md) | 本机最近添加目标、放大提示与左置更改。先隔离验收，正式入口保持只读。待停车核对后车机优先首传，验证非空快照、覆盖升级，再接入手机。见[分步验收](verification/p9.2b/README.md) |
| P9.3 | 按[实测清单](project-status.md)分开记录手机、双设备、热点与停车状态下的车机结果，复测反馈修复 |
| P9.4 | 汇总回归与发布风险，最终核对 Release 构建、签名与安装升级 |

## 顺序与并行条件

1. P0 至 P3 按表中顺序推进。车机不在手边时，先完成 P0.3 能做的样片与事件验证，实车结论继续挂账，不能把注入标准媒体键当成方向盘已兼容。
2. Alpha 1 后可并行推进 P4、P5 和 P7.1。主会话先固定列表操作模型、作用域、同步序号、数据库迁移归属和缓存读写边界。并行工作使用不同工作树，各自基于同一已验收提交。
3. P4 完成后可先做 P6.1 手动离线，P5 完成后接入自动离线。P7.2 可与离线管理并行，涉及同一 Room 版本的修改依次集成。P8.3 在合并后的版本上复测。
4. 每个变更交接构建结果、测试数据、截图或日志、已知缺口及提交。主会话复核后更新进度，按 OpenSpec 流程处理验收和归档。未验证功能不标记通过。

## 暂留后续的决定

- P1.2 已用混合样例核对发布协议，首建展示状态，首次成功不提示全量新增。P2.2 与 P3.3 共享已看定义，前台出首帧并实际播放后计入，清历史保留已看。
- 旧版已收到旋转、方控和播放正常的反馈。新版需停车验证按键路由、多窗口、休眠与唤醒。列表服务的备份恢复与[配对 v1](api-contract.md)已在隔离环境验证，真实站点和热点联调列入 P9。
- 车机首版沿用 v1 和 16 MiB 发布上限。扩容、网页列表管理、下载器自动备份、合集及家庭直连试验各自排期。首版不依赖这些工作。
