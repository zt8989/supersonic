/**
 * 思考强度浏览器级 E2E（owner 口径）：
 * 1. 大模型管理：候选的思考强度为固定有序下拉多选（off→minimal→low→medium→high→xhigh→max，
 *    不支持自定义）；勾选后「连接测试」不报错、「保存」成功、列表与重新编辑回显一致。
 * 2. 助理管理 → 大模型配置：选定模型后出现「思考强度」单选，选项 = 该模型候选且顺序一致；
 *    选择后保存、重开回显；切换模型时选项随之变化且已选值重置；候选为空的模型不显示下拉。
 * 3. 对话透传：用该助理发起问答，openai_mock 捕获请求体，断言 reasoning_effort 为所选强度
 *    （off 时不出现；再改为 max 重复一次）。
 *
 * 前置（见 scripts/e2e/e2e-spec.md「思考强度」一节）：
 *   - 目标实例已启动（.env.e2e E2E_BASE_URL，admin 登录）；
 *   - 宿主机已起 openai_mock.py（脚本随仓库提供：python3 scripts/e2e/fixtures/openai_mock.py 18081，
 *     或 scripts/e2e/setup-env.sh mocks）：本机原生实例经 127.0.0.1:18081/v1、实例容器经
 *     host.docker.internal:18081/v1 访问；mock 请求日志缺省写系统临时目录
 *     openai_mock_requests.log（E2E_THINK_MOCK_LOG 可覆盖）；
 *   - 夹具已重建（scripts/e2e/setup-env.sh fixtures）：透传问答的前提是助理绑定了
 *     含艺人语义的 E2E 艺人信息数据集（维度「艺人」+ 指标「粉丝数」），否则解析链路
 *     不会发起 LLM 调用（Round C 缺口 #1）；
 *   - 运行：cd scripts/e2e && npm run test:e2e -- e2e/thinking-levels.spec.ts
 *
 * 说明：serial 组失败重试时整组重跑，且模块常量可能被重新求值——因此各用例的模型/助理
 * 一律通过名称前缀 + 最新 id 从实例 API 反查，不跨用例共享模块级常量。
 */
import { mkdir, readFile, writeFile } from "node:fs/promises";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { expect, test, type Locator, type Page } from "@playwright/test";
import { CHAT_PATH, chatInput, visible } from "./support/chatbi";
import { env, STORAGE_STATE_PATH } from "./support/env";
import {
  MOCK_BASE_URL,
  api,
  controlByLabel,
  expectDropdownTitles,
  expectToast,
  markMockLog,
  openDropdown,
  pickOptions,
  selectedValues,
  waitForEffortEvents,
} from "./support/thinking";

const FIXED_ORDER = ["off", "minimal", "low", "medium", "high", "xhigh", "max"];
const MODEL_A_LEVELS = ["minimal", "high", "xhigh"];
const MODEL_A_PREFIX = /^e2e-think-model-\d+$/;
const AGENT_PREFIX = /^e2e-think-agent-\d+$/;

let page: Page;
/** 助理管理用例落库的助理 id（对话透传用；失败重试时由用例内重新解析）。 */
let agentId = 0;

async function screenshot(name: string) {
  if (!page) {
    return;
  }
  await mkdir("test-results/thinking-levels", { recursive: true });
  const file = join("test-results/thinking-levels", name);
  await page.screenshot({ path: file, fullPage: true });
}

/** 反查最新的测试模型（按名称前缀取最大 id）。 */
async function latestModel(
  page: Page,
  pattern: RegExp,
  withLevels?: string[],
): Promise<{ id: number; name: string; modelName: string }> {
  const list = (await api(page, "GET", "/api/chat/model/getModelList")).data as any[];
  const found = (list || [])
    .filter((m) => pattern.test(m.name || ""))
    .sort((a, b) => b.id - a.id)
    .find((m) =>
      withLevels ? JSON.stringify(m.config?.thinkingLevels) === JSON.stringify(withLevels) : true,
    );
  expect(found, `应存在名称匹配 ${pattern} 的测试模型`).toBeTruthy();
  return { id: found.id, name: found.name, modelName: found.config.modelName };
}

/** 打开「大模型设置」弹窗并新建一个测试模型（UI 全链路），返回连接名称。 */
async function createModelViaUi(
  page: Page,
  name: string,
  levels: string[],
): Promise<string> {
  await page.goto("/webapp/llm");
  await visible(page.getByRole("button", { name: "创建大模型连接" })).click();
  const modal = page.locator(".ant-modal").filter({ hasText: "大模型设置" });
  await expect(modal).toBeVisible();

  await controlByLabel(modal, "连接名称").fill(name);
  await controlByLabel(modal, "BaseUrl").fill(MOCK_BASE_URL);
  await controlByLabel(modal, "ApiKey").fill("sk-test");
  await controlByLabel(modal, "ModelName").fill(name.replace("model-", "search-"));

  const levelsSelect = controlByLabel(modal, "候选的思考强度");
  const dropdown = await openDropdown(page, levelsSelect);
  if (levels.length) {
    await pickOptions(page, dropdown, levels);
    expect(await selectedValues(levelsSelect)).toEqual(levels);
  }
  await page.keyboard.press("Escape");

  await visible(modal.getByRole("button", { name: "连接测试" })).click();
  await expectToast(page, "连接测试通过");

  await visible(modal.getByRole("button", { name: /保\s*存/ })).click();
  await expectToast(page, "保存成功");
  await expect(modal).toBeHidden({ timeout: 15_000 });
  return name;
}

test.describe.serial("思考强度 E2E", () => {
  test("准备：mock 可达并创建辅助模型（候选乱序/候选为空）", async ({ browser }) => {
    test.setTimeout(300_000);
    const context = await browser.newContext({ storageState: STORAGE_STATE_PATH });
    page = await context.newPage();
    await page.goto("/webapp/");

    // 辅助模型 B：候选顺序故意乱序提交（max 在前），断言保存后按固定顺序回显为 low、max
    const suffix = Date.now();
    const createdB = await api(page, "POST", "/api/chat/model", {
      name: `e2e-think-modelB-${suffix}`,
      config: {
        provider: "OPEN_AI",
        baseUrl: MOCK_BASE_URL,
        apiKey: "sk-test",
        modelName: `e2e-think-search-${suffix}`,
        temperature: 0,
        timeOut: 60,
        thinkingLevels: ["max", "low"],
      },
    });
    expect(createdB.data?.id).toBeTruthy();
    const listB = (await api(page, "GET", "/api/chat/model/getModelList")).data as any[];
    const savedB = (listB || []).find((m) => m.id === createdB.data.id);
    // 后端校验并按固定候选顺序排序：max、low 落库为 low、max
    expect(savedB?.config?.thinkingLevels).toEqual(["low", "max"]);

    // 辅助模型 C：不配置候选思考强度（助理编辑页应隐藏下拉）
    const createdC = await api(page, "POST", "/api/chat/model", {
      name: `e2e-think-modelC-${suffix}`,
      config: {
        provider: "OPEN_AI",
        baseUrl: MOCK_BASE_URL,
        apiKey: "sk-test",
        modelName: `e2e-think-empty-${suffix}`,
        temperature: 0,
        timeOut: 60,
      },
    });
    expect(createdC.data?.id).toBeTruthy();

    // 对话透传用模型 D：候选含全部档位（off/xhigh/max 都可被助理选择）
    const createdD = await api(page, "POST", "/api/chat/model", {
      name: `e2e-think-modelD-${suffix}`,
      config: {
        provider: "OPEN_AI",
        baseUrl: MOCK_BASE_URL,
        apiKey: "sk-test",
        modelName: `e2e-think-full-${suffix}`,
        temperature: 0,
        timeOut: 60,
        thinkingLevels: FIXED_ORDER,
      },
    });
    expect(createdD.data?.id).toBeTruthy();
    const listD = (await api(page, "GET", "/api/chat/model/getModelList")).data as any[];
    const savedD = (listD || []).find((m) => m.id === createdD.data.id);
    expect(savedD?.config?.thinkingLevels).toEqual(FIXED_ORDER);
  });

  test("大模型管理：多选下拉、固定顺序、不可自定义、测试/保存/回显", async ({ browser }) => {
    const context = await browser.newContext({ storageState: STORAGE_STATE_PATH });
    page = await context.newPage();
    const modelName = `e2e-think-model-${Date.now()}`;
    await createModelViaUi(page, modelName, ["minimal", "high", "xhigh"]);

    // 列表回显：候选的思考强度列按固定顺序展示（列表分页时翻页查找）
    await page.goto("/webapp/llm");
    const row = await findRowAcrossPages(page, modelName);
    await expect(row).toContainText("minimal、high、xhigh");
    await screenshot("03-model-list.png");

    // 重新打开编辑：多选回显一致
    await row.getByText("编辑", { exact: true }).click();
    const editModal = page.locator(".ant-modal").filter({ hasText: "大模型设置" });
    await expect(editModal).toBeVisible();
    const editLevels = controlByLabel(editModal, "候选的思考强度");
    await expect(editLevels.locator(".ant-select-selection-item").filter({ visible: true }))
      .toHaveCount(3);
    expect((await selectedValues(editLevels)).sort()).toEqual(["high", "minimal", "xhigh"]);
    await screenshot("04-model-edit-reopen.png");
    await editModal.locator(".ant-modal-close").click();
    await expect(editModal).toBeHidden({ timeout: 15_000 });
  });

  test("助理管理：单选下拉联动、切换重置、候选为空隐藏、保存回显", async ({ browser }) => {
    const context = await browser.newContext({ storageState: STORAGE_STATE_PATH });
    page = await context.newPage();
    await page.goto("/webapp/");
    const modelA = await latestModel(page, MODEL_A_PREFIX, MODEL_A_LEVELS);
    const modelB = await latestModel(page, /^e2e-think-modelB-\d+$/, ["low", "max"]);
    const modelC = await latestModel(page, /^e2e-think-modelC-\d+$/);
    const agentName = `e2e-think-agent-${Date.now()}`;

    await page.goto("/webapp/agent");
    await visible(page.getByText("新建助理", { exact: true })).click();

    await controlByLabel(page, "名称").fill(agentName);
    await visible(page.getByText("大模型配置", { exact: true })).click();

    // S2SQL_PARSER 默认排第一位并处于选中态；确保其开关打开
    const firstAppCell = page.locator(`div[class*="agentChatModelCell"]`).first();
    const appSwitch = firstAppCell.locator("button[role='switch']");
    if ((await appSwitch.getAttribute("aria-checked")) === "false") {
      await appSwitch.click();
    }

    // 应用模型选模型 A → 思考强度下拉出现，选项 = 该模型候选且顺序一致
    const modelSelect = controlByLabel(page, "应用模型");
    const modelDropdown = await openDropdown(page, modelSelect);
    await pickOptions(page, modelDropdown, [modelA.name]);
    const levelSelect = controlByLabel(page, "思考强度");
    await expect(levelSelect).toBeVisible();
    // 选项 = 该模型勾选的候选，且顺序与固定顺序一致
    await expectDropdownTitles(page, levelSelect, MODEL_A_LEVELS);
    const levelDropdown = await openDropdown(page, levelSelect);
    await pickOptions(page, levelDropdown, ["xhigh"]);
    await page.keyboard.press("Escape");
    await screenshot("05-agent-level-xhigh.png");

    // 切换到候选不同的模型 B：选项变为 low、max 且已选值重置
    const modelDropdown2 = await openDropdown(page, modelSelect);
    await pickOptions(page, modelDropdown2, [modelB.name]);
    await expectDropdownTitles(page, levelSelect, ["low", "max"]);
    expect(await selectedValues(levelSelect)).toEqual([]);
    await screenshot("06-agent-switch-model-options-reset.png");

    // 切换到候选为空的模型 C：思考强度下拉不显示
    const modelDropdown3 = await openDropdown(page, modelSelect);
    await pickOptions(page, modelDropdown3, [modelC.name]);
    await expect(levelSelect).toBeHidden({ timeout: 15_000 });
    await screenshot("07-agent-empty-candidates-hidden.png");

    // 回到模型 A 并选 xhigh，保存
    const modelDropdown4 = await openDropdown(page, modelSelect);
    await pickOptions(page, modelDropdown4, [modelA.name]);
    await expectDropdownTitles(page, levelSelect, MODEL_A_LEVELS);
    const levelDropdown4 = await openDropdown(page, levelSelect);
    await pickOptions(page, levelDropdown4, ["xhigh"]);
    await page.keyboard.press("Escape");
    await visible(page.getByRole("button", { name: /保\s*存/ })).click();
    await expectToast(page, "保存成功");
    await screenshot("08-agent-saved.png");

    // 重新打开：回显 xhigh（点菜单里的「助理管理」做 SPA 内导航，硬刷新会被路由守卫重定向）
    // 本构建在 /agent 页面时激活菜单项渲染为 menuitem（无 link role），兼容两种形态
    const agentMenuEntry = page.getByRole("link", { name: "助理管理" });
    if ((await agentMenuEntry.count()) > 0) {
      await visible(agentMenuEntry).click();
    } else {
      await visible(page.getByRole("menuitem", { name: "助理管理" })).click();
    }
    await expect(visible(page.getByText(agentName, { exact: true })).first()).toBeVisible({ timeout: 30_000 });
    await visible(page.getByText(agentName, { exact: true })).first().click();
    await visible(page.getByText("大模型配置", { exact: true })).click();
    const reopened = controlByLabel(page, "思考强度");
    await expect(reopened).toBeVisible();
    expect(await selectedValues(reopened)).toEqual(["xhigh"]);
    await screenshot("09-agent-reopen-xhigh.png");

    // 记录助理 id（对话透传用），并把助理绑定到「含艺人语义」的夹具数据集，保证问答会真的调用解析 LLM。
    // Round C 复盘缺口 #1 根因：绑定缺艺人语义的数据集时，「艺人的粉丝数是多少」schema 映射零命中，
    // 解析链路不发 LLM 请求 → mock 请求日志零事件 → 透传断言 300s 空轮询。
    // 复审 MEDIUM-b + 缺口 #1：按【数据集名称】发现夹具数据集（不用 agent id 魔数/名称正则/
    // dataSetIds 硬编码兜底），绑定核对不过立即 fail-fast 并报绑定清单与修复指向（环境无关硬性审查项）。
    // 前提由夹具保证：setup-env.sh fixtures（build_join_fixtures.py / build_local_fixtures.py 幂等重建）
    // 会创建含维度「艺人」+指标「粉丝数」的 E2E 艺人信息数据集。
    const agents = (await api(page, "GET", "/api/chat/agent/getAgentList")).data as any[];
    const mine = agents.find((a) => a.name === agentName);
    expect(mine, "助理列表里应能找到新建助理").toBeTruthy();
    agentId = mine.id;
    const datasets: any[] = [];
    for (const dom of ["1", "5"]) {
      const resp = await api(page, "GET", `/api/semantic/dataSet/getDataSetList?domainId=${dom}`);
      datasets.push(...((resp.data ?? []) as any[]));
    }
    const bindingList = JSON.stringify(datasets.map((d) => ({ id: d.id, name: d.name })));
    const artistDs = datasets.find((d) => d.name === "E2E 艺人信息数据集");
    expect(
      artistDs,
      `夹具绑定核对失败：实例中找不到艺人语义夹具数据集「E2E 艺人信息数据集」（含维度「艺人」+指标「粉丝数」），` +
        `透传问答不会发起解析 LLM 调用（Round C 缺口 #1 根因）。\n` +
        `现有数据集清单：${bindingList}\n` +
        `修复：跑 scripts/e2e/setup-env.sh fixtures（夹具脚本幂等重建艺人模型/数据集）后重跑`,
    ).toBeTruthy();
    const toolConfig = JSON.stringify({
      tools: [{ id: "1", type: "DATASET", dataSetIds: [artistDs.id] }],
    });
    const saved = await api(page, "PUT", "/api/chat/agent", { ...mine, toolConfig });
    expect(saved.code === 200 || saved.data?.id).toBeTruthy();
  });

  test("对话透传：xhigh → reasoning_effort=xhigh", async ({ browser }) => {
    // 外层超时 = 页面就绪等待 + mock 事件条件等待上限 + 余量（不再写死 600s）
    test.setTimeout(300_000 + env.mockEventTimeoutMs);
    const context = await browser.newContext({ storageState: STORAGE_STATE_PATH });
    page = await context.newPage();
    await page.goto("/webapp/");
    const { modelName, level } = await agentModelAndLevel(page);
    const tag = `xhigh-agent-${agentId}`;
    await markMockLog(tag);
    await page.goto(`${CHAT_PATH}?agentId=${agentId}`);
    const input = chatInput(page);
    await expect(input).toBeVisible({ timeout: 90_000 });
    await input.fill("艺人的粉丝数是多少");
    await input.press("Enter");
    await screenshot("10-chat-xhigh.png");

    // 解析链路在 mock 返回非法 S2SQL 后仍会走后续处理器（可能远超 HTTP 等待窗口），
    // 断言口径用 mock 请求日志：条件等待标记之后出现本模型的请求（事件到达即返回，
    // 不再 300s 空轮询；超时报因：哪个事件没来、日志在哪，见 support/thinking.ts）
    for (const effort of await waitForEffortEvents(tag, modelName)) {
      expect(effort).toBe(level);
    }
  });

  test("对话透传：off → 请求不携带 reasoning_effort", async ({ browser }) => {
    test.setTimeout(300_000 + env.mockEventTimeoutMs);
    const context = await browser.newContext({ storageState: STORAGE_STATE_PATH });
    page = await context.newPage();

    // 助理管理把思考强度改为 off（API 与页面保存路径落库结果一致）
    await page.goto("/webapp/");
    const agents = (await api(page, "GET", "/api/chat/agent/getAgentList")).data as any[];
    const mine = agents.find((a) => a.id === agentId);
    mine.chatAppConfig.S2SQL_PARSER.chatModelId = await latestModel(page, /^e2e-think-modelD-\d+$/, FIXED_ORDER).then((m) => m.id);
    mine.chatAppConfig.S2SQL_PARSER.thinkingLevel = "off";
    const saved = await api(page, "PUT", "/api/chat/agent", mine);
    expect(saved.code === 200 || saved.data?.id).toBeTruthy();

    const { modelName } = await agentModelAndLevel(page);
    const tag = `off-agent-${agentId}`;
    await markMockLog(tag);
    await page.goto(`${CHAT_PATH}?agentId=${agentId}`);
    const input = chatInput(page);
    await expect(input).toBeVisible({ timeout: 90_000 });
    await input.fill("艺人的粉丝数是多少");
    await input.press("Enter");
    await screenshot("11-chat-off.png");

    for (const effort of await waitForEffortEvents(tag, modelName)) {
      expect(effort, "off 档不应携带 reasoning_effort").toBe("<absent>");
    }
  });

  test("对话透传：max → reasoning_effort=max", async ({ browser }) => {
    test.setTimeout(300_000 + env.mockEventTimeoutMs);
    const context = await browser.newContext({ storageState: STORAGE_STATE_PATH });
    page = await context.newPage();

    await page.goto("/webapp/");
    const agents = (await api(page, "GET", "/api/chat/agent/getAgentList")).data as any[];
    const mine = agents.find((a) => a.id === agentId);
    mine.chatAppConfig.S2SQL_PARSER.chatModelId = await latestModel(page, /^e2e-think-modelD-\d+$/, FIXED_ORDER).then((m) => m.id);
    mine.chatAppConfig.S2SQL_PARSER.thinkingLevel = "max";
    const saved = await api(page, "PUT", "/api/chat/agent", mine);
    expect(saved.code === 200 || saved.data?.id).toBeTruthy();

    const { modelName } = await agentModelAndLevel(page);
    const tag = `max-agent-${agentId}`;
    await markMockLog(tag);
    await page.goto(`${CHAT_PATH}?agentId=${agentId}`);
    const input = chatInput(page);
    await expect(input).toBeVisible({ timeout: 90_000 });
    await input.fill("艺人的粉丝数是多少");
    await input.press("Enter");
    await screenshot("12-chat-max.png");

    for (const effort of await waitForEffortEvents(tag, modelName)) {
      expect(effort).toBe("max");
    }
  });
});

test.afterAll(async () => {
  // 兜底清理：无论前面是否失败，都按名称前缀删除本次与历史残留的测试助理与模型；
  // 实例地址统一走 env.baseUrl（分层配置，环境无关——不写死 9080 回落）
  const state = JSON.parse(readFileSync(STORAGE_STATE_PATH, "utf8"));
  const token =
    state.origins
      ?.flatMap((o: any) => o.localStorage as { name: string; value: string }[])
      ?.find((k: { name: string; value: string }) => k.name === "SUPERSONIC_TOKEN")?.value || "";
  if (!token) {
    return;
  }
  const base = env.baseUrl;
  const call = async (method: string, path: string) => {
    await fetch(`${base}${path}`, {
      method,
      headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
    }).catch(() => {});
  };
  const agents = (await (
    await fetch(`${base}/api/chat/agent/getAgentList`, {
      headers: { Authorization: `Bearer ${token}` },
    })
  ).json())?.data as any[] | undefined;
  for (const a of agents || []) {
    if (AGENT_PREFIX.test(a.name || "")) {
      await call("DELETE", `/api/chat/agent/${a.id}`);
    }
  }
  const models = (await (
    await fetch(`${base}/api/chat/model/getModelList`, {
      headers: { Authorization: `Bearer ${token}` },
    })
  ).json())?.data as any[] | undefined;
  for (const m of models || []) {
    if (/^e2e-think-(model|modelB|modelC|modelD)-\d+$/.test(m.name || "")) {
      await call("DELETE", `/api/chat/model/${m.id}`);
    }
  }
});

/** 助理 S2SQL_PARSER 当前绑定的模型名与思考强度（以实例落库为准）。 */
async function agentModelAndLevel(
  page: Page,
): Promise<{ modelName: string; level: string }> {
  const agents = (await api(page, "GET", "/api/chat/agent/getAgentList")).data as any[];
  const mine = agents.find((a) => a.id === agentId);
  const chatModelId = mine.chatAppConfig.S2SQL_PARSER.chatModelId;
  const models = (await api(page, "GET", "/api/chat/model/getModelList")).data as any[];
  const model = models.find((m) => m.id === chatModelId);
  expect(model, "助理绑定的模型应存在").toBeTruthy();
  return {
    modelName: model.config.modelName,
    level: mine.chatAppConfig.S2SQL_PARSER.thinkingLevel,
  };
}

/** 列表分页时翻页查找包含指定文本的行（ProTable 默认每页 10 条）。 */
async function findRowAcrossPages(page: Page, text: string): Promise<Locator> {
  let row = page.locator("tr", { hasText: text });
  for (let i = 0; i < 10 && (await row.count()) === 0; i++) {
    const next = page.locator(".ant-pagination-next");
    if (!(await next.isVisible()) || (await next.getAttribute("class"))?.includes("disabled")) {
      break;
    }
    await next.click();
    row = page.locator("tr", { hasText: text });
    // 条件等待（原固定 sleep 500ms）：翻页后目标行出现即走；未出现则下一轮继续翻页
    await row.waitFor({ state: "visible", timeout: 2_000 }).catch(() => {});
  }
  await expect(row).toBeVisible({ timeout: 30_000 });
  return row;
}
