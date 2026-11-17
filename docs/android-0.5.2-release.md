# 安卓个人助理 0.5.2：DeepSeek 官方模型适配

## 用户配置与依据

用户截图显示 API 为 https://api.deepseek.com/v1，模型为 deepseek-flash。
此前覆盖安装 0.5.1 后，普通问候仍出现无最终答案提示。
该次响应原文和结束原因尚未取得。

官方[思考模式文档](https://api-docs.deepseek.com/guides/thinking_mode)说明：

- 默认开启思考模式，默认强度为 high。
- Chat Completions 请求使用 thinking.type 控制开关。
- reasoning_content 与最终答案 content 分开返回。

官方[JSON 模式文档](https://api-docs.deepseek.com/guides/json_mode)说明：

- 请求须带 json_object，提示词须含 JSON 与格式示例。
- JSON 无效时，服务可能将其替换为空格。
- 即使 finish_reason 为 stop，正文仍可能为空白。

因此，思考模式是已知适配缺口，JSON 空白也是候选原因。
本版不将任一原因宣称为该手机请求的唯一根因。

## 修复内容

仅对官方 HTTPS 域名 api.deepseek.com 的标准端口启用适配。
模型限定 deepseek-flash 与 deepseek-v4-pro。
主助理与独立文本任务均显式发送 thinking.type=disabled。
其他域名、端口和模型保持原协议，不追加厂商字段。

保留 max_tokens=4096，避免通过扩大上限增加预算。
主助理继续使用 JSON 对象模式和四字段校验。
独立文本任务继续使用普通文字输出。
每次显式操作仍只发一个请求，不自动重发或切模型。

0.5.1 仅按 reasoning_content 字段是否存在判断“仅思考”。
本版改为检查该字段确有非空文本。
空字段、null 字段与空白 JSON 正文分别按无答案处理。
思考内容不作为最终回复或操作计划使用。

## 验证与边界

构建及模拟器覆盖安装通过，已确认安装版本为 0.5.2、versionCode 为 8。
新增纯请求策略测试，并扩展真实 HTTP 合成服务两种空答案场景。

- 请求策略 8 项、格式链路 10 项、恢复/资料/日记 3 项，共 21 项通过。
- 5 条固定场景回归通过。
- 格式夹具收到 11 条 POST，均带 json_object；含一次用户显式重试。
- 空白 JSON 与空思考字段未误报为“仅返回思考”。
- 官方思考开关由纯请求构建测试核对，未对官方域名发出联网测试。

证据：[专项结果](../trials/r1-052-policy-format-retry-test.txt)、[固定场景](../trials/r1-052-synthetic-report.json)、[请求统计](../trials/r1-052-format-fixture-report.json)。
此次未调用用户真实 Key，未执行手机直连真实模型请求。
覆盖安装后的实际成功回复仍待用户手机核对。

## 安装包

[0.5.2 测试版](../apps/android/app/build/outputs/apk/debug/personal-assistant-0.5.2-debug.apk)，版本号为 0.5.2，versionCode 为 8。
大小为 12,053,499 字节，覆盖安装保留原资料和模型配置。
地址、deepseek-flash 模型名与 Key 均保持原样。
安装后显式重试上一条问候，无需清数据或连接电脑。

SHA-256：

```text
B34378C3826659D121D0063491D484475563220F240C7873E5016497F097C00B
```

