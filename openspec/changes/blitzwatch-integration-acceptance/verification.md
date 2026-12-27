# P8.3 本机 Debug 验证

2026-12-27（UTC+8）。从干净的独立工作树 `6d18`、`fe5d5fb8bc5dbf04e9847e11b097ce92c11ab2c0` 创建 `bw/p8-3-integration-acceptance`。使用仓库内 spec-driven 变更，沿用正式规范。按行拆分 Markdown 表格，检查编号严格等于 A01 至 A43，逐行比较编号、操作及通过条件，43 行与[原文](../../../blitzwatch/docs/decisions.md)一致。

macOS 26.5.1 arm64，JBR 17.0.14，Gradle 8.14.4，SDK Build Tools 36.0.0，ADB 37.0.1，OpenSpec 1.13.1，Python 3.14.6 / SQLite 3.53.4，Node 26.6.0，Swift 6.3.3。只用仓库公开 v1、合成短片和图片、临时 Room / SQLite、回环 TLS、模拟 OpenList、专用 WatchP61。普通下载器只构建，设备仅用隔离下载器和东看看。无真实账户、网盘、媒体、相机、局域网、物理设备或 Release。两套独立客户端与两个应用进程分别验证共享列表和配对。

**结论暂缓通过。** 东看看设备测试 162/162。隔离下载器 15/17，原播放器恢复超时，标签管理深色启动崩溃、浅色测试定位歧义。下载器 Lint 仍有 32 条基线错误。详见第 4 节。任务完成表示已执行并登记，不能代替主会话验收。

[43 项矩阵](acceptance.md) · [逐方法结果](methods.md) · [三档规模与字节](measurements.md) · [停车及双机待测表](field-checks.md)

## 1. 候选和主机

从仓库根执行。下列 `$D` 是本轮 `mktemp -d /private/tmp/bw83.XXXXXX` 目录。构建日志、APK、临时端点及原始设备输出不入库。

```sh
export JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=/private/tmp
gradle_debug() { ./gradlew --offline --max-workers=3 --console=plain "$@"; }
gradle_debug -PrecoveryValidation=true :app:assembleDebug :app:assembleDebugAndroidTest :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest
cp app/build/outputs/apk/{debug/app-debug.apk,androidTest/debug/app-debug-androidTest.apk} "$D/"
gradle_debug -I blitzwatch/docs/verification/p8.1/acceptance.gradle :core:pairing:testDebugUnitTest --tests com.blitzfeng.core.pairing.PairingAcceptance
gradle_debug :app:assembleDebug :blitzwatch:assembleDebug :app:testDebugUnitTest :blitzwatch:testDebugUnitTest :core:pairing:testDebugUnitTest :core:cloud-contract:test :core:designsystem:testDebugUnitTest :core:pairing:lintDebug :core:designsystem:lintDebug :blitzwatch:lintDebug
gradle_debug :app:lintDebug
gradle_debug :blitzwatch:assembleDebugAndroidTest :blitzwatch:lintDebug
python3 -B blitzwatch/src/test/migration.py
swift -module-cache-path "$D/swift" blitzwatch/src/test/decode.swift
```

用 `aapt dump badging` 检查清单，`aapt dump xmltree … AndroidManifest.xml` 与 `pm list instrumentation` 核对目标，`shasum -a 256` 计算包摘要。两款普通包分别通过 `apksigner verify --print-certs`，仅在内存比较 SHA-256，证书相同。相机权限仅下载器声明，相机和自动对焦均非必需。东看看不声明相机权限。首次构建有 SDK XML 版本与 KSP 嵌入实体索引警告，构建成功。

| Debug 包 | SHA-256 |
| --- | --- |
| com.blitz.downloader（只构建） | 34b8d45c75c2baea05808e97e276eec95abc69a31f85819109feb730b2e8b47a |
| com.blitz.downloader.recoveryvalidation | 0a2aa0cbcc49cb5aa4470355a7df91e56ea81ed421c814e16fe6eee6d107b4f6 |
| 上项 .test | 7b5ccdc3107540c55189846c0471eddc0b7f441d2a45b321433d6d8ac78d256c |
| com.blitzfeng.blitzwatch | 98adc02bb089bf30aa76bde064f14f4b69e3d2a61acc5ceeaf56c0e3f67f8dc9 |
| 东看看 .test 原集 | f9a0dc7b0a6989f6781bb07e8751db8ec28f28be4e2eeed1f3073971ef8cc6aa |
| 东看看 .test 增补后 | 772710241002a1006bdc8143a49ec5856009688ff8fdc9c0f547ce181248b825 |

### JVM 与 Lint

各模块 `build/test-results/*/TEST-*.xml` 逐个读取 testcase，以模块、classname、name 去重，失败、错误、跳过均为 0。配对独立边界先跑 1/1，单列，不混入常规结果。云协议是纯 JVM 模块，使用其独立 test 任务。

| 模块 | XML 文件 | 唯一通过 | 相对 P8.1 / P8.2 | lintDebug |
| --- | ---: | ---: | --- | --- |
| 下载器 | 65 | 425 | 持平 / 未跑全套 | 失败，32 错误、209 警告、5 提示 |
| 东看看 | 21 | 104 | +5 / 持平 | 0 错误，OldTargetApi 1 |
| 配对 | 1 | 15 | 持平 / 持平 | 0 错误，CustomX509TrustManager 1 |
| 云协议 | 4 | 16 | 持平 / 持平 | 不适用 |
| 设计系统 | 1 | 1 | 持平 / 持平 | 无问题 |
| 常规合计 | 92 | 561 | P8.1 为 556，P8.2 同范围四模块为 136 | 无新增错误 |

下载器 Lint 退出 1。只读比较本树和 `/private/tmp/bw81-integration` 的 `app/build/reports/lint-results-debug.xml`。筛 Error/Fatal，去掉工作树根路径后以 (id, location.file, location.line, message) 计多重集，两向差集均 0。原有错误位置如下，未屏蔽规则。

| 规则 | 位置（同行的不同消息和重复项均保留） |
| --- | --- |
| LocalContextGetResourceValueCall ×13 | AiReferenceManageActivity.kt 101、107，BatchTagReviewActivity.kt 194、195、198、202–207、212，CleanOrphanedFilesDialogFragment.kt 74 |
| NewApi ×12 | DouyinWebSigner.kt 34、54，BackupFileStore.kt 21 ×4，BatchDownloadCoordinator.kt 318、399、628，SingleDownloadFragment.kt 218，MediaVisibilityManager.kt 150 ×2 |
| MissingPermission ×4 | DownloadService.kt 258、271，AiBatchAnalysisService.kt 270、282 |
| UseAppTint ×3 | fragment_list_download.xml 42，item_video_grid.xml 137、155 |

### v1 与旧库

- 复用 [commit 与 catalog](../../../docs/cloud-v1/)。下载器 PublicCompatibilityTest、CloudProtocolTest.fixturesAndBoundaries、CloudUploadTest.productionReaderRejectsCoercedFieldsAndBrokenPrivateScope 复核公开字段、私有引用拒绝。dailyTagDeltaIsBoundToOneFullBackupAndItsKey 检查标签增量与全备份的绑定。CloudV1 的 digestIsOverTheUnmodifiedBytes 验截断、追加及等长替换。东看看 VideoCatalogTest 和 CloudMediaResolverTest 验图集混排、损坏非视频引用拒绝、同版不重读、损坏和中断不当作空库。
- 本树无网页依赖。在临时目录复制本树 web 的 src、tests、package.json、tsconfig.json 与相邻 docs/cloud-v1，只读复用主树已有 web/node_modules 的软链接。在临时 web 下执行 `node --import tsx --test tests/*.test.ts`，6/6、零跳过。包括同名作者、坏版本、截断及等长替换、无效关联、仅云端新标签和诊断引用。
- 主机迁移脚本分别从 v1–v6 逐版升级到 v7 重开，去重、恢复、排除、断点均通过。首次在 JVM 生成 published.mp4 前运行 Swift 报 -11800，生成后沙箱内解码报 -11821。使用主机 AVFoundation 复跑相同命令，合成副本解码 90 帧。


## 2. 专用设备与分组

实测一台 WatchP61，Android 14 / API 34，720×1600，320 dpi。启动前两个端口均未占用。原机已有隔离下载器和东看看及测试包，未卸载、未清数据。先独立操作东看看，再覆盖安装隔离包。未验证卸掉下载器后的全新单装，见 [M1](field-checks.md)。

```sh
if lsof -nP -iTCP:5586 -iTCP:5587; then exit 2; fi
ANDROID_AVD_HOME=/private/tmp/bw61-accept-avd emulator -avd WatchP61 -port 5586 -no-window -no-audio -no-snapshot -no-boot-anim
```

另一终端，启动完成后按以下顺序。安装前核实上表包名和目标，勿安装普通下载器。下列简写合并了重复检查，按实际运行的类分组。

```sh
set -e
watch_adb() { adb -s emulator-5586 "$@"; }
guard() {
  test "$(watch_adb emu avd name | head -1 | tr -d '\r')" = WatchP61 &&
  test "$(watch_adb shell getprop sys.boot_completed | tr -d '\r')" = 1 &&
  test "$(watch_adb shell settings get global airplane_mode_on | tr -d '\r')" = 1 &&
  watch_adb "$@"
}
w=com.blitzfeng.blitzwatch
p=com.blitz.downloader
a=$p.recoveryvalidation
run_watch() { guard shell am instrument -w -r "$@" "$w.test/androidx.test.runner.AndroidJUnitRunner"; }
run_app() { guard shell am instrument -w -r "$@" "$a.test/$p.RecoveryValidationRunner"; }
guard install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
guard install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
run_watch -e class "$w.ConnectionScreenTest#manualLoginSelectionSaveRestartExpiredSessionAndSwitch"
guard install -r -t "$D/app-debug.apk"
guard install -r -t "$D/app-debug-androidTest.apk"
guard shell pm list instrumentation
run_watch -e p81 true -e class "$w.ConnectionScreenTest#twoProcessesPairOverLoopback" >"$D/receive" &
pairjob=$!
sleep 2
run_app -e p81 true -e class "$p.cloud.PairingDeviceTest#sendOverLoopback"
wait "$pairjob"
```

- manual 1/1。模拟登录、多库选择、保存、重开、会话过期和切换。receive 与 send 各 1/1。设备端 `ss` 预查提示 netlink 权限不足，实际测试桥成功独占绑定 127.0.0.1:48581。桥传合成像素，两进程以临时 TLS 完成一次发送、接收核对、独立校验、加密保存与回执，未导出码。
- PairingTest 检验超时、过期、错 pin/IP/票据、重复及并发扫码、取消、掉线、回执丢失和失败保存。ConnectionScreenTest 的取消配对换库、目标缺失及 KeystoreConnectionTest 验旧连接保留。PairingScreenTest.offlineRefreshManualAndBack 在无网络时仍可手动配置。实际光学识别、热点和厂商授权弹窗未测。
- full 使用增补前 .test，`-e p82Screens true -e p22Screens true -e p33Screens true -e notClass "$w.PlaylistSyncTest,$w.ConnectionScreenTest#twoProcessesPairOverLoopback"`，143/143，536.252 秒。随后更新东看看测试包，未变更主包。使用增补后源码重跑 full 时须再排除 `$w.CachePlaybackTest#playlistOutageKeepsMediaAndReplaysEdit`，此方法要随下节服务运行。新加入的三档和改遍数会进入常规组，本轮另跑如下。增补后可用以下命令复跑常规组 147 项。

```sh
run_watch -e p82Screens true -e p22Screens true -e p33Screens true -e notClass "$w.PlaylistSyncTest,$w.ConnectionScreenTest#twoProcessesPairOverLoopback,$w.CachePlaybackTest#playlistOutageKeepsMediaAndReplaysEdit"
```

```sh
guard install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
for pass in 1 2; do
  run_watch -e class "$w.CachePlaybackTest#offlineGrid3000,$w.CachePlaybackTest#offlineGrid5000,$w.CachePlaybackTest#offlineGrid10000,$w.WatchDatabaseTest#measureFullImportReopenAndPages,$w.HomeWindowTest#offlineWindowsAtThreeScales,$w.VideoQueryTest#offlineCombinedWindowsMatchEveryIdAndRankAtThreeScales"
done
for phase in write read; do
  run_watch -e p33Restart "$phase" -e class "$w.PlaybackTest#randomResumeAcrossProcesses"
done
# compat 前后核对授权，本机原值为拒绝
guard shell pm grant "$a" android.permission.POST_NOTIFICATIONS
trap 'guard shell pm revoke "$a" android.permission.POST_NOTIFICATIONS' EXIT
run_app -e class "$p.cloud.PairingScreenTest,$p.cloud.CloudConnectionTest,$p.cloud.CloudPanelTest,$p.data.DatabaseBackupTest,$p.activity.VideoPlayerInteractionTest"
guard shell pm revoke "$a" android.permission.POST_NOTIFICATIONS
trap - EXIT
# 本轮先执行第 3 节 sync1，再执行 count
run_watch -e class "$w.CachePlaybackTest#countChangesAndNewItemsKeepActiveQueue"
```

scale1、scale2 各 6/6，分别 23.325、23.788 秒。P12 和 P83 从 runner 输出取值，按设备起始时间用 `guard logcat -d -T "$start.000" -v brief -s WatchP4:I P21Window:I P22Query:I` 读取测试标签。见[规模、流量与空间](measurements.md)。write/read 各 1/1，PID 9661→9783，随机 03、011、07，第 2 遍 326 ms 暂停。新进程降低遍数后播完本遍切到 011。count 1/1，27.901 秒，两个改值点各 800 ms，3→28 条期间原队列 02、01、00 不变，回首页才提示新增 25 条，历史每项仅一条。

compat 14/15。隔离下载器配对与备份面板 7/7，CameraPermission 走生命周期模拟。配对表单 320、360、800 dp 的系统浅深模式截图以 cmp 分别比较，三对均相同。DatabaseBackupTest 5/5 使用 UUID 临时数据库，验证 WAL、并发、一万行、损坏保护、文件和授权流两种恢复。原播放器 2/3，失败和附加测试见第 4 节。未在隔离包执行清库型网盘恢复套件。

### 已核对的合成截图

本轮仅复制指定测试输出，使用 `guard exec-out run-as "$w" cat "cache/$file.png"`。Compose ForcedSize 模拟尺寸，像素会缩放。手机底部操作位于键盘或手势条上方，车机横屏保留左栏，窄屏大字滚动至末项仍可操作同步。未记录配对界面或个人内容。

| 窗口 | 证据 |
| --- | --- |
| 手机 360×800 dp | [浅色](screens/p22-phone-light.png)、[深色](screens/p22-phone-dark.png)、[搜索与模拟器键盘](screens/p22-phone-ime.png)、[历史 11→10→11](screens/p33-phone-history.png) |
| 车机 720×1100 dp | [作者计数](screens/p22-car-dark.png)、[设置](screens/p82-settings-720-dark.png) |
| 车机 1024×600 dp | [筛选横屏](screens/p22-landscape.png)、[设置](screens/p82-settings-1024-light.png) |
| 车机预览 320×640 dp，1.6 倍字 | [末行及固定操作](screens/p82-last-320-dark.png) |

## 3. 临时列表服务和恢复

```sh
(cd server/blitzwatch-server && python3 -B -m unittest -v && PYTHONPATH=. python3 -B ../../blitzwatch/docs/verification/p7.1/replay.py -v)
mkdir -p build
test ! -e build/p72-endpoint
python3 -B -c 'import runpy,signal; signal.signal(signal.SIGINT,signal.default_int_handler); runpy.run_path("blitzwatch/src/test/playlist_loopback.py")' >"$D/service1" 2>&1 &
pid=$!
# 等待本轮端点生成，端点仅含临时端口和公有证书，不打印
for i in {1..100}; do test -s build/p72-endpoint && break; sleep .1; done
read -r port cert <build/p72-endpoint
guard reverse --no-rebind tcp:$port tcp:$port
trap 'guard reverse --remove tcp:$port; kill -INT "$pid"; wait "$pid" || true' EXIT
run_watch -e p72Port "$port" -e p72Cert "$cert" -e class "$w.PlaylistSyncTest,$w.CachePlaybackTest#playlistOutageKeepsMediaAndReplaysEdit"
guard reverse --remove tcp:$port
kill -INT "$pid"
wait "$pid" || true
trap - EXIT
mv build/p72-endpoint "$D/endpoint1"
```

服务 24/24，6.747 秒；独立回放 3/3，0.432 秒。sync1 在本轮 59343 端口 14/14，29.415 秒。HTTP 成功 access 144、snapshot 31、changes 167、operations 102。预设拒绝 access 403 一次、故障 503 一次、操作 409 四次及 410 一次。另调用时钟 advance 33 次、改绑 1、原空间 2、备份后恢复 1、早期快照保存与回退各 1、关闭和开启业务各 1。

| 路径 | 先决状态与注入 | 结果 |
| --- | --- | --- |
| bothOrdersConverge、offlineChainPageRollbackAndLargeList | 独立 Room、身份、两种重连顺序、离线七步编辑、页内异常和一万成员 | 交叉编辑 A/C/001、CBAD、BADC，冲突改名/删除碰编辑/冲突排序各保留唯一副本；页内中断不推进，完整页后断点 +4 再续拉 |
| failureReplayRecoveryAndIsolation、restoreNameCorrectionReplaysSameListAndKeepsTail | 服务已提交但掉回执，关库重开，撤权、只读、重名恢复 | 冻结正文相同，列表无重复。旧空间不可读，读者零新增写，恢复编辑权核对保留后加一写。改名恢复沿用原表 ID，后续编辑保留 |
| playlistOutageKeepsMediaAndReplaysEdit | 合成库已建立，列表路由停服返回 503。另由 Device.stopped 注入 I/O 中断 | 待办 1，首页点 01 取址一次并出帧，00 独立下载可校验。恢复后待办 0，观看点不变；另一端仅收到 01 成员，无文件、历史或进度。此处保留测试控制通道，未模拟生产进程宕机。full 与 count 运行时主机列表服务实际未运行 |
| earlierBackupKeepsPendingAndLocalState | 备份后另一端改名并拉取，再在本机新建 04 待办，从较早快照恢复新 SQLite | 换代后游标退 1，两侧名称回到备份值。原待办操作 ID 与成员仍在，标为 REVIEW。独立历史、观看点及同作者同标签已看仍分别为 00 与 02，两个独立 DataStore 次数仍是 2 与 5 |
| test_backup、test_cli_protect_backup、test_missing_source | head 2 后备份，改名并注入 replace 失败、缺挂载、源库缺失或为空 | 旧 latest 字节不变，业务名已更新，失败标记可见，重试后标记清除。每日留 30 份，缺源不覆盖 |
| test_restore、test_expiry、concurrentEditFrozenAndPurged、automaticSourcesAfterMissedCycle | 服务确认前离线两天，另测 40 天；恢复、旧快照回退及边界前 1 ms | 从首次确认起满 30 天，重发不延期。换代快照内容不变，旧游标 409。到期清除、恢复 410，旧端不复活；错过删除恢复后关闭旧自动来源，其他列表及手动排除保留 |

核对 [backup.snapshot](../../../server/blitzwatch-server/backup.py) 和 [服务测试](../../../server/blitzwatch-server/test_server.py)。备份 data 为 format、siteHash、scope、exportedAt、head、playlists、purged、receipts，外层带摘要。同步表仅表 ID、名称、手动位置、版本、删除时间及代次、可选冲突来源和成员的 videoId、ordinal、relation。回执含请求哈希与结果。test_backup 排除身份、授权、地址、历史、自动离线、位置和设置，test_restore 额外拒绝注入私有字段或无效关系、回执、来源。未部署、未连接真实网盘。


## 4. 异常记录与交接结论

**本机回归有失败，不签发 Beta 1 通过结论。** [矩阵](acceptance.md) 37 项本机通过，A03、A07、A14、A36、A37、A39 部分覆盖。各项缺口和下一步见对应行。下载器兼容是清单中的独立专项，失败未混入 A 编号。

[逐方法结果](methods.md) 以完整类名和方法名为键，逐段读取 runner 的 class、test 与 STATUS_CODE。1 是开始，0 成功，−2 失败，−3/−4 跳过。200 次具名完成，191 次成功、9 次失败、0 跳过。无名称的 17 条状态输出单列（full 4、两轮规模各 6、read 1）。重复 21 次不累计。源码 21 个东看看测试类、162 个 @Test 方法与实际完成集合双向差集均空，162/162，较 P8.2 多 6 项。隔离下载器选取 7 类 17 项，15 通过、2 失败。合计唯一 **177/179**。P8.1 的配对两进程及 7 个下载器入口用例仍全部通过。JVM、网页、服务及主机脚本另计。

### 下载器最小复现

以下均在指定飞行模式设备、隔离包、合成样片及临时标签下执行。对照 `git diff a9f1996..HEAD -- app core/designsystem` 无差异，普通下载器 APK 摘要也与 P8.1 一致。P8.1 没有覆盖下列新增抽测，不推断问题首次出现的版本。

1. **原播放器暂停重建后恢复超时。** [VideoPlayerInteractionTest 第 95 行](../../../app/src/androidTest/java/com/blitz/downloader/activity/VideoPlayerInteractionTest.kt#L95)。合成 3 秒无声片，等标题隐藏，双击暂停，切后台回前台，重建 Activity。已准备、仍暂停且控件可见的断言通过。随即单击画面，10 秒内未观察到 isPlaying。compat 首次、单独 player1–3、整类 playerall 共 5/5 同点失败。整类另两项正常。影响快速恢复路径，尚不能区分点击时序与播放器内部状态。未扩大超时。
2. **系统深色打开标签管理崩溃。** `cmd uimode night yes` 后运行 TagFrequencySettingsTest。theme-yes 和 night2 两轮均在 [TagManageActivity.onCreate 第 62 行](../../../app/src/main/java/com/blitz/downloader/activity/TagManageActivity.kt#L62) 抛 IllegalStateException，进程退出。窗口已有 ActionBar 又调用 setSupportActionBar。[夜间主题](../../../app/src/main/res/values-night/themes.xml) 继承 DarkActionBar，[日间主题](../../../app/src/main/res/values/themes.xml) 继承 NoActionBar。影响该 XML 页面入口，配对表单浅色截图不能代替这项检查。
3. **同一标签用例的日间对照也未通过。** theme-no、day2 两轮均可启动、取消和保存，随后在[第 59 行第三次打开](../../../app/src/androidTest/java/com/blitz/downloader/activity/TagFrequencySettingsTest.kt#L59)匹配到两个 btnEditTagDescription，Espresso 抛 AmbiguousViewMatcherException。其余继承断言未执行。属于测试定位失败，不能认定业务数据重复。与深色崩溃为同一方法的不同失败原因。

```sh
player="$p.activity.VideoPlayerInteractionTest"
for j in 1 2 3; do
  run_app -e class "$player#rapidTapsPause_andPauseSurvivesBackgroundAndRecreation"
done
run_app -e class "$player"
# 首轮 no、yes，复测 yes、no。本轮确认原值 no，退出恢复。
trap 'guard shell cmd uimode night no' EXIT
for theme in no yes yes no; do
  guard shell cmd uimode night "$theme"
  sleep 1
  run_app -e class "$p.activity.TagFrequencySettingsTest"
done
guard shell cmd uimode night no
trap - EXIT
```

### 清理与边界

本轮 reverse 使用 --no-rebind，仅撤销本轮 59343，专用设备 reverse 列表无该映射。SIGINT 结束测试服务并等待退出，临时 SQLite 随测试清理。设备日夜原值与终值均 no。隔离包 POST_NOTIFICATIONS 原未授予、临时授权后已撤销，CAMERA 始终未授予。再次检查名称、启动与飞行模式后 `guard emu kill`，进程退出 0，`lsof -nP -iTCP:5586 -iTCP:5587 -iTCP:59343 -sTCP:LISTEN` 无监听。未卸载应用或清数据。

[真机、双设备、真实网盘和停车实车表](field-checks.md) 20 行全部未测。模拟注入只证明应用层行为。保留下载器 32 条既有 Lint 错误及以上失败，交主会话决定后续。限定检查为 `OPENSPEC_TELEMETRY=0 DO_NOT_TRACK=1 openspec validate blitzwatch-integration-acceptance --strict`、本变更文档链接及矩阵原文核对、Git 工作区及暂存区差异检查。不合并、不归档、不修改生产实现或全局进度。
