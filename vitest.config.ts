import { defineConfig } from 'vitest/config'

/**
 * Vitest 5 用 test.projects（旧 vitest.workspace.ts 在 v5 已不被采用）。
 * 每个子项目加载自己的 vitest.config.ts —— web 的 jsdom 环境由此生效；
 * 根配置自身不收集测试（定义了 projects 时根不是项目）。
 */
export default defineConfig({
  test: {
    projects: ['packages/*', 'apps/*'],
  },
})
