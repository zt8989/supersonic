// Q2 单独复现：打开聊天页 → 提问 → 每 10s 检查页面状态与流事件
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
const streams = [];
page.on('response', async (resp) => {
  if (resp.url().includes('/chat/query/stream') && resp.request().method() === 'POST') {
    try { streams.push(await resp.text()); } catch {}
  }
});
await page.getByText('新对话', { exact: true }).first().click();
await page.waitForTimeout(1000);
const input = page.locator('#chatInput:visible').first();
await input.fill('最近7天每天有多少会话？');
await input.press('Enter');
console.log('sent, waiting...');
for (let i = 0; i < 12; i++) {
  await page.waitForTimeout(10000);
  const st = await page.evaluate(() => ({
    inputVisible: !!document.querySelector('#chatInput')?.offsetParent,
    hasResult: !!document.querySelector('.a2ui-result-view'),
    hasErr: !!document.querySelector('.a2ui-result-view-error'),
    nodeTitles: [...document.querySelectorAll('.a2ui-workflow-node')].filter(n => n.offsetParent).map(n => n.textContent.slice(0, 20)),
  }));
  console.log(`t+${(i+1)*10}s`, JSON.stringify(st));
  if (st.hasResult || st.hasErr) break;
}
console.log('stream chunks:', streams.length, 'sizes:', streams.map(s => s.length));
console.log('last chunk tail:', streams.length ? streams[streams.length-1].slice(-300) : 'none');
await page.screenshot({ path: 'C:/tmp/cardfix2_verify/q2-stuck.png', fullPage: true });
await browser.close();
