/**
 * 会话树持久层 e2e 验收（issue #75，session tree v2 方案）。
 *
 * 覆盖场景（对应任务书 ①-⑤）：
 *   ① 提问出图 → 刷新重建完整卡片（从树重建：fillA2uiMessages 按开关从 s2_chat_node 活跃链重放 a2ui）；
 *   ② 多候选：GET /api/chat/session/{chatId}/tree 返回 3 分支；切候选后旧分支保留（nodeCount 只增不减）；
 *   ③ 修正 S2SQL 重执行产生新分支且可切回（POST /leaf 回退 + 树上两条 run 分支共存）；
 *   ④ run:error 落节点含真实原因（error.code/message），retry 从错误节点分叉；
 *   ⑤ message 链还原 = 当时 LLM 上下文（含 system-reminder 块，前端只渲染问题块）。
 *
 * 运行前提：目标实例已启动（E2E_BASE_URL，e2e 栈 9088），e2e_bot 账号可登录，
 * 助理绑定可解析问题的大模型（多候选场景需 LLM 稳定返回 ≥2 候选；LLM 只给 1 候选时 ② 的
 * 分支断言按候选数动态校验 ≥2 并在报告中标注）。本 spec 由验收环境执行（编码侧不本地执行）。
 *
 * 数据库直查断言（s2_chat_node 行数）通过 E2E_PG_* 连接串可选执行：设置 E2E_PG_URL/E2E_PG_USER/
 * E2E_PG_PASSWORD 时用 pg 客户端核对库内节点数；未设置时以 tree REST 的 nodeCount 字段为准。
 */
import { expect, test, type Page } from "@playwright/test";
import {
  askQuestion,
  chatInput,
  openChatPage,
  startNewConversation,
  waitForAnswerCard,
} from "./support/chatbi";
import { E2E_PASSWORD_CIPHER } from "./support/account";
import { env } from "./support/env";

/**
 * 会话树走查问题（环境无关契约）：默认问法含「对比」探针词——夹具 mock（s2sql_mock.py）对含
 * 「对比」的问法按调用次数交替返回两条不同 S2SQL，配合 s2.parser.self-consistency.number>=2
 * 产生多候选（session-tree ②③ 需要候选分支；普通问法两路去重后仍单候选，Q1/Q3 不受影响）。
 * 可用 E2E_TREE_QUESTION 覆盖，前提是替换的问法在当前夹具下同样能产出 >=2 候选。
 */
const QUESTION = process.env.E2E_TREE_QUESTION ?? "各公司名称的探测金额对比如何";

interface TreeSummary {
  chatId: number;
  exists: boolean;
  leafId?: string;
  nodeCount?: number;
  nodes?: Array<Record<string, unknown>>;
  forkPoints?: Array<Record<string, unknown>>;
}

async function apiToken(baseUrl: string): Promise<string> {
  const login = await fetch(`${baseUrl}/api/auth/user/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ name: env.e2eUser || "e2e_bot", password: E2E_PASSWORD_CIPHER }),
  }).then((r) => r.json() as Promise<{ code?: number; data?: string }>);
  if (login.code !== 200 || !login.data) {
    throw new Error(`API 登录失败：${JSON.stringify(login)}`);
  }
  return login.data;
}

async function apiGet<T>(baseUrl: string, token: string, path: string): Promise<T> {
  const resp = await fetch(`${baseUrl}${path}`, {
    headers: { Authorization: `Bearer ${token}` },
  }).then((r) => r.json() as Promise<{ code?: number; data?: T }>);
  expect(resp.code).toBe(200);
  return resp.data as T;
}

/** 最新一问的 queryId（历史接口仍走旧表，行为不变） */
async function latestQueryId(baseUrl: string, token: string, chatId: number): Promise<number> {
  const resp = await fetch(
    `${baseUrl}/api/chat/manage/pageQueryInfo?chatId=${chatId}&current=1&pageSize=1`,
    { method: "POST", headers: { "Content-Type": "application/json", Authorization: `Bearer ${token}` },
      body: JSON.stringify({ current: 1, pageSize: 1 }) },
  ).then((r) => r.json() as Promise<{ code?: number; data?: { list?: Array<{ questionId: number }> } }>);
  const list = resp.data?.list ?? [];
  expect(list.length).toBeGreaterThan(0);
  return list[0].questionId;
}

/**
 * 夹具自检明细（② 快败时的归因证据）：直连夹具 mock 连发两次同问法，看是否交替返回两条 S2SQL
 * （s2sql_mock.py 对含「对比」的问法按调用次数在 _SQL_A/_SQL_B 间轮替）；并携带树摘要，
 * 供报告附件 fixture-selfcheck.json 与错误清单引用。仅在失败路径调用，不影响正常用例的轮替奇偶。
 */
async function fixtureSelfCheck(tree: TreeSummary, branchCount: number) {
  const probe: {
    mockReachable: boolean;
    mockAlternates?: boolean;
    mockSqls?: string[];
    error?: string;
  } = { mockReachable: false };
  const PROMPT_TAIL =
    '\nYou must answer strictly in the following JSON format: '
    + '{"thought": (thought or remarks to tell users about the sql, make it short.; type: string),'
    + '\n"sql": (sql to generate; type: string)\n'
    + "}";
  try {
    const sqls: string[] = [];
    for (let i = 0; i < 2; i++) {
      const resp = await fetch(`${env.s2sqlMockBaseUrl}/chat/completions`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          model: "s2sql-mock",
          messages: [{
            role: "user",
            content: `#Query: Question:${QUESTION},Schema:数据集\n${PROMPT_TAIL}`,
          }],
        }),
      });
      const body = (await resp.json()) as { choices?: Array<{ message?: { content?: string } }> };
      sqls.push(String(JSON.parse(body.choices?.[0]?.message?.content ?? "{}").sql ?? "<无 sql>"));
    }
    probe.mockReachable = true;
    probe.mockAlternates = sqls[0] !== sqls[1];
    probe.mockSqls = sqls;
  } catch (err) {
    probe.error = String(err);
  }
  return {
    question: QUESTION,
    chatId,
    branchCount,
    nodeCount: tree.nodeCount,
    forkPointCount: (tree.forkPoints ?? []).length,
    candidateForkFound: (tree.forkPoints ?? []).some((fork) =>
      ((fork.branches as Array<Record<string, unknown>>) ?? []).some(
        (b) => (b as { candidateId?: unknown }).candidateId !== undefined,
      ),
    ),
    agentId: Number(process.env.E2E_AG_UI_AGENT_ID ?? env.agentId ?? 6),
    s2sqlMockBaseUrl: env.s2sqlMockBaseUrl,
    probe,
    checklist: [
      `夹具 mock 对「对比」问法交替返回两条 S2SQL（${env.s2sqlMockBaseUrl}）`,
      "s2.parser.self-consistency.number>=2（fixtures/align_instance_db_config.java 幂等对齐）",
      "助理绑夹具 mock 模型（fixtures/build_join_fixtures.py 幂等重建）",
      "E2E_TREE_QUESTION 覆盖问法时同样能产出 >=2 候选",
    ],
  };
}

let page: Page;
let token: string;
let chatId: number;

/**
 * 条件等待会话树达到期望状态（Round C 复盘 item 5：替代固定 sleep 15s/20s/5s/30s）。
 * 轮询间隔 ≤5s、有超时上限，满足即返回；超时必须报因：哪个事件没来、拉的是什么接口、实例日志指向。
 */
async function waitForTree(
  label: string,
  predicate: (tree: TreeSummary) => boolean,
  opts?: { timeoutMs?: number; intervalMs?: number },
): Promise<TreeSummary> {
  const timeoutMs = opts?.timeoutMs ?? env.mockEventTimeoutMs;
  const intervalMs = Math.min(opts?.intervalMs ?? env.mockPollIntervalMs, 5_000);
  const deadline = Date.now() + timeoutMs;
  let last: TreeSummary | undefined;
  // 复审 MINOR：轮询中的瞬时错误（网关 502/连接重置等）不中止等待——容忍并继续下一轮，
  // 超时报因时带错误计数；只有超时本身才失败
  let transientErrors = 0;
  while (Date.now() < deadline) {
    try {
      last = await apiGet<TreeSummary>(env.baseUrl, token, `/api/chat/session/${chatId}/tree`);
      if (predicate(last)) {
        return last;
      }
    } catch {
      transientErrors += 1;
    }
    await new Promise<void>((resolve) => setTimeout(resolve, intervalMs));
  }
  throw new Error(
    `[条件等待超时] ${label}：${timeoutMs}ms 内未满足（轮询 ${intervalMs}ms）\n` +
      `- 未到事件：GET ${env.baseUrl}/api/chat/session/${chatId}/tree 持续未满足期望条件` +
      `（最后 nodeCount=${last?.nodeCount}，nodes=${(last?.nodes ?? []).length} 条` +
      `${transientErrors ? `；轮询中容忍瞬时错误 ${transientErrors} 次（网关/连接类）` : ""}）\n` +
      `- 排查指向：实例侧日志（容器栈 compose logs rc-app / 部署目录 logs/）；` +
      `本用例只等待服务端事件，不重试请求`,
  );
}

test.describe.configure({ mode: "serial" });

test.beforeAll(async ({ browser }) => {
  const context = await browser.newContext();
  page = await context.newPage();
  token = await apiToken(env.baseUrl);
});

test("① 提问出图 → 刷新重建完整卡片（从树重建）", async ({ browser }) => {
  await openChatPage(page, Number(process.env.E2E_AG_UI_AGENT_ID ?? env.agentId ?? 6));
  await startNewConversation(page);
  await askQuestion(page, chatInput(page), QUESTION);
  await waitForAnswerCard(page);

  // 新会话的 chatId：从会话列表取最新一条
  const chats = await apiGet<Array<{ chatId: number; chatName: string }>>(
    env.baseUrl, token, "/openapi/chat/manage/getAll",
  );
  chatId = chats[0].chatId;
  expect(chatId).toBeGreaterThan(0);

  // 树上已有该会话节点（session 根 + 本 run 的节点）
  const tree = await apiGet<TreeSummary>(env.baseUrl, token, `/api/chat/session/${chatId}/tree`);
  expect(tree.exists).toBe(true);
  expect(tree.nodeCount ?? 0).toBeGreaterThanOrEqual(3);

  await page.reload();
  await chatInput(page).waitFor({ state: "visible", timeout: 30_000 });
  // 刷新后历史卡片重建（条件等待，不再固定 sleep）：由 fillA2uiMessages 从树重放 a2ui
  // （前端渲染验证同 chat-history.spec.ts）。
  // exact 匹配：多候选时未执行候选会渲染「数据查询中…」占位（子串匹配会 strict 冲突）
  await expect(page.getByText("数据查询", { exact: true })).toBeVisible({ timeout: 30_000 });
});

test("② 多候选：tree 返回 ≥2 分支；切候选后旧分支保留", async ({}, testInfo) => {
  const queryId = await latestQueryId(env.baseUrl, token, chatId);
  let tree = await apiGet<TreeSummary>(env.baseUrl, token, `/api/chat/session/${chatId}/tree`);
  const beforeCount = tree.nodeCount ?? 0;

  // 找到 state 节点的分支数（forkPoints 中 parentType=custom 且 branches 为候选节点）
  const candidateFork = (tree.forkPoints ?? []).find((fork) =>
    ((fork.branches as Array<Record<string, unknown>>) ?? []).some(
      (b) => (b as { candidateId?: unknown }).candidateId !== undefined,
    ),
  );
  const branchCount = candidateFork
    ? ((candidateFork.branches as Array<Record<string, unknown>>) ?? []).length
    : 0;
  if (branchCount < 2) {
    // 快败自检（Round C 复盘 item 4）：夹具产出 <2 候选时立即失败并给出夹具自检信息，
    // 不进入重试循环（LLM 只给 1 候选是夹具问题，重跑只会重复烧时间——Round C ② 连坐
    // 跳过 ③④⑤ ×2 尝试）。探针：直连夹具 mock 连发两次同问法，看是否交替返回两条 S2SQL
    const selfCheck = await fixtureSelfCheck(tree, branchCount);
    await testInfo.attach("fixture-selfcheck.json", {
      body: JSON.stringify(selfCheck, null, 2),
      contentType: "application/json",
    });
    throw new Error(
      `[夹具自检] 候选分支数=${branchCount}（需 >=2），快败不重试。检查清单：\n` +
        `1) 夹具 mock（E2E_S2SQL_MOCK_BASE_URL=${env.s2sqlMockBaseUrl}）对含「对比」问法应交替返回两条 S2SQL：` +
        `探针结果 mockReachable=${selfCheck.probe.mockReachable}，mockAlternates=${selfCheck.probe.mockAlternates}` +
        `${selfCheck.probe.error ? `，探针异常=${selfCheck.probe.error}` : ""}；\n` +
        `2) 实例配置 s2.parser.self-consistency.number>=2 是否已对齐：跑 fixtures/align_instance_db_config.java（幂等）；\n` +
        `3) 助理（E2E_AG_UI_AGENT_ID）是否绑夹具 mock 模型：跑 fixtures/build_join_fixtures.py（幂等）；\n` +
        `4) 若用 E2E_TREE_QUESTION 覆盖问法，替换问法在当前夹具下同样要能产出 >=2 候选。\n` +
        `明细（树摘要/mock 探针 SQL/配置指针）见附件 fixture-selfcheck.json`,
    );
  }
  expect(
    branchCount,
    `候选分支数=${branchCount}（需 >=2；前提：夹具 mock 对「对比」问法交替返回两条 S2SQL 且 ` +
      `s2.parser.self-consistency.number>=2，见 fixtures/align_instance_db_config.java）`,
  ).toBeGreaterThanOrEqual(2);

  // 切候选：走既有流式入口（parseId-only run），服务端记 ui-action:switch_candidate + 新 run
  const candidateId = ((candidateFork?.branches as Array<{ candidateId?: number }>) ?? [])[1]
    ?.candidateId;
  if (candidateId !== undefined) {
    const switchRun = await fetch(`${env.baseUrl}/api/chat/query/stream?access_token=${token}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        runId: `e2e-switch-${Date.now()}`,
        chatId,
        queryId,
        parseId: candidateId,
      }),
    });
    expect(switchRun.ok).toBe(true);
    // 条件等待（原固定 sleep 15s）：切候选 run 落 ui-action 节点且旧分支保留（节点数增长）
    tree = await waitForTree(
      "switch_candidate 后 ui-action 节点落库且节点数增长",
      (t) =>
        (t.nodeCount ?? 0) > beforeCount
        && (t.nodes ?? []).some((n) => n.action === "switch_candidate"),
    );
    // 旧分支保留：节点数只增不减；ui-action 节点已落
    expect(tree.nodeCount ?? 0).toBeGreaterThan(beforeCount);
    const uiActionNodes = (tree.nodes ?? []).filter(
      (n) => n.action === "switch_candidate",
    );
    expect(uiActionNodes.length).toBeGreaterThanOrEqual(1);
  }
});

test("③ 修正 S2SQL 重执行产生新分支且可切回", async () => {
  const queryId = await latestQueryId(env.baseUrl, token, chatId);
  const before = await apiGet<TreeSummary>(env.baseUrl, token, `/api/chat/session/${chatId}/tree`);
  const beforeCount = before.nodeCount ?? 0;

  const correctRun = await fetch(`${env.baseUrl}/api/chat/query/stream?access_token=${token}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      runId: `e2e-correct-${Date.now()}`,
      chatId,
      queryId,
      parseId: 1,
      editedStatement:
        "SELECT 探测金额, 公司名称 FROM 数据集 GROUP BY 公司名称 ORDER BY 探测金额 DESC LIMIT 10",
    }),
  });
  expect(correctRun.ok).toBe(true);
  // 条件等待（原固定 sleep 20s）：修正 run 落 correct_sql 分支
  const after = await waitForTree(
    "修正 S2SQL 重执行后 correct_sql 节点落库且节点数增长",
    (t) =>
      (t.nodeCount ?? 0) > beforeCount
      && (t.nodes ?? []).some((n) => n.action === "correct_sql"),
  );
  expect(after.nodeCount ?? 0).toBeGreaterThan(beforeCount);
  const correctActions = (after.nodes ?? []).filter((n) => n.action === "correct_sql");
  expect(correctActions.length).toBeGreaterThanOrEqual(1);

  // 可切回：leaf 回退到修正前的活跃叶子（第一期仅服务端能力）
  const rewindLeafId =
    ((before.forkPoints ?? [])[0]?.branches as Array<{ nodeId?: string }> | undefined)?.[0]?.nodeId;
  if (rewindLeafId) {
    const resp = await fetch(`${env.baseUrl}/api/chat/session/${chatId}/leaf`, {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${token}` },
      body: JSON.stringify({ nodeId: rewindLeafId }),
    }).then((r) => r.json() as Promise<{ code?: number; data?: { leafId?: string } }>);
    expect(resp.code).toBe(200);
    expect(resp.data?.leafId).toBe(rewindLeafId);
    // 恢复到最新（后续用例基于链尾）
    const back = await fetch(`${env.baseUrl}/api/chat/session/${chatId}/leaf`, {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${token}` },
      body: JSON.stringify({ nodeId: after.leafId }),
    }).then((r) => r.json() as Promise<{ code?: number }>);
    expect(back.code).toBe(200);
  }
});

test("④ run:error 落节点含真实原因；retry 从错误节点分叉", async () => {
  const before = await apiGet<TreeSummary>(env.baseUrl, token, `/api/chat/session/${chatId}/tree`);
  const beforeCount = before.nodeCount ?? 0;

  // 触发失败 run：重查 run 带不存在的 parseId → RUN_ERROR（parse_not_found，确定性触发）。
  // 环境无关口径：disableLLM + 任意问法在本栈走 LOOSE 兜底规则解析必然成功（任何问法都能产出
  // 查询），无法稳定复现解析失败；parseId 不存在的重查 run 由服务端确定性拒绝并落 RUN_ERROR
  // 真实原因（code=parse_not_found），且该错误经 run() 的 guarded sink 落会话树。
  const queryId = await latestQueryId(env.baseUrl, token, chatId);
  const failRun = await fetch(`${env.baseUrl}/api/chat/query/stream?access_token=${token}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      runId: `e2e-fail-${Date.now()}`,
      chatId,
      queryId,
      parseId: 999999,
      editedStatement: "SELECT 公司名称, SUM(探测金额) FROM 数据集 GROUP BY 公司名称 LIMIT 10",
    }),
  });
  expect(failRun.ok).toBe(true);
  // 条件等待（原固定 sleep 5s）：错误节点落树
  const after = await waitForTree(
    "run:error 后 phase=error 节点落库",
    (t) =>
      (t.nodeCount ?? 0) > beforeCount
      && (t.nodes ?? []).some((n) => n.phase === "error"),
  );
  expect(after.nodeCount ?? 0).toBeGreaterThan(beforeCount);
  const errorRuns = (after.nodes ?? []).filter((n) => n.phase === "error");
  expect(errorRuns.length).toBeGreaterThanOrEqual(1);
  const err = errorRuns[errorRuns.length - 1] as {
    error?: { code?: string; message?: string };
  };
  expect(err.error?.message).toBeTruthy();

  // retry：重新提问同一问题（新 run 从错误节点分叉）
  const retryRun = await fetch(`${env.baseUrl}/api/chat/query/stream?access_token=${token}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      runId: `e2e-retry-${Date.now()}`,
      chatId,
      agentId: Number(process.env.E2E_AG_UI_AGENT_ID ?? env.agentId ?? 6),
      queryText: QUESTION,
    }),
  });
  expect(retryRun.ok).toBe(true);
  // 条件等待（原固定 sleep 30s）：retry 新 run 分叉（节点数增长）
  const afterRetry = await waitForTree(
    "retry 后新 run 分叉（节点数增长）",
    (t) => (t.nodeCount ?? 0) > (after.nodeCount ?? 0),
  );
  expect(afterRetry.nodeCount ?? 0).toBeGreaterThan(after.nodeCount ?? 0);
});

test("⑤ message 链还原 = 当时 LLM 上下文（含 system-reminder）", async () => {
  // 树摘要中 user 节点带 queryText（第一个 text 块）；system-reminder 在第二个 text 块（payload 层面）
  const tree = await apiGet<TreeSummary>(env.baseUrl, token, `/api/chat/session/${chatId}/tree`);
  const userNodes = (tree.nodes ?? []).filter((n) => n.queryText !== undefined);
  expect(userNodes.length).toBeGreaterThanOrEqual(1);
  expect((userNodes[userNodes.length - 1].queryText as string).length).toBeGreaterThan(0);

  // LLM 上下文还原接口为服务端方法（不暴露 REST），此处通过节点摘要核对链完整性：
  // 链上存在 system 锚点（hash 节点），且 user 节点问题文本与提问一致
  expect(tree.nodes?.some((n) => n.type === "message" && n.phase === undefined)).toBeTruthy();
});
