/**
 * golden 重放一致性校验（accept item 31③）。
 *
 * golden/llm-golden.json 固化了 e2e 覆盖问法的真实 LLM 返回（thinking 文本、SQL 三段、候选、
 * 解析结果）。本 spec 逐字段校验 s2sql_mock.py 的应答与 golden 精样一致：
 *   1. 每条 golden 问法发给 mock（模拟应用的 #Query: Question: prompt 形态），
 *      应答 JSON 的 thought 必须等于 golden thinkingText、sql 必须等于对应候选 parsedS2SQL
 *      （多候选问法按调用次序在候选间轮替，逐一断言）；
 *   2. golden 精样环境无关：文件内不得出现任何环境 host/端口/协议串；
 *   3. mock 日志确认应答来自 golden 回放（非关键词兜底）。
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

// 收集期（模块加载）即读 golden：per-question 用例需要静态注册
const golden: { version: number; questions: GoldenEntry[] } =
  JSON.parse(readFileSync(GOLDEN_PATH, "utf-8"));

test.describe("golden 重放一致性", () => {
  // eslint-disable-next-line playwright/no-skipped-test
  test.beforeAll(async () => {
    expect(golden.questions.length).toBeGreaterThanOrEqual(6);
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
