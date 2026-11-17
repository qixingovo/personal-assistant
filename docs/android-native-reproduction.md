# 安卓端原生复现记录（apps/android）

> 结论先行：**已按 Today 观感用原生 Kotlin + Compose 复现四 tab 界面，能编译出 APK（10.98 MB）**。
> 运行时未验证（本机无 AVD / 无系统镜像 / 无连接真机）。配色与像素级样式为推断，非反编译实测。

## 一、背景与选择

- 用户原始问题：「安卓端呢照做了嘛？」此前答复：安卓 = 同一个 PWA，没有原生 APK。
- 用户明确指示：「我要让你借鉴 today 的安卓端，复现它」→ 本方案改为**原生 Kotlin + Jetpack Compose** 复现。
- 技术栈：AGP 8.13.0 + Kotlin 2.2.20 + Compose BOM 2025.09.00 + SDK 36（minSdk 26）+ OkHttp 4.12 + kotlinx-serialization。

## 二、反编译证据边界（必须先说清）

| 证据 | 状态 |
|---|---|
| res/values-zh-rCN/strings.xml 1147 条 | ✅ 实测，UI 文案全部来自这里 |
| drawable-xxhdpi 423 个图标 | ✅ 实测，功能结构由此反推 |
| Compose 布局/配色 | ❌ **拿不到** —— MainActivity 是 `defpackage.p92` 混淆类，UI 代码全在 10091 个混淆文件里，无 R8 mapping，读不出布局 |
| res/values/colors.xml | ❌ 只有 AndroidX 默认值，无业务色 |

**结论：结构、层级、文案照实测走；配色和像素级样式按产品观感定，标注为推断。**

图标文件名（未混淆）暴露的 Today 功能结构，已用于指导本端 tab 划分：
- `ic_brief_card_*`（5 个）：卡片动作 = 反馈/历史/编辑/每日重复/不感兴趣
- `ic_scene_*`（13 个）：career/coding/content/family/files/finance/health/learning/schedule/shopping/travel/work/default
- `ic_usage_*`（8 个）：chat/cloud_computer/daily_brief/memory_updates/proactive/scheduled_tasks/tasks/generic
- `page_state_*`（7 个）：空态/网络错误/无搜索结果/警告插画
- `icon_toolcall_*`（30 个）：聊天中工具调用状态图标
- `icon_task_preview_*`（~250 个）：任务预览图标库

## 三、已实现（apps/android）

```
apps/android/
├── settings.gradle.kts          # google() + 腾讯镜像兜底 + mavenCentral
├── build.gradle.kts             # AGP 8.13 + KGP 2.2.20 + compose plugin
├── gradle.properties
├── local.properties             # sdk.dir 指向本机 SDK
└── app/
    ├── build.gradle.kts         # Compose BOM + OkHttp + serialization
    └── src/main/
        ├── AndroidManifest.xml  # INTERNET + cleartext(内网 http)
        ├── res/values/          # strings/themes/colors
        ├── res/mipmap-anydpi/   # 自适应图标（暖白底+琥珀圆点）
        └── kotlin/ai/pa/android/
            ├── MainActivity.kt        # 配对门 + 主脚手架
            ├── data/
            │   ├── Models.kt          # 信封/卡片/聊天/记忆/SSE 事件
            │   ├── TokenStore.kt      # SharedPreferences 存 token
            │   └── PaClient.kt        # OkHttp + Bearer + SSE 手写解析
            └── ui/
                ├── theme/PaTheme.kt   # PaColors/PaDimens/PaText（与 web @theme 一致）
                ├── PairScreen.kt      # 6 位配对码输入
                ├── MainScaffold.kt    # 顶部问候 + 底部 4 tab
                ├── TodayScreen.kt     # 卡片流：widget/client/navigation 三种卡
                ├── ChatScreen.kt      # 用户近黑气泡 + assistant 无气泡 + SSE 流式
                ├── MemoryScreen.kt    # 记忆列表 + 搜索（server 无编辑路由）
                └── ConnectorsScreen.kt# 空态（server 无 /api/connectors）
```

### 数据契约（对齐 packages/contract + server 真实路由）

| 功能 | 路由 | 说明 |
|---|---|---|
| 配对 | POST /api/auth/verify | 6 位码 → {token, expiresAt}，存 SharedPreferences |
| 今日 | GET /api/today-pages/v2/batches | data 直接是 BriefBatch[]，第一条即今日 |
| 聊天 | POST /api/chat/send | 统一信封返回 SendMessageResponse |
| 聊天流 | POST /api/chat/stream | SSE：textDelta/toolCall/taskState/done/error 手写解析 |
| 记忆 | GET /api/memory/targets | 列表展示 |
| 记忆检索 | GET /api/memory/search?q= | 中文 2-gram |

**对齐过程中发现的 server 缺口（未实现）**：
- 记忆没有「读快照 / 提交编辑」路由（web 的编辑在安卓端无从调用）
- 连接应用没有 /api/connectors 路由 → 安卓端渲染空态

## 四、未实现 / 未验证（诚实清单）

- ❌ **运行时未验证**：本机无 AVD、无系统镜像、无连接真机，APK 只过编译不过运行
- ❌ 记忆编辑：server 无路由
- ❌ 连接应用列表：server 无路由
- ❌ 真逐字流式：SSE 已接 textDelta，但 mock LLM 是 chunkSize=2 推送，非 token 级
- ❌ 离线缓存 / 通知：未做
- ⚠️ 配色与像素样式：**推断**（反编译拿不到，已标注）

## 五、构建方式

```powershell
# 本机（无 wrapper，直接用缓存 gradle）
cd apps/android
& "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.14.3-all\<hash>\gradle-8.14.3\bin\gradle.bat" :app:assembleDebug

# 产物
apps/android/app/build/outputs/apk/debug/app-debug.apk (10.98 MB)

# 装机验证（有真机时）
adb install app-debug.apk
```

注意：
- 无 gradle wrapper（生成 wrapper 需要访问 services.gradle.org 的 distribution zip，本机被阻；本地构建不受影响）
- 首次构建需联网拉 Compose 依赖（dl.google.com 可用；腾讯镜像兜底）
- 模拟器访问宿主机默认 `10.0.2.2:8787`，真机需在配对页改电脑局域网 IP（当前 TokenStore.DEFAULT_BASE_URL 是 10.0.2.2，真机部署需改）

## 六、下一步建议

1. 装一个系统镜像（`sdkmanager "system-images;android-36;google_apis;x86_64"`）或连真机 → 运行时验证
2. server 补记忆编辑路由 → 安卓端接编辑 UI（对齐 web MemoriesView）
3. server 补 /api/connectors → 安卓端接连接应用列表
4. 真机部署需把 DEFAULT_BASE_URL 换成电脑局域网 IP（或做成配对页可编辑）
