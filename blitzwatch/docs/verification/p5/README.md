# 东看看 P5 · 本机自建播放列表验收

[实施进度](../../progress.md) · [列表交互](../../ui.md) · [数据模型](../../data-model.md) · [本次规范](../../../../openspec/changes/archive/2026-12-25-blitzwatch-local-playlists/specs/blitzwatch-local-playlists/spec.md) · [实施与复测记录](../../../../openspec/changes/archive/2026-12-25-blitzwatch-local-playlists/verification.md) · [换电脑接续](../../computer-handoff.md)

2026-12-25。P4 在 `fa1a592` 归档。独立会话在 `70aa/BlitzDownloader` 从 `6f81dec` 建立本地分支 `bw/p5-local-playlists`。主会话审查 `59eacaf` 后快进集成至本地 `master`。P5 工程验收通过，已归档。

## 关键场景

| 范围 | 主会话复核内容 |
| --- | --- |
| 本机作用域与升级 | `VideoQueryTest` 从 Room v1、v2、v3 升至 v4 并重开。原 v3 的队列、历史、第 2 遍 8,000 ms 观看点仍有效。旧 schema 不变，授权库隔离。 |
| 编辑可靠性 | `PlaylistTest` 覆盖万条 ID、去重、重放、事务故障回滚、登录失效、切换库及旧会话。操作按本机顺序存储，基础服务版本尚未取得。变动参数按作品分行，观看、缓存不写待同步操作。 |
| 创建和管理 | 从首页筛选作者“远山”，创建“周末出发”，保留作品 `011、07、03` 和原顺序。验证三种列表展示顺序与成员顺序独立、批量添加、排序移除、取消、保存与撤销。 |
| 快加与更改 | 先播甲只浏览乙，再双击首页视频，默认加入甲。切片后更改指向原作品，乙已有归属不丢失。撤销后重新添加的关系不受旧操作影响。长按取消、更多操作多选、播放中新建及 5 秒超时均通过验证。 |
| 列表内续播 | 甲乙同一作品分别定位到第 2 遍 700 ms、第 1 遍 350 ms。甲内按作者、标签和搜索过滤时保留整表进度。把次数降至 1 后播完当前第 2 遍。B、C 移出并排序为 D、A 后从 D 第 1 遍起播，无候选留页。首页仍以原快照恢复。 |
| 历史与回收站 | 默认清历史保留各表观看点，同时清续播才移除。整表删除需确认，最近目标已删除时双击进入选表。回收站允许重名改名恢复，不删除文件，不启动倒计时。 |
| 失效与缓存 | 已确认失效项在只有缓存时跳过。合成有效副本实际播放后可写首页与整表观看点。在线循环整队失效时停止提示，无重复取流。清理只影响当前表的失效引用。 |

## 审查与复测

- 独立实施阶段修正了恢复遍次断言、跨片提示超时、弹窗大字和播放中新建时的缩略图。退出原片后提示仍绑定原作品，超时无法继续操作。
- 针对移除作品的有效本机副本，观看记录只接受真实播放且与原资料的摘要及大小匹配的副本。仅缓存不能走这一通道。
- 本变更 6 条需求、18 个场景，20/20 项任务。P5 与 17 份现行规范均通过严格校验。主工作区 Debug 主包、设备测试包构建通过。东看看 76 项 JVM、网盘契约 16 项、设计系统 1 项通过。lintDebug 0 错误，1 条既有 OldTargetApi 警告。
- 完整模拟器套件 100/100 通过，耗时 993.832 秒。15 张截图的设备时间均晚于本轮测试开始。前台按键与控制器回归通过，系统全局路由仍为 `noTarget=true previous 2->2`，需实车验证。
- 本地交付 `build/blitzwatch-p5/BlitzWatch-P5-debug.apk`，22,534,897 字节。SHA-256 为 `E9FE1991DA0E02E9DBD2698D58A5FB29CEF25FD1AE0151BF6D5B30C0BC32E5AE`，Debug 签名证书与下载器和 P4 一致。未打 Release，APK 不入库。

## 复测命令

设备为 WatchP5，Android 14 / API 34、720 × 1600 px、320 dpi。保持飞行模式，通过合成索引、回环 HTTPS 及注入的网络条件验证。独立实施阶段分组和主分支完整套件分别记录，测试数不累加。

```powershell
.\gradlew.bat :blitzwatch:testDebugUnitTest :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest --offline --max-workers=3 --console=plain --continue
if ((adb -s emulator-5588 emu avd name | Select-Object -First 1) -ne 'WatchP5') { throw '请核对设备' }
if ((adb -s emulator-5588 shell settings get global airplane_mode_on) -ne '1') { throw '请核对飞行模式' }
adb -s emulator-5588 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5588 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
adb -s emulator-5588 shell am instrument -w -e p5Screens true com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

## 车机与手机

以下为同一模拟器的 Compose 测试窗口，弹层使用系统窗口。所有封面、作品和列表均由测试生成。

![车机竖屏列表侧栏](p5-720-dark.png)

![手机播放中快捷加入](p5-quick.png)

| 场景 | 截图 |
| --- | --- |
| 车机竖屏 720 × 1100 dp | [浅色](p5-720-light.png) · [深色](p5-720-dark.png) |
| 车机横屏 1024 × 600 dp | [浅色](p5-1024-light.png) · [深色](p5-1024-dark.png) |
| 手机 360 × 800 dp | [浅色](p5-360-light.png) · [深色](p5-360-dark.png) |
| 窄屏 320 × 640 dp | [浅色](p5-320-light.png) · [深色](p5-320-dark.png) · [强制车机](p5-narrow-car.png) · [大字管理](p5-large-manage.png) |
| 操作 | [创建](p5-create.png) · [排序与移除](p5-edit.png) · [更改目标](p5-change.png) · [回收站](p5-trash.png) |

## 验收边界

覆盖 A06、A07、A16、A17、A30、A35–A38 的本机部分。未连接用户网盘、真实手机或比亚迪车机。独立离线下载、校验和自动离线属于 P6。P7 接入服务后才有跨端同步、冲突处理和服务确认起 30 天的回收站保留期。当前待同步编辑仅在本机，换电脑交接包也不包含手机或车机的应用数据。
