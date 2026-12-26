/**
 * 思考强度 E2E（issue：浏览器级验证「助理的大模型设置可以选思考强度」）共用工具。
 *
 * 页面动作：AntD Select 多选/单选的开启与选项读取、表单按 label 定位输入框；
 * API 动作：复用浏览器登录态（localStorage SUPERSONIC_TOKEN）直连实例 REST，
 * 用于创建辅助模型、改名、复制 toolConfig、清理测试数据；
 * Mock 日志：向 openai_mock.py 的请求日志追加 CASE 标记并按模型名过滤 reasoning_effort。
 */
import { appendFile, readFile } from "node:fs/promises";
import { expect, type Locator, type Page } from "@playwright/test";

type Scope = Locator | Page;

/** openai_mock.py 的请求日志（与实例所在宿主机约定，脚本在 ~/Documents/workspace/supersonic_deploy/）。 */
export const MOCK_LOG = process.env.E2E_THINK_MOCK_LOG || "/tmp/openai_mock_requests.log";

/** openai_mock.py 监听地址（实例容器经 host.docker.internal 访问宿主机；历史地址 172.18.0.1 在
 * 容器网络重建后不可达，见 e2e-spec.md「夹具与环境恢复」）。 */
export const MOCK_BASE_URL = process.env.E2E_THINK_MOCK_BASE_URL || "http://host.docker.internal:18081/v1";

/** 取浏览器登录态中的 token（与前端 AUTH_TOKEN_KEY 一致）。 */
export async function getToken(page: Page): Promise<string> {
  return page.evaluate(() => localStorage.getItem("SUPERSONIC_TOKEN") || "");
}

/** 在页面上下文里带 token 调实例 REST（同源，无需关心跨域与代理）。 */
export async function api<T = any>(
  page: Page,
  method: "GET" | "POST" | "PUT" | "DELETE",
  path: string,
  body?: unknown,
): Promise<T> {
  const token = await getToken(page);
  return page.evaluate(
    async ({ method, path, body, token }) => {
      const resp = await fetch(path, {
        method,
        headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
        body: body === undefined ? undefined : JSON.stringify(body),
      });
      return resp.json();
    },
    { method, path, body, token },
  );
}

/** 在可见作用域内按 FormItem label 找控件（AntD label 与控件同属 .ant-form-item）。 */
export function controlByLabel(scope: Scope, label: string): Locator {
  const pageOf = "page" in scope ? scope.page() : scope;
  return scope
    .locator(".ant-form-item", { has: pageOf.getByText(label, { exact: true }) })
    .locator(".ant-select, input, textarea")
    .filter({ visible: true })
    .first();
}

/** 打开一个 AntD Select 并等下拉就绪，返回当前可见的下拉浮层。 */
export async function openDropdown(page: Page, select: Locator): Promise<Locator> {
  const dropdownCount = await page.locator(".ant-select-dropdown").count();
  await select.click();
  // 排除处于关闭动画（slide-up-leave）的下拉节点：动画期间节点仍满足 visible，
  // 但选项 DOM 已被 AntD 清空，会被误读为空下拉（表现为 [] 不匹配）
  const dropdown = page
    .locator(
      ".ant-select-dropdown:not(.ant-slide-up-leave):not(.ant-slide-up-leave-start):not(.ant-slide-up-leave-active)",
    )
    .filter({ visible: true })
    .last();
  await dropdown.waitFor({ state: "visible" });
  // 等待选项节点真正挂载：切换模型会触发表单重渲染，可能在下拉刚打开时把它瞬间关闭，
  // 只等 visible 会在选项渲染前一帧读到 []。等不到就重新点开（最多 3 次）。
  for (let i = 0; i < 3; i++) {
    try {
      await dropdown
        .locator(".ant-select-item-option")
        .first()
        .waitFor({ state: "attached", timeout: 1500 });
      return dropdown;
    } catch {
      const anyVisible = await page.locator(".ant-select-dropdown").filter({ visible: true }).count();
      if (!anyVisible) {
        await select.click();
        await dropdown.waitFor({ state: "visible" });
      }
    }
  }
  return dropdown;
}

/** 读取下拉中选项标题（按 DOM 顺序，即渲染顺序）。 */
export async function optionTitles(dropdown: Locator): Promise<string[]> {
  return dropdown
    .locator(".ant-select-item-option")
    .evaluateAll((els) => els.map((e) => e.getAttribute("title") || ""));
}

/** 依次点选下拉选项（多选保持追加；单选即选中）。 */
export async function pickOptions(page: Page, dropdown: Locator, names: string[]): Promise<void> {
  for (const name of names) {
    const option = dropdown.locator(`.ant-select-item-option[title="${name}"]`);
    if (!(await option.isVisible().catch(() => false))) {
      // 列表虚拟化时选项可能未渲染：优先用搜索框过滤；无搜索框则滚动虚拟列表查找
      const search = dropdown.locator("input");
      if (await search.isVisible().catch(() => false)) {
        await search.fill(name);
        await page.waitForTimeout(300);
      } else {
        const holder = dropdown.locator(".rc-virtual-list-holder");
        for (let i = 0; i < 20 && !(await option.isVisible().catch(() => false)); i++) {
          await holder.evaluate((el) => {
            el.scrollTop += 80;
          }).catch(() => {});
          await page.waitForTimeout(100);
        }
      }
    }
    await option.click();
  }
}

/** 读取已选标签（多选 chip / 单选值文本）。 */
export async function selectedValues(select: Locator): Promise<string[]> {
  const items = select.locator(".ant-select-selection-item");
  const values: string[] = [];
  for (let i = 0; i < await items.count(); i++) {
    values.push((await items.nth(i).textContent())?.trim() || "");
  }
  return values;
}

/** 向 mock 请求日志写入 CASE 分隔标记，后续按标记之后的内容断言。 */
export async function markMockLog(tag: string): Promise<void> {
  await appendFile(MOCK_LOG, `== CASE ${tag} ${Date.now()}\n`);
}

/** 读取 mock 日志中某标记之后、指定模型名的所有 reasoning_effort 值。 */
export async function readEffortsAfter(tag: string, modelName: string): Promise<string[]> {
  const text = await readFile(MOCK_LOG, "utf8");
  const idx = text.lastIndexOf(`== CASE ${tag} `);
  if (idx === -1) {
    throw new Error(`mock 日志中找不到标记 == CASE ${tag}（${MOCK_LOG}）`);
  }
  return text
    .slice(idx)
    .split("\n")
    .filter((line) => line.includes(`"model": "${modelName}"`) || line.includes(`"model":"${modelName}"`))
    .map((line) => {
      const m = line.match(/"reasoning_effort":\s*"?([^",}]*)"?/);
      return m ? m[1] : "<absent>";
    });
}

/** AntD message toast 常驻时间短，用 toHaveText 轮询兜底。 */
export async function expectToast(page: Page, text: string): Promise<void> {
  await expect(
    page.locator(".ant-message").getByText(text, { exact: true }).first(),
  ).toBeVisible({ timeout: 15_000 });
}

/** 反复开合下拉直到选项与期望一致（联动渲染有一拍延迟），返回最终下拉；失败时抛出最后一次读取。 */
export async function expectDropdownTitles(
  page: Page,
  select: Locator,
  expected: string[],
): Promise<void> {
  let last: string[] = [];
  for (let i = 0; i < 5; i++) {
    const dropdown = await openDropdown(page, select);
    last = await optionTitles(dropdown);
    if (JSON.stringify(last) === JSON.stringify(expected)) {
      await page.keyboard.press("Escape");
      return;
    }
    await page.keyboard.press("Escape");
    await page.waitForTimeout(400);
  }
  throw new Error(`下拉选项不匹配：期望 ${JSON.stringify(expected)}，实际 ${JSON.stringify(last)}`);
}
