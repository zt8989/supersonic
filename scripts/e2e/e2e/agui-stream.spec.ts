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

const AGENT_ID = env.aguiAgentId;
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

// 复审 §5-4 串行组拆分：serial 只包浏览器用例（Round C 实测 agui-stream 组整组重跑冗余 ≈90s）。
// HTTP 级用例相互独立（各自 loginToken），不进 serial——失败重试只重跑本条；
// 浏览器用例共用 page 且按序走查，单独进 serial 组。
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

  // a2ui：官方 A2UI v1.0 消息分期下发（三节点 workflow：意图解析 → SQL 生成 → 数据查询）
  const a2ui = extractA2uiMessages(events as any);
  expect(a2ui.length).toBe(11);
  for (const message of a2ui) {
    expect(message.version).toBe("1.0");
  }
  // createSurface：声明扩展目录 supersonic:chat（surfaceId 稳定）
  // ComponentId pattern 官方约束：仅 XID 字符（下划线/字母/数字，无连字符）
  expect(a2ui[0].createSurface?.surfaceId).toBe(
    `chat_${snapshotPayload.queryId}`
  );
  expect(a2ui[0].createSurface?.catalogId).toBe("supersonic:chat");

  const componentsOf = (index: number) =>
    (a2ui[index].updateComponents?.components as any[]) ?? [];
  const dataModelOf = (index: number) =>
    (a2ui[index].updateDataModel?.value as Record<string, any>) ?? {};
  const byId = (components: any[], id: string) =>
    components.find((c) => c.id === id);

  // 第一批：意图解析节点先出现（root 只含 intent_node）
  const intentComponents = componentsOf(2);
  const intentNode = byId(intentComponents, `intent_node_${snapshotPayload.queryId}`);
  expect(intentNode?.component).toBe("WorkflowNode");
  expect(intentNode?.title).toBe("意图解析");
  expect(byId(intentComponents, `sql_node_${snapshotPayload.queryId}`)).toBeUndefined();

  // 第二批：SQL 生成节点出现（默认折叠 + 五个 SQL Tab + 动作按钮）
  const sqlComponents = componentsOf(4);
  const sqlNode = byId(sqlComponents, `sql_node_${snapshotPayload.queryId}`);
  expect(sqlNode?.collapsible).toBe(true);
  expect(sqlNode?.defaultCollapsed).toBe(true);
  const sqlTabTitles = (
    byId(sqlComponents, `sql_tabs_${snapshotPayload.queryId}`)?.tabs as any[]
  ).map((tab) => tab.title);
  expect(sqlTabTitles).toEqual([
    "Schema映射",
    "Few-shot示例",
    "LLM解析S2SQL",
    "修正S2SQL",
    "最终执行SQL",
  ]);

  // 第三批：数据查询节点骨架先出现（无耗时），数据到位后补耗时
  const skeletonComponents = componentsOf(6);
  const skeletonNode = byId(skeletonComponents, `result_node_${snapshotPayload.queryId}`);
  expect(skeletonNode?.title).toBe("数据查询");
  expect(skeletonNode?.costMs).toBeUndefined();

  // 终态组件表 + 数据模型
  const finalComponents = componentsOf(10);
  const dataModel = dataModelOf(9);
  const root = byId(finalComponents, "root");
  expect(root?.component).toBe("Column");
  const rootChildren = (root?.children as string[]).map((id) =>
    id.replace(/_\d+$/, "")
  );
  // 顶部思考过程节点（v4）+ 三节点
  expect(rootChildren).toEqual(["thinking_node", "intent_node", "sql_node", "result_node"]);
  const thinkingNode = byId(finalComponents, `thinking_node_${snapshotPayload.queryId}`);
  expect(thinkingNode?.component).toBe("ThinkingProcess");
  expect(dataModel.thinking?.text).toBeTruthy();
  expect(dataModel.thinking?.status).toBe("done");
  const resultNode = byId(finalComponents, `result_node_${snapshotPayload.queryId}`);
  expect(Number(resultNode?.costMs)).toBeGreaterThan(0);
  // updateDataModel：数据与列结构在 dataModel（rows/columns/chartType/parseInfo）
  expect(dataModel.queryId).toBe(snapshotPayload.queryId);
  expect(dataModel.chartType).toBeTruthy();
  expect(dataModel.rows.length).toBeGreaterThan(0);
  expect(dataModel.parseInfo?.finalSql).toContain("SELECT");
  expect(Array.isArray(dataModel.parseInfo?.metrics)).toBe(true);
  expect(Array.isArray(dataModel.parseInfo?.schemaMap)).toBe(true);
  // 组件 id 稳定（召回信息 + 三个 SQL Tab 的 SqlView/RecallInfo/SchemaMap/FewShotList）
  const ids = finalComponents.map((c) => c.id);
  for (const id of ["recall_", "parsed_sql_", "corrected_sql_", "final_sql_", "schema_map_", "fewshot_"]) {
    expect(ids.some((compId) => String(compId).startsWith(id))).toBe(true);
  }
  const correctedSqlView = finalComponents.find((c) => String(c.id).startsWith("corrected_sql_"));
  // SqlView 新契约（card-fix2 验收）：编辑/执行 SQL 入口已整体移除（对齐上游），SqlView 只读+复制
  // —— a2ui 组件不再声明 editable，且无编辑/重新执行类入口；旧断言 editable=true 必然失败
  expect(correctedSqlView?.editable, "SqlView 不应再声明 editable（编辑/执行入口已移除）").toBeUndefined();
  for (const comp of finalComponents) {
    expect(comp.editable, `组件 ${comp.id} 不应再声明 editable`).toBeUndefined();
  }
  // 组件数据通过 @path 绑定 dataModel（为后续 updateComponents 原地刷新预留）
  const resultView = finalComponents.find((c) => c.component === "ResultView");
  expect(resultView?.chartType).toEqual({ "@path": "/chartType" });
  expect(resultView?.rows).toEqual({ "@path": "/rows" });
  // 图表/数据 Switch 状态与正文共享（key = queryId）
  expect(resultView?.viewSwitchKey).toBe(String(snapshotPayload.queryId));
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
  // 第二个请求不等第一个结束就发：runId 在途即拒绝。这个 300ms 是竞态触发器（错峰），
  // 不是等待——不能改成条件等待，语义就是「第一个请求仍在途」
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

test.describe.serial("浏览器走查（共用 page，串行）", () => {
  test.beforeAll(async ({ browser }) => {
    page = await browser.newPage();
  });

  test("浏览器：v3 workflow 三节点布局（意图解析/SQL生成/数据查询）逐节点渲染可切换", async ({}, testInfo) => {
    const streamCalls: string[] = [];
    const restCalls: string[] = [];
    page.on("request", (request) => {
      const url = request.url();
      if (url.includes("/chat/query/stream") && request.method() === "POST") {
        streamCalls.push(url);
      }
      if (
        /\/chat\/query\/(parse|execute|queryData)(\?|$)/.test(url) &&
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

    // 意图解析节点：召回信息 Tab 可见（命中指标/维度；历史消息也有同名 Tab，取第一个）
    await expect(page.getByRole("tab", { name: "召回信息" }).first()).toBeVisible({ timeout: 60_000 });
    // 默认图表视图：ECharts 实例容器渲染（_echarts_instance_ 挂在容器 div 上）
    await expect(
      page.locator("[_echarts_instance_]").first()
    ).toBeVisible({ timeout: 60_000 });
    // Switch 在数据查询节点标题行右侧（原型 v6 对齐），默认图表视图：无表格
    const switchLocator = page.locator(".a2ui-result-view-switch:visible").last();
    await expect(switchLocator).toBeVisible({ timeout: 60_000 });
    await expect(page.locator(".a2ui-result-view .ant-table-tbody tr").first()).toHaveCount(0);

    // 图表类型下拉在图表视图右上角：折线图 → 柱状图 → 饼图实时切换（echarts 重建）
    const chartTypeSelect = page.locator(".a2ui-result-view-charttype:visible").last();
    await expect(chartTypeSelect).toBeVisible({ timeout: 60_000 });
    // 消息列表可能存在隐藏的历史副本节点：只取可见的那一份（live 卡片）作为断言范围
    const answerItem = page.locator(".ss-chat-item:has(.a2ui-result-view-charttype):visible").last();
    await chartTypeSelect.click();
    await page.getByRole("option", { name: "折线图" }).last().click();
    await expect(answerItem.locator(".ss-chat-metric-trend-flow-trend-chart")).toBeVisible({ timeout: 60_000 });
    await expect(answerItem.locator(".ss-chat-bar-chart")).toHaveCount(0);
    await chartTypeSelect.click();
    await page.getByRole("option", { name: "柱状图" }).last().click();
    await expect(answerItem.locator(".ss-chat-bar-chart")).toBeVisible({ timeout: 60_000 });
    await expect(answerItem.locator(".ss-chat-metric-trend-flow-trend-chart")).toHaveCount(0);
    await chartTypeSelect.click();
    await page.getByRole("option", { name: "饼图" }).last().click();
    await expect(answerItem.locator(".ss-chat-pie")).toBeVisible({ timeout: 60_000 });
    await expect(answerItem.locator(".ss-chat-bar-chart")).toHaveCount(0);

    // 图表/数据 Switch 二选一：切到「表格」后表格渲染、图表消失
    await switchLocator.click();
    await expect(page.locator(".a2ui-result-view .ant-table-tbody tr").first()).toBeVisible({
      timeout: 60_000,
    });
    await expect(answerItem.locator(".a2ui-result-view-chart")).toHaveCount(0);
    await expect(answerItem.locator("[_echarts_instance_]")).toHaveCount(0);

    // SQL 生成节点默认折叠：展开后五个 SQL Tab 齐全
    await page.locator(".a2ui-workflow-node-toggle:visible").last().click();
    for (const title of ["Schema映射", "Few-shot示例", "LLM解析S2SQL", "修正S2SQL", "最终执行SQL"]) {
      await expect(page.getByRole("tab", { name: title }).first()).toBeVisible({ timeout: 60_000 });
    }

    // 切到「最终执行SQL」Tab：SqlView 只读 + 复制（新契约，card-fix2 验收）
    // —— 只读代码块（.a2ui-sql-view-code pre）渲染 SQL；无编辑态（.a2ui-sql-view-editable）、
    // 无「重新执行」编辑/执行入口；有「复制」按钮
    const sqlTab = page.getByRole("tab", { name: "最终执行SQL" }).last();
    await sqlTab.click();
    const sqlView = page.locator(".a2ui-sql-view:visible").last();
    const sqlCode = sqlView.locator(".a2ui-sql-view-code");
    await expect(sqlCode).toBeVisible({ timeout: 60_000 });
    await expect(sqlCode).toContainText(/SELECT/i, { timeout: 30_000 });
    await expect(page.locator(".a2ui-sql-view-editable")).toHaveCount(0);
    await expect(page.getByRole("button", { name: "重新执行" })).toHaveCount(0);
    await expect(sqlView.getByText("复制", { exact: true })).toBeVisible({ timeout: 30_000 });

    // 前端只走 AG-UI 流，SQL 不经过前端（无 REST parse/execute/queryData 同步请求）
    expect(streamCalls.length).toBeGreaterThanOrEqual(1);
    expect(restCalls).toHaveLength(0);

    await screenshot(testInfo, page, "agui-answer-card.png");
  });

  test("浏览器：单值结果只渲染指标卡（无图表/表格 Switch，不出 ECharts）", async ({}, testInfo) => {
    await openChatPage(page, AGENT_ID);
    await startNewConversation(page);
    const input = chatInput(page);
    await input.fill("超音数总数是多少");
    await input.press("Enter");

    // 数据查询节点出现：只渲染指标卡
    await expect(visible(page.getByText(/^数据查询/)).first()).toBeVisible({ timeout: 90_000 });
    await expect(page.locator(".a2ui-metric-card")).toBeVisible({ timeout: 60_000 });
    // 无图表/表格 Switch、无 ECharts（范围限定到含指标卡的这条消息，历史消息不受影响）
    const metricItem = page.locator(".ss-chat-item:has(.a2ui-metric-card):visible").last();
    await expect(metricItem.locator(".a2ui-result-view-switch")).toHaveCount(0);
    await expect(metricItem.locator("[_echarts_instance_]")).toHaveCount(0);

    await screenshot(testInfo, page, "agui-single-value-metric.png");
  });

  test("浏览器：三节点按序逐个出现（意图解析 → SQL生成 → 数据查询）", async ({}, testInfo) => {
    await openChatPage(page, AGENT_ID);
    await startNewConversation(page);
    const input = chatInput(page);
    // Node 侧 40ms 轮询 DOM，记录节点标题首次出现时间（逐节点出现，不做假动画）
    const seen: Record<string, number> = {};
    const askPromise = (async () => {
      await input.fill("各公司名称的探测金额是多少");
      await input.press("Enter");
    })();
    const t0 = Date.now();
    askPromise.catch(() => {});
    while (Date.now() - t0 < 120_000 && !seen["数据查询"]) {
      const text = await page.evaluate(() => document.body?.innerText || "");
      for (const name of ["意图解析", "SQL生成", "数据查询"]) {
        if (!seen[name] && text.includes(name)) {
          seen[name] = Date.now() - t0;
        }
      }
      await page.waitForTimeout(15);
    }
    await expect(visible(page.getByText(/^数据查询/)).first()).toBeVisible({ timeout: 60_000 });
    // 三个节点全部出现，且严格按序：意图解析 → SQL生成 → 数据查询
    expect(seen["意图解析"]).toBeDefined();
    expect(seen["SQL生成"]).toBeDefined();
    expect(seen["数据查询"]).toBeDefined();
    expect(seen["意图解析"], `首见耗时：${JSON.stringify(seen)}`).toBeLessThan(seen["SQL生成"]!);
    // SQL 生成节点与服务端自动执行的数据查询骨架几乎同时出现（execute 紧随解析），允许同一轮询拍到
    expect(seen["SQL生成"], `首见耗时：${JSON.stringify(seen)}`).toBeLessThanOrEqual(seen["数据查询"]!);

    await screenshot(testInfo, page, "agui-node-order.png");
  });

});