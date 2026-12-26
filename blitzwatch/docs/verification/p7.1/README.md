# 东看看 P7.1 · 独立列表服务验收

[进度](../../progress.md) · [本次规范](../../../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-server/specs/blitzwatch-playlist-server/spec.md) · [实施验证](../../../../openspec/changes/archive/2026-12-26-blitzwatch-playlist-server/verification.md) · [运行及恢复手册](../../../../server/blitzwatch-server/README.md) · [HTTP 样例](../../../../server/blitzwatch-server/http-v1.json)

2026-12-26。基线 `23222f2`，首交 `3d6469b`，退修至 `a8e9154`。主会话在独立工作树补齐验收条件和服务契约 `a50ae2f`，集成到 `c5f7638`。本机隔离工程验收通过。

## 退修与独立复现

1. **阻断归档的备份问题已修正。** 初版在源库移走后直接执行 export，会成功退出并以空库覆盖 latest.json。现将首次初始化与重启分开，导出只读打开已初始化的源库，校验站点、空间和已有备份。独立复测分别移走临时库、放置零字节文件，确认命令拒绝，源路径保持原状，所有最新和每日快照逐字节一致。
2. **互不重叠的排序已合并。** 两端从 ABCD 分别调整为 BACD 和 ABDC，初版产生两张表。修正后均得到 BADC。另用六项排列验证 90 组互不重叠的位置交换。保留不兼容排序的冲突副本。
3. **补齐跨端删除依据。** 主会话增加 `deletionEpoch`，避免仅有最终快照时无法识别断线期间的删除与恢复。独立复测连续两轮删除、重试和恢复，页长 2，三页各读两遍。两端看到的最终版本为 7，删除代次为 2，原 ID 和 BADC 顺序一致。关闭本机自动离线和清除旧快加目标由 P7.2 落地。

## 审查结果

| 维度 | 证据 |
| --- | --- |
| 完整性 | 19/19 项任务，6 条需求、18 个场景。初版 17 项测试通过后仍按独立复现结果退修。首版结果不累加 |
| 正确性 | [身份和请求处理](../../../../server/blitzwatch-server/server.py#L53)验证固定上游、登录、撤权、跨库和只读权限。[操作与合并](../../../../server/blitzwatch-server/model.py#L70)覆盖 P5 九类操作、关系身份、万条排序、兼容编辑和冲突副本 |
| 正确性 | [事务与拉取](../../../../server/blitzwatch-server/store.py#L60)覆盖并发重放、丢响应、写入中断、游标、历史缺口和到期。[备份及恢复](../../../../server/blitzwatch-server/backup.py#L47)覆盖每日快照留存、导出失败、只读源库、防倒退及恢复换代 |
| 设计一致性 | 独立进程、专用 SQLite、HTTP v1。未改变网盘 v1、公共模块、Android 客户端或下载器。已回放 16 组 HTTP 样例，包含在服务测试中 |

## 复测

在仓库根执行，Python 3.14.6、SQLite 3.53.4。所有测试仅使用合成身份、本机回环及临时目录。

```sh
set -e
cd server/blitzwatch-server
python3 -B -m unittest -v
PYTHONPATH=. python3 -B ../../blitzwatch/docs/verification/p7.1/replay.py -v
```

集成版服务测试 24/24 和[独立复测](replay.py) 3/3 通过。指定变更严格校验和 Git 差异检查通过。Android 基线用 `./gradlew --offline --max-workers=3 :blitzwatch:assembleDebug :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest`。Debug 构建成功，JVM 109/109（92、16、1），无跳过。Lint 0 错误，既有 OldTargetApi 警告 1 条。未重复运行 Android 设备测试。

## 验收边界

未接真实 OpenList、网盘或媒体，未部署或测试生产代理、真实挂载故障及长期容量。SQLite 模式和备份格式为 2，不支持缺少删除代次的未发布格式 1。HTTP v1 和 P5 操作格式 1 不变。逐版本状态和回执随使用增长，恢复只能找回备份时的数据。真实双设备 Android 同步尚未验证。本阶段没有 Release、推送或上线。
