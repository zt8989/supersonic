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
import { env } from "./env";

type Scope = Locator | Page;

/** openai_mock.py 的请求日志（路径经 env.ts 参数化，缺省系统临时目录下 openai_mock_requests.log）。 */
export const MOCK_LOG = env.thinkMockLog;

/** openai_mock.py 监听地址（必填，env.ts requireEnv 注入，无 host 兑底——缺失即 fail-fast 报变量名；
 *  容器部署常见值 host.docker.internal、原生部署常见值 127.0.0.1，历史地址 172.18.0.1 在容器网络重建后
 *  不可达，见 e2e-spec.md「夹具与环境恢复」）。 */
export const MOCK_BASE_URL = env.thinkMockBaseUrl;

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
        // 不再固定 sleep 300ms：过滤后选项的可见性由下面 option.click() 的自动等待兜底（actionTimeout 内条件等待）
      } else {
        const holder = dropdown.locator(".rc-virtual-list-holder");
        for (let i = 0; i < 20 && !(await option.isVisible().catch(() => false)); i++) {
          await holder.evaluate((el) => {
            el.scrollTop += 80;
          }).catch(() => {});
          // 条件等待（原固定 sleep 100ms）：滚动后选项出现即走，单次 500ms 上限
          await option.waitFor({ state: "visible", timeout: 500 }).catch(() => {});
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

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

/** mock 日志中是否已有某 CASE 标记（超时归因用）。 */
export async function mockLogHasTag(tag: string): Promise<boolean> {
  const text = await readFile(MOCK_LOG, "utf8");
  return text.includes(`== CASE ${tag} `);
}

/** 读取 mock 日志尾部（超时归因用）。 */
export async function readMockLogTail(maxLines = 40): Promise<string> {
  const text = await readFile(MOCK_LOG, "utf8");
  const lines = text.split("\n");
  return lines.slice(Math.max(0, lines.length - maxLines)).join("\n");
}

/**
 * 条件等待：mock 日志里 CASE 标记之后出现指定模型的 reasoning_effort 事件即返回
 * （事件到达即返回，不空等；Round C 复盘 item 2：替换 300s×2 空轮询，占套件 59%）。
 *
 * 超时必须透传归因，不得静默空等：抛错时给出——哪个事件没来（标记 + 模型名）、
 * mock 日志在哪（路径 + 标记是否已写入）、日志尾部，以及三条排查指向。
 */
export async function waitForEffortEvents(
  tag: string,
  modelName: string,
  opts?: { timeoutMs?: number; intervalMs?: number },
): Promise<string[]> {
  const timeoutMs = opts?.timeoutMs ?? env.mockEventTimeoutMs;
  const intervalMs = Math.min(opts?.intervalMs ?? env.mockPollIntervalMs, 5_000);
  const deadline = Date.now() + timeoutMs;
  let efforts: string[] = [];
  let firstReadError: unknown;
  while (Date.now() < deadline) {
    try {
      efforts = await readEffortsAfter(tag, modelName);
      if (efforts.length > 0) {
        return efforts;
      }
    } catch (err) {
      // 日志尚未创建/标记尚未写入：继续轮询，超时归因时带上首次读取异常
      firstReadError ??= err;
    }
    await sleep(intervalMs);
  }
  const hasTag = await mockLogHasTag(tag).catch(() => false);
  const tail = await readMockLogTail().catch(() => "<日志不可读>");
  throw new Error(
    `[透传归因] 等待 reasoning_effort 事件超时（上限 ${timeoutMs}ms，轮询 ${intervalMs}ms）\n` +
      `- 未到事件：CASE 标记 "${tag}" 之后一直没出现模型 "${modelName}" 的请求\n` +
      `- mock 请求日志：${MOCK_LOG}${hasTag ? "（CASE 标记已写入）" : "（CASE 标记不存在——markMockLog 未生效或写入的是别的日志文件）"}\n` +
      `- 日志尾部（最近 40 行）：\n${tail}\n` +
      `- 排查指向：① 实例是否真的发起 LLM 调用（看实例侧日志：解析链路是否走到 chat model 调用）；` +
      `② E2E_THINK_MOCK_BASE_URL 指向的 mock/代理进程是否存活、实例容器能否可达该地址；` +
      `③ 助理绑定的 chatModelId 是否为本用例模型（用例模型被删/改名后落库指针悬空）\n` +
      (firstReadError ? `- 首次读取日志异常：${String(firstReadError)}` : ""),
  );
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
    // 条件等待（原固定 sleep 400ms）：下拉真正关闭后再重开，避免下轮 openDropdown 点到未关完的浮层
    await page
      .locator(".ant-select-dropdown")
      .filter({ visible: true })
      .first()
      .waitFor({ state: "hidden", timeout: 2_000 })
      .catch(() => {});
  }
  throw new Error(`下拉选项不匹配：期望 ${JSON.stringify(expected)}，实际 ${JSON.stringify(last)}`);
}
