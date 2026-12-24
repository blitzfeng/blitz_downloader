# 东看看 P0.2 公共网盘 v1 协议验收

[实施进度](../../progress.md) · [提案](../../../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/proposal.md) · [规范](../../../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/specs/cloud-catalog-v1/spec.md) · [设计](../../../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/design.md) · [任务](../../../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/tasks.md) · [实施会话记录](../../../../openspec/changes/archive/2026-12-24-blitzwatch-cloud-contract/verification.md)

## 主会话复核

基线 `b2dd806`，实施会话 `01a2a782-dd7c-7362-a11a-863220c028b0`，工作树 `a3c7/BlitzDownloader`，分支 `bw/p0-2-cloud-contract`。交付提交 `657c8d2`。主会话复核后快进集成本地 `master`，已归档并同步[公共 v1 正式规范](../../../../openspec/specs/cloud-catalog-v1/spec.md)。

| 维度 | 结论 | 复核依据 |
| --- | --- | --- |
| 完整性 | 14 / 14 项任务，6 / 6 条需求 | 按变更名核对 OpenSpec 清单、工作树差异与测试报告 |
| 正确性 | 14 / 14 个场景有覆盖 | 原始 v1 样例、边界和异常单测、下载器实际发布代码的本地回环、独立构造的 16 组输入 |
| 一致性 | 符合 D1–D4 | 双应用分别依赖公共 JVM 库，私有恢复留在下载器，先验原始字节和全部作品再筛视频，网页实现与样例未改动 |

### 场景与代码

| 需求 | 场景 | 验证位置 |
| --- | --- | --- |
| 独立读取公开发布信息 | 既有发布、私有与未知字段 | `PublicCommitTest`、`VideoCatalogTest` |
| 核对完成标记和索引身份 | 首版与后续版、错库错版、非法标记 | `PublicCommitTest`、`CatalogTest` |
| 按原始字节验证展示索引 | 16 MiB 含边界、损坏或被替换的内容 | `CatalogBytesTest`、`ModelsTest`。媒体引用仍可达到 2 GiB |
| 整体验证混合目录 | 图集实况及封面、重复和悬空引用、损坏成员 | `CatalogTest`、`ModelsTest` |
| 东看看只交付有效视频候选 | 混合库与纯图集、多视频原序 | `VideoCatalogTest` 与独立复测。原始样例只选出 `10002`，作者键 `a2`、标签键 `legacyA` |
| 下载器保留完整约束 | 格式往返与私有引用异常 | `PublicCompatibilityTest`、`CloudUploadTest` 及原协议、保留清理、云端视频测试 |

代码入口见[公共协议说明](../../../../core/cloud-contract/README.md)、[东看看只读入口](../../../src/main/java/com/blitzfeng/blitzwatch/data/VideoCatalog.kt)、[下载器发布](../../../../app/src/main/java/com/blitz/downloader/cloud/Publication.kt)和[完整恢复校验](../../../../app/src/main/java/com/blitz/downloader/cloud/Protocol.kt)。

## 独立复测

取 [v1 原样例](../../../../docs/cloud-v1/) 生成临时测试输入，未修改样例或使用个人数据。用网页端已有 `marker`、`catalog` 校验器配合原字节核对作对照，再调用编译后的公共入口和东看看 `readVideoCatalog`。以下结果只代表本地数据处理。

- 3,000 条混合数据共 1,505,822 字节。按从 0 开始的序号 `i`，每当 `i % 12 == 4` 取样例图集，其余取视频，作品 ID 为字符串 `100000 - i`。省略旧版可选 `summary`，加入扩展字段。校验结果为 2,750 条视频和 250 条被过滤的图集。逐项比对视频 ID 顺序、作者键、标签键、云端标识、下载毫秒和发布时间秒，全部一致。
- 另 3 组有效数据分别为纯图集、缺少可选摘要、带冲突后缀且媒体大小恰为 2 GiB。对应结果为 0、1、1 个视频。
- 12 组拒绝用例覆盖非法 UTF-8、错误协议版本、小数序号、末组图集实况错配、缺失布尔值、数字作品 ID、媒体超限、同长替换、作者悬空、错库、错误索引路径、字符串布尔值。除专门测试摘要不匹配的同长替换外，均用测试字节重算索引长度和摘要，验证失败发生在目标阶段。

## 主目录集成验证

Windows，JBR 17，使用现有 Gradle 缓存和网页依赖。主会话先在基线运行下载器云端测试、全套下载器 JVM 测试和网页测试，保存测试名称。验收时在仓库根目录使用下列命令，网页构建输出使用独立临时目录。

```powershell
.\gradlew.bat :core:cloud-contract:dependencies --configuration runtimeClasspath :core:cloud-contract:test :core:designsystem:testDebugUnitTest :blitzwatch:testDebugUnitTest :app:testDebugUnitTest :blitzwatch:assembleDebug :app:assembleDebug --max-workers=3 --console=plain --continue
npm.cmd --prefix web test
npm.cmd --prefix web run build -- --outDir ../build/blitzwatch-p02/web
# 归档前使用 openspec.cmd validate blitzwatch-cloud-contract --strict
openspec.cmd validate cloud-catalog-v1 --type spec --strict
openspec.cmd validate --specs --strict
git diff --check b2dd806 657c8d2
```

| 检查 | 结果 |
| --- | --- |
| 下载器全量 JVM | 420 / 420，逐项比对确认原有 416 项均保留。云端相关由 27 增至 31 项 |
| 东看看、公共协议、公共设计系统 | 分别 12 / 12、16 / 16、1 / 1。四个模块共 449 项通过，零失败、零跳过 |
| Debug 构建 | 两款应用均成功。主目录联合任务执行 119 项，用时 2 分 56 秒 |
| 依赖与 APK | 公共库运行时仅 Kotlin 标准库、Gson 和传递的注解依赖。检查两个 APK 条目及 DEX 类描述符，均含 `CloudV1` 和 `Catalog`，仅下载器含 `RecoveryKey`、`RestoreMap`，仅东看看含 `VideoCatalogKt`，均无原样例文件 |
| 网页回归 | 6 / 6，类型检查与生产构建通过。对照基线，`web/`、`docs/cloud-v1/` 无差异 |
| OpenSpec 与 Git | 变更为 `all_done`，本变更及 7 份正式规范严格校验通过，差异无空白错误 |

构建提示包括下载器已有的 Room 查询列未使用、AndroidX 原生库按原样打包、网页 Rollup 移除 Zod 中的注释。均未导致失败。

## 审查结论和限制

- **阻塞问题**　无。主会话检查了发布与读取差异，下载器仍校验完整的 `Commit` 和 `RestoreMap`，公开展示校验成功不会放行私有恢复。
- **需修正项**　新模块曾在 Git 待提交列表中显示构建产物。已按公共设计系统的约定补上模块级 `.gitignore`，交付的 24 个文件不含构建输出、本机配置或样例改动。
- **后续验证**　网盘连接阶段需在接收数据时限长。真实旧库、设备内存、Room 更新失败保留旧库和实际备份恢复需用授权环境复测。构造的 3,000 条样本仅验证本地读取、筛选和关联。P0.2 未连接设备、真实网盘或个人媒体，未验证播放、旋转或方向盘按键。
