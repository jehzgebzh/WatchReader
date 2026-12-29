<#
.SYNOPSIS
    WatchReader PC-side Unified Release Publisher (Build -> Sign -> Mandatory Self-Check -> Publish).
    The PC is the sole release publisher; watches NEVER publish packages.

.DESCRIPTION
    1. Reads expected applicationId / versionCode / versionName from app/build.gradle.kts (or explicit overrides).
    2. Builds & signs the formal Release APK using keystore.properties (unless -SkipBuild is specified).
    3. Runs a strict, non-bypassable Self-Verification Gate BEFORE any publish/upload:
       - File existence, non-empty size, valid ZIP/APK magic header, SHA-256 digest
       - apksigner v1/v2/v3 verification + certificate SHA-256 match against formal release keystore
       - aapt2 binary inspection confirming packageName, versionCode, versionName match expectations
       If ANY check fails, publishing is ABORTED immediately and no manifest/APK is pushed.
    4. Generates releases/ota/latest.json manifest + verified APK and publishes to the chosen target:
       - Directory (default: releases/ota + optional -PublishDir & -CopyToDesktop)
       - WebDAV (HTTP PUT with Basic Auth to 24/7 WebDAV/Alist/Nextcloud server)
       - HttpPut (HTTP PUT with optional Bearer token to static host / pre-signed object storage)
       - GitHubRelease (uploads verified APK + latest.json via `gh release create`)
#>
[CmdletBinding()]
param(
    [ValidateSet("Directory", "WebDAV", "HttpPut", "GitHubRelease")]
    [string]$Target = "Directory",

    [string]$ApkPath = "",
    [switch]$SkipBuild,
    [switch]$SkipUnitTests,
    [switch]$CopyToDesktop,

    [string]$ExpectedPackage = "",
    [int]$ExpectedVersionCode = 0,
    [string]$ExpectedVersionName = "",
    [string]$ExpectedSignerSha256 = "",

    [string]$BaseDownloadUrl = "",
    [string]$PublishDir = "",
    [string]$UploadBaseUrl = "",
    [string]$Username = "",
    [string]$Password = "",
    [string]$BearerToken = "",
    [string]$GitHubRepo = "",
    [string]$Changelog = "优化阅读稳定性、链接备忘与线上自主更新能力",
    [string]$ChangelogFile = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if ($ChangelogFile -and (Test-Path $ChangelogFile -PathType Leaf)) {
    $Changelog = [System.IO.File]::ReadAllText($ChangelogFile, [System.Text.Encoding]::UTF8).TrimStart([char]0xFEFF).Trim()
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$gradleFile = Join-Path $repoRoot "app\build.gradle.kts"
$keystorePropsPath = Join-Path $repoRoot "keystore.properties"
$otaOutDir = Join-Path $repoRoot "releases\ota"
$reportPath = Join-Path $repoRoot "releases\publish-report.json"

function Write-Stage([string]$Title) {
    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host "  $Title" -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan
}

function Write-Check([string]$Name, [bool]$Passed, [string]$Detail) {
    if ($Passed) {
        Write-Host "  [PASS] $Name : $Detail" -ForegroundColor Green
    } else {
        Write-Host "  [FAIL] $Name : $Detail" -ForegroundColor Red
    }
}

function Parse-KeystoreProperties([string]$Path) {
    $map = @{}
    if (-not (Test-Path $Path)) { return $map }
    $raw = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8).TrimStart([char]0xFEFF)
    foreach ($line in ($raw -split "`r?`n")) {
        $trim = $line.Trim()
        if ($trim.Length -eq 0 -or $trim.StartsWith("#")) { continue }
        $idx = $trim.IndexOf("=")
        if ($idx -gt 0) {
            $k = $trim.Substring(0, $idx).Trim()
            $v = $trim.Substring($idx + 1).Trim()
            $map[$k] = $v
        }
    }
    return $map
}

function Find-Jdk17 {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\keytool.exe"))) {
        return $env:JAVA_HOME
    }
    $msDir = "C:\Program Files\Microsoft"
    if (Test-Path $msDir) {
        $found = Get-ChildItem $msDir -Directory | Where-Object { $_.Name -like "jdk-17*" } | Select-Object -First 1
        if ($found) { return $found.FullName }
    }
    throw "未找到 JDK 17，请配置 JAVA_HOME 或安装 Microsoft OpenJDK 17"
}

function Find-BuildTool([string]$SdkRoot, [string]$ToolName) {
    $btRoot = Join-Path $SdkRoot "build-tools"
    if (-not (Test-Path $btRoot)) { throw "未找到 Android SDK build-tools 目录：$btRoot" }
    $versions = Get-ChildItem $btRoot -Directory | Sort-Object Name -Descending
    foreach ($v in $versions) {
        $candidate = Join-Path $v.FullName $ToolName
        if (Test-Path $candidate) { return $candidate }
    }
    throw "在 Android SDK build-tools 中未找到 $ToolName"
}

function Save-PublishReport([hashtable]$ReportObj) {
    $dir = Split-Path -Parent $reportPath
    if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
    $json = $ReportObj | ConvertTo-Json -Depth 6
    [System.IO.File]::WriteAllText($reportPath, $json, (New-Object System.Text.UTF8Encoding($false)))
}

# 0. Resolve toolchain & expectations from app/build.gradle.kts
$jdkHome = Find-Jdk17
$env:JAVA_HOME = $jdkHome
$env:PATH = "$jdkHome\bin;$env:PATH"
$sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA "Android\Sdk" }
$env:ANDROID_HOME = $sdkRoot

$apksigner = Find-BuildTool -SdkRoot $sdkRoot -ToolName "apksigner.bat"
$aapt2 = Find-BuildTool -SdkRoot $sdkRoot -ToolName "aapt2.exe"
$keytool = Join-Path $jdkHome "bin\keytool.exe"

$gradleContent = [System.IO.File]::ReadAllText($gradleFile, [System.Text.Encoding]::UTF8)
if (-not $ExpectedPackage) {
    if ($gradleContent -match 'applicationId\s*=\s*"([^"]+)"') { $ExpectedPackage = $Matches[1] }
}
if ($ExpectedVersionCode -le 0) {
    if ($gradleContent -match 'versionCode\s*=\s*(\d+)') { $ExpectedVersionCode = [int]$Matches[1] }
}
if (-not $ExpectedVersionName) {
    if ($gradleContent -match 'versionName\s*=\s*"([^"]+)"') { $ExpectedVersionName = $Matches[1] }
}

# Derive expected release signer SHA-256 directly from keystore.properties + watchreader-release.jks
if (-not $ExpectedSignerSha256) {
    $ksProps = Parse-KeystoreProperties -Path $keystorePropsPath
    if (-not $ksProps.ContainsKey("storeFile")) {
        throw "缺少正式签名配置 keystore.properties，禁止发布未正式签名的安装包"
    }
    $ksFile = Join-Path $repoRoot $ksProps["storeFile"]
    if (-not (Test-Path $ksFile)) {
        throw "正式密钥库文件不存在：$ksFile"
    }
    $ktOut = & $keytool -list -v -keystore $ksFile -storepass $ksProps["storePassword"] -alias $ksProps["keyAlias"] 2>&1 | Out-String
    if ($ktOut -match 'SHA256:\s*([0-9A-Fa-f:]+)') {
        $ExpectedSignerSha256 = ($Matches[1] -replace ':', '').ToLowerInvariant()
    } else {
        throw "无法从密钥库读取正式证书 SHA-256 指纹，请检查 keystore.properties"
    }
} else {
    $ExpectedSignerSha256 = ($ExpectedSignerSha256 -replace ':', '').Trim().ToLowerInvariant()
}

Write-Stage "阶段 1/3 · 电脑端统一构建与签名"
Write-Host "  目标包名   : $ExpectedPackage"
Write-Host "  期望版本   : v$ExpectedVersionName (versionCode=$ExpectedVersionCode)"
Write-Host "  期望证书   : $ExpectedSignerSha256"
Write-Host "  发布目标   : $Target"

if (-not $SkipBuild) {
    Push-Location $repoRoot
    try {
        $tasks = @()
        if (-not $SkipUnitTests) { $tasks += "testDebugUnitTest" }
        $tasks += "assembleRelease"
        Write-Host "  执行 Gradle: .\gradlew.bat $($tasks -join ' ') --no-daemon --console=plain"
        & .\gradlew.bat @tasks --no-daemon --console=plain
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle 构建或单元测试失败 (EXIT=$LASTEXITCODE)，已中止发布"
        }
    } finally {
        Pop-Location
    }
}

if (-not $ApkPath) {
    $ApkPath = Join-Path $repoRoot "app\build\outputs\apk\release\app-release.apk"
}

# ============================================================================
# Stage 2: Mandatory Self-Verification Gate (MUST PASS 100% BEFORE PUBLISH)
# ============================================================================
Write-Stage "阶段 2/3 · 安装包强制自我校验确认（不通过严禁发包）"

$checkRecords = @()
$allPassed = $true

function Record-Check([string]$Name, [bool]$Passed, [string]$Detail) {
    Write-Check -Name $Name -Passed $Passed -Detail $Detail
    $script:checkRecords += [ordered]@{
        name   = $Name
        passed = $Passed
        detail = $Detail
    }
    if (-not $Passed) { $script:allPassed = $false }
}

# Check 1: File existence, size, ZIP magic bytes & SHA-256
$apkExists = Test-Path $ApkPath -PathType Leaf
$apkSize = 0L
$apkSha256 = ""
$magicValid = $false

if ($apkExists) {
    $item = Get-Item $ApkPath
    $apkSize = $item.Length
    $bytes = New-Object byte[] 4
    $fs = [System.IO.File]::OpenRead($ApkPath)
    try { $readCnt = $fs.Read($bytes, 0, 4) } finally { $fs.Close() }
    $magicValid = ($readCnt -eq 4 -and $bytes[0] -eq 0x50 -and $bytes[1] -eq 0x4B -and $bytes[2] -eq 0x03 -and $bytes[3] -eq 0x04)
    $apkSha256 = (Get-FileHash -Path $ApkPath -Algorithm SHA256).Hash.ToLowerInvariant()
}

$integrityOk = $apkExists -and ($apkSize -ge 512KB) -and $magicValid -and ($apkSha256.Length -eq 64)
Record-Check -Name "文件完整性校验" -Passed $integrityOk -Detail $(
    if ($integrityOk) { "size=$apkSize bytes, magic=PK, sha256=$apkSha256" }
    elseif (-not $apkExists) { "APK 文件不存在：$ApkPath" }
    elseif (-not $magicValid) { "文件头非有效 APK/ZIP 格式（文件损坏或被篡改）" }
    else { "文件体积异常（仅 $apkSize bytes）" }
)

# Check 2: Signature verification (apksigner verify + certificate SHA-256 exact match)
$actualSignerSha256 = ""
$sigVerified = $false
$sigDetail = ""
if ($integrityOk) {
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $sigOut = & $apksigner verify --verbose --print-certs $ApkPath 2>&1 | Out-String
    $sigExit = $LASTEXITCODE
    $ErrorActionPreference = $prevPref

    if ($sigExit -eq 0 -and ($sigOut -match 'Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]+)')) {
        $actualSignerSha256 = $Matches[1].Trim().ToLowerInvariant()
        if ($actualSignerSha256 -eq $ExpectedSignerSha256) {
            $sigVerified = $true
            $sigDetail = "apksigner V3 通过，证书指纹与正式密钥库一致 ($actualSignerSha256)"
        } else {
            $sigDetail = "证书指纹不匹配！实际=$actualSignerSha256，期望=$ExpectedSignerSha256（疑似调试证书或错误密钥库）"
        }
    } else {
        $sigDetail = "apksigner 验签失败 (EXIT=$sigExit)：$($sigOut.Trim().Substring(0, [Math]::Min(240, $sigOut.Trim().Length)))"
    }
} else {
    $sigDetail = "跳过：文件完整性校验未通过"
}
Record-Check -Name "签名与证书校验" -Passed $sigVerified -Detail $sigDetail

# Check 3: Binary packageName, versionCode, versionName, minSdk consistency via aapt2
$actualPkg = ""
$actualVerCode = 0
$actualVerName = ""
$actualMinSdk = 28
$metaOk = $false
$metaDetail = ""

if ($integrityOk) {
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $badging = & $aapt2 dump badging $ApkPath 2>&1 | Out-String
    $aaptExit = $LASTEXITCODE
    $ErrorActionPreference = $prevPref

    if ($aaptExit -eq 0 -and ($badging -match "package:\s+name='([^']+)'\s+versionCode='(\d+)'\s+versionName='([^']+)'")) {
        $actualPkg = $Matches[1]
        $actualVerCode = [int]$Matches[2]
        $actualVerName = $Matches[3]
        if ($badging -match "sdkVersion:'(\d+)'") { $actualMinSdk = [int]$Matches[1] }

        $pkgMatch = ($actualPkg -eq $ExpectedPackage)
        $codeMatch = ($actualVerCode -eq $ExpectedVersionCode)
        $nameMatch = ($actualVerName -eq $ExpectedVersionName)

        if ($pkgMatch -and $codeMatch -and $nameMatch) {
            $metaOk = $true
            $metaDetail = "package=$actualPkg, versionName=$actualVerName, versionCode=$actualVerCode, minSdk=$actualMinSdk"
        } else {
            $mismatches = @()
            if (-not $pkgMatch) { $mismatches += "包名不符(实际=$actualPkg, 期望=$ExpectedPackage)" }
            if (-not $codeMatch) { $mismatches += "versionCode不符(实际=$actualVerCode, 期望=$ExpectedVersionCode)" }
            if (-not $nameMatch) { $mismatches += "versionName不符(实际=$actualVerName, 期望=$ExpectedVersionName)" }
            $metaDetail = $mismatches -join "；"
        }
    } else {
        $metaDetail = "aapt2 解析 APK 元数据失败 (EXIT=$aaptExit)，安装包可能损坏"
    }
} else {
    $metaDetail = "跳过：文件完整性校验未通过"
}
Record-Check -Name "包名与版本号一致校验" -Passed $metaOk -Detail $metaDetail

# Hard Abort Gate: NEVER publish an unverified package!
$timestampIso = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
if (-not $allPassed) {
    Save-PublishReport @{
        status      = "ABORTED_SELF_CHECK_FAILED"
        publishedAt = $timestampIso
        apkPath     = $ApkPath
        target      = $Target
        checks      = $checkRecords
    }
    Write-Host ""
    Write-Host "!!! 自我校验未通过：已立即中止发包，未生成 manifest，未推送安装包 !!!" -ForegroundColor Red
    Write-Host "    校验报告已写入：$reportPath" -ForegroundColor Yellow
    exit 2
}

# ============================================================================
# Stage 3: Generate Signed-Verified Manifest & Publish to Online Target
# ============================================================================
Write-Stage "阶段 3/3 · 生成更新清单并推送发布（Target=$Target）"

if (-not (Test-Path $otaOutDir)) { New-Item -ItemType Directory -Force -Path $otaOutDir | Out-Null }
$releaseApkName = "WatchReader-v$actualVerName-code$actualVerCode-signed.apk"
$otaApkPath = Join-Path $otaOutDir $releaseApkName
Copy-Item -Force $ApkPath $otaApkPath

# Also keep canonical releases archive & optional Desktop copy synced
$archiveApkPath = Join-Path $repoRoot "releases\WatchReader-v$actualVerName-signed.apk"
Copy-Item -Force $ApkPath $archiveApkPath
if ($CopyToDesktop) {
    $desktopAppDir = Join-Path ([Environment]::GetFolderPath('Desktop')) "应用"
    if (-not (Test-Path $desktopAppDir)) { New-Item -ItemType Directory -Force -Path $desktopAppDir | Out-Null }
    $desktopApkName = "v${actualVerName}_code${actualVerCode}_WatchReader-signed.apk"
    $desktopApk = Join-Path $desktopAppDir $desktopApkName
    Copy-Item -Force $ApkPath $desktopApk
    Write-Host "  已同步至电脑桌面\应用（按版本号排列）：$desktopApk"
}

# Compute final apkUrl in manifest
$effectiveApkUrl = ""
if ($BaseDownloadUrl) {
    $effectiveApkUrl = "$($BaseDownloadUrl.TrimEnd('/'))/$releaseApkName"
} elseif ($Target -eq "GitHubRelease" -and $GitHubRepo) {
    $effectiveApkUrl = "https://github.com/$GitHubRepo/releases/download/v$actualVerName/$releaseApkName"
} elseif ($UploadBaseUrl) {
    $effectiveApkUrl = "$($UploadBaseUrl.TrimEnd('/'))/$releaseApkName"
} else {
    $effectiveApkUrl = $releaseApkName
}

$manifestObj = [ordered]@{
    schemaVersion = 1
    packageName   = $actualPkg
    versionCode   = $actualVerCode
    versionName   = $actualVerName
    minSdk        = $actualMinSdk
    apkFileName   = $releaseApkName
    apkUrl        = $effectiveApkUrl
    sizeBytes     = $apkSize
    sha256        = $apkSha256
    signerSha256  = $actualSignerSha256
    changelog     = $Changelog
    publishedAt   = $timestampIso
}
$manifestJson = $manifestObj | ConvertTo-Json -Depth 4
$otaManifestPath = Join-Path $otaOutDir "latest.json"
[System.IO.File]::WriteAllText($otaManifestPath, $manifestJson, (New-Object System.Text.UTF8Encoding($false)))
Write-Host "  已生成更新清单：$otaManifestPath"
Write-Host "  已写入验证包体：$otaApkPath"

function Invoke-HttpUpload([string]$Url, [string]$FilePath, [string]$ContentType) {
    $headers = @{}
    if ($BearerToken) {
        $headers["Authorization"] = "Bearer $BearerToken"
    } elseif ($Username) {
        $pair = "${Username}:${Password}"
        $b64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($pair))
        $headers["Authorization"] = "Basic $b64"
    }
    Write-Host "  上传 PUT -> $Url"
    Invoke-WebRequest -Uri $Url -Method Put -InFile $FilePath -ContentType $ContentType -Headers $headers -UseBasicParsing | Out-Null
}

$publishedLocation = $otaOutDir
switch ($Target) {
    "Directory" {
        if ($PublishDir) {
            if (-not (Test-Path $PublishDir)) { New-Item -ItemType Directory -Force -Path $PublishDir | Out-Null }
            Copy-Item -Force $otaApkPath (Join-Path $PublishDir $releaseApkName)
            Copy-Item -Force $otaManifestPath (Join-Path $PublishDir "latest.json")
            $publishedLocation = $PublishDir
            Write-Host "  已同步发布目录：$PublishDir" -ForegroundColor Green
        }
    }
    "WebDAV" {
        if (-not $UploadBaseUrl) { throw "WebDAV 发布需要指定 -UploadBaseUrl（例如 https://dav.example.com/watchreader/）" }
        $base = $UploadBaseUrl.TrimEnd('/')
        # Upload APK first, then latest.json atomically so watches never observe a half-uploaded APK
        Invoke-HttpUpload -Url "$base/$releaseApkName" -FilePath $otaApkPath -ContentType "application/vnd.android.package-archive"
        Invoke-HttpUpload -Url "$base/latest.json" -FilePath $otaManifestPath -ContentType "application/json; charset=utf-8"
        $publishedLocation = "$base/latest.json"
        Write-Host "  WebDAV 发布成功：$publishedLocation" -ForegroundColor Green
    }
    "HttpPut" {
        if (-not $UploadBaseUrl) { throw "HttpPut 发布需要指定 -UploadBaseUrl" }
        $base = $UploadBaseUrl.TrimEnd('/')
        Invoke-HttpUpload -Url "$base/$releaseApkName" -FilePath $otaApkPath -ContentType "application/vnd.android.package-archive"
        Invoke-HttpUpload -Url "$base/latest.json" -FilePath $otaManifestPath -ContentType "application/json; charset=utf-8"
        $publishedLocation = "$base/latest.json"
        Write-Host "  HTTP PUT 发布成功：$publishedLocation" -ForegroundColor Green
    }
    "GitHubRelease" {
        if (-not $GitHubRepo) { throw "GitHubRelease 发布需要指定 -GitHubRepo（例如 owner/WatchReader）" }
        $ghCmd = Get-Command gh -ErrorAction SilentlyContinue
        $ghExe = if ($ghCmd) { $ghCmd.Source } elseif (Test-Path "C:\Program Files\GitHub CLI\gh.exe") { "C:\Program Files\GitHub CLI\gh.exe" } else { "" }
        if (-not $ghExe) { throw "未安装 GitHub CLI (gh)，请安装并登录后重试" }
        $tag = "v$actualVerName"
        $prevPref = $ErrorActionPreference; $ErrorActionPreference = "Continue"
        & $ghExe release view $tag --repo $GitHubRepo 2>&1 | Out-Null
        $tagExists = ($LASTEXITCODE -eq 0)
        $ErrorActionPreference = $prevPref
        if ($tagExists) {
            & $ghExe release upload $tag $otaApkPath $otaManifestPath --repo $GitHubRepo --clobber
            if ($LASTEXITCODE -ne 0) { throw "gh release upload 失败 (EXIT=$LASTEXITCODE)" }
            & $ghExe release edit $tag --repo $GitHubRepo --notes $Changelog --latest | Out-Null
        } else {
            & $ghExe release create $tag $otaApkPath $otaManifestPath --repo $GitHubRepo --title "WatchReader $tag" --notes $Changelog --latest
            if ($LASTEXITCODE -ne 0) { throw "gh release create 失败 (EXIT=$LASTEXITCODE)" }
        }
        $publishedLocation = "https://github.com/$GitHubRepo/releases/latest/download/latest.json"
        Write-Host "  GitHub Release 发布成功：$publishedLocation" -ForegroundColor Green
    }
}

Save-PublishReport @{
    status            = "PUBLISHED_VERIFIED"
    publishedAt       = $timestampIso
    target            = $Target
    publishedLocation = $publishedLocation
    manifest          = $manifestObj
    checks            = $checkRecords
}

Write-Host ""
Write-Host "=== 电脑端发布完成（自我校验全通过） ===" -ForegroundColor Green
Write-Host "  Manifest  : $otaManifestPath"
Write-Host "  APK       : $otaApkPath"
Write-Host "  SHA-256   : $apkSha256"
Write-Host "  Report    : $reportPath"
exit 0
