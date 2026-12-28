# 东看看列表服务 · P7.1

独立的单站点、单进程服务。仅需 Python 3.10+ 标准库和 SQLite（P7.1 验证环境为 Python 3.14.6、SQLite 3.53.4）。从本目录执行。P9.2a 已完成[只读部署](deploy/README.md)和[站点验收](../../blitzwatch/docs/verification/p9.2a/README.md)。下文为通用手册，示例中的前缀和写权限不能直接套用到当前站点。

## 本机复测和 P7.2 接入

```sh
python3 -B -m unittest -v
python3 -B -m unittest -v test_server.Suite.test_http_examples test_server.Suite.test_restore
python3 -B -m unittest -v test_server.Suite.test_cli_protect_backup test_server.Suite.test_disjoint_moves test_server.Suite.test_epoch_snapshot
```

测试自动建立随机回环端口上的身份替身和列表服务，使用临时文件、合成双端及可控 UTC 时钟。无需登录。可直接将 [16 组 HTTP 请求响应](http-v1.json) 用作 P7.2 的模拟数据。文件中 `phone`、`car` 仅为替身选择器。真实请求由客户端在内存添加当前登录的原始 Authorization。不要记录该值或把它放入 URL。HTTP 客户端负责 Host 和按 UTF-8 字节计算的 Content-Length。响应统一为 application/json，Cache-Control 为 no-store。

[公共 v1 契约](../../blitzwatch/docs/api-contract.md)下的具体约定如下。

1. 先 GET `/files/watch-api/v1/libraries/demo/access`，对照站点、已验证账号、libraryId、spaceId、generation 及 canEdit。backup 的 pending、failed 和 savedAt 分别表示待导出、最近尝试失败和最近成功快照的 UTC 毫秒时间（无则 null）。head 只供比较。
2. 初次 GET 同一库的 `/snapshot`。同一事务替换该空间已确认状态和 cursor，单独保留本机待办。按 manual、playlistId 排序。deletedAt 非空为回收站，截止点为该值加 2592000000 毫秒。冲突副本的 conflictOf 指向原表。各端恢复后自动离线保持关闭。
   每份快照和增量中的完整列表都带非负整数 deletionEpoch。新建和独立冲突副本从 0 开始，原表每次从活动状态变为删除时加一。普通编辑、恢复及重复投递均不增加。即使错过中间所有增量，也能比较同一 ID 的已确认周期。周期变化时清掉旧的自动离线和快加目标。换代后先核对快照与本地依据，不能只凭表 ID 或 version 沿用旧开关。清除标记只表示移除，不携带完整列表。
3. 按 P5 sequence 逐条 POST `/operations`。只传样例字段，format 为整数 1，UUID 用小写带连字符形式。创建显式带 baseVersion=null，其他操作使用确认过的正整数。name、manual 未用时可省略或为 null，arguments 必传。名称去首尾空白后精确比较。作品 ID 原样保留，名称和 ID 拒绝空白值、控制字符和带协议分隔符的地址。
4. 新关系使用本次 operationId，身份由 videoId 和 relation 共同确定。edit 或 clean 移除旧关系的 ordinal 为 null，位置有变化的幸存项也要带上。undo 插回用新关系。所有目标位置同时生效，从零连续，未列项位置保持。append 只交新增项。双端重排先对齐共同幸存关系，再逐位置合并。ABCD 中分别交换 AB 与 CD，两种到达顺序均得到 BADC。同一位置被改成不同关系时保留冲突副本。样例按序覆盖九类操作、删除快照、改名冲突及副本。
5. 确认 outcome 为 applied、unchanged 或 conflict。前两者也需核对实际关系，尤其是两端同时加同一作品时以服务保留的关系为准。冲突用 conflictId 定位副本。确认的 version 属于原表。离线链只在确认基础吻合后填下一条 baseVersion，分叉或关系不明时保留待办。首次发送后冻结业务参数，丢响应按原操作重发，禁止将回执当成拉取游标。
6. 从最后已应用的 cursor 请求 `/changes?generation=…&after=…&limit=50`，limit 为 1–100。按 sequence 连续应用完整 playlist 或清除标记 `{"sequence":12,"purged":"00000000-0000-4000-8000-000000000001","version":11}`，整页和 next 同事务提交。hasMore 为 true 时继续。空页例如 `{"generation":"g","changes":[],"next":12,"hasMore":false}`。清除只移除共享列表记录，设备文件和播放队列由本机管理。

错误正文只有 code，例如 `{"code":"resync_required"}`。

| HTTP | code | 客户端处理 |
| --- | --- | --- |
| 400 / 413 | invalid_request / too_large | 检查格式、参数、位置和大小，单请求上限 4 MiB，不支持分块请求体 |
| 401 / 403 | login_required / forbidden | 分别重新验证登录或检查授权，保留待办 |
| 409 | resync_required | 代次、基础或游标不可用，重检授权和快照，禁止直接跨空间或换代补交 |
| 409 | name_taken / playlist_exists / operation_mismatch | 提示改名、核对表身份或核对冻结请求 |
| 410 | expired | 刷新回收站，不能恢复 |
| 503 | identity_unavailable / unavailable | 身份源或本服务暂不可用，保留本机结果，稍后重试 |

## 配置和托管

- 参考 [配置样例](config.example.json)。只给专用低权限用户本机数据库父目录及专属备份根的读写权限（目录 0700，文件 0600）。配置只读，代码目录不可写。两个目录必须分离，均放在媒体 v1 外。仅用受信、区分大小写、支持原子改名的备份目录，挂载根须由运维预先准备并检查挂载状态。使用本地 SQLite，禁止多个实例共享同一库。
- prefix 为客户端站点路径前缀，根站点填空串。upstream 为固定的可信 HTTPS 地址或回环 IP 的 HTTP 地址，可带独立上游前缀，均不带尾斜杠。服务只拼接 /api/me，不跟重定向。上游 I/O 超时 3 秒，正文上限 64 KiB，请求连接 I/O 超时 5 秒。仅接受业务 code=200、正整数 id、role=0、disabled=false，网盘权限不参与列表授权。
- 每个普通账号和库仅允许一条绑定，库和空间标识限 1–80 位 ASCII 字母、数字、下划线及短横线。每次请求重读 bindings，原子替换配置即可对后续请求撤权或改绑到启动时已有空间。新增空间须停服后显式初始化，其余配置变动需重启。配置不可读时拒绝访问。换站点使用独立库和备份根。
- SQLite 模式和列表备份格式均为 2，包含 deletionEpoch。未发布的模式 1 和格式 1 不能推断历史删除次数，拒绝直接打开或恢复。HTTP 仍为 v1，P5 操作 format 仍为 1。建议 systemd 单实例托管，设置 User=blitzwatch、UMask=0077、WorkingDirectory=/opt/blitzwatch、ExecStart=/usr/bin/python3 -B /opt/blitzwatch/server.py /etc/blitzwatch.json serve、Restart=on-failure、NoNewPrivileges=yes，挂载就绪后启动。监控进程和授权 access 的 HTTP 状态、备份状态、磁盘余量，禁止采集凭据或请求正文。
- 仅在同域 HTTPS 反代后使用，保留路径前缀，限制并发、请求速率和超时。示意片段如下，反代层也应关闭包含 URI、凭据或正文的诊断采集，超限响应映射为相同 JSON。

```nginx
location ^~ /files/watch-api/ {
    access_log off;
    client_max_body_size 4m;
    client_body_timeout 5s;
    proxy_read_timeout 15s;
    proxy_set_header Authorization $http_authorization;
    proxy_pass http://127.0.0.1:8765;
    error_page 413 = @watch_large;
}
location @watch_large {
    default_type application/json;
    return 413 '{"code":"too_large"}';
}
```

## 首装和重启

1. 仅全新部署时，确认数据库路径不存在、备份根已挂载、每个新空间的目录不存在或为空，运行一次 `python3 -B server.py /etc/blitzwatch.json init`。运行账户需要写入数据库父目录。不要预建空文件，也不要把 init 放进托管重启流程。
2. 首次启动和日常重启均使用 `python3 -B server.py /etc/blitzwatch.json serve`。缺库、零字节、未知模式、站点不符或缺少配置中的空间时退出。先核对路径、权限和挂载，再按需恢复。不要在数据丢失时运行 init。
3. 已有库增配新空间时，停服并保留现库，更新 bindings，再运行一次 init 和 serve。init 仅补建经确认没有备份的缺失空间，保留原有空间及代次。缺失空间已有备份时拒绝初始化，需选择可信的全套快照恢复。没有待初始化空间时 init 也会退出并报错。

## 备份、恢复和回退

每 10 秒检查一次，首笔未导出修改满 30 秒合并导出。每空间目录 `<backup>/<libraryId>/<spaceId>/` 下维护 latest.json 和 UTC 每日首次成功落盘的 YYYY-MM-DD.json，保留今天及前 29 天。失败保留待办并重试。快照只包含范围、站点摘要、版本、列表状态、清除标记及回执与业务摘要。SHA-256 用于检查损坏，不能证明来源。限制备份访问，另存可信异机副本。

1. 隔离写入，停服并保留原配置、可执行版本、数据库和已有快照。只有在现库完好时才手工导出。若源库已丢失或损坏，直接进入第 2 步。以下按配置样例的单空间演示。

```sh
python3 -B server.py /etc/blitzwatch.json export
```

手工导出以 SQLite 只读模式打开源库，预检全部配置空间和备份后才开始写文件。到期清除只反映在导出内容，命令退出码表示成败，不修改源库及 access 的后台备份状态。自动和手工导出都核对原 latest（缺少时核对最近一份每日历史），若原快照损坏、站点或空间不符、head 倒退或原有回执缺失、不同，则拒绝覆盖该空间。各文件独立原子替换，多个空间之间没有文件系统事务。恢复到较早时间点时须选独立的空备份根，保留现有备份以便核对。

2. 选择可信恢复点，每个配置空间恰好一个文件，可用同日历史替换 latest。恢复到不存在的新路径，父目录需可写，支持硬链接。命令失败时保留原库和快照，检查权限、范围、时间、格式和完整性。

```sh
python3 -B server.py /etc/blitzwatch.json restore --output /var/lib/blitzwatch/recovered.db /mnt/watch-backup/demo/family/latest.json
```

3. 用隔离配置指向新库及独立备份根，核对各空间快照、成员顺序、回收截止点、冲突和权限。恢复生成新代次，保留导出当时的单表版本、删除周期和回执，过滤已过期列表，不导入历史增量或旧基础。验证通过后停服切换配置，再允许客户端重取快照并核对待办。只在确认业务操作完全一致后使用新代次核对已有回执。快照之后的编辑可能丢失。
4. 若尚未开放写入且核验失败，停用新库并切回保留的原服务和原库。若已开放写入，先冻结并另存新增内容，再经恢复入口换代，避免回退后沿用旧游标。单独撤掉列表路由不会修改 OpenList、媒体或 Android 数据。

正常运行每空间最多保留最近 1000 条增量，过期清除还会截断至该表最后一条旧变更。落后客户端重取快照。活动表及未到期表保留逐版本完整状态供三方合并，回执和防复活标记长期保存。大表频繁修改会增加磁盘和整页内存开销。事务串行执行，面向小规模共享，未做生产容量验证。
