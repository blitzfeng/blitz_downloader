# 东看看 P0.3 车机播放验证与验收

[进度](../../progress.md) · [提案](../../../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/proposal.md) · [规范](../../../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/specs/blitzwatch-vehicle-playback/spec.md) · [设计](../../../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/design.md) · [任务](../../../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/tasks.md) · [独立实施记录](../../../../openspec/changes/archive/2026-12-24-blitzwatch-vehicle-playback-probe/verification.md)

**本地工程验收通过，实车待测。** 以 `d84c70e` 为基线，实施会话 `01a2a7a0-873e-7663-9fad-12d4c1e30e4b` 在工作树 `37b3/BlitzDownloader`、分支 `bw/p0-3-vehicle-playback` 完成 `93b6ba3`。主会话审查 28 个文件后快进集成本地 `master` 并独立复测。P0.3 覆盖 A01、A15 的部分场景。全局媒体键分发未送达，真实 DiLink 方向盘兼容性仍未确认。

## 1. 如何在测试版复测

从首页进入设置，核对底部「启动竖屏」「方向盘切换」，长按页面顶部「设置」标题打开「按键检测」。三项共用同一段 3 秒无声合成视频，顶部序号区分当前项。单片自动重播，手动上下条在首尾环绕。清空记录后分别短按上一条、下一条，检查队列是否只变一次。按返回退出。

方向策略独立于导航布局。未显式选择时，系统车载模式或配置最小宽度至少 600 dp 默认请求竖屏，普通平板也可能符合。手机只改车机预览不会锁屏。可在设置里主动开关方向请求。实际旋转、窗口大小和布局分别观察。

## 2. 主会话实测与截图

专用 Android 14 模拟器 WatchP03，飞行模式，未安装下载器。以下截图来自独立工作树交接的 Debug 包，已核对安装包 SHA-256 以 `3A13226A` 开头。主目录重新构建的包另外跑过完整仪器测试。

| 检查 | 实测 |
| --- | --- |
| [手机前台下一条](images/phone-next.png) | 可用 360 × 752 dp。首帧已显示，进度变化。窗口和会话都看到了 87，实际队列只发生一次 1 → 2 |
| [手机暂停后上一条](images/phone-prev.png) | 按 88 由 2 → 1，停在 0 ms，平台状态 PAUSED。按 Home 后东看看会话消失，回到前台仍为手动暂停 |
| [车机设置](images/car-settings.png) | 两个开关都可直接操作。与原设置行复用相同布局，点击整行只切一次 |
| [车机竖屏](images/car-portrait.png) · [横屏](images/car-land.png) | 在 720 × 1044 dp 和 1024 × 544 dp 间切换，保持第 2 项和暂停位置。横屏视频与记录左右分栏，控件可见 |
| [近方形窗口](images/square-request.png) | 720 × 744 dp，开启方向请求。诊断显示“请求竖屏 · 实际竖屏”，核实标题行不会影响判断 |
| 系统锁定横屏 | 实施会话另测得到左右黑边的竖向应用窗口。真正的全宽横屏用跟随系统模式复测。没有复现请求竖屏同时获得全宽横向窗口的组合 |

### 方控路径

- **前台按键通过。** 定向注入 87、88，按下、松开、长按重复合计切换一次，两次独立短按可以连续切两条。
- **直接控制器通过。** 平台和 Media3 控制器的上一条、下一条不依赖原始键值。已播放过半也直接切上一项。控制器不能通过该入口改写队列。
- **系统全局分发未送达。** 使用 `cmd media_session dispatch next` 后，暂停的第 1 项和位置不变。`dumpsys media_session` 显示东看看会话 active，平台可读到 PLAYING 和 PAUSED，但 `Media button session is null`。[Android 媒体按键说明](https://developer.android.com/media/legacy/media-buttons)提到近期本地音频播放会影响选路。本样片无音轨，仅凭本次结果无法判断原因。保留正常系统路由，不增加常驻服务或抢占逻辑。

## 3. OpenSpec 复核

| 维度 | 结果 |
| --- | --- |
| 完整性 | 4 份规划材料齐全，15 / 15 项任务完成，严格校验通过 |
| 正确性 | 5 条需求、15 个场景逐项核对。方向和偏好由 `OrientationPolicyTest`、`SettingsRepositoryTest` 及窗口复测覆盖，样片和诊断由 `ProbeNavigationTest`、`ProbePlaybackTest` 覆盖，命令与前后台由 `PlaybackRulesTest`、实际会话测试和按键复测覆盖。设备限制见上表 |
| 一致性 | 方向策略和持久化设置在主源码，样片、播放器、诊断及 Media3 仅限 Debug。检测页不接入业务媒体库，正式版不提供检测入口。共享设置行保留原调用方式 |

**审查中已修正**　开关行原先独立定义，已复用公共设置组件。窗口尺寸改用整页可用区域。切片缓冲时重建保留播放意图。清空队列后立即撤销会话，控制器同步播放状态。已复测相关场景，无阻塞本阶段工程验收的遗留缺陷。

**后续验证**　按[停车实测清单](../../steering-wheel.md)在目标车机检查默认媒体键目标、原车音源、物理旋转和真实方控。取得授权含音轨媒体后再测音频路由、导航播报、通话与休眠。实体手机、目标车机、API 24–25、进程回收和网盘视频均未验证。P3.1、P3.2 仍需完成正式的网盘播放、遍数和业务队列。

## 4. 集成复测

Windows、JBR 17。主目录使用以下命令，设备测试前只向已核对序列号的专用模拟器安装 Debug 及测试包。

```powershell
.\gradlew.bat :blitzwatch:testDebugUnitTest :blitzwatch:assembleDebug :blitzwatch:assembleRelease :blitzwatch:assembleDebugAndroidTest :blitzwatch:lintDebug :core:designsystem:assembleDebugAndroidTest :core:designsystem:testDebugUnitTest :core:designsystem:lintDebug :core:cloud-contract:test :app:assembleDebug :app:testDebugUnitTest --console=plain --continue --max-workers=3
adb -s emulator-5574 shell am instrument -w com.blitzfeng.core.designsystem.test/androidx.test.runner.AndroidJUnitRunner
adb -s emulator-5574 shell am instrument -w com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
# 归档前使用 openspec.cmd validate blitzwatch-vehicle-playback-probe --strict
openspec.cmd validate blitzwatch-vehicle-playback --type spec --strict
git diff --check d84c70e 93b6ba3
```

| 检查 | 结果 |
| --- | --- |
| 四模块 JVM | 下载器 420、公共协议 16、东看看 18、公共设计系统 1，合计 455 项通过，零失败、零跳过。东看看保留原 12 项并新增 6 项 |
| Android 14 仪器测试 | 公共设计系统 2、东看看 12，合计 14 项通过 |
| 构建与 Lint | 两应用 Debug、东看看未签名 Release、测试包构建通过。公共设计系统无问题，东看看 0 错误，1 条既有 OldTargetApi 提示。下载器仍有原有 Room 查询列等构建警告 |
| 安装包 | 主目录测试 APK 的 SHA-256 为 `3573AC79844C122E8C3BF2A3D4241CFAE2BA7DDC708D5A21E122E87387E326C2`。Debug 的唯一样片与源文件字节摘要一致。Release 无样片、检测类、ExoPlayer 或 MediaSession。两个包均无联网、录音或媒体读取权限，Debug 因 Media3 合并网络状态读取权限 |
