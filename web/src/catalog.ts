import { z } from 'zod'

export const libraryKey = /^[A-Za-z0-9_-]{1,80}$/
const key = z.string().regex(libraryKey)
const label = z.object({ key: z.string().min(1), name: z.string() })
const number = z.int().nonnegative()
const timestamp = number.max(8640000000000000)
const reference = z.object({
  path: z.string(),
  size: z
    .int()
    .positive()
    .max(2 ** 31),
  sha256: z.string().regex(/^[a-f0-9]{64}$/),
})
const version = z.object({ schemaVersion: z.literal(1), libraryId: key, versionId: key })
export const marker = version
  .extend({
    sequence: z.int().positive(),
    parentVersionId: key.nullable(),
    completedAt: timestamp.positive(),
    scope: z.object({ summary: z.boolean(), database: z.boolean(), attachments: z.boolean() }),
    catalog: reference,
    database: reference.nullable(),
    restore: reference.nullable(),
    attachments: reference.array(),
    keyId: z.string().nullable(),
  })
  .refine((c) => {
    const dir = 'versions/' + c.versionId + '/'
    return (
      (c.sequence === 1) === (c.parentVersionId === null) &&
      c.catalog.path === dir + 'catalog.json' &&
      c.catalog.size <= 16 * 1024 ** 2 &&
      Boolean(c.database) === c.scope.database &&
      Boolean(c.restore) === (c.scope.database || c.scope.attachments) &&
      (!c.database || c.database.path === dir + 'database.enc') &&
      (!c.restore || (c.keyId && c.restore.path === dir + 'restore.enc')) &&
      (c.scope.attachments || !c.attachments.length) &&
      new Set(c.attachments.map((a) => a.path)).size === c.attachments.length &&
      c.attachments.every(
        (a) => a.path.startsWith(dir) && /^attachments\/[a-f0-9-]+\.enc$/.test(a.path.slice(dir.length)),
      )
    )
  })
const member = reference
  .extend({
    ordinal: z.int().positive(),
    role: z.enum(['video', 'image', 'live', 'cover']),
  })
  .refine((m) => {
    const base = 'media/' + m.sha256.slice(0, 2) + '/' + m.sha256
    const ext = m.role === 'video' || m.role === 'live' ? 'mp4' : '(jpg|jpeg|png|webp|heic|heif|avif|gif)'
    return (
      m.path.startsWith(base) && new RegExp('^(-[a-f0-9-]+)?[.]' + ext + '$').test(m.path.slice(base.length))
    )
  })
const item = z
  .object({
    id: z.string().min(1),
    authorKey: z.string(),
    tagKeys: z.string().array(),
    title: z.string(),
    type: z.enum(['video', 'image']),
    diggCount: number.nullable(),
    downloadedAtMs: timestamp.nullable(),
    publishedAtSec: number.max(8640000000000).nullable(),
    liked: z.boolean(),
    collected: z.boolean(),
    cloudOnly: z.boolean(),
    summary: z.string().nullish(),
    cover: member.nullable(),
    members: member.array().min(1),
  })
  .refine((i) => {
    if (i.cover && i.cover.role !== 'cover') return false
    if (i.type === 'video')
      return i.members.length === 1 && i.members[0].role === 'video' && i.members[0].ordinal === 1
    let ordinal = 0
    return i.members.every((m, n) =>
      m.role === 'image'
        ? m.ordinal === ++ordinal
        : m.role === 'live' && m.ordinal === ordinal && i.members[n - 1]?.role === 'image',
    )
  })
export const catalog = version
  .extend({
    authors: label.array(),
    tags: label.array(),
    items: item.array(),
  })
  .refine((c) => {
    const authors = new Set(c.authors.map((a) => a.key))
    const tags = new Set(c.tags.map((t) => t.key))
    return (
      authors.size === c.authors.length &&
      tags.size === c.tags.length &&
      new Set(c.items.map((i) => i.id)).size === c.items.length &&
      c.items.every((i) => authors.has(i.authorKey) && i.tagKeys.every((k) => tags.has(k)))
    )
  })
export type Catalog = Omit<z.infer<typeof catalog>, 'items'> & { items: Item[] }
export type Item = z.infer<typeof item> & {
  home?: { order: number; display: Member | null; duration: number | null }
}
export type Member = z.infer<typeof member>
export type Edition = { data: Catalog; time: number; sequence: number; skipped: number }
export type Sort = 'order' | 'downloadedAtMs' | 'publishedAtSec' | 'diggCount'
export const defaults = () => ({
  query: '',
  author: '',
  type: '',
  tags: [] as string[],
  any: false,
  liked: false,
  collected: false,
  cloudOnly: false,
  sort: 'downloadedAtMs' as Sort,
})
export function select(data: Catalog, filters: ReturnType<typeof defaults>) {
  const f = filters
  const authors = new Map(data.authors.map((a) => [a.key, a.name.toLowerCase()]))
  const search = f.query.trim().toLowerCase()
  return data.items
    .filter(
      (i) =>
        (!f.type || f.type === i.type) &&
        (!f.author || f.author === i.authorKey) &&
        (!f.liked || i.liked) &&
        (!f.collected || i.collected) &&
        (!f.cloudOnly || i.cloudOnly) &&
        (!search || i.title.toLowerCase().includes(search) || authors.get(i.authorKey)?.includes(search)) &&
        (!f.tags.length ||
          (f.any ? f.tags.some((t) => i.tagKeys.includes(t)) : f.tags.every((t) => i.tagKeys.includes(t)))),
    )
    .sort((a, b) =>
      f.sort === 'order'
        ? (a.home?.order ?? 0) - (b.home?.order ?? 0)
        : (b[f.sort] ?? -1) - (a[f.sort] ?? -1) || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0),
    )
}
export function date(ms: number, time = true) {
  const d = new Date(ms)
  const pad = (n: number) => String(n).padStart(2, '0')
  return (
    d.getFullYear() +
    '-' +
    pad(d.getMonth() + 1) +
    '-' +
    pad(d.getDate()) +
    (time ? ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) : '')
  )
}
export const published = (i: Item, time = false) =>
  i.home
    ? i.downloadedAtMs
      ? '修改于 ' + date(i.downloadedAtMs, time)
      : '修改时间未知'
    : i.publishedAtSec
      ? '发布于 ' + date(i.publishedAtSec * 1000, time)
      : '发布时间未知'
export const likes = (i: Item) =>
  i.diggCount === null
    ? '—'
    : i.diggCount >= 10000
      ? +(i.diggCount / 10000).toFixed(1) + '万'
      : String(i.diggCount)
export const title = (i: Item) => i.title.trim() || (i.type === 'image' ? '未命名图集' : '未命名视频')
export const cover = (i: Item) => i.cover ?? (i.type === 'image' ? i.members[0] : null)
