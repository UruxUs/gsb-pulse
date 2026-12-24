"""Windows BSSID / Access Point scanner, smart AP scoring, radar placement, and native wlanapi BSSID connect."""

from __future__ import annotations

import ctypes
import hashlib
import math
import re
import shutil
import subprocess
import sys
import time
from typing import Any

from core.network import _split_nmcli_terse_line, connect_to_wifi, decode_win_bytes, get_wifi_info, humanize_win_error

CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0) if sys.platform == "win32" else 0


# ── Native Windows wlanapi.dll structures for WlanScan & BSSID-targeted WlanConnect ──

if sys.platform == "win32":
    from ctypes import wintypes

    class GUID(ctypes.Structure):
        _fields_ = [
            ("Data1", wintypes.DWORD),
            ("Data2", wintypes.WORD),
            ("Data3", wintypes.WORD),
            ("Data4", ctypes.c_ubyte * 8),
        ]

    class WLAN_INTERFACE_INFO(ctypes.Structure):
        _fields_ = [
            ("InterfaceGuid", GUID),
            ("strInterfaceDescription", wintypes.WCHAR * 256),
            ("isState", wintypes.DWORD),
        ]

    class WLAN_INTERFACE_INFO_LIST(ctypes.Structure):
        _fields_ = [
            ("dwNumberOfItems", wintypes.DWORD),
            ("dwIndex", wintypes.DWORD),
            ("InterfaceInfo", WLAN_INTERFACE_INFO * 1),
        ]

    class NDIS_OBJECT_HEADER(ctypes.Structure):
        _fields_ = [
            ("Type", ctypes.c_ubyte),
            ("Revision", ctypes.c_ubyte),
            ("Size", wintypes.USHORT),
        ]

    class DOT11_BSSID_LIST(ctypes.Structure):
        _fields_ = [
            ("Header", NDIS_OBJECT_HEADER),
            ("uNumOfEntries", wintypes.ULONG),
            ("uTotalNumOfEntries", wintypes.ULONG),
            ("BSSIDs", (ctypes.c_ubyte * 6) * 1),
        ]

    class DOT11_SSID(ctypes.Structure):
        _fields_ = [
            ("uSSIDLength", wintypes.ULONG),
            ("ucSSID", ctypes.c_ubyte * 32),
        ]

    class WLAN_CONNECTION_PARAMETERS(ctypes.Structure):
        _fields_ = [
            ("wlanConnectionMode", wintypes.DWORD),   # 0 = wlan_connection_mode_profile
            ("strProfile", wintypes.LPCWSTR),
            ("pDot11Ssid", ctypes.POINTER(DOT11_SSID)),
            ("pDesiredBssidList", ctypes.POINTER(DOT11_BSSID_LIST)),
            ("dot11BssType", wintypes.DWORD),         # 1 = dot11_BSS_type_infrastructure
            ("dwFlags", wintypes.DWORD),
        ]


NDIS_OBJECT_TYPE_DEFAULT = 0x80
DOT11_BSSID_LIST_REVISION_1 = 1
WLAN_CONNECTION_MODE_PROFILE = 0
DOT11_BSS_TYPE_INFRASTRUCTURE = 1


def trigger_active_wlan_scan(wait_sec: float = 1.6) -> bool:
    """Trigger an active WLAN scan (Windows wlanapi.dll; Linux nmcli rescan)."""
    if sys.platform != "win32":
        if shutil.which("nmcli"):
            try:
                subprocess.run(["nmcli", "dev", "wifi", "rescan"], capture_output=True, timeout=6)
                return True
            except Exception:
                return False
        return False
    try:
        wlanapi = ctypes.WinDLL("wlanapi.dll")
        negotiated = wintypes.DWORD()
        handle = wintypes.HANDLE()
        if wlanapi.WlanOpenHandle(2, None, ctypes.byref(negotiated), ctypes.byref(handle)) != 0:
            return False
        try:
            iface_list_ptr = ctypes.POINTER(WLAN_INTERFACE_INFO_LIST)()
            if wlanapi.WlanEnumInterfaces(handle, None, ctypes.byref(iface_list_ptr)) != 0:
                return False
            try:
                count = iface_list_ptr.contents.dwNumberOfItems
                if count == 0:
                    return False
                guid = iface_list_ptr.contents.InterfaceInfo[0].InterfaceGuid
                wlanapi.WlanScan(handle, ctypes.byref(guid), None, None, None)
            finally:
                wlanapi.WlanFreeMemory(iface_list_ptr)
        finally:
            wlanapi.WlanCloseHandle(handle, None)
        if wait_sec > 0:
            time.sleep(wait_sec)
        return True
    except Exception:
        return False


def _parse_mac_bytes(bssid: str) -> list[int] | None:
    parts = re.split(r"[:-]", (bssid or "").strip())
    if len(parts) != 6:
        return None
    try:
        return [int(p, 16) for p in parts]
    except ValueError:
        return None


def _find_matching_profile(profiles_out: str, ssid: str) -> str | None:
    """Extract the exact saved Windows Wi-Fi profile name matching ssid (case-insensitive)."""
    target = (ssid or "").strip().lower()
    if not target:
        return None
    for line in (profiles_out or "").splitlines():
        if ":" not in line:
            continue
        _, val = line.split(":", 1)
        name = val.strip()
        if name and name.lower() == target:
            return name
    return None


def connect_to_bssid(ssid: str, bssid: str, timeout_sec: int = 14) -> tuple[bool, str, bool]:
    """Attempt to connect directly to a specific Access Point (BSSID) using Windows wlanapi.dll or Linux nmcli.

    Returns: (ok, message, exact_bssid_matched)
    """
    mac_bytes = _parse_mac_bytes(bssid)
    if not mac_bytes:
        return False, "Geçersiz BSSID / MAC adresi.", False

    if sys.platform != "win32":
        if not shutil.which("nmcli"):
            return False, "Linux'ta modem seçimi için NetworkManager (nmcli) gerekiyor.", False
        try:
            res = subprocess.run(
                ["nmcli", "dev", "wifi", "connect", ssid, "bssid", bssid],
                capture_output=True,
                timeout=max(10, timeout_sec),
            )
            if res.returncode == 0:
                info = get_wifi_info()
                exact = (info.get("bssid") or "").lower() == bssid.strip().lower()
                return True, f"Hedef modeme bağlanıldı ({bssid}).", exact
            err = decode_win_bytes(res.stderr or res.stdout).strip()
            return False, f"Modem bağlantısı başarısız: {err or 'Yanıt alınamadı'}", False
        except Exception as exc:
            return False, f"Modem değiştirme hatası: {exc}", False

    # Ensure profile exists via netsh helper first (only adds profile if absent for GSB/KYK)
    try:
        res = subprocess.run(
            ["netsh", "wlan", "show", "profiles"],
            capture_output=True,
            timeout=5,
            creationflags=CREATE_NO_WINDOW,
        )
        profiles_out = decode_win_bytes(res.stdout)
    except Exception:
        profiles_out = ""

    exact_profile = _find_matching_profile(profiles_out, ssid)
    if not exact_profile:
        if "gsb" in ssid.lower() or "kyk" in ssid.lower():
            connect_to_wifi(ssid, timeout_sec=6)
            exact_profile = ssid
        else:
            return (
                False,
                f"'{ssid}' daha önce bu bilgisayara kaydedilmemiş. Şifreli ağlara ilk kez Windows Wi-Fi menüsünden bağlanın.",
                False,
            )

    cur_info = get_wifi_info()
    cur_ssid = (cur_info.get("ssid") or "").strip()
    target_low = bssid.strip().lower()

    # Case A: Switching to a DIFFERENT SSID -> use netsh directly (do NOT WlanDisconnect,
    # otherwise Windows Auto-Connect snaps straight back to the previous network).
    if cur_ssid.lower() != ssid.lower():
        try:
            cmd = ["netsh", "wlan", "connect", f"name={exact_profile}", f"ssid={ssid}"]
            res = subprocess.run(cmd, capture_output=True, timeout=8, creationflags=CREATE_NO_WINDOW)
            if res.returncode != 0:
                err = humanize_win_error(decode_win_bytes(res.stderr or res.stdout).strip())
                return False, f"'{ssid}' ağına geçiş başarısız: {err or 'Yanıt alınamadı.'}", False
        except Exception as exc:
            return False, f"'{ssid}' ağına geçiş hatası: {exc}", False

        deadline = time.time() + timeout_sec
        while time.time() < deadline:
            info = get_wifi_info()
            if info.get("connected") and (info.get("ssid") or "").lower() == ssid.lower():
                cur_bssid = (info.get("bssid") or "").lower()
                return True, f"'{ssid}' ağına bağlanıldı.", cur_bssid == target_low
            time.sleep(0.6)
        return False, f"'{ssid}' ağına {timeout_sec} sn içinde bağlanılamadı.", False

    # Case B: Switching BSSID on the SAME SSID (e.g., GSBWIFI 2.4 GHz <-> 5 GHz)
    try:
        wlanapi = ctypes.WinDLL("wlanapi.dll")
        negotiated = wintypes.DWORD()
        handle = wintypes.HANDLE()
        if wlanapi.WlanOpenHandle(2, None, ctypes.byref(negotiated), ctypes.byref(handle)) != 0:
            return False, "Windows WLAN API açılamadı.", False
        fallback_used = False
        fallback_err = 0
        try:
            iface_list_ptr = ctypes.POINTER(WLAN_INTERFACE_INFO_LIST)()
            if wlanapi.WlanEnumInterfaces(handle, None, ctypes.byref(iface_list_ptr)) != 0:
                return False, "Wi-Fi arayüzü bulunamadı.", False
            try:
                if iface_list_ptr.contents.dwNumberOfItems == 0:
                    return False, "Aktif Wi-Fi kartı bulunamadı.", False
                guid = iface_list_ptr.contents.InterfaceInfo[0].InterfaceGuid

                bssid_list = DOT11_BSSID_LIST()
                bssid_list.Header.Type = NDIS_OBJECT_TYPE_DEFAULT
                bssid_list.Header.Revision = DOT11_BSSID_LIST_REVISION_1
                bssid_list.Header.Size = ctypes.sizeof(DOT11_BSSID_LIST)
                bssid_list.uNumOfEntries = 1
                bssid_list.uTotalNumOfEntries = 1
                for i, b in enumerate(mac_bytes):
                    bssid_list.BSSIDs[0][i] = b

                ssid_bytes = ssid.encode("utf-8")[:32]
                dot11_ssid = DOT11_SSID()
                dot11_ssid.uSSIDLength = len(ssid_bytes)
                for i, b in enumerate(ssid_bytes):
                    dot11_ssid.ucSSID[i] = b

                params = WLAN_CONNECTION_PARAMETERS()
                params.wlanConnectionMode = WLAN_CONNECTION_MODE_PROFILE
                params.strProfile = exact_profile
                params.pDot11Ssid = ctypes.pointer(dot11_ssid)
                params.pDesiredBssidList = ctypes.pointer(bssid_list)
                params.dot11BssType = DOT11_BSS_TYPE_INFRASTRUCTURE
                params.dwFlags = 0

                # Short gap minimizes Windows Auto-Connect snapping back to the old AP
                wlanapi.WlanDisconnect(handle, ctypes.byref(guid), None)
                time.sleep(0.15)
                err = wlanapi.WlanConnect(handle, ctypes.byref(guid), ctypes.byref(params), None)
                if err != 0:
                    fallback_used = True
                    fallback_err = err
                    subprocess.run(
                        ["netsh", "wlan", "connect", f"name={exact_profile}"],
                        capture_output=True,
                        timeout=6,
                        creationflags=CREATE_NO_WINDOW,
                    )
            finally:
                wlanapi.WlanFreeMemory(iface_list_ptr)
        finally:
            wlanapi.WlanCloseHandle(handle, None)

        if fallback_used:
            return (
                False,
                f"Hedef modem Windows tarafından reddedildi (kod={fallback_err}); mevcut ağ bağlantısı yeniden denendi.",
                False,
            )

        start_wait = time.time()
        deadline = start_wait + timeout_sec
        while time.time() < deadline:
            info = get_wifi_info()
            if info.get("connected") and (info.get("ssid") or "").lower() == ssid.lower():
                cur_bssid = (info.get("bssid") or "").lower()
                if cur_bssid == target_low:
                    return True, f"Hedef modeme doğrudan bağlanıldı ({bssid}).", True
                # Give driver at least 3.5s to complete target BSSID association (e.g., 5 GHz)
                if (time.time() - start_wait) >= 3.5:
                    return (
                        True,
                        f"{ssid} ağına bağlanıldı (Wi-Fi sürücüsü {cur_bssid or 'farklı bir AP'} seçti).",
                        False,
                    )
            time.sleep(0.6)
        return False, f"{bssid} modemine {timeout_sec} sn içinde bağlanılamadı.", False
    except Exception as exc:
        return False, f"Modem değiştirme hatası: {exc}", False


def _score_ap(ap: dict[str, Any]) -> tuple[int, list[str]]:
    """Compute a 0-100 quality score considering signal, band (5GHz), Wi-Fi generation, stations, and channel load."""
    sig = int(ap.get("signal") or 0)
    band = (ap.get("band") or "").lower()
    radio = (ap.get("radio_type") or "").lower()
    stations = ap.get("connected_stations")
    util = ap.get("channel_util_pct")

    score = float(sig) * 0.72
    reasons: list[str] = []

    if "5" in band or "6" in band:
        if sig >= 45:
            score += 22.0
            reasons.append("5 GHz hızlı bant")
        else:
            score += 8.0
            reasons.append("5 GHz (uzak)")
    else:
        reasons.append("2.4 GHz")

    if "ax" in radio:
        score += 9.0
        reasons.append("Wi-Fi 6")
    elif "ac" in radio:
        score += 6.0
        reasons.append("Wi-Fi 5")
    elif "n" in radio:
        score += 3.0

    if stations is not None:
        if stations <= 3:
            score += 8.0
            reasons.append(f"Az yoğun ({stations} cihaz)")
        elif stations >= 12:
            score -= min(22.0, (stations - 8) * 1.6)
            reasons.append(f"Kalabalık ({stations} cihaz)")
        else:
            reasons.append(f"{stations} cihaz")

    if util is not None:
        if util <= 15:
            score += 6.0
        elif util >= 45:
            score -= min(24.0, (util - 30) * 0.5)
            reasons.append(f"Kanal %{util} dolu")

    if sig >= 75:
        reasons.insert(0, "Çok yakın")
    elif sig >= 55:
        reasons.insert(0, "İyi sinyal")
    elif sig < 35:
        reasons.insert(0, "Zayıf sinyal")

    final_score = max(1, min(100, int(round(score))))
    return final_score, reasons[:3]


def _radar_coords(bssid: str, signal: int) -> tuple[float, float]:
    """Deterministic radar (x, y) in [-1, 1] space: stronger signal = closer to center."""
    digest = hashlib.sha256(bssid.lower().encode("ascii")).digest()
    angle = (int.from_bytes(digest[:2], "big") / 65535.0) * 2.0 * math.pi
    # Signal 100% -> radius 0.16, Signal 15% -> radius 0.90
    clamped = max(12, min(100, signal))
    radius = 0.92 - ((clamped - 12) / 88.0) * 0.74
    return round(radius * math.cos(angle), 3), round(radius * math.sin(angle), 3)


def parse_netsh_bssid_output(raw: str, current_bssid: str = "") -> list[dict[str, Any]]:
    """Parse `netsh wlan show networks mode=bssid` into rich structured AP entries."""
    aps: list[dict[str, Any]] = []
    cur_ssid = ""
    cur_auth = ""
    cur_ap: dict[str, Any] | None = None
    cur_bssid_low = (current_bssid or "").strip().lower()

    def _flush() -> None:
        nonlocal cur_ap
        if not cur_ap or not cur_ap.get("bssid"):
            cur_ap = None
            return
        # Infer band from channel if Windows omitted Band field
        if not cur_ap.get("band") and cur_ap.get("channel"):
            ch = cur_ap["channel"]
            cur_ap["band"] = "5 GHz" if ch >= 32 else "2.4 GHz"
        score, reasons = _score_ap(cur_ap)
        rx, ry = _radar_coords(cur_ap["bssid"], cur_ap.get("signal", 0))
        cur_ap["score"] = score
        cur_ap["reasons"] = reasons
        cur_ap["radar_x"] = rx
        cur_ap["radar_y"] = ry
        cur_ap["is_current"] = cur_ap["bssid"].lower() == cur_bssid_low and bool(cur_bssid_low)
        cur_ap["is_gsb"] = any(tok in cur_ap["ssid"].lower() for tok in ("gsb", "kyk"))
        cur_ap["is_5ghz"] = "5" in (cur_ap.get("band") or "") or "6" in (cur_ap.get("band") or "")
        aps.append(cur_ap)
        cur_ap = None

    for line in (raw or "").splitlines():
        m_ssid = re.match(r"^\s*SSID\s+\d+\s*:\s*(.*)$", line, re.IGNORECASE)
        if m_ssid:
            _flush()
            cur_ssid = m_ssid.group(1).strip()
            cur_auth = ""
            continue

        m_auth = re.match(r"^\s*(?:Authentication|Kimlik doğrulama)\s*:\s*(.+)$", line, re.IGNORECASE)
        if m_auth and cur_ap is None:
            cur_auth = m_auth.group(1).strip()
            continue

        m_bssid = re.match(r"^\s*BSSID\s+\d+\s*:\s*([0-9a-fA-F:.-]+)", line, re.IGNORECASE)
        if m_bssid:
            _flush()
            cur_ap = {
                "ssid": cur_ssid or "(Gizli Ağ)",
                "auth": cur_auth,
                "bssid": m_bssid.group(1).strip().lower(),
                "signal": 0,
                "radio_type": "",
                "band": "",
                "channel": 0,
                "connected_stations": None,
                "channel_util_pct": None,
                "recommended": False,
            }
            continue

        if cur_ap is None:
            continue

        m_sig = re.match(r"^\s*(?:Signal|Sinyal)\s*:\s*(\d+)\s*%", line, re.IGNORECASE)
        if m_sig:
            cur_ap["signal"] = int(m_sig.group(1))
            continue

        m_rad = re.match(r"^\s*(?:Radio type|Radyo türü)\s*:\s*(.+)$", line, re.IGNORECASE)
        if m_rad:
            cur_ap["radio_type"] = m_rad.group(1).strip()
            continue

        m_band = re.match(r"^\s*(?:Band|Bant)\s*:\s*(.+)$", line, re.IGNORECASE)
        if m_band:
            cur_ap["band"] = m_band.group(1).strip()
            continue

        m_ch = re.match(r"^\s*(?:Channel|Kanal)\s*:\s*(\d+)", line, re.IGNORECASE)
        if m_ch:
            cur_ap["channel"] = int(m_ch.group(1))
            continue

        m_sta = re.match(r"^\s*(?:Connected Stations|Bağlı İstasyonlar)\s*:\s*(\d+)", line, re.IGNORECASE)
        if m_sta:
            cur_ap["connected_stations"] = int(m_sta.group(1))
            continue

        m_util = re.match(r"^\s*(?:Channel Utilization|Kanal Kullanımı)\s*:\s*\d+\s*\((\d+)\s*%\)", line, re.IGNORECASE)
        if m_util:
            cur_ap["channel_util_pct"] = int(m_util.group(1))
            continue

    _flush()

    # Sort best score first
    aps.sort(key=lambda a: (a["is_gsb"], a["score"], a["signal"]), reverse=True)

    # Mark #1 GSB AP as recommended (or #1 overall if no GSB AP visible)
    gsb_aps = [a for a in aps if a["is_gsb"]]
    if gsb_aps:
        gsb_aps[0]["recommended"] = True
    elif aps:
        aps[0]["recommended"] = True

    return aps


def parse_nmcli_bssid_output(raw: str, current_bssid: str = "") -> list[dict[str, Any]]:
    """Parse `nmcli -t -f IN-USE,SSID,BSSID,CHAN,FREQ,SIGNAL,RATE,SECURITY dev wifi list` into scored AP entries."""
    aps: list[dict[str, Any]] = []
    cur_low = (current_bssid or "").strip().lower()
    seen: set[str] = set()

    for line in (raw or "").splitlines():
        cols = _split_nmcli_terse_line(line)
        if len(cols) < 6:
            continue
        in_use = cols[0].strip() in ("*", "yes", "evet")
        ssid = cols[1].strip() or "(Gizli Ağ)"
        bssid = cols[2].strip().lower()
        if not bssid or bssid in seen:
            continue
        seen.add(bssid)

        ch = int(cols[3].strip()) if cols[3].strip().isdigit() else 0
        m_freq = re.search(r"(\d+)", cols[4])
        mhz = int(m_freq.group(1)) if m_freq else 0
        band = "5 GHz" if mhz >= 4900 else ("2.4 GHz" if mhz >= 2400 else ("5 GHz" if ch >= 36 else "2.4 GHz"))
        sig = int(cols[5].strip()) if cols[5].strip().isdigit() else 0
        rate = cols[6].strip() if len(cols) > 6 else ""
        sec = cols[7].strip() if len(cols) > 7 else ""
        radio = "802.11ac" if "5" in band else "802.11n"

        ap: dict[str, Any] = {
            "ssid": ssid,
            "auth": sec or "Open",
            "bssid": bssid,
            "signal": sig,
            "radio_type": radio,
            "band": band,
            "channel": ch,
            "connected_stations": None,
            "channel_util_pct": None,
            "recommended": False,
            "rate": rate,
        }
        score, reasons = _score_ap(ap)
        rx, ry = _radar_coords(bssid, sig)
        ap["score"] = score
        ap["reasons"] = reasons
        ap["radar_x"] = rx
        ap["radar_y"] = ry
        ap["is_current"] = in_use or bool(cur_low and bssid == cur_low)
        ap["is_gsb"] = any(k in ssid.lower() for k in ("gsb", "kyk"))
        ap["is_5ghz"] = "5" in band or "6" in band
        aps.append(ap)

    aps.sort(key=lambda a: (a["is_gsb"], a["score"], a["signal"]), reverse=True)
    gsb_aps = [a for a in aps if a["is_gsb"]]
    if gsb_aps:
        gsb_aps[0]["recommended"] = True
    elif aps:
        aps[0]["recommended"] = True
    return aps


def scan_access_points(active_scan: bool = True) -> dict[str, Any]:
    """Trigger optional active WLAN scan and return scored AP list + current AP metadata."""
    if sys.platform != "win32":
        wifi = get_wifi_info()
        if not shutil.which("nmcli"):
            return {"ok": False, "error": "Modem taraması için Linux'ta NetworkManager (nmcli) gerekiyor.", "aps": [], "gsb_count": 0, "current_bssid": ""}
        try:
            res = subprocess.run(
                [
                    "nmcli", "-t", "-f",
                    "IN-USE,SSID,BSSID,CHAN,FREQ,SIGNAL,RATE,SECURITY",
                    "dev", "wifi", "list",
                    "--rescan", "yes" if active_scan else "no",
                ],
                capture_output=True,
                timeout=10,
            )
            raw = decode_win_bytes(res.stdout)
        except Exception as exc:
            return {"ok": False, "error": str(exc), "aps": [], "gsb_count": 0, "current_bssid": ""}
        aps = parse_nmcli_bssid_output(raw, current_bssid=wifi.get("bssid", ""))
        gsb_aps = [a for a in aps if a["is_gsb"]]
        return {
            "ok": True,
            "aps": aps,
            "gsb_count": len(gsb_aps),
            "total_count": len(aps),
            "current_ssid": wifi.get("ssid", ""),
            "current_bssid": wifi.get("bssid", ""),
            "current_signal": wifi.get("signal", 0),
            "best_gsb": gsb_aps[0] if gsb_aps else None,
            "scanned_at": int(time.time()),
        }

    if active_scan:
        trigger_active_wlan_scan(wait_sec=1.3)

    wifi = get_wifi_info()
    try:
        res = subprocess.run(
            ["netsh", "wlan", "show", "networks", "mode=bssid"],
            capture_output=True,
            timeout=8,
            creationflags=CREATE_NO_WINDOW,
        )
        raw = decode_win_bytes(res.stdout)
    except Exception as exc:
        return {"ok": False, "error": humanize_win_error(str(exc)), "aps": [], "gsb_count": 0, "current_bssid": ""}

    aps = parse_netsh_bssid_output(raw, current_bssid=wifi.get("bssid", ""))
    gsb_aps = [a for a in aps if a["is_gsb"]]
    best_gsb = gsb_aps[0] if gsb_aps else None

    return {
        "ok": True,
        "aps": aps,
        "gsb_count": len(gsb_aps),
        "total_count": len(aps),
        "current_ssid": wifi.get("ssid", ""),
        "current_bssid": wifi.get("bssid", ""),
        "current_signal": wifi.get("signal", 0),
        "best_gsb": best_gsb,
        "scanned_at": int(time.time()),
    }
