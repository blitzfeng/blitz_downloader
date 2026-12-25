# 东看看 P1.2 · 本机视频库与增量更新验收

[进度](../../progress.md) · [本机库设计](../../data-model.md) · [OpenSpec](../../../../openspec/changes/archive/2026-12-25-blitzwatch-local-video-library/proposal.md) · [独立会话记录、两轮数据与复测命令](../../../../openspec/changes/archive/2026-12-25-blitzwatch-local-video-library/verification.md)

2026-12-25。实施基线 `76de90b`，分支 `bw/p1-2-local-library` 交付 `db3c650`，已快进集成本地 `master`。工程验收通过，已于 2026-12-25 归档。验收范围限 A17、A41、A42 的资料部分。

## 主会话复核

| 维度 | 结果 |
| --- | --- |
| 完整性 | 4 类规划材料、2 份增量规范、16/16 项任务，活动变更和 10 份正式规范均通过严格校验 |
| 正确性 | 6 条需求、16 个场景均有证据。双构建通过，58 项 JVM 与 24 项设备测试通过，两阶段跨进程恢复另外执行 |
| 一致性 | 复用只读授权、v1 校验、公共设置组件和 DataStore。只在东看看使用独立 Room 文件。没有修改下载器、网页、公共库或网盘格式 |

### 场景对照

代码位置以交付提交为准。参见[数据库代码](../../../src/main/java/com/blitzfeng/blitzwatch/data/library)、[连接代码](../../../src/main/java/com/blitzfeng/blitzwatch/data/connection)、[主机测试](../../../src/test/java/com/blitzfeng/blitzwatch)和[设备测试](../../../src/androidTest/java/com/blitzfeng/blitzwatch)。

| 需求与场景 | 关键位置 | 验证方式 |
| --- | --- | --- |
| 本机库隔离和持久性（2） | `WatchDatabase.kt`、`LibraryDao.kt:27` | WatchDatabaseTest 覆盖同名键、不同账号、地址前缀与库。断网重开只见目标库 |
| 发现和校验发布（4） | `CloudMediaResolver.kt:63–115`、`LibraryImport.kt:17` | CloudMediaResolverTest、ConnectionRepositoryTest 对照同版零索引、缺损修复、跨版、冲突和坏索引。保留 `refresh=false` 与签名重取上限 |
| 差量原子提交（3） | `LibraryImport.kt:46、103`、`CloudConnectionRepository.kt:46` | 数据库审计记录仅变动标签及两条关联，作品和资源零写入。移除再恢复沿用身份。触发器注入故障、主动取消、旧基准及 A→B→A 分别验证 |
| 本机查询（2） | `LibraryDao.kt:27–65` | WatchDatabaseTest 每次读取 50 条，逐页核对全量 ID、同值与未知时间顺序、作者和标签反查。主会话独立核对 Room 导出结构 |
| 建库与更新反馈（3） | `MediaLibraryRepository.kt:43–102`、`WatchNavigation.kt` | LibraryWorkflowTest、LibraryScreenTest 和 SettingsRepositoryTest 覆盖去重、初次失败重试、关闭启动检查、保留本机资料、重新登录和新增 25 条仅提示一次 |
| 双端手动连接（2） | `ConnectionEditor.kt`、`CloudConnectionRepository.kt:123` | ConnectionScreenTest 验证未保存时无入库，保存复用已验索引，切换后恢复有效空库，两入口及列表服务状态独立 |

审查时修正了首次发现与日常检查对版本冲突的不同处理。首次验证结果在内存中交给入库流程，保存时不重复下载索引。逐个作用域检查同一序号对应多个版本或同版本占用多个序号，异常时停止更新。

### 主工作区复测

- Windows、JBR 17、Android 14 专用模拟器 WatchP12，飞行模式。使用合成资料与模拟响应，未连接真实网盘。设备安装经过核对的 Debug 包，SHA-256 为 `765E2044B665D645DBC15D2520138EB1EB710DADE8E6F0850FFDFE5C3B681ABA`。
- 东看看 41 项、公共协议 16 项和设计系统 1 项 JVM 检查通过。Lint 无错误，保留原有 `OldTargetApi` 警告。Release 未签名，清单关闭应用备份与明文流量，含 Room 实现，未见测试生成器、截图开关或测试视频。
- 在主机 SQLite 3.53.0 内存库执行 Room 首版 schema 的 DDL，再检查 `EXPLAIN QUERY PLAN`。下载时间、发布时间、点赞数三种排序均按库和可用状态走复合索引，无额外临时排序。标签反查命中覆盖索引。此项仅确认主机计划，Android 正确性由实际设备套件验证。

```powershell
.\gradlew.bat :blitzwatch:testDebugUnitTest :blitzwatch:assembleDebug :blitzwatch:assembleRelease :blitzwatch:assembleDebugAndroidTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest --offline --max-workers=3 --console=plain --continue
openspec.cmd validate blitzwatch-local-video-library --strict
openspec.cmd validate --specs --strict
```

主会话额外复跑 `p11Restart` 的写入、强制停止和读取流程。关闭启动检查后，以测试专用加密记录和 Room 文件恢复第二个库，保留有效空库状态，索引请求为零。此项不等于已支持离线播放。

## 规模测量

主会话完整套件运行 176 秒。下表是独立工作树两轮之后，主工作区执行 `WatchDatabaseTest` 的第三轮实测。

| 短视频数 | 索引字节 | 建库 ms | 重开定位并取 50 条 ms | 采样起始堆字节 | 采样最大堆字节 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 3,000 | 1,852,802 | 3,756 | 17.033 | 58,433,728 | 81,177,048 |
| 5,000 | 3,089,354 | 4,037 | 13.532 | 78,692,992 | 92,597,304 |
| 10,000 | 6,180,727 | 6,526 | 12.664 | 79,264,712 | 79,412,056 |

10,000 条在三轮中的导入耗时为 8.58、12.98 和 6.53 秒。导入含校验和数据库操作，不含网络。重开未清系统页缓存，首批耗时不含 UI 与封面渲染。进程内每 20 ms 采样 ART 已用堆与原生已分配堆之和，受前轮存活对象和回收影响，不能按档位直接外推实际峰值。合成索引字段长度固定在本次样本范围内，实际容量仍取决于混合媒体与摘要内容。

## 界面记录

使用 `p12Screens=true` 捕获 Compose 测试根节点，合成库含 3 条视频。下表为测试窗口 dp，导出的图像像素受宿主密度和缩放影响。窄屏大字允许换行和滚动。

| 测试窗口 | 首页 | 设置 |
| --- | --- | --- |
| 手机 360 × 800 | [浅色](home-360-light.png) · [深色](home-360-dark.png) | [浅色](settings-360-light.png) · [深色](settings-360-dark.png) |
| 车机 720 × 1100 | [浅色](home-720-light.png) · [深色](home-720-dark.png) | [浅色](settings-720-light.png) · [深色](settings-720-dark.png) |
| 车机 1024 × 600 | [浅色](home-1024-light.png) · [深色](home-1024-dark.png) | [浅色](settings-1024-light.png) · [深色](settings-1024-dark.png) |
| 窄屏 320 × 640，字体 1.6 倍 | [浅色](home-320-light.png) · [深色](home-320-dark.png) | [浅色](settings-320-light.png) · [深色](settings-320-dark.png) |

## 待验证与后续

- 真实 OpenList 部署、实体手机、DiLink 3.0 未实测。只读目录可能受服务端缓存影响，刚发布的数据可能稍后才可见。
- P2.1 接入真实封面与卡片列表，P2.2 继续验证组合筛选。当前未验证真实点播、完整队列和原件离线播放。本次未修改下载器和公共库，未重跑下载器测试。
