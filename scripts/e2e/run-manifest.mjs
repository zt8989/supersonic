#!/usr/bin/env node
/**
 * run-manifest 可观测性（Round C 复盘 item 8）：每轮验收产出一行式 manifest，记录——
 *   - 各阶段耗时（stage start/end 成对记录，durationMs 自动计算）；
 *   - 镜像 ID（image 子命令按 ref 查询容器引擎取摘要）；
 *   - 金样版本（finalize 时读取 fixtures/golden/manifest.json：manifest 摘要 + 各条目指纹/状态）；
 *   - git HEAD、开始/结束时间、自由备注。
 *
 * 用法（在验收流程各阶段间调用）：
 *   node run-manifest.mjs begin  --run-id rc2 [--dir <dir>]
 *   node run-manifest.mjs stage  --name build --phase start
 *   node run-manifest.mjs image  --ref supersonic-stack:c1
 *   node run-manifest.mjs stage  --name build --phase end --note "podman compose build"
 *   node run-manifest.mjs note   --text "双配置组合验收"
 *   node run-manifest.mjs finalize
 *   node run-manifest.mjs show
 *
 * manifest 路径：E2E_RUN_MANIFEST_DIR 或 --dir（默认 <repoRoot>/test-results/run-manifest/run-manifest.json）。
 * 环境无关：引擎（podman|docker，E2E_CONTAINER_ENGINE）、目录、镜像 ref 全部参数注入；脚本内无机器路径/端口。
 * 退出码：0 成功；1=状态机错误（未 begin 就 stage 等）；2=用法错误。
 */
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

function parseArgs(argv) {
  const opts = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--run-id" || a === "--dir" || a === "--name" || a === "--phase" || a === "--note" || a === "--text" || a === "--ref" || a === "--engine") {
      opts[a.slice(2)] = argv[++i];
    } else if (a === "begin" || a === "stage" || a === "image" || a === "note" || a === "finalize" || a === "show") {
      opts.command = a;
    } else {
      console.error(`未知参数：${a}`);
      process.exit(2);
    }
  }
  return opts;
}

const args = parseArgs(process.argv.slice(2));
if (!args.command) {
  console.error("用法：run-manifest.mjs begin|stage|image|note|finalize|show（--help 见文件头注释）");
  process.exit(2);
}
const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..");
const manifestDir = resolve(args.dir ?? process.env.E2E_RUN_MANIFEST_DIR ?? join(repoRoot, "test-results", "run-manifest"));
const manifestPath = join(manifestDir, "run-manifest.json");

const now = () => new Date().toISOString();
const sha256Lf = (bytes) =>
  createHash("sha256").update(bytes.toString("utf8").replace(/\r\n/g, "\n"), "utf8").digest("hex");

function loadState() {
  if (!existsSync(manifestPath)) return null;
  return JSON.parse(readFileSync(manifestPath, "utf8"));
}

function saveState(state) {
  mkdirSync(manifestDir, { recursive: true });
  writeFileSync(manifestPath, JSON.stringify(state, null, 2) + "\n", "utf8");
}

function gitHead() {
  const r = spawnSync("git", ["rev-parse", "HEAD"], { cwd: repoRoot, encoding: "utf8", windowsHide: true });
  return r.status === 0 ? r.stdout.trim() : null;
}

/** 金样版本：manifest 文件摘要 + 各条目 id/指纹/状态（缺失时不致命，记 null）。 */
function collectGolden() {
  const goldenManifest = join(repoRoot, "scripts", "e2e", "fixtures", "golden", "manifest.json");
  if (!existsSync(goldenManifest)) {
    return { manifestSha256: null, note: "golden manifest 不存在（item 3 落地前抓取的轮次）" };
  }
  const bytes = readFileSync(goldenManifest);
  const data = JSON.parse(bytes.toString("utf8"));
  return {
    manifestSha256: sha256Lf(bytes),
    entries: (data.entries ?? []).map((e) => ({
      id: e.id, kind: e.kind, status: e.status, fingerprint: e.fingerprint,
    })),
  };
}

function collectImageIds(state) {
  const engine = (state.engine ?? "podman").toLowerCase();
  const ids = {};
  for (const ref of state.pendingImageRefs ?? []) {
    const r = spawnSync(
      engine,
      engine === "podman" ? ["inspect", "--format", "{{.Id}}", ref] : ["image", "inspect", "--format", "{{.Id}}", ref],
      { encoding: "utf8", timeout: 30_000, windowsHide: true },
    );
    ids[ref] = r.status === 0 ? r.stdout.trim() : null;
  }
  return ids;
}

let state = loadState();

switch (args.command) {
  case "begin": {
    if (!args["run-id"]) {
      console.error("begin 需要 --run-id");
      process.exit(2);
    }
    state = {
      schemaVersion: 1,
      runId: args["run-id"],
      startedAt: now(),
      gitHead: gitHead(),
      engine: args.engine ?? process.env.E2E_CONTAINER_ENGINE ?? "podman",
      stages: {},
      imageIds: {},
      pendingImageRefs: [],
      notes: [],
      finalized: false,
    };
    break;
  }
  case "stage": {
    if (!state) fail("先执行 begin");
    if (!args.name || !["start", "end"].includes(args.phase)) {
      console.error("stage 需要 --name <阶段名> --phase start|end");
      process.exit(2);
    }
    const stage = state.stages[args.name] ?? {};
    if (args.phase === "start") {
      stage.startedAt = now();
      stage.note = args.note ?? stage.note;
    } else {
      stage.finishedAt = now();
      stage.durationMs = stage.startedAt
        ? new Date(stage.finishedAt) - new Date(stage.startedAt)
        : null;
      if (args.note) stage.note = args.note;
    }
    state.stages[args.name] = stage;
    break;
  }
  case "image": {
    if (!state) fail("先执行 begin");
    if (!args.ref) {
      console.error("image 需要 --ref <镜像 ref>");
      process.exit(2);
    }
    if (!state.pendingImageRefs.includes(args.ref)) state.pendingImageRefs.push(args.ref);
    break;
  }
  case "note": {
    if (!state) fail("先执行 begin");
    if (!args.text) {
      console.error("note 需要 --text");
      process.exit(2);
    }
    state.notes.push({ at: now(), text: args.text });
    break;
  }
  case "finalize": {
    if (!state) fail("先执行 begin");
    state.finishedAt = now();
    state.finalized = true;
    state.golden = collectGolden();
    state.imageIds = { ...collectImageIds(state), ...(state.imageIds ?? {}) };
    state.pendingImageRefs = undefined;
    break;
  }
  case "show": {
    if (!state) fail("尚无 manifest（先 begin）");
    console.log(JSON.stringify(state, null, 2));
    process.exit(0);
  }
}

if (args.command !== "show") {
  saveState(state);
  console.log(`[${args.command}] -> ${manifestPath}`);
}

function fail(msg) {
  console.error(`ERROR: ${msg}（manifest=${manifestPath}）`);
  process.exit(1);
}
