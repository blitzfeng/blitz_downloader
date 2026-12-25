# Proposal

## Why

P1.2 已能在本机安全保存视频库。车机和手机仍只能看到库状态与数量，用户无法浏览已导入的作品。P2.1 交付可断网重开的真实首页，优先验证车机竖屏和手机日夜布局。

## What Changes

- 以[最终首页设计](../../../blitzwatch/docs/ui.md#home)为基准，用同一组本机数据绘制双端网格、数量、封面、作者、描述和发布日期。
- 按可见范围读取资料与封面，隔离缓存，提供缺图回退，保持旧库可浏览。
- 下拉与按钮共用检查更新逻辑。刷新、切换外观和返回首页时恢复浏览位置。
- 保留配置、设置及诊断，后续阶段接入筛选、点播、续播和离线状态。

## Capabilities

### New Capabilities

- `blitzwatch-video-home`：双端本机视频浏览、受限封面加载、更新反馈和位置恢复。

### Modified Capabilities

无。沿用应用外壳、网盘连接、本机库的行为和公共主题约定。

## Impact

影响 `:blitzwatch` 首页、Room 查询、OpenList 封面读取和测试。现有 v1 发布格式、下载器、服务端与数据库版本保持不变。新增通用样式需同步公共组件及规范。按[实施计划](../../../blitzwatch/docs/implementation-plan.md)验证 A01、A39、A41、A42 的首页部分，阶段内只构建 Debug。
