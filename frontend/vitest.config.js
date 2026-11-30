import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

// 前端测试：与构建共用同一套 Vite 编译链，能直接挂载 .vue；只跑 tests/ 下的 *.test.js。
export default defineConfig({
  plugins: [vue()],
  test: {
    environment: 'jsdom',
    include: ['tests/**/*.test.js'],
    globals: false,
    setupFiles: ['tests/setup.js'],
    // 组件测试里 el-* 子组件统一 stub，但仍渲染默认插槽，便于断言文本
    global: {
      config: { renderStubDefaultSlot: true },
    },
  },
})
