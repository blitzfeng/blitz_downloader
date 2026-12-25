# 东看看方向盘媒体键方案与实车验证

[模块概览](../README.md) · [播放规则](requirements.md) · [待讨论与验收](decisions.md)

目标车辆为 2020 款比亚迪汉 EV、DiLink 3.0。目标动作只有上一条、下一条。P0.3 在 Debug 提供独立样片检测。目标车的 Android 版本、系统构建号、物理旋转和真实按键路由仍待停车实测。

## 样片检测入口与判读

1. 启动 Debug 版东看看。手机点右上角齿轮，车机点左下「设置」。在「车机控制」核对「启动竖屏」「方向盘切换」，长按页面顶部「设置」标题进入「按键检测」。返回键回到设置。正式包无此入口。
2. 系统车载模式或设备配置最小宽度达到 600 dp 时默认请求竖屏。窄屏可手动打开，关闭后跟随系统。预览车机布局只改变导航。比较请求、实际可用窗口和物理屏幕，系统保留横屏时可在布局里手选车机检查左栏。
3. 核对「首帧已显示」、画面和毫秒进度。三项复用同一段无声合成视频，靠顶部序号区分。约每 3 秒自动循环本条，手动切片首尾环绕。手动暂停后切换应停在目标项开头，点击播放才继续。
4. 「清空」后再按一次。列表最新在上，时间为与上一条记录的间隔，最多 40 条，返回后清空。「窗口」只观察，「会话按键」是实际收到的原始事件，系统可能只给按下。「会话命令」可能来自默认按键分发或控制器，不能据此推断硬件来源。「队列」显示实际序号变化。「单片循环」不算切片。
5. 检测页回到后台后会话停用。焦点失去后查看是否已暂停，重新播放需在前台主动操作。用左上返回退出后再次尝试切换，确认无后台响应。记录仅留在本次检测内，现场抄录时不包含个人资料。

在专用 Android 模拟器上验证标准事件时，将 `<serial>` 替换为已核对的序列号。先确认 AVD 名称，保持检测页在前台并启用方控。分别执行命令，核对每次实际序号变化。快速双按和独立控制器用仪器测试复核。

```sh
adb -s <serial> emu avd name
adb -s <serial> shell input keyevent 87
adb -s <serial> shell input keyevent 88
adb -s <serial> shell input keyevent --longpress 87
adb -s <serial> shell dumpsys media_session
adb -s <serial> shell cmd media_session dispatch previous
adb -s <serial> shell cmd media_session dispatch next
adb -s <serial> shell am instrument -w -e class com.blitzfeng.blitzwatch.ProbePlaybackTest com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner
```

注入媒体键和系统媒体分发都可能携带键值。无原始按键的路径由仪器测试直接调用控制器。样片无音轨，不能据此判断车内实际音量、导航播报和电话恢复。模拟器结果与实车结果分开登记。

**P0.3 模拟器记录**　Android 14 的 WatchP03 在前台收到 87、88 并正确切换，直接控制器命令也能切换。播放和暂停时应用会话均处于活动状态，系统全局目标仍为 `Media button session is null`。此时执行 `cmd media_session dispatch next/previous` 未观察到事件或切片。核对时分别记录应用会话、系统默认目标和实际序号，不能用其中一项推定其余两项。实车未测。

**P3.2 正式播放**　进入在线播放页后，只要允许方向盘切换且前台播放控制权有效，就可以用系统送达的上一条和下一条操作当前筛选队列。手动暂停后切片保持暂停。正式队列首尾不环绕。长按与同一次按键的重复投递只切一次，独立的快速两次短按可以切两项。关闭开关、切后台或退出后外部命令不切换作品。Debug 样片检测仍有独立入口和首尾环绕规则。

**P3.2 模拟器记录**　[正式播放验收](verification/p3.2/README.md)中前台 87、88 和直接控制器命令均能切片。系统全局媒体键目标为空，执行 `cmd media_session dispatch previous` 前后索引均为 2，未观察到送达。实车请在停车状态下分别使用检测页和正式播放页，记录系统是否实际送达，以及送达后队列变化是否符合预期。

### 停车复测记录

| 待测项 | 现场记录 | 状态 |
| --- | --- | --- |
| 车辆与系统 | 车型、DiLink 固件、Android 版本、系统构建号、密度、可用宽高 | 未测 |
| 竖屏和横屏 | 冷启、热启、开关关闭重启、物理旋转、系统拒绝时的横向操作、手动暂停后旋转 | 未测 |
| 实体方控 | 上下条各短按、快速两次、长按、半程后上一条、暂停切片。逐次记录窗口、会话按键、命令、队列及原车音源响应 | 未测 |
| 控制权 | 开关关闭、其他音源接管、后台、退出、休眠唤醒。检查是否抢占、重复或唤起，检查常亮解除 | 未测 |
| 其他按键与音频 | 音量、静音和语音等仍交系统。正式有声播放阶段另测导航降低音量、通话中断及恢复 | 未测 |

## 1. 能查到哪一层的协议

比亚迪官方[《比亚迪智慧开放平台 API 说明书》V1.0.5 第 3 节“键值说明”](https://oip.byd.com/uploads/20210824/46cd2d7c2e878b0a1c6b066967e7f6fd.pdf#page=12)列出转向盘多媒体按键。上一首和下一首的名称与 [Android KeyEvent 定义](https://developer.android.com/reference/android/view/KeyEvent#KEYCODE_MEDIA_NEXT)一致。下表中的数字来自 Android。

| 方向盘意图 | Android 键名 | 十进制键值 | 东看看动作 |
| --- | --- | --- | --- |
| 上一首 | [KEYCODE_MEDIA_PREVIOUS](https://developer.android.com/reference/android/view/KeyEvent#KEYCODE_MEDIA_PREVIOUS) | 88 | 切到本机当前队列的上一条，从头开始 |
| 下一首 | [KEYCODE_MEDIA_NEXT](https://developer.android.com/reference/android/view/KeyEvent#KEYCODE_MEDIA_NEXT) | 87 | 切到本机当前队列的下一条，从头开始 |

这是应用层可识别的按键含义。车辆内部如何把开关信号传给 DiLink 属于另一个层次。键值 87、88 不代表 CAN 报文编号。首版无需读取车辆总线，也不预设私有广播名、报文格式或车型专用 SDK。

**仍待验证的是事件能否送到普通应用。** 该说明书第 5 节提到 APK 系统签名要求，不能据此认定自行安装的应用可以使用厂商 SDK，也不能据此推断标准 Android 媒体会话必然收不到按键。未找到能直接证明这台汉 EV 对普通应用开放特定私有协议的公开资料。

个人开发者的 [laserfoxcn/mp3player](https://github.com/laserfoxcn/mp3player) 公开说明支持 DiLink 方向盘切歌，并提到媒体会话、音频焦点和车机自带播放器竞争。该案例支持优先验证标准路径，未证明与目标车机的固件、应用签名及实际路由相同。东看看退到后台即暂停，不采用持续抢回按键的策略。

## 2. 首选接入方式

同一意图可能以不同形式到达应用，实车检测要把以下两类输入分开记录。

| Android 接口 | 可能看到的内容 | 怎样判断 |
| --- | --- | --- |
| [MediaSession.Callback.onMediaButtonEvent](https://developer.android.com/reference/androidx/media3/session/MediaSession.Callback) | 系统传入媒体按键事件，可能含有 87 或 88 的 KeyEvent | 优先让 Media3 完成默认分发，诊断观察不额外执行一次切换 |
| [MediaController.TransportControls](https://developer.android.com/reference/android/media/session/MediaController.TransportControls) | 控制器发出 `skipToPrevious()` 或 `skipToNext()` 等命令 | 在播放器端检查命令和队列变化，不能把收到原始 KeyEvent 作为切换的前提 |

以上是 Android 支持的两条应用层路径，具体固件选择哪条需以实车记录为准。

1. **播放页建立媒体会话。** 由 Media3 MediaSession 连接 ExoPlayer 及当前播放队列，正确报告播放状态与可用的上、下条命令。实际播放时按 Android 规则管理[音频焦点](https://developer.android.com/media/optimize/audio-focus)。持有焦点本身不能保证收到方控。
2. **以媒体命令为主。** 系统可能把媒体键交给会话，也可能由车机媒体控制器直接发出上一项或下一项命令。按 [Media3 媒体键处理说明](https://developer.android.com/media/media3/session/control-playback)在播放器命令入口处理。没有原始键值仍可能收到控制命令。
3. **验证前台按键路径。** 根据 [Android 前台媒体按键分发说明](https://developer.android.com/media/legacy/media-buttons)，记录前台窗口收到的 KeyEvent。只有实测窗口能收到而会话无法处理时，才在前台补接已确认的媒体键。事件已处理后不再转发，避免窗口、会话和控制命令各切一次。
4. **共用一套切换规则。** 方控、手势和屏幕按钮使用同一份本机队列，跳过当前作品剩余遍数，定位到目标作品第一遍的开头。播放时切换继续播放，手动暂停时切换仍暂停。特别检查 [Player 的上一项操作](https://developer.android.com/reference/androidx/media3/common/Player#seekToPreviousMediaItem())，避免看了几秒后按上一条仅回到本条开头。随机播放与列表循环独立生效，当前轮内沿用已保存的顺序。
5. **限制响应范围。** 仅在开关开启、前台播放页有可用队列且未被其他音源接管时响应。按下和松开合计一次，过滤长按产生的重复事件，保留两次独立短按。关闭方控、退出播放或切后台后停止响应，不唤醒应用、不改观看点、不抢其他播放器。音量、静音、电话、语音等按键保留系统行为。

## 3. 第一次实车测试需要分清的情况

先在手机和模拟器验证标准媒体键、控制器命令、重复事件、前后台切换和队列逻辑。模拟成功只说明应用逻辑可用。实车验证安排在停车状态，遵守车机显示限制。

测试版从设置页的隐藏入口开启临时“按键检测”面板，在真实播放页内观察。记录系统版本、前后台、焦点、会话状态、事件来源、按键值、按下或松开、重复次数、收到的媒体命令以及切换前后队列序号。诊断不上传，避免记录凭据、视频地址和个人内容。

| 实车现象 | 判断及下一步 |
| --- | --- |
| 会话收到命令，窗口没有键值，视频正确切换 | 标准命令路径已经够用，无需再监听厂商事件 |
| 只有前台窗口出现 87 / 88 | 采用前台补接，屏蔽同一次按键的重复投递 |
| 事件和命令都有，单按跳了两条 | 对照时间及事件来源，保留一个消费入口 |
| 自带播放器切歌，东看看没有事件 | 检查当前音源、会话状态和焦点，分别在自带播放器退出、暂停、切换音源后复测 |
| 标准命令正常，实体键始终没有任何回调 | 记录车型、系统构建号与竞品表现，再核对该固件可用的厂商公开接口和授权条件。暂保留屏幕按钮，不能据此断言一定需要私有协议 |

**验收重点**　分别短按上一条、下一条，测试连续两次短按、长按、当前视频已播放较久、剩余多遍、无限播放、四种队列模式、已失效成员和首尾边界。前台手动暂停后按下一条应切换作品并保持暂停。检查既不重复切换，也不让其他播放器同时响应。

短暂导航播报期间视频继续播放并降低音量，播报结束恢复音量。来电时暂停，通话结束时只恢复仍在前台、此前播放且未手动暂停的内容。其他音乐应用开始播放时暂停，车机休眠前保存观看点并暂停。切后台或失去播放控制权后不让方向盘按键唤起播放。按[验证清单](decisions.md)在停车状态逐项检查。
