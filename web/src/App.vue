<script setup lang="ts">
import { ref, shallowRef, computed, onUnmounted, provide } from 'vue'
import { Zap, RefreshCw, LogOut, Cloud, FolderOpen } from '@lucide/vue'
import { homeMode, OpenList, Failure, type DiskSpace } from './openlist'
import type { Edition } from './catalog'
import { source } from './media'
import Library from './Library.vue'
import StorageUsage from './StorageUsage.vue'

let client: OpenList | null = null
const account = ref('')
const password = ref('')
const signedIn = ref(false)
const pending = ref(false)
const message = ref('')
const edition = shallowRef<Edition | null>(null)
const libraries = ref<string[]>([])
const library = ref('')
const revision = ref(0)
const space = shallowRef<DiskSpace | null | undefined>()
let storageRequest = 0
const warning = computed(() => {
  const count = edition.value?.skipped
  return message.value || (count ? '已跳过 ' + count + ' 个损坏或不兼容版本，当前显示上一完整版本。' : '')
})
provide(source, (file) => client!.media(library.value, file))
function logout(reason = '') {
  client?.close()
  client = null
  signedIn.value = pending.value = false
  account.value = password.value = library.value = ''
  edition.value = null
  space.value = undefined
  libraries.value = []
  message.value = reason
  if (history.state?.detail) history.replaceState(null, '', location.pathname)
  window.scrollTo(0, 0)
}
function leave() {
  logout()
}
window.addEventListener('pagehide', leave)
onUnmounted(() => {
  window.removeEventListener('pagehide', leave)
  logout()
})
async function login() {
  if (!account.value.trim() || !password.value || pending.value) return
  message.value = ''
  const api: OpenList = new OpenList((reason) => {
    if (client === api) logout(reason)
  })
  client = api
  pending.value = true
  try {
    const request = api.login(account.value.trim(), password.value)
    password.value = ''
    await request
    if (client !== api) return
    signedIn.value = true
    await refresh()
  } catch (err) {
    if (client === api) logout(err instanceof Failure ? err.message : '连接失败，请检查网络后重试')
  }
}
async function refresh(target = library.value) {
  const api = client
  if (!api) return
  pending.value = true
  message.value = ''
  if (target !== library.value) edition.value = null
  const request = ++storageRequest
  space.value = undefined
  try {
    const all = await api.libraries()
    if (client !== api) return
    libraries.value = all
    if (target && !all.includes(target)) {
      logout('原备份库已不可访问，请重新登录')
      return
    }
    library.value = target || all[0] || ''
    if (!homeMode)
      void api.storage(library.value).then((result) => {
        if (client === api && request === storageRequest) space.value = result
      })
    const current = library.value ? await api.load(library.value) : null
    if (client !== api) return
    edition.value = current
    revision.value++
  } catch (err) {
    if (client !== api) return
    if (request === storageRequest && !space.value) space.value = null
    message.value =
      (err instanceof Failure ? err.message : '无法读取索引，请检查网络或目录授权') +
      (edition.value ? '。仍显示上次校验的版本。' : '')
  } finally {
    if (client === api) pending.value = false
  }
}
</script>
<template>
  <main v-if="!signedIn" class="center">
    <form class="login" @submit.prevent="login">
      <div class="brand">
        <span><Zap /></span>Blitz
      </div>
      <h1>{{ homeMode ? '登录家庭媒体库' : '登录媒体库' }}</h1>
      <p>
        {{ homeMode ? '使用家庭网盘普通账号，浏览视频和照片。' : '使用网盘普通账号，查看手机已备份的作品。' }}
      </p>
      <label>账号<input v-model="account" autocomplete="username" required :disabled="pending" /></label>
      <label
        >密码<input
          v-model="password"
          type="password"
          autocomplete="current-password"
          required
          :disabled="pending"
      /></label>
      <p role="alert" class="error" v-if="message">{{ message }}</p>
      <button class="primary" :disabled="pending">{{ pending ? '正在连接…' : '登录' }}</button>
      <a href="/">打开 OpenList 文件管理</a>
    </form>
  </main>
  <main v-else-if="!edition" class="center">
    <section class="login">
      <div class="brand">
        <span><Zap /></span>Blitz
      </div>
      <Cloud :size="38" />
      <h1>
        {{
          pending
            ? '正在校验索引…'
            : message
              ? '暂时无法打开媒体库'
              : homeMode
                ? '等待媒体发布'
                : '还没有完整备份'
        }}
      </h1>
      <p>
        {{
          message ||
          (pending
            ? '正在读取作品索引'
            : homeMode
              ? '请在扫描器发布后刷新。'
              : '请在手机设置中打开「网盘备份与恢复」，完成首次备份后刷新。')
        }}
      </p>
      <select
        v-if="libraries.length > 1"
        :value="library"
        :disabled="pending"
        aria-label="备份库"
        @change="refresh(($event.target as HTMLSelectElement).value)"
      >
        <option v-for="id in libraries" :key="id">{{ id }}</option>
      </select>
      <StorageUsage v-if="!homeMode" :space="space" />
      <button class="primary" @click="refresh()" :disabled="pending"><RefreshCw />刷新</button>
      <a href="/"><FolderOpen /> 文件管理</a>
      <button @click="logout()"><LogOut />退出登录</button>
    </section>
  </main>
  <Library
    v-else
    :key="library"
    :edition="edition"
    :revision="revision"
    :account="account"
    :libraries="libraries"
    :warning="warning"
    :pending="pending"
    @refresh="refresh"
    @logout="logout()"
  >
    <StorageUsage v-if="!homeMode" :space="space" />
  </Library>
</template>
