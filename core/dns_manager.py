"""Windows DNS inspector, accurate UDP DNS probe, preset/custom DNS toggle (UAC-aware), and Flush DNS."""

from __future__ import annotations

import ctypes
import ipaddress
import os
from pathlib import Path
import re
import shutil
import socket
import struct
import subprocess
import sys
import time
from typing import Any

from core.network import decode_win_bytes, humanize_win_error

if sys.platform == "win32":
    from ctypes import wintypes

CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0) if sys.platform == "win32" else 0

DNS_PRESETS: list[dict[str, Any]] = [
    {
        "id": "dhcp",
        "name": "Otomatik (DNS Kapat / Yurt DNS)",
        "desc": "Özel DNS kullanmaz, ağın kendi DNS'ini alır. GSB portalı ve kota ekranı için en uyumlu moddur.",
        "primary": "",
        "secondary": "",
        "tag": "Portal Dostu",
    },
    {
        "id": "cloudflare",
        "name": "Cloudflare",
        "desc": "Çok düşük gecikme ve gizlilik odaklı küresel DNS",
        "primary": "1.1.1.1",
        "secondary": "1.0.0.1",
        "tag": "Hızlı",
    },
    {
        "id": "google",
        "name": "Google Public DNS",
        "desc": "Yüksek kararlılık ve geniş global önbellek",
        "primary": "8.8.8.8",
        "secondary": "8.8.4.4",
        "tag": "Kararlı",
    },
    {
        "id": "quad9",
        "name": "Quad9 Güvenlik",
        "desc": "Zararlı site ve oltalama korumalı DNS",
        "primary": "9.9.9.9",
        "secondary": "149.112.112.112",
        "tag": "Güvenli",
    },
    {
        "id": "adguard",
        "name": "AdGuard DNS",
        "desc": "Ağ düzeyinde reklam ve izleyici engelleme",
        "primary": "94.140.14.14",
        "secondary": "94.140.15.15",
        "tag": "Reklamsız",
    },
    {
        "id": "opendns",
        "name": "Cisco OpenDNS",
        "desc": "Güvenilir alternatif DNS çözümleyici",
        "primary": "208.67.222.222",
        "secondary": "208.67.220.220",
        "tag": "Alternatif",
    },
]

KNOWN_PUBLIC_DNS = {
    "1.1.1.1", "1.0.0.1",
    "8.8.8.8", "8.8.4.4",
    "9.9.9.9", "149.112.112.112",
    "94.140.14.14", "94.140.15.15",
    "208.67.222.222", "208.67.220.220",
}


def _run_hidden(cmd: list[str], timeout: int = 8) -> subprocess.CompletedProcess:
    kwargs: dict[str, Any] = {"capture_output": True, "timeout": timeout}
    if sys.platform == "win32" and CREATE_NO_WINDOW:
        kwargs["creationflags"] = CREATE_NO_WINDOW
    proc = subprocess.run(cmd, **kwargs)
    proc.stdout = decode_win_bytes(proc.stdout)  # type: ignore[assignment]
    proc.stderr = decode_win_bytes(proc.stderr)  # type: ignore[assignment]
    return proc


def is_admin() -> bool:
    if sys.platform != "win32":
        return hasattr(os, "geteuid") and os.geteuid() == 0
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return False


def relaunch_as_admin() -> tuple[bool, str]:
    """Prompt elevation (Windows UAC; on Linux NetworkManager uses Polkit directly)."""
    if sys.platform != "win32":
        return True, "Linux'ta DNS değişiklikleri NetworkManager (Polkit) yetkisiyle doğrudan yapılır."
    if is_admin():
        return True, "Uygulama zaten yönetici izniyle çalışıyor."
    if getattr(sys, "frozen", False):
        exe = sys.executable
        params = ""
    else:
        exe = sys.executable
        params = f'"{os.path.abspath(sys.argv[0])}"'
    rc = ctypes.windll.shell32.ShellExecuteW(None, "runas", exe, params, None, 1)
    if rc <= 32:
        return False, "Yönetici izni (UAC) onaylanmadı."
    return True, "Yönetici izniyle yeniden başlatılıyor…"


def _linux_active_wifi_connection() -> str:
    if not shutil.which("nmcli"):
        return ""
    try:
        res = _run_hidden(["nmcli", "-t", "-f", "NAME,TYPE", "con", "show", "--active"], timeout=5)
        for line in (res.stdout or "").splitlines():
            parts = line.rsplit(":", 1)
            if len(parts) == 2 and "wireless" in parts[1].lower():
                return parts[0].strip()
    except Exception:
        pass
    return ""


def get_wifi_interface_name() -> str:
    """Return active Wi-Fi interface/connection alias."""
    if sys.platform != "win32":
        return _linux_active_wifi_connection() or "Wi-Fi"
    try:
        res = _run_hidden(["netsh", "wlan", "show", "interfaces"], timeout=5)
        m = re.search(r"^\s*(?:Name|Ad)\s*:\s*(.+)$", res.stdout or "", re.IGNORECASE | re.MULTILINE)
        if m:
            return m.group(1).strip()
    except Exception:
        pass
    return "Wi-Fi"


def resolve_system_gsb_ip() -> str:
    try:
        return socket.gethostbyname("wifi.gsb.gov.tr")
    except OSError:
        return ""


def get_current_dns(interface_name: str | None = None) -> dict[str, Any]:
    """Read current IPv4 DNS servers, DHCP/Static mode, and wifi.gsb.gov.tr resolution status."""
    iface = interface_name or get_wifi_interface_name()
    mode = "unknown"
    servers: list[str] = []

    if sys.platform != "win32":
        con_name = _linux_active_wifi_connection()
        if con_name and shutil.which("nmcli"):
            try:
                res = _run_hidden(
                    ["nmcli", "-t", "-f", "ipv4.ignore-auto-dns,ipv4.dns,IP4.DNS", "con", "show", con_name],
                    timeout=5,
                )
                out = res.stdout or ""
                ignore_auto = "ipv4.ignore-auto-dns:yes" in out.lower()
                mode = "static" if ignore_auto else "dhcp"
                servers = re.findall(r"\b(?:\d{1,3}\.){3}\d{1,3}\b", out)
            except Exception:
                pass
        if not servers:
            try:
                rc = Path("/etc/resolv.conf").read_text(encoding="utf-8", errors="replace")
                servers = re.findall(r"^\s*nameserver\s+((?:\d{1,3}\.){3}\d{1,3})", rc, re.MULTILINE)
                if mode == "unknown":
                    mode = "dhcp"
            except OSError:
                pass
    else:
        try:
            res = _run_hidden(["netsh", "interface", "ip", "show", "dnsservers", f"name={iface}"], timeout=5)
            out = res.stdout or ""
            if "dhcp" in out.lower():
                mode = "dhcp"
            elif "static" in out.lower() or "statik" in out.lower() or "el ile" in out.lower():
                mode = "static"
            servers = re.findall(r"\b(?:\d{1,3}\.){3}\d{1,3}\b", out)
        except Exception:
            pass

    matched_preset = "custom"
    if mode == "dhcp":
        matched_preset = "dhcp"
    elif servers:
        p1 = servers[0]
        for preset in DNS_PRESETS:
            if preset["primary"] and preset["primary"] == p1:
                matched_preset = preset["id"]
                break

    using_public_dns = any(s in KNOWN_PUBLIC_DNS for s in servers)
    # Only treat custom DNS as ON when user explicitly set Static DNS (some dorm DHCPs assign 1.1.1.1)
    custom_dns_on = (mode == "static")

    return {
        "interface": iface,
        "mode": mode,
        "servers": servers,
        "preset_id": matched_preset,
        "custom_dns_on": custom_dns_on,
        "using_public_dns": using_public_dns,
        "is_admin": is_admin(),
        "presets": DNS_PRESETS,
    }


def _build_dns_query_packet(domain: str) -> bytes:
    tx_id = os.urandom(2)
    flags = b"\x01\x00"
    counts = struct.pack(">HHHH", 1, 0, 0, 0)
    qname = b"".join(bytes([len(p)]) + p.encode("ascii") for p in domain.split(".")) + b"\x00"
    qtype_qclass = struct.pack(">HH", 1, 1)
    return tx_id + flags + counts + qname + qtype_qclass


def measure_dns_query(server_ip: str, domain: str = "cloudflare.com", timeout: float = 1.6) -> dict[str, Any]:
    """Query a DNS server over UDP:53 and return latency + whether domain actually resolved (RCODE=0 & answers>0)."""
    try:
        ipaddress.IPv4Address(server_ip)
    except ValueError:
        return {"latency_ms": None, "resolved": False, "rcode": -1}

    pkt = _build_dns_query_packet(domain)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(timeout)
    try:
        t0 = time.perf_counter()
        sock.sendto(pkt, (server_ip, 53))
        data, _ = sock.recvfrom(512)
        dt = max(1, int(round((time.perf_counter() - t0) * 1000)))
        if len(data) >= 12 and data[:2] == pkt[:2]:
            flags, _, an_count = struct.unpack(">HHH", data[2:8])
            rcode = flags & 0x0F
            return {
                "latency_ms": dt,
                "resolved": (rcode == 0 and an_count > 0),
                "rcode": rcode,
            }
        return {"latency_ms": None, "resolved": False, "rcode": -1}
    except OSError:
        return {"latency_ms": None, "resolved": False, "rcode": -1}
    finally:
        sock.close()


def measure_dns_latency(server_ip: str, domain: str = "cloudflare.com", timeout: float = 1.6) -> int | None:
    res = measure_dns_query(server_ip, domain=domain, timeout=timeout)
    return res["latency_ms"]


def benchmark_dns_presets() -> dict[str, Any]:
    """Benchmark all preset DNS servers and test real wifi.gsb.gov.tr resolution."""
    results: list[dict[str, Any]] = []
    for preset in DNS_PRESETS:
        ip = preset["primary"]
        if not ip:
            continue
        q_pub = measure_dns_query(ip, domain="cloudflare.com", timeout=1.5)
        q_gsb = measure_dns_query(ip, domain="wifi.gsb.gov.tr", timeout=1.5)
        results.append({
            "id": preset["id"],
            "name": preset["name"],
            "primary": ip,
            "latency_ms": q_pub["latency_ms"],
            "gsb_resolved": q_gsb["resolved"],
            "gsb_resolve_ms": q_gsb["latency_ms"] if q_gsb["resolved"] else None,
            "reachable": q_pub["latency_ms"] is not None,
        })

    reachable = [r for r in results if r["reachable"]]
    reachable.sort(key=lambda r: r["latency_ms"])
    fastest = reachable[0] if reachable else None

    return {
        "results": results,
        "fastest": fastest,
        "system_gsb_ip": resolve_system_gsb_ip(),
    }


if sys.platform == "win32":
    class _SHELLEXECUTEINFOW(ctypes.Structure):
        _fields_ = [
            ("cbSize", wintypes.DWORD),
            ("fMask", wintypes.ULONG),
            ("hwnd", wintypes.HWND),
            ("lpVerb", wintypes.LPCWSTR),
            ("lpFile", wintypes.LPCWSTR),
            ("lpParameters", wintypes.LPCWSTR),
            ("lpDirectory", wintypes.LPCWSTR),
            ("nShow", ctypes.c_int),
            ("hInstApp", wintypes.HINSTANCE),
            ("lpIDList", wintypes.LPVOID),
            ("lpClass", wintypes.LPCWSTR),
            ("hkeyClass", wintypes.HKEY),
            ("dwHotKey", wintypes.DWORD),
            ("hIconOrMonitor", wintypes.HANDLE),
            ("hProcess", wintypes.HANDLE),
        ]


_SEE_MASK_NOCLOSEPROCESS = 0x00000040
_WAIT_TIMEOUT = 0x00000102


def _run_elevated_commands(commands: list[str]) -> tuple[bool, str]:
    """Run commands with Administrator privileges, waiting for UAC & process exit."""
    if is_admin():
        for cmd in commands:
            res = _run_hidden(["cmd", "/c", cmd], timeout=10)
            if res.returncode != 0:
                raw_err = (res.stderr or res.stdout or "Komut başarısız oldu.").strip()
                return False, humanize_win_error(raw_err)
        return True, "İşlem yönetici yetkisiyle tamamlandı."

    joined = " & ".join(commands)
    sei = _SHELLEXECUTEINFOW()
    sei.cbSize = ctypes.sizeof(_SHELLEXECUTEINFOW)
    sei.fMask = _SEE_MASK_NOCLOSEPROCESS
    sei.lpVerb = "runas"
    sei.lpFile = "cmd.exe"
    sei.lpParameters = f'/c "{joined}"'
    sei.nShow = 0  # SW_HIDE

    shell32 = ctypes.windll.shell32
    kernel32 = ctypes.windll.kernel32
    shell32.ShellExecuteExW.argtypes = [ctypes.POINTER(_SHELLEXECUTEINFOW)]
    shell32.ShellExecuteExW.restype = wintypes.BOOL

    if not shell32.ShellExecuteExW(ctypes.byref(sei)):
        return False, "Windows Yönetici İzni (UAC) onaylanmadı."

    if not sei.hProcess:
        time.sleep(1.5)
        return True, "İşlem yönetici izniyle başlatıldı."

    try:
        wait_rc = kernel32.WaitForSingleObject(sei.hProcess, 15000)
        if wait_rc == _WAIT_TIMEOUT:
            return False, "Yönetici izni komutu zaman aşımına uğradı."
        exit_code = wintypes.DWORD()
        if kernel32.GetExitCodeProcess(sei.hProcess, ctypes.byref(exit_code)) and exit_code.value != 0:
            return False, f"Yönetici komutu hata koduyla döndü (kod={exit_code.value})."
        return True, "İşlem Windows Yönetici İzni (UAC) ile tamamlandı."
    finally:
        kernel32.CloseHandle(sei.hProcess)


def flush_dns_cache() -> tuple[bool, str]:
    """Flush OS DNS resolver cache (Windows dnsapi/ipconfig; Linux resolvectl)."""
    if sys.platform != "win32":
        for cmd in (["resolvectl", "flush-caches"], ["systemd-resolve", "--flush-caches"]):
            if shutil.which(cmd[0]):
                try:
                    res = _run_hidden(cmd, timeout=5)
                    if res.returncode == 0:
                        return True, "Linux DNS önbelleği temizlendi."
                except Exception:
                    pass
        return True, "Linux sisteminde yerel DNS önbelleği servisi aktif değil (gerekmiyor)."
    try:
        dnsapi = ctypes.WinDLL("dnsapi.dll")
        dnsapi.DnsFlushResolverCache.restype = wintypes.BOOL
        if dnsapi.DnsFlushResolverCache():
            return True, "Windows DNS önbelleği temizlendi."
    except Exception:
        pass

    try:
        res = _run_hidden(["ipconfig", "/flushdns"], timeout=6)
        combined = f"{res.stdout} {res.stderr}".lower()
        if res.returncode == 0 and "elevation" not in combined and "yükseltme" not in combined:
            return True, "Windows DNS önbelleği temizlendi."
    except Exception:
        pass

    ok, msg = _run_elevated_commands(["ipconfig /flushdns"])
    if ok:
        return True, "Windows DNS önbelleği yönetici izniyle temizlendi."
    return False, msg


def _validate_ipv4(addr: str) -> str | None:
    addr = (addr or "").strip()
    if not addr:
        return None
    try:
        return str(ipaddress.IPv4Address(addr))
    except ValueError:
        return None


def _run_elevated_netsh(commands: list[str]) -> tuple[bool, str]:
    return _run_elevated_commands([*commands, "ipconfig /flushdns"])


_UNSAFE_CMD_CHARS_RE = re.compile(r'["%^&|<>!;\r\n]')


def apply_dns(primary: str = "", secondary: str = "", dhcp: bool = False, interface_name: str | None = None) -> tuple[bool, str]:
    """Switch Wi-Fi DNS to Automatic (DHCP / Disable Custom DNS) or static IPv4 servers."""
    iface = (interface_name or get_wifi_interface_name()).strip()
    if not iface or _UNSAFE_CMD_CHARS_RE.search(iface):
        return False, "Bağdaştırıcı adı geçersiz veya güvenli olmayan karakterler içeriyor."
    safe_iface = iface

    if sys.platform != "win32":
        if not shutil.which("nmcli"):
            return False, "Linux'ta DNS değişikliği için NetworkManager (nmcli) gerekiyor."
        con_name = _linux_active_wifi_connection() or safe_iface
        if dhcp:
            r1 = _run_hidden(["nmcli", "con", "mod", con_name, "ipv4.ignore-auto-dns", "no", "ipv4.dns", ""], timeout=8)
            if r1.returncode != 0:
                return False, f"DNS sıfırlanamadı: {(r1.stderr or r1.stdout).strip()}"
            _run_hidden(["nmcli", "con", "up", con_name], timeout=12)
            flush_dns_cache()
            return True, f"'{con_name}' için özel DNS kapatıldı (Otomatik / Yurt DNS aktif)."

        p1 = _validate_ipv4(primary)
        if not p1:
            return False, "Geçerli bir birincil IPv4 DNS adresi girin (örn. 1.1.1.1)."
        p2 = _validate_ipv4(secondary)
        if secondary.strip() and not p2:
            return False, "İkincil DNS adresi geçerli bir IPv4 değil."
        dns_val = f"{p1} {p2}" if p2 else p1
        r1 = _run_hidden(["nmcli", "con", "mod", con_name, "ipv4.ignore-auto-dns", "yes", "ipv4.dns", dns_val], timeout=8)
        if r1.returncode != 0:
            return False, f"DNS uygulanamadı: {(r1.stderr or r1.stdout).strip()}"
        _run_hidden(["nmcli", "con", "up", con_name], timeout=12)
        flush_dns_cache()
        return True, f"'{con_name}' DNS sunucuları ayarlandı: {dns_val}"

    if dhcp:
        ok, msg = _run_elevated_netsh([f'netsh interface ip set dns name="{safe_iface}" source=dhcp'])
        if ok:
            return True, f"'{safe_iface}' için özel DNS kapatıldı (Otomatik / Yurt DNS aktif)."
        return False, msg

    p1 = _validate_ipv4(primary)
    if not p1:
        return False, "Geçerli bir birincil IPv4 DNS adresi girin (örn. 1.1.1.1)."

    cmds = [f'netsh interface ip set dns name="{safe_iface}" source=static address={p1} validate=no']
    p2 = _validate_ipv4(secondary)
    if secondary.strip() and not p2:
        return False, "İkincil DNS adresi geçerli bir IPv4 değil."
    if p2:
        cmds.append(f'netsh interface ip add dns name="{safe_iface}" address={p2} index=2 validate=no')

    ok, msg = _run_elevated_netsh(cmds)
    if ok:
        label = f"{p1}" + (f", {p2}" if p2 else "")
        return True, f"'{safe_iface}' DNS sunucuları ayarlandı: {label}"
    return False, msg
