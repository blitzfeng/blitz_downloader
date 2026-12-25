# P2.1 东看看双端首页验证

基准 `93f0c11648f66778b7421c8a8d3fe4e06bdc43c0`，独立工作树 `677d/BlitzDownloader`，分支 `bw/p2-1-video-home`。只构建 Debug。沿用原签名配置和 Room v1，无迁移。新增 Coil Base 2.7.0 磁盘缓存，更新东看看竖版卡片规范，未改公共组件或下载器。

## 范围与复测

所有设备命令定向到 Android 14 模拟器 WatchP21，物理分辨率 720 × 1600，320 dpi，飞行模式开启。设备测试读取本地合成数据。真实 HTTPS 取图走 JVM 本机回环 MockWebServer，设备上的合成图直接注入同一加载器。未访问真实网盘或用户媒体。未验证实体手机、实车、实际站点及物理旋转。

```powershell
.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug --offline --console=plain --max-workers=3
adb -s emulator-5580 emu avd name
adb -s emulator-5580 shell settings get global airplane_mode_on
adb -s emulator-5580 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5580 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
adb -s emulator-5580 shell am instrument -w -e p21Screens true com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
adb -s emulator-5580 logcat -d -s P21Window:I
openspec.cmd validate blitzwatch-video-home --strict
```

## 本机数据与容量（A41）

`HomeWindowTest` 最终包两项通过。回环网络不参与容量测量。各档先用 v1 合成索引建库，关闭后重新创建 Room 实例。首屏计时从读取本机基线开始，包括一致性计数和首个窗口查询。末页用末项索引直接定位。两者均不含 Compose 布局、网络、图片及 PSS 采样。PSS 为进程级三个时点，含测试框架与建库残留，不等于窗口独占或峰值。单轮 Debug 数据仅供回归对照。

| 作品数 | 首屏资料 ms | 末页资料 ms | 读取前 / 首屏后 / 末页后 PSS（KiB） | 首 / 末窗口行数 |
| ---: | ---: | ---: | --- | ---: |
| 3,000 | 41 | 11 | 124895 / 125183 / 125947 | 96 / 72 |
| 5,000 | 62 | 19 | 120985 / 141830 / 142402 | 96 / 56 |
| 10,000 | 66 | 32 | 146126 / 147378 / 148238 | 96 / 64 |

按下载毫秒、字符串 ID 双降序，同值和未知时间跨页与完整 ID 序列对照。首页 SQL 只投影有效作品、作者和封面。每页 48 条，保留上一页、当前页、下一页，单窗口最多 144 条。校验空库、切账号、旧版本拒绝、软失效、锚点排名和回滚。原有差量导入仍需要比较全库，分页上限仅适用于首页浏览。

## 封面（A41、A42）

`CoverRequestTest` 在回环 HTTPS 站点用合成 PNG 核对同源、代理前缀、完整请求序列、授权头隔离、签名失效重取、会话失效、截断、摘要不匹配、分块超长和取消。拒绝视频、私有目录、越界路径及错误账号，保留 `refresh=false`。仅封面入口接受 v1 图片成员。每张最多 4 MiB，解码前限制尺寸与像素数，按长边和像素预算采样。

`CoverLoaderTest` 在模拟器检查并发最多 3 个、同图合并、离屏取消、跨版本复用、换图、跨站点/账号/库隔离、坏图和采样。新建无网络加载器复用同一磁盘缓存，以缩小配额触发淘汰。正式缓存独立限制 256 MiB，内存 LRU 取堆上限的八分之一且最多 16 MiB，屏幕持有的图片和临时缓冲另计。

## 首页与截图（A01、A39、A42）

对照 [双端基准](../../../../blitzwatch/docs/ui.md#home) 的四张日夜原图及两张筛选稿。模拟器用 `DeviceConfigurationOverride` 指定可用窗口，截图裁到内容根节点。实际 PNG 像素随测试窗口按设备缩放，非物理分辨率切换。合成封面仅供对照。未接入的筛选、播放和离线能力不显示可用状态。

| 可用窗口 | 检查项 | 取图文件 |
| --- | --- | --- |
| 360 × 800 dp | 双列、右上设置、标题行和底栏五项，末行日期在底栏上方 | `p21-360-{light,dark}.png`、`p21-last.png` |
| 720 × 1100 dp | 左栏分组、固定设置、三列，宽高比 0.58 | `p21-720-{light,dark}.png` |
| 1024 × 600 dp | 横屏左栏、三列，初版日期在首屏之外，调整到 0.76 后首行完整可见 | `p21-1024-{light,dark}.png`、`p21-failed.png` |
| 320 × 640 dp | 强制车机，1.6 倍字号，收为单列，标题计数允许换行，设置和检查可达 | `p21-320-{light,dark}.png` |

复测只截首页时在 `am instrument` 加 `-e class com.blitzfeng.blitzwatch.VideoHomeTest`。保留 `-e p21Screens true` 写到应用私有 `cache/`，不开启则不生成。已将合成截图留在独立工作树的 `blitzwatch/build/p21/`，未提交二进制产物。可用 PowerShell 7.4 及以上导出单张。

```powershell
adb -s emulator-5580 exec-out run-as com.blitzfeng.blitzwatch cat cache/p21-720-dark.png > p21-720-dark.png
```

`VideoHomeTest`、`LibraryScreenTest` 覆盖未配置、首次建立、首次失败、有效空库和有资料状态。手机下拉和双端按钮复用检查入口。断网保留网格，可重试或重新登录。真实提交后新增 25 条仅提示一次，切换主题、设置返回、列数变化和作品删除后重新定位。与发布端 `CloudSnapshot` 一致，描述取 v1 的 `title`，不取可选 AI 摘要。发布日期按秒转换，缺失和 0 均显示未知。

同尺寸用 `StateRestorationTester` 在 120 条记录中定位到第 63 项，滚动 80 像素后保存并恢复 Compose 状态，检查同一作品顶部坐标。另一用例从单列大字滚动 550 像素后切换双列，按作品定位并清零旧行内偏移。已有外壳测试另行重建 Activity 验证设置。未在真实进程终止或物理旋转下验证有数据的网格。

## 工程验证

- 应用与仪器测试 Debug APK 构建通过。东看看 JVM 测试 44 项通过，无跳过。lintDebug 为 0 错误、1 项既有 `OldTargetApi` 警告，未调整目标 SDK。
- 专用模拟器全量 34 项通过（268.763 秒），覆盖连接、Keystore、资料库、缓存、显示偏好、导航与 Debug 诊断。全量时使用描述字段收窄前的包。
- 最终核对发布端 `CloudSnapshot.kt` 后去掉首页投影的 AI 摘要，测试给首项额外写入不同摘要并核对原描述。最终 Debug 包定向复测同一模拟器上的 10 项分页与首页测试，全部通过（101.093 秒），含空值、长文本分行与卡片无点击语义。
- OpenSpec 严格校验和 `git diff --cached --check` 通过。只提交东看看代码、资源、测试、必要依赖、卡片规范以及本变更任务与验证记录。未修改公共设计系统、数据库版本、签名或其他模块。

```powershell
adb -s emulator-5580 shell am instrument -w -e p21Screens true -e class com.blitzfeng.blitzwatch.HomeWindowTest,com.blitzfeng.blitzwatch.VideoHomeTest,com.blitzfeng.blitzwatch.LibraryScreenTest com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```
