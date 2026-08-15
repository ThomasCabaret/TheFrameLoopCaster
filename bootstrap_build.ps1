$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

function Fail($msg) {
    Write-Host "ERROR: $msg" -ForegroundColor Red
    exit 1
}

# Android Studio ships its own JDK/JBR. Prefer it so no standalone JDK install is needed.
if (-not $env:JAVA_HOME) {
    $studioJbr = "C:\Program Files\Android\Android Studio\jbr"
    if (Test-Path "$studioJbr\bin\java.exe") {
        $env:JAVA_HOME = $studioJbr
        $env:Path = "$env:JAVA_HOME\bin;$env:Path"
    }
}
if (-not (Get-Command java.exe -ErrorAction SilentlyContinue)) {
    Fail "Java not found. Install Android Studio, or set JAVA_HOME to Android Studio\jbr."
}

if (-not $env:ANDROID_HOME) {
    $defaultSdk = Join-Path $env:LOCALAPPDATA "Android\Sdk"
    if (Test-Path $defaultSdk) { $env:ANDROID_HOME = $defaultSdk }
}
if (-not $env:ANDROID_HOME -or -not (Test-Path $env:ANDROID_HOME)) {
    Fail "Android SDK not found. Open Android Studio > SDK Manager and install the Android SDK."
}

$platformJar = Join-Path $env:ANDROID_HOME "platforms\android-36\android.jar"
$buildTools = Join-Path $env:ANDROID_HOME "build-tools\36.0.0"
if (-not (Test-Path $platformJar)) {
    Fail "Android 16 / API 36 SDK Platform is missing. Android Studio > Settings > Android SDK > SDK Platforms > Android 16 (API 36)."
}
if (-not (Test-Path $buildTools)) {
    Fail "Android SDK Build-Tools 36.0.0 is missing. Android Studio > Settings > Android SDK > SDK Tools > Show Package Details > 36.0.0."
}

# Make SDK discovery deterministic for Gradle, even if Android Studio did not create local.properties.
$sdkForGradle = ($env:ANDROID_HOME -replace "\\", "/") -replace ":", "\:"
Set-Content -Path (Join-Path $PSScriptRoot "local.properties") -Value "sdk.dir=$sdkForGradle" -Encoding ASCII

$tools = Join-Path $PSScriptRoot ".tools"
$gradleRoot = Join-Path $tools "gradle-9.4.1"
$gradleBat = Join-Path $gradleRoot "bin\gradle.bat"
if (-not (Test-Path $gradleBat)) {
    New-Item -ItemType Directory -Force -Path $tools | Out-Null
    $zip = Join-Path $tools "gradle-9.4.1-bin.zip"
    Write-Host "Downloading Gradle 9.4.1 once (~140 MB)..."
    Invoke-WebRequest -Uri "https://services.gradle.org/distributions/gradle-9.4.1-bin.zip" -OutFile $zip
    Write-Host "Extracting Gradle..."
    Expand-Archive -Path $zip -DestinationPath $tools -Force
    Remove-Item $zip -Force
}

Write-Host "Building debug APK..."
& $gradleBat --no-daemon :app:assembleDebug
if ($LASTEXITCODE -ne 0) { Fail "Gradle build failed." }

$apk = Join-Path $PSScriptRoot "app\build\outputs\apk\debug\app-debug.apk"
if (-not (Test-Path $apk)) { Fail "Build completed but APK was not found at $apk" }
New-Item -ItemType Directory -Force -Path (Join-Path $PSScriptRoot "dist") | Out-Null
$dest = Join-Path $PSScriptRoot "dist\FrameLoopCaster-debug.apk"
Copy-Item $apk $dest -Force
Write-Host ""
Write-Host "APK ready: $dest" -ForegroundColor Green
