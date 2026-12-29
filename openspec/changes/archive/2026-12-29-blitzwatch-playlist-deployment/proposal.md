# P9.2a 独立播放列表服务部署与基础联调

## Why

车机和手机共用一个只读账号，车机已升级到 P8.3 或更新版并持有待保留的播放列表。真实站点需要先具备可验证、可撤回的同步入口，再由 P9.2b 按车机优先的顺序接入已有数据。

## What Changes

- 在现有网盘主机部署单实例列表服务，在网盘 HTTPS 站点增加同源 `/watch-api/`，沿用现有域名分流。服务仅监听回环，使用本机 SQLite 及独立快照目录。
- 核对唯一只读账号与库，正式空间仅允许读取，入口另行拒绝写入。隔离测试使用合成身份、独立数据库和备份，验证写入与恢复。
- 记录部署前后差异、现有服务可用性、回退方法、家庭 NAS 迁移条件和 P9.2b 交接事项。

## Capabilities

### New Capabilities

无。部署现有能力，声明 `skip_specs: true`。

### Modified Capabilities

无。遵守[服务端](../../../specs/blitzwatch-playlist-server/spec.md)和[Android 同步](../../../specs/blitzwatch-playlist-sync/spec.md)正式规范。

## Impact

影响服务托管配置、网盘虚拟主机的单独路由、列表数据库和运维文档。保留原有 OpenList、媒体库、校验服务及客户端实现。当前不开放正式写入，不迁移真实数据，不访问设备或变更 NAS。
