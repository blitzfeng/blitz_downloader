# 私人网盘换机交接

家庭 NAS 的[目录规划、四类媒体来源和部署记录](home-media-storage.md)单独维护。家庭站点计划复用云端的 [Library 源码](project-layout.md)，备份目标和数据独立。

**2026-12-18 交接状态**　OpenList 和 HTTPS 已部署。Android 已接入「设置 → 网盘备份与恢复」，默认关闭。[操作、数据范围和隔离验收](cloud-backup.md)。未在正式网盘执行备份。[只读媒体库](../web/README.md) 已上线，使用网盘普通账号登录同源的 `/library/`。网页不使用数据库恢复密钥。[联调和回退记录](web-media-library.md)。

[提案](../openspec/changes/blitz-cloud-backup-and-web-library/proposal.md) · [设计与数据格式](../openspec/changes/blitz-cloud-backup-and-web-library/design.md) · [Android 验收规范](../openspec/changes/blitz-cloud-backup-and-web-library/specs/cloud-media-backup/spec.md) · [网页验收规范](../openspec/changes/blitz-cloud-backup-and-web-library/specs/web-media-library/spec.md) · [实施清单](../openspec/changes/blitz-cloud-backup-and-web-library/tasks.md)

## 离开原电脑前

1. 把网盘 HTTPS 地址、管理账号和备份账号分别存入个人密码管理器，在新电脑确认能取到。项目不保存实际站点、主机地址、登录名、密码或私钥。新电脑仅浏览文件无需 SSH。
2. 如果初始密码仍由原 Windows 电脑保管，在原用户的 PowerShell 中逐个复制到密码管理器。两份文件位于 `Documents\Codex`，文件名以网盘主机名开头。已在网页改过密码时应以新密码为准。[Windows 加密的 CLIXML 凭据](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.utility/export-clixml?view=powershell-7.5)绑定原机和原用户，复制 XML 或拉取 Git 都不能在另一台电脑解密。

```powershell
$folder = Join-Path $env:USERPROFILE 'Documents\Codex'
$site = Read-Host '输入网盘主机名，不含 https:// 和斜杠'
$account = Read-Host '输入要复制密码的登录名'
$file = Join-Path $folder "$site.$account.xml"
$credential = Import-Clixml -LiteralPath $file
if ($credential.UserName -cne $account) { throw '账号不匹配' }
$credential.GetNetworkCredential().Password | Set-Clipboard
```

粘贴后可用 `Set-Clipboard -Value ' '` 覆盖当前剪贴板，留意已启用的剪贴板历史与跨设备同步。账号密码与数据库恢复密钥需要分开保管。

3. 需要管理服务器时，在新机生成独立 SSH 密钥，使用已有可信通道添加公钥，通过可信记录核验主机指纹。保留旧通道直到新连接验证成功。不要把原机私钥、已登录浏览器会话或 Cloudflare 令牌放进 Git。仅开发本地功能可跳过这一步。

## 在新电脑继续开发

首次获取代码可运行以下命令。若已有检出，先检查本地改动，再在 `master` 上运行 `git pull --ff-only origin master`。如有分叉，先保留各自提交。

```shell
git clone --branch master https://github.com/blitzfeng/blitz_downloader.git
cd blitz_downloader
git log -1 --oneline -- docs/blitz-cloud-handoff.md
```

本次使用 OpenSpec 1.14.1，要求 Node.js 20.19.0 或更高。未安装 CLI 时可运行 `npm install -g @fission-ai/openspec@1.14.1`。在仓库根目录核对以下输出，Windows 下可使用 `openspec.cmd`。

```shell
openspec status --change blitz-cloud-backup-and-web-library
openspec validate blitz-cloud-backup-and-web-library --strict
```

本次变更已完成实施与隔离验收，详见任务清单。开发 Android 需要 JDK 17、Android SDK Platform 36 与本机 SDK 路径。先读 [AGENTS.md](../AGENTS.md)、[CLAUDE.md](../CLAUDE.md) 和[本地备份说明](database-auto-backup.md)。Windows 构建基线可用 `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug`，其他系统将启动命令换成 `./gradlew`。测试使用合成数据与独立验证包，参见[设备测试交接](media-recovery-validation.md#换电脑继续开发)。

可以把下面这段交给新电脑的 Codex。

> 请先读 docs/blitz-cloud-handoff.md、docs/cloud-backup.md、docs/web-media-library.md 和 web/README.md。按 blitz-cloud-backup-and-web-library 对照验收记录，使用合成数据复测。已有网页无需重复首次安装，未明确要求上线时不动 VPS、个人手机主包或真实媒体。

## 2026-12-19 服务端校验

已在网盘虚拟主机增加精确路径 `/dav/.blitz-sha256-v1`。三路上传需要新版 Android 客户端。旧版继续使用原有 WebDAV，不自动改变正在传输的任务。部署、隔离验证和仅撤回校验接口见[校验服务运维说明](cloud-checksum.md)。

## 线上环境与实测基线

| 项目 | 交接时的状态 |
| --- | --- |
| 主机 | Lightsail 俄勒冈，Ubuntu 24.04，2 vCPU、1 GB 内存、40 GB SSD，剩余约 35 GB |
| 服务 | OpenList v4.2.10 原生 systemd 服务，开机启动，仅监听本机。服务内存软限制 192 MiB、硬限制 256 MiB，无额外 Swap |
| 访问 | 独立子域名，Cloudflare 仅 DNS。现有 Nginx 按 SNI 分流，独立证书，Certbot 模拟续签成功 |
| 路径 | 站点根为 OpenList，`/dav/` 为 WebDAV，`/library/` 为独立的 Blitz 媒体库 |
| 备份账号 | 已映射到管理视图中的 `/BlitzDownloader`，可上传、读取，删除被拒绝。用 `https://<网盘主机名>/dav/` 作为根，避免重复拼接目录。管理账号默认 WebDAV 写入返回 403 |
| 数据 | OpenList 管理数据在 `/var/lib/openlist`，媒体根在 `/data/blitz`。备份账号没有远端清理权限，原机断联后仍需独立备份重要数据 |

2026-12-18 网页上线前的网盘基线如下。公网测试视频 7,830,815 字节，上传约 23 秒，回读 SHA-256 一致。Chrome 播放 720p H.264，首播约 2.5 秒，跳转到第 17 秒成功，观察到两次缓冲。三段 Range 均返回 206。另在主机本地经 HTTPS 限速写入 112 MiB 并核对摘要。该次进程 RSS 峰值约 78 MiB，含文件缓存的服务内存峰值约 141 MiB。以上仅供回归对照，未验证任意网络下的吞吐量或单文件断点续传。

## 发布前复核

- 先在隔离账号或测试实例验证。访问正式站点时使用普通账号，绝不将密码、真实索引、签名 URL、生产快照或测试凭据写入样例、日志和提交。
- 上线网页前核对现有分流、网盘首页、WebDAV、ACME 与其他站点的实际响应。保留原默认路由及现有证书。仅变更网盘的独立静态路径，先校验配置再平滑重载。
- 回退时撤下独立网页路径并恢复上份静态资源，复测原服务。不得清空云端目录或重新初始化 OpenList。
