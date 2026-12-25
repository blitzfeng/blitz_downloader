# 东看看 P3.3 · 播放队列、历史与续播验收

[实施进度](../../progress.md) · [首页](../../ui.md#home) · [播放页](../../ui.md#play) · [数据模型](../../data-model.md) · [播放规范](../../../../openspec/changes/archive/2026-12-25-blitzwatch-queue-history-resume/specs/blitzwatch-queue-history-resume/spec.md) · [独立实施记录](../../../../openspec/changes/archive/2026-12-25-blitzwatch-queue-history-resume/verification.md)

2026-12-25。P3.2 在 `774dee6` 归档。独立会话从 `13ae6d5` 建立工作树 `34fb/BlitzDownloader` 和分支 `bw/p3-3-queue-history-resume`，交付 `d05ec8e`。主会话审查后快进集成到本地 `master`。P3.3 工程验收通过，待归档。

## 主会话审查

- **完整性**　提案、设计、规范和 19 项任务齐全。7 条需求共 20 个场景。活动变更和现行 15 份规范通过严格校验。
- **正确性**　按取流、实际播放和数据库三层检查观看判定。首帧和前台实际播放同时成立后才写已看，加载暂停画面不覆盖最近实际观看。核对清除、授权切换、队列回滚和强停重开。
- **一致性**　复用 P2.2 已看表、P3.1 活动队列和 P3.2 控制入口，未修改网盘 v1、列表同步、下载器业务或签名。保留 Room v1、v2 的原始 schema。

| 需求 | 证据 |
| --- | --- |
| 本机快照与观看点 | `VideoQueryTest` 验证从 v1、v2 迁移到 v3 及已有记录。`ViewingTest` 重开 10,000 个 ID 的队列，通过拒绝插入的触发器验证更新位置不重建队列，替换中途失败能保留旧快照。按账号隔离，并拒绝清除后的迟到写入。 |
| 轮次与独立开关 | `PlaybackQueueTest` 验证三项各三遍、随机起点、只调整未播部分、随机循环跨轮不连播同一作品、单条与无限。开关与播放次数按本设备保存。 |
| 首页与跳播 | 卡片直达、底栏直接继续或重新播放，右下角单独展开列表。检查按 ID 跳播、暂停保持、原筛选与返回标记。大字优先展示完整序号，队列展开尽量保留上一项。 |
| 冷启动与恢复 | 启动自动续播默认关闭，前台恢复默认开启。验证自动启动只处理一次、手动暂停、被动后台、自然结束、内容变化、焦点拒绝与下一条失败。另做跨进程验证。 |
| 历史与已看 | `PlaybackTest` 从未看结果点播后返回，合成库未看 12 变为 11，已看为 1。循环更新同一条，换作品再看新增记录。 |
| 查询与清除 | `HistoryDatesTest` 验证本地日期分组。取消保留记录，默认清除只删历史，额外勾选后清除本库续播与队列。两种清除都保留已看，另一库不变。 |
| 作品详情 | 更多操作显示作者、发布时间、标签、分辨率、文件大小和未接入缓存状态，核对关闭后播放器实例不变。 |

## 主工作区回归

| 检查 | 结果 |
| --- | --- |
| 构建 | 东看看 Debug、测试 APK 与下载器 Debug 构建成功。东看看 `lintDebug` 0 错误，1 条既有 `OldTargetApi` 警告。 |
| JVM | 东看看 70 项、网盘契约 16 项、设计系统 1 项均通过。下载器在 P3.3 基线回归 420 项通过，包括云上传、协议兼容、备份与恢复。本次实现未改动下载器或公共模块代码。合计 507 项，重复执行的套件只计一次。 |
| 设备 | WatchP33，Android 14 / API 34，720 × 1600 px，320 dpi，飞行模式。完整设备套件 74 项通过，用时 773.818 秒。另执行一次跨进程写入和读取，两阶段各通过 1 项，不重复计入套件。 |
| 媒体控制 | 前台按键和 Media3 控制器测试通过。模拟器系统全局分发仍为 `noTarget=true previous 2->2`，未送达应用，不能据此确认实车方向盘。 |
| 签名 | `apksigner verify` 核对本次东看看、P3.2 留档包和下载器 Debug，签名证书 SHA-256 一致。 |

本地留档 `build/blitzwatch-p33/BlitzWatch-P3.3-debug.apk`，22,534,897 字节，SHA-256 为 `C619823EC80F4EBAB7809BD8F928904D03F8220496CBDAE89D65D95C36A82474`。与主工作区构建输出逐字节摘要一致，APK 未提交。

## 强停与重启

主会话在合成库中开启随机和启动自动续播。进程 `12654` 在作品 `03` 第 2 遍暂停并返回首页。强停应用后，进程 `12773` 恢复相同轮序 `03 → 07 → 011`、第 2 遍、520 ms 和暂停状态。历史仍为一条。期间每条播放次数从 3 调低为 1，点播放后先结束第 2 遍，再播放 `07`。

本次强停前已通过暂停和退出提交观看点。日常播放约每 5 秒检查一次，暂停、定位、切片、后台及正常退出也提交。未经正常退出直接终止时，最近未提交的片段可能丢失。若一条已到末端而下一条尚未成功播放，保留上一条可恢复的位置，最多回退一秒，避免重开时停在文件末端。

## 复测命令

在准备好离线依赖并核对专用模拟器 WatchP33 后运行。跨进程阶段使用测试专属数据库，断网状态下由设备本地回环服务提供视频。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :core:cloud-contract:test :core:designsystem:testDebugUnitTest --offline --max-workers=2 --console=plain --continue
.\gradlew.bat :blitzwatch:testDebugUnitTest :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest --offline --max-workers=3 --console=plain --continue
adb -s emulator-5588 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5588 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
$runner = 'com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner'
$case = 'com.blitzfeng.blitzwatch.PlaybackTest#randomResumeAcrossProcesses'
adb -s emulator-5588 shell am instrument -w -e p33Screens true $runner
adb -s emulator-5588 shell am instrument -w -e class $case -e p33Restart write $runner
adb -s emulator-5588 shell am force-stop com.blitzfeng.blitzwatch
adb -s emulator-5588 shell am instrument -w -e class $case -e p33Restart read $runner
```

## 模拟器截图

同一台模拟器通过 Compose 调整首页窗口尺寸，窄屏使用 1.6 倍字体。带队列的图记录系统弹层，弹层使用模拟器实际窗口尺寸。图中内容均为合成数据。

![车机深色首页及底部续播](p33-720-dark.png)

![手机浅色队列与当前项](p33-360-light-queue.png)

| 首页模拟尺寸 | 首页 | 展开队列 |
| --- | --- | --- |
| 车机 720 × 1100 dp | [深色](p33-720-dark.png) · [浅色](p33-720-light.png) | [深色](p33-720-dark-queue.png) · [浅色](p33-720-light-queue.png) |
| 手机 360 × 800 dp | [深色](p33-360-dark.png) · [浅色](p33-360-light.png) | [深色](p33-360-dark-queue.png) · [浅色](p33-360-light-queue.png) |
| 窄屏 320 × 640 dp | [深色](p33-320-dark.png) · [浅色](p33-320-light.png) | [深色](p33-320-dark-queue.png) · [浅色](p33-320-light-queue.png) |

[播放顺序](p33-phone-order.png) · [作品详情](p33-phone-details.png) · [播放历史](p33-phone-history.png) · [清除确认](p33-clear.png)

**队列手势**　实施阶段从列表末项快速向下甩动时，Material 3 底部面板随手势收起。复测保留了滑至末尾的真实手势，再用列表滚动操作定位首项并点击跳播。快速下甩时面板仍可能收起。

## 验收边界

覆盖 A03、A11、A19、A20、A22、A23、A31、A37–A39、A43 的本机部分。使用合成数据、测试授权、可控网络状态及 HTTPS 回环无声短片，验证了应用内导航、解码与持久化。未登录真实网盘，未在实体手机或 DiLink 3.0 上测试。Alpha 1 的真实测试库登录、发布及恢复联调和实车休眠唤醒仍待验证。P4 接入视频缓存和预加载，P5 接入自建列表独立观看点。全程仅构建 Debug。
