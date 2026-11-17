# Today 反编译设计参考 + PA（Personal Agent）模块化设计方案

> 基于 Today CN 双端（Android 1.25.1 / Windows 1.26.0）真实反编译证据，提炼其模块架构，
> 映射为可独立开发、独立测试的个人 Agent 模块设计。仅供设计参考，不复制其代码。

---

## 一、反编译证据摘要

### 1.0 一个必须先说清的边界：UI 布局与配色拿不到

做界面还原时逐条试过，结论是**Today 的界面布局和配色不在客户端二进制里**：

| 尝试路径 | 结果 |
|---|---|
| Windows `dist/pages/*/index.html`（18 个页面） | 全是 0.4KB 的 Next.js App Router 挂载壳，无内容 |
| Windows 主 bundle `dist/app/app/index.js`（10.7MB） | 是 **Electron 主进程**（含「关于 Today」「检查更新…」等原生菜单文案）；探 `rounded-xl` / `bg-white` / `text-sm` 等 Tailwind 类名，命中数**全为 0** |
| Android `ai/today/android/app/ui/`（170 文件 566KB） | 全是 `*Route` 导航骨架（各 0.9KB）+ kotlinx 序列化器；全树 1596 个 java 文件里 `Modifier.padding` 命中 **0** —— Compose 被编译成字节码，jadx 还原不出布局 |
| Android `res/values/colors.xml` + `dimens.xml` | 只有 AndroidX 库默认值，Today 自身配色在 Kotlin 常量里 |

**唯一完整拿到的是文案**：`res/values-zh-rCN/strings.xml`（89KB）里 **1147 条真实中文界面文案**。提取脚本 `re/extract_strings.mjs`，产物 `re/ui-evidence/`（按模块分文件）：chat 147、connectors 118、memory 95、local 67、settings 64、today 61、common 54、agent 36。

因此界面还原的正确姿势是：**结构、层级、文案照实测走；配色和像素级样式按产品观感定，并明确标为推断**。详见 `docs/today-ui-spec.md`。

### 1.1 Windows 端（Electron 1.26.0）

**产品形态**：Electron 壳 + Next.js(Turbopack) 前端。主进程 53 个捆绑工具
（`tool-manifest-identity.json`），UI 全部在 `web-runtimes/prod.asar`。

**页面模块**（app-path-routes-manifest 完整提取）：

| 模块 | 路由 | 说明 |
|---|---|---|
| Today 卡片流 | `/today` `/today-v3` | 主界面：batchId + client_card/widget/navigation_card，dataRevision 版本控制 |
| 聊天 | `/chat` | canonical-chat 协议（zod 全套 schema） |
| 日历 | `/calendar` | 日历视图 + 事件 |
| 任务 | `/tasks` `/tasks/new` `/tasks/[id]` | 任务管理 |
| 例行程序 | `/routines` `/routines/[id]` `/tasks/routines/[id]` | 循环任务 |
| 记忆 | `/memories` `/memories/[...id]` | 记忆（含 audio-notes / phone-calls 子类型） |
| 日记 | `/diaries` `/diary/[date]` | 按日期日记 |
| 健康 | `/health` `/health/notes` `/health/reports` `/health/signals` | 健康数据 |
| 关系报告 | `/rapport` | 关系洞察 |
| 个人资料 | `/profile` `/profile/about` | 用户画像 + agent 名字/头像 |
| 浏览器 | `/browser` | 内置浏览器 |
| 信息流 | `/feed` `/feeds` | 卡片流分页 |
| 设置面板 | `/settings-panel` | 设置 |
| 连接器 | `/legacy/connections` | 连接器管理 |

**API 端点**（routes-manifest 完整提取）：

```
/api/today-pages/v2/batches/[batchId]          # 卡片批次
/api/today-pages/v2/batches/[batchId]/read    # 标记已读
/api/today-pages/v2/briefs/[briefId]/enabled  # 开关
/api/today-pages/v2/briefs/[briefId]/preference  # 内容偏好
/api/today-pages/v2/briefs/[briefId]/schedule   # 调度
/api/today-pages/v2/widgets/[widgetId]/adjust  # 调整
/api/today-pages/v2/widgets/[widgetId]/not-interested
/api/today-pages/v2/widgets/[widgetId]/reports
/api/live-widgets/v1/widgets/[widgetId]  (+/regenerate)
/api/widgets/v1/[hash]/bundle.tckb       # widget bundle
/api/auth/*  /api/chat-file/*  /api/chat-image/*
/api/recordings/[captureId]/segments
/api/public/dingtalk/cli-access-request/[operation]
/api/feature-flags
```

**Electron 主进程模块**（dist/app 提取）：
- `modules/tool-permissions-api.js`：工具权限 IPC（get/set/set-rejection-code/set-mode/reset）
- `modules/tools-debug-api.js`：工具调用调试记录（record/subscribe）
- `modules/memory-diagnostics`：内存采样
- `modules/meeting-reminder-api`：会议提醒
- `modules/recording-capsule-api`：录音胶囊
- `consts/ipc.js`：IPC 通道常量（`desktop-tool-permissions:*` 等命名空间）
- `preload/desktop.cjs`：preload 桥

**连接器清单**（i18n 词汇挖掘，含桌面 Mock）：ghost/shell/system/device/battery/calendar/contacts/
reminders/notes/mail/location/clipboard/screen(win/linux/macos)/outlook/messages/music/accessibility
+ customMcp（自定义 MCP 连接器，含 oauth 流程）

### 1.2 Android 端（1.25.1，10279 类反编译）

**包结构 = 模块边界**（ai.today.*）：

```
ai.today.cloud.brief         # brief 卡 DTO 全套
ai.today.cloud.protocol      # 多设备 WS 协议（对等互调）
ai.today.cloud.repository    # 任务/自动化 DTO
ai.today.cloud.deviceconnectors  # 设备连接器
ai.today.cloud.livewidget    # 动态 widget
ai.today.cloud.modelservices # 模型服务
ai.today.cloud.pricing       # 定价
ai.today.memory              # 记忆编辑
ai.today.tools               # 工具调用（含 accessibility/calendar 子模块）
ai.today.auth                # 认证
ai.today.networking          # 网络
ai.today.android.app.chat    # 聊天（data.v2: 卡片/自动化/推荐）
ai.today.android.app.services# 推送 + 前台服务
ai.today.android.app.ui.*    # UI（connectors/health/memory/onboarding/plan/recording/settings/tabs）
```

**核心 DTO 证据**（每个都是设计模式的直接证据）：

```kotlin
// ① 统一响应信封 —— 所有 API 共用一个包装
MemoryEditEnvelope(success: Boolean, code: String, message: String, data: T?, info: ErrorInfo?)

// ② Brief 配置模型 —— 可开关 + 可调度 + 可内容偏好
BriefItemDto(id, templateId, name, enabled, schedule, scheduleDisplayText, capabilities, headerImage, contentPreferenceEditEntry)
BriefScheduleDto(cadence: "daily"|"weekly", weekday: Int?, time: String, timezone: String)
BriefCapabilitiesDto(toggle: Boolean, schedule: ScheduleCapability, contentPreference: Boolean)

// ③ 记忆编辑 —— 可寻址记忆文件，不是 blob
MemoryEditTarget(kind: "aboutUser" | "memoryFile", path: String?)   // path 形如 /memory/xxx
MemoryEditEnvelope / MemoryEditSnapshot / MemoryEditRequest
MemoryEditLimits(maxMarkdownBytes: Int)
MemoryEditCapabilities(canEdit: Boolean)
MemoryEditStatus / MemoryEditResult / MemoryEditErrorInfo

// ④ 工具调用 —— 清单 + 风险级 + 带超时
ToolManifestEntry(id, name?, description, inputSchema?, outputSchema?, riskLevel, ...)
InvocationRequest(type, id, timestamp, invocationId, capabilityId, args: JsonObject, timeoutMs, seq)
RiskLevel(enum) / InvocationError

// ⑤ 多设备对等协议 —— 双端互通的核心
DeviceHelloPayload / DeviceRegistrationRequestBody / PeerWithTools / PeerToolInfo
InvocationRequestMessage(type, id, timestamp, invocationId, capabilityId, args, timeoutMs, seq)
InvocationProgressPayload / InvocationResultPayload / EventPushMessage
PendingInvocationsMessage / ResumeOkMessage / SessionExpiringMessage

// ⑥ 任务模型 —— 步骤化任务 + 自动化
TaskListItem / TaskStep / TaskTrace / TaskAutomationInfo / TaskItemStatus / ScheduleType
```

**推送链路**（Android 特有）：`AppPushInvocationWorker`（WorkManager）
= 推送到达 → 反序列化 StoredAppPushInvocationPayload → 发起 agent 工具调用 → 通知聚合
（`AppPushAggregationStore` 聚合多条推送成一条通知）。JPUSH/MIPUSH/HMS/vivo/oppo 多通道。

**工具权限模型**（Android tools.accessibility）：`PlannerEnvelope(PlannerThought / PlannerAction / PlannerOutput)`
—— agent 规划器把大动作拆成 planner action 序列，高风险动作需要权限确认。

---

## 二、从 Today 提炼的 7 条设计模式（供 PA 采用）

1. **统一响应信封** `{success, code, message, data, info}` —— 所有 API 一致，错误码可枚举、可 i18n。
2. **能力自声明**（BriefCapabilitiesDto 模式）—— 每个 brief/widget 声明自己支持 toggle/schedule/contentPreference，
   前端据此渲染配置 UI，后端据此校验。
3. **调度 = 数据**（BriefScheduleDto: cadence/weekday/time/timezone）—— 调度是纯配置，时区显式，可序列化可测试。
4. **记忆文件化 + 可编辑**（MemoryEditTarget: aboutUser|memoryFile + path，快照/版本/限制/能力四件套）——
   记忆是寻址文件系统，不是黑盒。编辑走「取快照 → 改 → 提交（revision 冲突检测）」。
5. **工具三件套**：清单（ToolManifestEntry 含 inputSchema/outputSchema/riskLevel）+ 调用请求
   （带 invocationId/args/timeoutMs/seq）+ 结果（progress/result/error 三态）。高风险动作走权限确认。
6. **对等设备协议**（DeviceHello/Registration/PeerWithTools/InvocationRequestMessage）——
   手机/电脑是同一 agent 的两个端点，可互相转发调用（capabilityId 寻址）。
7. **卡片流版本控制**（batchId + dataRevision + schemaVersion）—— 前端增量更新、离线兜底、滚动分页。

---

## 三、PA 模块化设计（映射到我们的技术栈）

技术栈（已锁定）：pnpm monorepo + TS strict + vitest + Fastify 5 + node:sqlite + React 19 + Vite +
Tailwind v4 + TanStack Query + zod（@pa/contract 共享 schema）+ OpenAI 兼容 LLM + Mock provider。

### 3.1 包结构（12 包，与 Today 模块边界一一对应）

> 已按 YG 的调整落定：`brief` 独立、`scheduler` 独立、`db` 独立、`agent` 拆出 `planner`。

```
personal agent/
├── package.json / pnpm-workspace.yaml / tsconfig.base.json / vitest.workspace.ts
├── packages/
│   ├── contract/       # 共享 schema + 信封 + 错误码（zod 全套，只有 Lead 改）
│   │   ├── src/envelope.ts     # {success,code,message,data,info} 统一信封
│   │   ├── src/error-codes.ts  # version_conflict / preference_too_long / time_conflict / schedule_invalid…
│   │   ├── src/chat.ts         # canonical chat 协议（targetType 枚举）
│   │   ├── src/brief.ts        # BriefItem/BriefSchedule/BriefCapabilities/卡片流 batch
│   │   ├── src/memory.ts       # MemoryTarget(aboutUser|memoryFile)/Edit 四件套
│   │   ├── src/tool.ts         # ToolManifestEntry(riskLevel)/InvocationRequest/Result
│   │   ├── src/task.ts         # TaskItem/TaskStep/TaskTrace
│   │   └── src/index.ts
│   ├── db/             # 存储层：node:sqlite 封装（连接/迁移/事务/查询构造/FTS5）
│   ├── llm/            # OpenAI 兼容客户端 + Mock provider
│   ├── memory/         # 记忆领域：文件化 target + revision 编辑 + 中文检索
│   ├── tools/          # 工具注册表 + 调用器 + 权限门（riskLevel）
│   ├── scheduler/      # 纯调度引擎：cadence/weekday/time/timezone → 触发时刻
│   ├── brief/          # 今日卡片流领域：batch 组装/卡片版本/brief 配置/widget 声明
│   ├── connectors/     # 连接器框架：calendar/mail/notes/… + OAuth + Mock
│   ├── planner/        # 任务规划：目标 → 步骤拆解 → 可执行 plan
│   ├── agent/          # 对话与执行编排（消费 llm/tools/memory/planner）
│   ├── server/         # Fastify HTTP/SSE 网关（统一信封出口 + 鉴权）
│   └── web/            # React PWA（Today 卡片流 UI）
└── apps/
    └── cli/            # 命令行（验证/调试/本地触发）
```

**依赖方向（严格单向，禁止反向 import）**：

```
contract  ← 所有包
db        ← memory, brief, tools, server
llm       ← agent, planner, connectors(内嵌摘要)
scheduler ← brief, server
tools     ← agent, server
memory    ← agent, server
brief     ← server, web(契约消费)
planner   ← agent
agent     ← server
server    ← cli
```

### 3.2 模块边界与独立测试契约

| 包 | 依赖（只向下依赖） | 独立可测性 |
|---|---|---|
| contract | 无（zod only） | 纯 schema 单测 + 信封/错误码枚举完整性 |
| db | 无（node:sqlite） | 内存库建表→迁移→事务→查询→FTS5 检索单测，零外部依赖 |
| llm | contract | Mock provider 注入：流式对话/工具调用协议不联网跑通 |
| memory | contract, db | 记忆 target 增删改查、revision 冲突、超限拒绝、中文 2-gram 检索 |
| tools | contract | 注册表自检、每工具独立 invoke、riskLevel 门禁（高风险需确认） |
| scheduler | contract | 纯函数：注入时钟，cadence/weekday/time/timezone → 下次触发断言（含 DST/跨日） |
| brief | contract, db, scheduler | batch 组装、dataRevision 递增、widget 声明、brief 配置校验（4 类错误码） |
| connectors | contract, llm | Mock 连接器离线跑通 OAuth 授权→刷新→触发；真实连接器可选跳过 |
| planner | contract, llm | Mock LLM 断言：目标→步骤序列、步骤 schema 合法、非法步骤拒绝 |
| agent | contract, llm, tools, memory, planner | 对话循环 + 工具调用回合 + 任务步骤推进（Mock LLM 快照式断言） |
| server | 以上全部 | `fastify.inject` 全链路（不监听端口）+ SSE 流 + 信封一致性 |
| web | contract | vitest 组件 + MSW mock API（Today 同款测试基建） |
| cli | server | 命令 → 本地调用 → 输出断言 |

**关键约定**（防止耦合）：
- **契约变更只能由 Lead 改**，各模块只能消费 contract 的 schema，不许绕过
- **Mock provider 只进测试**（vitest 内 mock），生产默认 OpenAI 兼容
- 模块间不直接 import 对方实现，只通过 contract 类型 + 各自导出接口
- 每个包独立 `pnpm --filter <pkg> test` 可绿，互不阻塞

### 3.3 双端架构（复用 Today 模式 ⑥）

```
手机浏览器 (PWA)         电脑浏览器 (PWA/桌面)
     │                        │
     └────── HTTP/SSE ────────┘
              │
        Fastify 网关 (0.0.0.0)
              │
   ┌──────────┼──────────────┐
 agent       brief        connectors(calendar/mail/…)
   │           │                │
 planner    scheduler         llm
   │           │
 tools ───── db ───── memory
               │
          llm(Mock/OpenAI 兼容)
```

- v1：双端同一后端，token/配对码认证；**PWA + http LAN 无 SW 离线缓存**（诚实记录）
- v2（对齐 Today 多设备协议）：设备注册 + 对等调用转发（`device` 包留位，不进 v1）

### 3.4 数据模型（sqlite，Today 字段名对齐）

```sql
-- db 包负责建表/迁移；各领域包只通过 db 的查询 API 访问，不写裸 SQL
briefs(id, template_id, name, enabled, cadence, weekday, time, timezone, capabilities_json, content_preference_json)
brief_batches(id, natural_day, kind, cards_json, data_revision, created_at)  -- 卡片流批次
memory_targets(kind, path, revision, max_markdown_bytes, content_md, updated_at)   -- FTS5 2-gram 影子列
tasks(id, title, state, score, steps_json, automation_json, created_at)
task_steps(task_id, seq, title, status, output_ref, started_at, ended_at)
connectors(id, kind, status, oauth_json, enabled)
tool_invocations(invocation_id, capability_id, args_json, status, progress_json, result_json, error_code)
schedules(id, target_type, target_id, cadence, weekday, time, timezone, enabled)
```

### 3.5 里程碑（m0–m6，每阶段验收可独立跑）

- **M0 脚手架 + contract**：monorepo、tsconfig、vitest workspace；contract 包 envelope/错误码/chat/brief/memory/tool/task 全套 schema + 全绿单测
- **M1 db + memory**：node:sqlite 封装（迁移/事务/查询/FTS5）；记忆 target CRUD + revision 冲突 + 超限拒绝 + 中文 2-gram 检索
- **M2 llm + scheduler**：Mock provider 流式对话与工具调用协议；调度引擎纯函数（注入时钟、时区、跨日）
- **M3 tools + brief + connectors + planner**：工具注册表 + riskLevel 门禁；卡片流 batch 组装 + dataRevision；Mock 连接器 OAuth；planner 目标→步骤
- **M4 agent + server + cli**：对话循环 + 工具回合 + 任务推进；Fastify 网关 + SSE + 统一信封 + 鉴权；cli 验证
- **M5 web**：今日卡片流 UI（今日/聊天/记忆/任务/连接器设置），MSW 离线可测
- **M6 双端联调**：手机 PWA + 电脑浏览器同一后端，端到端（调度→brief→面板展示）

---

## 四、团队开发计划（Team 并行）

**6 个 teammate**（包从 9 拆到 12 后重排，写作用域互不重叠），Lead 独占 contract：

| Teammate | 负责包 | 写作用域 |
|---|---|---|
| runtime-dev | llm + agent + planner | packages/llm, packages/agent, packages/planner |
| memory-dev | db + memory | packages/db, packages/memory |
| tools-dev | tools + connectors | packages/tools, packages/connectors |
| brief-dev | scheduler + brief | packages/scheduler, packages/brief |
| server-dev | server + cli | packages/server, apps/cli |
| web-dev | web | packages/web |

**执行顺序**：M0 由 Lead 先铺（脚手架 + contract，其余人依赖它），之后按上表并行；
每个包 `pnpm --filter <pkg> test` 绿即验收；最终 Lead 审 diff + 跑全仓测试。

### 4.1 M0 完成记录（2026-11-16）

- 脚手架：package.json / pnpm-workspace.yaml / tsconfig.base.json / tsconfig.json（根 references）/ .gitignore
- **packages/contract（Lead 独占）**：envelope/error-codes/chat/brief/memory/tool/task 7 个 schema 文件，44 测试全绿，typecheck exit 0，dist 可被 node 加载
- **packages/db（Lead 独占）**：sqlite 封装（Db 接口 + transaction + migrate）+ 中文 2-gram 分词（bigrams/ftsQuery/createFts5Table），15 测试全绿（含 FTS5 决定性用例），typecheck exit 0
- 公共约定：docs/package-template.md（包骨架 / 编码约定 / 验收标准 / contract 与 db API 清单）
- 团队任务板：task-1..task-6 已建，6 teammate 并行开发，**全部完成交付**
- **全仓基线（Lead 复核）**：`pnpm test` **305/305 全绿**（32 文件，12 包 + cli）、`pnpm typecheck` exit 0（13 项目 composite）
  - 交付明细：llm 31 + planner 15 + agent 11（runtime）；memory 24；tools 27 + connectors 27；scheduler 25 + brief 29；server 18 + cli 6；web 33

### 4.1.1 Vitest 5 全仓测试修复（实测结论）

- **vitest 5.1 不再采用旧 `vitest.workspace.ts`**；用根 `vitest.config.ts` 的 `test.projects: ['packages/*', 'apps/*']`，每个子项目加载自己的 vitest.config.ts（web 的 jsdom 环境由此生效）。
- 症状：全仓 `pnpm test` 时 web 组件测试报 `document is not defined`（落进 node 环境），但 `pnpm --filter @pa/web test` 全绿。根因：workspace 模式下子包 vitest.config.ts 未被加载。
- 修复：删除 vitest.workspace.ts，根 vitest.config.ts 只定义 `test.projects`；web 包自己的 vitest.config.ts（jsdom + @vitejs/plugin-react）自动生效。
- 根 tsconfig.json：`files: []` + references 全部 13 个项目，`pnpm typecheck`（tsc -b）一次过。

### 4.2 关键技术结论（实测固化）

- **FTS5 中文检索**：unicode61 把连续汉字当单 token（"世界"查不到"你好世界"）；trigram 不支持两字词；**只有手动 2-gram 影子列稳定命中**。所有中文检索一律走 `bigrams` + `ftsQuery`（packages/db/test/text.test.ts 有回归用例防回退）。
- **import 后缀**：TS7 的 `rewriteRelativeImportExtensions` 实测不生效，统一用 `.js` 后缀 + NodeNext ESM；`node:sqlite` 类型来自 @types/node 26.6.6（需在 tsconfig `"types": ["node"]`）。
- **node:sqlite**：v24.14.1 内置 sqlite 3.51.2，FTS5/JSON1 可用，WAL 对 :memory: 无效但 pragma 失败被吞。
- **迁移 id 必须带包前缀**（M4 联调实测踩到）：多个领域包共用同一个 `_migrations` 表，若都写裸 `'001_init'`，先跑的包写入记录后，后跑的包**同 id 迁移被跳过 → 自己表根本没建**。症状是单包测试全绿、装配起来 `no such table`。约定：memory 用 `memory_001_init`、brief 用 `brief_001_init`，`migrate()` 另加同组重复 id 直接抛错。

### 4.3 M4 联调完成记录（2026-11-16）

为什么单包全绿仍不算能用：12 个包各自测试时都用自己的内存库和桩，**没有一处验证过"拼起来"**。M4 补的就是这一层。

**组合根 `apps/cli/src/wire.ts`**（装配只在这一处发生，领域包互不 import 对方实现）：

```
openDb → MemoryRepository ─┐
       → BriefService      ├→ DomainHandlers → createServer({db, handlers})
       → ToolRegistry+Invoker ─┘        ↑
         ↑ memory.search 由装配层桥接真实记忆
llm(env: OpenAI 兼容 / 无则 mock) → Planner → Agent
```

- `wire()` 纯对象图：不监听端口、不联网，因此可直接单测（7 个集成测试）。
- `selectLlm(env)`：`PA_LLM_BASE_URL` + `PA_LLM_API_KEY` + `PA_LLM_MODEL` 三件套齐备才走 OpenAI 兼容，**缺任一项回落 mock**（不做半配置连网）。
- `resolveDataDir()`：`PA_HOME` 覆盖，默认 `%LOCALAPPDATA%\pa`，数据落 `<dir>/pa.db`。
- 领域信封 `Envelope<T>` 的 data 是 `T | null | undefined`，只判 `success` 收不到窄 → 统一 `unwrap()` 辅助函数，失败抛错交 server 兜底 500。

**新增 `@pa/brief`：`BriefService.listBatches()`**（按 created_at 降序）。today-pages 批量游标需要"已存批次列表"，原包只给了 `buildBatchForDay`/`getBatch`，属领域缺口，由 Lead 补一个只读方法（不改既有行为）。

**cli 升级**：

- `pa serve [--port N]` — 真实装配 + 监听（默认 127.0.0.1:8787），打印 data 目录、llm 来源、工具数、配对码
- `pa status` — 装配状态体检（内存库，打印 memory target 数 / 工具数 / llm 来源）
- `pa chat "消息"` — 不再是占位，真的跑完 agent 一轮（task id + reply + trace 链）

**验收**：`pnpm test` **320/320 全绿（35 文件）**、`pnpm typecheck` exit 0。新增测试：

- 7 个组合根集成测试（wire）：装配对象图、memory.search 工具桥接真实记忆、pair→verify→memory 增查、briefs+batches、chat/send 跑完 agent 循环
- 4 个 agent 流式事件测试（stream）：taskState 序列、textDelta、toolCall 成对、事件出口抛错不影响主流程
- 4 个 SSE 端到端测试：真实帧格式、taskState/textDelta/done、401/400 分支、并发请求事件不串台

**真实监听冒烟（已实测）**：`node apps/cli/dist/cli.js serve --port 8792` 起服务后，

```
pair  ok: code=729963
verify ok: token len=32
batches ok: count=1 firstDay=2026-11-16
memory ok: count=0
chat  ok: taskId=task_3 role=assistant
```

即配对、鉴权、今日批次、记忆、对话五条链路都是真的跑起来的（此前只在 inject 模式验过）。

**包导出改为双条件**（否则 dist 跑不起来）：原先 12 个包 `exports` 全指向 `./src/index.ts`，编译出的 dist 里 import 仍解析到 `src/*.js`（不存在）→ `ERR_MODULE_NOT_FOUND`。改为：

```json
"exports": { ".": {
  "types": "./src/index.ts",
  "development": "./src/index.ts",
  "default": "./dist/index.js"
} }
```

vitest 走 `development` 条件读源码（免构建，320 测试仍全绿），node 跑 dist 走 `default`。**注意**：PowerShell 的 `Set-Content -Encoding UTF8` 会写 BOM，vitest 解析 package.json 直接 `Unexpected token '﻿'` 崩掉——批量改 json 必须用 `[System.IO.File]::WriteAllText(..., UTF8Encoding($false))`。

**仍未做**：web 仍只连 MSW mock，未接真实后端（M5）；双端配对端到端未验（M6）。

---

## 五、反编译产物清单（工作区 re/）

```
re/today-android/today-cn.apk           # 原始 APK（sha256 已记）
re/today-android/decompiled/            # jadx 反编译（10279 类）
re/today-windows/app.asar               # 桌面壳 asar
re/today-windows/extracted/             # asar 提取（Electron 主进程）
re/today-windows/prod-extracted/        # prod.asar 提取（Next.js 前端）
re/jadx-bin/                            # jadx 工具
```

> 证据完整度说明：Windows 端页面/API/主进程模块是**完整提取**（不是猜）；
> Android 端 DTO 结构是**确定性反编译**（kotlinx.serialization 字段名完整保留）。
> 未验证项：云 API 内部实现（两端都只是客户端，核心 agent 逻辑在服务端，未拿到）。
