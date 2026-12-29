import { test, expect } from "@playwright/test";
test("盘点、授权、刷新与分页", async ({ page }) => {
  await page.goto("/");
  const click = (name) =>
    page.getByRole("button", { name, exact: true }).click();
  await click("只读盘点");
  await expect(page.getByText("11", { exact: true })).toBeVisible();
  await click("发布设置");
  await expect(page.getByRole("button", { name: "启用发布" })).toBeDisabled();
  for (const box of await page.getByRole("checkbox").all()) await box.check();
  await click("启用发布");
  await expect(page.getByText(/已启用 ·/)).toBeVisible();
  await click("任务");
  await click("增量扫描");
  await expect(page.getByText(/失败 11/)).toBeVisible();
  await page.reload();
  await expect(page.getByText(/失败 11/)).toBeVisible();
  await click("预览失败");
  await click("下一页");
  await expect(page.getByRole("button", { name: "重试" })).toHaveCount(1);
  await click("重试");
  await click("计划");
  await click("保存计划");
  await expect(page.getByText(/下次执行.*T02:00/)).toBeVisible();
  await click("关闭计划");
  await page.setViewportSize({ width: 390, height: 760 });
  await click("概览");
  expect(
    await page.locator("body").evaluate((el) => el.scrollWidth),
  ).toBeLessThanOrEqual(390);
});

test("速度与阶段剩余时间，兼容旧任务和大文件", async ({ page }) => {
  const job = { online: true, state: "运行中", stage: "探测", done: 1,
    total: 20, hashedBytes: 10485760, totalBytes: 104857600 };
  await page.clock.install();
  await page.route("**/api/status*", route => route.fulfill({
    json: { sources: { Media: job } },
  }));
  await page.goto("/");
  await expect(page.getByText(/10.0%/)).toBeVisible();
  job.currentBytes = 10485760;
  await page.clock.fastForward(6000);
  await expect(page.getByText(/MiB\/秒/)).toBeVisible();
  await expect(page.getByText(/本阶段预计剩余/)).toBeVisible();
  job.stage = "预览";
  await page.clock.fastForward(2000);
  await expect(page.getByText(/生成预览/)).toBeVisible();
  await expect(page.getByText(/MiB\/秒/)).toHaveCount(0);
  job.done = 5;
  await page.clock.fastForward(6000);
  await expect(page.getByText(/项\/分钟/)).toBeVisible();
});
