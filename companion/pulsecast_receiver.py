#!/usr/bin/env python3
"""
PulseCast Windows 11 Companion Receiver (Elgato Zero-Latency Edition)
Supports H.264 & HEVC (auto-detected via Channel 3 META), USB & Wireless ADB,
and zero-buffer FFplay/OBS output.
"""

import argparse
import glob
import json
import os
import shutil
import socket
import struct
import subprocess
import sys
import time

HEADER_FMT = ">Bqi"  # 1-byte channel, 8-byte pts_ns, 4-byte payload_len
HEADER_SIZE = struct.calcsize(HEADER_FMT)

CH_VIDEO = 0
CH_GAME_AUDIO = 1
CH_MIC_AUDIO = 2
CH_META = 3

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


def check_adb_and_forward(adb_port: int, wireless_target: str = "") -> tuple[bool, str]:
    if wireless_target:
        subprocess.run(["adb", "connect", wireless_target], capture_output=True, text=True, timeout=5)

    try:
        res = subprocess.run(["adb", "devices"], capture_output=True, text=True, timeout=5)
    except Exception as exc:
        return False, f"Could not run 'adb devices': {exc}"

    lines = [ln.strip() for ln in res.stdout.splitlines()[1:] if ln.strip()]
    if not lines:
        return False, "No Android phone detected. Connect USB cable (or pass --wireless IP:PORT)."

    for ln in lines:
        parts = ln.split()
        if len(parts) >= 2:
            serial, state = parts[0], parts[1]
            if state == "unauthorized":
                return False, f"Phone ({serial}) is UNAUTHORIZED. Unlock phone and tap 'Allow USB debugging'."
            if state == "offline":
                return False, f"Phone ({serial}) is OFFLINE. Replug USB or reconnect wireless ADB."
            if state == "device":
                fwd = subprocess.run(
                    ["adb", "-s", serial, "forward", f"tcp:{adb_port}", f"tcp:{adb_port}"],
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


def launch_video_proc(mode: str, codec: str, out_host: str, base_udp_port: int) -> subprocess.Popen:
    fmt = "hevc" if codec == "hevc" else "h264"
    if mode == "zero":
        cmd = [
            FFPLAY_BIN, "-hide_banner", "-loglevel", "error",
            "-window_title", "PulseCast Live",
            "-fflags", "nobuffer",
            "-flags", "low_delay",
            "-probesize", "32",
            "-analyzeduration", "0",
            "-framedrop",
            "-vf", "setpts=0",
            "-f", fmt,
            "-i", f"tcp://127.0.0.1:{FFMPEG_VIDEO_PORT}?listen=1",
        ]
    elif mode == "split":
        cmd = [
            FFMPEG_BIN, "-hide_banner", "-loglevel", "error",
            "-fflags", "nobuffer", "-flags", "low_delay",
            "-probesize", "32", "-analyzeduration", "0",
            "-f", fmt, "-i", f"tcp://127.0.0.1:{FFMPEG_VIDEO_PORT}?listen=1",
            "-c:v", "copy",
            "-flush_packets", "1", "-muxdelay", "0", "-muxpreload", "0",
            "-f", "mpegts", f"udp://{out_host}:{base_udp_port}?pkt_size=1316",
        ]
    else:
        cmd = [
            FFMPEG_BIN, "-hide_banner", "-loglevel", "error",
            "-fflags", "nobuffer", "-flags", "low_delay",
            "-probesize", "32", "-analyzeduration", "0",
            "-f", fmt, "-i", f"tcp://127.0.0.1:{FFMPEG_VIDEO_PORT}?listen=1",
            "-f", "s16le", "-ar", "48000", "-ac", "2", "-i", f"tcp://127.0.0.1:{FFMPEG_GAME_PORT}?listen=1",
            "-f", "s16le", "-ar", "48000", "-ac", "1", "-i", f"tcp://127.0.0.1:{FFMPEG_MIC_PORT}?listen=1",
            "-map", "0:v:0", "-map", "1:a:0", "-map", "2:a:0",
            "-c:v", "copy",
            "-c:a", "aac", "-b:a", "128k",
            "-flush_packets", "1", "-muxdelay", "0", "-muxpreload", "0",
            "-f", "mpegts", f"udp://{out_host}:{base_udp_port}?pkt_size=1316",
        ]
    return subprocess.Popen(cmd)


def launch_audio_procs(out_host: str, base_udp_port: int) -> list[subprocess.Popen]:
    flags = ["-flush_packets", "1", "-muxdelay", "0", "-muxpreload", "0"]
    game_cmd = [
        FFMPEG_BIN, "-hide_banner", "-loglevel", "error",
        "-fflags", "nobuffer", "-probesize", "32", "-analyzeduration", "0",
        "-f", "s16le", "-ar", "48000", "-ac", "2", "-i", f"tcp://127.0.0.1:{FFMPEG_GAME_PORT}?listen=1",
        "-c:a", "aac", "-b:a", "128k",
        *flags,
        "-f", "mpegts", f"udp://{out_host}:{base_udp_port + 1}?pkt_size=1316",
    ]
    mic_cmd = [
        FFMPEG_BIN, "-hide_banner", "-loglevel", "error",
        "-fflags", "nobuffer", "-probesize", "32", "-analyzeduration", "0",
        "-f", "s16le", "-ar", "48000", "-ac", "1", "-i", f"tcp://127.0.0.1:{FFMPEG_MIC_PORT}?listen=1",
        "-c:a", "aac", "-b:a", "96k",
        *flags,
        "-f", "mpegts", f"udp://{out_host}:{base_udp_port + 2}?pkt_size=1316",
    ]
    return [subprocess.Popen(game_cmd), subprocess.Popen(mic_cmd)]


def print_obs_info(mode: str, udp_port: int) -> None:
    print("------------------------------------------------------------", flush=True)
    if mode == "zero":
        print("OBS Studio Setup (Elgato Zero-Latency Mode):", flush=True)
        print("  1. Video      : Add 'Window Capture' -> [PulseCast Live]", flush=True)
        print(f"  2. Game Audio : Add 'Media Source'   -> udp://127.0.0.1:{udp_port + 1}", flush=True)
        print(f"  3. Phone Mic  : Add 'Media Source'   -> udp://127.0.0.1:{udp_port + 2}", flush=True)
    elif mode == "split":
        print("OBS Studio Media Source URLs (uncheck 'Local File', Buffer = 0 MB):", flush=True)
        print(f"  1. Gameplay Video : udp://127.0.0.1:{udp_port}", flush=True)
        print(f"  2. Game Audio     : udp://127.0.0.1:{udp_port + 1}", flush=True)
        print(f"  3. Phone Mic      : udp://127.0.0.1:{udp_port + 2}", flush=True)
    else:
        print("OBS Studio Media Source URL:", flush=True)
        print(f"  1. Combined Feed  : udp://127.0.0.1:{udp_port}", flush=True)
    print("------------------------------------------------------------", flush=True)


def main() -> None:
    parser = argparse.ArgumentParser(description="PulseCast Windows 11 OBS Receiver")
    parser.add_argument("--adb-port", type=int, default=27183, help="Local ADB forwarded TCP port")
    parser.add_argument("--udp-port", type=int, default=27184, help="Base UDP output port for OBS Media Source")
    parser.add_argument("--wireless", type=str, default="", help="Optional Wireless ADB target (e.g. 192.168.1.50:5555)")
    parser.add_argument("--codec", choices=["auto", "h264", "hevc"], default="auto", help="Video codec (auto reads META)")
    parser.add_argument(
        "--mode",
        choices=["zero", "split", "mpegts"],
        default="zero",
        help="zero: ~20ms FFplay window + UDP audio (default); split: 3 UDP sources; mpegts: 1 muxed source",
    )
    args = parser.parse_args()

    print("=== PulseCast Windows 11 Receiver ===", flush=True)
    if not check_dependencies(args.mode):
        sys.exit(1)

    procs: list[subprocess.Popen] = []
    vid_proc: subprocess.Popen | None = None
    vid_sock = game_sock = mic_sock = src = None
    active_codec = "h264" if args.codec == "auto" else args.codec

    try:
        print(f"[INIT] Starting zero-buffer pipeline ({args.mode} mode)...", flush=True)
        vid_proc = launch_video_proc(args.mode, active_codec, "127.0.0.1", args.udp_port)
        procs.append(vid_proc)
        if args.mode != "mpegts":
            procs.extend(launch_audio_procs("127.0.0.1", args.udp_port))

        vid_sock = connect_local_input(FFMPEG_VIDEO_PORT)
        game_sock = connect_local_input(FFMPEG_GAME_PORT)
        mic_sock = connect_local_input(FFMPEG_MIC_PORT)
        print_obs_info(args.mode, args.udp_port)

        last_msg = ""
        while True:
            ok, msg = check_adb_and_forward(args.adb_port, args.wireless)
            if not ok:
                if msg != last_msg:
                    print(f"[SEARCHING] {msg}", flush=True)
                    last_msg = msg
                time.sleep(1.5)
                continue

            if msg != last_msg:
                print(f"[OK] {msg}", flush=True)
                last_msg = msg

            print(f"[SEARCHING] Waiting for PulseCast to start on phone (127.0.0.1:{args.adb_port})...", flush=True)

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

                    print("[CONNECTED] Zero-latency stream active!", flush=True)
                    bytes_rx = HEADER_SIZE + length
                    v_pkts = g_pkts = m_pkts = 0
                    last_log = time.monotonic()

                    def handle_packet(cid: int, data: bytes) -> None:
                        nonlocal active_codec, vid_proc, vid_sock, v_pkts, g_pkts, m_pkts
                        if cid == CH_META:
                            try:
                                meta = json.loads(data.decode("utf-8"))
                                new_codec = meta.get("codec", "h264")
                                w = meta.get("w", "?")
                                h = meta.get("h", "?")
                                fps_m = meta.get("fps", "?")
                                print(f"\n[META] {w}x{h} @ {fps_m}fps ({new_codec.upper()})", flush=True)
                                if args.codec == "auto" and new_codec != active_codec:
                                    active_codec = new_codec
                                    if vid_sock:
                                        vid_sock.close()
                                    if vid_proc:
                                        vid_proc.terminate()
                                    vid_proc = launch_video_proc(args.mode, active_codec, "127.0.0.1", args.udp_port)
                                    procs.append(vid_proc)
                                    vid_sock = connect_local_input(FFMPEG_VIDEO_PORT)
                            except Exception:
                                pass
                        elif cid == CH_VIDEO and vid_sock:
                            vid_sock.sendall(data)
                            v_pkts += 1
                        elif cid == CH_GAME_AUDIO and game_sock:
                            game_sock.sendall(data)
                            g_pkts += 1
                        elif cid == CH_MIC_AUDIO and mic_sock:
                            mic_sock.sendall(data)
                            m_pkts += 1

                    handle_packet(ch_id, payload)

                    while True:
                        hdr = recv_exact(src, HEADER_SIZE)
                        ch_id, _pts_ns, length = struct.unpack(HEADER_FMT, hdr)
                        if length <= 0 or length > 16 * 1024 * 1024:
                            raise ValueError(f"Invalid frame length: {length}")
                        payload = recv_exact(src, length)

                        bytes_rx += HEADER_SIZE + length
                        handle_packet(ch_id, payload)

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
                    adb_ok, adb_msg = check_adb_and_forward(args.adb_port, args.wireless)
                    if not adb_ok:
                        print(f"\n[DISCONNECTED] {adb_msg}", flush=True)
                        last_msg = adb_msg
                        break
                    time.sleep(1.0)

    except KeyboardInterrupt:
        print("\n[PulseCast] Stopped by user.", flush=True)
    except Exception as exc:
        print(f"\n[ERROR] Unexpected failure: {exc}", flush=True)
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
