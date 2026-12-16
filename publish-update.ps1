param(
    [Parameter(Mandatory = $true)]
    [int]$VersionCode,

    [Parameter(Mandatory = $true)]
    [string]$VersionName,

    [Parameter(Mandatory = $false)]
    [string]$Title = "🐰 发现兔兔点点新版本 v$VersionName",

    [Parameter(Mandatory = $false)]
    [string]$Changelog = "优化了粉色小兔子点击特效与直播体验，点下方按钮一键覆盖升级~",

    [Parameter(Mandatory = $false)]
    [bool]$ForceUpdate = $false,

    [Parameter(Mandatory = $false)]
    [string]$WebFallbackUrl = "",

    [Parameter(Mandatory = $false)]
    [string]$WebPasscode = ""
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $projectRoot

$owner = "shangshanghuiliyi"
$repo = "bunny-touch-fx"
$tag = "v$VersionName"
$assetName = "bunny-touch-fx-$tag.apk"

$env:JAVA_HOME = "D:\javasoft\JAVA\jdk17\jdk-17.0.12"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

Write-Host "=== [1/6] 更新版本号 -> versionCode=$VersionCode, versionName=$VersionName ===" -ForegroundColor Cyan
$gradleFile = Join-Path $projectRoot "app\build.gradle.kts"
$gradleContent = [System.IO.File]::ReadAllText($gradleFile, [System.Text.Encoding]::UTF8)
$gradleContent = [regex]::Replace($gradleContent, 'versionCode\s*=\s*\d+', "versionCode = $VersionCode")
$gradleContent = [regex]::Replace($gradleContent, 'versionName\s*=\s*"[^"]+"', "versionName = `"$VersionName`"")
[System.IO.File]::WriteAllText($gradleFile, $gradleContent, [System.Text.UTF8Encoding]::new($false))

Write-Host "=== [2/6] 编译并签名 Release APK ===" -ForegroundColor Cyan
& ".\gradlew.bat" testDebugUnitTest assembleRelease
if ($LASTEXITCODE -ne 0) { throw "Gradle 编译失败！" }

$builtApk = Join-Path $projectRoot "app\build\outputs\apk\release\app-release.apk"
$distDir = Join-Path $projectRoot "dist"
$otaDir = Join-Path $projectRoot "ota"
New-Item -ItemType Directory -Force -Path $distDir, $otaDir | Out-Null

$friendlyApk = Join-Path $distDir "冰南&RosyClick-v$VersionName.apk"
$otaApk = Join-Path $otaDir "bunny-touch-fx.apk"

Copy-Item -Path $builtApk -Destination $friendlyApk -Force
Copy-Item -Path $builtApk -Destination $otaApk -Force

Write-Host "=== [3/6] 生成多路国内免梯子镜像 version.json ===" -ForegroundColor Cyan
$ghReleaseUrl = "https://github.com/$owner/$repo/releases/download/$tag/$assetName"
$apkUrls = @(
    "https://gh-proxy.com/$ghReleaseUrl",
    "https://fastly.jsdelivr.net/gh/$owner/$repo@$tag/ota/bunny-touch-fx.apk",
    "https://testingcf.jsdelivr.net/gh/$owner/$repo@$tag/ota/bunny-touch-fx.apk",
    "https://gcore.jsdelivr.net/gh/$owner/$repo@$tag/ota/bunny-touch-fx.apk",
    $ghReleaseUrl
)

$versionObj = [ordered]@{
    versionCode    = $VersionCode
    versionName    = $VersionName
    title          = $Title
    changelog      = $Changelog
    forceUpdate    = $ForceUpdate
    apkUrls        = $apkUrls
    webFallbackUrl = $WebFallbackUrl
    webPasscode    = $WebPasscode
}
$versionJson = $versionObj | ConvertTo-Json -Depth 5
$versionJsonPath = Join-Path $projectRoot "version.json"
[System.IO.File]::WriteAllText($versionJsonPath, $versionJson, [System.Text.UTF8Encoding]::new($false))

Write-Host "=== [4/6] 确保远程公开仓库 $owner/$repo 存在 ===" -ForegroundColor Cyan
$credOut = "protocol=https`nhost=github.com`n`n" | git credential fill
$passLine = ($credOut | Select-String "^password=").Line
if (-not $passLine) { throw "未在系统凭据中找到 GitHub 登录令牌" }
$ghToken = $passLine.Substring(9)
$apiHeaders = @{
    Authorization          = "Bearer $ghToken"
    Accept                 = "application/vnd.github+json"
    "X-GitHub-Api-Version" = "2022-11-28"
    "User-Agent"           = "BunnyTouchFX-Publisher"
}

try {
    Invoke-RestMethod -Uri "https://api.github.com/repos/$owner/$repo" -Headers $apiHeaders -Method Get -TimeoutSec 15 | Out-Null
} catch {
    Write-Host "正在自动创建公开仓库 https://github.com/$owner/$repo ..."
    $createBody = @{
        name        = $repo
        description = "粉色小兔子直播屏幕点击特效工具 (HarmonyOS 4.x / Android) 远程更新源"
        private     = $false
        auto_init   = $false
    } | ConvertTo-Json
    Invoke-RestMethod -Uri "https://api.github.com/user/repos" -Headers $apiHeaders -Method Post -Body ([System.Text.Encoding]::UTF8.GetBytes($createBody)) -ContentType "application/json; charset=utf-8" | Out-Null
}

Write-Host "=== [5/6] 推送代码、OTA 包与版本标签 $tag ===" -ForegroundColor Cyan
if (-not (Test-Path (Join-Path $projectRoot ".git"))) {
    git init
    git branch -M main
}
$remotes = git remote
if ($remotes -notcontains "origin") {
    git remote add origin "https://github.com/$owner/$repo.git"
} else {
    git remote set-url origin "https://github.com/$owner/$repo.git"
}

git add -A
$status = git status --porcelain
if ($status) {
    git commit -m "Release $tag (versionCode $VersionCode)"
}
git tag -f $tag
git -c http.version=HTTP/1.1 push -u origin main --force
if ($LASTEXITCODE -ne 0) { throw "git push main 失败，请检查网络连接后重试！" }
git -c http.version=HTTP/1.1 push origin $tag --force
if ($LASTEXITCODE -ne 0) { throw "git push tag $tag 失败！" }

Write-Host "=== [6/6] 发布 GitHub Release 附件并刷新国内 jsDelivr CDN 缓存 ===" -ForegroundColor Cyan
$releaseInfo = $null
try {
    $releaseInfo = Invoke-RestMethod -Uri "https://api.github.com/repos/$owner/$repo/releases/tags/$tag" -Headers $apiHeaders -Method Get -TimeoutSec 15
} catch {
    $relBody = @{
        tag_name   = $tag
        name       = "$Title"
        body       = "$Changelog"
        draft      = $false
        prerelease = $false
    } | ConvertTo-Json
    $releaseInfo = Invoke-RestMethod -Uri "https://api.github.com/repos/$owner/$repo/releases" -Headers $apiHeaders -Method Post -Body ([System.Text.Encoding]::UTF8.GetBytes($relBody)) -ContentType "application/json; charset=utf-8"
}

foreach ($existingAsset in $releaseInfo.assets) {
    if ($existingAsset.name -eq $assetName) {
        Invoke-RestMethod -Uri "https://api.github.com/repos/$owner/$repo/releases/assets/$($existingAsset.id)" -Headers $apiHeaders -Method Delete | Out-Null
    }
}

$uploadUrl = ($releaseInfo.upload_url -replace '\{\?name,label\}', '') + "?name=$assetName"
$uploadHeaders = @{
    Authorization = "Bearer $ghToken"
    "Content-Type" = "application/vnd.android.package-archive"
    "User-Agent"   = "BunnyTouchFX-Publisher"
}
Invoke-RestMethod -Uri $uploadUrl -Headers $uploadHeaders -Method Post -InFile $builtApk -TimeoutSec 180 | Out-Null

# 主动刷新 jsDelivr 国内/全球节点 version.json 缓存
curl.exe -s "https://purge.jsdelivr.net/gh/$owner/$repo@main/version.json" | Out-Null

Write-Host "`n🎉 推送完成！你的朋友打开 App 即可通过国内镜像收到 v$VersionName 更新！" -ForegroundColor Green
Write-Host "本地安装包位置: $friendlyApk" -ForegroundColor Green
