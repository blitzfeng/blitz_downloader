# 个人账号接入家庭 NAS

同一人可以在手机下载器、手机东看看、车机东看看使用已绑定的 VPS OpenList 普通账号登录。手机可使用指定的读写所有者账号直接管理家庭设备，普通只读账号保留原权限。每次安装分别登记。个人库所有者可以单独管理设备，日常应用没有系统管理权和删除权。下载器只有获得限定目录授权并确认备份后才写入。既有 VPS 备份账号、播放列表服务、手动家庭配置与此服务分开。

已完成[隔离验证、家庭局域网试部署和受限外网直连测试](compatibility.md)。新生成的模板默认停止签发，自动外网关闭。三端实测之前不要为生产开启自动外网。接入流程和数据字段见[接口契约](contract.md)。

## 管理员一次性配置

1. 两侧各使用一个非特权系统用户、独立私有目录和单进程实例。需要 Python 3.11 以上、SQLite、可信 HTTPS 证书和准确系统时间。两侧安装相同版本的本目录代码。用虚拟环境执行 `python -m pip install -r requirements.txt`。不要在版本库中生成或存储运行配置、凭据、媒体或数据库。
2. 在可信管理机确认 VPS 只读账号和唯一读写所有者的数字 ID、站点 HTTPS 根及代理前缀。以下示例中的站点和编号须替换。目标目录必须尚不存在。

```sh
python init_config.py ~/.blitz-nas-new https://vps.example.org/files 42 https://home.example.org:5245/ --manager 57
```

3. 仅把 `vps.json` 安全交付给 VPS，把 `home.json` 交付给家庭服务。文件权限 0600，数据库父目录 0700。两个默认数据库路径位于各自主机，同机测试务必改为不同文件。保管初始密钥和授权数据库，更新程序时沿用原配置。`owner` 保留原只读账号 ID，`managerId` 指定唯一普通读写所有者。`sessionKey` 为服务端自动生成的 Fernet 密钥，用户无需保管或输入。`signing` 仅供 VPS 签发家庭票据。升级旧站点时保留原数据库绑定与签发密钥，用 `Fernet.generate_key()` 生成一次 `sessionKey`，配置 `managerId`，移除 `ownerKey`。新模式不注册 `/manage` 和 `/owner`。仅未配置 `managerId` 的旧部署沿用原管理页。家庭端保留验证公钥。两端共享的 `agentKey` 仅用于控制通道，独立于所有业务密码。
4. 两端 `openlist` 分别指向各自固定上游，默认同机回环 HTTP 5244，可用已验证的 HTTPS，含实际上游前缀。VPS 的 `prefix` 是客户端可见路径，例中为 `/files`。VPS 的 `pool` 默认 101 至 120，`reserved` 填写已有手动设备和基础设施占用的尾号，`maxDevices` 默认 8。确认没有冲突后再开放。一个数据库只绑定一个所有者与一个家庭。
5. 家庭端 `read.username`、`read.password` 填写本地普通只读账号，仅允许读取 `sources` 中需要的目录和相应索引、缩略图。删除无需授权的来源。上游取址应返回本站签名的 `/d/` 或 `/p/` 地址，不能转到其他主机。家庭端 `dav` 填入专用 WebDAV 用户名和密码组成的二元素数组。**必须先核对该账号的根恰好映射到 /BlitzDownloader**，不要使用全盘账号。确认实际存储支持条件创建、目录查询和回读。变更实际存储根或库归属时使用新的家庭标识和独立授权库，先撤销旧设备，避免复用旧任务。
6. 用服务管理器分别运行 `python serve.py /私有目录/vps.json` 与 `python serve.py /私有目录/home.json`，配置异常退出重启。家庭端主动经 HTTPS 连接 VPS，验证服务端证书，VPS 校验独立 Agent 凭据。每 3 秒同步一次，失败后 8 秒重试。授权清单最长 300 秒，超期停止执行。重启时等待新清单。

## 反向代理

在现有 VPS HTTPS 虚拟主机添加第一段。在家庭私网 HTTPS 5245 虚拟主机添加第二段。家庭域名、证书、Wi-Fi 网关及原有无需认证的 `/api/public/settings` 探测保持一致。保留原始 URI、查询字符串及 Authorization 和 X-* 请求头。以下 Nginx 示例不改写路径。

```nginx
# VPS，按实际 prefix 调整
location ^~ /files/nas-api/v1/ {
    access_log off;
    client_max_body_size 64k;
    proxy_cache off;
    proxy_next_upstream off;
    proxy_pass http://127.0.0.1:18081;
}

# 家庭端，仅允许家庭局域网及批准的组网入口
location ^~ /nas-access/v1/ {
    access_log off;
    client_max_body_size 2g;
    proxy_http_version 1.1;
    proxy_request_buffering off;
    proxy_buffering off;
    proxy_cache off;
    proxy_next_upstream off;
    proxy_pass http://127.0.0.1:18082;
}
```

限制 VPS 登录、管理及登记来源和频率。只信任绑定的安装签名和服务端核验的所有者身份。关闭请求体、认证头、签名地址和调试跟踪记录，检查反代错误日志是否会包含 URI。公网不暴露家庭 OpenList、WebDAV、Agent、管理 RPC 或数据库。保留原有播放列表和 OpenList 路由。先在隔离环境将 VPS 的 `issuing` 改为 true 并重启，按下文逐端检查。

## 家庭端无反向代理时

若原 OpenList 在局域网直接持有 5245 端口，保留这个旧入口。新建独立家庭 HTTPS 网关时，为 `init_config.py` 指定同域名的 5246 站点。手动模式仍只接受 5245，个人模式固定接受 5245 或 5246。Android 会把校验过的站点端口同时用于网关探测、业务请求和受限转发。不能将 5246 映射到公网。

本次路由器使用 [router.py](deploy/router.py) 和 [router-service](deploy/router-service)。这些脚本适用于当前 ARM64、USB 挂载的 /jffs 环境，不能直接套用到其他 NAS。

- 独立目录 `/jffs/nas-account` 存放 `app/`、`python/`、`deps-aarch64/`、`runtime/`、`etc/`、`state/` 和只允许 root 读取的 `home.json`。Python 3.12 独立运行包和 ARM64 动态库只供新服务使用。家庭端启动器从已有证书目录加载 TLS，在 chroot 后切换到 UID/GID 65499。仅 `state` 允许该身份写入。OpenList 固定上游使用原 HTTPS 5245，家庭端 `port` 为 5246，`bind` 指向 LAN 地址，`lan` 限定本地网段，`database` 为隔离目录内的 `/state/access.db`。
- 仅启用局域网。此启动器没有接入主机 EasyTier 管理 CLI。若要试验独立外网，需要为测试网络单独部署受限的凭据管理接口、固定目的端口及来源策略，连通并验证后才能打开开关。不能只修改 VPS 的 `p2pVerified`。
- `/koolshare/init.d/S99blitzaccount.sh` 和 `T99blitzaccount.sh` 分别用于启动和停止。启动时注册每 3 分钟的进程和证书检查。手动运行 `/jffs/nas-account/app/deploy/router-service status` 查看状态，停止时使用 `stop`。VPS 在回环地址 `http://127.0.0.1:18081/internal/status` 查看同步时间和两个开关，此探针不能随公网路由公开。
- 回退时，按文末顺序撤销后停止独立服务、取消新增启动项、撤下 VPS 的独立 Nginx 引用，保留原 5245 服务和原组网。VPS 的 Nginx 变更前后副本在 `/var/backups/blitz-nas-access/`，恢复前先核对没有其他变动。配置与授权库含敏感信息，不提交。

## 自动外网的独立验收

项目原有手动配置可继续使用。自动组网需在隔离测试网络准备兼容的 EasyTier 2.7.2 安全模式协调节点、家庭管理节点和持久化凭据文件。仅允许家庭端访问本机 RPC，限制组网设备只访问家庭网关的映射目标，禁止客户端发布路由、转发和中继。核实协调节点身份、家庭 /32 映射、UDP 分流和版本，参见[原有路由说明](../../docs/easytier-android-routing.md)。

- 家庭配置增加 `cli`（easytier-cli 绝对路径）、`rpcPort`（本机管理端口）和可选的 `credentialSeconds`（600 至 604800，默认 86400）。先验证 CLI 可以生成、列出并撤销专用凭据，管理节点重启后仍能对账。
- 仅在隔离验证部署设置 VPS 的 `network` 为类似 `{"name":"isolated","peer":"udp://192.0.2.1:11010","subnet":"10.5.6"}` 的实际参数，测试时显式启用 `p2pVerified`。例中固定目标为 10.5.7.1:5245。自动模式不接受共享密钥或自定义转发规则。关闭时移除该对象或将开关改回 false，保留家庭 CLI 直至旧凭据清理完成。
- 用同一普通测试账号在手机、车机、下载器三个全新安装分别操作。先在家验证，再切到外网验证 P2P、证书拒绝、断线与恢复、AI 出口和系统 VPN。记录各端指纹、播放拖动、目录验证和条件写入结果。在线和家庭失联时各单独撤销一次测试车机，确认旧链接和旧入网凭据失效、另两端不中断。仅记录脱敏结果。任何一步未通过，生产保持 `p2pVerified=false`。

### 使用已有 HTTPS 站点协调手机直连

原有手动 UDP 协调保留。新组网使用独立的 EasyTier 2.7.2 安全模式，家庭端和 VPS 协调进程为该隔离网络的受信任节点，各使用独立节点密钥。只有家庭端签发每个安装的凭据。严禁在仓库、客户端或日志保存管理网络密钥和节点私钥。

1. VPS 按 [独立协调服务](deploy/blitz-nas-coord.service) 加载私有配置，使用 `ws://127.0.0.1:18172` 和回环 RPC。协调进程仅允许回环网络。将 [固定 WebSocket 路由](deploy/coord.nginx) 加到已登录站点的 HTTPS 虚拟主机。客户端和家庭端的 `[[peer]]` 都必须设置 `peer_public_key`，由协调节点的公钥提供。所有节点开启 `private_mode`、`disable_relay_data`、`p2p_only` 和 `no_tun`。协调节点禁止数据转发。家庭端和客户端另启用 `need_p2p`、QUIC 代理和 smoltcp。VPS 不代理家庭媒体。
2. [家庭节点脚本](deploy/router-coord) 专用于当前路由器布局。独立 UID 65498 在 `direct/` 读取 `home.toml`，使用持久化的 `credential_file`，输入和转发 ACL 默认拒绝，只放行映射所需的 TCP 5246。实际 LAN 地址和映射 /32 必须与脚本一致。管理 RPC 仅监听 `127.0.0.2:15898`，避免旧内核中普通用户绑定具体网卡的权限错误。家庭网关配置 `cli=/bin/easytier-cli`、`rpcHost=127.0.0.2` 和 `rpcPort=15898`，CLI 必须可在网关的 chroot 内执行。
3. VPS 的 `network` 使用 `name`、`subnet`、`peer=wss://<登录站点主机名>/nas-coord/v1`、`peerKey`（标准 Base64 的 32 字节协调公钥）。先更新家庭 Agent，再更新 VPS。保持 `p2pVerified=false`，仅将核对过的服务端安装 ID 加到 `p2pTrialDevices`，禁止按应用名称或用户输入选择。此时本机状态中的 `network=false` 表示全局未开放。核对指定安装的回执、密文是否就绪和有效期，禁止打印密文。升级手机包时覆盖安装，刷新家庭授权。旧包继续使用局域网授权。
4. 结束试用时先清空 `p2pTrialDevices` 并保持全局关闭。等家庭端撤销、清空旧凭据并同步确认后，再停用专用组网服务、启动项及新增的 Nginx 路径。授权状态、安装身份和备份任务保留。单独停止协调服务不能代替撤销。

## 所有者和用户操作

1. 东看看首次连接或设置选择「个人账号」。下载器打开云备份的「家庭 NAS」配置。核对 VPS 地址，输入同一账号、密码和必要的动态口令，给设备起易辨认的名称。无需导入文件、扫码或填写家庭密码。家庭端离线时稍后点「刷新家庭授权」。
2. 东看看在首页选择家庭短视频、合集或家庭视频。VPS 视频库单独选择，尚未发布不影响家庭入口。在任一手机 App 的个人账号页用指定读写账号登录，打开「管理家庭设备」，核对指纹后选择下载器并确认「允许备份」。验证超过五分钟时重新登录同一账号。授权本机后等待家庭端确认并自动刷新，操作其他安装则在目标设备上刷新。切换绑定身份保留指纹和地址，清除旧写权并轮换组网凭据。
3. 在下载器刷新授权，只读测试目录，选择目标、库和备份范围，预览后确认开始。登录、授权和测试都不会启动上传。个人身份与原手动 WebDAV 不自动合并。原手动配置、历史和队列在确认前保持原归属，重新选择目标须单独确认。结果不明先回读，禁止直接重发或改投 VPS。
4. 收回备份权可停止后续写入。设备遗失时直接撤销该安装，等待「已撤销」。家庭端失联或组网未确认会显示「撤销中」。退出个人账号仅清除此应用的自动登录，尝试注销家庭会话。离线时远端会话按期失效。重新登录同一站点复用本安装身份，重装后重新登记，不能继承旧写权。手动授权和已下载副本需要另行管理。

## 回退

先备份两端配置、授权库和凭据状态。将 VPS 的 `issuing` 设为 false 并重启，停止新登录、登记、签发和授予备份权，暂时保留控制通道与所有者管理会话。按指纹撤销测试安装，等待两端完成回执和凭据清理。未确认时保留清单、数据库与重试能力。核对旧链接不能继续读取，旧密码和队列未被替换。退出客户端个人账号，检查原手动入口和 VPS 播放、备份、历史与恢复记录。最后撤掉两条新增路由，停用两个独立进程。不要还原过期授权库、删除业务目录或回滚播放列表。

## 家庭短视频播放列表

仅家庭端可选。保持 VPS 登录、原网盘和协调服务不变。家庭网关复用既有私网 HTTPS、个人安装会话和撤销机制，不新增端口。播放列表存在家庭 SSD 的私有目录。文件系统禁止普通媒体共享及 WebDAV 访问此目录。

1. 从可信来源核对原站点、空间、正式数据库和快照。确认所有原设备已停止向原列表写入。切换前若已变化，使用新快照和新的输出目录重新验证。
2. 随家庭程序部署同版本的 `playlist_db.py`、`playlists.py`，以及 `server/blitzwatch-server/` 下的 `model.py`、`store.py`、`backup.py` 至 `app/watch/`。程序和依赖只读。离线运行下方命令，源与目标站点均使用服务配置的值，目标站点为家庭网关地址。库目录是已发布的 `BlitzDownloader/v1/<库标识>`。父目录须为已存在的私有目录，输出目标不得存在。
3. 在新目录复查数据库、最新快照和原快照的作品次序及回执。将验证过的数据副本置于隔离环境内的 `/state/playlists`，仅网关 UID 可读写。先备份原程序、配置和状态，再给家庭私有配置增加下方示例中的 `playlists`。仅绑定核实过的个人数字账号，布尔值表示可否编辑，同一映射的账号共享一个 personal 空间。省略账号即拒绝访问。启用后如果数据库丢失，启动时拒绝自动创建空库。
4. 仅重启家庭网关。核对私网探测、无会话拒绝、授权列表读取、媒体分段与原账号控制通道。异常时恢复原程序和配置并仅重启该网关，保留所有新库、待办与快照，不回滚设备授权或修改媒体盘。撤去配置即可关闭家庭接口。
5. 家庭设备通过 `/nas-access/v1/watch-api/v1/libraries/<库标识>/` 使用 access、snapshot、changes 和 operations。仅允许东看看个人会话。签名包括原始路径和查询串，操作还签入实际 JSON 正文，最大 4 MiB。设备编辑不能改变媒体权限。每 10 秒检查一次备份，首笔变更满 30 秒后合并导出，保留最新和 30 天的每日快照。SSD 上的同盘快照无法抵御整盘损坏。

```sh
umask 077
python3 -B playlist_db.py "$SOURCE_SNAPSHOT" "$SOURCE_SITE" "$SOURCE_SCOPE" "$LIBRARY_DIR" "$HOME_SITE" "$NEW_PRIVATE_DIR"
```

```json
{"playlists":{"libraryId":"demo","directory":"/state/playlists","accounts":{"4":true}}}
```
