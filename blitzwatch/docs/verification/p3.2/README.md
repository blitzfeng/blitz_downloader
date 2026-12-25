# 东看看 P3.2 · 播放页交互与媒体控制验收

[实施进度](../../progress.md) · [播放基准](../../ui.md#play) · [方向盘实车表](../../steering-wheel.md) · [控制规范](../../../../openspec/changes/archive/2026-12-25-blitzwatch-playback-controls/specs/blitzwatch-playback-controls/spec.md) · [实施验证记录](../../../../openspec/changes/archive/2026-12-25-blitzwatch-playback-controls/verification.md)

2026-12-25。P3.1 在 `abbb44b` 归档。独立实施会话从 `87aaebb` 建立工作树 `869e/BlitzDownloader` 与分支 `bw/p3-2-playback-controls`，交付 `5d63ef2`。主会话审查后快进集成至本地 `master`。P3.2 工程验收通过，已于 2026-12-25 归档。

## 主会话审查

- **完整性**　提案、设计、任务与增量规范齐全。6 条需求，16 个场景，16 项任务完成。P3.2 与 14 份正式规范通过严格校验。
- **正确性**　分开核对屏幕手势、前台媒体键、控制器直连及系统全局分发。检查拖动中自然换遍、退出、切换及重新进入前台后的旧操作和失焦回调。首轮发现的短片计时和操作区域问题已修正并复测。
- **一致性**　沿用 P3.1 的活动队列与播放意图。正式播放引入 Media3 会话，P0.3 样片诊断仍独立。无后台播放服务、车厂私有接口或新增电话权限。未修改下载器业务、签名或云端数据协议。

| 需求 | 实测与判断 |
| --- | --- |
| 双端控制层 | 三条各 3 秒的合成短片每条只播 1 遍。5 秒无操作计时跨自然换片累计，缓冲不计。验证隐藏后单击只唤出、再次单击暂停，双击和长按不触发单击，次数面板和关闭自动隐藏时仍可操作。 |
| 片内定位 | 用 ExoPlayer 的定位事件计数，横滑预览不触发跳转，松手只触发一次。验证进度条点按、拖动、无障碍、取消、过期操作。横滑一屏最大跨度暂定 120 秒，长片跨度用算法单测，设备操作使用短片。 |
| 方向与切片 | 锁轴后改变方向不误触另一动作，多指和取消不提交。暂停后上滑下一条、下滑上一条保持暂停，边界不回绕。 |
| 完整与填充 | 完整模式保留整幅，填充等比居中裁切。切换不更换播放器、遍次或位置，不重新取址。超宽与竖屏比例另有计算测试。 |
| 前台标准媒体控制 | 见下表。前台控制器只取得受限命令及匿名状态，不含账号和签名链接。 |
| 音频和生命周期 | 测试注入降音、临时失焦、永久失焦及迟到恢复，检查实际播放意图、音量、媒体会话和常亮。禁止外部命令在后台恢复播放。 |

## 媒体按键的验证范围

| 路径 | 结果 |
| --- | --- |
| 前台窗口 | 发送 88、长按 87、再按 87，核对队列变化。重复投递仅处理一次，快速两次短按可切两项。 |
| 控制器 | 不带原始键值的上一项、下一项能切片。已播过半时上一条直接换作品，暂停切换后仍暂停。开关关闭、后台或失焦后不响应旧命令。 |
| 系统全局分发 | 模拟器输出 `global noTarget=true previous 2->2`。系统未选定全局媒体键目标，`cmd media_session dispatch previous` 后队列索引保持 2，未观察到送达。 |
| 实车 | 2020 款汉 EV 的 DiLink 3.0 尚未停车实测。分别记录按键是否送达和应用处理结果。 |

## 主工作区独立回归

| 检查 | 主工作区结果 |
| --- | --- |
| 应用和仪器测试包 | Debug 构建通过。lintDebug 零错误，保留已有 OldTargetApi 警告。 |
| JVM | 东看看 65 项、cloud-contract 16 项、designsystem 1 项，共 82 项，无失败或跳过。读流取消测试将模拟响应延迟从 5 秒缩至 3 秒，避开模拟服务器关闭超时，保留 2 秒取消断言。 |
| 设备回归 | 专用 WatchP32，Android 14 / API 34。全量 61 项通过，用时 759.548 秒。含 17 项正式播放测试、7 项样片播放诊断及 37 项其他回归，包含万条合成库。独立实施会话的 24 项结果未重复计入。 |
| 安装包 | apksigner 验证通过。证书与 P3.1 和下载器 Debug 包一致。已在应用 DEX 中核对正式 PlaybackMedia 类。 |

在准备好 Gradle 缓存并确认目标为独立测试模拟器后，执行构建、安装两份 Debug 包并运行以下测试。

```powershell
.\gradlew.bat :blitzwatch:testDebugUnitTest :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest --offline --max-workers=3 --console=plain --continue
adb -s emulator-5586 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5586 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
adb -s emulator-5586 shell am instrument -w -e p32Screens true com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

本机留存 `build/blitzwatch-p32/BlitzWatch-P3.2-debug.apk`，与原构建包 SHA-256 均为 `3089615080C5AE4C4375256733FFD2164DF79AE96EB49698AEBD3F815F0B451D`。安装包和日志不入库。

## 双端截图

使用同一台模拟器的不同逻辑窗口，日夜主题均保留黑色播放画布。所有 13 张截图的设备修改时间均晚于主工作区测试启动时间。

| 车机竖屏 | 手机横滑预览 |
| --- | --- |
| ![车机左下控制栏](p32-720-dark.png) | ![横滑时显示偏移与目标](p32-preview.png) |

| 窗口或操作 | 截图 |
| --- | --- |
| 手机 360 × 800 dp | [播放中](p32-phone-dark.png) · [填充](p32-phone-fill.png) · [深色](p32-360-dark.png) · [浅色](p32-360-light.png) |
| 车机 720 × 1100 dp | [浅色](p32-720-light.png) |
| 车机横屏 1024 × 600 dp | [深色](p32-1024-dark.png) · [浅色](p32-1024-light.png) |
| 窄屏大字 320 × 640 dp | [深色](p32-320-dark.png) · [浅色](p32-320-light.png) |
| 关闭自动隐藏 | [车机](p32-settings-car-dark.png) · [手机](p32-settings-light.png) |

## 后续验证

本轮覆盖 A14、A15、A21、A24、A34 的播放交互部分。模拟器使用飞行模式、回环 HTTPS、合成库与无声 MP4。导航、通话、耳机断开和真实音量仍须在有声环境实测。未访问真实网盘或用户视频，未验证实体手机、实车休眠与唤醒。P3.3 负责持久队列、历史和续播，P4 负责复播流量与缓存，P5 接入双击和长按的列表操作。Release 留到最终收尾。
