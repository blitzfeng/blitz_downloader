# 东看看 P1.1 手动连接验证

本地分支 `bw/p1-1-openlist`，独立树 `4695/BlitzDownloader`，基线 `6005f4b073b68130829bba6d2c132667f94e3328`。日期为 2026-12-24。仅使用合成账号、进程内响应、回环 HTTPS 服务和仓库公开样例。没有操作真实网盘、实体设备或下载器。

## 复测

从仓库根目录执行。Windows 下只需要在本机配置 SDK 路径。依赖已缓存时可以增加 `--offline`。

```powershell
.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest --max-workers=3
.\gradlew.bat :blitzwatch:assembleRelease :blitzwatch:lintDebug --max-workers=3
openspec.cmd validate blitzwatch-openlist-connection --strict
```

设备仅使用授权的专用模拟器，先确认 AVD 名为 `WatchP11`、飞行模式为 1。安装和测试均指定序列号，避免默认设备选择。

```powershell
adb -s emulator-5576 emu avd name
adb -s emulator-5576 shell settings get global airplane_mode_on
adb -s emulator-5576 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5576 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
adb -s emulator-5576 shell am instrument -w com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

跨进程恢复可再单独执行以下两阶段。第一阶段使用进程内合成响应完成登录、保存和切换，仅保留专用测试记录。第二阶段重开应用进程，在没有登录或重新下载索引的情况下读取保存的库，最后清理测试记录与测试密钥。

```powershell
$case = 'com.blitzfeng.blitzwatch.ConnectionScreenTest#manualLoginSelectionSaveRestartExpiredSessionAndSwitch'
$runner = 'com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner'
adb -s emulator-5576 shell am instrument -w -e p11Restart write -e class $case $runner
adb -s emulator-5576 shell am force-stop com.blitzfeng.blitzwatch
adb -s emulator-5576 shell am instrument -w -e p11Restart read -e class $case $runner
```

## 验收范围

- **整体验证**　`WatchP11` 上完整仪器套件 16/16 通过（142.069 秒），包括本次连接及密钥测试 4 项、原有导航和设置测试 5 项、原有调试样片播放测试 7 项。OpenSpec 严格校验通过。
- **构建与主机**　东看看 Debug、Debug 仪器包、Release 未签名 APK 构建通过。`testDebugUnitTest` 共 36 项通过，含连接相关 18 项。`lintDebug` 为 0 错误、1 条已有 `OldTargetApi` 警告（targetSdk 36）。
- **正式包隔离**　解包复核 Release 的 3 个 DEX、资源表与 assets，未发现测试地址、测试密钥别名、测试类、调试播放页或样片。普通字符串 `okhttp3.mockwebserver.MockWebServer` 来自 OkHttp 4.12 的 `AndroidLog.class`，DEX 不含该测试类描述符。运行 `:blitzwatch:dependencyInsight --dependency mockwebserver --configuration releaseRuntimeClasspath` 确认无匹配依赖。合成会话运行时随机生成。
- **设备存储**　`KeystoreConnectionTest` 通过。复核密钥不可导出、同一记录二次加密密文不同、无明文站点和会话、临时文件无法创建时旧记录不变、修改密文后要求重新登录、重新写入后可恢复。测试使用独立免备份文件和密钥别名。
- **手动配置**　两阶段仪器测试分别通过。先验证无发布提示、密码遮蔽、多库选择前零索引请求、选中后才允许保存、会话过期重登提示、取消切换保留旧配置、确认切换成功。强制停止后由第二个仪器进程在飞行模式下恢复所选库，未显示虚假同步状态。首次多库用例曾因标题与提示均包含“选择视频库”而超时，改为精确匹配标题后复测通过。
- **A17 连接部分**　`OpenListApiTest` 和 `CloudMediaResolverTest` 使用随机端口、本机临时证书、仅解析到 127.0.0.1 的 MockWebServer。验证无效证书、禁止重定向、超时、取消、业务码与权限、目录无进展、文件签名过期仅重取一次。文件请求无授权头。断网、拒绝、目标缺失或会话失效停止校验。只对明确损坏的发布尝试同库旧版，展示实际版本和发布时间。未执行列表服务、作品清理或播放验证。
- **A25 连接部分**　`ConnectionRepositoryTest` 使用回环 HTTPS 与内存存储复测手动登录、身份确认、加载仓库样例、确认保存、新仓库实例恢复、前缀切换失败保留和成功替换。重检只用已保存会话，身份变化时不得列目录。`ConnectionEditorTest` 复测单库、多库、改选、取消、乱序、重复提交和保存故障。更改地址或账号清空密码并撤销保存资格。未实施离线文件替换、观看点或待同步编辑。
- **边界**　API 响应限 1 MiB，列表每页请求 200 条，单目录最多 100,000 项，超过时报告分页异常。完成标记按[容量说明](../../../../blitzwatch/docs/catalog-capacity.md)单独限 16 MiB，已验证保留大于 2 MiB 扩展的有效标记。索引按公共校验通过的声明大小限流，最高 16 MiB。缺少 Content-Length 也检查解压后的实际字节。复用 `docs/cloud-v1` 原始样例测试错库、摘要、关联错误与数值序号。只接受 [OpenList 账号模型](https://github.com/OpenListTeam/OpenList/blob/main/internal/model/user.go) 普通启用账号的已知只读位 0、1、8、10、12，未知位一律拒绝。

## 模拟器窗口实测

Android 14，320 dpi。下表为含系统栏整屏尺寸。进入首页「网盘配置」，或从「设置」进入同一表单。车机横屏和窄屏在设置选择车机并关闭启动竖屏。深浅主题均通过切换系统外观检查。

| 窗口 | 已观察到的结果 |
| --- | --- |
| 720 × 1600 px，360 × 800 dp | 手机单栏，状态在按钮上方。Gboard 打开后向上滑动能看到结果及两个操作，底部避开键盘和导航栏 |
| 1440 × 2200 px，720 × 1100 dp | 车机竖屏单栏，结果和按钮靠下。顶部返回、表单与底部操作完整 |
| 2048 × 1200 px，1024 × 600 dp | 锁定用户横屏后实看深浅两套界面。左右双栏，左侧表单，右下结果与按钮 |
| 640 × 1280 px，320 × 640 dp，1.6 倍字体 | 强制车机仍为单栏，操作纵排。Gboard 弹出时密码框自动避让，继续滚动可同时看到结果与两按钮 |

现场空表单截图保留在本工作树忽略目录 `blitzwatch/build/p11/`，例如 `phone-ime-end.png`、`car-light.png`、`land-light.png`、`narrow-ime-end.png`。不在提交中放入设备截图或凭据。已恢复 720 × 1600、320 dpi、默认字号、系统浅色、自动旋转、默认旋转策略与自动布局，保持飞行模式。真实 OpenList 部署兼容性、实体手机、DiLink 键盘与硬件密钥实现均未测。
