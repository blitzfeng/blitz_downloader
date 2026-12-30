# P9.2b 真实数据首次同步与双端验证

2026-12-29，基线 `ff649d5`。[变更](../../../../openspec/changes/blitzwatch-playlist-first-sync/proposal.md) · [快加规范](../../../../openspec/changes/blitzwatch-playlist-first-sync/specs/blitzwatch-local-playlists/spec.md) · [任务](../../../../openspec/changes/blitzwatch-playlist-first-sync/tasks.md) · [正式操作清单](../../../../openspec/changes/blitzwatch-playlist-first-sync/first-sync.md)

**2026-12-30 已按用户授权开放正式列表编辑。** 网盘文件权限保持只读。正式验收未通过前本变更保持活动。下方隔离演练独立于本次上线。

## 正式库复核

2026-12-30 读取正式库和最近快照，确认游标 71、1 张列表、70 项、71 条操作回执，快照与正式状态一致。已完成[家庭库离线恢复核对](../../nas-migration.md)。这项复核不证明两台设备都已清空待办。下面的首传记录按当时状态保留。

## 首传与覆盖安装

车机已先覆盖升级，截图显示列表只读、提交 0 条、1 张列表及 49 项待同步操作，用户确认列表内视频正常，手机仍强制停止。待办数不是视频数。使用现有版本首传，无需卸载或降级。

- 核对主机指纹、原站点与部署摘要、唯一账号和库。正式库完整性通过，游标、列表、回执均为 0，原空快照校验通过。
- 受限目录 `/var/backups/blitzwatch/p92b-1i0sgy80/` 保存变更前数据库、快照、只读入口和变更前后站点及授权配置。先切换独立路由，通过 Nginx 语法检查并平滑重载，再仅将原绑定的 `canEdit` 改为 true，进程未重启。
- 主机和公网匿名读取及合法路径匿名提交均为 401，向其他路径提交为 403。主机验证超限 413、非支持编码 400。首页、媒体库、公开设置、WebDAV 与校验服务响应未变。
- 开放后首次复核仍为游标 0。待车机提交后复核本机待办、列表顺序、非空快照及隔离恢复，再让手机加入。异常时按清单撤销列表授权并恢复原入口。

## 开发与审查

- 实施会话 `/root/p92b` 负责 Android 实现、迁移和回归。主会话审查、补充两份 Room 数据库的首传测试、修正表内筛选回归、准备入口候选并集成验收。
- 快加统一使用本机最近成功新增视频的列表。仅有播放、浏览、重复添加、失败、一次向多张表新增或远端编辑时保留原目标。删除后恢复不自动复用。旧包没有可证明的添加记录，首次点左侧“更改”选表并成功添加后才记住。
- Room v8 新增空表 `quick_targets` 和索引。未改变其他 22 张表。执行 `python -X utf8 -B blitzwatch/src/test/migration.py`，v1 至 v7 逐版升级至 v8、重开、外键及 v6→7、v7→8 故障回滚通过。
- Windows Debug 候选通过 apksigner 校验。APK SHA-256 为 `443F92D853DF9D4D5A1A95FB090CABD0768A003ECDAC3C14D01DB344C06A8E94`。未读取车机安装包或实测覆盖安装，签名兼容性仍需现场确认。

## Android 隔离验收

使用 Windows、Android 14 API 34，全新临时 AVD `WatchP92b`。仅将本机临时 TLS 测试端口通过 adb reverse 暴露给该模拟器。两个独立 Room 库代表两份客户端数据。

- `:blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug --offline --max-workers=3` 通过。Debug JVM 105/105，零跳过。Lint 0 错误，1 条既有 `OldTargetApi` 警告。未构建 Release。
- `PlaylistTest` 7 项、`VideoQueryTest` 10 项及 `carFirstUploadKeepsPendingAndDeviceTargetsSeparate` 共 18/18。覆盖旧库原有最近播放记录与待办保留、万条列表、事务回滚、账号隔离、多表新增、改存、删除、重开、空快照拉取时不发 POST 及随后只提交一次。第二份库拉取成员不会继承车机的快加目标，两端编辑后分别保留自己的目标。
- Android 用回环身份 `reader` 模拟只读阶段，随后两份库使用同一合成编辑账号。下方服务演练另行覆盖同一账号权限热更新。未模拟真实网盘登录。

### 播放与同步回归

另有 7 个定向用例通过，合计 25 个不同的 Android 用例。各组跨多次运行统计，重复执行不重复计数。按完整方法名复跑，忽略首次截短方法名导致的零用例结果。

- `automaticSourcesAfterMissedCycle` 和 `lateLocalDeleteKeepsExplicitChoicesButRemoteCycleResets` 验证本机已重新选择的目标能跨延迟回执保留，远端删除后再恢复则清除。
- `tapDelayHideAndSheet`、`p5ManageAndOrder`、`p5ResumeAndFilteredSources` 和 `p5QuickChangeAfterCutAndRecycle` 验证无目标、批量添加、五秒到期、筛选播放与快加分离、切片后更改和撤销、重复加入与删除后的选择面板。
- `p92bQuickFeedbackAcrossWidths` 在三种宽度下验证“更改”与“撤销”位置及撤销后的归属。长名称两行省略，窄屏时结尾的待同步字样也可能被截断，完整状态可在同步页查看。
- 首轮软件渲染时截图写盘后错过操作窗口。测试改为截图后先操作再编码，换片流程单独无截图复测。窄屏再次触发前等待上次提示消失，在画面空白区域双击。临时模拟器等比例调整像素尺寸与密度，应用五秒时限未变。调整后的测试包已通过 Debug 编译和 Lint。

下列原始截图来自同一模拟器的 Compose 强制尺寸测试。浅色留白为宿主屏幕未占用区域，渐变色为合成样片。

| [车机 720 dp](quick-720.png) | [手机 360 dp](quick-360.png) | [窄屏 320 dp，字体 1.6 倍](quick-320.png) |
| --- | --- | --- |
| ![车机快加](quick-720.png) | ![手机快加](quick-360.png) | ![大字快加](quick-320.png) |

## 服务演练

在临时目录和 IPv4 回环用合成身份、空库与独立备份验证。服务既有测试 24/24，独立回放 3/3，安装与回退模拟 5/5。[新增演练](rehearsal.py)直连及通过 [Nginx 候选](../../../../server/blitzwatch-server/deploy/watch-api-write.nginx) 2/2，通过语法检查。保留 [P9.2a 原只读入口](../../../../server/blitzwatch-server/deploy/watch-api.nginx)。

1. 模拟两个会话共用同一账号。只读时待提交请求被拒绝，游标为 0。仅在临时配置开启编辑。相同操作 ID 重试返回原回执，游标为 1，只有一张表，成员顺序为 C、A、B。
2. 生成非空快照，在全新数据库中恢复，除代次变化外内容一致。第二会话拉取并添加 D，首端只收到一项增量，顺序 C、A、B、D。收紧编辑后再次拒写，游标保持 2。
3. 入口验证匿名 GET 与 POST 返回 401，非提交路径、非法方法或附加查询的 POST 返回 403，不支持的编码和错误正文类型返回 400，超过 4 MiB 返回 413。
4. 本机使用 winget 下载并校验的便携 Nginx 1.31.11。测试仅替换随机回环端口和 Windows 日志路径。未验证正式 Ubuntu Nginx 1.24、HTTPS 站点配置或实际账号权限。正式切换仍须现场检查。

在 `server/blitzwatch-server` 下复测，指定本地 Nginx 可执行文件的绝对路径。未指定时自动跳过反代测试。

```powershell
$env:PYTHONPATH = '.'
$env:P92_NGINX = '本机 Nginx 可执行文件路径'
python -X utf8 -B ../../blitzwatch/docs/verification/p9.2b/rehearsal.py -v
```
