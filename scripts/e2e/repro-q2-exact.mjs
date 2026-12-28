// 复刻 askQuestion + 60s 等待，看 Q2 卡片最终状态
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
  await page.locator('#chatInput').filter({ visible: true }).first().fill(q);
  await page.locator('#chatInput').filter({ visible: true }).first().press('Enter');
  const agUi = await agUiResponse;
  const text = agUi && agUi.ok() ? await agUi.text().catch(() => '') : '';
  console.log(`[${q.slice(0, 6)}] stream len=${text.length} finished=${text.includes('RUN_FINISHED')}`);
}
await ask('哪位用户的消息最多？');
await page.waitForTimeout(40000);
console.log('Q1 wait done');
await ask('最近7天每天有多少会话？');
await page.waitForTimeout(60000);
const st = await page.evaluate(() => ({
  hasResult: !!document.querySelector('.a2ui-result-view'),
  nodeTitles: [...document.querySelectorAll('.a2ui-workflow-node')].filter(n => n.offsetParent).map(n => n.textContent.slice(0, 30)),
  errText: (document.querySelector('.a2ui-result-view-error') || {}).textContent,
  errLen: (document.querySelector('.a2ui-result-view-error') || { textContent: '' }).textContent.length,
}));
console.log('Q2 final:', JSON.stringify(st).slice(0, 500));
await browser.close();
