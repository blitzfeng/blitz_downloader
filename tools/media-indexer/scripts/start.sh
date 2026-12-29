#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
test -x .venv/bin/blitz-media && test -f frontend/dist/index.html || {
  echo "请按 README.md 安装 Python 包并构建管理页" >&2
  exit 1
}
exec .venv/bin/blitz-media serve
