# 东看看 P2.2 筛选、搜索与排序验证

2026-12-25，独立树 `91dc/BlitzDownloader`，本地分支 `bw/p2-2-video-filtering`，基线 `f2c8b322020e53f61918f89e51dbc9351a3fca4d`。仅验证浏览部分。

## 数据与接口

- `VideoQuery` 按稳定键组合条件。作品搜索用 `instr(lower(...),lower(?))` 查原描述、作者名，剔除前后空白。作者计数在其余条件下计算。标签和作者候选分别按类别查询，同名项按稳定键顺序前置编号。快捷搜索从其余条件仍命中的原作者名中选取，排除空值与重复项。
- `MediaLibraryRepository.window(revision, index, anchor, query)` 在事务内读取计数、锚点排名和窗口。每页 48 条，窗口最多 144 条。`orderedIds(revision, query)` 仅按需返回同规则的完整有序作品 ID。版本、作用域或本次激活不再匹配时拒绝结果。预览、候选与网格分别绑定当前查询，旧查询不能回写新状态。
- Room v1 → v2 只新增 `watched_videos`，以本机库与作品为联合主键、外键。不改公开索引、远端接口、签名或原有六张表。普通浏览没有已看写入和已看角标。真实历史写入和判定时点留待 P3.3。
- `SettingsRepository` 沿用本机 DataStore 的单键事务保存排序，旧偏好和未知值默认最近下载。条件、面板、草稿与锚点按本机库保存到 Compose 重建状态，切库时失效。

## 复测

在仓库根目录使用本机 JDK 17、离线 Gradle 缓存。设备仅为 WatchP22，Android 14 / API 34，720 × 1600 px、320 dpi，飞行模式。实际执行时用 SDK 下的 adb。以下命令均为 Debug。

```powershell
.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:testDebugUnitTest --offline
.\gradlew.bat :blitzwatch:lintDebug --offline
adb -s emulator-5582 emu avd name
adb -s emulator-5582 shell settings get global airplane_mode_on
adb -s emulator-5582 install -r blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5582 install -r blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
$runner = 'com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner'
adb -s emulator-5582 shell am instrument -w -e p22Screens true $runner
adb -s emulator-5582 logcat -d -s P22Query:I
adb -s emulator-5582 shell am instrument -w -e class com.blitzfeng.blitzwatch.VideoHomeTest#coldStartOrder -e p22Restart write $runner
adb -s emulator-5582 shell am instrument -w -e class com.blitzfeng.blitzwatch.VideoHomeTest#coldStartOrder -e p22Restart read $runner
openspec.cmd validate blitzwatch-video-filtering --strict
git diff --check
git diff --cached --check
```

## 验证结果

- P2.1 覆盖升级。原 Debug APK 哈希与 P2.1 验收记录一致。使用原包和原测试包执行 `ConnectionScreenTest#manualLoginSelectionSaveRestartExpiredSessionAndSwitch` 加 `-e p11Restart write`，再以 `install -r` 覆盖为 P2.2 Debug 与测试包，执行同用例加 `-e p11Restart read`。各 1 项通过，原授权范围与有效空库离线恢复。
- 非空迁移。另用原始 `1.json` 的建表、索引及 Room 元数据创建真实 v1 文件，插入有效库版本、作者、标签、作品、关联、封面及视频引用。打开触发 Room 自动迁移后关闭并重开，核对版本、完整性、组合条件、封面及默认未看。没有破坏性迁移。
- 冷启动。两次独立仪器进程使用 `WatchViewModel` 和正式本机偏好，先滚动再切换最近发布与点赞最多。重启后核对显示的排序和首项，最后恢复最近下载。两个阶段各 1 项通过。
- 网络测试限回环或本机拦截，设备界面仅用合成库与合成封面。未触及真实网盘、个人媒体、实体设备或发布包。
- 查询正确性。覆盖同名稳定键、中文、英文、空白、百分号、下划线、引号、摘要不参与检索、1,101 枚候选键、网盘标记、无效作品与已看隔离。库版本变化后旧查询返回空引用，之前导出的序列保持原样。
- 切库。用挂起的 Room 事务阻挡旧分页、候选、计数预览与完整 ID 查询，期间切换到其他账号再切回。释放事务后四个旧请求均被拒绝，新请求按当前账号和版本返回。Compose 另测快速切库消除面板、草稿与条件。
- 排序 JVM 测试在独立目录重开 DataStore，覆盖缺失、未知值和原布局偏好。东看看 Debug JVM 共 45 项通过，0 跳过。Debug lint 为 0 错误、1 条既有 `OldTargetApi` 警告。
- 模拟器全量 44 项通过，用时 357.521 秒。日志保留在独立树 `blitzwatch/build/p22-instrumentation.txt`。包含原 P1 连接、空库与失败回退，P2.1 下载时间排序、封面复用、位置恢复与窄屏，P2.2 新增查询、迁移、切库和双端交互。
- 双端验证。车机作者选择后叠加两枚标签，同时满足命中 1 条、满足任一命中 3 条。候选查找不改变网格，切换日夜保留面板，搜索快速替换和逐项移除后计数正确。手机草稿预览 6 条时网格仍有 12 条，关闭与返回放弃草稿。搜索切换作者后核对候选类型，快捷词命中 3 条，清空恢复 12 条。输入法弹出时查看按钮可见。无结果可清空并保留排序。
- 锚点与刷新。已选作者、非零偏移时进入设置再返回，资料从 120 项增至 144 项后同一作品的顶部位置不变。草稿打开时更新为 2 项，预览重算为 0，消失的作者仍可逐项移除。重建测试先应用关键词并滚动，再打开标签修改草稿，重建后核对面板、预览、取消、关键词及原偏移。手机切至车机不会自动提交草稿。

- 全量回归期间进一步区分候选、预览与快捷词的读取用途，给确认按钮补充提交时的草稿和版本核对。最终 Debug 包 SHA-256 为 `CD52E4C8C01F9A08536050775177CF0A2960A70F6920B4CAB8E9346768E23F5C`。重新构建、JVM 和 lint 后，在该包上定向重跑 `phoneDraftSearchCancelAndNoMatches`、`filteredNonZeroAnchorAndStaleDraftOnRefresh`、`changingLayoutOrScopeCannotSubmitOldDraft`、`carFiltersAndWindows`、`savedGridRestoresNonZeroOffset`，5 项通过，耗时 81.71 秒，日志为 `blitzwatch/build/p22-final.txt`。
- OpenSpec 本变更严格校验和 Git 差异空白检查通过。未修改下载器和共享组件。

## 离线规模测量

`VideoQueryTest.offlineCombinedWindowsMatchEveryIdAndRankAtThreeScales` 导入合成资料后关闭重开数据库。固定作者、两枚标签任一、原描述关键词、收藏和未看。数值为单轮首批窗口 / 完整 ID 导出毫秒数，不含建库、Compose 绘制与封面解码。各次窗口先核对当前版本，再从本机查询。独立计算预期顺序，逐页核对每页首项排名、全部 ID、去重、同值、空值与末项。

| 原始条数 | 命中 | 最近下载 | 最近发布 | 点赞最多 |
| ---: | ---: | ---: | ---: | ---: |
| 3,000 | 1,500 | 14 / 12 | 22 / 25 | 14 / 17 |
| 5,000 | 2,500 | 16 / 18 | 12 / 22 | 13 / 19 |
| 10,000 | 5,000 | 30 / 42 | 20 / 39 | 28 / 40 |

上表为首次定向测量。全量回归中同一用例再次通过。按最近下载、最近发布、点赞最多顺序，3,000 条为 24 / 20、139 / 41、30 / 44 毫秒，5,000 条为 35 / 31、15 / 24、14 / 19 毫秒，10,000 条为 29 / 50、18 / 29、21 / 28 毫秒。单次模拟器计时有波动，未作为实车性能结论。

## 截图与边界

`VideoHomeTest` 加 `-e p22Screens true` 在被测应用的 `cache/p22-*.png` 留图。独立工作树另存于 `blitzwatch/build/p22-screens/`，不提交二进制证据。手机弹层使用系统整屏，其他布局使用 Compose 指定窗口。仅用合成封面，不显示未接入的离线、播放与续播状态。

- `p22-car-dark.png`、`p22-car-light.png` 对照车机作者稿。720 × 1100 dp，作者侧栏、当前条件与两列结果并排。另有 `p22-landscape.png`（1024 × 600 dp）、`p22-narrow.png`（320 × 640 dp，1.6 倍字体）和 `p22-car-search.png`。
- `p22-phone-light.png`、`p22-phone-dark.png` 对照手机标签稿。360 × 800 dp，正文补充本机已看三态。另有 `p22-phone-ime.png`、`p22-phone-search.png` 和 `p22-phone-empty.png`。

- `p22-activity.png` 为独立树额外保留的正式入口冷启动截图。用 `adb -s emulator-5582 shell am start -W -n com.blitzfeng.blitzwatch/.MainActivity` 打开未配置首页，核对系统栏和底部手势区。弹层截图的测试容器也应用系统栏内边距。

A01、A02、A34、A39、A41、A43 仅覆盖本期浏览交互。两份独立数据库模拟两端观看状态，未验证双实体设备、汉 EV 实车触达或真实站点。播放、队列、历史写入及预加载不在本次交付范围。
