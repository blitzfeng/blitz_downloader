import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { homeEdition } from '../src/home'
import { defaults, select } from '../src/catalog'

const enc = new TextEncoder()
const revision = '0'.repeat(32)
const sha256 = 'a'.repeat(64)
const video = (n: number) => ({
  id: n.toString().padStart(32, '0'),
  kind: 'video',
  size: 10,
  mtime: 1711111111111111111,
  version: sha256,
  path: '示例/' + n + '.mp4',
  previews: [],
})
const load = (records: unknown[], source = 'Collections', bad = false) => {
  const part = enc.encode(JSON.stringify(records))
  const doc = {
    format: 'blitz.home',
    sourceId: source,
    schemaVersion: 1,
    revision,
    count: records.length,
    generated: '2026-01-01T00:00:00+00:00',
    albums: { 示例: { title: '样例', videos: ['示例/2.mp4', '示例/1.mp4'] } },
    parts: [
      {
        path: '.blitz/indexes/' + source.toLowerCase() + '/' + revision + '/0.json',
        bytes: part.length,
        sha256: bad ? sha256 : createHash('sha256').update(part).digest('hex'),
      },
    ],
  }
  return homeEdition(source, async (p) =>
    p.endsWith('manifest.json') ? enc.encode(JSON.stringify(doc)) : part,
  )
}
test('合集按清单顺序展示，忽略缺失文件', async () => {
  const edition = await load([video(1), video(2), { ...video(3), missing: true }])
  assert.deepEqual(
    select(edition.data, { ...defaults(), sort: 'order' }).map((i) => i.members[0].path),
    ['Collections/示例/2.mp4', 'Collections/示例/1.mp4'],
  )
})
test('家庭索引拒绝损坏分片、路径逃逸、错误封面及重复条目', async () => {
  await assert.rejects(load([video(1)], 'Media', true))
  await assert.rejects(load([{ ...video(1), path: '../Documents/a.mp4' }], 'Media'))
  await assert.rejects(
    load([{ ...video(1), previews: [{ path: 'Media/a.jpg', bytes: 1, sha256 }] }], 'Media'),
  )
  await assert.rejects(load([video(1), video(1)], 'Media'))
})
test('NEF 预览和原件下载路径分开', async () => {
  const preview = { path: '.blitz/thumbnails/media/' + sha256 + '.jpg', bytes: 1, sha256 }
  const edition = await load(
    [{ ...video(1), kind: 'image', path: '照片/a.NEF', previews: [preview, preview] }],
    'Media',
  )
  assert.equal(edition.data.items[0].home?.display?.path, preview.path)
  assert.equal(edition.data.items[0].members[0].path, 'Media/照片/a.NEF')
})
