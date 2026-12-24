# P0.3 · 车机播放检测交接

## 构建与样片

独立工作树 `37b3`，分支 `bw/p0-3-vehicle-playback`，基线 `d84c70e0ee0a1571d426a77b377a941ab92f83c4`。本机仅配置 SDK 路径。

- `./gradlew.bat :blitzwatch:dependencyInsight --configuration debugRuntimeClasspath --dependency androidx.media3 :blitzwatch:mergeDebugAssets` 通过。初次离线解析缺少当前仓库的依赖元数据，联网解析后 ExoPlayer、Session 与传递的 Media3 组件均为 1.8.0。
- 只在 Debug 通过 `preparePlaybackSample` 从 [video-tap.mp4](../../../../app/src/androidTest/assets/video-tap.mp4) 生成单文件 assets。三个媒体 ID 复用同一段 3 秒无声 H.264 合成素材，各自单片循环。未依赖下载器应用、个人媒体或网盘。

## 主机验证

```powershell
.\gradlew.bat :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug :blitzwatch:assembleDebug :blitzwatch:assembleRelease :core:designsystem:testDebugUnitTest --offline --max-workers=2
```

- 东看看 JVM 18 项与公共设计系统 JVM 1 项通过。覆盖老版偏好、重新打开文件、显式开启与关闭、车载模式与 600 dp 边界、忽略请求时去重、媒体按下周期、首尾环绕和暂停意图。
- Debug、Release 及仪器测试 APK 打包通过。lintDebug 为 0 错误、1 条已有的 OldTargetApi 提示，本阶段沿用目标 API 36。
- 用 SDK 36.0.0 的 `aapt dump permissions`、`aapt dump xmltree <apk> AndroidManifest.xml` 核对清单。两个包的唯一 Activity 均为 MainActivity，无播放服务或媒体键接收器。保留 AndroidX 初始化组件、受 DUMP 权限保护的 ProfileInstallReceiver 及应用签名级动态接收器权限。Debug 额外合并 Media3 的 ACCESS_NETWORK_STATE。两个包均无 INTERNET、媒体读取、录音或车辆权限。
- 检查 ZIP 条目与所有 classes*.dex 字符串。仅 Debug 有 ExoPlayer、MediaSession、ProbeViewModel、ProbeScreenKt、`key-check` 和样片名。Debug 唯一样片 14,584 字节，SHA-256 与源文件一致，为 `CF48D7EA290E92150F14966437087352CFA5785E8557F22C8BB612A631235199`。未签名 Release 的 assets 仅含 dexopt 基线配置，正式源码集只注册普通设置页。

## 定向模拟器验证

只使用 WatchP03（Android 14、API 34、飞行模式、未安装下载器）。以下为本次 Windows 环境的等价定向命令，每次操作前核验 AVD 名称。未运行会枚举设备的 Gradle connected 任务。

```powershell
adb -s emulator-5574 emu avd name
adb -s emulator-5574 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5574 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
adb -s emulator-5574 shell am instrument -w com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

### 设备窗口与旋转（A01 部分）

| 实测条件 | 结果 |
| --- | --- |
| 手机 720 × 1600 px，320 dpi，浅色 | 可用 360 × 752 dp。普通首页未配置，设置可滚动，长按「设置」进入。视频黑底等比，控制区与记录分开，清空后显示暂无记录 |
| 车机竖向 720 × 1100 px，160 dpi，深色 | 可用 720 × 1044 dp。切换密度、尺寸和日夜模式后保留样片 1，进度仍为手动暂停的 274 ms |
| 横向整屏 1024 × 600 px，160 dpi | 可用 1024 × 544 dp。关闭竖屏请求，检测页左侧视频和控件、右侧滚动记录，暂停位置仍为 274 ms。可用短边小于 600 dp，按原规则自动选手机。手选车机后首页左栏、返回与两列设置可达 |
| 锁定横屏，`wm set-ignore-orientation-request true` 后启用启动竖屏 | 系统给出带左右黑边的竖向应用窗口，可用 426 × 544 dp。页面显示「请求竖屏 · 实际竖屏」，样片与检测按钮完整。设置可滚动关闭，随后回到完整横屏。未观察到系统直接给出全宽横屏同时保留竖屏请求的组合 |
| Compose 测试强制车机、1.6 倍字号 | 320 × 640 dp 和 640 × 320 dp 切换，布局、外观和开关可操作。独立开关整行一个语义操作，禁用时不响应 |

### 播放和路由（A15 部分）

长按 Debug 设置页顶部「设置」进入「按键检测」。三个位置对应 `sample-1` 至 `sample-3`，单条自动循环，手动切换环绕。下列键值命令均带前缀 `adb -s emulator-5574 shell`。

| 路径 | 实际结果 |
| --- | --- |
| 前台窗口注入 `input keyevent 87` | 窗口按下、会话按键、下一条命令、队列 1 → 2、窗口松开。只切一次并继续播放 |
| 手动暂停后 `input keyevent --longpress 88` | 窗口及会话均观察到重复 1，只有一条上一条命令，2 → 1 后仍暂停，0 / 3000 ms |
| 平台控制器定向发送按键 | 按下、三次重复和松开仅切一次。间隔 1 ms 的两个独立按下周期继续切两次。断言平台控制器报告播放、暂停和实际条目 |
| Media3 控制器直接发送命令 | 覆盖上一条、下一条、上一项、下一项。播至 1650–2350 ms 时直接切回上一项，开始位置小于 1000 ms。暂停时起点为 0。无窗口或原始按键记录，不授予替换列表、设置媒体或指定任意位置的命令 |
| 系统全局 `cmd media_session dispatch next` 和 `previous` | **未送达**。播放中发送 next，暂停时发送 previous，窗口、会话和队列均无对应变化。`dumpsys media_session` 在两种状态均显示 `Media button session is null`，东看看会话为 `active=true`，分别为 PLAYING、条目 0 和 PAUSED、条目 1。退出后应用会话消失。无音轨可能影响系统选路，未验证因果。未添加音轨、后台服务或强制抢占 |

定向仪器测试共 12 项，覆盖上述实际会话、首帧回调和进度、样片缺失与重试、播放常亮、暂停及错误解除常亮、页面返回、配置重建、前后台、焦点竞争、开关关闭、空队列、无关按键和退出。首轮发现清空队列后会话释放晚一个消息循环，已改为在队列变化时撤销。人工检查发现平台播放状态未同步，改由 Media3 转发状态并加入控制器断言。复测 12 项通过。诊断只保留最近 40 条，清空及退出后记录消失。错误只显示状态和数字错误码。

页面截图保留在本工作树的 `blitzwatch/build/`，未纳入版本控制。手机和按键查看 `phone-next.png`、`key-paused.png`，竖向和横向查看 `car.png`、`land-key.png`、`full-home.png`，系统黑边查看 `narrow-probe.png`。

### 交付范围和限制

- 仅东看看设置、方向策略、Debug 样片检测、相关测试与版本目录，另按主会话授权在公共 SettingsRow 文件共享开关行布局并更新 UI 规范。原设置行调用保持不变。未修改下载器、其他变更、正式媒体库和服务端。下载器整包回归由主会话另验。
- 未连接实体手机、实车或真实网盘。DiLink 物理转屏、方向盘转发、原车音源竞争、导航播报、通话和休眠未验证。按[实车验证表](../../../../blitzwatch/docs/steering-wheel.md)停车复测。未验证 API 24–25 的旧焦点接口、系统回收进程、分屏、输入法弹出或正式队列规则。本包不将 A01、A15 标记为整体验收通过。
- 设备还原值为 720 × 1600、320 dpi、旋转自由、user_rotation 0、忽略方向请求关闭、夜间模式关闭、飞行模式开启。模拟器留给主会话。
- `openspec validate blitzwatch-vehicle-playback-probe --strict` 与 `git diff --check` 通过。交接分支仅提交本变更，集成与归档由主会话负责。
