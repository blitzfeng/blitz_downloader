# P7.1 独立列表服务

## Why

P5 已把本机自建列表和待提交编辑一同保存。手机和车机离线整理同一列表后，需要能可靠补交、核对冲突和恢复删除的服务，且不影响已有视频库或彼此的观看点。

## What Changes

- 在同仓独立进程和 SQLite 中实现列表 HTTP v1。按已验证的 OpenList 账号、授权库与共享空间分别校验读取和编辑权限。
- 接收 P5 操作，提供幂等确认、一致快照和连续增量。兼容修改合并，冲突保留副本，整表删除由服务确认起保留 30 天。
- 提供列表专用的延迟备份、每日留存、手动导出与恢复演练。以临时数据库、合成双端请求和回环身份服务验收。

## Capabilities

### New Capabilities

- `blitzwatch-playlist-server`：列表授权、写入、拉取、冲突、回收站及备份恢复。

### Modified Capabilities

无。现有本机列表、登录及媒体库 v1 行为保持不变。

## Impact

新增 `server/blitzwatch-server/` 和[服务契约](../../../../blitzwatch/docs/api-contract.md)，执行[实施计划](../../../../blitzwatch/docs/implementation-plan.md) A07、A17 服务部分并覆盖 A35、A40 相关失败路径。Android 同步与提示由 P7.2 负责。此次不改客户端、下载器、网页、扫码和媒体发布，不访问真实网盘或部署。
