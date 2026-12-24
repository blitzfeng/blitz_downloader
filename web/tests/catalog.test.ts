import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { catalog, defaults, select, published, type Item } from '../src/catalog'
import { chooseVersion, signedUrl } from '../src/openlist'

const file = (name: string) => readFileSync('../docs/cloud-v1/' + name + '.json')
const index = catalog.parse(JSON.parse(file('catalog').toString()))
const m = JSON.parse(file('commit').toString())
const read = async (path: string) => (path === 'commits/1-v1.json' ? file('commit') : file('catalog'))
test('安卓样例、同名作者、旧标签、历史缺失和同序排序', async () => {
  const edition = await chooseVersion('demo', ['1-v1.json'], read)
  assert.deepEqual(edition?.data, index)
  const ids = (extra = {}) => select(index, { ...defaults(), ...extra }).map((i) => i.id)
  assert.deepEqual(ids({ query: '小明', tags: ['legacyA'] }), ['10002', 'local-1'])
  assert.deepEqual(ids({ author: 'a1' }), ['local-1'])
  assert.deepEqual(ids({ author: 'a2', cloudOnly: true }), ['10002'])
  assert.deepEqual(ids({ type: 'video', liked: true }), [])
  assert.equal(published(index.items[0]), '发布时间未知')
})
test('筛选交并集和三种倒序，未知值放末尾', () => {
  const base = index.items[0]
  const items: Item[] = [
    { ...base, id: '1', tagKeys: ['a'], downloadedAtMs: 5, publishedAtSec: 3 },
    { ...base, id: '2', tagKeys: ['a', 'b'], publishedAtSec: 7, liked: true },
    { ...base, id: '3', tagKeys: ['b'], authorKey: 'a2', downloadedAtMs: 8, diggCount: 5 },
  ]
  const ids = (extra = {}) => select({ ...index, items }, { ...defaults(), ...extra }).map((i) => i.id)
  assert.deepEqual(ids({ author: 'a1', tags: ['a', 'b'] }), ['2'])
  assert.deepEqual(ids({ author: 'a1', tags: ['a', 'b'], any: true }), ['1', '2'])
  assert.deepEqual(ids({ collected: true, liked: true }), ['2'])
  assert.deepEqual(ids(), ['3', '1', '2'])
  assert.deepEqual(ids({ sort: 'publishedAtSec' }), ['2', '1', '3'])
  assert.deepEqual(ids({ sort: 'diggCount' }), ['3', '1', '2'])
})
test('错误版本、截断、同长度替换、越界和标签关联失效', async () => {
  const newer = {
    ...m,
    versionId: 'v2',
    sequence: 2,
    parentVersionId: 'v1',
    catalog: { ...m.catalog, path: 'versions/v2/catalog.json' },
  }
  for (const bytes of [
    Buffer.from('{'),
    file('catalog'),
    Buffer.from(file('catalog').toString().replace('散步', '海边')),
  ]) {
    const edition = await chooseVersion('demo', ['2-v2.json', '1-v1.json'], async (path) =>
      path === 'commits/2-v2.json'
        ? Buffer.from(JSON.stringify(newer))
        : path.includes('/v2/')
          ? bytes
          : read(path),
    )
    assert.equal(edition?.skipped, 1)
    assert.equal(edition?.sequence, 1)
  }
  const corrupted = await chooseVersion('demo', ['2-v2.json', '1-v1.json'], async (path) =>
    path === 'commits/2-v2.json' ? Buffer.from([0xff]) : read(path),
  )
  assert.equal(corrupted?.skipped, 1)
  for (const bad of [
    { ...m, schemaVersion: 9 },
    { ...m, catalog: { ...m.catalog, path: '../database.enc' } },
  ]) {
    const calls: string[] = []
    await assert.rejects(
      chooseVersion('demo', ['1-v1.json'], async (p) => {
        calls.push(p)
        return Buffer.from(JSON.stringify(bad))
      }),
    )
    assert.deepEqual(calls, ['commits/1-v1.json'])
  }
  assert.equal(await chooseVersion('demo', [], read), null)
  assert.throws(() => catalog.parse({ ...index, tags: [] }))
  const first = index.items[0]
  for (const members of [
    [...first.members, ...first.members],
    [{ ...first.members[0], path: '../bad.jpg' }],
  ]) {
    assert.throws(() => catalog.parse({ ...index, items: [{ ...first, members }] }))
  }
})
test('签名地址限制为所选对象与同源文件接口', () => {
  const origin = 'https://example.org'
  const path = '/v1/demo/media/test.mp4'
  const url = '/p/root' + path + '?sign=test'
  assert.equal(signedUrl(url, path, origin), origin + url)
  for (const bad of [
    'https://other.invalid' + url,
    'http://example.org' + url,
    '/api' + url,
    url.replace('root', '%2froot'),
    url.split('?')[0],
    url.replace('test.mp4', 'bad.mp4'),
  ]) {
    assert.throws(() => signedUrl(bad, path, origin))
  }
})

test('兼容带诊断图片引用的版本，网页只读取完成标记和作品索引', async () => {
  const sha256 = 'b'.repeat(64)
  const marker = {
    ...m,
    scope: { ...m.scope, attachments: true },
    keyId: 'fixture',
    restore: { path: 'versions/v1/restore.enc', size: 120, sha256 },
    diagnosticImages: [{ path: 'media/bb/' + sha256 + '.jpg', size: 200, sha256 }],
  }
  const requests: string[] = []
  const version = await chooseVersion('demo', ['1-v1.json'], async (path) => {
    requests.push(path)
    return path.startsWith('commits/') ? Buffer.from(JSON.stringify(marker)) : file('catalog')
  })
  assert.deepEqual(version?.data, index)
  assert.deepEqual(requests, ['commits/1-v1.json', 'versions/v1/catalog.json'])
})

test('增量版网页可按新标签筛选仅云端作品，无需读取基线或密文', async () => {
  const updated = {
    ...index,
    versionId: 'v2',
    tags: [...index.tags, { key: 't100', name: '旅行' }],
    items: index.items.map((item) => item.id === '10002' ? { ...item, tagKeys: ['t100'] } : item),
  }
  const bytes = Buffer.from(JSON.stringify(updated))
  const privateFile = (version: string, name: string) => ({
    path: 'versions/' + version + '/' + name + '.enc', size: 120, sha256: 'd'.repeat(64),
  })
  const delta = {
    ...m, versionId: 'v2', parentVersionId: 'v1', sequence: 2,
    scope: { ...m.scope, database: true }, keyId: 'fixture',
    catalog: { path: 'versions/v2/catalog.json', size: bytes.length, sha256: createHash('sha256').update(bytes).digest('hex') },
    database: privateFile('v2', 'database'), restore: privateFile('v2', 'restore'),
    tagBase: {
      versionId: 'v1', sequence: 1, completedAt: m.completedAt,
      database: privateFile('v1', 'database'), restore: privateFile('v1', 'restore'),
    },
  }
  const requests: string[] = []
  const version = await chooseVersion('demo', ['2-v2.json', '1-v1.json'], async (path) => {
    requests.push(path)
    return path.startsWith('commits/') ? Buffer.from(JSON.stringify(delta)) : bytes
  })
  assert.deepEqual(requests, ['commits/2-v2.json', 'versions/v2/catalog.json'])
  assert.ok(version)
  const items = select(version.data, { ...defaults(), tags: ['t100'], cloudOnly: true })
  assert.deepEqual(items.map((item) => item.id), ['10002'])
})
