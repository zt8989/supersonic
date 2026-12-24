/**
 * ChatBI 走查的页面动作、接口解析与图表读取（auth.setup.ts 与 chatbi.spec.ts 共用）。
 */
import { writeFile } from "node:fs/promises";
import { expect, type Locator, type Page, type Response, type TestInfo } from "@playwright/test";
import { env } from "./env";

/** 聊天页路径（baseURL 之下）。 */
export const CHAT_PATH = "/webapp/chat/";

/**
 * 聊天页同时存在两套聊天 DOM：主聊天区，以及隐藏的悬浮聊天弹层（chatPopover，默认不展开）。
 * 所有页面定位都先排除不可见元素，否则严格模式会因重复匹配报错。
 */
export function visible(locator: Locator): Locator {
  return locator.filter({ visible: true });
}

/** 聊天输入框：AntD AutoComplete 的内部 input，前端固定 id=chatInput。 */
export function chatInput(page: Page): Locator {
  return visible(page.locator("#chatInput"));
}

/** parse 接口返回体（已剥掉 {code,data,msg} 包裹；带包裹时 code / msg 并入结果）。 */
export interface ParsePayload {
  code?: number;
  msg?: string;
  /** ParseStateEnum：COMPLETED / PENDING / FAILED */
  state?: string;
  selectedParses?: unknown[];
  candidateParses?: unknown[];
  queryId?: number;
  errorMsg?: string;
}

/** execute 接口返回体（已剥掉 {code,data,msg} 包裹；带包裹时 code / msg 并入结果）。 */
export interface ExecutePayload {
  code?: number;
  msg?: string;
  /** QueryState：SUCCESS / SEARCH_EXCEPTION / EMPTY / INVALID */
  queryState?: string;
  queryResults?: Record<string, unknown>[];
  queryMode?: string;
  /** 执行所用的解析信息；queryType 为 AGGREGATE / DETAIL / METRIC_TAG（页面上的「聚合模式 / 明细模式」） */
  chatContext?: { queryType?: string };
  errorMsg?: string;
}

export interface AskResult {
  parse: ParsePayload;
  execute: ExecutePayload;
}

/** 候选数 = 选中候选 + 备选候选。为 1 时前端直接执行；大于 1 时只渲染候选卡，等用户点选。 */
export function candidateCount(parse: ParsePayload): number {
  return (parse.selectedParses?.length ?? 0) + (parse.candidateParses?.length ?? 0);
}

/** 解析 / 执行接口的响应体可能带 {code,data,msg} 包裹，按特征字段判别；带包裹时把 code / msg 并进结果，断言失败时能看到后端错误。 */
function unwrap<T extends object>(body: unknown): T {
  if (body && typeof body === "object") {
    const candidate = body as Record<string, unknown>;
    if ("queryState" in candidate || "selectedParses" in candidate) {
      return candidate as T;
    }
    return { ...((candidate.data ?? {}) as object), code: candidate.code, msg: candidate.msg } as T;
  }
  return {} as T;
}

async function readJson(response: Response): Promise<unknown> {
  return response.json().catch(() => ({}));
}

/** 登录：走真实登录表单，断言登录框消失且离开登录页（跳转到 /webapp/ 下的管理页）。 */
export async function login(page: Page): Promise<void> {
  await page.goto("/");
  const userInput = page.getByPlaceholder(/^用户名/);
  await expect(userInput).toBeVisible();
  // Playwright 的 fill 会派发 input 事件，AntD 受控组件直接生效
  await userInput.fill(env.adminUser);
  await page.locator('input[type="password"]').fill(env.adminPassword);
  // AntD 两字按钮默认插入空格，渲染为「登 录」，正则兼容两种形态
  await page.getByRole("button", { name: /登\s*录/ }).click();
  await expect(userInput).toBeHidden();
  await expect(page).toHaveURL(/\/webapp\//);
  await expect(page).not.toHaveURL(/login/);
}

/** 进入指定助理的聊天页（默认 env.agentId），等待输入框就绪，返回输入框定位器。 */
export async function openChatPage(page: Page, agentId?: number | string): Promise<Locator> {
  await page.goto(`${CHAT_PATH}?agentId=${agentId ?? env.agentId}`);
  const input = chatInput(page);
  await expect(input).toBeVisible({ timeout: 90_000 });
  return input;
}

/** 点击「新对话」创建全新空会话。底部工具栏与右侧历史面板各有一个同名可见入口，都能创建新会话，取 DOM 顺序第一个。 */
export async function startNewConversation(page: Page): Promise<void> {
  await visible(page.getByText("新对话", { exact: true })).first().click();
  // 新会话没有历史消息，只显示助理欢迎语「…将与您对话，试着问：」+ 示例问题
  await expect(visible(page.getByText(/试着问/))).toBeVisible();
}

/**
 * 发送问题，等待回答产生：
 * - 新链路（AG-UI 全链路流）：等 /chat/query/stream（SSE）响应，从事件流归约出
 *   parse（候选数）与 execute（queryState/rows）等价载荷；
 * - 旧链路回退（REST parse+execute）：接口返回体直接作为载荷。
 * 等待都在发送前注册，避免响应紧跟发送时漏接。
 */
export async function askQuestion(page: Page, input: Locator, question: string): Promise<AskResult> {
  const streamResponsePromise = page.waitForResponse(
    (response) =>
      response.url().includes("/chat/query/stream") && response.request().method() === "POST",
    { timeout: 180_000 }
  );
  const parseResponsePromise = page.waitForResponse(
    (response) =>
      response.url().includes("/chat/query/parse") &&
      !response.url().includes("/stream") &&
      response.request().method() === "POST",
    { timeout: 180_000 }
  );
  const executeResponsePromise = page.waitForResponse(
    (response) =>
      response.url().includes("/chat/query/execute") && response.request().method() === "POST",
    { timeout: 180_000 }
  );
  // 挂起未消费的等待，避免超时后成为未处理的 rejection
  [parseResponsePromise, executeResponsePromise].forEach((promise) => promise.catch(() => {}));

  await input.fill(question);
  await input.press("Enter");

  const streamResponse = await streamResponsePromise;
  const streamText = await streamResponse.text().catch(() => "");
  const streamEvents = parseSseEvents(streamText);
  if (streamEvents.length > 0) {
    return askResultFromAgUiEvents(streamEvents);
  }

  // 旧链路回退：REST parse + execute
  const parse = unwrap<ParsePayload>(await readJson(await parseResponsePromise));
  const execute = unwrap<ExecutePayload>(await readJson(await executeResponsePromise));
  return { parse, execute };
}

interface AgUiSseEvent {
  type?: string;
  toolCallName?: string;
  snapshot?: { candidates?: unknown[]; queryId?: number };
  deltaOps?: { op: string; path: string; value: unknown }[];
  content?: Record<string, unknown>;
  name?: string;
  value?: Record<string, unknown>;
  code?: string;
  message?: string;
}

function parseSseEvents(text: string): AgUiSseEvent[] {
  const events: AgUiSseEvent[] = [];
  for (const frame of text.split("\n\n")) {
    const lines = frame.split("\n");
    const eventLine = lines.find((line) => line.startsWith("event:"));
    if (!eventLine) {
      continue;
    }
    const dataText = lines
      .filter((line) => line.startsWith("data:"))
      .map((line) => line.slice(5).trim())
      .join("");
    try {
      events.push(JSON.parse(dataText) as AgUiSseEvent);
    } catch {
      // 忽略残帧
    }
  }
  return events;
}

/** AG-UI 事件流 → AskResult 等价载荷：候选取自 STATE_SNAPSHOT，执行结果取自 STATE_DELTA + a2ui table。 */
function askResultFromAgUiEvents(events: AgUiSseEvent[]): AskResult {
  const snapshot = events.find((event) => event.type === "STATE_SNAPSHOT");
  const delta = events.find((event) => event.type === "STATE_DELTA");
  const toolResult = events.find((event) => event.type === "TOOL_CALL_RESULT");
  const runError = events.find((event) => event.type === "RUN_ERROR");
  const patch = Object.fromEntries((delta?.deltaOps ?? []).map((op) => [op.path, op.value]));
  const table = events
    .filter((event) => event.type === "CUSTOM" && event.name === "a2ui")
    .map((event) => (event.value?.component as Record<string, unknown>) ?? {})
    .find((component) => component.type === "table");
  const parse: ParsePayload = {
    state: runError ? "FAILED" : "COMPLETED",
    selectedParses: (snapshot?.snapshot?.candidates ?? []) as unknown[],
    queryId: (snapshot?.snapshot?.queryId as number) ?? undefined,
    errorMsg: runError?.message,
  };
  const execute: ExecutePayload = {
    queryState: (patch["/executeState"] as string) ?? (runError ? "FAILED" : undefined),
    queryResults: (table?.data as Record<string, unknown>[]) ?? [],
    errorMsg: runError?.message,
  };
  return { parse, execute };
}

/** 等答案卡的「数据查询」步骤出现在 DOM 中（execute 已返回，步骤条与结果区随之渲染；步骤文案形如「数据查询(耗时: 99ms)」）。 */
export async function waitForAnswerCard(page: Page): Promise<void> {
  await expect(visible(page.getByText(/^数据查询/)).first()).toBeVisible({ timeout: 60_000 });
}

/** 提取一行结果里的数值：兼容数字字符串、千分位与百分号；空值、日期等非数字文本忽略。 */
export function numericValues(row: Record<string, unknown>): number[] {
  return Object.values(row)
    .map((value) => {
      if (typeof value === "number") {
        return value;
      }
      const text = String(value ?? "").trim();
      return text === "" ? NaN : Number(text.replace(/[,_%]/g, ""));
    })
    .filter((value) => Number.isFinite(value));
}

/** 关键状态截图：写入用例输出目录（test-results/<用例>/）并附加到报告。 */
export async function screenshot(testInfo: TestInfo, page: Page, name: string): Promise<void> {
  const path = testInfo.outputPath(name);
  await page.screenshot({ path });
  await testInfo.attach(name, { path, contentType: "image/png" });
}

/** JSON 落盘为用例输出目录下的附件并挂到报告。 */
export async function attachJson(testInfo: TestInfo, name: string, data: unknown): Promise<void> {
  const path = testInfo.outputPath(name);
  await writeFile(path, JSON.stringify(data, null, 2), "utf-8");
  await testInfo.attach(name, { path, contentType: "application/json" });
}

/** 结果行落盘为用例输出目录下的 JSON 并附加到报告，便于事后核对 LLM 解析的非确定性。 */
export async function attachRows(testInfo: TestInfo, name: string, rows: Record<string, unknown>[]): Promise<void> {
  await attachJson(testInfo, name, rows);
}

/** 折线图的 ECharts option 摘要（#36 回归断言用）。 */
export interface TrendChartShape {
  seriesCount: number;
  seriesNames: string[];
  xAxisData: unknown[];
  legend: unknown;
}

/**
 * 读取页面上最后一个 ECharts 实例的 `getOption()`。
 *
 * echarts 的实例注册表在模块内部、页面上拿不到；但 MetricTrendChart 用 useRef 持有实例，
 * 所以从带 `_echarts_instance_` 属性的图表容器沿 React Fiber 向上，找到持有该实例的 useRef。
 * 图表未渲染或不是 React 挂载时返回 null。
 */
export async function readEChartsOption(page: Page): Promise<Record<string, any> | null> {
  return page.evaluate(() => {
    // 主聊天区与隐藏的悬浮聊天弹层（chatPopover）各有一套 DOM：只取可见容器，
    // 否则可能读到弹层里的图表实例（option 形态与主区不同导致误报）
    const containers = Array.from(document.querySelectorAll("[_echarts_instance_]"))
      .filter(el => (el as HTMLElement).offsetParent !== null);
    const el = containers[containers.length - 1] as (HTMLElement & Record<string, any>) | undefined;
    if (!el) {
      return null;
    }
    const fiberKey = Object.keys(el).find((key) => key.startsWith("__reactFiber$"));
    if (!fiberKey) {
      return null;
    }
    const isECharts = (value: unknown): value is { getOption: () => Record<string, any> } =>
      Boolean(value) && typeof value === "object" && typeof (value as { getOption?: unknown }).getOption === "function";

    let fiber: any = el[fiberKey];
    let depth = 0;
    while (fiber && depth < 200) {
      // 函数组件：hooks 链表，useRef 的 memoizedState 是 { current } 形态的 ref 对象
      let hook: any = fiber.memoizedState;
      let index = 0;
      while (hook && typeof hook === "object" && "memoizedState" in hook && index < 200) {
        const ref: any = hook.memoizedState;
        if (ref && typeof ref === "object" && "current" in ref && isECharts(ref.current)) {
          return ref.current.getOption();
        }
        hook = hook.next;
        index += 1;
      }
      // 类组件实例上的字段
      const instance: any = fiber.stateNode;
      if (instance && typeof instance === "object") {
        for (const value of Object.values(instance)) {
          if (isECharts(value)) {
            return value.getOption();
          }
        }
      }
      fiber = fiber.return;
      depth += 1;
    }
    return null;
  });
}

/** 把 ECharts option 压成 #36 回归断言需要的几个字段。 */
export function trendChartShape(option: Record<string, any> | null): TrendChartShape {
  const series: any[] = Array.isArray(option?.series) ? option.series : [];
  const xAxisList: any[] = Array.isArray(option?.xAxis) ? option.xAxis : [];
  return {
    seriesCount: series.length,
    seriesNames: series.map((item) => String(item?.name ?? "")),
    xAxisData: Array.isArray(xAxisList[0]?.data) ? xAxisList[0].data : [],
    legend: option?.legend ?? null,
  };
}
