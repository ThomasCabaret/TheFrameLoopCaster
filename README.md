# Frame Loop Caster

Small personal Android app for a Pixel 7a + older Samsung The Frame / DLNA MediaRenderer.

## What v0.2 does

- Choose one folder through Android's Storage Access Framework.
- List image and video files in that folder with asynchronously loaded, in-memory cached thumbnails.
  Duplicate thumbnail jobs caused by progressive scan updates are coalesced.
- Sort media by `width / height` descending (most landscape first), or newest first.
- Select a media item and set framing with pinch-to-zoom + drag-to-center. Standard framing can
  zoom out from edge-to-edge cover to a complete-image fit with black bars.
- For narrow media, optional Dual view places a height-fitted original at left and a synchronized,
  zoomable/croppable copy in the remaining area at right. It is offered only when at least one third
  of the TV canvas remains available for the right copy.
- Open the framing preview in a landscape full-screen setup mode, then return with `Done` or Back.
- Discover UPnP/DLNA MediaRenderer devices on the LAN.
- Prepare a TV-friendly H.264 file in app cache. The canvas aspect is read from UPnP/vendor TV
  metadata when exposed; Samsung's local device API is also probed. A transparent 16:9 / 1920x1080
  fallback is used when the renderer does not report its screen size.
- Loop mode: forward clip repeated indefinitely.
- Loop + reverse mode: forward then reverse (ping-pong), then repeated indefinitely.
- Stream the prepared clip as one continuous MPEG-TS HTTP stream and start it through UPnP AVTransport.
- Hold a partial CPU wake lock while casting so the local pipeline is not suspended merely because the screen turns off.
- Keep an active cast in a lightweight media-playback foreground service. Opening the folder picker,
  rotating the setup editor, backgrounding or recreating the activity does not own or stop the cast;
  `STOP` in the app or the casting notification remains the explicit end action.
- Prepare a newly selected cast while the current one keeps playing. Once the new HTTP stream is
  ready, switch the TV directly to it and retire the old local pipeline without sending an
  intermediate AVTransport `Stop` to the same renderer.
- Images are turned into a one-second H.264 still clip and streamed the same way.

The TV sees one long/live playback session. The app does not send a new `Play` command for every loop.

## Deliberate constraints

- Loop mode preserves source audio when present and converts it to TV-friendly AAC.
- In Loop + reverse mode, the picture runs forward then backward while the original audio plays
  forward twice. Silent media and images receive a silent AAC compatibility track.
- Ping-pong mode is limited to clips <= 60 seconds. Reverse generation is split into one-second temporary chunks so the FFmpeg `reverse` filter never has to buffer the full clip in RAM.
- Folder scan is one directory level, not recursive.
- Framing is chosen before starting the cast. Changing framing while a cast is already running is not live.
- Output is limited to a 1920x1080 envelope, 30 fps, H.264 Main profile. A TV-reported aspect ratio
  may reduce one dimension while keeping within that compatibility envelope.
- Build is arm64-v8a only, intentionally optimized for the Pixel 7a.
- UPnP behavior varies between Samsung generations. The code is complete, but it cannot be hardware-tested here against your exact The Frame. If the TV rejects the stream, the likely iteration point is the DLNA metadata / HTTP response, not the loop engine.

## Windows setup

Install only Android Studio. You do not need a standalone JDK, NDK, CMake, FFmpeg executable, emulator, Git, Node.js, Flutter, etc.

In Android Studio:

1. Open `Settings > Languages & Frameworks > Android SDK` (the exact menu wording can vary slightly).
2. SDK Platforms: install `Android 16 (API 36)`.
3. SDK Tools: install `Android SDK Build-Tools 36.0.0` and `Android SDK Platform-Tools`.
4. Do not install the emulator, NDK or CMake for this project.

The first build downloads Gradle and Maven dependencies. FFmpegKit is pulled as a prebuilt AAR, so there is no native compilation on Windows.

## Build

Open PowerShell in this directory and run:

```powershell
Set-ExecutionPolicy -Scope Process Bypass
.\bootstrap_build.ps1
```

The script creates:

```text
dist\FrameLoopCaster-debug.apk
```

The first run also downloads Gradle 9.4.1 into `.tools` (~140 MB). Android/Gradle dependencies are cached outside the APK by the normal Gradle cache.

## Pixel 7a setup and install

On the Pixel:

1. `Settings > About phone > Build number`: tap 7 times.
2. `Settings > System > Developer options > USB debugging`: enable it.
3. Connect the Pixel by USB and accept the RSA authorization prompt.

Then on Windows:

```powershell
.\install_pixel.ps1
```

Or build + install in one command:

```powershell
.\build_and_install.ps1
```

After installation, Android Studio and the PC are no longer needed to use the app.

## Use

1. Put Pixel and The Frame on the same LAN/Wi-Fi.
2. Open `Frame Loop Caster`.
3. `Choose folder` and select the media directory.
4. Leave `Landscape first` enabled if desired.
5. `Discover TVs`, then select the Samsung renderer.
6. Tap an image/video thumbnail.
7. Pinch/drag the large preview to set zoom and center. Pinch outward far enough to fit the whole
   image with black bars. Double-tap or use `Reset framing` to reset.
8. For eligible narrow media, enable `Dual view` to frame the copy at right.
9. Use `Full-screen setup` for a landscape editor; tap `Done` when framing is ready.
10. Choose `Loop` or `Loop + reverse`.
11. Tap `CAST`.
12. `STOP` ends AVTransport and the local stream.

`Loop` and `Loop + reverse` are an exclusive radio group. While scanning, discovering, loading or
preparing, the bottom status strip turns amber and displays an indeterminate progress indicator; it
returns to a light neutral/green background when the operation is complete. Android's white status
icons are drawn over a dedicated dark system-bar band.

Prepared media is cached by media URI + modification time + mode + output format + layout + framing,
so casting the exact same setup again skips preprocessing. Each entry is a complete output-resolution
MP4; these files, not thumbnails, account for almost all app cache use. The button displays the current
prepared-cache size. The cache is LRU-bounded to 512 MiB and automatically removes the oldest prepared
clips; one exceptionally large current clip may temporarily exceed the limit. `Clear cache` removes all
prepared and temporary files.

Gallery thumbnails are requested at 420x280 and held only in a RAM LRU capped at about 64 MiB. The
selected-media preview is requested at 1280x720 and is also RAM-only. Android's media provider may keep
its own system-managed thumbnail cache, but Frame Loop Caster does not write UHD thumbnail files.

## Streaming and resource use

The prepared MP4 is read repeatedly and remuxed (not re-encoded) into one continuous MPEG-TS stream.
The TV pulls that stream over the local Wi-Fi for as long as casting remains active, so the compressed
video bytes do cross the LAN again on every loop. This consumes no Internet allowance and creates no
cloud traffic. It does use local Wi-Fi bandwidth roughly equal to the encoded bitrate, keeps a small HTTP
server and FFmpeg remux process alive, and holds a partial CPU wake lock. The steady-state CPU cost is
low compared with preparation because H.264/AAC are copied, but Wi-Fi and the wake lock still consume
phone battery. `STOP` ends all of this immediately.

## Architecture

```text
Pixel media URI
    |
    | SAF
    v
FFmpegKit preprocessing (once per framing/mode)
    |
    | H.264 MP4 cache
    v
FFmpeg stream_loop -> named pipe -> local HTTP MPEG-TS server
                                      |
                                      | http://Pixel-IP:port/live.ts
                                      v
                         UPnP AVTransport SetAVTransportURI + Play
                                      |
                                      v
                                Samsung The Frame
```

## Dependency note

The project uses `dev.ffmpegkit-maintained:ffmpeg-kit-min-gpl:8.1.7`, an actively maintained Maven Central drop-in for the FFmpegKit Java API. It includes x264 and ships Android arm64 binaries, so no NDK/CMake build is required on Windows. The original Arthenica FFmpegKit project is retired; this project intentionally does not depend on its removed Maven artifacts.
