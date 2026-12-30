# 东看看实施进度

[实施计划](implementation-plan.md) · [协作与交接](development-guide.md) · [换电脑接续](computer-handoff.md) · [接口](api-contract.md) · [验收清单](decisions.md)

## 当前交接点

- **东看看 1.0.2 家庭短视频列表**　[变更清单](../../openspec/changes/add-nas-short-playlists/tasks.md) · [迁移记录](nas-migration.md)。手机和车机共用列表入口和播放能力。个人账号使用家庭网关，手动配置仅本机。VPS 正式库已核实 1 张列表、70 项及 71 条回执，NAS 私有副本恢复与家庭网关切换均已完成。原 VPS 服务保留，后续编辑按来源独立保存。2026-12-31 用户确认手机与车机的家庭播放列表、跨设备编辑和离线重试通过，家庭 Wi-Fi 播放、短视频切换与续播也已通过。

- **东看看 1.0.1 通用版**　手机和车机共用同一个 APK。运行时检测回环 TCP 绑定网卡的能力，默认走标准路径，仅明确受限时启用兼容。下载器保留原库。见[打包命令](../../tools/nas-probe/README.md#东看看通用版)及[覆盖升级和回归结果](verification/car-nas/README.md)。旧车机版的实车反馈与通用版验证分别记录。

- **车机 NAS 兼容版已整合**　2026-12-30，基线 `4952e50` 与当前工作区的个人账号、家庭来源改动。原兼容包实车确认 IPv6 P2P 和 QUIC 预检成功，用户反馈测试正常。新包复用同一份车机 JNI，个人账号及手动配置均可查看回环自检。见[整合包、实车证据和待验收范围](verification/car-nas/README.md)。车机请覆盖安装，保留原列表与待同步操作。

- **家庭个人账号进行中**　[实施清单](../../openspec/changes/add-home-nas-account-access/tasks.md) · [隔离验证](../../server/nas-access/compatibility.md)。东看看入口、家庭来源和登录界面已接入共享传输模块。1.0.2 通用 Debug 包已通过签名和 ARM64 组网库校验，东看看单测 127 项通过，组网模块标准版与东看看变体各 32 项通过。已试部署 VPS 账号服务与家庭局域网独立网关，两种 JNI 完成模拟器独立凭据测试。2026-12-31 用户确认三端个人账号登录、车机播放及所有者备份授权通过。家庭端授权回执和[实际增量备份](../../openspec/changes/add-home-nas-backup/tasks.md#真机与模拟器验收记录)已核实。单设备撤销、跨账号隔离和切网等组合场景仍需核对。

- **P9.2b 进行中**　基线 `ff649d5`，独立实施会话 `/root/p92b` 与主会话共享工作树。主会话负责入口候选、审查、隔离验证与真实验收。见[提案](../../openspec/changes/blitzwatch-playlist-first-sync/proposal.md)、[任务](../../openspec/changes/blitzwatch-playlist-first-sync/tasks.md)与[报告](verification/p9.2b/README.md)。2026-12-30 已按用户授权开放列表编辑。早期截图的 49 项待办已不代表服务端现状。正式列表和快照已核实，手机与车机当前本机待办仍需分别确认。
- **P9.2a 已归档**　基于 `197021f`，独立实施会话 `/root/p92a` 在共享工作树交付服务配置和隔离验证，主会话审查并部署只读入口，集成 `14ea54a`。见[提案](../../openspec/changes/archive/2026-12-29-blitzwatch-playlist-deployment/proposal.md)、[设计](../../openspec/changes/archive/2026-12-29-blitzwatch-playlist-deployment/design.md)、[任务](../../openspec/changes/archive/2026-12-29-blitzwatch-playlist-deployment/tasks.md)及[站点验收](verification/p9.2a/README.md)。归档时正式空间为空。手机与车机共用只读账号，需先保留车机待办并核对，再安排首传。
- **P9.1 已归档**　基于 `5fe150e`，独立实施会话 `/root/p9_1` 在 `master` 工作树完成 Windows 离线单测兼容与需求复核。主会话审查并集成 `7e06544`。见[提案](../../openspec/changes/archive/2026-12-28-blitzwatch-windows-offline-tests/proposal.md)、[设计](../../openspec/changes/archive/2026-12-28-blitzwatch-windows-offline-tests/design.md)、[任务](../../openspec/changes/archive/2026-12-28-blitzwatch-windows-offline-tests/tasks.md)与[复测报告](verification/p9.1/README.md)。
- **阶段**　P0.1 至 P8.3 全部 19 个工作包已完成本机 Debug 工程验收并归档。见[项目汇总和 20 项实测清单](project-status.md)及[最终报告](verification/p8.3/README.md)。实车与手机已有部分反馈，Release 尚未验证。
- **P5 车机反馈跟进**　用户确认旧包旋转、方控、播放正常。基于 `4f61295` 交换作者与描述字号，统一菜单、队列和双击快加。见[覆盖安装与验证记录](verification/playback-quick-add/README.md)。
- **P8.3 基线**　`fe5d5fb`。实施会话 `01a2b353-7dec-7c12-8390-1adbe56ff007` 使用独立工作树 `6d18/blitz_downloader` 和分支 `bw/p8-3-integration-acceptance`。
- **P8.3**　[提案](../../openspec/changes/archive/2026-12-27-blitzwatch-integration-acceptance/proposal.md) · [矩阵](../../openspec/changes/archive/2026-12-27-blitzwatch-integration-acceptance/acceptance.md) · [设计](../../openspec/changes/archive/2026-12-27-blitzwatch-integration-acceptance/design.md) · [任务](../../openspec/changes/archive/2026-12-27-blitzwatch-integration-acceptance/tasks.md)。在同一 Debug 候选上复核 A01–A43、双应用、弱网、规模和恢复。实车与真机单列。
- **P8.2 基线**　`609c678`。实施会话 `01a2b254-2851-7572-aa9c-bb08d2052f61` 使用独立工作树 `acc3/blitz_downloader` 和分支 `bw/p8-2-settings`。
- **P8.2**　[提案](../../openspec/changes/archive/2026-12-27-blitzwatch-settings/proposal.md) · [设置规范](../../openspec/changes/archive/2026-12-27-blitzwatch-settings/specs/blitzwatch-settings/spec.md) · [设计](../../openspec/changes/archive/2026-12-27-blitzwatch-settings/design.md) · [任务](../../openspec/changes/archive/2026-12-27-blitzwatch-settings/tasks.md)。覆盖 A04、A12、A20、A22、A24、A31、A34、A40 和设置失败恢复。
- **P8.1 基线**　`513ba73`。实施会话 `01a2b1c4-016f-7772-a8de-512021fd989f` 使用独立工作树 `209f/blitz_downloader` 和分支 `bw/p8-1-device-pairing`。
- **P8.1**　[提案](../../openspec/changes/archive/2026-12-26-blitzwatch-device-pairing/proposal.md) · [配对规范](../../openspec/changes/archive/2026-12-26-blitzwatch-device-pairing/specs/blitzwatch-device-pairing/spec.md) · [设计](../../openspec/changes/archive/2026-12-26-blitzwatch-device-pairing/design.md) · [任务](../../openspec/changes/archive/2026-12-26-blitzwatch-device-pairing/tasks.md)。两端核对、单次加密传递、独立只读验证和手动回退。
- **P7.2 基线**　`ff4f139`。实施会话 `01a2b153-461c-70c1-b5f8-208186c344d0` 使用独立工作树 `19d7/blitz_downloader` 和分支 `bw/p7-2-playlist-sync`。
- **P7.2**　[提案](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/proposal.md) · [同步规范](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/specs/blitzwatch-playlist-sync/spec.md) · [连接调整](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/specs/blitzwatch-openlist-connection/spec.md) · [回收站调整](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/specs/blitzwatch-local-playlists/spec.md) · [设计](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/design.md) · [任务](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/tasks.md)。覆盖 A07、A16、A17、A30、A31、A35–A37、A40、A43。
- **P7.1 基线**　`23222f2`。实施会话 `01a2ae88-d3c1-76a1-833b-c16a1ae9b407` 使用独立工作树 `b1c8/blitz_downloader` 和分支 `bw/p7-1-playlist-server`。
- **P7.1**　[提案](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-server/proposal.md) · [服务规范](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-server/specs/blitzwatch-playlist-server/spec.md) · [设计](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-server/design.md) · [任务](../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-server/tasks.md)。覆盖 A07、A17 的服务部分及 A35、A40 相关失败场景。
- **P6.2 基线**　`8d5511f`。实施会话 `01a2ae09-9fc4-7dd3-ac78-dccf57bc08ca` 使用独立工作树 `739c/blitz_downloader` 和分支 `bw/p6-2-offline-management`。
- **P6.2**　[提案](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-management/proposal.md) · [离线管理规范](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-management/specs/blitzwatch-offline-management/spec.md) · [设计](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-management/design.md) · [任务](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-management/tasks.md)。覆盖 A08、A12、A13、A25、A33、A40 的本机部分。
- **P6.1 基线**　`858b96c`。实施会话 `01a2ade0-8cbc-7661-92e6-6e1bf631040a` 使用独立工作树 `68c0/blitz_downloader` 和分支 `bw/p6-1-offline-downloads`。
- **P6.1**　[提案](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-downloads/proposal.md) · [离线规范](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-downloads/specs/blitzwatch-offline-downloads/spec.md) · [设计](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-downloads/design.md) · [任务](../../openspec/changes/archive/2026-12-26-blitzwatch-offline-downloads/tasks.md)。覆盖 A08–A10、A13、A16、A25、A27–A29、A33 的本机部分。
- **P5 基线**　`6f81dec`。实施会话 `01a2ac7c-0284-7f12-9f48-8e6cae95e9a2` 使用独立工作树 `70aa/BlitzDownloader` 和分支 `bw/p5-local-playlists`。
- **P5**　[提案](../../openspec/changes/archive/2026-12-25-blitzwatch-local-playlists/proposal.md) · [本机列表规范](../../openspec/changes/archive/2026-12-25-blitzwatch-local-playlists/specs/blitzwatch-local-playlists/spec.md) · [设计](../../openspec/changes/archive/2026-12-25-blitzwatch-local-playlists/design.md) · [任务](../../openspec/changes/archive/2026-12-25-blitzwatch-local-playlists/tasks.md)。覆盖 A06、A07、A16、A17、A30、A35–A38 的本机部分。
- **P4 基线**　`293c9cb`。实施会话 `01a2ac4f-4905-7742-a866-9ea7366ab9fd` 使用独立工作树 `420f/BlitzDownloader` 和分支 `bw/p4-playback-cache`。
- **P4**　[提案](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-cache/proposal.md) · [缓存与弱网规范](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-cache/specs/blitzwatch-playback-cache/spec.md) · [设计](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-cache/design.md) · [任务](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-cache/tasks.md)。覆盖 A12、A26–A29、A32、A33 的缓存部分，补充 A31、A43 回归。
- **P3.3 基线**　`13ae6d5`。实施会话 `01a2ac18-92a5-7b83-9077-f35ae37b92fa` 使用独立工作树 `34fb/BlitzDownloader` 和分支 `bw/p3-3-queue-history-resume`。
- **P3.3**　[提案](../../openspec/changes/archive/2026-12-25-blitzwatch-queue-history-resume/proposal.md) · [播放队列与续播规范](../../openspec/changes/archive/2026-12-25-blitzwatch-queue-history-resume/specs/blitzwatch-queue-history-resume/spec.md) · [设计](../../openspec/changes/archive/2026-12-25-blitzwatch-queue-history-resume/design.md) · [任务](../../openspec/changes/archive/2026-12-25-blitzwatch-queue-history-resume/tasks.md)。覆盖 A03、A11、A19、A20、A22、A23、A31、A37–A39、A43 的本机部分。
- **P3.2 基线**　`87aaebb`。实施会话 `01a2abe5-f16f-71f0-8c45-d0db2a34532b` 使用独立工作树 `869e/BlitzDownloader` 和分支 `bw/p3-2-playback-controls`。
- **P3.2**　[提案](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-controls/proposal.md) · [控制规范](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-controls/specs/blitzwatch-playback-controls/spec.md) · [设计](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-controls/design.md) · [任务](../../openspec/changes/archive/2026-12-25-blitzwatch-playback-controls/tasks.md)。覆盖 A14、A15、A21、A24、A34 的播放部分。
- **P3.1 基线**　`6f0d32e`。实施会话 `01a2abbe-5a7b-7e13-9eed-e78966d6f445` 使用独立工作树 `0eba/BlitzDownloader` 和分支 `bw/p3-1-video-playback`。
- **P3.1**　[提案](../../openspec/changes/archive/2026-12-25-blitzwatch-video-playback/proposal.md) · [播放规范](../../openspec/changes/archive/2026-12-25-blitzwatch-video-playback/specs/blitzwatch-video-playback/spec.md) · [设计](../../openspec/changes/archive/2026-12-25-blitzwatch-video-playback/design.md) · [任务](../../openspec/changes/archive/2026-12-25-blitzwatch-video-playback/tasks.md)。覆盖 A03、A04、A05、A18、A32 的在线基础部分。
- **P2.2 基线**　`f2c8b32`。实施会话 `01a2ab94-f966-7ab2-bdbb-688d5061b67a` 使用独立工作树 `91dc/BlitzDownloader` 和分支 `bw/p2-2-video-filtering`。
- **P2.2**　[提案](../../openspec/changes/archive/2026-12-25-blitzwatch-video-filtering/proposal.md) · [筛选规范](../../openspec/changes/archive/2026-12-25-blitzwatch-video-filtering/specs/blitzwatch-video-filtering/spec.md) · [首页规范调整](../../openspec/changes/archive/2026-12-25-blitzwatch-video-filtering/specs/blitzwatch-video-home/spec.md) · [设计](../../openspec/changes/archive/2026-12-25-blitzwatch-video-filtering/design.md) · [任务](../../openspec/changes/archive/2026-12-25-blitzwatch-video-filtering/tasks.md)。覆盖 A02、A34、A39、A43 的浏览部分。
- **P2.1 基线**　`93f0c11`。实施会话 `01a2ab64-448f-78c3-9b9b-9cea568f439d` 使用独立工作树 `677d/BlitzDownloader` 和分支 `bw/p2-1-video-home`。
- **P2.1**　[提案](../../openspec/changes/archive/2026-12-25-blitzwatch-video-home/proposal.md) · [首页规范](../../openspec/changes/archive/2026-12-25-blitzwatch-video-home/specs/blitzwatch-video-home/spec.md) · [设计](../../openspec/changes/archive/2026-12-25-blitzwatch-video-home/design.md) · [任务](../../openspec/changes/archive/2026-12-25-blitzwatch-video-home/tasks.md)。覆盖 A01、A39、A41、A42 的浏览部分。
- **P1.2 基线**　`76de90b`。实施会话 `01a2ab3f-5cc8-7462-a2a5-d83bd9604eeb` 使用独立工作树 `b5d1/BlitzDownloader` 和分支 `bw/p1-2-local-library`。
- **P1.2**　[提案](../../openspec/changes/archive/2026-12-25-blitzwatch-local-video-library/proposal.md) · [本机库规范](../../openspec/changes/archive/2026-12-25-blitzwatch-local-video-library/specs/blitzwatch-local-video-library/spec.md) · [连接规范调整](../../openspec/changes/archive/2026-12-25-blitzwatch-local-video-library/specs/blitzwatch-openlist-connection/spec.md) · [技术设计](../../openspec/changes/archive/2026-12-25-blitzwatch-local-video-library/design.md) · [任务](../../openspec/changes/archive/2026-12-25-blitzwatch-local-video-library/tasks.md)。覆盖 A17、A41、A42 的资料部分。
- **P1.1 基线**　`6005f4b`。实施会话 `01a2a7cb-38f1-7f10-9849-bc83700694d4` 使用独立工作树 `4695/BlitzDownloader` 和分支 `bw/p1-1-openlist`。
- **P1.1**　[提案](../../openspec/changes/archive/2026-12-25-blitzwatch-openlist-connection/proposal.md) · [连接规范](../../openspec/changes/archive/2026-12-25-blitzwatch-openlist-connection/specs/blitzwatch-openlist-connection/spec.md) · [技术设计](../../openspec/changes/archive/2026-12-25-blitzwatch-openlist-connection/design.md) · [任务](../../openspec/changes/archive/2026-12-25-blitzwatch-openlist-connection/tasks.md)。实施任务 **16 / 16**。交付 `71138a6`，详见[验收与双端截图](verification/p1.1/README.md)。覆盖 A17、A25 的连接部分，Room、列表服务和扫码配对分别留给 P1.2、P7、P8。
- **P0.3 基线**　`d84c70e`。实施会话 `01a2a7a0-873e-7663-9fad-12d4c1e30e4b` 使用独立工作树 `37b3/BlitzDownloader` 和分支 `bw/p0-3-vehicle-playback`。
- **P0.3**　[提案](../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/proposal.md) · [车机播放规范](../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/specs/blitzwatch-vehicle-playback/spec.md) · [技术设计](../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/design.md) · [任务](../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/tasks.md)。实施任务 **15 / 15**。交付 `93b6ba3`，详见[验收报告与截图](verification/p0.3/README.md)。覆盖 A01、A15 部分场景。前台媒体键与直接控制器通过，全局分发未送达。物理旋转与真实按键待上车验证。
- **P0.2 基线**　`b2dd806`。实施会话 `01a2a782-dd7c-7362-a11a-863220c028b0` 使用独立工作树 `a3c7/BlitzDownloader` 和分支 `bw/p0-2-cloud-contract`。
- **P0.2**　[提案](../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/proposal.md) · [公开协议规范](../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/specs/cloud-catalog-v1/spec.md) · [技术设计](../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/design.md) · [任务](../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/tasks.md)。实施任务 **14 / 14**。交付 `657c8d2`，详见[验收报告](verification/p0.2/README.md)。本地字节校验及视频候选读取已验证，实际网盘连接与入库仍待后续实施。
- **P0.1 基线**　`3ba3920`。实施会话 `01a2a757-8a23-7c82-a822-518db4684cda` 使用独立工作树 `6c2a/BlitzDownloader` 和分支 `bw/p0-1-foundation`。
- **P0.1**　[提案](../../openspec/changes/archive/2026-12-24-blitzwatch-foundation/proposal.md) · [应用外壳](../../openspec/changes/archive/2026-12-24-blitzwatch-foundation/specs/blitzwatch-app-shell/spec.md) · [公共设计系统](../../openspec/changes/archive/2026-12-24-blitzwatch-foundation/specs/shared-compose-design-system/spec.md) · [设计](../../openspec/changes/archive/2026-12-24-blitzwatch-foundation/design.md) · [任务](../../openspec/changes/archive/2026-12-24-blitzwatch-foundation/tasks.md)。实施任务 **19 / 19**。已归档并同步[应用外壳](../../openspec/specs/blitzwatch-app-shell/spec.md)与[共享设计系统](../../openspec/specs/shared-compose-design-system/spec.md)正式规范。
- **P0.1 验证范围**　[验收报告与截图](verification/p0.1/README.md)。双应用构建、8 项 JVM 测试、4 项 Android 14 模拟器测试和下载器四组视觉对照通过。实体手机、实车及真实媒体尚未验证。

## 工作包登记

主会话更新此表。“待实施”表示已具备变更文档，“待规划”表示只有工作包。随后依据实际证据更新为实施中、待复核、需修正、已集成或已归档。有阻塞时另记原因和可继续的工作。空白标记“—”表示尚未分配或产生。

| 编号 | 交付 | 状态 | OpenSpec 变更 | 实施会话 / 分支 | 交付提交 / 验证 |
| --- | --- | --- | --- | --- | --- |
| P0.1 | 工程与设计系统 | 已归档 | `blitzwatch-foundation` | `01a2a757` / `bw/p0-1-foundation` | `8ff442a` · [验收通过](verification/p0.1/README.md) |
| P0.2 | 公共 v1 协议 | 已归档 | `blitzwatch-cloud-contract` | `01a2a782` / `bw/p0-2-cloud-contract` | `657c8d2` · [验收通过](verification/p0.2/README.md) |
| P0.3 | 旋转、按键、样片验证 | 已归档 | `blitzwatch-vehicle-playback-probe` | `01a2a7a0` / `bw/p0-3-vehicle-playback` | `93b6ba3` · [工程验收](verification/p0.3/README.md) |
| P1.1 | OpenList 手动配置 | 已归档 | `blitzwatch-openlist-connection` | `01a2a7cb` / `bw/p1-1-openlist` | `71138a6` · [工程验收](verification/p1.1/README.md) |
| P1.2 | Room 视频库 | 已归档 | `blitzwatch-local-video-library` | `01a2ab3f` / `bw/p1-2-local-library` | `db3c650` · [工程验收](verification/p1.2/README.md) |
| P2.1 | 双端首页 | 已归档 | `blitzwatch-video-home` | `01a2ab64` / `bw/p2-1-video-home` | `b7d59b4` · [工程验收](verification/p2.1/README.md) |
| P2.2 | 筛选、搜索与排序 | 已归档 | `blitzwatch-video-filtering` | `01a2ab94` / `bw/p2-2-video-filtering` | `ed4c805` · [工程验收](verification/p2.2/README.md) |
| P3.1 | 取流与重复播放 | 已归档 | `blitzwatch-video-playback` | `01a2abbe` / `bw/p3-1-video-playback` | `60663b7` · [工程验收](verification/p3.1/README.md) |
| P3.2 | 播放交互与媒体键 | 已归档 | `blitzwatch-playback-controls` | `01a2abe5` / `bw/p3-2-playback-controls` | `5d63ef2` · [工程验收](verification/p3.2/README.md) |
| P3.3 | 队列、历史与续播 | 已归档 | `blitzwatch-queue-history-resume` | `01a2ac18` / `bw/p3-3-queue-history-resume` | `d05ec8e` · [工程验收](verification/p3.3/README.md) |
| P4 | 缓存、预取与弱网 | 已归档 | `blitzwatch-playback-cache` | `01a2ac4f` / `bw/p4-playback-cache` | `b240423` · [工程验收](verification/p4/README.md) |
| P5 | 本机自建列表 | 已归档 | `blitzwatch-local-playlists` | `01a2ac7c` / `bw/p5-local-playlists` | `59eacaf` · [工程验收](verification/p5/README.md) |
| P6.1 | 离线任务 | 已归档 | `blitzwatch-offline-downloads` | `01a2ade0` / `bw/p6-1-offline-downloads` | `f2f5b0b` · [工程验收](verification/p6.1/README.md) |
| P6.2 | 离线管理与空间 | 已归档 | `blitzwatch-offline-management` | `01a2ae09` / `bw/p6-2-offline-management` | `cb8df09` · [工程验收](verification/p6.2/README.md) |
| P7.1 | 独立列表服务 | 已归档 | `blitzwatch-playlist-server` | `01a2ae88` / `bw/p7-1-playlist-server` | `a8e9154` · [工程验收](verification/p7.1/README.md) |
| P7.2 | Android 列表同步 | 已归档 | `blitzwatch-playlist-sync` | `01a2b153` / `bw/p7-2-playlist-sync` | `f39f995` · [工程验收](verification/p7.2/README.md) |
| P8.1 | 手机扫码配置 | 已归档 | `blitzwatch-device-pairing` | `01a2b1c4` / `bw/p8-1-device-pairing` | `a8145aa` · [工程验收](verification/p8.1/README.md) |
| P8.2 | 完整设置 | 已归档 | `blitzwatch-settings` | `01a2b254` / `bw/p8-2-settings` | `22e5818` · [工程验收](verification/p8.2/README.md) |
| P8.3 | 综合验收 | 已归档 | `blitzwatch-integration-acceptance` | `01a2b353` / `bw/p8-3-integration-acceptance` | `5a2d36c` · [工程验收](verification/p8.3/README.md) |
| P9.1 | Windows 离线单测兼容与需求复核 | 已归档 | `blitzwatch-windows-offline-tests` | `/root/p9_1` / `master` | `7e06544` · [工程验收](verification/p9.1/README.md) |
| P9.2a | 独立列表服务只读部署与基础联调 | 已归档 | `blitzwatch-playlist-deployment` | `/root/p92a` / `master` | `14ea54a` · [站点验收](verification/p9.2a/README.md) |
| P9.2b | 真实数据首次同步与双端验证 | 已开放列表写入，待首传核验 | `blitzwatch-playlist-first-sync` | `/root/p92b` / `master` | [验收记录](verification/p9.2b/README.md) |

## 专项验证

| 对象 | 待取得的证据 | 当前结果 | 跟进 |
| --- | --- | --- | --- |
| 手机和模拟器 | 日夜截图、布局切换、样片与媒体会话、下载器兼容 | Android 14 模拟器已验证前台按键和控制器。实体手机已[覆盖安装并断网检查入口](verification/playback-quick-add/README.md)，联网与扫码待测 | P0.1、P0.3、P3.2、P8.3 |
| 2020 款汉 EV · DiLink 3.0 | Android 版本、窗口 dp 和密度、物理旋转、横屏回退、按键来源与去重 | 用户反馈 P5 旋转、方控和播放正常。新版及边界场景待停车复测 | P0.3、P3.2、P8.3 |
| OpenList 与索引 | 可读库、实际体积、3,000 / 5,000 / 10,000 条下的导入、筛选和断网重启 | 三档合成数据建库、重开、组合筛选、排序和全量 ID 核对通过。飞行模式重启可恢复授权范围与有效空库。真实站点和车机性能待测 | P1.1、P1.2、P2.2 |
| 播放与存储 | 复播流量、预加载、热点切换、断网顺序、完整离线与空间保护 | P4 已验证合成站点三遍复用、8/24 MB 预加载、断网选片、清理与空间保护。P6.1 已验证独立副本、混合连播和换版保旧，真实热点切换和满额性能待测 | P4、P6、P8.3 |
| 独立服务和配对 | 幂等、冲突、回收站、备份恢复、跨端观看点隔离、热点扫码 | 临时服务与回放 27/27，客户端回环 14/14，双进程回环收发通过。真机光学扫码、真实站点与热点待测 | P7、P8 |

## 交接日志

| 阶段 | 结果 | 后续 |
| --- | --- | --- |
| 准备 | 模块骨架、已定设计、最终首页参照、实施计划、协作约定、接口、进度及 P0.1 规划纳入本地基线 | 进入实施时登记会话标识、工作树、基准与允许修改范围，再执行 P0.1 |
| P0.1 派发 | 授权独立会话实施必要构建改动、公共设计系统、下载器主题和设置行兼容、东看看外壳、偏好、相关测试与文档 | 主会话独立核对构建、模拟器、双端 UI、回归及变更边界 |
| P0.1 验收 | `0d8deac` 实现，`5085cec` 修复 48 dp 触控，`8ff442a` 交接。主会话复测通过后快进合入 | P0.3 校准实车尺寸，后续设备回归留意下载器首次权限弹窗响应 |
| P0.1 归档 | `08b70f1` 同步应用外壳和共享设计系统两份正式规范，归档目录为 `2026-12-24-blitzwatch-foundation` | 两款应用继续独立构建 |
| P0.2 派发 | `b2dd806` 固定公开 v1 协议抽取、下载器兼容接入与东看看只读入口的范围，分配 14 项任务 | 主会话核对原始样例、异常数据、私有恢复边界、两端构建和网页回归 |
| P0.2 验收 | `657c8d2` 已快进集成。两端 Debug 构建、449 项 JVM 测试、网页 6 项与生产构建、16 组独立样本复核通过 | 后续用真实环境验证连接、索引入库及设备表现 |
| P0.2 归档 | `226f522` 验收后归档至 `2026-12-24-blitzwatch-cloud-contract`，同步[公共 v1 正式规范](../../openspec/specs/cloud-catalog-v1/spec.md) | 6 条需求和 14 个场景均已核对 |
| P0.3 派发 | `c622272` 归档 P0.2 后，以 `d84c70e` 派发 15 项任务，覆盖方向、样片、媒体会话与诊断 | 专用模拟器定向测试，主会话复核并独立登记实车缺口 |
| P0.3 验收 | `93b6ba3` 已快进集成。新增开关行共用设置组件。双应用构建、正式包隔离、455 项 JVM 与 14 项 Android 仪器测试通过 | 全局媒体键目标为空，真实方控与物理旋转按[停车实测表](steering-wheel.md)跟进 |
| P0.3 归档 | `ed93b4b` 验收后归档至 `2026-12-24-blitzwatch-vehicle-playback-probe`，同步[车机播放正式规范](../../openspec/specs/blitzwatch-vehicle-playback/spec.md) | 5 条需求和 15 个场景已核对，保留实车待测项 |
| P1.1 派发 | `2408aa7` 归档 P0.3 后，以 `6005f4b` 派发 16 项任务，覆盖网盘身份、选库验证、凭据和双端手动配置 | 独立工作树使用本地合成数据与专用模拟器，主会话复核 6 条需求和 17 个场景 |
| P1.1 验收 | `71138a6` 已快进集成。双应用构建、473 项 JVM、18 项 Android 仪器测试及跨进程离线恢复通过。下载器 KSP 冲突已用独立输出目录复测 | P1.2 接续索引入库和失败回退，实际部署另行验证 |
| P1.1 归档 | `5af5591` 同步[正式规范](../../openspec/specs/blitzwatch-openlist-connection/spec.md)并归档，保留 `063a278` 只读目录修复 | 列目录使用 `refresh=false`。已复跑 CloudMediaResolverTest |
| P1.2 派发 | `76de90b` 派发 16 项任务，验证首次建库、版本检查、差量写入和回滚 | 主会话复核三档规模、离线重开和双端状态，保留真实部署待测项 |
| P1.2 验收 | `db3c650` 快进集成。16/16 项任务完成，58 项 JVM、24 项设备测试和两阶段跨进程恢复通过，详见[验收报告与截图](verification/p1.2/README.md) | P2.1 接入视频卡片和封面 |
| P1.2 归档 | `6e58476` 同步[本机视频库](../../openspec/specs/blitzwatch-local-video-library/spec.md)及[连接规范](../../openspec/specs/blitzwatch-openlist-connection/spec.md) | P2.1 启用下载器对应签名，保留独立包名 |
| P2.1 派发 | `93f0c11` 派发 15 项任务，使用专用模拟器、合成资料及回环站点 | 主会话复核日夜布局、真实取图、断网复用、刷新锚点与大库分页 |
| P2.1 验收 | `b7d59b4` 快进集成。15/15 项任务、61 项 JVM、34 项设备测试与两阶段离线恢复通过，见[报告和双端日夜截图](verification/p2.1/README.md) | P2.2 接入筛选、搜索与排序。真实站点及实车待测 |
| P2.1 归档 | `37f8058` 同步[双端首页正式规范](../../openspec/specs/blitzwatch-video-home/spec.md)并归档 | 保留分页、封面、断网浏览和位置恢复 |
| P2.2 派发 | `f2c8b32` 派发 16 项任务，验证筛选、搜索与排序 | 主会话复核两份增量规范、组合计数与完整 ID、排序重启、已看隔离和双端交互 |
| P2.2 验收 | `ed4c805` 快进集成。16/16 项任务、62 项 JVM、44 项设备测试和跨进程排序恢复通过，详见[报告与截图](verification/p2.2/README.md) | P3.1 接入正式点播和完整有序结果。已看写入留待播放历史阶段 |
| P2.2 归档 | `7ba7c5c` 同步[筛选](../../openspec/specs/blitzwatch-video-filtering/spec.md)与[首页](../../openspec/specs/blitzwatch-video-home/spec.md)正式规范 | 已归档，P3.1 复用完整结果与本机授权范围 |
| P3.1 派发 | `6f0d32e` 派发 16 项任务，使用本机回环站点与合成样片 | 主会话复核点播、取流、遍数、过期重取和前后台行为 |
| P3.1 验收 | `60663b7` 快进集成。16/16 项任务、74 项 JVM 和 52 项模拟器测试通过，详见[报告与截图](verification/p3.1/README.md) | P3.2 完善播放页、手势、焦点与媒体键。真实网盘、音轨和实车按键待测 |
| P3.1 归档 | `abbb44b` 同步[正式播放规范](../../openspec/specs/blitzwatch-video-playback/spec.md) | 已归档，P3.2 沿用现有前台播放与队列 |
| P3.2 派发 | `87aaebb` 派发 16 项任务，限定专用模拟器与合成视频 | 主会话复核手势、画面、媒体命令和焦点恢复 |
| P3.2 验收 | `5d63ef2` 快进集成。16/16 项任务、82 项 JVM 和 61 项模拟器测试通过，详见[报告与截图](verification/p3.2/README.md) | 前台按键和控制器均可切片，全局分发未送达。P3.3 负责队列、历史与续播 |
| P3.2 归档 | `774dee6` 同步[播放交互与媒体控制规范](../../openspec/specs/blitzwatch-playback-controls/spec.md) | 已归档，实车按键路由待验证 |
| P3.3 派发 | `13ae6d5` 派发 19 项任务，限定合成视频与专用模拟器 | 主会话复核迁移、轮序、观看判定和恢复清理 |
| P3.3 验收 | `d05ec8e` 快进集成。19/19 项任务、东看看及公共模块 87 项 JVM、下载器 420 项 JVM、74 项模拟器测试通过。跨进程恢复原轮序和第 2 遍 520 ms 暂停位置，详见[报告与截图](verification/p3.3/README.md) | 待归档。真实测试库、实体手机和 DiLink 路由待验证，下一阶段 P4 处理缓存、预取和弱网 |
| P3.3 归档 | `53f4f2c` 同步[播放队列、历史与续播规范](../../openspec/specs/blitzwatch-queue-history-resume/spec.md) | 已归档，P4 保留本机观看与轮序决策 |
| P4 派发 | `293c9cb` 派发 19 项任务，仅使用合成站点与专用模拟器 | 主会话核对逐遍流量、下一条交接、空间保护、断网选片和清理 |
| P4 验收 | `b240423` 快进集成。19/19 项任务、93 项 JVM、89 项模拟器测试通过。主分支合成样片三遍新增网络媒体字节 14,584 / 0 / 0，详见[报告与截图](verification/p4/README.md) | 待归档。真实热点与实车待测，下一阶段 P5 本机自建列表 |
| P4 归档 | `fa1a592` 同步[播放缓存与弱网规范](../../openspec/specs/blitzwatch-playback-cache/spec.md) | 已归档，P5 沿用同版缓存与断网选片 |
| P5 派发 | `6f81dec` 派发 20 项任务，限定合成站点与专用模拟器 | 主会话核对本机操作、整表观看点、快加撤销、失效引用及回收站 |
| P5 验收 | `59eacaf` 快进集成。20/20 项任务、93 项 JVM 和 100 项模拟器测试通过。详见[报告与截图](verification/p5/README.md) | 待归档。P6.1 接入离线下载，P7 接入列表服务。可按[换机指南](computer-handoff.md)交接 |
| P5 归档 | 核对验收提交 `fe9129f`，同步[本机列表正式规范](../../openspec/specs/blitzwatch-local-playlists/spec.md)，6 条需求、18 个场景 | P6.1 接入独立离线副本，实车方控与物理旋转仍待验证 |
| P5 换机回归 | 本机已有 `063a278..fe9129f` 全部 34 个提交，连通性通过，未取得原增量包及摘要文件，无需重复导入。JBR 17.0.14、SDK 36、Gradle 8.14.4、Node 26.6.0、OpenSpec 1.13.1 | 按[指南](computer-handoff.md)五项 Debug 回归通过，JVM 76 + 16 + 1 全过，lint 仅既有 OldTargetApi 警告。18 份正式规范严格通过。旧机 100 项模拟器结果未在本机复跑 |
| P6.1 派发 | P5 归档提交 `a2ad9f1`。从 `858b96c` 派发 19 项任务，限东看看模块、Room v5、测试及本变更交接材料 | 主会话复核传输字节、断点、失败保旧、手动排除、混合连播及容量。仅合成数据和本地回环服务，设备验证另行指定专用模拟器 |
| P6.1 验收 | 首交 `088ac86`，退修至 `f2f5b0b`，集成 `4e8447e`。19/19 任务、105 项 JVM 和 114 项模拟器测试通过。见[报告和截图](verification/p6.1/README.md) | P6.2 接续离线页、批量任务和空间管理 |
| P6.1 归档 | 验收提交 `66be2ac`，同步[离线下载正式规范](../../openspec/specs/blitzwatch-offline-downloads/spec.md)，6 条需求、13 个场景 | 保留设备验证边界及真实环境待测项 |
| P6.2 派发 | P6.1 归档 `91435dc`，从 `8d5511f` 派发 19 项任务。仅东看看模块、必要迁移、测试和本变更交接材料。定向设备限本机专用 WatchP61 | 主会话复核离线来源、批量操作、30 天勾选、移除保护和配额。P6.1 验收 APK 留在本机 `build/blitzwatch-p6.1/` |
| P6.2 验收 | 从 `94a6bb5` 退修至 `cb8df09`，修复副本换版导致的过期勾选、确认与返回提示。集成 `3ae2d85`，19/19 项，[Debug 复测和 18 张截图](verification/p6.2/README.md) | JVM 109/109、专用 Android 14 模拟器 123/123、迁移与解码通过。实机、真实网络、满盘及长期压力待测 |
| P6.2 归档 | 验收提交 `8606e05`，同步[离线管理正式规范](../../openspec/specs/blitzwatch-offline-management/spec.md)，5 条需求、14 个场景 | 本地验收包保存在 `build/blitzwatch-p6.2/BlitzWatch-P6.2-debug.apk`。P7.1 接续独立列表服务 |
| P7.1 派发 | P6.2 归档 `38104ed`，从 `23222f2` 派发 19 项任务。仅独立列表服务、测试和变更交接材料 | 使用回环身份替身、合成双端和临时数据库，验证共享授权、重放、冲突、回收与备份恢复。只交付部署说明，不实际部署。Android 同步留给 P7.2 |
| P7.1 验收 | 从 `3d6469b` 退修至 `a8e9154`，集成 `c5f7638`。保护已有备份、合并独立重排、持久化删除代次。19/19 项，[服务验收](verification/p7.1/README.md) | 服务 24/24、独立复测 3/3、Debug 基线 JVM 109/109。未接真实网盘、未部署，Android 同步留 P7.2 |
| P7.1 归档 | 验收提交 `c3c2c95`，同步[列表服务正式规范](../../openspec/specs/blitzwatch-playlist-server/spec.md)，6 条需求、18 个场景 | 服务库与备份格式 2，HTTP v1、操作格式 1。P7.2 从已验收的接口和样例接入 |
| P7.2 派发 | P7.1 归档 `4d8babc`，从 `ff4f139` 派发 22 项任务。独占东看看 Room v7、Android 同步与双端接入和本变更交接材料 | 使用两套隔离状态、合成回环与指定 WatchP61。主会话复核请求重放、换代和冲突、删除周期、离线保护、播放隔离及双端 Debug 证据 |
| P7.2 验收 | 从 `95e6905` 退修至 `f39f995`，集成 `16d465f`。修正改绑隔离、重名恢复、删除回执、分页校验与底部操作。22/22 项，[Debug 复测和 16 张截图](verification/p7.2/README.md) | JVM 115/115、设备 141/141（含回环 12 项）、服务 24+3、六条迁移与解码通过。1 台专用模拟器、2 套逻辑客户端。真机和真实网络待测 |
| P7.2 归档 | 验收提交 `5b5df45`，新增[列表同步正式规范](../../openspec/specs/blitzwatch-playlist-sync/spec.md)，更新手动连接与回收站。8 条需求、25 个场景 | 本地验收包 `build/blitzwatch-p7.2/BlitzWatch-P7.2-debug.apk`。P8.1 接续扫码配对 |
| P8.1 派发 | P7.2 归档 `56e1291`，从 `513ba73` 派发 18 项任务。独占新增 `:core:pairing`、必要构建依赖、下载器扫码发送和东看看接收验证 | 只用合成数据、回环 TLS 与指定 WatchP61。主会话复核双端确认、凭据边界、一次性与超时、切换与手动回退、两个应用 Debug 兼容性。真机光学扫码及热点另测 |
| P8.1 验收 | 从 `0a1f55a` 退修至 `a8145aa`，集成 `8fb0cf6`。修正帧预检、核对码保留、配置读取和权限事件。18/18 项，[双应用 Debug 回归与示例](verification/p8.1/README.md) | JVM 556/556，独立边界 1/1，设备 155/155。下载器既有 32 个 Lint 错误与基线逐项相同。1 台模拟器 2 个进程，真机扫码、热点和实车待测 |
| P8.1 归档 | 验收提交 `a9f1996`，新增[配对正式规范](../../openspec/specs/blitzwatch-device-pairing/spec.md)，5 条需求、15 个场景 | 两款本机 Debug 包保存在 `build/blitzwatch-p8.1/`。P8.2 接续双端设置整合 |
| P8.2 派发 | P8.1 归档 `a814a37`，从 `609c678` 派发 17 项任务。东看看设置总览、导航、偏好和两路同步状态整合 | 主会话复核分项失败恢复、授权隔离、播放与空间一致性、双端日夜和隐藏诊断。仅 Debug、合成数据、本机回环和指定 WatchP61 |
| P8.2 验收 | 初交 `5545efc`，两轮退修 `dc785d2`、`22e5818`，最终集成 `4ca464a`。修正排序静默失败、空间跨页写入和旧用量提前解锁。17/17 项，[Debug 回归与截图](verification/p8.2/README.md) | JVM 136/136，设备 157/157。缓存关闭与更名恢复各另测三轮通过，零跳过。真机、热点和实车待测 |
| P8.2 归档 | 验收提交 `9bc296e`，新增[设置正式规范](../../openspec/specs/blitzwatch-settings/spec.md)，5 条需求、15 个场景 | 本机包 `build/blitzwatch-p8.2/BlitzWatch-P8.2-debug.apk`。P8.3 接续综合 Debug 验收 |
| P8.3 派发 | P8.2 归档 `f2e1b2d`，从 `fe5d5fb` 派发 15 项任务。按 A01–A43 原条件记录同一候选上的结果和证据 | 仅 Debug、合成数据、专用模拟器与本机回环。复核两应用兼容、弱网、三档规模和服务恢复。实体双机与停车实车单列待测 |
| P8.3 验收 | 初交 `bd6910f` 退修，下载器兼容 `889bbf8`，六项补测 `5a2d36c`，候选 `5b44af4`。A01–A43 本机通过，见[综合 Debug 报告](verification/p8.3/README.md) | JVM 561/561，独立边界 1/1，设备 185/185，服务及回放 27/27，网页 6/6。下载器既有 32 条 Lint 错误无新增，真实环境 20 项待测 |
| P8.3 归档 | 验收提交 `b46aa8b`，15/15 项。沿用正式规范，无行为增量。P0.1 至 P8.3 已全部归档 | 两款本机 Debug 包在 `build/blitzwatch-p8.3/`。下一步按[实测清单](project-status.md)取得对应授权与环境后验证，Release 留到最终收尾 |
| P9.1 验收 | `7e06544`，7/7 项。主会话用 `:blitzwatch:testDebugUnitTest --rerun` 独立重跑 105/105，无跳过。定向 5 项已含在总数内。共享协议与设计系统沿用 Gradle 最新结果 17/17 | Debug 构建通过，Lint 0 错误、1 项既有警告。OpenSpec 变更和 24 份正式规范严格校验通过。未改生产实现，20 项实测保留原状态 |
| P9.1 归档 | 验收记录 `478ea1e`，7/7 项完成，未变更正式规范 | P9.2 先确认 OpenList 站点、反代、账号授权、列表数据和备份位置 |
| P9.2a 验收 | `14ea54a`，8/8 项。服务 24/24、独立回放 3/3、安装回退 5/5。正式站点匿名 401、写入拦截 403，原入口响应与基线一致 | 首份空库快照隔离恢复通过。正式写入和设备首传留到 P9.2b。[NAS 迁移条件](nas-migration.md) |
| P9.2a 归档 | 验收提交 `5da58a4`，8/8 项完成，无正式规范增量 | 生产服务保持只读，车机正式首传留到 P9.2b |
| P9.2b 隔离验收 | Debug JVM 105 项、Android 25 项、服务与演练 34 项通过。Lint 0 错误，1 条既有警告 | [正式清单](../../openspec/changes/blitzwatch-playlist-first-sync/first-sync.md)四项待办，保持生产只读。实测前不归档 |
