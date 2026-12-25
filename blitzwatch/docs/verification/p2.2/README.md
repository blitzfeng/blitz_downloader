# 东看看 P2.2 · 筛选、搜索与排序验收

[进度](../../progress.md) · [交互基准](../../ui.md#home) · [筛选规范](../../../../openspec/changes/archive/2026-12-25-blitzwatch-video-filtering/specs/blitzwatch-video-filtering/spec.md) · [首页调整](../../../../openspec/changes/archive/2026-12-25-blitzwatch-video-filtering/specs/blitzwatch-video-home/spec.md) · [独立会话证据与命令](../../../../openspec/changes/archive/2026-12-25-blitzwatch-video-filtering/verification.md)

2026-12-25。基线 `f2c8b32`。独立工作树 `91dc/BlitzDownloader` 从分支 `bw/p2-2-video-filtering` 交付 `ed4c805`，快进集成本地 `master`。工程验收通过，P2.2 已于 2026-12-25 归档。

## 主会话复核

| 维度 | 结果 |
| --- | --- |
| 完整性 | 16/16 项任务，新增 5 条筛选需求、调整 2 条首页需求，共 19 个场景。活动变更和 12 份正式规范通过严格校验 |
| 正确性 | 主工作区 62 项 JVM 测试（东看看 45、公共协议 16、设计系统 1）、44 项设备测试通过。独立进程排序写入与读取各 1 项通过。lintDebug 无错误，保留一条既有 OldTargetApi 警告 |
| 一致性 | 复用本机库、DataStore、BlitzTheme 与 P2.1 封面和位置恢复逻辑。仅升级东看看本机数据库，下载器、公共库和 OpenList v1 格式未改 |

## 场景证据

| 要求与场景数 | 核对方式 |
| --- | --- |
| 车机原位筛选（2） | [首页](../../../src/main/java/com/blitzfeng/blitzwatch/ui/HomeScreen.kt)、[筛选面板](../../../src/main/java/com/blitzfeng/blitzwatch/ui/FilterPanel.kt)与 VideoHomeTest。选择作者后右侧更新，切换标签和搜索，收起仍保留条件 |
| 手机底部面板（2） | 作者直选，勾选“自然”预览 6 条，背景仍有 12 条。取消、再打开、多标签确认、搜索和输入法操作 |
| 组合查询（4） | [VideoQuery](../../../src/main/java/com/blitzfeng/blitzwatch/data/library/VideoQuery.kt)、VideoQueryTest。按稳定键区分同名项，核对全部和任一、字面关键词、网盘标记及不同站点、账号、库和独立数据库的已看结果 |
| 条件与状态（4） | [HomeFilters](../../../src/main/java/com/blitzfeng/blitzwatch/ui/HomeFilters.kt)、VideoHomeTest 与 SettingsRepositoryTest。核对草稿、单项移除、清空、无匹配、迟到结果、非零偏移、换库和重启 |
| 有序结果（2） | [HomeWindow](../../../src/main/java/com/blitzfeng/blitzwatch/data/library/HomeWindow.kt)与 VideoQueryTest。断网三档规模逐页比对完整 ID、排名和总数，旧版本拒绝读取 |
| 双端真实首页（3） | VideoHomeTest 与 WatchShellTest 覆盖原首页、两端导航、主题、窄屏与大字体。无匹配仍可修改条件，未开放的功能保持禁用 |
| 有序本机浏览（2） | HomeWindowTest 和 VideoQueryTest。无条件保持下载时间默认顺序，修改排序后同值按字符串 ID 降序，缺失值最后。切换库不沿用旧结果 |

## 集成复测

使用专用 Android 14 模拟器 WatchP22，720 × 1600 px、320 dpi、飞行模式，合成库与本机回环站点。可用窗口由 Compose 测试设置。手机弹层截图含模拟器系统栏。阶段仅构建 Debug。

- Room v1 的六张表定义与 v2 逐项一致，仅新增本机 `watched_videos`。核对带数据的旧库迁移和重新打开。已看记录来自测试注入，生产浏览流程没有写入。
- 两个独立进程分别运行 `VideoHomeTest#coldStartOrder`，依次传入 `p22Restart write` 和 `p22Restart read`，确认“点赞最多”与首项同时恢复。
- 主工作区测试包 `build/blitzwatch-p22/BlitzWatch-P2.2-debug.apk` 的 SHA-256 为 `6A06220295C4B91D6B790C33C2841B837C3CBD18FE14F2883EAC8A6288FA392C`。与 P2.1 Debug 签名一致，APK 不入库。

三档组合查询分别命中 1,500、2,500、5,000 条。以下为主工作区单轮首批窗口 / 全部 ID 耗时，单位毫秒。

| 合成库规模 | 最近下载 | 最近发布 | 点赞最多 |
| --- | --- | --- | --- |
| 3,000 | 50 / 30 | 12 / 13 | 9 / 15 |
| 5,000 | 18 / 18 | 12 / 21 | 15 / 18 |
| 10,000 | 355 / 117 | 21 / 88 | 19 / 25 |
| 10,000 第一次专项复测 | 25 / 36 | 19 / 29 | 17 / 27 |
| 10,000 第二次专项复测 | 26 / 34 | 19 / 32 | 16 / 25 |

两次单独执行 `VideoQueryTest#offlineCombinedWindowsMatchEveryIdAndRankAtThreeScales` 均通过，首次全量回归的 355 毫秒没有重现，原因未确定。计时不含建库、界面绘制和图片解码。数据用于观察模拟器波动，实际车机另测。

## 双端实测截图

| 样式 | 深色 | 浅色 |
| --- | --- | --- |
| 车机作者侧栏 | ![车机深色](p22-car-dark.png) | ![车机浅色](p22-car-light.png) |
| 手机标签预览 | ![手机深色](p22-phone-dark.png) | ![手机浅色](p22-phone-light.png) |

[车机横屏](p22-landscape.png) · [窄屏大字](p22-narrow.png) · [车机搜索](p22-car-search.png) · [手机搜索](p22-phone-search.png) · [手机键盘](p22-phone-ime.png) · [零匹配](p22-phone-empty.png)

## 审查记录与边界

- 快捷词从其余条件下有匹配作品的真实作者名生成，排除空名和同名展示编号。条件栏只在移除时计算新集合，避免为每枚标签预建整套条件。状态恢复校验所属库与切换次数。
- 本阶段覆盖 A02、A34、A39、A43 的本机浏览部分和 A01、A41 的相关场景。未验证实体手机、汉 EV 中控、真实账号及实车输入法。正式播放、已看写入与观看点、列表和离线任务按后续阶段接入。
