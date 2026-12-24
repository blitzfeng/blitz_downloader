# Proposal

## Why

东看看已有独立 Android 模块和双端设计稿，尚无桌面启动入口。先让手机和模拟器能运行同一套车机、手机布局，并验证抽取主题后下载器外观不变，后续首页与播放页才有可复用、可回归的基础。

## What Changes

- P0.1 为 `:blitzwatch` 接入 Jetpack Compose、Material 3、单 Activity 和首页到基础设置的导航，保留独立包名，显示中文名“东看看”。
- 在未配置媒体库时展示真实空态。提供车机左侧导航与手机底部导航，支持自动判断和手动切换，适应横竖屏和系统栏。
- 外观默认跟随系统，可选深色、浅色。外观和布局只保存在本机，切换时保留当前位置。
- 新增 `:core:designsystem` 供两应用共用 `BlitzTheme` 与无业务依赖的设置行。保持下载器原有主题调用方式、固定浅色和弹窗外观，补全公共 UI 规范与测试。
- 本次不接入网盘、媒体库、真实视频网格、播放器、物理旋转、媒体键、列表服务或扫码。

## Capabilities

### New Capabilities

- `blitzwatch-app-shell` 描述东看看独立启动、双端导航、外观与布局偏好。
- `shared-compose-design-system` 描述共享主题和通用组件在两应用中的一致性与外观隔离。

### Modified Capabilities

无。既有 `home-shell-navigation` 约束下载器的下载、管理、设置三页，行为保持原样。

## Impact

- 涉及根构建配置与版本目录、`:blitzwatch`、新 Android Library `:core:designsystem`、`:app` 的主题和通用组件适配，以及 [项目 UI 规范](../../../../docs/ui-design.md)。
- 复用工程已选的 Kotlin、Compose 与 Material 3 版本。按需增加导航、偏好持久化及测试依赖。两个应用之间无 Gradle 依赖，无协议、数据迁移或部署变更。
- 验收以[最终首页图](../../../../blitzwatch/docs/ui.md#home)的导航与主题、[场景 A01、A24、A34](../../../../blitzwatch/docs/decisions.md)中对应部分和下载器浅色回归为准。
