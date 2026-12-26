# P8.1 手机扫码配置复测

2026-12-26，独立工作树分支 `bw/p8-1-device-pairing`，基准 `513ba73af38e3a0d2a998c390b3c9ffaab2505c8`。仅 Debug。未部署、推送、归档或连接真实网盘。

## 首轮构建与单测（0a1f55a）

本机 Gradle 离线索引未命中 CameraX 等已缓存依赖。在 `/private/tmp/bw81-209f` 用 `cache.py` 将 Gradle 缓存的 POM、模块信息和二进制链接成临时 Maven 目录，`offline.gradle` 仅在复测时加入该目录。未修改工程仓库、下载依赖或提交缓存。已有完整标准缓存的环境可去掉 `-I`。本次日志在同目录的 `apks5`、`watch6`、`finalbuild`。复测先安装隔离包，再构建普通下载器，避免相同输出路径相互覆盖。

```sh
D=/private/tmp/bw81-209f
./gradlew --offline -I "$D/offline.gradle" -PrecoveryValidation=true \
  :app:assembleDebug :app:assembleDebugAndroidTest :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest
# 此处执行下节指定设备安装和测试
./gradlew --offline -I "$D/offline.gradle" :app:assembleDebug :blitzwatch:assembleDebug \
  :core:pairing:testDebugUnitTest :core:cloud-contract:test :core:designsystem:testDebugUnitTest \
  :app:testDebugUnitTest :blitzwatch:testDebugUnitTest :core:pairing:lintDebug \
  :core:designsystem:lintDebug :app:lintDebug :blitzwatch:lintDebug --continue
```

两款应用及定向测试包均构建成功。普通包位于 `app/build/outputs/apk/debug/app-debug.apk` 和 `blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk`。单测按各模块 `build/test-results` XML 汇总，553 项通过，无失败或跳过。

| 模块 | 通过 | 证据 |
| --- | ---: | --- |
| core:pairing | 14 | PairingTest，含 100 组随机 QR 位图、相机亮度平面、严格 JSON、地址与真实回环 TLS |
| app | 423 | PairingSourceTest 和原下载器套件，含 WebDAV、发布、恢复等合成测试 |
| blitzwatch | 99 | ConnectionRepositoryTest、ConnectionEditorTest、OpenListApiTest、CloudMediaResolverTest、PlaylistApiTest 及本机资料、列表、观看、离线套件 |
| core:cloud-contract | 16 | JVM v1 合约 |
| core:designsystem | 1 | Debug 单测 |

**下载器 lint 未通过**。上面的组合命令最终非零，仅 `:app:lintDebug` 失败，详见 `app/build/reports/lint-results-debug.txt`。32 个错误均指向相对基准未改动的 12 个文件，含通知权限 4、API 兼容 12、Compose 资源取值 13、布局 tint 3。未修改这些文件或屏蔽检查。东看看、配对与设计系统 lintDebug 通过。首轮配对有两个版本目录建议和一个自定义信任管理器警告。该管理器仅用于本次 TLS 客户端，核对叶证书有效期、固定 DER 摘要、IP SAN 和自签名，并启用 HTTPS 端点识别。未修改系统或 OpenList 信任策略。

## 专用模拟器

仅一台 WatchP61，两个独立进程。先以 `lsof -nP -iTCP:5586 -iTCP:5587` 确认均空闲，再执行以下启动命令。每一次安装和 instrumentation 前均通过本机 `$D/check` 中的 `verifyDevice` 核验 AVD 名称与飞行模式，未清数据或使用端口映射。

```sh
ANDROID_AVD_HOME=/private/tmp/bw61-accept-avd "$ANDROID_HOME/emulator/emulator" -avd WatchP61 \
  -port 5586 -no-window -no-audio -no-snapshot -no-boot-anim
# 另一个终端，项目根目录
D=/private/tmp/bw81-209f
source "$D/check"
# device 总是 adb -s emulator-5586，checked 每次先做以下两个断言
test "$(device emu avd name | head -1 | tr -d '\r')" = WatchP61
test "$(device shell settings get global airplane_mode_on | tr -d '\r')" = 1
installPair
runWatch 'ConnectionScreenTest#twoProcessesPairOverLoopback' >"$D/recv" & worker=$!
sleep 2
runSender 'PairingDeviceTest#sendOverLoopback'
wait "$worker"
runWatch 'PairingScreenTest,com.blitzfeng.blitzwatch.ConnectionScreenTest#manualLoginSelectionSaveRestartExpiredSessionAndSwitch,com.blitzfeng.blitzwatch.LibraryScreenTest#correctRejectedRestoreFromSettings,com.blitzfeng.blitzwatch.LibraryScreenTest#syncLayoutsConflictAndReturn'
runWatch 'ConnectionScreenTest#cancelPairedSwitchPreservesEncryptedConnection,com.blitzfeng.blitzwatch.ConnectionScreenTest#missingPairedTargetNeverSelectsOtherPublication'
runSender 'PairingScreenTest,com.blitz.downloader.cloud.CloudPanelTest#disabledBeforeConfirmation'
checked emu kill
```

`installPair` 对两模块 `build/outputs/apk/{debug,androidTest/debug}` 的应用和测试 APK 分别执行 `checked install -r`。两个运行函数均用 `checked shell am instrument -w -e p81 true -e class`。东看看类前缀为 `com.blitzfeng.blitzwatch.`，目标为 `com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner`。下载器类前缀为 `com.blitz.downloader.cloud.`，目标为 `com.blitz.downloader.recoveryvalidation.test/com.blitz.downloader.RecoveryValidationRunner`。仅安装下载器隔离包。已关闭本次启动的模拟器，确认端口释放。

**13 个不同设备测试均通过**。东看看 9，下载器 4。日志 `finalwatch` 6、`extra` 2、`finalapp` 3，另有收发 2 项修复后连续 3 轮通过，见 `receive-1…3` 和 `sender-1…3`。早期手动登录测试因入口文案重复匹配超时，调整说明后原断言通过。跨进程有一轮合成码未识别，改为强化定位并增加完整图采样后复测通过。

## 场景与替身边界

- 1.1–2.3 两应用运行依赖指向公共模块，沿用既有签名配置。二维码严格校验版本、字段、长度与私网数字地址。测试注入单调时钟覆盖 179999 / 180000 毫秒。合成路由覆盖同网段、热点、无可用接口、歧义、网络变化及非直连拒绝。真实回环覆盖错误 pin、目标、凭据、截断、空握手、抢占、乱序、重复提交、拒绝、存储失败、断线和回执丢失。设备刷新及暂停使旧会话失效，恢复前台不自动重启。没有跨进程恢复旧票据的持久化路径。
- 3.1–3.4 下载器实际入口、返回、备份禁用态、独立输入组件和密码语义均定向测试。权限首次申请分支、拒绝、无相机、重复帧、非法码与释放通过 ScanGate 和决策函数替身测试。只有完整配置可投影，确认时在 CloudStore 锁内重读，排除同名账号和相同备份密码。未知 WebDAV 映射要求明确输入。发送后无确定回执提示核对设备，不重发。
- 4.1–4.4 设备测试覆盖离线入口、手动回退、原手动多库登录与重建、配对单库确认、拒绝切换和目标缺失。真实连接仓库通过独立登录、只读身份和索引校验后单独探测列表权限。在写锁内复核代次与配对资格，沿用 Keystore 原子保存，成功才调用既有 activate。单测覆盖失效、写权限、损坏、未发布、列表读写或只读、拒绝、未部署、超时、过时代次和失败写入。原库文件、观看点和待办隔离由既有仓库测试及 P7.2 状态回归覆盖，未做带真实媒体的迁移。
- 5.1 下载器测试用合成 Config 调用实际 PairingSource、ZXing 和发送协调器。仅测试桥在 127.0.0.1:48581 传递合成像素。Debug LoopbackFixture 将展示地址替换成私网样例供严格解析，随后只连接 127.0.0.1 临时端口。真实 TLS、双方核对状态、配置帧与回执跨进程。手机确认由测试驱动。接收端走真实 Compose 按钮、连接仓库、加密存储及建库，OkHttp 拦截模拟 OpenList，独立测试库。未连接实际列表服务，列表授权与同步另由协议单测和 P7.2 定向用例验证。
- 5.2 两端敏感页面禁止截图，密码不进可恢复状态、Intent 或备份。检查新增源码、合并清单和本次配对相关标签日志，未发现原始帧或凭据输出。截图仅取隔离组件，二维码凭据固定无效并断言不可解析，发送表单截图为空。12 张 PNG 位于 `/private/tmp/bw81-209f/screens/`，不入库。360×800、320×640（1.6 倍字体），东看看 1024×600、下载器 800×360，均测日夜、滚动和语义，下载器同尺寸日夜图摘要一致。输入框点击与合成文本输入通过，未人工操作 TalkBack 或实车输入法。
- 5.3–5.4 仅上述定向用例，未执行 connected 聚合任务。执行 `openspec validate blitzwatch-device-pairing --strict`、`git diff --check`、`git diff --cached --check` 并核对清单。交主会话复核。

## 待实测

真机系统权限弹窗、CameraX 实际预览与光学扫码、双物理设备、不同热点主机和客户端、热点隔离、厂商接口命名、VPN 与多网切换、时钟偏差对临时证书有效性的影响，以及实车旋转、休眠、输入法和无障碍读屏均未实测。没有访问真实账号、服务或媒体。仅合成路由和回环结果不能证明真实热点可达。

## 退修定向复测（基于 0a1f55a）

本轮仅复测退回项和相关路径。首轮的 553 项 JVM、13 项设备测试与下列数字分开统计。主会话已复核下载器基线的 32 个 lint 错误，本轮没有屏蔽或改动这些文件，完整集成回归由主会话执行。

- **发送边界**　配置先用实际帧编码器做 JSON 转义、严格 UTF-8 编码和 16384 字节上限校验，成功后才占用发送资格并复用同一份字节。路由、会话、输出流检查通过并即将写帧时才开始按结果未知处理。回环测试在同一连接拒绝 16385 字节、转义膨胀、多字节和非法代理字符，双方仍停在就绪和等待状态。接收端读到的第一帧配置是纠正后的 16384 字节正文，仅提交一次并成功回执。丢回执测试仍返回 UNKNOWN。下载器真实表单配合回环会话输入 3000 个需 JSON 转义的字符，断言尚未发送、密码清空且按钮禁用，重新输入后同一连接收到正确配置。
- **同步核对**　接收端允许后沿用原设备名、六位数及创建时间。两条设备回环用例在手机 ready 后、提交前核对接收页显示与发送端完全一致，允许按钮已消失。单测另验证重复允许无效，经过 42 秒后仍只剩 138 秒。
- **扫码前读取及权限**　CloudStore 构造、读锁、解密、投影及发送前复核在 IO 执行。测试验证读线程与回调线程分离，配置缺失与 Keystore 异常分开，阻塞时重复启动、撤销、旧结果晚到均不触发旧回调。权限通过 DefaultLifecycleObserver 的 ON_RESUME 与权限回调共同驱动。用 LifecycleRegistry 合成权限先返回再恢复、重复返回、拒绝、停止前已有结果、停止后迟到、销毁后迟到。测试只记录消费结果，不调用相机。真实系统权限弹窗和光学扫码仍待真机验证。
- **版本与校验**　CameraX 1.4.2、ZXing 3.3.3、协程 1.9.0 统一使用版本目录。两端普通 Debug 和隔离测试包均构建通过。配对 lintDebug 零错误，仅保留上文的 CustomX509TrustManager 警告。初次编译发现接收端缺少新增发送状态的穷举分支，补齐后重新构建通过。OpenSpec 严格校验和 Git 差异检查通过。

使用上文临时离线仓库与设备校验函数，专用 WatchP61 启动前两端口均空闲。仅安装下载器隔离变体和东看看 Debug 及相应测试包。每次安装与测试前核对名称和飞行模式。已关闭本轮模拟器并确认端口释放，无新增映射或截图。

```sh
D=/private/tmp/bw81-209f
./gradlew --offline -I "$D/offline.gradle" -PrecoveryValidation=true \
  :app:assembleDebug :app:assembleDebugAndroidTest :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest
source "$D/check"
installPair
runSender 'PairingScreenTest#permissionBeforeResumeDenialAndLateResults,com.blitz.downloader.cloud.PairingScreenTest#oversizedFormClearsPasswordAndCanCorrectInSameSession,com.blitz.downloader.cloud.PairingScreenTest#entranceAndReturn'
runWatch 'ConnectionScreenTest#cancelPairedSwitchPreservesEncryptedConnection,com.blitzfeng.blitzwatch.ConnectionScreenTest#missingPairedTargetNeverSelectsOtherPublication'
runWatch 'ConnectionScreenTest#twoProcessesPairOverLoopback' >"$D/review-recv" & worker=$!
sleep 2
runSender 'PairingDeviceTest#sendOverLoopback'
wait "$worker"
checked emu kill
./gradlew --offline -I "$D/offline.gradle" :core:pairing:testDebugUnitTest \
  :app:testDebugUnitTest --tests '*PairingSourceTest' :app:assembleDebug :blitzwatch:assembleDebug \
  :core:pairing:lintDebug --continue
openspec validate blitzwatch-device-pairing --strict
git diff --check
git diff --cached --check
```

本轮 JVM **20 项通过**（配对 15、下载器 5），设备 **7 项通过**（下载器 3、东看看 2、跨进程收发各 1）。本机日志在 `/private/tmp/bw81-209f/` 的 `review-final-apks`、`review-final`、`review-app`、`review-watch`、`review-recv`、`review-send`。配对单测在首次定向命令已执行，最终命令按相同输入复用其测试结果。真实网盘、真实局域网、真机和实车边界与首轮一致。
