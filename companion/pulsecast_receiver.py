#!/usr/bin/env python3
"""
PulseCast Windows 11 Companion Receiver (Elgato Zero-Latency Edition)
Automatically checks ADB & FFmpeg/FFplay, forwards TCP port 27183 over USB,
demuxes Video + Game Audio + Mic Audio with zero container buffering.

Modes:
  --mode zero   (Default) ~20ms glass-to-glass video via FFplay window (use OBS Window Capture)
                + zero-delay UDP audio feeds for OBS Media Sources.
  --mode split  3 zero-delay UDP MPEG-TS feeds for OBS Media Sources.
  --mode mpegts Single combined UDP MPEG-TS feed.
"""

import argparse
import glob
import os
import shutil
import socket
import struct
import subprocess
import sys
import time

HEADER_FMT = ">Bqi"  # 1-byte channel, 8-byte pts_ns, 4-byte payload_len
HEADER_SIZE = struct.calcsize(HEADER_FMT)

CH_H264 = 0
CH_GAME_AUDIO = 1
CH_MIC_AUDIO = 2

FFMPEG_VIDEO_PORT = 27190
FFMPEG_GAME_PORT = 27191
FFMPEG_MIC_PORT = 27192

FFMPEG_BIN = "ffmpeg"
FFPLAY_BIN = "ffplay"


def find_binary(name: str) -> str | None:
    found = shutil.which(name)
    if found:
        return found
    local_app = os.environ.get("LOCALAPPDATA", "")
    exe = f"{name}.exe"
    candidates = [
        os.path.join(local_app, "Microsoft", "WinGet", "Links", exe),
        *glob.glob(os.path.join(local_app, "Microsoft", "WinGet", "Packages", "Gyan.FFmpeg*", "**", "bin", exe), recursive=True),
        rf"C:\ffmpeg\bin\{exe}",
    ]
    for path in candidates:
        if path and os.path.isfile(path):
            return path
    return None


def check_dependencies(mode: str) -> bool:
    global FFMPEG_BIN, FFPLAY_BIN
    ffmpeg_path = find_binary("ffmpeg")
    if not ffmpeg_path:
        print("[ERROR] FFmpeg was not found in your PATH.")
        print("        Install it in PowerShell with: winget install Gyan.FFmpeg")
        return False
    FFMPEG_BIN = ffmpeg_path

    if mode == "zero":
        ffplay_path = find_binary("ffplay")
        if not ffplay_path:
            print("[ERROR] FFplay was not found next to FFmpeg. Use --mode split instead.")
            return False
        FFPLAY_BIN = ffplay_path

    if not shutil.which("adb"):
        print("[ERROR] ADB (Android Debug Bridge) was not found in your PATH.")
        return False
    return True


def check_adb_and_forward(adb_port: int) -> tuple[bool, str]:
    try:
        res = subprocess.run(["adb", "devices"], capture_output=True, text=True, timeout=5)
    except Exception as exc:
        return False, f"Could not run 'adb devices': {exc}"

    lines = [ln.strip() for ln in res.stdout.splitlines()[1:] if ln.strip()]
    if not lines:
        return False, "No Android phone detected over USB. Plug in USB cable & enable USB Debugging."

    for ln in lines:
        parts = ln.split()
        if len(parts) >= 2:
            serial, state = parts[0], parts[1]
            if state == "unauthorized":
                return False, f"Phone ({serial}) is UNAUTHORIZED. Unlock phone and tap 'Allow USB debugging'."
            if state == "offline":
                return False, f"Phone ({serial}) is OFFLINE. Replug the USB cable."
            if state == "device":
                fwd = subprocess.run(
                    ["adb", "forward", f"tcp:{adb_port}", f"tcp:{adb_port}"],
                    capture_output=True,
                    text=True,
                    timeout=5,
                )
                if fwd.returncode != 0:
                    err = fwd.stderr.strip() or fwd.stdout.strip()
                    return False, f"ADB port forward failed: {err}"
                return True, f"Phone {serial} linked (ADB port {adb_port} forwarded)."

    return False, f"Unexpected ADB state: {lines}"


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("Stream closed by phone")
        buf.extend(chunk)
    return bytes(buf)


def connect_local_input(port: int) -> socket.socket:
    for _ in range(60):
        try:
            s = socket.create_connection(("127.0.0.1", port), timeout=2.0)
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            return s
        except OSError:
            time.sleep(0.1)
    raise RuntimeError(f"Decoder/muxer did not open local input port {port}")


def launch_pipeline(mode: str, out_host: str, base_udp_port: int) -> list[subprocess.Popen]:
    procs: list[subprocess.Popen] = []

    low_latency_mpegts_flags = [
        "-flush_packets", "1",
        "-muxdelay", "0",
        "-muxpreload", "0",
    ]

    if mode == "zero":
        # Ultra-low-latency direct render window (~20ms) for OBS Window Capture
        # -vf setpts=0 forces immediate display on decode (avoids ffplay's 25fps raw-H264 pacing queue)
        vid_cmd = [
            FFPLAY_BIN, "-hide_banner", "-loglevel", "error",
            "-window_title", "PulseCast Live",
            "-fflags", "nobuffer",
            "-flags", "low_delay",
            "-probesize", "32",
            "-analyzeduration", "0",
            "-framedrop",
            "-vf", "setpts=0",
            "-f", "h264",
            "-i", f"tcp://127.0.0.1:{FFMPEG_VIDEO_PORT}?listen=1",
        ]
        procs.append(subprocess.Popen(vid_cmd))
    elif mode == "split":
        vid_cmd = [
            FFMPEG_BIN, "-hide_banner", "-loglevel", "error",
            "-fflags", "nobuffer", "-flags", "low_delay",
            "-probesize", "32", "-analyzeduration", "0",
            "-f", "h264", "-i", f"tcp://127.0.0.1:{FFMPEG_VIDEO_PORT}?listen=1",
            "-c:v", "copy",
            *low_latency_mpegts_flags,
            "-f", "mpegts", f"udp://{out_host}:{base_udp_port}?pkt_size=1316",
        ]
        procs.append(subprocess.Popen(vid_cmd))
    else:
        cmd = [
            FFMPEG_BIN, "-hide_banner", "-loglevel", "error",
            "-fflags", "nobuffer", "-flags", "low_delay",
            "-probesize", "32", "-analyzeduration", "0",
            "-f", "h264", "-i", f"tcp://127.0.0.1:{FFMPEG_VIDEO_PORT}?listen=1",
            "-f", "s16le", "-ar", "48000", "-ac", "2", "-i", f"tcp://127.0.0.1:{FFMPEG_GAME_PORT}?listen=1",
            "-f", "s16le", "-ar", "48000", "-ac", "1", "-i", f"tcp://127.0.0.1:{FFMPEG_MIC_PORT}?listen=1",
            "-map", "0:v:0", "-map", "1:a:0", "-map", "2:a:0",
            "-c:v", "copy",
            "-c:a", "aac", "-b:a", "128k",
            *low_latency_mpegts_flags,
            "-f", "mpegts", f"udp://{out_host}:{base_udp_port}?pkt_size=1316",
        ]
        procs.append(subprocess.Popen(cmd))
        return procs

    # Zero & Split modes both output independent zero-delay UDP audio tracks
    game_cmd = [
        FFMPEG_BIN, "-hide_banner", "-loglevel", "error",
        "-fflags", "nobuffer", "-probesize", "32", "-analyzeduration", "0",
        "-f", "s16le", "-ar", "48000", "-ac", "2", "-i", f"tcp://127.0.0.1:{FFMPEG_GAME_PORT}?listen=1",
        "-c:a", "aac", "-b:a", "128k",
        *low_latency_mpegts_flags,
        "-f", "mpegts", f"udp://{out_host}:{base_udp_port + 1}?pkt_size=1316",
    ]
    mic_cmd = [
        FFMPEG_BIN, "-hide_banner", "-loglevel", "error",
        "-fflags", "nobuffer", "-probesize", "32", "-analyzeduration", "0",
        "-f", "s16le", "-ar", "48000", "-ac", "1", "-i", f"tcp://127.0.0.1:{FFMPEG_MIC_PORT}?listen=1",
        "-c:a", "aac", "-b:a", "96k",
        *low_latency_mpegts_flags,
        "-f", "mpegts", f"udp://{out_host}:{base_udp_port + 2}?pkt_size=1316",
    ]
    procs.append(subprocess.Popen(game_cmd))
    procs.append(subprocess.Popen(mic_cmd))
    return procs


def print_obs_info(mode: str, udp_port: int) -> None:
    print("------------------------------------------------------------")
    if mode == "zero":
        print("OBS Studio Setup (Elgato Zero-Latency Mode):")
        print("  1. Video      : Add 'Window Capture' -> [PulseCast Live]")
        print(f"  2. Game Audio : Add 'Media Source'   -> udp://127.0.0.1:{udp_port + 1}")
        print(f"  3. Phone Mic  : Add 'Media Source'   -> udp://127.0.0.1:{udp_port + 2}")
    elif mode == "split":
        print("OBS Studio Media Source URLs (uncheck 'Local File', Buffer = 0 MB):")
        print(f"  1. Gameplay Video : udp://127.0.0.1:{udp_port}")
        print(f"  2. Game Audio     : udp://127.0.0.1:{udp_port + 1}")
        print(f"  3. Phone Mic      : udp://127.0.0.1:{udp_port + 2}")
    else:
        print("OBS Studio Media Source URL:")
        print(f"  1. Combined Feed  : udp://127.0.0.1:{udp_port}")
    print("------------------------------------------------------------")


def main() -> None:
    parser = argparse.ArgumentParser(description="PulseCast Windows 11 OBS Receiver")
    parser.add_argument("--adb-port", type=int, default=27183, help="Local ADB forwarded TCP port")
    parser.add_argument("--udp-port", type=int, default=27184, help="Base UDP output port for OBS Media Source")
    parser.add_argument(
        "--mode",
        choices=["zero", "split", "mpegts"],
        default="zero",
        help="zero: ~20ms FFplay window + UDP audio (default); split: 3 UDP sources; mpegts: 1 muxed source",
    )
    args = parser.parse_args()

    print("=== PulseCast Windows 11 Receiver ===")
    if not check_dependencies(args.mode):
        sys.exit(1)

    procs: list[subprocess.Popen] = []
    vid_sock = game_sock = mic_sock = None
    src = None

    try:
        print(f"[INIT] Starting zero-buffer pipeline ({args.mode} mode)...")
        procs = launch_pipeline(args.mode, "127.0.0.1", args.udp_port)
        vid_sock = connect_local_input(FFMPEG_VIDEO_PORT)
        game_sock = connect_local_input(FFMPEG_GAME_PORT)
        mic_sock = connect_local_input(FFMPEG_MIC_PORT)
        print_obs_info(args.mode, args.udp_port)

        last_msg = ""
        while True:
            ok, msg = check_adb_and_forward(args.adb_port)
            if not ok:
                if msg != last_msg:
                    print(f"[SEARCHING] {msg}")
                    last_msg = msg
                time.sleep(1.5)
                continue

            if msg != last_msg:
                print(f"[OK] {msg}")
                last_msg = msg

            print(f"[SEARCHING] Waiting for PulseCast to start on phone (127.0.0.1:{args.adb_port})...")

            while True:
                try:
                    src = socket.create_connection(("127.0.0.1", args.adb_port), timeout=5.0)
                    src.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    src.settimeout(None)

                    hdr = recv_exact(src, HEADER_SIZE)
                    ch_id, _pts_ns, length = struct.unpack(HEADER_FMT, hdr)
                    if length <= 0 or length > 16 * 1024 * 1024:
                        raise ValueError(f"Invalid frame length: {length}")
                    payload = recv_exact(src, length)

                    print("[CONNECTED] Zero-latency stream active!")
                    if ch_id == CH_H264:
                        vid_sock.sendall(payload)
                    elif ch_id == CH_GAME_AUDIO:
                        game_sock.sendall(payload)
                    elif ch_id == CH_MIC_AUDIO:
                        mic_sock.sendall(payload)

                    bytes_rx = HEADER_SIZE + length
                    v_pkts = 1 if ch_id == CH_H264 else 0
                    g_pkts = 1 if ch_id == CH_GAME_AUDIO else 0
                    m_pkts = 1 if ch_id == CH_MIC_AUDIO else 0
                    last_log = time.monotonic()

                    while True:
                        hdr = recv_exact(src, HEADER_SIZE)
                        ch_id, _pts_ns, length = struct.unpack(HEADER_FMT, hdr)
                        if length <= 0 or length > 16 * 1024 * 1024:
                            raise ValueError(f"Invalid frame length: {length}")
                        payload = recv_exact(src, length)

                        bytes_rx += HEADER_SIZE + length
                        if ch_id == CH_H264:
                            vid_sock.sendall(payload)
                            v_pkts += 1
                        elif ch_id == CH_GAME_AUDIO:
                            game_sock.sendall(payload)
                            g_pkts += 1
                        elif ch_id == CH_MIC_AUDIO:
                            mic_sock.sendall(payload)
                            m_pkts += 1

                        now = time.monotonic()
                        if now - last_log >= 2.0:
                            dt = now - last_log
                            kbps = (bytes_rx * 8) / (dt * 1000.0)
                            fps = v_pkts / dt
                            print(
                                f"[LIVE] {kbps:6.0f} kbps | Video: {fps:4.1f} fps | "
                                f"GameAudio: {g_pkts:3d} | Mic: {m_pkts:3d}   ",
                                end="\r",
                                flush=True,
                            )
                            bytes_rx = v_pkts = g_pkts = m_pkts = 0
                            last_log = now

                except (ConnectionError, OSError, TimeoutError):
                    if src:
                        try:
                            src.close()
                        except OSError:
                            pass
                        src = None
                    adb_ok, adb_msg = check_adb_and_forward(args.adb_port)
                    if not adb_ok:
                        print(f"\n[DISCONNECTED] {adb_msg}")
                        last_msg = adb_msg
                        break
                    time.sleep(1.0)

    except KeyboardInterrupt:
        print("\n[PulseCast] Stopped by user.")
    except Exception as exc:
        print(f"\n[ERROR] Unexpected failure: {exc}")
    finally:
        for s in (src, vid_sock, game_sock, mic_sock):
            if s:
                try:
                    s.close()
                except OSError:
                    pass
        for p in procs:
            try:
                p.terminate()
            except Exception:
                pass


if __name__ == "__main__":
    main()
