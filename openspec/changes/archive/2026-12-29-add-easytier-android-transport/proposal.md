# Proposal

## Why

手机使用独立 EasyTier 客户端时会占用 Android VPN，而下载器中的 AI 分析依赖 v2rayNG 的出口规则。已有 VPS 转发与独立客户端的测试无法证明两条链路能在同一下载器里并发工作。

## What Changes

- 在隔离的 Android 验证构建中接入 EasyTier 无 TUN 模式，仅允许家庭 NAS 的 HTTPS 只读流量通过回环转发，验证 P2P 与 QUIC。
- 在 v2rayNG 持续开启时，用现有 AI 请求代码分析合成视频素材，同时分段读取家庭 NAS，核实实际出口、协议、取消和失败隔离。
- 将未连接设备、缺少授权、网络策略阻止直连等情况记录为未通过验收，保留可复现步骤与脱敏证据。

## Capabilities

### New Capabilities

- `android-nas-transport`：在 Android 上建立独立于系统 VPN 的只读 NAS 通道，同时保留 AI 默认网络行为。

### Modified Capabilities

无。AI 标签业务语义、云端目录协议和东看看行为保持不变。

## Impact

涉及下载器的调试构建、原生库依赖、网络适配及设备测试。生产版本默认不启用，不修改现有 VPS 任务、用户 VPN 配置和家庭 NAS 数据。多目标备份、自动切网、东看看接入与长期后台运行另行规划。
