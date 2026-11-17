# CowAgent 原版试用验证

日期：2026-11-16。环境：Windows、Python 3.12.10。此记录覆盖配置模型前的本机隔离试用。

后续更新：用户已配置模型，真实聊天、文件、图片及记忆测试结果见 [真实模型验证](cowagent-model-verification.md)。本文保留首轮现场记录。

## 部署状态

- 官方 master 源码归档解压至 [原版源码目录](../trials/CowAgent-original/)，没有修改产品源码。
- 下载地址：`https://codeload.github.com/zhayujie/CowAgent/tar.gz/refs/heads/master`。
- 归档 SHA256：`D6DDB3E1E4D0AF30E9482EAAAA326DE8497912E6F56CCE4E9371C1FD5397A941`。归档来自可变 master，未取得可核对的 commit SHA。
- 依赖、配置、工作区分别隔离，现有 PA 保持原状。
- 核心依赖外补装 pytest、pypdf、python-docx、openpyxl、python-pptx、tiktoken。[依赖版本记录](../trials/cowagent-installed.txt)。
- 原版服务地址：<http://127.0.0.1:9899>。只监听本机，未开放局域网或公网，也未新增防火墙规则。
- [试用配置](../trials/cowagent-data/config.json)没有模型密钥。工具权限采用 workspace-write，关闭自演进及子 Agent 开关。启动日志仍显示 Evolution trigger 初始化，未验证该线程是否在开关关闭时执行任何工作。
- [启动脚本](../trials/start-cowagent.ps1)。它设置独立 COW_DATA_DIR 后运行原版 app.py。
- Git clone 网络停滞后已终止；第一次 ZIP 下载超时，留下不完整归档。实际采用完整 tar.gz，保留失败产物以便辨认。

## 真实接口验证

[验证脚本](../trials/verify_cowagent.py)对实际运行服务发起 HTTP 请求，不替换后端，不调用模型。最终结果为 6 项检查通过，详见 [JSON 结果](../trials/cowagent-verification.json)。

| 项目 | 结果 | 范围 |
|---|---|---|
| 首页 | HTTP 200 | 证明 HTML 可访问，非浏览器视觉验收 |
| Markdown、TXT 导入 | 通过 | 真实 multipart 上传；确认生成两个知识文档 |
| 知识文档编辑 | 通过 | 修改后重新读取，内容一致 |
| PDF 直接导入限制 | 已确认 | 批次 status=success，但单文件 failed，imported=0；这不是 PDF 导入成功 |
| 记忆修改及内容清除 | 通过 | 手工合成偏好经公开编辑接口改写、清除；不是自动学习或召回测试 |
| 知识文档删除 | 通过 | 确认两个合成文档已删除 |

首次脚本将 PDF 的顶层状态误判为 error，修正为检查每文件结果后重跑。原版接口未修改。

## PDF 与 Word 文件工具验证

[文件工具验证脚本](../trials/verify_cowagent_documents.py)生成一页文字 PDF 和简单 Word 文档，直接调用原版 Read 工具。两项均成功提取合成标记，详见 [结果](../trials/cowagent-document-verification.json)。

这证明安装所需解析依赖后，工具能够读取这两种简单文件。尚未验证模型是否正确选择工具、复杂排版、扫描件 OCR，以及自动转入知识库。知识库批量导入限制仍然存在。

## 官方测试结果

执行原版以下测试，没有修改或跳过失败项：

```powershell
python -m pytest tests/test_knowledge_service.py tests/test_knowledge_web.py tests/test_workspace_edit.py -q --basetemp=<独立目录>
```

结果：**70 passed、2 failed、1 skipped，另有 1 error**，退出码 1。

- `test_path_traversal_and_symlink_escape_are_rejected`：创建目录符号链接时 WinError 1314，当前进程没有相应权限，测试未进入后续断言。
- `test_windows_reserved_device_names_are_rejected`：应用按预期返回 403，但测试对 Windows `NUL` 的 exists() 断言失败；应在目标部署平台复核。
- 会话级 fixture 清理错误：Windows WinError 32，SQLite index.db 被占用。报错挂在最后一个测试的 teardown，并非该测试主体断言失败。
- LINKAI 可选插件初始化有警告并自动停用；Web 服务继续运行。

这些结果不足以宣布 Windows 整体验收通过，也不代表服务启动失败。

## 尚待验收

1. 模型聊天、图片理解、复杂任务执行。环境变量未检测到常见模型 key，仅记录存在与否，没有读取其他应用账号或密钥。
2. 自动记忆保存、新会话正确召回、修改删除后不再召回旧值。当前日志提示无 embedding provider，仅关键词检索可用，语义召回未验。
3. PDF、Word 上传后自动提取、保存原件、转换知识条目和引用原文的完整链路。
4. 真实安卓手机浏览器与附件交互；当前只开放本机地址。
5. 云端调用本地电脑。源码 `agent/multiagent/transport.py` 定义扩展契约，并注明默认没有 transport；不据此宣称现成跨设备通道。
6. 用户视角的按日期日记、Today 卡片反馈和 Today 风格布局。本轮未开发这些功能。
7. 云服务器部署、域名与 HTTPS、设备离线和重连处理。

## 下一步

先在原版控制台配置用户选择的模型，再验证真实任务及记忆。API key 在控制台本地录入，不放入验证报告。待关键能力通过后，再决定是否采用 CowAgent 为最终底座及开发 Today 布局。
