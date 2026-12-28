// len=0 复现：同页第二次 stream response body 读出 0 —— Playwright response.text() 在 SSE 连接复用下
// 的已知限制？还是真的空响应？用 curl 侧二次验证服务端行为
import { chromium } from '@playwright/test';
import { readFileSync } from 'node:fs';
const cfg = {};
for (const line of readFileSync(process.env.E2E_ENV_FILE || 'C:/Users/1/orca/workspaces/supersonic/card-fix2/scripts/e2e/fixtures/.env.cardfix2', 'utf-8').split(/\r?\n/)) {
  const m = line.match(/^([A-Z0-9_]+)=(.*)$/); if (m) cfg[m[1]] = m[2];
}
const BASE = cfg.E2E_BASE_URL;
const browser = await chromium.launch({ executablePath: cfg.E2E_CHROME_PATH || undefined });
const page = await browser.newPage();
const login = await page.request.fetch(`${BASE}/api/auth/user/login`, { method: 'POST', data: { name: 'admin', password: 'e6+jQ26AESREiBBuKM1u1A==' } }).then(r => r.json());
const TOKEN = login.data;
await page.goto(`${BASE}/webapp/login`, { waitUntil: 'load' });
await page.evaluate(t => localStorage.setItem('SUPERSONIC_TOKEN', t), TOKEN);
await page.goto(`${BASE}/webapp/chat/?agentId=5`, { waitUntil: 'load' });
await page.waitForSelector('#chatInput:visible', { timeout: 90000 });
await page.getByText('新对话', { exact: true }).first().click();
await page.waitForTimeout(800);
const isPostTo = (r, ep) => r.url().includes(`/chat/query/${ep}`) && r.request().method() === 'POST';
async function ask(q) {
  const p = page.waitForResponse(r => isPostTo(r, 'stream'), { timeout: 180000 }).catch(() => undefined);
  await page.locator('#chatInput').filter({ visible: true }).first().fill(q);
  await page.locator('#chatInput').filter({ visible: true }).first().press('Enter');
  const r = await p;
  let body;
  try { body = await r.body(); } catch (e) { body = 'BODY_ERR: ' + String(e).slice(0, 200); }
  console.log(`[${q.slice(0,6)}] status=${r && r.status()} bodyLen=${body && body.length} finished=${body && body.includes ? body.includes('RUN_FINISHED') : '?'}`);
  if (body && body.length < 1000) console.log('  BODY:', String(body).slice(0, 400));
}
await ask('哪位用户的消息最多？');
await page.waitForTimeout(30000);
await ask('最近7天每天有多少会话？');
await browser.close();
