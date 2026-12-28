#!/usr/bin/env node
/**
 * 重新下载 iconfont 本地资源到 packages/supersonic-fe/public/icons/iconfont/（离线模式的资产来源）。
 *
 * 背景：内网环境访问不了 at.alicdn.com，iconfont 图标全部不显示；构建默认走 offline 模式
 * （ICONFONT_MODE 缺省 offline），引用这里的本地资源；ICONFONT_MODE=online 时仍走 CDN 原地址。
 *
 * 本项目用的是 iconfont「Symbol」JS 方案（window._iconfont_svg_string_* 内联 SVG），不是 css+woff 字体方案，
 * 因此只需要下载两个 .js；两个 JS 与代码里 ICONFONT_CDN_URL 是同一个 iconfont.cn 项目的两份图标集合：
 *   - font_4120566_x5c4www9bqm.js  supersonic-fe（菜单/布局图标，defaultSettings.iconfontUrl）
 *   - font_4120566_7rwv3aw6wep.js  chat-sdk（聊天组件图标）
 *   - font_3201979_ngs9la147e.js   supersonic-insights-flow-components（Insights 页 TagGraph/头像等图标，
 *                                  npm 依赖内部写死 CDN，offline 模式下本地冗余备份，见下）
 *
 * 其中 font_3201979 目前仅作为冗余备份：insights 依赖 dist 里 scriptUrl 写死 CDN 数组，umi 打包后
 * 该 URL 仍会出现在产物文本中（依赖内部常量，构建期无法替换），运行时仍请求 CDN；本地文件可让
 * 后续在宿主侧覆盖其 IconFont scriptUrl 时零成本切换。
 *
 * 用法（在 webapp/ 目录下，需可访问 at.alicdn.com 的网络）：
 *   node scripts/download-iconfont.mjs
 */
import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const webappRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const OUT_DIR = join(webappRoot, 'packages/supersonic-fe/public/icons/iconfont');

const FILES = [
  'https://at.alicdn.com/t/c/font_4120566_x5c4www9bqm.js',
  'https://at.alicdn.com/t/c/font_4120566_7rwv3aw6wep.js',
  'https://at.alicdn.com/t/c/font_3201979_ngs9la147e.js',
];

mkdirSync(OUT_DIR, { recursive: true });

for (const url of FILES) {
  const name = url.split('/').pop();
  const res = await fetch(url);
  if (!res.ok) {
    console.error(`下载失败 ${url}: HTTP ${res.status}`);
    process.exit(1);
  }
  const body = await res.text();
  if (!body.startsWith('window._iconfont_svg_string_')) {
    console.error(`下载内容不是 iconfont Symbol JS，拒绝写入: ${url}`);
    process.exit(1);
  }
  writeFileSync(join(OUT_DIR, name), body);
  console.log(`已下载 ${name}（${body.length} bytes）`);
}
console.log(`iconfont 本地资源已更新到 ${OUT_DIR}`);
