# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 项目概览

Android 应用（Kotlin），用于批量下载抖音视频与图集。实现思路刻意对齐 Python 项目 [F2](https://github.com/Johnserf-Seed/f2)：**纯 HTTP API 模拟**（Retrofit/OkHttp + 签名查询参数 + Cookie），而非 WebView DOM 抓取。WebView 仅作为登录界面以及 Cookie / UA 的引导来源。

仓库包含 `:app`、`:blitzwatch` 和多个共享模块。Android、Web、服务端及工具的归属见[仓库目录规划](docs/project-layout.md)。

下载器模块 `:app`，包名 `com.blitz.downloader`，applicationId 同上。minSdk 24 / target 与 compile SDK 36，Kotlin + Java 11，同时启用 View Binding 与 **Compose**（`buildFeatures { viewBinding = true; compose = true }`），Room 走 KSP 处理。版本号锁定在 `gradle/libs.versions.toml`（含 compose-bom 与 `kotlin-compose` 编译器插件）；零散依赖（cardview、viewpager2、fragment-ktx、lifecycle、okhttp 4.12、retrofit 2.9、gson 2.11、coil 2.7、kotlinx-coroutines 1.9）直接写在 `app/build.gradle.kts` 里。

## 构建与运行

仓库使用 Gradle Wrapper。Windows 用 `gradlew.bat`，POSIX shell 用 `./gradlew`。

```bash
./gradlew assembleDebug              # 构建 debug APK
./gradlew installDebug               # 构建并安装到已连接设备
./gradlew assembleRelease            # 构建 release APK（同一把签名，见下）
./gradlew test                       # JVM 单元测试（app/src/test）
./gradlew testDebugUnitTest --tests "com.blitz.downloader.api.AwemeMapperTest"
./gradlew lint                       # Android Lint
./gradlew clean
```

JVM 测试使用 `testDebugUnitTest`。失联媒体恢复的设备测试使用独立包和固定模拟器，脚本会核对序列号、签名和 instrumentation 目标。AGP 的 connected 测试会在收尾时卸载被测应用，禁止在存有个人数据的主包上运行。换电脑后从[构建与验收交接](docs/media-recovery-validation.md#换电脑继续开发)开始。

`local.properties` 由本地生成（SDK 路径），不提交。`release` 构建类型当前 `isMinifyEnabled = false`；ProGuard 规则在 `app/proguard-rules.pro`。**debug 与 release 共用仓库根目录的 `keystore`**（`app/build.gradle.kts` 里两个 signingConfig 指向同一把 key），所以两种包可以互相覆盖安装、不会因签名变化丢数据库——但换签名/重装仍会让备份文件在 MediaStore 被孤儿化（见下方"持久化"）。

## 整体架构

```
activity (MainActivity, DouyinWebBrowserActivity, ManageActivity, TagManageActivity,
          SettingsActivity, VideoPlayerActivity, ImageViewerActivity, BatchTagReviewActivity)
fragment (DownloadFragment → ListDownloadFragment / SingleDownloadFragment（列表下载在前）,
          ManageFragment → ManageVideoFragment / ManageImageFragment, SettingsFragment)
adapter  (VideoGridAdapter, ManageGridAdapter, TagManageAdapter, TagFilterAdapter, AuthorFilterAdapter)
dialog   (PhotoSelectionBottomSheet)
   │  ▲  视图层：只渲染 uiState、转发用户操作、弹对话框与跳转
   ▼  │
viewmodel (ListDownloadViewModel, ManageViewModel — Activity 级,
           ManageTabViewModel → ManageVideoViewModel / ManageImageViewModel,
           SettingsViewModel, TagManageViewModel, BatchTagReviewViewModel,
           ShellNavViewModel — Activity 级跨 tab 导航中转)
   │       业务层：网络请求、数据库读写、分页与筛选、状态持有
   ▼
download (BatchDownloadCoordinator, DouyinVideoHttp, MediaExportManager,
          DownloadService — 前台下载服务, DownloadJob/DownloadRecordMeta,
          DownloadEvents — 进程内下载完成事件总线)
service  (AiBatchAnalysisService — 前台批量 AI 分析服务, AiBatchAnalysisEvents)
   │
   ├─▶ net (LanFileServer — 「发送到电脑」局域网导出)
   ▼
api (DouyinApiClient, DouyinApiService, DouyinApiModels, DouyinParser, DouyinListApi,
     AwemeMapper, DouyinUrlParser, AwemeWebUrls)
   │            ▲
   │            │
   ▼            │
api/signing (DouyinWebSigner, XBogusSigner, ABogusSigner, Sm3)
   │
   ▼
util (DouyinCookieStore, DouyinCookieSync, DouyinTokenBootstrap, DouyinVerifyFpGenerator,
      UrlUtils, NumberFormatUtils, MediaPermissions, DiggBadgeStyle, MediaOrientationProbe,
      VideoFrameExtractor, FaceFrameSelector — ai-tag-suggestions 关键帧优选)

llm (LlmProvider — 可插拔接口, llm/providers/GeminiProvider — 唯一实现,
     TagSuggestionRequestBuilder — ai-tag-suggestions 的 LLM 调用层)

data + data/db (Room: AppDatabase, DownloadedVideoEntity/Dao, TagEntity/Dao, VideoTagEntity/Dao,
                VideoAiAnalysisEntity/Dao, VideoVisualFeatureEntity/Dao, VideoTagFeedbackEntity/Dao,
                TagPreferenceEntity/Dao, PreferenceProfileEntity/Dao, DownloadBatchEntity/Dao,
                AiTagSuggestionPendingEntity/Dao
                + DownloadedVideoRepository, VideoTagRepository, AiTagSuggestionRepository,
                DatabaseBackupManager)

model (VideoItemUiModel, ManageGridItem, MediaOrientation, BatchReviewLogic)
model/filter (ManageFilterState, ManageRelationFilter, ManageSortOrder,
              ManageTagCountFilter, ManageTagEditCountFilter)

config (AppConfig — 编译期常量, AppSettings — 运行时用户偏好,
        BatchListDownloadScope, DefaultTags)
```

`BlitzApp`（Application）持有 `AppDatabase` 与三个 Repository 的单例。需要时统一通过 `BlitzApp.instance.downloadedVideoRepository` / `videoTagRepository` / `aiTagSuggestionRepository` 获取，**不要**自行 new——`aiTagSuggestionRepository` 尤其不能自行 new，`GeminiProvider` 的 OkHttp 客户端只应构造一次。

### 包结构约定 — 新增类放哪

包按**职责**划分，不按功能模块。新增类时对照下表，**不要**再往某个"万能包"里堆：

| 包 | 放什么 | 不放什么 |
|----|--------|----------|
| `activity/` | Activity | 取数逻辑 |
| `fragment/` | Fragment | Adapter、对话框构造器 |
| `adapter/` | RecyclerView Adapter / ViewHolder | 数据模型 |
| `dialog/` | 对话框与 BottomSheet（新的一律 Compose，见「Compose 接入」） | 页面级 Fragment |
| `ui/theme/` | Compose 主题（`BlitzTheme`、配色） | 具体页面 / 弹窗的 Composable |
| `ui/` | 跨页面复用的 Composable 组件（如 `LivePhotoPlayer`，浏览页与下载页预览共用） | 单处使用的私有 Composable（留在其宿主文件） |
| `viewmodel/` | ViewModel 及其 UiState / Event / Command 类型 | Android View 引用、`R.string` 拼接 |
| `model/` | 跨层数据模型与通用纯业务逻辑 | 只有一个 Adapter 用的私有类型 |
| `model/filter/` | 筛选与排序的枚举、筛选状态 | 筛选的执行逻辑（在 ViewModel 里） |
| `service/` | 前台服务（如 `AiBatchAnalysisService`）与进程内服务事件总线 | UI 渲染与 Activity 交互 |
| `util/` | 无状态工具与样式常量 | 有生命周期的对象 |
| `llm/` | LLM 调用层：Provider 接口、各厂商实现（`llm/providers/`）、请求/响应模型、prompt 组装（`ai-tag-suggestions`） | 抖音相关的一切（那是 `api/` 的地盘）、Room 实体 |
| `api/` `download/` `data/` `net/` `config/` | 见上方架构图 | UI 相关的一切 |

几条硬约定：

- **ViewModel 只承载网络与数据库操作**（以及它们的直接前后处理：分页状态、筛选组合、入库元数据组装）。纯视图状态（控件显隐、对话框、滚动位置）留在 Activity / Fragment。
- **ViewModel 不碰 `R.string`**：状态用结构化类型表达（`ListStatus`、`ManageEmptyReason`、`ManageStats`），字符串拼接一律在视图层。这样以后加多语言不用动 ViewModel。
- **ViewModel 不持 Activity / Fragment / View 引用**，一律 `AndroidViewModel` + `getApplication()`。
- 列表数据走 `StateFlow` + `repeatOnLifecycle(STARTED)`；导航 / Toast / 对话框请求这类一次性动作走 `SharedFlow(replay = 0)`，与既有的 `DownloadEvents` 保持同一套事件模型。**不要**给一次性事件加 replay。
- Adapter **不持有状态权威**：列表数据与多选状态都由 ViewModel 决定，经 `submitItems` / `submitSelection` 写入，交互一律以回调上报。

### Compose 接入

开发或调整界面时遵循 [Material Design 3 项目 UI 设计规范](docs/ui-design.md)，按组件类型查阅圆角、背景、遮罩和间距。

新增 UI（页面 / 对话框 / BottomSheet）一律 **Compose + Material 3**；存量 XML 页面不动，除非顺手重写。
基建：`kotlin-compose` 编译器插件 + `compose-bom`（版本在 `libs.versions.toml`）+ `buildFeatures.compose = true`。

- **主题只有 `ui/theme/BlitzTheme`**，色值照抄 `res/values/colors.xml` 的品牌色（primary = #667EEA）。
  它**固定浅色、且刻意不开动态取色**：XML 主题虽挂 `DayNight` 但没有 `values-night`，颜色全是写死的浅色，
  Compose 侧若跟随系统深色或跟随壁纸，会出现「深色弹窗盖在浅色页面上」。等 XML 补齐深色资源再加分支。
- **Compose 弹窗一律继承 `dialog/ComposeDialogFragment`**，只实现 `@Composable DialogContent()`，
  **不要**再各写一份窗口设置。系统 Dialog 只出「窗口 + 遮罩」，容器（28dp 圆角 / `surfaceContainerHigh` /
  最大 560dp 宽）由 Compose 侧 `Surface` 画。基类里那套「清背景」不是玄学，少一步就在圆角外露出一圈浅色直角：
  `Theme.BlitzDownloader.ComposeDialog`（清 `windowBackground` / `background`、开 `windowIsTranslucent`）
  → 窗口 `setBackgroundDrawable(透明)` + **显式 `setDimAmount`**（translucent 窗口不自带遮罩）
  → 从内容视图**沿父链一路清到 DecorView**。根因是 app 主题那句 `android:background = @color/color_surface`
  会被每个从 XML 膨胀出来的 View 继承（`themes.xml` 里为 TextInputLayout 踩过同一个坑），
  而 PhoneWindow 装的 `screen_simple.xml` 有 `DecorView → LinearLayout → ContentFrameLayout` 三层，
  `window.setBackgroundDrawable` 只管最外层、只清直接父级只盖住最内层，**中间那层就是那圈白框**。
- **不要**在 DialogFragment 内部再调 Compose 的 `AlertDialog`/`Dialog` Composable——那会再开一个窗口，遮罩叠两层。
  用 DialogFragment 而不是裸 Composable 是为了拿到参数 Bundle 与 `rememberSaveable`，**转屏不丢弹窗**。
- **结果回传走 `FragmentResult`，不走构造回调**：回调会把弹窗钉死在某一个宿主的 ViewModel 上；
  用结果契约则弹窗谁都能弹。待处理的 id 由弹窗原样回传，宿主不必自己缓存（缓存也扛不住进程重建）。
- 公共 Composable：`DialogContainer` / `DialogHeadline` / `DialogActions`（`ComposeDialogFragment.kt`）、
  标签多选栅格 `TagCheckGrid` + `rememberCheckedTags`（`TagCheckGrid.kt`）。栅格固定**两列**——标签有十几个，
  单列会把弹窗拉得很长；超出 320dp 才滚，长标签单行截断。

已改造（宿主都是 `ManageVideoFragment`，事件仍由 `ManageTabViewModel` 发）：

| 弹窗 | 语义 | 「确定」空选 |
|------|------|--------------|
| `TagEditDialogFragment` | 单条记录，**整体覆盖**（预勾当前标签） | **可点**——清空是有效操作 |
| `BatchTagDialogFragment` | 多选记录，**追加** | **禁用**——空集合等于什么都没做 |

两者「确定」的可用性相反，是语义决定的，别顺手统一。与旧 `AlertDialog` 版的其余有意差异：
批量弹窗没勾标签时不再 toast 提醒（`manage_set_tags_none_checked` 因此闲置未删）；
「仅次数 +1」的二次确认改为同一窗口内换页、取消可退回勾选页；勾选状态转屏不丢。

**下载页选图/预览弹窗**已从 View 版 `PhotoSelectionBottomSheet`（连同 `dialog_photo_selection.xml`、
`item_photo_selection_page.xml` 一并删除）重写为 `PhotoSelectionDialogFragment`（Compose，继承
`ComposeDialogFragment`）。宿主是 `ListDownloadFragment`，结果走 `FragmentResult`（`REQUEST_KEY`）而非
旧的构造回调——`RESULT_ALL=true` 由宿主解释为「全选(null)」，否则读 `RESULT_INDICES`（空数组=没选）；
`editable=false` 纯预览不回结果。归一化语义与旧版一致（全选=null、空集=没选）。**动图在此弹窗内播放**：
每张图若 `imageVideoUrls` 该项非空即为实况图，用公共 `LivePhotoPlayer` 播——注意这里的 mp4 是**网络 URL**
（内容还没下载，走网络流，首帧有缓冲、耗流量），与浏览页放本地文件是同一个 Composed 播放器、不同数据源。
从 BottomSheet 改成 `ComposeDialogFragment` 的居中大卡片是刻意的（走统一 Compose 弹窗范式）。

**页面级 Compose（首例：`ImageViewerActivity`）**

图片浏览页已从「ViewPager2 + 两个 XML 布局」整体改写为 Compose（`activity_image_viewer.xml`、
`item_image_viewer_page.xml` 已删除），行为与改造前**严格等价**：左右翻页、`ContentScale.Fit`、
顶栏悬浮在图片上、多图时底部页码。`findImageSet` 一字未动——`MediaExportManager` 与
`BatchDownloadCoordinator` 的 KDoc 都指向它，签名一改要连带改三处。

- 入口是 `AppCompatActivity` + `setContent`，依赖 `androidx.activity:activity-compose`
  （弹窗那条路走 `ComposeView`，不需要它）；图片加载走 `io.coil-kt:coil-compose`，
  **版本必须与已有的 `io.coil-kt:coil` 一致**，两个 artifact 分开声明。
- **实况图（Live Photo / 动图）在本浏览页播放**：抖音「动图」不是 animated webp，而是 **Live Photo**——
  一张静态 webp 封面 + 一段短 mp4（判据是**逐张看 `image.video` 是否非空**，`live_photo_type=1`；不是
  `aweme_type`，普通图集也是 68）。下载侧已把封面存 `base_NN.webp`、动图另存同基名 `base_NN.mp4`
  （见「下载管道」）。本页 `findImageSet` 扫封面 + 探同名 `.mp4` 兄弟，产出 `LivePhotoPage(cover, video?)`：
  有 mp4 的页走 `LivePhotoPlayer`（原生 `MediaPlayer` + `TextureView`，循环、静音、`ContentScale.Fit`
  居中缩放，**仅当前页播放**、滑走 `seekTo(0)` 暂停、`onDispose` 释放），否则走 `AsyncImage`。
  起播条件收敛在单个 `LaunchedEffect`（当前页 + 已 `onPrepared` + `surfaceReady`；`onPrepared` 只置标志
  不直接 start），且 **`start()`/`pause()`/`seekTo()` 必须用 `isPlaying` 守卫**——这条是「多页只第一页能播、
  连滑回第一页也黑」的**真正根因**（真机 logcat 定位）：`HorizontalPager` 会预加载相邻页，被预加载的**非当前页**
  `onPrepared` 后处于 **Prepared 态**，此时若因 `isActive=false` 对它调 `pause()`，MediaPlayer 报
  `error(-38)`（pause 只在 Started/Paused 合法）直接进 **Error 态**、之后 `start()` 全废（`start called in
  state 0`），翻到该页再也起不来。所以：非当前页的 Prepared 态**保持不动**，`if (isActive && surfaceReady)
  { if (!isPlaying) start() } else if (isPlaying) { pause(); seekTo(0) }`——绝不 pause 一个还没 Started 的播放器。
  `surfaceReady` 纳入条件是次要的稳妥项（后面的页 surface 晚于 prepare 就绪），不是主因。
  **不引 ExoPlayer**（复用 `VideoPlayerActivity` 的 MediaPlayer 模式）；`TextureView` 而非 `SurfaceView`
  是因为 pager 横滑时 SurfaceView 有独立窗口层会闪黑。Fit 靠 `applyFitTransform` 反算 matrix
  （TextureView 默认拉伸填满，以视图中心为轴还原视频比例）。**曾误判为 animated webp 加过 `coil-gif`，
  已回收**——文件本身是静态 webp，加解码器无用。
- **本页刻意不进 `BlitzTheme` 的配色**：黑底页面上套浅色 primary，白字会看不清。
  外层仍包 `BlitzTheme` 保证字体与形状统一，顶栏 / 页码角标的颜色在文件内写死
  （`ViewerBarColor` 对齐 `colors.xml` 的 `color_primary_dark`）。这是深色页面的个例，
  **不要**据此推广成「Compose 页面都自己写色值」。
- **不用 material-icons 依赖**：返回箭头复用存量矢量图 `R.drawable.ic_back_arrow`，
  `Icon` 会自行着色。项目至今没有引入 `material-icons-*`，新增图标优先走 drawable。
- **`painterResource` 只吃 VectorDrawable 与位图**，喂 `<layer-list>` / `<shape>` 会在首帧
  抛 `IllegalArgumentException: Only VectorDrawables and rasterized asset types are supported`
  （编译期无感，运行才崩）。`ic_video_placeholder` 正是 layer-list，所以占位 / 失败图走
  `ImageRequest.Builder.placeholder(resId) / .error(resId)`——Coil 用平台 inflater，什么 drawable 都能吃。
  复用存量 drawable 到 Compose 之前，先确认它的根标签。
- **没有 ViewModel**：本页既不发请求也不读写数据库，图集列表在 `onCreate` 里算好当参数传入，
  页内唯一状态是 `pagerState.currentPage`。按包结构约定，这类纯视图状态留在视图层。
- 已知行为（改造前就有，本次未修）：未声明 `configChanges`，转屏重建后回到第 1 页。

### 本次架构改造**没有**做的事

避免误读成"已经是完整 MVVM"：

- **没有依赖注入**：ViewModel 直接 `BlitzApp.instance.xxxRepository`，没有接口、没有容器、没有 Hilt。
- **没有为 ViewModel 写测试**，也没有加测试依赖。`app/src/test` 仍是原来那 5 个纯 JVM 测试。
- **`libs.versions.toml` 里 `junit = "4.14-SNAPSHOT"` 是快照版，当前已解析不到**——`assembleDebug` 正常，但 `./gradlew test` / `compileDebugUnitTestKotlin` 会失败在依赖解析。要跑测试先把它钉到 `4.13.2`。
- **`api/` `download/` `data/` `net/` 的内部逻辑一行未改**，只被动更新了 import 与 KDoc 路径。`DownloadService` 里仍自建 `VideoTagRepository(applicationContext)`（用的是 application context，无泄漏）。
- **未抽 ViewModel 的页面**：`SingleDownloadFragment`（无 IO）、`ImageViewerActivity`、`DouyinWebBrowserActivity`（Cookie 同步紧贴 WebView 回调）、`VideoPlayerActivity`（只有一处写库）、`MainActivity`。
- **`AppSettings` 仍由 `SettingsActivity` 直接读写**（SharedPreferences 不属于"网络与数据库操作"），且必须保持每次 getter 直读、不加缓存。

### F2 对齐 — 必读

`API_IMPLEMENTATION.md`、`IMPLEMENTATION_SUMMARY.md`、`INTEGRATION_GUIDE.md` 是这个 F2 移植项目的架构说明。下表的对应关系是刻意维护、且具有约束力的：

| F2 (Python)                | 本仓库 (Kotlin)                            |
|----------------------------|--------------------------------------------|
| `aiohttp` 客户端           | `DouyinApiClient`（OkHttp + Retrofit）     |
| `f2/apps/douyin/api.py`    | `DouyinApiService`（Retrofit 接口）        |
| `f2/apps/douyin/model.py`  | `DouyinApiModels`（Gson 数据类）           |
| `f2/apps/douyin/handler.py`| `DouyinParser`、`DouyinListApi`            |
| `algorithm/`（X-Bogus 等） | `api/signing/`（`XBogusSigner`、`ABogusSigner`、`Sm3`、`DouyinWebSigner`） |
| `f2/dl/base_downloader.py` | `BatchDownloadCoordinator`（`retry_attempts = 3`）|

新增或修复接口时，**先看 F2 对应文件**：`retry_attempts`、默认 `count`、分页大小、超时、参数集合等常量是有意保持一致的。

### 签名与 UA — 必须匹配

`DouyinApiClient.HeaderInterceptor` 按接口选择 `User-Agent`：

- `/aweme/v1/web/aweme/favorite` → `webUserAgentFavorite`（Edge 130，对应 F2 `BaseRequestModel` 默认值；该接口要求 `browser_name=Edge` 且仅含 `a_bogus`）。
- 其他 → `webUserAgent`（Chrome 119）。

签名（`X-Bogus` / `a_bogus`）与计算它所用的 UA **绑定**。**改一处 UA 必须同时改签名侧的 UA**——UA 不一致最常见的现象是 HTTP 200 但响应体为空，是这套代码里最隐蔽的失败模式。

### ArgusSecurityPlugin — `uifid` 请求头（2026-08 抖音新增网关校验）

抖音在边缘网关（响应头 `Server: TLB`）挂了 `ArgusSecurityPlugin`，对 Web 端列表接口
（`aweme/favorite/`「喜欢」、`aweme/listcollection/`「收藏」、`collects/list/`「收藏夹」、以及现已扩展的 `aweme/post/`「作品列表」与 `mix/aweme/`「合集」等）在业务逻辑
**之前**做前置校验。缺失时直接 403，正文是明文而非 JSON（拿不到 `status_code`）：

- 缺 `uifid` → `Blocked by ArgusSecurityPlugin Uifid Not Found`
- 缺签名 → `Blocked by ArgusSecurityPlugin Signature Not Found`

**这道插件有两道校验，都在 `HeaderInterceptor` 里应对：**

1. **`uifid` 请求头**（缺 → `Uifid Not Found`）。**注意是 HTTP 请求头，不是 Cookie、也不是 query `webid`。**
   值复用从 Cookie 解析出的 `DouyinApiClient.webId`（即 UIFID），对所有抖音 API 请求统一附加。
2. **`x-tt-argus` 请求头**（缺 → `Signature Not Found`）。真机证实：query 里的真实 `a_bogus`**过不了**这道
   ——网关验的是独立的签名头，不是 `a_bogus`。**实测该版本只校验此头是否存在、不校验值**（任意/空值即放行），
   是「疑似 App 流量放宽 web 校验」的旁路，故填占位 `"1"` 即可。已对所有 `/aweme/v1/web/` 请求统一附加。

排查方法（可复用）：裸 `curl` 逐层剥错误链——`Uifid Not Found` →（补 uifid 头）→ `Signature Not Found`
→（补 x-tt-argus 头）→ 200。**明文 403 正文里的 `ArgusSecurityPlugin ... Not Found` 直接就是根因**，
别往签名 / Cookie / msToken 深挖。`LoggingInterceptor` 会打印 403 明文正文（`Log.w`），网关再变时第一时间可见。

**`x-tt-argus` 是权宜之计**：网关一旦升级到真正校验签名值即失效（表现为补了头仍 `Signature Not Found`）。
届时不要去逆向抖音 web 风控 SDK（mssdk/Argus，猫鼠游戏、成本高），走 **WebView 内注入 JS 发真实 `fetch`**
——请求由 douyin.com 页面上下文发出，页面自带最新签名 SDK 自动补齐 Argus 头，我们只回传 JSON。这与「WebView
仅作登录 / Cookie 引导」的现有定位有偏差（等于让 WebView 也承担取数），是那种情况下的兜底方案。

### Cookie 管道

登录与 Cookie 获取都发生在 WebView 里（`DouyinWebBrowserActivity` 与 `ListDownloadFragment`）。流向：

```
WebView（登录 / 加载 www.douyin.com）→ CookieManager → DouyinCookieStore / DouyinCookieSync
                                                    → DouyinApiClient.globalCookie（以及 msToken / ttwid / webId / verifyFp）
```

`BatchListDownloadScope` 定义了批量列表下载的范围契约：

- `PRIMARY_TARGET_IS_LOGGED_IN_LISTS = true`：**主场景**是需登录的列表（喜欢 / 收藏 / 收藏夹）。
- `SUPPORTS_PUBLIC_GUEST_LIST_BATCH = true`：访客可访问的公开列表（公开主页、公开合集）作为并行支持的路径保留，**不要**删除处理这条路径的代码。
- 遇到 403 / 419 / 空包时，正确做法是回到 WebView 重新登录或刷新页面后重新同步 Cookie，**不要**通过硬编码 token 绕过。
- 这类失效已在接口层统一识别：`DouyinListApi` 对 HTTP 401/403/419 与「200 空包」抛 `DouyinAuthException`；`ListDownloadViewModel.handleListLoadError` 据此发事件让 Fragment 弹「重新登录 / 同步 Cookie」引导，并支持登录返回后自动重试。新增列表接口时沿用 `dynamicGetBody` 的失效判定，不要退化成普通 Toast。
- `awaitingLoginRetry` 与待重试动作**必须留在 ViewModel**：跳 WebView 登录期间 Fragment 可能被系统回收，放在 Fragment 里会连同标志一起丢失，自动重试就静默失效了（这正是它原先的 bug）。

`AppConfig.MY_SEC_USER_ID` 是当前 App 所有者抖音账号的 `sec_user_id`，用于把"我的账户"列表（喜欢/收藏）下载下来的记录与"他人主页帖子"的记录区分开（写入 `sourceOwnerSecUserId`）。换账号时同步更新这个常量。

### 下载管道

`BatchDownloadCoordinator` 处理被勾选的 `VideoItemUiModel` 列表，受限并发（`DEFAULT_MAX_CONCURRENT = 3`），单项重试（`DEFAULT_MAX_RETRIES = 3`，与 F2 一致）。文件落到公共 `Download/` 下：

下载文件基础名为 `作者_去话题描述_作品ID`，无描述时使用 `作者_作品ID`。截断只作用于作者和描述，保留作品 ID 后缀，避免同作者同文案、相同标题截断结果的不同作品共用路径。非数字作品 ID 使用稳定的 SHA-256 后缀。视频、封面和图集均采用此规则。MediaStore 写入完成后按插入的 URI 查询实际 RELATIVE_PATH 和 DISPLAY_NAME，再把实际路径存入数据库，兼容系统自动改名。旧记录维持已有路径，本次修复不根据文件名猜测历史文件与作品的对应关系。

- `Download/bDouyin/videos/` — 视频 mp4
- `Download/bDouyin/images/` — 图集图片（含**实况图**：静态封面 `base_NN.webp` + 同基名同序号的动图本体 `base_NN.mp4`）
- `Download/bDouyin/covers/` — 视频封面缩略图（图集复用第一张图作为封面，不重复写）

**实况图（Live Photo / 动图）**：抖音「动图」= 静态 webp 封面 + 一段 mp4，逐张由 `image.video` 非空判定
（`AwemeMapper.preferredImagePairs` 产出与静态封面**等长一一对应**的 `imageVideoUrls`，`VideoItemUiModel`
携带）。下载时每张图先下静态封面（现状不变），若该张有 mp4 就**额外**下同基名 `base_NN.mp4`
（`BatchDownloadCoordinator`，best-effort：mp4 失败只告警不判整体失败，退化为静图）。入库 `filePath` 仍指
第一张封面 webp，九宫格缩略图/封面逻辑**零改动**——mp4 是附属文件，靠浏览页/导出的同目录兄弟扫描发现，不入库。
历史记录只有 webp、无 mp4，需重新下载才有动图。播放见「页面级 Compose」的 `LivePhotoPlayer`。

**视频下载画质（`VideoQualityPreference`）**：设置页「视频下载 → 下载画质」可选最高画质（默认）/1080P/720P/540P，
存于 `AppSettings.getVideoQualityPreference` / `setVideoQualityPreference`。数据来源是 `Video.bitRate[]`
（`DouyinBitRateEntry`，`gear_name` 形如 `normal_1080_0` 携带分辨率数字），选档逻辑在
`AwemeMapper.pickBestBitRateUrl`：目标为空走旧逻辑（1080 优先、否则整体最高、同分辨率比码率）；
非空则挑**不超过目标分辨率的最高档**（同分辨率比码率），该视频所有档位都比目标还高时退而取现有最低档
（画质封顶而非画质下限）。`preferredResolution` 从 `ListDownloadViewModel.fetchListPageOnce` 读取设置后
逐层传入 `AwemeMapper.toGridItems`/`toGridItemOrNull`/`preferredPlayDownloadUrl`/`bestVideoUrl`
/`preferredImagePairs`（对象方法保持无 Context、纯函数、可单测），下载链路 (`BatchDownloadCoordinator`)
本身零改动——它只认 `VideoItemUiModel.downloadUrl`，画质在取数映射阶段已经选定。

**只对能下发多档 `bit_rate` 的接口生效**：真机抓包对照过，「喜欢」「收藏夹」（`like.json`/`collections.json`）
会带 1080/720/540 完整梯队；「主页作品」（`post.json`）样本里往往每条只有一档，此时设置形同虚设
（没有更低档可选，仍返回仅有的那一档）。**这是接口数据本身的限制，不是实现的缺陷**，不要指望靠客户端逻辑
从单档数据里"生出"更多分辨率。

**已知限制**：偏好只影响*之后*新加载/续拉的列表页——已经映射进内存的 `VideoItemUiModel.downloadUrl`
在取数时就已选定，改完设置需要重新进入或刷新列表页才生效，不会去改写已加载条目。
`SingleDownloadFragment`（单链接下载）与 `DouyinParser.extractDownloadUrl`（当前无调用方）
都不在这条链路里——前者走 WebView DOM 拦截播放器实际请求的那条 URL（不经 `AwemeMapper`），
本来就不受这个设置影响。

### 相册可见性（`.nomedia` + 所有文件访问权限）

实现在 `util/MediaVisibilityManager`，设置页有「相册可见性」分组。**改这块之前先读完本节**，
这里每一条都是真机实验得出的，凭直觉改会静默弄坏所有媒体。

**两件事必须同时成立**：

1. **`.nomedia` 让相册看不到。** 注意：把文件写进 `MediaStore.Downloads` 集合**不足以**避开相册
   ——MediaStore 只是把 `is_download` 置 1，`media_type` 仍按 MIME 判成 IMAGE/VIDEO，相册 App
   照样列得出来（代码 KDoc 里曾写反，已改）。真正让它隐身的是 `.nomedia`：扫描器发现目录已隐藏，
   会把这些行的 `media_type` 置成 NONE(0)。
2. **`MANAGE_EXTERNAL_STORAGE` 让本 App 仍读得到。** 本 App 读媒体一律走**直接文件路径**
   （`ManageGridAdapter` / `ImageViewerActivity` / `VideoPlayerActivity` / `LanFileServer`）。
   这条路在 Android 11+ 由 MediaProvider 的 FUSE 把关：没有该权限时靠 `READ_MEDIA_IMAGES` /
   `READ_MEDIA_VIDEO`，而**这两个权限只覆盖"仍算媒体"的文件**。`media_type` 一变 NONE 就不再覆盖，
   只剩 owner 应用能访问。

**owner 靠不住，这是本方案的根据。** `owner_package_name` 由 MediaProvider 在 insert 时按调用方
盖章、**只读**（塞进 ContentValues 会被忽略），并在包被移除时由 `onPackageOrphaned` 清空。
**固定签名只能防止将来再丢，追不回已经丢掉的 owner。** 实测机上老封面的 owner 早已是 NULL。
真机对照实验（同一目录、同一个 `.nomedia`、同一次启动）：owner 非空的封面照常显示，
owner 为 NULL 的全变 `ic_video_placeholder`——所以**不能**把可用性押在 owner 上。

**据此定下的规则**：

- **开启隐藏前必须确认 `hasAllFilesAccess()`**，`MediaVisibilityManager.setHidden` 的"开启"方向由
  调用方保证（`SettingsViewModel.setFolderHidden` 还兜了一次底）。**"关闭"方向永远放行**，那是
  用户的自救出口。
- **改完 `.nomedia` 必须重扫该目录**（`MediaScannerConnection.scanFile` 逐文件，已验证有效）。
  不扫的话 MediaStore 里已有的行不会跟着变，只有以后新下载的文件受影响。
- **OEM 自带相册（小米 / OPPO）不会立刻消失，这不是 bug，别去"修"**。它们各自维护独立索引，
  按自己的节奏与 MediaStore 同步，实测**隔天才更新**（文件越多越慢）。Google 相册按标准查询，
  重扫后立即隐藏。所以判断本功能是否生效**只看 MediaStore**：

  ```bash
  adb shell "content query --uri content://media/external/file \
    --projection media_type --where \"relative_path='Download/bDouyin/videos/'\""
  # media_type=0(NONE) 即已生效；1=IMAGE / 3=VIDEO 表示仍可见
  ```

  曾经因为"切了开关相册还看得到"一路排查到怀疑 OEM 相册不认 `media_type`，差点动手改成
  「目录加点号」或「改扩展名」——真相只是索引还没刷新。**先等一天再下结论。**
- **`covers/` 没有开关，由 `MainActivity.onResume` → `ensureCoversHidden` 按权限自动维护**：
  有权限就隐藏（封面是内部产物，出现在相册纯属噪音），**没权限就主动取消隐藏**。这与
  videos / images **刻意不同**——那两个有设置项，用户撤权后能自己关；封面没有任何 UI，
  不自愈就是死局。放 `onResume` 而非 `onCreate`，是因为用户在系统页授权后 Activity 通常不重建。
- **图片开关同时控制 images/ 和 ai-diagnostics/**。对诊断目录在根放置标记，递归重扫已有图片，跳过 JSON 和符号链接。已有 images 隐藏标记且有权限时，回到主界面自动补齐诊断目录的标记。显示操作移除两处标记，视频和封面保持独立。
- **videos / images / ai-diagnostics 缺权限时只告警不擅自改**（`MainActivity.warnIfHiddenWithoutAccess`，
  `onCreate` 里一次）：那是用户显式开的，替他关太越权；但不提示，撤权后就只剩"媒体全变占位图"
  而毫无线索。
- **状态权威是磁盘**（`.nomedia` 在不在），不存 SharedPreferences。设置页每次 `onResume`
  重新探测——用户可能刚授权回来，也可能在 App 外用文件管理器动过。
- 授权跳转带包名直达 `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`，失败退回全局列表页。
  待办目录存 `savedInstanceState`（跳系统页期间 Fragment 可能被回收），回来在 `onResume` 补做。
- **API < 30 该功能直接不可用**（`hasAllFilesAccess()` 恒 false）：那里没有这个权限，
  本 App 也没有 `requestLegacyExternalStorage`。宁可不隐藏，也不能把媒体锁死。
- API 24–28 的 `downloadCoverViaFileApi` 仍会建 `.nomedia`，那里**安全**：没有分区存储，
  读文件靠 `READ_EXTERNAL_STORAGE`、不看 `media_type`，隐藏目录不会反噬自己。
- `ListDownloadFragment` 里原本冷启动建 `.nomedia` 那句已删除。它一直传相对路径
  `File(COVER_SUBDIR)`（解析成 `/bDouyin/covers`）**从未成功过**，"一直没生效"反而遮住了这个坑。
  **别再加回来**，封面隐藏现在归 `ensureCoversHidden` 管。
- `backup/` 有自己的 `.nomedia`（`DatabaseBackupManager` 管），`export/` **不隐藏**——ZIP 要靠 MTP 拷。

文件命名约定为 `<userName>+<desc>`（截断/转义后）。下载成功后必须调用 `DownloadedVideoRepository.recordSuccessfulDownload(...)` 写入数据库，否则管理页角标无法识别为"已下载"。

下载完成后的界面回刷走 `DownloadEvents`（进程内 `SharedFlow`，`replay = 0`）：服务写库成功后广播 aweme id 集合，`ListDownloadViewModel` 在 `init` 里收集并就地把对应项标为已下载、取消勾选；页面销毁期间错过的事件由 `onResume` → `ListDownloadViewModel.onScreenResumed()` 的整表回查兜底。**不要**给它加 replay 缓存来"修"漏事件，两条路径是有意分工的；也**不要**因为"ViewModel 活得比 Fragment 久、不会漏事件了"就删掉回查那条——进程被杀的场景事件不会补发。

**批量下载在前台服务里执行**（`DownloadService`，`foregroundServiceType=dataSync`），而非页面协程——离开页面 / 应用退到后台都不中断，进度走通知栏。链路：`ListDownloadViewModel` 预先算好每项的 `DownloadRecordMeta`（入库所需字段快照）→ 组成 `DownloadJob` → `DownloadService.start(...)`（大列表经**同进程内存队列**交接，不走 Intent 序列化）→ 服务内调 `BatchDownloadCoordinator.downloadSelected(..., onItemDone=...)` 下载并更新通知 → **成功项在服务内自行 `recordSuccessfulDownload` + 收藏夹标签关联**。不做跨进程重启的断点续传。改动写库逻辑时注意它现在有两处调用点的等价性（服务内 vs. 直接调用）。

选中状态的权威是 `ListDownloadViewModel` 的 `selectedIds` / `imageSelections`；`VideoItemUiModel.isSelected` 与 `selectedImageIndices` 只在 `compose()` 里合成出来——一份给 Adapter 渲染，一份喂给 `BatchDownloadCoordinator`（它靠 `isSelected` 筛选待下载项）。这样 `download/` 无需任何改动。

### 相机目录整理

设置页「整理相机目录」仅扫描主共享存储 `DCIM` 本层及 `DCIM/Camera` 本层，不递归扫描其他子目录。两来源共用视频、图片前缀规则，预览显示来源，媒体索引刷新使用实际源路径。Android 10 的 SAF 来源授权为 `DCIM`，旧 Camera 授权需重新选择。实现位于 `CameraVideoOrganizer`、`CameraOrganizationRunner` 与两个存储适配中；使用说明见 [相机目录整理](docs/camera-organization.md)。

### 导出管道（管理页「导出选中」）

多选后有两条导出路径，共用 `MediaExportManager.resolveExportFiles(...)` 把选中记录解析成磁盘文件：

- **ZIP 导出**：`MediaExportManager.exportToZip(...)` 打包到 `Download/bDouyin/export/bDouyin_export_<时间戳>.zip`（`Deflater.NO_COMPRESSION` 只打包不二次压缩），完成后 `MediaScannerConnection.scanFile` 触发扫描,使其立刻能通过 MTP 看到。手机连电脑拷这一个文件。
- **局域网导出**：`net.LanFileServer`（零依赖手写 HTTP/1.1，仅 GET）。电脑同 WiFi 用浏览器打开 `http://<ip>:<port>/` 逐个或 `/all.zip` 打包下载。**服务生命周期由 `ManageViewModel` 持有**，`onCleared()` / 对话框 dismiss 时 `stop()`——放在 ViewModel 里是为了让转屏不掐断电脑那边正在下载的文件（原先由 Activity 持有、`onDestroy` 即停）。

**局域网导出的横屏 / 竖屏分包（视频 Tab 专属）**：电脑端页面除「打包下载全部」外，另有 `/landscape.zip` 与 `/portrait.zip` 两个方向包，文件列表也按方向分组。三条打包路由共用 `LanFileServer.serveZip(...)` 的同一份流式实现，`exportCount` 语义不变（整包完整写出 → 包内每条记录 +1）。

- **方向判定的唯一来源是本地文件**：`util/MediaOrientationProbe` 读 `MediaMetadataRetriever` 的宽高并按 `VIDEO_ROTATION` 修正（90/270 交换宽高），图片走 `BitmapFactory` 只读边界 + EXIF 修正。**不要**改成用抖音接口的 `video.width/height`——接口值不保证含旋转修正，历史记录也没有这个字段，混用会让同一张表出现两种口径。
- 结果缓存在 `downloaded_videos.mediaWidth/mediaHeight`（v14），**两个写入时机**：下载落盘后由 `DownloadService` 随写库一并写入；局域网导出前由 `ManageViewModel.backfillMediaSizes` 对 `mediaWidth == 0` 的记录懒探测回填。两条路径调同一个 probe，口径必然一致。
- 懒回填**只在视频 Tab 执行**（图片 Tab 不分包，探测纯属浪费用户时间），且回填后**必须同步更新内存里的 entities**——`resolveExportFiles` 读的是内存对象，只写库会让本次导出全部落进竖屏包。
- 方向由 `MediaOrientation.of(w, h)` 现算，`w > h` 才算横屏：方形、0（未探测/探测失败）、负数一律归竖屏。探测失败**不写哨兵值**，保持 0。
- `MediaExportManager.resolveExportFiles` **不做探测 IO**，只读 entity 字段；回填是调用方的职责。
- 图片 Tab 传 `splitByOrientation = false`，两条方向路由 404、页面不分组，行为与本功能上线前完全一致。**不要**顺手给图集也分包——图集是一条记录多个文件，拆开会把一个图集散进两个包。
- 首页分组渲染时，`/f?i=N` 的 `N` 仍是**完整 files 列表**里的下标，不按分组重排，否则单文件下载链接会指错文件。

关键约束：**图集的 `filePath` 只存了第一张图（`base_01.jpg`）**，导出时必须扫描同目录 `base_\d+.<ext>` 的全部兄弟文件——扫描规则与 `ImageViewerActivity.findImageSet` 一致，改一处需同步。**实况图**：兄弟扫描现在把封面图片扩展（webp/jpg/jpeg/png）**和 mp4 都纳入**，导出会把静态封面与动图 mp4 一起打包；浏览页那边同规则扫描，只是聚合成 `LivePhotoPage(cover, video?)`（判断每张封面是否有 mp4 兄弟），两者扫描口径相同、聚合形态不同。

**局域网导出的静态图 / 动图分包（图片 Tab 专属）**：与视频 Tab 的横竖屏分包是同一套模式的另一根轴，电脑端页面除「打包下载全部」外，另有 `/static.zip` 与 `/live.zip` 两个类型包。判定不依赖数据库字段，直接按 `MediaExportManager.ExportFile.file` 的扩展名现算——`mp4` 即「动图」，其余（webp/jpg/jpeg/png）都算「静态图」，**实况图的静态封面算在静态图里，不算动图**。四条分包路由（横屏/竖屏/静态图/动图）共用 `LanFileServer.serveGatedZip(...)` 的同一份「未启用或子集为空即 404」判定与 `serveZip(...)` 流式打包实现。`splitByOrientation`（视频 Tab）与 `splitByMediaKind`（图片 Tab）按 Tab 互斥使用，但实现上互不依赖，理论上可以同时打开。视频 Tab 传 `splitByMediaKind = false`，两条类型路由 404、页面不按类型分组，行为不受影响。手机端 `LanExportState` 对话框的提示行（`tvLanSplit`）横竖屏与静态/动图二选一展示，互斥判定同样按 `state.splitByOrientation` / `state.splitByMediaKind` 二选一。

导出计数（`exportCount`，v11）：**只有局域网导出会累加**——`LanFileServer` 把某条记录字节完整写出 socket 后回调 `TransferEvent`，由 `DownloadedVideoRepository.incrementExportCount(...)` 做 `SET exportCount = exportCount + 1` 的原子累加（**不要**改成"读实体→改→整行 update"，并发写会互相覆盖）。ZIP 导出、`HEAD` 探测、中途断连都不累加。它只表示"手机已完整发出"，不代表电脑落盘，只作提示与二次确认依据。语义细节见 `.cursor/rules/db-schema.md` 的 exportCount 小节。

### 跨 tab 导航（`ShellNavViewModel`）

底部导航三页之间的跳转请求走 Activity 级的 `ShellNavViewModel`，目前只有一条业务：
**管理页点卡片上的作者名 → 下载页加载 TA 的发布作品**。

中转站的形状是**一条 latch 一个消费者，谁消费谁清值**。一次业务要做几个动作，就开几条
`StateFlow`，每条恰好一个消费者：

```
ManageGridAdapter 作者行点击（videoAuthorSecUserId 非空、非多选态）
  → ManageVideoFragment / ManageImageFragment
  → ShellNavViewModel.requestAuthorPosts(
        secUserId, nickname, originTab = TAB_MANAGE, targetTab = TAB_DOWNLOAD)
      ├─ pendingTab              ─▶ MainActivity        切到 TAB_DOWNLOAD → consumePendingTab
      ├─ pendingDownloadListTab  ─▶ DownloadFragment    setCurrentItem(POS_LIST) → consumePendingDownloadListTab
      └─ authorPostsRequest      ─▶ ListDownloadFragment markAuthorPostsMode + enterAuthorPostsMode → consumeAuthorPostsRequest
```

三条 latch 互不相干，收集器谁先醒都不影响结果。`targetTab` 由调用方传入而非写死在
ViewModel 里，`ShellNavViewModel` 才不用 import `MainActivity`。

四条别踩的规则：

- **一条 latch 只能有一个消费者，绝不能多个地方观察同一条流再由其中之一清值。**
  这是本功能终审抓到的 Critical 缺陷（原实现让 `MainActivity` / `DownloadFragment` /
  `ListDownloadFragment` 三方共享 `authorPostsRequest`，只有终点清值）。`StateFlow` 是
  **合并（conflated）**语义：收集器的 slot 被唤醒后读的是 `_state.value` 的**当时值**，
  不是唤醒它的那个值。终点若先醒，它会在同一次 `setValue` 的派发里把值清成 null；另两方
  随后醒来读到 null，而它们的 `oldState` 本来也是 null，`StateFlowImpl.collect` 里
  `oldState != newState` 判定"值没变"→ **跳过 emit，连回调都不进**，两个切 tab 动作静默丢失。
  而唤醒顺序 = 内部 slots 数组下标序，`AbstractSharedFlow.allocateSlot()` 轮转分配，
  反复订阅/退订后会洗牌，**没有任何保证**；更有一条系统性倒序的路径：API 29+ 上 Activity 的
  `ON_START` 由 `ReportFragment.onActivityPostStarted` 派发，**晚于** `FragmentActivity.onStart()`
  里的 `mFragments.dispatchStart()`，所以每次 stop→start（按 Home 回来、转屏）之后 Fragment
  侧的收集器都先于 Activity 侧重新订阅。表现是"冷启动能用、按一次 Home 回来点作者名毫无反应"。
  **"幂等"不是充分条件**——它只保证重复收到没坏处，不保证收得到。
  也**不要**用"把清值推到下一帧"（`view?.post { … }`）绕过去，那是把正确性押在帧边界上。
- **请求用 `StateFlow<AuthorPostsRequest?>` + 显式 `consume()`，不要改成一次性事件。**
  `ListDownloadFragment` 是 ViewPager2 懒创建的，而 `DownloadFragment` 本身也由 `MainActivity`
  按需 `add`——点下载完成通知冷启动会落在 `TAB_MANAGE`（见 `DownloadService`），那条路径下它
  压根不存在，`SharedFlow(replay = 0)` 在无订阅者时会把 emit 直接丢弃。这与 `DownloadEvents`
  用一次性事件并不矛盾：那里有 `onResume` 整表回查兜底，这里没有兜底路径可用。
  **也不要**改成"靠把列表下载放在第一个子 tab 来保证它已被创建"——tab 顺序是产品决定。
- **外部入口不复用 `ListDownloadEvent.EnterAuthorPostsMode`**：Fragment 在同一个
  `repeatOnLifecycle` 块里 `launch` 多个收集器，若 shellNav 那个先跑并同步调进 ViewModel，
  `events` 收集器可能还没建立订阅。两个入口在 Fragment 侧汇合于 `enterAuthorPostsMode(url)`，
  共用 ViewModel 的 `markAuthorPostsMode(nickname)` 与 companion 里的 `authorPostsUrl(secUid)`。
- **返回键用 `isPageResumed` 标志位判定"本页在前台"，不能用 `!isHidden`**：`ListDownloadFragment`
  是孙辈（`MainActivity` → `DownloadFragment` → `ViewPager2` → 本页），父页被 `hide` 时它自己的
  `isHidden` 仍是 false，只看它会在管理页按返回时把事件抢走；`onResume`/`onPause` 里维护的
  `isPageResumed` 才等价于"它是可见 tab 的可见子页"。来源 tab 存在 `ShellNavViewModel` 的私有
  字段 `authorPostsOrigin` 里（与 request 分开存活：request 一被消费就清，来源要活到退出作者模式）。
  它**不是 flow**，`updateBackCallback()` 无法对它的变化自动反应——**任何改动它的调用点都必须
  自己再触发一次返回键状态刷新**。当前三处都补了；新增第四处漏一次，返回键就停在错误的启用态。

两条记录在案的已知行为，别当 bug 排查：

- **请求没有时效**：`authorPostsRequest` 会一直等到消费者上线，没有上界。点作者名后外壳已切到
  下载 tab、但 ViewPager2 还没完成首次 layout（`ListDownloadFragment` 未创建）时立刻切去「设置」，
  请求会一直挂着，直到用户以后某次回到下载 tab 才被消费，界面莫名进入某个作者的作品模式。
  **有意不加过期阈值**：窗口只有一两帧，而加过期要引入时间戳与时钟基准，收益不匹配。
- **连点同一个作者两次**：`MutableStateFlow` 的 setter 对相等值是 no-op，所以第二次点在请求已被
  消费后才有效（重新置值）；若在消费前连点，第二次是空操作——用户看到的结果一样，无副作用。

`videoAuthorSecUserId` 为空的旧记录（该列 v5 引入）作者行不显示图标、也不可点。昵称为空的记录
统一用 `awemeId` 兜底（`ManageGridAdapter` 的显示 / 无障碍文案与传给 `requestAuthorPosts` 的
`nickname` 是同一份口径）。

### 管理页的筛选栈

`ManageActivity` 只管 Toolbar / 菜单 / 抽屉 / 对话框；**筛选条件与多选状态的权威在 Activity 级的 `ManageViewModel`**（按 Tab 独立维护），取数在 `ManageTabViewModel` 的两个实现（`ManageVideoViewModel`、`ManageImageViewModel`）里。

Activity 与两个 Tab **不再直接互相引用**（旧实现靠 `findFragmentByTag("f$position") as? ManageTabFragment`，依赖 ViewPager2 的内部 tag 命名约定，不受 API 保证）。三条通路：

- **条件下行**：Activity 改 `ManageViewModel.filters` / `.selection` → Fragment 观察自己那一份 → 转发给自己的 `ManageTabViewModel`（两个 ViewModel 互不认识）。
- **动作下行**：Activity 发 `ManageCommand`（带目标 tab）→ 对应 Fragment 消费后在自己的 ViewModel 上执行。
- **数据上行**：Fragment 每次列表变化调 `ManageViewModel.setLoaded(tab, entities, hasMore)`，Activity 侧据此算「是否已全选」与「选中了哪些实体」。

七层筛选是**叠加**关系，不是互斥的单选，全部收敛在 `ManageFilterState` 里：

| 层 | `ManageFilterState` 字段 | 生效位置 |
|----|----------|----------|
| 搜索（作者昵称） | `searchQuery` | SQL |
| 作者（`sec_user_id` 优先，回退昵称） | `authorSecId` / `authorName` | SQL |
| 标签多选 | `tags` + `AppSettings.isTagFilterMatchAll` | SQL（`getVideosByTags(tags, matchAll)`） |
| 标签精细检索（基准标签 + 逐行 `包含/不包含/或`） | `tagQuery` | 只在内存（`TagQuery.evaluate`，取数前按标签查 id 集合） |
| 归属（点赞 / 收藏 / 收藏夹 / 无归属） | `relation` | 分页路径下沉 SQL，其余走 `apply()` |
| 标签数量（0..5+，**可多选取并集**） | `tagCounts`（空集 = 不筛选） | 只在内存（`postProcess`） |
| 标签修改次数（0..5 / >5） | `tagEditCount` | 只在内存（`postProcess`，读 `tagEditCount`） |

作者 / 搜索 / 标签 / 标签精细检索四者的互斥清理规则收敛在 `ManageFilterState.withAuthor` / `withSearchQuery` / `withTags` / `withTagQuery` 这四个 `with*` 方法里（`withAuthor` / `withTags` 会清 `tagQuery`；`withTagQuery` 会清 `tags` / `searchQuery` / `authorSecId` / `authorName`），**不要**在调用处手动清另外几个。

几条别踩的规则：

- 标签多选默认取**交集**（`AppSettings.isTagFilterMatchAll` 默认 true，设置页可切并集）。`AppSettings` 是运行时偏好、每次 getter 直读 SharedPreferences 不做内存缓存——**别加缓存**，否则设置页改完别的页面拿到旧值。
- 标签数量筛选是**多选取并集**（`Set<ManageTagCountFilter>`，空集 = 不筛选，判定走 `matchesAny`），与标签栏多选默认取交集不是一回事，别混。标签修改次数筛选仍是单选。
- 「标签数量筛选」「标签修改次数筛选」都没有 SQL 实现，任一激活就必须切成全量加载（`ManageFilterState.hasMemoryOnlyFilter`）：否则"一页 20 条筛剩 2 条、撑不满屏幕不触发滚动加载"看起来就像数据丢了。
- 这两层都**隶属于归属筛选之下**（共用 `scopeByRelation`）：归属为 OFF 时仍按 `EXCLUDE_UNASSIGNED` 收窄，只有用户显式选「仅看无归属」才听用户的。原因是他人主页 post 记录基本没打过标签、更没改过，不排掉「0 个标签」「改过 0 次」就全是它们。
- 非分页路径（搜索 / 标签 / 作者 / 全选）统一走 `ManageTabViewModel.postProcess(...)` = 归属 → 标签数 → 标签修改次数 → 排序。新增取数入口别绕过它，否则筛选会"漏一层"。
- 「标签精细检索」（`TagQuery`）与标签栏多选**互斥**：任一生效即清掉另一个，清理规则只写在 `ManageFilterState.withTagQuery` / `withTags` 里，调用处不手动清。求值是**从上到下左结合**（`((A ∩ B) ∪ C) − D`），行序影响结果——**不要**改成「先与非、后或」的优先级，界面上看不出优先级。
- 精细检索的取数分支必须排在 `queryPage` / `loadFullScopeEntities` 的 `when` 里 **`tags` 相关分支之前**：它激活时 `tags` 恒为空，排在 `f.tags.isEmpty() && …` 之后会被那些分支截走。但**不得**再往前压过 `searchQuery` / `hasAuthorFilter`——搜索与精细检索不像标签栏那样互斥（`withSearchQuery` 故意不清 `tagQuery`），搜索优先只是「搜索期间临时压住规则」，退出搜索（清空输入框）规则结果要自动回来；压过 search 会让搜索框输入任何文字都不生效，看起来像搜索被吞掉了。它自己就是 `oneShot` 全量路径，**不要**再塞进 `hasMemoryOnlyFilter`。
- **作者与标签筛选唯一的共存例外**：管理页按作者筛选后，列表上方会展示该作者的高频标签快捷筛选块（`AuthorHighFreqTagAdapter`，多巴胺配色，数据同批量打标签弹窗那条 `author_tag_frequency` 缓存表 + `AppSettings.getHighFrequencyTagThreshold`）。点击它走 `ManageFilterState.toggleTagKeepingAuthor`（`ManageViewModel.toggleAuthorHighFreqTag`），**故意不清作者筛选**，与标准标签栏（`withTags`，点击即清作者）刻意区分成两条通路。`ManageTabViewModel.loadAuthorEntities` 因此多了一步：`filters.tags` 非空时在作者全集里再与 `tagRepo.getVideosByTags(...)` 的结果求交集。**`ManageFilterState.withAuthor` 清除作者的分支必须同时清空 `tags`**（`copy(authorSecId = "", authorName = "", tags = emptySet())`）——旧不变量下"作者非空则标签必空"让这里原本不清标签也没事，这个例外一开就必须补上，否则清除作者筛选后标签栏显示"全部"但列表其实还残留着标签筛选。老记录（无稳定 `videoAuthorSecUserId`）这块不显示，与批量打标签弹窗预勾选的降级方式一致。

### AI 建议标签（`ai-tag-suggestions`）

- **无人脸响应的空值处理**：Gemini 的 JSON 由 `GeminiResponseMapper` 转为领域模型。不可见或缺失的视觉维度归为 `visibility = "none"`，省略或显式为 `null` 的特征/证据列表转为空列表；身体、服饰等有效维度继续保留。Gson 不保证 Kotlin 非空约束或带参构造器的默认值，不能直接将响应字段传给非空领域模型。缺失顶层 `visualFeatureProfile` / `candidates` 仍作为结构化输出错误处理，不能伪装成分析成功；`candidates = []` 是合法的无标签结果。

- **历史参考管理**：设置页「管理历史参考案例」和每条 AI 日志都可进入 `AiReferenceManageActivity`。日志入口默认按该视频作者筛选，支持文案/作者搜索、多选移除、查看参考图及恢复。移除按视频 ID 排除其全部历史案例，保留下载文件、标签、审核反馈与统计；对同一视频新增反馈也不会自动恢复参考资格。
- **参考排除的一致性**：`ai_reference_exclusion`（v30）由 `AiReferenceDao.setExcluded` 在事务中更新，同时清除旧 `preference_profile` 摘要。`VideoTagFeedbackDao` 的六条历史参考查询均在 LIMIT 之前应用排除条件；真实反馈计数与准确率统计不受影响。偏好学习的冻结清单在发送节点、启用及回滚时核对来源。排除案例会让相关任务和版本失效。当前已发出的 AI 请求及历史日志保持快照语义。

- **AI 分析日志**：批量页与单视频打标签弹窗共用 `ui/AiAnalysisLogSheet.kt` 的无窗口日志内容。单视频日志由 `AiVideoLogDialogFragment` 展示，复用父 `TagEditDialogViewModel`，按 `awemeId` 订阅/清空；查看日志不重新请求 AI，关闭日志不影响标签勾选或正在运行的请求。日志只保存在 `AiAnalysisLogStore` 内存中，最多 100 条。
- **Gemini 失败诊断**：`GeminiApiService` 返回 `ResponseBody`，由 `GeminiResponseParser` 保留脱敏响应并先检查 `promptFeedback.blockReason` 和异常 `finishReason`，再读取文本。`LlmResponseException` 将响应和 token 统计随调用带回 Repository；成功调用通过 `TagSuggestionResponse.diagnostics` 携带同样的信息。失败详情和复制日志都包含具体原因及响应中的模型版本/响应标识，不能以 HTTP 200 或缺少 candidates 直接归类为成功/通用空结果。

单条记录标签编辑弹窗（`TagEditDialogFragment`）新增了「AI 建议」按钮，用视频封面/关键帧 + 文案 +
标签词表、当前视频证据及本地偏好规则作为多模态分析上下文，调用配置的服务生成候选标签，作为对纯统计式
`author_tag_frequency` 预勾选的补充（能看懂新内容，不止复用作者自己的历史）。**默认关闭**，
需要用户在设置页显式开启并配置 Gemini API Key 才会出现入口；批量场景（`batch-ai-tag-review`）
尚未实现，目前只有这一个单条入口。完整设计见 `openspec/changes/ai-tag-suggestions/`。

**数据流**（`data/AiTagSuggestionRepository.requestSuggestion`）：

1. `util/VideoFrameExtractor` 和门槛自动选帧共用 `KeyFrameSelector`。按时长抽取 24、36、48 或 60 张小图，
   最多补采 8 张邻帧。检查曝光、中心细节和方向拖影，合并近似画面后最多对 18 张使用设备端 ML Kit。
   结合人脸局部清晰度、取景和时间覆盖排序，按当前图片比例重新截取并检查输出。普通上限 8 张，带门槛图上限 6 张。
   无合格画面或视频不可读时使用封面。诊断页可[重新选帧和手动替换](docs/ai-diagnostics.md#重新选帧和手动替换)，
   `FramePickStore` 只保留用户确认的时间点与必要标记。历史和独立复查不读取该设置。
2. `llm/TagSuggestionRequestBuilder`（纯函数，不做 IO）组装标签词表（含 `tags.id`/`description`/
   父子关系）、`VideoTagRepository.getAuthorProfileForAi` 给的作者先验（**带占比 `ratio`**，
   顶层标签可控制整组是否参与，父标签可选择在有后代达标时优先使用子标签，筛选后去重并取最多 4 个）、`PreferenceProfileEntity` 最新摘要、
   few-shot 样例（同作者优先，不足补全局最近样例）。
3. `llm/LlmProvider` 是可插拔接口，**V1 只有一个实现** `llm/providers/GeminiProvider`——供应商
   已经因为现实原因（Claude/OpenAI 支付渠道受阻）换过一次，保留这层薄接口，但不为假设的
   第三个供应商预先设计任何东西。Gemini 用 `generationConfig.responseSchema` 强制结构化 JSON
   输出（结构化 VisualFeatureProfile 分维度证据 + 候选标签 `tagId`/`confidence`/`evidenceFrames`，
   不是一句话摘要），鉴权走 `x-goog-api-key` 请求头（不放 URL query，避免出现在日志里）。
4. 返回结果按 `tagId` 精确匹配当前标签词表过滤，词表外的项直接丢弃（不接受模型自造标签名）；
   与弹窗里当前已勾选集合取**并集**（不覆盖）。

**反馈与学习闭环**：用户保存后，`ManageVideoViewModel.applyTagsToVideo` 对比"AI 建议集合"与
"最终确认集合"，按标签逐行分类写入 `video_tag_feedback`（`ACCEPTED`/`REJECTED`/`MISSED`，
见 `AiTagFeedbackKind`），随后触发 `TagPreferenceDao.recomputeAll()` 重算按标签的建议/接受/
拒绝和漏判统计。人工判断按作品和稳定标签 ID 写入案例修订，20 个作品新增或更新后在设置页提示。
用户主动确认全量学习计划后才调用模型。
"越用越准"完全靠这套统计 + few-shot 样例实现。

**两个真机验证才暴露的坑，别再踩**：

- **`downloaded_videos.coverPath`/`filePath` 是相对 `Environment.getExternalStorageDirectory()`
  的路径，不是绝对路径**（`ManageGridAdapter`/`VideoPlayerActivity`/`ImageViewerActivity` 等
  既有读取点都是 `File(Environment.getExternalStorageDirectory(), path)`）。`TagEditDialogViewModel`
  读取封面/视频文件时必须走同一套解析，直接 `File(path)` 会因为路径不存在而静默失败，
  表现为"封面明明存在却提示不存在"。
- **Compose 弹窗的 `show()` 要用对 FragmentManager**：宿主是 Fragment（如 `SettingsFragment`）
  就必须用 `host.childFragmentManager`，宿主是 Activity（如 `TagManageActivity`）才用
  `activity.supportFragmentManager`——两者不是同一个 FragmentManager，弹窗结果发到了错误的
  那个，宿主的 `setFragmentResultListener` 永远收不到回调，且不会有任何报错，只会表现成
  "保存了但什么都没发生"。新增 Compose 弹窗时对照宿主类型选对方法，不要照抄别的弹窗的写法。

**「预览视频」按钮**（`TagEditDialogFragment`，AI 建议按钮旁）：判断 AI 建议/手动打标准不准经常需要
回看画面，`videoFilePath` 非空时展示，点击 `VideoPlayerActivity.createFileIntent(...)` 单视频本地文件
预览（不传 `EXTRA_LIST_AWEME_IDS`，**不触发「已看过」标记**——`watched` 的权威入口是
`ManageVideoViewModel.openVideoPlayer` 走的列表模式，这里只是弹窗内的临时预览）。**不依赖 AI 建议开关**
（`aiSuggestionEnabled` 关闭时也展示，只要有本地视频文件），因为判断手动打标是否准确同样需要回看画面。
返回时弹窗仍在——**不需要任何特殊代码**：`ComposeDialogFragment` 走系统 `Dialog`，其窗口挂在宿主 Activity
的 window token 下，`startActivity` 只是让宿主 Activity 短暂 stop，Dialog 从未被 `dismiss()`，系统会在
宿主 Activity 恢复时自动把它的窗口带回来（同一进程存活的前提下）。**不要**为了这条需求去额外持久化/
重建弹窗状态，那是在解决一个不存在的问题。

**其他约束**：

- API Key**明文存储**在 `AppSettings`（`getGeminiApiKey`/`setGeminiApiKey`），用户决策，不引入
  `androidx.security:security-crypto`；日志里不能打印这个值，标准同 Cookie/msToken。
- `tags` 表新增的 `id`（稳定数值标识，非主键）/`description`（人工判断标准）见下方持久化小节；
  设置页「补齐标签 ID」是给历史数据用的一次性维护按钮，幂等，全量升级后可以考虑移除。
- 标签管理页（`TagManageActivity`）新增「编辑描述」入口（第四个图标，`TagDescriptionDialogFragment`，
  Compose），描述文本随标签词表一并发给 AI，帮模型理解判断标准；这是标签名册本身的元数据编辑，
  **不计入** `tagEditCount`。
- **设置页「测试连接」按钮**（Gemini API Key 行下方，`itemGeminiTestConnection`）：`LlmProvider` 接口新增
  `testConnection()`，`GeminiProvider` 实现发一次极简纯文本请求（`generationConfig = null`，不带图片、
  不组装标签词表、不落库），只用来验证「Key 已配置 + 网络可达 + 当前 `MODEL` 常量对应的模型确实存在」。
  经 `AiTagSuggestionRepository.testConnection()` 透传，`SettingsViewModel.testGeminiConnection()` 沿用
  既有 `BusyKind`/`SettingsEvent` 模式（新增 `GEMINI_TEST`/`GeminiTestSucceeded`/`GeminiTestFailed`），
  结果用 Toast 展示——按钮不判断「AI 建议标签」开关状态，开关关闭时也能点，方便在正式启用前先排查
  Key/网络/模型问题。**这不等于「AI 建议」全链路已跑通**：`TagSuggestionRequestBuilder` 组装的真实请求
  带图片、走 `responseSchema` 结构化输出，连接测试成功不代表结构化输出解析、`AwemeMapper` 之外的
  下游流程没有问题，只是排除了最基础的一层。**超时单独配了一套更短的**（`GeminiProvider.testService`，
  独立 OkHttpClient：连接 10s / 读写 15s）：正式建议请求要传多图 + 等结构化输出，`okHttpClient` 的超时
  故意放宽到连接 30s / 读写 60s，连接测试如果复用同一个 client，网络差时空转到 90s 才报失败，体验很差；
  两个 client 互不影响，改一处超时不用担心波及另一条路径。
- **模型已切到 `gemini-3.8-flash`**（`GeminiProvider.MODEL`），同时补了 Gemini 3.x 系列新增的
  `generationConfig.thinkingConfig.thinkingLevel`（`GeminiModels.kt` 新增 `GeminiThinkingConfig`）
  与 per-part 混合分辨率 `GeminiPart.mediaResolution`——都是省 token 的旋钮，前者砍后台"思考"
  token，后者砍图片输入 token。
  - **`thinkingConfig` 三处调用统一取 `GeminiProvider.THINKING_LEVEL` 常量**（建议标签/偏好摘要/
    连接测试），当前是 `"LOW"`（压成本延迟；建议标签这条路径已有 `responseSchema` 强约束 + 视觉证据
    按维度拆分要求出处，对深度推理依赖没那么重）。**这个值是可调的判断题，不是确定结论**——如果真机
    走查发现建议质量下降，改这一个常量到 `"MEDIUM"` 就够了，不需要动别处。
  - **`mediaResolution` 踩过两次坑，都是用户拿真实请求/更新过的文档校正回来的，别再重复**：
    1. **字段名**一度写错成 `resolution`（与 `inlineData` 同级的扁平字段），真机发起真实请求后
       Gemini 返回 **400**：`Invalid JSON payload received. Unknown name "resolution" at
       'contents[0].parts[N]': Cannot find field.`（11 个 image part 各报一次）——**这是"先做真实
       请求验证再当作定论"的一个正面案例**：靠这次 400 响应才发现字段名错了，而不是继续裸猜。
    2. **值的形状与大小写**一度写成扁平小写字符串 `"medium"`/`"low"`（依据的是过期文档），
       实际是嵌套对象 `{"level": "MEDIA_RESOLUTION_MEDIUM"}`（`GeminiModels.kt` 新增
       `GeminiMediaResolutionConfig`），`level` 取值大写 `SCREAMING_SNAKE_CASE`，这点与
       `thinkingLevel` 的大小写惯例一致（两者都是 proto3 枚举，只是 `mediaResolution` 本身是
       嵌套 message 而 `thinkingConfig.thinkingLevel` 是扁平字段，形状不同、大小写惯例相同）。
    **同一次 400 响应只报 `resolution` 未知，没有连带报 `thinkingConfig`/`thinkingLevel`/
    `inlineData`/`mimeType`**，说明这几个字段名都是对的，不用怀疑；这也是没有把 `inlineData`/
    `mimeType` 跟着某些下划线命名（`inline_data`/`mime_type`）的二手示例改成 snake_case 的原因——
    那类示例大概率是别的 API 面（如 Vertex AI 的 curl 示例）的产物，混进来会破坏已验证正确的驼峰
    命名。
  - 按"是否含人脸"分档（`generateTagSuggestion` 里）：封面恒定 `MEDIUM`（唯一保证被看到的
    "第一印象"图，不参与降档）；关键帧里 `hasFace=true` 的用 `MEDIUM`（留给 face/expression 判断
    需要更清晰细节），`hasFace=false` 的降到 `LOW`（只用来佐证 bodyAndStyling/clothing/action，
    细节要求更低）——复用了 `FaceFrameSelector` 已经算出来的 `ImagePart.hasFace` 信号，不是新增
    一套图像分类。
  - **已真机验证生效**：`mediaResolution` 混合分辨率上线后，真实请求的 `usageMetadata.promptTokenCount`
    对比未加这个字段时**每次请求下降约 1K token**——不再是"字段名没报错"这种间接证据，是直接对比
    了 token 数字。`responseMimeType`/`responseSchema` 结构化输出的字段名和用法本次研究显示未变，
    未做改动；`temperature`/`topP`/`topK` 项目里从未设置过，所以"文档建议移除这些参数"对本仓库
    不适用，不需要处理。
  - **重要发现（真机验证）：每张图的 token 成本按 `mediaResolution` 档位固定分配，与图片实际像素
    尺寸无关**——MEDIUM 档实测约 580 token/图，`VideoFrameExtractor.MAX_DIMENSION` 从 512 降到 384
    后 `promptTokenCount` 没有变化（一次 10 张含人脸帧全走 MEDIUM 的请求，token 消耗稳定在
    ~5800+，与两个尺寸下测的结果一致）。该实验使用的是旧版固定缩图设置。
  - **AI 图片保存与发送尺寸**：设置页按原始宽高选择原图（默认）、1/2 或 1/4。
    封面和选帧预览仍使用独立的小图策略。非封面帧用 `AiFrameImage` 编码为质量 95 的 JPEG，
    在 JPEG 注释段记录比例，复用时只向更小的目标尺寸缩放。门槛参考缓存按比例隔离，
    已冻结的优选轮次继续使用原有快照，旧版历史小图不会自动恢复。模型的分辨率档位独立配置。
  - **Context Caching（用户提出、暂未实现）**：把标签词表这类每次请求都重复不变的大块文本单独缓存，
    按更低费率计费。没做是因为它是一整套新基建（显式 `CachedContent` 生命周期管理，或者依赖隐式缓存
    要求"稳定不变的内容在请求最前面组成公共前缀"——当前 prompt 里 `desc`（逐视频变化）夹在指令和
    标签词表之间，破坏了前缀一致性，要做隐式缓存至少得先把 prompt 顺序改成"固定指令+标签词表在前，
    逐视频内容（`desc`/作者先验/图片）在后"），值不值得做取决于标签词表本身有多大、调用量有多大，
    这是需要用户决定是否投入的一项，不是"顺手做了"量级的改动。
- **`GeminiProvider.LoggingInterceptor` 完整打印请求体与响应体**（`Log.d`，TAG `GeminiProvider`），
  用于排查"HTTP 200 但结构化输出解析失败"这类问题——之前只打印方法/URL/状态码，不够定位这类问题。
  **Key 不会泄露**：鉴权走请求头 `x-goog-api-key`，拦截器从不打印请求头，只打印 body，与 CLAUDE.md
  别处"日志不打印 Cookie/msToken/Key"的约定不冲突。**图片 base64 用 `[图片内容，约 NKB]` 占位符代替**
  （`redactImageData`）——那串编码人眼看不懂、还占大部分篇幅，之前"完整"打印反而把真正有用的
  prompt/`tagVocabulary`/`generationConfig`/响应 `usageMetadata` 淹没在几百 KB 乱码里；占位符带
  原始字节数，方便肉眼核对传输体积。除图片外的一切仍然完整打印，不是打折的"完整"——正是靠这份
  完整日志才第一时间抓到 `resolution` 字段被 Gemini 判为 400 未知字段（见上一条）。
  **`redactImageData` 是手写扫描，不是正则**：最初用一个正则一次性匹配 base64 段，真机日志里出现
  大段 base64 漏网未被替换（原因没有确证，但单个图片的 base64 常有几万到十几万字符，不排除是无
  上界贪婪量词在超长输入上的正则引擎行为问题）；base64 字母表本身不含 `"`，所以"找到 `"data":"`
  之后下一个 `"` 一定是闭合引号"这个结论严格成立，改成这个手写扫描后不再依赖字符集匹配，也没有
  正则性能坑。剩余内容仍可能有几十 KB，Logcat 单行 ~4000 字符会截断，所以按 3000 字符分行输出，
  排查时去 `adb logcat` 搜 TAG 而不是看单条日志。

### 视频播放页点击暂停

`VideoPlayerActivity` 的标题与进度条隐藏时，点击画面仅显示控制栏；控制栏可见期间再次点击切换暂停/继续。暂停时控制栏保持显示，恢复播放后 3 秒自动隐藏。连续快速点击的两次抬手分别处理，不能让双击判定吞掉第二次点击；上下滑动仍用于切换列表视频，新视频自动播放。播放器就绪前或切换动画中点击只显示控制栏，不调用非法状态下的播放方法。用户暂停意图与 Activity 前后台状态分别保存，后台恢复或页面重建不解除手动暂停，页面重建保留当前列表索引与进度。

回归测试 `VideoPlayerInteractionTest` 使用 `androidTest/assets/video-tap.mp4`（合成的 3 秒无声渐变视频），覆盖两次点击暂停/继续、快速连点、后台及重建保持暂停、暂停时滑动切换与恢复列表索引。2026-10-04 在独立 Android 15 / API 35 模拟器上 3 项通过，Debug 与 androidTest APK 构建通过。

### 批量下载后标签整理（batch-ai-tag-review）

批量分析页面使用 Compose + Material 3，规范与实施记录见 `openspec/changes/improve-batch-ai-tag-review/`。

1. **批次与候选**：下载成功入库至少 1 条就记录 `download_batch`，单条视频也能进入批量标签整理页面；没有成功项时不记录批次。页面合并最近两个批次并按 awemeId 去重，只将 `mediaType == video && tagEditCount == 0` 的记录列为候选；图片、图集（含实况图集）及已人工编辑的视频自动排除。“恢复全部”只恢复手动排除，启动前会重新读取数据库核验。显示用的修改次数筛选不改变提交范围。
2. **候选与本次结果分离**：`BatchTagReviewUiState.allVideos` 是候选，`sessionVideos` 是本次提交的视频。确认或人工打标增加计数后，视频退出下次候选，但仍保留在本次结果和复查区。最新下载批次未变化时，即使没有新候选也能复查该批次会话；会话 `sourceBatchIds` 首项必须匹配当前最新下载批次 ID。新批次写入会通过 Room Flow 切换页面到待分析状态，隐藏旧会话结果，并重置手动排除与显示筛选。
3. **后台与持久化**：`AiBatchAnalysisService` 以会话 ID 串行执行；`batch_analysis_session` 保存来源批次、结束及审核状态，`batch_analysis_item` 保存成员顺序、媒体快照、成功/失败、错误摘要及原始建议。成功项同时写入既有 pending，失败独立保存，之后再发送事件。页面观察 Room 数据，离页/重建不依赖 `SharedFlow` 重放；无活动服务的未结束成员恢复为中断失败，不自动发请求。旧版只有 pending 的数据作为 legacy 会话恢复，不伪造过去失败记录的完整汇总。
4. **显示顺序**：有未处理建议项时隐藏“全部”，按 **未处理 → 无建议的视频 → 失败** 展示，零建议作品可在审核结束前打开漏判诊断；全部分析结束且所有建议组处理后按 **全部 → 失败** 展示。失败或成功但无建议的项不阻止完成；空类型不占位，完成判定使用未经过显示筛选的数据。“全部”按本次提交成员去重，不受修改次数筛选影响，保留播放和人工编辑入口。全量与失败区域的封面下展示作者名，当前标签使用独立的六色多巴胺标签块自动换行，与作者及 AI 状态区分。已处理组的状态、渲染及撤销代码保留但不加入列表；编辑“全部”里的视频时不因保存中状态移除区域，保持稳定 key 与滚动位置。
5. **分组操作**：保留原有标签分组、父子标签联动、自动识别已有标签与撤销逻辑（已处理组不展示，长按入口暂不调用）。三个按钮显示按压反馈、处理中状态、反选数量及操作结果。业务入口在协程启动前防重；事务统一提交标签、编辑次数、反馈和审核状态。数据库错误不标为已处理，可重试。后台迟到的同标签建议会重新打开对应组，避免把新视频误算为已处理。
6. **人工编辑与反馈**：失败区及全量区共用 `saveSingleVideoTags`，仅实际标签变化时通过 `setTagsAsUserEdit` 累加一次。失败不生成虚假反馈，原始失败状态不会被人工修改覆盖；成功项即使清理 pending，仍可使用会话保留的 analysisId 更新反馈。同一次分析的反馈按 analysisId 替换，避免反复编辑累计重复样例。反馈统计和案例来源都留在事务内。学习任务由设置页主动启动。手工编辑会解除该视频旧分组的撤销归属，避免撤销覆盖后续人工修改。
7. **结果保留与重启分析**：只有用户主动开启下一次分析才创建新会话；服务接受后清理旧会话专用数据，不清理 AI 学习资产。暂存建议清理不影响本次成员及审核恢复状态。日志入口维持原有行为。
8. **完成后校验标签冲突**：仅页面内容区的“预览”后提供“校验”，顶部 toolbar 不提供校验入口，仅非空会话分析及审核全部完成、非加载/分析/写入/校验中时可用。每次在只读事务中读取完整标签列表（不按 `enableAi` 过滤）和本次去重成员当前标签，`BatchReviewLogic.findConflictingVideos` 仅将同一 `isExclusive` 父标签下同时选择多个直属子标签判为冲突；缺少父标签、父子共存、非互斥多选不报错，也不推断祖先。“全部”和“失败”共用 `conflictingVideoIds`，冲突视频 item 整体显示 Material 3 红色错误背景；保存不会直接清除标记，再次校验通过才恢复。校验使用审核/保存同一防重状态与互斥锁，事务内发布一致结果，读取失败保留标记并允许重试，不增加编辑次数、写反馈或调用 AI。新批次/会话清空旧结果，提交前核对数据库中的会话、来源批次及成员状态，排队期间发生变化则丢弃结果。结果只在 ViewModel 内存保留，新建页面状态后需重新校验。

当前会话有明确且有依据的 `coexist` 建议时，冲突校验仅豁免该建议原始的两个标签 ID 所组成的配对。人工改成其他互斥配对或增加第三项仍判冲突，共存授权不随当前标签集合重新推导。

### 持久化（Room）

**数据库结构的权威文档是 `.cursor/rules/db-schema.md`，改 `data/db/` 之前先读它。** 要点：

- `AppDatabase` 当前 **version = 40**。v40 增加顶层标签的 AI 作者高频开关，默认开启。v39 增加可选优秀案例与人工门槛反馈，v38 增加夯门槛样例与优选会话，v37 增加仅用于归类的标签设置。v31 新增本地偏好案例、任务、节点检查点和规则版本。v30 新增 `ai_reference_exclusion`，持久保存历史参考排除规则；v29 增量增加 `batch_analysis_session` 与 `batch_analysis_item`，保留批量 AI 分析结果和审核状态；v23–v28 已包含点赞列表索引相关迁移。Room schema 导出到 `app/schemas/`，迁移测试验证 v28→v29 保留下载记录、标签及 pending 数据。
- 所有迁移 `MIGRATION_1_2 .. MIGRATION_19_20` 都在 `AppDatabase` 里显式列出。主库仅允许完整迁移链。v31→v32 使用 Room 根据导出 schema 生成的纯新增迁移。缺失迁移会阻止打开并保留原库。新增字段时：写下一版 `MIGRATION_x_y` → `version` 递增 → `addMigrations(...)` 注册 → 同步更新 `.cursor/rules/db-schema.md`（新增列与版本行）。**新建表**（区别于 `ALTER TABLE` 加列）：迁移 SQL 里不要写 `DEFAULT` 子句，除非对应 Entity 字段有 `@ColumnInfo(defaultValue = ...)`——两边对不上会在 Room 运行时 schema 校验时报错，`video_ai_analysis` 等 5 张新表与 `download_batch` 等新表的迁移已经踩过这条、按"新建表不写 DEFAULT"的规则改对，新增表照抄这个模式。
- `hasLivePhoto`（v15）标记「实况图（动图）图集」（图集里至少一张带 mp4），下载时算出（`imageVideoUrls` 有非空项）写入，供下载页 / 管理页列表显示动图角标（左上角小播放图标，透明背景，与「已下载」/「已导出」徽标并排在同一水平容器里，谁 gone 谁不占位）。**下载页不读它**（内存里 `VideoItemUiModel.hasLivePhoto` 现算），只有管理页读。旧记录默认 false，不做历史回填。
- `watched`（是否已看过）只由**管理页进入视频播放页**置位：`ManageVideoViewModel.openVideoPlayer` 把 `awemeIds` 随 `createListFileIntent` 传给播放页，播放页每加载一条就写库（含上下滑动切到的）。列表侧「未看过」标记的刷新分两条路：点开那条就地标掉，滑动看过的靠 `ManageVideoFragment.onResume` → `refreshWatchedFlags()` 回查——**别把其中一条删掉当冗余**，也别指望 ViewModel 的 `init` 或 StateFlow 自动收集能替代 `onResume` 那条（ViewModel 不随 `onResume` 重建）。
- `mediaWidth` / `mediaHeight`（v14）存媒体的**呈现宽高**（已做旋转 / EXIF 修正），`0` = 未知。只服务于局域网导出的横屏/竖屏分包，方向由 `MediaOrientation.of` 现算、不落库。图集也会写（探首图），当前不用，为后续留数据。详见上方「导出管道」。
- 备份/恢复入口在设置 tab 的 `SettingsFragment` / `SettingsViewModel`，统一经 `BlitzApp.databaseBackupCoordinator` 串行执行。首次进入前台或从后台返回时检查：最近成功副本超过 5 天或没有副本就自动备份并 Toast；严格超过 30 天的有效普通副本（含手动）会清理，始终保留最近一份，新备份失败不清理。失联恢复前的独立副本不参与清理。`DatabaseSnapshot` 在源 Room 事务内逐行复制结构及数据，生成独立单文件并校验，再由 `DatabaseBackupManager` 发布到公共 `Download/bDouyin/backup`；不关闭共享连接或顺序复制活动 WAL。**恢复保留两条路径**：直接 File 读取及重装/换签名后文件孤儿化时的 SAF 授权流。设置页的二次确认与恢复后重启保留；不得绕过协调器另起产品入口。详细规则和验证见 [数据库自动备份](docs/database-auto-backup.md)。
- `userRelation` 是 `|` 分隔的多标签字符串（`"like"`、`"like|<夹名>"`、`"<夹名>"`）；写入时统一通过 `DownloadedVideoRepository.buildUserRelationFromLike(...)` / `buildUserRelationFromCollection(...)` 构造，**不要**手拼。
- 打标签有**两组入口**，别混用：程序自动用 `VideoTagRepository.setTags` / `addTags` / `ensureCollectFolderTagLinked`（只写 `video_tags`）；**UI 上的用户编辑一律走 `setTagsAsUserEdit` / `addTagsAsUserEdit`**，它们额外给 `downloaded_videos.tagEditCount` 累加（一次编辑算一次，集合没变化不计）。新增标签编辑入口时用错会让「改过几次」的统计漏计或虚增。
- 多选后「设置标签」弹窗还有个「仅次数 +1」（`bumpTagEditCountManually`）：只累加计数不动标签，用来补 v12 之前没记录的历史数据。它是无条件 `+1`、没有幂等标记，靠二次确认兜底。
- **批量打标签弹窗自动预勾选**（`author_tag_frequency` 缓存表，v16）：`BatchTagDialogFragment` 打开时按选中记录涉及的各作者，从缓存表查"该作者出现次数达到阈值的标签"自动预勾选，减少手动选择。数据来源与刷新时机：`VideoTagRepository.recomputeAuthorTagFrequency()` 全量重算（`DELETE` 全表再一条 `INSERT...SELECT` 聚合写入）有**两个触发点**——设置页「重新分析标签数据」按钮手动触发，以及 `DownloadService.processJob` 每次批量下载写库成功后自动触发一次（`recordedIds` 非空才跑，目的是让接下来给新下载视频打标签时缓存已是最新，不用用户先手动点一次）。**仍然不是随每次打标签操作实时增量更新**——改一条视频的标签不会立刻反映到缓存，要等下一次下载或手动分析。两个触发点都会顺带更新 `AppSettings.setTagFrequencyLastAnalyzedAtMillis`，设置页「上次分析」摘要对下载触发的重算同样可见。高频阈值（`AppSettings.getHighFrequencyTagThreshold`，默认 2、范围 1-5，设置页可调）**只在读取时过滤 `count`**，改阈值不需要重新分析。跨作者多选时取**各作者高频标签的并集**（`ManageVideoViewModel.resolveHighFrequencyPreCheckedTags`），即使因此预勾出与部分选中视频无关的标签也接受这个取舍。空 `videoAuthorSecUserId`（老记录）不参与统计、也不参与预勾选。图片 Tab 不支持标签编辑，不涉及这条链路。同一份缓存表与阈值设置还服务于管理页「按作者筛选后展示高频标签」的快捷筛选块，见「管理页的筛选栈」一节。
- **标签父子/包含关系**（`tags.parentTagName`，v17）：表达"细分标签属于某个大类标签"（如「甜妹」的上级是「颜值」），构成森林（每个标签至多一个上级）。**只是勾选界面的默认值来源与 AI 建议的上下文，绝不是写入约束**——`VideoTagRepository` 的所有打标签方法（`addTag`/`addTags`/`setTags` 及其 UserEdit 变体）完全不读这个字段，写入的标签集合永远与调用方给出的一致。这是刻意否决过的设计：最初想在写入时强制补全祖先标签，但"符合子标签、不符合父标签"的视频真实存在（比如内容符合某个细分特征但不适合归进对应大类），强制注入会让这种正确组合打不出来。落地形态是**可覆盖的默认值**：`TagCheckGrid` 的 `onToggle`——选中一个有上级的标签时顺手把上级也勾上（省一次点击），但取消动作永远只影响被点的那一个标签，不做任何联动/阻拦，用户能随时独立取消父标签且不影响子标签（`TagEditDialogFragment`/`BatchTagDialogFragment` 各自的 `onToggle` 里实现，逻辑一致）。层级关系的读写在 `VideoTagRepository`：`getParentMap`/`getAncestors`/`getDescendants`/`setParentTag`（内置环检测，不能把 A 设成自己后代的上级）/`clearParentTag`；`renameTag`/`deleteTag` 会同步维护子标签的上级引用（重命名同步改名字，删除清空回到顶层，不级联删除子标签本身）。标签管理页（`TagManageActivity`）在原有编辑/删除图标基础上新增"设置上级"入口（`AlertDialog.setSingleChoiceItems`，候选排除自身与其全部后代），标签名下方有上级时展示副标题；**不做可视化树形 UI**（用户认可的后续优化方向，这版先用选择器验证）。`ai-tag-suggestions` 的 prompt 组装（`llm/TagSuggestionRequestBuilder`，`includeParentHierarchy` 参数）可选地引用这份层级信息帮模型选更精准的细分标签，同样不改变"不强制"这条原则。
- **`tags.id` / `tags.description`（v18）**：`id` 是非主键的稳定数值标识（`tagName` 改名不受影响），`description` 是人工填写的判断标准。两者都是为 `ai-tag-suggestions` 引入——AI 反馈/统计类新表按 `tagId` 关联标签，避免改名导致历史关联错配；`description` 随标签词表发给 AI 辅助理解语义。详见上方「AI 建议标签」一节。
- **AI 学习资产五张新表**（`video_ai_analysis`/`video_visual_feature`/`video_tag_feedback`/`tag_preference`/`preference_profile`，v19）：结构化视觉证据、逐标签反馈、按标签准确率统计、个人偏好摘要，全部纯增量、与既有表无 Room 外键强约束。详见上方「AI 建议标签」一节。
- `DefaultTags.list` 是预设标签的唯一来源，也是 v6→v7 / v7→v8 迁移插入的内容；改 `DefaultTags.kt` 的同时检查迁移逻辑是否还一致。
- `downloadType` 合法值见 `DownloadSourceType`；`mediaType` 见 `DownloadMediaType`（`"video"` / `"image"`）。
- 管理页排序走 `getPageByMediaTypeSorted(...)`（`@RawQuery` + `SimpleSQLiteQuery`），排序列名来自固定枚举 `ManageSortOrder`（`createdAtMillis`/`createTime`/`diggCount`），**非用户输入，不接受任意字符串**，别改成拼用户串。筛选/全选等非分页路径在内存里按同一 `ManageSortOrder` 重排。统计面板用 `getAuthorCountsAll()` 与 `VideoTagDao.getTagsWithCount()` 聚合，占用空间由 `dirSize` 遍历 `Download/bDouyin/{videos,images,covers}` 求和。

### 接口响应样本

仓库根目录的 **`apiData/`**（`like.json`、`new_like.json`、`new_like_no_collect.json`、`collections.json`、`collection_no_like.json`、`collect_fold.json`、`post.json`、`photos.json`）是真实抓包下来的抖音接口响应，作为 **parser/mapper 调试的参考样本**，不是运行时资源、也不被单元测试加载——调整 `AwemeMapper` 或 `DouyinApiModels` 时对照对应 json 手工核字段。**不要**删。带 `no_like` / `no_collect` 后缀的是"未点赞/未收藏"对照样本，用于验证 `userRelation` 的编码分支。

## 约定 / 容易踩的坑

- 点赞浏览图集缓存必须保存完整图片列表及逐图实况视频配对（v27 的 photoMediaJson），恢复为 imageUrls/imageVideoUrls，不可只保存首图。点击缓存条目预览或勾选时先通过作品详情校正类型并回写媒体缓存，再进入图集选图或视频预览；旧缓存无需重置。图集部分选择在下载前重新解析后仍必须传递 selectedImageIndices。

- 点赞浏览底部计数分两行：已选择/当前列表数量，以及“累计索引 N 条”。累计数由当前来源会话的去重条目数提供，已包含历史浏览与本次新加载；不可再加当前列表数量，否则恢复位置附近的重叠条目会重复计数。隐藏已下载只影响当前列表，不减少累计数。

- 点赞索引抽屉用“继续浏览”自动创建或恢复会话，滚动按需请求后续分页。“清除浏览缓存”经确认后清除该来源的缓存和位置。恢复入口使用本地索引，支持增量或从头匹配，两者均保留浏览位置与游标。浏览无 100/500/1000 条停止限制，也不暴露排序选择。进入抽屉及执行浏览操作时自动选中“点赞”，退出作者作品模式。旧会话保留条目和 cursor 并取消上限。

- 列表下载页的点赞索引操作集中在右侧抽屉（顶部“点赞索引”按钮），内容使用 Compose Material 3；关闭、遮罩点击和返回键均可收起。顶部地址栏保持横向 LinearLayout：输入框使用宽度 0dp + weight=1，不能单独将父容器改为纵向，否则输入框宽度会归零。

- **点赞列表可恢复索引**：`liked_list_index_session` 保存来源身份、状态、上限和服务端原样 `max_cursor`，`liked_list_index_item` 按 `(sourceKey, awemeId)` 去重并保存来源顺序/作品创建时间。cursor 是不透明服务端边界，绝不能当页码或按条目数推导；每页成功时条目和下一 cursor 必须在同一 Room 事务检查点化。当前只允许 `like` 来源，`collectionId` 仅为未来收藏夹扩展预留。
- 索引条目**禁止**持久化签名封面、视频或图集 URL。用户从索引选择下载时，必须通过 `DouyinParser.fetchVideoDetail` 重新解析媒体；认证失败、未推进 cursor 或 `has_more` 下空页会保留已有条目并进入 `RECOVERY_REQUIRED`，只能由用户明确从 cursor=0 重建。

- 不要再引入新的"WebView DOM 抽取"式解析。新接口走 `DouyinApiService` + `DouyinParser`/`DouyinListApi` + 签名层。`api/DouyinSignatureGenerator.kt` 是早期"WebView 跑页面 JS 算签名"的**遗留占位类，当前无任何调用方**；现役签名一律在 `api/signing/`。别照着它写新代码，也别以为改它能影响请求。
- 日志里不要打印原始 Cookie 或 `msToken`——这些等同于完整账号权限。登录成功的 toast 已经主动做了脱敏，新增日志保持同样标准。
- `BatchDownloadCoordinator` 与 `DouyinList*` 层的并发数 / 重试 / 分页常量是为了对齐 F2 而调的，改之前先确认动机，不要随手调。
- 分页：列表接口返回 `has_more` + `max_cursor`。已知问题"接口返回 20 条但 UI 只显示十几条"是 ViewModel + Adapter 层的过滤 / 去重 / mapper 问题，**不是**网络层——优先查那一层再怀疑网络。
- Kotlin/JVM target 是 **11**；存量 UI 是 XML + View Binding + Fragment，**新增 UI 走 Compose**（见「Compose 接入」），两者共存。
- 新增页面时先想清楚"网络 / 数据库操作放 ViewModel、其余留视图层"这条线在哪，别把控件操作也搬进 ViewModel（那会引回 Context 依赖）。包结构与 ViewModel 的边界见上方「包结构约定」。
- 图片加载用 **Coil 2.7**，不是 Glide。
- 下载页的两个子 tab 顺序是**「列表下载」在前、「单视频下载」在后**（`DownloadFragment.POS_LIST = 0`），因为批量列表是主场景（`BatchListDownloadScope.PRIMARY_TARGET_IS_LOGGED_IN_LISTS = true`）。副作用是列表页成了冷启动第一屏，所以它的 `.nomedia` 创建已挪到 IO 线程——新增开屏逻辑时别再往主线程放磁盘 IO。

## 项目计划文件

- `.cursor/plans/f2-style-batch-prereqs_d02563bb.plan.md`：F2 移植剩余工作的单一事实来源；YAML frontmatter 中的 `todos[]` 含 `status`。
- `.cursor/CONTINUATION.md`：上面 todos 的可读索引，每条带"Agent 提示词"，用于跨机器恢复上下文。
- `.cursor/rules/db-schema.md`：数据库结构参考（见上）。

完成对应 todo 的任务后，更新 plan 文件 frontmatter 的 `status`，必要时同步刷新 `.cursor/CONTINUATION.md`。

## 开发规范
AI 请求包含本条视频当前已有标签（含收藏夹自动关联标签）；单条编辑弹窗使用当前勾选快照。候选字段 `action` 为 `add/replace/coexist`，`replacesTagIds` 指明替换的已有同类互斥子标签，`changeReason` 说明替换或共存依据。替换建议在界面明确标注，由用户应用或确认分组后在事务内执行。反差兼具允许至多两个同类子标签共存，必须明确标为 coexist 并提供依据，校验仅豁免本次明确建议的双标签组合。元数据由 SuggestedTagCodec 兼容保存到原有 TEXT 字段，无需数据库迁移。批量审核恢复、反馈、撤销及人工编辑后的撤销归属同步处理。
批量 AI 分析由 `AiBatchAnalysisCoordinator` 使用最多 3 个工作协程和有界队列调度。视频 ID 去重，空位即时补齐，进度由单一协程按实际完成数顺序发布。单条业务失败继续处理队列，服务取消会取消全部子任务，完成通知在全部任务落库后发送。Repository 的抽帧阶段通过单独信号量限制为 1，网络请求可以重叠执行；每条请求的服务降级包含在其并发名额内。
AI 分析日志使用每次 HTTP 调用独立的 OkHttp EventListener 统计请求时间、响应头到达时间、完成时间、上传耗时、等待响应耗时以及请求和响应体字节数。服务降级时每次调用分别展示，单条及全部复制同步包含统计。计时采用单调时钟，报文体大小包括图片 Base64，不包括 HTTP 头和 TLS 开销，压缩响应显示传输大小。缺失数据以占位符展示。
- 每次新增需求开发完代码后，都要完善文档
- ui设计风格要使用material design
- 新的ui页面、dialog等采用compose实现


### AI 服务配置

设置页分别配置 Gemini、Vertex AI 和 OpenAI 的 Key，并通过「AI 服务优先级」排序。Vertex 默认使用 `gemini-3.8-flash`，OpenAI 默认使用 `gpt-6-astra`。已有的服务选择用作初始优先级，未配置的服务不参与调用。

`AppSettings.getAiConnections` 读取有序配置，repository 在每次分析开始时固定顺序，分析记录保存实际成功的 provider/model。标签分析和偏好学习遇到网络异常、408、429 或 5xx 时尝试下一项。「测试连接」只调用首选项。Gemini 与 Vertex AI 通过 `x-goog-api-key` 传输密钥，Vertex 使用全局生成端点。OpenAI 通过 Authorization 请求头直连 Responses API，复用现有封面、关键帧、历史案例和标签建议模型。

使用步骤与验证限制见 `docs/vertex-ai.md`。JVM 回归测试 `VertexAiConnectionTest` 使用 OkHttp 拦截器验证真实 Retrofit 请求编码，不访问云端。macOS 单元测试使用 `JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=/private/tmp ./gradlew testDebugUnitTest`，避免相机目录测试将系统临时路径的符号链接判为非法。


### AI 分析页自动校验

分析卡片通过「查看理由」打开完整 AI 说明。单条标签面板以分组快捷标签覆盖全部可选标签，并提供带确认的单条删除。删除成功时同步移除当前会话成员并检查剩余冲突；标签审核顶部不按修改次数切换视图。

`BatchTagReviewViewModel` 在分组确认/跳过或单条标签保存成功、刷新后满足完整会话审核完成条件时，自动执行与手动「校验」相同的冲突检查。自动与手动复用 `validateTagsLocked`，在 `stateMutex` 内串行执行，写入事务先提交、校验另行只读；校验结束前保持 busy，不能重复保存或校验。未完成审核不自动触发；保存成功后的读取异常不会回滚已提交的标签和审核状态，也不误清冲突标记。冲突仍在全部/失败区域整体标红，修正保存后自动恢复，无需再点校验；手动入口保留。

### 失联媒体恢复

设置页的恢复入口使用 Room v32 暂存扫描、查询和审核。只在明确确认且每个写入批次有已验证独立备份后插入下载记录。恢复记录保留原操作历史未知标记。设备验证使用独立包与固定序列号。[恢复操作与验证](docs/media-recovery.md)

### 本地偏好学习

`AiPreferenceRepository` 管理学习案例、任务和版本。提炼与合并由 `PreferenceLearningService` 执行，与三协程批量分析共享 `AiWorkGate`。规则草稿经人工审核后可以启用，回滚同样核对标签和来源。有效规则版本优先用于单条及批量分析，可带最多两个文本案例，历史参考图片计数为零。没有有效规则时使用原有案例参考和仍兼容的旧摘要。操作与故障恢复见 [学习我的偏好](docs/ai-preference-learning-v1.md)。

### 夯门槛样例

「检查门槛图」在本机核对普通分析和新优选的门槛图。仅在用户勾选并再次确认后，按标签、样例与文件版本排除所选画面并清理匹配缓存。保留原视频、样例配置、已固定优选帧、历史诊断和学习资料。

历史参考管理的「检查参考图」复用同一检查界面。历史图可能同时作为学习证据，`HistoryImageAudit` 按作品、证据路径和内容摘要保存本机排除项。管理页和新分析加载历史图片都应用该排除项，保留原始证据与反馈行，不更改整案参考资格。详见[检查历史参考图](docs/ai-diagnostics.md#检查历史参考图)。

漏判诊断在载入、预览和发送前按 `Snapshot.historySources` 核对 `ai_reference_exclusion`，仅对同作者历史案例、偏好文本案例生效。不要直接加入分析对象或使用包含门槛图的 `sources` 代替。旧档案区分不出混合来源时保留保护。详见[排除说明](docs/ai-diagnostics.md#为什么提示资料已排除)。

设置页按普通标签保存刚达标和略低的视频及理由。管理页多选进入同类优选，固定门槛和帧做两轮比较，分歧项优先。比较与批量分析、偏好学习共享 `AiWorkGate`。只有用户明确确认才追加「夯」。详见 [夯门槛样例与同类优选](docs/tag-threshold-examples.md)。

优秀案例、边界样例与显式人工判断由 `AiPreferenceCases` 投影为「普通标签 × 夯」学习资料。普通分析在同一次请求中使用所有开启 AI 且已保存有效门槛的普通标签的参考图和已启用规则。Room v41 记录评估过的属性，建议的夯保留一个具体归因。优秀案例参与学习提炼。
