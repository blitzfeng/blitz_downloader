## Context

两端为可安装普通 Android 应用的设备，首版按前台使用设计，支持同一 Wi-Fi 或一端连接另一端热点。

## Goals / Non-Goals

首版选择局域网 TCP 流式传输，支持连续发送多批。暂不提供蓝牙、云中转、断点续传、后台保活或静默安装。

## Decisions

- 复用私网路由检查、临时证书和二维码识别，用独立前缀与握手隔离配置配对。二维码三分钟内一次有效，已建立的连接继续传输。
- 发送端通过系统分享和 Storage Access Framework 读取 content URI，明确点击发送后才传输。
- 接收端写入公共目录 `Download/闪传/`。Android 10 及以上使用 MediaStore.Downloads 和 IS_PENDING，Android 7–9 申请存储权限并在同卷暂存后改名。文件发布后回执，通过下载库 URI 或 FileProvider 按文件类型临时授权系统应用读取。
- 采用 Compose、BlitzTheme 和 ViewModel，横屏分栏，竖屏单列。

## Risks / Trade-offs

热点隔离、VPN、系统文件选择器或安装器缺失可能影响功能，应提示用户。公共文件在卸载后保留。原有私有文件留在原处，收件箱单独标记，卸载时清除。回执丢失需核对接收列表。
