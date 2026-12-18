# 失联媒体恢复第一版验收与交接

本版在「设置 → 恢复失联记录」提供扫描、查询、人工审核和新增记录的入口。扫描可以单独运行。查询由用户发起，从本地文件名或证据图提取作品 ID，向抖音作品详情接口查询作者、描述和发布时间。本地匹配与预览使用手机上的媒体。作品 ID 缺失时，可由用户补充 ID 或分享链接。原来的标签和观看历史无法从作品详情取回。

## 验收环境

Android 14（API 34）模拟器，固定序列号 `emulator-5562`，使用独立包 `com.blitz.downloader.recoveryvalidation`。媒体、登录态、数据库记录和详情响应均为合成数据。设备验证使用实际的 Room、SQLite、文件描述符、前台服务和 Compose 页面。SAF 测试通过 Android DocumentsContract 连接进程内的合成 DocumentsProvider。

原电脑留存的验收包为 `app/build/outputs/recovery/BlitzDownloader-recovery-v32-debug.apk`，大小 19,978,563 字节，包名 `com.blitz.downloader`，Room 版本 32。已从 APK 读取 Manifest 并验证 V2 签名。下表的文件摘要对应这份留存副本。此轮真机安装及真实账户查询次数为零。

| 校验项 | SHA-256 |
| --- | --- |
| APK 文件 | `84fc6cb3017cbce78ad41b2e70b142e0e7fed646732dde4b41698c2e1ff3f86c` |
| 签名证书 | `84e3c4e7fe4a940f2ef74efe2186e400f5492267ef4e86ff84c3ed8532539436` |

2026-11-27 验收通过 272 项 JVM 单元测试和 22 项 Android 模拟器测试，两组均为零失败、零跳过。OpenSpec 严格校验与 Debug 构建通过。当前只安装了 API 34 系统镜像。最后针对 API 24–28 调整了已授权 SAF 目录的优先级，重新构建主包并复核 JVM 测试；旧系统分支仍待相应系统镜像验收。

### 场景记录

| 场景 | 核对内容 |
| --- | --- |
| 数据库升级 | 合成 v18 与 v31 升到 v32，逐表比对样例行和外键。另在迁移后的 v31 样例库上执行扫描、模拟中断、手动继续查询、确认、备份和提交。重新打开后核对原行、标签、反馈、媒体字节及导出。缺少迁移时能重新读取原始数据库。 |
| 读取权限 | File 和 SAF 均可读取视频、获取尺寸、按原始字节导出。通过模拟器回环 HTTP 实际下载 SAF 媒体生成的 ZIP，解包后核对文件名和全部字节。撤销授权后保留下载记录和媒体。 |
| 查询 | 模拟成功、登录或访问受限、限流、网络错误、非法详情、作品 ID 不一致及响应超限。缓存、重试及账号变化单独覆盖。 |
| 匹配及复核 | 多副本、类型或时长不符、相似封面、图集缺号进入复核。批量确认只包含本页可确认的作品。图集可以更换主图，选择保留图片与实况视频，导出顺序与选择一致。无合理召回时没有打开视频。取消抽帧后 SAF 文件描述符已关闭。 |
| 写回 | 同一 ID 被普通下载抢先插入时跳过。预览后增加同作品副本、移走主文件或用同大小内容替换，原选择均会过期。事务中第二项失败会回滚第一项。51 项拆成 50+1，第二批备份失败后保留已提交的 50 项，剩余 1 项可重新预览和备份。 |
| 备份 | 写前独立快照可回读，包含已有业务数据和七张恢复表。空间不足、不可写、摘要损坏时阻断提交。已发布备份与中断批次可在重开时重新核验。 |
| 页面 | 打开页面只显示概况。通过页面扫描、查询、查看本地视频、确认关联、取消预览、再次提交并打开历史。停止服务后手动续跑，按系统 Home 键后任务继续，返回同一页面显示持久化结果。测试检查了媒体字节、标签、观看与偏好版本。 |
| 管理 | 合成数据验证媒体尺寸、导出内容、图集成员顺序及后续手动标签修改。恢复时的原下载时间、观看、导出与标签编辑历史保持未知。 |

## 性能样本

规模用例创建 2,500 个视频文件项和 3,300 张证据文件项，去重后有 1,200 个作品 ID。大多数文件使用微型合成内容，另含可解码视频；详情由测试直接提供。因此耗时只描述本机模拟器的索引、匹配与数据库写回。完整视频的读取时长及真实账号的接口耗时需在实际使用时测量。

最后一次完整运行中，扫描 5,800 个文件耗时 15.618 秒，匹配 1,200 个作品耗时 6.965 秒，单条已确认视频的备份和提交耗时 4.893 秒。备份文件为 6,684,672 字节，按 100 毫秒间隔采样的进程 PSS 峰值为 135,585 KiB。主机当时也在运行 Gradle 构建。

## 尚待验收

- Android API 24–28 的系统读取权限、API 29 的目录选择器，以及手机厂商提供的 SAF 授权和撤销流程。
- 已登录真实账号通过普通 HTTPS 请求取得详情的可用性。接口返回 401/403 时会暂停。只有文件名而且也没有证据图或分享链接的作品，可能长期停留在待识别列表。
- 用户点击系统通知中的暂停、系统强制终止整个进程，以及在真实手机设置中撤销授权后的完整使用体验。当前测试覆盖停止和重启服务、实际 Home 键、Activity 重建、数据库重开和中断状态重建。
- 手机和另一台电脑经实际 Wi-Fi 传输，以及不同厂商视频解码器对用户原始媒体的支持。自动化测试中的源媒体和接收端都在模拟器上。

## 换电脑继续开发

本次交接分支为 `codex/media-recovery-handoff`。首次检出可执行 `git clone --branch codex/media-recovery-handoff https://github.com/blitzfeng/blitz_downloader.git`。已有检出时，在仓库根目录运行以下命令。Windows 示例在 PowerShell 7 上验证。

```shell
git fetch origin
git switch codex/media-recovery-handoff
git pull --ff-only
```

换机前额外导出了一份仅包含 Git 暂存文件的独立副本，使用本机 SDK 和已缓存的依赖重新生成主包 Debug APK，272 项 JVM 测试全部通过。构建全过程使用合成测试数据。

| 变更 | 该从哪里接手 |
| --- | --- |
| 失联媒体恢复 | Room v32，首版已实现。OpenSpec 已核对 39/40 项，新机器可优先验收任务 2.1 中的 API 24–28 和 API 29 存储权限。[任务清单](../openspec/changes/recover-unlinked-media/tasks.md) |
| 自动备份 | 冷启动、返回前台时执行五天备份和三十天清理策略；失联恢复前副本独立保留。验证包只在自身私有目录测试普通备份，不会清理主包的公共备份。自动备份的独立任务清单仍待逐项验收。[使用说明](database-auto-backup.md) · [任务清单](../openspec/changes/auto-backup-database/tasks.md) |
| 偏好学习 | Room v31 引入的案例、任务与规则表保留在 v32。接着核对开放的验收项。真实个人样本对标签质量、耗时及费用的影响尚待衡量。[使用说明](ai-preference-learning-v1.md) · [任务清单](../openspec/changes/learn-local-ai-preferences/tasks.md) |

1. 配置 JDK 17 和 Android SDK Platform 36，安装 SDK Build-Tools 与 Platform-Tools。让 Android Studio 为此检出生成 `local.properties`，或在本机配置正确的 SDK 路径。使用仓库的 Gradle Wrapper。首次构建需要下载缺少的依赖。
2. 只构建主包及运行 JVM 测试时，在 Windows 执行 `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug`；macOS/Linux 使用 `./gradlew :app:testDebugUnitTest :app:assembleDebug`。主包输出到 `app/build/outputs/apk/debug/app-debug.apk`。两种包共用此输出路径，构建验证包后若需主包，须再次执行这条无验证参数的构建命令。
3. Windows 模拟器回归使用仓库中的 PowerShell 脚本。用 Android Studio 创建所需 API 的 AVD，在已配置 SDK 命令路径的终端执行 `emulator -list-avds`，选定测试 AVD 后运行 `emulator -avd <AVD名称> -port 5562`。用 `adb -s emulator-5562 shell getprop ro.build.version.sdk` 核对系统版本。每次只在该端口运行一台测试模拟器。
4. 构建独立验证包后立即运行以下脚本。脚本核对模拟器、两个 APK 的包名、签名以及 instrumentation 的目标，再覆盖安装到固定模拟器。个人手机、登录 Cookie 和 AI Key 都不是复测依赖。

```powershell
.\gradlew.bat -PrecoveryValidation=true :app:assembleDebug :app:assembleDebugAndroidTest
.\tools\recovery\run-emulator-tests.ps1 -Class 'com.blitz.downloader.data.RecoveryDatabaseTest,com.blitz.downloader.data.RecoveryDocumentsTest,com.blitz.downloader.data.RecoveryWorkflowTest,com.blitz.downloader.activity.MediaRecoveryScreenTest,com.blitz.downloader.activity.MediaRecoveryInteractionTest'
```

上面的完整回归在 API 34 通过，测试夹具使用了较新平台的 DocumentsProvider 测试 API。补验旧版本时，分别在 API 24–28 和 API 29 的独立模拟器核对权限授予、拒绝、重新授权、只读扫描及备份写回，按实际运行系统记录结果。

Git 同步源代码、Room schema、合成测试素材及规范。原电脑的验收 APK、`recovery-local/` 内的个人备份、媒体清单与事故盘点原稿需单独传递。换电脑继续开发或模拟器验证可直接使用仓库。若要继续同一台手机的任务，扫描、查询和已提交批次的进度保存在手机数据库中。[中断续跑说明](media-recovery.md#中断后从哪里继续)

## 列表页恢复回归

macOS 或 Linux 使用项目的独立验证包，先启动端口为 5562 的 API 34 模拟器，再在仓库根目录执行以下命令。脚本会从 APK 核对包名、签名与 instrumentation 目标，校验通过后安装到固定模拟器。测试中的作品页和封面均为合成数据。

```shell
./gradlew -PrecoveryValidation=true :app:assembleDebug :app:assembleDebugAndroidTest
bash tools/recovery/run-emulator-tests.sh com.blitz.downloader.activity.ListRecoveryControlsTest,com.blitz.downloader.data.ListPageRecoveryFlowTest,com.blitz.downloader.data.RecoveryWorkflowTest,com.blitz.downloader.data.RecoveryDocumentsTest,com.blitz.downloader.data.RecoveryDatabaseTest,com.blitz.downloader.activity.MediaRecoveryInteractionTest,com.blitz.downloader.activity.MediaRecoveryScreenTest
```

分页用例验证点击前的本地快照构成固定批次。测试占用备份锁，核对写入挂起时普通浏览仍显示新页，而且新页只在单独提交后参与匹配。另验证空批次、账号隔离、列表返回 403 不生成快照，匹配与重试的列表、详情请求增量均为零。生成主应用安装包时重新运行不带 `-PrecoveryValidation=true` 的 `:app:assembleDebug`。

### 完整同名封面及旧待复核项

本轮主包通过 277 项 JVM 测试，独立验证包在 Android 14 完成 29 项设备测试。使用一秒与三秒的合成视频，列表快照按相反顺序跨页提交，检查 `downloaded_videos.filePath` 和 `coverPath` 均分别指向原名与带全角编号的文件。模拟升级前的扫描和旧待复核项，验证错配封面的旧选择无法提交，重新匹配可自动恢复。另覆盖半角编号、缺原名封面、同名同时长需要复核、已有记录占用了原名文件和重复提交。

中间一次全量回归的人工审核界面测试等待勾选框时超时。最终构建的全量回归通过，该用例另行复跑亦通过。个人手机上的实际媒体命中率仍待核对。主包文件 `app/build/outputs/recovery/BlitzDownloader-list-recovery-debug.apk`，SHA-256 为 `2e24406d2d8bb0f16e263d6bf3afb8bb38d9910d4efd5a27fc4bb7690783187b`。

### 人工确认后重访列表

在同一次扫描中预置两个带“画面证据不足”的同作品候选。人工确认编号副本后，复核页过滤备选路径。模拟旧观察时间超过 24 小时，同账号新页只改变点赞数和收藏数时，原确认与预览仍有效，写回后核对实际视频和封面路径。另验证作品文案改变且旧文件名无法命中、仅排除一个候选、普通下载先入库等情况。最终通过 277 项 JVM 测试和 32 项 Android 14 独立设备测试。主包沿用上述路径，此版 SHA-256 为 `5c0ff5cd1e1dae2d2b5f95f951a2a900341f013c921d0a19fcb03745c4fe7c8a`。

### 在“需复核”确认并写入

Android 14 独立包从“需复核”选中带编号的视频并点击“确认并写入”，核对数据库中的同名视频、封面路径和另一条仍待写回的确认。随后在同一页提交“写入全部已确认”，验证资料过期时保留选择，备份失败时下载记录不变，恢复备份目录后点击同一按钮成功写入。51 条已确认候选的数据库用例覆盖跨页读取、分为两个批次和只重试剩余记录。最终通过 277 项 JVM 测试及 32 项 Android 14 模拟器测试。主包 SHA-256 为 `0e10a419390b17e9c6d2a200fade1c1ee676e71ffacf00acc7f00fe3f6d3cef2`。

### 还原管理卡片与旧记录的抖音关系

Room v33 的回归使用实际 v32 建表语句和合成旧记录，覆盖升级时补齐喜欢、命名收藏夹、夹 ID、排序时间、待写回确认及本账号喜欢索引。独立包在喜欢、收藏和指定收藏夹分别提交分页，核对数据库的作品字段、关系和本机操作次数，再绑定实际管理卡片检查显示「♥ 喜欢」和夹名。管理页已经打开时也能收到补全结果。人工确认测试覆盖预览后取得新归属以及重复提交。

最终通过 278 项 JVM 测试、38 项 Android 14 模拟器测试。正式应用 ID 的调试主包 SHA-256 为 `2aa83a83f3faac98fdc7278e4b6df9674f120aa5fd6c126a02440a0870e9a309`。已按用户要求覆盖安装到 PHY110，核对设备端 APK 摘要相同，系统首次安装时间和应用 ID 保留。实际个人作品的关系由用户打开管理页后查看。

## 作者 Posts、点赞索引与未匹配排序

Room v34 使用 v33 schema 生成增量迁移。Android 14 独立包验证了升级后原字段的值，以及旧点赞索引、浏览锚点、续页游标的保留。深页样例包含 2,000 条旧索引，再追加完整新页，覆盖第 50 条中断、重新进入、匹配中新增作品、跨批重名、已完成范围去重、旧资料再次出现后直接写回。抽屉里的旧作者线索可实际跳到 Posts。排序测试验证了跨页作者计数、带下划线的已知昵称、图片及远端资料、绑定后重排，以及界面的排序切换。

本轮全部 278 项 JVM 测试、46 项 Android 模拟器测试和 15 项 OpenSpec 严格校验通过。备份整库还原测试会关闭进程级 Room 单例，因此在同一 instrumentation 进程内将该套件排在依赖原单例的界面测试之后。主包已通过同签名覆盖方式安装到 PHY110，安装后 APK 摘要与本地构建一致，首次安装时间保留。

含话题的历史名称回归通过 279 项 JVM 测试、48 项 Android 14 独立模拟器测试。用开头、中间、结尾的半角与全角话题，以及纯话题文案对照下载名称。设备样例覆盖旧未命中占位的离线重算、保留完整描述、已确认和已排除的选择、去话题后同名同时长作品及带编号封面的配对。
