<#
.SYNOPSIS
    Lightweight static HTTP server for serving releases/ota/ (latest.json + verified APK)
    during local LAN or ADB-reverse autonomous watch update verification.
#>
param(
    [int]$Port = 8765,
    [string]$RootDir = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if (-not $RootDir) {
    $RootDir = (Resolve-Path (Join-Path $PSScriptRoot "..\..\releases\ota")).Path
}
if (-not (Test-Path $RootDir)) {
    throw "OTA 目录不存在：$RootDir（请先运行 publish_release.ps1）"
}

$listener = New-Object System.Net.HttpListener
$listener.Prefixes.Add("http://+:$Port/")
try {
    $listener.Start()
} catch {
    # Fallback to localhost-only prefix (works with `adb reverse tcp:8765 tcp:8765` without admin rights!)
    $listener = New-Object System.Net.HttpListener
    $listener.Prefixes.Add("http://127.0.0.1:$Port/")
    $listener.Start()
    Write-Host "监听本机地址：http://127.0.0.1:$Port/（可配合 adb reverse tcp:$Port tcp:$Port 让手表访问）" -ForegroundColor Yellow
}

Write-Host "OTA 静态分发服务已启动：根目录=$RootDir, 端口=$Port" -ForegroundColor Green
try {
    while ($listener.IsListening) {
        $ctx = $listener.GetContext()
        $reqPath = $ctx.Request.Url.AbsolutePath.TrimStart('/')
        if ([string]::IsNullOrWhiteSpace($reqPath)) { $reqPath = "latest.json" }
        $safeName = [System.IO.Path]::GetFileName($reqPath)
        $targetFile = Join-Path $RootDir $safeName

        if (Test-Path $targetFile -PathType Leaf) {
            $ext = [System.IO.Path]::GetExtension($targetFile).ToLowerInvariant()
            $ctx.Response.ContentType = switch ($ext) {
                ".json" { "application/json; charset=utf-8" }
                ".apk"  { "application/vnd.android.package-archive" }
                default { "application/octet-stream" }
            }
            $fi = Get-Item $targetFile
            $ctx.Response.ContentLength64 = $fi.Length
            $ctx.Response.StatusCode = 200
            $fs = [System.IO.File]::OpenRead($targetFile)
            try {
                $fs.CopyTo($ctx.Response.OutputStream)
            } finally {
                $fs.Close()
            }
            Write-Host "[200] GET /$safeName ($($fi.Length) bytes)"
        } else {
            $ctx.Response.StatusCode = 404
            $msg = [System.Text.Encoding]::UTF8.GetBytes('{"error":"not found"}')
            $ctx.Response.OutputStream.Write($msg, 0, $msg.Length)
            Write-Host "[404] GET /$safeName"
        }
        $ctx.Response.OutputStream.Close()
    }
} finally {
    $listener.Stop()
}
