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
import {
  decodeSse,
  extractA2uiMessages,
  makeA2uiMessageValidator,
  validateA2uiMessage,
  verifyWireEvents,
} from "./support/agui";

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
  threadId?: string;
  toolCallId?: string;
  toolCallName?: string;
  delta?: string | { op: string; path: string; value: unknown }[];
  snapshot?: Record<string, unknown>;
  content?: string;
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
  // 官方 @ag-ui/client 解码器解析 SSE（协议级解码，替代手写帧解析）
  const events = decodeSse(text) as SseEvent[];
  // 事件必须全部通过官方 @ag-ui/core schema 校验
  verifyWireEvents(events as any);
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

  // RUN_STARTED/RUN_FINISHED 带 runId（AG-UI v1.0 官方事件不含 timestamp/schemaVersion）
  const runId = events[0].runId;
  expect(runId).toBeTruthy();
  expect(events[events.length - 1].runId).toBe(runId);

  // STATE_SNAPSHOT：候选列表字段
  // RUN_STARTED：threadId（= chatId，AG-UI v1.0 为 string）
  const started = events.find((event) => event.type === "RUN_STARTED");
  expect(String(started?.threadId)).toBe("1");

  const snapshot = events.find((event) => event.type === "STATE_SNAPSHOT") as any;
  const snapshotPayload = snapshot?.snapshot as Record<string, any>;
  expect(snapshotPayload?.queryId).toBeGreaterThan(0);
  expect(snapshotPayload?.candidates?.length).toBeGreaterThan(0);
  expect(snapshotPayload?.candidates[0]).toHaveProperty("parseId");
  expect(snapshotPayload?.candidates[0]).toHaveProperty("s2sql");

  // TOOL_CALL_RESULT：content 为 JSON 字符串（AG-UI v1.0 契约）
  const result = events.find(
    (event) => event.type === "TOOL_CALL_RESULT"
  ) as any;
  const resultContent = JSON.parse(String(result?.content));
  expect(resultContent.queryId).toBeGreaterThan(0);
  expect(resultContent.rowCount).toBeGreaterThan(0);
  expect(Array.isArray(resultContent.columns)).toBe(true);

  // STATE_DELTA：delta 为 JSON Patch 数组，最终 SQL + 执行状态
  const delta = events.find((event) => event.type === "STATE_DELTA") as any;
  const patch = Object.fromEntries(
    (delta?.delta ?? []).map((op: any) => [op.path, op.value])
  );
  expect(String(patch["/finalSql"])).toContain("SELECT");
  expect(patch["/executeState"]).toBe("SUCCESS");

  // a2ui：官方 A2UI v1.0 消息 createSurface → updateDataModel → updateComponents
  const a2ui = extractA2uiMessages(events as any);
  expect(a2ui.length).toBe(3);
  for (const message of a2ui) {
    expect(message.version).toBe("1.0");
  }
  // createSurface：声明扩展目录 supersonic:chat（surfaceId 稳定）
  // ComponentId pattern 官方约束：仅 XID 字符（下划线/字母/数字，无连字符）
  expect(a2ui[0].createSurface?.surfaceId).toBe(
    `chat_${snapshotPayload.queryId}`
  );
  expect(a2ui[0].createSurface?.catalogId).toBe("supersonic:chat");
  // updateDataModel：数据与列结构在 dataModel（rows/columns/chartType/parseInfo）
  const dataModel = a2ui[1].updateDataModel?.value as Record<string, any>;
  expect(dataModel.queryId).toBe(snapshotPayload.queryId);
  expect(dataModel.chartType).toBeTruthy();
  expect(dataModel.rows.length).toBeGreaterThan(0);
  expect(dataModel.parseInfo?.finalSql).toContain("SELECT");
  expect(Array.isArray(dataModel.parseInfo?.metrics)).toBe(true);
  // updateComponents：root 必填；标准 Tabs 承载 图表/数据/召回信息/SQL 信息 Tab
  const components = a2ui[2].updateComponents?.components as any[];
  const root = components.find((c) => c.id === "root");
  const tabsComp = components.find((c) => c.component === "Tabs");
  expect(root?.component).toBe("Column");
  expect(tabsComp).toBeTruthy();
  const tabTitles = (tabsComp?.tabs as any[]).map((tab) => tab.title);
  expect(tabTitles).toEqual([
    "图表",
    "数据",
    "召回信息",
    "LLM解析S2SQL",
    "修正S2SQL",
    "最终执行SQL",
  ]);
  const ids = components.map((c) => c.id);
  for (const id of ["chart_", "table_", "recall_", "parsed_sql_", "corrected_sql_", "final_sql_"]) {
    expect(ids.some((compId) => String(compId).startsWith(id))).toBe(true);
  }
  const correctedSqlView = components.find((c) => c.id === "corrected_sql_100") ??
    components.find((c) => String(c.id).startsWith("corrected_sql_"));
  expect(correctedSqlView?.editable).toBe(true);
  // 组件数据通过 @path 绑定 dataModel（为后续 updateComponents 原地刷新预留）
  const chartComp = components.find((c) => c.component === "Chart");
  expect(chartComp?.chartType).toEqual({ "@path": "/chartType" });
  expect(chartComp?.rows).toEqual({ "@path": "/rows" });
  // 官方 A2UI v1.0 JSON schema（vendored）逐条校验
  const validateA2ui = makeA2uiMessageValidator();
  for (const message of a2ui) {
    const errors = validateA2uiMessage(validateA2ui, message);
    expect(errors).toEqual([]);
  }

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

test("浏览器：问答出图走 AG-UI 流，A2UI Tabs（图表默认 + 数据/召回信息/SQL 信息）可切换", async ({}, testInfo) => {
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

  // A2UI Tabs：六个信息 Tab（图表默认选中 + 数据 + 召回信息 + 三个 SQL Tab）
  for (const title of ["数据", "召回信息", "LLM解析S2SQL", "修正S2SQL", "最终执行SQL"]) {
    await expect(page.getByRole("tab", { name: title })).toBeVisible({ timeout: 60_000 });
  }
  // 默认 Tab = 图表：ECharts 实例容器渲染（_echarts_instance_ 挂在容器 div 上）
  await expect(
    page.locator("[_echarts_instance_]").first()
  ).toBeVisible({ timeout: 60_000 });

  // 切到「数据」Tab：表格行渲染
  const dataTab = page.getByRole("tab", { name: "数据" });
  await dataTab.click();
  await expect(page.locator(".ant-table-tbody tr").first()).toBeVisible({
    timeout: 60_000,
  });

  // 切到「最终执行SQL」Tab：SQL 内容渲染
  const sqlTab = page.getByRole("tab", { name: "最终执行SQL" });
  await sqlTab.click();
  await expect(page.locator(".a2ui-sql-view-code, .a2ui-sql-view-editable").first())
    .toBeVisible({ timeout: 60_000 });
  await expect(
    page.locator(".a2ui-sql-view-code, .a2ui-sql-view-editable").first()
  ).toContainText(/SELECT/i, { timeout: 30_000 });

  // 前端只走 AG-UI 流，SQL 不经过前端（无 REST parse/execute 请求）
  expect(streamCalls.length).toBeGreaterThanOrEqual(1);
  expect(restCalls).toHaveLength(0);

  await screenshot(testInfo, page, "agui-answer-card.png");
});
