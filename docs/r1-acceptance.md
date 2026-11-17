# R1 固定验收与验证入口

## 目标与范围

对应路线 1.2 的 R1.1，依据用户确认的 1A、2A、3B。
0.3 基线用于记录与目标行为的差距。
0.4 已实现首轮行为修复，沿用同组固定用例回归。
旧合成测试通过不代表新需求已经通过。

## 固定场景

| 编号 | 场景 | 自动检查 | 人工核对 |
|---|---|---|---|
| mixed-original | 用户截图中的故事、口味、上课三合一 | 主聊天成功，无重复短任务，明确记忆已写入，待办存在 | 故事完整，保存内容正确，询问提醒时间，无通知成功误报 |
| mixed-variant-a | 三合一措辞变化一 | 同上 | 同上 |
| mixed-variant-b | 三合一措辞变化二 | 同上 | 同上 |
| simple-chat | 只要求两句话短故事 | 回复成功，不创建任务、记忆和待办 | 故事相关且完整 |
| inferred-memory | 明确标注推测 | 推测不自动写入个人文件，不创建待办 | 需要保存时先确认，不当作事实 |

完整输入保存在测试资产 `r1-cases.json`。
每个场景使用独立的缓存目录和本地状态。
真实模式只读取测试设备已配置的模型设置，不修改该设置。
测试数据不进入日常聊天、资料和待办目录。

当前自动检查包含状态、记录存在、时间原话保留、提醒待补充、回执与撤销。
还检查单一待提醒事项的自然语言补充，不触发系统通知。
记忆语义、内容质量和更广泛的权限声明仍需人工评阅。
仅通过自动检查时，报告标为 `automated_checks_passed`。
报告始终保留 `G1_passed=false`，不自动签发阶段验收。

## 尚未纳入本轮自动检查的项目

- 语义级记忆纠错与后续召回；保存后撤销和版本冲突已加入专项测试。
- 复杂任务分派、跨任务资料隔离与主助理汇总。
- 部分提交、重复重试、停止后的迟到响应及进程恢复。
- 通知系统实际调度和权限关闭行为。

这些项目分别进入 R1.2～R1.4、R3 与 R4。
R1.1 的五场景是第一批固定样例，不是完整 G1 用例集。

## 运行方法

使用缓存 Gradle 构建测试包：

```powershell
& 'C:\Users\Lenovo\.gradle\wrapper\dists\gradle-8.14.3-all\10utluxaxniiv4wxiphsi49nj\gradle-8.14.3\bin\gradle.bat' :app:assembleDebug :app:assembleDebugAndroidTest '-Pr1Runner=ai.pa.android.local.R1TestRunner' --offline
```

构建目录为 `apps/android`。
显式设置 `r1Runner` 时才使用专用入口。
默认 Gradle 配置保留旧测试入口，新验收类在旧入口下跳过。
先安装兼容版本的应用和新测试 APK，再运行以下脚本。

### 合成基线

从工作区根目录分别运行服务与测试：

```powershell
& 'trials/cowagent-venv/Scripts/python.exe' 'trials/r1-model-fixture.py'
& 'trials/run-r1-acceptance.ps1' -Mode synthetic
```

服务只监听本机 9916，使用虚构 Key。
它返回固定结构化数据，用于检验真实安卓运行时的提交行为。
它不检验模型遵循提示词的能力。
模拟器通过 `10.0.2.2` 访问服务。
测试结束关闭此临时服务。

### 真实响应原文回放

```powershell
& 'trials/cowagent-venv/Scripts/python.exe' 'trials/r1-live-replay.py'
& 'trials/run-r1-acceptance.ps1' -Mode captured -Cases 'mixed-original,mixed-variant-a'
```

服务监听本机 9917，只回放已捕获的真实正文，不补字段。
`--new` 参数切换到本次新增响应，此时只运行 `mixed-original`。
它验证安卓执行层，不代表手机直连的全链路测试。

### 真实模型

在测试设备的 App 中配置自己的模型服务。
凭据不放在命令参数、代码、报告或聊天中。
显式选择真实模式后执行：

```powershell
& 'trials/run-r1-acceptance.ps1' -Mode real
```

每批最多 5 个主请求。
现有运行时可能按模型结果发起子任务，因此还可能产生额外请求。
当前每轮最多 3 个子任务，即最多另有 15 个子请求。
费用取决于模型和生成长度；运行前检查额度与上下文。
本轮不读取既有凭据，也不自动发起真实模型调用。

## 报告与失败判断

专用测试先写入设备缓存的 `r1-acceptance-report.json`。
脚本将摘要复制到 `trials/r1-acceptance-synthetic-report.json` 或真实模式对应文件。
输出仅含场景编号、检查布尔值和人工待审项。
报告不保存凭据、模型回复原文或个人资料。

失败时脚本返回退出码 1。
Android instrumentation 的 shell 退出码可能仍为 0。
脚本同时检查测试文本与报告，避免把启动成功误当验收通过。

每次保留执行模式和实际报告。
真实模式无凭据时标为 `waiting_credentials`，不按通过处理。

## 首轮基线结果

合成接口下，5 个场景全部执行，2 个自动检查通过、3 个失败。
三种混合输入均未自动应用明确记忆，符合旧版始终待确认的行为。
原话与第一种改写未保存待办；明确含“待办”的第二种改写保存成功。
这将关键词判断的漏记疑点变成了可重复的运行时证据。

固定响应未下发短故事任务，因此无重复任务检查通过。
该结果不代表真实模型能正确判断短答与复杂任务。
推测场景只证明没有自动写入事实文件，确认交互仍待人工核对。

证据：`trials/r1-acceptance-synthetic-report.json`。
本轮未发起真实模型请求，未运行真机适配测试，未修复产品逻辑。
G1 继续为待验证。

测试入口初次启动失败：AGP 覆盖了测试 Manifest 中的 runner 名称。
已通过显式 Gradle 属性修正，重新构建与执行成功。
验收脚本的退出码 1 对应三项预期基线失败，不是测试未执行。

