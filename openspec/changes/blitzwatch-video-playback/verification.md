# P3.1 在线基础播放验证

变更 `blitzwatch-video-playback`，分支 `bw/p3-1-video-playback`，基准 `6f0d32ed898f088411e91a8a96452d0798984ee5`。2026-12-25 在独立工作树验证。Gradle 8.14.4、JDK 17、AGP 8.13.2、Kotlin 2.0.21、Media3 1.8.0、OkHttp 4.12.0、Room 2.6.1。仅用 Debug，沿用既有应用签名。Room v2 和远端 v1 格式不变。

## 复测

仅使用已分配的专用模拟器 `emulator-5584`。先确认名称为 WatchP31，飞行模式为 1。Android 14 / API 34，720 × 1600 px，320 dpi。以下命令在仓库根目录用 PowerShell 执行。

```powershell
.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug
adb -s emulator-5584 emu avd name
adb -s emulator-5584 shell settings get global airplane_mode_on
adb -s emulator-5584 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5584 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
$runner = 'com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner'
adb -s emulator-5584 shell am instrument -w -e p31Screens true -e class com.blitzfeng.blitzwatch.PlaybackTest $runner
adb -s emulator-5584 shell am instrument -w -e class 'com.blitzfeng.blitzwatch.ProbeNavigationTest,com.blitzfeng.blitzwatch.ProbePlaybackTest,com.blitzfeng.blitzwatch.VideoHomeTest,com.blitzfeng.blitzwatch.VideoQueryTest,com.blitzfeng.blitzwatch.WatchShellTest' $runner
openspec validate blitzwatch-video-playback --strict
git diff --cached --check
```

## 证据与边界

### 模拟器结果

- P3.1 首轮 5 项通过，增加故障和生命周期场景后 8 项全部通过。P0.3 诊断与导航、P2 首页、筛选、查询和外壳共 27 项，首轮通过 26 项。单独展示的卡片没有播放回调却声明可点击，已改为按实际回调启用，原断言未改。与 8 项播放一起复跑该项，结果 `OK (9 tests)`。查询回归覆盖 3,000、5,000、10,000 条，万条组三种排序各命中并核对 5,000 个完整 ID。
- 先筛选作者，按下载时间得到 011、03、07，直接点 03。三遍均实测出帧，断言同一播放器、仅一次 fs/get、有非零 Range，完成后前进到 07。调整为一遍后队尾停止，显式重播，返回保留筛选和定位标记。车机与手机共用遍数面板，测试无限、非法 100、自定义 2、快捷 5、暂停切片和边界。开关开启、关闭与手动暂停分别用 ActivityScenario 切后台再恢复。
- 回环 GET 依次返回 403、503、503，实测 2 次 fs/get、3 次失败 GET 后停止。本机模拟断网后点击重试未多发请求。恢复连接，首次 GET 再次 403，重取签名后在原遍出帧。另用 fs/get 的 401 验证提示、跳过到下一条及重新登录入口，未实际提交登录。
- 非零位置案例在真实第二遍出帧后等待 300–2,000 ms 区间，暂停后向正式错误入口注入签名过期。后台超过首次退避时长未重新取址，回前台重取后仍为原遍、保持暂停并核对位置。旧播放器错误无效，下一次网络错误等待期间关闭后不再读取。此处采用播放器事件注入，未模拟公网中途断流。另测快速替换点选、队列加载时退后台与关闭、切库、延迟取址时返回。
- `-e p31Screens true` 将脱敏截图写入目标应用 `cache/p31-*.png`。独立树保留在 `blitzwatch/build/p31/`，不纳入 Git。文件后缀分别为 `phone`（360 × 800 dp）、`car`（720 × 1100 dp）、`landscape`（1024 × 600 dp）、`narrow`（320 × 640 dp、1.6 倍字号）、`input`（实际数字键盘和确认按钮）、`failure`（重新登录、重试、跳过）。窗口由 Compose ForcedSize 提供，截图像素随密度及系统栏裁切变化。用 PowerShell 7.4 及以上执行 `adb -s emulator-5584 exec-out run-as com.blitzfeng.blitzwatch cat cache/p31-phone.png > p31-phone.png` 可导出手机图。

### 构建、读取及未测项

- Debug 应用、仪器包、57 项 JVM 测试和 lintDebug 通过。lint 保留已有 OldTargetApi 警告。主源集只启用正式播放所需的 ExoPlayer，MediaSession 诊断入口及样片只在 Debug。应用不依赖模拟站点和测试证书。
- 最后加强测试夹具，等待头部和阻塞正文分别验证取消。定向复跑 `PlaybackTest#staleLoadsAndTagOnlyRefresh` 通过，取址期间提交新版合成库，将标签“自然”改为“山野”。新标签可见、同一视频正常出帧，仍只有一次 fs/get。OpenSpec 严格校验通过。
- JVM 的 `PlaybackQueueTest` 和 `SettingsRepositoryTest` 覆盖全量 ID 中定位、跨 500 项、旧遍与重复结束、默认顺序、调高调低、无限、手动暂停、边界、非法输入、重开及未知值回退。`VideoStreamTest` 使用 HTTPS 回环，核对 `bytes=2-4`、206 和忽略 Range 的 200 均得到 234。拒绝错误身份、跨站、代理前缀或文件不匹配、重定向、错误区间、截断和内容长度变化，验证阻塞取消与无敏感异常链。
- Android 测试使用独立 Room 合成库、内存授权、临时 TLS 证书和仅绑定 127.0.0.1 的 MockWebServer。通过正式 `CloudConnectionRepository.video`、`/api/fs/get`、受限媒体 GET、Media3 DataSource、ExoPlayer 和 TextureView 播放。GET 逐次检查无 Authorization。在线和断网由可注入的连接状态控制，不访问真实网盘。测试不调用登录或建库网络接口。
- 仓库无声 `video-tap.mp4` 原长 14,584 字节、3 秒。测试在 mdat 和 moov 间插入 384 KiB 标准 free 盒，以合成后文件的字节数和 SHA-256 生成资源引用，强制实际提取器发出非零偏移 Range。出帧须收到 `onRenderedFirstFrame` 且正在播放。文件请求数包含定位和重复读取，不能直接用作重试计数。
- A03–A05、A18、A32 只验收在线基础部分。手势、填充、完整控制层及媒体键留给 P3.2，持久队列、已看和续播留给 P3.3，缓存、预取和断网选片留给 P4。每遍仍可能读网。按路径、内容摘要引用、作用域和字节数验证流式资源身份，未对在线播放执行全文件校验。
- 未测实体手机、实车、真实账号或代理、蜂窝切换、音轨和不同编码、生产环境音频中断、Release。后续使用授权样片在对应环境复核实际音视频、焦点、切网和代理 Range 行为。
