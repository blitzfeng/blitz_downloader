# 闪传

同一个 APK 可安装在手机和能运行普通 Android 应用的车机上，最低 Android 7.0。仅在停车时操作车机。

## 传输

1. 两台设备加入同一 Wi-Fi，或开启手机热点并让车机连接。优先选用双方都支持的 5 GHz 网络。文件直接通过局域网传输，不需要账号、蓝牙或云中转。
2. 车机打开「接收 → 生成接收码」。请只向可信发送者展示，二维码三分钟内有效。扫码连接后即可接收多批文件。离开前点「断开连接」。
3. 手机选择「发送 → 扫码连接」，只在扫码时需要相机授权。也可以先在文件管理器或相册选择文件，使用系统分享菜单发送至「闪传」。
4. 「选择文件」调用系统文件选择器，支持多选。「浏览目录」通过系统授权一个目录，再在应用内进入子目录、勾选文件，点「完成」回到待发列表。系统不允许授权整个下载目录时，请用「选择文件」。
5. 检查待发列表，点击「发送」。同一设备连接期间可以切到其他应用分享，再回到闪传发送。大文件传输时请保持两端前台。停止传输会断开连接，已保存的文件会保留。
6. 车机在「接收」的收件箱中点「打开」。图片等文件交给系统默认应用或选择器。APK 会交给系统安装器，按系统提示授权此来源并确认安装。只安装可信文件。车机厂商可能禁用安装或未预装某些查看器。

## 文件与网络

- 从 1.1 起，接收文件保存到公共目录 `Download/闪传/`，可从系统文件管理器进入，卸载应用仍会保留。重装后，旧安装创建的文件可能仅在系统文件管理器中可见。收到同名文件时自动编号，保留原文件。
- Android 10 及以上通过系统下载库保存，无需存储权限。Android 7–9 在首次生成接收码前申请存储权限。
- 升级前收到的私有文件仍在收件箱中，标记为「旧版应用内文件」，不会自动复制到公共目录。卸载或清除数据仍会删除这些旧文件。
- 只连接同一私有 IPv4 子网。二维码包含一次性凭据和临时证书指纹。传输使用 TLS，发送端按接收端的保存回执移除队列中的文件。传输中断且未收到回执时，请先核对收件箱再重试。首版不支持断点续传或进程退出后继续。
- 不能连接时请确认设备时间正确、两台设备在同一网段、热点允许设备互访，且没有 VPN 或多个冲突的网络接口。刷新接收码后重试。请勿将二维码转发给他人。

## 构建和验证

在仓库根目录执行：

```powershell
.\gradlew.bat :blitztransfer:assembleDebug :blitztransfer:testDebugUnitTest :core:pairing:testDebugUnitTest :blitztransfer:lintDebug
```

调试包位于 `blitztransfer/build/outputs/apk/debug/blitztransfer-debug.apk`。执行 `.\gradlew.bat :blitztransfer:assembleRelease` 可生成签名安装包 `blitztransfer/build/outputs/apk/release/blitztransfer-release.apk`。应用包名为 `com.blitzfeng.blitztransfer`，签名沿用仓库中其他应用的配置。

JVM 测试使用 Debug 环回接口验证二维码编码与识别、TLS、多文件回执、空文件、未知大小、重名、异常帧和路径处理。Android 测试涵盖界面切换、TLS、分享、系统打开类型与只读授权、公共下载路径、重名处理和中断清理。使用单独的测试模拟器，替换下方序列号后运行。


```powershell
.\gradlew.bat :blitztransfer:assembleDebug :blitztransfer:assembleDebugAndroidTest
adb -s emulator-5582 install -r blitztransfer/build/outputs/apk/debug/blitztransfer-debug.apk
adb -s emulator-5582 install -r -t blitztransfer/build/outputs/apk/androidTest/debug/blitztransfer-debug-androidTest.apk
adb -s emulator-5582 shell am instrument -w com.blitzfeng.blitztransfer.test/androidx.test.runner.AndroidJUnitRunner
```

实机验收时，用手机热点和车机分别测试首次扫码、系统多选分享、跨目录多选、再次发送、断网清理，最后检查图片和 APK 能否交给该车机的系统应用。
