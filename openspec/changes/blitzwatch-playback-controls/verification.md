# P3.2 播放交互与媒体控制验证

独立树 `869e/BlitzDownloader`，分支 `bw/p3-2-playback-controls`，基线 `87aaebb0492f7d7f7fd01d6701de544198a775b1`。仅构建东看看 Debug，沿用现有签名。测试使用专用 WatchP32 模拟器（Android 14、API 34、720 × 1600 px、320 dpi、飞行模式）与 P3.1 的 HTTPS 回环站点。样片来自 Debug 合成素材，约 3 秒，无音轨。未访问真实网盘、用户媒体或实体设备。

## 复测

在仓库根目录使用 PowerShell，先确认设备名为 WatchP32。仅定向该设备。

```powershell
.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug --offline --max-workers=2 --console=plain
adb -s emulator-5586 emu avd name
adb -s emulator-5586 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5586 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
adb -s emulator-5586 shell am instrument -w -e p32Screens true -e class com.blitzfeng.blitzwatch.PlaybackTest,com.blitzfeng.blitzwatch.ProbePlaybackTest com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
adb -s emulator-5586 shell run-as com.blitzfeng.blitzwatch ls cache
openspec.cmd validate blitzwatch-playback-controls --strict
git diff --cached --check
```

## 场景和证据

- A14、A34 的播放部分。视频按解码宽高及像素比例适配，填充将适配后画面按视频宽高比与画布宽高比的较大比值进行等比放大，只有视频层缩放。用 JVM 检查超宽、竖版和相同比例，设备上对比切换前后播放器对象、遍次、暂停位置与取址次数。
- A21。超过系统触摸阈值按累计位移较大分量锁定方向，纵向松手至少 48 dp 才切片。横向一屏对应片长和 120 秒中的较小值，进度条按绝对比例计算，目标夹在 0 和片尾前 1 ms 之间。用 JVM 检查长片、短片、斜滑和未知时长。设备上监听 ExoPlayer 的实际定位事件，核对拖动预览、取消、多指、点击、无障碍定位和暂停切片。旧输入按前台周期、播放器和遍次作废。
- A15。前台按键走 Activity 绑定的标准媒体会话，同次按键由设备、键码和按下时间识别。控制器仅取得附近匿名项和前后项命令。设备测试分别检查窗口注入、平台控制器的按键、无原始键的 Media3 控制器和系统全局媒体分发。
- A24 的播放部分。自动隐藏本机默认开启，旧值缺失或异常时回退开启。验证关闭后重开、弹层、双击、长按、暂停和短片连播。
- 音频。JVM 验证焦点拒绝、手动暂停、临时与永久失焦、降音、恢复开关和请求过期。设备使用可控回调检查真实播放器的状态与音量，另用 P0.3 回归系统焦点竞争。

## 运行记录

- Debug 应用与测试 APK 构建成功。东看看 JVM 共 65 项，全部通过。首次组合执行时，P3.1 的 `cancellingBlockedBodyDoesNotWaitForReadTimeout` 在 MockWebServer 清理时抛出 `Gave up waiting for queue to shut down`。夹具响应等待由 5 秒调为 3 秒，仍晚于原有的 2 秒取消断言，未改生产读流及超时。调整后整组复测通过。
- 首轮 lint 指出平台令牌需要 Media3 不稳定 API 声明，已在使用处显式标注，修正 Modifier 工厂和命令分支。复测 `lintDebug` 成功，只余既有 `OldTargetApi`。
- 设备首轮 21/24。两个隐藏计时用例超时，返回按钮语义边界为 40 dp。改用系统单调时钟累计实际播放，自动换片和自然换遍都保留计时，按钮按 48 dp 设置。三条各一遍的用例在第三条实际出帧后核对仍隐藏，避免把切片期间的缓冲误判为停止。复测还发现单击等待双击判定时可能遇到同片重播，已按播放器、播放意图和交互状态保留完成的单击，拖动仍按遍次隔离。
- 前台 `input keyevent 88` 切到队首，`input keyevent --longpress 87` 切一条，`input keyevent 87` 到队尾。平台按键重复投递只切一次，间隔 4 ms 的两次独立短按能切两条。Media3 控制器直接调用 previous、next 和两种 media item 命令通过，过半直接切到上一条，暂停切片后仍停在 0 ms。禁用、切后台及失焦后的旧控制器不能切片。模拟器系统全局目标为空，`cmd media_session dispatch previous` 未观察到送达，零基序号保持 2。实车路由另验。

最终同一轮 `PlaybackTest` 17 项（P3.1 原有 8 项和 P3.2 新增 9 项）、`ProbePlaybackTest` 7 项全部通过。仪器报告 `Time: 290.459`、`OK (24 tests)`，全局分发记录 `P3.2 global noTarget=true previous 2->2`。OpenSpec 严格校验及暂存区差异检查通过。

## 截图

开启 `-e p32Screens true` 后在应用 `cache/p32-*.png` 生成，独立树的 `blitzwatch/build/p32/` 已保留 13 张脱敏 PNG 供审查，未加入版本库。窗口尺寸由 Compose 测试覆盖，设备物理尺寸未改动。

| 文件（均以 p32- 开头） | 核对项 |
| --- | --- |
| `360-dark.png`、`360-light.png` | 360 × 800 dp 手机，主操作居中，避开系统栏 |
| `720-dark.png`、`720-light.png` | 720 × 1100 dp 车机竖屏，资料与控制靠左下 |
| `1024-dark.png`、`1024-light.png` | 1024 × 600 dp 车机横屏，底部可操作 |
| `320-dark.png`、`320-light.png` | 320 × 640 dp 强制车机、1.6 倍字体，次数、返回和滑条可达 |
| `phone-dark.png`、`phone-fill.png`、`preview.png` | 手机播放、填充裁切和中央定位预览 |
| `settings-light.png`、`settings-car-dark.png` | 手机浅色与车机深色，关闭自动隐藏 |

## 限制

实车标准按键送达、其他音源竞争、物理旋转、休眠、耳机拔出、导航实际降音及通话恢复须在停车环境另测。真实手机、不同编码素材与长视频实播未测。P3.3 队列持久化、顺序、历史、详情和续播，P4 缓存及 P5 列表操作均不在本次范围。
