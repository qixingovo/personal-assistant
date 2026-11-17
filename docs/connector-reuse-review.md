# CowAgent 通道与应用连接复用审查

## 结论

**安卓个人助理可以复用 CowAgent 的后端消息通道和 MCP 工具执行能力。** 建议采用适配层，而不是把 Python 通道直接嵌入 APK。手机继续管理本地资料和系统权限，CowAgent 作为可选服务端运行时。

**可以借鉴 Today 的“设置 → 连接应用”交互。** 本轮只有用户对截图的描述。这个描述证明的是产品入口，不是 Today 的 API、授权协议或同步实现。项目源码中的“对齐 Today”注释也只代表开发意图。

必须区分两类连接：

- **消息 channel**：接收聊天消息、绑定会话、发送回复。例如 Telegram、飞书和微信消息入口。
- **数据／工具连接器**：获得特定数据范围或动作权限。例如日历查询、文件读取和邮件搜索。实现可采用 Android 原生 API、服务商 HTTP API 或 MCP。

接通飞书机器人，不等于接通飞书日历。接通微信消息，不等于读取手机聊天数据库。配置 MCP，也不等于所有应用已完成授权。

## 审查方法与范围

本轮先检查 skill catalog，加载 `document-style-guide`。随后用 `glob`、`grep` 和 `read` 检查项目现有服务及 CowAgent 源码。豆包只参与逻辑复核，结论以实际读取的源码为准。

检查日期为 2026-11-17。证据限于当前工作区快照，属于静态实证。没有读取真实配置、令牌文件或登录态，也没有启动服务、安装包、登录通道、探测 MCP 或采集数据。

公开 GitHub 页面和 raw 文档抓取均未成功。本轮遇到 Fetch API 的 HTTP 404，以及 HTTPS 连接重置。下列公开 URL 用于定位对应官方文件，线上最新内容仍待复核。

## 八条实证

### 1. 当前安卓入口是本地应用，连接能力尚未落地

[MainActivity.kt:33–42](../apps/android/app/src/main/kotlin/ai/pa/android/MainActivity.kt#L33-L42) 实际调用 `local.LocalApp()`。[SettingsHome.kt:31–44](../apps/android/app/src/main/kotlin/ai/pa/android/local/SettingsHome.kt#L31-L44) 说明：资料保存在手机；电脑执行端可选；应用连接、微信通道和技能管理尚未接入。

旧版 [ConnectorsScreen.kt:22–26](../apps/android/app/src/main/kotlin/ai/pa/android/ui/ConnectorsScreen.kt#L22-L26) 只是空态占位。它与当前入口应分开判断，页面存在不代表已经接通服务。

### 2. 项目有服务骨架，但没有现成的应用连接管理链路

旧 TypeScript 服务提供配对、聊天、简报和记忆路由，参见 [server.ts:76–269](../packages/server/src/server.ts#L76-L269)。连接器抽象具备状态机和令牌字段，但宿主负责真正授权，默认刷新实现返回 `false`，参见 [base.ts:28–55](../packages/connectors/src/base.ts#L28-L55) 和 [base.ts:199–232](../packages/connectors/src/base.ts#L199-L232)。

`calendar`、`notes` 和 `mail` 的实际实现是固定数据 mock，参见 [mock.ts:63–86](../packages/connectors/src/mock.ts#L63-L86) 和 [mock.ts:135–143](../packages/connectors/src/mock.ts#L135-L143)。这不是日历、笔记或邮件已经接通的证据。

现有 Python 工作台通过 HTTP 调用 CowAgent，参见 [server.py:118–133](../apps/cowork/server.py#L118-L133)。手机网关只接受 GET／POST，并限制为聊天、任务和资料路径，参见 [mobile_gateway.py:38–69](../apps/cowork/mobile_gateway.py#L38-L69)。它没有透传 CowAgent 的 channel／MCP 管理接口。

### 3. CowAgent 有真实的多消息通道实现

[通道工厂:54–105](../trials/CowAgent-original/channel/channel_factory.py#L54-L105) 实际导入以下实现：

| 类别 | 已发现的实现 |
| --- | --- |
| 本地与网页 | `terminal`、`web` |
| 常见 IM | Telegram、Slack、Discord、飞书／Lark、钉钉、QQ |
| 微信生态 | `weixin`、企微智能机器人、企微自建应用、微信客服、公众号被动／主动回复模式 |

[README:156–175](../trials/CowAgent-original/README.md#L156-L175) 给出对应消息能力表。[通道管理定义:29–137](../trials/CowAgent-original/channel/web/api/channels.py#L29-L137) 列出应用凭据和 Bot Token 表单。

这是代码存在和设计支持的实证，未做逐通道实机验收。微信 `weixin` 应按该适配器自己的登录和消息范围理解，勿外推为任意微信历史、通讯录或手机应用数据访问。

公开来源：[通道工厂](https://github.com/zhayujie/CowAgent/blob/master/channel/channel_factory.py)、[官方 Channels 文档](https://docs.cowagent.ai/channels/index)。

### 4. Token 和 OAuth 必须按层解释

Telegram 使用 Bot Token，参见 [telegram_channel.py:86–92](../trials/CowAgent-original/channel/telegram/telegram_channel.py#L86-L92)。Slack 要求 Bot Token 和 App Token，参见 [slack_channel.py:71–104](../trials/CowAgent-original/channel/slack/slack_channel.py#L71-L104)。飞书、钉钉和 QQ 表单要求应用 ID／Secret，参见 [channels.py:39–73](../trials/CowAgent-original/channel/web/api/channels.py#L39-L73)。

这些是消息平台凭据。手机到工作台的 Bearer Token、模型 API Key、第三方应用访问令牌和 MCP OAuth 令牌应分别管理。它们的身份、权限和撤销方式不同。

公开来源：[Telegram 实现](https://github.com/zhayujie/CowAgent/blob/master/channel/telegram/telegram_channel.py)、[Slack 实现](https://github.com/zhayujie/CowAgent/blob/master/channel/slack/slack_channel.py)。

### 5. MCP 支持三种传输，普通 HTTP 抓取不是完整连接器

MCP 配置校验支持 `stdio`、`sse` 和 `streamable-http`，参见 [service.py:20–40](../trials/CowAgent-original/agent/tools/mcp/service.py#L20-L40)。`stdio` 实际启动子进程，参见 [mcp_client.py:354–375](../trials/CowAgent-original/agent/tools/mcp/mcp_client.py#L354-L375)。远程传输要求 HTTP／HTTPS URL，参见 [service.py:135–167](../trials/CowAgent-original/agent/tools/mcp/service.py#L135-L167)。

Streamable HTTP 接受静态 `Authorization` 请求头，参见 [mcp_client.py:810–827](../trials/CowAgent-original/agent/tools/mcp/mcp_client.py#L810-L827)。SSE 源码也读取 `headers`，参见 [mcp_client.py:552–565](../trials/CowAgent-original/agent/tools/mcp/mcp_client.py#L552-L565)。随仓文档表格写“headers 仅 Streamable HTTP”，与源码有差异，本轮按源码保留说明。

内置 `web_fetch` 公开参数只有 URL，负责网页和文档读取，参见 [web_fetch.py:270–302](../trials/CowAgent-original/agent/tools/web_fetch/web_fetch.py#L270-L302)。它不是通用的应用 OAuth、增量同步和写回框架。普通 REST API 仍需专用工具、适配器或 MCP server 包装。

公开来源：[MCP 客户端](https://github.com/zhayujie/CowAgent/blob/master/agent/tools/mcp/mcp_client.py)、[MCP 官方文档源码](https://github.com/zhayujie/CowAgent/blob/master/docs/zh/tools/mcp.mdx)。

### 6. MCP 有 OAuth 实现，但不是任意应用的一键 OAuth 平台

OAuth helper 只挂在 Streamable HTTP；显式设置 `Authorization` 时跳过 OAuth，参见 [mcp_client.py:850–886](../trials/CowAgent-original/agent/tools/mcp/mcp_client.py#L850-L886)。实现包含元数据发现、动态客户端注册、PKCE S256、授权码交换和刷新，参见 [mcp_oauth.py:1–15](../trials/CowAgent-original/agent/tools/mcp/mcp_oauth.py#L1-L15) 和 [mcp_oauth.py:334–453](../trials/CowAgent-original/agent/tools/mcp/mcp_oauth.py#L334-L453)。

没有已存 `client_id` 时，自动注册依赖服务端提供 `registration_endpoint`，参见 [mcp_oauth.py:363–387](../trials/CowAgent-original/agent/tools/mcp/mcp_oauth.py#L363-L387)。因此 Gmail、Microsoft Graph 或任意应用是否可用，仍需逐个核对服务端协议、客户端注册和 scope。

回调依赖 CowAgent Web 服务，并用一次性 state 找回待授权请求，参见 [auth.py:48–99](../trials/CowAgent-original/channel/web/api/auth.py#L48-L99)。云端部署还需浏览器可达的回调地址，参见 [随仓 MCP 文档:139–143](../trials/CowAgent-original/docs/zh/tools/mcp.mdx#L139-L143)。

公开来源：[OAuth 实现](https://github.com/zhayujie/CowAgent/blob/master/agent/tools/mcp/mcp_oauth.py)、[官方 MCP 文档](https://docs.cowagent.ai/tools/mcp)。

### 7. Python 后端需在使用时在线，但运行位置不必是日常 PC

[手动部署文档:77–100](../trials/CowAgent-original/docs/zh/guide/manual-install.mdx#L77-L100) 使用 `python3 app.py` 或 `cow start`。文档同时给出服务器后台运行方式。[README:90–115](../trials/CowAgent-original/README.md#L90-L115) 提供 Docker、服务器和云实例方案。需要连续收消息、定时任务和令牌刷新时，运行时应持续在线。

当前项目网关却是 LAN 专用：检查私有 IP，固定转发到回环工作台，参见 [mobile_gateway.py:38–69](../apps/cowork/mobile_gateway.py#L38-L69)。云端方案需要独立设计 HTTPS、身份认证、持久卷、权限隔离和回调。只修改手机服务器地址，仍不足以迁移现有链路。

本地 `stdio` 工具、浏览器和文件访问发生在后端所在机器。部署到云端后，默认操作的是云端资源；手机资源应通过显式本地桥接提供。

公开来源：[部署文档源码](https://github.com/zhayujie/CowAgent/blob/master/docs/zh/guide/manual-install.mdx)、[README](https://github.com/zhayujie/CowAgent/blob/master/README.md)。

### 8. 配置管理、断开会话、撤销授权和删除资料是不同动作

CowAgent 存在 `/api/channels`、`/api/mcp/servers`、`/api/mcp/servers/test` 和 OAuth callback，参见 [web_channel.py:147–152](../trials/CowAgent-original/channel/web/web_channel.py#L147-L152) 和 [web_channel.py:196](../trials/CowAgent-original/channel/web/web_channel.py#L196)。MCP 管理接口使用 GET／PUT，参见 [skills.py:237–299](../trials/CowAgent-original/channel/web/api/skills.py#L237-L299)。

保存 MCP 配置只写完整服务列表，参见 [service.py:233–274](../trials/CowAgent-original/agent/tools/mcp/service.py#L233-L274)。所谓“连接测试”会真正初始化服务和列工具，参见 [service.py:316–364](../trials/CowAgent-original/agent/tools/mcp/service.py#L316-L364)。测试可能启动子进程、联网或进入授权流程，不宜作为设置页的隐式检查。

`shutdown()` 终止子进程、关闭 SSE，并尝试删除远程 MCP session，参见 [mcp_client.py:315–348](../trials/CowAgent-original/agent/tools/mcp/mcp_client.py#L315-L348)。这不等于撤销 OAuth grant。

令牌存储采用 JSON，参见 [mcp_oauth.py:62–96](../trials/CowAgent-original/agent/tools/mcp/mcp_oauth.py#L62-L96)。本轮检索只找到 `clear_server_record` 的定义，未见配置删除联动调用或服务商 revoke 实现。删除配置后仍须单独处理令牌与资料。

公开来源：[MCP 管理实现](https://github.com/zhayujie/CowAgent/blob/master/agent/tools/mcp/service.py)、[Web 管理接口](https://github.com/zhayujie/CowAgent/blob/master/channel/web/api/skills.py)。

## 建议的分层复用

| 层级 | 建议职责 | 复用边界 |
| --- | --- | --- |
| Android 本地能力层 | 日历、SAF 文件选择、分享入口、权限提示和本地缓存 | 使用 Android 原生 API；保持用户可见、按次或按范围授权 |
| 应用连接管理层 | 连接目录、账户、状态、scope、同步时间和清理操作 | 自建稳定领域模型；借鉴 Today 交互，不复制未知协议 |
| 网关适配层 | 手机鉴权、连接实例归属、回执和最小管理 API | 扩展专用契约；不要把整个 CowAgent 管理面直接暴露给手机 |
| CowAgent 运行时 | 消息 channel、Agent 调度、MCP 工具调用 | 优先调用现成后端能力；固定所用源码版本并加契约测试 |
| 第三方服务 | 官方 REST API、OAuth 或标准 MCP endpoint | 逐项确认数据范围、动作、配额、撤销和保留政策 |

Android 日历应由本地 `CalendarContract` 或日历 Intent 实现。SAF（Storage Access Framework，存储访问框架）应由系统选择器授予 URI 访问范围。分享入口应使用 `ACTION_SEND`／`ACTION_SEND_MULTIPLE`。这些权限属于手机应用，云端 Python 进程不持有它们。

系统文档参考：[日历 Provider](https://developer.android.com/identity/providers/calendar-provider)、[SAF](https://developer.android.com/guide/topics/providers/document-provider)、[接收分享数据](https://developer.android.com/training/sharing/receive)。这些 URL 是后续实现参考，本轮未在线核对页面内容。

## “设置 → 连接应用”的交互建议

列表分为“本机能力”“云端数据与工具”“消息入口”。每项标注连接类型、账户、权限范围和运行位置。

详情页采用以下状态：`未连接 → 授权中 → 已连接 → 需重新授权／失败`。另设“已暂停”，保留账户但停止新任务。状态以成功回执为准，保存地址或 Token 只显示“配置已保存”。

建议提供以下动作：

1. **连接**：展示 scope、数据发送位置和所需服务端。
2. **测试连接**：显式确认后执行，并说明是否会联网、启动进程或打开授权页。
3. **同步一次**：显示读取范围、数量、时间和部分失败，不与聊天登录混为一谈。
4. **暂停／断开**：停止新同步、工具调用和定时任务，处理在途请求。
5. **撤销授权**：优先调用服务商 revoke；不支持时展示其账户管理入口。
6. **删除导入资料**：单独选择原始缓存、检索索引、记忆、任务产物和聊天副本。

普通用户界面可隐藏 MCP 术语。底层仍应记录 `kind`、`transport`、`authMode`、`scopes`、`accountId`、`runtimeLocation` 和 `dataOrigin`。

## 首批连接顺序与验收路线

以下是后续实施路线，本轮只形成方案。

| 顺序 | 目标 | 最小交付与验收 |
| --- | --- | --- |
| 1 | Android 分享与 SAF | 用户主动选一份文本／文件；展示来源；导入前预览；撤销后停止读取 URI；删除测试资料 |
| 2 | Android 日历 | 先只读用户选择的日历和时间窗；区分本地账户与云账户；写入先走系统确认页 |
| 3 | 一个固定、只读的 HTTP／远程 MCP 服务 | 最小 Token 权限；列出有限工具；验证超时、错误、断开和资料清理；先避免可执行任意命令的 stdio 配置 |
| 4 | 一个标准 OAuth MCP 服务 | 验证 metadata、注册、PKCE、可达 callback、刷新、失效和 revoke；不满足协议时采用专用适配器 |
| 5 | 用户实际使用的一种消息 channel | 按账户条件选飞书、Telegram 或其他通道；验证来信、回复、账号绑定、停止和去重；微信单独验收 |
| 6 | 云日历／笔记，最后是邮件 | 先搜索和只读，再考虑写回；每项单独申请最小 scope；避免首批全量导入邮件 |

实施时先补连接管理契约，再做单连接端到端。建议 API 资源为 `connections`，动作包含 `authorize`、`test`、`sync`、`disconnect`、`revoke` 和 `purge`。这些名称是新方案，项目当前没有对应实现。

首个真实连接必须通过四项验收：成功读取、失效恢复、停止后零新读取、清理回执。随后再接第二个来源。IM channel 可以独立推进，但不要把“能聊天”列为数据连接器验收通过。

## 断开、revoke 与资料删除边界

| 动作 | 应完成的工作 | 仍需说明的边界 |
| --- | --- | --- |
| 暂停 | 停新任务、停轮询、停定时同步 | 保留凭据和历史资料；在途请求给出状态 |
| 断开 | 关闭会话、取消待授权请求、清本地可用凭据 | 服务商授权可能仍有效；不自动删除资料 |
| revoke | 撤销服务商 grant／refresh token，轮换静态 API Key | MCP session DELETE 只结束会话；服务商支持情况需逐项确认 |
| 删除导入资料 | 按来源删除原文、缓存、索引和衍生记忆 | 用户手工笔记与混合来源摘要需预览，防止误删 |
| 清理副本 | 处理聊天、任务产物、日志、归档和备份 | 明确即时删除范围及备份保留期，提供结果回执 |

连接标识应写入每条导入资料和衍生记录。授权记录按用户、账户、连接实例和资源 URL 隔离。CowAgent 当前令牌记录以 server name 为键，复用到多用户系统时需要增加隔离层。

手机凭据继续使用 Keystore；服务端采用独立凭据存储。设置页与日志只展示掩码。用户导出资料时，默认排除 access token、refresh token、Bot Token 和应用 Secret。

**建议决策：保留手机本地优先路线，复用 CowAgent 的后端消息与 MCP 能力；自行实现连接管理、Android 系统桥接和数据生命周期。** 云端后端可以替代日常 PC，但手机本地数据授权和云端运行环境仍各自独立。
