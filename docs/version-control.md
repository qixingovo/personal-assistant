# 版本管理

## 基线与仓库

- 远端：[qixingovo/personal-assistant](https://github.com/qixingovo/personal-assistant)，私有。
- 主分支：`main`。
- 首次纳管基线：安卓 0.5.14，versionCode 20。
- 版本标签：`v0.5.14`，使用附注标签。

这是现有工作区的首次快照，不重建历史提交。
旧版本说明保留为文档，未给旧版本补造标签。
本次纳管不改变应用功能与版本号，也不增加一次功能测试通过记录。

## 日常规则

1. 推进前读取[主路线](project-roadmap.md)，核对需求、阶段与最近日志。
2. 每个独立改动使用短期分支，例如 `fix/diary-layout` 或 `feat/library-import`。
3. 提交前检查差异，排除凭据、真实聊天、日记、用户资料和构建输出。
4. 运行与改动相关的测试，将范围和结果写入版本说明。
5. 完成后提交并推送；`main` 保存可解释的项目基线。
6. 发布时递增安卓 versionCode，更新 versionName、路线及版本说明。
7. 对发布提交添加附注标签 `vX.Y.Z`。已发布标签保持原指向，修正用新版本。

用户已要求本轮建立版本管理并上传当前基线。
后续提交与推送仍按当轮明确请求执行，不创建无人值守定时推送。

## 常用命令

```powershell
git status --short
git switch -c fix/example
git diff --check
git diff
# 逐项指定要提交的源码或文档，检查后提交
git add path/to/file
git diff --cached --stat
git diff --cached
git commit -m "fix: describe the change"
git push -u origin fix/example
```

发布示例：

```powershell
git tag -a vX.Y.Z -m "Android X.Y.Z"
git push origin main
git push origin vX.Y.Z
```

避免以强制推送覆盖已发布版本。优先使用新提交或 `git revert` 记录修正。

## 排除范围

[忽略规则](../.gitignore)排除本地资料、第三方试验检出、逆向产物、依赖、缓存、APK、签名文件与环境配置。
`trials` 采用默认排除、逐项允许的规则。
仅纳入审阅过的合成服务脚本与 0.5.14 的隔离测试截图/结果。
真实模型回放输入和报告继续留在本地。

候选文本已做常见令牌、私钥和凭据字面量检查。
命中的五处均为审阅过的合成测试占位值。
这不等于覆盖所有可能的敏感数据格式；后续提交仍需检查差异。
初次 `git diff --cached --check` 报告既有 CRLF、文末空行和一处行尾空格。
本轮保留源码与原始测试证据字节，不为建立基线批量格式化旧文件。
后续功能提交逐项处理新增空白问题。

APK 继续保存在本地构建目录，尚未上传 GitHub Release。
若后续上传安装包，使用 Release 附件，不把 APK 塞入 Git 历史。
历史版本文档中的本机截图及构建路径可能在 GitHub 上没有对应文件。
