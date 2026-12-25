# 东看看 P3.1 · 正式视频播放验收

[进度](../../progress.md) · [播放基准](../../ui.md#play) · [播放规范](../../../../openspec/changes/archive/2026-12-25-blitzwatch-video-playback/specs/blitzwatch-video-playback/spec.md) · [实施证据与命令](../../../../openspec/changes/archive/2026-12-25-blitzwatch-video-playback/verification.md)

2026-12-25。独立会话从 `6f0d32e` 在 `0eba/BlitzDownloader` 工作树实施，分支 `bw/p3-1-video-playback` 交付 `60663b7`。主会话复核后快进集成到本地 `master`。P3.1 工程验收通过，已于 2026-12-25 归档。

## 主会话复核

- **完整性**　提案、设计、增量规范和任务齐全。16 项任务完成，6 条需求共 16 个场景。活动变更和现行正式规范通过严格校验。
- **正确性**　从三个结果中点第二项直接播放，回到首页仍保留筛选。重复三遍沿用同一播放器，只为当前作品取址一次。观察到实际首帧回调、播放状态和非零偏移读取。MP4 的定位请求及重播仍可能产生流量。
- **一致性**　首页沿用已应用查询与授权范围，两个次数入口共用本机偏好。正式播放使用主源集 ExoPlayer，按键诊断保留在 Debug。未更改共享模块、v1 协议、签名或下载器业务。

| 需求 | 验收证据 |
| --- | --- |
| 从完整结果直接点播 | `PlaybackQueueTest` 验证多页字符串 ID 定位。`PlaybackTest` 检查点选中间项、返回、快速替换及作用域失效。`VideoQueryTest` 回归完整有序结果。 |
| 受限流式播放 | `VideoStreamTest` 验证签名边界、206、忽略 Range 的 200、截断、重定向及取消。设备上用回环 HTTPS 模拟 OpenList，检查文件 GET 不含账号令牌。 |
| 全局播放遍数 | JVM 覆盖默认 3 遍、5 改 1、3 改 5、无限、队尾、无效输入和偏好重开。设备端验证两入口、自然连播和切片。 |
| 双端基本控制 | 暂停后手动切片仍暂停。核对车机左下控制、手机居中、横屏等比显示、窄屏大字、输入法及登录失效操作。 |
| 仅在前台播放 | 检查前后台、手动暂停、关闭恢复、加载与退避期间离开、释放播放器与迟到回调。 |
| 有限重试 | 模拟 403、503、503，三次文件请求仅取址两次。断网不继续取址，恢复后可手动重试。第二遍中途注入签名失效回调，重建后仍在本遍非零位置。登录失效可重登或跳过。 |

## 主工作区独立回归

| 检查 | 结果 |
| --- | --- |
| Debug 构建 | 东看看应用包与仪器测试包均构建成功。lintDebug 零错误，保留原有 OldTargetApi 警告。 |
| JVM | 东看看 57 项、cloud-contract 16 项、designsystem 1 项，共 74 项通过，无跳过。 |
| Android 14 / API 34 | 专用模拟器 WatchP31 全量运行 52 项通过，用时 473.906 秒。其中正式播放 8 项，既有回归 44 项，包括按键诊断、万条库、筛选及首页布局。 |
| 签名 | apksigner 校验通过，签名证书 SHA-256 与 P2.2 及本地下载器 Debug 包一致。 |

复测时使用已准备好的 Gradle 缓存，并在独立的测试设备上安装本轮构建的应用和测试 APK。

```powershell
.\gradlew.bat :blitzwatch:testDebugUnitTest :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest --offline --max-workers=3 --console=plain --continue
adb -s emulator-5584 shell am instrument -w -e p31Screens true com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

本机留存 `build/blitzwatch-p31/BlitzWatch-P3.1-debug.apk`，共 22,534,711 字节。与原构建产物的 SHA-256 均为 `9931C7BDDE782BB9AA0CEF4A5DF8E785FAA7A5AD5C0575835A3661324AA859B0`。安装包和日志不入库。

## 模拟器截图

车机 720 × 1100 dp 和手机 360 × 800 dp 使用同一套播放逻辑。截图来自模拟器内的测试窗口，展示合成作品和无声样片。

| 车机竖屏 | 手机竖屏 |
| --- | --- |
| ![车机左下操作区](p31-car.png) | ![手机居中播放键](p31-phone.png) |

[车机横屏](p31-landscape.png) · [窄屏大字](p31-narrow.png) · [数字键盘与次数编辑](p31-input.png) · [登录失效](p31-failure.png)

## 验收边界

- 仅覆盖 A03、A04、A05、A18、A32 的在线基础部分。模拟器开启飞行模式，站点位于设备回环地址，由测试控制联网状态。测试注入合成库与内存授权，未连接真实网盘。实际代理、音轨、解码兼容性、音频焦点、移动网络、实体手机和 DiLink 3.0 实车仍需验证。
- P3.2 接入手势、控制层和媒体键。P3.3 接入历史、已看及跨次续播。P4 验证 3 GB 缓存、预取、断网选片与复播流量。完整离线文件留到 P6。本轮只构建 Debug，Release 留到最终收尾。
