"""GSB Pulse — Modern Desktop Application Host (Edge WebView2 + System Tray + Single Instance)."""

from __future__ import annotations

import ctypes
import json
import os
from pathlib import Path
import sys
import threading
import webbrowser
from typing import Any

import webview

from core.monitor import PulseEngine
from core.portal import BASE_URL
from core.tray import TrayController


MUTEX_NAME = "Global\\GSBPulse_SingleInstance_Mutex_v1"


def _resource_path(rel: str) -> Path:
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return Path(sys._MEIPASS) / rel
    return Path(__file__).resolve().parent / rel


def _acquire_single_instance() -> int | None:
    """Prevent duplicate app instances; if already running, bring existing window to foreground."""
    kernel32 = ctypes.windll.kernel32
    handle = kernel32.CreateMutexW(None, False, MUTEX_NAME)
    last_err = kernel32.GetLastError()
    if last_err == 183:  # ERROR_ALREADY_EXISTS
        user32 = ctypes.windll.user32
        hwnd = user32.FindWindowW(None, "GSB Pulse")
        if hwnd:
            user32.ShowWindow(hwnd, 9)  # SW_RESTORE
            user32.SetForegroundWindow(hwnd)
        return None
    return handle


class DesktopAPI:
    """JS <-> Python bridge exposed via window.pywebview.api."""

    def __init__(self, engine: PulseEngine, get_window: Any) -> None:
        self.engine = engine
        self._get_window = get_window

    def get_state(self) -> dict[str, Any]:
        return self.engine.get_snapshot()

    def get_logs(self) -> list[dict[str, str]]:
        return self.engine.get_logs()

    def clear_logs(self) -> bool:
        self.engine.clear_logs()
        return True

    def refresh_now(self) -> dict[str, Any]:
        return self.engine.refresh_all(force_portal=True)

    def connect(self, account_id: str | None = None) -> dict[str, Any]:
        return self.engine.connect(account_id=account_id, source="user")

    def disconnect(self) -> dict[str, Any]:
        return self.engine.disconnect_session()

    def resolve_kick(self, confirm: bool, remember_auto: bool = False) -> dict[str, Any]:
        return self.engine.resolve_kick_prompt(confirm=confirm, remember_auto=remember_auto)

    def toggle_warp(self) -> dict[str, Any]:
        return self.engine.toggle_warp()

    def connect_wifi(self, ssid: str | None = None) -> dict[str, Any]:
        return self.engine.connect_wifi_now(ssid=ssid)

    def scan_wifi(self) -> list[str]:
        return self.engine.scan_wifi()

    def scan_modems(self, active_scan: bool = True) -> dict[str, Any]:
        return self.engine.scan_modems(active_scan=active_scan)

    def connect_modem(self, ssid: str, bssid: str, save_preferred: bool = False) -> dict[str, Any]:
        return self.engine.connect_modem(ssid=ssid, bssid=bssid, save_preferred=save_preferred)

    def get_dns_status(self) -> dict[str, Any]:
        return self.engine.get_dns_status()

    def benchmark_dns(self) -> dict[str, Any]:
        return self.engine.benchmark_dns()

    def apply_dns_preset(self, preset_id: str) -> dict[str, Any]:
        return self.engine.apply_dns_preset(preset_id=preset_id)

    def toggle_custom_dns(self, enable: bool) -> dict[str, Any]:
        return self.engine.toggle_custom_dns(enable=enable)

    def see_quota_disable_dns(self) -> dict[str, Any]:
        return self.engine.see_quota_disable_dns()

    def request_admin_relaunch(self) -> dict[str, Any]:
        res = self.engine.request_admin_relaunch()
        if res.get("ok"):
            # Release single-instance mutex cleanly before elevated instance starts
            threading.Timer(0.4, lambda: os._exit(0)).start()
        return res

    def apply_custom_dns(self, primary: str, secondary: str = "") -> dict[str, Any]:
        return self.engine.apply_custom_dns(primary=primary, secondary=secondary)

    def flush_dns(self) -> dict[str, Any]:
        return self.engine.flush_dns()

    def run_ping_suite(self) -> dict[str, Any]:
        return self.engine.run_ping_suite()

    def run_speed_test(self) -> dict[str, Any]:
        return self.engine.run_speed_test()

    def set_auto_logout(self, minutes: int) -> dict[str, Any]:
        return self.engine.set_auto_logout(minutes=minutes)

    def cancel_auto_logout(self) -> dict[str, Any]:
        return self.engine.cancel_auto_logout()

    def open_portal_browser(self) -> bool:
        webbrowser.open(BASE_URL)
        return True

    # ── Accounts ─────────────────────────────────────────────────────────────

    def add_account(self, label: str, tc: str, password: str, make_active: bool = True) -> dict[str, Any]:
        try:
            acc = self.engine.vault.add_account(label=label, tc=tc, password=password, make_active=make_active)
            self.engine.add_log("info", f"Hesap eklendi: {acc['label']} ({acc['tc_masked']})")
            self.engine._emit("state", self.engine.get_snapshot())
            return {"ok": True, "account": acc}
        except Exception as exc:
            return {"ok": False, "message": str(exc)}

    def update_account(self, account_id: str, label: str = "", tc: str = "", password: str = "") -> dict[str, Any]:
        ok = self.engine.vault.update_account(
            account_id=account_id,
            label=label or None,
            tc=tc or None,
            password=password or None,
        )
        if ok:
            self.engine._emit("state", self.engine.get_snapshot())
        return {"ok": ok}

    def delete_account(self, account_id: str) -> dict[str, Any]:
        ok = self.engine.vault.delete_account(account_id)
        if ok:
            self.engine.add_log("info", "Bir kayıtlı hesap silindi.")
            self.engine._emit("state", self.engine.get_snapshot())
        return {"ok": ok}

    def switch_account(self, account_id: str, auto_connect: bool = True) -> dict[str, Any]:
        if auto_connect:
            return self.engine.switch_account_and_connect(account_id)
        ok = self.engine.vault.set_active_account(account_id)
        self.engine._emit("state", self.engine.get_snapshot())
        return {"ok": ok}

    def discover_legacy(self) -> list[dict[str, str]]:
        return self.engine.vault.discover_legacy_configs()

    def import_legacy(self) -> dict[str, Any]:
        imported = self.engine.vault.import_legacy_configs()
        if imported:
            self.engine.add_log("success", f"Eski yapılandırmadan {len(imported)} hesap şifreli kasaya aktarıldı.")
            self.engine._emit("state", self.engine.get_snapshot())
            return {"ok": True, "count": len(imported), "accounts": imported}
        return {"ok": False, "count": 0, "message": "İçe aktarılacak eski config.ini dosyası bulunamadı."}

    # ── Settings ─────────────────────────────────────────────────────────────

    def update_settings(self, patch: dict[str, Any]) -> dict[str, Any]:
        updated = self.engine.update_settings(patch)
        return {"ok": True, "settings": updated}


def main() -> None:
    mutex = _acquire_single_instance()
    if mutex is None:
        return

    start_minimized = "--minimized" in sys.argv
    engine = PulseEngine()
    window_ref: dict[str, Any] = {"win": None, "quitting": False, "ready": False}

    def show_window() -> None:
        win = window_ref["win"]
        if win:
            try:
                win.show()
                win.restore()
            except Exception:
                pass

    def quit_app() -> None:
        window_ref["quitting"] = True
        engine.stop()
        tray.stop()
        win = window_ref["win"]
        if win:
            try:
                win.destroy()
            except Exception:
                pass

    tray = TrayController(
        on_show=show_window,
        on_connect=lambda: threading.Thread(target=engine.connect, daemon=True).start(),
        on_disconnect=lambda: threading.Thread(target=engine.disconnect_session, daemon=True).start(),
        on_toggle_warp=lambda: threading.Thread(target=engine.toggle_warp, daemon=True).start(),
        on_quit=quit_app,
    )

    def push_to_ui(event_type: str, payload: dict[str, Any]) -> None:
        if event_type == "state":
            tray.update(payload)
        elif event_type == "kick_prompt":
            show_window()
            if engine.vault.get_settings().get("notifications", True):
                tray.notify("Başka Cihaz Bağlı!", "Diğer cihazın oturumunu sonlandırmak için onayınız bekleniyor.")
        elif event_type == "notify":
            if engine.vault.get_settings().get("notifications", True):
                tray.notify(payload.get("title", "GSB Pulse"), payload.get("message", ""))

        win = window_ref["win"]
        if win and window_ref["ready"]:
            try:
                data_json = json.dumps(payload, ensure_ascii=False)
                win.evaluate_js(f"window.__pulseEvent && window.__pulseEvent({json.dumps(event_type)}, {data_json});")
            except Exception:
                pass

    engine.subscribe(push_to_ui)

    api = DesktopAPI(engine, lambda: window_ref["win"])
    ui_index = _resource_path("ui/index.html")

    win = webview.create_window(
        title="GSB Pulse",
        url=ui_index.as_uri(),
        js_api=api,
        width=1100,
        height=740,
        min_size=(840, 600),
        background_color="#1b1f23",
        hidden=start_minimized,
    )
    window_ref["win"] = win

    def on_closing() -> bool:
        if window_ref["quitting"]:
            return True
        if engine.vault.get_settings().get("minimize_to_tray", True):
            win.hide()
            return False
        window_ref["quitting"] = True
        engine.stop()
        tray.stop()
        return True

    def on_loaded() -> None:
        window_ref["ready"] = True
        push_to_ui("state", engine.get_snapshot())

    win.events.closing += on_closing
    win.events.loaded += on_loaded

    tray.start()
    engine.start()

    try:
        webview.start(gui="edgechromium", debug=False)
    finally:
        engine.stop()
        tray.stop()
        ctypes.windll.kernel32.CloseHandle(mutex)


def _log_crash(exc: BaseException) -> None:
    import traceback
    from core.vault import APP_DIR
    try:
        APP_DIR.mkdir(parents=True, exist_ok=True)
        (APP_DIR / "crash.log").write_text(traceback.format_exc(), encoding="utf-8")
    except Exception:
        pass


if __name__ == "__main__":
    try:
        main()
    except Exception as _exc:
        _log_crash(_exc)
        raise
