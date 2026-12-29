# Android 共享家庭传输

## Why

隔离验证包已经确认无 TUN 的 IPv6 直连和模型请求可以并行。下载器与东看看需要共用家庭连接策略，在复用连接时保护原有 HTTPS 身份、系统 VPN 和其他站点的流量。

## What Changes

- 提供受限家庭 HTTPS 连接、局域网探测与外部 EasyTier 直连，支持取消、超时、切网、复用和空闲回收。
- 家庭参数由各应用独立保存。区分 VPN 在线、实际组网链路和代理出口证据。

## Capabilities

### New Capabilities

- `easytier-android-core` 提供 Android 共享家庭传输能力。

### Modified Capabilities

无。新增可选能力，保留已有配置和协议。

## Impact

新增 `:core:nas-transport`、原生库打包与本地测试。两个应用分别接入。不接管系统 VPN、AI 请求或通用代理。

延续[验证包验收记录](../archive/2026-12-29-add-easytier-android-transport/acceptance.md)的 2.2、5.5、5.8。分别核对 v2rayNG 和 Clash Meta 的实际出口，补测 v2rayNG IPv6 并发。Gemini、Vertex AI 暂缓。
