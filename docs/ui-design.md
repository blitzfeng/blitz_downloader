# BlitzDownloader UI 设计规范

全项目以 Google Material Design 3（M3）为基础。下表是本项目的统一取值。新功能直接采用，修改存量界面时只统一本次涉及的组件，无需重写整个页面。

## 弹窗与浮层

按交互方式选择容器。提示、删除确认、进度、输入和列表选择共用同一种居中弹窗，内容多少或操作风险不改变外框样式。

| 类型 | 适用场景 | 圆角 | 容器背景 | 布局与遮罩 |
| --- | --- | --- | --- | --- |
| 居中对话框 | 确认、短表单、单选或多选 | 四角 28dp（`extraLarge`） | `surfaceContainerHigh` | 宽 280–560dp，左右外边距至少 24dp，窄屏以可用宽度为限。窗口遮罩 60%，色调高度 6dp |
| 模态底部弹层 | 上下文操作、筛选、日志详情 | 上两角 28dp，下两角 0dp | `surface` | 贴底，内容左右留 16dp，使用 `ModalBottomSheet` 自带遮罩，底部避开导航栏 |
| 全屏对话框 | 多步骤编辑、需要持续输入的复杂表单 | 四角 0dp | `surface` | 铺满窗口，无额外遮罩，顶栏提供关闭和提交操作，内容避开系统栏 |
| 锚点菜单 | 更多操作、短选项列表 | 四角 4dp（`extraSmall`） | `surfaceContainer` | 使用 `DropdownMenu`，靠近触发控件，无遮罩 |

### 居中对话框的实现

- 已由 Compose 页面管理显示状态、需要在不同 Activity 复用的选帧弹窗，使用同一公共文件内的 `BlitzComposeDialog`，继承页面的 `BlitzTheme`，复用 `DialogContainer`、`DialogHeadline` 和 `DialogActions`。媒体预览区使用黑底等比显示，等待解码时保留上一帧，操作区固定在可滚动正文之外。

- 继承 [ComposeDialogFragment](../app/src/main/java/com/blitz/downloader/dialog/ComposeDialogFragment.kt)，在 `DialogContent()` 内使用 `DialogContainer`。窗口保持透明，圆角和背景仅由容器绘制。禁止嵌套 `Dialog` 或 `AlertDialog`，避免双层遮罩和圆角外露白边。
- 容器已提供上下各 24dp 内边距。标题使用 `DialogHeadline`（`headlineSmall`），正文使用 `bodyMedium`，正文左右各留 24dp。标题与正文间距 16dp，正文与操作区间距 24dp。长内容只滚动正文，确保操作可见。
- 使用 `DialogActions`，沿用左右各 16dp 的内边距。取消在前，确认在后，使用文字按钮。删除等破坏性操作使用明确动词和 `error` 文字色，保留统一的弹窗背景。

## 页面与通用控件

各 Android 应用分别依赖 `:core:designsystem`。共用 [BlitzTheme](../core/designsystem/src/main/java/com/blitzfeng/core/designsystem/BlitzTheme.kt) 提供的 `MaterialTheme.colorScheme`、`shapes`、`typography` 和 `BlitzSpacing`。页面和弹窗不自行取色，各应用均关闭壁纸动态配色。

- **下载器**保留[原主题入口](../app/src/main/java/com/blitz/downloader/ui/theme/BlitzTheme.kt)，始终传入 `BlitzLightColorScheme`。主色 `#667EEA`，弹窗 `surfaceContainerHigh` 为 `#F1F3FC`。设置内容与 Compose 弹窗固定浅色，默认 XML 外层沿用日夜资源，深色系统下保留 `values-night` 的 `DarkActionBar`。标签管理页和原播放器自带 Toolbar，显式采用与日间主题共享的 [Theme.BlitzDownloader.Toolbar](../app/src/main/res/values/themes.xml)，使用浅色控件并关闭系统标题栏，避免重复创建。播放画布保持黑色。
- **闪传**复用固定浅色 BlitzTheme 和 Material 3。顶部用分段按钮切换发送与接收，连接后在同一位置提供断开操作。可用宽度至少 640 dp 的横屏将连接区和文件区并排展示，窄屏单列滚动。文件列表和连接区共用普通内容卡片，发送按钮固定在列表下方，二维码使用黑白高对比图像。
- **东看看**由 [WatchTheme](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/ui/WatchTheme.kt) 传入日夜色表，默认跟随系统。本机可固定深色或浅色。`background` 为页面底色，`surface` 为卡片和浮层，`onSurface`、`onSurfaceVariant` 为主次文字，`secondary`、`secondaryContainer` 为导航强调和选中底色，`primary` 为主操作，详见[双端基准](../blitzwatch/docs/ui.md#home)。
- **通用设置行**使用 [SettingsRow](../core/designsystem/src/main/java/com/blitzfeng/core/designsystem/SettingsRow.kt)，下载器仍可调用原包封装。标题 `bodyLarge`，说明 `bodySmall` 13 sp，间隔 2 dp。行内左右 16 dp、上下 14 dp。普通入口整行点击，传 `selected` 切换为整行单选，同组外层使用 `selectableGroup`。禁用传 `enabled = false`，装饰图标不另设点击和语义。分组外框统一使用内容卡片圆角。
- **开关设置行**使用同文件的 `SettingsSwitchRow`，与普通设置行共享字阶、间距、触控范围和禁用样式。整行提供唯一的开关语义，右侧 `Switch` 只显示已保存状态。独立开关不放入单选组。
- **东看看播放控件**统一使用 [PlaybackScreen](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/ui/PlaybackScreen.kt)。日夜均用黑色画布与白色操作，视频等比完整或居中裁切，控件避开系统栏。顶部黑色渐变从 80% 到透明，左侧返回，右侧显示当前画面模式。底部从透明过渡到 72% 和 96%，资料左侧放次数，进度条触控高 48 dp，轨道 4 dp、滑块直径 12 dp。车机主按钮 64 dp 靠左下，手机 58 dp 居中。中央消息与定位预览统一用 78% 黑底、白字、圆角 `large` 和 16 dp 内边距。自动隐藏默认开启，播放中无操作 5 秒后隐藏，轻触唤出。
- **东看看导航**通过同一个导航项组件呈现车机左栏和手机底栏。选中图标使用胶囊底，标签加粗，预留项降低对比并标记禁用。车机常规图标 28 dp、手机 24 dp，窄屏左栏允许滚动。手机字体缩放超过 1.25 时底栏使用 `labelSmall`，四字导航项按 1.4 倍权重分配宽度。
- **东看看竖版作品卡片**统一使用 [VideoCard](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/ui/VideoCard.kt)。车机常规三列，竖屏宽高比 0.58，宽横屏取 0.76 以便首行显示日期，圆角 `large`。手机常规两列，宽高比 2:3，圆角 `medium`。间距 12 dp，窄屏或大字可减少列数。封面居中裁切，缺图时保留尺寸。底部黑色渐变从透明过渡到 62% 和 90% 不透明度。作者、描述、发布日期均为白字，日期不透明度 87%。车机依次用加粗 `titleLarge`、`bodyLarge`、`bodyMedium`，手机用加粗 `titleMedium`、`bodyMedium`、`bodySmall`。长文本单行省略，读屏合并整张卡片。

| 组件 | 圆角 | 背景与前景 | 布局 |
| --- | --- | --- | --- |
| 普通页面 | 0dp | `background` / `onBackground` | 内容左右各 16dp，分区间距 24dp |
| 普通内容卡片 | 12dp（`medium`） | `surface` / `onSurface` | 内边距 16dp，卡片间距 12dp |
| 描边输入框 | 4dp（`extraSmall`） | 透明底，正文 `onSurface`，描边沿用 M3 状态色 | 使用 `OutlinedTextField`，保留默认内容间距 |
| 主操作按钮 | 胶囊形（高度的一半） | `primary` / `onPrimary` | 使用 M3 `Button`，相邻操作间距 8dp |

页面标题用 `titleLarge`，正文用 `bodyLarge`，辅助说明用 `bodySmall` 和 `onSurfaceVariant`。交互控件触控区域至少 48 × 48dp。沉浸式媒体预览可沿用专用黑底与高对比前景，普通页面和弹窗不继承预览配色。

## 东看看家庭来源

沿用 WatchTheme 和 BlitzTheme 的日夜颜色、间距和触控尺寸。手机在应用标题下方、车机在左栏右侧的内容区顶部使用 Material 3 分类标签。顺序固定为「短视频」「合集」「家庭视频」。点击和横向滑动使用同一选中状态，选中项提供无障碍语义。纵向滚动内容和播放器内手势保持原行为。

- 「短视频」标题栏显示当前来源，点按使用共享 WatchSheet 和 SettingsRow 单选 VPS 或家庭 NAS。两者都保留作者、标签和搜索。播放列表、已离线和列表同步只在 VPS 可用。浏览 VPS 短视频时不为家庭分类预取封面或建立组网。
- 「合集」展示封面、名称及可播放数量。详情按发布顺序列出视频，有有效观看点时提供续播。手机底栏和车机侧栏按分类切换。
- 「家庭视频」可按文件夹或全部视频浏览。家用分类的最近播放、筛选条件和浏览位置按来源和账号隔离。
- 「设置」仍在手机右上、车机左下。未配置的分类复用 `LibraryPrompt`，居中展示插图、标题、分类说明和主操作，空间不足可纵向滚动。两个家庭分类都引导到同一配置入口，允许没有 VPS 配置的用户直接登录家庭库。状态文案区分连接中、已确认的连接方式和重试提示。缓存封面不代表当前已连接。

## 东看看基础播放

双端复用 `PlaybackScreen`。媒体画布固定黑底等比完整显示，上下黑色渐变托起白色控件，顶部左侧为返回和应用名。底部从上到下是次数与作品资料、进度和播放操作。作品名使用加粗的车机 `headlineSmall` 或手机 `titleLarge`，作者与标签用 `bodyMedium`，时间用 `labelMedium`。长文单行省略。次数入口使用 48 dp 描边圆形，播放键为车机 64 dp、手机 58 dp 白色圆形，切换键最小 48 dp。车机播放键组靠左，顺序和列表靠右。手机播放键居中，顺序和列表分列两端。更多操作在右上，视频详情只展示有效资料，缺失项写“未知”。离线标识待接入。

次数编辑共用 `PlayCountSheet`，复用模态底部弹层和 `FilterChoice`，快捷项可换行。自定义输入支持数字键盘、错误提示和滚动避让，确认操作固定在滚动区下方。设置页沿用 `SettingsRow` 和 `SettingsSwitchRow`。首页返回标记用 28 dp 半透明黑底白色播放图标。

## 东看看播放缓存

车机与手机共用 [CacheScreen](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/ui/CacheScreen.kt)。从设置的“离线与缓存”进入空间管理，顶部返回和标题固定，正文可滚动。占用卡片使用 `medium` 圆角，64 dp 圆环用 `primary` 和 `tertiary` 区分播放和封面缓存，旁列两项数值，另列设备剩余空间、预留和待释放量。未接入的离线项目单独说明。上限与清理项复用 `SettingsRow`，上限选择沿用 `WatchSheet` 单选列表，清理和缩容共用 M3 确认弹窗。播放页更多菜单复用清理确认与结果，短时网络和缓存提示使用播放消息样式并避开底部控件。

## 东看看续播、队列与历史

双端复用 [QueuePanel](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/ui/QueuePanel.kt) 的续播栏、缩略图、双行文字和弹层。首页底部使用 `surfaceContainer`，手机保留其下方导航。左侧整区直接接续，`primary` 圆形主按钮在车机为 60 dp、手机为 48 dp。右侧“列表”独立打开队列。大字时可省略缩略图。当前作品卡片用 2 dp 主色描边和右上播放标记。

队列、播放顺序和详情使用 M3 模态底部弹层，`surface` 底色，左右各留 16 dp，加粗 `titleLarge` 标题和独立关闭按钮。队列行至少高 68 dp，当前行使用 `secondaryContainer` 和 `medium` 圆角。历史和队列共用 38 × 50 dp 小圆角封面、加粗 `titleMedium` 主文字与 `bodySmall` 辅助文字。开关复用 `SettingsSwitchRow`。历史清除使用 M3 确认弹窗，可滚动正文说明保留项，额外清除续播默认不勾选。交互目标至少 48 dp。

## 东看看自建播放列表

- 车机二级栏沿用筛选栏的宽度、窄屏覆盖模式、`extraLarge` 圆角和 `outlineVariant` 边框。手机面板与两端管理、改存及新建共用 [WatchSheet](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/ui/QueuePanel.kt)，标题和底部操作固定，中间内容可滚动。
- [播放列表行](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/ui/PlaylistHome.kt)最小高度 68 dp，选中使用 `secondaryContainer` 与 `large` 圆角。复用队列的 38 × 50 dp 缩略图、缺图占位、`titleMedium` 主标题与 `bodySmall` 辅助文字。排序箭头和勾选是独立触控区，操作至少 48 dp。整表续播与首页续播按来源分区。
- [快加反馈](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/ui/QuickSave.kt)放在播放器资料上方，左右留 16 dp，最大宽 560 dp，最小高度 56 dp。使用 `surfaceContainerHigh`、`large` 圆角，状态使用 `titleLarge`，操作使用 `titleMedium`，最小触控高度 56 dp。“更改”置左，“撤销”置右，内部宽度低于 400 dp × 字体缩放倍数时文字独占上行。成功新增后提供 5 秒更改和撤销，换片保持原目标，不新增常驻按钮。删除确认用统一居中弹窗，确认动作使用 `error`。

## 东看看首页筛选

两端共用 [FilterPanel](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/ui/FilterPanel.kt) 和 [FilterControls](../blitzwatch/src/main/java/com/blitzfeng/blitzwatch/ui/FilterControls.kt)。筛选状态只通过本机数据改变，日夜模式使用 `WatchTheme` 统一色表。

- 车机二级侧栏使用 `surface`、`extraLarge` 圆角、1 dp 的 `outlineVariant` 描边。左右各留 12 dp。左栏之外通常取剩余宽度的 38%，限制为 212–288 dp。空间不足或大字体时覆盖结果区，主导航和收起按钮保留。
- 手机使用 M3 模态底部弹层。标题用加粗 `titleLarge`，左右各留 16 dp，正文独立滚动。底部清空与确认按钮至少高 52 dp，使用主题胶囊按钮，确认项显示当前预览数量。输入沿用描边输入框，用 `background` 衬底和 `outlineVariant` 区分静止边界。
- 作者行使用 `large` 圆角，至少高 60 dp，首字头像为 32 dp 圆形。选项与可移除条件统一用 `medium` 圆角和 `bodyMedium` 字级，触控至少 48 dp，间隔 8 dp。选中时使用 `secondaryContainer`、`onSecondaryContainer` 和加粗文字，配合勾选或移除图标。条件条横向滚动。
- 普通筛选项、清空按钮和排序菜单使用 `surfaceContainer`，浅色为 `#E9EDF7`，深色为 `#293247`。排序菜单跟随标题行按钮，用勾选和单选语义标示生效值。已看只在筛选和条件条显示。

## 夯归因与综合审美

综合门槛卡片内使用 OutlinedButton 展示当前范围和「切换或新增」。沿用 MD3 圆角选择弹窗、可滚动单选列表与固定关闭按钮，通用组和已设样例的组优先显示。明确评价方式全局生效。专属组标注锁定主导属性，辅助属性和比例选填。学习计划、审核和复核中保留组名。确认学习计划的每组视频使用 `StudyGroupCheck`，标题行作为单一复选框响应点击，配合 `TriStateCheckbox` 显示全选、部分选中、未选和可用原片计数。没有可选原片时仅展示组名和原因。

单条和批量复用 `AttributionButton` 和 `AttributionDialog`。标签旁展示一行可换行的归因摘要，比例和审核依据按需展开。弹窗用统一圆角标题、可滚动正文和固定操作，主次及比例同时用文字解释，避免只靠颜色表达。批量设置必须先展示适用范围。门槛页使用主题卡片和可换行的 FilterChip 区分关闭、仅评估和参与建议。

## 提交前检查

- 对照同类组件确认圆角、背景和间距一致。优先复用公共组件，缺少的样式在主题或公共组件内统一定义，避免在各页面重复写色值和尺寸。
- 检查窄屏、横屏、放大字体和键盘弹出时的布局，确认文字与操作可达、圆角外无底色、遮罩只有一层。

## 网盘备份与恢复

家庭 NAS 的「家庭账号类型」使用共享的单选设置行，显示专用账号和全盘普通账号。下方展示选定类型对应的固定 WebDAV 目录，切换时清除表单凭据和预览，提示重新测试。保存前的任务继续使用原配置。

「备份策略」使用一组 `selectableGroup` 和两行共享 `SettingsRow`，默认选中家庭 NAS，可单选 VPS。下方标题明确显示正在管理的目标。查看另一份配置或点按通知只切换展示内容，单选状态保持不变。未选中目标可查看进度和暂停，开始和继续备份需先切换策略。管理页的提交提示包含本次目标。

管理页视频封面右下角使用 [VideoPlaceBadge](../app/src/main/java/com/blitz/downloader/ui/VideoPlaceBadge.kt)。角标距边缘 6dp，24dp 圆形底使用 `scrim` 的 72% 不透明度，内含 14dp 图标。宿主和子视图通过 `ThemeOverlay.BlitzDownloader.MediaBadge` 保持背景透明，圆形底外直接显示封面。手机、带勾的云、空心云、时钟分别表示仅本地、已备份、仅云端、待核对。角标提供无障碍名称，不占用标签行，不接管点击或长按。失效和图集卡片隐藏角标。筛选弹窗复用相同图标并配文字，提供历史备份核对进度和手动重试。

普通模式在更多菜单中提供「存储位置」筛选，多选模式只在已选视频时显示「释放手机空间」与「回存到手机」。释放入口与删除记录分开。筛选、操作预览、流量提醒和播放重试复用 `ComposeDialogFragment` 和 `BlitzTheme`，标题用 `titleLarge`，清单用 `bodySmall`。预览列出可操作的作品、数量、空间和跳过原因，明确确认后才修改文件。用线性进度条配合逐项计数，结束后展示结果。播放缓存设置复用备份页标题、文本按钮及 Material 3 下拉菜单。

管理页的普通顶栏在搜索左侧保留「备份新文件到网盘」按钮，视频和图集共用同一入口。使用 `BlitzTheme` 的 `onPrimary` 图标色、Material 3 `IconButton` 的默认触控区域和 24dp 云上传图标。搜索展开或多选时隐藏，退出后恢复。未配置时打开网盘设置，已有任务时打开进度页。备份页沿用范围选择控件显示「修改标签后自动增量备份」，提示只更新已备份作品的标签及启用的数据库副本，提醒用户手动备份新文件。

前台任务复用「云备份」通知。标题显示当前阶段，扫描显示作品数，传输显示核验文件数、本轮上传量和可用的实时速度。进度条表示当前阶段，数字百分比只在总量可知时显示。点按通知回到备份页。通知不展示账号、文件名、作者、网址或原始异常信息。

在已保存配置的备份操作下方提供「完整性检查」文字按钮。展开后用 Hint 说明只读检查最新版本，使用原有选择控件征求回读授权，每次默认关闭。检查期间使用 Material 3 线性进度条，显示已检查文件数和总数，提供取消入口。检查结果与最近备份成功状态分别显示。

备份状态下方的「网盘存储空间」沿用 `titleMedium`、`TextButton` 和 Material 3 线性进度条。总容量、已用、剩余按 GiB 保留两位小数，解释整盘统计和实际可用量的文字复用 `Hint`。连接变更后清除旧读数，读取失败不显示零容量。刷新容量独立于备份快捷操作。

设置页「数据管理」卡片内的「网盘备份与恢复」紧接「恢复备份」。双行入口与 AI 配置共用 [SettingsRow](../app/src/main/java/com/blitz/downloader/ui/SettingsRow.kt)，整行可点，左右 16dp、上下 14dp，标题和摘要间距 2dp。点击后进入独立 Compose 页面，使用 BlitzTheme 和 Material 3 控件。可滚动内容避让系统栏和键盘，输入框单行，密码遮蔽，窗口禁止截图。连接测试前说明探测文件和本机加密保存行为。重开自动回填，清除连接入口在尚未启用备份时也可用。只有测试成功后才展示范围，预览后再确认发布设备和上传。页首保留一个备份快捷操作。空闲时为「立即备份」，运行和等待时为「暂停」，暂停或需重试时为「继续备份」。展示最近成功、本轮上传数和流量、已核验的文件数及字节数。有有效样本时显示上传速度与估计剩余时间。传输期间单列服务端 SHA-256 或手机回读状态。回读时显示失败阶段、脱敏原因和下次探测倒计时。扫描本机、上传与校验、云端复核和发布前检查分别显示进度，扫描时保留上次核验结果。恢复使用独立组件，按版本选择、私有区预检、冲突摘要与二次确认的顺序显示。备份范围将 AI 诊断附件标为「图片明文，文本加密」。已保存配置和选择范围处分别提示图片的可见范围，预览按去重后的文件估算容量。传输中分别显示加密数据库、诊断文本和恢复清单的进度。选择加密范围时允许先预览容量。未确认密钥时在开始备份按钮上方说明原因，导入或回读后保留预览，重新确认范围。密钥仅通过系统文件选择器离线导出和回读，页面只显示编号。

网盘页在主备份操作下方按配置展示「备份完整数据库」，说明跨日首次标签同步和同日增量的区别。选版恢复按时间从新到旧每页最多显示八个标记，标明完整副本或增量依赖的版本号。点选后读取并核验对应索引，显示作品数和大小。与「完整性检查」并列的「清理预览」使用同一套只读任务提示、进度和取消控件，分别展示退役旧恢复点和超期未完成上传的估算数量、容量。每页最多六项，列出相对路径、类型和大小，显示保留规则和跳过数量。不得提供删除操作。

## 相册可见性

「图片文件夹（含 AI 诊断图片）」同时控制图集和 AI 诊断目录。两个目录状态不一致时显示部分隐藏，点击可全部恢复显示。升级时已有图集隐藏标记且已获所有文件访问权限的设备，会自动隐藏诊断目录。系统相册可能延迟更新。

## 网页媒体库

网页使用 [共享样式](../web/src/style.css) 的浅色背景、蓝紫主色、12px 卡片圆角和统一焦点描边。桌面使用白色侧栏、顶部搜索与刷新、类型标签页和多选筛选条。窄屏将侧栏折叠为抽屉。网格、列表和详情共用发布时间格式、作者和标签，缺失发布时间不以下载日期代替。视频与图集共用顶部导航、深色预览区和右侧作品信息，窄屏上下排列。点赞和收藏只展示已备份的状态。

## 家庭媒体管理网页

本机 Vue 管理页的布局、颜色、圆角和控件状态集中在 [theme.css](../tools/media-indexer/frontend/theme.css)。沿用 Blitz 浅色主题，导航选中态使用浅色容器，主按钮使用深色调保证白字对比度。桌面侧栏在窄屏切换为横向导航。发布确认按当前来源独立展示，授权条件未满足时禁用启用按钮。

### 家庭组网验证页

独立验证包采用下载器的浅色 BlitzTheme、Material 3 表单、BlitzSpacing 和大圆角结果卡片。组网、AI 和结果依次排列。主要操作是并发验证，两个单项测试使用次级按钮。验证期间提供停止操作，结果保留在本页直到下一轮。Toast 只提示操作状态，复制内容仅含固定诊断文案、协议、状态码和数值，禁止复制密钥和媒体路径。

测速选择器复用 Material 3 FilterChip，窄屏可横向滚动。只读自动对比和固定并发分开展示，说明总预算与分组预算。速度曲线使用公共 SpeedChart 组件、主题主色折线和低强调度网格，以正文到达速度（Mbps）为纵轴，时间为横轴。文字同步展示最近值、最低值和峰值，曲线不依赖颜色传达结果。UI 文案统一使用系统 VPN，不假定具体客户端。
