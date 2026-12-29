"""按 1.6 验证包的 UTC+8 组别时间，汇总来自路由器的两秒采样。"""
import csv
import datetime as dt
import re
import statistics
import sys

def summarize(samples, report):
    rows = [(dt.datetime.fromisoformat(r["time_utc8"]), r) for r in csv.DictReader(samples)]
    pattern = r"^([1248]) 路 · (\d\d:\d\d:\d\d) · [\d.,]+ MiB / ([\d.,]+) 秒"
    for lanes, start, seconds in re.findall(pattern, report, flags=re.MULTILINE):
        duration = dt.timedelta(seconds=float(seconds.replace(",", ".")))
        groups = []
        for date in sorted({t.date() for t, _ in rows}):
            begin = dt.datetime.combine(date, dt.time.fromisoformat(start))
            # 每个计数差覆盖上一时间戳到本行，排除跨组采样。
            subset = [r for (prev, _), (now, r) in zip(rows, rows[1:])
                      if begin <= prev < now <= begin + duration and (now-prev).total_seconds() <= 4]
            if subset:
                groups.append(subset)
        if len(groups) != 1:
            yield f"{lanes} 路 · 无法唯一匹配采样时间"
            continue
        group = groups[0]
        cpu = [float(r["cpu_pct"]) for r in group]
        wait = [float(r["iowait_pct"]) for r in group]
        ram = [float(r["available_mib"]) for r in group]
        tx = [float(r["wan_tx_mbps"]) for r in group]
        yield (f"{lanes} 路 · {len(group)} 个窗口 · CPU 均值 {statistics.mean(cpu):.1f}% "
               f"峰值 {max(cpu):.1f}% · I/O 等待均值 {statistics.mean(wait):.1f}% · "
               f"最低可用内存 {min(ram):.1f} MiB · WAN 总上行均值 {statistics.mean(tx):.2f} Mbps")

if __name__ == "__main__":
    with open(sys.argv[1], encoding="utf-8") as samples:
        for line in summarize(samples, sys.stdin.read()):
            print(line)
