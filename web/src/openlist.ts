import { z } from 'zod'
import { catalog, libraryKey, marker, type Edition, type Member } from './catalog'

export const homeMode = import.meta.env?.MODE === 'home'
export class Failure extends Error {}
class InvalidVersion extends Error {}
const pageSchema = z.object({
  total: z.int().nonnegative(),
  content: z.array(z.object({ name: z.string(), is_dir: z.boolean() })).nullable(),
})
const response = z.object({ code: z.number(), data: z.unknown().optional(), message: z.string().optional() })
const diskSpace = z
  .object({
    totalBytes: z.int().positive(),
    usedBytes: z.int().nonnegative(),
    freeBytes: z.int().nonnegative(),
    availableBytes: z.int().nonnegative(),
  })
  .refine((s) => s.totalBytes - s.usedBytes === s.freeBytes && s.availableBytes <= s.freeBytes)
export type DiskSpace = z.infer<typeof diskSpace>
const options = {
  credentials: 'omit',
  redirect: 'error',
  cache: 'no-store',
  referrerPolicy: 'no-referrer',
} as const
const broken = () => {
  throw new InvalidVersion()
}
export function signedUrl(raw: string, path: string, origin: string) {
  const url = new URL(raw, origin)
  if (
    /[\\]|%2f|%5c|%00/i.test(raw.split('?')[0]) ||
    url.origin !== origin ||
    url.username ||
    url.password ||
    url.hash ||
    !/^\/(p|d)\//.test(url.pathname) ||
    !(homeMode ? decodeURIComponent(url.pathname.slice(2)) === path : url.pathname.endsWith(path)) ||
    !url.searchParams.get('sign')
  ) {
    throw new Failure('网盘未返回有效的同源签名链接')
  }
  return url.href
}
export async function verify(bytes: Uint8Array<ArrayBuffer>, ref: { size: number; sha256: string }) {
  if (bytes.byteLength !== ref.size) broken()
  const digest = await crypto.subtle.digest('SHA-256', bytes)
  if (Array.from(new Uint8Array(digest), (x) => x.toString(16).padStart(2, '0')).join('') !== ref.sha256)
    broken()
}
export async function chooseVersion(
  library: string,
  names: string[],
  read: (path: string, max: number) => Promise<Uint8Array<ArrayBuffer>>,
): Promise<Edition | null> {
  const files = names.filter((n) => n.endsWith('.json')).sort((a, b) => parseInt(b) - parseInt(a))
  const decode = (b: Uint8Array) => {
    try {
      return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(b))
    } catch {
      return broken()
    }
  }
  for (const [skipped, name] of files.entries()) {
    if (!/^[1-9][0-9]*-[A-Za-z0-9_-]{1,80}\.json$/.test(name)) continue
    try {
      const m = marker.parse(decode(await read('commits/' + name, 16 * 1024 ** 2)))
      if (m.libraryId !== library || name !== m.sequence + '-' + m.versionId + '.json') continue
      const bytes = await read(m.catalog.path, m.catalog.size)
      await verify(bytes, m.catalog)
      const data = catalog.parse(decode(bytes))
      if (data.libraryId !== library || data.versionId !== m.versionId) continue
      if (!m.scope.summary)
        data.items.forEach((i) => {
          i.summary = null
        })
      return { data, skipped, time: m.completedAt, sequence: m.sequence }
    } catch (e) {
      if (!(e instanceof InvalidVersion || e instanceof z.ZodError)) throw e
    }
  }
  if (files.length) throw new Failure('没有通过校验的完整版本，请检查备份或更新网页')
  return null
}

export class OpenList {
  private token = ''
  private controller = new AbortController()
  constructor(private expired: (message: string) => void) {}
  close() {
    this.token = ''
    this.controller.abort()
  }
  private denied(): never {
    const message = '登录已失效或权限已撤销，请重新登录'
    this.close()
    this.expired(message)
    throw new Failure(message)
  }
  private async api(method: 'auth/login' | 'fs/list' | 'fs/get' | 'me', body?: object) {
    const login = method === 'auth/login'
    const res = await fetch('/api/' + method, {
      ...options,
      signal: this.controller.signal,
      method: body ? 'POST' : 'GET',
      headers: { 'Content-Type': 'application/json', ...(!login ? { Authorization: this.token } : {}) },
      body: JSON.stringify(body),
    })
    if (res.status === 429) throw new Failure('请求过于频繁，请稍后重试')
    if (!login && [401, 403].includes(res.status)) this.denied()
    if (!res.ok) throw new Failure('网盘暂时无法访问，请稍后重试')
    const result = response.parse(await res.json())
    this.controller.signal.throwIfAborted()
    if (result.code === 200) return result.data
    if (login) throw new Failure('登录失败，请核对普通账号和密码')
    if (
      [401, 403].includes(result.code) ||
      /token|permission denied|access denied|unauthorized/i.test(result.message ?? '')
    )
      this.denied()
    if (result.code === 404 || /object not found|file not found/i.test(result.message ?? '')) broken()
    throw new Failure('网盘读取失败，请检查账号和服务状态')
  }
  async login(username: string, password: string) {
    if (!window.isSecureContext) throw new Failure('请通过 HTTPS 打开媒体库')
    this.token = z
      .object({ token: z.string().min(1) })
      .parse(await this.api('auth/login', { username, password })).token
    const user = z.object({ role: z.number(), disabled: z.boolean() }).parse(await this.api('me'))
    if (user.disabled || user.role !== 0) {
      this.close()
      throw new Failure('请使用有备份目录权限的普通账号')
    }
  }
  private async list(path: string, directories: boolean) {
    const entries: string[] = []
    let seen = 0
    for (let page = 1; ; page++) {
      const { content, total } = pageSchema.parse(
        await this.api('fs/list', { path, page, per_page: 200, refresh: !homeMode }),
      )
      const rows = content ?? []
      entries.push(...rows.filter((x) => x.is_dir === directories).map((x) => x.name))
      seen += rows.length
      if (seen >= total) return entries
      if (!rows.length) throw new Failure('目录返回不完整，请刷新')
    }
  }
  async libraries() {
    if (homeMode) {
      const names = await this.list('/.blitz/indexes', true)
      return ['Collections', 'Media'].filter((s) => names.includes(s.toLowerCase()))
    }
    if (!(await this.list('/', true)).includes('v1')) return []
    return (await this.list('/v1', true)).filter((x) => libraryKey.test(x)).sort()
  }
  async storage(library: string): Promise<DiskSpace | null> {
    // 可选扩展不参与媒体库的登录和版本校验，旧服务无标记时不发送令牌。
    try {
      const url = '/dav/.blitz-sha256-v1'
      const signal = AbortSignal.any([this.controller.signal, AbortSignal.timeout(10000)])
      const probe = await fetch(url, { ...options, method: 'HEAD', signal })
      if (probe.status !== 204 || probe.headers.get('Blitz-Storage') !== '1') return null
      const result = await fetch(url, {
        ...options,
        method: 'POST',
        signal,
        headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + this.token },
        body: JSON.stringify({ op: 'storage', library }),
      })
      if (result.status !== 200 || Number(result.headers.get('Content-Length')) > 4096) return null
      return diskSpace.parse(await result.json())
    } catch {
      return null
    }
  }
  private async link(path: string) {
    const data = z
      .object({ raw_url: z.string(), is_dir: z.literal(false) })
      .parse(await this.api('fs/get', { path }))
    return signedUrl(data.raw_url, path, location.origin)
  }
  async media(library: string, m: Member) {
    if (homeMode) return this.link('/' + m.path)
    return this.link('/v1/' + library + '/' + m.path)
  }
  private async read(path: string, max: number) {
    for (let attempt = 0; attempt < 2; attempt++) {
      const res = await fetch(await this.link(path), { ...options, signal: this.controller.signal })
      if (res.status === 404) broken()
      if ([401, 403].includes(res.status)) {
        if (!attempt) continue
        this.denied()
      }
      if (!res.ok || !res.body) throw new Failure('读取索引失败，请重试')
      const reader = res.body.getReader()
      const chunks: Uint8Array[] = []
      let length = 0
      for (;;) {
        const { value, done } = await reader.read()
        if (done) break
        if ((length += value.length) > max) {
          await reader.cancel()
          broken()
        }
        chunks.push(value)
      }
      const bytes = new Uint8Array(length)
      let offset = 0
      for (const chunk of chunks) {
        bytes.set(chunk, offset)
        offset += chunk.length
      }
      return bytes
    }
    return broken()
  }
  async load(library: string) {
    if (homeMode) {
      const { homeEdition } = await import('./home')
      return homeEdition(library, (p, max) => this.read(p, max))
    }
    if (!libraryKey.test(library)) return broken()
    const base = '/v1/' + library + '/'
    if (!(await this.list('/v1/' + library, true)).includes('commits')) return null
    return chooseVersion(library, await this.list(base + 'commits', false), (path, max) =>
      this.read(base + path, max),
    )
  }
}
