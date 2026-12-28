// 复现 spec 串行组行为：Q1 完成（不刷新）后直接 Q2 提问
import { chromium } from '@playwright/test';
import { readFileSync } from 'node:fs';
const cfg = {};
for (const line of readFileSync(process.env.E2E_ENV_FILE, 'utf-8').split(/\r?\n/)) {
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
let input = page.locator('#chatInput:visible').first();
await input.fill('哪位用户的消息最多？');
await input.press('Enter');
await page.waitForSelector('.a2ui-result-view', { timeout: 180000 });
await page.waitForTimeout(4000);
console.log('Q1 done. chatInput visible count =', await page.locator('#chatInput').filter({ visible: true }).count());
console.log('all #chatInput count =', await page.locator('#chatInput').count());
// Q2
input = page.locator('#chatInput:visible').first();
await input.fill('最近7天每天有多少会话？');
await input.press('Enter');
await page.waitForTimeout(60000);
console.log('Q2 after 60s:', await page.evaluate(() => ({
  hasResult: !!document.querySelector('.a2ui-result-view'),
  inputs: document.querySelectorAll('#chatInput').length,
  visibleInputs: [...document.querySelectorAll('#chatInput')].filter(i => i.offsetParent).length,
})));
await page.screenshot({ path: 'C:/tmp/cardfix2_verify/q2-after-q1.png', fullPage: true });
await browser.close();
