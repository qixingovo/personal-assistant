# 个人助理维护交接

## 使用方式

本文件是 2026-11-24 的交接快照，不取代[项目主路线](project-roadmap.md)。接手时先读取主路线控制台、Q0、对应阶段和最近日志。随后核对 Git 工作区，以现场状态为准。

每轮先说明工作项编号。结束时先更新主路线的状态、证据和下一步，再向用户汇报。阶段顺序或范围变化登记 CR。交回维护权时更新本文的“交回记录”。

## 本轮任务：CR-025 应用内更新通道

当前工作项为 `CR-025 / LOG-102`，开发候选 `0.7.5 / versionCode 50`。普通版 APK 为 [personal-assistant-0.7.5-debug.apk](../trials/personal-assistant-0.7.5-debug.apk)，SHA-256 `18E368A090F9031A3D5D32A367A8C271EAAA0BD015F98E3F0DBC3510F17D594D`，大小 `33,455,828` 字节。APK v2 签名、模拟器覆盖安装和启动均已核验。

“设置 → 应用与更新”可手动检查用户自有服务器清单、显示版本说明与下载进度、断点续传、校验包名/大小/SHA-256，并通过 FileProvider 调起系统安装页。首次需要用户允许“安装未知应用”，不静默安装。更新清单为 `https://photo.qixingovo.cn/app-updates/personal-assistant/latest.json`；发布脚本为 `apps/android/publish-update.ps1`，详见 [update-channel.md](update-channel.md)。服务器只保存公开 APK 与版本元数据，不上传聊天、资料或模型密钥，与暂停的云备份无关。

CR-025 更新安全与真实网络测试 6/6 通过，既有界面回归 2/2 通过，应用进程打开系统安装页 1/1 通过（随后取消）；实际设置页点击显示“当前已是最新版本”。证据为 `trials/cr025-final-tests.txt`、`cr025-ui-tests.txt`、`cr025-installer-test.txt`、`cr025-final-https.txt` 与 `cr025-launch.txt`。此前 CR-024 的左滑/资料流程 9/9 与发送复位/既有 UI 2/2 也保持记录。以上均为模拟器证据，用户真机 G5 尚未验收。

本轮最终实现：

- `AppUpdate.kt` 固定 HTTPS 主机与个人助理目录，校验重定向、包名、版本、清单/APK 上限、精确大小和 SHA-256；下载写 `.part`，支持 Range 续传与最多三次重试，有效 APK 可复用。
- `REQUEST_INSTALL_PACKAGES`、受限 FileProvider 和 `update_file_paths.xml` 只暴露应用私有更新缓存；安装 Intent 为只读授权，仍由系统确认与强制签名检查。
- `publish-update.ps1` 从 APK 读取版本并生成清单，服务器先发布 APK、最后切换 `latest.json`；同名文件默认拒绝覆盖。0.7.4 仅作网络验证，0.7.5 是首个交付版本。
- `ComposerMode` 只标记当前待发消息：普通聊天、待办、个人资料、获奖信息、填写 Word；`composerRequest` 在发送时生成明确指令，发送后复位，下一条普通消息不受影响。
- 输入区使用横向手势检测，左滑超过阈值才打开 `Popup`；点选只更新状态标签，不立即发送。原“＋”附件选择、文字输入、发送按钮和普通聊天路径不变。
- 待办状态目前仅文字可发送；带附件会明确提示。Word 状态必须单独选择 DOCX。个人/获奖状态沿用待确认候选，不直接写正式资料。
- 获奖卡片默认只显示名称、日期、级别、颁发方及佐证数量；每条可独立“展开佐证／收起佐证”，展开后才加载附件名称、查看与导出入口。“详情”保留原文查看。
- “资料分类 → 获奖与佐证”直接打开专用索引，不再先展示含原始 Markdown 的文件摘要；通用资料摘要也会移除 `[[attachment:...]]` 内部标记。
- `AttachmentLimits` 统一选择、发送、状态校验和资料提取为 6 项/6 张图片，不再出现选择 6 张、发送限 4 张的冲突。
- 本人归属陈述自动进入提取：包括“这是我的获奖信息”“这些是我的证书”和“我的获奖信息如下”；支持明确的近期材料回取，生成待确认候选而非直接入库。总结、看看和疑问句保持只读。
- 方案 B 全屏选择器：最近/照片/文件、搜索、预览、多选、6 项上限和系统兜底；最近附件复用真实 ID，新导入与借用附件分别管理，移除待发送项不会误删既有附件。
- 个人与获奖信息先形成候选，逐项确认后写入 `profile.md` 与 `awards/`；佐证校验真实附件 ID、长度、SHA-256，支持专用索引搜索/过滤、原文预览和导出。
- DOCX 副本填写保留原件和其他 ZIP 条目，非空目标不覆盖；模型只映射字段 ID，不接收个人字段值，未知项保持未填。
- 预览弹窗显式复用当前运行时 `AttachmentStore`；`BackupArchive` 白名单已同步 `awards`，获奖 Markdown 可随资料 ZIP 导出。草稿与附件二进制仍不在 ZIP 中。
- CR-022 基础回归：13/13 定向、2/2 合成模型集成（含 6 图归属陈述）、58/58 核心/附件、61/61 普通包适用备份测试、1/1 新完整 UI、1/1 既有 UI。日志在 `trials/cr022-*.txt`；请求审计含 `image_count = 6`。
- CR-023 回归：新完整 UI 1/1（分类入口、折叠/展开、详情与原文预览）；资料定向与既有 UI 8/8。日志为 `trials/cr023-ui-test.txt` 与 `trials/cr023-final-tests.txt`。
- CR-024 本轮回归：9/9 左滑/资料流程（真实触摸手势、四入口、状态选择/取消、完整既有 UI）与 2/2 发送复位/既有视觉 UI。日志为 `trials/cr024-swipe-tests.txt`、`cr024-final-tests.txt`，APK/启动记录为 `cr024-apk.txt`、`cr024-launch.txt`。
- `RestoreAcceptanceUiTest` 和带启动参数的多进程恢复入口属于独立 `restoretest` 验收，不在普通包 61 项内；不要写成已完成专用恢复包 UI 验收。

此前必须继续保留的边界：

- 提前量只绑定当前对话最近创建且唯一的未完成事项；无关联或多候选不猜测，严格旧格式继续兼容。
- Wiki 索引只保存链接，待办 Markdown 原文仍是唯一事实来源；手写区、CAS、转义、归档及重建幂等约束不能退化。
- R5 附件问答仍是独立只读纯文本通道，不因附件内容写记忆、待办、任务或外部系统；普通聊天继续使用原 JSON 协议。
- 图片使用独立可配置视觉模型，未配置时不上传；文档-only 使用主文本模型。历史附件不自动重发，待发送附件仅在 ViewModel 内存中。
- 网页检索、通用工具、相机和扫描 PDF OCR 不在本轮；附件二进制备份/恢复、删除管理和待发送选择的进程恢复尚未完成。

0.6.1 已通过 57 项核心/附件组合回归（含 15 项截图流程、反例和索引定向测试）及 1 项完整 Compose UI 自动化，构建、v2 签名和模拟器冷启动正常。这些是本地、合成 HTTP 与模拟器证据，**不是实际视觉模型或真机 G5 验收**。下一步按实机交接 4.11 复测待办反馈，再按 4.10 验收附件能力。

首轮附件调试曾定位并修复短文档预算缺陷：短正文不再被省略。后续修改必须保留对应回归断言，不得以文件名代替正文发送。

## 工作区与版本

- 项目目录：`C:\Users\Lenovo\Desktop\personal agent`。
- 当前分支：`fix/task-continuation-reliability`。
- 已核对 HEAD：`1ae642517a5d9ef0f147c364ce2656fb32ba44cc`（已推送至 `origin/fix/task-continuation-reliability`，保存 `0.5.36` G4 检查点；`main` 未动）。
- 本轮功能检查点：`4c391c3bed589f417e2bf4c76de917ba93b89cb9`，已推送同一私有分支，包含 CR-021～CR-025 源码、测试、发布脚本和主要交接文档。
- 最新真机基线：0.5.36，versionCode 42，G4 已于 2026-11-23 由用户口头确认通过。
- 最新开发候选：0.7.5，versionCode 50，包名 `ai.pa.android.cowork`；包含 CR-021～CR-024 全部能力及 CR-025 应用内更新，更新/网络 6 项与既有 UI 2 项通过，**真机与真实视觉模型未验收**。
- 当前工作区功能改动已提交；`trials` 另有各版本 APK 与测试日志。后续以 `git status` 和现场文件为准，不要按旧的“工作区干净”或“功能未提交”描述处理。
- 已统一提交并推送私有仓库检查点，未改变仓库可见性；保留当前改动，避免 reset、clean 或用旧版本覆盖。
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

当前主阶段 **R5（图片、文件理解与真实工具）及 CR-020～CR-025 已实现开发候选**。最新记录为 LOG-102：`0.7.5` 已发布应用内更新通道，主路线为 `1.46`。R4/G4 已在 `0.5.36` 收口并推送检查点 `1ae6425`。下一步真机验证 0.7.5、真实视觉模型与下一版本更新提示，G5 尚未通过；网页检索与通用工具后置，R2 云备份继续暂停待备案完成。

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

- `LocalRuntime.kt`：主聊天协议、计划执行、任务启动、隔离上下文、代次检查、结果回报及附件只读通道。
- `Attachments.kt`：附件导入/校验/私有存储、PDF/TXT/MD 提取、图片编码、节选预算与定位提示词。
- `AttachmentUi.kt`：待发送附件、缩略图、发送后记录及图片/文档预览。
- `CloudModel.kt`：纯文本与 OpenAI 兼容多模态请求结构、HTTP 传输、截断判断和诊断。关闭隐式网络重试及重定向。
- `TaskRouting.kt`：学习计划任务的窄范围路由纠正。
- `ModelSettings.kt`：本地模型配置、来源绑定、Keystore 加密密钥。凭据只留设备，不进命令、报告或聊天。
- `LocalStore.kt`：本地状态、文件版本、存储锁和恢复入口。
- `LocalApp.kt`：任务页、补充及重试入口。

测试目录：`apps/android/app/src/androidTest/kotlin/ai/pa/android/local`。

- `TaskRoutingTest.kt`：学习文本与电脑执行的对照。
- `LongTaskOutputTest.kt`：本机 HTTP 合成服务，旧 coding / waiting_computer 任务截断后原任务重试、全文保存和单次完成回报。
- `TaskContinuationTest.kt`：并行隔离、失败重试、取消迟到响应等；依赖本机 9919 合成服务。
- `CloudTransportDiagnosticsTest.kt`：付款要求、请求限制、服务不可用和正文超时。
- `DeepSeekPolicyTest.kt`：厂商参数只作用于已限定的官方来源和模型。

R5/CR-020 最新组合运行：Pixel 10 / `emulator-5554` 上，普通聊天、待办、提醒、资料与附件共 **57/57** 通过（[组合日志](../trials/r5-feedback-regression-061.txt)），其中 15 项定向测试另存 [r5-feedback-target-061.txt](../trials/r5-feedback-target-061.txt)；完整 Compose UI 自动化 `OK (1 test)`（[UI 日志](../trials/r5-feedback-ui-061.txt)）。主 Activity 启动及版本检查见 [r5-launch-061.txt](../trials/r5-launch-061.txt)，APK 校验见 [r5-apk-061.txt](../trials/r5-apk-061.txt)。全部使用隔离目录、合成文件和本地合成模型，不是实际视觉模型或真机结果。0.6.0 的 53/53 日志保留为上一候选历史证据。

历史组合运行：Android 17 高屏模拟器（`Medium_Phone_API_37.0`，1080×2400 / 420dpi，`emulator-5556`）通过 32 类 184 项 UI 与 R4/基线组合回归（[0.5.29 回归输出](../trials/r86-ui-0529.txt)，118.896s）、`OfflineAssistantTest#testLocalStoreSelfTest`（`OK (1 test)`，7.784s）、[6 项任务继续合成测试](../trials/r86-task-continuation-0529.txt)（28.959s，端口 9919 合成服务）及[6 项记忆纠错合成测试](../trials/r3-memory-correction-0529.txt)（49.337s，端口 9920 合成服务），共 197 项全部通过。这是旧版模拟器与合成数据/合成模型结果，不覆盖 0.6.1 真机 G5，也不覆盖独立恢复验收包。

相关说明：[R1 验收](r1-acceptance.md)、[任务继续可靠性](r1-task-reliability.md)、[0.5.21 独立验收报告](r86-independent-acceptance.md)、[对话 UI 重设计交接说明](dialog-ui-redesign-handoff.md)、[实机验证交接说明](real-device-verification-handoff.md)。其中早期版本与统计保留为历史，不当作最新完成状态。

最新[开发候选 APK](../trials/personal-assistant-0.6.1-debug.apk)（34,367,331 字节）SHA-256：

```text
8E0EB69F6C2BA89678622CBA4588CE208B7F1C390E4D5095022ADAE9CD1CACC2
```

包名 `ai.pa.android.cowork`，versionCode 44，APK v2 签名验证通过，真机 G5 未验收。上一真机基线仍为 `0.5.36` / `ACD275CC2A9F4F92E32B4806CE946599EA2FB8EBA33A02DB4C5FC9A6A3184F4B`。安装优先覆盖并保留用户数据；遇到签名冲突先核对签名，避免卸载丢数据。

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

### 用户确认记录

2026-11-20 用户确认待办状态与时间展示优化成功。确认范围为已完成事项从今日待办隐藏、已完成分组保留，以及建立/完成时间展示；“明天9点”仍保留用户原文的行为已说明。

### 原维护者独立验收补记

已独立构建并复跑 152 项组合，全部通过。视觉整理有条件通过，完整交互验收仍待完成。键盘展开后最新消息未保持贴底，真实 320 dp 长标题证据不足，末尾可见性断言需加强。详见[验收报告](r86-independent-acceptance.md)。下一步先修这两项交互与适配问题，主路线见 LOG-054。

### 交回记录

2026-11-23 完成 `R5-0.6.1`（CR-020）反馈修复与模拟器验证，主路线为 `1.41`，完善 `LOG-097`。

1. **完成范围**：口语化提前量绑定当前对话唯一待办；“记下”本地去重；pending 与旧聊天倒计时在补充提前量前不排提醒；资料待办改为三日期 Wiki 索引，当前仅显示未完成与今日完成，历史原文保留；Markdown 手写区按需展开，相关查询注入有预算的索引摘要。
2. **构建与测试**：Gradle 8.14.3 / JDK 17 构建成功；15 项定向测试、57 项核心/附件组合回归和 1 项完整 Compose UI 自动化通过。日志为 `trials/r5-feedback-target-061.txt`、`trials/r5-feedback-regression-061.txt`、`trials/r5-feedback-ui-061.txt`；15 项已包含在 57 项内，不重复计数。
3. **APK**：`trials/personal-assistant-0.6.1-debug.apk`，versionCode 44，34,367,331 字节，SHA-256 `8E0EB69F6C2BA89678622CBA4588CE208B7F1C390E4D5095022ADAE9CD1CACC2`，APK v2 签名验证及模拟器冷启动通过。
4. **Git**：分支 `fix/task-continuation-reliability`，HEAD 为已推送 G4 检查点 `1ae642517a5d9ef0f147c364ce2656fb32ba44cc`；R5 与本轮源码、测试和文档改动未提交、未推送。
5. **下一步**：真机按实机交接 4.11 复测两项反馈，再按 4.10 验收真实图片/文档与视觉模型；G5 尚未通过。用户消息中的问题 3 为空，未做额外需求扩展。
6. **后台环境**：9918 合成服务和 `emulator-5554` 仅用于隔离测试，测后已停止；未卸载真实用户应用、未清除真实用户数据。

---

#### 历史交回记录（0.6.0 / R5 首轮，2026-11-23）

2026-11-23 完成 `R5-0.6.0`（CR-019）首轮开发，主路线升级至 `1.40`，新增 `LOG-096`。

1. **完成范围**：图片 + PDF/TXT/Markdown 系统选择、本地私有保存、预览、文本/视觉问答、页码/行号定位、失败状态和显式重试；附件只读通道不写记忆、待办或任务，普通主聊天协议不变。修复短文档正文被预算检查省略的真实缺陷。
2. **构建与测试**：Gradle 8.14.3 / JDK 17 构建成功；Pixel 10 模拟器 9 项附件测试 + 44 项旧功能回归全通过，原始日志为 `trials/r5-attachment-060.txt`、`trials/r5-core-regression-060.txt`；安装版本与启动见 `trials/r5-launch-060.txt`。全部使用合成文件和本地合成 HTTP 模型。
3. **APK**：`trials/personal-assistant-0.6.0-debug.apk`，versionCode 43，34,323,509 字节，SHA-256 `E957D6839A733130E4056BB7AEA1434254A1731BA8301989A999397762AE93EB`，APK v2 签名验证通过。
4. **Git**：分支 `fix/task-continuation-reliability`，HEAD 为已推送 G4 检查点 `1ae642517a5d9ef0f147c364ce2656fb32ba44cc`；R5 源码、测试和文档改动未提交、未推送。
5. **下一步**：真机按 4.10 验证真实图片/文档、视觉模型兼容性、只读边界及普通聊天/提醒，G5 尚未通过。网页检索、通用工具、相机、扫描 PDF OCR、附件二进制备份/恢复与删除管理未完成，R2 继续暂停。
6. **后台环境**：9918 合成服务和 `emulator-5554` 已在测试后关闭；未卸载应用、未清除数据。

---

#### 历史交回记录（0.5.36 / G4，2026-11-23）

2026-11-23 用户口头确认 `0.5.36` 本轮真机功能测试全部成功，**R4 / G4 验收通过并完成收口**；随后已按用户“推送”要求提交并推送检查点 `1ae642517a5d9ef0f147c364ce2656fb32ba44cc`。

1. **确认范围与证据边界**：覆盖应用外悬浮提醒、待办通知与快捷操作、后台/锁屏/重启恢复、定时任务、早晚报及安静时段。本次为用户口头确认，未附逐项截图、设备日志或新的自动测试输出。
2. **历史 APK**：`trials/personal-assistant-0.5.36-debug.apk`，SHA-256 `ACD275CC2A9F4F92E32B4806CE946599EA2FB8EBA33A02DB4C5FC9A6A3184F4B`。

---

#### 历史交回记录（0.5.29～0.5.36，2026-11-22）

2026-11-22 完成 `0.5.28`（G3 通过）GitHub 检查点备份（`5608b0b`）并实施 CR-018 / R4（1A / 2A 含早晚报总开关 / 3A，`LOG-086`），交付 `0.5.29`（`versionCode 35`），后续迭代至 `0.5.36`；其真机 G4 结果见上方 2026-11-23 记录。

1. **Git 与工作区状态**：
   - 分支：`fix/task-continuation-reliability`，HEAD：`5608b0b`（已推送 `origin/fix/task-continuation-reliability`，`main` 未动）；`0.5.29` 源码、测试、文档与 `trials/` 产物留在工作区未提交。
   - `0.5.29` 本轮新增/修改文件：
     - `apps/android/app/build.gradle.kts`（升至 `versionCode = 35`, `versionName = "0.5.29"`）
     - `apps/android/app/src/main/AndroidManifest.xml`（增加 `POST_NOTIFICATIONS`、`RECEIVE_BOOT_COMPLETED`、`SCHEDULE_EXACT_ALARM`，`MainActivity` 设 `singleTop`，注册 3 个广播接收器）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/ReminderEngine.kt`（新增：待办到期/提前量/延后解析、定时任务与早晚报下一次触发推算、安静时段顺延、按分钟 `dedupKey`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/ReminderSettings.kt`（新增：`reminder_settings` 偏好存储，含早晚报总开关/自动执行开关、安静时段、待办延后、200 条去重环与 40 条触发日志）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/LocalReminderScheduler.kt`（新增：`AlarmManager` 与 `NotificationManagerCompat` 协调器、真实权限与电池优化检查、测试通知、待办「完成 / 延后 15 分钟」通知、定时/早晚报深链通知）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/ReminderReceivers.kt`（新增：`ReminderAlarmReceiver`、`ReminderActionReceiver`、`ReminderBootReceiver`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/MainActivity.kt`、`StateValidator.kt`、`LocalStore.kt`、`ChatEventPresentation.kt`、`LocalRuntime.kt`、`LocalViewModel.kt`、`BriefingPreferenceSummary.kt`、`BriefingPreferences.kt`、`SettingsHome.kt`、`LocalApp.kt`
     - `apps/android/app/src/androidTest/kotlin/ai/pa/android/local/ReminderEngineTest.kt`（新增 4 项）、`ReminderScheduleStoreTest.kt`（新增 3 项）、`SchedulePlanTest.kt`、`UiVisualCaptureTest.kt`
     - `docs/project-roadmap.md`（升至 `1.30` 并追加 `LOG-086`）、`docs/agent-handoff.md`、`docs/real-device-verification-handoff.md`

2. **0.5.29 构建、测试与产物（Android 17 `Medium_Phone_API_37.0`，1080×2400 / 420dpi，`emulator-5556`）**：
   - 32 类 184 项 UI 与 R4/基线组合回归：`OK (184 tests)`（118.896s），原始日志：[trials/r86-ui-0529.txt](../trials/r86-ui-0529.txt)。
   - `OfflineAssistantTest#testLocalStoreSelfTest`：`OK (1 test)`（7.784s）。
   - 6 项任务继续合成测试（9919 端口 `r1-task-fixture.py`）：`OK (6 tests)`（28.959s），原始日志：[trials/r86-task-continuation-0529.txt](../trials/r86-task-continuation-0529.txt)。
   - 6 项记忆纠错合成测试（9920 端口 `r1-memory-fixture.py`）：`OK (6 tests)`（49.337s），原始日志：[trials/r3-memory-correction-0529.txt](../trials/r3-memory-correction-0529.txt)。
   - APK 路径：`trials/personal-assistant-0.5.29-debug.apk`（`24,958,134` 字节，SHA-256 `5FDF834872BDA822C891006D2F5410D14F9BFD18956F9216FB52113337204F1F`）。

3. **后台进程与未决事项**：
   - 9919 与 9920 合成服务及临时模拟器 `emulator-5556` 均已关闭，无残留后台服务。
   - **未完成 / 待验证**：真机覆盖安装 `0.5.29` 完成 R4 / G4 实测（权限与测试通知、待办到期通知与快捷操作、定时任务本地提醒 vs 可选自动执行、早晚报功能独立总开关、安静时段顺延）；R2 继续暂停待服务器备案完成。

---

#### 历史交回记录（0.5.25～0.5.28，2026-11-22）

2026-11-22 完成 `0.5.24` 检查点备份（`a05b28a`）并实施 CR-017 / R3（1A / 2A / 3A，`LOG-081`），交付 `0.5.25`（`versionCode 31`），经 `0.5.26`/`0.5.27`/`0.5.28` 迭代后通过真机 **G3 验收**并提交备份 `5608b0b`。

1. **Git 与工作区状态**：
   - 分支：`fix/task-continuation-reliability`，HEAD：`a05b28a`（已推送 `origin/fix/task-continuation-reliability`）；`0.5.25` 源码、测试、文档与 `trials/` 产物留在工作区未提交。
   - `0.5.25` 本轮新增/修改文件：
     - `apps/android/app/build.gradle.kts`（升至 `versionCode = 31`, `versionName = "0.5.25"`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/MemoryTaxonomy.kt`（新增：事实/偏好/目标/临时上下文分类、来源置信度、适用范围与删除/召回边界说明）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/LocalRetriever.kt`（新增：零费用本地可解释检索，中文 2/3-gram + ASCII 词元打分，排除历史区/日记/索引/归档/任务私有记录，支持主对话受控跨领域召回与独立任务严格单领域隔离）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/MemoryHub.kt`（新增：`MemoryManagementView` 统一记忆管理页，支持状态/类型筛选、确认/忽略/纠正/标记过期/撤销/打开文档及边界说明）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/MemoryMerge.kt`（新增 `## 已更新 / 历史记录`、`stripMemoryHistory`、`supersedeConflictingMemory`、`correctMemoryFact`、`archiveMemoryFact`，保持原 `appendMemoryFacts` 兼容）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/StateValidator.kt`、`ChatPlanCodec.kt`、`MemoryIntent.kt`、`LocalStore.kt`、`LocalRuntime.kt`、`LocalViewModel.kt`、`LibraryNavigation.kt`、`TodaySearch.kt`、`LocalApp.kt`（打通矛盾替换落盘与回执、CAS 手工纠正与标记过期、资料页首区「记忆管理」卡片入口、今日页直达按钮、归档弹窗边界说明与正文 active 检索）
     - `apps/android/app/src/androidTest/kotlin/ai/pa/android/local/MemoryTaxonomyAndSupersedeTest.kt`（新增 4 项）、`LocalRetrieverTest.kt`（新增 3 项）、`UiVisualCaptureTest.kt`（补充「记忆管理」入口、边界说明与返回断言）
     - `docs/project-roadmap.md`（升至 `1.25` 并追加 `LOG-081`）、`docs/agent-handoff.md`、`docs/real-device-verification-handoff.md`

2. **0.5.25 构建、测试与产物（Android 17 `Medium_Phone_API_37.0`，1080×2400 / 420dpi，`emulator-5556`）**：
   - 30 类 175 项 UI 与基线组合回归：`OK (175 tests)`（145.284s），原始日志：[trials/r86-ui-0525.txt](../trials/r86-ui-0525.txt)。
   - `OfflineAssistantTest#testLocalStoreSelfTest`：`OK (1 test)`（23.724s）。
   - 6 项任务继续合成测试（配合 `python trials/r1-task-fixture.py` 9919 端口）：`OK (6 tests)`（34.742s），原始日志：[trials/r86-task-continuation-0525.txt](../trials/r86-task-continuation-0525.txt)。
   - 6 项记忆纠错合成测试（配合 `python trials/r1-memory-fixture.py` 9920 端口）：`OK (6 tests)`（56.728s），原始日志：[trials/r3-memory-correction-0525.txt](../trials/r3-memory-correction-0525.txt)。
   - APK 路径：`trials/personal-assistant-0.5.25-debug.apk`（`23,824,220` 字节，SHA-256 `6E59E8EEACA487E834AD00C7034EFBA798E9C9D43FFEF2688F0FB2C6A5BB2F05`）。

3. **后台进程与未决事项**：
   - 9919 与 9920 合成服务及临时模拟器 `emulator-5556` 均已关闭，无残留后台服务（注意本机另有一台外接/常驻设备 `127.0.0.1:16384`，执行 `adb` 时务必显式 `-s` 指定目标设备）。
   - **未完成 / 待验证**：真机覆盖安装 `0.5.25` 完成 R3 / G3 四项实测（资料页「记忆管理」入口与边界说明、矛盾偏好纠正移入历史区且不再污染模型回答、手工纠正与标记过期、跨领域问答召回与归档不召回）；R2 继续暂停待服务器备案完成。

---

#### 历史交回记录（0.5.24，2026-11-22）

2026-11-22 完成 CR-016 三项 R1 收口增强（`LOG-078`），交付 `0.5.24`（`versionCode 30`），用户真机 4 项验证全部通过（G1 通过，`LOG-079`），并提交检查点 `a05b28a` 推送至 `origin/fix/task-continuation-reliability`。

1. **Git 与工作区状态**：
   - 分支：`fix/task-continuation-reliability`，HEAD：`39796d2`（未新增 commit，未执行 push，保留全部未提交与未跟踪产物）。
   - `0.5.24` 本轮新增/修改文件：
     - `apps/android/app/build.gradle.kts`（升至 `versionCode = 30`, `versionName = "0.5.24"`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/TodoTimeResolver.kt`（新增确定性时间解析器，推算明确相对/显式时间为 `YYYY-MM-DD HH:mm` / `YYYY-MM-DD`，模糊表达返回空串）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/TaskRouting.kt`（新增 `needsExtendedBudget(title, prompt)`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/CloudModel.kt`（增加 `extendedTaskBudget`：常规云端任务 `8192`、长工作任务与续写 `16384`，官方 `api.deepseek.com` `deepseek-chat` 夹紧至 `8192`；保留单 POST 无自动重试与 `finish_reason=length` 失败语义）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/ChatPlanCodec.kt`、`ExecutionPolicy.kt`、`StateValidator.kt`、`TodoDocumentParser.kt`、`LocalStore.kt`、`LocalRuntime.kt`、`ChatEventPresentation.kt`、`TodayChrome.kt`、`LocalViewModel.kt`、`LocalApp.kt`（打通主对话 `schedules` 计划解析、本地持久化、结构化回执、`[◷]` 时钟角标及「查看定时」直达工作页「定时」与手工新建/删除；待办 `due_at` + 原文双存与今日页「修改时间」/实时推算预览）
     - `apps/android/app/src/androidTest/kotlin/ai/pa/android/local/TodoTimeResolverTest.kt`（新增 3 项）、`SchedulePlanTest.kt`（新增 2 项）、`LongTaskOutputTest.kt`（扩充至 3 项）、`ChatEventPresentationTest.kt`（保持 11 项并覆盖结构化定时回执）、`UiVisualCaptureTest.kt`（修复 1080×2400 高屏历史阅读溢出、覆盖 `[◷]` 角标展开收起及超长对话触控滚动回退）
     - `docs/project-roadmap.md`（升至 1.22 并追加 `LOG-078`）、`docs/agent-handoff.md`、`docs/real-device-verification-handoff.md`

2. **0.5.24 构建、测试与产物（Android 17 `Medium_Phone_API_37.0`，1080×2400 / 420dpi）**：
   - 28 类 168 项 UI 与基线组合回归：`OK (168 tests)`（104.589s），原始日志：[trials/r86-ui-0524.txt](../trials/r86-ui-0524.txt)。
   - `OfflineAssistantTest#testLocalStoreSelfTest`：`OK (1 test)`（7.229s）。
   - 6 项任务继续合成测试（配合 `python trials/r1-task-fixture.py` 9919 端口）：`OK (6 tests)`（30.042s），原始日志：[trials/r86-task-continuation-0524.txt](../trials/r86-task-continuation-0524.txt)。
   - APK 路径：`trials/personal-assistant-0.5.24-debug.apk`（`23,742,304` 字节，SHA-256 `8FAEBC017EE9F7FB8AC412F7C7AA35BCDD9CEAAABBD2BDCC59B85CEBA2815DFF`）。

3. **后台进程与未决事项**：
   - 9919 合成服务已停止；测后关闭临时模拟器，无残留后台服务。
   - **未完成 / 待验证**：真机覆盖安装 `0.5.24` 抽查主对话定时任务 `[◷]`、待办原文+推算日期与手工编辑、真实模型四周学习计划完整交付（G1）；通过后按 CR-016 直入 R3；R2 继续暂停待服务器备案完成。

---

#### 历史交回记录（0.5.23，2026-11-21）

2026-11-21 补充实机验证交接文档 `docs/real-device-verification-handoff.md`，明确 0.5.23 覆盖安装、数据保留、对话角标与展开卡片、资料/待办/独立任务/定时任务、真实模型长任务和 G1 验收步骤。

2026-11-21 完成对话 UI 操作角标与展开卡片重设计（[dialog-ui-redesign-handoff.md](dialog-ui-redesign-handoff.md) / `LOG-074`），交付 `0.5.23`（`versionCode 29`），交回继续 R1 真机验证。

1. **Git 与工作区状态**：
   - 分支：`fix/task-continuation-reliability`，HEAD：`39796d2`（未新增 commit，未执行 push，保留全部未提交与未跟踪产物）。
   - `0.5.23` 本轮修改文件：
     - `apps/android/app/build.gradle.kts`（升至 `versionCode = 29`, `versionName = "0.5.23"`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/ChatEventPresentation.kt`（新增 `projectChatDisplayItems` / `displayIndexForRawEvent`，支持同轮多事件归属、混合回执拆分为资料/待办角标、同轮任务创建与状态合并为单一 `[▣]` 角标、跨轮延迟完成卡保持独立，以及任务标题/状态/原因拆分去重）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/TodayChrome.kt`（移除固定 `offset(y = (-92).dp)` 与气泡内嵌套卡片；实现 6 类自绘 `Canvas` 矢量微图标 `OperationVectorIcon` 与 `AttachedCategoryBadge`、气泡下方同宽左对齐 `AnimatedVisibility` 展开卡片 `AttachedOperationCard`，并恢复 `onOpenTask` 参数顺序兼容 `ReaderLayoutTest`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/LocalApp.kt`（接入 `projectChatDisplayItems` 与搜索索引映射、展开底条自动露出、`snapshotFlow { chatViewportHeight }.conflate()` + `withFrameNanos` 键盘动画滚动竞态保护及 `Chat` 级展开状态作用域）
     - `apps/android/app/src/androidTest/kotlin/ai/pa/android/local/ChatEventPresentationTest.kt`（扩充至 11 项单测）
     - `apps/android/app/src/androidTest/kotlin/ai/pa/android/local/UiVisualCaptureTest.kt`（覆盖收起/展开、去重断言、多角标独立展开、键盘收放/4 行增高/历史阅读保位、`320 dp + 1.3x` 对话收起与展开及工作/任务/今日/资料/日记全回归，并修复 Android 14 `AccessibilityNodeInfo.refresh()` 刷新校验）
     - `docs/dialog-ui-redesign-handoff.md`、`docs/project-roadmap.md`（升至 1.19 并新增 `LOG-074`）、`docs/agent-handoff.md`

2. **0.5.23 实测截图位置（18 张，模拟器 `emulator-5558` 720x1280 / 320dpi）**：
   - 对话收起/展开核心对照：`trials/ui-0523-chat-collapsed.png`、`ui-0523-chat-expanded.png`
   - 多角标（1 行回复 + 资料 `[▤]` + 待办 `[✓]`）独立开关：`trials/ui-0523-chat-multi-collapsed.png`、`ui-0523-chat-multi-expanded.png`
   - 键盘贴底、4 行增高、收起复原与历史阅读保位：`trials/ui-0523-chat-keyboard.png`、`ui-0523-chat-multiline.png`、`ui-0523-chat-after-ime.png`、`ui-0523-chat-history-ime.png`
   - 真实 `320 dp (640 px) + 1.3x` 对话收起与展开：`trials/ui-0523-small-chat-collapsed.png`、`ui-0523-small-chat-expanded.png`
   - 超长聊天末尾与 `320 dp + 1.3x` 任务/工作/其余底栏复检：`trials/ui-0523-chat-long-tail.png`、`ui-0523-small-work-list.png`、`ui-0523-small-task-top.png`、`ui-0523-small-task-keyboard.png`、`ui-0523-small-task-end.png`、`ui-0523-today.png`、`ui-0523-library.png`、`ui-0523-diary.png`

3. **0.5.23 构建、测试与产物**：
   - 161 项 UI 与基线组合回归：`OK (161 tests)`（87.273s），原始日志：[trials/r86-ui-0523.txt](../trials/r86-ui-0523.txt)。
   - 6 项任务继续合成测试（配合 `python trials/r1-task-fixture.py` 9919 端口）：`OK (6 tests)`（32.857s），原始日志：[trials/r86-task-continuation-0523.txt](../trials/r86-task-continuation-0523.txt)。
   - APK 路径：`trials/personal-assistant-0.5.23-debug.apk`（24,470,491 字节，SHA-256 `5DF40C893B2F4BDDC4B8F02C432152BA89247DA2207C8F22997F6FF0C176FEAB`）。

4. **后台进程与未决事项**：
   - 9919 合成服务、模拟器 `emulator-5558` 及 `adb` 5044 守护进程均已停止；当前无后台任务运行。
   - **未完成 / 待验证**：
     - 真机覆盖安装 `0.5.23`，目视核对收起/展开手感、真实输入法高度变化及长文滚动体验。
     - 真实模型长任务验收（打开原有四周 Python 学习计划任务直接重试，核对第 1～4 周全文、聊天完成卡与路由修正）与 G1 仍待真机确认。
     - 独立恢复验收包（`-PrestoreAcceptance=true`）与 `OfflineAssistantTest` 未在本轮重新运行；R2 按 CR-014 保持暂停。

---

#### 历史交回记录（0.5.22，2026-11-19）

2026-11-19 完成 0.5.21 独立验收返修（R8.6 / CR-015），交付 `0.5.22`（`versionCode 28`），交回继续 R1 真机验证。

1. **Git 与工作区状态**：
   - 分支：`fix/task-continuation-reliability`，HEAD：`39796d2`（未新增 commit，未执行 push，保留全部未提交与未跟踪产物）。
   - `0.5.22` 本轮修改文件：
     - `apps/android/app/build.gradle.kts`（升至 `versionCode = 28`, `versionName = "0.5.22"`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/ChatViewport.kt`（新增 `lastViewportHeight` 与 `onViewportHeightChanged(height, count)`，仅在 `initialized && count > 0 && followingLatest` 时随视口高度变化返回尾条索引，阅读旧消息时返回 `null`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/TodayChrome.kt`（`TodayDock` 检测 `WindowInsets.ime.getBottom(LocalDensity.current) > 0`，在 `imeOpen && showComposer` 时收紧五底栏为 `32.dp` 横排图标+文字胶囊样式，保留全部 5 个 `Role.Tab`）
     - `apps/android/app/src/main/kotlin/ai/pa/android/local/LocalApp.kt`（对话列表挂载 `Modifier.onSizeChanged`、`LaunchedEffect(chatViewportHeight)`、`scrollChatToBottom`、`programmaticChatScroll` 防误判与键盘态有消息时收起未配置提示卡；工作列表与任务详情改用中文领域标签+状态徽章分离、`FlowRow`、次级折叠卡内展示 `执行类型：<类型>（kind · domain）` 与底部单行操作按钮 `maxLines = 1, softWrap = false`）
     - `apps/android/app/src/androidTest/kotlin/ai/pa/android/local/ChatViewportTest.kt`（新增 `testViewportHeightChangeKeepsTailOnlyWhileFollowingLatest`、`testViewportHeightChangePreservesReadingPositionWhenReadingHistory`，共 8 项通过）
     - `apps/android/app/src/androidTest/kotlin/ai/pa/android/local/UiVisualCaptureTest.kt`（P2-01 键盘收放/1→4 行输入/上滑历史保位验证、P2-02 自定义 `Layout` 强制 `640 px` = `320 dp @ 320 dpi` 配合 `Configuration.screenWidthDp = 320` 与 `fontScale = 1.3f` 并断言 `measuredRootWidthPx == 640`、P3-01 `assertVisibleInContentViewport` 屏幕边界可见性断言及超长气泡 `LONG_CHAT_TAIL_SENTINEL` / >140 字符代码行 `LONG_CODE_TAIL_SENTINEL`）
     - `docs/project-roadmap.md`（更新至 1.16 并追加 `LOG-056`）、`docs/agent-handoff.md`

2. **0.5.21 基础视觉规范摘要（沿用未改）**：
   - 背景：`TodayPalette.pageBrush`（`#D9E8F6 -> #EDF3F9 -> #F6F3EE` 柔和晨雾渐变）。
   - 卡片与气泡：纯白卡片 `#FFFFFF`（`1.dp` 描边 `#E1EAF3`，圆角 `16.dp`/`18.dp`）、次级折叠卡 `#F8FAFD`（描边 `#E4ECF4`）、用户气泡 `#DFEEFC`、执行记录条 `#F1F6FB`。
   - 字重字号：内置 `Noto Sans SC`，大标题 `24.sp` / `titleLarge` `19.sp` / `titleMedium` `16.sp` / 正文 `16.sp`（行高 `26.sp`）/ 辅助 `12.sp`；不用缩小字号换紧凑。
   - 状态色：`Success`（`#1E6B4B` / `#E6F5EE`）、`Running`（`#2B5F8F` / `#E5F0FA`）、`Warning`（`#945D14` / `#FDF3E3`）、`Danger`（`#B83232` / `#FCEBEB`）。

3. **0.5.22 实测截图位置（13 张，模拟器 `emulator-5556` 720x1280 / 320dpi）**：
   - P2-01 键盘与多行输入：`trials/ui-0522-chat-before-ime.png`、`ui-0522-chat-keyboard.png`、`ui-0522-chat-multiline.png`、`ui-0522-chat-after-ime.png`、`ui-0522-chat-history-ime.png`
   - P3-01 超长聊天末尾与正文末尾：`trials/ui-0522-chat-long-tail.png`、`ui-0522-small-task-end.png`
   - P2-02 真实 320 dp (`640 px`) + 1.3x 字体适配：`trials/ui-0522-small-work-list.png`、`ui-0522-small-task-top.png`、`ui-0522-small-task-keyboard.png`、`ui-0522-small-task-end.png`
   - 其余底栏一致性复检：`trials/ui-0522-today.png`、`ui-0522-library.png`、`ui-0522-diary.png`
   - 历史 0.5.21 前后对照：`trials/before-*.png`（8 张）与 `trials/ui-0521-*.png`（15 张）。

4. **0.5.22 构建、测试与产物**：
   - 构建命令（`apps/android`）：`gradle.bat :app:assembleDebug :app:assembleDebugAndroidTest '-Pr1Runner=ai.pa.android.local.R1TestRunner' --offline --console=plain`（`BUILD SUCCESSFUL`）。
   - 154 项 UI 与基线组合回归：`OK (154 tests)`（93.787s），原始日志：[trials/r86-ui-0522.txt](../trials/r86-ui-0522.txt)。
   - 6 项任务继续合成测试（配合 `python trials/r1-task-fixture.py` 9919 端口）：`OK (6 tests)`（35.311s），原始日志：[trials/r86-task-continuation-0522.txt](../trials/r86-task-continuation-0522.txt)。
   - APK 路径：`trials/personal-assistant-0.5.22-debug.apk`（23,676,764 字节，SHA-256 `DF80A9C37F123C449A68338164685D8B6154FF83612DA550F1E57F989F64A0B0`）。

5. **后台进程与未决事项**：
   - 9919 合成服务、模拟器 `emulator-5556` 及 `adb` 5044 守护进程均已停止；当前无后台任务运行。模拟器上已安装 0.5.22 普通版与测试版。
   - **未完成 / 待验证**：
     - 真机覆盖安装 0.5.22，目视核对真实手机输入法高度变化（含分屏/悬浮键盘）、320 dp 窄屏及长文滚动体验。
     - 真实模型长任务验收（打开原有四周 Python 学习计划任务直接重试，核对第 1～4 周全文、聊天完成卡与路由修正）与 G1 仍待真机确认。
     - 在 320 dp + 1.3 倍字体工作列表卡片顶行，超宽徽章「已中断，等待确认重试」占用大部分宽度时，左侧「项目领域」会优雅省略为「项目…」，而进入任务详情顶部的 `FlowRow` 则可完整换行显示「已中断，等待确认重试」与「项目领域」。
     - 独立恢复验收包（`-PrestoreAcceptance=true`）与 `OfflineAssistantTest` 未在本轮重新运行；R2 按 CR-014 保持暂停。
