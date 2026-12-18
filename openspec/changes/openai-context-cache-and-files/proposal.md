# OpenAI 通用缓存与 Files API

## Why

当前 OpenAI 标签请求把已有标签放在词表之前，把同作者案例放在夯门槛参考图之前，导致可复用内容被动态信息隔开。相同 JPEG 还会重复通过 Base64 上传，需要独立测量前缀复用和文件引用对费用与时延的影响。

## What Changes

- 先对 OpenAI 单条与批量标签建议拆分稳定前缀和动态内容，在兼容模型上使用显式缓存。保持词表、规则选择、判断标准、参考样例数量和证据编号不变。
- 提供通用的图片和视频文件上传、复用、过期与清理能力。按用户确认同步实际入选的门槛参考图，新增副本长期保存，默认关闭云端文件复用，不主动上传原视频。
- 在「OpenAI 云端资料管理」区分资料变更、文件同步和真实缓存命中，支持合并提醒、按需增量同步、暂缓与清理。
- 汇总每次调用的缓存读写、Token、耗时、上传量和费用估算。分别验证仅调整缓存、再启用 Files API 的增量收益。
- 本变更可独立交付，是 [夯门槛视频学习与临界复核](../openai-threshold-video-learning/proposal.md) 的前置需求。多帧、视频读取、学习和复核由后者负责。

## Capabilities

### New Capabilities

- `openai-context-assets`：OpenAI 通用资料变更、云端文件管理、授权隔离与清理。

### Modified Capabilities

- `ai-tag-suggestions`：稳定图文前缀、按模型缓存、入选图片文件引用与回退、用量及性能记录。

## Impact

涉及 OpenAI 请求组装、Files API、设置页、本机不备份的文件映射、诊断留档和分析日志。不改变 Gemini、Vertex AI、同类优选、原有学习任务、服务优先级及用户确认流程，不引入 Vector stores。
