#!/usr/bin/node
/**
 * 金样库 manifest 校验（Round C 复盘 item 3：金样归并的守门人）。
 *
 * 纯文件系统校验，不需要实例/浏览器，可随时单跑（也挂在 npm run golden:validate）：
 *   1. manifest.json 可解析、version 受支持、id 唯一；
 *   2. 三元组一致：每条 entry 的 content.file 存在，且 sha256(全文，换行归一 LF) == fingerprint
 *      ——指纹对不上即样例已漂移，直接失败（防止"改了样例忘了指纹"的静默漂移）；
 *   3. active 的 llm-golden：JSON 可解析；v1（questions 非空且每条含 question/candidates）或
 *      v2（另含 rewrites 非空：mode∈{identity,rewrite}，identity⟺rewritten==question，
 *      非透传改写文必须精确命中 questions 金样问法——保证改写后 S2SQL 仍可零真实 LLM 回放）；
 *      active 的 agui-sse：首个事件帧为 RUN_STARTED、存在 RUN_FINISHED/RUN_ERROR 终态帧；
 *   4. 环境无关硬检查：所有 active 金样全文不得出现 host/端口/协议串（127.0.0.1、localhost、
 *      host.docker.internal、http://、https://、具体端口冒号串）；
 *   5. retired 条目必须写 retiredReason；被取代的必须写 supersededBy 且指向存在的 active id。
 *
 * 用法：node validate-golden-manifest.mjs [--manifest <path>] [--json]
 * 环境变量：E2E_GOLDEN_MANIFEST 覆盖 manifest 路径（默认 fixtures/golden/manifest.json）。
 * 退出码：0=通过；1=存在失败项（清单已打印）。
 */
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

function parseArgs(argv) {
  const opts = { manifest: undefined, json: false };
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--manifest") opts.manifest = argv[++i];
    else if (argv[i] === "--json") opts.json = true;
    else {
      console.error(`未知参数：${argv[i]}`);
      process.exit(2);
    }
  }
  return opts;
}

const args = parseArgs(process.argv.slice(2));
const here = dirname(fileURLToPath(import.meta.url));
const defaultManifest = resolve(here, "fixtures", "golden", "manifest.json");
const manifestPath = resolve(args.manifest || process.env.E2E_GOLDEN_MANIFEST || defaultManifest);

/** 环境无关硬检查：金样全文不得出现的环境串。 */
const FORBIDDEN_PATTERNS = [
  "127.0.0.1", "0.0.0.0", "localhost", "host.docker.internal", "host.containers.internal",
  "http://", "https://", ":15432", ":5432", ":18001", ":18002", ":18081", ":19080", ":19081", ":9080", ":9090",
];

const sha256Lf = (bytes) =>
  createHash("sha256").update(bytes.toString("utf8").replace(/\r\n/g, "\n"), "utf8").digest("hex");

/** @type {{ok:boolean,label:string,detail:string}[]} */
const results = [];
const record = (ok, label, detail = "") => results.push({ ok, label, detail });

let manifest;
try {
  manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
} catch (err) {
  console.error(`manifest 不可读/不可解析：${manifestPath}\n${err}`);
  process.exit(1);
}
record(manifest.version === 1, "manifest version 受支持", `version=${manifest.version}`);
const entries = manifest.entries ?? [];
record(entries.length > 0, "manifest 至少含一条金样", `entries=${entries.length}`);
const ids = entries.map((e) => e.id);
record(new Set(ids).size === ids.length, "金样 id 唯一",
  [...new Set(ids)].length === ids.length ? "" : `重复 id：${ids.filter((id, i) => ids.indexOf(id) !== i).join(", ")}`);

const byId = new Map(entries.map((e) => [e.id, e]));
const goldenDir = dirname(manifestPath);

for (const entry of entries) {
  const label = `金样 ${entry.id}`;
  const file = entry.content?.file;
  if (!file) {
    record(false, `${label}：content.file 缺失`, "");
    continue;
  }
  const filePath = resolve(goldenDir, file);
  let bytes;
  try {
    bytes = readFileSync(filePath);
  } catch {
    record(false, `${label}：全文文件不存在`, filePath);
    continue;
  }
  const actual = sha256Lf(bytes);
  const expected = String(entry.fingerprint || "").replace(/^sha256:/, "");
  record(
    actual === expected,
    `${label}：指纹与全文一致`,
    actual === expected
      ? ""
      : `样例已漂移（fingerprint=${expected || "<缺失>"}，actual=sha256:${actual}）。样例内容变了：先走金样入库流程更新 manifest 指纹，或确认漂移后标记 retired`,
  );

  const text = bytes.toString("utf8");
  const isRetired = entry.status === "retired";
  if (!isRetired) {
    const hits = FORBIDDEN_PATTERNS.filter((p) => text.includes(p));
    record(
      hits.length === 0,
      `${label}：环境无关（无 host/端口/协议串）`,
      hits.length ? `发现环境串：${hits.join(", ")}` : "",
    );
  } else {
    record(
      Boolean(entry.meta?.retiredReason),
      `${label}：retired 条目有 retiredReason`,
      entry.meta?.retiredReason ? "" : "缺 retiredReason",
    );
    const sup = entry.meta?.supersededBy;
    if (sup) {
      const target = byId.get(sup);
      record(
        Boolean(target && target.status === "active"),
        `${label}：supersededBy 指向存在的 active 金样`,
        target ? (target.status === "active" ? "" : `${sup} 状态为 ${target.status}`) : `${sup} 不在 manifest 中`,
      );
    }
  }

  if (!isRetired && entry.kind === "llm-golden") {
    try {
      const data = JSON.parse(text);
      const questions = data.questions ?? [];
      const shaped = Array.isArray(questions) && questions.length > 0
        && questions.every((q) => typeof q.question === "string" && Array.isArray(q.candidates));
      if (data.version === 1) {
        record(shaped, `${label}：llm-golden 结构（v1，questions[].candidates）`,
          shaped ? "" : `questions=${Array.isArray(questions) ? questions.length : "非数组"}`);
      } else if (data.version === 2) {
        // v2（REWRITE_MULTI_TURN 金样覆盖，PR !3）：questions 形态同 v1，另验 rewrites 契约：
        // mode identity⟺rewritten==question；非透传改写文精确命中 questions 金样（改写后
        // S2SQL 才能走 questions 金样零真实 LLM 回放；与 golden-replay.spec.ts 契约断言同口径）
        const rewrites = data.rewrites ?? [];
        const phraseSet = new Set(questions.map((q) => q.question));
        const rwShaped = Array.isArray(rewrites) && rewrites.length > 0
          && rewrites.every((r) => typeof r.question === "string" && typeof r.rewritten === "string"
            && (r.mode === "identity" || r.mode === "rewrite"));
        const identityHold = rwShaped && rewrites.every(
          (r) => (r.mode === "identity") === (r.rewritten === r.question));
        const rewriteHitsQuestions = rwShaped && rewrites
          .filter((r) => r.mode === "rewrite")
          .every((r) => phraseSet.has(r.rewritten));
        record(shaped && rwShaped && identityHold && rewriteHitsQuestions,
          `${label}：llm-golden 结构（v2，questions[].candidates + rewrites 契约）`,
          !shaped ? `questions=${Array.isArray(questions) ? questions.length : "非数组"}`
            : !rwShaped ? `rewrites=${Array.isArray(rewrites) ? rewrites.length : "非数组"}（缺 question/rewritten/mode）`
            : !identityHold ? "identity⟺rewritten==question 被破坏"
            : "非透传改写文未精确命中 questions 金样问法");
      } else {
        record(false, `${label}：llm-golden 结构`, `不支持的 version=${data.version}`);
      }
    } catch (err) {
      record(false, `${label}：llm-golden JSON 可解析`, String(err));
    }
  }
  if (!isRetired && entry.kind === "agui-sse") {
    // 兼容两种落盘形态：标准 SSE（空行分帧）与逐行 dump（每行一个 data: 帧）——
    // 一律扫描全部 data: 行，逐行尝试解析
    const dataLines = text.split(/\r?\n/)
      .filter((l) => l.trimStart().startsWith("data:"));
    const eventTypes = [];
    let hasTerminal = false;
    for (const line of dataLines) {
      try {
        const ev = JSON.parse(line.slice(line.indexOf(":") + 1).trim());
        if (typeof ev.type === "string") eventTypes.push(ev.type);
        if (ev.type === "RUN_FINISHED" || ev.type === "RUN_ERROR") hasTerminal = true;
      } catch { /* 跳过坏帧 */ }
    }
    const firstType = eventTypes[0];
    record(firstType === "RUN_STARTED" && hasTerminal,
      `${label}：agui-sse 事件流完整（RUN_STARTED 起，FINISHED/ERROR 终）`,
      `首帧=${firstType ?? "<无事件帧>"}，终态帧=${hasTerminal ? "有" : "无"}`);
    // 复审 MEDIUM-a：eventSequence 必须与文件实际事件序列逐事件一致（含连续重复帧，不折叠），
    // 事件数相等——防止 manifest 声称的事件序与金样全文漂移
    const actualSequence = eventTypes.join(">");
    if (entry.meta?.eventSequence) {
      const claimedCount = String(entry.meta.eventSequence).split(">").length;
      record(
        actualSequence === entry.meta.eventSequence,
        `${label}：eventSequence 与文件实际事件序列逐事件一致（${eventTypes.length} 事件）`,
        actualSequence === entry.meta.eventSequence
          ? ""
          : `manifest 声称 ${claimedCount} 事件，文件实际 ${eventTypes.length}（连续重复帧不得折叠；若为契约变更请重新从全文生成 manifest）`,
      );
    }
  }
}

const failed = results.filter((r) => !r.ok);
if (args.json) {
  console.log(JSON.stringify({ ok: failed.length === 0, manifest: manifestPath, checks: results }, null, 2));
} else {
  console.log(`金样 manifest 校验（${manifestPath}）\n`);
  for (const r of results) {
    console.log(`${r.ok ? "✓" : "✗"} ${r.label}${r.detail ? `\n    ${r.detail.replaceAll("\n", "\n    ")}` : ""}`);
  }
  console.log(failed.length
    ? `\n校验失败：${failed.length}/${results.length} 项。金样库与 manifest 不一致，先修复再合入。`
    : `\n校验通过：${results.length}/${results.length} 项。`);
}
process.exit(failed.length ? 1 : 0);
