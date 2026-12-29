#!/bin/bash
# macOS 只读挂载原件，独立挂载 .blitz。密码由系统询问。
set -eu
if [[ $# != 3 || ! $1 =~ ^[A-Za-z0-9._-]+$ || ! $2 =~ ^[A-Za-z0-9.-]+$ || ! $3 =~ ^[A-Za-z0-9._-]+$ ]]; then
  echo '用法：mount-shares.sh SMB账号 主机 卷名' >&2
  exit 2
fi
cd "$(dirname "$0")/.."
base="$HOME/.blitz-media-mounts"
umask 077
mkdir -p "$base"
for name in Media Collections BlitzIndex; do
  path="$base/$name"
  [[ ! -L "$path" ]] || exit 1
  mkdir -p "$path"
  if /sbin/mount | grep -Fq " on $path ("; then
    echo "$name 已挂载，保留原有设置"
    continue
  fi
  [[ -z "$(ls -A "$path")" ]] || exit 1
  share=$name
  flags=nobrowse,noexec,nosuid,nodev,soft
  if [[ $name != BlitzIndex ]]; then
    flags="ro,$flags"
    share="${name}%20%28at%20${3}%29"
  fi
  /sbin/mount_smbfs -o "$flags" "//$1@$2/$share" "$path"
done
.venv/bin/blitz-media status | .venv/bin/python -c '
import sys,json
sources=json.load(sys.stdin)["sources"]
for name,job in sources.items():
    print(name, "已连接" if job["online"] else "请核对绑定与只读状态")
sys.exit(0 if all(x["online"] for x in sources.values()) else 1)
'
