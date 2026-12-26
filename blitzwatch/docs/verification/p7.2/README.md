# 东看看 P7.2 · Android 列表同步 Debug 验收

[进度](../../progress.md) · [同步规范](../../../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/specs/blitzwatch-playlist-sync/spec.md) · [定向复测步骤](../../../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/verification.md) · [服务验收](../p7.1/README.md) · [接口](../../api-contract.md)

2026-12-26，实施基线 `ff4f139`，首交 `95e6905`，退修至 `f39f995`。主会话从 `a6248ac` 建立独立集成工作树，集成至 `16d465f`。工程验收通过。以下结果只统计最后一轮，不叠加初版与定向测试。

## 退修与复核

| 初版问题 | 退修后的验证 |
| --- | --- |
| 授权空间改绑后仍能通过离线页访问旧表 | 检查数据查询、提交事务和已打开的弹层。改绑后旧表、快加、同步记录及依赖旧表的自动下载隔离，切回原空间重新拉取后旧预览仍失效。全库手动添加、手动任务、暂停记录、文件与排除保留 |
| 恢复重名时只能另存 | 原队列位置替换被拒的操作，改名恢复沿用原列表 ID。重开 Room、丢回执再重发保留后续编辑。跨删除周期拒绝旧更名 |
| 本机删除回执迟到可能覆盖恢复后主动开启的偏好 | 依据冻结的版本及删除代次区分本机回声。复测本机删除、恢复、重开自动离线与播放，远端删除恢复仍重置旧目标 |
| 删除代次与版本不一致的页可能推进游标 | 边界值、相邻删除与恢复、同代快照和异常分页均核对。拒绝异常后整页回滚，原位置可继续拉取 |
| 数据同步按钮随内容滚动 | 固定底部操作，长记录可滚动，检查手机和车机日夜布局与窄屏大字 |

## 验收范围

OpenSpec 完成 22/22 项，新增 6 条需求并修订手动连接和回收站 2 条，共 25 个场景。逐项证据见[实施记录](../../../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-sync/verification.md)。

- A07 回归筛选建表、批量编辑、删除确认与本机副本保留。A09、A10、A25 检查排除、多来源与换版保护，A40 检查失败重启、本地编辑及上次成功内容。另测配置探测、撤权恢复、改绑和两路独立结果。16 组 P7.1 HTTP 样例与 Android 客户端核对，配置测试只探测列表权限。
- 两个逻辑客户端各用独立账号、Room 和本机观看状态。交换重连次序，比较交叉编辑、CBAD、BADC、冲突副本、万条成员和去重。复测丢回执、分页、服务换代、首次确认起 30 天、到期 410 及错过整个删除恢复周期。
- A16、A17 覆盖资料落后、定向清理失效引用及播放合成离线文件。A30、A31、A35–A37、A43 检查观看点、遍次、已看、历史和原播放队列隔离，移除 B、C 后续播 D 并验证无后继。自动离线与手动排除不随列表跨端传输。

## 主会话复测

```sh
./gradlew --offline --max-workers=3 --console=plain :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest
python3 blitzwatch/src/test/migration.py
swift -module-cache-path /private/tmp/bw72-master-swift blitzwatch/src/test/decode.swift
```

Debug 主包和测试包构建成功，JVM 115/115（东看看 98、云协议 16、设计系统 1），无跳过。Lint 0 错误，1 条既有 OldTargetApi 警告。六条 Room v1–v6 至 v7 的升级与重开均通过，合成副本解码 90 帧。按[服务验收步骤](../p7.1/README.md)回归 P7.1 服务 24/24、独立复测 3/3。

按实施记录在专用 Android 14 模拟器 WatchP61（API 34，720×1600，320 dpi，飞行模式）覆盖安装 Debug 与测试包。每次只指定 `emulator-5586`。先用临时 SQLite、合成身份和本机回环 TLS，传入本轮 `p72Port`、`p72Cert`，单跑 `com.blitzfeng.blitzwatch.PlaylistSyncTest`。撤销本轮端口转发、停止回环后用下列命令跑其余测试。

```sh
adb -s emulator-5586 shell am instrument -w -r -e p72Screens true -e notClass com.blitzfeng.blitzwatch.PlaylistSyncTest com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

联调 12/12，其余 129/129，按测试类和方法去重后 141 项，未跳过。回环服务记录授权成功 132 次、拒绝 1 次，快照 25 次、增量 161 次，提交成功 99 次、冲突 4 次、过期 1 次。上述拒绝、冲突和过期均为预设用例。

本机验收包 `build/blitzwatch-p7.2/BlitzWatch-P7.2-debug.apk`，SHA-256 为 `3f4a8da880d5676dd2ac5fa611a2bc83f83404f9d31042c3a8cee98268343a94`。APK 不入库。

## 合成截图

每种布局和主题各截首屏、定位到“同步记录”标题后两张。360 和 720 dp 首屏已显示标题，两次画面相同。16 个文件共 12 个不同画面。红色备份失败是合成故障提示。

| 布局（dp） | 浅色概览 | 浅色记录 | 深色概览 | 深色记录 |
| --- | --- | --- | --- | --- |
| 窄屏 320×640，1.6 倍字 | [概览](p72-320-false-summary.png) | [记录](p72-320-false-history.png) | [概览](p72-320-true-summary.png) | [记录](p72-320-true-history.png) |
| 手机 360×800 | [概览](p72-360-false-summary.png) | [记录](p72-360-false-history.png) | [概览](p72-360-true-summary.png) | [记录](p72-360-true-history.png) |
| 车机 720×1100 | [概览](p72-720-false-summary.png) | [记录](p72-720-false-history.png) | [概览](p72-720-true-summary.png) | [记录](p72-720-true-history.png) |
| 车机 1024×600 | [概览](p72-1024-false-summary.png) | [记录](p72-1024-false-history.png) | [概览](p72-1024-true-summary.png) | [记录](p72-1024-true-history.png) |

## 边界

本轮 1 台模拟器，2 套逻辑客户端，0 台真实设备。布局使用 Compose 模拟窗口。未验证真实双机、车机方向盘、热点切换、系统读屏、长期耗电和超大库内存压力。请求上限 4 MiB，快照和页上限 16 MiB。事件触发同步，无常驻轮询。换代或无法安全补交的待办需核对，另存会产生新列表身份。本阶段未访问真实网盘或个人媒体，未部署、推送或构建 Release。
