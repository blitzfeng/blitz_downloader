# 下载器的 AI 请求与家庭 NAS 分流

[隔离验证包及实测记录](../tools/nas-probe/README.md)已覆盖 Android 无 TUN、双栈 P2P、QUIC 和 OpenAI 并发。v2rayNG 跟随系统分流时观察到并发成功，双栈对照仍走 IPv4 或超时。Clash Meta 允许应用绕过并指定移动网络时观察到 IPv6 并发。系统 VPN 在线不能证明模型请求的代理出口。下文记录生产接入前的代码调研和设计边界。

## 决策

让下载器留在 v2rayNG 的代理范围内，沿用当前 AI 出口。只有明确选择家庭 NAS 的连接才使用专用传输。首个验证版本采用无 TUN 的 EasyTier 和固定目标 TCP 转发，启用 QUIC 代理。首轮只读验证期间保留机械盘只读保护。当前机械盘已恢复读写，播放器继续使用只读账号。

### 个人账号与手动配置

使用[个人账号](../server/nas-access/README.md)时，每个应用安装实例独立登记，由服务下发家庭站点、虚拟地址和设备凭据。当前独立网关使用 HTTPS 5246，外网通过同站点 WSS 协调，媒体仍要求家庭 P2P。车机只读，设备管理与备份授权在手机端办理。退出个人账号可恢复手动配置。

以下为手动配置流程。

[共享模块](../core/nas-transport/)负责家庭站点、组网参数、连接复用和取消。应用分别保管各自的业务凭据。仅填写家庭 HTTPS 的域名和 5245 端口，示例为 `https://nas.example.org:5245/`。示例域名与下文示例地址不指向实际设备。

| 应用 | 入口 | 账号和路径 |
|---|---|---|
| 下载器 | 设置 → 网盘备份与恢复 → 家庭 NAS | 专用账号使用 `/dav/`，全盘普通账号固定使用 `/dav/BlitzDownloader/`。先只读检查，确认后才发布 |
| 东看看 | 首页 → 合集或家庭视频 → 配置家庭 NAS，也可从设置进入 | 只读账号，站点根不带 `/dav/`。通过 OpenList 的 `refresh=false` 和同源签名访问索引和媒体 |

在家可以只配置局域网。外网在各应用中分别导入本机 EasyTier 家庭模板。默认验证包、下载器和东看看分别使用虚拟网段尾号 8、9、10。手机、车机或多台设备同时使用相同应用时，额外设备需要选择未使用的尾号，避免地址碰撞。指定移动网络需要当前 VPN 允许单独选网。仅限 Wi-Fi 的任务在实际承载不明时不应继续。

### 车机组网启动排查

2026-12-30 的[实车记录](../blitzwatch/docs/verification/car-nas/README.md)显示，Android 10、内核 4.14.117 的车机即使报告「回环网卡绑定受限（1）」，也能通过手动配置建立家庭 IPv6 直连并通过 QUIC 预检。整合版在「个人账号」页也显示这项本机自检。个人授权的实际状态以该页的授权及连接提示为准。

在「家庭 NAS」中打开「允许外网组网」，初次排查关闭「指定移动网络」，停车后点「保存并测试」。热点和车载移动网络若都在本机启动阶段失败，先查看错误类别和端口自检结果。此阶段无需填写视频库账号。

- EasyTier 2.7.2 的实例启动错误会触发实例关闭。此时没有完整的连接事件列表，不能从事件数判断协调节点是否收到过数据。客户端会结束等待并显示脱敏的失败阶段。
- [东看看通用版](../tools/nas-probe/README.md#东看看通用版)在手动配置和个人账号页显示回环检测结果。标准模式保持 EasyTier 原有行为。只有绑定 lo 明确返回 EPERM 或 EACCES 时，回环 TCP 转发才跳过自动网卡绑定。此时显示「已启用车机兼容」，可继续测试。切换车机布局不会触发网络策略切换。
- 仅当已检测到上述回环限制、首次实例尚未出现对端、同时明确识别到本机 UDP 监听被拒，东看看才会销毁该实例，以空监听列表重试一次。选网失败、端口占用和连接超时不会触发该重试。两次尝试共用 210 秒上限，保持原选网策略、加密、仅 P2P、QUIC 和 HTTPS 校验要求。
- 启动失败的端口自检只在本机临时绑定 IPv4 UDP 和监听回环 TCP，随即关闭。自检正常仅表示基础套接字操作可用，不能证明 EasyTier 所需的所有系统调用都成功或外网可达。

### 本地回归与设备验收

仓库已包含 Android ARM64 原生库和许可，默认构建会校验并打包。Windows 与 macOS 的打包命令及原生库来源见[组网构建说明](../tools/nas-probe/README.md#日常构建)。在仓库根目录构建并检查两个应用。

```sh
./gradlew -PnasNative=true :core:nas-transport:testDebugUnitTest :app:testDebugUnitTest :blitzwatch:testDebugUnitTest :app:assembleDebug :blitzwatch:assembleDebug
python3 tools/nas-probe/check-apks.py --app app/build/outputs/apk/debug/app-debug.apk --watch blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
```

使用 `-PnasNative=false` 构建仅局域网版本时，校验脚本加 `--lan-only`。每次构建共用输出目录，分发前重新核对变体。清除东看看的家庭配置会一并清除本机家庭登录令牌。下载器的备份授权、暂停与清除由目标面板独立管理。

| 验收项目 | 已有证据 | 尚需验证 |
|---|---|---|
| [共享连接](../openspec/changes/add-easytier-android-core/tasks.md) | 本地 TLS、目标限制、取消及复用测试，模拟器加密存储与验证包双节点收发 | 两应用同时运行时的节点与切网行为。分别记录 v2rayNG、Clash Meta 的实际代理出口与同一时段的 IPv6 并发结果 |
| [家庭备份](../openspec/changes/add-home-nas-backup/tasks.md) | 模拟 WebDAV 测试条件写入、回读、取消与目标隔离 | 已验证家庭 WebDAV 小文件写入与回读，仍需真机验证首次发布、增量、断网恢复和 VPS 隔离 |
| [家庭播放](../openspec/changes/add-home-nas-playback/tasks.md) | 本地索引、顺序与并发读取测试和模拟器导航回归通过。2026-12-29 用户确认东看看在开启 VPN 的移动网络下真机体验验收通过，未采集量化指标 | 家庭 Wi-Fi 下确认局域网直连，检查整片播放、首帧等待、拖动和卡顿。硬盘从待机唤醒的样本单列 |

首播先读 256 KiB，跳读先读 512 KiB，随后双路各预取 2 MiB。分段数据含当前消费块最多约 6 MiB，播放器解码缓冲单独计算。若服务未返回版本标识，同大小替换且未更新索引的文件仅靠 Range 无法辨别，整理后应重新发布索引。

### 接入前的调用路径

下表的下载器路径均相对于 [下载器源码](../app/src/main/java/com/blitz/downloader)。当前依赖见 [app/build.gradle.kts](../app/build.gradle.kts)，主要使用 Retrofit 2.9 和 OkHttp 4.12。

| 业务 | 代码入口 | 接入时保留的行为 |
|---|---|---|
| AI 标签建议 | [AiTagSuggestionRepository](../app/src/main/java/com/blitz/downloader/data/AiTagSuggestionRepository.kt) 读取配置、本地抽帧和去重，[OrderedLlmProviders](../app/src/main/java/com/blitz/downloader/llm/OrderedLlmProviders.kt) 按顺序尝试服务 | 普通分析主要提交封面和关键帧。连接测试仅测首个服务，验收时逐个指定服务并记录实际成功者，防止回退掩盖故障 |
| Gemini 和 Vertex AI | [AiConnectionConfig](../app/src/main/java/com/blitz/downloader/config/AiConnectionConfig.kt) 生成完整 URL，[GeminiProvider](../app/src/main/java/com/blitz/downloader/llm/providers/GeminiProvider.kt) 共用协议 | 保留 generativelanguage.googleapis.com 和 aiplatform.googleapis.com 的系统网络、DNS 及原有超时 |
| OpenAI | [OpenAiProvider](../app/src/main/java/com/blitz/downloader/llm/providers/OpenAiProvider.kt) 调用 Responses，[OpenAiFiles](../app/src/main/java/com/blitz/downloader/data/OpenAiFiles.kt) 单独上传、查询和删除文件，[ThresholdVideoProtocol](../app/src/main/java/com/blitz/downloader/llm/providers/ThresholdVideoProtocol.kt) 单独提交视频分析 | api.openai.com 的请求分散于多个客户端。验收同时覆盖图片、文件生命周期和视频分析。保留原授权与重试策略 |
| 抖音 | api/DouyinApiClient.kt 使用 Retrofit 和 OkHttp，download/BatchDownloadCoordinator.kt 及 fragment/SingleDownloadFragment.kt 使用 HttpURLConnection 下载 | 保持现状。是否走代理由用户现有网络规则决定，不承诺国内流量已自动直连 |
| 备份与恢复 | [BlitzApp.cloudClient](../app/src/main/java/com/blitz/downloader/BlitzApp.kt) 创建 [WebDav](../app/src/main/java/com/blitz/downloader/cloud/WebDav.kt)，调用方含 CloudWork、CloudActivity、CloudIntegrity、VideoHistory、VideoStorage、CloudVideo 和 MediaExportManager | 复用现有 Builder 注入点。保留 HTTPS、禁止重定向、分池上传、条件 PUT、回读校验和取消机制 |
| 东看看 | [OpenListApi](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/data/connection/OpenListApi.kt) 使用站点地址和 refresh=false，[VideoLink](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/data/connection/VideoStream.kt) 派生 Range 客户端 | 后续共享传输组件。保留站点校验和签名地址约束。下载器 WebDAV 使用 /dav/，东看看使用站点根路径 |

### 设计依据与边界

1. **选择目标**。以家庭配置标识和严格匹配的 HTTPS 主机、端口及路径授权路由。以示例地址说明，保存的 WebDAV 地址始终为 `https://nas.example.org:5245/dav/`。Account.destination() 根据根 URL 和用户名计算，Config.destination 还包含库编号。局域网和隧道切换不能改变这些值，避免改变历史、恢复或断点的归属。CloudStore 当前只有一份活动配置和一份测试账号。首轮探测不调用 testAndRemember，不改现有目标。双目标并发备份需要另外隔离配置、队列、版本和本地日志。
2. **先探测局域网**。仅在适合的本地网络，探测当前家庭网关的 5245 端口，使用原域名做 TLS 校验，再检查 OpenList 公共响应。先不发凭据。仅凭 Wi-Fi、SSID 或同一网段无法确认在家。错误证书绝不放行。禁止自动把账号发送给陌生网关、第三方代理或其他站点。
3. **外网走组网**。使用 Android 共享模块 `:core:nas-transport`。用 EasyTier 原生库启动 no_tun、enable_quic_proxy，沿用家庭网络已有的仅 P2P、禁中继策略。每台设备、每个同时运行的实例使用独立节点身份与虚拟地址。仅绑定 IPv4 回环空闲端口，固定转发到 10.10.20.1:5245，禁止任意目标代理。运行期配置由用户导入，组网密钥使用 Android Keystore 保护，不打包进 APK，不写日志。回环端口其他本机应用也可能访问，缩短其生命周期，服务端始终要求鉴权。
4. **保留 HTTPS 身份**。家庭专用 OkHttp Builder 禁用显式 HTTP 代理，限定目标域名。原请求 URL、Host、SNI、证书链和主机名校验不变。可通过专用 DNS 和原始 SocketFactory 将连接映射到局域网或回环端口。DNS 只能改地址，动态端口需要在原始 socket 连接阶段映射，不能把 URL 改为 localhost。验证 OkHttp 4.12 的无参 createSocket、连接取消、超时和 TLS 包装。禁止全局替换 DNS、代理、SocketFactory 或绑定下载器整个进程。
5. **管理连接生命周期**。cloudClient 可能在 Compose remember 中同步构造，禁止在构造时阻塞启动隧道。网络操作开始前在 IO 协程取得可释放的连接句柄。按目标、网络和实例代次隔离连接池，同一传输批次共享一条隧道。前台 Worker、恢复、导出和播放器关闭时释放引用。切网后取消旧调用并清理派生上传池，按现有历史和摘要校验恢复，不能自动重放不确定的 PUT。保留 CloudWork 的 Wi-Fi、充电、暂停条件和 CloudVideo 的移动流量确认。按实际承载网络复核 Wi-Fi 限制，无法判断时暂停受限任务。
6. **验证 VPN 共存**。无 TUN 不占用 Android VPN 槽位。OkHttp 的 Proxy.NO_PROXY 只处理应用层代理，不能控制 EasyTier 原生 UDP 和 TCP。先核实选定 JNI 版本能否在建连前对底层套接字选网，以及第三方 VPN 是否允许。只给协调服务器配置直连不足以覆盖地址动态变化的 P2P 对端。若 VPN 不允许单独选网，优先验证独立安装、独立 UID 的组网辅助应用，仅对该应用配置允许的分流，下载器继续使用 VPN。同包独立进程不能实现按应用分流。系统强制 VPN 时尊重限制，明确提示不可直连，不关闭用户 VPN。
7. **诊断可见**。区分 VPN 路由就绪、协调机已连接、家庭 P2P 已建立、代理类型、TLS 验证及 WebDAV 授权。直连未建立时有界等待、取消和手动重试，禁止静默改走 VPS 中继。QUIC 启用不保证打洞成功。仅记录耗时、传输字节数和错误类别。

### 最小验收

| 场景 | 判定 |
|---|---|
| 模拟双端点 | 用已有 MockWebServer 和 okhttp-tls 验证原域名校验、错误证书拒绝、跨站重定向拒绝、NAS 与 AI 的授权头隔离、目标身份稳定 |
| 在家及外部 Wi-Fi、移动网络，分别开关 v2rayNG | 同一设备同时分析测试素材和只读访问 NAS。代理日志确认 AI 沿用原出口，路由器确认外网数据连接为 P2P 且实际代理类型为 Quic，局域网不启动隧道 |
| 只读 NAS | 经授权的目录 PROPFIND 及视频起点、中段 Range 返回正确状态与范围。现有 WebDav.probe() 可能写 blitz-probe-v1.txt，不能用于只读验收。测试全程不改 CloudStore |
| 切网、VPN 禁止直连、直连超时 | AI 可独立运行，不主动改系统网络。NAS 有清晰失败原因，不泄露凭据，不绕过仅 Wi-Fi 限制 |
| 后续可写目标 | 另行授权后在独立可写测试目录验证建目录、三路上传、回读、断点恢复及断网时重复提交防护。不要为了测试解除机械盘保护 |

参考 [家庭媒体存储规划](home-media-storage.md)、[备份与恢复](cloud-backup.md)、[Android VPN 网络选择](https://developer.android.com/develop/connectivity/vpn)、[EasyTier 端口转发](https://easytier.cn/guide/network/port-forward.html) 和 [QUIC 代理](https://www.easytier.cn/guide/network/kcp-proxy.html)。
