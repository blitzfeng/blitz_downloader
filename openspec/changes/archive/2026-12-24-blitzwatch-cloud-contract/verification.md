# P0.2 公开 v1 协议验证

## 修改前基线

独立工作树 `C:/Users/icema/.codex/worktrees/a3c7/BlitzDownloader`，本地分支 `bw/p0-2-cloud-contract`，基线 `b2dd80618cde70fcec47c204d9ba1ec939138583`。JDK 17，Android SDK 仅取自本机 `sdk.dir`。除网页命令外均在独立工作树根目录执行。

- `./gradlew.bat :app:testDebugUnitTest --tests 'com.blitz.downloader.cloud.*'` 通过 27 项。CloudProtocolTest 6、CloudRetentionTest 4、CloudUploadTest 15、CloudVideoTest 2，均无失败、错误或跳过。
- 独立树无 `web/node_modules`。已在两个工作树对照基线检查 `git diff b2dd806 -- web docs/cloud-v1` 及工作区状态，网页和样例无差异。在 `D:/workplace/BlitzDownloader` 使用已有依赖执行 `npm.cmd --prefix web test`，6 项均通过。
- `Get-ChildItem docs/cloud-v1` 和 `Get-FileHash docs/cloud-v1/*.json` 实测 `commit.json` 491 字节，SHA-256 为 `46415e71edced070bae862b9cc9fdc3004d352d54b18152a80bccc66ee06061b`（本次 Windows 检出）。`catalog.json` 2,172 字节，SHA-256 为 `c13b0caf800a30833c5574a95c21584b059e356901ac9bc58e72ac6744ba7cec`，与标记声明一致。

## 实施后回归

| 范围 | 命令 | 结果 |
| --- | --- | --- |
| 模块边界 | `./gradlew.bat :core:cloud-contract:dependencies --configuration runtimeClasspath` | 仅 Kotlin 标准库 2.0.21、Gson 2.11.0 和两者的注解依赖。两款应用分别依赖公共模块，彼此无依赖。公共模块目标 JVM 11，下载器和东看看当前均关闭 release 混淆 |
| 公共协议 | `./gradlew.bat :core:cloud-contract:test` | 16/16 通过。ModelsTest 3、PublicCommitTest 4、CatalogBytesTest 3、CatalogTest 6 |
| 下载器 | `./gradlew.bat :app:compileDebugKotlin` 和基线的云端测试命令 | 编译通过，31/31 通过。原有 27 项保留，CloudUploadTest 增加 1 项，新增 PublicCompatibilityTest 3 项 |
| 东看看 | `./gradlew.bat :blitzwatch:testDebugUnitTest` | 12/12 通过。VideoCatalogTest 5 项，原有外壳测试 7 项 |
| 网页 | 在 `D:/workplace/BlitzDownloader` 复跑 `npm.cmd --prefix web test` 和 `npm.cmd --prefix web run build` | 测试仍为 6/6，类型检查和 Vite 构建通过。Rollup 提示移除 Zod 中两处无法识别位置的注释。未安装依赖，构建后网页代码与样例仍无改动 |

## 场景与证据

- **公开发布与原字节。** [公共测试](../../../../core/cloud-contract/src/test/kotlin/com/blitz/core/cloud/)逐项覆盖首版、后续版、额外私有字段、文件名与库不符、非法父版本、序号和时间、错误路径、缺字段、重复字段和数字溢出。按标记、字节、目录三个阶段断言异常，解析错误无底层异常和原始字段。原始样例、恰好 16 MiB 的合法索引及 2 GiB 媒体引用通过。空索引、超限 1 字节、截断、同长度替换、无效摘要、非法 UTF-8 和 JSON 均失败。
- **混合目录。** 语义负例在内存重算索引长度和 SHA-256，断言失败阶段为目录。覆盖身份、重复键、悬空引用、缺失或类型错误的字段、封面、图集与实况次序、视频数量及路径。保留旧版省略摘要、可空字段、毫秒与秒、字符串 ID、同名异键、原序和冲突后缀。
- **下载器。** [兼容测试](../../../../app/src/test/java/com/blitz/downloader/cloud/PublicCompatibilityTest.kt)对照原样例和 Gson 输出的字段、显式 null 与新摘要。公开读取有效时，完整校验仍拒绝错误范围、私有文件、附件归属、诊断图、标签基线和恢复映射。[回环发布测试](../../../../app/src/test/java/com/blitz/downloader/cloud/CloudUploadTest.kt)读取实际写出的完整发布和标签增量，检查损坏私有范围、字符串序号、缺失布尔字段无法进入可恢复版本。继续通过密文认证、错误密钥、增量依赖、历史清理和断点续传测试。
- **东看看。** [只读入口](../../../../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/data/VideoCatalog.kt)与[对应测试](../../../../blitzwatch/src/test/java/com/blitzfeng/blitzwatch/data/VideoCatalogTest.kt)直接使用预期库、文件名和两份原始字节。样例为 `demo / 1 / v1`，唯一候选是仅云端视频 `10002`，匹配作者 `a2`、标签 `legacyA` 和对应 MP4 原件。纯图集返回空集合，多视频保留顺序，私有扩展不影响结果，末尾图集损坏也不交付前面的视频。

## 联合验证与限制

```powershell
.\gradlew.bat :app:assembleDebug :blitzwatch:assembleDebug :core:cloud-contract:test :blitzwatch:testDebugUnitTest :app:testDebugUnitTest --tests 'com.blitz.downloader.cloud.*' --tests '*Recovery*Test'
```

- 联合构建和单测通过。除上述云端测试外，另有 RecoveryDetailFetcherTest 2、ListRecoveryIndexTest 8、RecoveryRulesTest 4 项。按各模块 JUnit XML 统计，公共 16、下载器 45、东看看 12，共 73 项，均无失败、错误或跳过。下载器的网络测试使用本机回环 MockWebServer 和合成文件。
- 用 `System.IO.Compression.ZipFile` 检查两个 Debug APK 的条目和 DEX 类描述符。两者均含 `CloudV1`，仅下载器含 `com.blitz.downloader.cloud.RecoveryKey`，仅东看看含 `VideoCatalog`。未发现 `cloud-v1`、`commit.json`、`catalog.json`、`restore-plain.json` 条目。Gradle 提示部分 AndroidX 原生库未剥离符号，按原样打包。
- `openspec validate blitzwatch-cloud-contract --strict` 和 `git diff --check` 通过。对照基线核对 `web/`、`docs/cloud-v1/` 无差异。模块 `.gitignore` 排除 `/build`，交付不包含 APK、测试输出、SDK 配置、进度表或主验收材料。
- 未连接手机、模拟器、车机和真实网盘。未测实际账号和媒体、真实备份还原、设备内存、UI 或播放。A17、A41、A42 的网络、入库、规模及失败回退仍需后续工作包验证。本包可用仓库样例和上述命令离线复测协议，不代表整条设备链路已验收。
