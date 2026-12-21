import { test, expect, type Page } from '@playwright/test'
import { readFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { extname } from 'node:path'
import type { Catalog } from '../src/catalog'

const site = 'https://library.example'
const file = (name: string) => JSON.parse(readFileSync('../docs/cloud-v1/' + name + '.json', 'utf8'))
const movie = readFileSync('../app/src/androidTest/assets/recovery-one-second.mp4')
async function fixture(page: Page) {
  const data: Catalog = file('catalog')
  const [photo, video] = data.items
  const authors = ['林间风', '阿南的镜头', '拾光集', '小满日记', '远山']
  data.authors = authors.map((name, i) => ({ key: 'a' + i, name }))
  data.tags = ['旅行', '人像', '风景', '美食', '日常', '街拍', '胶片'].map((name, i) => ({
    key: 't' + i,
    name,
  }))
  const titles = ['去海边等一场日落', '镰仓的夏天', '山野露营日记', '京都，雨后的街巷', '午后的咖啡时光']
  data.items = Array.from({ length: 65 }, (_, n) => ({
    ...([1, 3].includes(n % 5) ? photo : video),
    id: 'item' + n,
    title: n === 8 ? '<img src=x onerror=alert(1)>' : titles[n % 5],
    authorKey: 'a' + (n % 5),
    tagKeys: ['t' + (n % 7), 't0', 't2'],
    downloadedAtMs: 1797300000000 - n * 86400000,
    publishedAtSec: 1797300000 - n * 86400,
    cloudOnly: false,
    liked: n % 2 === 1,
    diggCount: 26000 - n * 120,
    summary: '湖畔扎营，山间起雾。',
    cover: { ...photo.members[0], role: 'cover' },
  }))
  const state = {
    revoked: false,
    bad: false,
    missing: false,
    attempts: 0,
    range: false,
    empty: false,
    offline: false,
    storage: 'ok',
    storageQueries: 0,
  }
  await page.route('**/*', async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    const path = url.pathname
    expect(url.origin).toBe(site)
    if (path.startsWith('/library/')) {
      const name = 'dist' + (path === '/library/' ? '/index.html' : path.slice(8))
      return route.fulfill({
        path: name,
        contentType:
          extname(name) === '.js'
            ? 'application/javascript'
            : extname(name) === '.css'
              ? 'text/css'
              : 'text/html',
      })
    }
    const ok = (result: unknown) => route.fulfill({ json: { code: 200, data: result } })
    if (path === '/api/auth/login') return ok({ token: 'test-only' })
    if (path === '/dav/.blitz-sha256-v1') {
      if (request.method() === 'HEAD') {
        expect(request.headers().authorization).toBeUndefined()
        return route.fulfill({ status: 204, headers: state.storage === 'old' ? {} : { 'Blitz-Storage': '1' } })
      }
      expect(request.method()).toBe('POST')
      expect(request.headers().authorization).toBe('Bearer test-only')
      expect(request.postDataJSON()).toEqual({ op: 'storage', library: state.empty ? '' : 'demo' })
      state.storageQueries++
      if (state.storage === 'denied') return route.fulfill({ status: 403 })
      const gib = 1024 ** 3
      return route.fulfill({
        json: {
          totalBytes: 40 * gib,
          usedBytes: 11 * gib,
          freeBytes: (state.storage === 'invalid' ? 41 : 29) * gib,
          availableBytes: 28.5 * gib,
        },
      })
    }
    if (path.startsWith('/api/')) {
      expect(request.headers().authorization).toBe('test-only')
      if (state.offline) return route.fulfill({ status: 503 })
      if (state.revoked) return route.fulfill({ json: { code: 401 } })
      if (path === '/api/me') return ok({ role: 0, disabled: false })
      const p = request.postDataJSON().path
      if (path === '/api/fs/list') {
        const names = state.empty
          ? []
          : p === '/'
            ? ['v1']
            : p === '/v1'
              ? ['demo']
              : p === '/v1/demo'
                ? ['commits']
                : ['1-v1.json']
        return ok({
          total: names.length,
          content: names.map((name) => ({ name, is_dir: !name.endsWith('.json') })),
        })
      }
      expect(path).toBe('/api/fs/get')
      expect(p).not.toContain('.enc')
      if (p.endsWith('.mp4')) state.attempts++
      if (state.missing && p.endsWith('.mp4')) return route.fulfill({ json: { code: 404 } })
      return ok({ raw_url: site + '/p/lab' + p + '?sign=' + state.attempts, is_dir: false })
    }
    expect(request.headers().authorization).toBeUndefined()
    const body = Buffer.from(JSON.stringify(data))
    if (path.endsWith('/1-v1.json')) {
      const marker = file('commit')
      marker.scope.summary = true
      marker.catalog.size = body.length
      marker.catalog.sha256 = createHash('sha256').update(body).digest('hex')
      return route.fulfill({ json: marker })
    }
    if (path.endsWith('/catalog.json')) return route.fulfill({ body, contentType: 'application/json' })
    if (path.endsWith('.mp4')) {
      if (url.searchParams.get('sign') === '1') return route.fulfill({ status: 403 })
      if (state.bad) return route.fulfill({ body: 'unsupported', contentType: 'video/mp4' })
      const range = request.headers().range
      if (range) state.range = true
      const start = Number(range?.match(/bytes=(\d+)/)?.[1] || 0)
      return route.fulfill({
        body: movie.subarray(start),
        contentType: 'video/mp4',
        status: range ? 206 : 200,
        headers: {
          'Accept-Ranges': 'bytes',
          ...(range
            ? { 'Content-Range': 'bytes ' + start + '-' + (movie.length - 1) + '/' + movie.length }
            : {}),
        },
      })
    }
    const color = ['#879bb6', '#d59c84', '#76988d', '#45687c'][parseInt(path.split('/').pop()![0], 16) % 4]
    return route.fulfill({
      contentType: 'image/svg+xml',
      body:
        '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 300 420"><rect width="300" height="420" fill="' +
        color +
        '"/><circle cx="220" cy="100" r="48" fill="#ffe6b1"/><path fill="#38586a" d="M0 270L100 150 300 320V420H0Z"/></svg>',
    })
  })
  await page.goto(site + '/library/')
  await page.getByLabel('账号').fill('sample')
  await page.getByLabel('密码').fill('example')
  await page.getByRole('button', { name: '登录' }).click()
  await expect(page.locator('article').first()).toBeVisible()
  return state
}

test('磁盘容量随刷新更新，旧服务、错误读数和未授权不影响浏览', async ({ page }) => {
  const state = await fixture(page)
  const disk = page.getByRole('region', { name: '网盘存储空间' })
  await expect(disk.locator('dd')).toHaveText(['40.00 GiB', '11.00 GiB', '29.00 GiB'])
  await expect(disk).toContainText('28.50 GiB')
  for (const mode of ['old', 'denied', 'invalid']) {
    state.storage = mode
    await page.getByTitle('刷新备份').click()
    await expect(page.getByTitle('刷新备份')).toBeEnabled()
    await expect(disk).toContainText('容量暂不可用')
    await expect(page.locator('article').first()).toBeVisible()
  }
  expect(state.storageQueries).toBe(3)
  state.storage = 'ok'
  await page.getByTitle('刷新备份').click()
  await expect(disk).toContainText('29.00 GiB')
  await page.setViewportSize({ width: 375, height: 812 })
  await page.getByLabel('打开侧栏').click()
  await expect(disk).toBeInViewport()
  await page.screenshot({ path: 'test-results/storage-mobile.png' })
  await page.getByRole('button', { name: /sample/ }).click()
  await page.getByText('退出登录').click()
  await expect(disk).toHaveCount(0)
})

test('失效后重签一次、Range、快捷键、翻图与返回位置', async ({ page }) => {
  const s = await fixture(page)
  await expect(page.locator('[data-work=item8] b')).toHaveText('<img src=x onerror=alert(1)>')
  await page.screenshot({ path: 'test-results/home.png' })
  await page.locator('[data-work=item2] .card-open').click()
  await expect
    .poll(() => page.locator('video').evaluate((v: HTMLVideoElement) => v.videoWidth))
    .toBeGreaterThan(0)
  expect(s.attempts).toBe(2)
  expect(s.range).toBe(true)
  await page.screenshot({ path: 'test-results/player.png' })
  await page.keyboard.press('f')
  await expect.poll(() => page.evaluate(() => !!document.fullscreenElement)).toBe(true)
  await page.keyboard.press('f')
  await page.keyboard.press('ArrowUp')
  await expect(page.locator('.counter')).toHaveText('1 / 2')
  await page.keyboard.press('Space')
  await expect(page.locator('video')).toBeVisible()
  await page.keyboard.press('ArrowRight')
  await expect(page.locator('.counter')).toHaveText('2 / 2')
  await page.screenshot({ path: 'test-results/album.png' })
  await page.keyboard.press('Escape')
  await page.locator('[data-work=item31]').scrollIntoViewIfNeeded()
  const top = await page.evaluate(() => window.scrollY)
  await page.locator('[data-work=item31] .card-open').click()
  await page.goBack()
  await expect.poll(() => page.evaluate(() => window.scrollY)).toBe(top)
  await page.getByRole('button', { name: '旅行', exact: true }).click()
  await page.getByRole('button', { name: '筛选', exact: true }).click()
  await page.getByRole('button', { name: '满足任一', exact: true }).click()
  await page.getByTitle('列表视图').click()
  await expect(page.locator('.rows')).toBeVisible()
})

test('不支持的编码、缺失视频、权限撤销、换号与空库', async ({ page }) => {
  const s = await fixture(page)
  s.bad = true
  await page.locator('[data-work=item0] .card-open').click()
  await expect(page.locator('.play-error')).toContainText('浏览器不支持')
  expect(s.attempts).toBe(2)
  await expect(page.getByText('下载原视频').first()).toBeVisible()
  s.missing = true
  await page.keyboard.press('ArrowDown')
  await page.keyboard.press('ArrowDown')
  await expect(page.locator('.play-error')).toContainText('缺失')
  await page.keyboard.press('Escape')
  s.revoked = true
  await page.locator('.sync').click()
  await expect(page.getByRole('alert')).toContainText('权限')
  await expect(page.locator('article')).toHaveCount(0)
  s.revoked = false
  s.empty = true
  await page.getByLabel('账号').fill('other')
  await page.getByLabel('密码').fill('other')
  await page.getByRole('button', { name: '登录' }).click()
  await expect(page.getByText('还没有完整备份')).toBeVisible()
  await expect(page.locator('article')).toHaveCount(0)
})

test('窄屏筛选与图集', async ({ page }) => {
  await page.setViewportSize({ width: 375, height: 800 })
  await fixture(page)
  await page.getByLabel('打开侧栏').click()
  await page
    .getByRole('button', { name: /阿南的镜头/ })
    .first()
    .click()
  await page.screenshot({ path: 'test-results/mobile.png' })
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(375)
  await page.locator('.card-open').first().click()
  await page.getByTitle('下一张').click()
  await expect(page.locator('.counter')).toHaveText('2 / 2')
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(375)
})

test('清空筛选保留媒体类型，刷新故障不丢失旧版', async ({ page }) => {
  const s = await fixture(page)
  await page.getByRole('button', { name: '图集', exact: true }).click()
  await page.getByRole('button', { name: '旅行', exact: true }).click()
  await page.getByText('清空筛选').click()
  await expect(page.locator('article')).toHaveCount(26)
  s.offline = true
  await page.locator('.sync').click()
  await expect(page.getByRole('status')).toContainText('仍显示上次校验的版本')
  await expect(page.locator('article')).toHaveCount(26)
})
