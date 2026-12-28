/**
 * 历史问答卡片重建（refresh rehydrate）验收（bunyip / owner bug 反馈）：
 *   1. 提问出图 → 刷新 → 历史卡片完整：A2UI surface 重建（同 surfaceId）、六个信息 Tab、
 *      图表渲染、导出可用，不再出现「数据查询失败」或空数据集；
 *   2. 失败 run 刷新后显示真实原因：解析大模型不可达时 run 落 FAILED 终态，
 *      刷新后展示失败原因而不是「数据库繁忙」/空卡片（兼容 issue #53 机制）。
 * AG-UI 之前的旧历史记录按原渲染路径展示，不在本用例覆盖（后端不重建 a2uiMessages，前端走原分支）。
 */
import { expect, test, type Page } from "@playwright/test";
import {
  askQuestion,
  chatInput,
  openChatPage,
  screenshot,
  startNewConversation,
  waitForAnswerCard,
} from "./support/chatbi";
import { env } from "./support/env";

/** 浏览器密码密文（'123456'，见 support/account.ts），供 API 登录取 token */
const PASSWORD_CIPHER = "e6+jQ26AESREiBBuKM1u1A==";

const QUESTION = "各公司名称的探测金额是多少";

async function apiToken(baseUrl: string): Promise<string> {
  const login = await fetch(`${baseUrl}/api/auth/user/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ name: env.e2eUser || "e2e_bot", password: PASSWORD_CIPHER }),
  }).then((r) => r.json() as Promise<{ code?: number; data?: string }>);
  if (login.code !== 200 || !login.data) {
    throw new Error(`API 登录失败：${JSON.stringify(login)}`);
  }
  return login.data;
}

let page: Page;

test.beforeAll(async ({ browser }) => {
  const context = await browser.newContext();
  page = await context.newPage();
});

test.describe.configure({ mode: "serial" });

test("提问出图 → 刷新 → 历史卡片完整重建 A2UI surface", async ({ browser }, testInfo) => {
  const p = await browser.newPage();
  await openChatPage(p, Number(process.env.E2E_AG_UI_AGENT_ID ?? env.agentId ?? 6));
  const input = chatInput(p);
  await startNewConversation(p);
  await askQuestion(p, input, QUESTION);
  await waitForAnswerCard(p);
  // 环境无关（item 9）：截图落用例输出目录（testInfo.outputPath），不写 /tmp 平台路径
  await p.screenshot({ path: testInfo.outputPath("history-before-refresh.png"), fullPage: true });

  await p.reload();
  const input2 = chatInput(p);
  await input2.waitFor({ state: "visible", timeout: 30_000 });
  // 条件等待（原固定 sleep 5s）：A2UI surface 重建完成后再截图
  await expect(p.locator(".a2ui-renderer").first()).toBeVisible({ timeout: 30_000 });
  await p.screenshot({ path: testInfo.outputPath("history-after-refresh.png"), fullPage: true });

  // 不再出现「数据查询失败」
  await expect(p.getByText("数据查询失败")).toHaveCount(0);

  // A2UI surface 重建：v3 workflow 三节点（意图解析/SQL生成/数据查询）+ 顶部思考过程
  await expect(p.locator(".a2ui-renderer").first()).toBeVisible();
  await expect(p.getByText("意图解析").first()).toBeVisible();
  await expect(p.getByText(/SQL生成/).first()).toBeVisible();
  await expect(p.getByText(/数据查询/).first()).toBeVisible();

  // 图表渲染（ResultView 默认图表视图 canvas）
  await expect(p.locator(".a2ui-renderer canvas").first()).toBeVisible({ timeout: 30_000 });

  // SQL 生成节点展开后五个 SQL Tab 齐全
  await p.locator(".a2ui-workflow-node-toggle:visible").last().click();
  await expect(p.getByRole("tab", { name: "最终执行SQL" })).toBeVisible({ timeout: 30_000 });
  await expect(p.getByText("召回信息").first()).toBeVisible();

  // 导出数据/导出图片可用（ResultView 内未置灰）
  const exportData = p.getByText("导出数据").first();
  await expect(exportData).toBeVisible();
  await expect(exportData).toBeEnabled();
  await p.close();
});

test("失败 run 刷新后显示真实原因", async ({ browser }, testInfo) => {
  const baseUrl = env.baseUrl;
  const token = await apiToken(baseUrl);
  const authHeaders = { Authorization: `Bearer ${token}` };

  // 专用不可达 chat model + agent（隔离：测完删除，不影响其他用例的 mock 模型）
  const model = await fetch(`${baseUrl}/api/chat/model`, {
    method: "POST",
    headers: { "Content-Type": "application/json", ...authHeaders },
    body: JSON.stringify({
      name: "e2e-unreachable-llm",
      description: "e2e: 失败 run 历史展示真实原因（不可达 LLM）",
      config: {
        provider: "OPEN_AI",
        baseUrl: "http://127.0.0.1:9/v1",
        apiKey: "sk-e2e",
        modelName: "none",
        temperature: 0.0,
        timeOut: 5,
        maxRetries: 0,
      },
    }),
  }).then((r) => r.json() as Promise<{ data?: { id?: number } }>);
  const modelId = model?.data?.id;
  expect(modelId).toBeTruthy();

  const agent = await fetch(`${baseUrl}/api/chat/agent`, {
    method: "POST",
    headers: { "Content-Type": "application/json", ...authHeaders },
    body: JSON.stringify({
      name: "e2e-fail-run-agent",
      description: "e2e: 绑数据集但 LLM 不可达（解析必失败）",
      status: 1,
      enableSearch: 0,
      enableFeedback: 0,
      // 绑数据集但 chat model 不可达：语义解析必失败 → AG-UI RUN_ERROR → FAILED 终态 + 真实原因
      // （不绑数据集时闲聊插件会给出 PLAIN_TEXT 候选，不会走失败路径）
      toolConfig: JSON.stringify({
        tools: [{ id: "1", type: "DATASET", dataSetIds: [1] }],
        simpleMode: false,
        debugMode: true,
      }),
      chatAppConfig: {
        S2SQL_PARSER: {
          name: "S2SQL解析",
          prompt: "{{question}}",
          enable: true,
          chatModelId: modelId,
        },
      },
    }),
  }).then((r) => r.json() as Promise<{ data?: { id?: number } }>);
  const agentId = agent?.data?.id;
  expect(agentId).toBeTruthy();

  const p = await browser.newPage();
  try {
    await openChatPage(p, agentId!);
    const input = chatInput(p);
    await startNewConversation(p);
    // 无候选解析：AG-UI run 落 RUN_ERROR + FAILED 终态，卡片展示真实原因（条件等待，原固定 sleep 8s）
    await askQuestion(p, input, "帮我讲个睡前故事");
    await expect(
      p.getByText(/解析过程发生异常|失败|错误/i).first(),
      "失败 run 应展示失败原因",
    ).toBeVisible({ timeout: 30_000 });

    // 刷新：历史项按 FAILED 终态展示真实原因（条件等待，原固定 sleep 3s）
    await p.reload();
    await chatInput(p).waitFor({ state: "visible", timeout: 30_000 });
    await p.screenshot({ path: testInfo.outputPath("failed-run-after-refresh.png"), fullPage: true });
    await expect(p.getByText("数据库繁忙")).toHaveCount(0);
    await expect(
      p.getByText(/解析过程发生异常|失败|错误/i).first(),
      "刷新后历史卡片应展示真实失败原因",
    ).toBeVisible({ timeout: 30_000 });
  } finally {
    await p.close();
    // 清理：先删 agent 再删 model（agent id 在 agent 列表里）
    if (agentId) {
      await fetch(`${baseUrl}/api/chat/agent/${agentId}`, {
        method: "DELETE",
        headers: authHeaders,
      }).catch(() => undefined);
    }
    if (modelId) {
      await fetch(`${baseUrl}/api/chat/model/${modelId}`, {
        method: "DELETE",
        headers: authHeaders,
      }).catch(() => undefined);
    }
  }
});
