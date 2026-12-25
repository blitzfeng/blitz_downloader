# Proposal

## Why

P3.1 已能从筛选结果连播，但驾驶位左下操作、手机单手定位、系统媒体键与音频中断仍缺少一致的控制方式。P3.2 要让用户能随时找回控制栏、精确定位并安全切片，在导航、通话或切后台时避免意外出声。

## What Changes

- 按双端基准补齐控制层、单击和 5 秒自动隐藏设置、完整与填充模式。
- 统一横滑、进度条拖动与上下滑动。预览定位，松手只提交一次，保留暂停和遍数。
- 正式播放接入前台 Media3 MediaSession，按开关处理上一条和下一条，保持单次按键只切一次。
- 统一处理临时降音、短暂和永久失焦、后台、音频输出变化及屏幕常亮。

## Capabilities

### New Capabilities

- `blitzwatch-playback-controls` 新增双端播放交互、标准媒体控制与焦点协调规范。

### Modified Capabilities

无。沿用已有取流、队列和前台限制，保留 Debug 检测的独立行为。

## Impact

涉及 `:blitzwatch` 主源集播放界面、设置、播放器与媒体会话、测试及 UI 规范。按[实施计划](../../../../blitzwatch/docs/implementation-plan.md)覆盖 A14、A15、A21、A24、A34 的播放部分。保持下载器、签名、网盘、Room 和服务端协议不变。仅构建 Debug。
