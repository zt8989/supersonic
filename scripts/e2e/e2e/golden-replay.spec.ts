/**
 * golden 重放一致性校验（accept item 31③）。
 *
 * golden/llm-golden.json 固化了 e2e 覆盖问法的真实 LLM 返回（thinking 文本、SQL 三段、候选、
 * 解析结果）。本 spec 逐字段校验 s2sql_mock.py 的应答与 golden 精样一致：
 *   1. 每条 golden 问法发给 mock（模拟应用的 #Query: Question: prompt 形态），
 *      应答 JSON 的 thought 必须等于 golden thinkingText、sql 必须等于对应候选 parsedS2SQL
 *      （多候选问法按调用次序在候选间轮替，逐一断言）；
 *   2. 每条改写金样以两种 prompt 形态发给 mock（dev 默认改写指令形态、夹具
 *      {{current_question}} 恒等透传形态），应答必须等于金样 rewritten
 *      （identity=问题原文恒等透传；rewrite=非透传改写文，且改写文必须命中 questions 金样，
 *      保证改写后 S2SQL 仍可零真实 LLM 回放）；
 *   3. 改写未命中金样时恒等透传兜底：dev 指令形态下 mock 绝不回显指令文本污染 queryText
 *      （card-fix2 验收轮 chat-history/Q1-Q3 失败根因的回归守卫）；
 *   4. golden 精样环境无关：文件内不得出现任何环境 host/端口/协议串；
 *   5. mock 日志确认应答来自 golden 回放（非兜底）。
 * 运行前提：s2sql_mock.py（golden 回放版）已按 E2E_S2SQL_MOCK_BASE_URL 启动。
 */
import { test, expect } from "@playwright/test";
import { readFileSync } from "node:fs";
import { env } from "./support/env";

const GOLDEN_PATH = env.goldenFile;
const PROMPT_TAIL = "\nYou must answer strictly in the following JSON format: "
  + '{"thought": (thought or remarks to tell users about the sql, make it short.; type: string),'
  + '\n"sql": (sql to generate; type: string)\n'
  + "}";

interface GoldenCandidate {
  parseId: number;
  score: number;
  queryMode: string;
  dataSet: string;
  metrics: string[];
  sqlInfo: { parsedS2SQL: string; correctedS2SQL: string; querySQL: string };
}
interface GoldenEntry {
  question: string;
  thinkingText: string;
  queryState: string;
  llmSql: string;
  candidates: GoldenCandidate[];
}
/** REWRITE_MULTI_TURN 改写金样：identity=恒等透传（rewritten==question），rewrite=非透传改写。 */
interface GoldenRewrite {
  question: string;
  rewritten: string;
  mode: "identity" | "rewrite";
}

// 收集期（模块加载）即读 golden：per-question 用例需要静态注册
const golden: { version: number; questions: GoldenEntry[]; rewrites?: GoldenRewrite[] } =
  JSON.parse(readFileSync(GOLDEN_PATH, "utf-8"));
const rewrites: GoldenRewrite[] = golden.rewrites ?? [];

/**
 * dev 默认改写指令形态（NL2SQLParser.REWRITE_MULTI_TURN_INSTRUCTION 的段标记结构，
 * 只保留段标记与变量填充，不含 S2SQL JSON 格式约束后缀）。
 */
function rewriteInstructionPrompt(current: string, history: string): string {
  return "#Role: You are a data product manager experienced in data requirements."
    + "#Task: Your will be provided with current and history questions asked by a user,"
    + "along with their mapped schema elements(metric, dimension and value),"
    + "please try understanding the semantics and rewrite a question." + "#Rules: "
    + "1.ALWAYS keep relevant entities, metrics, dimensions, values and date ranges."
    + "2.ONLY respond with the rewritten question."
    + `#Current Question: ${current}`
    + "#Current Mapped Schema: 'metrics:':[],'dimensions:':[],'values:':[]"
    + `#History Question: ${history}`
    + "#History Mapped Schema: 'metrics:':[],'dimensions:':[],'values:':[]"
    + "#History SQL: SELECT 1"
    + "#Rewritten Question: ";
}

async function postMock(request: any, content: string): Promise<string> {
  const resp = await request.post(`${env.s2sqlMockBaseUrl}/chat/completions`, {
    data: { model: "s2sql-mock", messages: [{ role: "user", content }] },
  });
  expect(resp.ok()).toBeTruthy();
  const body = await resp.json();
  return body.choices?.[0]?.message?.content ?? "";
}

test.describe("golden 重放一致性", () => {
  // eslint-disable-next-line playwright/no-skipped-test
  test.beforeAll(async () => {
    expect(golden.questions.length).toBeGreaterThanOrEqual(6);
    // 改写金样契约：恒等透传与非透传两种模式都必须有金样（REWRITE_MULTI_TURN 调用点覆盖）
    expect(rewrites.length, "改写金样不得为空").toBeGreaterThanOrEqual(2);
    expect(rewrites.some(r => r.mode === "identity"), "必须有恒等透传金样").toBe(true);
    expect(rewrites.some(r => r.mode === "rewrite"), "必须有非透传改写金样").toBe(true);
    for (const r of rewrites) {
      if (r.mode === "identity") {
        expect(r.rewritten, "identity 金样 rewritten 必须等于问题原文: " + r.question).toBe(r.question);
      } else {
        expect(golden.questions.some(q => q.question === r.rewritten),
          "非透传改写文必须命中 questions 金样（改写后 S2SQL 零真实 LLM 可回放）: " + r.question).toBe(true);
      }
    }
  });

  test("golden 精样环境无关：不含任何环境 host/端口/协议串", async () => {
    const raw = readFileSync(GOLDEN_PATH, "utf-8");
    for (const pattern of ["127.0.0.1", "host.docker.internal", "localhost",
      ":15432", ":5432", "18001", "18002", "http://", "https://"]) {
      expect(raw.includes(pattern), `golden 文件不得包含环境串: ${pattern}`).toBe(false);
    }
  });

  for (const entry of golden?.questions ?? []) {
    test(`mock 应答与 golden 一致：${entry.question}`, async ({ request }) => {
      const n = entry.candidates.length;
      // 逐候选轮替断言：第 k 次调用必须返回第 k 个候选的 parsedS2SQL（单候选恒定同一条）
      for (let k = 0; k < Math.max(n, 1); k++) {
        const resp = await request.post(`${env.s2sqlMockBaseUrl}/chat/completions`, {
          data: {
            model: "s2sql-mock",
            messages: [{
              role: "user",
              content: `#Exemplars: 样例\n#Query: Question:${entry.question},Schema:数据集\n`
                + `CurrentDate=[2026-12-27]\n${PROMPT_TAIL}`,
            }],
          },
        });
        expect(resp.ok()).toBeTruthy();
        const body = await resp.json();
        const content = body.choices?.[0]?.message?.content ?? "";
        const parsed = JSON.parse(content);
        expect(parsed.thought, `thought 应等于 golden thinkingText（第 ${k + 1} 次调用）`)
          .toBe(entry.thinkingText);
        const expectSql = entry.candidates[k % n].sqlInfo.parsedS2SQL;
        expect(parsed.sql, `sql 应等于 golden 候选 ${k % n + 1} parsedS2SQL（第 ${k + 1} 次调用）`)
          .toBe(expectSql);
      }
    });
  }

  // ---- REWRITE_MULTI_TURN 多轮改写调用点覆盖（金样职责） ----
  for (const r of rewrites) {
    test(`改写金样两形态回放一致（${r.mode}）：${r.question}`, async ({ request }) => {
      // a) dev 默认改写指令形态：mock 从 #Current Question: 段提取当前问题后按金样回放
      const devContent = await postMock(request,
        rewriteInstructionPrompt(r.question, "各公司名称的探测金额是多少"));
      expect(devContent, "dev 指令形态应答应等于金样 rewritten").toBe(r.rewritten);
      // b) 夹具恒等透传形态（prompt={{current_question}}）：整条 user 消息即当前问题
      const bareContent = await postMock(request, r.question);
      expect(bareContent, "夹具透传形态应答应等于金样 rewritten").toBe(r.rewritten);
    });
  }

  test("改写未命中金样恒等透传兜底：dev 指令形态绝不回显指令文本", async ({ request }) => {
    // card-fix2 验收轮失败根因的回归守卫：真实网关把改写 prompt 当闲聊回答污染 queryText；
    // mock 兜底必须返回提取到的当前问题原文（恒等变换），不得包含指令段标记。
    const unknown = "金样未覆盖的多轮问法样例";
    const content = await postMock(request, rewriteInstructionPrompt(unknown, "上一轮问法"));
    expect(content, "兜底应答应等于当前问题原文").toBe(unknown);
    for (const mark of ["#Role:", "#Task:", "#Current Question:", "#Rewritten Question:"]) {
      expect(content.includes(mark), `兜底应答不得包含指令段标记 ${mark}`).toBe(false);
    }
  });

  test("改写调用 mock 日志记录改写模式与 golden 来源", async ({ request }) => {
    const r = rewrites.find(x => x.mode === "rewrite") ?? rewrites[0];
    const content = await postMock(request, rewriteInstructionPrompt(r.question, "x"));
    expect(content).toBe(r.rewritten);
    const { readFileSync, existsSync } = await import("node:fs");
    const logPath = env.s2sqlMockLog;
    expect(existsSync(logPath), `mock 请求日志存在: ${logPath}`).toBe(true);
    const lines = readFileSync(logPath, "utf-8").trim().split("\n");
    const hits = lines.filter(l => l.includes(`"rewrite"`)
      && (l.includes(`"question":"${r.question}"`) || l.includes(`"question": "${r.question}"`)));
    expect(hits.length, "日志应有该改写调用的记录").toBeGreaterThanOrEqual(1);
    const last = JSON.parse(hits[hits.length - 1]);
    expect(last.golden, "改写应答应来自 golden 回放").toBe(true);
    expect(last.rewrite, "日志应记录改写模式").toBe(r.mode);
  });

  test("mock 日志确认应答来自 golden 回放（非关键词兜底）", async ({ request }) => {
    const question = golden.questions[0].question;
    const resp = await request.post(`${env.s2sqlMockBaseUrl}/chat/completions`, {
      data: {
        model: "s2sql-mock",
        messages: [{
          role: "user",
          content: `#Query: Question:${question},Schema:数据集\n${PROMPT_TAIL}`,
        }],
      },
    });
    expect(resp.ok()).toBeTruthy();
    // mock 在 /tmp/s2sql_mock_requests.log 追加 {"golden": true/false, "question": ...}
    const { readFileSync, existsSync } = await import("node:fs");
    const logPath = env.s2sqlMockLog;
    expect(existsSync(logPath), `mock 请求日志存在: ${logPath}`).toBe(true);
    const lines = readFileSync(logPath, "utf-8").trim().split("\n");
    const hits = lines.filter(l => l.includes(`"question":"${question}"`)
      || l.includes(`"question": "${question}"`));
    expect(hits.length, "日志应有该问法的应答记录").toBeGreaterThanOrEqual(1);
    const last = JSON.parse(hits[hits.length - 1]);
    expect(last.golden, "应答应来自 golden 回放").toBe(true);
  });
});
