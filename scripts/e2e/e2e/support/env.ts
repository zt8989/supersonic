/**
 * e2e 配置加载（单一来源分层版，Round C 复盘 item 6）：
 *
 * 分层与优先级：进程环境变量 > E2E_ENV_FILE（profile 覆盖层，可用系统路径分隔符给多个路径，
 * 后面的覆盖前面的）> E2E_ENV_BASE（基础文件，默认仓库根 .env.e2e，从 .env.e2e.example 复制创建）。
 * profile 只写与基础文件的差异，避免多份完整副本漂移；与机器相关的值（Chrome 路径、mock 日志路径等）
 * 放在本机自己的未入库覆盖层里，不提交。
 *
 * 字段说明（模板见仓库根目录 .env.e2e.example）：
 *   E2E_BASE_URL         必填。目标 supersonic 实例地址（如 http://localhost:9080），实例须已启动（配置不含 webServer）
 *   E2E_ADMIN_USER       必填。登录用户名（admin），auth.setup.ts 用它走真实登录表单
 *   E2E_ADMIN_PASSWORD   必填。登录密码
 *   E2E_AGENT_ID         必填。走查目标助理 id（5 = winbuddy 助理）
 *   E2E_LLM_BASE_URL     必填。以下三项为实例侧 LLM 网关配置（起实例 / 绑 chat model 时使用），E2E 不直连，
 *   E2E_LLM_API_KEY          但与集成测试共用本文件，缺失即视为配置不完整
 *   E2E_LLM_MODEL
 *   E2E_CHROME_PATH      可选。Chrome/Chromium 可执行文件路径；留空时用 playwright 自带 chromium（npx playwright install chromium）
 *   E2E_Q1_USER          可选。Q1「哪位用户的消息最多？」期望命中的用户 id（默认 233151）
 *   E2E_Q1_MIN_COUNT     可选。Q1 期望的最小消息数（默认 410，数据只增不减）
 */
import { existsSync, readFileSync } from "node:fs";
import { delimiter, join, resolve } from "node:path";
import { tmpdir } from "node:os";

/** scripts/e2e 目录（本文件位于 scripts/e2e/e2e/support/）。 */
export const PROJECT_DIR = resolve(__dirname, "..", "..");

/** 基础 env 文件（单一来源）：可用 E2E_ENV_BASE 指定其它路径。 */
export const BASE_ENV_FILE = process.env.E2E_ENV_BASE || resolve(PROJECT_DIR, "..", "..", ".env.e2e");

/** profile 覆盖层：可用 E2E_ENV_FILE 指定（可含多个路径，用系统路径分隔符分隔）。 */
export const PROFILE_ENV_FILES = (process.env.E2E_ENV_FILE || "")
  .split(delimiter)
  .map((part) => part.trim())
  .filter(Boolean)
  .map((path) => resolve(path));

/**
 * KEY=VALUE 简易解析（dotenv 语义对齐，复审 MINOR）：
 * - 成对引号内原样保留（不再误判行尾引号外的内容）；引号后剩余内容（行尾注释）忽略；
 * - 未加引号值：剥除行内注释（` #` 起的空白+井号，dotenv 同款），空值 `KEY=` 保留为空串（显式置空）；
 * - 不写回 process.env（优先级由分层合并在读取时处理）。
 */
function parseEnvValue(raw: string): string {
  const v = raw.trim();
  const q = v[0];
  if (q === '"' || q === "'") {
    const end = v.indexOf(q, 1);
    return end === -1 ? v.slice(1) : v.slice(1, end);
  }
  return v.replace(/\s+#.*$/, "").trim();
}

function readEnvFile(file: string): Record<string, string> {
  const values: Record<string, string> = {};
  if (!existsSync(file)) {
    return values;
  }
  for (const rawLine of readFileSync(file, "utf8").split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith("#")) {
      continue;
    }
    const idx = line.indexOf("=");
    if (idx <= 0) {
      continue;
    }
    values[line.slice(0, idx).trim()] = parseEnvValue(line.slice(idx + 1));
  }
  return values;
}

const missingFiles = [
  // 基础文件缺席时仅在没有任何覆盖层时报错（纯 profile 也能独立成套配置）
  !existsSync(BASE_ENV_FILE) && PROFILE_ENV_FILES.length === 0 ? BASE_ENV_FILE : null,
  ...PROFILE_ENV_FILES.filter((f) => !existsSync(f)),
].filter(Boolean) as string[];
if (missingFiles.length > 0) {
  throw new Error(
    `[E2E] 未找到配置文件：${missingFiles.join("；")}\n` +
      "基础文件请从 .env.e2e.example 复制创建；profile 覆盖层用 E2E_ENV_FILE 指定，叠加于 E2E_ENV_BASE（默认仓库根 .env.e2e）之上",
  );
}

/** 分层合并结果：base → 逐层 profile 覆盖；进程环境在读取时另行优先。 */
const fileValues: Record<string, string> = { ...readEnvFile(BASE_ENV_FILE) };
for (const file of PROFILE_ENV_FILES) {
  Object.assign(fileValues, readEnvFile(file));
}

/** 单值读取：进程环境 > 合并后的文件层。 */
function lookup(key: string): string | undefined {
  return process.env[key]?.trim() || fileValues[key]?.trim() || undefined;
}

function requireEnv(key: string): string {
  const value = lookup(key);
  if (!value) {
    throw new Error(
      `[E2E] 缺少必填字段 ${key}（base=${BASE_ENV_FILE}` +
        (PROFILE_ENV_FILES.length ? `；profile=${PROFILE_ENV_FILES.join(delimiter)}` : "") + "）",
    );
  }
  return value;
}

function optionalEnv(key: string): string | undefined {
  return lookup(key);
}

// 实例侧 LLM 配置：E2E 不直连，但要求配置完整（与集成测试共用 .env.e2e）
for (const key of ["E2E_LLM_BASE_URL", "E2E_LLM_API_KEY", "E2E_LLM_MODEL"]) {
  requireEnv(key);
}

const q1MinCount = Number(optionalEnv("E2E_Q1_MIN_COUNT") ?? 410);
if (!Number.isFinite(q1MinCount)) {
  throw new Error(`[E2E] E2E_Q1_MIN_COUNT 必须是数字，当前值：${process.env.E2E_Q1_MIN_COUNT}`);
}

// mock 事件条件等待参数（thinking 透传等用例）：超时上限与轮询间隔均可按环境调；
// 轮询间隔硬上限 5s（Round C 复盘 item 5 口径），超时必须报因而不得静默空等
const mockEventTimeoutMs = Number(optionalEnv("E2E_MOCK_EVENT_TIMEOUT_MS") ?? 120_000);
const mockPollIntervalMs = Number(optionalEnv("E2E_MOCK_POLL_INTERVAL_MS") ?? 2_000);
if (!Number.isFinite(mockEventTimeoutMs) || mockEventTimeoutMs <= 0) {
  throw new Error(`[E2E] E2E_MOCK_EVENT_TIMEOUT_MS 必须是正数，当前值：${process.env.E2E_MOCK_EVENT_TIMEOUT_MS}`);
}
if (!Number.isFinite(mockPollIntervalMs) || mockPollIntervalMs <= 0) {
  throw new Error(`[E2E] E2E_MOCK_POLL_INTERVAL_MS 必须是正数，当前值：${process.env.E2E_MOCK_POLL_INTERVAL_MS}`);
}

export const env = {
  /** 实例地址，去掉末尾斜杠。 */
  baseUrl: requireEnv("E2E_BASE_URL").replace(/\/+$/, ""),
  adminUser: requireEnv("E2E_ADMIN_USER"),
  adminPassword: requireEnv("E2E_ADMIN_PASSWORD"),
  /** E2E 专用账号（owner 要求：admin 留给人工测试，e2e 一律用 e2e_bot）；缺省回落到 admin 字段。 */
  e2eUser: optionalEnv("E2E_USER") ?? requireEnv("E2E_ADMIN_USER"),
  e2ePassword: optionalEnv("E2E_PASSWORD") ?? requireEnv("E2E_ADMIN_PASSWORD"),
  agentId: requireEnv("E2E_AGENT_ID"),
  /** join 探测夹具助理（agui-stream/Q3 专用，绑 mock S2SQL LLM + join 数据集；默认 6）。 */
  aguiAgentId: Number(optionalEnv("E2E_AG_UI_AGENT_ID") ?? "6"),
  chromePath: optionalEnv("E2E_CHROME_PATH"),
  /** Q1 期望命中的用户 id。 */
  q1User: optionalEnv("E2E_Q1_USER") ?? "233151",
  /** Q1 期望的最小消息数。 */
  q1MinCount,
  /**
   * 实例侧 mock LLM 地址（必填，env 注入）：
   * - E2E_S2SQL_MOCK_BASE_URL：s2sql_mock.py（约定 18001），绑夹具助理的 S2SQL 解析模型；
   * - E2E_THINK_MOCK_BASE_URL：openai_mock.py/log_proxy.py（约定 18081），思考强度用例辅助模型；
   * 复审 MEDIUM-b：不设任何 host 缺省兑底（原 host.docker.internal 回落已删）——一律由
   * env 文件/进程环境显式注入，缺失即 fail-fast 报变量名（requireEnv）。容器部署常见值
   * host.docker.internal、原生部署常见值 127.0.0.1，见 .env.e2e.example 与 e2e-spec.md「夹具与环境」。
   */
  s2sqlMockBaseUrl: requireEnv("E2E_S2SQL_MOCK_BASE_URL").replace(/\/+$/, ""),
  thinkMockBaseUrl: requireEnv("E2E_THINK_MOCK_BASE_URL").replace(/\/+$/, ""),
  /** 两个 mock 的请求日志路径（openai_mock.py / log_proxy.py / s2sql_mock.py 写、用例读断言）。
   *  环境无关（item 9）：缺省落系统临时目录（与 log_proxy.py 同口径，跨平台一致），可用 env 文件/进程环境覆盖。 */
  s2sqlMockLog: optionalEnv("E2E_S2SQL_MOCK_LOG") ?? join(tmpdir(), "s2sql_mock_requests.log"),
  thinkMockLog: optionalEnv("E2E_THINK_MOCK_LOG") ?? join(tmpdir(), "openai_mock_requests.log"),
  /** golden 精样文件（LLM 真实返回固化，extract_golden.java 生成、s2sql_mock.py 回放、
   *  golden-replay.spec.ts 逐字段校验；含 questions（S2SQL）与 rewrites（REWRITE_MULTI_TURN 改写：
   *  identity 恒等透传 / rewrite 非透传）；缺省随仓库 fixtures/golden/llm-golden.json）。 */
  goldenFile: optionalEnv("E2E_LLM_GOLDEN_FILE")
    ?? resolve(PROJECT_DIR, "fixtures", "golden", "llm-golden.json"),
  /** mock 事件条件等待超时上限（毫秒；事件到达即返回，仅超时时报因）。默认 120s。 */
  mockEventTimeoutMs,
  /** mock 事件轮询间隔（毫秒，硬上限 5s）。默认 2s。 */
  mockPollIntervalMs: Math.min(mockPollIntervalMs, 5_000),
};

/** 登录态文件：setup 项目写入，chromium 项目读取。含 token，已 gitignore。 */
export const STORAGE_STATE_PATH = resolve(PROJECT_DIR, "e2e", ".auth", "state.json");
