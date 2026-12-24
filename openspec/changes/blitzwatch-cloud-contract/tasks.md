# Tasks

## 1. 基线与模块边界

- [ ] 1.1 记录修改前下载器 `:app:testDebugUnitTest --tests 'com.blitz.downloader.cloud.*'` 与网页 `npm.cmd --prefix web test` 结果，核对原始样例长度和摘要，写入本变更 `verification.md`。
- [ ] 1.2 注册 Kotlin/JVM 模块 `:core:cloud-contract` 并接入两个 App。通过 `:core:cloud-contract:dependencies --configuration runtimeClasspath` 和应用依赖声明确认无 Android、网络、恢复实现或应用间依赖。

## 2. 公共 v1 读取与校验

- [ ] 2.1 抽取六个展示模型与通用检查，通过单测验证旧字段、可空摘要、时间单位、同名不同键、合法媒体路径及引用边界。
- [ ] 2.2 提供完成标记的公开投影和校验，通过首版、后续版、扩展字段以及错误文件名、库、版本、父版本、序号、时间和路径的单测。
- [ ] 2.3 实现原始索引字节验证，通过空索引、16 MiB、超限一个字节、长度异常、同长篡改、非法摘要及无效 JSON 的单测。
- [ ] 2.4 读取原始混合样例，校验目录身份和全量关联。以匹配摘要的测试验证重复键、悬空引用、缺失或类型错误的必填字段、封面、图集实况配对和视频成员异常均导致整版失败。
- [ ] 2.5 在公共模块说明中记录输入、校验顺序、失败语义和职责边界，运行 `:core:cloud-contract:test` 并核对文档与实际 API。

## 3. 下载器兼容接入

- [ ] 3.1 下载器复用展示模型与标记公共约束，保留完整发布和恢复逻辑。通过原始样例读取与下载器序列化后公开重读测试核对字段、空值及索引摘要。
- [ ] 3.2 验证公开有效而私有依赖错误的场景，确保下载器仍拒绝无效恢复、附件或标签基线。复跑云端协议、发布、清理、标签增量与恢复相关测试，记录与基线的差异。

## 4. 东看看只读接入

- [ ] 4.1 在东看看生产代码接入公共入口，单测直接读取仓库原样例，核对库、序号、版本及唯一视频 `10002` 的作者、标签和媒体引用。样例只供测试使用。
- [ ] 4.2 用 `:blitzwatch:testDebugUnitTest` 验证纯图集成功返回空集合、多视频顺序、私有扩展兼容、损坏图集阻止视频输出。确认读取无需密钥、网络或设备。

## 5. 集成验证和交接

- [ ] 5.1 运行 `:app:assembleDebug :blitzwatch:assembleDebug` 和两端相关单测，核对两应用独立构建且公开样例无改动。
- [ ] 5.2 复跑网页端 `npm.cmd --prefix web test` 与 `npm.cmd --prefix web run build`，验证现有网页读取兼容，记录实际运行目录和结果。
- [ ] 5.3 提交 `verification.md`，列出场景证据、命令、限制和未测项。执行 `openspec validate blitzwatch-cloud-contract --strict`、`git diff --check` 并核对交付文件范围。
