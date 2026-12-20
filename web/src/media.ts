import { inject, onScopeDispose, ref, watch, type InjectionKey } from 'vue'
import type { Member } from './catalog'
import { Failure } from './openlist'

export const source: InjectionKey<(file: Member) => Promise<string>> = Symbol('source')
export function useMedia(file: () => Member | null) {
  const resolve = inject(source)!
  const src = ref('')
  const error = ref('')
  let generation = 0
  let renewed = false
  async function obtain() {
    const current = ++generation
    const m = file()
    src.value = ''
    error.value = ''
    if (!m) return
    try {
      const url = await resolve(m)
      if (generation === current) src.value = url
    } catch (e) {
      if (generation === current) error.value = e instanceof Failure ? e.message : '文件缺失或暂时无法读取'
    }
  }
  function failed() {
    if (!src.value) return
    if (!renewed) {
      renewed = true
      void obtain()
    } else {
      src.value = ''
      error.value = '文件不可用或浏览器不支持此格式，请下载原件'
    }
  }
  watch(
    file,
    () => {
      renewed = false
      void obtain()
    },
    { immediate: true },
  )
  onScopeDispose(() => {
    generation++
  })
  return { src, error, failed }
}

export function useDownload() {
  const resolve = inject(source)!
  let active = true
  onScopeDispose(() => {
    active = false
  })
  return async (m: Member, name: string, notify: (message: string) => void) => {
    try {
      const url = await resolve(m)
      if (!active) return
      const a = document.createElement('a')
      a.href = url
      a.download =
        name.replace(/[^\p{L}\p{N} _-]/gu, '').slice(0, 60) + '-' + m.ordinal + '.' + m.path.split('.').pop()
      a.referrerPolicy = 'no-referrer'
      a.click()
    } catch {
      if (active) notify('原件缺失或当前账号无法下载，请刷新后重试')
    }
  }
}
