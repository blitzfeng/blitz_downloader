# 下载器家庭 NAS 备份

## Why

家庭机械盘与 VPS 有不同的权限、运行时间和保留策略。用户需要从下载器明确选择家庭目标，沿用版本化备份协议，同时保留原 VPS 的账户、历史、队列和手机原件。

## What Changes

- 保留专用账号，兼容全盘普通账号的固定备份目录。

- 在现有云备份界面增加独立家庭目标，分开配置、测试、触发、取消和查看结果。
- 提供单目标备份策略，默认家庭 NAS，可改选 VPS，不提供双备份。
- 通过共享组件访问 HTTPS WebDAV，复用 v1 发布与校验，按目标隔离工作状态。

## Capabilities

### New Capabilities

- `home-nas-backup` 提供下载器家庭 NAS 备份能力。

### Modified Capabilities

无。新增可选能力，保留已有配置和协议。

## Impact

涉及 app 的云备份设置、管理页快捷操作、发布任务及测试。依赖[共享传输](../add-easytier-android-core/proposal.md)。家庭 NAS 为默认目标。保留 VPS 的账号与历史，不自动清理手机或远端文件。
