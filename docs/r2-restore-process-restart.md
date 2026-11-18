# R2.2：恢复事务的进程中断验证

## 实现与范围

本轮沿用 CR-013，仅在专用缓存目录演练。发布基线仍为 0.5.18，正式备份预览仍只读。

事务在发布日志前同步暂存文件树和原件。目录重命名后同步相关父目录。提交时同步临时标记，再原子改名并同步日志目录。提交标记改名后的同步若失败，保留日志，报告提交结果待确认。

## 验证结果

最终构建和模拟器覆盖安装成功。[原 135 项组合](../trials/r2-restore-restart-regression.txt)全部通过。[独立重启脚本](../tools/run-r2-restore-restart.ps1)另外执行六次 instrumentation，核对六个不同 PID、四次真实进程终止和两次完整验证：

| 路径 | 证据 | 结果 |
|---|---|---|
| 发布两棵目录后、提交前 | [PID 6212 终止](../trials/r2-restore-restart-f6a62e8d94cf48a19ccbd5ca211341b3/ebb4aec45eaa421f9c088d66fba678fd-before.txt) | 新进程看到未提交日志 |
| 回滚中暂存状态撤下、原状态装回 | [PID 6262](../trials/r2-restore-restart-f6a62e8d94cf48a19ccbd5ca211341b3/ebb4aec45eaa421f9c088d66fba678fd-rollback-discard.txt)、[PID 6303](../trials/r2-restore-restart-f6a62e8d94cf48a19ccbd5ca211341b3/ebb4aec45eaa421f9c088d66fba678fd-rollback-reinstall.txt) 两次终止 | [PID 6342](../trials/r2-restore-restart-f6a62e8d94cf48a19ccbd5ca211341b3/ebb4aec45eaa421f9c088d66fba678fd-verify-rollback.txt) 比对目录与文件哈希，原件一致 |
| 提交标记同步后、清理前 | [PID 6381 终止](../trials/r2-restore-restart-f6a62e8d94cf48a19ccbd5ca211341b3/744e853b4c65428a8b6ea6d50a0b8742-after.txt) | [PID 6420](../trials/r2-restore-restart-f6a62e8d94cf48a19ccbd5ca211341b3/744e853b4c65428a8b6ea6d50a0b8742-verify-commit.txt) 验证资料、聊天和待办保留 |

测试调用 Android `Process.killProcess`，由系统报告测试进程结束，不执行正常收尾。两条路径均核对日志清理及再次打开数据不变。此前首轮构建中的 `O_DIRECTORY` 引用不在公开 API；最终改为打开后用 `fstat` 核对目录类型。

## 验收边界

本轮验证的是模拟器进程终止，以及重启进程读取日志后的恢复。没有模拟内核崩溃、设备断电或磁盘同步报错。正式入口、真机文件选择器和 G1/G2 仍待验。未发布新安装包，也未提交或推送 Git。
