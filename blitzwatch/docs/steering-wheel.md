# 东看看方向盘媒体键方案与实车验证

[模块概览](../README.md) · [播放规则](requirements.md) · [待讨论与验收](decisions.md)

目标车辆为 2020 款比亚迪汉 EV、DiLink 3.0。目标动作只有上一条、下一条。Android 版本、系统构建号、实车按键路由尚未核对。以下为接入和验证方案，尚未实施。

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
