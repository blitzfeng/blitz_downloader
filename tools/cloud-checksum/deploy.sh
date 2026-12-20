#!/usr/bin/env bash
# 只接入网盘站点。安装与回退均要求当前配置与预期逐字节相同。
set -euo pipefail
action=${1:?install 或 rollback}
site=${2:?站点名}
expected=${3:?配置摘要}
[[ "$site" =~ ^[a-z0-9][a-z0-9.-]+$ && "$expected" =~ ^[a-f0-9]{64}$ ]]
conf="/etc/nginx/conf.d/$site.conf"
base=/opt/blitz-checksum
backup=/var/backups/blitz-checksum
hash_file() { sudo sha256sum "$1" | cut -d' ' -f1; }
[[ -f "$conf" && ! -L "$conf" && "$(hash_file "$conf")" == "$expected" && ! -e "$conf.blitz-tmp" ]]
sudo nginx -t
swap_site() {
  sudo cp -p "$conf" "$conf.blitz-tmp"
  sudo cat "$1" | sudo tee "$conf.blitz-tmp" >/dev/null
  sudo cmp "$conf.blitz-tmp" "$1"
  [[ "$(hash_file "$conf")" == "$2" ]]
  sudo mv -T "$conf.blitz-tmp" "$conf"
  sudo nginx -t
  sudo systemctl reload nginx
}
rollback() {
  sudo cmp "$conf" "$backup/site.after"
  swap_site "$backup/site.before" "$after"
  sudo systemctl disable --now blitz-checksum.socket
  sudo systemctl stop blitz-checksum.service
}
if [[ "$action" == rollback ]]; then after="$expected"; rollback; exit; fi
[[ "$action" == install ]]
for path in "$backup" "$base" /etc/systemd/system/blitz-checksum.{service,socket} /run/blitz-checksum.sock; do
  sudo test ! -e "$path"
done
anchor='    include /var/www/blitz-web/library.nginx;'
[[ "$(sudo grep -Fxc "$anchor" "$conf")" == 1 ]]
if sudo grep -Fq 'blitz-checksum' "$conf"; then exit 1; fi
probe() { curl -sS --max-time 10 --resolve "$site:443:127.0.0.1" "https://$site$1" "${@:2}"; }
baseline() {
  probe / -f | sha256sum
  probe /library/ -f | sha256sum
  probe /dav/ -o /dev/null -w '%{http_code}\n'
  probe /api/public/settings -o /dev/null -w '%{http_code}\n'
  sudo systemctl show -p MainPID --value nginx openlist
}
before=$(baseline)
[[ "$(probe /dav/ -o /dev/null -w '%{http_code}')" == 401 ]]
# 仅读取本地驱动映射及唯一受限备份账号名，配置中只留下账号名摘要。
account=$(sudo python3 -I -B - <<'PY'
import json, os, sqlite3, hashlib
os.chdir('/var/lib/openlist')
config=json.load(open('config.json'))['database']
db=sqlite3.connect('file:'+config['db_file']+'?mode=ro',uri=True)
rows=db.execute("SELECT mount_path,driver,addition FROM x_storages WHERE disabled=0").fetchall()
assert len(rows)==1 and rows[0][:2]==('/', 'Local') and json.loads(rows[0][2])['root_folder_path']=='/data/blitz'
users=db.execute("SELECT username FROM x_users WHERE base_path='/BlitzDownloader' AND permission=776 AND role=0 AND disabled=0").fetchall()
assert len(users)==1
print(hashlib.sha256(users[0][0].encode()).hexdigest())
PY
)
[[ "$account" =~ ^[a-f0-9]{64}$ ]]
sudo install -d -m 0700 "$backup"
sudo cp -p "$conf" "$backup/site.before"
sudo sed '/^    include \/var\/www\/blitz-web\/library.nginx;$/a\    include /opt/blitz-checksum/checksum.nginx;' "$conf" | sudo tee "$backup/site.after" >/dev/null
sudo grep -Fxq '    include /opt/blitz-checksum/checksum.nginx;' "$backup/site.after"
sudo grep -Fv '    include /opt/blitz-checksum/checksum.nginx;' "$backup/site.after" | sudo cmp - "$backup/site.before"
after=$(hash_file "$backup/site.after")
sudo install -d -m 0755 "$base"
sudo install -m 0644 checksum.py checksum.nginx deploy.sh "$base/"
printf 'BLITZ_ACCOUNT=%s\n' "$account" | sudo install -m 0600 /dev/stdin "$base/account.env"
sudo install -m 0644 blitz-checksum.socket blitz-checksum.service /etc/systemd/system/
on_error() {
  if [[ "$(hash_file "$conf")" == "$after" ]]; then rollback
  elif [[ "$(hash_file "$conf")" == "$expected" ]]; then
    sudo systemctl disable --now blitz-checksum.socket
    sudo systemctl stop blitz-checksum.service
  fi
}
trap on_error EXIT
sudo systemctl daemon-reload
sudo systemctl enable --now blitz-checksum.socket
endpoint=/dav/.blitz-sha256-v1
[[ "$(sudo curl -sSI --max-time 5 --unix-socket /run/blitz-checksum.sock "http://localhost$endpoint" -o /dev/null -w '%{http_code}')" == 204 ]]
swap_site "$backup/site.after" "$expected"
sleep 1
[[ "$(probe "$endpoint" -I -o /dev/null -w '%{http_code}')" == 204 ]]
[[ "$(probe "$endpoint" -H 'Content-Type: application/json' -d '["v1/demo/versions/test/catalog.json"]' -o /dev/null -w '%{http_code}')" == 403 ]]
[[ "$(baseline)" == "$before" ]]
sudo systemctl is-active openlist nginx blitz-checksum.socket blitz-checksum.service
trap - EXIT
echo "installed $after"
