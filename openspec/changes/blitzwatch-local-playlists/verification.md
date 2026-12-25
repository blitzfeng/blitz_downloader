# P5 本机播放列表验证

基线 `6f81dec694f68a193202cf0c26a71f4ed6b0c613`，独立分支 `bw/p5-local-playlists`。仅 Debug。所有样本来自合成索引、回环 HTTPS PlaybackSite 和测试短片。专用 WatchP5 模拟器为 Android 14 / API 34，720 × 1600 px、320 dpi，飞行模式，网络状态由用例注入。

## 数据与操作格式

- Room 通过 1 → 2 → 3 → 4 自动迁移。VideoQueryTest 从各版导出的 JSON 创建旧库、填入视频和对应版本可用的观看数据，升级并重开两次，验证 v3 的第 2 遍、8000 ms、历史与队列。旧记录的来源扩展为空，无待提交操作。
- `localId` 由已验证的站点、账号和库映射。列表以 UUID 定位。编辑检查会话、当前库版本和列表编辑版本。创建序号 `created`、本机实际播放顺序 `played`、手动位置 `manual` 和编辑版本 `revision` 各自独立。最近目标只认显式标志，软删除清标志并递增 `epoch`，迟到的旧队列仍可更新首页，不能重新指定快加目标。
- `sync_operations.format=1`。按本库的 `sequence` 升序读取，允许不连续，同一操作重试保持 UUID `operationId`。这是本机待提交顺序。基础服务版本 `baseVersion` 初始为 NULL，未取得服务授权空间、增量位置、确认时间或保留期限。播放及缓存行为不进入此表。
- `create` 携带名称、手动位置及初始成员，`rename`、`restore` 携带名称，`order` 携带列表位置，`delete` 按列表 ID 软删除。恢复保留原 ID 和顺序，自动离线关闭。删除未确认，无本机计时或过期任务。
- 成员参数在 `sync_arguments` 按操作 ID 分行，作品 ID 保持字符串。每条参数含关系来源操作 ID 和结果位置（从 0 起），位置为 NULL 表示移除该关系。一次操作的所有位置同时生效，未列出的关系保留。`append` 追加去重后的新关系，`edit` 保存调整和移除，`clean` 仅清理复核后仍失效的原关系，`undo` 插回尚未被独立编辑覆盖的成员。新关系由新增操作 UUID 与作品 ID 共同标识。更改目标和撤销生成相应编辑，所有涉及的列表、成员、操作和参数在同一事务提交。
- PlaylistTest 对 10,000 条完整结果校验未加载页、末页锚点与排序，重开后逐条重放参数，验证重复添加、旧版本拒绝、跨账号、模拟操作写入失败、完整索引失败、恢复引用、撤销和重名恢复。ViewingTest 验证已有大队列、切库与清理保护。

## 正式入口与选片证据

- PlaybackTest 使用 WatchNavigation、正式播放器和合成 HTTPS 视频。p5LayoutsAndFilteredCreation 从作者筛选建表，核对完整次序、取消和保存移除后撤销。p5ResumeAndFilteredSources 在两表分别播放同一作品，甲第 2 遍 700 ms、乙第 1 遍 350 ms，逐个验证甲表作者、标签、搜索的临时队列与最近目标。改为 1 遍后完成甲的第 2 遍才切片。队列跳回 B，移除 B/C 并改为 D/A 后从 D 第 1 遍开始，清空后留页，首页仍然恢复 D/A。
- p5QuickChangeAfterCutAndRecycle 验证播放甲、浏览乙、首页双击再切片改存乙，乙原有关系保留。切回后撤销仍绑定原作品。长按取消、更多操作多选、重复提示、删除最近目标后选表、新建并加入及重名恢复均通过正式界面。快加反馈位于播放资料和进度条上方。
- CachePlaybackTest.p5RemovedWithCacheCopyAndOnlineExhaustion 通过完整索引提交移除，断网时跳过只有缓存的失效作品，使用 P4 注入的有效副本及未失效的完整缓存。核对副本实际出帧后首页、整表观看点均为 02。在线循环整队失效时显示无可播视频，未向站点请求媒体。确认清理只移除当前表关系，其他列表与缓存保留。

## 回归结果

- `:blitzwatch:testDebugUnitTest` 共 76 项通过。`:blitzwatch:lintDebug` 为 0 错误和 1 条既有 OldTargetApi 警告，保留 targetSdk 36。Debug 应用和测试 APK 均构建成功。
- 分组运行下列 23 项设备用例（按方法去重）。p5ManageAndOrder 通过正式入口切换最近播放、最近创建、手动排序，验证改名、批量添加、播放全部和 5 秒提示到时消失。另测断网允许、登录过期和旧会话拒绝，未配置时列表入口禁用。单击、进度手势、方控、自动切片及 P4 候选回归沿用已有测试。
- 首轮复测发现首页恢复遍次不应固定断言第 1 遍，已按保存点断言。快加提示改用主线程实时时钟后，跨片操作与超时消失复测通过。弹层继承宿主字体缩放后重新截图，核对手机、竖横屏车机、强制车机窄屏和大字管理页。短窗口可滚动，底部操作独立固定。

## 复测

在仓库根目录使用 PowerShell。以下定向命令仅适用于已授权的 WatchP5，测试前保持飞行模式，不连接真实网盘。

```powershell
.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug
openspec.cmd validate blitzwatch-local-playlists --strict
git diff --check
git diff --cached --check

function Invoke-WatchP5 {
    if ((adb -s emulator-5588 emu avd name | Select-Object -First 1) -ne 'WatchP5') { throw 'Unexpected AVD' }
    adb -s emulator-5588 @args
}
Invoke-WatchP5 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
Invoke-WatchP5 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
$package = 'com.blitzfeng.blitzwatch'
$cases = @(
    'VideoQueryTest', 'PlaylistTest', 'ViewingTest',
    'PlaybackTest#p5LayoutsAndFilteredCreation', 'PlaybackTest#p5ManageAndOrder',
    'PlaybackTest#p5ResumeAndFilteredSources', 'PlaybackTest#p5QuickChangeAfterCutAndRecycle',
    'CachePlaybackTest#p5RemovedWithCacheCopyAndOnlineExhaustion',
    'PlaybackTest#tapDelayHideAndSheet', 'PlaybackTest#previewCommitCancelAndLock',
    'PlaybackTest#rawMediaButtonsAndDisabledOrBackgroundSessions',
    'PlaybackTest#naturalShortClipsShareOneInactivityTimer', 'CachePlaybackTest#offlineCandidatesAndRecovery',
    'WatchShellTest#realPreferencesSurviveRecreationAndBothBackActions'
)
$classes = ($cases | ForEach-Object { "$package.$_" }) -join ','
Invoke-WatchP5 shell am instrument -w -e p5Screens true -e class $classes "$package.test/androidx.test.runner.AndroidJUnitRunner"
Invoke-WatchP5 shell run-as $package ls cache | Select-String '^p5-'
```

截图按需传 `-e p5Screens true`，存于应用私有 `cache/p5-*.png`，不进入 Git。PowerShell 7.4 及以上可在核对 AVD 后执行 `adb -s emulator-5588 exec-out run-as com.blitzfeng.blitzwatch cat cache/p5-change.png > blitzwatch/build/p5-change.png` 查看。手机 360 × 800、车机 720 × 1100、横屏 1024 × 600、窄屏 320 × 640 dp 和 1.6 倍字体为 Compose 测试覆盖，弹窗使用模拟器独立窗口。

## 范围

未接入 P6 正式离线任务、P7 授权和多端同步。服务确认后 30 天、重试响应和跨端冲突留给 P7。未使用实体手机、实车、真实媒体或真实热点。未运行 Release、聚合打包或全量设备套件。
