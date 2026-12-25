/**
 * A2UI 官方包的 jest 桩：@a2ui 包是 ESM 且 jest 27 不支持 package exports 子路径，
 * ChatItem 相关单测通过 moduleNameMapper 把 @a2ui/* 子路径映射到本文件。
 */
export const MessageProcessor = class {};
export const Catalog = class {};
export const basicCatalog = {
  id: 'basic',
  components: new Map(),
  functions: new Map(),
  derive: () => ({}),
};
export const CommonSchemas = new Proxy(
  {},
  { get: () => ({ optional: () => undefined }) }
);
export const A2uiSurface = () => null;
export const MarkdownComponentContext = {
  Provider: ({ children }) => children,
};
export const createComponentImplementation = () => ({});
