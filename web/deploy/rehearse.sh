#!/usr/bin/env bash
# 在临时目录内用独立 Unix 套接字演练，不触碰系统 Nginx 和公开端口。
set -euo pipefail
test "$(id -u)" != 0
test -f dist/index.html && test -f deploy/library.nginx
base=$(mktemp -d "$PWD/rehearsal.XXXXXXXX")
ln -s "$PWD/dist" "$base/library"
cd "$base"
nginx_test() { nginx -p "$base/" -c "$base/check.conf" -e stderr "$@"; }
cat > check.conf <<EOF
worker_processes 1;
pid $base/test.pid;
error_log stderr;
events { worker_connections 64; }
http {
  access_log off;
  client_body_temp_path $base/body;
  proxy_temp_path $base/proxy;
  fastcgi_temp_path $base/fast;
  uwsgi_temp_path $base/uwsgi;
  scgi_temp_path $base/scgi;
  server {
    listen unix:$base/ui.sock;
    include $base/active.inc;
    location / { proxy_pass http://127.0.0.1:5244; }
  }
}
EOF
sed "s|/var/www/blitz-web/current|$base|" ../deploy/library.nginx > active.inc
nginx_test -t
nginx_test
trap 'nginx_test -s quit' EXIT
probe() { curl --max-time 5 -sS --unix-socket "$base/ui.sock" "http://localhost$1" "${@:2}"; }
probe / > original
probe /library/ | cmp - library/index.html
test "$(probe /dav/ -o /dev/null -w '%{http_code}')" = 401
echo "独立入口可用，WebDAV 保持 401"
: > active.inc
nginx_test -t
nginx_test -s reload
for n in {1..25}; do
  sleep .2
  probe /library/ > after
  if cmp -s original after; then break; fi
done
cmp original after
probe / | cmp - original
test "$(probe /dav/ -o /dev/null -w '%{http_code}')" = 401
echo "撤下后首页和原入口内容一致，WebDAV 保持 401"
