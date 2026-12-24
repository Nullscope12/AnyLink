# AnyLink — Universal Video, MP3 & Direct File Downloader

AnyLink is a cross-platform universal downloader for **Windows Desktop** and **Android**, supporting 1000+ video/audio platforms (`yt-dlp` + `FFmpeg` + `curl_cffi` TLS impersonation), cloud file hosts (MEGA, MediaFire, Gofile, TeraBox, Pixeldrain, Yandex Disk, WeTransfer, SwissTransfer, etc.), and direct resumable HTTP/HTTPS downloads with Turbo multi-thread pause & resume.

## Downloads
Grab the latest release from [GitHub Releases](https://github.com/Nullscope12/AnyLink/releases/latest):
- **Windows Desktop Installer**: `AnyLink-Setup-v1.0.3.exe` (self-contained — bundles Python runtime, `yt-dlp`, `curl_cffi`, `gallery-dl`, `streamlink`, `FFmpeg`, `FFprobe`, and auto-installs Microsoft Edge WebView2 Runtime if missing)
- **Android APK (`arm64-v8a`)**: `AnyLink-Android-arm64.apk` (most modern phones)
- **Android APK (`armeabi-v7a`)**: `AnyLink-Android-armv7.apk` (older 32-bit ARM phones)

## Key Features
- **Universal Link & Playlist Support**: YouTube, Instagram (Reels, Posts, Carousels, Share links), X/Twitter, Pinterest, Threads, TikTok, Vimeo, Dailymotion, Bilibili, Douyin, Kuaishou, SoundCloud, and more.
- **Cloud & File-Host Folder Pickers**: MEGA.nz (recursive nested folders & parallel AES-128-CTR decryption), MediaFire, Gofile, Pixeldrain (`.com`/`.dev`/`.net`), TeraBox, Yandex Disk, WeTransfer, SwissTransfer, Filebin, and more.
- **Inline Streaming Player**: Stream videos & audio directly inside the app (HLS, DASH, progressive MP4, MEGA proxy) with MX-style gesture controls on Android.
- **Turbo Multi-Thread Downloads & Auto-Resume**: Parallel HTTP/1.1 `Range` streams, natural numeric sorting, sliding speed smoothing, and automatic network-change resume.
- **Chrome / Edge Companion Extension**: Located in `extension/` — load unpacked in `chrome://extensions` or `edge://extensions`.

## Running From Source (PC)
```powershell
python start.py
```
Or double-click **`Start AnyLink.bat`**.

## Packaging (Windows Installer)
```powershell
python desktop/build_windows.py
```
Builds `dist/AnyLink/AnyLink.exe` via PyInstaller and compiles `dist/AnyLink-Setup-v<version>.exe` via Inno Setup 6.

## Building & Publishing Android OTA Updates
```powershell
python push_update.py --bump --notes "Release notes"
```
Requires a `GITHUB_TOKEN` in `.release.env` (never committed).
