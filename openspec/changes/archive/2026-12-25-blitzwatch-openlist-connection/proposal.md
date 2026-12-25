# Proposal

## Why

东看看已有双端外壳和公开 v1 读取器，用户仍无法连接已部署的 OpenList。P1.1 先打通手动登录和选库，让后续本机入库有经过验证的读取范围。

## What Changes

- 从首次引导或设置进入网盘配置，车机与手机均可测试 HTTPS 地址、普通只读账号与密码，查看结果后主动保存。
- 按代理前缀访问站点，校验身份，分页发现已发布的库。单库自动选中，多库按标识与最近发布时间选择。用所选库公开索引验证可读性，测试不下载视频。
- 将独立播放列表服务显示为尚未接入。继续保留本机设置和离线启动，已配置时明确区分配置已保存与资料已同步。
- 加密保管会话，按站点、已验证账号与库隔离。处理断网、会话失效、过期签名、损坏发布、切换确认和迟到响应。失败保留旧配置。

## Capabilities

### New Capabilities

- `blitzwatch-openlist-connection` 约定双端手动连接、只读发现、验证与安全换库。

### Modified Capabilities

无。沿用应用外壳、设计系统、车机播放验证和公开 v1 协议的现有约定。

## Impact

- 影响 `:blitzwatch` 的导航、设置、网络、本机授权存储、测试及必要的依赖声明。复用 `:core:cloud-contract` 与 `:core:designsystem`，不改下载器、网页、网盘格式或服务部署。
- 覆盖[实施计划](../../../../blitzwatch/docs/implementation-plan.md)中 P1.1 及 [A17、A25](../../../../blitzwatch/docs/decisions.md) 的连接部分。Room 和增量更新归 P1.2，播放、缓存、列表服务、扫码配对分别在后续工作包实施。
