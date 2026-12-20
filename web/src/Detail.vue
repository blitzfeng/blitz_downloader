<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, onUnmounted, ref, watch } from 'vue'
import {
  Heart,
  Bookmark,
  Download,
  Sparkles,
  Images,
  Play,
  Pause,
  SkipForward,
  Volume2,
  VolumeX,
  Maximize,
  Minimize,
  PictureInPicture2,
  ChevronLeft,
  ChevronRight,
  ZoomIn,
  ZoomOut,
  Scan,
  CircleDot,
} from '@lucide/vue'
import { cover, likes, published, title, type Item, type Member } from './catalog'
import { useDownload, useMedia } from './media'
import Thumb from './Thumb.vue'

const props = defineProps<{
  item: Item
  author: string
  tags: { key: string; name: string }[]
  next: Item[]
  authorOf: (i: Item) => string
}>()
const emit = defineEmits<{ step: [offset: number]; back: [] }>()
const album = props.item.type === 'image'
const photos = props.item.members.filter((m) => m.role === 'image')
const live = props.item.members.filter((m) => m.role === 'live')
const index = ref(0)
const motion = computed(() => live.find((m) => m.ordinal === index.value + 1))
const file = computed(() => (album ? photos[index.value] : props.item.members[0]))
const showLive = ref(false)
const videoMode = computed(() => !album || showLive.value)
const { src, error, failed } = useMedia(() => (showLive.value ? motion.value! : file.value))
const { src: poster } = useMedia(() => (!album ? props.item.cover : null))
const stage = ref<HTMLElement>()
const video = ref<HTMLVideoElement>()
const reel = ref<HTMLElement>()
const zoom = ref(1)
const playing = ref(false)
const muted = ref(false)
const rate = ref(1)
const elapsed = ref(0)
const duration = ref(0)
const fullscreen = ref(false)
const feedback = ref('')
const download = useDownload()
const supportsPip = document.pictureInPictureEnabled
let resume = 0
const clock = (s: number) =>
  [Math.floor(s / 60), Math.floor(s % 60)].map((n) => String(n).padStart(2, '0')).join(':')
function save(m: Member) {
  void download(m, title(props.item), (msg) => {
    feedback.value = msg
  })
}
function move(n: number) {
  if (n < 0 || n >= photos.length) return
  index.value = n
  showLive.value = false
  zoom.value = 1
  reel.value?.children[n]?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
}
function toggle() {
  if (album) {
    if (motion.value) showLive.value = !showLive.value
  } else if (video.value) {
    if (video.value.paused)
      void video.value.play().catch(() => {
        feedback.value = '无法播放，请下载原视频'
      })
    else video.value.pause()
  }
}
watch([index, showLive], () => {
  resume = 0
  duration.value = elapsed.value = 0
  feedback.value = ''
})
function seek(time: number) {
  if (video.value && duration.value) video.value.currentTime = Math.max(0, Math.min(duration.value, time))
}
function ready() {
  const v = video.value!
  duration.value = Number.isFinite(v.duration) ? v.duration : 0
  if (resume) seek(resume)
  v.playbackRate = rate.value
  v.muted = muted.value
  void v.play().catch(() => {
    playing.value = false
  })
}
function playbackFailed() {
  if (!video.value?.error) return
  resume = elapsed.value
  playing.value = false
  failed()
}
function setZoom(n: number) {
  zoom.value = Math.min(4, Math.max(1, n))
}
async function full() {
  try {
    if (document.fullscreenElement) await document.exitFullscreen()
    else await stage.value?.requestFullscreen()
  } catch {
    feedback.value = '浏览器未允许全屏'
  }
}
function fullscreenChange() {
  fullscreen.value = !!document.fullscreenElement
}
async function pip() {
  try {
    if (document.pictureInPictureElement) await document.exitPictureInPicture()
    else await video.value?.requestPictureInPicture()
  } catch {
    feedback.value = '当前浏览器不支持画中画'
  }
}
function keyboard(e: KeyboardEvent) {
  if (e.ctrlKey || e.metaKey || e.altKey || e.target instanceof HTMLSelectElement) return
  switch (e.key.toLowerCase()) {
    case 'arrowup':
      emit('step', -1)
      break
    case 'arrowdown':
      emit('step', 1)
      break
    case 'arrowleft':
      album ? move(index.value - 1) : seek(elapsed.value - 5)
      break
    case 'arrowright':
      album ? move(index.value + 1) : seek(elapsed.value + 5)
      break
    case ' ':
      if (!e.repeat) toggle()
      break
    case 'f':
      if (!e.repeat) void full()
      break
    case 'escape':
      if (document.fullscreenElement) void full()
      else emit('back')
      break
    default:
      return
  }
  e.preventDefault()
}
onMounted(() => {
  window.addEventListener('keydown', keyboard)
  document.addEventListener('fullscreenchange', fullscreenChange)
})
onBeforeUnmount(() => {
  const player = video.value
  if (!player) return
  player.pause()
  player.removeAttribute('src')
  player.load()
})
onUnmounted(() => {
  window.removeEventListener('keydown', keyboard)
  document.removeEventListener('fullscreenchange', fullscreenChange)
})
function toggleMute() {
  muted.value = !muted.value
  if (video.value) video.value.muted = muted.value
}
function changeRate(event: Event) {
  if (video.value) video.value.playbackRate = rate.value
  const control = event.target as HTMLSelectElement
  control.blur()
}
</script>

<template>
  <main class="detail">
    <div class="stage" ref="stage" :class="{ album }">
      <div class="screen">
        <img v-if="poster" class="blur" :src="poster" alt="" />
        <div v-if="error" class="play-error" role="alert">
          {{ error }}<button @click="save(showLive ? motion! : file)">下载原件</button>
        </div>
        <div v-else-if="!src" class="play-error">正在读取原件…</div>
        <video
          v-else-if="videoMode"
          :src="src"
          ref="video"
          playsinline
          preload="metadata"
          :poster="poster"
          @click="toggle"
          @dblclick="full"
          @error="playbackFailed"
          @loadedmetadata="ready"
          @play="playing = true"
          @pause="playing = false"
          @timeupdate="elapsed = video?.currentTime || 0"
          @ended="showLive = false"
        />
        <div class="photo" v-else>
          <img
            :src="src"
            :alt="title(item)"
            @error="failed"
            :style="{ width: zoom * 100 + '%', height: zoom * 100 + '%' }"
            @dblclick="setZoom(zoom === 1 ? 2 : 1)"
          />
        </div>
        <template v-if="album">
          <button v-if="motion" class="overlay live" @click="toggle">
            <CircleDot />{{ showLive ? '返回静图' : '播放实况' }}
          </button>
          <span class="overlay counter">{{ index + 1 }} / {{ photos.length }}</span>
          <button title="上一张" class="overlay prev" :disabled="!index" @click="move(index - 1)">
            <ChevronLeft />
          </button>
          <button
            title="下一张"
            class="overlay following"
            :disabled="index === photos.length - 1"
            @click="move(index + 1)"
          >
            <ChevronRight />
          </button>
        </template>
        <div v-else-if="!error" class="controls">
          <input
            type="range"
            min="0"
            step="0.1"
            :max="duration"
            :value="elapsed"
            aria-label="播放进度"
            @input="seek(Number(($event.target as HTMLInputElement).value))"
          />
          <div class="actions">
            <button :title="playing ? '暂停' : '播放'" @click="toggle">
              <component :is="playing ? Pause : Play" fill="currentColor" />
            </button>
            <button title="下一个" @click="emit('step', 1)" :disabled="!next.length"><SkipForward /></button>
            <button
              title="静音切换"
              @click="toggleMute"
            >
              <component :is="muted ? VolumeX : Volume2" />
            </button>
            <span>{{ clock(elapsed) }} / {{ clock(duration) }}</span>
            <select
              aria-label="倍速"
              v-model="rate"
              @change="changeRate"
            >
              <option v-for="n in [0.5, 0.75, 1, 1.25, 1.5, 2]" :value="n" :key="n">
                {{ n === 1 ? '倍速' : n + '×' }}
              </option>
            </select>
            <span class="quality">原画</span>
            <button v-if="supportsPip" title="画中画" @click="pip"><PictureInPicture2 /></button>
            <button title="全屏" @click="full"><component :is="fullscreen ? Minimize : Maximize" /></button>
          </div>
        </div>
        <button
          v-if="videoMode && !playing && !error && src"
          class="bigplay overlay"
          title="开始播放"
          @click="video?.play()"
        >
          <Play fill="white" />
        </button>
      </div>
      <template v-if="album">
        <div class="tools">
          <button title="缩小" @click="setZoom(zoom - 0.5)" :disabled="zoom === 1 || showLive">
            <ZoomOut />
          </button>
          <button title="适应窗口" @click="setZoom(1)"><Scan /></button>
          <button title="放大" @click="setZoom(zoom + 0.5)" :disabled="zoom === 4 || showLive">
            <ZoomIn />
          </button>
          <button title="全屏" @click="full"><component :is="fullscreen ? Minimize : Maximize" /></button>
        </div>
        <div class="reel" ref="reel">
          <button
            v-for="(p, n) in photos"
            :key="n"
            :aria-label="'第 ' + (n + 1) + ' 张'"
            :aria-current="index === n"
            @click="move(n)"
          >
            <Thumb :file="p"><CircleDot v-if="live.some((m) => m.ordinal === p.ordinal)" /></Thumb>
          </button>
        </div>
      </template>
    </div>
    <aside class="info">
      <div class="byline">
        <span class="avatar">{{ Array.from(author)[0] }}</span
        >{{ author }}
      </div>
      <h1>{{ title(item) }}</h1>
      <small>{{ published(item, true) }}</small>
      <div class="relations">
        <Heart :class="{ liked: item.liked }" />{{ likes(item)
        }}<Bookmark :class="{ accent: item.collected }" :fill="item.collected ? 'currentColor' : 'none'" />{{
          item.collected ? '已收藏' : '未收藏'
        }}
      </div>
      <div class="tag-line">
        <span class="tag" v-for="tag in tags" :key="tag.key">{{ tag.name }}</span>
      </div>
      <div class="downloads">
        <button class="primary" @click="save(file)">
          <Download />{{ album ? '下载原图' : '下载原视频' }}
        </button>
        <button class="secondary" v-if="motion" @click="save(motion)"><CircleDot />下载实况</button>
      </div>
      <p v-if="feedback" role="alert" class="error">{{ feedback }}</p>
      <section v-if="album">
        <h2><Images />图集信息</h2>
        <p>
          图片数量<span>{{ photos.length }} 张</span>
        </p>
        <p>
          实况照片<span>{{ live.length }} 张</span>
        </p>
      </section>
      <section v-if="item.summary">
        <h2><Sparkles />AI 摘要</h2>
        <p>{{ item.summary }}</p>
      </section>
      <section v-if="next.length">
        <h2>接下来</h2>
        <button class="upnext" v-for="(i, n) in next" :key="i.id" @click="emit('step', n + 1)">
          <Thumb :file="cover(i)"
            ><span class="badge video"><component :is="i.type === 'video' ? Play : Images" /></span
          ></Thumb>
          <span
            ><b class="ellipsis">{{ title(i) }}</b
            ><small>{{ authorOf(i) }}</small></span
          >
        </button>
      </section>
    </aside>
  </main>
</template>
