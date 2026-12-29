# Proposal

## Why

家庭硬盘上的本地视频、图片和自制合集缺少可供浏览器及播放器使用的目录和封面。让 Mac mini 负责处理，能在保留原文件布局的同时让路由器继续专注于文件服务，电脑关机后仍能读取已发布的资料。

## What Changes

- 在 `tools/media-indexer/` 新增独立 Python 工具 Blitz Media Manager。命令行和本机 FastAPI + Vue 3 管理页共用扫描、任务与发布逻辑。
- 首期处理已挂载的 Media 与 Collections。先只读盘点，再按需全量或增量扫描、生成预览、核对移动与重复项，支持定时运行和断点恢复。
- 向 NAS 的 `.blitz/` 发布按来源划分、可校验的版本化索引，保留旧版，避免半成品和误删。原件只读。
- 暂不接入 Cinema、远程管理、原生桌面打包或播放端。本次不部署家庭 Library、不修改东看看和下载器，不操作真实硬盘。

## Capabilities

### New Capabilities

- `home-media-indexer`：扫描范围、稳定身份、封面、增量作业和索引发布。
- `home-media-management`：本机管理网页、命令行、任务控制与调度。

### Modified Capabilities

无。沿用原有 cloud-catalog-v1 和 blitzwatch-local-video-library 的边界，新增索引不作为 v1 备份导入。

## Impact

首期以 macOS 挂载目录为验收环境，使用 SQLite、FFmpeg、FFprobe 和图片解码库。工具独立构建，浏览端未来按[家庭媒体规划](../../../docs/home-media-storage.md)接入。现有云端、Android 构建及权限不变。
