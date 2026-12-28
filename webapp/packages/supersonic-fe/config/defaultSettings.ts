import { ProLayoutProps } from '@ant-design/pro-components';
export type DefaultSetting = ProLayoutProps & {
  pwa?: boolean;
  logo?: string;
};
export const publicPath = '/webapp/';
export const basePath = '/webapp/';

/**
 * iconfont 离线/在线开关（构建期决定，内网 at.alicdn.com 不可达时用 offline）：
 * - ICONFONT_MODE=online：引用 iconfont.cn 原 CDN 地址（protocol-relative）；
 * - 其余情况（含不设置）：默认 offline，引用随构建打包的本地资源 public/icons/iconfont/，产物无外网依赖。
 * 本地资源由 scripts/download-iconfont.mjs 从同一 CDN 项目下载，两个地址指向同一份图标集合。
 * 注意：offline 分支必须常量直写（不能用 publicPath 变量拼接）——打包器对跨变量常量不折叠，
 * 变量拼接会让 CDN 与本地两个 URL 字符串都留在产物文本里，破坏 offline 产物「grep 无 at.alicdn.com」的验收。
 */
const ICONFONT_MODE = process.env.ICONFONT_MODE === 'online' ? 'online' : 'offline';
const ICONFONT_CDN_URL = '//at.alicdn.com/t/c/font_4120566_x5c4www9bqm.js';
const ICONFONT_OFFLINE_URL = '/webapp/icons/iconfont/font_4120566_x5c4www9bqm.js';
const iconfontUrl = ICONFONT_MODE === 'online' ? ICONFONT_CDN_URL : ICONFONT_OFFLINE_URL;

const Settings: DefaultSetting = {
  navTheme: 'light',
  colorPrimary: '#296DF3',
  layout: 'top',
  contentWidth: 'Fluid',
  fixedHeader: false,
  fixSiderbar: true,
  colorWeak: false,
  title: '',
  pwa: false,
  iconfontUrl,
  // splitMenus: true,
  // menu: {
  //   autoClose: false,
  //   ignoreFlatMenu: true,
  // },
};
export default Settings;
