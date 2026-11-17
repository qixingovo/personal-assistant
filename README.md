# Personal Assistant

安卓个人助理项目。当前产品基线为 **0.5.14（versionCode 20）**。
默认入口是唯一主助理的对话页，另有今日、工作、资料和日记。
资料、记忆、待办与日记保存在手机；模型推理由用户配置的云端服务提供。

## 项目状态

[项目路线](docs/project-roadmap.md)是唯一推进依据，包含已确认需求、阶段、变更与验证记录。
当前主阶段为 R1：真实模型闭环与可靠性。
构建成功、模拟器测试和真机验收分别记录，不互相替代。

- [0.5.14 版本说明](docs/android-0.5.14-release.md)
- [版本管理规则](docs/version-control.md)
- [安卓使用说明](docs/android-assistant-0.3.md)（历史版本，具体能力以主路线为准）

## 目录

- `apps/android`：原生 Kotlin / Compose 安卓应用，当前产品入口。
- `apps/cli`、`packages`：已有 TypeScript 模块、电脑端及早期界面。
- `apps/cowork`：CowAgent 试用适配；依赖本地试用环境，并非独立完整上游副本。
- `docs`：路线、设计、版本说明及验证记录。
- `trials`：仅跟踪审阅过的合成测试脚本与当前版本的少量验证证据。

历史文档可能引用本机试验数据、旧 APK 或第三方检出目录。
这些引用保留用于说明来源，相关文件不一定包含在仓库中。

## 构建

安卓需要 JDK 17、Android SDK 36 和 Gradle 8.14.3。
当前仓库未包含 Gradle Wrapper，先自行安装对应 Gradle。
配置 `ANDROID_HOME`，或在本机创建不入库的 `local.properties`。

```powershell
# 在 apps/android 下运行
gradle :app:assembleDebug
# 编译隔离测试 APK
gradle :app:assembleDebugAndroidTest -Pr1Runner=ai.pa.android.local.R1TestRunner
```

TypeScript 工作区需要 Node.js >=22.5 和 pnpm：

```powershell
pnpm install --frozen-lockfile
pnpm test
pnpm typecheck
```

以上为构建/测试入口，不代表本次版本管理操作已重跑所有测试。

## 数据与许可

模型凭据在设备本地录入。仓库排除个人数据、签名材料、依赖缓存和构建产物。
内置 Noto Sans SC 字体，许可见[字体许可](apps/android/app/src/main/assets/licenses/noto-sans-sc-OFL.txt)。
其他参考项目与资源保持各自许可；本仓库暂未声明统一开源许可，并保持私有。
