# PulseCast

Ultra-lightweight, low-CPU Android (Kotlin) + Flutter screen & dual-audio USB/ADB caster for **OBS Studio** on Windows 11 — no USB-C DisplayPort Alt Mode or Wi-Fi required.

## Features
- **Zero-Copy Hardware H.264 Encoding:** `VirtualDisplay` → `Surface` → `MediaCodec` (`video/avc` CBR, 720p/1080p, 30/60 FPS, 4–12 Mbps).
- **Earphone-Safe Dual Audio:**
  - **Channel 1 (Game Audio):** `AudioPlaybackCaptureConfiguration` (`USAGE_GAME`, `USAGE_MEDIA`) at 48 kHz stereo PCM without muting local earphones.
  - **Channel 2 (Phone Mic):** Separate `AudioRecord` (`VOICE_COMMUNICATION`) at 48 kHz mono PCM.
- **USB / ADB Transport (`127.0.0.1:27183`):** Binary-framed 3-channel TCP stream over `adb forward tcp:27183 tcp:27183`.
- **Android 14/15/16 Compliant:** Headless `ForegroundService` (`mediaProjection|microphone`), live notification status with **Pause/Resume/Stop** actions, and a **Quick Settings Tile**.
- **Optional Round Buffer:** 60s / 48 MB capped ring buffer with zero-reencode `MediaMuxer` `.mp4` export.
- **Windows 11 Companion (`companion/pulsecast_receiver.py`):** Auto-detects ADB & FFmpeg/FFplay, forwards port `27183`, and feeds OBS with `--mode zero` (~20 ms glass-to-glass video via `ffplay` Window Capture + zero-delay UDP audio), `--mode split`, or `--mode mpegts`.

## Quick Start

### 1. Build & Install on Android (10+)
```powershell
flutter run --release
```

### 2. Run Windows 11 Companion
Prerequisites: **ADB** (`platform-tools`), **Python 3.8+**, and **FFmpeg** (`winget install Gyan.FFmpeg`).
```powershell
python companion/pulsecast_receiver.py --mode zero
```

### 3. Add to OBS Studio
- **Video:** Window Capture → `[PulseCast Live]`
- **Game Audio:** Media Source (uncheck *Local File*, Network Buffering `0 MB`) → `udp://127.0.0.1:27185`
- **Phone Mic:** Media Source → `udp://127.0.0.1:27186`

## License
[MIT](LICENSE)
