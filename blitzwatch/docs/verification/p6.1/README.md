# 东看看 P6.1 · 离线下载与自动离线验收

[进度](../../progress.md) · [本次规范](../../../../openspec/changes/archive/2026-12-26-blitzwatch-offline-downloads/specs/blitzwatch-offline-downloads/spec.md) · [定向复测与数据](../../../../openspec/changes/archive/2026-12-26-blitzwatch-offline-downloads/verification.md)

2026-12-26。工程验收通过。基线 `858b96c`，实施分支 `bw/p6-1-offline-downloads` 首次交付 `088ac86`，退修至 `f2f5b0b`。主会话在独立工作树集成至 `4e8447e`，与实施提交的差异只有进度登记。仅使用合成索引、样片及本地回环服务。

## 审查与验收

19/19 项任务，6 条需求、13 个场景。首轮缺少 Android 联调证据。复核发现片中断网后会用前一条的版本约束下一条，且整队失败时可能先读取全库文件。修正后仅对同一作品约束版本，立即显示空队提示，按 ID 探测到首个有效副本后启用改播，播放前复验。另统一确认操作颜色、封面遮罩，修正车机测试布局与重连后预取计数。

| 场景 | 主会话复核 |
| --- | --- |
| A08、A28 | 完整命中无需网络取流。手动和自动各补 100–299 字节，站点与客户端均计 400 字节。清缓存后断网出帧，8 MiB 任务暂停、断点续传、确认取消及部分文件回收通过 |
| A09、A10 | 多表同一成员合并。重开后等待网络的任务继续，手动暂停保留。手动移除后新建引用不回补，手动下载解除排除。开关不进同步记录 |
| A13、A33 | 主机验证车机 30/10 GB、手机 10/5 GB 及剩余 12 GB 时再承诺 1.5 GB 的边界。模拟器切布局保持手机容量。三任务低缓冲暂缓、恢复补齐，JVM 核对两条并发上限及 3/8 秒水位 |
| A16、A25 | 索引移除后仅有缓存的作品跳过，有独立副本的作品出帧并写入整表和最近观看点。更新失败保留旧版，新版成功后在读旧文件延后回收，等长损坏文件拒播 |
| A27、A29 | 顺序 05→04→02→01，跳过缺失 03 和部分缓存 00。随机按当轮次序，恢复联网不回跳。片中断网可同版接续或切至仅有独立副本的下一条。整队停止后仅用户主动改播 |
| 兼容性 | v1、v2、v3、v4 分别逐版迁移到 v5，主机 SQLite 和 Android Room 重开通过。旧列表、待同步编辑及观看点保留。下载器、公共接口、v1 协议不变 |

## 主会话复测

Debug 主包和测试包构建成功。东看看 88、云端契约 16、设计系统 1，共 105 项 JVM 测试通过，无跳过。lintDebug 0 错误、1 条既有 OldTargetApi。Room 提示嵌入 Asset 的索引不会继承，两张新表有各自的库与作品复合主键。主机清缓存后解码合成副本 90 帧。

专用 WatchP61，Android 14 / API 34、720 × 1600 px、320 dpi，飞行模式，测试注入网络状态。全套 **114/114** 通过，耗时 449.322 秒。独立会话定向 20 项包含在全套内。以下命令仅用于本次空白模拟器，重新建机需先重新核定设备。

```sh
set -e
export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew --offline --max-workers=3 --console=plain :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest
python3 blitzwatch/src/test/migration.py
swift -module-cache-path /private/tmp/bw61-master-swift blitzwatch/src/test/decode.swift
watch_adb() { adb -s emulator-5586 "$@"; }
test "$(watch_adb emu avd name | head -1 | tr -d '\r')" = WatchP61
test "$(watch_adb shell settings get global airplane_mode_on | tr -d '\r')" = 1
watch_adb install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
watch_adb install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
watch_adb shell am instrument -w -r -e p4Screens true com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

Debug APK SHA-256 为 `891a488d618f694b8b79a262cc445ae91767c21c9f1c84d079c9570d54224bd5`。APK 不入库。

## 双端界面

主会话从本轮设备测试导出以下 18 张截图。使用 Compose 测试窗口，弹层独立于模拟布局。横屏和窄屏可滚动，切换布局不改设备配额。

| 场景 | 截图 |
| --- | --- |
| 手机 360 × 800 dp | [浅色](home-360-light.png) · [深色](home-360-dark.png) |
| 车机 720 × 1100 dp | [浅色](home-720-light.png) · [深色](home-720-dark.png) |
| 车机 1024 × 600 dp | [浅色](home-1024-light.png) · [深色](home-1024-dark.png) |
| 强制车机 320 × 640 dp、1.4 倍字 | [浅色](home-320-light.png) · [深色](home-320-dark.png) · [副本操作](large-copy.png) |
| 操作 | [新建](car-create.png) · [列表开关](car-auto.png) · [暂停](paused.png) · [移除](remove.png) · [更新](update.png) |
| 播放与空间 | [离线播放](player.png) · [整队不可播](fallback.png) · [车机布局](car-space.png) · [手机布局](phone-space.png) |

未验证真实手机、实车、物理旋转与方控、真实热点与蜂窝切换、真实网盘、强杀恢复、实际磁盘写满和 30 GB 满额性能。完整离线页、配额设置及批量操作留 P6.2。
