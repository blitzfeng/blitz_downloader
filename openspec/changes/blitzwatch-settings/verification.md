# P8.2 双端设置整合验证

基准 `609c67836760cd62a2d1d6c2aa2d7aef28bdbfce`，独立分支 `bw/p8-2-settings`。只使用东看看 Debug、WatchP61 与合成数据。没有改动 DataStore 键、Room 表或版本。SyncDao 新增一条只读统计查询。应用仍使用原来的资料仓库与列表协调器。

## 逐项证据

| 任务 | 实施与检查 |
| --- | --- |
| 1.1 | SettingsStateTest.savedIsNotTestOrSyncSuccess 区分空配置、授权读取异常、测试草稿、已保存未检查、首次建库、有效零条与断网旧资料。SettingsRepositoryTest 用真实临时 DataStore 重开确认默认值与旧键。资料的本次检查标记与已存成功时间分开。 |
| 1.2 | LibraryScreenTest.isolationAndLateScopeOnBothPages 在同一界面写入隔离标志、恢复原绑定并换账号、切回。LibraryWorkflowTest 验证旧请求迟到。SettingsStateTest.lateStatusAndRebinding 核对同库旧会话、只读、未部署、备份异常。PlaylistSyncTest 覆盖实际授权改绑与恢复。 |
| 1.3 | SettingsStateTest.firstAndLaterReadErrors 依次注入首次 IO 异常、有效值后中断、重读成功，检查临时默认值及上次可信值均不会写回。LibraryScreenTest.restartWithFailureUsesInlineStatusAndReadRetry 检查重读、禁用、恢复及按项提示。 |
| 1.4 | SettingsStateTest.sameItemSerializesWhileOtherFailuresSurvive 用门闩延迟第一次保存，随后写入次数、外观和循环，检查旧失败不能覆盖新结果，其他项成功不能清除外观错误。SettingsRepositoryTest.failedWriteKeepsBothValuesAndCanBeRetried 注入 DataStore 更新异常。 |
| 2.1 | WatchShellTest、LibraryScreenTest、VideoHomeTest 验证手机齿轮、车机设置、双击、筛选锚点、滚动、子页返回与系统返回。总览保留布局和外观在播放前，确保从隐藏检测返回时仍看到布局入口。 |
| 2.2 | PairingScreenTest.offlineRefreshManualAndBack 与 ConnectionScreenTest 两个定向用例通过 LocalReceiver 返回空模拟无局域网，OkHttp 拦截器返回合成站点。覆盖手动回退、草稿取消、失效重登、测试不建库、切换待办提示、取消后重选、保存后回到第二个空库及重开。 |
| 2.3 | LibraryScreenTest.manualBothRoutesAndBack 使用真实导航、合成资料请求与注入失败的 SyncCoordinator 会话。关闭启动检查，总览双击一次、详情重试一次，资料请求共 2 次，列表连接共 3 次（含启动），执行中两页均禁用。 |
| 2.4 | A40。LibraryScreenTest 验证资料保留与恢复、冲突定位、重名恢复、回收站、记录、服务备份失败。重开含失败记录的 Room，重复进出仅显示行内提示。PlaylistSyncTest 在回环服务验证拒绝写入、恢复补交、去重和隔离。启动检查仅控制资料，回前台、联网、编辑等列表触发沿用原逻辑。 |
| 3.1 | A04、A24。PlaybackQueueTest 穷举 1–99 和非法值。LibraryScreenTest.customCountAndKeyboard 输入 0、1、2、99，PlaybackTest.carAndPhoneCountEditorAndManualChanges 检查默认 3、无限、100、2、5、换片及两入口一致。快捷值由同一 PlayCountSheet 限定为 1、3、5 和无限。自动隐藏、随机、循环与重开另由 PlaybackTest 和 SettingsRepositoryTest 覆盖。 |
| 3.2 | A20、A22。PlaybackTest 的 coldPausedKeepsManualPause、coldWithoutPointStaysHome、coldPlayingOnlyOnceAndPassiveBackground、coldEndedDoesNotAutoplay、foregroundAndPausedReturns、focusSignalsRespectManualPauseSwitchAndStaleGain 检查两开关、手动暂停、前后台、已结束和无记录。 |
| 3.3 | A31。HistoryDatesTest 核对跨日分组。PlaybackTest 检查详情有无分辨率与历史清除选项。ViewingTest 用两库重开验证默认保留续播、可选清除、保留已看和其他库。PlaylistTest 核对列表边界，清除路径不操作离线文件。 |
| 3.4 | A12、A24、A40。CachePlaybackTest.storageBothLayouts、managementScreens、independentStorageFailuresAndRetry 验证两入口、真实合成占用、3 GB 默认值、降限、清封面、配额及缓存写入分别失败并重试。SegmentCacheTest 使用缩小容量验证最久未用片段先释放、占用中延迟释放。OfflineManagementTest 对混合状态只重试失败项。 |
| 3.5 | A24、A34。WatchShellTest 重建 Activity，切换三种布局和主题。VideoHomeTest 与 SettingsRepositoryTest 验证排序重开。OrientationPolicyTest、OfflineTest、CachePolicyTest 核对设备方向和手机 10 / 5 GB。PlaybackTest.modeGeometryThemeAndPreference 验证播放常亮、暂停释放。 |
| 3.6 | ProbeNavigationTest 长按进入、重建及退出，ProbePlaybackTest 检查临时记录。PlaybackTest 检查方控关闭及后台行为。静态核对 src/debug 的 SettingsRoutes 长按语义与 src/release 只注册 settings，没有执行 Release。 |
| 4.1 | 合成 Compose 窗口 360×800 手机、720×1100 和 1024×600 车机、320×640 车机预览（1.6 倍字体），每种明暗各一次。WatchShellTest 另测 640×320 大字。检查末行与固定按钮边界、48 dp 触控、选中语义、数字键盘完成操作和返回。 |
| 4.2 | 复测命令和分组见下。仅使用指定设备，不清数据。 |
| 4.3 | `openspec validate blitzwatch-settings --strict`、`git diff --check` 和暂存差异复核。提交仅含本变更两份记录及 blitzwatch/src 下相关文件。 |

## 复测步骤

在仓库根执行以下命令。专用设备仅在两个端口均空闲时从独立终端启动。等待系统完成启动后再安装和测试。

```bash
./gradlew --offline --max-workers=3 :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug
if lsof -nP -iTCP:5586 -iTCP:5587; then exit 2; fi
ANDROID_AVD_HOME=/private/tmp/bw61-accept-avd emulator -avd WatchP61 -port 5586 -no-window -no-audio -no-snapshot -no-boot-anim
```

另开 Bash 终端，运行定向 UI 和仓库回归。以下按同一选择器列出测试，重复运行不累计计数。

```bash
set -e
watch_device() { adb -s emulator-5586 "$@"; }
watch_check() {
  test "$(watch_device emu avd name | head -1 | tr -d '\r')" = WatchP61 &&
  test "$(watch_device shell settings get global airplane_mode_on | tr -d '\r')" = 1 &&
  test "$(watch_device shell getprop sys.boot_completed | tr -d '\r')" = 1 || exit 3
}
pkg=com.blitzfeng.blitzwatch
runner=$pkg.test/androidx.test.runner.AndroidJUnitRunner
watch_check
watch_device install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
watch_check
watch_device install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
watch_check
cases=(
  CachePlaybackTest#independentStorageFailuresAndRetry
  WatchShellTest
  ProbeNavigationTest
  PairingScreenTest#offlineRefreshManualAndBack
  ConnectionScreenTest#manualLoginSelectionSaveRestartExpiredSessionAndSwitch
  ConnectionScreenTest#navigateFromBothEntrancesAndKeepDraftOnlyDuringRecreation
  LibraryWorkflowTest
  VideoHomeTest#coldStartOrder
  VideoHomeTest#pullRefreshFailureAndAnchorAcrossColumnsAndSettings
  ViewingTest
  PlaylistTest
  SegmentCacheTest#quotaBoundariesAndDeferredEviction
  CachePlaybackTest#storageBothLayouts
  CachePlaybackTest#offlineManagementPlaybackAndRelease
  CachePlaybackTest#threePassesOfflineReopenClearAndRetry
  CachePlaybackTest#realCopyAfterClearAndOfflinePlayback
  LibraryScreenTest
  PlaybackTest#coldPausedKeepsManualPause
  PlaybackTest#coldWithoutPointStaysHome
  PlaybackTest#coldPlayingOnlyOnceAndPassiveBackground
  PlaybackTest#coldEndedDoesNotAutoplay
  PlaybackTest#randomResumeAcrossProcesses
  PlaybackTest#queueDetailsBothLayoutsAndHistoryClearing
  PlaybackTest#immediateExitAndMissingDetails
  PlaybackTest#loopWrapUsesSameControllerCommandsAndKeepsPause
  PlaybackTest#carAndPhoneCountEditorAndManualChanges
  PlaybackTest#foregroundAndPausedReturns
  PlaybackTest#modeGeometryThemeAndPreference
  PlaybackTest#naturalShortClipsShareOneInactivityTimer
  PlaybackTest#rawMediaButtonsAndDisabledOrBackgroundSessions
  PlaybackTest#focusSignalsRespectManualPauseSwitchAndStaleGain
  ProbePlaybackTest#windowOnlyObservesTargetKeysAndHistoryIsEphemeral
  CachePlaybackTest#managementScreens
  OfflineManagementTest#statusesAutomaticAndQuotaAtStartup
)
classes=$(printf "$pkg.%s," "${cases[@]}")
watch_device shell am instrument -w -e p82Screens true -e class "${classes%,}" "$runner"
mkdir -p /private/tmp/bw82/screens
for file in $(watch_device shell run-as "$pkg" ls cache | tr -d '\r' | grep -E '^p82-(settings|sync|last|records)-[0-9]+-(light|dark|true|false)\.png$'); do
  watch_device exec-out run-as "$pkg" cat "cache/$file" > "/private/tmp/bw82/screens/$file"
done
```

在另一终端用 `mkdir -p build && python3 -B blitzwatch/src/test/playlist_loopback.py` 启动仓库已有的本机测试服务，需 OpenSSL 3。以下命令复用上述设备检查，结束由 trap 移除本轮映射。完成后在服务终端用 Ctrl-C 退出，再复核设备身份、飞行模式，仅关闭本次自行启动的模拟器。

```bash
(
  watch_check
  read -r port cert <build/p72-endpoint
  watch_device reverse --no-rebind tcp:$port tcp:$port
  trap 'watch_device reverse --remove tcp:$port' EXIT
  watch_check
  watch_device shell am instrument -w -e p72Port "$port" -e p72Cert "$cert" -e class "$pkg.PlaylistSyncTest" "$runner"
)
watch_check
watch_device emu kill
```

## 结果和限制

- Debug 主包和测试包构建成功。JVM 21 个测试类共 103 项通过，零失败、零跳过。lintDebug 为 0 错误、1 条既有 OldTargetApi 警告（targetSdk 36）。本机构建日志在 `/private/tmp/bw82/build.log`。
- 中间一次移动分组后，ProbeNavigationTest 检出返回首屏看不到布局，恢复原顺序后原断言通过。随后 51 项组合运行有 50 项通过，新增重读按钮的触控断言测得 40 dp，改用公共 48 dp 后重测通过。没有降低原有触控或存储断言。总览原单路检查更新的触控检查由固定双路操作及请求计数覆盖，首页仍测单路检查与重试。
- 重测 13 项时，correctRejectedRestoreFromSettings 有一次在等待列表名弹层消失时超出 5 秒。未改代码、断言或超时，单独复测 1/1 通过。保留该偶发现象供主会话复核。
- 脱敏图仅留本机 `/private/tmp/bw82/screens/`，共 32 张。文件名前缀 `p82-settings`、`p82-last`、`p82-sync`、`p82-records` 分别对应总览、末行、详情和记录。后缀为窗口宽度及 light/dark 或 false/true（是否深色）。未截取配置表单或二维码。
- 仅 WatchP61 飞行模式。P8.1 使用不可用接收端替身，无相机、有效配对或局域网监听。资料请求为合成目录或拦截器，列表协议另用本机回环临时服务和两套合成 Room 客户端。播放使用仓库合成短片。故障为注入异常或预置数据库状态。重启覆盖 Activity 重建、重新构造播放会话、DataStore 和 Room 重开，未清数据或模拟系统断电。缓存超限用等价小容量验证，未实际写满 3 GB。未验真实网盘、真实账号、真机输入法、实车旋转与方控或 Release。
- 最终按不同用例合计设备 63 项通过。组合组中 38 项沿用按钮尺寸修正前的通过结果，修正后重跑 LibraryScreenTest、ProbeNavigationTest、WatchShellTest 共 13/13，通过且未再出现弹层超时。另起本机回环服务复跑 PlaylistSyncTest 12/12。没有把重跑累计为新增通过项。日志分别在 `/private/tmp/bw82/accept.log`、`settings-confirm.log`、`sync-final.log`（同目录）。本轮两次 reverse 均移除，服务和自行启动的 WatchP61 已停止，lsof 复核 5586、5587、58948、64273 无监听。

## 5545efc 复核后的增量修正

- 首页读取失败时，禁用普通排序并收起已打开的菜单，持续提示到设置重新读取。列表临时排序仍可操作。LibraryScreenTest.readFailureBlocksOnlyPersistentOrderAndRetryRestoresIt 在菜单展开时注入读取失败，验证提示、禁用、列表排序不改变普通排序及重读后普通选择生效。
- WatchViewModel 持有空间设置的在途任务及两条独立结果，两个入口共用。沿用空间页一次只提交一项的规则，持久化与运行时调整全部完成后再解锁。重读在提交完成后重新订阅 DataStore。CachePlaybackTest.lateStorageWritesAcrossBothEntrances 用两个 CompletableDeferred 门闩，先从设置提交配额，在离线入口检查禁用与迟到 IO 失败，再从离线入口提交缓存上限，回设置检查禁用、保存值与实际限制一致、原配额错误仍在，并成功重试配额。UI 注入合成存储回调，实际使用测试缓存和离线仓库，DataStore 读写及重开由 JVM 另测。状态随 ViewModel 保留，不跨进程保存瞬时提示。
- 本轮只跑定向复测。Debug 主包及测试包构建成功，SettingsRepositoryTest、SettingsStateTest、CachePolicyTest 共 20/20。WatchP61 飞行模式 6/6，日志在 `/private/tmp/bw82/build-fix.log` 和 `/private/tmp/bw82/fix.log`。未清数据、未设置新端口映射，测试后已关闭本轮启动的模拟器。上文全集与 lint 结果属于前次提交，增量全集留主会话。
- 复测沿用上文设备启动、身份核对和两次安装命令，构建及用例选择如下。

```bash
./gradlew --offline --max-workers=3 :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest --tests '*Settings*' --tests '*CachePolicy*'
watch_check
watch_device shell am instrument -w -e class com.blitzfeng.blitzwatch.LibraryScreenTest#readFailureBlocksOnlyPersistentOrderAndRetryRestoresIt,com.blitzfeng.blitzwatch.CachePlaybackTest#lateStorageWritesAcrossBothEntrances,com.blitzfeng.blitzwatch.LibraryScreenTest#restartWithFailureUsesInlineStatusAndReadRetry,com.blitzfeng.blitzwatch.CachePlaybackTest#independentStorageFailuresAndRetry,com.blitzfeng.blitzwatch.CachePlaybackTest#storageBothLayouts,com.blitzfeng.blitzwatch.VideoHomeTest#coldStartOrder "$runner"
```

## dc785d2 复核后的空间快照修正

主会话集成全量设备第 22 例 `CachePlaybackTest.storageBothLayouts` 第 1131 行失败。仅核对了 `/private/tmp/bw82-full.log` 该用例片段。关闭缓存后底层用量为零，界面仍显示 14.2 KB 且清理按钮已启用。原因是原先只依赖 busy 布尔切换触发异步读取，解锁早于读取完成，快速切换也可能被合并。

- StorageActions 每次提交结束先递增快照版本，再解除写入占用。页面仅在写入结束且持有同版本快照时才开放操作。播放、封面及离线用量在同一读取协程内完成并一起发布，旧版本返回时直接丢弃。清理完成也走同一个刷新入口。两个入口继续共用 ViewModel 内的写入任务与结果。
- 新增 JVM 用例 `SettingsStateTest.storageRequiresFreshSnapshotEvenIfBusyWasNeverObserved`，对快速提交、门闩延迟、重复提交及 IO 失败检查新旧快照的启用条件。未修改设备测试或放宽断言，未增加等待。本轮不使用设备，由主会话复跑第 22 例和设备全集。
- `./gradlew --offline --max-workers=3 :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest` 成功，JVM 104/104，零跳过。日志在 `/private/tmp/bw82/build-snapshot.log`。
