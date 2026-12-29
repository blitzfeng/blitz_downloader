# Blitz Media Manager

Mac mini 本机工具。系统负责挂载共享卷，Python 负责扫描和生成预览，Vue 3 管理任务。Library 和东看看接入另行开发。首期只支持 `Media` 和 `Collections`。只读盘点不需要 FFmpeg。共享卷掉线演练和第二台客户端独立验收仍需在隔离环境完成。

## 安装与启动

在本目录运行，使用 Python 3.11 以上、Node 22.12 以上和系统提供的 FFmpeg、FFprobe。使用可编辑安装让服务能定位前端构建目录。

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install -e '.[test]'
(cd frontend && npm ci && npm run build)
blitz-media status
./scripts/start.sh
```

打开 [本机管理页](http://127.0.0.1:8731/)。服务仅监听回环地址。不要反向代理、开放外部端口或在多台主机同时管理同一卷。关闭网页不停止计划，终端按 Ctrl+C 停止服务。停止前先暂停或等待正在执行的任务完成。

## 长任务与断点续扫

- Mac 锁屏和显示器熄灭时可以继续工作。系统睡眠会暂停进程，可能使 SMB 断开。可在已激活的虚拟环境运行 `caffeinate -i blitz-media full Media` 让防闲置睡眠随命令结束。不要同时启动第二轮扫描。
- 管理页按最近约 90 秒的进度估算当前阶段剩余时间，开始采样至少 5 秒，切换阶段后重新估算。探测按有效处理容量计速，包含复用文件的容量，不能用作 SMB 测速。预览按处理项数计速。估计不包含后续校验和发布。页面关闭不影响任务。
- 新版后端将完整文件指纹逐个保存在本机工作库。暂停、进程退出或共享中断后，重新连接同一共享，在管理页点「恢复」。命令行先运行 `blitz-media status`，再运行 `blitz-media resume Media`。恢复会重查卷、已记录的基准版本及目录。只有相对路径、大小、修改时间及头中尾采样均一致才复用已完成指纹。未完成文件从头读取，预览沿用现有缓存。
- 如果内容可能在采样区外被修改且大小和修改时间都没变，请取消后发起新的全量核对。完成、取消或开始新任务会清除该来源的指纹断点。旧进程没有写入过的断点无法补建。

## 先盘点

在访达连接测试共享，核对实际挂载点。整卷模式要求挂载根下有 Media 或 Collections。分开挂载时使用下方独立共享模式。另开终端在本目录激活虚拟环境后操作。示例中的卷名需要替换。

```sh
. .venv/bin/activate
blitz-media bind --root "/Volumes/FamilyShare"
blitz-media inventory Media
blitz-media inventory Collections
```

[配置示例](config/example.json) 说明根和来源的关系。绑定命令将实际设置保存至本机 `~/Library/Application Support/BlitzMedia/state.sqlite`，无需编辑配置文件。每个工作库只登记一个卷。盘符变化时重绑相同共享。工作库包含相对文件名和任务记录，请保留在本机。禁用匿名访问，扫描账号只读原件，只能写入同卷的 `.blitz` 生成区域。

### 路由器分别共享两个来源时

共享根已是 Media 或 Collections 时，使用以下单来源命令。先通过 macOS 的 `mount_smbfs -o ro,nobrowse` 将共享挂为只读，核对服务器、共享名与挂载点。请勿在 URL 中填写密码。

```sh
blitz-media inventory Media --readonly-share "$HOME/.blitz-media-mounts/Media"
blitz-media inventory Collections --readonly-share "$HOME/.blitz-media-mounts/Collections"
```

此入口直接在终端输出 JSON，拒绝可写卷，盘点前后核对挂载身份。它不会登记发布卷、启动调度或在共享上创建文件。统计只包含识别到的媒体，合集封面和配置单独计数。若要接入管理页，使用下述独立共享绑定方式。整卷模式与独立共享模式不能在同一个工作库混用。

### 独立共享绑定与重连

在路由器上将 `.blitz` 单独共享为 `BlitzIndex`，只允许已授权用户读写并拒绝访客。将该共享以可写方式挂载，保留两个原件共享的只读标记。使用有读写权限的 SMB 账号时，扫描器仅通过挂载点限制写入，其他读写会话仍可整理文件。避免在扫描中移动或改名。

```sh
base="$HOME/.blitz-media-mounts"
blitz-media bind-shares Collections --readonly-share "$base/Collections" --index-share "$base/BlitzIndex"
blitz-media bind-shares Media --readonly-share "$base/Media" --index-share "$base/BlitzIndex"
blitz-media status
blitz-media verify Collections
```

绑定会持久保存共享标识。Mac 重启后需将各共享按原路径和模式重新挂载。使用路由器默认的「来源 (at 卷名)」命名和独立 BlitzIndex 共享时，可运行 `./scripts/mount-shares.sh SMB账号 主机 卷名`，密码由 macOS 询问。脚本不会更改已有连接或启动扫描。检查 `mount` 中原件为 `read-only` 且输出共享直接指向生成目录。共享离线、身份不符或原件意外变成可写时，管理器拒绝执行。只有已单独启用的来源可发布。共享地址、登录信息和实际媒体清单不要提交到仓库。

### 尼康 RAW

处理 NEF 前在 Mac 安装 ExifTool（`brew install exiftool`）。Media 会统计 NEF，并依次尝试提取内嵌 JPEG 大图、预览图、缩略图。尺寸取自内嵌图，按 EXIF 方向旋转。原始像素不做显影，缺少可用预览时保留原件并报告失败。

## 发布与调度

首次发布前，分别用获授权账号和未获授权账号检查索引、预览和原件的可见范围。在隔离共享中验证同目录原子替换、读回和掉盘语义。管理页的两项确认由操作者核实，工具无法推断服务器 ACL 或证明 SMB 原子性。不能确认时仅盘点。每个来源的发布授权和计划独立，默认均关闭。

```sh
blitz-media enable Media --audience-checked --atomic-checked
blitz-media full Media
blitz-media incremental Media
blitz-media schedule Media --time 02:00
blitz-media status
```

不带 `--time` 的 `schedule Media` 关闭计划。按本机时间执行，管理器关闭期间错过的时段不补跑。首轮会读取完整原件计算摘要，增量校对属性和局部指纹，必要时用 full 重新计算完整摘要。预览容量按每项 180000 字节粗估。生成失败的文件会标记占位，需检查失败计数。任务级失败返回非零退出码。旧版本和旧预览保留，需留足空间。

按 [家庭盘约定](../../docs/home-media-storage.md) 放置原件。合集一级目录下可放 `collection.json`，例如 `{"title":"风景","description":"冬季","order":["2.mp4","分组/1.mp4"]}`。其他视频自然排序。同名图片和 `cover.jpg` 优先。格式识别不保证可解码，例如 HEIC 取决于本机图片解码能力。

## 故障处理

- `pause Media` 在处理边界暂停。恢复时运行 `resume Media`，重新枚举并核对内容，复用已完成预览。用 `cancel Media` 放弃未提交任务。进程意外退出后先执行 `status` 识别中断。
- 恢复挂载和权限后检查卷身份。掉盘或未完整枚举时不提交缺失标记。用 `blitz-media retry Collections --item '风景/2.mp4'` 重试失败预览。原件已变化时先增量扫描。
- 用 `blitz-media verify Media --root "/Volumes/FamilyShare"` 独立读取[索引和预览](../../docs/home-index-v1/README.md)，无需连接运行中的管理器。输出包含相对路径，请勿公开。校验失败时停止发布，核对独立备份，切勿清空生成区。
- 回退前关闭计划并停止其他写入。当前版和上一版都完整时，执行 `blitz-media rollback Media`，再运行 verify。回退只切换清单，不会恢复已删除或改名的原件。

## 验收

本机执行 `pytest -q` 和 `ruff check backend tests`。构建后执行 `cd frontend && npm test`，需要 Chrome 和空闲的本机 8731 端口。测试服务仅使用临时目录。

网络验收使用单独的空共享和测试用户环境，禁止在家庭原盘演练断连。

1. 在测试共享放置合成图片、短视频、合集、同名封面及 v1 哨兵文件。记录原件和哨兵摘要。分别执行盘点、全量和增量，记录耗时、网卡接收发送字节差值和生成目录容量。确认盘点无写入，增量无变更时版本不变。
2. 改名后核对 ID。写入新版本期间断开测试共享，确认客户端仍能在重连后验证上一版。重挂并恢复任务，确认原件和哨兵摘要不变。
3. 关闭管理器并让 Mac 断网。第二台已安装工具的客户端只读挂载共享并运行 verify，检查条目、预览和原件相对路径。主机恢复后演练回退并由第二台客户端复核。记录共享实现、测试时间及结果后再勾选 OpenSpec 的两项联合验收。
