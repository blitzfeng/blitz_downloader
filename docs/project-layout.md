# 仓库目录与新增项目归属

这里记录源码放在哪里。机械硬盘上的来源目录、索引和封面位置见[家庭 NAS 与多来源媒体库](home-media-storage.md)。

## 新功能放在哪里

- 用户登录网盘后看视频、浏览图集的页面放在 [web/](../web/README.md)。家庭站点计划复用同一套 Library 源码，两个站点分别构建或部署，账号和数据独立。
- 仅用于操作某个工具的网页跟随工具，放在 `tools/<工具名>/frontend/`。例如发起扫描和查看失败记录属于扫描管理页。将来展示扫描生成的合集属于 Library。
- 有独立部署周期、持续为客户端提供业务接口的服务放在 `server/<服务名>/`。本机工具自带的 HTTP 接口跟随工具。已有的校验扩展保留原位置。
- Android 专用功能跟随各应用。多个应用共用的 Kotlin 实现放在 `core/`。跨语言的数据格式和合成样例放在 `docs/`，各端在自己的工程中实现读写。
- 独立工具在自身目录维护依赖、运行说明和测试。真实配置、凭据、媒体、SQLite 工作库、日志和缓存留在运行环境。

## 现有目录

| 路径 | 职责 |
| --- | --- |
| `app/` | BlitzDownloader Android 客户端，负责下载、备份及恢复 |
| `blitzwatch/`、`blitzwatch/docs/` | 东看看 Android 视频播放器及专属文档 |
| `core/nas-transport/` | 下载器和东看看共用的家庭 HTTPS、EasyTier 直连、会话管理与组网配置。原生库准备和独立验证见 [tools/nas-probe](../tools/nas-probe/README.md) |
| `core/cloud-contract/` | Android 共用的云端 v1 协议解析 |
| `core/designsystem/`、`core/pairing/` | Compose 主题与组件、二维码配对 |
| `web/src/`、`web/tests/` | Vue 3 只读媒体库及测试，`web/dist/` 为发布产物，部署路径为 `/library/` |
| `server/blitzwatch-server/` | 独立部署的 Python 播放列表服务，使用自己的 SQLite 数据库 |
| `tools/cloud-checksum/` | 可选的服务端批量校验与空间查询扩展 |
| `tools/diagnostics/`、`tools/recovery/` | 诊断工具和恢复工具 |
| `docs/`、`docs/cloud-v1/` | 跨端设计、部署说明及 v1 合成样例 |
| `openspec/specs/` | 已生效的规范 |
| `openspec/changes/`、`openspec/changes/archive/` | 进行中的变更及已归档的变更 |

Android 模块清单以 [settings.gradle.kts](../settings.gradle.kts) 为准。

## 媒体工具目录

[Blitz Media Manager](../tools/media-indexer/README.md) 对应 `add-home-media-indexer`，已实现本机工具，网络卷联合验收待完成。

```text
tools/media-indexer/
├── backend/    Python 扫描核心、CLI、任务调度和 FastAPI
├── frontend/   Vue 3 本机管理页，由 FastAPI 同源提供
├── config/     配置样例与字段说明
├── scripts/    启动、构建和自检脚本
├── tests/      合成媒体夹具、集成与恢复测试
└── README.md   安装、运行和回退说明
```

Mac mini 运行工具，系统负责挂载共享盘。工作库和断点保存在 Mac 本地，发布的索引与自动预览放在 NAS 的 `.blitz/`。浏览端读取已发布文件，无需访问管理接口。

后续影视导入工具预留 `tools/cinema-importer/`。若多个 Android 应用需要共用新索引解析或 EasyTier 接入，再分别评估 `core/media-contract/` 和 `core/easytier/`。这些目录不属于首期交付。
