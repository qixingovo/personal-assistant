# 个人助理维护交接

## 使用方式

本文件是 2026-11-18 的交接快照，不取代[项目主路线](project-roadmap.md)。接手时先读取主路线控制台、Q0、对应阶段和最近日志。随后核对 Git 工作区，以现场状态为准。

每轮先说明工作项编号。结束时先更新主路线的状态、证据和下一步，再向用户汇报。阶段顺序或范围变化登记 CR。交回维护权时更新本文的“交回记录”。

## 本轮任务：前端界面美化

用户明确将本轮接手重点设为原生 Android 前端美化（CR-015 / R8.6）。请先检查现有 Compose 页面、主题与真实截图，再实际修改应用。沿用用户喜欢的 Today 布局方向，做清爽、精致、统一且适合长期阅读的个人助理界面。具体色板和组件方案属于设计提案，不视为用户已经选定。

优先处理以下问题：

- 对话页：收紧过高顶栏与过大圆形按钮，增加正文可用空间。区分助手正文、任务状态与执行记录，避免重复文案和大面积空卡。
- 任务页：标题、状态、正文和操作层级清晰。长文优先展示，补充输入按需展开，失败与重试入口明确。
- 五个底栏页面：统一字号、字重、间距、图标、圆角、色彩和组件状态。保留对话、今日、工作、资料、日记的名称、顺序及默认主聊天入口。
- Markdown：协调标题、列表、段落与代码块。长文支持滚动至末尾，保留原文和完整结果入口。
- 适配：检查键盘弹出、小屏、长标题和至少 1.3 倍系统字体。兼顾对比度、触控范围和滚动稳定性，避免用极小字号换取紧凑。

保持原生 Kotlin / Compose 实现。不要另做网页演示代替 APK，也不要为视觉改造重写后端。任务分派、记忆写入与撤销、本地文件、待办、重试去重、模型配置和备份门禁沿用现有语义。状态依据真实数据，避免添加假进度和未接通功能入口。

先形成简短的视觉方案并记入路线，再按“对话与任务页 → 其他页面”实施。无需只停留在建议；交付实际修改后的 APK、改前改后截图和验证结果。用户未要求新增功能时，优先完成现有界面的视觉与交互整理。

验收至少覆盖导航、输入与键盘、长文、任务状态及重试入口。执行现有相关回归，分别写清构建、自动测试和视觉检查结果。真实模型长任务仍待验；前端美化不代表该问题已经通过。

额度将尽前更新交回记录，写明设计规范、改动页面、关键组件、截图位置、APK 和尚未完成的内容，便于原 agent 接续。

## 工作区与版本

- 项目目录：`C:\Users\Lenovo\Desktop\personal agent`。
- 当前分支：`fix/task-continuation-reliability`。
- 已核对 HEAD：`52487d4`。
- 最新普通版：0.5.21，versionCode 27，包名 `ai.pa.android.cowork`（在 0.5.20 基础上完成 R8.6 原生前端美化）。
- 当前工作区有大量已修改和未跟踪文件，包含此前备份恢复及近期路由修改。最新实现尚未提交到 Git。
- 用户尚未要求 commit 或 push。保留当前改动，避免 reset、clean 或用旧版本覆盖。
- 优先在同一个目录、同一个分支接手。新 worktree 默认不会携带这里的未提交修改和未跟踪文件。
- APK 和运行证据位于 `trials`，部分受忽略规则排除。分支存在不等于这些产物已随 Git 保存。
- 请顺序维护，交接期间避免两个 agent 同时修改同一工作区。

## 产品目标与已确认行为

这是原生 Android 个人助理。Kotlin、Compose、Material3，手机本地保存资料、记忆、待办和聊天，云端做模型推理。电脑只是可选代码和文件执行端。

底栏固定为对话、今日、工作、资料、日记。默认打开统一主助理聊天。资料按生活领域保存为可编辑 Markdown。日常使用不依赖电脑开机。

用户已确认 1A、2A、3B：

- 简单问答、短故事在主聊天直接交付；复杂任务自动分派隔离上下文，并向主聊天回报。
- 明确要求记住的个人事实自动保存，可查看、修改和撤销。推测先确认。
- 事项先保存为可见待办。未指定提前多久提醒时询问，不猜提醒时间。系统通知尚未接通，保存待办不等于通知生效。

既有选型背景包括 nanobot、CowAgent 和 Today 风格。当前交付主体是本仓库的原生 Android 应用，接手时沿用当前路线，不凭旧讨论启动架构重写。

## 当前定位与下一步

当前主阶段为 R1。最新记录为 LOG-053（完成 CR-015 / R8.6 原生前端美化并交付 0.5.21）。R1.2 / RQ-07 路由修复（0.5.20 起）及 0.5.21 美化界面均等待用户真机覆盖安装后验证。G1 尚未通过（前端美化完成不代表长任务真机验收已通过）。

### 用户已经验证的部分

1. 短故事直接在主聊天回答。
2. 四周 Python 学习计划能创建独立任务。
3. 原任务曾因输出长度截断而失败。
4. 用户在同一任务补充“只写第 1 周，500 字以内”后重试成功。截图显示工作页有正文、聊天有完成卡。
5. 0.5.19 复测时，模型答复说走云端，实际任务却显示“等待电脑”。这暴露出任务类型误分派，尚未验证原四周请求的长输出。

### 0.5.20 做了什么

- 主模型提示词强调按交付物而非 Python 等主题词分类。
- `TaskRouting.kt` 对误标 coding 的学习计划、课程大纲等文字任务做窄范围纠正，转为 general。
- 显式电脑操作、运行测试和部署请求保留 coding。其他 coding 任务保持原路径。
- 新任务创建时和旧任务重试时都会核对路由。旧任务数据库中的 kind 保留，实际执行类型动态计算。
- 独立云端文本任务上限为 8192 tokens；主聊天、JSON 计划、诊断仍为 4096。
- `finish_reason=length` 仍按失败处理，不把半截正文保存为完成结果，不自动重发。自动分段尚未实现。

### 接下来怎样做

优先等待或核对 0.5.20 真机结果。用户已收到步骤：覆盖安装，打开原来的四周任务，直接重试，核对第 1～4 周及聊天完成卡。

若仍等待电脑，核对版本与本任务提示词、补充历史及路由规则。若发生截断或 HTTP 参数错误，分别记录服务商兼容性与长输出问题。服务商实际支持的上限尚未验证，8192 不是完整交付保证。

路由目前是正则启发式，不是通用语义分类器。混合任务、否定句、教学材料中提到“执行测试”等表达仍值得补反例。避免为了一个样例把所有 coding 改成云端任务。

## 关键代码与证据

源码目录：`apps/android/app/src/main/kotlin/ai/pa/android/local`。

- `LocalRuntime.kt`：主聊天协议、计划执行、任务启动、隔离上下文、代次检查和结果回报。
- `TaskRouting.kt`：学习计划任务的窄范围路由纠正。
- `CloudModel.kt`：请求预算、HTTP 传输、截断判断和诊断。关闭隐式网络重试及重定向。
- `ModelSettings.kt`：本地模型配置、来源绑定、Keystore 加密密钥。凭据只留设备，不进命令、报告或聊天。
- `LocalStore.kt`：本地状态、文件版本、存储锁和恢复入口。
- `LocalApp.kt`：任务页、补充及重试入口。

测试目录：`apps/android/app/src/androidTest/kotlin/ai/pa/android/local`。

- `TaskRoutingTest.kt`：学习文本与电脑执行的对照。
- `LongTaskOutputTest.kt`：本机 HTTP 合成服务，旧 coding / waiting_computer 任务截断后原任务重试、全文保存和单次完成回报。
- `TaskContinuationTest.kt`：并行隔离、失败重试、取消迟到响应等；依赖本机 9919 合成服务。
- `CloudTransportDiagnosticsTest.kt`：付款要求、请求限制、服务不可用和正文超时。
- `DeepSeekPolicyTest.kt`：厂商参数只作用于已限定的官方来源和模型。

最近组合运行：151 项基线回归通过（[0.5.21 回归输出](../trials/r86-ui-0521.txt)，71.327s），外加[6 项任务继续合成测试](../trials/r86-task-continuation-0521.txt)（33.997s）及全页面视觉采集测试 `UiVisualCaptureTest`（1 项，39.941s）通过。这是模拟器与合成数据/合成模型结果，不代表真实模型已交付完整四周，也不是全仓全部测试（恢复独立验收包用例未重跑）。

相关说明：[R1 验收](r1-acceptance.md)、[任务继续可靠性](r1-task-reliability.md)。其中早期版本与统计保留为历史，不当作最新完成状态。

最新[普通版 APK](../trials/personal-assistant-0.5.21-debug.apk)（24,377,128 字节）SHA-256：

```text
43B1AC985CDD9EC6638EC1B3FF237ABAB2DE341EC82394E089C2E23634289E44
```

包名 `ai.pa.android.cowork`，versionCode 27。覆盖安装，保留用户数据。遇到签名冲突先核对签名，避免卸载丢数据。

## 备份与恢复的暂停安排

CR-014：用户要求云备份等服务器备案成功后再接。当前保留本地备份，暂停备份追加开发和真机恢复验收。此决定没有同意自动上传个人资料，也没有确定加密、保留期限或实时同步。

普通版恢复入口仍为只读预览。实际恢复只在独立验收构建启用：

- Gradle 参数：`-PrestoreAcceptance=true`。
- 包名：`ai.pa.android.cowork.restoretest`。
- 名称：个人助理 · 恢复验收。
- 首版只支持空白环境整包恢复；有个人数据则停止，不做合并、覆盖或删除。

恢复实现已经包含 ZIP 校验、空白及指纹绑定、事务目录交换、日志恢复和启动提示。模拟器完成真实进程终止重启验证；没有验证断电、内核崩溃或磁盘同步故障。不要删除这些尚未提交的源码，也不要把验收入口默认开放到普通版。

相关文档：[恢复演练](r2-blank-restore-rehearsal.md)、[进程重启](r2-restore-process-restart.md)、[独立验收](r2-restore-acceptance.md)、[启动恢复](r2-restore-startup.md)。

## 本机构建与测试

Android SDK：`C:\Users\Lenovo\AppData\Local\Android\Sdk`。`apps/android/local.properties` 已记录。

在 `apps/android` 执行：

```powershell
& 'C:\Users\Lenovo\.gradle\wrapper\dists\gradle-8.14.3-all\10utluxaxniiv4wxiphsi49nj\gradle-8.14.3\bin\gradle.bat' :app:assembleDebug :app:assembleDebugAndroidTest '-Pr1Runner=ai.pa.android.local.R1TestRunner' --offline --console=plain
```

Java 17、AGP 8.13、Kotlin 2.2.20、minSdk 26、targetSdk 36。

ADB：

```powershell
$adb = 'C:\Users\Lenovo\Desktop\download\ApkStart-portable\runtime\platform-tools\adb.exe'
& $adb -P 5044 devices -l
```

此前模拟器 serial 为 `emulator-5556`，端口为 5044。接手先查询设备，不假定模拟器或手机仍在线。不要清空应用数据。

普通版测试 runner：

```text
ai.pa.android.cowork.test/ai.pa.android.local.R1TestRunner
```

测试命令选用明确的测试类，避免无选择执行会访问真实模型的验收入口。检查输出中的 `OK (N tests)`，而非只看 ADB 退出码。真实模型模式须显式选择，可能计费。

版本 APK 复制到 `trials` 后再交付。后续 Gradle 构建可能清理输出目录中的手工副本。

## 回报方式与交回记录

用户更容易理解手机点击步骤、示例输入和预期结果。默认省略大量工程术语，区分“构建成功”“模拟器通过”“真机截图”和“真实模型完整交付”。

额度将尽或交回维护权前，请完成以下记录：

1. 更新主路线控制台和 LOG，写明完成范围与剩余问题。
2. 更新本文下方的交回记录，注明实际 Git HEAD、分支和未提交内容。
3. 记录修改文件、测试命令、日志位置、APK 路径和版本。
4. 记录用户新确认的需求与 CR，保留未决项。
5. 记录后台进程、端口、设备和待收集结果；停止已无用途的任务。
6. 若有新增 commit，提供哈希；提交或推送依用户明确要求执行。

### 原维护者独立验收补记

已独立构建并复跑 152 项组合，全部通过。视觉整理有条件通过，完整交互验收仍待完成。键盘展开后最新消息未保持贴底，真实 320 dp 长标题证据不足，末尾可见性断言需加强。详见[验收报告](r86-independent-acceptance.md)。下一步先修这两项交互与适配问题，主路线见 LOG-054。

### 交回记录

2026-11-18 完成 R8.6 / CR-015 原生 Android 前端美化（0.5.21，versionCode 27），交回原维护会话继续 R1 真机验证。

1. **Git 与工作区状态**：
   - 分支：`fix/task-continuation-reliability`，HEAD：`52487d4`（未新增 commit，未执行 push，保留全部 0.5.20 及此前未提交/未跟踪文件）。
   - 本轮修改文件：
     - `apps/android/app/build.gradle.kts`（升至 `versionCode = 27`, `versionName = "0.5.21"`）
     - `apps/android/app/src/main/res/values/themes.xml`（启动背景 `#D9E8F6`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/ReadingTypography.kt`（`TodayPalette`、`StatusTone`、`StatusBadge`、`todayColorScheme` 与 `readingTypography`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/TodayChrome.kt`（收紧 `TodayHeader`/`TodayDock`、气泡自适应宽度、任务状态卡与可折叠执行记录分层）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/ReadableMarkdown.kt`（H1/H2/H3 标题层级、引用竖条、代码块头与边框、行内代码背景）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/PageTitleHeader.kt`（`TaskReaderHeader`、`PageTitleHeader`、分段式 `TaskModeSelector`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/LocalApp.kt`（应用新主题、对话末尾自动滚到底 `scrollToItem + scrollBy`、任务列表与详情层级重构、今日/资料卡片与文档阅读卡片统一）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/BriefingPreferenceSummary.kt`、`BriefingPreferences.kt`、`DiaryPage.kt`、`SettingsHome.kt`、`TodaySearch.kt`
     - `docs/project-roadmap.md`、`docs/agent-handoff.md`
   - 本轮新增测试文件：
     - `apps/android/app/src/androidTest/kotlin/ai/pa/android/local/UiVisualCaptureTest.kt`（在隔离缓存目录渲染全页面与适配场景并截图，未读取用户数据或真实凭据）

2. **设计规范摘要**：
   - 背景：`TodayPalette.pageBrush`（`#D9E8F6 -> #EDF3F9 -> #F6F3EE` 柔和晨雾渐变）。
   - 卡片与气泡：纯白卡片 `#FFFFFF`（`1.dp` 描边 `#E1EAF3`，圆角 `16.dp`/`18.dp`）、次级折叠卡 `#F8FAFD`（描边 `#E4ECF4`）、用户气泡 `#DFEEFC`、执行记录条 `#F1F6FB`。
   - 字重字号：内置 `Noto Sans SC`，大标题 `24.sp` / `titleLarge` `19.sp` / `titleMedium` `16.sp` / 正文 `16.sp`（行高 `26.sp`）/ 辅助 `12.sp`；不用缩小字号换紧凑。
   - 状态色：`Success`（`#1E6B4B` / `#E6F5EE`）、`Running`（`#2B5F8F` / `#E5F0FA`）、`Warning`（`#945D14` / `#FDF3E3`）、`Danger`（`#B83232` / `#FCEBEB`）。

3. **截图对照位置**：
   - 改前基准（8 张，拷贝自基线产物）：`trials/before-chat.png`、`before-task-top.png`、`before-task-end.png`、`before-task-follow.png`、`before-today.png`、`before-work-list.png`、`before-library.png`、`before-diary.png`。
   - 改后实机截图（15 张，模拟器 `emulator-5556` 720x1280 / 320dpi）：`trials/ui-0521-chat.png`、`ui-0521-chat-keyboard.png`、`ui-0521-chat-retry.png`、`ui-0521-work-list.png`、`ui-0521-task-top.png`、`ui-0521-task-end.png`、`ui-0521-task-follow.png`、`ui-0521-task-small.png`、`ui-0521-task-failed.png`、`ui-0521-today.png`、`ui-0521-library.png`、`ui-0521-library-doc.png`、`ui-0521-diary.png`、`ui-0521-search.png`、`ui-0521-settings.png`。

4. **构建、测试与产物**：
   - 构建命令（`apps/android`）：`gradle.bat :app:assembleDebug :app:assembleDebugAndroidTest '-Pr1Runner=ai.pa.android.local.R1TestRunner' --offline --console=plain`（`BUILD SUCCESSFUL`）。
   - 151 项基线组合回归：`OK (151 tests)`（71.327s），日志：[trials/r86-ui-0521.txt](../trials/r86-ui-0521.txt)。
   - 6 项任务继续合成测试（配合 `python trials/r1-task-fixture.py` 9919 端口）：`OK (6 tests)`（33.997s），日志：[trials/r86-task-continuation-0521.txt](../trials/r86-task-continuation-0521.txt)。
   - 全页面视觉截图测试（含 1.3x 系统字体滚动到底与软键盘弹出）：`UiVisualCaptureTest` `OK (1 test)`（39.941s）。
   - APK 路径：`trials/personal-assistant-0.5.21-debug.apk`（24,377,128 字节，SHA-256 `43B1AC985CDD9EC6638EC1B3FF237ABAB2DE341EC82394E089C2E23634289E44`）。

5. **后台进程与未决事项**：
   - 9919 合成服务、模拟器 `emulator-5556` 及 `adb` 5044 守护任务均已在交接前停止；模拟器上已安装 0.5.21 普通版与测试版。
   - **未完成 / 待验证**：
     - 真机覆盖安装 0.5.21 并目视确认实际手机屏幕、软键盘避让与夜间/日光对比度。
     - 真实模型长任务验收（打开原有四周 Python 学习计划任务直接重试，核对第 1～4 周全文、聊天完成卡与路由修正）与 G1 仍待真机确认。
     - `ui-0521-task-small.png` 在测试宿主中因 `LocalApp` 根布局全屏填充未缩窄至 320dp（实际已在模拟器 360dp 宽 + 1.3 倍系统字体下通过视觉验证）。
     - 独立恢复验收包（`-PrestoreAcceptance=true`）与 `OfflineAssistantTest` 未在本轮重新运行；R2 按 CR-014 保持暂停。
