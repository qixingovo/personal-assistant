# 个人助理应用内更新通道

## 通道

- 清单：`https://photo.qixingovo.cn/app-updates/personal-assistant/latest.json`
- APK：`https://photo.qixingovo.cn/app-updates/personal-assistant/personal-assistant-<版本>.apk`
- 服务器目录：`/var/www/photo-manager/app-updates/personal-assistant/`
- 公开内容仅包括 APK、版本号、大小、SHA-256、更新说明和发布时间；不上传聊天、资料、模型配置或凭据。
- 与服务器上其他应用的更新文件分目录保存，不共用或覆盖清单。

## 手机端行为

入口为“设置 → 应用与更新 → 检查更新”。默认不后台检查、不自动下载。

1. 通过 HTTPS 读取清单，只允许指定主机和个人助理目录。
2. 核对包名，只有远端 `versionCode` 更高时提示更新。
3. 下载到应用私有缓存，支持断点续传和最多三次有限重试，核对准确字节数和 SHA-256；有效文件可直接复用。
4. 未授权“安装未知应用”时引导用户前往系统设置，授权后再次点击。
5. 通过受限 FileProvider 只读 Uri 调起系统安装页。用户仍需确认，Android 同时强制执行包名和签名一致性检查。

0.7.5 是首个交付给用户的应用内更新版本；更早版本仍需手动安装一次 0.7.5。当前通道发布的是 Debug 签名测试包，将来切换正式签名时必须保持后续签名一致，不能混用签名覆盖安装。

## 发布新版本

1. 在 `apps/android/app/build.gradle.kts` 同时递增 `versionCode` 和 `versionName`。
2. 构建并测试 APK，确认包名、版本和签名。
3. 在项目根目录执行：

```powershell
pwsh -File "apps/android/publish-update.ps1" -Notes "本次更新说明"
```

脚本默认读取 `apps/android/app/build/outputs/apk/debug/app-debug.apk`，生成 `trials/personal-assistant-update-latest.json`，通过现有 `ecs` SSH 别名上传。APK 先发布，清单最后切换；同一文件名默认拒绝覆盖。不要对同一版本使用 `-Force` 替换，以免已下载清单和设备缓存出现不一致。

其他机器可通过 `-RemoteHost`、`-RemoteDir`、`-BaseUrl` 和 `-ApkPath` 显式指定参数。发布源只用于应用更新，与暂停中的云备份无关。
