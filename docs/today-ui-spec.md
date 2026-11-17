# Today 界面还原规范（personal agent / PA）

> 本文记录 PA 的界面证据与设计推断。2026-11-16 新增 Android 静态实现核查和模拟器截图。原版登录后的运行态截图仍待取得；截图采样、静态源码和设计推断应分别标注。

## 本轮核对结果

### 已核对的原版证据

| 项目 | 证据 | 结论 |
|---|---|---|
| 欢迎页 | [原版截图](<../shots/today-ref/01-launch.png>) | 渐变背景、圆角白色弹窗、深灰胶囊按钮。背景叠有弹窗遮罩，采样色不等于原始主题色 |
| 手机号页 | [原版截图](<../shots/today-ref/02-next.png>) | 淡蓝背景、大标题、白色胶囊输入框。截图包含系统键盘，背景底部样式未完整呈现 |
| 默认导航顺序 | [ul9.java:16–29](<../re/today-android/decompiled/sources/defpackage/ul9.java#L16-L29>) | Chat、Today、Tasks、Memories、Profile，共五项；调用方仍可能传入子集 |
| 导航文案 | [lx.java:708–738](<../re/today-android/decompiled/sources/defpackage/lx.java#L708-L738>) | 聊天、今天、任务、记忆、Spark；资料项允许替换为助理名称 |
| 导航前景 | [lx.java:14–22](<../re/today-android/decompiled/sources/defpackage/lx.java#L14-L22>)、[lx.java:266](<../re/today-android/decompiled/sources/defpackage/lx.java#L266>) | 选中取黑色 80% 透明度，未选中取 40%；实际显示色取决于背景合成 |
| 图标与文字 | [lx.java:644–694](<../re/today-android/decompiled/sources/defpackage/lx.java#L644-L694>) | 矢量图标尺寸 28，头像尺寸 24，标签字号 12、行高 16。反编译的图标条件分支存在可疑顺序，应结合运行截图复核映射 |
| Today 原生卡片 | [sh9.java:1018–1051](<../re/today-android/decompiled/sources/defpackage/sh9.java#L1018-L1051>) | 原生欢迎卡存在白底、32 圆角与内部 24 圆角样式；这不代表全部卡片采用相同圆角 |
| Today 内容来源 | [sh9.java:849–860](<../re/today-android/decompiled/sources/defpackage/sh9.java#L849-L860>)、[ki9.java:4213–4232](<../re/today-android/decompiled/sources/defpackage/ki9.java#L4213-L4232>) | Today 内容区支持嵌入网页与原生回退；整个主界面并非只有远端页面 |

### PA 当前采用的适配方案

- 底栏恢复五项顺序，使用 APK 中的四个线形矢量资源。Spark 使用 PA 字母头像，占位头像不冒充原版账号头像。
- 主界面暂借欢迎页蓝灰到米色的渐变。此项属于设计适配，原版主容器背景、材质和停靠点仍待核对。
- 系统栏透明，根节点统一绘制背景、消费安全区与键盘边距，消除白边和重复边距。
- 搜索与清除采用独立按钮。检索时收起键盘，保留查询与命中数；清除会取消旧结果显示。
- 任务页只读取当前后端的计划卡，并明确标注任务管理尚未接入。资料页保留连接应用入口，两页均为 PA 适配布局。
- 按钮文字使用白色。旧记录中的 `#CFCFCF` 来自单点抗锯齿像素，作为原始文字色的结论已撤回。

### 本轮验证

- Android `assembleDebug` 构建成功，新 APK 已覆盖安装到 Android 14 模拟器。
- `testDebugUnitTest` 返回 `NO-SOURCE`，当前 Android 模块没有单元测试用例；此项不计作测试通过数量。
- 模拟器检查五项导航、任务计划展示、资料页连接应用入口，均通过界面文字断言。
- 原生搜索按钮实测：`SQLite` 命中 2 条；无匹配关键词进入空态；清除恢复目标列表。
- [今日页截图](<../shots/v4-today.png>)、[搜索命中截图](<../shots/v4-search.png>)、[键盘展开截图](<../shots/v4-keyboard.png>)均已人工读图检查。测试记录是合成数据，不代表真实用户偏好。
- 截图时 `AndroidRuntime` 错误日志未见崩溃记录。聊天发送与流式行为未在本轮重新验收。

### 验收口径

构建成功、接口命中与截图可见只证明 PA 本轮改动有效。原版主界面尚缺同状态截图，因此不使用“逐像素复刻完成”“视觉完全一致”等结论。下方旧配色与布局推断仅作历史记录，以上述核对结果为准。

---

## 一、证据来源与可靠性

### ✅ 硬证据：1147 条真实中文界面文案

来源：`re/today-android/decompiled/resources/res/values-zh-rCN/strings.xml`（89KB，Android 官方包内嵌的中文语言资源）。

这是**唯一完整拿到的界面级证据**，提取脚本 `re/extract_strings.mjs`，产物在 `re/ui-evidence/`：

| 文件 | 条目 | 含义 |
|---|---|---|
| `mod-chat.txt` | 147 | 聊天 |
| `mod-connectors.txt` | 118 | 连接器 |
| `mod-memory.txt` | 95 | 记忆 |
| `mod-local.txt` | 67 | 本地能力 |
| `mod-settings.txt` | 64 | 设置 |
| `mod-today.txt` | 61 | 今日页 / 早晚报 |
| `mod-common.txt` | 54 | 通用词 |
| `mod-agent.txt` | 36 | 助理资料 |
| 其余 30 组 | ~400 | 健康、例程、任务、技能等 |

**为什么这份证据可信**：语言资源文件是产品交付物的一部分，直接决定用户看到的每个字，不是注释、不是死代码。

### ❌ 拿不到的：UI 布局与配色

三条路都试过，全部走不通：

| 尝试 | 结果 |
|---|---|
| Windows 端 `dist/pages/*/index.html` | 全部 0.4KB 外壳，Next.js App Router 的挂载点，无内容 |
| Windows 端主 bundle `dist/app/app/index.js` | 10.7MB，是 **Electron 主进程**（含原生菜单「关于 Today」「检查更新…」），不是渲染进程；探 Tailwind 类名 `rounded-xl`/`bg-white`/`text-sm` 命中数全为 **0** |
| Android 端 `ai/today/android/app/ui/` | 170 个文件 566KB，但全是 `*Route` 导航骨架（各 0.9KB）+ 序列化器；全树 1596 个 java 文件里 `Modifier.padding` 命中 **0** —— Compose 布局被编译成字节码，jadx 还原不出 |
| Android 端 `res/values/colors.xml` + `dimens.xml` | 只有 AndroidX 库默认值（`androidx_core_ripple_material_light` 等），Today 自身配色在 Kotlin 里 |

**修正结论**：上述检索未定位 Compose 的混淆实现，并不足以证明本地缺少布局与配色。新增核查已找到本地导航、色值、图标和卡片代码。Today 内容区存在网页与原生两条路径，详见文首证据表。

---

## 二、从文案反推的界面结构（实测）

文案命名有严格前缀，揭示了界面的模块划分与层级：

### 今日页（`today_*`，61 条）

```
今天 / 你好 / 嘿            → 顶部问候语，随机选一种（不是"早上好"这类时段问候）
你好，%1$s / 嘿，%1$s       → 带用户名变体
正在处理：%1$s              → 助理执行任务时的状态行
记忆 / Spark / 今天          → 区块标题
更新中… / 已更新            → 下拉刷新的两种反馈
```

**结构推断（有据）**：顶部是**问候语而非 appbar 标题**，下方是区块（记忆 / Spark / 今天），刷新用下拉+两态反馈。

### 早晚报（`today_brief_*`，同一文件）

```
编辑早晚报                  → 页面标题
早间简报 / 晚间简报 / 健康报告  → 三种简报类型
推送时间 / 开启推送 / 星期     → 设置项
内容偏好                    → 核心配置区
每天 %1$s / %1$d / %2$d     → 时间显示 + 字数上限
暂无可用简报。               → 空态
保存更改 / 放弃 / 继续编辑     → 编辑页动作
保存中… / 保存失败，你的更改仍会保留。
```

**关键洞察**：`卡片调整会自动合并到对应的早报或晚报指令中` —— 卡片是可以**逐张调教**的（"希望这张卡片怎么调整？例如：每天展示，只保留会议名称和时间。"）。这是 Today 的核心交互：卡片不是静态渲染，而是可反馈、反馈会训练下一次生成。

```
不感兴趣
已记住，明天起%1$s不再推送这类内容
提交成功，感谢你的反馈
卡片反馈
```

### 聊天（`chat_*`，147 条）

```
点击输入或按住说话…          → 输入框占位，说明支持语音
添加附件 / 添加图片 / 添加到对话
复制 / 已复制 / 复制表格 / 复制链接
删除 / 不喜欢 / 不喜欢的原因
停止                        → 流式输出时的中断
已回答 / 全部                 → 消息筛选
关闭对话 / 取消回复
```

### 记忆（`memory_*`，95 条）

**最重要的发现：标题不是「记忆」，是「我对你的了解」**

```
memory_about_user_title       我对你的了解
memory_about_named_user_title 我对 %1$s 的了解
memory_all_memories           全部
memory_add_files_about        添加与你有关的文件
memory_ask                    问%1$s
memory_chat                   和%1$s聊聊
memory_analyzing              正在分析 %1$s。
memory_create_folder          新建文件夹
memory_date_created / _updated  创建日期 / 更新日期
memory_ascending / _descending  升序 / 降序
```

记忆是**文件+文件夹**结构（`新建文件夹`、`删除文件？`、`删除文件夹？`），与我们已实现的 `@pa/memory`（path + revision + 冲突检测）设计吻合 —— 这是独立验证：产品设计文档里的「记忆文件可寻址」不是我们自己想的，Today 真是这么做的。

### 连接器（`connectors_*`，118 条）

**关键洞察：连接器绑定在具体设备上，不是账号级**

```
connectors_already_connected2            已连接
connectors_catalog_connected_device_offline  已连接 · 设备离线
connectors_catalog_connect_on_target_device  在目标设备上连接
connectors_catalog_platform_guide        请在 %1$s 上打开 Today，登录并连接此应用。
connectors_catalog_connection_expired    连接已失效
connectors_catalog_connection_pending    连接状态待确认
connectors_all_devices_offline           所有设备都已离线
connectors_available                     %1$s 可用于以下设备
```

这条对我们有直接指导意义：**手机和电脑各连各的**，连接状态要带「设备离线」这种维度。我们 v1 单机可以先只做「已连接 / 连接已失效」两态，但数据结构上 `connector` 应留 `deviceId` 位置。

### 助理资料（`agent_profile_*`）


```
亲密度                      → rapport 积分体系（我们的 v1 不做）
我们的旅程 / 如何积累 / 当前积分
性格 / 技能 / 头像 / 名称
从%2$s起陪伴%1$s            → "陪伴"叙事，不是"使用时长"
```

---

## 三、视觉规格（多数为推断）

> 以下**配色不是从二进制实测**（见第一节）。是按 Today 的产品定位（个人 AI 助理、日常陪伴、非工具感）与同类产品观感定的。要改配色只改 `styles.css` 的 `@theme`，别散落到组件里。

### 色板

| 用途 | 值 | 说明 |
|---|---|---|
| 页面底色 | `#FAFAF9` | 暖白，不用纯白（纯白在大屏刺眼） |
| 卡片底 | `#FFFFFF` | 与页面底色靠极轻阴影区分，不靠边框 |
| 主文字 | `#1C1917` | 暖黑，不是 `#000` |
| 次要文字 | `#78716C` | 暖灰 |
| 分隔线 | `#E7E5E4` | 几乎看不见的那种 |
| 主按钮 | `#1C1917` 底 + 白字 | Today 不用高饱和主色做按钮 |
| 选中态 | `#F5F5F4` 浅灰底 | 用底色区分，不用彩色 |

**为什么不用高饱和主色**：`common_*` 里没有"主题色"相关文案；而「陪伴」叙事（`从%s起陪伴你`）要求界面退到背景，内容才是主角。这是推断，但和文案气质一致。

### 尺寸

| 元素 | 规格 |
|---|---|
| 卡片圆角 | 24px（`rounded-3xl`） |
| 按钮/输入框 | 16px（`rounded-2xl`） |
| chip / 标签 | 全圆（`rounded-full`） |
| 卡片阴影 | `0 1px 3px rgba(0,0,0,0.04)` —— 极轻，只用来分离层次 |
| 卡片内边距 | 16–20px |
| 卡片间距 | 12px（`space-y-3`） |
| 页面左右 | 16px（`px-4`） |
| 卡片标题 | 15px / 600 |
| 正文 | 14px / line-height 1.6 |
| 辅助文字 | 13px / `#78716C` |

### 布局

- **移动优先**：`max-w-[600px] mx-auto`，窄屏铺满，桌面居中留白
- **顶部不是 appbar**：大字号问候语（`你好` / `嘿`）+ 日期，滚动后收成小标题
- **底部 Tab**：4 个（今日 / 聊天 / 记忆 / 连接器），无背景块，选中黑、未选中 `#A8A29E`，内联 SVG 图标
- **聊天**：用户消息近黑底白字 `rounded-3xl`；助手消息**不套气泡**，直接排版正文（长回答套气泡会压抑）

---

## 四、文案使用规则

1. **逐字照抄** `re/ui-evidence/` 里的原文，不自创近义说法
2 带 `%1$s` 的做插值，别丢
3. 空态 / 错误态优先用原文：`暂无可用简报。`、`加载失败，点击重试`、`失败：%1$s`、`刷新`、`重试`
4. 不做的功能（亲密度、健康、语音、 billing）不要先在界面留空壳 —— 灰按钮比没有按钮更让人困惑

---

## 五、本次不做的（诚实边界）

| 项 | 原因 |
|---|---|
| 亲密度 / rapport 积分 | 需要服务端累计逻辑，v1 无数据源 |
| 健康（HealthKit/Health Connect） | 桌面端无此数据 |
| 语音笔记 / 语音消息 | 需要录音与转写管线 |
| 订阅 / 定价 | 无 |
| 真·逐字流式 | agent 的 llm 调用是 `complete()` 一次性返回，`textDelta` 是整段推送 |
| 卡片逐张反馈训练 | 需要把反馈写回 brief 生成偏好，属于后端能力 |
