// 复刻 askQuestion 全文语义（含 text() 读取）后接 Q2 fill
import { chromium } from '@playwright/test';
import { readFileSync } from 'node:fs';
const cfg = {};
for (const line of readFileSync(process.env.E2E_ENV_FILE || 'C:/Users/1/orca/workspaces/supersonic/card-fix2/scripts/e2e/fixtures/.env.cardfix2', 'utf-8').split(/\r?\n/)) {
  const m = line.match(/^([A-Z0-9_]+)=(.*)$/); if (m) cfg[m[1]] = m[2];
}
const BASE = cfg.E2E_BASE_URL;
const browser = await chromium.launch({ executablePath: cfg.E2E_CHROME_PATH || undefined });
const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
const login = await page.request.fetch(`${BASE}/api/auth/user/login`, { method: 'POST', data: { name: 'admin', password: 'e6+jQ26AESREiBBuKM1u1A==' } }).then(r => r.json());
await page.goto(`${BASE}/webapp/login`, { waitUntil: 'load' });
await page.evaluate(t => localStorage.setItem('SUPERSONIC_TOKEN', t), login.data);
await page.goto(`${BASE}/webapp/chat/?agentId=5`, { waitUntil: 'load' });
await page.waitForSelector('#chatInput:visible', { timeout: 90000 });
await page.getByText('新对话', { exact: true }).first().click();
await page.waitForTimeout(800);
const isPostTo = (r, ep) => r.url().includes(`/chat/query/${ep}`) && r.request().method() === 'POST';
async function ask(q) {
  const agUiResponse = page.waitForResponse(r => isPostTo(r, 'stream'), { timeout: 180000 }).catch(() => undefined);
  const parseResponse = page.waitForResponse(r => isPostTo(r, 'parse') && !r.url().includes('stream'), { timeout: 180000 }).catch(() => undefined);
  const executeResponse = page.waitForResponse(r => isPostTo(r, 'execute'), { timeout: 180000 }).catch(() => undefined);
  await page.locator('#chatInput').filter({ visible: true }).first().fill(q);
  await page.locator('#chatInput').filter({ visible: true }).first().press('Enter');
  const agUi = await agUiResponse;
  if (agUi && agUi.ok()) {
    const text = await agUi.text().catch(() => '');
    console.log(`[${q.slice(0,8)}] stream len=${text.length} finished=${text.includes('RUN_FINISHED')}`);
  } else {
    console.log(`[${q.slice(0,8)}] stream resp:`, agUi && agUi.status());
  }
  return;
}
await ask('哪位用户的消息最多？');
// spec 中 Q1 还有 waitForAnswerCard + 表格切换 + 断言（耗时 60s 窗口）
await page.waitForSelector('.a2ui-result-view', { timeout: 60000 });
try {
  const sw = page.locator('.a2ui-result-view-switch:visible');
  if (await sw.count() > 0) { await sw.first().click(); await page.waitForTimeout(1500); }
} catch {}
console.log('switch clicked; chatInput visible =', await page.locator('#chatInput').filter({ visible: true }).count());
await ask('最近7天每天有多少会话？');
await page.waitForTimeout(5000);
await browser.close();
