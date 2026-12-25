# 东看看 P1.1 · OpenList 连接验收

[进度](../../progress.md) · [手动配置](../../sync.md) · [提案](../../../../openspec/changes/archive/2026-12-25-blitzwatch-openlist-connection/proposal.md) · [实施记录](../../../../openspec/changes/archive/2026-12-25-blitzwatch-openlist-connection/verification.md)

基线 `6005f4b`，独立交付 `71138a6`，已快进集成本地 `master`。本次验收覆盖 A17、A25 的连接部分，限于手动登录、验证公开发布、保存授权和切换范围。P1.1 已于 2026-12-25 归档。

## 主会话复核结论

| 维度 | 结果 |
| --- | --- |
| 完整性 | `spec-driven` 四份规划材料齐全，16/16 项任务完成，6 条需求均有实现。活动变更与 9 份正式规范通过严格校验 |
| 正确性 | 17 个场景均有对应证据。JVM 共 473 项，设备套件共 18 项，另跑两阶段跨进程恢复 |
| 一致性 | 沿用 Compose、BlitzTheme、现有设置组件和公共 v1 校验。生产网盘请求限制在登录、身份、目录、取址和同源公开文件读取。临时地址与凭据不进入普通偏好 |

**结论**　工程验收通过，可进入归档。无阻塞问题。真实站点、实体手机与实车的验证范围见文末。

## 场景与证据

下表按[规范](../../../../openspec/changes/archive/2026-12-25-blitzwatch-openlist-connection/specs/blitzwatch-openlist-connection/spec.md)顺序覆盖 17 个场景。行号以交付提交为准。主代码在 [data/connection](../../../src/main/java/com/blitzfeng/blitzwatch/data/connection) 与 [ui](../../../src/main/java/com/blitzfeng/blitzwatch/ui)，测试在 [JVM](../../../src/test/java/com/blitzfeng/blitzwatch/data/connection) 与 [Android](../../../src/androidTest/java/com/blitzfeng/blitzwatch)。

| 需求与场景 | 主要实现 | 验证依据 |
| --- | --- | --- |
| 双端手动连接（2）进入与返回，库可读但列表未接入 | `WatchNavigation.kt`、`ConnectionScreen.kt:65–230` | `ConnectionScreenTest` 覆盖首页及设置进入、重建、草稿清除、密码遮蔽、列表状态、禁止提前保存和 4 种窗口的两种主题 |
| 限定站点与身份（3）代理前缀、不可信站点、账号不合适 | `Site.kt:33`、`OpenListApi.kt:25–51`、`OpenListHttp.kt:15` | `OpenListApiTest:15–79` 本地 TLS 站点验证端口与前缀、登录和授权头、错误证书与重定向、账号权限、超时与取消 |
| 库发现（4）单库、多库、无发布、发现中断 | `CloudMediaResolver.kt:33–90`、`ConnectionEditor.kt:86–124` | `CloudMediaResolverTest:80–164` 和 `ConnectionEditorTest:45`，跨页后才判定单库，多库未选前无索引请求，拒绝重复、缺页和中断 |
| 公开读取（3）签名过期、错地址与坏索引、回退与临时故障 | `Site.kt:46`、`OpenListApi.kt:60–74`、`CloudMediaResolver.kt:92` | `CloudMediaResolverTest:37–79、145 起`，确认文件请求无授权头、仅重取一次、拒绝私有路径、只有确定损坏才尝试旧发布。使用公共 v1 原始样例 |
| 本机保存（2）离线重启、失效重登 | `ConnectionStore.kt:29`、`CloudConnectionRepository.kt:34–62` | `KeystoreConnectionTest:33` 核对密文变化、密钥不可导出、写失败及损坏恢复。`ConnectionRepositoryTest:33` 拒绝身份变化，设备验证重启 |
| 换库隔离（3）编辑与竞争、取消或切换、写入失败 | `ConnectionEditor.kt:64–177`、`CloudConnectionRepository.kt:64` | `ConnectionEditorTest:61、78、115`，`ConnectionRepositoryTest:51` 和 `ConnectionScreenTest` 验证改身份清空密码、迟到回包、重复保存、确认及旧配置保留 |

## 复核中修正的内容

- 完成标记可能包含大量附件引用。原实现的 2 MiB 上限已按[网页端读取约定](../../catalog-capacity.md)调整为单独的 16 MiB，并加入大标记回归。展示索引仍依据声明字节数和原有上限校验。
- 修改站点或账号时清空密码并撤销保存资格。换库确认显示目标站点、账号与库。
- 车机竖屏改为单栏，结果和按钮靠下。横屏双栏保留。多库自动化测试使用标题精确匹配，避免与选择提示重复命中。


## 测试环境与复测

2026-12-24，Windows、JBR 17，专用 Android 14 模拟器 WatchP11 全程保持飞行模式。主机使用本地 HTTPS 模拟站点，设备通过进程内响应和合成账号验证，未访问个人网盘。设备测试前核对 AVD 名及序列号，安装和运行命令见[交接记录](../../../../openspec/changes/archive/2026-12-25-blitzwatch-openlist-connection/verification.md)。

- 主会话从交付工作树 Debug 包核对以下界面，已安装 APK 的 SHA-256 前缀为 `54A4DA77`。主工作区重新构建的 Debug 包 SHA-256 为 `7588EA178F04A19C06FBABA2FEBDBA81BFD72F6CFBACBF64594369E1CF8ABA57`，重新安装后独立跑过 16 项东看看测试和 2 项公共组件测试。
- 在完整套件之外，主会话另跑同一用例的 `p11Restart=write` 与 `read` 两阶段。用合成响应保存并切换到第二个库，再强制停止进程。新进程复用测试专用的加密记录，恢复第二个库、无已同步字样、零次索引读取。第二阶段清理测试记录。这不验证真实网盘令牌有效期，也不代表视频已离线可播。
- Release 为未签名构建。清单禁用应用备份及明文流量，DEX 和资源检查未发现模拟服务类、测试端点或 Debug 样片。东看看 Lint 为 0 错误，遗留 1 条 `OldTargetApi`，公共设计系统无问题。

| 窗口 | 浅色 | 深色 | 核对结果 |
| --- | --- | --- | --- |
| 手机 360 × 800 dp，320 dpi | [浅色](phone-light.png) | [深色](phone-dark.png) | [键盘打开并滚动](phone-ime.png)后密码、结果和两个按钮均可达 |
| 车机竖屏 720 × 1100 dp，160 dpi | [浅色](car-light.png) | [深色](car-dark.png) | 结果和按钮位于下方，底部避开系统栏 |
| 车机横屏 1024 × 660 dp，160 dpi | [浅色](land-light.png) | [深色](land-dark.png) | 模拟器固定用户方向，扣除系统栏仍能自动选择车机双栏，左侧登录，右下操作 |

独立会话另测 1024 × 600 dp 横屏和 320 × 640 dp 强制车机、1.6 倍字体。首次横屏截图处在系统转向阶段，已在锁定模拟器方向后按实际宽高重新检查。以上均为模拟器结果。


## 联合回归

| 范围 | 主工作区结果 |
| --- | --- |
| 东看看 | Debug、Release 及 Android 测试包构建通过，36 项 JVM 和 16 项 Android 测试通过 |
| 公共模块 | v1 协议 16 项 JVM，设计系统 1 项 JVM 和 2 项 Android 测试通过 |
| 下载器 | 独立输出目录构建 Debug，420 项 JVM 测试通过。仅统计本轮生成的 XML |

首次联合执行时，下载器 `:app:kspDebugKotlin` 报 Room 自动迁移文件已存在，同时另一个输出文件消失。保留原输出，用独立的 Gradle 项目缓存和下载器输出目录重跑，无需改动下载器源码或数据库。以下为本轮复测方式，Gradle 初始化脚本仅用于本地验收。

```powershell
.\gradlew.bat :blitzwatch:testDebugUnitTest :blitzwatch:assembleDebug :blitzwatch:assembleRelease :blitzwatch:assembleDebugAndroidTest :blitzwatch:lintDebug :core:designsystem:assembleDebugAndroidTest :core:designsystem:testDebugUnitTest :core:designsystem:lintDebug :core:cloud-contract:test --offline --max-workers=3
New-Item -ItemType Directory -Force build/blitzwatch-p11 | Out-Null
@'
gradle.beforeProject { p ->
    if (p.path == ':app') {
        p.layout.buildDirectory.set(p.rootProject.file("build/blitzwatch-p11/downloader"))
    }
}
'@ | Set-Content -Encoding ascii build/blitzwatch-p11/downloader.init.gradle
.\gradlew.bat -I build/blitzwatch-p11/downloader.init.gradle --project-cache-dir build/blitzwatch-p11/gradle-state :app:assembleDebug :app:testDebugUnitTest --offline --max-workers=3
openspec.cmd validate blitzwatch-openlist-connection --strict
openspec.cmd validate --specs --strict
```

## 后续验证

- 部署联调时确认账号根目录、权限位、HTTPS 证书、代理前缀和同源签名路径。现有限制为单次 API 响应 1 MiB、单目录 10 万项。此项指目录条目，不代表视频库作品上限。
- 实体手机和 DiLink 3.0 尚未验证。需检查输入法、Keystore、实际网络和方向变化。[P0.3 的全局媒体键未送达及实车验证项](../p0.3/README.md)继续保留。
- 本次仅验证了公开视频库的可读性。Room 入库、增量更新与失败回退属 P1.2。真实播放、离线文件替换、播放列表同步与扫码配对均未纳入本次验收。
