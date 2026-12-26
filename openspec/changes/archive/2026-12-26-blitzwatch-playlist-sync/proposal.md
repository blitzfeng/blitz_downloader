# P7.2 Android 自建列表双向同步

## Why

手机与车机已能独立编辑列表，P7.1 已提供共享服务。用户现在需要在一端整理、另一端接着使用，断线重连后看清哪些修改已同步，并能找回冲突或误删的内容。

## What Changes

- 在手动连接中独立检测列表权限。编辑仍优先保存在本机，按授权空间补交，分批拉取并在进程重启后接续。
- 接入冲突副本、服务确认的回收期限和恢复。保护当前播放队列、设备观看点、观看记录、离线文件与自动离线偏好。
- 在双端提供数据同步入口、独立状态、立即同步、记录和重试，区分视频资料与列表失败。补齐数据库迁移、合成双端交叉编辑、服务契约及 Debug 验收。

## Capabilities

### New Capabilities

- `blitzwatch-playlist-sync`：Android 列表提交、拉取、冲突处理、时机、同步记录和设备状态隔离。

### Modified Capabilities

- `blitzwatch-openlist-connection`：手动测试按选定身份和库真实检测列表授权，服务故障时仍可保存可读库。
- `blitzwatch-local-playlists`：本机回收站区分待提交、已确认删除与到期，接入跨端恢复和删除代次。

## Impact

限 `blitzwatch/` 的连接、Room v7、同步、双端 Compose、列表及必要的播放和离线接入点与测试。遵循[实施计划](../../../../blitzwatch/docs/implementation-plan.md)的 A07、A16、A17、A30、A31、A35–A37、A40、A43，回归 A09、A10、A25。复用 [P7.1 契约](../../../../server/blitzwatch-server/README.md)，不改服务、媒体 v1、公共模块、下载器或网页。扫码和其余设置整合留给 P8。仅 Debug 和隔离数据。
