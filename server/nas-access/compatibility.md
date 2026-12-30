# 独立入网凭据兼容记录

本次对照基线为 d9afbc4 和工作区车机补丁。版本来自[组网验证记录](../../tools/nas-probe/README.md)、本机实际二进制和构建源码。下表为最初的隔离验证基线。后续现场验证另见本文的实际站点和手机试用记录。

| 环境 | 版本和接口 | 证据与限制 |
|---|---|---|
| 家庭 EasyTier | 2.7.2，管理节点需要安全模式、凭据持久化和本机 credential generate/list/revoke | 已有版本记录，生产启用状态及撤权未复测 |
| VPS 协调 | 2.7.2，UDP 协调，需与安全模式节点兼容 | 已有版本记录，实际安全模式、对端身份和凭据传播待联调 |
| 手机 ARM64 JNI | 2.7.2，SHA-256 前缀 850f7f41659d | 本机摘要与构建脚本一致，ARM64 模拟器实测独立凭据，未在手机真机验证 |
| 车机 ARM64 JNI | 2.7.2 加回环补丁，SHA-256 前缀 a358de481999 | 本机摘要与车机脚本一致，未在实车验证独立凭据 |
| 隔离 Mac ARM64 | 官方 2.7.2-2d5d1c9e-20261223 | 归档 SHA-256 为 03f862277038030a58b875c2d091a3933727669bc1ad1ec77dda90bd15ccf9ab，已核对 CLI 帮助 |

2.7.2 源码 easytier-core/src/config/toml.rs 的凭据模式以 network_identity 有网络名、无 network_secret、secure_mode.enabled 开启为条件，local_private_key 接收独立凭据。CLI 可指定 credential-id、ttl 和 reusable。管理 RPC 仅在受限本机使用。现有安卓手动模板要求共享密钥，自动模式需要独立的构造路径。未通过端到端验证前禁止开启自动外网。

## 回环实验

在 macOS ARM64 执行 `python3 server/nas-access/probe.py build/nas-et/easytier-macos-aarch64`。管理节点和两个客户端均为上述 2.7.2。配置仅写入私有临时目录，TCP 监听、管理端口及 STUN 目标均为回环，不使用 TUN、UPnP 或真实站点。管理端观察如下。

| 操作 | 可见测试客户端 |
|---|---|
| 分别发放两份独立凭据 | 1、2 |
| 停止 1 后重启 | 2，随后 1、2 |
| 重启管理节点并恢复凭据文件 | 1、2 |
| 撤销 1 | 2 |
| 1 使用原凭据重启，连续 20 次间隔 0.5 秒检查 | 始终只有 2 |
| 重新启动 2 | 2 |

这项结果覆盖本地 CLI 的持久化、断线、撤销和重新加入，不代表 Android JNI 或公网 UDP 打洞验收。

## 家庭服务候选环境

Mac 本机常在线服务候选，非路由器硬件。以临时自签测试证书、独立目录、受控上游和 2 MiB 合成数据运行 `test_gateway.py`。8 个并发请求各取 256 KiB，包含开头和中段，逐字节比对均为 206。首次整套 7 组测试进程 ru_maxrss 为 88,440,832 字节（包含测试数据、Python、上游替身与 TLS）。PROPFIND 未写文件，断开 PUT 响应后回读一致，重复条件写为 412，越界写、删除、复制会话和已撤销链接均被拒绝。未对实际家庭路由器的性能作推断。

## 本地验收记录

基线 `d9afbc4`，保留工作区原有车机、手机原生库差异。测试仅读写隔离配置、合成账号和临时目录，使用独立的 Android 14 ARM64 只读模拟器。未接入生产站点、手机或车机。

| 验证 | 结果 |
|---|---|
| 服务端 | `server/nas-access` 下执行 `python -B -m unittest -v`，12 项通过。覆盖模板生成与启动、身份拒绝、并发登记、重放、版本、授予和撤回备份、单独撤销、离线重试、清单过期、目录范围、条件写入、Range 和回退 |
| CLI | `python probe.py <2.7.2目录> --adapter` 用真实 CLI 测试签发、重复撤销和双节点，兼容空清单省略字段 |
| Android Debug | `./gradlew :core:nas-transport:testDebugUnitTest :app:testDebugUnitTest :blitzwatch:testDebugUnitTest :app:assembleDebug :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :core:nas-transport:assembleDebugAndroidTest`，共享层 28 项、下载器 438 项、东看看 126 项通过，两个应用均构建成功 |
| 手机 JNI | 共享模块 Debug 测试包 `DeviceCredentialTest` 1 项通过。在模拟器进程内经真实 JNI 管理 RPC 动态生成独立凭据，回环 UDP 加入、固定目标传输合成字节、撤销后断开，原配置重启后连续 5 秒未能重连 |
| Android 与双服务互通 | 测试模拟器端口 5584，安装共享层 Debug 测试包，将 SDK 的 adb 设为 `ADB`，在本目录执行 `python -B android_probe.py`。默认构建和 `-PnasNative=false` 各 2 项通过。测试证书仅注入测试客户端，真实 Keystore 签名解封、TLS、登录、重复登记、配置重读、取消晚到响应、错误设备和版本、损坏密文、切换身份、媒体取址及 206、按授权 PUT 和退出。双服务使用真实代码，上游及入网签发为替身，ADB 回环转发代替真实家庭链路 |
| 东看看 | Debug 测试包 `NasHomeNavigationTest`、`PairingScreenTest` 共 12 项通过。手机与车机尺寸、横竖屏、大字、键盘、重建、返回及配对监听。空 VPS 库及不同身份历史隔离另有单测 |
| 下载器 | `./gradlew -PrecoveryValidation=true :app:assembleDebug :app:assembleDebugAndroidTest`，只在独立验证包使用 RecoveryValidationRunner。BackupPolicyDeviceTest、CloudPanelTest、CloudConnectionTest 共 7 项，HomeVideoHistoryTest、CloudQueueTest、CloudReleaseTest、CloudDeviceTest 共 9 项通过。首轮系统通知弹窗挡住操作、模拟网络未通过系统验证导致队列等待，恢复测试环境后按组重跑通过。使用合成数据对照手动配置、旧任务继续、恢复、释放和历史，未改动生产包或用户数据 |
| 隐私 | 核查应用和服务日志路径，隔离模拟器 main 日志中未检出入网密钥字段、Authorization、X-Proof、vpsToken 或签名链接特征。账号存储使用 noBackupFilesDir 和 Keystore，两个应用原有备份策略保留。登录输入不参与状态保存，编辑期间禁止窗口截图，重建后草稿为空。日志抽检不覆盖生产反代 |
| 隔离回退 | 测试中关闭新签发，拒绝登录和续领，撤销后等双回执、验证旧会话失效，关闭测试网关和控制端，原上游接口仍返回 200，未写新文件。Android 测试检查原手动入口、账号选择、VPS 队列与历史保留 |

## 实际站点试部署

2026-12-30 在用户授权下部署。未启用自动外网，未更换原有网盘账号、访问入口、组网或播放列表配置。实际环境与上方初始隔离验证分开记录。

- VPS 使用独立 systemd 用户、SQLite 和 Nginx 路由。新登录服务仅绑定 VPS 唯一符合只读要求的普通账号。管理页、旧公开设置接口均返回 200，匿名管理请求被拒绝。家庭 Agent 主动同步，抽检时最近同步距检查 0 至 3 秒。
- 家庭 OpenList 直接占用 5245。新增 5246 仅绑定局域网，在独立运行目录内降权执行。按客户端的网关地址映射验证两个端口的 HTTPS，公开探测均为 200，新网关无会话访问返回 401。Mac 默认网络下直接按域名访问两个端口均未通过 TLS，使用实际网关地址和原域名校验证书通过。未停用原服务。
- NAS 本机使用新增只读服务账号抽查真实索引、短视频完成标记、目录及封面。三类视频和封面按实际签名路径读取开头与中段各 1 KiB 均为 206。专用备份账号根为 /BlitzDownloader，PROPFIND 为 207。在该根使用一个随机临时文件，条件创建为 201、回读一致、第二次创建为 412，保留首份字节并已清理临时文件。未发布用户备份。以上为上游实测，不代表三端登录与播放已经验收。
- Android 个人模式新增 5246 后，三个模块 Debug 测试分别为 29、438、126 项通过。用 `-PnasCarDebug=true :blitzwatch:assembleDebug :core:nas-transport:assembleDebugAndroidTest` 构建车机 Debug，另以默认 Debug 构建手机和下载器。三个安装包签名验证通过，包内 JNI 分别与相应原生库摘要一致。两种 JNI 均在 Android 14 ARM64 模拟器通过 DeviceCredentialTest 和独立 5246 的双服务互通、加密存储测试。无实机连接。
- 现有家庭节点与协调节点为 2.7.2，手动网络使用共享身份，家庭规则仅允许 5245。未对该网络执行切换或重启。实际家庭端到 VPS 的独立 UDP 11011 测试未收到回包，未修改防火墙。后续先确认独立协调入口，再验证 Android 接入、凭据单独撤销和家庭网关的来源限制。

## 两个手机安装的外网试用

2026-12-30 在原手动网络之外部署独立的安全模式网络。家庭端和客户端通过现有 HTTPS 站点固定 WSS 路径联系回环协调进程，固定对端公钥。回环测试中合法凭据可以加入，错误的协调公钥无法入网。家庭服务在 chroot 内以低权限通过回环 CLI 生成、列出、撤销测试凭据，撤销后列表为空。原手动节点和 5245 未切换。

- 同一账号的东看看和下载器已在手机登录并取得家庭端登记回执。只允许这两个安装 ID 试用外网，已确认两份密文独立且有效。未授予备份写权。全局 P2P 保持关闭。
- VPS 上另起临时客户端模拟外网设备，仅使用短时测试凭据。协调连接为 WSS，到家庭端的路由为 P2P UDP，固定的 /32 映射只指向网关 5246。经本机转发校验家庭站点域名和证书，通过公开探测取得 HTTP 200，并在持有连接时观测到 Connected 的 QUIC 条目。测试未传送用户媒体。撤销后客户端曾短暂保留旧路由，实际 TLS 探测失败，随后路由消失。重启测试客户端使用旧凭据无法恢复连接。
- 新手机包分别通过签名检查，下载地址抽查 HTTP 206。三个 Android 模块共 594 项单元测试通过，服务端 14 项测试通过。未更换车机包。

## 手机所有者管理验证

新版服务端 17 项测试和 Android 三模块 594 项单元测试通过。Android 14 ARM64 专用模拟器通过 PersonalAccessTest 和 NasVaultTest。使用隔离 HTTPS 服务和合成身份，下载器从只读身份切换至指定读写所有者，保持相同设备与地址，检查本机及另一台播放器的权限，给本机授权后刷新并完成条件写入。两个手机包与上一版签名一致。此项未使用真实账号密码。

实际 VPS 已绑定用户指定的唯一普通读写账号，保留原只读账号和两个安装的试用资格。更新后两个安装均有家庭回执、独立有效的密文，未自动授权备份。公网旧管理页与旧权限接口均返回 404，新接口匿名请求返回 401。两个新包的公开链接均通过分段下载检查。该轮尚未验证真实所有者登录。

2026-12-31 补充验收。用户确认三端个人账号登录，手机与车机的家庭播放、列表编辑及离线重试通过。VPS 只读核对确认所有者的下载器备份权限已开启且家庭端回执代次一致。家庭盘已发布第 2 版，新增 4 部作品。详见[个人账号验收](../../openspec/changes/add-home-nas-account-access/tasks.md)和[备份验收](../../openspec/changes/add-home-nas-backup/tasks.md#真机与模拟器验收记录)。

## 尚待现场验收

2026-12-30 更新见[东看看车机整合记录](../../blitzwatch/docs/verification/car-nas/README.md)。原车机手动模板已在实车确认 IPv6 直连和 QUIC 预检。整合版在模拟器上分别验证 5245 和 5246 的独立凭据转发与撤销。东看看 1.0.1 已合并为[通用版](../../tools/nas-probe/README.md#东看看通用版)，复测当前 JNI 用 `-PnasWatchTest=true :core:nas-transport:assembleWatchAndroidTest`。早期车机专用构建命令仅作历史记录。

仍需在三端全新安装上验证同一账号的完整流程，核实独立凭据下的外网 P2P、网络切换、系统 VPN 和 AI 出口，并验证真实跨账号隔离。在线、失联两次车机撤销按[部署清单](README.md)执行。暂不将模拟器结果记为实机通过。

加 --adapter 的探针使用家庭 Agent 的真实 CLI 适配器，验证了签发、清单核对及重复撤销，包含空列表省略字段的情况。跨端测试使用替身，不替代真实网络验收。
