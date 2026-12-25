<div align="center">

<img src="desktop/assets/anylink.png" alt="AnyLink Logo" width="96" height="96" />

# AnyLink

**Paste a link. Stream it instantly or download it at full speed.**

A clean, cross-platform universal downloader and inline media player for **Windows**, **Android**, and the **Web**.

[![Latest Release](https://img.shields.io/github/v/release/Nullscope12/AnyLink?style=for-the-badge&color=0ea5e9&label=Latest)](https://github.com/Nullscope12/AnyLink/releases/latest)
[![Windows](https://img.shields.io/badge/Windows-10%20%7C%2011-0078d4?style=for-the-badge&logo=windows&logoColor=white)](https://github.com/Nullscope12/AnyLink/releases/latest)
[![Android](https://img.shields.io/badge/Android-8.0%2B-3ddc84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/Nullscope12/AnyLink/releases/latest)

[Download Latest](https://github.com/Nullscope12/AnyLink/releases/latest) · [Features](#-highlights) · [Platforms](#-supported-links) · [Run From Source](#-for-developers)

</div>

---

## Downloads

Get the latest builds from **[GitHub Releases (v1.0.4)](https://github.com/Nullscope12/AnyLink/releases/tag/v1.0.4)**:

| Platform | File | Notes |
| :--- | :--- | :--- |
| **Windows (64-bit)** | [`AnyLink-Setup-v1.0.4.exe`](https://github.com/Nullscope12/AnyLink/releases/download/v1.0.4/AnyLink-Setup-v1.0.4.exe) | Self-contained installer — bundles runtime dependencies & auto-installs WebView2 if needed |
| **Android (`arm64-v8a`)** | [`AnyLink-Android-arm64.apk`](https://github.com/Nullscope12/AnyLink/releases/latest/download/AnyLink-Android-arm64.apk) | Recommended for modern phones (~76 MB) |
| **Android (`armeabi-v7a`)** | [`AnyLink-Android-armv7.apk`](https://github.com/Nullscope12/AnyLink/releases/latest/download/AnyLink-Android-armv7.apk) | For older 32-bit ARM phones (~69 MB) |

> **Built-in fast updates (Android):** Check the bell icon in the top-right corner of the app to download & verify new releases automatically over parallel HTTP/1.1 connections with SHA-256 verification and resume support.

---

## Highlights

| | Feature | What You Get |
| :--- | :--- | :--- |
| **Auto-Detect** | Instant Analysis | Paste any link and AnyLink automatically detects format, size, folders, and available servers — no manual steps. |
| **Turbo Speed** | Parallel Downloads | Up to **16× concurrent HTTP/1.1 streams** with adaptive host throttling and automatic resume when your network drops or switches. |
| **Watch First** | Inline Streaming | Stream videos and audio right inside the app (HLS, DASH, MP4, audio) with MX-style swipe controls on Android and smart recovery on desktop/web. |
| **Pick What You Need** | Folder & Server Pickers | Browse nested cloud folders, playlists, quality tiers, and mirror servers in a clean collapsible tree before downloading. |
| **One App, Everywhere** | Cross-Platform | Native Windows tray app with clipboard watcher, lightweight split Android APKs, local Web UI, and a Chrome/Edge companion extension. |

---

## Supported Links

- **Video & Social:** YouTube, Instagram (Reels, Posts, Carousels), X / Twitter, Facebook, Pinterest, Threads, TikTok, Vimeo, Dailymotion, Bilibili, Douyin, Kuaishou, SoundCloud, and 1000+ other sites via `yt-dlp`.
- **Cloud & File Hosts:** MEGA, Gofile, MediaFire, Pixeldrain (`.com`/`.dev`/`.net`), TeraBox, Yandex Disk, WeTransfer, SwissTransfer, Buzzheavier, FuckingFast, HubCloud, HubDrive, 4KHDHub, VidBox, and more.
- **Direct & Streams:** Resumable HTTP/HTTPS files, HLS (`.m3u8`), DASH (`.mpd`), and an optional **Site Video Scanner (Beta)** for dynamic web pages.

> **Note:** AnyLink works with public, open links. It does not bypass DRM, paywalls, private login-only content, takedowns, or human-verification/CAPTCHA checks.

---

## For Developers

<details>
<summary><b>Run Web App / PC Backend From Source</b></summary>

```powershell
python start.py
```
Or double-click **`Start AnyLink.bat`**.

</details>

<details>
<summary><b>Package Windows Installer</b></summary>

```powershell
python desktop/build_windows.py
```
Outputs the portable bundle in `dist/AnyLink/` and the installer in `dist/AnyLink-Setup-v<version>.exe`.

</details>

<details>
<summary><b>Chrome / Edge Companion Extension</b></summary>

Open `chrome://extensions` or `edge://extensions`, enable **Developer mode**, click **Load unpacked**, and select the `extension/` folder.

</details>

---

<div align="center">
  <sub>Built for fast, fuss-free downloads across desktop and mobile.</sub>
</div>
