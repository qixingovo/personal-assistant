# R2.2：恢复中断后的启动提示

## 行为

独立验收版在打开主界面前检查上次恢复事务。检查在后台线程执行。若日志结构异常，应用保留现场，提示重试检查，不进入资料页面。

| 检查结果 | 用户看到的提示 |
|---|---|
| 暂存阶段中断 | 原有资料保持不变 |
| 已开始替换但未提交 | 已回滚到恢复前的资料 |
| 已提交，尚未清理日志 | 已保留导入的资料 |
| 日志异常 | 恢复状态需要检查 |

提示反映本次启动的检查结果，不是永久恢复历史。普通版仍使用原来的只读入口。

## 验证证据

模拟器使用独立包 `ai.pa.android.cowork.restoretest` 的真实应用数据目录。测试先确认数据来自上一轮的合成样本，再用字节相同的树演练中断。测试直接调用事务，不绕过正式入口去导入非空用户数据。

- [暂存中断](../trials/r2-restore-startup-seed-staging.txt)：实际终止后，[新进程显示原资料保持不变](../trials/r2-restore-startup-verify-staging.txt)。
- [提交前中断](../trials/r2-restore-startup-seed-before.txt)：实际终止后，[新进程显示已回滚](../trials/r2-restore-startup-verify-before.txt)。
- [提交后中断](../trials/r2-restore-startup-seed-after.txt)：实际终止后，[新进程显示已保留资料](../trials/r2-restore-startup-verify-after.txt)。
- [异常日志](../trials/r2-restore-startup-verify-invalid.txt)：保留日志和资料快照，主界面保持关闭。

三条中断路径均核对应用资料、聊天和事务目录清理。[普通版 135 项回归](../trials/r2-restore-startup-regression.txt)也全部通过。进程中断不代表设备断电。ADB 本轮只识别到模拟器，未执行真机验收。

## 真机验收步骤

1. 并排安装[带启动提示的验收 APK](../trials/personal-assistant-0.5.18-restore-startup-debug.apk)。确认桌面名称为“个人助理 · 恢复验收”。保留普通版与原备份。
2. 用测试备份打开系统文件选择器。先确认取消不改数据，再确认一次恢复。记下 Android 版本和文件来源，例如系统“下载”目录。
3. 关闭并重新打开验收版。核对资料、待办和聊天，再用同一份备份确认非空拦截。不要为重试清空普通版数据。

真机结果记录后，再评估普通版开放。G1/G2 继续待验。
