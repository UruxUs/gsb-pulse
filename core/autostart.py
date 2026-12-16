"""Cross-platform startup helper (Windows HKCU Run registry + Linux XDG autostart .desktop)."""

from __future__ import annotations

import os
from pathlib import Path
import sys

RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
APP_VALUE_NAME = "GSBPulse"


def _linux_desktop_path() -> Path:
    xdg = os.environ.get("XDG_CONFIG_HOME")
    base = Path(xdg) if xdg else (Path.home() / ".config")
    return base / "autostart" / "gsb-pulse.desktop"


def _launch_command(minimized: bool = True) -> str:
    if sys.platform == "win32":
        flag = " --minimized" if minimized else ""
        if getattr(sys, "frozen", False):
            return f'"{sys.executable}"{flag}'
        pythonw = sys.executable.replace("python.exe", "pythonw.exe")
        exe = pythonw if os.path.exists(pythonw) else sys.executable
        script = os.path.abspath(sys.argv[0])
        return f'"{exe}" "{script}"{flag}'

    flag = " --no-browser" if minimized else ""
    if getattr(sys, "frozen", False):
        return f'"{sys.executable}"{flag}'
    return f'"{sys.executable}" "{os.path.abspath(sys.argv[0])}"{flag}'


def is_autostart_enabled() -> bool:
    if sys.platform == "win32":
        try:
            import winreg
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_READ) as key:
                winreg.QueryValueEx(key, APP_VALUE_NAME)
                return True
        except OSError:
            return False
    return _linux_desktop_path().exists()


def set_autostart(enabled: bool, minimized: bool = True) -> bool:
    if sys.platform == "win32":
        try:
            import winreg
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE) as key:
                if enabled:
                    winreg.SetValueEx(key, APP_VALUE_NAME, 0, winreg.REG_SZ, _launch_command(minimized))
                else:
                    try:
                        winreg.DeleteValue(key, APP_VALUE_NAME)
                    except FileNotFoundError:
                        pass
            return True
        except OSError:
            return False

    try:
        path = _linux_desktop_path()
        if enabled:
            path.parent.mkdir(parents=True, exist_ok=True)
            content = (
                "[Desktop Entry]\n"
                "Type=Application\n"
                "Name=GSB Pulse\n"
                "Comment=KYK / GSB Wi-Fi Otomasyon ve Canlı Kota Paneli\n"
                f"Exec={_launch_command(minimized)}\n"
                "Icon=gsb-pulse\n"
                "Terminal=false\n"
                "X-GNOME-Autostart-enabled=true\n"
            )
            path.write_text(content, encoding="utf-8")
        else:
            if path.exists():
                path.unlink()
        return True
    except OSError:
        return False
