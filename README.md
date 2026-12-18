# AnyLink for Android — v1.0.0

**AnyLink** is a universal video, audio (MP3), and direct file downloader with a built-in inline streaming player for Android.

## Download (Latest: v1.0.0)

| Architecture | File | Size | Notes |
| --- | --- | --- | --- |
| **ARM64 (Recommended — modern phones)** | [`AnyLink-Android-arm64.apk`](https://github.com/Nullscope12/AnyLink/releases/download/v1.0.0/AnyLink-Android-arm64.apk) | ~75.3 MB | For most 64-bit Android devices (`arm64-v8a`) |
| **ARMv7 (Older 32-bit phones)** | [`AnyLink-Android-armv7.apk`](https://github.com/Nullscope12/AnyLink/releases/download/v1.0.0/AnyLink-Android-armv7.apk) | ~68.9 MB | For 32-bit ARM Android devices (`armeabi-v7a`) |

> **Upgrading from an earlier test APK?** Uninstall the previous test build first before installing `v1.0.0`. From `v1.0.0` onward, in-app OTA updates work directly from the notification bell in the top-right corner.

## Highlights

- **Universal Media & Direct File Support**: Download videos, audio, and direct files across major platforms (YouTube, Instagram, Pinterest, TeraBox, Bilibili, Dailymotion, Vimeo, and more) plus direct HTTP/HTTPS URLs.
- **Auto-Analyze on Paste**: Paste a link to inspect media info, select Video (MP4), Audio (MP3), or Direct File, rename the output, set trim timestamps, or toggle subtitles and cover art.
- **16x Turbo Parallel Downloads**: Accelerate resumable downloads with up to 16 parallel HTTP `Range` connections, pause/resume across network changes, and run up to 10 concurrent queue downloads.
- **Inline Streaming Player**: Gesture-driven player with vertical swipe controls for brightness and volume, horizontal swipe seeking, double-tap `+/-10s` skip, speed controls, and landscape playback.
- **WebView Site Video Scanner**: Built-in optional page scanner for JS-protected streaming sites.
- **Fast In-App OTA Updates**: Top-right notification bell checks for new releases and downloads APK updates using the 16x multi-thread downloader with SHA-256 verification.
