#!/usr/bin/env node
/**
 * offline 构建的产物清理：把 umi 产物里 iconfont 开关残留的「未选中分支」CDN 常量改写为对应的本地路径。
 *
 * 为什么需要：ICONFONT_MODE 的 offline/online 选择在源码里是一个运行期三元表达式（开关值本身是构建期
 * define 注入的常量）。esbuild/terser 对跨变量的字符串常量比较不做折叠，导致未被选中的分支 URL
 * 仍以字符串形式留在产物里——运行期不会请求，但过不了「offline 产物 grep 无 at.alicdn.com」的验收。
 * 本脚本把这些死字符串原位改写为本地路径（常量在运行期不会被读取，改写是安全的）。
 *
 * 用法：node scripts/strip-iconfont-cdn.mjs <webapp-dist-dir>（仅 ICONFONT_MODE != online 时调用）。
 */
import { readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';

const dist = resolve(process.argv[2] ?? 'packages/supersonic-fe/supersonic-webapp');
const replacements = [
  ['//at.alicdn.com/t/c/font_4120566_x5c4www9bqm.js', '/webapp/icons/iconfont/font_4120566_x5c4www9bqm.js'],
  ['//at.alicdn.com/t/c/font_4120566_7rwv3aw6wep.js', '/webapp/icons/iconfont/font_4120566_7rwv3aw6wep.js'],
  ['//at.alicdn.com/t/c/font_3201979_ngs9la147e.js', '/webapp/icons/iconfont/font_3201979_ngs9la147e.js'],
];

function walk(dir) {
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    const st = statSync(p);
    if (st.isDirectory()) {
      walk(p);
    } else if (name.endsWith('.js')) {
      let s = readFileSync(p, 'utf8');
      let changed = false;
      for (const [from, to] of replacements) {
        if (s.includes(from)) {
          s = s.split(from).join(to);
          changed = true;
        }
      }
      if (changed) {
        writeFileSync(p, s);
        console.log(`[strip-iconfont-cdn] rewritten ${p}`);
      }
    }
  }
}

walk(dist);
let remaining = 0;
function verify(dir) {
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    if (statSync(p).isDirectory()) verify(p);
    else if (name.endsWith('.js') && readFileSync(p, 'utf8').includes('at.alicdn.com')) {
      remaining += 1;
      console.error(`[strip-iconfont-cdn] FAIL: ${p} 仍含 at.alicdn.com`);
    }
  }
}
verify(dist);
if (remaining > 0) process.exit(1);
console.log('[strip-iconfont-cdn] offline 产物已无 at.alicdn.com 外链字符串');
