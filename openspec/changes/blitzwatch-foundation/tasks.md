# Tasks

## 1. 构建与依赖

- [ ] 1.1 记录下载器改动前的构建结果和设置、弹窗视觉参照。运行 `.\gradlew.bat :app:assembleDebug`，记录系统外观、设备或无法采集的原因。
- [ ] 1.2 注册 `:core:designsystem` Android Library，为两个应用配置单向依赖，启用东看看 Compose，补齐版本目录。运行 `.\gradlew.bat projects :core:designsystem:assembleDebug :blitzwatch:compileDebugKotlin`，核对模块和插件解析。
- [ ] 1.3 检查两个应用和公共库的 `dependencies --configuration debugRuntimeClasspath` 输出，确认应用互不依赖、公共库不反向依赖应用，未带入播放和网盘业务。

## 2. 公共设计系统

- [ ] 2.1 抽取共享 `BlitzTheme`、颜色角色、字阶、圆角和间距，保留下载器原入口与浅色表。为关键色值补测试，执行 `.\gradlew.bat :core:designsystem:testDebugUnitTest :app:compileDebugKotlin`。
- [ ] 2.2 抽取通用设置行并保留下载器调用兼容。用 Compose 测试验证标题、说明、可用和禁用状态、点击仅触发一次及触控尺寸。
- [ ] 2.3 对照改动前记录，在浅色和深色系统检查下载器 XML 页面、设置行、通用弹窗与遮罩，保留截图或记录无法验证项，确认下载器仍使用浅色。
- [ ] 2.4 同步 `docs/ui-design.md` 的应用配色范围和公共组件用法。核对文档覆盖原入口、固定浅色、东看看日夜角色和组件复用路径。

## 3. 本机偏好与窗口策略

- [ ] 3.1 在东看看接入本机偏好状态流，保存外观和布局。补测试覆盖首次读取、未知单项回退、写入失败与重新读取，确认未污染另一项。
- [ ] 3.2 实现窗口计算和明暗选择，分别测试短边 599 / 600 dp、横竖屏、强制优先、恢复自动和跟随系统。运行 `.\gradlew.bat :blitzwatch:testDebugUnitTest`。
- [ ] 3.3 按设计稿映射东看看主题，处理系统栏对比度。提供两种外观的预览或截图，核对背景、浮层、主次文字、选中态和品牌色。

## 4. 独立入口与双端导航

- [ ] 4.1 配置“东看看”桌面入口和单 Activity，接入导航、未配置空态与基础设置。检查合并清单中包名、唯一启动入口、导出范围及权限，断网冷启动可用。
- [ ] 4.2 实现车机左栏和手机底栏，按规范核对入口次序、手机搜索位置、禁用语义与空态，确保没有样例视频、假同步提示或虚假续播。
- [ ] 4.3 实现设置切换和返回。补 Compose 用例覆盖两端进入、重复点击、手动预览、主题切换、旋转、系统返回和页面返回，确认当前路由与已选值正确。
- [ ] 4.4 检查系统栏避让、窄屏滚动、大字体、触控范围和无障碍名称。用 320 × 640 dp 强制车机，确认始终能切回自动。
- [ ] 4.5 更新模块说明和界面文档，明确实际可用的入口、窗口判定与仍未接入的功能。按说明从首页切换模式并返回。

## 5. 跨模块验收

- [ ] 5.1 执行 `.\gradlew.bat :app:assembleDebug :blitzwatch:assembleDebug :core:designsystem:testDebugUnitTest :blitzwatch:testDebugUnitTest`，记录结果与两个 APK 位置。
- [ ] 5.2 在可用设备运行 `.\gradlew.bat :core:designsystem:connectedDebugAndroidTest :blitzwatch:connectedDebugAndroidTest`，同机安装两应用，核对重启偏好、系统日夜与下载器隔离。若无设备，保留未验证状态和复测命令。
- [ ] 5.3 以 360 × 800、720 × 1100、1024 × 600 dp 对照双端深浅色基准，提交对应截图与 A01、A24、A34 部分覆盖记录。物理旋转和方控转入 P0.3 实车清单。
- [ ] 5.4 运行 `openspec validate blitzwatch-foundation --strict` 和 `git diff --check`，交接任务、变更路径、验证证据、未测项和对 P0.2 的影响。
