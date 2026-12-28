# P9.1 Windows 离线单测兼容与需求复核

## 基线

2026-12-28，Windows NT 10.0.26300、JBR 17.0.14。核对 `5fe150e` 上轮 Debug JVM 测试 XML，104 项有 4 项失败，均来自 `OfflineTrafficTest`。

[LocalSite](../../../src/test/java/com/blitzfeng/blitzwatch/data/connection/LocalSite.kt) 使用仅覆盖 `localhost` 的测试证书，在 IPv4 回环随机端口监听。原先两处 `server.url("/film")` 在本机生成的主机名为 `127.0.0.1`，取决于机器的反向解析。上轮同一模拟服务对比中，直接请求该 IP 抛出 `SSLPeerUnverifiedException`，显式使用 `localhost` 返回 HTTP 200。

请求在读取正文前已失败。`bothSourcesUseZeroSparseAndCold`、`resumeRefreshAndIgnoredRange`、`handoffAfterCommittedBlock` 抛出 `StreamFailure(CERTIFICATE)`，`wrongRangeAndTruncation` 预期 `DAMAGED` 却收到 `CERTIFICATE`。

## 修复与定向验证

[OfflineTrafficTest](../../../src/test/java/com/blitzfeng/blitzwatch/playback/OfflineTrafficTest.kt) 在服务启动后读取实际端口，统一请求 `https://localhost:<动态端口>/film`。沿用原有回环解析、证书和校验规则，未设置系统或 JVM 的 hosts 覆盖。以下命令都从仓库根目录运行，离线模式要求本机已有构建依赖。

```powershell
.\gradlew.bat :blitzwatch:testDebugUnitTest --tests com.blitzfeng.blitzwatch.playback.OfflineTrafficTest --offline --max-workers=3 --console=plain
```

定向 XML 共 5 项，失败、错误、跳过均为 0。原 4 项保留完整命中零流量、按缺口补齐、冷下载、重签续传、忽略 Range、256 KiB 交接、错误范围和截断分类断言。新增 `rejectsLoopbackIpMissingFromCertificate` 只把同一地址的主机名改为证书未覆盖的回环 IP，断言错误为 `CERTIFICATE`，服务收到的 HTTP 请求数为 0。

## 缓存、断网与重试

逐项核对[验收场景](../../decisions.md)与[生产代码](../../../src/main/java/com/blitzfeng/blitzwatch/)。下表最后一列引用 [P8.3 验收矩阵](../../../../openspec/changes/archive/2026-12-27-blitzwatch-integration-acceptance/acceptance.md)中的模拟器结果，本轮只重跑 JVM 测试。

| 场景 | 代码与 JVM 覆盖 | 既有设备测试证据 |
| --- | --- | --- |
| A26 | `PlaybackSession.schedule` 预取 `PlaybackQueue.preview` 指向的一条。稳定播放且配额允许时 `Transfer.fill` 从头读到文件末尾。`CachePolicyTest` 检查预览和换片顺序、缓冲阈值 | `prefetch8`、`prefetch24` 记录当前片三遍 14584 / 0 / 0 字节，下一条两档均完整，第三条未取 |
| A27 | `selectPlayable` 按 `candidates` 的本轮顺序去重，断网时 `canPlay` 要求有效离线副本或完整缓存。`OfflineTest.mixedQueueAndRandomOneRound` 覆盖混合及随机顺序 | `realMixedQueueAndExplicitFallback`、`shuffledMixedRound` 验证 A → B → D → E，重连不回跳 |
| A28 | `SegmentReader` 按 256 KiB 提交。`OfflineRepository` 通过 `copyGaps` 补齐缺口，校验后发布独立文件。`OfflineTrafficTest` 覆盖手动及自动、已提交前缀和稀疏补齐 | `throttledHandoffAndCancellation` 已提交 262144 字节，接续补尾部 1903 字节 |
| A29 | `showOffline` 提供本库候选。`PlaybackScreen` 仅在候选存在时启用 `playOffline`，须主动切换。`CachePolicyTest` 覆盖有限扫描 | `loopWithoutCandidatesAndMobileNotice` 和 A27 的显式切换用例覆盖无候选、循环与主动改播 |
| A32 | `PlaybackSession.recover` 断网转本地。在线 `RetryBudget` 最多重试两次，其中重签最多一次。`VideoStreamTest` 覆盖错误分类和重试预算 | `expiryRetriesAndDisconnectedManualRecovery`、`loginExpiryAndSkipWhenAvailable` 覆盖 403 后连续 503、断网、重试和跳过 |
| A33 | `PlaybackCache.adjust` 推迟清除在读片段，最后一次 `unpin` 释放。`runnable` 最多选两项，阻塞时暂停，预取时仅保留手动任务。`OfflineTest.threeTasksAndWatermarks` 覆盖调度 | `stopSlowNextOnBackgroundSeekClearOrScopeChange`、`sparseDownloadsAndBufferPressure` 覆盖切片释放和缓冲降载 |

## 网络、同步与快加

- **蜂窝提示**　`PlaybackPolicy.route` 按系统网络能力识别蜂窝，`PlaybackSession.newTransfer` 在车机实际联网读视频时通知 `MobileNotice`。本轮 `CachePolicyTest` 覆盖按网络段提示。生产路径使用“移动网络”兜底，4G 和 5G 文案仅有注入验证，真实热点切换仍待 V6。
- **服务不可用**　`PlaylistApiTest` 覆盖 404 映射为“未部署列表服务”。可读库且未被授权改绑隔离时，`PlaylistRepository.commit` 在本机事务中保存编辑和待同步操作。`SyncCoordinator` 独立处理同步，`ViewingStore` 按本机库和会话写观看点。[上轮回环验证](../playback-quick-add/README.md)的 `playlistOutageKeepsMediaAndReplaysEdit` 模拟停服后播放和下载，恢复补交后本机观看点未变，另一端仅同步列表。真实站点及双设备仍待 M6–M10。
- **快捷加入**　`PlaybackInput` 和 `PlaybackScreen` 使双击、更多、队列共用快加，长按管理多选。`QuickSave` 把 5 秒提示绑定至原作品，`PlaylistRepository.change` 只撤回本次新增关系。上轮模拟器 `p5QuickChangeAfterCutAndRecycle` 覆盖切片更改、撤销和重复加入。旧 P5 包的旋转、方控、播放已有用户反馈。新版作者字号、提示触达、方控切片后操作原作品仍待停车复核。

上述范围未发现新增产品行为偏差。保持[实测清单](../../project-status.md)原有状态，本轮未重跑仪器测试。

## 完整 Debug 验证

```powershell
.\gradlew.bat :blitzwatch:testDebugUnitTest :blitzwatch:assembleDebug :blitzwatch:lintDebug --offline --max-workers=3 --console=plain
```

Gradle 成功。汇总 `blitzwatch/build/test-results/testDebugUnitTest/TEST-*.xml`，105 项全部通过，失败、错误、跳过均为 0，包含前述 5 项。Debug 构建成功。检查 `blitzwatch/build/reports/lint-results-debug.txt`，0 错误，保留 1 项 `OldTargetApi` 警告（targetSdk 36）。

P9.2 接续[独立服务部署](../../../../server/blitzwatch-server/README.md)，P9.3 复核真实设备与网络，P9.4 处理发布验证。本轮只运行本机 Debug 任务，未部署、未访问真实网盘、未构建 Release。
