# 东看看 P4 · 缓存、预加载与弱网播放验收

[实施进度](../../progress.md) · [缓存方案](../../playback-cache.md) · [正式播放](../../../../openspec/specs/blitzwatch-video-playback/spec.md) · [本次规范](../../../../openspec/changes/archive/2026-12-25-blitzwatch-playback-cache/specs/blitzwatch-playback-cache/spec.md) · [独立实施记录](../../../../openspec/changes/archive/2026-12-25-blitzwatch-playback-cache/verification.md)

2026-12-25。P3.3 在 `53f4f2c` 归档。独立会话在 `420f/BlitzDownloader` 从 `293c9cb` 建立分支 `bw/p4-playback-cache`，交付 `b240423`。主会话审查后快进集成至本地 `master`，P4 工程验收通过，待归档。

## 三遍共传了多少视频数据

主分支 Debug 安装到 WatchP4，使用合成授权库和本机 HTTPS 回环，从首页进入正式播放器。A 的原件大小为 14,584 字节。播放三遍时，同一作品只从网络读取了一份视频正文。B 在后台预取期间单独计量，A 还在播时没有提前传输 C。

| 场景 | A 第 1 遍 | 第 2 遍 | 第 3 遍 | B 预取与缓存区间 | 切到 B 时新增 |
| --- | ---: | ---: | ---: | --- | ---: |
| A 完整缓存后断网 | 14,584 | 0 | 0 | 无 | — |
| A 在线，下一条 8 MB | 14,584 | 0 | 0 | 8,388,608，0–8,388,607 | 0 |
| A 在线，下一条 24 MB | 14,584 | 0 | 0 | 25,165,824，0–25,165,823 | 0 |

- **统计口径**　表中均为网络视频正文的字节数，不含 TLS、HTTP 头、取址、封面、索引和取消时未读的在途字节。两组 B 的站点响应、客户端实读和磁盘覆盖相符，断网切入从缓存读取 27,229 字节并出画。单片退出回到首页，在无网状态重新打开也可出画。
- **样本限制**　B 用 MP4 的 `free` 盒填充到指定体积，解码器可以跳过填充。独立树首次用 3 秒 A，进入第 3 遍时大文件还未取完。改用 9 秒 A 验证时间充足的条件。短片、弱网或快切时允许只完成部分预取。两档用例都要求同一份 B 全部提交。
- **限速交接**　B 每 100 ms 最多发送 64 KiB，已提交 262,144 字节后切入。主会话本次记录 532 ms 出画，前台命中 25,326 字节，另取 8,386,705–8,388,607 共 1,903 字节。初测曾要求读完所有已取前缀，复核 MP4 读取范围后改查命中、实际请求起点和出画。耗时仅代表该模拟器和样本。
- **适用条件**　缓存有缺口、签名失效后重试、原件替换、主动清理、空间不足、关闭缓存或淘汰均可能产生额外流量。代理忽略范围请求时需要额外跳过前缀。完整缓存不能代替独立离线文件。

## 主会话验证

| 项目 | 证据 |
| --- | --- |
| 规范与范围 | 7 条需求、17 个场景，19/19 项任务。变更与 16 份现行规范通过严格校验。未修改下载器、签名、Room v3、网盘协议或服务端。 |
| 缓存与隔离 | `SegmentCacheTest` 复核 1 MiB 文件补缺、200 响应跳过前缀、错误范围、截断、文件回收、重开、不同授权及版本隔离。无真实地址落盘。 |
| 调度 | `CachePolicyTest` 核对稳定缓冲约 8 秒可取、低至约 3 秒且有缺口让出带宽、随机跨轮预览与实际下一项。`CachePlaybackTest` 查验关闭、定位、后台、切库、过期写入和交接。 |
| 断网与观看 | 当前连续可读部分优先，缺口保留中断点，仅缓存播放 A、D，合成混合候选播放 A、B、D、E。已移除项不能仅凭缓存播放。无可播项停止提示，网络恢复不抢回手动暂停的作品。预取不写已看、历史和续播。 |
| 空间 | 播放和预取共享默认 3 GB，封面独立 256 MB。按 1024 进位。车机预留 10 GB，手机 5 GB。验证可用空间、淘汰、清理取消、缩容关闭、播放中保护和结束后释放。 |
| 构建与单测 | 主工作区只构建 Debug。东看看 76 项、网盘契约 16 项、设计系统 1 项 JVM 全部通过。`lintDebug` 0 错误，1 条既有 `OldTargetApi` 警告。 |
| 模拟器 | 完整套件 89/89 通过，耗时 792.608 秒，包括 15 项 P4 专项，未重复计数。前台媒体键与控制器回归通过，系统全局分发仍显示 `noTarget=true previous 2->2`。 |
| APK | `build/blitzwatch-p4/BlitzWatch-P4-debug.apk`，22,534,897 字节，SHA-256 为 `143E0679B2BFE08471AFDE50F0A709B1EC0D07EEB9119E4597130BA8C40B3A60`。签名证书与 P3.3、下载器 Debug 一致，APK 未入库。 |

## 复测方法

使用 Android 14 / API 34、720 × 1600 px、320 dpi、16 GiB 数据分区的专用模拟器。设备处于飞行模式，应用测试注入网络状态、测试授权和必要的空间边界。测试仅访问设备回环站点。分组命令与用例见[独立实施记录](../../../../openspec/changes/archive/2026-12-25-blitzwatch-playback-cache/verification.md)。

```powershell
.\gradlew.bat :blitzwatch:testDebugUnitTest :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest --offline --max-workers=3 --console=plain --continue
if ((adb -s emulator-5588 emu avd name | Select-Object -First 1) -ne 'WatchP4') { throw '请核对设备' }
if ((adb -s emulator-5588 shell settings get global airplane_mode_on) -ne '1') { throw '请核对飞行模式' }
adb -s emulator-5588 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5588 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
adb -s emulator-5588 shell am instrument -w -e p4Screens true com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

运行期间在另一个终端执行 `adb -s emulator-5588 logcat -v epoch -s WatchP4:I`，按开始时间和测试进程过滤。网络分段日志与磁盘覆盖断言共同核对。测试截图保存在应用 `cache/p4-*.png`。

## 双端截图

同一模拟器使用不同的 Compose 窗口和布局，弹窗截取系统窗口。窄屏沿用车机模式，验证小窗口和大字时仍能操作。

![车机空间管理](p4-car-dark.png)

![手机空间管理](p4-phone-light.png)

| 场景 | 图片 |
| --- | --- |
| 车机 | [浅色](p4-car-light.png) · [横屏](p4-car-landscape.png) · [详情](p4-car-detail.png) · [移动网络提示](p4-car-mobile.png) · [无可播项](p4-car-offline.png) |
| 手机 | [深色](p4-phone-dark.png) · [详情](p4-phone-detail.png) · [无可播项](p4-offline.png) |
| 调整与清理 | [容量选择](p4-limits.png) · [待释放](p4-pending.png) · [窄屏](p4-narrow.png) · [清理确认](p4-narrow-confirm.png) |

## 验收边界

覆盖 A12、A26–A29、A32、A33 的缓存部分和 A31、A43 回归。生产路径按系统网络能力识别蜂窝，使用“移动网络”轻提示，不额外请求电话权限，4G、5G 文案仅做注入验证。未接入真实网盘、实体手机或比亚迪车机。代理 Range 支持、真实热点切换和方向盘路由仍待验证。P6 负责正式离线下载、独立文件校验、下载让带宽和真实混合队列。
