#!/usr/bin/env node
/**
 * HTTP 级主链路 E2E（owner 要求：登录（E2E 专用账号）→ 大模型管理 → 助理管理 → 问答出数；LLM 用自建 mock）。
 *
 * 运行（实例与 mock 已启动时）：
 *   node scripts/e2e/http-main-chain.mjs
 *   # 可用环境变量覆盖：E2E_BASE_URL（默认 http://localhost:9080）
 *
 * 前置：
 *   - 实例已启动（admin 账号可用，见 .env.e2e）；
 *   - s2sql_mock.py 已启动（python3 ~/supersonic-deploy/s2sql_mock.py 18001，
 *     实例容器经 http://172.18.0.1:18001/v1 访问；该 mock 返回合法 S2SQL，可真正出数，
 *     并把收到的请求体记到 /tmp/s2sql_mock_requests.log 供 reasoning_effort 断言）。
 *
 * 链路与断言：
 *   1. 登录：POST /api/auth/user/login（密码为前端 CryptoJS 同款密文）拿 token；
 *   2. 大模型管理：新建模型（候选思考强度乱序提交）→ 列表回显按固定顺序排序；
 *      非法候选（ultra）被后端 400 拒绝；testConnection 通过；
 *   3. 助理管理：新建助理（S2SQL_PARSER 绑定该模型，thinkingLevel=xhigh）→ 回显一致；
 *   4. 问答出数：parse + execute，断言 queryState=SUCCESS 且有数据行；mock 请求体里
 *      reasoning_effort=xhigh；切 off 不出现；切 max 为 max。
 */
import { readFileSync } from "node:fs";

const BASE = (process.env.E2E_BASE_URL || "http://localhost:9080").replace(/\/+$/, "");
const E2E_USER = process.env.E2E_USER || "e2e_bot";
const E2E_PASSWORD = process.env.E2E_PASSWORD || "123456";
const MOCK_LOG = process.env.E2E_S2SQL_MOCK_LOG || "/tmp/s2sql_mock_requests.log";
const MOCK_BASE_URL = process.env.E2E_S2SQL_MOCK_BASE_URL || "http://172.18.0.1:18001/v1";
const QUESTION = "最近一天各用户消息条数是多少";

// E2E 专用账号（admin 留给人工测试）：密码密文为前端 CryptoJS 常量，见 e2e/support/account.ts
const { E2E_PASSWORD_CIPHER } = await import("./e2e/support/account.ts");

let passed = 0;
function ok(cond, label, extra = "") {
  if (!cond) {
    console.error(`✗ ${label}${extra ? ` :: ${extra}` : ""}`);
    process.exit(1);
  }
  passed += 1;
  console.log(`✓ ${label}`);
}

async function call(token, method, path, body) {
  const resp = await fetch(`${BASE}${path}`, {
    method,
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  return resp.json();
}

async function main() {
  const suffix = Date.now();

  // 1. 登录（E2E 专用账号，账号不存在则幂等注册）
  const register = await fetch(`${BASE}/api/auth/user/register`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      name: E2E_USER,
      password: E2E_PASSWORD_CIPHER,
      newPassword: E2E_PASSWORD_CIPHER,
      displayName: "E2E 机器人",
    }),
  }).then((r) => r.json());
  const login = await call("", "POST", "/api/auth/user/login", {
    name: E2E_USER,
    password: E2E_PASSWORD_CIPHER,
  });
  ok(login.code === 200 && !!login.data, `E2E 专用账号 ${E2E_USER} 登录成功`, JSON.stringify(login).slice(0, 120));
  const token = login.data;

  // 2. 大模型管理：新建（候选乱序提交 max/xhigh/off）
  const created = await call(token, "POST", "/api/chat/model", {
    name: `e2e-think-http-${suffix}`,
    config: {
      provider: "OPEN_AI",
      baseUrl: MOCK_BASE_URL,
      apiKey: "sk-test",
      modelName: `e2e-think-http-${suffix}`,
      temperature: 0,
      timeOut: 60,
      thinkingLevels: ["max", "xhigh", "off"],
    },
  });
  ok(created.code === 200 && created.data?.id, "新建大模型成功", JSON.stringify(created).slice(0, 200));
  const modelId = created.data.id;

  const list = (await call(token, "GET", "/api/chat/model/getModelList")).data || [];
  const saved = list.find((m) => m.id === modelId);
  ok(
    JSON.stringify(saved?.config?.thinkingLevels) === JSON.stringify(["off", "xhigh", "max"]),
    "候选思考强度乱序提交 → 落库按固定顺序排序（off、xhigh、max）",
    JSON.stringify(saved?.config?.thinkingLevels),
  );

  const bad = await call(token, "POST", "/api/chat/model", {
    name: `e2e-think-http-bad-${suffix}`,
    config: {
      provider: "OPEN_AI",
      baseUrl: MOCK_BASE_URL,
      apiKey: "sk-test",
      modelName: "e2e-think-http-bad",
      temperature: 0,
      timeOut: 60,
      thinkingLevels: ["ultra"],
    },
  });
  ok(bad.code !== 200, "非候选值（ultra）被后端拒绝", JSON.stringify(bad).slice(0, 160));

  const testConn = await call(token, "POST", "/api/chat/model/testConnection", {
    provider: "OPEN_AI",
    baseUrl: MOCK_BASE_URL,
    apiKey: "sk-test",
    modelName: `e2e-think-http-${suffix}`,
    temperature: 0,
    timeOut: 60,
    thinkingLevels: ["off", "xhigh", "max"],
  });
  ok(testConn.code === 200 && testConn.data === true, "大模型连接测试通过", JSON.stringify(testConn).slice(0, 160));

  // 3. 助理管理：新建助理（S2SQL_PARSER 绑模型 + thinkingLevel=xhigh，toolConfig 复制既有助理的数据集）
  const agents = (await call(token, "GET", "/api/chat/agent/getAgentList")).data || [];
  const donor = agents.find((a) => a.id === 1) || agents.find((a) => a.toolConfig);
  const agentName = `e2e-think-http-agent-${suffix}`;
  const agentCreated = await call(token, "POST", "/api/chat/agent", {
    name: agentName,
    description: "思考强度 HTTP 主链路 E2E",
    status: 1,
    enableSearch: 1,
    toolConfig: donor?.toolConfig || "",
    chatAppConfig: {
      S2SQL_PARSER: {
        enable: true,
        chatModelId: modelId,
        thinkingLevel: "xhigh",
        prompt: donor?.chatAppConfig?.S2SQL_PARSER?.prompt || "",
      },
    },
  });
  ok(agentCreated.code === 200 && agentCreated.data?.id, "新建助理成功", JSON.stringify(agentCreated).slice(0, 200));
  const agentId = agentCreated.data.id;
  const agents2 = (await call(token, "GET", "/api/chat/agent/getAgentList")).data || [];
  const savedAgent = agents2.find((a) => a.id === agentId);
  ok(
    savedAgent?.chatAppConfig?.S2SQL_PARSER?.thinkingLevel === "xhigh"
      && savedAgent?.chatAppConfig?.S2SQL_PARSER?.chatModelId === modelId,
    "助理大模型设置回显：模型与思考强度（xhigh）一致",
    JSON.stringify(savedAgent?.chatAppConfig?.S2SQL_PARSER),
  );

  // 4. 问答出数（xhigh）
  const { appendFileSync } = await import("node:fs");

  async function ask(tag) {
    appendFileSync(MOCK_LOG, `== ${tag}-${suffix} ${Date.now()}\n`);
    const parse = await call(token, "POST", "/api/chat/query/parse", {
      queryText: QUESTION,
      agentId,
      chatId: -1,
    });
    ok(parse.code === 200 && parse.data?.queryId, "parse 成功", JSON.stringify(parse).slice(0, 200));
    const selected = parse.data.selectedParses?.[0] || parse.data.candidateParses?.[0];
    ok(!!selected, "parse 产出候选解析", JSON.stringify(parse.data).slice(0, 200));
    const exec = await call(token, "POST", "/api/chat/query/execute", {
      agentId,
      queryId: parse.data.queryId,
      parseId: selected.id,
      chatId: parse.data.chatId ?? 0,
      queryText: QUESTION,
      saveAnswer: false,
      user: { name: "admin", isAdmin: 1 },
    });
    ok(
      exec.code === 200 && exec.data?.queryState === "SUCCESS"
        && Array.isArray(exec.data?.queryResults) && exec.data.queryResults.length > 0,
      "execute 出数（queryState=SUCCESS 且有结果行）",
      JSON.stringify(exec).slice(0, 300),
    );
    return tag;
  }

  await ask("xhigh");
  const log = readFileSync(MOCK_LOG, "utf8");
  const xhighSegment = log.slice(log.lastIndexOf(`== xhigh-${suffix} `));
  ok(
    xhighSegment.includes(`"reasoning_effort": "xhigh"`) || xhighSegment.includes('"reasoning_effort":"xhigh"'),
    "mock 收到的解析请求 reasoning_effort=xhigh",
  );

  // off：不出现
  const savedAgent2 = agents2.find((a) => a.id === agentId);
  savedAgent2.chatAppConfig.S2SQL_PARSER.thinkingLevel = "off";
  const upd = await call(token, "PUT", "/api/chat/agent", savedAgent2);
  ok(upd.code === 200, "助理切换 thinkingLevel=off 成功");
  await ask("off");
  const log2 = readFileSync(MOCK_LOG, "utf8");
  const offSegment = log2.slice(log2.lastIndexOf(`== off-${suffix} `));
  ok(
    !offSegment.includes("reasoning_effort")
      || !/"reasoning_effort":\s*"(?!<absent)/.test(offSegment),
    "off 档请求不携带 reasoning_effort",
  );

  // max
  const agents3 = (await call(token, "GET", "/api/chat/agent/getAgentList")).data || [];
  const savedAgent3 = agents3.find((a) => a.id === agentId);
  savedAgent3.chatAppConfig.S2SQL_PARSER.thinkingLevel = "max";
  const upd2 = await call(token, "PUT", "/api/chat/agent", savedAgent3);
  ok(upd2.code === 200, "助理切换 thinkingLevel=max 成功");
  await ask("max");
  const log3 = readFileSync(MOCK_LOG, "utf8");
  const maxSegment = log3.slice(log3.lastIndexOf(`== max-${suffix} `));
  ok(
    maxSegment.includes(`"reasoning_effort": "max"`) || maxSegment.includes('"reasoning_effort":"max"'),
    "max 档请求 reasoning_effort=max",
  );

  // 清理
  await call(token, "DELETE", `/api/chat/agent/${agentId}`);
  await call(token, "DELETE", `/api/chat/model/${modelId}`);
  console.log(`\n全部通过：${passed} 项断言`);
}

main().catch((err) => {
  console.error("E2E 失败：", err);
  process.exit(1);
});
