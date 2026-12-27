# P8.3 规模、流量与空间

本轮 [Debug 命令和设备](verification.md)。以下时间均取 WatchP61，未设性能达标阈值。首次与复测单列，表中的次数不累加到唯一用例数。

## 索引与断网重开

[WatchDatabaseTest.measureFullImportReopenAndPages](../../../../blitzwatch/src/androidTest/java/com/blitzfeng/blitzwatch/WatchDatabaseTest.kt) 的 P12 输出。Sample(n) 有合成封面、同名不同键、空日期与并列排序值。字节是 UTF-8 索引正文。样本生成后从新库 apply 开始，含解码校验、比较和事务提交。关闭再建 Room 后从 find 到首批 50 行读完另计。每 20 ms 采一次 Java 已用堆加 native 已分配量，覆盖导入、重开、计数和三排序逐页比对。峰值是采样最大值，包含进程存量，可能漏掉瞬时尖峰。

| 条数 | 字节 | 组 | 导入 ms | 重开后首批 μs | 初始 B | 峰值 B |
| ---: | ---: | --- | ---: | ---: | ---: | ---: |
| 3000 | 1852802 | full | 209 | 2719 | 80207648 | 92737384 |
| 3000 | 1852802 | scale1 | 544 | 3507 | 56548864 | 71854576 |
| 3000 | 1852802 | scale2 | 502 | 3558 | 61984160 | 72562584 |
| 5000 | 3089354 | full | 307 | 2266 | 84410864 | 114128472 |
| 5000 | 3089354 | scale1 | 532 | 3222 | 43202040 | 63804408 |
| 5000 | 3089354 | scale2 | 528 | 3417 | 67201528 | 78244280 |
| 10000 | 6180727 | full | 591 | 2539 | 117609480 | 125193728 |
| 10000 | 6180727 | scale1 | 906 | 2823 | 57316592 | 106451232 |
| 10000 | 6180727 | scale2 | 921 | 2724 | 69456872 | 105135256 |

[HomeWindowTest.offlineWindowsAtThreeScales](../../../../blitzwatch/src/androidTest/java/com/blitzfeng/blitzwatch/HomeWindowTest.kt) 另建相同样本。无网络，重开、请求 GC 后计 baseline 完整性检查至首窗口，末窗口直接查 n−1。PSS 由 Debug.getPss 在查询前、首窗后、末窗后取三点，单位 KiB。每档三组依次为 full、scale1、scale2。

| 条数 | 首/末窗行 | 首/末 ms | 三点 PSS |
| ---: | --- | --- | --- |
| 3000 | 96/72 | 12/5 · 8/2 · 9/2 | 227451/226991/227139 · 185137/185277/185705 · 186596/186736/187192 |
| 5000 | 96/56 | 13/3 · 13/3 · 12/3 | 232823/234035/234623 · 197629/198325/198909 · 192956/193648/194228 |
| 10000 | 96/64 | 21/5 · 22/5 · 21/5 | 247359/249379/249599 · 209493/211425/211637 · 203848/205768/205968 |

[VideoQueryTest.offlineCombinedWindowsMatchEveryIdAndRankAtThreeScales](../../../../blitzwatch/src/androidTest/java/com/blitzfeng/blitzwatch/VideoQueryTest.kt) 按作者 0、关键词“合成”、收藏、未看和两标签任一筛选。单元格为首窗口/完整有序 ID 导出 ms，组序同上。逐项对照独立内存排序，逐页核对 rank、总数和末项。

| 条数 | 命中 | 下载时间 | 发布时间 | 点赞 |
| ---: | ---: | --- | --- | --- |
| 3000 | 1500 | 4/6 · 5/3 · 5/2 | 2/3 · 2/3 · 3/3 | 2/6 · 2/3 · 3/3 |
| 5000 | 2500 | 5/4 · 5/4 · 5/4 | 4/4 · 3/5 · 3/5 | 4/5 · 3/4 · 4/5 |
| 10000 | 5000 | 7/8 · 8/8 · 7/8 | 5/9 · 6/8 · 6/8 | 6/9 · 6/8 · 6/8 |

## 可见首屏与跨页点播

[CachePlaybackTest.offlineGrid3000 / 5000 / 10000](../../../../blitzwatch/src/androidTest/java/com/blitzfeng/blitzwatch/CachePlaybackTest.kt) 单独生成无封面索引，仅末项使用不同视频内容，预置两份完整缓存。每轮新 instrumentation 进程，每个方法新 Activity 与 Room。计时不含启动 Activity、导入与预置。模拟断网，从关闭再建 Room 到 Compose 首卡 assertIsDisplayed，下一段到点播后 Media3 playing 且 frame。首屏断言无“短片0”，检查队列唯一码数等于库大小，打开列表滚动至 n−1 后点末项 00，等实际播放出帧且有末项缓存读取，取址和媒体请求均 0。以下成对数值为 scale1 / scale2 的 ms。

| 条数 | 字节 | 首 ID | 首卡可见 | 首卡点播 | 开队列至末项可交互 | 末项点播 |
| ---: | ---: | --- | --- | --- | --- | --- |
| 3000 | 1252530 | 0993 | 384 / 397 | 403 / 451 | 776 / 1016 | 323 / 201 |
| 5000 | 2089986 | 0993 | 229 / 241 | 300 / 316 | 685 / 577 | 286 / 278 |
| 10000 | 4186359 | 09995 | 202 / 239 | 287 / 289 | 568 / 630 | 233 / 271 |

full 大量前序用例后堆基数较高，导入反而较快。两次独立规模组首个 3000 条用例首屏慢于后两档，第二轮开队列超过 1 秒。顺序、进程预热、GC 和主机负载未隔离，不能推出大库更快。无真实摘要密度、封面首绘、系统冷启动或车机性能结论，接续 M4。

## 请求与字节

[PlaybackSite](../../../../blitzwatch/src/androidTest/java/com/blitzfeng/blitzwatch/PlaybackSite.kt) 使用随机 127.0.0.1 TLS、合成 MP4 与 free 盒。以 WatchP4 和断言记录取址、Range、响应正文及客户端计量。单位 B，不计 TLS、请求头、封面和索引。缓存读可重复，不能与媒体正文直接相加。A 是当前项，B 是后继。MB 样本按 1024² 计算。

| 用例 | 取址及媒体请求 | 站点正文和客户端观察 |
| --- | --- | --- |
| threePassesOfflineReopenClearAndRetry | 取址 1，媒体 1/0/0 | A 正文 14584/0/0，覆盖 0–14583。逐遍缓存读 12637/12637/12637，首遍后断网，返回再点首遍累计缓存读 39858 |
| prefetch8 | A/B 各取址 1，各 1 个 206，C 0 | A 三遍 14584/0/0，缓存各 12637。B 8388608，覆盖 0–8388607，断网切入缓存读 27229，新增媒体 0 |
| prefetch24 | 同上 | A 三遍 14584/0/0，缓存各 12637。B 25165824，覆盖 0–25165823，断网切入缓存读 27229，新增媒体 0 |
| throttledHandoffAndCancellation | B 64 KiB/100 ms，先请求 0–8388607，切入后仅 8386705–8388607 | A 14584，B 已交付前缀 262144，交接至出帧 120 ms。B 原请求取消，无完整正文结束计数，尾部 1903，缓存读 25326。未把请求长度当实传量 |
| stopSlowNextOnBackgroundSeekClearOrScopeChange | 后台、定位、清理、连切、切库 | 暂停预取，清理时 A 的 14584 待释放，换片后待释放 0，切库后旧任务停止。取消点随调度变化，此项无完整线速统计 |
| SegmentCacheTest.seekHolesReopenAndAuthorization | 6 次，偏移 0、9000、4000、11000、12000、13000 | 有效媒体 1048576，忽略 Range 返回 200 时额外跳过 12000 前缀，完整覆盖 0–1048575，重开断网再读不取址 |
| PlaybackTest.expiryRetriesAndDisconnectedManualRecovery | 403、503、503 共 3 次，取址 2 | 预设空错误正文 0，自动重试 2 次封顶，断网手动重试不增加取址。联网再遇 403 后成功，累计取址 4，仍第 1 遍。成功分段正文未单列 |
| realMixedQueueAndExplicitFallback、shuffledMixedRound | 前者先自动取址 2 次，断网后新增 0。后者本地转副本全程 0 | A→B→D→E，C 无内容，F 仅 100，E 双份只播一次。随机按轮序过滤，恢复网络不回跳，另表需主动选择。断网新增媒体 0 |
| sparseDownloadsAndBufferPressure | 三自动任务受阻先 0，恢复后自动 1、手动 1 个 206 | 只补两段 100–299，各 200，客户端和站点合计 400，完整副本共 70000，部分 0。完整缓存的两条无需取流 |
| OfflineTrafficTest.bothSourcesUseZeroSparseAndCold、resumeRefreshAndIgnoredRange | 手动/自动各测完整 0、稀疏 2、冷 1 次；从 5 续传过期重发 2 次 | 16 字节样本分别 0、7、16。重签后 11，忽略 Range 时 16。wrongRangeAndTruncation 拒绝错段与截断 |
| OfflineRepositoryTest.membershipsReopenPauseAndExclusion | 两列表同作品联网只取址 1 次 | 手动暂停仍暂停，移除后重开及新增自动来源不补，重复手动请求解除排除。独立文件清缓存仍可校验 |

OfflineTest.threeTasksAndWatermarks、CachePolicyTest.lowWaterAndHighWater 核对并发上限 2、低水位降载、约 3/8 秒停启。OfflineTest.spacePeakAndConcurrentCommitments 以数值模拟 30 GB、29 GB 加 1 GB 和再多 1 字节，车机预留 10 GB、手机 5 GB，写入失败保留承诺。SegmentCacheTest.quotaBoundariesAndDeferredEviction 实写 1 MiB 样本及 2000 字节上限的三段 1000 字节 LRU，回读首段后淘汰第二段。storageBothLayouts 清封面不损视频，断网缺封面后可重取，关闭播放缓存为零且清理不可点。oldReaderFailedUpdateThenSwapAndCorruption、automaticReplacementInvalidatesSelectionAndOpenConfirmation 检查旧读者、替换失败和迟到确认。未实写 3/30 GB，见 M12。
