# 东看看 P0.1 验证记录

基准提交 `3ba39202581802338cd546a890c072472e0465be`，独立工作树分支 `bw/p0-1-foundation`。Windows、JBR 17.0.14、Gradle 8.14.4、Android SDK 36。设备采集由主会话在隔离模拟器执行，本工作树不操作已连接的实体设备。

## 下载器改造前参照

改动前执行 `.\gradlew.bat :app:assembleDebug` 成功，8 分 10 秒，40 个任务执行。基准 APK 在本工作树保留为 `build/downloader-before.apk`（忽略目录）。以下为静态参照，设备证据单列。

- 白天 XML 外层为 `Theme.MaterialComponents.DayNight.NoActionBar`，深色系统沿用原有 `values-night` 的 `DarkActionBar`，额外显示标题。设置内容固定浅色，`color_surface=#F7F9FE`，主次文字 `#333333 / #666666`。主会话已采集基准截图，回归时按同一系统外观对比。
- Compose 的 `BlitzTheme` 固定浅色，主色 `#667EEA`。通用设置行整行点击，水平 16 dp、垂直 14 dp，标题 `bodyLarge`，说明 13 sp，上间距 2 dp。
- `ComposeDialogFragment` 及 `BlitzComposeDialog` 的窗口遮罩均为 0.6。通用容器使用 `surfaceContainerHigh=#F1F3FC`、28 dp 圆角、6 dp 色调高度，宽 280–560 dp、左右外边距 24 dp。

## 构建与边界

- 基准 APK 的 SHA-256 为 `0CE030A3ED7261E0061643138CE7707181ADC0582D51BD7E50465BC15C096B46`。改造前后 XML 与弹窗容器源码无差异，下载器原包仅转发主题和设置行。
- `.\gradlew.bat projects :core:designsystem:assembleDebug :blitzwatch:compileDebugKotlin` 对应任务通过。公共库使用 Android Library、Kotlin Compose 和既有 BOM，minSdk 24，JVM 11。
- 分别执行 `.\gradlew.bat :app:dependencies --configuration debugRuntimeClasspath`、`.\gradlew.bat :blitzwatch:dependencies --configuration debugRuntimeClasspath`、`.\gradlew.bat :core:designsystem:dependencies --configuration debugRuntimeClasspath`。三份结果仅前两者各有一项工程依赖 `project :core:designsystem`，公共库没有工程依赖。未引入 Media3、WebDAV 或 OpenList 业务，未将测试 Activity 带入应用运行时。
- `:core:designsystem:testDebugUnitTest` 的下载器关键色值测试通过。`:core:designsystem:assembleDebugAndroidTest` 已生成 `core/designsystem/build/outputs/apk/androidTest/debug/designsystem-debug-androidTest.apk`，instrumentation 目标为独立测试包 `com.blitzfeng.core.designsystem.test`。

## 东看看

- 合并清单 `blitzwatch/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml` 的应用 ID 为 `com.blitzfeng.blitzwatch`，唯一 Activity 为导出的 `MainActivity`，唯一启动过滤器为 `MAIN / LAUNCHER`。调试清单移除额外预览 Activity。AndroidX 初始化 Provider 未导出，ProfileInstallReceiver 受 `android.permission.DUMP` 保护。仅声明自身动态接收器的签名权限，无网络、媒体或存储权限。
- `:blitzwatch:testDebugUnitTest` 共 7 项通过。窗口策略 3 项覆盖短边 599 / 600 dp、旋转、手动覆盖、恢复自动、固定外观与跟随系统。配色 1 项核对 [日夜基准](../../../../blitzwatch/docs/ui.md#home)，可在 `HomeScreen.kt` 预览 `PhoneDay` 和 `CarNight`。
- 偏好 3 项覆盖首次读取、两项分别持久化、关闭并重开真实临时文件、缺失与未知值单项回退、写入失败保留两项及重试。首次测试遇到 Windows 的 `File.renameTo` 不能覆盖旧文件，JVM 测试改用 DataStore 的 `OkioStorage` 与同一 Preferences 序列化器，原断言保留。Android 通过应用级 `preferencesDataStore` 写入。
- 首页只显示未配置提示。车机左栏依次为全部、播放列表、已离线、作者、标签、搜索、设置。手机底栏依次为全部、作者、标签、播放列表、已离线，搜索与排序在短视频标题行，齿轮在右上。预留项禁用，设置和“布局与外观”共用单一目的地。

## 联合验证

```powershell
.\gradlew.bat :app:assembleDebug :blitzwatch:assembleDebug :core:designsystem:testDebugUnitTest :blitzwatch:testDebugUnitTest :core:designsystem:assembleDebugAndroidTest :blitzwatch:assembleDebugAndroidTest :app:compileDebugKotlin --max-workers=4
```

联合构建通过，首次完整通过耗时 1 分 43 秒，共 163 项任务。下载器 21 个显式颜色角色与基准逐行一致。公共库 1 项、东看看 7 项 JVM 测试通过，无跳过。报告在各模块 `build/reports/tests/testDebugUnitTest/index.html`。

补充备份和设备迁移排除规则后，再用上面的命令追加 `:blitzwatch:lintDebug :core:designsystem:lintDebug`，195 项任务通过。公共库 Lint 无问题，东看看 0 错误，1 条 `OldTargetApi` 提示，沿用基线 targetSdk 36。以下为最终调试包的 SHA-256，供主会话核对。

| 文件 | SHA-256 |
| --- | --- |
| `app/build/outputs/apk/debug/app-debug.apk` | `A98348FD984706F68107772A29BE8B4647679D144A8C7D9CFD94CF1DAD5E6FD2` |
| `blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk` | `7D65A42BD6EDE167F59189C20CC5A427CF857BE03924FB247133DA4717099749` |
| `core/designsystem/build/outputs/apk/androidTest/debug/designsystem-debug-androidTest.apk` | `E2B35D9A99C803E30A5D2DE59B9872D03AA65A95572ADB66637BC7C8E56DDED3` |
| `blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk` | `4666DAA119315A0A4FDE6E2E9C3EFB1089BD6BC9BBECF9FF3F6F473B8BE139A6` |

## 设备复测范围

主会话统一采集截图和运行设备用例。专用模拟器为 `emulator-5572`，不可对未指定目标的设备执行安装或连接测试。

主会话的 `core/designsystem/build/outputs/androidTest-results/connected/debug/` 报告显示，Android 14 的 `WatchP01` 模拟器上 `SettingsRowTest` 两项均通过，无跳过。已验证标题和说明、可用及禁用语义、单次回调、禁用触摸、最小 48 dp 触控范围。

同一模拟器首轮 `WatchShellTest` 的 320 × 640 dp、1.6 倍字体、横竖窗口切换及恢复自动用例通过。另一项在进入设置时实测手机齿轮语义宽度为 40 dp。修复提交 `5085cec` 为齿轮和返回按钮显式指定 48 × 48 dp，并对返回按钮追加同等断言。修正后联合构建、JVM 测试、两组测试 APK 和 Lint 通过。

复查主会话生成的 `blitzwatch/build/outputs/androidTest-results/connected/debug/` 报告（2026-12-24 09:46:35 UTC）。`WatchShellTest` 两项全部通过，耗时 12.967 秒，无失败或跳过。

- `realPreferencesSurviveRecreationAndBothBackActions` 使用实际 Activity 进入设置，选择手机与深色，重建后核对选中项，页面返回，双击齿轮，切换车机与浅色，系统返回并核对首页，再切回跟随系统、自动布局。覆盖返回和设置按钮尺寸、搜索位置及禁用状态。
- `rotationAndLargeTextKeepSettingsReachableInNarrowCarPreview` 在测试内容内模拟 320 × 640 和 640 × 320 dp 窗口、1.6 倍字体及系统明暗，验证车机设置可达、选择保留、滚动和切回自动。该用例不代表实车物理旋转或实际系统栏截图检查。

安装上表对应调试包后，由主会话使用以下命令分别运行两组测试。先单独启动东看看验证离线入口，安装下载器后复核共存。下载器原包不作为 instrumentation 的目标。

```powershell
adb -s emulator-5572 shell am instrument -w com.blitzfeng.core.designsystem.test/androidx.test.runner.AndroidJUnitRunner
adb -s emulator-5572 shell am instrument -w com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

| 场景 | 本包检查 | 后续实测 |
| --- | --- | --- |
| A01 | 360 × 800 dp 手机、720 × 1100 dp 车机竖屏、1024 × 600 dp 横屏的日夜首页和设置。320 × 640 dp 放大字体、强制车机后切回自动，确认可滚动、可返回 | 当前没有输入框，键盘交互待输入页面。物理旋转、车机密度与方控转 P0.3 |
| A24 | 三种布局切换及重启，仅持久化界面偏好 | 未接入配额、播放次数或控件隐藏 |
| A34 | 三种外观及横屏导航。1024 × 600 dp **可用窗口**为车机。若 **整屏** 1024 × 600 dp，扣栏后短边不足 600 dp 会自动使用手机，横屏车机稿需手动切换 | 排序、播放和常亮留待后续 |

P0.2 可继续单独注册 `:core:cloud-contract`。本包未触及 v1、Room、网盘协议或发布恢复流程，未引入播放器。

## 实施交接

- 本分支交付根构建配置、`core/designsystem`、下载器主题和设置行兼容入口、东看看独立外壳和测试、`docs/ui-design.md`、模块 README 与界面说明、本变更任务和证据。未改主会话维护的 `progress.md`。
- `openspec validate blitzwatch-foundation --strict`、`git diff --check` 和 `git diff --cached --check` 通过。只提交本包路径，本地 SDK 配置与构建产物不入库。
- 主会话已复跑联合构建、Lint 和两组仪器测试，并完成视觉回归、断网冷启动、双应用隔离及双端截图。详见[独立验收报告](../../../../blitzwatch/docs/verification/p0.1/README.md)。实体手机与实车尚未测试。
