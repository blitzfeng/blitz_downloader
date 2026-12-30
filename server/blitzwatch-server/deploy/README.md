# P9.2a 播放列表服务只读上线

P9.2b 的 [写路由](watch-api-write.nginx)不在首次安装流程中。2026-12-30 按[检查清单](../../../openspec/changes/blitzwatch-playlist-first-sync/first-sync.md)单独切换了正式入口，保留原只读配置用于回退。下文描述 P9.2a 首次安装基线。

适用于网盘部署在站点根路径、OpenList 和 Nginx 位于同一主机的环境。完整契约、备份和恢复要求见[服务运行手册](../README.md)。本阶段正式空间只读。两台设备共用同一账号，开放该账号的编辑权将同时影响两端。

## 安装前核查

1. 校验主机指纹，核对服务文件摘要。确认系统 Python 3.10 以上且支持 SQLite，Nginx 的 `http` 已包含 `/etc/nginx/conf.d/*.conf`，网盘 HTTPS 虚拟主机位于 443 分流之后。检查站点、校验服务、WebDAV 和网页媒体库的当前响应。
2. 确认回环 8765、服务名、安装路径、限流区名称、`/watch-api/` 路由均无冲突。备份站点原文件、权限及摘要至仅管理员可访问的 `/var/backups/blitzwatch/p92a/`，变更前再次比对基线。遇已有库、备份或半安装情况先查明原因。
3. 只读核实唯一启用的普通播放账号、只读权限、根目录和唯一已发布库，保留账号数字 ID 和原库标识。仅在主机上生成配置。凭据、实际绑定和请求内容不写入仓库或日志。

## 安装顺序

当前站点已完成首次安装，勿重复执行。下表说明[首次安装工具](first_install.py)各步骤的结果。该工具仅适配已核对的 Ubuntu 本地存储布局，不能直接用于通用 NAS。运行工具时将服务目录的四个 Python 模块和本目录的单元、两个 Nginx 文件、安装工具放在同一个仅 root 可写的发行目录，核验摘要。使用 `python3 -IB first_install.py <动作> <网盘主机名> <原站点文件SHA256>`，参数不含账号、令牌或密码。

- `prepare` 对照基线备份站点，建立账号、空库、自动快照与回环服务。仅用于首次安装。部分安装失败时先核查已创建资源，保留原有文件。
- `publish` 在人工确认首份快照后执行。重新检查只读授权和站点，加入限流区与路由并平滑重载。语法或网页探测失败时尝试恢复未发生其他改动的配置。外部接口需另行复核。
- `withdraw` 仅用于仍与本次发布文件匹配的站点，使用相同的变更前摘要。回退配置位于 `/var/backups/blitzwatch/p92a/before.conf` 和 `after.conf`。用 `sha256sum` 核对当前文件与备份，仅在本次限流区无其他引用时撤回。P9.2b 改过写入规则后需重新评估回退步骤。

| 目标 | 要求 |
| --- | --- |
| `/opt/blitzwatch/` | 管理员持有，服务账号只读。安装 server.py、store.py、model.py、backup.py 和 [watch-api.nginx](watch-api.nginx) |
| `/etc/blitzwatch.json` | 参考[字段示例](../config.example.json)，由管理员持有，只给专用组读取。端口 8765，前缀为空字符串，上游固定为 `http://127.0.0.1:5244`，仅绑定已核实的账号与库，空间 `personal`，`canEdit=false` |
| `/var/lib/blitzwatch/watch.db` 与 `/data/blitzwatch-backup/` | 数据库父目录与备份根相互独立，均在媒体挂载范围外，专用用户及组 `blitzwatch` 持有，目录 0700，数据文件 0600。确保支持原子替换并检查磁盘余量 |
| `/etc/systemd/system/blitzwatch.service` | 安装[单元](blitzwatch.service)，执行 `systemd-analyze verify` 和 `systemctl daemon-reload`。仅用于启动现有库 |
| `/etc/nginx/conf.d/00-blitzwatch-limits.conf` | 安装[限流定义](blitzwatch-limits.conf)到 `http` 上下文。仅新增路由引用这两个共享区 |

确认数据库不存在且对应空间无备份后，以专用无登录用户在程序目录执行一次 `python3 -B server.py /etc/blitzwatch.json init`。核对新库和文件权限，启用并启动单元。缺库、站点不符或目录不可用时保留现场，不得在重启流程中运行初始化。

先核验回环服务。新空间首笔待备份满 30 秒后，后台每 10 秒检查一次，核对最新快照、UTC 日快照、摘要、空列表及无回执。备份与主库同盘时仍需另存可信异机副本。

只在网盘 HTTPS 的 `server` 内加入一行 `include /opt/blitzwatch/watch-api.nginx;`，保留原站点响应头、443 分流和其他路由。执行 `nginx -t` 成功后平滑重载，保留上线后的站点摘要。

## 验收与回退

- 核对专用用户、开机自启和仅回环监听。按站点限制 10 请求/秒、突发 20、并发 12，超限返回 429。路由不缓存，关闭访问日志和该位置的错误日志。用服务状态、脱敏响应码和备份状态监控。
- 用合成库标识请求读取接口，缺少或无效身份应返回 401。普通 POST 由入口返回 403 和 `forbidden`。核对回环身份校验仍生效，确认服务端只读授权、正式库无编辑、原有服务状态与基线一致。真实身份验证、正式首传与双设备联调留待 P9.2b。
- 若需退出，先检查站点当前摘要。仅在仍为本次版本时使用原备份恢复，出现其他修改时保留新内容，仅撤回本次引用。确认限流定义无其他引用后移出加载路径。执行 `nginx -t` 并平滑重载，复核原站点，随后停用该服务并取消自启。保留数据库、配置、快照和回退材料。恢复演练仅使用隔离新库。
- P9.2b 应首先核对车机待办，保证手机不会抢先提交。写入入口须单独审查允许的方法、请求体、Content-Type、Content-Length 和错误映射。仅移除方法限制仍无法转发写入。保持服务只读直到入口和首传条件均已验证。

## 隔离复测

在仓库的 `server/blitzwatch-server` 目录用 PowerShell 执行，使用临时库、合成账号和回环服务。

```powershell
python -B -m unittest -v
$env:PYTHONPATH = '.'
python -B ../../blitzwatch/docs/verification/p7.1/replay.py -v
```

2026-12-28 在 Windows、Python 3.14.5、SQLite 3.50.4 上，服务测试 24/24，独立回放 3/3，无跳过。覆盖只读账号读取及拒绝编辑、双端合并与冲突、备份并发、服务重启、恢复换代和旧端重连。此结果仅覆盖隔离服务逻辑，线上单元、反代和真实账号另行验收。
