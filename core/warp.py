"""Cloudflare WARP (warp-cli) integration for DPI/throttling bypass."""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
import time
from typing import Any


from core.network import decode_win_bytes, humanize_win_error

CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0) if sys.platform == "win32" else 0


def _find_warp_cli() -> str | None:
    found = shutil.which("warp-cli")
    if found:
        return found
    if sys.platform == "win32":
        default_path = r"C:\Program Files\Cloudflare\Cloudflare WARP\warp-cli.exe"
        return default_path if os.path.exists(default_path) else None
    return None


def _run_warp(args: list[str], timeout: int = 8) -> tuple[int, str, str]:
    exe = _find_warp_cli()
    if not exe:
        return -1, "", "warp-cli bulunamadı"
    try:
        kwargs: dict[str, Any] = {"capture_output": True, "timeout": timeout}
        if sys.platform == "win32" and CREATE_NO_WINDOW:
            kwargs["creationflags"] = CREATE_NO_WINDOW
        res = subprocess.run([exe, *args], **kwargs)
        out = decode_win_bytes(res.stdout).strip()
        err = humanize_win_error(decode_win_bytes(res.stderr).strip())
        return res.returncode, out, err
    except Exception as exc:
        return -1, "", str(exc)


def get_warp_status() -> dict[str, Any]:
    exe = _find_warp_cli()
    if not exe:
        return {
            "installed": False,
            "state": "not_installed",
            "connected": False,
            "label": "Kurulu Değil",
        }
    code, out, err = _run_warp(["status"], timeout=5)
    combined = f"{out} {err}".lower()
    if "connected" in combined and "disconnected" not in combined:
        return {
            "installed": True,
            "state": "connected",
            "connected": True,
            "label": "WARP Aktif",
        }
    if "connecting" in combined:
        return {
            "installed": True,
            "state": "connecting",
            "connected": False,
            "label": "WARP Bağlanıyor…",
        }
    return {
        "installed": True,
        "state": "disconnected",
        "connected": False,
        "label": "WARP Kapalı",
    }


def connect_warp(wait_sec: float = 6.0) -> tuple[bool, str]:
    if not _find_warp_cli():
        return False, "Cloudflare WARP kurulu değil."
    code, out, err = _run_warp(["connect"], timeout=8)
    if code != 0 and "success" not in out.lower():
        return False, f"WARP başlatılamadı: {err or out}"
    deadline = time.time() + wait_sec
    while time.time() < deadline:
        st = get_warp_status()
        if st["connected"]:
            return True, "Cloudflare WARP bağlantısı aktif."
        time.sleep(0.5)
    return True, "WARP bağlantı komutu gönderildi."


def disconnect_warp(wait_sec: float = 4.0) -> tuple[bool, str]:
    if not _find_warp_cli():
        return False, "Cloudflare WARP kurulu değil."
    code, out, err = _run_warp(["disconnect"], timeout=8)
    if code != 0 and "success" not in out.lower():
        return False, f"WARP kapatılamadı: {err or out}"
    deadline = time.time() + wait_sec
    while time.time() < deadline:
        st = get_warp_status()
        if not st["connected"]:
            return True, "Cloudflare WARP kapatıldı."
        time.sleep(0.4)
    return True, "WARP kapatma komutu gönderildi."
