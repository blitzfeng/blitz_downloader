# Proposal

## Why

P1.1 能验证网盘并保存连接，但每次验证后的索引随即释放。车机需要在热点不稳定时立即读取上次成功的数据，并以较小的写入代价跟上新发布。

## What Changes

- 为东看看建立独立 Room 视频库，按站点、已验证账号和远端库隔离。首次保存后建库，重启优先显示本机结果。
- 只读检查完成标记，同版且本机完整时跳过索引。新版本先完整校验 v1 混合索引，再按稳定键更新视频、作者、标签、关联及资源引用。
- 版本和资料同事务提交。网络失败、损坏、中断、切库和过时响应均不覆盖本机有效资料。
- 双端现有页面显示建库、可用数量、检查与重试状态，提供启动检查偏好和手动更新。保留播放列表服务独立状态。

## Capabilities

### New Capabilities

- `blitzwatch-local-video-library` 约定本机资料、查询、版本检查、差量更新与失败处理。

### Modified Capabilities

- `blitzwatch-openlist-connection` 明确测试、保存与本机建库三个阶段，首页依据实际入库结果展示状态。

## Impact

仅修改 `:blitzwatch` 及必要的依赖声明。复用只读连接和公共 v1 接口，不调整下载器、网页、云端格式或 16 MiB 索引上限。覆盖[实施计划](../../../../blitzwatch/docs/implementation-plan.md)的 P1.2 和 [A17、A41、A42](../../../../blitzwatch/docs/decisions.md) 的资料部分。封面网格、筛选交互、播放队列、离线原件和列表同步另行实施。
