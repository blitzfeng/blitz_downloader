# P7.1 独立列表服务验证

变更 `blitzwatch-playlist-server`，分支 `bw/p7-1-playlist-server`，基线 `23222f2b0969318a750c66457f4a730626c21b05`。独立工作树 b1c8。交付版本由本文件所在的实施提交标识。只修改本变更的任务、验证记录及 `server/blitzwatch-server/`。主会话负责复核、集成和归档。

## 复测

Python 3.14.6、SQLite 3.53.4、OpenSpec 1.13.1。仅使用本机 127.0.0.1 随机端口、临时 SQLite 和模拟挂载目录。沙箱默认禁止监听端口，回环测试在获准的本地环境执行。无需网络依赖安装。

```sh
(cd server/blitzwatch-server && python3 -B -m unittest -v)
OPENSPEC_TELEMETRY=0 openspec validate blitzwatch-playlist-server --strict
OPENSPEC_TELEMETRY=0 openspec validate --all --strict
git diff --check 23222f2b0969318a750c66457f4a730626c21b05
git diff --name-only 23222f2b0969318a750c66457f4a730626c21b05
```

初版 17/17 通过。审查退修后全套连续两轮各 24/24 通过，耗时 3.121 秒及 3.055 秒。指定变更严格校验通过，全仓 42/42 通过。提交前检查工作区及暂存差异，无空白错误。

## 场景证据

测试入口为 `server/blitzwatch-server/test_server.py`，下表省略 test_ 前缀。

| 任务 | 测试 | 实际核对 |
| --- | --- | --- |
| 1.1 | config、process | 真实子进程两次启动代次一致，拒绝未知模式、错站点、重复授权、错误前缀和非回环 HTTP。命令行导出及新库恢复换代 |
| 1.2–1.4 · A17 | validation、identity、auth | 错路由、重复字段、超限、嵌套私有字段不落库。缺失、过期、停用、非普通角色、异常身份、302、超时均拒绝。只访问固定前缀 /api/me，错误和日志无替身原文。网盘只读车机可编辑，读者不可写。不同库及不同空间可各用同操作 ID，旧代次、未绑定、运行中改绑、配置损坏及撤权不能取得原回执 |
| 2.1–2.2 · A07、A17、A35 | chain、capacity、readd_and_move、http_examples | P5 九类操作、离线创建补基础、前导零和未入索引引用、万条反排、同时移除 BC 并将 AD 重排为 DA、重新加入 B 后旧移除无效、清理及撤销换关系。逐条回放 http-v1.json 中 16 个请求，核对成功响应 |
| 2.3 · A40 | atomic | 回执写入触发器中断，列表、序号同时回滚。客户端发出后断开，确认 head 后重启重发，另用八线程提交同一追加，最终仅两个版本。拒绝改写载荷、无效基础和重复位置 |
| 3.1–3.3 | merge、conflicts | 两种顺序验证去 A 留 D、并加 D 去重、改名加 D、CBA 加 D 得 CBAD。重名冲突、成员排序、表间位置及删除碰编辑均保留唯一可定位副本。编辑先到仍按删除基础回收，恢复后迟到旧写无效 |
| 3.4 | expiry | 离线 40 天后服务首次确认，重发不延期。截止前 1 毫秒重名拒绝、改名恢复保留原关系和顺序，下一周期旧恢复无效，到期和到期后均 410，清除标记可拉取 |
| 4.1–4.3 | cursor、conflicts、auth、restore | 快照与写入并发，按快照位置续拉。两端交替写、收到自身确认后逐页拉取和重读，最终与快照一致，空页不跳号。历史裁剪、超前、跨空间、旧代次均 409 |
| 5.1–5.2 · A40 | backup、backup_race | 延迟合并、每日一份、跨 31 天保留 30 份。注入原子替换失败及移走目标目录，旧快照完整，已提交编辑可读，恢复后重试成功。导出中写入保留下一次导出标记。检查业务白名单和敏感字段 |
| 5.3 | restore、process | 对多空间导出，拒绝坏摘要、错版本、错范围、私有字段、破损引用和缺失回执，保留原库和原文件。新库重开保留冲突、原期限、版本与回执，旧代次拒写，核对后同操作再次确认不重复生效。到期前和到期后分别恢复，过期表不能重现 |
| 6.1–6.2 | README.md、config.example.json、http-v1.json 及上述命令 | 服务托管、反代、授权、恢复、回退及 P7.2 衔接说明。公共契约由主会话同步 |

## 审查退修复测

退修基线 `3d6469bdad204b71ba64130ced480f23130eabe2`。同一变更 19 项任务内补测，未增加任务或修改公共文件。修复前在临时库重现 AB、CD 分别交换产生冲突副本，移走数据库后手工导出仍返回 0，latest 的 head 从 3 退到 0。

| 对应任务 | 新增或增强的测试 | 修复后证据 |
| --- | --- | --- |
| 1.1、5.1–5.3 | cli_protect_backup、cli_add_space、cli_expiry、process | 显式 init 后进程写入并停服，手工导出只读且源库字节不变。重启 head=1、代次不变，恢复后换代。移走库、零字节、未知库、错站点、同站缺空间且目标已有备份时，export、serve 和 init 均非零退出，三空间的 latest 及每日历史逐字节不变。进程运行期间移走库不会重新建库。已初始化空库不能覆盖非空快照。显式增配无备份的新空间保留原空间。只读导出将到期记录转成清除标记 |
| 2.2、3.1–3.2 | disjoint_moves、large_disjoint_moves、conflicts | ABCD 两端分别提交 BA 和 DC 的位置差量，两种到达顺序均只得一张 BADC，重试不增版。万条成员前后各 5000 条独立反排合并。共同成员逐位置比对和去重为线性扫描，原有不兼容排序仍生成副本 |
| 3.3–3.4、4.1–4.3、5.3、6.1 | epoch_snapshot、invalid_epoch、restore、http_examples | 初始及普通编辑周期 0，删除及重复投递后为 1，车机跳过增量直接取快照看到同 ID 活动表周期为 1。核对逐版本增量、备份换代、原表再次删除周期 2 及独立副本周期 0。缺失、布尔、负数、字符串、浮点、与版本或删除状态矛盾的周期在重算摘要后仍拒绝恢复。16 组联调样例全部重放通过 |

定向复测可在服务目录运行以下命令。

```sh
python3 -B -m unittest -v test_server.Suite.test_cli_protect_backup test_server.Suite.test_process test_server.Suite.test_disjoint_moves test_server.Suite.test_large_disjoint_moves test_server.Suite.test_epoch_snapshot test_server.Suite.test_invalid_epoch
```

## 限制与后续

- SQLite 模式和列表备份格式升为 2，拒绝缺少删除周期的未发布旧版本。HTTP v1 的完整列表增加 deletionEpoch，操作格式仍为 1。没有线上旧库迁移。只读手工导出不更新后台备份状态，各空间文件独立替换。

- 增量默认最多 1000 条，过期内容清除可能提前产生历史缺口。逐版本保存和长期回执增加存储，未压测长期多用户负载。恢复只保留快照时的最新状态及必要回执，旧基础不可用时需要完整核对。快照之后的编辑可能丢失。
- 未部署，未验证真实 OpenList、HTTPS 反代、托管及远程挂载的行为。获单独授权后按服务手册在隔离环境验证前缀、最小权限、超时、挂载故障和换代回退。
- 无 Android 构建，无手机、模拟器、实车或真实媒体。A07、A17、A35、A40 只覆盖服务部分。P7.2 需用样例复核断线补交、分页事务、冲突提示、恢复后关闭自动离线，并在双端验证本机观看点、下载和播放队列不受影响。
