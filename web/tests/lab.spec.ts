import { test, expect } from '@playwright/test'
import { readFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { extname } from 'node:path'

// 只在回环环境运行。本机管理员自行在两次请求之间发布合成第二版。
test('隔离 OpenList 回放安卓两个已验证的版本', async ({ page }) => {
  const secret = process.env.BLITZ_LAB_PASSWORD_FILE
  test.skip(!secret, '需本机隔离 OpenList 测试账号')
  const base = 'http://127.0.0.1:15244'
  const seen = new Set<string>()
  const methods = new Set<string>()
  page.on('request', (r) => {
    const path = new URL(r.url()).pathname
    if (path.startsWith('/api/')) methods.add(r.method() + ' ' + path)
    seen.add(path)
  })
  await page.route(base + '/library/**', (route) => {
    const path = new URL(route.request().url()).pathname.slice(8)
    const file = 'dist' + (path === '/' ? '/index.html' : path)
    return route.fulfill({
      path: file,
      contentType:
        extname(file) === '.js'
          ? 'application/javascript'
          : extname(file) === '.css'
            ? 'text/css'
            : 'text/html',
    })
  })
  await page.goto(base + '/library/')
  await page.getByLabel('账号').fill('synthetic')
  await page.getByLabel('密码').fill(readFileSync(secret!, 'utf8'))
  await page.getByRole('button', { name: '登录' }).click()
  await expect(page.locator('article')).toHaveCount(3)
  await expect(page.locator('.sync')).toContainText('第 1 版')
  await page.locator('[data-work=v] .card-open').click()
  await expect
    .poll(() => page.locator('video').evaluate((v: HTMLVideoElement) => v.videoWidth))
    .toBeGreaterThan(0)
  await page.keyboard.press('ArrowRight')
  const dl = page.waitForEvent('download')
  await page.getByText('下载原视频').click()
  const video = readFileSync(await (await dl).path())
  expect(createHash('sha256').update(video).digest('hex')).toBe(
    'cbb547c9480c19ad7be9a2566878200db1094b6d4688a46004c26de91ead01be',
  )
  await page.keyboard.press('Escape')
  await page.locator('[data-work=i] .card-open').click()
  await page.getByText('播放实况').click()
  await expect
    .poll(() => page.locator('video').evaluate((v: HTMLVideoElement) => v.videoWidth))
    .toBeGreaterThan(0)
  await page.keyboard.press('ArrowRight')
  await expect(page.locator('.counter')).toHaveText('2 / 2')
  await page.keyboard.press('Escape')
  console.log('首版已核验，等待隔离端发布第二版')
  await expect(async () => {
    await page.locator('.sync').click()
    await expect(page.locator('.sync')).toContainText('第 2 版', { timeout: 1500 })
  }).toPass({ timeout: 120000, intervals: [2000, 4000] })
  await page.getByText('旅行', { exact: true }).click()
  await expect(page.locator('article')).toHaveCount(1)
  await expect(page.locator('article')).toHaveAttribute('data-work', 'v')
  expect([...seen].some((x) => x.endsWith('.enc'))).toBe(false)
  expect([...methods].sort()).toEqual([
    'GET /api/me',
    'POST /api/auth/login',
    'POST /api/fs/get',
    'POST /api/fs/list',
  ])
  await page.locator('.account>button').click()
  await page.getByText('退出登录').click()
  await expect(page.locator('article')).toHaveCount(0)
  expect(await page.evaluate(() => localStorage.length + sessionStorage.length)).toBe(0)
})
