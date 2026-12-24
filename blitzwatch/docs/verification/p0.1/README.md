# 东看看 P0.1 验收报告

[进度](../../progress.md) · [设计基准](../../ui.md#home) · [产品验收场景](../../decisions.md) · [构建与测试明细](../../../../openspec/changes/archive/2026-12-24-blitzwatch-foundation/verification.md)

**本阶段通过。** 从 `3ba3920` 开始，实施提交 `0d8deac`、触控修复 `5085cec`、交接记录 `8ff442a`。主会话复核了应用、共享库和下载器的变更，在隔离 Android 14 模拟器 WatchP01 上完成以下验收。所有图片为实际 APK 截图。车机布局由模拟器呈现，未连接 DiLink 或实体手机进行测试。

| 维度 | 结果 | 证据 |
| --- | --- | --- |
| 完整性 | 19 / 19 项，7 条需求 | 实施会话留给主会话的 2.3、4.1、5.2、5.3 由下方截图、合并清单和设备结果补齐 |
| 正确性 | 8 项 JVM、4 项设备测试通过，无跳过 | 15 个规范场景由自动化、手工操作和静态复核共同覆盖。设备测试涵盖真实设置存储、重建、重复点击、两种返回、触控尺寸、禁用状态与横竖窗口 |
| 一致性 | 通过 | 两个应用分别依赖 `:core:designsystem`。下载器原有主题入口与设置行兼容，四组画面采样区域改造前后一致 |

## 1. 双端外观

| 窗口与模式 | 浅色 | 深色 |
| --- | --- | --- |
| 手机竖屏，360 × 800 dp | ![手机浅色](images/phone-light.png) | ![手机深色](images/phone-dark.png) |
| 车机竖屏，720 × 1100 dp | ![车机浅色](images/car-light.png) | ![车机深色](images/car-dark.png) |
| 车机横屏，整屏 1024 × 600 dp，手动选车机 | ![横屏浅色](images/horizontal-light.png) | ![横屏深色](images/horizontal-dark.png) |

**A01、A24、A34 的本阶段范围。** 核对车机左栏、手机底栏、搜索与设置的位置，未配置状态没有虚构视频或同步成功提示。点设置和“布局与外观”共用路由，导航与设置用例分别检查左上返回和系统返回。实际首页没有输入框，输入法、筛选、播放常亮与播放次数在相应业务阶段验证。

| 手机设置 | 宽屏设置 |
| --- | --- |
| ![手机设置](images/phone-settings-dark.png) | ![车机设置](images/car-settings.png) |

## 2. 窗口边界和偏好

- 模拟器密度 320 dpi。横屏宽 2048 px，系统栏合计占用 112 px。整屏高度分别为 1310 和 1312 px 时，可用短边分别为 [599 dp](images/599.png) 和 [600 dp](images/600.png)。前者为底栏，后者为左栏。直接使用整屏 1024 × 600 dp 时，自动判断为手机，可在设置手动选车机。实际车机尺寸和阈值留待 P0.3 校准。
- 在 320 × 640 dp、1.5 倍系统字体下，手动选择车机后结束进程、重新启动。[车机布局仍保留](images/small.png)，左栏内容可滚动，底部设置始终可用。切回自动后[恢复手机布局](images/auto.png)。另有 Compose 测试覆盖 1.6 倍字体和窗口旋转。
- 在浅色系统固定深色后[冷启动仍为深色](images/reopen-dark.png)。在深色系统[固定浅色](images/fixed-light.png)，改回[跟随系统](images/system-dark.png)立即生效。未知值单项回退和写入失败后可重试由 `SettingsRepositoryTest` 覆盖。
- 同一模拟器上分别启动 `com.blitz.downloader` 和 `com.blitzfeng.blitzwatch`，各自进入原有入口。移除本次安装的下载器测试包后，飞行模式为 1，东看看仍能[独立冷启动](images/standalone.png)和进入设置。合并清单只有 `MainActivity` 带桌面启动过滤器，无网络、媒体和存储权限。

## 3. 下载器视觉回归

复测环境为 720 × 1600 px，比较同一系统模式、同一页面位置的截图。设置页取全宽 y 范围 [48, 1552)，排除状态栏与手势栏。弹窗取全宽 [460, 1150)，包含弹窗和外侧遮罩，避开下方临时提示。按相同顺序读取 ARGB 像素，以下为两侧相同的 SHA-256 前 16 位。

| 区域 | 改造前 | 改造后 | 区域摘要 |
| --- | --- | --- | --- |
| 设置页，浅色系统 | [基准](images/before-settings-light-recreated.png) | [复测](images/after-settings-light-recreated.png) | `28A59D66065BAA27` |
| 设置页，深色系统 | [基准](images/before-settings-dark-recreated.png) | [复测](images/after-settings-dark-recreated.png) | `DE78CB66A64B84C1` |
| Compose 弹窗，浅色系统 | [基准](images/before-notice.png) | [复测](images/after-notice.png) | `5D600330C473A2AD` |
| Compose 弹窗，深色系统 | [基准](images/before-notice-dark.png) | [复测](images/after-notice-dark.png) | `11F11743D20AA017` |

下载器原有 `values-night/themes.xml` 在深色系统显示额外的深色标题栏。设置卡片和 Compose 弹窗维持固定浅色。原有 XML 外层行为未变更。

## 4. 复现与限制

在仓库根目录运行下列命令。复测时将序列号换成当前专用测试模拟器的序列号。

```powershell
$env:ANDROID_SERIAL = 'emulator-5572'
.\gradlew.bat :app:assembleDebug :blitzwatch:assembleDebug :core:designsystem:testDebugUnitTest :blitzwatch:testDebugUnitTest :core:designsystem:lintDebug :blitzwatch:lintDebug :core:designsystem:connectedDebugAndroidTest :blitzwatch:connectedDebugAndroidTest
openspec validate blitzwatch-foundation --strict
```

- 首轮手机设置按钮语义宽度 40 dp，修复后设置及返回均通过 48 dp 断言。Windows 文件替换问题改用 JVM 测试专用 Okio 存储验证，Android 使用原生 DataStore。Gradle 的 `--serial` 路径在设备过滤时异常，改用 `ANDROID_SERIAL` 完成两轮复测。
- 新建模拟器首次启动曾出现系统无响应。在并行构建期间，下载器一次权限弹窗切换出现 5 秒输入超时。重新冷启动、两次额外冷启动与日夜切换未复现，原因未确定。后续实机回归保留首次授权路径。东看看测试未观察到同类超时。
- 公共库 Lint 无问题。东看看 0 个错误，1 个 `OldTargetApi` 提示，按设计沿用 targetSdk 36。主工作区快进集成后重新构建东看看并运行两模块单测通过。设备验收使用[交接记录](../../../../openspec/changes/archive/2026-12-24-blitzwatch-foundation/verification.md)所列 `7D65A42B` 开头的 Debug 包。
- P0.1 仅覆盖独立启动、设计系统、导航、设置与本机偏好。网盘、媒体库、播放、物理旋转和方控尚未接入。
