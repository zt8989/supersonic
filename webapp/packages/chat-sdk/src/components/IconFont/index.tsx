import { createFromIconfontCN } from '@ant-design/icons';

/**
 * iconfont 离线/在线开关（构建期由宿主应用注入，见 supersonic-fe config/config.ts 的 define）：
 * - ICONFONT_MODE=online：引用 iconfont.cn 原 CDN 地址（protocol-relative）；
 * - 缺省 offline：引用宿主 publicPath 下的本地资源 public/icons/iconfont/，产物无外网依赖。
 * 宿主未注入 PUBLIC_PATH 时（如 chat-sdk 独立产物被外部打包、无该 define），退回原 CDN 地址保持旧行为。
 * 注意：两个分支地址都必须是「常量直写」，不要用模板字符串/变量拼 offline 分支——
 * esbuild/terser 对跨变量常量不折叠，运行期选择会让两个分支的 URL 都留在产物文本里。
 */
const ICONFONT_CDN_URL = '//at.alicdn.com/t/c/font_4120566_7rwv3aw6wep.js';
const ICONFONT_OFFLINE_URL = '/webapp/icons/iconfont/font_4120566_7rwv3aw6wep.js';
const scriptUrl =
  process.env.ICONFONT_MODE !== 'online' && process.env.PUBLIC_PATH !== undefined
    ? ICONFONT_OFFLINE_URL
    : ICONFONT_CDN_URL;

const IconFont = createFromIconfontCN({
  scriptUrl,
});

export default IconFont;
