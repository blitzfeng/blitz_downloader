# 东看看 P6.2 · 离线管理与空间验收

[进度](../../progress.md) · [本次规范](../../../../openspec/changes/archive/2026-12-26-blitzwatch-offline-management/specs/blitzwatch-offline-management/spec.md) · [定向复测与交接](../../../../openspec/changes/archive/2026-12-26-blitzwatch-offline-management/verification.md)

2026-12-26，工程验收通过。基线 `8d5511f`，实施分支 `bw/p6-2-offline-management`，首次交付 `94a6bb5`，退修后交付 `cb8df09`。主会话在独立工作树集成到 `3ae2d85`，与退修版差异仅为主线进度登记。19 项任务完成，复核 5 条需求、14 个场景。

## 审查和退修

初版在自动换版时可能仍按旧副本计算移除条数和体积，且空间管理、自动离线有两处无障碍返回说明与实际目标不符。已退回原会话修正。复测先在全选后替换第一条，再在打开确认框后替换第二条，核对剩余勾选和体积。原确认失效，提示重新核对，两个副本仍在，排除记录为空，无视频请求。另验证两条空间管理返回路径，以及自动离线返回任务时保留暂停状态、丢弃未保存草稿。

| 验收范围 | 结果 |
| --- | --- |
| A08、A13、A16、A25、A27、A29 | 从第二项点播，切换随机和循环，重开后保留离线来源、轮序与遍次。即使在线也不为缺项取流。索引移除后保留本机快照。更新失败保留旧版，在读移除换片后释放 |
| A09、A10、A40 本机部分 | 全库 10,000 条共 10,240,000 B，跳过已有副本和暂停任务各一条，同一事务分批新增 9,998 条，每批最多 400 条。变更来源、撤权、重复确认均不误加。失败重试保留暂停项，多表引用合并，排除记录持续有效 |
| A12、A33 | 车机配额与预留为 30/10 GB，手机 10/5 GB。剩余 12 GB 且已承诺 0.5 GB 时车机还可写 1.5 GB。调整后重启及切换布局仍保留。完整副本、部分文件及两类缓存独立计量，待释放不重复相加，清理保留断点 |
| A24、A28 | 回归播放次数、布局切换。缓冲不足时自动下载让路。70,000 B 两个文件各补 100–299 字节，回环站点及客户端均计 400 B |
| 快捷移除 | 保存满 30 天且未看或末次播放已满 30 天才入选。差 1 ms、保存时间未知、时钟倒退或已看但历史清除时跳过。提交时再次核对，版本过期整批拒绝 |

## 复现与结果

从仓库根执行。设备段仅在独占专用模拟器、确认名称及飞行模式后执行。全部使用合成库、短片、回环服务与注入的网络状态。

```sh
set -e
export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew --offline --max-workers=3 --console=plain :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest
python3 blitzwatch/src/test/migration.py
swift -module-cache-path /private/tmp/bw62-master-swift blitzwatch/src/test/decode.swift
watch_adb(){ adb -s emulator-5586 "$@"; }
test "$(watch_adb emu avd name | head -1 | tr -d '\r')" = WatchP61
test "$(watch_adb shell settings get global airplane_mode_on | tr -d '\r')" = 1
watch_adb install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
watch_adb install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
watch_adb shell am instrument -w -r -e p4Screens true com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

- Debug 主包和测试 APK 构建成功。集成主包 SHA-256 为 `0cd1d165d1bad917e8f16ae065f2e962b0be802ea7f049096000384398db4421`。
- JVM 109/109，东看看 92、公共协议 16、设计系统 1，无跳过。lintDebug 0 错误，1 条既有 OldTargetApi。Room 复合主键保留，KSP 仍提示嵌入字段的索引不继承。
- SQLite v1 至 v5 分别逐版升级到 v6 并重开，旧副本保存时间保持空值。Android 迁移覆盖旧任务断点、排除、列表及观看点。Swift 合成样片解码 90 帧。
- Android 14 / API 34，WatchP61，720 × 1600 px，320 dpi。退修后全套 123/123 通过，用时 463.823 秒。定向测试及首轮执行不累计。OpenSpec 严格校验、差异检查通过。

## 设备截图

| Compose 测试布局 | 日间 | 夜间 |
| --- | --- | --- |
| 手机 360 × 800 dp | [日](grid-360-light.png) | [夜](grid-360-dark.png) |
| 车机竖屏 720 × 1100 dp | [日](grid-720-light.png) | [夜](grid-720-dark.png) |
| 车机横屏 1024 × 600 dp | [日](grid-1024-light.png) | [夜](grid-1024-dark.png) |
| 窄屏强制车机 320 × 640 dp，1.4 倍字 | [日](grid-320-light.png) | [夜](grid-320-dark.png) |

[空态](empty.png) · [新版](update.png) · [管理](manage.png) · [移除确认](confirm.png) · [添加](add.png) · [任务](tasks.png) · [自动离线](auto.png) · [取消](cancel.png) · [空间](space.png) · [配额](quota.png)

## 边界

布局由 Compose 模拟。实体手机、DiLink 触控、物理旋转、方控、真实热点和蜂窝切换、进程强杀、真实满盘与 30 GB 持续传输未测。万条覆盖筛选和事务入队。未改公共模块和下载器，未做下载器整包回归。服务同步留给 P7。未访问真实网盘，未构建 Release、推送或部署。
