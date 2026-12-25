# Proposal

## Why

P2.1 能分页浏览真实资料。面对数千条短视频，用户需要在原页快速找到一位作者、多个标签或一段描述，并能断网筛选。下一阶段播放还需要取得完整、有序、与当前画面一致的结果。

## What Changes

- 按[双端基准](../../../../blitzwatch/docs/ui.md#home)开放作者、标签、搜索、排序。车机原位展开二级侧栏，手机使用底部弹层。
- 在当前本机库叠加作者、标签、关键词、网盘点赞与收藏、本机已看状态。支持逐项移除、清空和无匹配提示。
- 统一结果计数、分页、位置恢复和完整 ID 查询。保存本机排序选择，保持刷新与窗口切换体验。

## Capabilities

### New Capabilities

- `blitzwatch-video-filtering`：双端筛选、搜索、排序持久化及完整结果查询。

### Modified Capabilities

- `blitzwatch-video-home`：首页计数和顺序跟随当前查询，未筛选且尚无偏好时沿用原首页默认值。

## Impact

仅涉及东看看 Room、本机偏好、首页、样式约定和测试。沿用只读 v1 协议。按[实施计划](../../../../blitzwatch/docs/implementation-plan.md)验收 A02、A34、A39、A43 的浏览部分，兼顾 A01、A41。已看使用本机测试记录验证。正式播放、历史写入、自建列表与离线不在本次范围。
