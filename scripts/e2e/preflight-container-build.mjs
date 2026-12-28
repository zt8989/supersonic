#!/usr/bin/env node
/**
 * 容器构建前置自检（Round C 复盘 item 1：消灭"构建 3 小时调试闭环"）。
 *
 * 在 `podman compose build` / `docker build` 之前跑一遍秒级自检，任一项不满足即 fail-fast
 * 并输出完整问题清单（不凑合、不静默降级）：
 *   1. 构建上下文存在且形态正确（pom.xml + webapp/ 在场）；
 *   2. 基础镜像（Containerfile 全部外部 FROM）已拉到本地——镜像名从 Containerfile 解析，
 *      不在本脚本写死，Containerfile 换基线后自检自动跟随；
 *   3. .containerignore 在场且含关键排除（node_modules / .git / 递归 target / NUL 残留），否则
 *      构建上下文上传会拖几十分钟甚至被 NUL 文件炸掉（c3/c4 实证）；
 *   4. 构建上下文内无 Windows 保留设备名文件（NUL/CON/PRN/AUX/COM1-9/LPT1-9）——tar stat
 *      到 99B 读到 0B 必炸 context 上传（c3 实证）；
 *   5. Containerfile 已设置 NODE_OPTIONS（fe-build 阶段 webpack 堆上限）——缺失时 podman
 *      machine 无 swap 下 webpack 峰值 RSS 超限被内核静默 OOM 杀（c6 实证）。
 *
 * 用法：
 *   node preflight-container-build.mjs [--context <dir>] [--containerfile <path>]
 *                                      [--engine podman|docker] [--json]
 * 环境变量（与 flag 等价，flag 优先）：
 *   E2E_BUILD_CONTEXT     构建上下文目录（默认仓库根）
 *   E2E_CONTAINERFILE     Containerfile 路径（默认依次尝试 <context>/container/Containerfile.stack、
 *                         <context>/container/Containerfile、<context>/Dockerfile）
 *   E2E_CONTAINER_ENGINE  podman（默认）| docker
 *
 * 退出码：0=全部通过；1=存在失败项（清单已打印）；2=用法/参数错误。
 * 本脚本只读文件系统与镜像仓库本地状态，不发起构建、不访问网络。
 */
import { spawnSync } from "node:child_process";
import {
  existsSync,
  readdirSync,
  readFileSync,
  statSync,
} from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

// ---------- 参数 ----------

function parseArgs(argv) {
  const opts = { context: undefined, containerfile: undefined, engine: undefined, json: false };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--context") opts.context = argv[++i];
    else if (arg === "--containerfile") opts.containerfile = argv[++i];
    else if (arg === "--engine") opts.engine = argv[++i];
    else if (arg === "--json") opts.json = true;
    else {
      console.error(`未知参数：${arg}`);
      process.exit(2);
    }
  }
  return opts;
}

const args = parseArgs(process.argv.slice(2));
const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..");
const context = resolve(args.context || process.env.E2E_BUILD_CONTEXT || repoRoot);
const engine = (args.engine || process.env.E2E_CONTAINER_ENGINE || "podman").toLowerCase();
if (!["podman", "docker"].includes(engine)) {
  console.error(`--engine 只支持 podman|docker，当前：${engine}`);
  process.exit(2);
}
if (!existsSync(context) || !statSync(context).isDirectory()) {
  console.error(`构建上下文不存在或不是目录：${context}`);
  process.exit(2);
}

const CONTAINERFILE_CANDIDATES = args.containerfile
  ? [resolve(args.containerfile)]
  : [
      process.env.E2E_CONTAINERFILE && resolve(process.env.E2E_CONTAINERFILE),
      join(context, "container", "Containerfile.stack"),
      join(context, "container", "Containerfile"),
      join(context, "Dockerfile"),
    ].filter(Boolean);
const containerfile = CONTAINERFILE_CANDIDATES.find((p) => existsSync(p));

// ---------- 结果收集 ----------

/** @type {{n:number,name:string,ok:boolean,detail:string}[]} */
const results = [];
function record(name, ok, detail) {
  results.push({ n: results.length + 1, name, ok, detail });
}

// ---------- 工具 ----------

function engineRun(args_, timeoutMs = 30_000) {
  return spawnSync(engine, args_, { encoding: "utf8", timeout: timeoutMs, windowsHide: true });
}

function engineAvailable() {
  const r = spawnSync(engine, ["--version"], { encoding: "utf8", timeout: 15_000, windowsHide: true });
  return r.status === 0;
}

/** 从 Containerfile 解析全部外部基础镜像（FROM 行；跳过 stage 别名引用）。 */
function parseBaseImages(text) {
  const stageAliases = new Set();
  const froms = [];
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line.toUpperCase().startsWith("FROM ") || line.startsWith("#")) continue;
    // FROM [--options] <image> [AS <alias>]；scratch 无镜像
    const body = line.slice(5).trim();
    const tokens = body.split(/\s+/).filter((t) => !t.startsWith("--") && t.toUpperCase() !== "AS");
    const imageRef = tokens[0];
    const alias = tokens[1];
    if (alias) stageAliases.add(alias.toLowerCase());
    if (imageRef && imageRef.toLowerCase() !== "scratch") froms.push(imageRef);
  }
  // 内部 stage 引用不是外部镜像
  return [...new Set(froms.filter((ref) => !stageAliases.has(ref.toLowerCase())))];
}

/** 极简 gitignore 风格匹配（best-effort：** / * / ? / 目录尾斜杠 / 锚定 / 无斜杠按 basename）。 */
function makeIgnoreMatcher(lines) {
  const rules = lines
    .map((l) => l.trim())
    .filter((l) => l && !l.startsWith("#") && !l.startsWith("!")); // 取反规则忽略（保守方向：多扫不少扫）
  const toRegex = (pattern) => {
    let anchored = pattern.startsWith("/");
    let p = anchored ? pattern.slice(1) : pattern;
    const dirOnly = p.endsWith("/");
    if (dirOnly) p = p.slice(0, -1);
    const hasSlash = p.includes("/");
    let rx = p
      .replace(/[.+^${}()|[\]\\]/g, "\\$&")
      .replace(/\*\*/g, "\u0000")
      .replace(/\*/g, "[^/]*")
      .replace(/\?/g, "[^/]")
      .replace(/\u0000/g, ".*");
    if (!hasSlash && !anchored) rx = `(^|.*/)${rx}`;
    rx = `^${rx}${dirOnly ? "(/.*)?" : "(/.*)?"}$`;
    return new RegExp(rx);
  };
  const compiled = rules.map(toRegex);
  return (relPath, isDir) =>
    compiled.some((rx) => rx.test(relPath) || (isDir && rx.test(`${relPath}/`)));
}

const WINDOWS_RESERVED = /^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\..*)?$/i;

/** 遍历上下文（跳过 ignore 命中的路径），收集 Windows 保留设备名文件/目录。 */
function findReservedNames(context_, ignoreMatch, cap = 200) {
  const hits = [];
  const walk = (dir, rel) => {
    if (hits.length >= cap) return;
    let entries;
    try {
      entries = readdirSync(dir, { withFileTypes: true });
    } catch {
      return; // 无权限/已被删除：不阻塞自检
    }
    for (const entry of entries) {
      const relPath = rel ? `${rel}/${entry.name}` : entry.name;
      if (ignoreMatch(relPath, entry.isDirectory())) continue;
      if (WINDOWS_RESERVED.test(entry.name)) {
        hits.push(relPath);
        if (hits.length >= cap) return;
        continue;
      }
      if (entry.isDirectory()) walk(join(dir, entry.name), relPath);
    }
  };
  walk(context_, "");
  return hits;
}

// ---------- 检查项 ----------

if (!containerfile) {
  console.error("未找到 Containerfile，尝试过：\n  " + CONTAINERFILE_CANDIDATES.join("\n  ") +
    "\n用 --containerfile 或 E2E_CONTAINERFILE 显式指定。");
  process.exit(2);
}
const containerfileText = readFileSync(containerfile, "utf8");

// 1) 上下文形态
{
  const hasPom = existsSync(join(context, "pom.xml"));
  const hasWebapp = existsSync(join(context, "webapp"));
  record(
    "构建上下文形态（pom.xml + webapp/ 在场）",
    hasPom && hasWebapp,
    `context=${context}；pom.xml=${hasPom ? "ok" : "缺失"}，webapp/=${hasWebapp ? "ok" : "缺失"}` +
      (hasPom && hasWebapp ? "" : "（不在仓库根跑构建？用 --context 指向正确上下文）"),
  );
}

// 2) 基础镜像三件在本地
{
  const images = parseBaseImages(containerfileText);
  const engineOk = engineAvailable();
  if (!engineOk) {
    record(`${engine} 可用`, false, `${engine} --version 失败——容器引擎未安装或不在 PATH`);
  } else {
    record(`${engine} 可用`, true, "");
  }
  const missing = [];
  const details = [];
  for (const image of images) {
    const r = engineOk
      ? engineRun(engine === "podman" ? ["image", "exists", image] : ["image", "inspect", image])
      : null;
    const local = r ? r.status === 0 : false;
    details.push(`${image}: ${engineOk ? (local ? "本地已有" : "本地缺失") : "引擎不可用未核验"}`);
    if (!local && engineOk) missing.push(image);
  }
  record(
    `基础镜像已在本地（${engine}，${images.length} 个外部 FROM）`,
    engineOk && missing.length === 0,
    !engineOk
      ? "容器引擎不可用，无法核验本地镜像"
      : (details.length ? details.join("；") + "。" : "未从 Containerfile 解析到 FROM。") +
        (missing.length ? `\n先拉取缺失镜像（离线构建必失败，且拉取耗时以十分钟计）：\n` +
          missing.map((m) => `  ${engine} pull ${m}`).join("\n") : ""),
  );
}

// 3) .containerignore 生效
{
  const ignorePath = [join(context, ".containerignore"), join(context, ".dockerignore")]
    .find((p) => existsSync(p));
  if (!ignorePath) {
    record(
      ".containerignore 在场",
      false,
      `构建上下文缺少 .containerignore（${context}）——node_modules/target 等会全量进入构建上下文，` +
        "上传动辄数十分钟（Round C c1-c8 调试闭环主因之一）",
    );
  } else {
    const lines = readFileSync(ignorePath, "utf8").split(/\r?\n/).map((l) => l.trim());
    const required = [
      { pattern: "node_modules", why: "依赖目录必须排除，否则上下文上传爆炸" },
      { pattern: ".git", why: "版本库目录必须排除" },
      { pattern: "target", why: "Maven 产物必须排除（**/target）" },
      { pattern: "NUL", why: "Windows 保留名残留必须排除（NUL/NUL.*）" },
    ];
    const missingPatterns = required.filter(
      (r) => !lines.some((l) => l.includes(r.pattern)),
    );
    record(
      ".containerignore 生效（关键排除齐备）",
      missingPatterns.length === 0,
      ignorePath === join(context, ".dockerignore") && missingPatterns.length === 0
        ? "（使用 .dockerignore，podman 兼容）"
        : missingPatterns.length
          ? `缺关键排除项：${missingPatterns.map((m) => `${m.pattern}（${m.why}）`).join("；")}`
          : "（使用 .dockerignore，podman 兼容）",
    );
  }
}

// 4) 上下文内无 Windows 保留设备名文件
{
  const ignorePath = [join(context, ".containerignore"), join(context, ".dockerignore")]
    .find((p) => existsSync(p));
  const ignoreMatch = ignorePath
    ? makeIgnoreMatcher(readFileSync(ignorePath, "utf8").split(/\r?\n/))
    : () => false;
  const hits = findReservedNames(context, ignoreMatch);
  record(
    "上下文内无 NUL/Windows 保留名文件",
    hits.length === 0,
    hits.length
      ? `发现 ${hits.length} 个保留名文件（tar stat 到 99B 读到 0B 必炸 context 上传，c3 实证）：\n` +
        hits.map((h) => `  ${h}`).join("\n") +
        "\n删除（cmd: del \\\\.\\<路径>；或 git clean / WSL rm）后再构建"
      : "",
  );
}

// 5) NODE_OPTIONS 已设（fe 构建堆上限，防 podman machine 静默 OOM，c6 实证）
{
  const hasNodeOptions = /(^|\r?\n)\s*(ENV|ARG)\s+NODE_OPTIONS[=\s]/i.test(containerfileText)
    || /NODE_OPTIONS\s*[:=]/.test(containerfileText);
  const hasHeapCap = /NODE_OPTIONS[^\r\n]*max-old-space-size/i.test(containerfileText);
  record(
    "Containerfile 已设 NODE_OPTIONS（webpack 堆上限）",
    hasNodeOptions && hasHeapCap,
    hasNodeOptions && hasHeapCap
      ? ""
      : `Containerfile（${containerfile}）缺少 NODE_OPTIONS=--max-old-space-size=<n>：` +
        "小内存 podman machine 无 swap 时 webpack 峰值 RSS 超限被内核静默 OOM 杀（c6 实证：Compiling 后零诊断退出）",
  );
}

// ---------- 报告 ----------

const failed = results.filter((r) => !r.ok);
if (args.json) {
  console.log(JSON.stringify({
    ok: failed.length === 0,
    context,
    containerfile,
    engine,
    checks: results,
  }, null, 2));
} else {
  console.log(`容器构建前置自检（context=${context}，containerfile=${containerfile}，engine=${engine}）\n`);
  for (const r of results) {
    console.log(`${r.ok ? "✓" : "✗"} ${r.n}. ${r.name}${r.detail ? `\n    ${r.detail.replaceAll("\n", "\n    ")}` : ""}`);
  }
  console.log(
    failed.length
      ? `\n自检失败：${failed.length}/${results.length} 项不满足，先修复上列清单再构建（fail-fast，避免构建闭环空转）。`
      : `\n自检通过：${results.length}/${results.length} 项满足，可以开始构建。`,
  );
}
process.exit(failed.length ? 1 : 0);
