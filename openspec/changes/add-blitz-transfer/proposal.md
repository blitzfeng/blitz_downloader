## Why

手机上的安装包、图片和其他文件需要方便地交给 Android 车机，在车机上继续使用。独立应用可在两台设备安装，无需下载器账号或云端服务。

## What Changes

- 新增「闪传」应用，同一 APK 提供扫码发送与显示二维码接收。
- 支持外部分享、目录浏览多选、批量传输和系统打开。

## Capabilities

### New Capabilities

- `blitz-transfer`：局域网扫码配对、选择文件、传输与接收管理。

### Modified Capabilities

无。

## Impact

新增 :blitztransfer，复用 :core:designsystem 和 :core:pairing，保留原有配置配对协议。
