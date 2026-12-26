# 东看看 P7.2 Android 列表同步验证

2026-12-26，分支 `bw/p7-2-playlist-sync`，基准 `ff4f139f4d3b522487276848692a2d9df39dc3e7`。独立工作树 `19d7/blitz_downloader`。仅改东看看源代码、测试、Room v7 导出与本变更的任务和证据。未修改服务、公共模块、媒体 v1 或共享文档。

## 结果与证据

本次使用 1 台 API 34 专用模拟器、2 套独立客户端 Room、0 台真实设备。两个客户端在同一测试进程中使用不同账号、独立数据库和播放记录。服务端为仓库 P7.1、临时 SQLite、临时备份目录及回环身份替身。测试证书和时钟控制只存在于测试源。下表中的 build 路径相对本独立工作树根目录，日志、APK、截图均不入库。

| 任务 | 验证 | 结果与位置 |
| --- | --- | --- |
| 1.1 | PlaylistApiTest 用 HTTPS MockWebServer 逐条核对 16 组 http-v1.json 的路径、方法、请求体、原始授权与回执。测试端口和前缀、重定向、超时、取消、错误分类、重复键、整数越界、4 MiB 超限及错误脱敏 | JVM 通过，见 `blitzwatch/build/test-results/testDebugUnitTest/` |
| 1.2–1.3 | ConnectionEditorTest、ConnectionRepositoryTest、ConnectionScreenTest 验证权限探测只读 access、网盘可读仍能保存、旧选择迟到、切换确认及切回同范围的旧会话拒绝。failureReplayRecoveryAndIsolation 再测撤权、只读、改绑后重开、回到原空间及收到页后会话失效 | 通过。列表授权故障独立于视频库。重绑持久隔离，原绑定成功拉取后解锁 |
| 2.1 | Python 逐段执行 KSP 实际迁移，注入 6→7 事务失败、回滚重开再迁移，检查原行与外键。VideoQueryTest 从六份旧 schema 直接建库、用 Room 升级并重开两次 | v1–v6 六条路径均通过。含账号、旧列表、分行参数、进度、已看、完整文件、暂停断点及手动排除。旧 schema 未覆盖 |
| 2.2–2.4 | P5 PlaylistTest、快加回归与实际服务离线链。concurrentEditFrozenAndPurged 在服务已写入、客户端收到回执前追加并断线。failureReplayRecoveryAndIsolation 核对重开后重发正文逐字相同。collisionAndOldRelation、badBaseAndMismatchedReceiptStayBlocked 核对重名、关系重建、损坏基础、复用操作身份、另存和重开后停止自动提交错误 | 通过。后继只在前驱可确认时推进。服务已包含的追加去重，旧移除不指向新关系。不可确认时在数据同步中显式另存，保留当前顺序并分配新身份 |
| 3.1–3.3 | 初次空库、同名同手动位置、确认不推进游标、四条一页、第二页断线、重开、缺号和重复页。用 SQLite 触发器中止写游标并确认列表和游标同时回滚。临时服务调用实际 Backup 和 restore 更换代次，旧草稿待核对 | 通过。见 offlineChainPageRollbackAndLargeList、invalidPages 和 failureReplayRecoveryAndIsolation |
| 3.4–3.5 | bothOrdersConverge 交换先后重连顺序，交叉增删、追加相同作品、改名与追加、独立重排、冲突改名和排序、删除碰编辑。重拉核对每个来源仅一份副本。另测一万条成员及前导零 | 通过。两端均为 CBAD、BADC，副本无最近播放或自动离线。首轮发现后继重复追加未去重，修正后重测通过 |
| 4.1–4.2 | 延后两天删除、丢确认再等一天重发，删除时间仍为首次确认时刻。30 天后真实 410、清除标记、旧恢复待办不能复活原表。automaticSourcesAfterMissedCycle 只应用同代完整快照，复核删除代次、旧在播来源、普通追加、其他来源与手动排除 | 通过。待提交删除不倒计时，服务确认后按 UTC 毫秒加 2592000000。过期草稿只能核对另存 |
| 4.3–4.4 | A16、A17 用合成短片分别回归已移除引用的完整副本播放、缓存不足时跳过、资料落后及选定关系清理。A30、A31、A35–A37、A43 用两套 Room 记录不同视频、遍次、秒数、历史和已看。保留首页原轮序，列表 B、C 移除后从 D 开始，再移除 D 返回空结果 | 通过。真实合成文件播放由 CachePlaybackTest 单独执行，双端观看点由 PlaylistSyncTest 验证，未并行启动两台播放器 |
| 5.1–5.3 | coordinatorCoalescesAndRetainsFailure 验证启动、编辑、连续十次手动合并、断线保留上次成功时间与联网恢复。进入列表、保存和前台通过事件触发，无后台定时器。LibraryScreenTest 验证两路状态、备份异常、冲突副本管理、回收站和返回。ConnectionScreenTest 和 P5 回归双端入口 | 手机 360×800、车机 720×1100 和 1024×600、窄屏 320×640 字号 1.6 倍，各日夜两种，共 16 张合成截图在 `build/p72-screens/`。首轮按钮高度 40 dp，改为至少 48 dp 后语义和滚动测试通过。快加补充待同步文案后更新两条旧文本断言 |
| 6.1 | Android 生产 PlaylistApi 与 PlaylistSync 经专用回环 TLS 连接 P7.1。测试包含故障注入、换代、403、409、410 和旧请求去重 | `build/p72-revision-final.log` 12/12，`build/p72-server.log` 记录方法、路由末段和状态码。132 次 access 成功、1 次拒绝、25 次 snapshot、161 次 changes、99 次 POST 成功、4 次 409、1 次 410。客户端停服故障以 IOException 注入。首轮另在宿主实际关闭并重启临时实例，原端口连接拒绝后重发回执相同且 head=1，见 `build/p72-restart.log` |
| 6.2 | Debug 主包、测试包、JVM、lintDebug、迁移、P5、P6.1、P6.2 和双端 UI | `build/p72-rev-final.log` 构建成功，JVM 98/98，无跳过。lint 0 错误，1 条既有 OldTargetApi 警告。定向回归 37/37，加上回环联调共 49/49。见 `build/p72-revision-final.log` |
| 6.3 | 当前变更严格校验、核对 Git 范围与空白 | 见下方命令。由主会话复核、集成和归档 |

本次完成后已删除本轮 adb reverse 映射、停止临时服务，复核 WatchP61 和飞行模式 1 后关闭自己启动的模拟器。5586、5587 及本轮临时服务端口均已释放，未清除设备数据。

## 95e6905 复核后的修正与复测

- 改绑隔离。realRebindRejectsOfflineDraftAndRestoresOriginalSources 在临时 P7.1 中实际变更同一身份的授权映射，使用改绑前保存的预览、自动设置、快加回执与分配草稿。检查原列表查询为空、自动任务撤回、暂停手动任务及排除保留、全库添加可用。切回后恢复自动来源，旧草稿仍拒绝。isolationDropsOfflineDrafts、isolationClosesManagementDraft 直接改变 Room 绑定状态，检查离线选择重置、自动设置退出、管理更名草稿收起。首轮测试错误地等待已关闭的列表面板自动出现，已改为主动重开后核对。
- 重名恢复。correctRejectedRestoreFromSettings 从设置进入数据同步，点按原列表核对项、更名恢复。restoreNameCorrectionReplaysSameListAndKeepsTail 使用两个逻辑端占用同一名称，重开数据库、丢一次纠正回执、再次重开重试。检查只替换被拒恢复的操作 ID、保留原表 ID 与顺序、后继追加和另一端同名表，双端自动离线关闭。staleRestoreCorrectionCannotCrossDeletionCycle 验证另一端恢复再删除后拒绝旧纠正。
- 删除回执。lateLocalDeleteKeepsExplicitChoicesButRemoteCycleResets 覆盖离线删除、恢复、主动播放、重开自动离线和丢回执重放。本机同周期回声保留主动选择，另一端的删除恢复重置选择。automaticSourcesAfterMissedCycle 补测跨周期快照。
- 严格校验。JVM snapshotRejectsImpossibleDeletionCyclesWithoutOverflow 覆盖代次上界与 Long 极值。Room pageValidationIsAtomicAndRollbackNeedsReview 注入非法相邻状态、非法页第二条、重复页、同游标篡改，核对列表、成员、游标和本机偏好不变，另验证快照回退保留待办并标为 REVIEW。
- 底部操作。syncLayoutsConflictAndReturn 直接检查首屏按钮、滚动后的按钮边界一致、高度至少 48 dp、滚动区不与按钮重叠。立即同步与重试共用同一按钮。全部定向设备用例共用一次 instrumentation 和同一临时实例的 p72Port、p72Cert。截图沿用原名。

## 复测步骤

从仓库根目录执行。Gradle 使用本机缓存。测试库只用合成样片。

```sh
mkdir -p build
./gradlew --offline --max-workers=3 --console=plain :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug
python3 blitzwatch/src/test/migration.py
OPENSPEC_TELEMETRY=0 openspec validate blitzwatch-playlist-sync --strict
git diff --check
git diff --cached --check
```

仅在两个端口均空闲时，从单独终端启动专用模拟器。等待开机，名称和飞行模式均匹配才继续。另开一个终端在仓库根执行 `python3 -B blitzwatch/src/test/playlist_loopback.py >build/p72-server.log`，需要 Python 3.10+ 和 OpenSSL 3。启动后生成的端口和公开测试证书仅用于本轮。

```sh
if ! lsof -nP -iTCP:5586 -iTCP:5587; then
  ANDROID_AVD_HOME=/private/tmp/bw61-accept-avd "$ANDROID_HOME/emulator/emulator" -avd WatchP61 -port 5586 -no-window -no-audio -no-snapshot -no-boot-anim
fi
```

```sh
set -e
watch_adb(){ adb -s emulator-5586 "$@"; }
test "$(watch_adb emu avd name | head -1 | tr -d '\r')" = WatchP61
test "$(watch_adb shell settings get global airplane_mode_on | tr -d '\r')" = 1
watch_adb install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
watch_adb install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
read -r port cert <build/p72-endpoint
watch_adb reverse --no-rebind tcp:$port tcp:$port
trap 'watch_adb reverse --remove tcp:$port' EXIT
pkg=com.blitzfeng.blitzwatch
runner=$pkg.test/androidx.test.runner.AndroidJUnitRunner
classes='com.blitzfeng.blitzwatch.PlaylistSyncTest,com.blitzfeng.blitzwatch.VideoQueryTest,com.blitzfeng.blitzwatch.PlaylistTest,com.blitzfeng.blitzwatch.OfflineManagementTest,com.blitzfeng.blitzwatch.OfflineRepositoryTest,com.blitzfeng.blitzwatch.ViewingTest,com.blitzfeng.blitzwatch.ConnectionScreenTest,com.blitzfeng.blitzwatch.LibraryScreenTest,com.blitzfeng.blitzwatch.CachePlaybackTest#removedCopyAndPlaylistPoint,com.blitzfeng.blitzwatch.CachePlaybackTest#p5RemovedWithCacheCopyAndOnlineExhaustion,com.blitzfeng.blitzwatch.CachePlaybackTest#realCopyAfterClearAndOfflinePlayback,com.blitzfeng.blitzwatch.PlaybackTest#p5LayoutsAndFilteredCreation,com.blitzfeng.blitzwatch.PlaybackTest#p5ManageAndOrder,com.blitzfeng.blitzwatch.PlaybackTest#p5ResumeAndFilteredSources,com.blitzfeng.blitzwatch.PlaybackTest#p5QuickChangeAfterCutAndRecycle,com.blitzfeng.blitzwatch.CachePlaybackTest#isolationDropsOfflineDrafts,com.blitzfeng.blitzwatch.PlaybackTest#isolationClosesManagementDraft'
watch_adb shell am instrument -w -r -e p72Screens true -e p72Port "$port" -e p72Cert "$cert" -e class "$classes" "$runner" >build/p72-revision-final.log
tail -9 build/p72-revision-final.log
watch_adb reverse --remove tcp:$port
trap - EXIT
mkdir -p build/p72-screens
for w in 320 360 720 1024; do for n in true false; do for label in summary history; do
file="p72-$w-$n-$label.png"
watch_adb exec-out run-as com.blitzfeng.blitzwatch cat cache/$file > build/p72-screens/$file
done; done; done
file build/p72-screens/*.png | head -6
```

复测后在临时服务终端用 Ctrl-C 退出，自动清理临时 SQLite、测试私钥与备份。仅对自己启动且复核身份和飞行模式的模拟器执行 `adb -s emulator-5586 emu kill`。不清数据。

## 未测项与风险

- 未接真实网盘、外网、个人账号或媒体。未部署服务，未做实车、真机、两台物理设备、真实网络切换、系统读屏或长时间功耗测试。布局使用 Compose 强制尺寸与字体，授权切换使用合成身份。进程中断用丢响应、重建同步器及关闭重开独立 Room 验证。
- 首次授权前的待办只归原库。已绑定空间发生变化时暂停并隔离，恢复原绑定后再拉取。服务换代后保守关闭旧自动离线并要求核对待办。恢复重名可在原删除版本和周期内更名恢复原表。按序补交遇到不可修复的前驱会暂停后续写入，可在“设置 → 数据同步”核对并另存。另存使用新列表身份，不继承原表观看点。
- 请求上限 4 MiB，快照和页上限 16 MiB，其他响应上限 64 KiB。超大空间及低内存设备仍需容量验证。未实现常驻服务或可选的 30 秒轮询。未做 Release、聚合打包、推送、合并或归档。
