# 东看看换电脑接续开发

[实施进度](progress.md) · [实施计划](implementation-plan.md) · [协作约定](development-guide.md) · [模块规则](../AGENTS.md)

推荐在阶段验收提交后换机。把已集成的 Git 提交和本页交给新电脑的 Codex 主会话，后续实施会话由它在新电脑新建。**同一阶段只保留一台电脑负责写入和验收**。不依赖旧聊天记录、旧工作树路径或模拟器序列号。

## 1. 选择交接点

旧电脑在仓库根目录用 PowerShell 检查当前进度。

```powershell
git status -sb
git worktree list
git log -4 --oneline
git rev-parse master
git rev-parse origin/master
git rev-list --count origin/master..master
openspec.cmd list --json
```

- 记录完整的 `master` 验收提交号。对照[进度](progress.md)确认实现已合入，报告和活动 OpenSpec 均已提交。`origin/master` 仅代表本机上次记录的远端状态。
- 若有实施会话仍在写，优先等验收提交。必须中途换机时先停止旧机写入，让实施会话在工作分支精确提交阶段成果，登记分支、基线、已完成项、未解决错误和测试。单独交接该分支，不能把进度误记为已验收。未提交改动、暂存区和 stash 不在下述 master 增量包内。
- 原仓库根目录的 `keystore` 已由 Git 跟踪，两款应用的签名配置关联。仅在已有权限的可信设备使用原仓库，勿公开仓库或完整打包项目目录，不单独传输签名文件、口令或本机配置。不把个人媒体、真实账号令牌写进交接材料。

## 2. 把代码送到新电脑

**方案一 · 已有受控远端**　若验收提交已在可信远端，新电脑直接克隆并核对提交即可。是否把本地提交推送到远端由仓库所有者决定。本次工作不含推送。若远端缺少本地提交，使用下方增量包。

**方案二 · 原仓库加本地增量包**　P5 交接使用这一方式。旧电脑 `build/blitzwatch-p5/` 下的 `BlitzWatch-P5.bundle`、`BlitzWatch-P5.txt` 由主会话在验收后生成，均在 Git 之外。通过受信任的介质带到新电脑。先看说明文件中的前置提交、目标提交和 SHA-256。P5 前置提交为 `063a2783787ab63d1c846a64134f5e958482b5c2`。增量包需要原仓库的这段历史，不能单独克隆使用。后续换机重新生成交接包。

在新电脑的空工作目录克隆原仓库。已有完整仓库时进入该仓库并核对分支和工作区，跳过克隆。以下使用 Windows PowerShell，替换尖括号中的地址和交接包路径。

```powershell
git clone --branch master "<有权访问的原仓库地址>" BlitzDownloader
Set-Location -LiteralPath .\BlitzDownloader
```

```powershell
$bundle = (Resolve-Path -LiteralPath '<交接目录>\BlitzWatch-P5.bundle').Path
$info = Get-Content -LiteralPath ([IO.Path]::ChangeExtension($bundle, 'txt')) -Raw | ConvertFrom-StringData
if ((Get-FileHash -Algorithm SHA256 -LiteralPath $bundle).Hash -ne $info.SHA256) { throw '包摘要不符' }
if ((git branch --show-current) -ne 'master' -or (git status --porcelain)) { throw '请先核对分支和本机修改' }
git cat-file -e "$($info.BASE)^{commit}"
if ($LASTEXITCODE) { throw '缺少前置历史，请先从可信原仓库补齐' }
git bundle verify $bundle
if ($LASTEXITCODE) { throw '增量包校验失败' }
git fetch $bundle refs/heads/master
if ($LASTEXITCODE -or (git rev-parse FETCH_HEAD) -ne $info.HEAD) { throw '交接提交不符' }
git merge-base --is-ancestor $info.HEAD HEAD
if ($LASTEXITCODE -ne 0) {
    git merge --ff-only $info.HEAD
    if ($LASTEXITCODE) { throw '两端历史已分叉，保留分支，由主会话审查差异' }
}
git log -4 --oneline
git status -sb
```

如果使用浅克隆，先补齐所需历史。若原仓库当前分支和交接点已有各自提交，可从已核对的目标提交另建集成分支，再复核差异。不要强制覆盖工作区。若已包含交接提交，按更新的[进度](progress.md)继续，避免再次归档同一变更。

## 3. 恢复工具链

- 本次验证环境为 Windows、JDK 17、Android SDK Platform 36、Gradle Wrapper 8.14.4、Node.js 24、OpenSpec CLI 1.14.1。安装 Android Studio 或 Android SDK，准备 Platform 36、Build Tools 35.0.0 及平台工具。模拟器验收另备 Android Emulator 和 API 34 系统镜像。使用仓库自带的 `gradlew.bat`。
- 由新电脑的 Android Studio 生成本机 `local.properties`，或配置指向实际 SDK 的 `ANDROID_HOME`。独立工作树也要能找到 SDK。不要复制旧机的绝对路径、Gradle 缓存、IDE 状态、模拟器目录或任何口令。首次构建需能解析依赖，缓存齐备后才使用 `--offline`。
- 在新电脑安装并登录 Codex，将含 `AGENTS.md`、`blitzwatch`、`openspec` 的仓库根目录作为项目打开。仓库内已提交 OpenSpec 技能。原电脑的私有会话、授权、设备连接和本机工具配置需要分别核对。

```powershell
java -version
node --version
npm.cmd install -g @fission-ai/openspec@1.14.1
openspec.cmd --version
openspec.cmd validate --specs --strict
$changes = (openspec.cmd list --json | ConvertFrom-Json).changes
foreach ($change in $changes | Where-Object { $_.name -like 'blitzwatch-*' }) {
    openspec.cmd status --change $change.name --json
    openspec.cmd validate $change.name --strict
    if ($LASTEXITCODE) { throw "变更校验失败 $($change.name)" }
}
.\gradlew.bat :blitzwatch:assembleDebug :blitzwatch:testDebugUnitTest :blitzwatch:lintDebug :core:cloud-contract:test :core:designsystem:testDebugUnitTest --max-workers=3 --console=plain
```

没有东看看活动变更时，核对[进度](progress.md)中的上次归档和下一步。P9.1 的离线流量单测使用 `localhost` 测试证书，直接运行即可，无需修改 hosts 或添加 JVM 名称解析参数。设备套件在专用模拟器上运行，先核对 AVD 名称和序列号，所有安装和测试明确指定目标。旧电脑的 Debug APK、测试缓存和真实设备数据不随交接包迁移。

## 4. 给新电脑的主会话

在新电脑可用下列内容委托主会话核对交接。若仅想核对环境，可只发送第一段。

> 请接管东看看 BlitzWatch 主会话。先读根目录和 blitzwatch/AGENTS.md、blitzwatch/docs 下的 progress.md、implementation-plan.md、development-guide.md、computer-handoff.md 和当前 OpenSpec。核对 Git 交接点、活动变更、工作区及本机工具链，运行 Debug 回归，说明已验收、待归档和实车待测项。保留无关改动，不推送、不部署、不访问真实网盘或用户媒体。
>
> 授权本会话统一管理东看看独立实施会话。根据当前 OpenSpec、进度和实际提交核对哪些任务尚未验收，继续已授权阶段，由本会话负责审查、集成和验收。分阶段只构建 Debug，Release 留到最终收尾。真实部署和设备实测需单独确认授权范围。

## 5. 后续阶段重新生成增量包

旧机先核对可信基线已经在新机可用，并检查整个提交范围。新增敏感文件或签名配置时先处理交接范围，不能只检查最终差异。下面只为已集成的 `master` 生成新包。使用新的文件名，传输前将目标提交号和摘要另行核对。

```powershell
$base = git rev-parse origin/master
$head = git rev-parse master
git merge-base --is-ancestor $base $head
if ($LASTEXITCODE -or $base -eq $head) { throw '请核对基线与目标提交' }
git log --oneline "$base..$head"
git diff --stat "$base..$head"
if (git log --format=%H "$base..$head" -- keystore local.properties app/build.gradle.kts) { throw '先复核签名和本机配置变更' }
$bundle = Join-Path $env:TEMP "BlitzWatch-$($head.Substring(0, 10)).bundle"
if (Test-Path -LiteralPath $bundle) { throw '目标文件已存在' }
git bundle create $bundle "$base..master"
if ($LASTEXITCODE) { throw '生成失败' }
git bundle verify $bundle
if ($LASTEXITCODE) { throw '包校验失败' }
$hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $bundle).Hash
@("BASE=$base", "HEAD=$head", "SHA256=$hash") | Set-Content -LiteralPath ([IO.Path]::ChangeExtension($bundle, 'txt')) -Encoding ascii
```
