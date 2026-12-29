import { z } from 'zod'
import type { Edition, Item, Member } from './catalog'
import { verify } from './openlist'

const hash = z.string().regex(/^[0-9a-f]{64}$/)
const id = z.string().regex(/^[0-9a-f]{32}$/)
const safe = z
  .string()
  .min(1)
  .refine((s) => !/[\\:\x00-\x1f]/.test(s) && s.split('/').every((p) => p && p !== '.' && p !== '..'))
const ref = z.object({
  path: safe,
  bytes: z
    .int()
    .positive()
    .max(16 * 1024 * 1024),
  sha256: hash,
})
const manifest = z.object({
  format: z.literal('blitz.home'),
  schemaVersion: z.literal(1),
  sourceId: z.enum(['Media', 'Collections']),
  revision: id,
  generated: z.iso.datetime({ offset: true }),
  count: z.int().nonnegative(),
  parts: ref.array().max(10000),
  albums: z.record(z.string(), z.object({ title: z.string(), videos: safe.array() })),
})
const row = z.object({
  id,
  path: safe,
  kind: z.enum(['image', 'video']),
  size: z.int().nonnegative(),
  version: hash,
  mtime: z.number().nonnegative(),
  missing: z.boolean().optional(),
  title: z.string().optional(),
  previews: ref.array().max(2),
  info: z.object({ duration: z.number().nonnegative().nullable() }).nullish(),
})
const parse = (bytes: Uint8Array) => JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes))
export const sources = ['Collections', 'Media']
export async function homeEdition(
  source: string,
  read: (path: string, max: number) => Promise<Uint8Array<ArrayBuffer>>,
): Promise<Edition> {
  if (!sources.includes(source)) throw Error('未知来源')
  const base = '.blitz/indexes/' + source.toLowerCase() + '/'
  const doc = manifest.parse(parse(await read('/' + base + 'manifest.json', 16 * 1024 * 1024)))
  if (doc.sourceId !== source) throw Error('来源不匹配')
  const rows = new Map<string, z.infer<typeof row>>(),
    ids = new Set<string>()
  for (const part of doc.parts) {
    if (!part.path.startsWith(base + doc.revision + '/')) throw Error('分片不属于当前版本')
    const bytes = await read('/' + part.path, part.bytes)
    await verify(bytes, { size: part.bytes, sha256: part.sha256 })
    for (const r of row.array().max(500).parse(parse(bytes))) {
      if (rows.has(r.path) || ids.has(r.id)) throw Error('重复条目')
      for (const img of r.previews) {
        if (img.path !== '.blitz/thumbnails/' + source.toLowerCase() + '/' + img.sha256 + '.jpg')
          throw Error('无效封面')
      }
      ids.add(r.id)
      rows.set(r.path, r)
    }
  }
  if (rows.size !== doc.count) throw Error('条数不符')
  const authors = new Map<string, string>(),
    items: Item[] = [],
    used = new Set<string>()
  function add(path: string, group: string, name: string) {
    const r = rows.get(path)
    if (!r || r.missing || used.has(path) || (source === 'Collections' && r.kind !== 'video'))
      throw Error('无效作品引用')
    used.add(path)
    authors.set(group, name)
    const file: Member = {
      ordinal: 1,
      path: source + '/' + path,
      size: r.size,
      sha256: r.version,
      role: r.kind,
    }
    const picture = (i: number): Member | null => {
      const preview = r.previews[i]
      return preview
        ? { path: preview.path, size: preview.bytes, sha256: preview.sha256, role: 'cover', ordinal: 1 }
        : null
    }
    const display = /\.nef$/i.test(path) ? picture(1) : null
    items.push({
      id: r.id,
      authorKey: group,
      title: r.title || path.split('/').pop()!,
      tagKeys: [],
      type: r.kind,
      cover: picture(0),
      members: [file],
      liked: false,
      collected: false,
      cloudOnly: false,
      diggCount: null,
      downloadedAtMs: Math.floor(r.mtime / 1e6),
      publishedAtSec: null,
      home: { order: items.length, display, duration: r.info?.duration ?? null },
    })
  }
  if (source === 'Collections') {
    for (const [name, album] of Object.entries(doc.albums)) {
      for (const path of album.videos) {
        if (path.split('/')[0] !== name) throw Error('合集路径不匹配')
        add(path, name, album.title || name)
      }
    }
  } else {
    for (const r of rows.values())
      if (!r.missing) {
        const folder = r.path.split('/').slice(0, -1).join('/') || '根目录'
        add(r.path, folder, folder)
      }
  }
  if (items.length !== Array.from(rows.values()).filter((r) => !r.missing).length)
    throw Error('有未归组的作品')
  return {
    time: Date.parse(doc.generated),
    skipped: 0,
    sequence: 1,
    data: {
      schemaVersion: 1,
      libraryId: source,
      versionId: doc.revision,
      authors: [...authors].map(([key, name]) => ({ key, name })),
      items,
      tags: [],
    },
  }
}
