# 网盘批量校验

代码在 [tools/cloud-checksum](../tools/cloud-checksum/)。仅支持已核对的单一 Local 挂载，受限账号的授权根为 `/BlitzDownloader`。备份格式、WebDAV 根和媒体库路径保持不变。

## 传输协议

手机先对同一 WebDAV 根下的 `.blitz-sha256-v1` 发起无凭据 HEAD，收到 204 和 `Blitz-Checksum: 1` 才发送已保存的同源 Basic 凭据。POST 为 JSON 字符串数组，每批最多 32 个 v1 相对路径，最大请求体 16 KiB。响应为同序的 `path`、`size`、`sha256` 记录，缺件用 -1 和 null。请求不含本地路径、口令字段或密钥。手机拒绝重定向、响应错序、长度或摘要不匹配。摘要由服务独立读取文件计算，不能从文件名推断。

三个上传协程各用一个 HTTPS 连接池，共享有界校验队列。诊断图片走现有媒体路径，诊断文本走版本内的密文路径。两类文件都支持每批最多 32 项的校验。客户端先写原件和数据副本，新增或变更的对象及未完成上传的检查点通过核验后才写完成标记。同库上版已发布的引用在增量发布时直接复用，标签更新只核验本次写入的元数据。普通 WebDAV 或服务暂时不可用时，上传校验自动回读。手动完整性检查覆盖最新版本的所有依赖，服务不可用时只有用户明确允许才会回读。释放原件前始终独立核验。校验入口的 HEAD 成功只说明具备接口能力。带认证的 POST 返回结构有效、路径和顺序匹配的结果后才显示服务端校验。客户端在同一任务内按 30 至 300 秒退避，在下次有文件待校验时重新探测。诊断只记录阶段、状态码或固定错误类别、时间及重试间隔，不保存认证头、响应正文和原始异常消息。证书错误、无效摘要或内容不匹配仍停止发布。恢复时仍完整校验下载结果。服务端校验依赖对私人服务器的信任，建议另留离线副本。

## 可选的容量查询

沿用同一地址。匿名 HEAD 的 `Blitz-Storage: 1` 表示支持容量查询，不返回数字。客户端只在收到 204 和该标记后，向原地址 POST JSON 对象 `{"op":"storage","library":"demo"}`。手机使用 WebDAV Basic 认证，网页仅在本次请求中使用已有的 OpenList Bearer 令牌。令牌由回环 `/api/me` 确认普通账号、启用状态、授权根和 WebDAV 读取权限，不能用于批量校验。两种方式都检查已配置的账号绑定。主账号尚无库时可传空字符串，附加账号必须指定绑定库。请求不得提供磁盘路径。响应禁止缓存。

服务在备份根目录调用一次 `statvfs`，不遍历文件。响应中 `totalBytes`、`usedBytes`、`freeBytes` 对应 OpenList Local 的磁盘总量、已用和剩余，`availableBytes` 为扣除系统保留块后的可用量。所有字段均为字节整数。接入方检查总量、加和及可用范围，异常时仅标记容量暂不可用。校验和容量扩展可独立探测，旧版手机继续使用原有的数组请求。

## 权限与资源

Nginx 精确匹配校验路径，使用权限 0600 的 Unix 套接字，无新增公网端口。服务保留安装时的原账号授权。可另外绑定一个已通过权限核对的普通账号和指定库，配置只保存摘要。附加账号请求同一批中的每个对象都必须属于指定库。每批通过回环 WebDAV 核实账号，每个已有文件另查读取权限和长度。只允许 v1 对象路径，拒绝链接。文件读取前后核对设备、inode、长度、纳秒修改时间与状态变化时间。相同状态命中进程内缓存，最多 8192 条，重启清空。

服务在 systemd 只读文件系统内单线程运行，禁读 OpenList 管理目录，限制到单核的 25%、64 MiB 内存及低 I/O 权重。使用套接字激活。若变更账号、存储映射或权限，先撤回接口并重新核对绑定。不要复用旧绑定到其他目录。

## 追加单库授权

2026-12-19 在手机实际上传时确认，原服务的账号绑定和手机使用的 WebDAV 账号不同，入口探测成功后批量请求仍会返回 403。已增加仅适用于该账号和当前库的绑定，不修改 OpenList 用户、密码、目录或 WebDAV 权限。

[bind_library.py](../tools/cloud-checksum/bind_library.py) 从标准输入接收 Android 云任务的目的地摘要，以站点名为唯一参数。部署端只读核对 Local 挂载、授权根、普通账号角色、启用状态、WebDAV 读写位和现有库。要求唯一匹配，拒绝路径链接及重复授权。脚本仅在原配置只有一项授权时生成 root 私有的 `account.env.next` 候选文件。不要把手机的目的地标识、用户名或配置值写入仓库和日志。

上线前备份 `/opt/blitz-checksum/checksum.py` 和 `account.env` 到同一个仅 root 可读的 `/var/backups/blitz-checksum/binding.*` 目录。保留原账号摘要，用原子替换切换服务文件和授权配置，只重启 `blitz-checksum.service`，保持套接字开放。仅需撤销新增授权时，核对与变更对应的备份，将原授权配置恢复为 0600 并重启该服务即可。新版程序兼容原配置。无需修改 Nginx 或重启 OpenList。变更存储映射或迁移账号时重新核对绑定。

## 验证与回退

在 tools/cloud-checksum 运行 `python3 -B -m unittest -v`。Linux 临时目录中以普通用户运行 `bash rehearse.sh` 可演练独立 Nginx 接入与撤回。在已安装 OpenList 的主机上，工作目录必须只存测试源码。下列命令仅在独立网络运行合成账号、临时数据库和三个合成文件，不使用生产配置。

```sh
sudo systemd-run --quiet --pipe --wait --collect --uid=ubuntu --working-directory="$PWD" \
  -p PrivateNetwork=yes -p ProtectSystem=strict -p ProtectHome=yes -p ReadWritePaths="$PWD" \
  -p MemoryMax=160M -p CPUQuota=30% -p Nice=15 -p RuntimeMaxSec=90 \
  /usr/bin/python3 -B verify_openlist.py /opt/openlist/openlist
```

2026-12-19 已完成首次部署，勿重复安装。首次部署脚本 `bash deploy.sh install "$SITE" "$EXPECTED"` 要求先核对安装文件、唯一挂载、受限账号、站点基线和站点配置原始 SHA-256。备份位于 `/var/backups/blitz-checksum/`。回退只恢复本次加入路由之前的配置，平滑重载 Nginx，停用校验套接字与服务，保留文件供复查。若站点另有变更，脚本拒绝覆盖。仅在需要回退时使用以下命令，SITE 为网盘域名。

```sh
EXPECTED=$(sudo sha256sum /var/backups/blitz-checksum/site.after | cut -d' ' -f1)
bash /opt/blitz-checksum/deploy.sh rollback "$SITE" "$EXPECTED"
```

上线前后对照网盘首页、网页媒体库、WebDAV、公开设置、ACME 探测及同机站点，响应码一致，OpenList、Nginx 与原有服务主进程未变。公网 HEAD 返回 204，匿名 POST 返回 403。生产环境未取用个人账号密码或媒体进行联调。

## 2026-12-21 容量扩展升级

SSH 核查时，OpenList 前台和管理页的隐藏容量选项均已关闭。复用原接口，只替换服务代码并重启 `blitz-checksum.service`，套接字保持监听。网页以版本目录和 `current` 软链接切换。原 Nginx 配置、OpenList、账号绑定和数据文件未改动。

在独立网络下运行校验服务合成测试。公网使用已授权的普通账号核对 Basic、网页令牌及无凭据请求，测试校验数组时使用不存在的样例路径。网页复核使用真实容量服务，拦截备份内容读取。升级前的服务代码和网页链接目标保存在 `/var/backups/blitz-checksum/storage-20261221T020957Z/` 的 `checksum.py` 与 `web.previous`。如需回退本次升级，先核对期间有无后续更新，仅恢复这两个目标并重启校验服务。上方安装脚本的回退命令会移除整个校验路由。
