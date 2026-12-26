// 清理残留的 e2e-think-* / e2e-probe-* 测试模型与助理
import { readFileSync } from "node:fs";
const state = JSON.parse(readFileSync("e2e/.auth/state.json", "utf8"));
const TOKEN = state.origins?.[0]?.localStorage?.find((k) => k.name === "SUPERSONIC_TOKEN")?.value;
const BASE = "http://localhost:9080";
const H = { Authorization: `Bearer ${TOKEN}` };
const models = (await (await fetch(BASE + "/api/chat/model/getModelList", { headers: H })).json()).data || [];
const agents = (await (await fetch(BASE + "/api/chat/agent/getAgentList", { headers: H })).json()).data || [];
const staleModels = models.filter((m) => /^(e2e-think|e2e-probe)-(model|modelB|modelC|modelD|search)-\d+$/.test(m.name || ""));
const staleAgents = agents.filter((a) => /^e2e-think-agent-\d+$/.test(a.name || ""));
console.log("stale models:", staleModels.length, "| stale agents:", staleAgents.length);
for (const a of staleAgents) await fetch(`${BASE}/api/chat/agent/${a.id}`, { method: "DELETE", headers: H });
for (const m of staleModels) await fetch(`${BASE}/api/chat/model/${m.id}`, { method: "DELETE", headers: H });
console.log("cleanup done");
