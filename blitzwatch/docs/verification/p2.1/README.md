# 东看看 P2.1 · 双端高保真首页验收

[进度](../../progress.md) · [日夜基准](../../ui.md#home) · [首页规范](../../../../openspec/changes/archive/2026-12-25-blitzwatch-video-home/specs/blitzwatch-video-home/spec.md) · [独立会话记录和复测命令](../../../../openspec/changes/archive/2026-12-25-blitzwatch-video-home/verification.md)

2026-12-25。独立工作树从 `93f0c11` 开始，分支 `bw/p2-1-video-home` 交付 `b7d59b4`。已快进集成本地 `master`。工程验收通过，P2.1 已于 2026-12-25 归档。

## 主会话复核

| 维度 | 结论 |
| --- | --- |
| 完整性 | 4 类规划材料、15/15 项任务、5 条需求和 14 个场景。活动变更与 11 份正式规范通过严格校验 |
| 正确性 | 主工作区 61 项 JVM（东看看 44、公共协议 16、设计系统 1）、34 项设备测试通过。两次独立进程的写入与离线重开各 1 项通过。lintDebug 无错误，保留原有 OldTargetApi 警告 |
| 一致性 | 沿用 Room v1、只读账号、主题和自适应导航。新增 Coil Base 2.7.0 缓存与统一作品卡片，未修改公共库源码、下载器或服务端协议 |

| 需求 | 复核位置和证据 |
| --- | --- |
| 双端真实首页（3） | [首页](../../../src/main/java/com/blitzfeng/blitzwatch/ui/HomeScreen.kt)与 VideoHomeTest，核对导航顺序、计数、日夜、设置入口、末行和窄屏大字体 |
| 有序本机浏览（2） | [分页](../../../src/main/java/com/blitzfeng/blitzwatch/data/library/HomeWindow.kt)、LibraryDao 和 HomeWindowTest，核对事务版本、相同下载时间的稳定排序、切库、空库、失效及三档规模 |
| 作品卡片（2） | [卡片](../../../src/main/java/com/blitzfeng/blitzwatch/ui/VideoCard.kt)与截图，核对作者大于描述、长文本和缺图。时间为零或缺失时显示“发布日期未知” |
| 封面按需复用（3） | [封面缓存](../../../src/main/java/com/blitzfeng/blitzwatch/data/library/CoverLoader.kt)、CoverRequestTest 及 CoverLoaderTest，核对同源、签名过期、尺寸与摘要、去重、取消、坏图、淘汰和作用域隔离 |
| 更新反馈与位置恢复（4） | [网格](../../../src/main/java/com/blitzfeng/blitzwatch/ui/VideoGrid.kt)、LibraryScreenTest 和 VideoHomeTest，核对配置、首建、失败保留、刷新插入 25 条、锚点移除、设置返回、非零偏移与窗口切换 |

## 集成复测

主工作区使用本地 SDK、离线 Gradle 缓存和专用 WatchP21 模拟器。Android 14，720 × 1600 px，320 dpi，飞行模式。JVM 通过回环 HTTPS 站点测试封面请求。设备注入合成资料与图片，截图使用 Compose 指定的可用窗口。未触及真实账号或媒体。

- 构建仅执行 Debug。两款应用的 `signingReport` 中 Debug 和 Release 四项证书 SHA-256 一致。`apksigner verify --print-certs` 核对两份 Debug 实包相符，P1.2 旧调试包证书不同。Release 仅检查配置，收尾再打包。
- 3,000、5,000、10,000 条合成资料的首批 / 末页耗时依次为 71 / 20、37 / 12、58 / 29 毫秒。一万条时读取前、首批后、末页后 PSS 分别为 188751、190003、190863 KiB。
- 本机查询计时包含离线重开后的基线读取和首批资料，不含 Compose 绘制和图片解码。首批读取 96 条，每次最多保留 144 条。PSS 是进程采样，不能代表峰值或实车水平。
- 两个仪器进程分别执行 `ConnectionScreenTest#manualLoginSelectionSaveRestartExpiredSessionAndSwitch`，传入 `p11Restart write`、`p11Restart read`。断网重启后仍选中第二个空库，读取阶段未重取索引。
- 集成复测包 `BlitzWatch-P2.1-debug.apk` 的 SHA-256 为 `10EBEAA637FCAF025AE506FFCEA5D7295255F84D7538A3D9CD9F973680C109D6`，本地留存于 `build/blitzwatch-p21/`，未提交 APK。

## 实际首页

| 窗口 | 深色 | 浅色 |
| --- | --- | --- |
| 车机竖屏 720 × 1100 dp | ![车机深色](p21-720-dark.png) | ![车机浅色](p21-720-light.png) |
| 手机 360 × 800 dp | ![手机深色](p21-360-dark.png) | ![手机浅色](p21-360-light.png) |
| 车机横屏 1024 × 600 dp | ![横屏深色](p21-1024-dark.png) | ![横屏浅色](p21-1024-light.png) |
| 强制车机 320 × 640 dp，1.6 倍字体 | ![窄屏深色](p21-320-dark.png) | ![窄屏浅色](p21-320-light.png) |

[末行与未知日期](p21-last.png) · [更新失败后保留网格](p21-failed.png)

首轮横屏日期落到屏外，窄屏大字时导航换行。复测确认收短宽横屏卡片后第一行显示完整，窄屏左栏标题可读。宽度变化时按原作品定位，行高不同则取消旧像素偏移。同尺寸保存与恢复通过 Compose 状态恢复测试。

## 验证边界

- 仅验证 A01、A39、A41、A42 的首页部分。P2.2 接入筛选、搜索与排序，正式播放、续播、离线标识和列表另行实施。
- 真实网盘取图、实体手机、汉 EV 中控、物理旋转和有数据网格的真实系统进程回收仍待复测。单张封面超过 4 MiB、损坏或系统不支持解码时显示占位。
