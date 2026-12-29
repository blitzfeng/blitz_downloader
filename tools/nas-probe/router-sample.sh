#!/bin/sh
# 在华硕路由器上运行，只读采集整机负载和 WAN 累计计数。默认一小时后结束。
set -eu
export LC_ALL=C
count=${1:-1800}
case "$count" in ''|*[!0-9]*) exit 2;; esac
[ "$count" -ge 1 ] && [ "$count" -le 1800 ]
dev=$(nvram get wan0_ifname)
[ "$dev" = eth0 ]
echo 'time_utc8,cpu_pct,iowait_pct,available_mib,wan_tx_mbps,wan_rx_mbps'
i=0
while [ "$i" -le "$count" ]; do
    now=$(date '+%Y-%m-%dT%H:%M:%S')
    # 每个样本独立关闭文件，避免 BusyBox awk 管道缓存延迟落盘。
    raw=$(awk '
      $1=="cpu" { total=$2+$3+$4+$5+$6+$7+$8+$9; idle=$5; waitio=$6 }
      $1=="eth0:" { rx=$2; tx=$10 }
      $1=="MemAvailable:" { mem=$2 }
      FILENAME=="/proc/uptime" { up=$1 }
      END {printf "%.2f %.0f %.0f %.0f %.0f %.0f %.0f",up,total,idle,waitio,mem,tx,rx}
    ' /proc/stat /proc/net/dev /proc/meminfo /proc/uptime)
    if [ "$i" -gt 0 ]; then
        echo "$prev $raw" | awk -v stamp="$now" '{
            dt=$8-$1; ticks=$9-$2
            if (dt>0 && ticks>0 && $13>=$6 && $14>=$7)
               printf "%s,%.1f,%.1f,%.1f,%.3f,%.3f\n",stamp,100*(ticks-$10+$3-$11+$4)/ticks,100*($11-$4)/ticks,$12/1024,($13-$6)*8/1000000/dt,($14-$7)*8/1000000/dt
        }'
    fi
    prev=$raw
    i=$((i+1))
    if [ "$i" -le "$count" ]; then sleep 2; fi
done
