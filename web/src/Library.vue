<script setup lang="ts">
import { computed, ref, reactive, nextTick, onMounted, onUnmounted, watch } from 'vue'
import {
  Zap,
  ArrowLeft,
  ArrowUp,
  ArrowDown,
  Play,
  CirclePlay,
  Bookmark,
  Heart,
  Cloud,
  Search,
  ChevronDown,
  RefreshCw,
  LayoutGrid,
  List,
  Tags,
  SlidersHorizontal,
  Images,
  Menu,
  X,
  ArrowDownWideNarrow,
  LogOut,
  FolderOpen,
  Download,
} from '@lucide/vue'
import { cover, date, defaults, likes, published, select, title, type Edition, type Item } from './catalog'
import { useDownload } from './media'
import Thumb from './Thumb.vue'
import Detail from './Detail.vue'

import { homeMode } from './openlist'
const sourceTitle = (key: string) => (key === 'Collections' ? '自制合集' : '本地媒体')

const props = defineProps<{
  edition: Edition
  account: string
  pending: boolean
  libraries: string[]
  warning: string
  revision: number
}>()
const emit = defineEmits<{ refresh: [library?: string]; logout: [] }>()
const collections = props.edition.data.libraryId === 'Collections' && homeMode
const groupName = homeMode ? (collections ? '合集' : '文件夹') : '作者'
const data = computed(() => props.edition.data)
const f = reactive(defaults())
if (collections) f.sort = 'order'
const results = computed(() => select(data.value, f))
const sections = [
  { label: '我的收藏', flag: 'collected', icon: Bookmark },
  { label: '我的点赞', flag: 'liked', icon: Heart },
  { label: '仅云端', flag: 'cloudOnly', icon: Cloud },
] as const
const types = [
  ['', '全部'],
  ['video', '视频'],
  ['image', homeMode ? '图片' : '图集'],
]
const list = ref(false)
const accountOpen = ref(false)
const menu = ref(false)
const expanded = ref(false)
const filtering = ref(false)
const authorText = ref('')
const tagText = ref('')
const allAuthors = ref(false)
const authors = computed(() => {
  const counts = new Map<string, number>()
  for (const i of data.value.items) counts.set(i.authorKey, (counts.get(i.authorKey) || 0) + 1)
  const names = new Set<string>()
  const duplicates = new Set<string>()
  for (const a of data.value.authors) {
    if (names.has(a.name)) duplicates.add(a.name)
    names.add(a.name)
  }
  return data.value.authors
    .filter((a) => counts.has(a.key))
    .map((a) => ({
      ...a,
      count: counts.get(a.key)!,
      label: (a.name || '未知作者') + (duplicates.has(a.name) ? ' · ' + a.key.slice(-5) : ''),
    }))
    .sort((a, b) => b.count - a.count)
})
const authorMap = computed(() => new Map(authors.value.map((a) => [a.key, a.label])))
const visibleAuthors = computed(() =>
  allAuthors.value
    ? authors.value.filter((a) => a.label.toLowerCase().includes(authorText.value.trim().toLowerCase()))
    : authors.value.slice(0, 5),
)
const tags = computed(() => {
  const used = new Set(data.value.items.flatMap((i) => i.tagKeys))
  return data.value.tags.filter((t) => used.has(t.key))
})
const visibleTags = computed(() =>
  expanded.value
    ? tags.value.filter((t) => t.name.toLowerCase().includes(tagText.value.toLowerCase()))
    : tags.value.filter((t, n) => n < 6 || f.tags.includes(t.key)),
)
function chooseAuthor(key: string) {
  f.author = f.author === key ? '' : key
  menu.value = false
}
function toggleTag(k: string) {
  f.tags = f.tags.includes(k) ? f.tags.filter((t) => t !== k) : [...f.tags, k]
}
function reset(all = false) {
  Object.assign(f, defaults(), all ? {} : { type: f.type, sort: f.sort })
  if (all && collections) f.sort = 'order'
  authorText.value = ''
  tagText.value = ''
  expanded.value = filtering.value = menu.value = false
}
const limit = ref(60)
const more = ref<HTMLElement>()
const position = ref(-1)
const current = computed(() => results.value[position.value])
let scroll = 0
let observer: IntersectionObserver
let focus: HTMLElement | null = null
watch(f, () => {
  limit.value = 60
  window.scrollTo(0, 0)
})
watch(data, () => {
  if (!authorMap.value.has(f.author)) f.author = ''
  const keys = new Set(tags.value.map((t) => t.key))
  f.tags = f.tags.filter((k) => keys.has(k))
})
function display(i: number) {
  if (i < 0 || i >= results.value.length) return
  if (!current.value) {
    scroll = window.scrollY
    focus = document.activeElement as HTMLElement
    history.pushState({ detail: true }, '')
  }
  position.value = i
  window.scrollTo(0, 0)
}
function back() {
  if (!current.value) return
  position.value = -1
  nextTick(() => {
    window.scrollTo(0, scroll)
    focus?.focus({ preventScroll: true })
  })
}
function close() {
  if (history.state?.detail) history.back()
  else back()
}
function keydown(e: KeyboardEvent) {
  if (e.key === 'Escape' && !current.value) menu.value = filtering.value = accountOpen.value = false
}
onMounted(() => {
  history.scrollRestoration = 'manual'
  window.addEventListener('popstate', back)
  window.addEventListener('keydown', keydown)
  observer = new IntersectionObserver(
    (entries) => {
      if (!current.value && entries.some((e) => e.isIntersecting) && limit.value < results.value.length)
        limit.value += 60
    },
    { rootMargin: '400px' },
  )
  observer.observe(more.value!)
})
onUnmounted(() => {
  observer.disconnect()
  window.removeEventListener('popstate', back)
  window.removeEventListener('keydown', keydown)
  history.scrollRestoration = 'auto'
})
function initial(name?: string) {
  return Array.from(name || '未')[0].toUpperCase()
}
function author(i: Item) {
  return authorMap.value.get(i.authorKey) || '未知作者'
}
function download(i: Item) {
  const m = i.members[0]
  void save(m, title(i), (msg) => {
    notice.value = msg
  })
}
const save = useDownload()
const notice = ref('')
function toggleSection(flag: (typeof sections)[number]['flag']) {
  f[flag] = !f[flag]
  menu.value = false
}
function expandTags() {
  expanded.value = !expanded.value
  tagText.value = ''
}
</script>

<template>
  <div v-show="!current" class="home">
    <button v-if="menu" aria-label="关闭侧栏" class="scrim" @click="menu = false"></button>
    <aside class="sidebar" :class="{ open: menu }">
      <div class="brand">
        <span><Zap /></span>Blitz
      </div>
      <nav>
        <button
          :class="{ selected: !f.collected && !f.liked && !f.cloudOnly && !f.author }"
          @click="reset(true)"
        >
          <CirclePlay />全部作品<small>{{ data.items.length.toLocaleString() }}</small>
        </button>
        <template v-if="homeMode">
          <button
            v-for="id in libraries"
            :key="id"
            :class="{ selected: id === data.libraryId }"
            :disabled="pending"
            @click="emit('refresh', id)"
          >
            <component :is="id === 'Collections' ? Play : FolderOpen" />{{ sourceTitle(id) }}
          </button>
        </template>
        <button
          v-for="s in homeMode ? [] : sections"
          :key="s.flag"
          :aria-pressed="f[s.flag]"
          @click="toggleSection(s.flag)"
        >
          <component :is="s.icon" />{{ s.label }}
        </button>
      </nav>
      <div class="author-heading">
        {{ groupName
        }}<button :title="'搜索' + groupName" @click="allAuthors = !allAuthors"><Search /></button>
      </div>
      <input
        v-if="allAuthors"
        class="author-search"
        v-model="authorText"
        :placeholder="'搜索' + groupName"
        :aria-label="'搜索' + groupName"
      />
      <div class="authors">
        <button
          v-for="a in visibleAuthors"
          :key="a.key"
          :aria-pressed="f.author === a.key"
          @click="chooseAuthor(a.key)"
        >
          <span class="avatar">{{ initial(a.label) }}</span
          ><span class="ellipsis">{{ a.label }}</span
          ><small>{{ a.count }}</small>
        </button>
        <button class="accent" v-if="authors.length > 5" @click="allAuthors = !allAuthors">
          {{ allAuthors ? '收起' : '查看全部' + groupName + ' ›' }}
        </button>
      </div>
      <slot />
      <div class="account">
        <button @click="accountOpen = !accountOpen" :aria-expanded="accountOpen">
          <span class="avatar">{{ initial(account) }}</span
          ><b class="ellipsis">{{ account }}</b
          ><ChevronDown />
        </button>
        <div v-if="accountOpen" class="account-menu">
          <select
            v-if="!homeMode && libraries.length > 1"
            :value="data.libraryId"
            :disabled="pending"
            aria-label="备份库"
            @change="emit('refresh', ($event.target as HTMLSelectElement).value)"
          >
            <option v-for="id in libraries" :key="id">{{ id }}</option>
          </select>
          <a href="/"><FolderOpen />文件管理</a>
          <button @click="emit('logout')"><LogOut />退出登录</button>
        </div>
      </div>
    </aside>
    <main class="browse">
      <header class="top">
        <button class="mobile" aria-label="打开侧栏" @click="menu = true"><Menu /></button>
        <h1>{{ homeMode ? '家庭媒体库' : '媒体库' }}</h1>
        <label class="search"
          ><Search /><input
            type="search"
            v-model="f.query"
            :placeholder="'搜索作品、' + groupName"
            :aria-label="'搜索作品、' + groupName"
        /></label>
        <button
          class="sync"
          :title="homeMode ? '刷新索引' : '刷新备份'"
          :disabled="pending"
          @click="emit('refresh')"
        >
          <RefreshCw :class="{ spin: pending }" /><span
            >{{ homeMode ? '更新于' : '备份于' }} {{ date(edition.time) }}<br /><template v-if="!homeMode"
              >第 {{ edition.sequence }} 版 ·</template
            >
            {{ data.items.length }} 部作品</span
          >
        </button>
      </header>
      <div v-if="warning || notice" role="status" class="notice">
        {{ warning || notice }}<button v-if="notice" @click="notice = ''"><X /></button>
      </div>
      <div class="toolbar">
        <button
          v-for="[key, text] in types"
          :key="key"
          class="tab"
          :aria-current="f.type === key"
          @click="f.type = key"
        >
          {{ text }}
        </button>
        <label class="sort"
          ><ArrowDownWideNarrow /><select aria-label="排序" v-model="f.sort">
            <option v-if="homeMode" value="order">{{ collections ? '合集顺序' : '目录顺序' }}</option>
            <option value="downloadedAtMs">{{ homeMode ? '修改时间 ↓' : '下载时间 ↓' }}</option>
            <option v-if="!homeMode" value="publishedAtSec">发布时间 ↓</option>
            <option v-if="!homeMode" value="diggCount">点赞数 ↓</option>
          </select></label
        >
        <button title="网格视图" class="view" :aria-pressed="!list" @click="list = false">
          <LayoutGrid />
        </button>
        <button title="列表视图" class="view" :aria-pressed="list" @click="list = true"><List /></button>
      </div>
      <div v-if="!homeMode" class="chips">
        <Tags /><button class="chip" :aria-pressed="!f.tags.length" @click="f.tags = []">全部标签</button>
        <button
          class="chip"
          v-for="t in visibleTags"
          :key="t.key"
          :aria-pressed="f.tags.includes(t.key)"
          @click="toggleTag(t.key)"
        >
          {{ t.name }}
        </button>
        <button v-if="tags.length > 6" class="chip" @click="expandTags">
          {{ expanded ? '收起' : '更多' }}<ChevronDown />
        </button>
        <input v-if="expanded" placeholder="搜索标签" v-model="tagText" />
        <button class="filter" @click="filtering = !filtering" :aria-expanded="filtering">
          <SlidersHorizontal />筛选
        </button>
      </div>
      <div v-if="filtering" class="filters">
        <b>多标签</b><button class="chip" :aria-pressed="!f.any" @click="f.any = false">同时满足</button>
        <button class="chip" :aria-pressed="f.any" @click="f.any = true">满足任一</button>
        <label v-for="s in homeMode ? [] : sections" :key="s.flag"
          ><input type="checkbox" v-model="f[s.flag]" />{{ s.label }}</label
        >
        <button class="accent" @click="reset()">清空筛选</button>
      </div>
      <div
        v-if="f.author || f.liked || f.collected || f.cloudOnly || f.tags.length || f.query"
        class="criteria"
      >
        <button v-if="f.author" class="chip" @click="f.author = ''">
          {{ authorMap.get(f.author) }}<X />
        </button>
        <template v-for="s in homeMode ? [] : sections" :key="s.flag"
          ><button v-if="f[s.flag]" class="chip" @click="f[s.flag] = false">{{ s.label }}<X /></button
        ></template>
        <button v-if="f.tags.length > 1" @click="f.any = !f.any">
          {{ f.any ? '满足任一' : '同时满足' }}
        </button>
        {{ results.length }} 部作品<button class="accent" @click="reset()">清空筛选</button>
      </div>
      <div class="grid" :class="{ rows: list }" :key="revision">
        <article
          class="card"
          v-for="(item, n) in results.slice(0, limit)"
          :key="item.id"
          :data-work="item.id"
        >
          <button class="card-open" @click="display(n)" :disabled="pending">
            <Thumb :file="cover(item)">
              <span v-if="item.type === 'image'" class="badge photos"
                ><Images />{{ item.members.filter((m) => m.role === 'image').length }}</span
              >
              <span v-else class="badge video"><Play fill="currentColor" /></span>
              <span v-if="item.cloudOnly" class="badge cloud"><Cloud />仅云端</span>
              <span class="hover-play"
                ><component :is="item.type === 'image' ? Images : Play" fill="currentColor"
              /></span>
            </Thumb>
            <span class="metadata">
              <b class="ellipsis">{{ title(item) }}</b>
              <span class="byline"
                ><span class="avatar">{{ initial(author(item)) }}</span
                ><span class="ellipsis">{{ author(item) }}</span>
                <template v-if="!homeMode"
                  ><Heart :class="{ liked: item.liked }" />{{ likes(item) }}</template
                ></span
              >
              <small>{{ published(item) }}</small>
            </span>
          </button>
          <button v-if="item.type === 'video'" class="quick" title="下载原视频" @click="download(item)">
            <Download />
          </button>
        </article>
      </div>
      <p class="empty" v-if="!results.length">
        {{ data.items.length ? '没有符合条件的作品' : '此版本没有作品' }}
      </p>
      <div ref="more"></div>
    </main>
  </div>
  <div v-if="current" class="viewer">
    <header class="viewer-bar">
      <div class="brand">
        <span><Zap /></span>Blitz
      </div>
      <button @click="close"><ArrowLeft />返回媒体库</button>
      <button :disabled="position === 0" @click="display(position - 1)"><ArrowUp />上一作品</button>
      <button :disabled="position === results.length - 1" @click="display(position + 1)">
        <ArrowDown />下一作品
      </button>
    </header>
    <Detail
      :key="current.id"
      :item="current"
      :author="author(current)"
      :tags="tags.filter((t) => current.tagKeys.includes(t.key))"
      :next="results.slice(position + 1, position + 4)"
      :author-of="author"
      @step="display(position + $event)"
      @back="close"
    />
  </div>
</template>
