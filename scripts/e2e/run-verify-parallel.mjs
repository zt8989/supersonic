#!/usr/bin/env node
/**
 * 构建 / 验证并行 runner（Round C 复盘 item 7：容器构建与原生单测可并行跑，互不阻塞）。
 *
 * 两条 lane 并发执行、输出带前缀分流到各自日志文件，任一失败整体退出码非 0：
 *   - build lane（默认：前置自检 + 容器构建）：E2E_PARALLEL_BUILD_CMD；
 *     未给命令但设了 E2E_BUILD_COMPOSE_FILE 时，默认
 *     `node preflight-container-build.mjs && podman compose -f <file> build <E2E_BUILD_SERVICE||rc-app>`
 *     （item 1 的构建前置自检先跑，秒级 fail-fast，不进构建闭环）；两者都未设则跳过该 lane；
 *   - test lane（默认：仓库根 `mvn -B test -Dspotless.skip=true` 原生单测）：E2E_PARALLEL_TEST_CMD。
 *
 * 用法：
 *   node run-verify-parallel.mjs [--build-cmd "..."] [--test-cmd "..."]
 *                                [--build-cwd <dir>] [--test-cwd <dir>]
 *                                [--log-dir <dir>] [--dry-run]
 * 环境变量：E2E_PARALLEL_BUILD_CMD / E2E_PARALLEL_TEST_CMD / E2E_BUILD_COMPOSE_FILE /
 *           E2E_BUILD_SERVICE / E2E_VERIFY_LOG_DIR
 *
 * 环境无关：命令、目录全部走参数/环境变量注入，脚本内不含任何机器路径、端口或镜像源。
 * 退出码：0=全部成功（或跳过）；1=任一执行中的 lane 失败；2=用法错误。
 * 本脚本不感知 e2e：test lane 默认跑的是 mvn 单测；不要把 e2e 命令配进来（owner 铁律，验收另跑）。
 */
import { spawn } from "node:child_process";
import { createWriteStream, mkdirSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

function parseArgs(argv) {
  const opts = {};
  for (let i = 0; i < argv.length; i++) {
    const known = ["--build-cmd", "--test-cmd", "--build-cwd", "--test-cwd", "--log-dir"];
    if (known.includes(argv[i])) {
      opts[argv[i].slice(2).replace(/-([a-z])/g, (_, c) => c.toUpperCase())] = argv[++i];
    } else if (argv[i] === "--dry-run") {
      opts.dryRun = true;
    } else {
      console.error(`未知参数：${argv[i]}（支持 ${known.join(" ")} --dry-run）`);
      process.exit(2);
    }
  }
  return opts;
}

const args = parseArgs(process.argv.slice(2));
const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..");
const composeFile = process.env.E2E_BUILD_COMPOSE_FILE || "";
const buildService = process.env.E2E_BUILD_SERVICE || "rc-app";
const defaultBuildCmd = composeFile
  ? `node "${join(repoRoot, "scripts", "e2e", "preflight-container-build.mjs")}" && podman compose -f "${composeFile}" build ${buildService}`
  : "";
const defaultTestCmd = "mvn -B test -Dspotless.skip=true";

const lanes = [
  {
    name: "build",
    title: "容器构建（含前置自检）",
    cmd: args.buildCmd ?? process.env.E2E_PARALLEL_BUILD_CMD ?? defaultBuildCmd,
    cwd: resolve(args.buildCwd ?? repoRoot),
  },
  {
    name: "test",
    title: "原生单测",
    cmd: args.testCmd ?? process.env.E2E_PARALLEL_TEST_CMD ?? defaultTestCmd,
    cwd: resolve(args.testCwd ?? repoRoot),
  },
];

const logDir = resolve(args.logDir ?? process.env.E2E_VERIFY_LOG_DIR ?? join(repoRoot, "test-results", "verify-parallel"));

console.log(`构建/验证并行 runner（log dir=${logDir}）`);
for (const lane of lanes) {
  console.log(`  [${lane.name}] cwd=${lane.cwd}\n      ${lane.cmd || "(未配置，跳过)"}`);
}

if (args.dryRun) {
  console.log("\n--dry-run：只打印计划，不执行。");
  process.exit(0);
}

mkdirSync(logDir, { recursive: true });

function runLane(lane) {
  if (!lane.cmd) {
    console.log(`[${lane.name}] 未配置命令，跳过`);
    return Promise.resolve({ ...lane, status: "skipped", code: null, ms: 0 });
  }
  return new Promise((resolveLane) => {
    const startedAt = Date.now();
    const logFile = join(logDir, `${lane.name}-${new Date().toISOString().replace(/[:.]/g, "-")}.log`);
    const logStream = createWriteStream(logFile);
    const child = spawn(lane.cmd, { cwd: lane.cwd, shell: true, windowsHide: true });
    console.log(`[${lane.name}] 开始（pid=${child.pid}，log=${logFile}）`);
    const pipe = (stream, tag) => {
      stream.setEncoding("utf8");
      let pending = "";
      stream.on("data", (chunk) => {
        pending += chunk;
        const lines = pending.split(/\r?\n/);
        pending = lines.pop() ?? "";
        for (const line of lines) {
          if (line.trim()) console.log(`[${tag}] ${line}`);
          logStream.write(line + "\n");
        }
      });
      stream.on("end", () => {
        if (pending.trim()) {
          console.log(`[${tag}] ${pending}`);
          logStream.write(pending + "\n");
        }
        logStream.end();
      });
    };
    pipe(child.stdout, lane.name);
    pipe(child.stderr, lane.name);
    child.on("error", (err) => {
      logStream.end();
      resolveLane({ ...lane, status: "failed", code: -1, ms: Date.now() - startedAt, error: String(err) });
    });
    child.on("close", (code) => {
      resolveLane({ ...lane, status: code === 0 ? "ok" : "failed", code, ms: Date.now() - startedAt });
    });
  });
}

const results = await Promise.all(lanes.map(runLane));

console.log("\n==== 并行结果 ====");
for (const r of results) {
  const secs = (r.ms / 1000).toFixed(1);
  console.log(`  [${r.name}] ${r.status}${r.code !== null ? ` (exit=${r.code})` : ""} ${secs}s${r.error ? ` :: ${r.error}` : ""}`);
}
const failed = results.filter((r) => r.status === "failed");
console.log(failed.length
  ? `并行验证失败：${failed.map((f) => f.name).join("、")} lane 失败，明细见 ${logDir}`
  : `并行验证完成：两 lane 互不阻塞，明细见 ${logDir}`);
process.exit(failed.length ? 1 : 0);
