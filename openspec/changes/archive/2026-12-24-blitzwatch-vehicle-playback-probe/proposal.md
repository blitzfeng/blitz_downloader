# Proposal

## Why

东看看将用于 2020 款汉 EV 的 DiLink 3.0。正式接入网盘前，需要确认两个直接影响使用的行为，即系统如何响应启动竖屏请求，以及媒体会话能否让每次上一条、下一条操作恰好切换一个视频。

## What Changes

- 增加车机启动竖屏、方向盘切换的本机开关。按实际窗口回退，保持手机预览与真实设备策略独立。
- 在测试版设置页提供隐藏入口，使用本地无音轨测试样片和 Media3 ExoPlayer 验证首帧、连续切片、暂停、前后台与配置变化。样片与检测界面只打入 Debug 包。
- 由 Media3 MediaSession 接收标准媒体按键和控制器命令，屏幕与会话共用切片规则。临时面板记录方向、焦点、输入来源、命令和队列变化，支持清空。
- 分开记录 JVM、模拟器、手机与实车结果，把真实方控路由、车机物理旋转与音源竞争列入停车验证清单。

## Capabilities

### New Capabilities

- `blitzwatch-vehicle-playback` — 车机启动方向策略、前台媒体切换及离线诊断。包含手机与横屏的回退行为。

### Modified Capabilities

无。延续现有应用外壳的导航、自动布局阈值、外观和空库行为，保持两应用独立。

## Impact

仅涉及 `:blitzwatch`、必要的版本目录与构建设置、测试及文档。复用仓库授权的合成测试视频，不依赖安装下载器，不读取个人媒体。无新网盘、数据库、后台服务或车辆私有接口。P3.1、P3.2 仍负责正式播放器与业务队列。参见[分期](../../../../blitzwatch/docs/implementation-plan.md)、[方控方案](../../../../blitzwatch/docs/steering-wheel.md)和[验收清单](../../../../blitzwatch/docs/decisions.md)。
