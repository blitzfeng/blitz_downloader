# v1 公开展示协议

`:core:cloud-contract` 是 JVM 11 的 Kotlin 库。两款应用共享 `com.blitz.core.cloud` 下的模型和校验，无 Android、网络、数据库或应用模块依赖。

## 读取顺序

```kotlin
val commit = CloudV1.readCommit(expectedLibraryId, fileName, commitBytes)
val catalog = CloudV1.readCatalog(commit, catalogBytes)
```

1. 传入预期库 ID、完成标记文件名（如 `1-v1.json`）和标记的原始 UTF-8 字节。核对 v1 身份、序号、父版本、完成时间和索引引用。只返回 `PublicCommit`，忽略额外字段。标记中的 `catalog.path` 必须为 `versions/<versionId>/catalog.json`。
2. 使用上一步的标记和索引原始字节。再次检查标记约束，核对声明长度（1 至 16,777,216 字节）、实际长度和原始 SHA-256。不可先解码、修改换行或重新序列化。调用方负责在接收数据时限流和限长，校验期间不得改写输入。
3. 严格按 UTF-8 和 JSON 类型读取，检查目录身份、唯一键、作品关联、每个成员和封面。整数使用十进制整数字面量，布尔值使用 JSON 布尔类型。首版 `parentVersionId` 必须为 null。作品的 `downloadedAtMs`、`publishedAtSec`、`diggCount` 和 `cover` 未知时写 null，旧索引允许省略 `summary`。作品 ID 保留字符串形式，下载时间为毫秒，发布时间为秒。
4. 成功后返回完整的 `Catalog`，包含原序的图集、实况和视频。通用文件引用 `Ref` 的大小范围为 1 至 2,147,483,648 字节，摘要为 64 位小写十六进制。媒体路径由角色、摘要前两位、完整摘要、可选冲突后缀和扩展名共同确定。

## 失败与职责

两个读取入口失败时抛出 `InvalidPublication`，不返回部分作品。`stage` 为 `COMMIT`（标记或索引引用无效）、`CONTENT`（实际长度或摘要不符）或 `CATALOG`（解码、目录身份、字段或关联无效）。异常不附带底层解析异常、输入原文及私有字段。模型的 `check()` 仅检查内存对象，无法判定原始字段是否缺失或验证原字节。

下载器仍使用自身的 Gson 空值策略和完整发布、恢复、附件与标签基线校验。公开读取成功不能批准恢复。东看看只在整版成功后按原序筛选视频。库发现、版本选择、写入、本地持久化及播放由调用方负责。

在仓库根目录运行 `./gradlew.bat :core:cloud-contract:test`。测试直接读取 [原始样例](../../docs/cloud-v1/)，变体仅在内存构造。
