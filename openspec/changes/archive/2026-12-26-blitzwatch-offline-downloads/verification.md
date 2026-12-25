# P6.1 离线下载与自动离线交接

变更 `blitzwatch-offline-downloads`，独立工作树 `68c0/blitz_downloader`，分支 `bw/p6-1-offline-downloads`，基准 `858b96ceeb1119e391cd6c9e9252c0244eef6572`。交付提交可在该分支执行 `git rev-parse HEAD` 查看。只改东看看及本变更的任务和验证记录。初次提交 088ac86，复核后仅操作主会话核准的 WatchP61。未推送、部署或接触真实网盘、用户媒体。

## 仓库与主机复测

在仓库根目录、JDK 17 和本机已缓存依赖的环境运行。仅 Debug。没有复制本机配置或签名。

```sh
ANDROID_HOME=$HOME/Library/Android/sdk ./gradlew --offline --console=plain --max-workers=3 \
  :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug \
  :core:cloud-contract:test :core:designsystem:testDebugUnitTest :blitzwatch:compileDebugAndroidTestKotlin
python3 blitzwatch/src/test/migration.py
swift -module-cache-path /private/tmp/bw61-swift blitzwatch/src/test/decode.swift
openspec validate blitzwatch-offline-downloads --strict
git diff --check
git diff --cached --check
```

- 构建、五项回归及 Android 测试源码编译通过。东看看 88、云端契约 16、设计系统 1，共 105 项 JVM 测试，失败、错误、跳过均为 0。包括 P3 队列、控制、取流，P4 缓存策略和 P5 共享的队列行为。Lint 0 错误、1 条既有 OldTargetApi。首次 KSP 提示嵌入 Asset 不继承其索引，新增表按库与作品复合主键查询。Android 定向测试另列。
- `migration.py` 在临时 SQLite 数据库用各版 schema 建库，执行 KSP 生成的 AutoMigration SQL。从 v1、v2、v3、v4 分别逐版升至 v5，每步关闭后重开，核对原表字段数据与外键，三张新增表均为空。v4 样本含列表、成员、待同步操作及参数、历史、观看点、轮序和已看。另用生成的 OfflineDao SQL 验证成员、排除和暂停/等待状态。脚本验证 SQL，不覆盖 Android Room 打开时的身份校验。
- `OfflineTest.publishSampleClearCacheAndReopen` 只读仓库的 14,584 字节无声合成样片，禁止网络回调，独立文件校验发布后删除用作缓存的临时文件，重读并比对摘要和全部字节。macOS 上对 `blitzwatch/build/offline-test/published.mp4` 使用 AVFoundation 离线解码出 90 帧。受限沙箱首次无法启动解码器，获准在沙箱外复跑成功。若清理了 build 而测试命中 Gradle 缓存，可单跑 `:blitzwatch:testDebugUnitTest --tests '*OfflineTest.publishSampleClearCacheAndReopen' --rerun-tasks`。Media3 实际出帧另见 A08。
- OpenSpec 指定变更严格校验和 Git 差异检查通过。没有同步正式规范或归档。

## 主机验收证据

以下为合成数据、真实文件、主机 SQLite 和 TLS 回环测试。未把策略测试计作 Android 集成实测。

| 场景 | 已验证 | 设备核对目标（结果见下节） |
| --- | --- | --- |
| A08 | 清除合成缓存后独立副本可解码。取消任务废弃代次，部分文件不进副本集合。断点以记录与实际长度的较小值恢复 | 清 Media3 缓存和封面，取消另一条，再断网出帧，核对四项占用 |
| A09 | 排除写入后重开，反复查询和新增丙表均不回补，解除后恢复。已取消、已替换、失去来源的回调均被拒绝 | 确认移除、取消移除、手动再下载全流程 |
| A10 | 甲乙表去重，移出、删除、恢复关闭、撤销及失效过滤通过。暂停与等待记录均保留 100 字节，联网只有等待项回队。自动与手动意图合并保留原代次 | 两表快加、撤销、断网重开、热点和蜂窝重连，确认开关不增加同步操作 |
| A13 | 车机 30/10 GB，手机 10/5 GB。沿用系统车载模式或最小宽度 ≥600 dp 的默认判断，不读取强制布局。按 1024³ 字节计。12 GB 剩余、10 GB 预留、0.5 GB 已承诺，再准入 1.5 GB，多 1 字节拒绝。29 GB 加 1 GB 达限，旧版多占 1 字节即拒绝。模拟 ENOSPC 不扣减承诺 | 双端强制布局、真实 StatFs 变化和设备写满 |
| A16 | 失效成员不触发自动下载。副本选源检查库、作品、长度和观看点摘要，跳过失效项后不沿用上一条观看点 | 移除后真实出帧、最近播放和整表观看点，纯缓存跳过 |
| A25 | 标签和路径变化不换版。手动等待选择，自动生成新任务。摘要错误保旧，改名后未提交的新文件在重开核对时清理。读者持有旧版 4 字节直至释放。整片可选旧版，片中异版被拒。同库重入、切账号和撤权拦截旧回调 | 在播换版、真正杀进程、切库再授权与迟到网络回调 |
| A27 | 实际 PlaybackQueue 顺序得到 A→B→D→E，D 双来源只出现一次。30 个随机种子按当前轮序过滤，C/F 循环一轮结束 | 正式副本混播和重连不回跳 |
| A28 | OfflineTrafficTest 的手动与自动任务分别用相同 16 字节样本。完整命中 0 次请求、0 字节。稀疏缺口 4–6 和 10–13 共 7 字节，无缓存读取 16 字节。从 5 续传，403 后重取相同范围读取 11 字节。忽略 Range 返回 200 时消费 16 字节并跳过前缀，结果逐字节一致。错误范围和截断被拒。交接首块 262144 字节后只读余下 1024 字节，客户端合计 263168 字节 | 真正 SimpleCache 区间交接，弱网下播放器快切。客户端正文计数不含 TLS 开销或服务端已发但取消后未读字节 |
| A29 | 不可播循环队列有限扫描，保留 P4 用户主动切队入口 | 真实空队提示、无副本禁用，有副本点击后才切换 |
| A33 | 三条自动任务按 8000、3001、3000、7999、8000 ms 得到 2、2、0、0、2 个调度名额。手动任务优先，预取时自动让路。已读文件延迟释放 | 实时缓冲、预取首块与下载竞争、边播边清理和换片释放 |

## WatchP61 定向设备验证

**最终定向运行 20/20 通过，耗时 67.738 秒。** 主会话指定的唯一模拟器 WatchP61，API 34、720×1600、320 dpi，系统飞行模式始终为 1。应用内通过测试注入路由模拟联网与断网，合成 TLS 站点仅监听 127.0.0.1。安装仅限 Debug 及其测试 APK。全量设备套件由主会话负责。

### 场景与证据

| 场景 | WatchP61 结果 |
| --- | --- |
| 迁移 | VideoQueryTest 从 v1、v2、v3、v4 的有数据库分别打开至 v5，每项重开两次，核对旧记录与空离线表 |
| A08 | 长按取消未建任务，再次确认从完整缓存下载，取址 0 次。清空 SimpleCache 后断网，Media3 首帧、播放和最近观看写入通过。8 MiB 限速任务暂停后清缓存，部分文件保留，继续请求起点等于原断点。取消先返回再确认，任务和部分文件清空 |
| A09、A10 | 正式仓库与 Room 重开。两表同一成员只取址一次，断网等待自动恢复，手动暂停维持。移除确认写排除，重开和新表引用不回补，手动重下解除。开关不增加待提交操作。手机新建和管理取消不写，车机新建和管理保存、播放快加与撤销回归 |
| A13 | 同一模拟器切换布局保持 5 GB 预留、10 GB 离线上限。真实读取可用空间并分别展示四项用量，封面清理后缓存与两份副本保留。30/10 GB 和并发承诺见主机测试 |
| A16 | 完整索引移除作品后，原列表首项只有缓存被跳过，次项使用真实独立文件出帧。最近记录与整表观看点均为 01，摘要等于实际旧片，历史仅记 01 |
| A25 | 旧片 16,000 字节、新片 17,000 字节。取址长度不符时更新失败仍可播放旧片。导入同版缓存重试成功，暂停的解码器保留旧文件与版本，退出释放后回收，重播使用新版。等长覆盖为零后拒绝损坏文件并撤下记录 |
| A27 | 顺序 05→04→02→01，跳过缺失 03、部分缓存 00，01 双来源只出现一次。重连未回跳。随机一轮按真实轮序验证可播子序列，断网零取址 |
| A28 | 片中断网由合成网络错误触发，同版副本从原位置接续。无同版副本时跳到下一条仅有的独立文件。限速快切复用前缀。正式仓库手动与自动各补 100–299 字节，另两项完整命中，回环发送及客户端正文均为 400 字节，发布总量 70,000 字节 |
| A29 | 整队不可用时停下并提示，主动点击后才组成离线队列。额外用可阻塞的 LocalCopies 检查重试取消、首个有效文件后停止探测和点播复验。仅剩等长损坏副本时正式仓库拒绝并禁用按钮 |
| A33 | 注入低缓冲调度信号时三项排队无请求，解除后补齐。预取限速切片不重读已落盘范围。3/8 秒水位与最多两条并发的精确断言见 JVM 测试 |

复核修正包括限制同一作品才继承片中版本、空队立即提示并按 ID 轻量列举、按需验证到首个可用文件、每 128 KiB 可取消摘要读取。移除和取消下载的确认文字使用错误色，封面两角复用 CoverBadgeScrim。首轮失败的混播用例把联网后的下一条预取计入离线取址，现使用无限遍数隔离预取，另用限速用例覆盖快切。新建取消后直接回列表，修正了测试重复点击。截图检查发现测试字段与播放器 car 同名，已改名并重新验证真实车机布局。

### 复测命令

先运行上方构建，确认主会话仍授权该专用模拟器。以下脚本在仓库根目录用 Bash 或 zsh 执行。每次操作单独检查名称与飞行模式，任一不符即退出。

```sh
set -e
export PATH="$HOME/Library/Android/sdk/platform-tools:$PATH"
watch_device() {
    test "$(adb -s emulator-5586 emu avd name | head -1 | tr -d '\r')" = WatchP61 || exit 92
    test "$(adb -s emulator-5586 shell settings get global airplane_mode_on | tr -d '\r')" = 1 || exit 92
    adb -s emulator-5586 "$@"
}
watch_device install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
watch_device install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
cases=""
for item in \
    CachePlaybackTest#shuffledMixedRound \
    CachePlaybackTest#sparseDownloadsAndBufferPressure \
    CachePlaybackTest#throttledHandoffAndCancellation \
    CachePlaybackTest#storageBothLayouts \
    CachePlaybackTest#offlineLayoutsAndCarEditor \
    CachePlaybackTest#lazyOfflineProbeAndCancel \
    CachePlaybackTest#realCopyAfterClearAndOfflinePlayback \
    CachePlaybackTest#interruptedThenIndependentNext \
    CachePlaybackTest#sameVersionCopyResumesAtGap \
    CachePlaybackTest#removedCopyAndPlaylistPoint \
    CachePlaybackTest#oldReaderFailedUpdateThenSwapAndCorruption \
    CachePlaybackTest#pauseClearContinueCancel \
    CachePlaybackTest#realMixedQueueAndExplicitFallback \
    PlaybackTest#automaticDraftCancelSaveAndPending \
    PlaybackTest#p5QuickChangeAfterCutAndRecycle \
    OfflineRepositoryTest \
    VideoQueryTest#migratePopulatedV1AndReopenWithoutLosingCatalog \
    VideoQueryTest#migratePopulatedV2AndKeepWatched \
    VideoQueryTest#migratePopulatedV3AndKeepRound \
    VideoQueryTest#migratePopulatedV4AndKeepPending
do
    cases="${cases}${cases:+,}com.blitzfeng.blitzwatch.$item"
done
watch_device shell am instrument -w -e p4Screens true -e class "$cases" \
  com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
mkdir -p build/p61-screens
for name in home-{360,720,1024,320}-{dark,light} large-copy remove player car-auto car-create car-space phone-space paused update fallback
do
    watch_device exec-out run-as com.blitzfeng.blitzwatch cat "cache/p4-$name.png" > "build/p61-screens/$name.png"
done
```

独立工作树 `build/p61-screens/` 留存 18 张合成截图，不提交。首页 360×800 手机、720×1100 车机、1024×600 车机横屏、320×640 强制车机 1.4 倍字，均覆盖日夜两色。检查左上离线与右上在播标记、单条弹层、确认颜色、键盘、车机列表开关、空间分项、播放器和空队提示。尺寸为 Compose ForcedSize 逻辑 dp，截图会随模拟器容器缩放，弹层使用独立系统窗口。窄屏和横屏需滚动查看超出首屏的卡片及侧栏。未做物理旋转、真实手机、实车、真实热点或蜂窝、强杀进程、真实磁盘写满及满额 30 GB 性能测试。

## P6.2 接口与风险

- `WatchViewModel.offline` 提供 `OfflineRepository.state`。消费前用 `access.valid` 核对授权快照。按作品读取 files、tasks、updates、excluded，按库显示 completeBytes、partialBytes、pendingBytes。空间核准使用所有库的实际离线文件总量，界面不枚举未授权库。完整管理页、批量操作和配额设置留 P6.2。
- `command(access, video, command, token)` 支持 DOWNLOAD、PAUSE、CONTINUE、CANCEL、REMOVE。移除传副本代次，任务操作传任务代次。取消自动任务抑制当前来源，所有来源消失后可重新纳入。移除完整文件写持续排除，只有确认手动下载解除。已校验文件存放在 noBackupFilesDir 独立目录，读者释放后回收。
- 生命周期绑定 ViewModel，无常驻后台承诺。启动核对文件可读性与长度，发布和播放前校验 SHA-256。同长度的外部损坏可能到下一次取用才发现。大型库满额、批量读摘要和高频换片时的耗时尚未实测。空间模拟覆盖预算和写入异常，没有填满真实设备。
