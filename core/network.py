"""Windows Wi-Fi management, captive-portal internet probe, and live NIC throughput meter."""

from __future__ import annotations

import os
import re
import subprocess
import tempfile
import time
from typing import Any

import psutil
import requests


CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)

CONNECTIVITY_PROBES = [
    ("http://clients3.google.com/generate_204", 204),
    ("http://connectivitycheck.gstatic.com/generate_204", 204),
    ("http://www.msftconnecttest.com/connecttest.txt", 200),
]


def decode_win_bytes(raw: bytes | None) -> str:
    """Decode Windows console/CLI bytes cleanly without Turkish mojibake."""
    if not raw:
        return ""
    for enc in ("utf-8", "cp1254", "cp857", "latin-1"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


def humanize_win_error(text: str) -> str:
    """Translate cryptic Windows CLI phrases (e.g. 'elevation') into clear Turkish."""
    low = (text or "").lower()
    if "elevation" in low or "yükseltme gerekiyor" in low or "yukseltme gerekiyor" in low or "access is denied" in low or "erişim engellendi" in low:
        return "Bu işlem için Windows Yönetici İzni (UAC) gerekiyor."
    return (text or "").strip()


def _run_hidden(cmd: list[str], timeout: int = 8) -> subprocess.CompletedProcess:
    proc = subprocess.run(
        cmd,
        capture_output=True,
        timeout=timeout,
        creationflags=CREATE_NO_WINDOW,
    )
    proc.stdout = decode_win_bytes(proc.stdout)  # type: ignore[assignment]
    proc.stderr = decode_win_bytes(proc.stderr)  # type: ignore[assignment]
    return proc


def get_wifi_info() -> dict[str, Any]:
    """Parse current Windows Wi-Fi interface state via `netsh wlan show interfaces`."""
    info: dict[str, Any] = {
        "connected": False,
        "ssid": "",
        "bssid": "",
        "signal": 0,
        "band": "",
        "rx_mbps": 0.0,
        "tx_mbps": 0.0,
        "adapter": "",
        "state": "disconnected",
    }
    try:
        res = _run_hidden(["netsh", "wlan", "show", "interfaces"], timeout=5)
        out = res.stdout or ""
    except Exception:
        return info

    def _extract(pattern: str) -> str:
        m = re.search(pattern, out, re.IGNORECASE | re.MULTILINE)
        return m.group(1).strip() if m else ""

    state = _extract(r"^\s*(?:State|Durum)\s*:\s*(.+)$").lower()
    info["state"] = state or "disconnected"
    info["connected"] = state in ("connected", "bağlandı", "bağlı")
    info["adapter"] = _extract(r"^\s*(?:Description|Açıklama)\s*:\s*(.+)$")
    info["ssid"] = _extract(r"^\s*SSID\s*:\s*(.+)$")
    info["bssid"] = _extract(r"^\s*(?:AP BSSID|BSSID)\s*:\s*(.+)$")
    info["band"] = _extract(r"^\s*(?:Band|Bant)\s*:\s*(.+)$")

    sig_str = _extract(r"^\s*(?:Signal|Sinyal)\s*:\s*(\d+)%")
    if sig_str.isdigit():
        info["signal"] = int(sig_str)

    rx_str = _extract(r"^\s*(?:Receive rate|Alma hızı)[^:]*:\s*([\d.,]+)")
    tx_str = _extract(r"^\s*(?:Transmit rate|İletim hızı)[^:]*:\s*([\d.,]+)")
    for key, raw in (("rx_mbps", rx_str), ("tx_mbps", tx_str)):
        if raw:
            try:
                info[key] = float(raw.replace(",", "."))
            except ValueError:
                pass
    return info


def scan_available_ssids() -> list[str]:
    """Return visible Wi-Fi SSIDs near the device."""
    try:
        res = _run_hidden(["netsh", "wlan", "show", "networks"], timeout=6)
        ssids = re.findall(r"^\s*SSID\s+\d+\s*:\s*(.+)$", res.stdout or "", re.MULTILINE)
        unique: list[str] = []
        for s in ssids:
            cleaned = s.strip()
            if cleaned and cleaned not in unique:
                unique.append(cleaned)
        return unique
    except Exception:
        return []


def connect_to_wifi(ssid: str = "GSBWIFI", timeout_sec: int = 18) -> tuple[bool, str]:
    """Connect Windows Wi-Fi to an open SSID (creating profile if absent)."""
    current = get_wifi_info()
    if current["connected"] and current["ssid"].lower() == ssid.lower():
        return True, f"Zaten {ssid} ağına bağlısınız."

    try:
        profiles = _run_hidden(["netsh", "wlan", "show", "profiles"], timeout=5).stdout or ""
    except Exception as exc:
        return False, f"Wi-Fi profilleri okunamadı: {exc}"

    if not re.search(rf":\s*{re.escape(ssid)}\s*$", profiles, re.IGNORECASE | re.MULTILINE):
        profile_xml = f"""<?xml version="1.0"?>
<WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">
    <name>{ssid}</name>
    <SSIDConfig>
        <SSID><name>{ssid}</name></SSID>
        <nonBroadcast>false</nonBroadcast>
    </SSIDConfig>
    <connectionType>ESS</connectionType>
    <connectionMode>auto</connectionMode>
    <MSM>
        <security>
            <authEncryption>
                <authentication>open</authentication>
                <encryption>none</encryption>
                <useOneX>false</useOneX>
            </authEncryption>
        </security>
    </MSM>
</WLANProfile>"""
        tmp_path = None
        try:
            with tempfile.NamedTemporaryFile(mode="w", suffix=".xml", delete=False, encoding="utf-8") as f:
                f.write(profile_xml)
                tmp_path = f.name
            _run_hidden(["netsh", "wlan", "add", "profile", f"filename={tmp_path}", "user=current"], timeout=5)
        finally:
            if tmp_path and os.path.exists(tmp_path):
                try:
                    os.unlink(tmp_path)
                except OSError:
                    pass

    res = _run_hidden(["netsh", "wlan", "connect", f"name={ssid}"], timeout=6)
    if res.returncode != 0:
        err = humanize_win_error((res.stderr or res.stdout or "").strip())
        return False, f"Wi-Fi bağlantı komutu başarısız: {err or 'Ağ bulunamadı'}"

    deadline = time.time() + timeout_sec
    while time.time() < deadline:
        info = get_wifi_info()
        if info["connected"] and info["ssid"].lower() == ssid.lower():
            return True, f"{ssid} ağına bağlanıldı."
        time.sleep(1.0)
    return False, f"{ssid} ağına {timeout_sec} sn içinde bağlanılamadı."


def check_internet_connectivity(timeout: float = 3.0) -> dict[str, Any]:
    """Detect whether full internet works, captive portal intercepts, or offline.

    Returns:
        {
          "online": bool,
          "captive_portal": bool,
          "latency_ms": int | None,
          "redirect_url": str | None,
        }
    """
    for probe_url, expected_code in CONNECTIVITY_PROBES:
        t0 = time.perf_counter()
        try:
            resp = requests.get(probe_url, timeout=timeout, allow_redirects=False)
            latency_ms = int((time.perf_counter() - t0) * 1000)
            if resp.status_code == expected_code:
                if expected_code == 200 and "Microsoft Connect Test" not in resp.text:
                    return {
                        "online": False,
                        "captive_portal": True,
                        "latency_ms": latency_ms,
                        "redirect_url": probe_url,
                    }
                return {
                    "online": True,
                    "captive_portal": False,
                    "latency_ms": latency_ms,
                    "redirect_url": None,
                }
            if 300 <= resp.status_code < 400 or resp.status_code == 200:
                loc = resp.headers.get("Location") or ""
                return {
                    "online": False,
                    "captive_portal": True,
                    "latency_ms": latency_ms,
                    "redirect_url": loc or None,
                }
        except requests.RequestException:
            continue

    return {
        "online": False,
        "captive_portal": False,
        "latency_ms": None,
        "redirect_url": None,
    }


class BandwidthMeter:
    """Real-time local interface throughput and session byte counter via psutil."""

    def __init__(self) -> None:
        io = psutil.net_io_counters()
        self._last_ts = time.perf_counter()
        self._last_rx = io.bytes_recv
        self._last_tx = io.bytes_sent
        self._session_start_rx = io.bytes_recv
        self._session_start_tx = io.bytes_sent
        self._history_rx: list[float] = []
        self._history_tx: list[float] = []

    def reset_session(self) -> None:
        io = psutil.net_io_counters()
        self._session_start_rx = io.bytes_recv
        self._session_start_tx = io.bytes_sent

    def sample(self) -> dict[str, Any]:
        now = time.perf_counter()
        io = psutil.net_io_counters()
        dt = max(now - self._last_ts, 0.25)

        rx_bps = max(0.0, (io.bytes_recv - self._last_rx) / dt)
        tx_bps = max(0.0, (io.bytes_sent - self._last_tx) / dt)

        self._last_ts = now
        self._last_rx = io.bytes_recv
        self._last_tx = io.bytes_sent

        rx_kbps = round(rx_bps / 1024.0, 1)
        tx_kbps = round(tx_bps / 1024.0, 1)

        self._history_rx.append(rx_kbps)
        self._history_tx.append(tx_kbps)
        if len(self._history_rx) > 40:
            self._history_rx.pop(0)
            self._history_tx.pop(0)

        session_rx_mb = max(0.0, (io.bytes_recv - self._session_start_rx) / (1024.0 * 1024.0))
        session_tx_mb = max(0.0, (io.bytes_sent - self._session_start_tx) / (1024.0 * 1024.0))

        return {
            "rx_kbps": rx_kbps,
            "tx_kbps": tx_kbps,
            "session_rx_mb": round(session_rx_mb, 2),
            "session_tx_mb": round(session_tx_mb, 2),
            "session_total_mb": round(session_rx_mb + session_tx_mb, 2),
            "spark_rx": list(self._history_rx),
            "spark_tx": list(self._history_tx),
        }
