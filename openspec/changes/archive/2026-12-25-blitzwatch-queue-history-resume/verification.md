# P3.3 播放队列、历史与续播验证

独立树基线 `13ae6d575f1479138b20f8f6e0e8c860a16aacd4`，分支 `bw/p3-3-queue-history-resume`。仅使用东看看 Debug、合成库、测试绘制的几何封面、无声样片与 HTTPS 回环服务。设备为 `WatchP33`，Android 14 / API 34，720 × 1600，320 dpi，飞行模式。未连接真实网盘、用户媒体、手机或实车。下载器、签名、取址协议与 `refresh=false` 保持原样。

## 构建与回归

```powershell
.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug --offline --console=plain
adb -s emulator-5588 emu avd name
adb -s emulator-5588 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5588 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
$runner = "com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner"
$classes = "com.blitzfeng.blitzwatch.PlaybackTest,com.blitzfeng.blitzwatch.ViewingTest,com.blitzfeng.blitzwatch.VideoQueryTest,com.blitzfeng.blitzwatch.VideoHomeTest"
adb -s emulator-5588 shell am instrument -w -e p33Screens true -e class $classes $runner
& "$env:APPDATA\npm\openspec.cmd" validate blitzwatch-queue-history-resume --strict
git diff --check
git diff --cached --check
```

先确认目标模拟器名称。仪器测试以最终的 `OK` 和计数为准。Debug JVM 共 70 项，含四种开关组合、每条三遍、多轮不重复、切换保留前缀、单片无限、降低遍数、独立偏好、本地夏令时切换与自然日分组。lintDebug 仅有原有的 OldTargetApi 警告。

四个受影响设备测试类首次合跑 44 项，43 项通过。唯一失败是队列滚动测试向下甩动关闭弹层，后续检查找不到列表。调整滚动步骤，另补暂停预览返回场景，去掉首页跨导航保存的旧标记，重新构建并安装 Debug。下列 4 项复测全部通过，涵盖失败用例和新增场景。合计覆盖 45 个不同设备用例，未在最后一版重新全跑 45 项。

```powershell
$again = "com.blitzfeng.blitzwatch.PlaybackTest#queueDetailsBothLayoutsAndHistoryClearing,com.blitzfeng.blitzwatch.PlaybackTest#pausedPreviewHighlightsOnlyThisReturn,com.blitzfeng.blitzwatch.PlaybackTest#watchedQueriesAfterRealFrame,com.blitzfeng.blitzwatch.PlaybackTest#filteredNaturalPlaybackControlsAndReturn"
adb -s emulator-5588 shell am instrument -w -e p33Screens true -e class $again $runner
```

核实从暂停预览退出后先定位预览作品，再经设置返回只显示真实观看点。勾选清除续播后返回，旧作品仍在结果中，底栏和“刚刚播放”标记同时消失。

## 两个进程重跑

只对以下单个用例传入 `p33Restart`。先运行写入阶段，确认通过后再强停并运行读取阶段。两次运行之间不要清数据、重装或占用回环临时端口。

```powershell
$case = "com.blitzfeng.blitzwatch.PlaybackTest#randomResumeAcrossProcesses"
$runner = "com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner"
adb -s emulator-5588 shell am instrument -w -e p33Restart write -e class $case $runner
adb -s emulator-5588 shell am force-stop com.blitzfeng.blitzwatch
adb -s emulator-5588 shell am instrument -w -e p33Restart read -e class $case $runner
```

写入阶段在临时数据库 `p33-restart.db` 建合成库，按作者筛选后随机点入，真实出帧到第 2 遍，手动暂停并返回。测试缓存中的对照文件只保存回环端口、预期 ID 顺序、位置和进程号。读取阶段重建同端口的合成站点，不重新导入视频库，使用新进程中的 Room、播放会话、导航与 Media3。读取到相同轮序、作品、遍数和毫秒位置，保持暂停，历史仍只有一条。将次数从 3 降到 1 后，手动播放完本遍才切换，返回首页和切换主题不会再次自动启动。读完清理该测试数据库与对照文件。

第一次并行构建期间读阶段等待暂停首帧超时。增加仅含状态的断言诊断后重跑通过，写入 PID 6611，读取 PID 6761，轮序 `03,011,07`，第 2 遍 556 ms。随机顺序和采样位置每次可能不同。此证据覆盖进程重启与应用内冷启动决策，测试注入合成授权、网络可用性和偏好。真实凭据、车机上电、物理休眠和系统全局按键分发不在证据范围内。

最终 Debug 包再次运行上述两个阶段，写入和读取各通过 1 项。PID 9666 → 9787，轮序 `03,011,07`，第 2 遍 343 ms 暂停。OpenSpec 严格校验和 Git 差异检查通过。

## 关键证据与边界

- `VideoQueryTest` 从历史 schema 创建带资料的 v1、v2 数据库，分别升级到 v3 并再次重开。v2 已看记录保留，v1 初始未看。旧版本 schema 不变。
- `ViewingTest` 将 10,000 条稳定字符串 ID 的来源顺序和反向轮序写入并重开，第 2 遍 8,000 ms 更新为 9,000 ms。插入拒绝触发器验证位置更新无需重插队列，新快照第二行失败后旧快照完整可读。另一个账号使用相同作品 ID，切库、旧令牌写入、清除后迟到写入与重新授权分别断言。
- 真实观看要求同一前台播放器、同一遍的首帧和实际播放同时成立。正常播放每 5 秒提交，暂停、定位、换遍、切片、失焦、退后台及离开及时提交，串行写入独立于页面。强杀可能丢失未提交的进度，含最后一个周期和排队时间。短片完成后若下一片失败，在旧片尾部预留最多 1 秒以便重新出帧。非循环整队自然结束保存结束状态，显式重新播放从轮首开始。
- `PlaybackTest` 用真实解码验证暂停预览、失败、连续合并、跳播后重看、已看筛选、焦点拒绝、下一条取流失败、被动暂停与手动暂停、内容替换、清历史取消及两种确认。默认只清本库历史，勾选后额外删除本库观看点与快照。均保留已看。缓存和离线显示未接入，自建列表观看点留到 P5。
- 首次失效恢复测试发现提示遮住续播区，已上移。队列最初从当前项开始展示，已改为尽量保留前一项。大字续播栏优先显示完整分子分母。截图只进入应用 `cache/p33-*.png` 和独立工作树 `blitzwatch/build/p33/`，不加入 Git。

## 截图和复测

`PlaybackTest#queueDetailsBothLayoutsAndHistoryClearing` 加 `-e p33Screens true` 可单独重拍。首页用 Compose 强制窗口尺寸与字体缩放，车机 720 × 1100 dp、手机 360 × 800 dp、窄屏 320 × 640 dp 加 1.6 倍字体。带 `-queue` 的截图由系统截取共用弹层，弹层窗口取模拟器实际尺寸，不能作为三台物理设备的截图。检查 `p33-320-light.png` 的“2/12 · 全部短视频”、`p33-360-dark-queue.png` 的上一条及当前高亮、`p33-720-dark.png` 的车机左栏和底部续播。另有 `p33-phone-order.png`、`p33-phone-details.png`、`p33-phone-history.png`、`p33-clear.png`。共 16 张脱敏图片。

前台媒体键和 Media3 控制器由模拟器注入。系统全局分发记录为 `noTarget=true previous 2->2`，沿用 P3.2 已知限制。测试里从末项大幅下甩会经嵌套滚动关闭 M3 弹层，回归保留真实向上滑动、末项可见断言，再通过列表滚动动作回首项并点击跳播。
