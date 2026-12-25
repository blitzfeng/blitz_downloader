# P6.2 离线管理验证与交接

2026-12-26，独立分支 `bw/p6-2-offline-management`，基线 `8d5511fe882700ca9c3acc8afb419b9a86e0ce90`。只构建东看看 Debug。数据来自合成目录、样片和本机回环 HTTP，专用 WatchP61 为 Android 14 / API 34、720 × 1600 px、320 dpi，飞行模式下在测试中注入网络状态。没有访问真实网盘或个人媒体。

## 退修复核（基于 94a6bb5）

空间管理按上一条导航记录区分“返回设置”和“返回离线页”。自动离线返回下载任务，返回动作与无障碍描述共用父页。管理页按当前发布的副本身份核对勾选和快捷选择，换版后剔除旧项并重算条数、体积和全选状态。移除弹窗保存打开时的选择快照，所选项变化时撤下确认操作并提示重新核对。点击确认后仓库仍在事务内复核原快照和快捷选择依据。

本次仅执行下方 Debug 构建、JVM、lintDebug、OpenSpec 严格校验和 Git 差异检查。两个 APK 构建成功，JVM 92/92，无跳过，含 `OfflineTest.replacementDropsOnlyStaleSelectionAndPreservesConfirmationSnapshot`。lintDebug 0 错误，1 条既有 OldTargetApi。主包 SHA-256 为 `cea6b27ea347559f0092eb4efc10f2d2bc56cc6a4d464aeca01a11d6962a4927`，测试包为 `f499b8fa993074ff8a9b1e53fcbd4c70c5ff439f5e353c9f14db900ff8c55c51`。

退修期间设备由主会话独占，本会话未接触设备。下列 Compose 用例已编译，待主会话按下方设备段复测，均包含在 `CachePlaybackTest` 中。下文设备结果和截图均来自退修前的 94a6bb5。

- `managementScreens` 验证从离线网格进入空间再返回，以及自动离线返回任务后保留暂停状态且不保存草稿。
- `storageBothLayouts` 验证从设置进入空间，仍返回设置并可定位“离线与缓存”。
- `automaticReplacementInvalidatesSelectionAndOpenConfirmation` 使用合成样片交换原件并逐条开启列表自动更新，分别检查全选后、确认中换版。核对剩余勾选、体积、复核提示、无删除、无排除和零视频请求。

## 复测

从仓库根运行，只能在主会话分配同一专用测试机且独占期间执行设备段。以下第一组包含专项用例，第二组单独复核并导出截图，不重复计数。

```sh
set -e
export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew --offline --max-workers=3 --console=plain :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug
python3 blitzwatch/src/test/migration.py
openspec validate blitzwatch-offline-management --strict
openspec instructions apply --change blitzwatch-offline-management --json
git diff --check 8d5511fe882700ca9c3acc8afb419b9a86e0ce90
watch_device() { adb -s emulator-5586 "$@"; }
verify_watch() {
    test "$(adb -s emulator-5586 emu avd name | head -1 | tr -d '\r')" = WatchP61
    test "$(adb -s emulator-5586 shell settings get global airplane_mode_on | tr -d '\r')" = 1
}
verify_watch
watch_device install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
watch_device install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
pkg=com.blitzfeng.blitzwatch
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
watch_device shell am instrument -w -e class "$pkg.VideoQueryTest,$pkg.OfflineRepositoryTest,$pkg.SegmentCacheTest,$pkg.PlaybackTest#carAndPhoneCountEditorAndManualChanges,$pkg.PlaybackTest#automaticDraftCancelSaveAndPending,$pkg.PlaybackTest#randomResumeAcrossProcesses,$pkg.CachePlaybackTest,$pkg.OfflineManagementTest" "$runner"
verify_watch
watch_device shell am instrument -w -e p4Screens true -e class "$pkg.OfflineManagementTest,$pkg.CachePlaybackTest#offlineManagementPlaybackAndRelease,$pkg.CachePlaybackTest#managementScreens,$pkg.CachePlaybackTest#narrowOfflineAnchorAndNewVersion" "$runner"
verify_watch
mkdir -p build/p62-screens
for name in update empty grid-{320,360,720,1024}-{light,dark} manage confirm add tasks auto cancel space quota; do
    watch_device exec-out run-as "$pkg" cat "cache/p4-p62-$name.png" > "build/p62-screens/$name.png"
done
```

## 任务证据

| 清单 | 验证与结果 |
| --- | --- |
| 1.1、1.4 | `OfflineManagementTest.localAgeRemovalAndVersionGuard`、`offlineRoundReopensAndAnotherLibraryCannotAffectAge`、`OfflineTest.shortcutRequiresReliableLocalEvidence`。按保存时间倒序、作品 ID 升序，缺图占位，原件移除保留快照。30×24 小时临界值可选，少 1 ms、时钟倒退、未满期、旧副本时间未知、已看但清过历史均跳过。另一库同 ID 的观看不影响本库。快捷操作只改勾选，移除事务重算时间并检查副本身份。 |
| 1.2 | Room v6 只为 offline_files 增加可空 savedMs，旧数据为 NULL。保留 v1–v5 schema。主机 SQLite 从每个旧版逐版重开并核对快照与外键。Android `VideoQueryTest` 从 v1–v5 分别迁移并重开两次，v5 包含旧副本记录、123 B 暂停断点、排除、列表、待同步编辑、轮序和 8 秒观看点。实际文件重开另由 `OfflineRepositoryTest` 验证。 |
| 1.3、2.5 | `CachePlaybackTest.offlineManagementPlaybackAndRelease` 从第 2 项出帧，切随机和循环，返回续播后即使在线也只读副本。在播移除及另一项移除后，跳过缺失、切片释放，站点视频请求 0 次。`offlineRoundReopensAndAnotherLibraryCannotAffectAge` 验证数据库重开恢复来源、轮序、遍次并跨轮。旧 token 触发整批回滚。A16、A25、A27、A29 覆盖索引移除、错误更新保旧、在读换版、等长损坏拒播、混合队列和整队不可播。 |
| 2.1、2.2 | `tenThousandAndStaleSelections` 全库 10000 条合计 10240000 B。列表重复和失效成员排除。已有一副本和一暂停任务后 9998 条分批提交，每批至多 400 条，同一事务。空选、预览取消、成员变动、任务竞争、撤权、重复提交均不追加。只有确认后解除对应排除。 |
| 2.3、2.4 | `statusesAutomaticAndQuotaAtStartup` 混合失败、手动暂停、空间不足、等待、在下、排队，逐行对比批量重试结果。多表合并、过期版本拒绝、同步操作不增加。`membershipsReopenPauseAndExclusion` 回归 A09、A10，重开联网保持手动暂停，删除恢复不回补，手动下载解除排除。A40 本机部分覆盖重试和清封面。 |
| 3.1、3.2 | `SettingsRepositoryTest.quotaSurvivesLayoutAndRestart`、`OfflineTest` 和设备启动低配额测试。按 1024³ B 计 GB，只接受正整数且换算不能溢出。车机默认 30/10 GB，手机 10/5 GB（配额/预留）。实际剩余 12 GB、车机已有承诺 0.5 GB 时再容纳 1.5 GB。空间统计按所有库的完整文件、部分文件、播放缓存、封面缓存合计，待释放已包含，待写承诺单列。降低配额撤销超额承诺，保留文件和断点。 |
| 3.3 | A08、A12、A33、A40。`SegmentCacheTest.quotaBoundariesAndDeferredEviction` 用缩小限额验证 LRU、关闭、即时释放 1000 B 及待释放 1000 B，解除占用后归零。默认播放缓存 3 GB，封面 256 MB。模拟设备剩余读取异常显示未知。清封面不动视频，清播放缓存保留副本、观看点和断点。 |
| 4.1–4.4 | `managementScreens`、`narrowOfflineAnchorAndNewVersion`、`offlineManagementPlaybackAndRelease` 验证手机及车机点播、末项滚动返回、缺图新版、手动更新等待网络、固定入口、添加来源、两项暂停、取消返回及确认、自动开关返回和保存、配额键盘与非法输入。18 张脱敏 PNG 留在本工作树 `build/p62-screens/`，不提交。Compose 模拟 360×800 手机、720×1100 车机竖屏、1024×600 横屏、320×640 强制车机 1.4 倍字，各含日夜，另有空态、管理、移除确认、添加、任务、自动、取消、空间、配额和更新。横屏首屏可见卡片的一部分，向上滚动查看完整资料。 |
| 5.1 | A28、A33 的 `sparseDownloadsAndBufferPressure` 在缓冲受限时 3 个自动任务排队，恢复后自动和手动各请求 100–299 B，回环站点发送及客户端正文均为 400 B，完整副本合计 70000 B。完整命中及离线点播无视频取流。A24 回归次数编辑、布局和播放切换，另测随机续播及 P5 自动离线草稿。 |

## 构建与边界（5.2、5.3）

- Debug 主包及测试 APK 构建成功。主包 SHA-256 为 `13bbfbc13c00cb0b5179406b697db1e35c2994b391bf108572fc5944b00d451a`。东看看 JVM 91/91，无跳过。lintDebug 为 0 错误、1 条既有 OldTargetApi。KSP 提示两个嵌入 Asset 的实体不继承索引，原复合主键保留。
- 最终定向设备回归 46/46，通过耗时 167.059 秒。包括 VideoQueryTest 8 项、OfflineRepositoryTest 1 项、SegmentCacheTest 5 项、PlaybackTest 3 项、CachePlaybackTest 25 项和 OfflineManagementTest 4 项。专项 7 项均包含在内。
- 首次构建遇到 Compose 内联返回的 D8 错误，改为条件分支。专项首测一项错误地要求索引更新后封面不变，一项按钮高度 40 dp。分别修正为验证可用封面与已移除快照、固定操作最小 48 dp。后续专项 5/5，扩展后 7/7（25.387 秒）。已按截图修复下载完成时概览短暂滞后。OpenSpec 严格校验及 Git 差异检查通过。
- 只验证合成回环站点和指定模拟器。设备形态通过 Compose 尺寸覆盖验证，车机容量按模型和注入边界验证。未测实体手机、实车触控与方控、物理旋转、真实热点或蜂窝切换、真实网盘、强杀、真实磁盘写满和 30 GB 满载。万条覆盖预览和事务入队，未做万条持续传输压力测试。空间按应用文件长度和缓存报告计量，文件系统块开销以设备剩余为准。清历史后无依据的作品仍需手动选择。未做服务端同步失败恢复、下载器回归、Release、推送或部署。模块全套设备回归、集成和归档交主会话。
