// 清理残留的 e2e-think-* / e2e-probe-* 测试模型与助理
// 环境无关（Round C 复盘 item 9）：实例地址不再写死 9080——
// 取值顺序：进程环境 E2E_BASE_URL > E2E_ENV_FILE 覆盖层（路径分隔符可多层）> E2E_ENV_BASE（默认仓库根 .env.e2e）
import { existsSync, readFileSync } from "node:fs";
import { delimiter, dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));

function readEnvFile(file) {
  const values = {};
  if (!existsSync(file)) return values;
  for (const rawLine of readFileSync(file, "utf8").split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith("#")) continue;
    const idx = line.indexOf("=");
    if (idx <= 0) continue;
    values[line.slice(0, idx).trim()] = line.slice(idx + 1).trim().replace(/^["']|["']$/g, "");
  }
  return values;
}

const baseEnvFile = process.env.E2E_ENV_BASE || resolve(here, "..", "..", ".env.e2e");
const profileFiles = (process.env.E2E_ENV_FILE || "")
  .split(delimiter).map((p) => p.trim()).filter(Boolean).map(resolve);
const fileValues = { ...readEnvFile(baseEnvFile) };
for (const file of profileFiles) Object.assign(fileValues, readEnvFile(file));

const BASE = (process.env.E2E_BASE_URL || fileValues.E2E_BASE_URL || "").replace(/\/+$/, "");
if (!BASE) {
  console.error(
    `未取到 E2E_BASE_URL（进程环境 / ${baseEnvFile}${profileFiles.length ? ` / ${profileFiles.join(delimiter)}` : ""}）。\n` +
      "用法：E2E_BASE_URL=http://localhost:9080 node cleanup-stale.mjs（或配好 .env.e2e 后直接跑）",
  );
  process.exit(2);
}

const statePath = resolve(here, "e2e", ".auth", "state.json");
if (!existsSync(statePath)) {
  console.error(`登录态不存在：${statePath}（先跑 auth.setup 生成 storageState）`);
  process.exit(2);
}
const state = JSON.parse(readFileSync(statePath, "utf8"));
const TOKEN = state.origins?.[0]?.localStorage?.find((k) => k.name === "SUPERSONIC_TOKEN")?.value;
if (!TOKEN) {
  console.error(`登录态里没有 SUPERSONIC_TOKEN：${statePath}`);
  process.exit(2);
}
const H = { Authorization: `Bearer ${TOKEN}` };
const models = (await (await fetch(BASE + "/api/chat/model/getModelList", { headers: H })).json()).data || [];
const agents = (await (await fetch(BASE + "/api/chat/agent/getAgentList", { headers: H })).json()).data || [];
const staleModels = models.filter((m) => /^(e2e-think|e2e-probe)-(model|modelB|modelC|modelD|search)-\d+$/.test(m.name || ""));
const staleAgents = agents.filter((a) => /^e2e-think-agent-\d+$/.test(a.name || ""));
console.log(`[${BASE}] stale models: ${staleModels.length} | stale agents: ${staleAgents.length}`);
for (const a of staleAgents) await fetch(`${BASE}/api/chat/agent/${a.id}`, { method: "DELETE", headers: H });
for (const m of staleModels) await fetch(`${BASE}/api/chat/model/${m.id}`, { method: "DELETE", headers: H });
console.log("cleanup done");
