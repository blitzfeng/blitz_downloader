# 网页媒体库联调和部署

使用入口、交互和构建见 [web/README.md](../web/README.md)。部署目录只放静态产物，无服务器端 Node 进程或新公开端口。下面的命令从仓库根目录开始，示例变量需在本机设置，不将站点、SSH 目标或凭据提交到仓库。

## 2026-12-18 隔离验收

按 [Android 规范](../openspec/changes/blitz-cloud-backup-and-web-library/specs/cloud-media-backup/spec.md) 复查目的地与范围、调度、中断和增量、加密、提交与恢复，详细步骤及平台限制见 [Android 验收](cloud-backup.md)。按 [网页规范](../openspec/changes/blitz-cloud-backup-and-web-library/specs/web-media-library/spec.md) 对照以下结果。

1. 两个新的 API 34 模拟器轮流运行独立验证包。发送端 CloudDeviceTest 使用内存 WebDAV 生成两版文件。接收端分别运行 CloudPanelTest、CloudReceiverTest 和 CloudRestartTest，复核媒体单独取回、整库恢复、重启后记录、标签、顺序和诊断附件。常规调试包重新构建成功，JVM 测试报告共 372 项，失败和跳过均为零。
2. 将发送端合成文件集按原始字节分两次通过 WebDAV 写入 Mac 回环 OpenList 4.2.10，完成标记最后写入。两版内容来自同一组模拟器产物。接收端使用同一测试文件集和独立交付的测试密钥。手机到 WebDAV 的传输使用测试适配器分段验证，未用个人手机直连生产库。
3. Chrome 载入本地构建，使用回环普通账号真实登录。v、i、r 三条记录对应视频、实况图集和恢复图集。视频与实况解码成功，翻到第 2 张，原视频浏览器下载的 SHA-256 为 `cbb547c9480c19ad7be9a2566878200db1094b6d4688a46004c26de91ead01be`，与 Android 原件一致。第二版只给 v 新增「旅行」，刷新后该筛选只返回 v。网页接口仅为登录、me、fs/list 和 fs/get，文件经同源签名 GET 读取，未读 .enc、未写入文件，退出后作品和 Web Storage 为空。
4. 干净目录复制源码和锁文件，离线 npm ci 后单测、类型检查和构建通过，产物逐字节一致。4 项单测覆盖共用样例中同名作者、历史缺失、顺序、标签交并集、损坏版本回退和签名路径。4 项模拟浏览器测试覆盖权限撤销、换账号、空库、刷新失败、恶意文本、Range、取址重试、缺件、解码失败、全屏、快捷键、返回位置和 375px 窄屏。另有 1 项上述回环实测。

| 合成版本 | 本版新增文件 | catalog.json 的 SHA-256 |
| --- | --- | --- |
| 1 | 9，含去重后 2 个媒体对象 | `ee8df36a0c2e0c39e1359bc9937ba78a620ddd68dd765e88be03d292b184aa26` |
| 2 | 7，复用全部媒体 | `fad8a1ff419a78332d6b5bc495332a66b6d115284d762658322de2c5c290a3e5` |

复测时使用新生成的摘要。每版 7 个元数据文件包括索引、加密数据库、加密恢复映射、3 个加密附件和完成标记。将测试产物 synthetic-dav 的 JSON 各值按有符号字节数组还原，以键作为 WebDAV 路径。测试普通账号为 synthetic，密码由本地测试人员临时生成，文件仅限本人读。准备好首版后在 web 目录执行下列命令，见到「首版已核验」后两分钟内写入第二版。此测试只接入 127.0.0.1:15244，Playwright 拦截静态入口，其他请求走真实回环接口。

```sh
BLITZ_LAB_PASSWORD_FILE="$LAB_PASSWORD_FILE" npm run e2e -- lab.spec.ts --timeout=150000
```

## 首次部署及演练

本次已经上线，不要重复执行首次安装。下列操作仅适用于同样布局的全新站点。先记录原首页、WebDAV、API、ACME、同机站点响应和 systemd 主进程与资源值。查看网盘虚拟主机并确认 HTTPS server 中的插入点、现有响应头和路径无冲突，保存原文件 SHA-256 到 EXPECTED。脚本依赖远端非 root 运维用户能使用 sudo，SSH 必须已核对主机指纹。

```sh
set -eu
cd web
npm ci
npm test
npm run build
npm run e2e
stage=$(ssh -o StrictHostKeyChecking=yes "$HOST" 'umask 077; mktemp -d /tmp/blitz-ui.XXXXXXXX')
shasum -a 256 deploy/library.nginx dist/index.html dist/assets/*
scp -o StrictHostKeyChecking=yes -r deploy dist "$HOST:$stage/"
ssh "$HOST" "cd '$stage' && sha256sum deploy/library.nginx dist/index.html dist/assets/*"
ssh "$HOST" "cd '$stage' && bash deploy/rehearse.sh"
# 核对摘要和演练结果后执行
ssh "$HOST" "cd '$stage' && bash deploy/first-install.sh '$SITE' '$EXPECTED'"
```

[演练脚本](../web/deploy/rehearse.sh) 使用隔离的 Unix 套接字、独立 PID 和临时根目录。实测接入静态页后移除路由、重载该独立实例，原入口恢复为 OpenList 首页，WebDAV 始终返回 401。退出时关闭演练实例。[安装脚本](../web/deploy/first-install.sh) 核对旧摘要，备份站点配置，安装只读静态文件，仅插入一行 [路由引用](../web/deploy/library.nginx)。语法检查通过才平滑重载，检查失败且配置仍为本次版本时自动恢复。确认发布并复测后清理专用上传临时目录。

## 只撤回网页

在服务器上操作。后续仅更新静态文件时，保留旧版本，先在 releases 下准备完整的新版本目录，其中包含 library/index.html 及其 assets。将 RELEASE 设置为目标版本目录名，切换到旧版本使用同一操作，无须重载服务。

```sh
set -eu
cd /var/www/blitz-web
test -f "releases/$RELEASE/library/index.html"
readlink current
sudo ln -s "releases/$RELEASE" current.next
sudo mv -T current.next current
```

完全撤下入口时仅在当前网盘配置与首次安装后的备份一致时恢复原文件。若已有其他变动，停止整文件回退，只移除当时新增的 include 行，保留其他改动。以下命令在服务器的独立 shell 中运行，SITE 是网盘主机名。

```sh
set -eu
conf="/etc/nginx/conf.d/$SITE.conf"
backup=/var/backups/blitz-library
sudo cmp "$conf" "$backup/site.after"
sudo cp -p "$backup/site.before" "$conf.blitz-tmp"
sudo mv -T "$conf.blitz-tmp" "$conf"
if ! sudo nginx -t || ! sudo systemctl reload nginx; then
  sudo cp -p "$backup/site.after" "$conf.blitz-tmp"
  sudo mv -T "$conf.blitz-tmp" "$conf"
  sudo nginx -t && sudo systemctl reload nginx
  exit 1
fi
```

重测下表各项。撤回后 `/library/` 应再次显示原 OpenList 首页。保留独立发布目录和配置备份，不删除网盘中的任何对象。实际撤回演练仅在独立实例进行，线上使用一次平滑重载。

## 正式站点对照

| 路径或服务 | 上线前 | 上线后 |
| --- | --- | --- |
| 首页 | 200，8399 字节 | 200，逐字节一致 |
| WebDAV 未登录 GET | 401 | 401 |
| 公开设置接口 | 200，2645 字节 | 200，2645 字节 |
| 媒体库 | 200，回落到首页 | 200，524 字节，版本 86ae324cffad394b |
| HTTP ACME | 临时探针 200，缺失文件 404 | 相同，已移除探针 |
| 其他两个站点根入口 | 302 / 404 | 302 / 404，响应长度不变 |
| Nginx、OpenList、同机面板、Certbot 定时器 | 均 active | 均 active，服务主进程 PID 不变 |

主配置及其他站点配置 SHA-256 未变。部署窗口每约 60 毫秒采样 80 次，Nginx 和 OpenList 的 cgroup 内存采样峰值分别为 16,584,704 和 22,953,984 字节，不代表长期或负载峰值。公网 Chrome 无凭据打开登录页成功，入口补斜杠返回 308，HTTPS 校验通过，HTML、JS、CSS 与本机构建完全相同。此次只验证续签文件路径和定时器，未触发真实续签。未登录正式账号或尝试向生产网盘写入。
