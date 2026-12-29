# 东看看家庭视频播放

## Why

东看看需要在已有 VPS 和本地视频以外独立读取家庭合集和普通视频。外网建连与连续读取的代价不同，播放器要能复用直连，验证每段内容，并在拖动时优先取得新位置的画面。

## What Changes

- 短视频可在 VPS 和家庭 NAS 之间单选，观看选择独立于下载器的备份策略，重启后保留。

- 在手机和车机首页顶部提供「短视频」「合集」「家庭视频」三个分类。日常观看直接从首页进入，首次使用可跳转到家庭 NAS 配置。
- 「合集」展示 Collections 的合集封面、详情与播放顺序。「家庭视频」提供 Media 的文件夹和全部视频两种浏览方式。
- 接入共享传输与有界双路预取，隔离播放进度、缓存及失败状态。

## Capabilities

### New Capabilities

- `home-nas-playback` 提供东看看家庭视频播放能力。

### Modified Capabilities

- `blitzwatch-app-shell` 根据顶部分类切换手机底栏或车机左栏，保留原短视频导航和设置位置。
- `blitzwatch-video-home` 首页显示当前分类和对应的内容、连接状态及可用操作。

## Impact

涉及 blitzwatch 的家庭入口、索引、播放数据源和测试。依赖[共享传输](../add-easytier-android-core/proposal.md)。VPS、离线和本地来源保持原路径。不增加图片浏览或远端写操作。
