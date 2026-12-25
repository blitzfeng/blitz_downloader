# Proposal

## Why

P2.2 已能在本机筛选并取得完整有序 ID，但视频卡片无法点播。已有 Media3 检测页只使用 Debug 样片。P3.1 要让车机和手机从筛选结果直接播放所选网盘视频，按同一全局遍数连播并安全应对后台、切片与取流失败。

## What Changes

- 从当前查询取得完整顺序，直接播放点击项，不展示临时列表。提供返回、播放暂停、手动上下条与队尾处理。
- 将 Media3 ExoPlayer 接入正式应用，通过已授权的 OpenList 站点按需读取当前作品的 MP4，处理范围请求和临时签名失效。
- 播放页与设置页共用默认 3 遍、快捷 1/3/5、自定义 1–99 和无限选项，前台恢复默认开启。
- 区分手动暂停、后台暂停、自然结束和失败，限制自动重试，保留 Debug 诊断与现有查询行为。

## Capabilities

### New Capabilities

- `blitzwatch-video-playback`：从已提交视频库点播真实视频、顺序控制、全局遍数、生命周期与错误恢复。

### Modified Capabilities

无。沿用现有首页、筛选、网盘连接和车机检测约定。首页卡片新增点播能力。

## Impact

涉及 `:blitzwatch` 取址与媒体数据源、播放控制、导航、双端界面、DataStore、Debug 测试和样式规范。保持下载器、Room v2、网盘 v1 与签名配置兼容。按[实施计划](../../../../blitzwatch/docs/implementation-plan.md)验收 A03–A05、A18、A32 的在线基础部分，阶段只构建 Debug。
