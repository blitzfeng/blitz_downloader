# 漏判诊断第一版验收记录

2026-12-14，Windows，JDK 17，Gradle 8.14.4，Room 41 → 42。实现与验证分开记录，未实测的设备行为保留在任务清单中。

## 隔离验收结果

本轮使用宿主机离线构建常规 Debug APK，包含 Robolectric 的 JVM 回归共 48 个套件、323 项，通过 323 项。21 项诊断测试全部通过，包括 DiagnosticArchiveTest 6 项、DiagnosticWireTest 3 项、DiagnosticTurnsTest 8 项、DiagnosticAndroidTest 3 项和 DiagnosticLearningTest 1 项。Android 14 隔离模拟器发现缓存路径包含系统别名，归档误判为路径越界。修复后保留对归档符号链接和越界路径的拒绝，并通过设备复测。

独立 Python 迁移和备份检查通过，离线可迁移性测试 6 项通过。另生成 100 份各自 UUID 不同的合成档案，离线校验全部通过。这项检查不包含设备批量抽帧和 UI 性能。

交付文件为 `build/diagnostics/BlitzDownloader-diagnostics-v42-debug.apk`，包名 `com.blitz.downloader`，大小 20,491,360 字节。apksigner 验证 V2 签名与项目证书一致。文件 SHA-256 为 `DCE805FC9972D822E7E8E73418D709198A4BD54A64D37EE2B34D7BBCE0E7C203`。

独立验证包和 Android 测试包构建通过。安装前核对两个 APK 均使用项目证书，instrumentation 目标为 `com.blitz.downloader.recoveryvalidation`。安装和测试均由固定 Android 14 模拟器执行。

隔离验收结束时 OpenSpec 已完成 26/27，共有 11 个不同的 Android 用例通过，含复测。隔离阶段使用合成资料与模拟服务，真实请求记录见下文的真机补验。

## 2026-12-15 真机补验

任务 6.2 通过，OpenSpec 已完成 27/27。

本轮只用当前小米 10。覆盖前核对了现有包和 Debug APK 的包名、版本与 V2 证书。通过 `adb install -r` 覆盖后，设备端 APK SHA-256 与交付文件一致，应用 UID 和首次安装时间均保持原值。应用正常打开，显示首次公共目录告知。

当前手机没有启用偏好学习规则。本轮选择用户批准的单条视频《叹姻缘太婉转》，真实请求限定为 OpenAI Responses。首次发送前核对服务优先级仅显示 OpenAI，实际档案记录的模型为 `gpt-6.1-terra`。打开原图时实际显示图 0，当次发送尺寸为 288 × 384，发送细节为 `high`。学习相关场景沿用前一轮隔离验证记录。

| 真机请求 | 发送范围与结果 | 输入 / 输出 / 合计 token |
|---|---|---|
| 首次分析 | 文案、标签词表等首轮资料，封面、3 张关键帧和 4 张历史参考图。返回纯欲、颜值、身材。偏好规则版本字段为空。 | 3,541 / 512 / 4,053 |
| 独立复查 | 同一模型与原始输入，按原序发送 8 张图，目标为穿搭、颜值。预览确认没有首轮回答、人工资料或对话。颜值首轮有建议，复查符合；穿搭首轮未返回，复查不符合并列出图号和条款。 | 3,512 / 510 / 4,022 |
| 手机组织第一轮 | 仅附图 0、两项标签的本地摘要和新问题。答复指出粉色无袖连衣裙，并按测试问题返回标记 `TEA145`。 | 212 / 61 / 273 |
| 手机组织第二轮 | 发送上一轮问答、两项标签摘要及新问题，无附图。答复复述了标记和衣着细节，并注明此次无图，无法重新核实。 | 107 / 167 / 274 |
| 额外的首次分析 | 导航时误触「AI 建议」。该次请求仍是同一已批准视频与同一 OpenAI 模型，生成第二份档案。 | 3,541 / 561 / 4,102 |
| Agent 首轮 | 在第二份档案空白建链，只发验收问题与自造标记。没有附图、本地摘要或对话，答复正确返回 `TEACUP62`。 | 58 / 243 / 301 |
| Agent 续问 | 预览显示云端续问，只输入新问题，没有重新附图或本地历史。档案记录与首轮为同一会话，答复仍返回 `TEACUP62`。 | 356 / 29 / 385 |

真机共 7 次 OpenAI 请求，合计 13,410 token（11,327 输入、2,083 输出），其中误触的额外分析占 4,102 token。用量取自服务响应，应用未获得账单金额。

开关单独验证。开启 Agent 时原档案仍为修订 10。两轮 Agent 完成后关闭开关，页面恢复「手机组织」，两份档案仍为修订 10 和 7，合计五条诊断及对话记录。开关操作未增加请求。全程没有保存标签建议或应用学习规则。

## 2026-12-15 诊断体验优化

追加 7.1 至 7.4。执行 `.\gradlew.bat :app:assembleDebug -PdiagnosticValidation=true :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin --offline --max-workers=2`，Debug 构建、JVM 回归及设备测试源码编译通过。JVM 与 Robolectric 共 49 个套件、328 项，无跳过或失败。新增合成图测试覆盖空白、极端曝光、失焦、大脸特写和短暂切场，另验证时间格式、不同标签和样例的选帧隔离、文件变化及恢复自动后的缓存选择。

仅在同一台小米 10 上对主包执行两次 `adb install -r`，第一次核对交互，第二次修复播放起点。两版均核对包名、版本、签名与安装后的文件摘要，UID 和首次安装时间不变。没有卸载、清数据、运行主包 instrumentation、保存人工纠正或调用 AI。

使用已批准视频的本地历史记录 #51。确认长条款可展开、收起。视频时长 16.333 秒，拖至 6.067 秒，前进一步为 6.167 秒。初版播放意外回到更早的同步帧，暂停在 3.386 秒。将该画面放入草稿，重新选择并取消后仍显示 3.386 秒。修复版在 Android 8 及以上请求最近普通帧，等待定位完成再开始播放。Android 7 仍使用系统旧版播放定位，确认时以暂停后的截帧为准。

同机复测修复版，从 6.167 秒播放，约 1.5 秒后点暂停，预览显示 7.457 秒和所选画面。取消后返回「从原视频选取补图」，没有新增补图。OpenSpec 严格校验通过。

本机没有启用学习规则，该记录也没有门槛图。真实长学习规则、具体标签下门槛图相关性和样例手选的端到端效果未在真机验证。新增设备测试仅编译，未安装独立测试包或改用其他设备。离线选图得分无法保证标签语义相关，保留人工指定入口。

最终 Debug APK 为 `build/diagnostics/BlitzDownloader-diagnostics-ux-v42-debug.apk`，21,744,967 字节，V2 签名校验通过。SHA-256 为 `05991959EB5301D9F92F1FB0C6199FFA03898CD8350558527D03527B90E914E2`。上方旧 APK 和真实请求费用属于此前验收。

## 2026-12-15 门槛图检查

追加任务 8.1 至 8.4。使用 `.\gradlew.bat :app:assembleDebug -PdiagnosticValidation=true :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin --offline --max-workers=2`。最终 50 个 JVM 与 Robolectric 套件共 332 项通过，零失败、零跳过。OpenSpec 严格校验通过。

- 合成画面验证模糊、曝光异常和明显偏离多数场景的筛选。样本不足、多镜头没有多数场景时不提示疑似无关。结果不代表标签语义识别准确率。
- 初次创建临时 SQLite 文件遇到 SQLITE_CANTOPEN，改用隔离的内存 Room。缓存变化测试发现需要核对预览时的缓存，补充时间点与内容摘要比对后，缓存移除、替换、样例理由或手选设置变化均跳过。测试还覆盖主样例与补充样例、优秀案例排除、缺图、重复确认、排除范围、原视频与已冻结优选图片保留。
- `TagThresholdActivityTest.checkOnlyDeletesAfterConfirmation` 使用独立验证包与合成视频，已编译，未在设备上运行。指定小米 10 在线后进入息屏状态，本轮只读核对设备与版本，未安装、未改手机数据、未发起 AI 请求。真实样例误报率和设备交互仍待实测。

交付 `build/diagnostics/BlitzDownloader-threshold-check-v42-debug.apk`，20,872,003 字节，包名 `com.blitz.downloader`，V2 签名与前版一致。SHA-256 为 `0F8E937FDAADBE06381B9320062F2B37701A7AD6CDD6630614F49C01F20CCA2A`。

## 2026-12-15 历史参考图检查

追加任务 9.1 至 9.4。检查入口见[检查历史参考图](ai-diagnostics.md#检查历史参考图)。本轮离线运行 51 个 JVM 与 Robolectric 套件，共 334 项通过，零失败、零跳过。Android 设备测试源码编译通过。

- `HistoryImageAuditTest` 使用临时文件和内存 Room。验证仅检查指定作品、同图多条反馈合并、只排除勾选的图片、重复确认不重复计数以及重新打开后仍生效。保留同作品的其他图片、其他作品的同路径图片、反馈、标签、参考资格与原文件。
- 缺图不可选。确认前图片内容、反馈或整案参考资格变化会跳过。新分析在缩放前用原图摘要匹配排除记录，同一路径写入新内容后可以重新参与参考。记录只保存在本机，不随业务库备份迁移。
- 沿用门槛图的本地画面检查。无原视频或可比较画面不足时不判断场景相关性。未测真实素材误报率，未在手机上执行安装、删除或交互测试，未调用付费 AI。

首次核对共享输出时发现隔离测试包后缀，已显式指定 `-PrecoveryValidation=false` 重新生成并核对交付文件。使用 `.\gradlew.bat :app:assembleDebug -PrecoveryValidation=false -PdiagnosticValidation=true :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin --offline --max-workers=2`。OpenSpec 严格校验通过。

交付 `build/diagnostics/BlitzDownloader-history-images-v42-debug.apk`，20,640,100 字节，包名 `com.blitz.downloader`，DEX 包含 `HistoryImageAudit`，V2 签名通过并与之前从指定手机读取的应用签名一致。SHA-256 为 `FFD2FC7735EB5E44597D400A0D0732F5D435679C72B5DC83C0188408C6B42A2F`。

## 2026-12-15 关键帧算法升级

`optimize-ai-video-frames` 任务 3.1 至 3.4。运行 `.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin -PrecoveryValidation=false -PdiagnosticValidation=true --offline --console=plain --max-workers=2`，52 个套件共 338 项通过，零失败、零跳过。关键帧与诊断两项 OpenSpec 变更均严格校验通过。

- 初次编译的选帧类未包含方向检测，新增横向拖影测试失败。重新编译后通过。覆盖主体中心模糊、清晰字幕干扰、方向拖影、无合格图、相似图择优、人脸局部失焦、宽景保留、补采范围与数量、手选优先及封面去重。
- 离线对照只复用测试视频，OpenCV 逐帧解码后以 96×96 像素输入编译出的 `ThresholdFrameSelector.measure`，按每组的 `typical` 和 `clear` 统计。使用 `recovery-pattern.mp4` 原始帧 30/30 通过，先做高斯模糊（σ 为 5）后 0/30 通过，先做 25×1 水平均值滤波后 0/30 通过。`video-tap.mp4` 低细节渐变 0/90 通过。该对照仅覆盖画面质量判定，不能代表真实视频准确率或手机解码耗时。
- 临时应用中确认仅存一份选择，重开、覆盖、重置、重复时间点、其他作品隔离及文件变化均按预期处理。候选与评分不落盘。已有分析、诊断原图及学习记录保持原用途。操作见[重新选帧和手动替换](ai-diagnostics.md#重新选帧和手动替换)。
- 宿主机 ADB 未列出手机。独立包的手动替换、取消、确认和恢复自动交互用例已编译，未运行。本轮无安装、卸载、清数据或付费请求。真实视频中的人脸、转场、复杂背景及低纹理场景仍待实测。

交付 `build/diagnostics/BlitzDownloader-keyframes-v42-debug.apk`，21,309,702 字节，包名 `com.blitz.downloader`，V2 签名与先前从指定手机读取的安装包一致。SHA-256 为 `0833939FB357F1921208ADECA94FD04145976F52658343DD119F8CCACA681CBE`。

## 2026-12-15 排除提示与诊断页布局

任务 10.1 至 10.3。离线执行 `.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin -PrecoveryValidation=false -PdiagnosticValidation=true --offline --console=plain --max-workers=2`。共 52 个套件 340 项通过，零失败、零跳过。

- 通过合成快照验证当前作品和参考作品的区分、去重及无关作品忽略。内存 Room 验证多作品排除、部分恢复和完全恢复，原始快照保持不变。预览和发送分别校验，恢复入口仅打开按 ID 搜索的「已移除」列表。
- 分区标题改用正文色、粗体和标题语义，操作采用主按钮、描边按钮及可选控件。独立复查紧邻本地标签检查，预览可返回编辑。独立验证包交互用例 `excludedSourceAllowsPreviewAndBlocksConfirmation` 已编译，未上机运行。
- 指定小米 10 在线但息屏，未确认用户记录中的具体排除项。未覆盖安装、卸载、清数据或更改参考资格，未发起 AI 请求。实际屏幕布局与跳转仍待真机核对。

交付 `build/diagnostics/BlitzDownloader-diagnostics-layout-v42-debug.apk`，21,027,172 字节，包名 `com.blitz.downloader`，V2 签名与先前从指定手机读取的应用一致。SHA-256 为 `9E76EBD2AB2219809483989B2821EEB6ACC72AAF878087EE0FE5C8DC6D0EFC6C`。

## 2026-12-15 批量移除历史参考后的复查误拦截

任务 11.1 和 11.2 修正第 10 节的判断范围。此前把当前作品强行加进排除检查，同时门槛图与历史案例共用来源列表，导致未引用历史案例时也可能拦截。新快照单独记录历史案例来源 ID，旧档案只读兼容，不改排除表、原图、规则或学习状态。

- 临时 Room 将当前作品、门槛样例和其他历史案例全部移除。没有历史案例的快照不再命中，原排除资格仍然生效。实际用到的已移除案例继续受保护，部分恢复时仅剩余命中项阻止发送。
- 合成快照写入、重新打开后核对门槛图、同作者案例与偏好文本案例。兼任历史案例的门槛作品仍被拦截。验证旧档案只有门槛图、包含文字案例和无法区分混合来源的情况。
- 离线执行 `.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin -PrecoveryValidation=false -PdiagnosticValidation=true --offline --console=plain --max-workers=2`，52 个套件共 342 项通过，零失败、零跳过。未安装或读取手机上的具体档案，未发起真实 AI 请求。

交付 `build/diagnostics/BlitzDownloader-diagnostics-reference-fix-v42-debug.apk`，21,027,172 字节，包名 `com.blitz.downloader`，V2 签名与之前手机应用一致。SHA-256 为 `7CBFE156D0155C8236C61BFC2D06467D4068EF2904C366093D94D5D499578284`。

## 2026-12-16 诊断入口与长文排版

- 单视频弹窗将「漏判诊断」与 AI 建议、日志、预览视频放在同一操作区，统一缩进并收紧上下留白。日志页将诊断与历史参考管理并排。检查设置页 XML，确认「漏判诊断」位于「管理历史参考案例」与「夯门槛样例」之间，边距、整行点击和焦点行为与同级入口一致。
- 每个标签先展示首次分析，下方展示独立复查或本地核对。两项文本单测验证长证据分行后内容与引用顺序不变，旧档案及本地说明保留原文。
- 离线执行 `.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin -PrecoveryValidation=false -PdiagnosticValidation=true --offline --console=plain --max-workers=2`，56 个套件共 368 项单测通过，零失败、零跳过。新增 320 dp 弹窗操作区和 280 dp 长文上下排版两项界面测试，改为直接比较控件边界后编译通过。本轮未在真机运行界面测试，未安装应用、修改手机数据或调用真实 AI。

交付 `build/diagnostics/BlitzDownloader-diagnostics-comparison-v42-debug.apk`，23,036,047 字节，包名 `com.blitz.downloader`。已核对 DEX 包含新布局与文本处理代码，V2 签名验证通过，证书与此前留存的手机安装包一致。SHA-256 为 `8ADA10F253EBB9E75BA3E85A0E7198620A8EC4B7D80BEFE1E0F28B7846D4EAAB`。

## 2026-12-23 本地选帧播放和拖动

- 诊断补图、手动替换和门槛选图共用本地选帧器。静音播放器通过 TextureView 在弹窗内等比显示，首帧到达前保留截图，暂停后等最终截图可用再替换视频画面。连续拖动串行解码、跳过积压位置，临时图不落盘，确认仅使用最终位置的 JPEG。
- 本轮仅用 `adb devices -l` 确认小米 10 在线。未安装、卸载或运行手机测试，未接触用户视频、学习进度或真实 AI 接口。合成视频界面测试 `LocalFramePickerTest` 已编译，实际渲染与拖动流畅度尚待真机确认。
- 默认输出目录遇到其他构建切换到独立测试包，编译中断。改为用 Gradle 初始化脚本将 app 输出和项目缓存分别隔离到 `build/framecheck` 和 `build/framecheck-cache`，避免互相覆盖。离线执行 `:app:assembleDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin -PrecoveryValidation=false -PdiagnosticValidation=true --offline --console=plain --max-workers=2`。
- 3 项选帧单测验证连续拖动、在解码期间积压 99 个位置再松手、播放后旧截图晚到。初次全量运行时 1 项学习测试无法打开临时 SQLite 文件，将测试 JVM 临时路径缩短到 `build/fpt` 后通过。随后 2 项网盘协议测试连接本机模拟服务超时。
- 在同一隔离目录原样复跑 `:app:testDebugUnitTest`，67 个套件共 421 项全部通过，零失败、零错误、零跳过。OpenSpec 严格校验通过，50/50 项完成。

交付 `build/diagnostics/BlitzDownloader-diagnostics-frame-picker-v46-debug.apk`，23,385,820 字节，包名 `com.blitz.downloader`。已检查包内包含选帧播放器、预览调度与公共弹窗，V2 签名验证通过，证书与此前留存的手机安装包一致。SHA-256 为 `414A3302370EB1AB34A488BE8B6DD881F0EFFE6B7656A0AB3C907B424F5EAE65`。

## 数据安全

- 开始时 master 有未提交的恢复、备份、文档、IDE 等改动，且本变更目录尚未跟踪。保留原有改动。12 月 14 日隔离阶段小米 10 只执行 ADB 连接检查。12 月 15 日覆盖安装见上文。未对正式包执行 instrumentation 或 connected 任务。
- 隔离自动化请求均使用合成内容及拦截器。真机使用用户已配置的连接，验收记录只保留服务、模型、范围、结果与用量。
- Python 迁移测试在临时 SQLite 库执行 KSP 实际生成的 SQL，比较 41 和 42 的列及数据。没有复制个人数据库。生成的独立验证包才可运行新增的 RecoveryDatabaseTest#migrateV41。

## 场景核对

| 任务 | 证据与范围 |
|---|---|
| 1.1 | 临时库迁移与恢复通过。Python 逐列比较 34 张表（含 SQLite 内部表）。Robolectric API 35 通过实际 Room 升级和重开，逐列核对、外键检查、旧 UUID 为空及纠正表为空。Android 14 独立包 `RecoveryDatabaseTest#migrateV41` 通过。 |
| 1.2 | Android 14 隔离模拟器给独立包授予所有文件访问，仅发布合成档案。首次保存前显示公共可见性说明，确认前公共目录未出现该案，确认后仅重试写盘。另起归档实例可按 UUID 重新枚举。重启后从系统文件选择器逐层打开内部存储的 `Download/bDouyin/ai-diagnostics/analyses/<analysisUuid>/`，看到 `manifest-1.json` 和 `snapshot.json`。 |
| 1.3、1.4 | JVM 覆盖同案去重、摘要、未知版本、越界、缺图、大文件、发布前抛出权限和存储异常、重试和上版可读。异常为故障注入，未在设备上断电。 |
| 1.5、1.6 | 保护人工案例及未知文件。代码核对备份和恢复扫描目录白名单、日志清理边界。临时 SQLite 备份恢复与独立目录复制分开测试。未实测系统存储授权和 SAF 恢复。 |
| 2.1–2.4 | 模拟三种服务请求，检查历史、门槛、封面及关键帧的字节顺序和细节。重点说明与候选分开解析。验证默认空、移除停用和分类项后再取五个、启用时不增加请求。临时 Android 目录覆盖同一作品两案、零候选、名称校正、移除、父级补齐、告知前阻止公开写入、错误作品拒绝重试及仅重试保存。Android 14 通过普通标签保留和抽帧去重回归。 |
| 3.1 | Android 14 验证同一作品从两个建议组进入同一档案，分组待审核时也能从「无建议的视频」打开零建议档案。退回后滚动位置和未保存勾选均保留，正式标签未改变。首次复测在第二个分组等待超时，改为等待原 Activity 恢复后再触发界面按钮，最终用例通过。 |
| 3.2 | 离线检查覆盖未参评、移除、补齐和未知。Android 14 从历史打开档案验证原图，旧记录显示仅有摘要，移除测试图片后显示缺图并禁用复查。同作品以模拟服务重新分析后生成新分析 UUID，原档案保持缺图状态。 |
| 3.3、3.4 | 中立复查使用原始输入白名单。测试覆盖两个目标合并、未发送条款、未知目标、无效图号、重复、漏项、候选矛盾与夯归因。没有用真实模型验证结论变化。 |
| 4.1–4.3 | 默认开关与 AI 许可经代码核对。检查手机组织的历史裁剪、空白开聊和续问增量。模拟请求验证 store 及 previous_response_id 的使用边界。 |
| 4.4、4.5 | 使用模拟凭据库验证跨案、模型、诊断、会话与开关修订隔离，覆盖禁存、过期、连点、取消、迟到、超时、重建会话对象及写盘失败后仅保存。Robolectric 使用合成密钥核对设置轮换和脱敏。未实测硬件 Keystore 及系统强杀。 |
| 4.6 | 脱敏样例不含密钥、Cookie、签名链接、图片 Base64 或服务端续问标识。清理不承诺删除服务商数据。 |
| 5.1–5.3 | Android 14 用合成 MP4 实际截帧，选原图及补图，保存逐标签理由，核对补图来源和原快照摘要。取消后无纠正记录，保存纠正后仍无正式标签或反馈。实际 DAO 验证关联、重复写入、许可、撤销及错案。Robolectric 验证审核一致后才进入学习，缺图使旧版本来源失效，恢复相同图片后校验通过，排除或撤销后证据退出学习。JVM 覆盖预算及人工图片优先级。 |
| 6.1 | 常规 Debug 与完整 JVM 回归通过。Android 14 离线模拟器使用合成封面完成 100 条前台服务批量分析，关闭诊断页面后才释放模拟响应，100 条结果全部成功并对应不同 UUID。重启模拟器后网络保持关闭，独立验证包重新打开批次档案，成功显示图 0。设备还原用例通过，覆盖 File 与授权流恢复。低存储以 JVM 写盘故障注入验证，上一修订可读。 |
| 6.2 | 真机使用小米 10 和用户批准的单条样本，实际调用 OpenAI Responses。原图、独立复查和两种追问的输入、输出差异及用量见真机补验。 |
| 6.3 | 在两个空目录分别复制单案和整目录，独立 Python 校验通过。合成样例包含原图、规则、复查、手机组织问答、两轮 Agent 问答及一张人工补图。 |
| 6.4 | 严格规范校验通过。此结果只代表 OpenSpec 文档结构有效。 |

## ADB 对照检查

本轮先执行 `adb devices -l`。沙箱内无法连接默认 ADB 服务，命令退出码为 1。获准在宿主机执行同一命令后，小米 10 显示为 `device`。收尾时退出本轮启动的模拟器，宿主 ADB 复查设备列表为空。与手机的操作仅限查询连接状态。

宿主机的 WHPX 可用。以只读 AVD、禁用快照方式启动 `emulator-5562`，确认 Android 14（API 34）和开机完成状态。在模拟器中关闭 Wi-Fi 和蜂窝数据。设备测试只安装并运行独立验证包 `com.blitz.downloader.recoveryvalidation` 及对应测试包。

在项目根目录的 PowerShell 中可以分别检查当前桌面服务、临时服务。第一条只查询已运行的服务，第二条只停止自身创建的临时进程。输出省略真机序列号和型号。临时服务不共享 Android Studio 的设备列表。

```powershell
.\tools\diagnostics\check-adb.ps1
.\tools\diagnostics\check-adb.ps1 -Isolated
```

在有权限且已启动固定模拟器 emulator-5562 的终端执行下列命令。入口检查开机状态，再构建独立包并校验目标和签名。如需核对公共目录，先在该模拟器安装独立验证包并授予该包所有文件访问权限，其余用例使用验证包的缓存目录。只有物理手机、端口超时或目标不符时会停止。

```powershell
.\tools\diagnostics\run-emulator-tests.ps1
```

验证离线重启时，先运行上面的设备测试生成合成批次。保持模拟器断网，重启同一实例并等待开机完成，再运行回读用例。

```powershell
adb -s emulator-5562 shell am instrument -w -e diagnosticRestart true -e class 'com.blitz.downloader.activity.DiagnosticActivityTest#opensSavedBatchAfterOfflineRestart' com.blitz.downloader.recoveryvalidation.test/com.blitz.downloader.RecoveryValidationRunner
```

## 可重复检查

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
.\gradlew.bat -PdiagnosticValidation=true :app:testDebugUnitTest :app:assembleDebug
python tools/diagnostics/test_migration.py
python -B -X utf8 tools/diagnostics/test_portability.py
python -X utf8 tools/diagnostics/verify.py tools/diagnostics/sample
openspec validate diagnose-ai-tag-omissions --strict
```

第二条命令额外启用 Robolectric 4.16.1 和 Android API 35。离线运行需要事先缓存依赖及本机 Maven 仓库下的 android-all-instrumented 15-robolectric-13954326-i7。原生 SQLite 使用较短的构建临时目录，以免 Windows 沙箱默认路径过长。学习测试仅绑定临时应用上下文，避免启动真实备份任务。

设备自动化使用独立包与合成样本，按 [隔离测试说明](media-recovery-validation.md) 核对模拟器、包名、目标及签名。真实 AI 请求需要另行确认样本、服务和范围。
