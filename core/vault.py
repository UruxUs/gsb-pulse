"""Encrypted credential vault, settings persistence, quota history, and legacy config.ini importer.

Uses Windows DPAPI (CryptProtectData / CryptUnprotectData) so credentials are tied
to the current Windows user account and never stored as plaintext on disk.
"""

from __future__ import annotations

import base64
import configparser
import ctypes
from ctypes import wintypes
import json
import os
import sys
from pathlib import Path
import time
import uuid
from typing import Any


APP_NAME = "GSBPulse"
APP_DIR = Path(os.environ.get("APPDATA", Path.home())) / APP_NAME
CONFIG_PATH = APP_DIR / "config.json"
HISTORY_PATH = APP_DIR / "quota_history.json"


class DATA_BLOB(ctypes.Structure):
    _fields_ = [
        ("cbData", wintypes.DWORD),
        ("pbData", ctypes.POINTER(ctypes.c_char)),
    ]


_DPAPI_LIBS: tuple[Any, Any] | None = None


def _dpapi_libs() -> tuple[Any, Any]:
    """Bind crypt32/kernel32 on first use so the module imports on non-Windows (tests, tooling)."""
    global _DPAPI_LIBS
    if _DPAPI_LIBS is not None:
        return _DPAPI_LIBS
    if sys.platform != "win32":
        raise OSError("Windows DPAPI yalnızca Windows'ta kullanılabilir.")
    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    crypt32.CryptProtectData.argtypes = [
        ctypes.POINTER(DATA_BLOB),
        wintypes.LPCWSTR,
        ctypes.POINTER(DATA_BLOB),
        wintypes.LPVOID,
        wintypes.LPVOID,
        wintypes.DWORD,
        ctypes.POINTER(DATA_BLOB),
    ]
    crypt32.CryptProtectData.restype = wintypes.BOOL
    crypt32.CryptUnprotectData.argtypes = [
        ctypes.POINTER(DATA_BLOB),
        ctypes.POINTER(wintypes.LPWSTR),
        ctypes.POINTER(DATA_BLOB),
        wintypes.LPVOID,
        wintypes.LPVOID,
        wintypes.DWORD,
        ctypes.POINTER(DATA_BLOB),
    ]
    crypt32.CryptUnprotectData.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [wintypes.HLOCAL]
    kernel32.LocalFree.restype = wintypes.HLOCAL
    _DPAPI_LIBS = (crypt32, kernel32)
    return _DPAPI_LIBS


CRYPTPROTECT_UI_FORBIDDEN = 0x01


def dpapi_encrypt(plaintext: str) -> str:
    """Encrypt a UTF-8 string using Windows DPAPI and return base64."""
    if not plaintext:
        return ""
    raw = plaintext.encode("utf-8")
    in_buf = ctypes.create_string_buffer(raw, len(raw))
    in_blob = DATA_BLOB(len(raw), in_buf)
    out_blob = DATA_BLOB()
    _crypt32, _kernel32 = _dpapi_libs()

    if not _crypt32.CryptProtectData(
        ctypes.byref(in_blob),
        "GSBPulse",
        None,
        None,
        None,
        CRYPTPROTECT_UI_FORBIDDEN,
        ctypes.byref(out_blob),
    ):
        raise OSError(f"DPAPI encrypt failed (winerr={ctypes.get_last_error()})")

    try:
        encrypted = ctypes.string_at(out_blob.pbData, out_blob.cbData)
        return base64.b64encode(encrypted).decode("ascii")
    finally:
        _kernel32.LocalFree(out_blob.pbData)


def dpapi_decrypt(ciphertext_b64: str) -> str:
    """Decrypt a DPAPI base64 string back to UTF-8."""
    if not ciphertext_b64:
        return ""
    raw = base64.b64decode(ciphertext_b64.encode("ascii"))
    in_buf = ctypes.create_string_buffer(raw, len(raw))
    in_blob = DATA_BLOB(len(raw), in_buf)
    out_blob = DATA_BLOB()
    _crypt32, _kernel32 = _dpapi_libs()

    if not _crypt32.CryptUnprotectData(
        ctypes.byref(in_blob),
        None,
        None,
        None,
        None,
        CRYPTPROTECT_UI_FORBIDDEN,
        ctypes.byref(out_blob),
    ):
        raise OSError(f"DPAPI decrypt failed (winerr={ctypes.get_last_error()})")

    try:
        decrypted = ctypes.string_at(out_blob.pbData, out_blob.cbData)
        return decrypted.decode("utf-8")
    finally:
        _kernel32.LocalFree(out_blob.pbData)


def mask_tc(tc: str) -> str:
    tc = (tc or "").strip()
    if len(tc) <= 4:
        return "*" * len(tc)
    return f"{tc[:3]}{'*' * (len(tc) - 5)}{tc[-2:]}"


DEFAULT_SETTINGS: dict[str, Any] = {
    "other_device_policy": "ask",       # "ask" | "auto" | "never"
    "auto_pilot": True,                 # Background keep-alive & auto-reconnect
    "auto_switch_wifi": False,          # Automatically switch Wi-Fi to target_ssid when disconnected
    "target_ssid": "GSBWIFI",
    "preferred_bssid": "",              # Optional preferred AP MAC address
    "auto_warp": False,                 # Automatically connect Cloudflare WARP after GSB login
    "pause_warp_for_login": True,       # Temporarily pause WARP during portal auth if needed
    "minimize_to_tray": True,           # Hide to system tray instead of exiting on window close
    "start_with_windows": False,        # HKCU Run autostart
    "start_minimized": False,           # Start directly in tray
    "check_interval_sec": 20,           # Auto-Pilot connectivity check interval
    "quota_poll_sec": 300,              # GSB updates quota every 5 min
    "aggressive_retries": 6,            # Fast fail-fast retries during evening congestion
    "peak_hour_mode": True,             # Adaptive timeouts + direct POST fallback + pre-warm
    "last_custom_dns_preset": "cloudflare",  # Remembered fast DNS for 1-click ON/OFF toggle
    "theme": "komuta",                  # "komuta" | "kagit" | "terminal" | "gece"
    "ui_mode": "advanced",              # "simple" | "advanced"
    "low_quota_warn_gb": 2.0,           # Low-quota threshold in GB
    "verify_ssl": True,                 # Try verified HTTPS first, fallback if captive portal intercepts
    "notifications": True,
}


class Vault:
    """Thread-safe configuration, encrypted accounts, and quota history store."""

    def __init__(self, config_path: Path = CONFIG_PATH, history_path: Path = HISTORY_PATH) -> None:
        self.config_path = Path(config_path)
        self.history_path = Path(history_path)
        self.config_path.parent.mkdir(parents=True, exist_ok=True)
        self._data: dict[str, Any] = self._load_config()
        self._history: list[dict[str, Any]] = self._load_history()

    def _load_config(self) -> dict[str, Any]:
        if not self.config_path.exists():
            return {
                "version": 1,
                "active_account_id": None,
                "accounts": [],
                "settings": dict(DEFAULT_SETTINGS),
            }
        try:
            raw = json.loads(self.config_path.read_text(encoding="utf-8"))
        except Exception:
            raw = {}
        settings = dict(DEFAULT_SETTINGS)
        settings.update(raw.get("settings", {}))
        return {
            "version": 1,
            "active_account_id": raw.get("active_account_id"),
            "accounts": raw.get("accounts", []),
            "settings": settings,
        }

    def _save_config(self) -> None:
        self.config_path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.config_path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self._data, indent=2, ensure_ascii=False), encoding="utf-8")
        os.replace(tmp, self.config_path)

    def _load_history(self) -> list[dict[str, Any]]:
        if not self.history_path.exists():
            return []
        try:
            data = json.loads(self.history_path.read_text(encoding="utf-8"))
            return data if isinstance(data, list) else []
        except Exception:
            return []

    def _save_history(self) -> None:
        self.history_path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.history_path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self._history[-500:], ensure_ascii=False), encoding="utf-8")
        os.replace(tmp, self.history_path)

    # ── Settings ─────────────────────────────────────────────────────────────

    def get_settings(self) -> dict[str, Any]:
        return dict(self._data["settings"])

    def update_settings(self, patch: dict[str, Any]) -> dict[str, Any]:
        for k, v in patch.items():
            if k in DEFAULT_SETTINGS:
                self._data["settings"][k] = v
        self._save_config()
        return self.get_settings()

    # ── Accounts (DPAPI encrypted) ───────────────────────────────────────────

    def list_accounts_safe(self) -> list[dict[str, Any]]:
        """Return accounts with masked TC and NO password (safe for UI/logs)."""
        active_id = self._data.get("active_account_id")
        result = []
        for acc in self._data.get("accounts", []):
            try:
                tc = dpapi_decrypt(acc.get("tc_enc", ""))
            except Exception:
                tc = ""
            result.append({
                "id": acc["id"],
                "label": acc.get("label") or "GSB Hesabı",
                "tc_masked": mask_tc(tc),
                "is_active": acc["id"] == active_id,
                "last_owner_name": acc.get("last_owner_name", ""),
                "last_remaining_mb": acc.get("last_remaining_mb"),
                "last_total_mb": acc.get("last_total_mb"),
                "last_sync": acc.get("last_sync"),
            })
        return result

    def get_active_account_id(self) -> str | None:
        active_id = self._data.get("active_account_id")
        ids = [a["id"] for a in self._data.get("accounts", [])]
        if active_id in ids:
            return active_id
        if ids:
            self._data["active_account_id"] = ids[0]
            self._save_config()
            return ids[0]
        return None

    def get_account_credentials(self, account_id: str | None = None) -> tuple[str, str, str] | None:
        """Return (account_id, tc, password) decrypted in memory only."""
        target_id = account_id or self.get_active_account_id()
        if not target_id:
            return None
        for acc in self._data.get("accounts", []):
            if acc["id"] == target_id:
                tc = dpapi_decrypt(acc.get("tc_enc", ""))
                pw = dpapi_decrypt(acc.get("pw_enc", ""))
                return acc["id"], tc, pw
        return None

    def add_account(self, label: str, tc: str, password: str, make_active: bool = True) -> dict[str, Any]:
        tc = tc.strip()
        password = password.strip()
        label = (label or "").strip() or f"Hesap {len(self._data['accounts']) + 1}"
        if not tc or not password:
            raise ValueError("TC Kimlik numarası ve şifre boş olamaz.")

        # Deduplicate by TC if already stored -> update label & password
        for acc in self._data["accounts"]:
            try:
                existing_tc = dpapi_decrypt(acc.get("tc_enc", ""))
            except Exception:
                existing_tc = ""
            if existing_tc == tc:
                acc["label"] = label
                acc["pw_enc"] = dpapi_encrypt(password)
                if make_active:
                    self._data["active_account_id"] = acc["id"]
                self._save_config()
                return self._safe_view(acc, tc)

        acc_id = uuid.uuid4().hex[:10]
        entry = {
            "id": acc_id,
            "label": label,
            "tc_enc": dpapi_encrypt(tc),
            "pw_enc": dpapi_encrypt(password),
            "created_at": int(time.time()),
            "last_owner_name": "",
            "last_remaining_mb": None,
            "last_total_mb": None,
            "last_sync": None,
        }
        self._data["accounts"].append(entry)
        if make_active or not self._data.get("active_account_id"):
            self._data["active_account_id"] = acc_id
        self._save_config()
        return self._safe_view(entry, tc)

    def update_account(self, account_id: str, label: str | None = None, tc: str | None = None, password: str | None = None) -> bool:
        for acc in self._data["accounts"]:
            if acc["id"] == account_id:
                if label is not None and label.strip():
                    acc["label"] = label.strip()
                if tc is not None and tc.strip():
                    acc["tc_enc"] = dpapi_encrypt(tc.strip())
                if password is not None and password.strip():
                    acc["pw_enc"] = dpapi_encrypt(password.strip())
                self._save_config()
                return True
        return False

    def delete_account(self, account_id: str) -> bool:
        before = len(self._data["accounts"])
        self._data["accounts"] = [a for a in self._data["accounts"] if a["id"] != account_id]
        if len(self._data["accounts"]) == before:
            return False
        if self._data.get("active_account_id") == account_id:
            self._data["active_account_id"] = (
                self._data["accounts"][0]["id"] if self._data["accounts"] else None
            )
        self._save_config()
        return True

    def set_active_account(self, account_id: str) -> bool:
        for acc in self._data["accounts"]:
            if acc["id"] == account_id:
                self._data["active_account_id"] = account_id
                self._save_config()
                return True
        return False

    def update_account_quota_cache(
        self,
        account_id: str | None,
        owner_name: str | None = None,
        remaining_mb: float | None = None,
        total_mb: float | None = None,
    ) -> None:
        target_id = account_id or self.get_active_account_id()
        if not target_id:
            return
        changed = False
        for acc in self._data["accounts"]:
            if acc["id"] == target_id:
                if owner_name:
                    acc["last_owner_name"] = owner_name
                    changed = True
                if remaining_mb is not None:
                    acc["last_remaining_mb"] = round(remaining_mb, 2)
                    acc["last_sync"] = int(time.time())
                    changed = True
                if total_mb is not None:
                    acc["last_total_mb"] = round(total_mb, 2)
                    changed = True
        if changed:
            self._save_config()

    def _safe_view(self, acc: dict[str, Any], tc: str) -> dict[str, Any]:
        return {
            "id": acc["id"],
            "label": acc.get("label", "GSB Hesabı"),
            "tc_masked": mask_tc(tc),
            "is_active": acc["id"] == self._data.get("active_account_id"),
            "last_owner_name": acc.get("last_owner_name", ""),
            "last_remaining_mb": acc.get("last_remaining_mb"),
            "last_total_mb": acc.get("last_total_mb"),
            "last_sync": acc.get("last_sync"),
        }

    # ── Quota History ────────────────────────────────────────────────────────

    def record_quota_snapshot(self, owner_key: str, total_mb: float, remaining_mb: float, social_remaining_mb: float | None = None) -> None:
        now = int(time.time())
        if self._history:
            last = self._history[-1]
            # Avoid duplicate spam if nothing changed within 4 minutes
            if (
                last.get("owner") == owner_key
                and abs(last.get("remaining_mb", -1) - remaining_mb) < 0.05
                and (now - last.get("ts", 0)) < 240
            ):
                return
        self._history.append({
            "ts": now,
            "owner": owner_key,
            "total_mb": round(total_mb, 2),
            "remaining_mb": round(remaining_mb, 2),
            "social_remaining_mb": round(social_remaining_mb, 2) if social_remaining_mb is not None else None,
        })
        self._save_history()

    def get_quota_history(self, owner_key: str | None = None, limit: int = 48) -> list[dict[str, Any]]:
        items = self._history
        if owner_key:
            items = [h for h in items if h.get("owner") == owner_key]
        return items[-limit:]

    # ── Legacy config.ini discovery & encrypted import ───────────────────────

    @staticmethod
    def discover_legacy_configs() -> list[dict[str, str]]:
        """Find legacy gsbwifi-bypass config.ini files (metadata only).

        Looks for `gsbwifi-bypass*` folders up to 3 levels deep under the usual user
        folders, checking both the folder itself and its `dist` build output.
        """
        home = Path.home()
        roots = [home / "Desktop", home / "Downloads", home / "Documents", home / "OneDrive" / "Desktop"]
        candidates: list[tuple[str, Path]] = []
        for root in roots:
            if not root.is_dir():
                continue
            for pattern in ("gsbwifi-bypass*", "*/gsbwifi-bypass*", "*/*/gsbwifi-bypass*"):
                for folder in sorted(root.glob(pattern)):
                    if not folder.is_dir():
                        continue
                    for path in (folder / "dist" / "config.ini", folder / "config.ini"):
                        candidates.append((f"Eski hesap ({folder.name})", path))
        found: list[dict[str, str]] = []
        seen_tcs: set[str] = set()
        for label, path in candidates:
            if not path.is_file():
                continue
            tc, pw = Vault._parse_legacy_ini(path)
            if not tc or not pw or tc in seen_tcs:
                continue
            seen_tcs.add(tc)
            found.append({
                "suggested_label": label,
                "path": str(path),
                "tc_masked": mask_tc(tc),
            })
        return found

    @staticmethod
    def _parse_legacy_ini(path: Path) -> tuple[str, str]:
        cfg = configparser.ConfigParser()
        try:
            cfg.read(path, encoding="utf-8")
        except Exception:
            return "", ""
        if "Credentials" not in cfg:
            return "", ""
        tc = cfg["Credentials"].get("TC_KIMLIK", "").strip()
        pw = cfg["Credentials"].get("SIFRE", "").strip()
        if tc in ("", "BURAYA_TC_YAZIN") or pw in ("", "BURAYA_SIFRE_YAZIN"):
            return "", ""
        return tc, pw

    def import_legacy_configs(self) -> list[dict[str, Any]]:
        """Import discovered legacy config.ini accounts into DPAPI vault."""
        discovered = self.discover_legacy_configs()
        imported = []
        for idx, item in enumerate(discovered):
            tc, pw = self._parse_legacy_ini(Path(item["path"]))
            if tc and pw:
                label = f"Hesap {idx + 1}"
                acc = self.add_account(label=label, tc=tc, password=pw, make_active=(idx == 0))
                imported.append(acc)
        return imported
