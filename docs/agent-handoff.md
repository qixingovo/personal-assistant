# 个人助理维护交接

> 快照日期：2026-11-25
>
> 当前工作项：`CR-040 / LOG-126`
>
> 当前开发版本：`0.10.5 / versionCode 66`（CR-040 明确非破坏性电脑需求零点击自动直发本机 `dsh` 并自动回传完成卡片；含 CR-039 + CR-038 + R6 同账号自动连接 + CR-036 + R5 + R2；**已发布至 `latest.json`** 并完成私有分支 Git 备份）
> 本文优先描述当前现场。早期路线、日志和旧 APK 仅作历史证据，不代表最新发布状态。

## 1. 接手后先看这里

批量待办重复提醒的代码修复已完成（26/26 回归通过），并已按用户要求**建立专属正式发布签名（RSA 4096）与标准 R8 Release 打包**。但经六组独立 Google Play Protect 云端对照实验，结论已清晰收敛：

- 第 1～2 组（`0.7.6 Debug`、`0.7.5 Debug`）：`POTENTIALLY_UNWANTED / generic_malware` → 排除 CR-026 代码。
- 第 3～4 组（`0.7.6 非调试`、`0.7.7 非调试`，均 `CN=Android Debug`）：`0.7.6` 单次 `SAFE`，`0.7.7` 再次 `POTENTIALLY_UNWANTED / generic_malware` → 证伪“仅去 `debuggable` 即可稳定通过”。
- 第 5 组（`0.7.7` 专属 RSA-4096 正式签名、未开 R8，通过系统 `Files` 全新安装）：19:56:24 仍返回 `POTENTIALLY_UNWANTED / generic_malware`。
- 第 6 组（`0.7.7` 专属 RSA-4096 正式签名 + R8 压缩 `19.8 MB`，通过系统 `Files` 全新安装）：20:01:22 仍返回 `POTENTIALLY_UNWANTED / generic_malware`。

**当前根因定位**：
- 已排除：CR-026 代码、`debuggable`、`CN=Android Debug` 证书、旧应用安装源、未开 R8 体积问题。
- 剩余核心因素：**零信誉的非商店侧载新证书** + 清单中叠加的高敏权限组合（`REQUEST_INSTALL_PACKAGES` + `SYSTEM_ALERT_WINDOW` + `RECEIVE_BOOT_COMPLETED` + `INTERNET` + `android:usesCleartextTraffic="true"` + `READ_MEDIA_IMAGES`）。
- R8 正式签名包已单独通过模拟器冷启动与主界面渲染冒烟（零崩溃，`pkgFlags` 无 `DEBUGGABLE`；该验证仅证明 R8 打包可用，不代表 Play Protect 通过）。

全程未点击 `Install anyway`，未关闭 Play Protect，未改动服务器 `latest.json` 或用户真机。

### 当前发布与证书状态

- **专属正式签名证书（妥善备份、切勿提交 Git）**：
  - 文件：`C:\Users\Lenovo\.pa-release\personal-assistant-release.jks`（仓库外）
  - 凭据：`apps/android/keystore.properties`（已被 `.gitignore:26` 忽略）
  - 主题：`CN=Personal Assistant, OU=Android, O=Qixing, L=Shanghai, ST=Shanghai, C=CN`（RSA 4096，v2+v3）
  - 证书 SHA-256：`81c5d9a67cce60ffc8a5ea6329d299659d3148225154cecf9b214c0fe71da785`
- 默认清单 `latest.json` **已发布切换为 `0.10.5 / versionCode 66`**（`https://photo.qixingovo.cn/app-updates/personal-assistant/personal-assistant-0.10.5.apk`，大小 `19,844,247` 字节，SHA-256 `39bac54b7b14eb41c7a22f6fb7e1aa48f06eea96d3ffa15f0b2d1d7cdce7d350`，实时 HTTPS 与服务器 `sha256sum` 已核对一致，见 `trials/cr040-0105-publish.txt`、`trials/cr040-0105-https.txt`）。
- 与 `0.7.7`～`0.10.4` 沿用同一把 `CN=Personal Assistant` RSA-4096 正式签名证书，用户真机可直接应用内覆盖升级至 `0.10.5` 并保留本地数据。等待用户真机实测反馈（G2 / G5 / G6）。
- 模拟器 `emulator-5554` 当前安装的是用于 R8 冷启动冒烟的 `0.7.7 / 52` R8 正式签名版（非 Debug），无遗留测试包或临时诊断脚本。

## 2. 下一步建议与授权边界

等待用户根据自身真机环境（国行无 GMS 还是带 GMS）选择下一步：

1. **路径 A（国行自用直接落地正式签名）**：若用户真机不走 Google Play Protect，先在真机导出资料备份并妥善备份 `C:\Users\Lenovo\.pa-release\personal-assistant-release.jks` 与 `apps/android/keystore.properties`，再在真机实装 `personal-assistant-0.7.7-release-r8.apk` 验证国产 ROM 实际表现与 G5 复测；确认无问题后再切服务器更新通道至正式签名版（后续永久可覆盖升级）。
2. **路径 B（如果仍希望攻克 Google Play Protect 过审）**：向 Google Play Protect 提交正式签名包误报申诉（App Verification Appeal），或评估收敛清单中与通用木马特征重合最高的项（如 `android:usesCleartextTraffic="true"` 改为仅允许本机/局域网的 `network_security_config.xml`，或在实验副本中检验 `REQUEST_INSTALL_PACKAGES` / `SYSTEM_ALERT_WINDOW` 的影响）。
3. **路径 C（不换签继续用旧调试签名覆盖）**：暂不迁移真机签名，仅用现有证书继续开发，但长期仍存在换电脑丢 `debug.keystore` 与误报风险。

未获明确同意前，不要：

- 上传 `0.7.7`、覆盖 `personal-assistant-0.7.6.apk` 或修改 `latest.json`。
- 点击或指导用户点击 `Install anyway`，或关闭 Play Protect。
- 卸载用户真机应用或清空真机数据，或将 `.jks` / `keystore.properties` 提交到 Git 或上传服务器。
- 用 ADB 安装成功冒充 Play Protect 通过；把模拟器结果写成用户真机结果。

## 3. CR-026 已完成内容

用户在 `0.7.5` 真机一次保存“完成金工图纸设计、完成离散数学作业、完成计算机网络作业、豆包额度使用”4 项待办后，处理记录中“你希望提前多久提醒？”重复 4 次。

根因位于 `LocalRuntime.commitPlan()`：保存循环为每个 `createdTodoId` 都追加相同提醒回执。

当前修复：

- 新增 `TodoReceipts.kt`，只做展示层格式化。
- 相同事项时间的多项待办合并为一条“待办已保存 N 项”摘要；不同时间仍逐项显示。
- 相同提醒状态去重。
- 多项待办改为提示在今日页逐项补充提醒提前量，不再保留有歧义的统一聊天追问。
- 单项待办文案和聊天提前量回复不变。
- 不合并待办实体、ID 或调度；4 项待办仍是 4 条独立记录。

最终回归 **26/26 通过**，证据：`trials/cr026-final-tests.txt`。首轮 `cr026-target-tests.txt` 为 24/24，早于最后一次多项聊天指引边界调整，最终结论以 26 项日志为准。

## 4. 当前源码与工作区

项目根目录：

```text
C:\Users\Lenovo\Desktop\personal agent
```

Git：

- 分支：`fix/task-continuation-reliability`
- 私有仓库：`qixingovo/personal-assistant`，不要改变可见性。
- 最新 HEAD：`54f9e22c916e291a7bd4e1db3ff613fd7d733c33`，已推送，记录 0.7.5 验证检查点。
- 功能检查点：`4c391c3bed589f417e2bf4c76de917ba93b89cb9`，包含 CR-021～CR-025 源码、测试和发布脚本。
- `main` 未动。

CR-026 源码、测试与路线文档目前**未 commit、未 push**。交接前核对的现场状态：

```text
 M apps/android/app/build.gradle.kts
 M apps/android/app/src/main/kotlin/ai/pa/android/local/LocalRuntime.kt
 M docs/agent-handoff.md
 M docs/project-roadmap.md
 M docs/real-device-verification-handoff.md
?? apps/android/app/src/androidTest/kotlin/ai/pa/android/local/TodoReceiptsTest.kt
?? apps/android/app/src/main/kotlin/ai/pa/android/local/TodoReceipts.kt
```

接手时重新执行 `git status`，不要机械复用上述列表。不要 `reset --hard`、`clean`、删除未跟踪文件或用旧版覆盖当前源码。

`docs/project-roadmap.md`（v1.48 / `LOG-103` & `LOG-104`）、`docs/real-device-verification-handoff.md` 与 `trials/cr026-protect-root-cause.txt` 均已与本文及实时 `latest.json`（`0.7.5 / 50`）同步。

## 5. APK、证书与扫描证据

共同信息：

- 包名：`ai.pa.android.cowork`
- namespace：`ai.pa.android`
- MainActivity：`ai.pa.android.cowork/ai.pa.android.MainActivity`
- minSdk 26，targetSdk 36
- 三版签名证书 SHA-256 均为 `96309469d3efc111e697ace0cf9edc18a38d4562b74900bdde2b1d878efc8764`
- `REQUEST_INSTALL_PACKAGES` 从 0.7.5 已存在，不是 0.7.6 新增。
- `SYSTEM_ALERT_WINDOW` 被提醒悬浮窗实际使用，不能当作无引用权限删除。
- 0.7.5 与 0.7.6 权限集合相同，证据：`trials/cr026-protect-comparison.txt`。

### 0.7.5 Debug

```text
versionCode: 50
size: 33,455,828 bytes
SHA-256: 18E368A090F9031A3D5D32A367A8C271EAAA0BD015F98E3F0DBC3510F17D594D
path: trials/personal-assistant-0.7.5-debug.apk
```

独立扫描日志：`trials/protect-075-logcat.txt`。结果：`POTENTIALLY_UNWANTED / generic_malware`。结果页：`trials/protect-075-result.png`。

### 0.7.6 Debug

```text
versionCode: 51
size: 34,813,252 bytes
SHA-256: 35581320E25EE714D4A813E1E557DB0198C929C066E3861DEB84CC05A9ED4491
path: trials/personal-assistant-0.7.6-debug.apk
```

扫描日志：`trials/cr026-logcat.txt`。拦截页：`cr026-scan-later.xml`，通用详情：`cr026-protect-details.xml`。

### 0.7.6 非调试诊断候选

```text
versionCode: 51
size: 28,518,339 bytes
SHA-256: 27D16487F775117FE6CE207D98193117FF61D32A25FDCF756DA817A59906773E
path: trials/personal-assistant-0.7.6-nondebug-test.apk
```

- `aapt` 无 `application-debuggable`。
- 云端结果：`SAFE`，见 `trials/protect-nondebug-logcat.txt`。
- 安全页：`trials/protect-nondebug-result.png`。
- 正常安装完成页：`trials/protect-nondebug-after-install-click.png`。
- 安装后版本、非 Debug flags 与 MainActivity resumed：`trials/protect-nondebug-install.txt`。
- 构建与签名信息：`trials/protect-nondebug-apk.txt`。
- 汇总报告：`trials/cr026-protect-root-cause.txt`。

该候选只用于证明构建形态差异，**不要原样覆盖服务器同名版本**。

### 0.7.7 非调试候选（未通过 Play Protect，未发布）

```text
versionCode: 52
size: 28,518,339 bytes
SHA-256: 3E294B06B635B049A6426EFE08BB1EA8FB6939F6DC1704316DA209B179B5F1BC
path: trials/personal-assistant-0.7.7-nondebug.apk
```

- `aapt`：`DEBUGGABLE=False`（无 `application-debuggable`），v2+v3 签名通过，同 `CN=Android Debug` 证书（`96309469d3efc111e697ace0cf9edc18a38d4562b74900bdde2b1d878efc8764`）。
- 26 项 CR-026 定向与界面回归：`OK (26 tests)`（89.047s），证据：`trials/cr026-077-tests.txt`。
- 与 `0.7.6` 非调试候选逐条目比对：体积相同、权限/代码/签名完全相同，仅版本 51→52（`AndroidManifest.xml`、`BuildConfig`、`baseline.prof`、`META-INF`）。
- 云端结果（19:44:35）：`POTENTIALLY_UNWANTED / generic_malware`（`upload: true`），系统拦截页 `Harmful app blocked`，未点击 `Install anyway`。
- 证据：`trials/cr026-077-nondebug-apk.txt`、`trials/protect-077-logcat.txt`、`trials/protect-077-prompt.png`、`trials/protect-077-result.png`、`trials/cr026-protect-root-cause.txt`。

## 6. 应用内更新通道

架构与发布脚本见 `docs/update-channel.md`，但“当前通道发布 Debug 包”的描述需要结合本次结论理解：后续推荐非调试构建。

- 清单：`https://photo.qixingovo.cn/app-updates/personal-assistant/latest.json`
- 服务器目录：`/var/www/photo-manager/app-updates/personal-assistant/`
- SSH 别名：`ecs`
- 发布脚本：`apps/android/publish-update.ps1`
- 默认脚本读取 Debug APK；正式发布非调试候选时必须显式传 `-ApkPath`，或先经用户同意调整脚本默认行为。
- 发布顺序：APK 先上传，清单最后切换；同名文件默认拒绝覆盖。
- 更新 URL 信任范围固定为 HTTPS、`photo.qixingovo.cn`、`/app-updates/personal-assistant/` 前缀，不是任意 URL 更新器。

手机端已经实现：

- “设置 → 应用与更新”手动检查，不后台自动检查或自动下载。
- 版本说明、下载进度、精确大小和 SHA-256 校验。
- HTTP Range 断点续传、`.part` 缓存、最多三次有限重试。
- FileProvider 仅共享 `cache/updates/`，只读授权。
- 未授权“安装未知应用”时只引导系统设置，不静默安装。

0.7.5 验证：更新与真实下载 6/6、既有界面 2/2、应用进程打开系统安装页 1/1。0.7.6 Debug 的应用内实验也已完成“发现版本 → 下载 → 哈希校验 → 系统安装页”，失败点仅在其后的 Play Protect 判定。

## 7. 仍需保留的 CR-021～CR-025 功能

- 方案 B 全屏统一附件选择器，每次最多 6 项/6 图。
- 个人与获奖资料形成待确认候选，逐项确认后入库；归属陈述自动进入提取，总结和疑问保持只读。
- 获奖佐证默认折叠，支持独立展开、查看和导出；专用索引不再混杂原始附件 ID。
- DOCX 只填写副本，不覆盖原件；模型只映射字段 ID，不接收个人字段值。
- 输入区左滑为下一条待发消息选择待办、个人资料、获奖或 Word 状态；发送后复位，不影响后续普通聊天。
- 待办状态目前仅文字可发送；Word 状态必须单独选择 DOCX。
- 附件问答仍是独立只读纯文本通道，不因附件内容写记忆、待办、任务或外部系统。
- Wiki 索引只保存链接，待办 Markdown 原文仍是唯一事实来源。
- 提前量只绑定当前对话最近创建且唯一的未完成事项；无关联或多候选不猜测。
- 云备份继续暂停；恢复验收入口仍属于独立 `restoretest` 构建，不要开放到普通版。

历史测试与功能细节可从 Git 检查点和旧版交接记录继续追溯，不要把旧版本统计当成本轮新增验证。

## 8. 构建、设备与测试环境

构建工具：

```text
JDK: C:\Program Files\Eclipse Adoptium\jdk-17.0.19.10-hotspot
Gradle: C:\Users\Lenovo\.gradle\wrapper\dists\gradle-8.14.3-all\10utluxaxniiv4wxiphsi49nj\gradle-8.14.3\bin\gradle.bat
ADB: C:\Users\Lenovo\AppData\Local\Android\Sdk\platform-tools\adb.exe
AAPT/apksigner: C:\Users\Lenovo\AppData\Local\Android\Sdk\build-tools\36.1.0\
```

- 构建使用 JDK 17；Android Studio 的 JBR 25 曾导致构建失败。
- 模拟器：`Pixel_10(AVD) - 17`，最近 serial 为 `emulator-5554`。
- 每次 ADB 操作显式使用 `-s emulator-5554`，接手先执行 `adb devices -l`，不要假定设备仍在线。
- 不要清空应用数据；用户真机数据从未用于本次诊断。
- 测试检查实际 `OK (N tests)`，不能只看命令退出码。
- 真实模型模式可能计费，必须显式选择，不要无选择运行会访问真实模型的验收入口。
- 当前没有遗留诊断后台任务；临时 `ProtectCandidateInstallTest.kt` 已删除，模拟器测试包 `ai.pa.android.cowork.test` 已卸载。

## 9. 真机验收待办

真实设备 G5 尚未完成，至少包括：

1. 6 图附件、资料提取和待确认入库。
2. 获奖佐证折叠、展开、查看与导出。
3. 输入区左滑状态选择和发送后复位。
4. 真实 DOCX 副本填写与原件保护。
5. 应用内检查、下载、安装和升级后的数据保留。
6. CR-026 批量待办回执：4 项待办只显示一条摘要，提醒追问不再重复；逐项设置提醒仍正常。

当前所有 Play Protect 结论均来自模拟器的真实系统安装器和 Google 云端判定，不是用户真机验收。用户真机仍停留在 0.7.5。

## 10. 推荐接手顺序

1. 阅读本文、`docs/project-roadmap.md`（控制台与 `LOG-103` / `LOG-104`）、`docs/update-channel.md` 和 `trials/cr026-protect-root-cause.txt`。
2. 执行 `git status`，核对当前源码和文档改动，保留所有未提交工作。
3. 实时请求 `latest.json`，确认服务器默认清单仍为 `0.7.5 / versionCode 50`（未发布 `0.7.7`）。
4. 向用户确认解决 Play Protect 拦截的下一步路径（方案 A：用独立正式发布证书在模拟器做对照验证并规划真机备份迁移；方案 B：单变量排查 R8 / 高敏权限信号；方案 C：评估申诉或暂缓应用内分发）。
5. 仅在用户明确授权并经真实 Play Protect 稳定放行后，再验证完整应用内升级与是否切换 `latest.json`。
6. 每次推进后同步 `project-roadmap.md`、`real-device-verification-handoff.md` 与本文，严格区分本地候选、服务器默认版本、模拟器证据和用户真机结果。
