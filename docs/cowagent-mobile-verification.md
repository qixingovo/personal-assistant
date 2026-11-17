# CowAgent 安卓浏览器验证

日期：2026-11-16。本轮使用 Android 14 模拟器和 Chrome。实体手机未连接，真机结果待验。

## 连接方式

- ADB 服务端口：5044；设备：emulator-5556。
- 模拟器物理分辨率：720 × 1280；网页视口宽度：360 CSS 像素。
- 使用 `adb reverse tcp:9899 tcp:9899` 访问电脑上的 CowAgent。
- 服务继续监听 127.0.0.1，没有开放局域网、公网或防火墙规则。
- 测试期间通过 ADB 转发 Chrome 调试端口至本机 9223。完成后移除此调试转发，保留模拟器访问所需的 reverse。
- 这验证了设备浏览器到电脑的 ADB 通道，不代表 Wi-Fi、移动网络或云端访问通过。

## 实测结果

| 项目 | 结果 | 证据 |
|---|---|---|
| 页面加载 | 通过 | 原版控制台成功加载 |
| 窄屏布局 | 通过本轮检查 | 页面宽度和 scrollWidth 均为 360，无整页横向溢出 |
| 系统文件选择 | 通过 | 打开安卓原生文件选择器，从 Downloads 选取合成 PNG |
| 网页上传 | 通过 | 输入区显示附件名称，发送后清除预览 |
| 附件理解 | 通过 | 图片码 PINE-5638、红色正方形和蓝色圆形均识别正确 |
| 软键盘输入 | 通过 | Android 输入事件成功输入算式，输入区及发送按钮仍可见 |
| 发送和回复 | 通过 | 实际触控发送 29 × 31，回复 899 |
| 刷新恢复 | 通过 | 刷新页面后，图片及文字测试会话均恢复 |

只验证一轮短会话，不据此推断长期稳定性。

## 操作和证据说明

浏览器首次运行需要跳过账号登录，并处理通知提示。上传触发相机权限提示，本轮选择关闭相机权限，继续从已有文件上传。

文件由测试脚本生成，先复制到模拟器 Downloads。随后使用安卓原生选择器选取，没有通过电脑 HTTP 脚本替代这次上传。部分网页按钮使用 Chrome 调试协议触发；原生文件选择、键盘输入和一次发送使用 ADB 触控。

自动化过程中出现两个标签页。首次截图与被调试标签不一致，确认活动标签后重新截图。一次 Android Back 操作退出 Chrome。重新打开页面后，刷新恢复了已发送的消息。这些操作偏差不当作产品通过证据，也不据此判断产品故障。

模拟器顶部显示“No internet connection”。这不影响 ADB 本地通道；模型请求由电脑端发送。本轮未验证模拟器的独立互联网连接。

- [移动端图片回复截图](../trials/cowagent-mobile-success.png)
- [软键盘与输入区截图](../trials/cowagent-mobile-keyboard.png)
- [图片回复记录](../trials/cowagent-mobile-chat-result.json)
- [文字回复记录](../trials/cowagent-mobile-text-result.json)
- [刷新恢复记录](../trials/cowagent-mobile-refresh-result.json)
- [浏览器探针](../trials/cowagent_mobile_probe.py)

本轮发送三条测试消息：一条图片识别、两条算式。未额外汇总本轮模型 token，也未读取账单。

## 真机验证已跳过

2026-11-16，用户明确选择省去实体手机检测。后续工作继续推进，不以真机验证为前置条件。保留状态为“未验证”，不标记为真机验收通过。

以下步骤仅供日后需要时复测。手机打开开发者选项及 USB 调试，并在设备上确认电脑连接。

```powershell
& 'C:\Users\Lenovo\Desktop\download\ApkStart-portable\runtime\platform-tools\adb.exe' -P 5044 devices -l
# SERIAL 使用实体手机的设备编号，不使用 emulator-5556。
adb -P 5044 -s SERIAL reverse tcp:9899 tcp:9899
adb -P 5044 -s SERIAL shell am start -a android.intent.action.VIEW -d http://127.0.0.1:9899
```

应继续验证真机相册、PDF/Word 选择、中文键盘、后台切换和回到会话。USB 验证完成后，再单独配置带登录的网络访问。手机浏览器访问也不等于手机系统自动操作能力。
