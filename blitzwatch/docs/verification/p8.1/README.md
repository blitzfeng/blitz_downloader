# 东看看 P8.1 · 局域网扫码配置 Debug 验收

[进度](../../progress.md) · [本次规范](../../../../openspec/changes/archive/2026-12-26-blitzwatch-device-pairing/specs/blitzwatch-device-pairing/spec.md) · [实施记录](../../../../openspec/changes/archive/2026-12-26-blitzwatch-device-pairing/verification.md) · [协议](../../api-contract.md) · [使用说明](../../sync.md)

2026-12-26。基线 `513ba73`，首交 `0a1f55a`，退修 `a8145aa`。主会话从 `ad7493c` 建立独立候选，集成到 `8fb0cf6`。本机 Debug 工程验收通过，下载器既有 Lint 错误单列。测试使用 1 台模拟器、2 个应用进程、0 台真实设备。

## 审查结论

| 维度 | 核对结果 |
| --- | --- |
| 完整性 | 18/18 项任务，5 条需求、15 个场景。扫码、局域网、身份、存储均有自动化证据或明确的替身边界 |
| 正确性 | [扫码入口](../../../../app/src/main/java/com/blitz/downloader/cloud/PairingActivity.kt)与[最小投影](../../../../app/src/main/java/com/blitz/downloader/cloud/PairingSource.kt)区分完整配置和仅有测试账号。复核代理前缀、非默认端口、未知映射、独立账号及密码不能复用、撤销读取与重复帧 |
| 正确性 | [协调器](../../../../core/pairing/src/main/java/com/blitzfeng/core/pairing/PairingCoordinator.kt)与[消息](../../../../core/pairing/src/main/java/com/blitzfeng/core/pairing/Wire.kt)检查版本、字节数、私网路由、证书、一次性、双方确认、180 秒边界与断线。保存回执不确定时不重发 |
| 正确性 | [接收页面](../../../src/main/java/com/blitzfeng/blitzwatch/ui/ReceiveScreen.kt)与[连接仓库](../../../src/main/java/com/blitzfeng/blitzwatch/data/connection/CloudConnectionRepository.kt)独立验证身份、发布和完整索引，另探测列表权限。多库目标核对、取消切换、目标缺失、保存失败与旧代回调复测通过 |
| 设计一致性 | 两款应用独立安装，共用 `:core:pairing`。仅下载器申请可选相机，东看看独立保管连接。未改媒体 v1、数据库、备份格式或服务。未引入常驻监听 |

## 退修和独立复现

1. 初交在编码前就把配置标为已发。主会话用含中文和 JSON 转义的合成输入复现，正文 16385 字节导致手机退出就绪状态。退修后[独立回环用例](PairingAcceptance.kt)连续两次超限，仍可在同一会话改为恰好 16384 字节，只接收一次并返回保存成功。界面测试另验证超限后清空密码。
2. 接收端允许手机后原先隐藏了核对信息。复测等待发送时仍有设备名和六位数字，重复允许无效，倒计时未重置。
3. 扫码前的配置读取移到 IO，区分未配置与读取失败。模拟阻塞、重复点击、取消、迟到回调，旧读取不能再申请权限。
4. 权限结果先返回时等待页面真正恢复。合成生命周期覆盖拒绝、重复、停止与销毁，未调用真实相机。新增依赖改用现有版本目录。

## 构建与主机复测

首次标准构建通过项目声明的依赖仓库补齐本机 CameraX 等缓存，最终候选使用标准离线命令，无需实施记录中的临时 Maven 目录。独立用例用[单独的初始化脚本](acceptance.gradle)临时加入测试源，在常规单测之前执行。

```sh
./gradlew --offline --max-workers=3 -PrecoveryValidation=true :app:assembleDebug :app:assembleDebugAndroidTest :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest
# 先留存隔离包及测试包，普通构建会覆盖 app 的同名输出。
./gradlew --offline --max-workers=3 -I blitzwatch/docs/verification/p8.1/acceptance.gradle :core:pairing:testDebugUnitTest --tests com.blitzfeng.core.pairing.PairingAcceptance
./gradlew --offline --max-workers=3 :app:assembleDebug :blitzwatch:assembleDebug :app:testDebugUnitTest :blitzwatch:testDebugUnitTest :core:pairing:testDebugUnitTest :core:cloud-contract:test :core:designsystem:testDebugUnitTest :core:pairing:lintDebug :core:designsystem:lintDebug :blitzwatch:lintDebug
./gradlew --offline --max-workers=3 :app:lintDebug
```

- 常规 JVM 合计 556/556，下载器 425、东看看 99、配对 15、云协议 16、设计系统 1，无跳过。独立边界复测 1/1 单列。两个普通 Debug 包签名证书一致。相机及自动对焦均为可选，东看看不申请相机权限。
- 东看看 Lint 0 错误，保留 OldTargetApi 警告。设计系统无问题。配对模块 0 错误，有 1 条 CustomX509TrustManager 警告。[实现](../../../../core/pairing/src/main/java/com/blitzfeng/core/pairing/Tls.kt)仅用于本连接，核对单张临时证书的有效期、固定叶证书摘要、IP、签名与端点，未修改全局或 OpenList 信任。证书与地址不匹配用例拒绝连接。
- **下载器 lintDebug 仍返回非零。** 对照合入前 `ad7493c` 和集成版的 XML，按规则、文件、行号及消息逐条比较，原有 32 个错误完全一致。资源读取 13、API 兼容 12、通知权限 4、布局 tint 3。警告从 210 到 209，提示均为 5。未屏蔽规则。验收依据为本次无新增错误，既有问题留待下载器专项处理。

## 设备复测

仅对飞行模式 WatchP61（API 34，720×1600，320 dpi）执行，固定 `adb -s emulator-5586`。安装前检查名称和飞行模式。下载器仅安装 `com.blitz.downloader.recoveryvalidation` 和对应测试包，普通下载器未安装。东看看测试 APK 对应的主包与留存的普通 Debug 文件逐字节一致。

1. 按实施记录传入 `-e p81 true`，先启动东看看 `ConnectionScreenTest#twoProcessesPairOverLoopback`，再启动隔离下载器 `PairingDeviceTest#sendOverLoopback`。两个进程经测试桥传递像素，实际二维码解码后仅走 127.0.0.1 临时 TLS。发送确认由测试驱动，接收端实际操作 Compose 核对、登录、选库和保存，对模拟 OpenList 完成验证、加密保存和建库。两端回执断言均通过。
2. 隔离下载器执行 `PairingScreenTest`、`CloudPanelTest`、`CloudConnectionTest`，覆盖表单、权限状态、备份队列和加密连接回填。首轮和单项复测中“继续备份”触发系统通知许可请求，Compose 暂时找不到界面。仅给隔离包临时授予 POST_NOTIFICATIONS 后重跑 7/7。已撤销并核验通知、相机权限均未授予。该测试未验证弹窗本身。
3. 按 [P7.2 步骤](../p7.2/README.md)提供回环端口及临时证书单跑 `PlaylistSyncTest`，12/12。移除本轮转发并停止临时服务。其余东看看测试使用 AndroidJUnitRunner 的 `-e notClass com.blitzfeng.blitzwatch.PlaylistSyncTest,com.blitzfeng.blitzwatch.ConnectionScreenTest#twoProcessesPairOverLoopback`，134/134。
4. 按类与方法去重后合计 155 项，东看看 147、下载器 8。无跳过。首轮、排查重跑和实施会话的数量不重复计入。

## 失效样例

组件截图使用不可解析的二维码、固定演示数字或空密码。下载器各尺寸的两种系统外观保持相同浅色，12 个文件共 9 种画面。实际会话页面启用防截图保护，未导出活动码。

| 应用与窗口（dp） | 浅色系统 | 深色系统 |
| --- | --- | --- |
| 下载器 320×640，1.6 倍字 | [查看](p81-send-320-false.png) | [查看](p81-send-320-true.png) |
| 下载器 360×800 | [查看](p81-send-360-false.png) | [查看](p81-send-360-true.png) |
| 下载器 800×360 | [查看](p81-send-800-false.png) | [查看](p81-send-800-true.png) |
| 东看看 320×640，1.6 倍字 | [查看](p81-watch-320-false.png) | [查看](p81-watch-320-true.png) |
| 东看看 360×800 | [查看](p81-watch-360-false.png) | [查看](p81-watch-360-true.png) |
| 东看看 1024×600 | [查看](p81-watch-1024-false.png) | [查看](p81-watch-1024-true.png) |

## 本机交付与边界

普通 Debug APK 位于仓库根 `build/blitzwatch-p8.1/`，不入库。

| 文件 | SHA-256 |
| --- | --- |
| `BlitzWatch-P8.1-debug.apk` | `8882dc6d82619e0cdaa040b28263fe89ff1e08dbbd00990c62bbfd03e9969cb5` |
| `BlitzDownloader-P8.1-debug.apk` | `34b8d45c75c2baea05808e97e276eec95abc69a31f85819109feb730b2e8b47a` |

本机测试不能证明实际相机预览与光学扫码、系统相机授权弹窗、双真机热点及隔离、设备时钟偏差、实车方向与休眠、系统读屏或实际输入法行为。未接入真实网盘、账号、个人媒体或真实局域网配对。未部署、推送或构建 Release。
