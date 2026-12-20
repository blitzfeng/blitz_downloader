#!/usr/bin/env bash
# 仅使用合成数据和独立 Nginx，退出时关闭临时实例。
set -euo pipefail
test "$(id -u)" != 0
python3 -B -m unittest -v
systemd-analyze verify "$PWD/blitz-checksum.service" "$PWD/blitz-checksum.socket"
dir=$(mktemp -d "$PWD/check.XXXXXXXX")
sed "s|/run/blitz-checksum.sock|$dir/helper.sock|" checksum.nginx > "$dir/route"
cat > "$dir/nginx.conf" <<NGINX
worker_processes 1;
pid $dir/test.pid;
error_log stderr;
events { worker_connections 64; }
http {
  access_log off;
  client_body_temp_path $dir/body;
  proxy_temp_path $dir/proxy;
  fastcgi_temp_path $dir/fast;
  uwsgi_temp_path $dir/uwsgi;
  scgi_temp_path $dir/scgi;
  server {
    listen unix:$dir/test.sock;
    include $dir/route;
    location / { return 418; }
  }
}
NGINX
nginx_test() { nginx -p "$dir/" -c "$dir/nginx.conf" -e stderr "$@"; }
python3 -B - "$dir" <<'PY' &
import sys
from test_checksum import *
root = Path(sys.argv[1])
(root / OTHER).parent.mkdir(parents=True)
(root / OTHER).write_bytes(b"data")
dav = socketserver.TCPServer(("127.0.0.1",0),LocalDav)
threading.Thread(target=dav.serve_forever,daemon=True).start()
with cs.Server(str(root/"helper.sock"),cs.Handler) as server:
    server.checksums = cs.Checksums(root,USER,dav.server_address[1])
    server.serve_forever()
PY
helper=$!
trap 'kill "$helper" || true; if [ -s "$dir/test.pid" ]; then nginx_test -s quit; fi' EXIT
for n in {1..30}; do [ ! -S "$dir/helper.sock" ] || break; sleep .1; done
nginx_test -t
nginx_test
probe() { curl -sS --max-time 8 --unix-socket "$dir/test.sock" "http://localhost/dav/.blitz-sha256-v1" "$@"; }
payload='["v1/demo/versions/v1/database.enc"]'
test "$(probe -I -o /dev/null -w '%{http_code}')" = 204
test "$(probe -H 'Content-Type: application/json' -d "$payload" -o /dev/null -w '%{http_code}')" = 403
probe -f -u fixture:synthetic -H 'Content-Type: application/json' -d "$payload" | grep -q "$(printf data | sha256sum | cut -d' ' -f1)"
: > "$dir/route"
nginx_test -s reload
for n in {1..30}; do sleep .2; if [ "$(probe -I -o /dev/null -w '%{http_code}')" = 418 ]; then echo "已验证独立 Nginx 校验与回退"; exit 0; fi; done
exit 1
