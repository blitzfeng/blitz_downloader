# P6.1 离线下载与自动离线交接

变更 `blitzwatch-offline-downloads`，独立工作树 `68c0/blitz_downloader`，分支 `bw/p6-1-offline-downloads`，基准 `858b96ceeb1119e391cd6c9e9252c0244eef6572`。交付提交可在该分支执行 `git rev-parse HEAD` 查看。只改东看看及本变更的任务和验证记录。未推送、部署、接触真实网盘、用户媒体或任何设备。

## 仓库与主机复测

在仓库根目录、JDK 17 和本机已缓存依赖的环境运行。仅 Debug。没有复制本机配置或签名。

```sh
ANDROID_HOME=$HOME/Library/Android/sdk ./gradlew --offline --console=plain --max-workers=3 \
  :blitzwatch:assembleDebug :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug \
  :core:cloud-contract:test :core:designsystem:testDebugUnitTest :blitzwatch:compileDebugAndroidTestKotlin
python3 blitzwatch/src/test/migration.py
swift -module-cache-path /private/tmp/bw61-swift blitzwatch/src/test/decode.swift
openspec validate blitzwatch-offline-downloads --strict
git diff --check
git diff --cached --check
```

- 构建、五项回归及 Android 测试源码编译通过。东看看 88、云端契约 16、设计系统 1，共 105 项 JVM 测试，失败、错误、跳过均为 0。包括 P3 队列、控制、取流，P4 缓存策略和 P5 共享的队列行为。Lint 0 错误、1 条既有 OldTargetApi。首次 KSP 提示嵌入 Asset 不继承其索引，新增表按库与作品复合主键查询。未执行 Android 测试套件，P5 Room 与界面回归仍需设备。
- `migration.py` 在临时 SQLite 数据库用各版 schema 建库，执行 KSP 生成的 AutoMigration SQL。从 v1、v2、v3、v4 分别逐版升至 v5，每步关闭后重开，核对原表字段数据与外键，三张新增表均为空。v4 样本含列表、成员、待同步操作及参数、历史、观看点、轮序和已看。另用生成的 OfflineDao SQL 验证成员、排除和暂停/等待状态。脚本验证 SQL，不覆盖 Android Room 打开时的身份校验。
- `OfflineTest.publishSampleClearCacheAndReopen` 只读仓库的 14,584 字节无声合成样片，禁止网络回调，独立文件校验发布后删除用作缓存的临时文件，重读并比对摘要和全部字节。macOS 上对 `blitzwatch/build/offline-test/published.mp4` 使用 AVFoundation 离线解码出 90 帧。受限沙箱首次无法启动解码器，获准在沙箱外复跑成功。若清理了 build 而测试命中 Gradle 缓存，可单跑 `:blitzwatch:testDebugUnitTest --tests '*OfflineTest.publishSampleClearCacheAndReopen' --rerun-tasks`。主机解码不代替 Media3 出帧。
- OpenSpec 指定变更严格校验和 Git 差异检查通过。没有同步正式规范或归档。

## 验收证据

以下为合成数据、真实文件、主机 SQLite 和 TLS 回环测试。未把策略测试计作 Android 集成实测。

| 场景 | 已验证 | 待设备复测 |
| --- | --- | --- |
| A08 | 清除合成缓存后独立副本可解码。取消任务废弃代次，部分文件不进副本集合。断点以记录与实际长度的较小值恢复 | 清 Media3 缓存和封面，取消另一条，再断网出帧，核对四项占用 |
| A09 | 排除写入后重开，反复查询和新增丙表均不回补，解除后恢复。已取消、已替换、失去来源的回调均被拒绝 | 确认移除、取消移除、手动再下载全流程 |
| A10 | 甲乙表去重，移出、删除、恢复关闭、撤销及失效过滤通过。暂停与等待记录均保留 100 字节，联网只有等待项回队。自动与手动意图合并保留原代次 | 两表快加、撤销、断网重开、热点和蜂窝重连，确认开关不增加同步操作 |
| A13 | 车机 30/10 GB，手机 10/5 GB。沿用系统车载模式或最小宽度 ≥600 dp 的默认判断，不读取强制布局。按 1024³ 字节计。12 GB 剩余、10 GB 预留、0.5 GB 已承诺，再准入 1.5 GB，多 1 字节拒绝。29 GB 加 1 GB 达限，旧版多占 1 字节即拒绝。模拟 ENOSPC 不扣减承诺 | 双端强制布局、真实 StatFs 变化和设备写满 |
| A16 | 失效成员不触发自动下载。副本选源检查库、作品、长度和观看点摘要，跳过失效项后不沿用上一条观看点 | 移除后真实出帧、最近播放和整表观看点，纯缓存跳过 |
| A25 | 标签和路径变化不换版。手动等待选择，自动生成新任务。摘要错误保旧，改名后未提交的新文件在重开核对时清理。读者持有旧版 4 字节直至释放。整片可选旧版，片中异版被拒。同库重入、切账号和撤权拦截旧回调 | 在播换版、真正杀进程、切库再授权与迟到网络回调 |
| A27 | 实际 PlaybackQueue 顺序得到 A→B→D→E，D 双来源只出现一次。30 个随机种子按当前轮序过滤，C/F 循环一轮结束 | 正式副本混播和重连不回跳 |
| A28 | OfflineTrafficTest 的手动与自动任务分别用相同 16 字节样本。完整命中 0 次请求、0 字节。稀疏缺口 4–6 和 10–13 共 7 字节，无缓存读取 16 字节。从 5 续传，403 后重取相同范围读取 11 字节。忽略 Range 返回 200 时消费 16 字节并跳过前缀，结果逐字节一致。错误范围和截断被拒。交接首块 262144 字节后只读余下 1024 字节，客户端合计 263168 字节 | 真正 SimpleCache 区间交接，弱网下播放器快切。客户端正文计数不含 TLS 开销或服务端已发但取消后未读字节 |
| A29 | 不可播循环队列有限扫描，保留 P4 用户主动切队入口 | 真实空队提示、无副本禁用，有副本点击后才切换 |
| A33 | 三条自动任务按 8000、3001、3000、7999、8000 ms 得到 2、2、0、0、2 个调度名额。手动任务优先，预取时自动让路。已读文件延迟释放 | 实时缓冲、预取首块与下载竞争、边播边清理和换片释放 |

## 设备复测与任务口径

未获指定专用模拟器，未安装、未运行 adb、无截图。手机、车机模拟器和实车均未测。1.1–3.3 按已执行的主机分层证据勾选。4.1–4.4 功能已接入，仍缺 Android 端实际出帧、队列和交互证据，保留未勾选。4.5 按允许的未测标记交付。5.1–5.3 覆盖仓库回归和交接，不代表主会话验收。

主会话核准隔离的专用模拟器后，限定该目标执行以下 Debug 测试。合成站点只监听回环，使用空白应用环境，并为正式缓存测试预留超过设备系统预留的可用空间。

1. `VideoQueryTest.migratePopulatedV*` 和 `OfflineRepositoryTest.membershipsReopenPauseAndExclusion`。检查 Room 重开、自动成员、去重、暂停、断网、排除、重下、撤权和历史。
2. `CachePlaybackTest.realCopyAfterClearAndOfflinePlayback`、`realMixedQueueAndExplicitFallback`、`p5RemovedWithCacheCopyAndOnlineExhaustion`、`offlineCandidatesAndRecovery`、`throttledHandoffAndCancellation`、`storageBothLayouts`。检查独立副本、断网跳片、切队和快切。P5 移除用例仍有注入副本，需要补测正式仓库删除索引后的观看点。
3. `PlaybackTest.automaticDraftCancelSaveAndPending` 及原 P3–P5 的 PlaybackTest、Playlist、SegmentCache 套件。逐次核对取消、普通点播、快加、新建、保存和撤销。用合成索引替换同一 ID 的视频，分别模拟截断、摘要错误和空间不足，确认旧版可播且更新成功后下一次播放才换版。
4. 360×800 手机、720×1100 车机竖屏、1024×600 横屏、320×640 强制车机与 1.4 倍字体，逐个检查日夜模式、系统栏、弹层滚动、左上离线与右上播放标记、窄屏按钮和空间分项。只留合成样片截图。真实车机需另测停车环境的弱网、定位、休眠和磁盘压力。

## P6.2 接口与风险

- `WatchViewModel.offline` 提供 `OfflineRepository.state`。消费前用 `access.valid` 核对授权快照。按作品读取 files、tasks、updates、excluded，按库显示 completeBytes、partialBytes、pendingBytes。空间核准使用所有库的实际离线文件总量，界面不枚举未授权库。完整管理页、批量操作和配额设置留 P6.2。
- `command(access, video, command, token)` 支持 DOWNLOAD、PAUSE、CONTINUE、CANCEL、REMOVE。移除传副本代次，任务操作传任务代次。取消自动任务抑制当前来源，所有来源消失后可重新纳入。移除完整文件写持续排除，只有确认手动下载解除。已校验文件存放在 noBackupFilesDir 独立目录，读者释放后回收。
- 生命周期绑定 ViewModel，无常驻后台承诺。启动核对文件可读性与长度，发布和播放前校验 SHA-256。同长度的外部损坏可能到下一次取用才发现。大型库满额、批量读摘要和高频换片时的耗时尚未实测。空间模拟覆盖预算和写入异常，没有填满真实设备。
