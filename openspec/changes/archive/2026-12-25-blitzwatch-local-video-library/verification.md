# 东看看 P1.2 本机视频库实施验证

基线 `76de90b528a4e5114a3299f5baab5615b139813c`，独立分支 `bw/p1-2-local-library`。仅变更东看看模块及本变更任务与验证记录。无下载器模块依赖。Room 2.6.1、KSP 沿用版本目录，导出 [WatchDatabase v1](../../../../blitzwatch/schemas/com.blitzfeng.blitzwatch.data.library.WatchDatabase/1.json)。六张表仅存作用域、版本、统计与公开展示资料。授权仍走原 Keystore 存储，媒体只存公开相对路径和内容标识。

## 环境与复测

Windows，JBR 17，Android 14 专用模拟器 WatchP12，720 × 1600 px，320 dpi，飞行模式。JVM 只访问回环 HTTPS MockWebServer，设备连接测试在 OkHttp 拦截器内结束，其他样本直接合成，不使用外部网盘、实体设备或用户媒体。以下命令从本树根目录执行，先核对模拟器名称。

```powershell
.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:assembleDebugAndroidTest :blitzwatch:assembleRelease :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug --offline
adb -s emulator-5578 emu avd name
adb -s emulator-5578 shell settings get global airplane_mode_on
adb -s emulator-5578 install -r -t blitzwatch/build/outputs/apk/debug/blitzwatch-debug.apk
adb -s emulator-5578 install -r -t blitzwatch/build/outputs/apk/androidTest/debug/blitzwatch-debug-androidTest.apk
$runner = "com.blitzfeng.blitzwatch.test/androidx.test.runner.AndroidJUnitRunner"
adb -s emulator-5578 shell am instrument -w -e p12Screens true $runner
adb -s emulator-5578 shell am instrument -w -e class com.blitzfeng.blitzwatch.WatchDatabaseTest $runner
$case = "com.blitzfeng.blitzwatch.ConnectionScreenTest#manualLoginSelectionSaveRestartExpiredSessionAndSwitch"
adb -s emulator-5578 shell am instrument -w -e p11Restart write -e class $case $runner
adb -s emulator-5578 shell am instrument -w -e p11Restart read -e class $case $runner
openspec.cmd validate blitzwatch-local-video-library --strict
git diff --cached --check
```

## 规模实测

首轮单独执行 WatchDatabaseTest，4 项通过。分别使用新建的独立数据库。每条含一个视频和一个封面引用、一条标签关系、短标题、字符串 ID、云端标记，不含摘要。全库两位同名作者和两个同名标签，时间有重复和空值。字节为实际合成的 UTF-8 catalog.json 长度，保留 v1 的 16 MiB 上限。

| 视频数 | 索引字节 | 导入 ms | 重开首批 ms | 起始堆字节 | 采样最大堆字节 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 3,000 | 1,852,802 | 5,070 | 31.310 | 52,930,424 | 55,589,192 |
| 5,000 | 3,089,354 | 6,349 | 15.517 | 31,277,352 | 52,179,112 |
| 10,000 | 6,180,727 | 8,584 | 14.534 | 30,169,344 | 81,144,168 |

- 导入从已有原始字节开始，含首次打开、校验、映射、差量计算、事务写入及统计，不含数据生成和网络。关闭数据库后重新创建 Room 实例，首批从首次按作用域定位至最近下载前 50 条返回，含实际打开，不含 UI 和封面。未清操作系统页缓存。
- 同一进程每 20 ms 采样 ART 已用堆与 native 已分配堆之和，覆盖导入、重开和分页校验。数值受前轮对象和 GC 影响，可能遗漏短时峰值，不等于进程 PSS。单次模拟器数据不能外推实车或真实摘要密度。
- 三档均核对实际计数和有效行统计。最近下载、最近发布、点赞最多分别全量导出 ID、去重计数、按 50 条连续分页逐一比较，全部一致。另以 101 条跨页同值和未知时间独立计算预期排序。

完整仪器套件中再次测量，三档字节数与一致性结果相同。两轮运行次序、堆状态和主机负载不同。

| 视频数 | 导入 ms | 重开首批 ms | 起始堆字节 | 采样最大堆字节 |
| ---: | ---: | ---: | ---: | ---: |
| 3,000 | 4,610 | 18.891 | 67,084,432 | 69,134,888 |
| 5,000 | 6,265 | 14.395 | 68,884,960 | 76,482,936 |
| 10,000 | 12,983 | 27.902 | 70,018,808 | 83,295,960 |

## 回归证据

- **检查**　Lint 0 错误、1 条既有 OldTargetApi 提醒（targetSdk 36）。OpenSpec 严格校验、Git 差异检查通过。只暂存东看看构建、代码、测试、Room schema 及此变更的任务与验证记录。
- **构建与隔离**　Debug、AndroidTest 和未签名 Release APK 构建通过。JVM 41 项通过，无跳过。专用模拟器整套 24 项通过，另以两个独立仪器进程执行 `p11Restart write` 和 `read` 各 1 项通过，关闭启动检查后离线恢复第二个有效空库，读取阶段索引请求为 0。检查 APK 的 assets，Debug 仅有原合成样片，Release 仅有 dexopt 基线，无测试站点样本或数据库。模拟器全程飞行模式，屏幕及字体无系统级改动。
- **A17 资料读取**　CloudMediaResolverTest、ConnectionRepositoryTest 和 VideoCatalogTest 覆盖只读分页、签名过期重取、授权变化、非视频引用损坏、字节错误、超限和中断。日常只请求 `/api/me`、授权库 commits 目录、标记及必要的展示索引。目录 `refresh=false`，服务端缓存未出现新版时保留本机版本，稍后可手动检查。没有媒体原件请求。首次发现与日常检查共用序号和版本 ID 唯一性判断。旧回退用例将复用版本 ID 的两版合成样本改为不同 ID，并保留较新内容损坏时的显式回退验证。
- **A41 资料查询**　WatchDatabaseTest 在文件库关闭重开后按站点前缀、账号、远端库分别隔离同 ID 作品。验证同名作者与标签、字符串前导零、仅云端、时间未知、稳定排序与资源查询。三档实测见上表。
- **A42 增量与失败**　同版完整时实测两页列表、身份、标记签名及标记共 5 个请求，索引请求为 0。删除部分关联和资源后同版可修复。SQLite 触发器审计五张业务表，跨版内容相同为 0 次写，改名并更换一个标签只写 tags 一次和 video_tags 两次。另测增加 25 条并修改资料、封面移除、合法空库、软失效与恢复。
- **并发与回滚**　ConnectionRepositoryTest 在同一个连接仓库保存 A→B→A 后拒绝旧 A 的提交。WatchDatabaseTest 在同库提交较新版后拒绝已计算的旧差量，并在资源插入时通过触发器抛错。LibraryWorkflowTest 模拟启动与手动重叠、首建失败重试、离线恢复、关闭启动检查、过期、迟到请求及事务内取消。重开后检查版本和作品共同回滚。
- **双端**　ConnectionScreenTest 使用独立 Keystore 名和数据库，保存前无库记录，首次测试并保存合计 1 次索引请求，换库后累计 2 次。LibraryScreenTest 验证旧库提示、重登入口、首页新增 25 条提示消费一次、返回与开关操作。SettingsRepositoryTest 重开偏好文件验证默认开启和关闭持久化。列表权限保持未检测，未启用正式播放、封面网格或同步。
- **截图**　通过 Compose 测试窗口复测 360 × 800 dp 手机、720 × 1100 和 1024 × 600 dp 车机、320 × 640 dp 强制车机 1.6 倍字号，分别深浅两色。窄屏会换行，页面可滚动到达操作。带 `p12Screens` 参数运行后，仅从测试应用 cache 读取 `p12-{home,settings}-{360,720,1024,320}-{light,dark}.png`，16 张窗口截图保存在本树 `blitzwatch/build/p12/`，不纳入 Git。窗口缩放后的图片像素与 dp 不等同。

未验证真实站点的目录缓存时延、实体手机、实车和真实个人媒体。A17 的独立服务、A41 的筛选页面与点播队列、A42 的正式播放不中断需在对应后续工作包验收。
