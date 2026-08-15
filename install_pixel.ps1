$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

function Fail($msg) {
    Write-Host "ERROR: $msg" -ForegroundColor Red
    exit 1
}

$adb = $null
if ($env:ANDROID_HOME -and (Test-Path "$env:ANDROID_HOME\platform-tools\adb.exe")) {
    $adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
} else {
    $defaultAdb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
    if (Test-Path $defaultAdb) { $adb = $defaultAdb }
}
if (-not $adb) {
    $cmd = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($cmd) { $adb = $cmd.Source }
}
if (-not $adb) { Fail "adb not found. Install Android SDK Platform-Tools from Android Studio SDK Manager." }

$apk = Join-Path $PSScriptRoot "dist\FrameLoopCaster-debug.apk"
if (-not (Test-Path $apk)) { Fail "APK not found. Run .\bootstrap_build.ps1 first." }

Write-Host "Connected Android devices:"
& $adb devices
Write-Host ""
Write-Host "Installing/updating Frame Loop Caster..."
& $adb install -r $apk
if ($LASTEXITCODE -ne 0) { Fail "adb install failed. Check the Pixel USB-debugging authorization dialog." }
Write-Host "Installed." -ForegroundColor Green
