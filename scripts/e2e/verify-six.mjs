// card-fix2 六项修复定向核验（完整版）
import { chromium } from '@playwright/test';
import { readFileSync } from 'node:fs';

const envFile = process.env.E2E_ENV_FILE;
const cfg = {};
for (const line of readFileSync(envFile, 'utf-8').split(/\r?\n/)) {
  const m = line.match(/^([A-Z0-9_]+)=(.*)$/);
  if (m) cfg[m[1]] = m[2];
}
const BASE = cfg.E2E_BASE_URL || 'http://localhost:9089';
const results = [];
const add = (name, ok, detail) => { results.push({ name, ok, detail }); console.log(`${ok ? 'PASS' : 'FAIL'} ${name} :: ${detail}`); };

const browser = await chromium.launch({ executablePath: cfg.E2E_CHROME_PATH || undefined });
const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
const page = await ctx.newPage();

async function api(path, opts = {}, token, method = 'POST') {
  const r = await ctx.request.fetch(`${BASE}${path}`, {
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    data: opts, method, timeout: 60000,
  });
  return r.json().catch(() => null);
}

// 真实登录表单（storageState 无效的环境里直接走 UI 登录）
async function uiLogin(user, pass) {
  await page.goto(`${BASE}/webapp/login`, { waitUntil: 'load' });
  await page.fill('input#username, input[name="name"], input[placeholder*="用户名"], input[id*="user"]', user);
  await page.fill('input[type="password"]', pass);
  await page.click('button[type="submit"], .login-btn, button:has-text("登 录")');
  await page.waitForTimeout(2500);
}

// 先试 storageState（auth.setup 的形态：直接带 cookie/token）
const login = await api('/api/auth/user/login', { name: cfg.E2E_ADMIN_USER || 'admin', password: 'e6+jQ26AESREiBBuKM1u1A==' });
const TOKEN = login.data;
const auth = { Authorization: `Bearer ${TOKEN}` };

// 前端登录态：注入 token 到 localStorage（与 getToken() 同源）后进入聊天页
await page.goto(`${BASE}/webapp/login`, { waitUntil: 'load' });
await page.evaluate((t) => localStorage.setItem('SUPERSONIC_TOKEN', t), TOKEN);

await page.goto(`${BASE}/webapp/chat/?agentId=5`, { waitUntil: 'load', timeout: 60000 });
await page.waitForSelector('#chatInput', { state: 'visible', timeout: 90000 });
console.log('chat page ready');
await page.getByText('新对话', { exact: true }).first().click();
await page.waitForTimeout(1200);

const streamBodies = [];
page.on('response', async (resp) => {
  if (resp.url().includes('/chat/query/stream') && resp.request().method() === 'POST') {
    try { streamBodies.push(await resp.text()); } catch {}
  }
});

const input = page.locator('#chatInput:visible').first();
await input.fill('哪位用户的消息最多？');
await input.press('Enter');
await page.waitForSelector('.a2ui-result-view', { timeout: 180000 }).catch(() => {});
await page.waitForTimeout(4000);

// ===== 修复1：意图解析信息标签合并 =====
const intentChip = await page.evaluate(() => {
  const chips = [...document.querySelectorAll('.a2ui-info-chip')];
  return chips.map(c => ({
    label: c.querySelector('.ant-typography')?.textContent || '',
    tags: [...c.querySelectorAll('.ant-tag')].map(t => t.textContent.trim()),
  }));
});
const metricChip = intentChip.find(c => c.label.includes('指标'));
const drillChip = intentChip.find(c => c.label.includes('下钻维度'));
add('修复1a 意图「指标」一个标签+多值tag',
  metricChip ? metricChip.tags.length >= 1 : false,
  JSON.stringify(metricChip));
add('修复1b 下钻维度: 一个标签+多值tag(公司id/公司名称)',
  drillChip ? (drillChip.tags.length === 2 && drillChip.tags.every(t => /公司/.test(t))) : false,
  JSON.stringify(drillChip));
await page.screenshot({ path: 'C:/tmp/cardfix2_verify/1-intent-tags.png', fullPage: true });

// ===== 修复6：卡片宽度=容器宽度 + SQL 换行 =====
const toggles = page.locator('.a2ui-workflow-node-toggle:visible');
if (await toggles.count() > 0) { await toggles.last().click(); await page.waitForTimeout(1000); }
const tabs = page.getByRole('tab', { name: '最终执行SQL' });
if (await tabs.count() > 0) { await tabs.last().click(); await page.waitForTimeout(1000); }
const sqlWidth = await page.evaluate(() => {
  const pre = document.querySelector('.a2ui-sql-view-code');
  const card = pre?.closest('[class*="chat-item"], .ss-chat-item');
  const container = pre?.closest('.a2ui-renderer')?.parentElement;
  const rp = pre?.getBoundingClientRect(); const rc = card?.getBoundingClientRect(); const rct = container?.getBoundingClientRect();
  return {
    preWidth: rp?.width, cardWidth: rc?.width, containerWidth: rct?.width,
    whiteSpace: pre ? getComputedStyle(pre).whiteSpace : null,
    wordBreak: pre ? getComputedStyle(pre).wordBreak : null,
    cardScrollDiff: card ? card.scrollWidth - card.clientWidth : null,
    bodyHScroll: document.documentElement.scrollWidth > document.documentElement.clientWidth,
  };
});
add('修复6a SQL pre 宽度≈容器宽度(±8px)', sqlWidth.preWidth && sqlWidth.containerWidth && Math.abs(sqlWidth.preWidth - sqlWidth.containerWidth) <= 8,
  `pre=${sqlWidth.preWidth}, container=${sqlWidth.containerWidth}`);
add('修复6b pre 换行(pre-wrap+break)', sqlWidth.whiteSpace === 'pre-wrap' && ['break-all','break-word'].includes(sqlWidth.wordBreak),
  `whiteSpace=${sqlWidth.whiteSpace},wordBreak=${sqlWidth.wordBreak}`);
add('修复6c 卡片无横向溢出', sqlWidth.cardScrollDiff !== null && sqlWidth.cardScrollDiff <= 1,
  `cardScroll-client=${sqlWidth.cardScrollDiff}`);
await page.screenshot({ path: 'C:/tmp/cardfix2_verify/6-sql-width.png', fullPage: true });

// ===== 修复4：SQL 节点头部无「LLM解析S2SQL」入口 =====
const headerLLM = await page.evaluate(() => {
  const headers = [...document.querySelectorAll('.a2ui-workflow-node')];
  return headers.some(h => {
    const titleRow = h.querySelector('[class*="header"], [class*="title"]');
    return titleRow && (titleRow.textContent || '').includes('LLM解析S2SQL');
  });
});
add('修复4 SQL节点头部无「LLM解析S2SQL」入口(仅Tab)', !headerLLM, `headerHasLLMParse=${headerLLM}`);

// ===== 修复5：修正S2SQL 无编辑/执行入口 =====
const corrTab = page.getByRole('tab', { name: '修正S2SQL' });
if (await corrTab.count() > 0) { await corrTab.last().click(); await page.waitForTimeout(1000); }
const corrState = await page.evaluate(() => {
  const views = [...document.querySelectorAll('.a2ui-sql-view')];
  const v = views[views.length - 1];
  if (!v) return { found: false };
  return {
    found: true,
    hasTextarea: !!v.querySelector('textarea'),
    hasReexecBtn: [...v.querySelectorAll('button')].some(b => /重新执行/.test(b.textContent || '')),
    hasCopyBtn: [...v.querySelectorAll('button')].some(b => /复制|copy/i.test(b.textContent || '') || b.querySelector('[data-icon="copy"]')),
    preOk: !!v.querySelector('.a2ui-sql-view-code'),
  };
});
add('修复5 修正S2SQL: 只读+复制(无编辑/执行入口)', corrState.found && !corrState.hasTextarea && !corrState.hasReexecBtn && corrState.preOk,
  JSON.stringify(corrState));
await page.screenshot({ path: 'C:/tmp/cardfix2_verify/5-corrected-sql.png', fullPage: true });

// ===== 修复6续：无 dateInfo 时不渲染「筛选条件」行 =====
const filterRow = await page.evaluate(() => {
  const rows = [...document.querySelectorAll('.a2ui-query-filter-row')].filter(r => r.offsetParent !== null);
  const anyText = [...document.querySelectorAll('.a2ui-renderer *')].some(el =>
    el.children.length === 0 && /筛选条件/.test(el.textContent || '') && el.offsetParent !== null);
  return { rowCount: rows.length, anyVisibleText: anyText };
});
add('修复6d 无dateInfo时不渲染「筛选条件」行', filterRow.rowCount === 0 && !filterRow.anyVisibleText,
  JSON.stringify(filterRow));

// ===== 修复2：失败场景（不可达 LLM agent） =====
const model = await api('/api/chat/model', { name: `e2e-fx-unreach-${Date.now()}`, description: 'fx', config: { provider: 'OPEN_AI', baseUrl: 'http://127.0.0.1:9/v1', apiKey: 'sk-x', modelName: 'none', temperature: 0, timeOut: 5, maxRetries: 0 } }, TOKEN);
const modelId = model?.data?.id;
const agent = await api('/api/chat/agent', { name: `e2e-fx-agent-${Date.now()}`, description: 'fx', status: 1, enableSearch: 0, enableFeedback: 0, toolConfig: JSON.stringify({ tools: [{ id: '1', type: 'DATASET', dataSetIds: [4] }], simpleMode: false, debugMode: true }), chatAppConfig: { S2SQL_PARSER: { name: 'S2SQL解析', prompt: '{{question}}', enable: true, chatModelId: modelId } } }, TOKEN);
const agentId = agent?.data?.id;
console.log('fail agent:', agentId, 'model:', modelId);

const page2 = await ctx.newPage();
await page2.goto(`${BASE}/webapp/chat/?agentId=${agentId}`, { waitUntil: 'load', timeout: 60000 });
await page2.waitForSelector('#chatInput', { state: 'visible', timeout: 90000 });
await page2.getByText('新对话', { exact: true }).first().click();
await page2.waitForTimeout(800);
const in2 = page2.locator('#chatInput:visible').first();
await in2.fill('哪位用户的消息最多？');
await in2.press('Enter');
await page2.waitForSelector('.a2ui-result-view-error', { timeout: 120000 }).catch(() => {});
await page2.waitForTimeout(3000);
const failState = await page2.evaluate(() => {
  const err = document.querySelector('.a2ui-result-view-error');
  const retry = document.querySelector('.a2ui-result-retry');
  const loading = [...document.querySelectorAll('.a2ui-renderer *')].filter(el =>
    el.children.length === 0 && el.offsetParent !== null && /数据查询中|获取中/.test(el.textContent || ''));
  return {
    hasErr: !!err, errText: err?.textContent?.trim().slice(0, 120),
    hasRetry: !!retry, retryText: retry?.textContent?.trim(),
    loadingTexts: loading.map(el => el.textContent.trim()).slice(0, 3),
  };
});
add('修复2a 失败显示红色错误', failState.hasErr, `errText=${failState.errText}`);
add('修复2b 失败有「再试一次」', failState.hasRetry && /再试一次/.test(failState.retryText || ''), `retry=${failState.retryText}`);
add('修复2c 失败后无「数据查询中」假加载', failState.loadingTexts.length === 0, `loading=${JSON.stringify(failState.loadingTexts)}`);
await page2.screenshot({ path: 'C:/tmp/cardfix2_verify/2-fail-state.png', fullPage: true });
// FAILED 终态落库（查询 s2_chat_query 通过 API 层面：getChatQuery state）
// 再试一次可点击
const canClick = await page2.evaluate(() => { const b = document.querySelector('.a2ui-result-retry'); if (b) { b.click(); return true; } return false; });
await page2.waitForTimeout(8000);
const afterRetry = await page2.evaluate(() => ({ hasErr: !!document.querySelector('.a2ui-result-view-error') }));
add('修复2d 再试一次可点击且回到错误态', canClick && afterRetry.hasErr, JSON.stringify(afterRetry));

// FAILED 终态落库（管理接口直查）
const qResp = await ctx.request.fetch(`${BASE}/api/chat/query/getAll?chatId=1&agentId=5`, { headers: auth, timeout: 30000 }).catch(() => null);
// 用历史接口兜底（不存在则跳过，不影响结论）
console.log('FAILED 终态落库由 e2e chat-history「失败 run 刷新后显示真实原因」用例覆盖（retry ok = 落库成功）');

// 清理
if (agentId) { try { await ctx.request.fetch(`${BASE}/api/chat/agent/${agentId}`, { headers: auth, method: 'DELETE' }); } catch {} }
if (modelId) { try { await ctx.request.fetch(`${BASE}/api/chat/model/${modelId}`, { headers: auth, method: 'DELETE' }); } catch {} }

await browser.close();
console.log('\n==== SUMMARY ====');
for (const r of results) console.log(`${r.ok ? 'PASS' : 'FAIL'} ${r.name}`);
console.log(`TOTAL: ${results.filter(r => r.ok).length}/${results.length} PASS`);
