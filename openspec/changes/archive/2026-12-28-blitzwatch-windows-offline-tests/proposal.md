# P9.1 东看看 Windows 离线单测兼容与需求复核

## Why

在基线 `5fe150e` 的 Windows、JDK 17 环境，东看看 104 项 JVM 测试中有 4 项在离线流量校验前遇到证书错误。模拟服务只为 `localhost` 签发证书，测试请求却可能使用 `127.0.0.1`。换电脑后应能用仓库默认命令复现同一套下载断言。

## What Changes

- 统一离线测试的 HTTPS 主机名，保留动态端口、回环连接和默认身份校验。覆盖原有 4 条流量用例及错误主机名拒绝场景。
- 对照[验收场景](../../../../blitzwatch/docs/decisions.md)复核缓存、离线、网络提示、列表同步和最新车机反馈。分开记录本次重跑、源码核对、既有证据与尚待实测的部分。
- 给出 Windows 上的复测命令、结果和下一阶段入口，修正直接影响交接的过时说明。

## Capabilities

### New Capabilities

无。测试与文档变更沿用 `skip_specs: true`。

### Modified Capabilities

无。沿用[离线下载](../../../specs/blitzwatch-offline-downloads/spec.md)、[缓存与弱网](../../../specs/blitzwatch-playback-cache/spec.md)及[列表同步](../../../specs/blitzwatch-playlist-sync/spec.md)等正式规范。

## Impact

限东看看 JVM 测试、验收记录和阶段文档。保持生产 TLS、应用权限、数据格式、播放器、服务端和依赖不变。P9.2 再处理真实部署，P9.3 进行实测，P9.4 完成发布验证。
