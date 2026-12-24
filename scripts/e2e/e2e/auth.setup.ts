/**
 * 登录态准备（setup 项目）：走真实登录表单，把 localStorage 中的 token 存为 storageState，
 * 供 chromium 项目的用例复用，避免每条用例重复登录。
 */
import { test as setup } from "@playwright/test";
import { ensureE2EAccount } from "./support/account";
import { login, screenshot } from "./support/chatbi";
import { env, STORAGE_STATE_PATH } from "./support/env";

setup("准备 E2E 专用账号并保存登录态", async ({ page }, testInfo) => {
  // 幂等创建 E2E 专用账号（admin 留给人工测试），再用该账号走登录表单
  await ensureE2EAccount(env.baseUrl, env.e2eUser, env.e2ePassword);
  await login(page);
  await screenshot(testInfo, page, "01-after-login.png");
  await page.context().storageState({ path: STORAGE_STATE_PATH });
});
