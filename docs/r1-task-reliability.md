# R1.2 / R1.4：任务继续可靠性复核

## 范围

基于 0.5.14（versionCode 20），分支为 `fix/task-continuation-reliability`。
本轮先复核旧的六项未全绿记录，再决定是否修改产品。
只使用本机合成服务、隔离文件与测试设置，不调用真实模型。

## 已观察结果

- 合成服务自检：13 项通过。
- 原有任务继续测试首轮 6 项通过，连续复跑 3 轮均通过。
- 重建并覆盖安装原源码后，任务专项与现有 UI/记忆/协议测试组合共 78 项通过。
- 应用源码、测试断言和合成服务均未改动；没有通过放宽断言或重试掩盖失败。

六项覆盖双任务并行隔离、完整成功结果、各自继续上下文、失败后显式重试、停止迟到响应、合法状态重建及重复点击。
合法状态重建不等于真实杀进程恢复测试。

首次环境启动时，ADB 已连接但 Android 服务尚未完成启动。
该次 instrumentation 启动失败，不计入六项功能测试结果。
随后确认 `sys.boot_completed=1` 再执行，服务可用。

## 历史故障结论

旧日志显示 Android `HttpURLConnection` 读取 `/report` 时遇到 `unexpected end of stream`。
另一次曾观察到任务终态失败。
本轮原代码重复及组合运行均未重现，尚未确定根因。
本轮通过只说明当前条件下通过，历史记录继续保留。
不把模拟器重启或服务重启写成已证实的修复原因。

## 固化入口

新增[回归脚本](../tools/run-r1-task-regression.ps1)。
它先核对本机服务的合成标志，再等待 Android 完整启动。
每轮分别保存日志与摘要，首个失败立即退出，不自动重试。
脚本不安装应用、不清空数据、不读取模型设置。
组合模式会唤醒并解除测试设备锁屏。
默认设备为 `emulator-5556`，默认 ADB 服务端口为 5044。

先构建、安装应用与 R1TestRunner 测试包，并启动合成服务：

```powershell
python trials/r1-task-fixture.py
```

在另一终端运行：

```powershell
# ADB 目录自行加入 PATH，或通过 -Adb 指定绝对路径
./tools/run-r1-task-regression.ps1 -Repeats 3
./tools/run-r1-task-regression.ps1 -Integrated
```

脚本将证据写入本地 `trials/task-regression-时间-随机标识` 目录。
现有忽略规则默认排除这些生成记录，审阅后再决定纳管。

新入口首跑暴露 Windows PowerShell 将 ADB 图形诊断 stderr 包装为错误的兼容问题。
已让原生输出完整进入记录，同时仍以退出码和 instrumentation 摘要联合判定。
修正后脚本端到端执行的组合 78 项再次通过。

本轮原始证据：

- [首轮六项](../trials/r1-task-reliability-before.txt)
- [连续复跑一](../trials/r1-task-reliability-repeat-1.txt)、[二](../trials/r1-task-reliability-repeat-2.txt)、[三](../trials/r1-task-reliability-repeat-3.txt)
- [重建后的组合 78 项](../trials/r1-task-reliability-integrated.txt)
- [新入口摘要](../trials/task-regression-20261117-221825-d2459fc7/summary.json)与[原始输出](../trials/task-regression-20261117-221825-d2459fc7/round-1.txt)

本轮临时合成服务已关闭，模拟器保留。

## 下一关口

本轮不提升应用版本，不发布新 APK，不宣称 G1 完成。
下一步是真实手机上两个复杂任务交替继续、失败/停止恢复及记忆编辑重开核对。
真实模型验证使用显式真实模式，控制样本量并记录调用量。
备份恢复前置项仍属于 G1 的剩余工作，避免积累大量真实资料后才验证恢复。
