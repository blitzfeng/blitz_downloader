import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: 'tests',
  testMatch: '*.spec.ts',
  workers: 1,
  use: {
    channel: process.env.BLITZ_BROWSER || 'chrome',
    viewport: { width: 1440, height: 900 },
    trace: 'off',
  },
})
