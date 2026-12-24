/**
 * 管理页走查（owner 规则：合入 dev 前全量 e2e 必须覆盖登录、大模型管理、助理管理、问答出数）。
 * - 登录态来自 auth.setup.ts；
 * - 大模型管理 /llm：列表渲染且包含实例配置的模型（如 mock-stream-llm）；
 * - 助理管理 /agent：列表渲染且包含走查目标助理；
 * - 问答出数主链路见 chatbi.spec.ts（AG-UI 流）与 agui-stream.spec.ts（事件契约）。
 */
import { expect, test, type Page } from "@playwright/test";
import { visible } from "./support/chatbi";
import { env } from "./support/env";

let page: Page;

test.beforeAll(async ({ browser }) => {
  page = await browser.newPage();
});

test.afterAll(async () => {
  await page.close();
});

test("大模型管理：/llm 列表渲染且含实例配置模型", async () => {
  await page.goto("/webapp/llm");
  const table = page.locator(".ant-table");
  await expect(table.first()).toBeVisible({ timeout: 60_000 });
  // 实例侧已配置的模型（mock LLM，env.e2e 指向自建网关）出现在列表中
  await expect(
    visible(page.getByText(/mock|n1|OpenAI模型DEMO/).first())
  ).toBeVisible({ timeout: 30_000 });
});

test("助理管理：/agent 列表渲染且含走查目标助理", async () => {
  await page.goto("/webapp/agent");
  const cards = page.locator(".ant-table, .ant-card");
  await expect(cards.first()).toBeVisible({ timeout: 60_000 });
  await expect(
    visible(page.getByText(/超音数分析助手|E2E join 探测助手|smoke-think-agent/).first())
  ).toBeVisible({ timeout: 30_000 });
});
