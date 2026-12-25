export default {
  dev: {
    // ⚠️ PROTOTYPE 分支（prototype/chat-item-workflow）：原型页全 mock，不依赖后端；
    // 把 /api 指到空闲死端口，避免 dev server 代理打到本机 9080 栈。
    '/api/': {
      target: 'http://127.0.0.1:9799',
      changeOrigin: true,
    },
  },
};
