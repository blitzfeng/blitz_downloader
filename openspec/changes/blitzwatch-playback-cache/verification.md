# 东看看 P4 缓存、预取与弱网验证

基线 `293c9cb8c648e2729e29dd985aebc3e7a4e02a55`，独立分支 `bw/p4-playback-cache`。仅构建 Debug。未修改 Room v3、下载器、签名、发布协议或正式离线文件。

## 复测

在仓库根目录使用 PowerShell。仅使用专用模拟器 WatchP4（Android 14，API 34，720 × 1600 px，320 dpi，初始 /data 可用约 15 GiB）。保持飞行模式。每次开始设备操作前核对 AVD 名称，所有命令定向到同一序列号。

```powershell
.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug
openspec.cmd validate blitzwatch-playback-cache --strict
git diff --check
git diff --cached --check

$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
if ((& $adb -s emulator-5588 emu avd name | Select-Object -First 1) -ne 'WatchP4') { throw 'AVD 不匹配' }
if ((& $adb -s emulator-5588 shell settings get global airplane_mode_on) -ne '1') { throw '请保持飞行模式' }
& $adb -s emulator-5588 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
& $adb -s emulator-5588 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
$pkg = 'com.blitzfeng.blitzwatch'
$runner = "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
& $adb -s emulator-5588 shell am instrument -w -e p4Screens true -e class "$pkg.SegmentCacheTest,$pkg.CachePlaybackTest" $runner
& $adb -s emulator-5588 logcat -d -s WatchP4:I
& $adb -s emulator-5588 shell run-as $pkg ls cache | Select-String '^p4-.*png$'
& $adb -s emulator-5588 shell am instrument -w -e class "$pkg.PlaybackTest,$pkg.CoverLoaderTest" $runner
```

单独复跑时将 `-e class` 的值替换为如 `"$pkg.CachePlaybackTest#prefetch24"`，包名使用上面的 `$pkg`。观察 JUnit 的 OK 或 FAILURES 汇总，不能只看 adb 退出码。多类参数在 PowerShell 中需整体加引号。首次未加引号导致 am 参数错误，未运行任何用例，修正后重跑。

## 字节与区间

使用仓库中的合成 MP4 和运行时自签的本机 HTTPS 回环站点，禁用代理，走正式 Room → 首页卡片 → 播放会话 → Media3 → 受限取址和媒体读取。注入测试库、焦点、网络状态和可控空间，不改系统网络。预取实验将 3 秒样片的容器时基调整到 9 秒作为 A，B 用 MP4 的 free 盒填充到指定长度，视频内容不变。C 为另一份不同长度原件。测试索引由本机生成，不走真实网盘。

Logcat 标签 `WatchP4` 的计数键为合成原件序号、遍次、来源。预取用遍次 0，MEDIA 是实际读到的视频响应正文，PREFIX 是 200 回退跳过的前缀，CACHE 是交给播放器的磁盘命中字节。站点统计成功响应计划写出的范围，另由 OkHttp responseBodyEnd 对照完成响应的正文字节。取消时不把计划长度当发送完成量，未读的在途数据无法精确折算成热点消耗。下表单位为字节，排除 TLS、HTTP 头、取址、封面、索引。

| 场景 | A 第 1 / 2 / 3 遍网络 | A 第 1 / 2 / 3 遍磁盘命中 | B 预取正文与连续覆盖 | 切入 B 新增网络 / 命中 |
| --- | --- | --- | --- | --- |
| 单片，首遍完整后断网 | 14584 / 0 / 0 | 12637 / 12637 / 12637 | 无 | 无 |
| A 在线三遍，B 8 MB | 14584 / 0 / 0 | 12637 / 12637 / 12637 | 8388608，0–8388607 | 0 / 27229 |
| A 在线三遍，B 24 MB | 14584 / 0 / 0 | 12637 / 12637 / 12637 | 25165824，0–25165823 | 0 / 27229 |

- A 覆盖 0–14583，站点与完成响应均 14584。容器解析可能回读样本，磁盘命中量不等于文件体积。断网返回首页重开 A，第一遍累计命中从 12637 增至 39858，取址仍为一次。另用同目录释放并重建 SimpleCache 验证索引可恢复。两组 B 只取一份，未提前请求 C。预取期间只有 A 留下已看、观看点和历史。
- 限速时 B 每 100 ms 最多发送 64 KiB。一次交接在前缀 262144 字节提交后立即切入，669 ms 出帧。前台命中 25326 字节，只补 8386705–8388607 共 1903 字节。首个长响应被取消，按键互斥到旧读取关闭，未并发重复取同一段。调度和耗时随主机负载变化。
- 1 MiB 拖动实验依次请求偏移 0、9000、4000、11000、12000、13000，最终有效媒体 1048576 字节，区间 0–1048575。忽略 Range 的 200 额外读取前缀 12000 字节。错误范围、截断、文件被回收、取消、跨账号和换原件不能伪造完整命中。重开后无取址，持久键为摘要且无重定向地址。
- 首轮 13 项中 2 项断言失败。3 秒 A 的第 3 遍开始时 24 MB 尚未完整预取，改用上述 9 秒窗口，仍要求一份完整正文。提前切入时解析器跳过 free 盒，原断言要求读完所有预取字节，改为核对实际命中、出帧、B 各请求的精确起止和已提交前缀。

## 执行记录

- Debug 主包与设备测试包构建成功，东看看 JVM 17 个测试类共 76 项通过。lintDebug 为 0 错误、1 条既有 OldTargetApi 提示，未更改目标 SDK。OpenSpec 严格校验和 Git 差异检查通过。
- WatchP4 上 PlaybackTest 与 CoverLoaderTest 共 30 项通过（430.635 s）。P3 使用同一 MP4 模拟不同作品，取址与签名回归专用实例关闭缓存。P4 的 SegmentCacheTest 和 CachePlaybackTest 共 15 项通过（192.892 s）。包含关闭缓存仍能播放、拒绝预取、空间下限、写失败、淘汰、快切、后台、定位、换库、清理和无网重试。8 秒启动、3 秒暂停、卡顿和恢复用 JVM 输入验证，限速交接在模拟器用真实播放器验证。
- 当前可读前缀用真实缺口测试。播放中断点用真实出帧后注入媒体读取错误验证，移除项仅有缓存时跳过，保留原遍次和位置。网络恢复后手动暂停不自动恢复。仅缓存 A、D 与合成副本混合实验使用同一个队列，按播放方向复核，部分 F 跳过，D 双份只播放一次。
- 截图仅由 `-e p4Screens true` 写到东看看应用私有 `cache/p4-*.png`，未提交图片。空间页包括 `phone-dark`、`phone-light`（360 × 800 dp）、`car-dark`、`car-light`（720 × 1100 dp）、`car-landscape`（1024 × 600 dp）、`narrow`、`narrow-confirm`（320 × 640 dp，字体 1.4 倍）及 `limits`。另有 `offline`、`car-offline`、`car-mobile`、`phone-detail`、`car-detail` 和 `pending`。窗口通过 Compose 测试覆盖，系统弹窗截图保留模拟器物理尺寸。播放中清理的实测反馈为已释放 0 B、待释放 14.2 KB，退出后均归零。首次截图暴露测试切换尺寸时误用了播放会话的车机属性，已改为切换实际布局并增加 10 GB 和 5 GB UI 断言。

最终将整片磁盘就绪纳入缓冲判断，手动暂停立即停止预取，并在大字模式隐藏装饰圆环。再次定向复测空间双端、三遍断网重开与清理、限速后台和换库共 3 项，全部通过（65.323 s）。最终截图已核对车机预留 10 GB、手机 5 GB。完整应用回归由主会话独立执行。

## 空间与边界

1 MB = 1024² 字节，1 GB = 1024³ 字节。播放与预取共用默认 3 GB，另有关闭、256 MB、512 MB、1 GB、2 GB 和 5 GB。封面独立 256 MB。用量为 SimpleCache 已提交的媒体片段与 Coil 磁盘条目，不含临时内存块、索引数据库和文件系统开销。真实剩余空间取 StatFs.availableBytes。车机预留 10 GB，手机 5 GB。预取按缺口承诺，落盘后递减，避免重复扣除。按触碰时间淘汰未占用片段，清理时另计待释放。清理和缩容的预计量可能因片段边界和读取占用而与实际量略有差异。

网络种类与故障通过注入和回环限速、断流复测。生产根据默认网络的 INTERNET 与 CELLULAR 能力判断，不申请电话权限，不推断热点上游，未知制式显示“移动网络”。4G 和 5G 文案仅有注入测试。真实运营商切换、实体手机、方向盘路由和 DiLink 实车未测。断网候选以合成文件实现 LocalCopies，验证 A、D 缓存及 A、B、D、E 混合顺序。P6 仍需独立校验、下载、断点恢复、离线管理和真实混合队列联调。
