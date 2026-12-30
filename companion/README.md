# PulseCast Windows 11 + OBS Setup

## Prerequisites
- **ADB** (`platform-tools` in PATH) with **USB Debugging** enabled on Galaxy A34 5G.
- **Python 3.8+** (standard library only, no `pip install` needed).
- **FFmpeg** in PATH (`winget install Gyan.FFmpeg`).
- **OBS Studio**.

## Quick Start
1. Plug Galaxy A34 into Windows 11 via USB.
2. Start **PulseCast** on the phone and tap **Start USB Stream** (or use the Quick Settings Tile).
3. On Windows 11, run:
   ```powershell
   adb forward tcp:27183 tcp:27183
   python companion/pulsecast_receiver.py --mode split
   ```
4. In **OBS Studio**, add **Media Source** inputs (uncheck *Local File*, set *Network Buffering* to `0 MB` or `1 MB`, check *Restart playback when source becomes active*):
   - **Gameplay Video**: `udp://127.0.0.1:27184`
   - **Game Audio**: `udp://127.0.0.1:27185`
   - **Phone Mic**: `udp://127.0.0.1:27186`

This gives you completely independent OBS Audio Mixer sliders for Game Audio and Phone Mic with zero echo back to your earphones.
