param(
    [string]$ApkPath = "$PSScriptRoot\app\build\outputs\apk\debug\app-debug.apk",
    [string]$Notes = "修复与稳定性更新。",
    [string]$RemoteHost = "ecs",
    [string]$RemoteDir = "/var/www/photo-manager/app-updates/personal-assistant",
    [string]$BaseUrl = "https://photo.qixingovo.cn/app-updates/personal-assistant",
    [switch]$Force
)

$ErrorActionPreference = "Stop"
$apk = (Resolve-Path -LiteralPath $ApkPath).Path
$aapt = $env:ANDROID_AAPT
if(-not $aapt) {
    $aapt = Get-ChildItem -Path "$env:LOCALAPPDATA\Android\Sdk\build-tools\*\aapt.exe" -File |
        Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
}
if(-not $aapt) { throw "找不到 aapt；请设置 ANDROID_AAPT。" }
$badging = & $aapt dump badging $apk | Select-Object -First 1
$match = [regex]::Match($badging, "package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'")
if(-not $match.Success) { throw "无法读取 APK 包名和版本。" }
$package = $match.Groups[1].Value
if($package -ne "ai.pa.android.cowork") { throw "包名不匹配：$package" }
$versionCode = [long]$match.Groups[2].Value
$versionName = $match.Groups[3].Value
$fileName = "personal-assistant-$versionName.apk"
$item = Get-Item -LiteralPath $apk
$sha256 = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
$projectRoot = (Resolve-Path -LiteralPath "$PSScriptRoot\..\..").Path
$manifestPath = Join-Path $projectRoot "trials\personal-assistant-update-latest.json"
$manifest = [ordered]@{
    package = $package
    versionCode = $versionCode
    versionName = $versionName
    apkUrl = "$BaseUrl/$fileName"
    sha256 = $sha256
    size = [long]$item.Length
    notes = $Notes
    publishedAt = [DateTimeOffset]::Now.ToUniversalTime().ToString("o")
} | ConvertTo-Json
$manifest | Set-Content -LiteralPath $manifestPath -Encoding utf8

ssh -o BatchMode=yes $RemoteHost "mkdir -p '$RemoteDir' && if [ -e '$RemoteDir/$fileName' ] && [ '$Force' != 'True' ]; then exit 73; fi"
if($LASTEXITCODE -eq 73) { throw "$fileName 已存在；请递增版本号，或明确使用 -Force。" }
if($LASTEXITCODE -ne 0) { throw "无法准备服务器目录。" }

# Upload under temporary names. Publish the APK first and switch the manifest last.
scp -q $apk "${RemoteHost}:${RemoteDir}/${fileName}.upload"
if($LASTEXITCODE -ne 0) { throw "APK 上传失败。" }
scp -q $manifestPath "${RemoteHost}:${RemoteDir}/latest.json.upload"
if($LASTEXITCODE -ne 0) { throw "更新清单上传失败。" }
ssh -o BatchMode=yes $RemoteHost "chmod 0644 '$RemoteDir/$fileName.upload' '$RemoteDir/latest.json.upload' && mv '$RemoteDir/$fileName.upload' '$RemoteDir/$fileName' && mv '$RemoteDir/latest.json.upload' '$RemoteDir/latest.json'"
if($LASTEXITCODE -ne 0) { throw "服务器发布失败；旧清单未主动替换。" }

"已发布 $versionName ($versionCode)"
"APK: $BaseUrl/$fileName"
"SHA-256: $sha256"
"Manifest: $BaseUrl/latest.json"
