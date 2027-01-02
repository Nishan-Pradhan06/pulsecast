#!/usr/bin/env python3
"""
PulseCast Pro — Windows 11 Desktop GUI Companion
Zero-dependency Tkinter launcher for pulsecast_receiver.py.
"""

import os
import subprocess
import sys
import threading
import tkinter as tk
from tkinter import ttk


class PulseCastGui:
    def __init__(self, root: tk.Tk) -> None:
        self.root = root
        self.root.title("PulseCast Pro — Windows 11 Receiver")
        self.root.geometry("560x440")
        self.root.resizable(False, False)

        self.proc: subprocess.Popen | None = None
        self.mode_var = tk.StringVar(value="zero")
        self.wireless_var = tk.StringVar(value="")
        self.status_var = tk.StringVar(value="IDLE")

        self._build_ui()
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)

    def _build_ui(self) -> None:
        pad = {"padx": 12, "pady": 6}

        top = ttk.Frame(self.root)
        top.pack(fill="x", **pad)
        ttk.Label(top, text="PulseCast Pro", font=("Segoe UI", 14, "bold")).pack(side="left")
        ttk.Label(top, textvariable=self.status_var, font=("Segoe UI", 10, "bold")).pack(side="right")

        cfg = ttk.LabelFrame(self.root, text="Connection & OBS Output")
        cfg.pack(fill="x", **pad)

        ttk.Label(cfg, text="Mode:").grid(row=0, column=0, sticky="w", padx=8, pady=6)
        mode_box = ttk.Combobox(
            cfg,
            textvariable=self.mode_var,
            values=["zero", "split", "mpegts"],
            state="readonly",
            width=18,
        )
        mode_box.grid(row=0, column=1, sticky="w", padx=8, pady=6)

        ttk.Label(cfg, text="Wireless ADB (optional IP:PORT):").grid(row=1, column=0, sticky="w", padx=8, pady=6)
        ttk.Entry(cfg, textvariable=self.wireless_var, width=22).grid(row=1, column=1, sticky="w", padx=8, pady=6)

        btns = ttk.Frame(self.root)
        btns.pack(fill="x", **pad)
        self.start_btn = ttk.Button(btns, text="Start Receiver", command=self._toggle)
        self.start_btn.pack(side="left", padx=(0, 8))
        ttk.Button(btns, text="Copy Game Audio URL", command=lambda: self._copy("udp://127.0.0.1:27185")).pack(side="left", padx=4)
        ttk.Button(btns, text="Copy Mic URL", command=lambda: self._copy("udp://127.0.0.1:27186")).pack(side="left", padx=4)

        self.log_box = tk.Text(self.root, height=14, state="disabled", bg="#121417", fg="#E6EDF3", font=("Consolas", 9))
        self.log_box.pack(fill="both", expand=True, padx=12, pady=(4, 12))

    def _copy(self, text: str) -> None:
        self.root.clipboard_clear()
        self.root.clipboard_append(text)
        self._append_log(f"[COPIED] {text}\n")

    def _append_log(self, text: str) -> None:
        self.log_box.configure(state="normal")
        self.log_box.insert("end", text)
        self.log_box.see("end")
        self.log_box.configure(state="disabled")

    def _toggle(self) -> None:
        if self.proc and self.proc.poll() is None:
            self._stop_receiver()
        else:
            self._start_receiver()

    def _start_receiver(self) -> None:
        script_dir = os.path.dirname(os.path.abspath(__file__))
        script_path = os.path.join(script_dir, "pulsecast_receiver.py")
        cmd = [sys.executable, "-u", script_path, "--mode", self.mode_var.get()]
        wireless = self.wireless_var.get().strip()
        if wireless:
            cmd.extend(["--wireless", wireless])

        self.proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            bufsize=1,
        )
        self.start_btn.configure(text="Stop Receiver")
        self.status_var.set("SEARCHING")
        threading.Thread(target=self._read_output, daemon=True).start()

    def _read_output(self) -> None:
        assert self.proc and self.proc.stdout
        for line in self.proc.stdout:
            clean = line.replace("\r", "\n")
            if "[CONNECTED]" in clean or "[LIVE]" in clean:
                self.root.after(0, lambda: self.status_var.set("CONNECTED"))
            elif "[SEARCHING]" in clean or "[DISCONNECTED]" in clean:
                self.root.after(0, lambda: self.status_var.set("SEARCHING"))
            self.root.after(0, lambda t=clean: self._append_log(t))
        self.root.after(0, self._on_proc_exit)

    def _on_proc_exit(self) -> None:
        self.start_btn.configure(text="Start Receiver")
        self.status_var.set("IDLE")

    def _stop_receiver(self) -> None:
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
        self.proc = None
        self._on_proc_exit()

    def _on_close(self) -> None:
        self._stop_receiver()
        self.root.destroy()


if __name__ == "__main__":
    root = tk.Tk()
    PulseCastGui(root)
    root.mainloop()
