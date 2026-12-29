<script setup>
import { measure, duration } from "./progress.js";
const sample = measure();
import { ref, computed, onMounted, onUnmounted, watch } from "vue";
import {
  Layers,
  LayoutDashboard,
  FolderOpen,
  ListChecks,
  ImageOff,
  Copy,
  CalendarClock,
  Settings,
  ScanLine,
  Database,
} from "@lucide/vue";
const tabs = [
  ["概览", LayoutDashboard],
  ["来源", FolderOpen],
  ["任务", ListChecks],
  ["预览失败", ImageOff],
  ["疑似重复", Copy],
  ["计划", CalendarClock],
  ["设置", Settings],
];
const labels = { Media: "普通媒体", Collections: "自制合集" };
const fields = {
  new: "新增",
  updated: "更新",
  reused: "复用",
  missing: "缺失",
  skipped: "跳过",
  failed: "失败",
};
const tab = ref(0),
  source = ref("Media"),
  data = ref({}),
  page = ref(0),
  error = ref(""),
  when = ref("02:00"),
  audience = ref(false),
  atomic = ref(false);
const job = computed(() => data.value.sources?.[source.value] || {});
const stats = ref(null);
const report = computed(() => job.value.report);
const running = computed(() => job.value.state === "运行中");
const list = computed(() => (tab.value === 3 ? "errors" : "duplicates"));
const bytes = (n) =>
  n > 1048576
    ? (n / 1048576).toFixed(1) + " MiB"
    : (n / 1024).toFixed(1) + " KiB";
let timer,
  seq = 0;
async function refresh() {
  const request = ++seq;
  try {
    const response = await fetch(
      "/api/status?source=" + source.value + "&page=" + page.value,
    );
    if (!response.ok) throw Error();
    const value = await response.json();
    if (request === seq) {
      data.value = value;
      stats.value = sample(source.value, job.value);
    }
  } catch {
    error.value = "无法连接管理器，请检查本机服务";
  }
}
async function send(action, options = {}) {
  error.value = "";
  try {
    const res = await fetch("/api/command", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Blitz-Token": data.value.token,
      },
      body: JSON.stringify({ action, source: source.value, ...options }),
    });
    const result = await res.json();
    if (!res.ok) error.value = result.detail;
  } catch {
    error.value = "请求中断，请复查任务状态";
  }
  await refresh();
}
watch([tab, source], () => {
  page.value = 0;
  error.value = "";
  audience.value = atomic.value = false;
});
watch([source, page], refresh);
onMounted(() => {
  refresh();
  timer = setInterval(refresh, 1800);
});
onUnmounted(() => clearInterval(timer));
</script>
<template>
  <aside>
    <strong><Layers /> Blitz Media</strong>
    <nav>
      <button
        v-for="([name, icon], i) in tabs"
        :key="name"
        :class="{ active: tab === i }"
        @click="tab = i"
      >
        <component :is="icon" />{{ name }}
      </button>
    </nav>
    <small>本机管理 · Mac mini</small>
  </aside>
  <main>
    <header>
      <h1>{{ tabs[tab][0] }}</h1>
      <select aria-label="媒体来源" v-model="source">
        <option v-for="(name, id) in labels" :key="id" :value="id">
          {{ name }}
        </option>
      </select>
    </header>
    <p v-if="error || job.message" role="alert">{{ error || job.message }}</p>
    <section v-if="tab <= 2" class="banner">
      <div class="row">
        <Database /><b>{{ source }}</b
        ><span>{{ job.online ? "已挂载" : "未连接" }}</span>
      </div>
      <h2>
        {{ job.state || "等待首次盘点" }}
        <small v-if="running">{{ job.stage }}</small>
      </h2>
      <p v-if="!job.online">
        请在访达连接共享盘，再用命令行登记卷根。<code
          >blitz-media bind --root /Volumes/共享名</code
        >
      </p>
      <p v-else>
        {{
          job.enabled
            ? "已启用索引发布，原件保持只读。"
            : "盘点只统计文件，不会写入共享盘。"
        }}
      </p>
      <template v-if="stats && running">
        <p>
          {{ stats.bytes ? "文件指纹" : "生成预览" }} ·
          {{ ((stats.done / stats.total) * 100).toFixed(1) }}%
          <template v-if="stats.bytes">
            · {{ (stats.done / 2 ** 30).toFixed(2) }} / {{ (stats.total / 2 ** 30).toFixed(2) }} GiB
          </template>
        </p>
        <div class="row" v-if="stats.rate">
          <b>{{ stats.bytes ? bytes(stats.rate) + "/秒" : (stats.rate * 60).toFixed(1) + " 项/分钟" }}</b>
          <span>本阶段预计剩余 {{ duration(stats.eta) }}</span>
        </div>
        <small v-else>等待进度更新，正在估算处理速度…</small>
      </template>
      <p v-if="job.restoredFiles">已复用 {{ job.restoredFiles }} 个文件的断点</p>
      <progress
        v-if="running"
        :aria-label="job.stage"
        :value="stats?.done ?? null"
        :max="stats?.total || 1"
      />
      <div class="row" v-if="running || job.state === '已暂停' || job.resumable">
        <span>{{ job.done || 0 }} / {{ job.total || "—" }}</span
        ><button :disabled="!running && !job.online" @click="send(running ? 'pause' : 'resume')">
          {{ running ? "暂停" : "恢复" }}</button
        ><button @click="send('cancel')">取消任务</button>
      </div>
      <div class="row" v-else>
        <button
          class="primary"
          :disabled="!job.online"
          @click="send('inventory')"
        >
          <ScanLine />只读盘点</button
        ><button v-if="!job.enabled" @click="tab = 6">发布设置</button
        ><template v-else
          ><button @click="send('incremental')">增量扫描</button
          ><button @click="send('full')">全量核对</button></template
        >
      </div>
    </section>
    <template v-if="tab <= 2">
      <div class="metrics">
        <section
          v-for="(v, k) in {
            媒体文件: report?.count,
            原件容量: report && bytes(report.bytes),
            预览估算: report && bytes(report.estimatedBytes),
          }"
          :key="k"
        >
          <small>{{ k }}</small>
          <h2>{{ v ?? "—" }}</h2>
        </section>
      </div>
      <section>
        <h3>发布位置</h3>
        <code>{{ job.output }}</code>
        <p>最近版本　{{ job.revision || "尚未发布" }}</p>
        <div class="row" v-if="job.counts">
          <span v-for="(label, key) in fields" :key="key"
            >{{ label }} {{ job.counts[key] }}</span
          >
        </div>
      </section>
      <section v-if="report">
        <h3>盘点明细</h3>
        <p>
          最大深度 {{ report.depth }}　跳过 {{ report.skipped }}　失败
          {{ report.failed }}
        </p>
        <p v-for="(v, k) in report.groups" :key="k">
          {{ k }}　{{ v.count }} 项 · {{ bytes(v.bytes) }}
        </p>
        <p v-for="(w, i) in report.warnings" :key="i">{{ w.join(" · ") }}</p>
      </section>
    </template>
    <section v-else-if="tab <= 4">
      <h3>{{ tabs[tab][0] }} · {{ job[list + "Total"] || 0 }}</h3>
      <p>
        {{
          tab === 3
            ? "重试仅重新解码失败的预览。"
            : "内容相同的文件会保留各自的路径。"
        }}
      </p>
      <div class="line" v-for="(group, i) in job[list]" :key="i">
        <span>{{ group.join(" · ") }}</span
        ><button v-if="tab === 3" @click="send('retry', { item: group[0] })">
          重试
        </button>
      </div>
      <div class="row">
        <button :disabled="!page" @click="page--">上一页</button>{{ page + 1
        }}<button
          :disabled="(page + 1) * 10 >= job[list + 'Total']"
          @click="page++"
        >
          下一页
        </button>
      </div>
    </section>
    <section v-else-if="tab === 5">
      <h3>每日增量扫描</h3>
      <p>本机时间 · 管理器运行时生效，错过不补跑。</p>
      <p>下次执行　{{ job.schedule?.next || "未启用" }}</p>
      <p v-if="job.schedule?.last">
        {{ job.schedule.last }} · {{ job.schedule.result }}
      </p>
      <div class="row">
        <input type="time" aria-label="执行时间" v-model="when" /><button
          class="primary"
          :disabled="!job.enabled || !when"
          @click="send('schedule', { time: when })"
        >
          保存计划</button
        ><button @click="send('schedule')">关闭计划</button>
      </div>
    </section>
    <template v-else
      ><section>
        <h3>发布授权 · {{ labels[source] }}</h3>
        <p v-if="job.enabled">已启用 · {{ job.output }}</p>
        <template v-else
          ><label
            ><input type="checkbox" v-model="audience" />
            已核对索引和缩略图仅向相应受众开放</label
          ><label
            ><input type="checkbox" v-model="atomic" />
            已验证共享盘支持同目录原子替换</label
          >
          <button
            class="primary"
            :disabled="!job.online || !audience || !atomic"
            @click="
              send('enable', {
                audience_checked: audience,
                atomic_checked: atomic,
              })
            "
          >
            启用发布
          </button></template
        >
      </section>
      <section>
        <h3>运行环境</h3>
        <p v-for="(ok, name) in data.dependencies" :key="name">
          {{ name }}　{{ ok ? "可用" : "请安装后重启管理器" }}
        </p>
      </section></template
    >
  </main>
</template>
