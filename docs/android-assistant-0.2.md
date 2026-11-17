# 安卓个人助理 0.2

## 安装包

安装文件：`apps/android/app/build/outputs/apk/debug/personal-assistant-0.2.0-debug.apk`。

- 应用名称：个人助理。
- 包名：`ai.pa.android.cowork`，与旧版 `ai.pa.android` 分开安装。
- 系统要求：Android 8.0 及以上。
- 版本：0.2.0，调试签名，供本地试用。
- 文件大小：11,790,677 字节。
- SHA-256：`D26DED63155E6A01EA288EFDF0919D8D3DF219C784599BFF03AD7668137EA0F8`。

## 首页和功能

这次交付原生 Kotlin / Compose 安卓页面，不是 WebView 包装。

启动默认进入“对话”。底部为“对话、今日、工作、资料”。

- 对话：唯一主助理会话，文字发送、回复、工具状态、停止和待核对恢复。
- 今日：已有任务概览。日历和手机行为尚未接入，不展示虚构安排。
- 工作：独立任务列表、创建草稿、运行、停止、补充继续及输出文本查看。
- 资料：读取 Markdown、编辑及版本校验保存。手机端新建资料入口尚未提供。
- 连接设置：电脑地址与可选连接令牌，保存在本机独立偏好中。

主对话复用 CowAgent 的默认助理及记忆。工作任务拥有独立会话、记忆路径和输出目录。

主对话尚未接通自动创建工作台任务的工具。当前需要在“工作”里显式创建并行任务。专业 Coding Runner、Git worktree 和操作系统级隔离仍待实现。

## 手机连接电脑

### 同一 Wi-Fi

电脑需保持开机，手机和电脑连接同一局域网。

电脑上分别运行三个入口。已运行的进程无需重复启动。

```powershell
& .\trials\start-cowagent.ps1
```

```powershell
& .\apps\cowork\start.ps1
```

```powershell
& .\apps\cowork\start-mobile.ps1
```

在电脑浏览器打开 http://127.0.0.1:9900/connect。

页面列出候选电脑地址。选择 Windows 当前 Wi-Fi 网卡的 IPv4 地址，例如 `http://192.168.1.8:9901`。虚拟网卡、WSL 地址通常不适合手机连接。

点击“显示连接令牌”，在安卓 App 右上角“连接设置”中填写地址和令牌。此令牌只用于手机连接，与模型 API Key 不同。请勿把令牌截图或发给其他人。

手机入口使用 TCP 9901，检查令牌后转发到本机 9900。CowAgent 原版 9899 保持仅本机监听。没有自动修改 Windows 防火墙。若私人网络阻止连接，需要仅对私人网络放行 9901。

本版局域网 HTTP 传输没有加密，适合可信 Wi-Fi 试用。跨公网连接应先接入 HTTPS 或私网隧道；本次没有开放公网服务。

### 模拟器和 USB 调试

默认地址为 `http://10.0.2.2:9900`，供标准 Android 模拟器使用，不填令牌。

已使用 ADB reverse 的设备也可以填 `http://127.0.0.1:9900`：

```powershell
adb reverse tcp:9900 tcp:9900
```

普通真机的 `127.0.0.1` 指手机自身。除非配置上述 USB 转发，否则应填写电脑地址。

## 验证记录

日期：2026 年 11 月 17 日，上海时区。

- 使用现有 Gradle 8.14.3 和缓存依赖离线构建，`assembleDebug` 成功。
- 最终 APK 成功安装到 Android 14 模拟器。
- 启动默认进入主对话，底部四导航可见。
- 从原生 App 输入并发送合成消息，后端保存该用户消息，并返回 `ANDROID_READY_527`。
- 重新启动最终版本后，主对话及回复保持可见。
- 原生工作列表、编程任务详情与 Markdown 编辑器打开成功。
- 电脑后端和手机网关共 27 项回归测试通过。
- 主对话真实模型接口测试通过，主对话未混入工作任务列表。
- 手机网关本机验证通过：无令牌请求被拦截，有效令牌读取健康状态和对话成功，连接令牌接口未对外转发。
- Web 端也恢复默认对话主页，并通过真实 Chrome 检查。

真机检测按用户之前选择跳过。上述结果不等于真机 Wi-Fi、移动网络、后台通知或手机厂商适配通过。手机应用使用统计、日历、微信、文件上传和语音尚未接入此安卓版本。

## 证据

- `trials/cowork-android-final.png`：最终 APK 默认对话首页。
- `trials/cowork-android-chat-result.png`：原生消息发送后的回复。
- `trials/cowork-android-work.png`：原生工作列表。
- `trials/cowork-android-library.png`：原生 Markdown 编辑器。
- `trials/assistant-chat-verification.json`：真实主对话接口验证。
- `trials/mobile-gateway-verification.json`：手机入口验证。

## 后续顺序

先在真实使用中完善主对话体验，再接入“主助理创建和查询任务”的受控工具。之后补图片、文件上传以及专业编程后端。日历、手机使用情况和微信按独立连接器逐项接入。
