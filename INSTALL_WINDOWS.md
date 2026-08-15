# Windows build + Pixel 7a install

This project is intentionally set up so the heavy tooling stays on Windows. The Pixel only receives the final APK plus its normal app cache.

## 1. Install Android Studio

Use the current stable Windows build from Android Developers:

- https://developer.android.com/studio

During the installer/setup wizard:

- Keep Android Studio and Android SDK.
- An Android emulator / Android Virtual Device is not needed for this project; do not install it if the wizard makes it optional.
- No standalone JDK is needed; the build script prefers Android Studio's bundled JBR/JDK.

## 2. Install only the SDK components this project needs

Open Android Studio, then open the SDK Manager.

Typical path on Windows:

`File > Settings > Languages & Frameworks > Android SDK`

Install:

- SDK Platforms: `Android 16 (API 36)`
- SDK Tools: `Android SDK Build-Tools 36.0.0`
- SDK Tools: `Android SDK Platform-Tools`

You do **not** need:

- Android Emulator
- Android system images
- NDK
- CMake
- LLDB
- Flutter
- Node.js
- a separately installed FFmpeg executable

## 3. Unpack the project

Extract the ZIP to a simple path, for example:

```text
C:\dev\FrameLoopCaster
```

Avoid putting it in a deeply nested or network-synchronized directory for the first build.

## 4. Build the APK

Open PowerShell in the project directory:

```powershell
Set-ExecutionPolicy -Scope Process Bypass
.\bootstrap_build.ps1
```

The script:

1. Finds Android Studio's bundled Java runtime.
2. Finds the Android SDK.
3. Checks API 36 and Build-Tools 36.0.0.
4. Writes `local.properties` with the SDK path.
5. Downloads Gradle 9.4.1 once into `.tools`.
6. Lets Gradle download the Maven dependencies, including the prebuilt arm64 FFmpegKit AAR.
7. Builds the debug APK.
8. Copies it to:

```text
dist\FrameLoopCaster-debug.apk
```

No native C/C++ compilation takes place on Windows.

## 5. Enable USB debugging on the Pixel 7a

On the phone:

1. `Settings > About phone > Build number`
2. Tap `Build number` seven times.
3. Go to `Settings > System > Developer options`.
4. Enable `USB debugging`.
5. Connect the phone by USB.
6. Accept the RSA debugging authorization dialog on the Pixel.

## 6. Install/update the app

Back in PowerShell:

```powershell
.\install_pixel.ps1
```

Or build and install in one command:

```powershell
.\build_and_install.ps1
```

The install script runs `adb install -r`, so subsequent builds update the existing installation while preserving app data where Android permits it.

## 7. First use

1. Put the Pixel and The Frame on the same Wi-Fi/LAN.
2. Open `Frame Loop Caster`.
3. Tap `Choose folder` and grant access to the media directory.
4. Leave `Landscape first` enabled to sort by decreasing `width / height` ratio.
5. Tap `Discover TVs` and select the Samsung renderer.
6. Select a thumbnail.
7. Pinch and drag the large preview to set zoom and center.
8. Select `Loop` or `Loop + reverse`.
9. Tap `CAST`.
10. Tap `STOP` to stop the UPnP session and local stream.

The first use of a particular media + framing + mode preprocesses a cached 1080p H.264 clip. Reusing exactly the same configuration reuses the cache.

For ping-pong mode, the reverse half is generated in temporary one-second chunks and then joined. This avoids keeping the full reversed 1080p clip decoded in RAM. The temporary chunks are deleted after the cached ping-pong clip has been built.

## Troubleshooting

### `adb` says `unauthorized`

Unlock the Pixel, accept the RSA dialog, then rerun:

```powershell
.\install_pixel.ps1
```

If no dialog appears, toggle USB debugging off/on and reconnect the cable.

### The build says API 36 or Build-Tools 36.0.0 is missing

Return to Android Studio's SDK Manager and install the exact component named by the script.

### The TV is not discovered

Confirm phone and TV are on the same non-guest LAN and that Wi-Fi client/AP isolation is disabled. If BubbleUPnP can already see the same TV on this network, discovery should normally be possible here too.

### The TV is discovered but rejects playback

This is the most hardware-specific part of the project. Old Samsung DLNA generations differ in accepted HTTP/DIDL details. The app already retries `SetAVTransportURI` without DIDL metadata if the first request is rejected. If playback still fails, capture the exact status/error shown by the app; that is the useful input for the next compatibility patch.
