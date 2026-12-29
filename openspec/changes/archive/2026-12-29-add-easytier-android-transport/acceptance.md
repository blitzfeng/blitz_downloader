# Android 家庭 NAS 通道验收记录

## 范围与证据

测试对象为隔离验证包。仅使用合成 AI 视频和家庭只读账号。参见[构建、手机回传与 WAN 采样](../../../../tools/nas-probe/README.md)及[验证代码](../../../../app/src/nasProbe/java/com/blitz/downloader/probe/)。同一次测试的代理日志、手机链路、媒体请求和模型成功结果应分别核实。不同轮次的证据不能拼成一次完整验收。

| 规范 | 实现与验证 | 结果及限制 |
|---|---|---|
| 独立于系统 VPN 的家庭通道 | Tunnel、Probe、JNI 选网，双节点模拟与手机 1.1、1.5 | VPN 保持时两种客户端都有直连记录。v2rayNG 指定移动网曾返回 EPERM。拒绝时不修改 VPN |
| 家庭目标与数据隔离 | ReadOnlyNas 的 TLS、来源、方法与两段 Range 校验 | 在手机读到首段和中段 206。验证包独立应用 ID，无生产任务入口。没有对真实盘或 VPS 做写入和破坏性故障注入 |
| AI 视频分析与 NAS 并行验收 | AiTest、Probe 和手机并发记录 | OpenAI 上传、分析、清理与 QUIC 重叠已观测。实际出口单独判定。Gemini 和 Vertex AI 依用户要求暂缓 |
| 本机记忆验证配置 | ProbeSettings、模拟器和覆盖安装 | 密文恢复、篡改拒绝及清除有记录。未把验证包凭据迁入生产应用 |
| 双栈家庭链路诊断 | PathStats 和双栈对照 | 关闭 VPN 时 IPv6 成功。v2rayNG 开启 IPv6 的两轮分别为 IPv4、超时，增加 IPv6 优先后仍为 IPv4。Clash Meta 允许应用绕过并选择移动网后实测 IPv6 |
| 可配置的持续读取测速 | ReadMeter、SpeedControls 与 1.6 路由器对照 | 双路每段 2 MiB 读取 256 MiB 用时 57.16 秒，平均 37.57 Mbps。上限属于这次测试预算，尚未验证整片播放 |

## 复现与判定

1. 关闭独立 EasyTier，保留系统 VPN 和移动数据，将验证包纳入代理范围。导入本机专用配置，使用家庭只读账号。仅在已有授权且有额度时调用 OpenAI。
2. 分别做仅 AI、仅 NAS、同时验证。记录每组开始时间、VPN 是否持续、目标服务、模型结果、临时文件清理、地址族、直连与 QUIC、两次 206、重叠字节。核对同期代理应用连接记录中目标域名与命中的代理策略，只记录判定，省略账号、节点、IP 和密钥。
3. v2rayNG 跟随系统分流时 1.1 并发耗时 18.473 秒，重叠涉及 17.50 MiB。1.0 的 16.772 秒出现在 NAS 选网失败的同一轮，缺少独立 AI 基线。Clash Meta 指定移动网时 1.5 的 IPv6 建连用时 3.027 秒，AI 用时 18.898 秒，重叠涉及 45 MiB。两次并发均清理成功，重叠按有交集的完整段计。
4. 故障回归使用本地模拟。核对上传成功后分析失败或取消仍尝试清理，清理失败有提示。分别中断一路，另一条已开始的请求须独立结束。预检不通过时跳过尚未开始的付费请求。取消后重试不得复用上轮结果。

## 回归结果

在同步 master 至 aff7133 后执行以下命令。隔离 APK 构建成功，ProbeTest 20 项和 ProbeLifecycleTest 8 项全部通过，无跳过。v2 签名、独立应用 ID、ARM64 JNI 摘要和验证入口均已核对。本轮在只读 Android 14 ARM64 模拟器 BlitzProbe 复跑 NativeSmoke 全部 6 项，通过加密配置、重复启停、选网与系统分流、IPv6 双节点及视频抽帧测试。普通构建基线另有下载器 425 项、东看看 105 项单元测试通过。

```sh
./gradlew --offline -PnasProbe=true :app:testDebugUnitTest --tests 'com.blitz.downloader.probe.*' :app:assembleDebug
```

- [生命周期测试](../../../../app/src/nasProbeTest/java/com/blitz/downloader/probe/ProbeLifecycleTest.kt)用本地响应验证真实上传体、过期参数和删除 ID。模型失败或取消仍会在取得 ID 后请求删除。删除未确认会保留原始故障并单独提示。同步上传取消后需等待返回，未取得 ID 时无法主动删除，上传时请求一小时过期。
- [双端点测试](../../../../app/src/nasProbeTest/java/com/blitz/downloader/probe/ProbeTest.kt)用两台本地模拟 TLS 服务并发执行 WebDAV HEAD 与家庭 GET。家庭关闭后前者仍完成，未向任一站点提交写请求。验证包没有主包数据库和生产任务入口，本轮未用真实凭据检查线上队列或磁盘。
- 旧 2.2、5.5 和 5.8 需要按同一次运行核实。v2rayNG 的 IPv6 并发条件未达成，不能依据 Clash Meta 结果补签。

## 归档时的验收结论

原 27 项中完成 24 项。2026-12-29 将以下三项转入 [add-easytier-android-core](../../add-easytier-android-core/tasks.md)，原始结论保留，后续复测单独记录。

| 原任务 | 归档时的结论 | 后续任务 |
|---|---|---|
| 2.2 | v2rayNG 下有 OpenAI 并发成功记录，尚缺独立基线、应用代理范围与同期出口证据 | 3.1 |
| 5.5 | v2rayNG 开启 IPv6 后实测为 IPv4 或超时，未达成 IPv6 媒体与 AI 并发 | 3.2 |
| 5.8 | Clash Meta 下有 IPv6 并发记录，实际 AI 代理出口未核实 | 3.3 |
