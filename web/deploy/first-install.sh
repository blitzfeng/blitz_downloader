#!/usr/bin/env bash
# 仅适用于首次接入。非 root 用户在已核对上传文件摘要的临时目录内运行。
set -euo pipefail
site=${1:?缺少网盘主机名}
expected=${2:?缺少上线前站点配置摘要}
[[ "$site" =~ ^[a-zA-Z0-9][a-zA-Z0-9.-]+$ && "$expected" =~ ^[a-f0-9]{64}$ ]]
conf="/etc/nginx/conf.d/$site.conf"
base=/var/www/blitz-web
backup=/var/backups/blitz-library
hash_file() { sudo sha256sum "$1" | cut -d' ' -f1; }
[[ -f "$conf" && ! -L "$conf" && "$(hash_file "$conf")" == "$expected" ]]
[[ ! -e "$base" && ! -e "$backup" ]]
anchor='    location = /api/public/init/setup { return 403; }'
[[ "$(sudo grep -Fxc "$anchor" "$conf")" == 1 ]]
if sudo grep -Fq '/library' "$conf"; then exit 1; fi
test -f dist/index.html
test -f deploy/library.nginx
sudo nginx -t
probe() { curl -fsS --max-time 8 --resolve "$site:443:127.0.0.1" "https://$site$1"; }
probe / > before.html
probe /library/ | cmp - before.html
dav() { test "$(curl -sS --max-time 8 --resolve "$site:443:127.0.0.1" -o /dev/null -w '%{http_code}' "https://$site/dav/")" = 401; }
dav
release=$(sha256sum dist/index.html | cut -c1-16)
dest="$base/releases/$release/library"
sudo install -d -m 0700 "$backup"
sudo cp -p "$conf" "$backup/site.before"
sudo install -d -m 0755 "$base" "$base/releases" "$base/releases/$release" "$dest" "$dest/assets"
sudo install -m 0644 deploy/library.nginx "$base/library.nginx"
sudo install -m 0644 dist/index.html "$dest/"
sudo install -m 0644 dist/assets/index-*.css dist/assets/index-*.js "$dest/assets/"
sudo ln -s "releases/$release" "$base/current"
sudo sed '/^    location = \/api\/public\/init\/setup { return 403; }$/a\    include /var/www/blitz-web/library.nginx;' "$conf" | sudo tee "$backup/site.after" >/dev/null
sudo grep -Fxq '    include /var/www/blitz-web/library.nginx;' "$backup/site.after"
sudo grep -Fv '    include /var/www/blitz-web/library.nginx;' "$backup/site.after" | sudo cmp - "$backup/site.before"
after=$(hash_file "$backup/site.after")
restore_on_failure() {
  if [[ "$(hash_file "$conf")" == "$after" ]]; then
    sudo cp -p "$backup/site.before" "$conf.blitz-tmp" &&
      sudo mv -T "$conf.blitz-tmp" "$conf" &&
      sudo nginx -t && sudo systemctl reload nginx
  fi
}
[[ ! -e "$conf.blitz-tmp" && "$(hash_file "$conf")" == "$expected" ]]
sudo cp -p "$backup/site.before" "$conf.blitz-tmp"
sudo cat "$backup/site.after" | sudo tee "$conf.blitz-tmp" >/dev/null
[[ "$(hash_file "$conf.blitz-tmp")" == "$after" ]]
trap restore_on_failure EXIT
sudo mv -T "$conf.blitz-tmp" "$conf"
sudo nginx -t
sudo systemctl reload nginx
sleep 1
probe / | cmp - before.html
dav
for file in dist/index.html dist/assets/index-*.css dist/assets/index-*.js; do
  probe "/library/${file#dist/}" | cmp - "$file"
done
probe /library/ | cmp - dist/index.html
trap - EXIT
echo "release=$release config=$after"
