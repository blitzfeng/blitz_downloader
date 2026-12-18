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

- 继承 [ComposeDialogFragment](../app/src/main/java/com/blitz/downloader/dialog/ComposeDialogFragment.kt)，在 `DialogContent()` 内使用 `DialogContainer`。窗口保持透明，圆角和背景仅由容器绘制。禁止嵌套 `Dialog` 或 `AlertDialog`，避免双层遮罩和圆角外露白边。
- 容器已提供上下各 24dp 内边距。标题使用 `DialogHeadline`（`headlineSmall`），正文使用 `bodyMedium`，正文左右各留 24dp。标题与正文间距 16dp，正文与操作区间距 24dp。长内容只滚动正文，确保操作可见。
- 使用 `DialogActions`，沿用左右各 16dp 的内边距。取消在前，确认在后，使用文字按钮。删除等破坏性操作使用明确动词和 `error` 文字色，保留统一的弹窗背景。

## 页面与通用控件

统一使用 [BlitzTheme](../app/src/main/java/com/blitz/downloader/ui/theme/BlitzTheme.kt) 的 `MaterialTheme.colorScheme`、`shapes` 和 `typography`。当前沿用固定浅色，页面和弹窗均不单独开启动态取色或深色模式。存量 XML 使用对应的主题属性和公共资源。

| 组件 | 圆角 | 背景与前景 | 布局 |
| --- | --- | --- | --- |
| 普通页面 | 0dp | `background` / `onBackground` | 内容左右各 16dp，分区间距 24dp |
| 普通内容卡片 | 12dp（`medium`） | `surface` / `onSurface` | 内边距 16dp，卡片间距 12dp |
| 描边输入框 | 4dp（`extraSmall`） | 透明底，正文 `onSurface`，描边沿用 M3 状态色 | 使用 `OutlinedTextField`，保留默认内容间距 |
| 主操作按钮 | 胶囊形（高度的一半） | `primary` / `onPrimary` | 使用 M3 `Button`，相邻操作间距 8dp |

页面标题用 `titleLarge`，正文用 `bodyLarge`，辅助说明用 `bodySmall` 和 `onSurfaceVariant`。交互控件触控区域至少 48 × 48dp。沉浸式媒体预览可沿用专用黑底与高对比前景，普通页面和弹窗不继承预览配色。

## 提交前检查

- 对照同类组件确认圆角、背景和间距一致。优先复用公共组件，缺少的样式在主题或公共组件内统一定义，避免在各页面重复写色值和尺寸。
- 检查窄屏、横屏、放大字体和键盘弹出时的布局，确认文字与操作可达、圆角外无底色、遮罩只有一层。
