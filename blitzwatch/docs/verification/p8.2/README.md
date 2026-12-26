# 东看看 P8.2 · 双端设置 Debug 验收

[进度](../../progress.md) · [设置规范](../../../../openspec/changes/archive/2026-12-27-blitzwatch-settings/specs/blitzwatch-settings/spec.md) · [实施与定向复测](../../../../openspec/changes/archive/2026-12-27-blitzwatch-settings/verification.md) · [界面基准](../../ui.md#settings)

## 审查范围

基线 `609c678`，主会话从 `0038676` 建立独立候选，首交 `5545efc` 合入 `2c4b31b`。按 5 条需求、15 个场景复核 17 项任务。沿用 DataStore 键、Room v7 和既有双路同步，未改协议、共享模块、下载器、服务或签名。

| 需求 | 代码核查 | 回归依据 |
| --- | --- | --- |
| 总览和导航 | [设置页](../../../src/main/java/com/blitzfeng/blitzwatch/ui/SettingsScreen.kt)只展示已保存的库。配置草稿、未检查、建库和授权异常独立处理 | WatchShellTest、LibraryScreenTest、ConnectionScreenTest、PairingScreenTest，核对取消、切换、逐级返回和原筛选 |
| 两路同步 | [共用摘要和按钮](../../../src/main/java/com/blitzfeng/blitzwatch/ui/SettingsSync.kt)按当前范围、会话和版本订阅。统计与隔离标记在[同一查询](../../../src/main/java/com/blitzfeng/blitzwatch/data/library/SyncDao.kt)读取。未知数与零分开。检查两页共用的忙碌判断、列表待办和隔离后隐藏明细 | SettingsStateTest、LibraryScreenTest、PlaylistSyncTest，关闭启动检查后两入口均可刷新，分路失败、改绑、补交、冲突和回收站（A40） |
| 播放、历史和空间 | 两入口共用次数和顺序，清历史、清缓存和删离线副本分开。按设备应用容量 | PlaybackTest、ViewingTest、CachePlaybackTest、SegmentCacheTest、OfflineManagementTest（A04、A12、A20、A22、A24、A31、A40） |
| 设备偏好和诊断 | 区分布局预览与设备类别，核对 Debug 长按入口、媒体键响应范围、主题、常亮和暂停 | VideoHomeTest、WatchShellTest、ProbeNavigationTest、ProbePlaybackTest、PlaybackTest（A24、A34） |
| 偏好故障 | [偏好状态](../../../src/main/java/com/blitzfeng/blitzwatch/ui/PreferenceState.kt)从存储流更新选择，同项写入排队，不同项错误互不清除。读取中断保留可信值，临时值不能覆盖落盘设置 | SettingsStateTest 注入首次及中途读取失败、重读和迟到写入。SettingsRepositoryTest 检查真实临时存储重开 |

## 退回修正

两项问题退回原会话，修正提交 `dc785d2`，合入本机候选 `1aebdf1`。

1. 首页提示消失后仍能点选排序，写入被静默忽略。[首页](../../../src/main/java/com/blitzfeng/blitzwatch/ui/HomeScreen.kt)现在禁用普通排序、收起已打开的菜单并持续显示重读指引。`readFailureBlocksOnlyPersistentOrderAndRetryRestoresIt` 在菜单打开时注入异常，随后验证列表临时排序仍可用，重读恢复首页排序。
2. 返回后重进空间页会丢失在途状态，可能重复写入。[空间操作](../../../src/main/java/com/blitzfeng/blitzwatch/ui/CacheScreen.kt)改由 WatchViewModel 持有。`lateStorageWritesAcrossBothEntrances` 暂停配额写入，从设置切到已离线，释放后看到失败且原值未变。反向切换验证缓存上限落盘和运行值一致，配额失败提示仍在，重试成功。界面模拟保存回调，真实缓存与离线仓库参与，进程重建后以实际持久化状态为准。
3. 在 `1aebdf1` 的 143 项常规设备回归中，142 项通过。`CachePlaybackTest.storageBothLayouts` 在关闭缓存后读到底层 0 字节，界面仍显示 14.2 KB 并允许清理。再次退回，`22e5818` 合入 `4ca464a`。保存和清理完成后递增快照版本，丢弃迟到的旧读取，最新快照就绪才开放操作。新增 `storageRequiresFreshSnapshotEvenIfBusyWasNeverObserved` 检查快速完成与延迟失败，保留原设备断言和超时。

## 主机复测

```sh
./gradlew --offline --max-workers=3 --console=plain :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug :core:pairing:testDebugUnitTest :core:cloud-contract:test :core:designsystem:testDebugUnitTest
python3 blitzwatch/src/test/migration.py
swift -module-cache-path /private/tmp/bw82-swift blitzwatch/src/test/decode.swift
```

Debug 主包、测试包和 Lint 任务成功。常规 JVM 136/136，东看看 104、配对 15、云协议 16、设计系统 1，零跳过。东看看 Lint 0 错误，保留 1 条既有 OldTargetApi 警告（targetSdk 36）。从 v1 至 v6 分别逐版升到 v7 并重开，成员去重、删除恢复及断点检查通过。主机解码合成离线副本得到 90 帧。

## 设备操作

按实施记录核对专用模拟器名称、飞行模式和启动完成状态。只用 `adb -s emulator-5586`，覆盖安装东看看 Debug 和测试包。分组运行如下。

1. 沿用 [P8.1 双进程步骤](../p8.1/README.md)，保留隔离版下载器。先启东看看 `ConnectionScreenTest#twoProcessesPairOverLoopback`，再启隔离下载器 `PairingDeviceTest#sendOverLoopback`，均传 `-e p81 true`。仅用测试桥和回环 TLS，收发各 1 项通过。
2. 按[列表联调流程](../p7.2/README.md)启动临时服务并传入本轮端口和证书，单跑 PlaylistSyncTest。结束后移除本次 reverse 并停止服务。
3. 用 AndroidJUnitRunner 加 `-e p82Screens true -e notClass com.blitzfeng.blitzwatch.PlaylistSyncTest,com.blitzfeng.blitzwatch.ConnectionScreenTest#twoProcessesPairOverLoopback` 运行其余东看看用例。读取各组逐项结果，按类名与方法名去重并与源码核对。

## 界面复核

Compose 模拟窗口，尺寸单位为 dp。截图来自合成库。记录页的失败、冲突和回收站是测试数据。同步按钮固定在滚动区域下方，测试核对滚动前后位置、末行边界和最小触控尺寸。

| 窗口 | 外观 | 总览 | 末行 | 同步详情 | 记录 |
| --- | --- | --- | --- | --- | --- |
| 手机 360×800 | 浅色 | [查看](p82-settings-360-light.png) | [查看](p82-last-360-light.png) | [查看](p82-sync-360-false.png) | [查看](p82-records-360-false.png) |
| 手机 360×800 | 深色 | [查看](p82-settings-360-dark.png) | [查看](p82-last-360-dark.png) | [查看](p82-sync-360-true.png) | [查看](p82-records-360-true.png) |
| 车机 720×1100 | 浅色 | [查看](p82-settings-720-light.png) | [查看](p82-last-720-light.png) | [查看](p82-sync-720-false.png) | [查看](p82-records-720-false.png) |
| 车机 720×1100 | 深色 | [查看](p82-settings-720-dark.png) | [查看](p82-last-720-dark.png) | [查看](p82-sync-720-true.png) | [查看](p82-records-720-true.png) |
| 车机 1024×600 | 浅色 | [查看](p82-settings-1024-light.png) | [查看](p82-last-1024-light.png) | [查看](p82-sync-1024-false.png) | [查看](p82-records-1024-false.png) |
| 车机 1024×600 | 深色 | [查看](p82-settings-1024-dark.png) | [查看](p82-last-1024-dark.png) | [查看](p82-sync-1024-true.png) | [查看](p82-records-1024-true.png) |
| 320×640 车机预览，1.6 倍字 | 浅色 | [查看](p82-settings-320-light.png) | [查看](p82-last-320-light.png) | [查看](p82-sync-320-false.png) | [查看](p82-records-320-false.png) |
| 320×640 车机预览，1.6 倍字 | 深色 | [查看](p82-settings-320-dark.png) | [查看](p82-last-320-dark.png) | [查看](p82-sync-320-true.png) | [查看](p82-records-320-true.png) |

## 最终结论与边界

2026-12-27，`4ca464a` 通过本机 Debug 工程验收。专用 WatchP61，Android 14 / API 34，720×1600，320 dpi，飞行模式。双进程收发 2/2，列表回环 12/12，常规东看看 143/143，合计 157/157（东看看 156、隔离下载器 1）。已核对每条测试方法的完成码，零跳过。日志中另有 4 条无用例名的诊断输出，不计入。截图由 Compose ForcedSize 和 FontScale 生成，抽查日夜、末行、记录及横竖屏，实际像素按窗口缩放。

- 先用 `-e class com.blitzfeng.blitzwatch.CachePlaybackTest#storageBothLayouts,com.blitzfeng.blitzwatch.LibraryScreenTest#correctRejectedRestoreFromSettings` 独立复测 3 轮，6/6。实施中有一次更名恢复等待超过 5 秒，本次 3 轮及全量均未复现，保留原超时。首轮和重复执行均未累计。
- 测试后撤销本轮回环转发，停止临时服务和模拟器。只用合成数据，未访问真实网盘、局域网设备、个人媒体或相机。真机输入法、光学扫码、热点、实车方控和旋转待测。本轮未重跑下载器全套或构建 Release。
- 本机交付 `build/blitzwatch-p8.2/BlitzWatch-P8.2-debug.apk`，SHA-256 为 `d672b2bb409d3f5e35249feae06f8871761c9c34d33f676ad3ff41c26809df53`。包和原始日志不入库。
