# 个人助理工作台第一版

## 当前入口

更新：已补默认主助理对话首页和原生安卓 0.2。见 [安卓说明](android-assistant-0.2.md)。下文描述第一版工作台，新增主对话不属于工作任务卡。

- 工作台：http://127.0.0.1:9900。
- CowAgent 原版：http://127.0.0.1:9899。
- 原版源码、旧 PA 和原有 API Key 保持原状。
- 本版是 CowAgent 的外置薄工作台，不是独立重建 Agent 引擎。

## 已实现

### 分类资料

资料位于 `trials/cowagent-workspace/personal/`。

包括 `learning`、`life`、`projects`、`todo/active`、`todo/archived`、`journal`、`inbox`、`attachments` 和 `tasks`。

用户资料以 Markdown 为主。界面支持读取、编辑和新建文档。保存使用内容哈希校验，发现版本冲突时保留编辑。目录初始化只放说明，不生成个人事实。

`tasks/<id>/task.md` 是状态镜像，界面只读。任务真实执行状态保存在 SQLite；手动编辑镜像不会修改执行状态。普通领域文档才是用户可编辑的内容主数据。

### 独立任务

- 用户看到统一的“个人助理”身份。
- 创建任务只保存草稿，点击运行后才调用模型。
- 每项任务使用独立 `task_id`、CowAgent `agent_id`、会话和工作目录。
- 后台执行器拥有独立记忆和知识目录，技能白名单为空。
- 新执行器覆盖默认继承的用户画像，仅带入任务上下文。
- 每个会话显式设置 `workspace-write`，不依赖实例默认权限。
- 并发上限为 2，超出的任务排队。
- 工具事件、回复和输出文件归属当前任务。
- 后续要求继续使用当前任务会话。
- 页面关闭后，仍在线的后端继续运行。

本版按选择的日常、编程、研究类型添加执行指引。三类均调用 CowAgent。尚未接入自动需求拆分、专业后端路由或统一自然语言主对话。

### 取消和恢复

停止请求保留已有产物，不回滚外部操作。取消回执不等同于执行终止。

后端重启后，执行中的任务进入“待核对”。程序保留队列，避免自动重发有副作用的任务。待核对任务继续占用并发容量。

可点击“核对执行结果”，读取上游保存的完成回执。若回执已过期，应先在 CowAgent 原版核对执行确已结束，再点击“确认已结束”。此操作保留审计记录并释放占位。

任务每次运行拥有独立代次编号。旧执行流不覆盖新一轮结果。

## 验证记录

日期：2026 年 11 月 17 日，上海时区。

- 后端回归测试：23 项通过。覆盖任务幂等、队列并发上限、路径校验、文件版本冲突、重启待核对、取消回执、准备期取消失败和旧代次结果。
- 真实模型并发：修正后重新运行两个合成任务。观察到同时运行，各自产物只包含本任务标记。见 `trials/cowork-live-verification.json`。
- 浏览器：真实 Chrome 通过任务回复、输出文件读取和 Markdown 读取检查。通过 412 × 915 视口的横向溢出及导航可见检查。见 `trials/cowork-browser-verification.json`。
- 编程合成任务：CowAgent 生成时间格式化函数和单元测试。验收脚本独立运行生成的 7 项测试，全部通过。见 `trials/cowork-coding-verification.json`。本次没有验证模型自行运行测试的闭环。
- 前端脚本：`node --check` 通过。
- 测试环境出现一条 Starlette TestClient 弃用提示，不影响上述结果。
- 浏览器验证为桌面 Chrome 和窄屏模拟，不是真机测试。

任务列表中的“并发验证”是合成测试，保留用于复现。

## 边界和后续

- 会话、记忆路径与默认知识索引分离，不代表系统级隔离。
- CowAgent 的 `workspace-write` 仍允许跨目录读取。Shell 约束不是操作系统沙箱。
- 工作台文件接口校验路径、链接和任务范围；后台模型的全部工具能力尚未建立硬隔离。
- 未实现每任务容器、独立操作系统用户、Git worktree、凭据范围或专业 Coding Runner。
- 编程 Beta 可以在任务输出目录生成及编辑代码。真实仓库导入、自动测试闭环和差异审阅仍待接入。
- 领域 Markdown 暂未自动注入执行器。当前只注入任务要求；后续应由主助理选择资料快照，再传给对应执行器。
- 日历、微信、应用使用统计、自动提醒和长期记忆合并尚未接入。
- 本机监听不支持从手机或公网直接访问。没有修改防火墙或开放公网端口。
- 同一实例仅运行一个工作台进程。多进程调度锁和大规模任务清理尚未实现。
- 哈希校验保护工作台编辑并发，不代替操作系统级文件锁；外部程序仍可能同时修改文件。

## 启动与测试

先启动原版 CowAgent，再启动工作台。

```powershell
& .\trials\start-cowagent.ps1
```

另开终端：

```powershell
& .\apps\cowork\start.ps1
```

回归测试：

```powershell
& .\trials\cowagent-venv\Scripts\python.exe -m pytest .\apps\cowork\test_server.py -q
```

真实模型验证会产生 API 调用和合成任务，仅在需要复验时运行：

```powershell
& .\trials\cowagent-venv\Scripts\python.exe .\trials\verify-cowork-live.py
```

## 文件说明

- `apps/cowork/server.py`：本机 API、队列、存储和 CowAgent 适配。
- `apps/cowork/static/`：零构建依赖的工作台页面。
- `apps/cowork/start.ps1`：复用现有 Python 环境的启动脚本。
- `cowork-data/state.sqlite3`：任务、事件和幂等记录。
- `cowork-data/workers/<task_id>/`：每项任务的 CowAgent 工作目录。
- `trials/cowagent-workspace/agents/team.json`：CowAgent 原生管理 API 登记的后台执行器目录；实际存储由原版管理。

原版控制台会列出这些执行器；新工作台只展示统一助理身份。此版本尚未自动回收完成任务的后台执行器。
