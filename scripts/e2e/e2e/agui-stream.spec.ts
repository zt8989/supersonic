/**
 * AG-UI 事件协议 + A2UI 渲染 E2E（POST /api/chat/query/stream）。
 *
 * HTTP 级（node fetch 直读 SSE）：
 *   1. LLM 路径（mock S2SQL LLM）：完整事件链 RUN_STARTED → 5 个解析阶段 TOOL_CALL_* →
 *      STATE_SNAPSHOT → sql_execute → TOOL_CALL_RESULT → STATE_DELTA → CUSTOM(a2ui)* →
 *      RUN_FINISHED；SQL 只在服务端，载荷字段齐全；
 *   2. 规则路径（disableLLM=true）同样跑通完整事件链；
 *   3. 旧端点 /api/chat/query/parse/stream 已退役（404）；
 *   4. runId 幂等：重复 runId 落 RUN_ERROR(code=duplicate_run_id)。
 *
 * 浏览器级：在聊天页发起问答，断言前端只请求 /chat/query/stream（不走 REST parse/execute），
 * 答案卡出现且结果表/图表渲染（A2UI 受限组件目录 → A2uiRenderer/ChatMsg）。
 *
 * 运行：scripts/e2e 目录内 `npx playwright test agui-stream.spec.ts`。
 * 配置：.env.e2e 增加 E2E_AG_UI_AGENT_ID（默认 6 = E2E join 探测助手，绑 mock S2SQL LLM）、
 * E2E_AG_UI_QUESTION（默认「各公司名称的探测金额是多少」）。
 */
import { expect, test, type Page } from "@playwright/test";
// eslint-disable-next-line @typescript-eslint/no-var-requires
import CryptoJSModule from "crypto-js";
const CryptoJS = CryptoJSModule as any;
import {
  chatInput,
  openChatPage,
  screenshot,
  startNewConversation,
  visible,
} from "./support/chatbi";
import { env } from "./support/env";

const AGENT_ID = Number(process.env.E2E_AG_UI_AGENT_ID ?? env.agentId ?? 6);
const QUESTION =
  process.env.E2E_AG_UI_QUESTION ?? "各公司名称的探测金额是多少";

/** 期望的解析阶段（事件顺序契约的前半段） */
const PARSE_STAGES = [
  "schema_mapping",
  "intent_parse",
  "sql_generate",
  "sql_correct",
  "sql_translate",
];

interface SseEvent {
  type: string;
  runId?: string;
  toolCallName?: string;
  snapshot?: { queryId?: number; candidates?: Record<string, unknown>[] };
  deltaOps?: { op: string; path: string; value: unknown }[];
  content?: Record<string, unknown>;
  name?: string;
  value?: Record<string, unknown>;
  code?: string;
  message?: string;
}

/** 登录拿 token（与 auth.setup.ts 的表单登录等价的 API 直连）。 */
async function loginToken(): Promise<string> {
  // 密码按前端 encryptPassword 口径 AES-ECB-PKCS7（key=supersonic@2024）加密
  const key = CryptoJS.enc.Utf8.parse("supersonic@2024");
  const encrypted = CryptoJS.AES.encrypt(
    CryptoJS.enc.Utf8.parse(env.adminPassword),
    key,
    { mode: CryptoJS.mode.ECB, padding: CryptoJS.pad.Pkcs7 }
  ).toString();
  const resp = await fetch(`${env.baseUrl}/api/auth/user/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ name: env.adminUser, password: encrypted }),
  });
  const payload = (await resp.json()) as { code: number; data: string };
  expect(payload.code).toBe(200);
  return payload.data;
}

/** 发起一次 stream run 并解析全部 SSE 事件。 */
async function runStream(
  token: string,
  body: Record<string, unknown>
): Promise<{ status: number; events: SseEvent[] }> {
  const resp = await fetch(`${env.baseUrl}/api/chat/query/stream`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${token}`,
    },
    body: JSON.stringify(body),
  });
  const text = await resp.text();
  const events: SseEvent[] = [];
  for (const frame of text.split("\n\n")) {
    const eventLine = frame
      .split("\n")
      .find((line) => line.startsWith("event:"));
    if (!eventLine) {
      continue;
    }
    const dataLine = frame
      .split("\n")
      .filter((line) => line.startsWith("data:"))
      .map((line) => line.slice(5).trim())
      .join("");
    events.push(JSON.parse(dataLine) as SseEvent);
  }
  return { status: resp.status, events };
}

test.describe.configure({ mode: "serial" });

let token: string;

test.beforeAll(async () => {
  token = await loginToken();
});

test("HTTP：LLM 路径完整事件链（阶段 TOOL_CALL → STATE → RESULT → a2ui → FINISHED）", async ({}, testInfo) => {
  const { status, events } = await runStream(token, {
    queryText: QUESTION,
    chatId: 1,
    agentId: AGENT_ID,
  });
  expect(status).toBe(200);

  const types = events.map((event) => event.type);
  expect(types[0]).toBe("RUN_STARTED");
  expect(types[types.length - 1]).toBe("RUN_FINISHED");
  expect(types).not.toContain("RUN_ERROR");

  // 阶段顺序：5 个解析阶段 + sql_execute，每段 START→ARGS→END
  const toolNames = events
    .filter((event) => event.type === "TOOL_CALL_START")
    .map((event) => event.toolCallName);
  expect(toolNames).toEqual([...PARSE_STAGES, "sql_execute"]);

  // 所有事件带 runId/timestamp/schemaVersion
  const runId = events[0].runId;
  expect(runId).toBeTruthy();
  for (const event of events) {
    expect(event.runId).toBe(runId);
    expect(event.timestamp).toBeGreaterThan(0);
    expect(event.schemaVersion).toBe("1.0");
  }

  // STATE_SNAPSHOT：候选列表字段
  const snapshot = events.find((event) => event.type === "STATE_SNAPSHOT");
  expect(snapshot?.snapshot?.queryId).toBeGreaterThan(0);
  expect(snapshot?.snapshot?.candidates?.length).toBeGreaterThan(0);
  const candidate = snapshot!.snapshot!.candidates![0];
  expect(candidate).toHaveProperty("parseId");
  expect(candidate).toHaveProperty("s2sql");

  // TOOL_CALL_RESULT：queryId、行数、列结构
  const result = events.find((event) => event.type === "TOOL_CALL_RESULT");
  expect(result?.content?.queryId).toBeGreaterThan(0);
  expect(result?.content?.rowCount).toBeGreaterThan(0);
  expect(Array.isArray(result?.content?.columns)).toBe(true);

  // STATE_DELTA：最终 SQL + 执行状态
  const delta = events.find((event) => event.type === "STATE_DELTA");
  const patch = Object.fromEntries(
    (delta?.deltaOps ?? []).map((op) => [op.path, op.value])
  );
  expect(String(patch["/finalSql"])).toContain("SELECT");
  expect(patch["/executeState"]).toBe("SUCCESS");

  // a2ui：surface.create + 组件目录（chart/table）
  const a2ui = events.filter(
    (event) => event.type === "CUSTOM" && event.name === "a2ui"
  );
  expect(a2ui.length).toBeGreaterThanOrEqual(2);
  expect(a2ui[0].value?.action).toBe("surface.create");
  const componentTypes = a2ui
    .map((event) => (event.value?.component as any)?.type)
    .filter(Boolean);
  expect(componentTypes).toContain("chart");
  expect(componentTypes).toContain("table");

  await testInfo.attach("agui-llm-events.json", {
    body: JSON.stringify(events, null, 2),
    contentType: "application/json",
  });
});

test("HTTP：规则路径（disableLLM）同样走通完整事件链", async ({}, testInfo) => {
  const { status, events } = await runStream(token, {
    queryText: QUESTION,
    chatId: 1,
    agentId: AGENT_ID,
    disableLLM: true,
  });
  expect(status).toBe(200);
  const types = events.map((event) => event.type);
  expect(types[0]).toBe("RUN_STARTED");
  expect(types[types.length - 1]).toBe("RUN_FINISHED");
  expect(types).toContain("STATE_SNAPSHOT");
  expect(types).toContain("TOOL_CALL_RESULT");
  await testInfo.attach("agui-rule-events.json", {
    body: JSON.stringify(events, null, 2),
    contentType: "application/json",
  });
});

test("HTTP：旧端点 /parse/stream 已退役（404）", async () => {
  const resp = await fetch(`${env.baseUrl}/api/chat/query/parse/stream`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${token}`,
    },
    body: JSON.stringify({ queryText: QUESTION, chatId: 1, agentId: AGENT_ID }),
  });
  expect(resp.status).toBe(404);
});

test("HTTP：runId 幂等（重复 runId 落 RUN_ERROR）", async () => {
  const runId = `e2e-dup-${Date.now()}`;
  const first = runStream(token, {
    runId,
    queryText: QUESTION,
    chatId: 1,
    agentId: AGENT_ID,
  });
  // 第二个请求不等第一个结束就发：runId 在途即拒绝
  await new Promise((resolve) => setTimeout(resolve, 300));
  const second = await runStream(token, {
    runId,
    queryText: QUESTION,
    chatId: 1,
    agentId: AGENT_ID,
  });
  const error = second.events.find((event) => event.type === "RUN_ERROR");
  expect(error?.code).toBe("duplicate_run_id");
  await first;
});

let page: Page;

test.beforeAll(async ({ browser }) => {
  page = await browser.newPage();
});

test("浏览器：问答出图走 AG-UI 流（不调 REST parse/execute），A2UI 组件渲染", async ({}, testInfo) => {
  const streamCalls: string[] = [];
  const restCalls: string[] = [];
  page.on("request", (request) => {
    const url = request.url();
    if (url.includes("/chat/query/stream") && request.method() === "POST") {
      streamCalls.push(url);
    }
    if (
      /\/chat\/query\/(parse|execute)(\?|$)/.test(url) &&
      request.method() === "POST"
    ) {
      restCalls.push(url);
    }
  });

  await openChatPage(page, AGENT_ID);
  await startNewConversation(page);
  const input = chatInput(page);
  await input.fill(QUESTION);
  await input.press("Enter");

  // 答案卡出现（execute 结果渲染）
  await expect(visible(page.getByText(/^数据查询/)).first()).toBeVisible({
    timeout: 90_000,
  });
  // 结果表或图表渲染（A2UI chart/table → ChatMsg/Table/ECharts）
  await expect(
    page.locator(".ant-table, canvas[_echarts_instance_]").first()
  ).toBeVisible({ timeout: 60_000 });

  // 前端只走 AG-UI 流，SQL 不经过前端（无 REST parse/execute 请求）
  expect(streamCalls.length).toBeGreaterThanOrEqual(1);
  expect(restCalls).toHaveLength(0);

  await screenshot(testInfo, page, "agui-answer-card.png");
});
