# 包开发模板与公共约定（所有 teammate 必读）

工作区：`C:\Users\Lenovo\Desktop\personal agent`（Windows，PowerShell）
工具链：Node 24.14.1 · pnpm 11.7.0 · TypeScript 7（`tsc -b`）· Vitest 5

## 1. 新包的标准骨架（照抄，不要自创）

`packages/<name>/package.json`：

```json
{
  "name": "@pa/<name>",
  "version": "0.0.0",
  "private": true,
  "type": "module",
  "exports": { ".": "./src/index.ts" },
  "scripts": {
    "test": "vitest run",
    "typecheck": "tsc -b --pretty"
  },
  "dependencies": {
    "@pa/contract": "workspace:*"
  }
}
```

> 需要 db 的包加 `"@pa/db": "workspace:*"`；需要别的 workspace 包同理。

`packages/<name>/tsconfig.json`：

```json
{
  "extends": "../../tsconfig.base.json",
  "compilerOptions": {
    "rootDir": "src",
    "outDir": "dist",
    "tsBuildInfoFile": "dist/.tsbuildinfo",
    "types": ["node"]
  },
  "include": ["src/**/*.ts"],
  "references": [{ "path": "../contract" }]
}
```

> `"types": ["node"]` 只在用到 node API（fs/path/process/timers）时必要，加上无害。
> `references` 列出本包依赖的 workspace 包，tsc 才会按序构建。

`packages/<name>/vitest.config.ts`：

```ts
import { defineConfig } from 'vitest/config'

export default defineConfig({
  test: { include: ['test/**/*.test.ts'], environment: 'node' },
})
```

`packages/<name>/src/index.ts` 作为唯一出口（`export * from './xxx.js'`）。

## 2. 硬性编码约定（不遵守会直接编译失败）

- **import 必须带 `.js` 后缀**（NodeNext ESM）：`import { x } from './y.js'`，不是 `./y.ts`。
- `"verbatimModuleSyntax": true`：只导入类型必须写 `import type { X } from './y.js'`。
- `"noUncheckedIndexedAccess": true`：`arr[0]` 类型是 `T | undefined`，要显式处理。
- `"noUnusedLocals" / "noUnusedParameters": true`：不允许留未使用的变量/参数。
- `"strict": true`：禁止 `any` 泄漏（要 `unknown` + 收窄）。
- 测试文件放 `test/`，`src/` 只放实现。

## 3. 可用的共享契约 `@pa/contract`

```ts
// 信封
envelopeSchema(schema) / ok(data) / fail(code, message, info?) / isOk(env) / type Envelope<T>
type ErrorInfo

// 错误码
PA_ERROR_CODES.{brief,memory,task,tool,schedule,connector,chat,server} / allErrorCodes()

// 聊天
CHAT_TARGET_TYPES / chatTargetTypeSchema / chatRoleSchema / TASK_STATES / taskStateSchema
messagePartSchema / chatMessageSchema / sendMessageRequestSchema / sendMessageResponseSchema
toolCallSchema / toolCallStatusSchema / canTransitionTask(from,to) / isTerminalTaskState(s)
TOOL_CALL_PAYLOAD_LIMIT_BYTES

// brief / 卡片流
scheduleCadenceSchema / briefScheduleSchema / briefCapabilitiesSchema / briefItemSchema
cardSchema / cardKindSchema / briefBatchSchema / BRIEF_PREFERENCE_MAX_LENGTH
updateBriefScheduleRequestSchema / updateBriefPreferenceRequestSchema / isValidTimeZone(tz)

// 记忆
memoryTargetSchema / memoryTargetKindSchema / isSafeMemoryPath(path)
memoryEditCapabilitiesSchema / memoryEditLimitsSchema / memoryEditSnapshotSchema
memoryEditRequestSchema / memoryEditResultSchema / memorySearchHitSchema / memoryEditStatusSchema

// 工具
riskLevelSchema / requiresConfirmation(level) / toolManifestEntrySchema
invocationRequestSchema / invocationResultSchema / invocationProgressSchema

// 任务
taskStepSchema / taskItemSchema / taskTraceSchema / taskTraceEventSchema
taskItemStatusSchema / createTaskRequestSchema
```

## 4. 可用的存储层 `@pa/db`

```ts
openDb({ path }) / openMemoryDb()             // Db 实例
type Db / DbStatement / Row / SqlValue
migrate(db, migrations)                        // 幂等迁移，返回 { applied, skipped }
migrate(db, [{ id: '001_init', up: (db) => {...} }])

// 中文检索 —— 重要：FTS5 用 2-gram 影子列，不要用 unicode61 裸列
bigrams('你好世界')  // => '你好 好世 世界'
ftsQuery('天气')     // => '"天气"'
createFts5Table(db, 'mem_fts', ['path'])       // 建 name(path UNINDEXED..., grams) 虚表
```

> FTS5 实测结论（`packages/db/test/text.test.ts` 已固化）：
> unicode61 把连续汉字当单 token（"世界" 查不到 "你好世界"）；trigram 不支持两字词；
> **只有手动 2-gram 影子列能稳定命中两字中文词**。任何中文检索都走 `bigrams` + `ftsQuery`。

## 5. 验收标准（每个包都必须自证）

```powershell
cd "C:\Users\Lenovo\Desktop\personal agent"
pnpm install                                   # 新包建好后必须跑一次，链接 workspace
pnpm --filter @pa/<name> test                  # 全绿
cd packages/<name>; npx tsc -b --pretty        # exit 0
```

两条都过才算完成。**不许**为了绿而放宽断言或跳过测试。

## 6. 边界纪律

- **不要修改** `packages/contract`、`packages/db`（Lead 独占）。需要新字段/新错误码 → 发消息给 lead 说明理由。
- **不要修改**别人的包（写作用域在任务描述里）。
- 模块之间只通过 `@pa/*` 的公开导出交互，不许跨包 import 内部文件路径。
- 新增依赖优先用已有的（zod / node 内置）；需要新 npm 包先问 lead。
- 测试里不联网、不读用户真实目录、不依赖系统时间（注入时钟/固定时间戳）。
