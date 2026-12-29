import { defineConfig } from "@playwright/test";
export default defineConfig({
  use: { baseURL: "http://127.0.0.1:8731", channel: "chrome" },
  webServer: {
    command: "../.venv/bin/python ../tests/demo.py",
    url: "http://127.0.0.1:8731",
    timeout: 15000,
  },
  outputDir: "node_modules/.test-results",
});
