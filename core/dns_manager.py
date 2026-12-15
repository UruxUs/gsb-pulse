"""Windows DNS inspector, live UDP DNS latency benchmark, preset/custom DNS switcher (UAC-aware), and Flush DNS."""

from __future__ import annotations

import ctypes
import ipaddress
import os
import re
import socket
import struct
import subprocess
import time
from typing import Any


CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)

DNS_PRESETS: list[dict[str, Any]] = [
    {
        "id": "dhcp",
        "name": "Otomatik (DHCP)",
        "desc": "Yurt / modem DNS'i — GSB portal girişi için en uyumlu seçenek",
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


def _run_hidden(cmd: list[str], timeout: int = 8) -> subprocess.CompletedProcess:
    return subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        creationflags=CREATE_NO_WINDOW,
    )


def is_admin() -> bool:
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return False


def get_wifi_interface_name() -> str:
    """Return active Windows Wi-Fi interface alias (usually 'Wi-Fi')."""
    try:
        res = _run_hidden(["netsh", "wlan", "show", "interfaces"], timeout=5)
        m = re.search(r"^\s*(?:Name|Ad)\s*:\s*(.+)$", res.stdout or "", re.IGNORECASE | re.MULTILINE)
        if m:
            return m.group(1).strip()
    except Exception:
        pass
    return "Wi-Fi"


def get_current_dns(interface_name: str | None = None) -> dict[str, Any]:
    """Read current IPv4 DNS servers and mode (DHCP vs Static) for the Wi-Fi adapter."""
    iface = interface_name or get_wifi_interface_name()
    mode = "unknown"
    servers: list[str] = []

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

    # Match against preset
    matched_preset = "custom"
    if mode == "dhcp":
        matched_preset = "dhcp"
    elif servers:
        p1 = servers[0]
        for preset in DNS_PRESETS:
            if preset["primary"] and preset["primary"] == p1:
                matched_preset = preset["id"]
                break

    return {
        "interface": iface,
        "mode": mode,
        "servers": servers,
        "preset_id": matched_preset,
        "is_admin": is_admin(),
        "presets": DNS_PRESETS,
    }


def _build_dns_query_packet(domain: str) -> bytes:
    tx_id = os.urandom(2)
    flags = b"\x01\x00"  # Standard query, recursion desired
    counts = struct.pack(">HHHH", 1, 0, 0, 0)
    qname = b"".join(bytes([len(p)]) + p.encode("ascii") for p in domain.split(".")) + b"\x00"
    qtype_qclass = struct.pack(">HH", 1, 1)  # A, IN
    return tx_id + flags + counts + qname + qtype_qclass


def measure_dns_latency(server_ip: str, domain: str = "cloudflare.com", timeout: float = 1.6) -> int | None:
    """Measure real UDP port 53 DNS query response time in milliseconds."""
    try:
        ipaddress.IPv4Address(server_ip)
    except ValueError:
        return None
    pkt = _build_dns_query_packet(domain)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(timeout)
    try:
        t0 = time.perf_counter()
        sock.sendto(pkt, (server_ip, 53))
        data, _ = sock.recvfrom(512)
        dt = int(round((time.perf_counter() - t0) * 1000))
        if len(data) >= 12 and data[:2] == pkt[:2]:
            return max(1, dt)
        return None
    except OSError:
        return None
    finally:
        sock.close()


def benchmark_dns_presets() -> dict[str, Any]:
    """Benchmark all preset DNS servers + check wifi.gsb.gov.tr resolution."""
    results: list[dict[str, Any]] = []
    for preset in DNS_PRESETS:
        ip = preset["primary"]
        if not ip:
            continue
        ms = measure_dns_latency(ip, domain="cloudflare.com", timeout=1.5)
        gsb_ms = measure_dns_latency(ip, domain="wifi.gsb.gov.tr", timeout=1.5)
        results.append({
            "id": preset["id"],
            "name": preset["name"],
            "primary": ip,
            "latency_ms": ms,
            "gsb_resolve_ms": gsb_ms,
            "reachable": ms is not None,
        })

    reachable = [r for r in results if r["reachable"]]
    reachable.sort(key=lambda r: r["latency_ms"])
    fastest = reachable[0] if reachable else None

    # Check system resolver for wifi.gsb.gov.tr
    sys_gsb_ip = ""
    try:
        sys_gsb_ip = socket.gethostbyname("wifi.gsb.gov.tr")
    except OSError:
        pass

    return {
        "results": results,
        "fastest": fastest,
        "system_gsb_ip": sys_gsb_ip,
    }


def flush_dns_cache() -> tuple[bool, str]:
    try:
        res = _run_hidden(["ipconfig", "/flushdns"], timeout=6)
        if res.returncode == 0:
            return True, "Windows DNS önbelleği temizlendi."
        return False, (res.stderr or res.stdout or "DNS temizlenemedi.").strip()
    except Exception as exc:
        return False, f"DNS temizleme hatası: {exc}"


def _validate_ipv4(addr: str) -> str | None:
    addr = (addr or "").strip()
    if not addr:
        return None
    try:
        return str(ipaddress.IPv4Address(addr))
    except ValueError:
        return None


def _run_elevated_netsh(commands: list[str]) -> tuple[bool, str]:
    """Run one or more netsh commands elevated (directly if admin, else single UAC prompt)."""
    if is_admin():
        for cmd in commands:
            res = _run_hidden(["cmd", "/c", cmd], timeout=8)
            if res.returncode != 0:
                return False, (res.stderr or res.stdout or "Komut başarısız oldu.").strip()
        return True, "DNS ayarları güncellendi."

    joined = " & ".join(commands) + " & ipconfig /flushdns"
    rc = ctypes.windll.shell32.ShellExecuteW(
        None,
        "runas",
        "cmd.exe",
        f'/c "{joined}"',
        None,
        0,  # SW_HIDE
    )
    if rc <= 32:
        return False, "Yönetici izni (UAC) onaylanmadığı için DNS değiştirilemedi."
    time.sleep(1.5)
    return True, "DNS değişikliği yönetici izniyle uygulandı."


def apply_dns(primary: str = "", secondary: str = "", dhcp: bool = False, interface_name: str | None = None) -> tuple[bool, str]:
    """Switch Wi-Fi DNS to DHCP or static primary/secondary IPv4 addresses."""
    iface = interface_name or get_wifi_interface_name()
    safe_iface = iface.replace('"', "")

    if dhcp:
        ok, msg = _run_elevated_netsh([f'netsh interface ip set dns name="{safe_iface}" source=dhcp'])
        if ok:
            flush_dns_cache()
            return True, f"'{safe_iface}' DNS ayarı Otomatik (DHCP) yapıldı."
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
        flush_dns_cache()
        label = f"{p1}" + (f", {p2}" if p2 else "")
        return True, f"'{safe_iface}' DNS sunucuları ayarlandı: {label}"
    return False, msg
