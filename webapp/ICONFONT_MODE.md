# iconfont 离线/在线开关（ICONFONT_MODE）

## 背景

内网环境访问不了 `at.alicdn.com`，iconfont 图标全部不显示。本方案把 iconfont 资源本地化打包进 webapp，
构建默认 **offline**（零外网依赖），需要时用构建期环境变量 `ICONFONT_MODE=online` 一键切回在线 CDN 模式。

本项目用的是 iconfont.cn 的「Symbol」JS 方案（`window._iconfont_svg_string_*` 内联 SVG，运行时由
`@ant-design/icons` 的 `createFromIconfontCN` 注入 `<script>`），**不是** css @font-face + woff/woff2/ttf
字体方案，因此本地化资产是三个 `.js` 文件，没有字体文件。

## 改前引用清单（全部 at.alicdn.com 外链）

| # | 位置 | 引用 | 消费方 |
|---|------|------|--------|
| 1 | `packages/supersonic-fe/config/defaultSettings.ts` | `//at.alicdn.com/t/c/font_4120566_x5c4www9bqm.js` | supersonic-fe 布局/菜单图标（ProLayout `iconfontUrl` + `src/components/IconFont`） |
| 2 | `packages/chat-sdk/src/components/IconFont/index.tsx` | `//at.alicdn.com/t/c/font_4120566_7rwv3aw6wep.js` | chat-sdk 全部聊天组件图标（经 umi alias 打进 supersonic-fe bundle） |
| 3 | npm 依赖 `supersonic-insights-flow-components@1.4.9` 的 `dist/icon-font/index.js` | `//at.alicdn.com/t/c/font_3201979_ngs9la147e.js` | Insights 页 TagGraph/头像等三方组件图标（已用 pnpm patch 改为随 ICONFONT_MODE 切换，见下） |

index.html 模板、`public/scripts/loading.js`、css（@import/@font-face）均无 at.alicdn.com 引用。

## 开关用法（构建期环境变量 `ICONFONT_MODE`）

```bash
cd webapp

# offline（默认，不设变量即为 offline）：iconfont 打包进产物，无外网依赖
node scripts/build-webapp.mjs prod

# online：恢复原 CDN 引用（产物在可访问 at.alicdn.com 的环境使用）
set ICONFONT_MODE=online && node scripts/build-webapp.mjs prod   # Windows cmd
ICONFONT_MODE=online node scripts/build-webapp.mjs prod          # Linux/macOS
```

- 取值：`ICONFONT_MODE=online` → 三处全部引用 CDN；**其余一切取值（含不设置）→ offline** → 三处全部引用本地资源。两种模式产物口径与本文档一致。
- 实现（四层）：
  1. `config/defaultSettings.ts` 与 `chat-sdk/src/components/IconFont/index.tsx` 按 umi `define`
     注入的 `process.env.ICONFONT_MODE`（构建期常量）在两个常量 URL 间二选一；
  2. 第三方包 `supersonic-insights-flow-components` 的硬编码 CDN 通过 pnpm patch v3
     （`patches/supersonic-insights-flow-components@1.4.9.patch`，`package.json` 的
     `pnpm.patchedDependencies`）改为同一个构建期常量三元：offline→本地路径，online→原 CDN；
     define 直接内联进比较表达式，esbuild 同表达式字面量折叠后产物只含选中分支的 URL；
  3. offline 时 `scripts/build-webapp.mjs` 在 umi 构建后调用 `scripts/strip-iconfont-cdn.mjs`
     兼底：把产物里可能残留的「未选中分支」CDN 死字符串（如 defaultSettings 里经变量展开
     未被折叠的三元）原位改写为本地路径并自检；online 跳过该步，CDN 引用按原样保留；
  4. offline 的 strip 后自检：产物 grep `at.alicdn.com` 必须 0 命中，否则构建失败。
- 本地路径为 `/webapp/icons/iconfont/<file>`，与 `publicPath`（`/webapp/`，见 `defaultSettings.ts`）一致。

## 本地化资产

位置 `packages/supersonic-fe/public/icons/iconfont/`（umi 构建自动拷贝到产物 `icons/iconfont/`）：

| 文件 | 来源 | 消费方 |
|------|------|--------|
| `font_4120566_x5c4www9bqm.js` | `//at.alicdn.com/t/c/font_4120566_x5c4www9bqm.js` | supersonic-fe 菜单/布局图标 |
| `font_4120566_7rwv3aw6wep.js` | `//at.alicdn.com/t/c/font_4120566_7rwv3aw6wep.js` | chat-sdk 聊天组件图标 |
| `font_3201979_ngs9la147e.js` | `//at.alicdn.com/t/c/font_3201979_ngs9la147e.js` | insights 三方组件图标（pnpm patch v3：offline→此文件，online→CDN） |

重新下载/更新（需能访问 at.alicdn.com 的网络）：

```bash
cd webapp && node scripts/download-iconfont.mjs
```

脚本校验内容必须是 iconfont Symbol JS 才落盘。

## 构建自检（两种模式各跑一遍）

offline（默认）：

```bash
grep -RIl "at.alicdn.com" packages/supersonic-fe/supersonic-webapp   # 期望无输出（exit 1）
ls packages/supersonic-fe/supersonic-webapp/icons/iconfont/          # 期望三个 .js
grep -rlo "webapp/icons/iconfont/font_4120566_x5c4www9bqm.js" packages/supersonic-fe/supersonic-webapp --include="*.js"
# font_4120566_7rwv3aw6wep.js / font_3201979_ngs9la147e.js 同理应有命中
```

online：

```bash
ICONFONT_MODE=online node scripts/build-webapp.mjs prod --skip-install --skip-tar
grep -rlo "at.alicdn.com/t/c/font_4120566_x5c4www9bqm.js" packages/supersonic-fe/supersonic-webapp --include="*.js"
# 三个 CDN 地址均应恢复命中（strip 步骤跳过）
```

产物目录 `packages/supersonic-fe/supersonic-webapp/`（`RUN_TYPE=local`；非 local 为 `dist/`）。
构建链自带 `verify-bundle.mjs`（chat-sdk 源码新鲜度 7 项校验）。

## 9080 镜像构建与 USB 增量包约束

- `docker/Dockerfile.standalone`（9080 standalone 全链路镜像）已在 fe-deps 层拷贝
  `webapp/patches/` 并带 `--config.strict-store-pkg-content-check=false`，容器内
  `pnpm install` 可直接应用 pnpm patch，不会因缺补丁或 path-to-regexp 内容校验失败。
- USB 增量包（`apply-incremental.sh` 语义）**基线唯一**：只能从原版 528 文件基线 zip
  （`supersonic-backup-20261221/supersonic-standalone-1.0.0-SNAPSHOT.zip`）起叠，或改用
  全量包；**从任意中间态再叠加增量不收敛、不受支持**。manifest 的
  `new_entry_count`/`new_fingerprint_sha256` 以 make-incremental-from-dir.py 的
  「基线+增量合成模拟」为准，不做内存表手推。详见内网部署目录
  `supersonic_deploy/README.md` 的「增量包（USB 差分包）口径与约束」章节。

## 注意事项

- strip 步骤只改写 iconfont 三个已知 URL 字符串；若未来出现新的 iconfont 项目，先在
  `scripts/download-iconfont.mjs` 与 `scripts/strip-iconfont-cdn.mjs` 的清单里登记。
- chat-sdk 独立产物（`pnpm build:sdk` 的 `dist/index.es.js`）是面向下游打包器的 ESM，
  依赖下游注入同样的 define（`ICONFONT_MODE`/`PUBLIC_PATH`）；未注入时退回 CDN 原地址。
- path-to-regexp@1.8.0 的 npmmirror tarball 实际内容是 1.9.0（官方 deprecation 引流），
  pnpm 9.15 严格校验会报 `ERR_PNPM_UNEXPECTED_PKG_CONTENT_IN_STORE`，本仓库安装命令需带
  `--config.strict-store-pkg-content-check=false`（见 README_CN.md 构建链路说明）。
