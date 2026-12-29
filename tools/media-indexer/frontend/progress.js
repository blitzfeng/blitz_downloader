// 以进度变化计算有效处理速度。旧服务只在文件完成时上报。
export function measure() {
  let samples = [], previous;
  return (source, job, now = performance.now()) => {
    const bytes = job.stage === "探测";
    const total = bytes ? job.totalBytes : job.total;
    const done = bytes
      ? (job.hashedBytes || 0) + (job.currentBytes || 0)
      : job.done || 0;
    const key = [source, job.state, job.stage, total, job.action].join("/");
    if (key !== previous || done < samples.at(-1)?.done ||
        now - samples.at(-1)?.now > 30000) samples = [];
    previous = key;
    if (job.state !== "运行中" || !total || (!bytes && job.stage !== "预览"))
      return null;
    samples.push({ now, done });
    while (samples.length > 2 && now - samples[1].now >= 90000) samples.shift();
    const seconds = (now - samples[0].now) / 1000;
    const rate = seconds >= 5 ? (done - samples[0].done) / seconds : 0;
    return {
      done, total, bytes, rate,
      eta: rate ? Math.max(0, Math.ceil((total - done) / rate)) : null,
    };
  };
}

export function duration(seconds) {
  if (seconds < 60) return seconds + " 秒";
  const minutes = Math.ceil(seconds / 60);
  if (minutes < 60) return minutes + " 分钟";
  return Math.floor(minutes / 60) + " 小时 " + (minutes % 60) + " 分钟";
}
