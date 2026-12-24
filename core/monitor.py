"""Background Auto-Pilot coordinator: live quota sync, modem radar, DNS tools, subtle diagnostics, timers & events."""

from __future__ import annotations

from collections import deque
import datetime
import socket
import sys
import threading
import time
from typing import Any, Callable

import requests

APP_VERSION = "2.2.0-beta.1"
UPDATE_MANIFEST_URL = "https://uruxus.github.io/gsb-pulse/version.json"
GITHUB_RELEASES_API_URL = "https://api.github.com/repos/UruxUs/gsb-pulse/releases?per_page=10"
GITHUB_RELEASES_FALLBACK_URL = "https://github.com/UruxUs/gsb-pulse/releases"
SOCIAL_LOW_WARN_MB = 250.0
SOCIAL_EMPTY_WARN_MB = 1.0


def parse_version_tuple(v: str) -> tuple[tuple[int, ...], int, tuple[tuple[int, int | str], ...]]:
    """Parse SemVer strings (e.g. 'v2.2.0-beta.1', '2.2.0') so 2.1.4 < 2.2.0-beta.1 < 2.2.0."""
    clean = (v or "").strip().lstrip("vV")
    if "-" in clean:
        core_part, pre_part = clean.split("-", 1)
    else:
        core_part, pre_part = clean, ""
    core_nums: list[int] = []
    for p in core_part.split("."):
        try:
            core_nums.append(int(p))
        except ValueError:
            core_nums.append(0)
    while len(core_nums) < 3:
        core_nums.append(0)
    if not pre_part:
        return (tuple(core_nums), 1, ())
    pre_tokens: list[tuple[int, int | str]] = []
    for tok in pre_part.split("."):
        if tok.isdigit():
            pre_tokens.append((0, int(tok)))
        else:
            pre_tokens.append((1, tok.lower()))
    return (tuple(core_nums), 0, tuple(pre_tokens))


def is_newer_version(remote_ver: str, local_ver: str) -> bool:
    return parse_version_tuple(remote_ver) > parse_version_tuple(local_ver)


def _safe_release_url(url: str) -> str:
    candidate = str(url or "").strip()
    if candidate.startswith("https://github.com/UruxUs/gsb-pulse/releases"):
        return candidate
    return GITHUB_RELEASES_FALLBACK_URL


def select_platform_release_from_manifest(manifest: dict[str, Any], platform_key: str) -> tuple[str, str] | None:
    if not isinstance(manifest, dict):
        return None
    platforms = manifest.get("platforms")
    entry = platforms.get(platform_key) if isinstance(platforms, dict) else manifest.get(platform_key)
    if isinstance(entry, str):
        ver = entry.strip()
        return (ver, GITHUB_RELEASES_FALLBACK_URL) if ver else None
    if isinstance(entry, dict):
        ver = str(entry.get("version") or entry.get("tag") or "").strip()
        if not ver:
            return None
        url = _safe_release_url(str(entry.get("url") or entry.get("release_url") or ""))
        return ver, url
    return None


def select_platform_release_from_github_list(releases: list[dict[str, Any]], platform_key: str) -> tuple[str, str] | None:
    if not isinstance(releases, list):
        return None
    for rel in releases:
        if not isinstance(rel, dict) or rel.get("draft") or rel.get("prerelease"):
            continue
        tag = str(rel.get("tag_name") or "").strip()
        if not tag:
            continue
        assets = rel.get("assets") or []
        matched = False
        for asset in assets:
            if not isinstance(asset, dict):
                continue
            name = str(asset.get("name") or "").lower()
            if platform_key == "windows" and name.endswith(".exe"):
                matched = True
                break
            if platform_key == "linux" and (".deb" in name or "linux" in name):
                matched = True
                break
        if matched:
            return tag, _safe_release_url(str(rel.get("html_url") or ""))
    return None


def autopilot_needs_auth(internet: dict[str, Any], portal: PortalStatus) -> bool:
    """Only attempt background login on captive portal or when offline with reachable unauthenticated portal."""
    if internet.get("captive_portal"):
        return True
    if internet.get("online"):
        return False
    return bool(portal.reachable and not portal.authenticated)

from core.autostart import is_autostart_enabled, set_autostart
from core.dns_manager import (
    DNS_PRESETS,
    apply_dns,
    benchmark_dns_presets,
    flush_dns_cache,
    get_current_dns,
    relaunch_as_admin,
    resolve_system_gsb_ip,
)
from core.network import (
    BandwidthMeter,
    check_internet_connectivity,
    connect_to_wifi,
    get_wifi_info,
    run_speed_test,
    scan_available_ssids,
)
from core.portal import GSBPortalClient, LoginResult, PendingKickContext, PortalStatus
from core.vault import Vault
from core.warp import connect_warp, disconnect_warp, get_warp_status
from core.wifi_bssid import connect_to_bssid, scan_access_points


class PulseEngine:
    """Central state machine coordinating portal, network, BSSID radar, DNS, WARP, accounts, and UI events."""

    def __init__(self, vault: Vault | None = None) -> None:
        self.vault = vault or Vault()
        self.bandwidth = BandwidthMeter()
        self._lock = threading.RLock()
        self._op_lock = threading.Lock()
        self._stop_event = threading.Event()
        self._listeners: list[Callable[[str, dict[str, Any]], None]] = []

        self._logs: deque[dict[str, str]] = deque(maxlen=300)
        self._busy = False
        self._busy_message = ""
        self._pending_kick: PendingKickContext | None = None
        self._pending_kick_info: dict[str, Any] | None = None

        self._wifi: dict[str, Any] = {}
        self._internet: dict[str, Any] = {"online": False, "captive_portal": False, "latency_ms": None}
        self._portal: PortalStatus = PortalStatus(reachable=False, authenticated=False)
        self._warp: dict[str, Any] = {"installed": False, "state": "unknown", "connected": False, "label": "—"}
        self._dns: dict[str, Any] = {"interface": "Wi-Fi", "mode": "unknown", "servers": [], "preset_id": "dhcp", "presets": DNS_PRESETS}
        self._bw: dict[str, Any] = self.bandwidth.sample()
        self._last_quota_poll = 0.0
        self._last_auto_login_try = 0.0
        self._last_connectivity_check = 0.0
        self._cooldown_until = 0.0
        self._auto_logout_at: float | None = None
        self._quota_notified_keys: set[str] = set()
        self._update_info: dict[str, Any] | None = None
        self._startup_update_checked = False
        self._survey_required = False
        self._yielded_to_other_device = False
        self._yield_message = ""
        self._last_connected_at = 0.0
        self._was_wifi_connected = False

        self.portal_client = GSBPortalClient(
            verify_ssl=self.vault.get_settings().get("verify_ssl", True),
            log_cb=self.add_log,
        )

        # Normalize legacy theme values gracefully
        cur_theme = self.vault.get_settings().get("theme", "komuta")
        if cur_theme in ("dark", "system"):
            self.vault.update_settings({"theme": "komuta"})
        elif cur_theme == "light":
            self.vault.update_settings({"theme": "kagit"})

        actual_auto = is_autostart_enabled()
        if self.vault.get_settings().get("start_with_windows") != actual_auto:
            self.vault.update_settings({"start_with_windows": actual_auto})

    # ── Event Bus & Logging ──────────────────────────────────────────────────

    def subscribe(self, cb: Callable[[str, dict[str, Any]], None]) -> None:
        with self._lock:
            self._listeners.append(cb)

    def _emit(self, event_type: str, payload: dict[str, Any]) -> None:
        with self._lock:
            listeners = list(self._listeners)
        for cb in listeners:
            try:
                cb(event_type, payload)
            except Exception:
                pass

    def add_log(self, level: str, message: str) -> None:
        entry = {
            "ts": datetime.datetime.now().strftime("%H:%M:%S"),
            "level": level,
            "message": message,
        }
        with self._lock:
            self._logs.append(entry)
        self._emit("log", entry)

    def get_logs(self) -> list[dict[str, str]]:
        with self._lock:
            return list(self._logs)

    def clear_logs(self) -> None:
        with self._lock:
            self._logs.clear()

    # ── Context-Aware Subtle Diagnostics & Quota Insights ────────────────────

    def _build_portal_hints(self, overall: str) -> tuple[list[str], bool]:
        """Return polite, context-aware possible causes and whether static custom DNS is hiding quota."""
        if overall == "connected":
            return [], False

        hints: list[str] = []
        wifi = self._wifi or {}
        ssid = wifi.get("ssid", "")
        warp_on = bool((self._warp or {}).get("connected"))
        dns_mode = (self._dns or {}).get("mode", "")
        dns_servers = (self._dns or {}).get("servers") or []
        custom_dns_on = bool((self._dns or {}).get("custom_dns_on"))
        gsb_ip = (self._dns or {}).get("system_gsb_ip", "")

        # Only show "Disable Custom DNS" callout when a static/custom DNS is actually active!
        dns_blocks_quota = (not self._portal.reachable) and custom_dns_on

        if not wifi.get("connected") and not self._internet.get("online"):
            hints.append("Bilgisayar şu an bir Wi-Fi ağına bağlı görünmüyor. Modemler sekmesinden yakındaki GSB erişim noktasını seçebilirsiniz.")
        elif ssid and not any(k in ssid.lower() for k in ("gsb", "kyk")) and not self._portal.reachable:
            hints.append(f"Şu an '{ssid}' ağına bağlısınız. Bu ağ yurt GSB bağlantısı üzerinden çıkmıyorsa wifi.gsb.gov.tr portalına erişilemez.")

        if custom_dns_on and not self._portal.reachable:
            hints.append(
                f"Özel/statik DNS ({', '.join(dns_servers[:2]) or dns_mode}) wifi.gsb.gov.tr adresini çözümleyemediği için kota ve portal görünmüyor olabilir. Özel DNS'i kapatarak yurt DNS'ine geçebilirsiniz."
            )
        elif wifi.get("connected") and not gsb_ip and not self._portal.reachable:
            hints.append(
                f"Ağınız şu an Otomatik (DHCP) üzerinden {', '.join(dns_servers[:2]) or 'yurt DNS'} kullanıyor ve oturum açıkken wifi.gsb.gov.tr adresi çözümlenemiyor. Kotanız son başarılı eşitlemeden önbellekte tutulur."
            )

        if warp_on and not self._portal.reachable:
            hints.append("Cloudflare WARP şu an açık; GSB portalına yerel erişimi engelleyebilir.")

        if overall == "authenticated_limited":
            hints.append("GSB oturumu aktif görünüyor ancak internet yanıtı gecikiyor. DNS önbelleğini temizlemek veya daha az yoğun bir modeme geçmek yardımcı olabilir.")

        if overall == "portal_login_needed":
            hints.append("GSB ağına bağlısınız ancak oturum henüz doğrulanmamış. 'Tek Tıkla Bağlan' ile giriş yapabilirsiniz.")

        return hints[:4], dns_blocks_quota

    def _compute_quota_insights(self, history: list[dict[str, Any]], settings: dict[str, Any]) -> dict[str, Any]:
        primary = self._portal.primary_package()
        social = self._portal.social_package()
        low_thresh_gb = float(settings.get("low_quota_warn_gb", 2.0) or 2.0)
        low_warning = False
        today_used_mb: float | None = None

        if primary:
            rem_gb = primary.remaining_mb / 1024.0
            low_warning = rem_gb <= low_thresh_gb

        social_state = "none"
        social_rem_mb: float | None = None
        if social and social.total_mb > 0:
            social_rem_mb = round(social.remaining_mb, 1)
            if social.remaining_mb <= SOCIAL_EMPTY_WARN_MB:
                social_state = "empty"
            elif social.remaining_mb <= SOCIAL_LOW_WARN_MB:
                social_state = "low"
            else:
                social_state = "ok"

        if history:
            today_start = datetime.datetime.now().replace(hour=0, minute=0, second=0, microsecond=0).timestamp()
            today_pts = [h for h in history if h.get("ts", 0) >= today_start]
            if len(today_pts) >= 2:
                delta = today_pts[0]["remaining_mb"] - today_pts[-1]["remaining_mb"]
                if delta >= 0:
                    today_used_mb = round(delta, 1)

        return {
            "low_warning": low_warning,
            "low_threshold_gb": low_thresh_gb,
            "today_used_mb": today_used_mb,
            "social_state": social_state,
            "social_remaining_mb": social_rem_mb,
            "social_has_general_left": bool(primary and primary.remaining_mb > 50.0),
        }

    # ── Snapshot for UI & Tray ───────────────────────────────────────────────

    def get_snapshot(self) -> dict[str, Any]:
        with self._lock:
            settings = self.vault.get_settings()
            accounts = self.vault.list_accounts_safe()
            portal_dict = self._portal.to_dict()
            if self._portal.authenticated and self._portal.fetched_at:
                elapsed = max(0, int(time.time() - self._portal.fetched_at))
                portal_dict["live_session_seconds"] = self._portal.session_seconds + elapsed
            else:
                portal_dict["live_session_seconds"] = 0

            is_gsb_ssid = any(k in (self._wifi.get("ssid") or "").lower() for k in ("gsb", "kyk"))

            if self._busy:
                overall = "connecting"
            elif self._portal.authenticated and self._internet.get("online"):
                overall = "connected"
            elif is_gsb_ssid and self._internet.get("online") and not self._internet.get("captive_portal"):
                overall = "connected_no_portal"
            elif self._portal.authenticated:
                overall = "authenticated_limited"
            elif self._internet.get("captive_portal") or (self._portal.reachable and not self._portal.authenticated):
                overall = "portal_login_needed"
            elif self._internet.get("online"):
                overall = "online_non_gsb"
            else:
                overall = "offline"

            owner_key = self._portal.owner_name or (self.vault.get_active_account_id() or "default")
            history = self.vault.get_quota_history(owner_key=owner_key, limit=30)
            insights = self._compute_quota_insights(history, settings)
            hints, dns_blocks_quota = self._build_portal_hints(overall)

            return {
                "contract_version": "2.0",
                "overall_status": overall,
                "busy": self._busy,
                "busy_message": self._busy_message,
                "wifi": dict(self._wifi),
                "internet": dict(self._internet),
                "portal": portal_dict,
                "portal_hints": hints,
                "dns_blocks_quota": dns_blocks_quota,
                "survey_required": self._survey_required,
                "quota_insights": insights,
                "warp": dict(self._warp),
                "dns": dict(self._dns),
                "bandwidth": dict(self._bw),
                "settings": settings,
                "accounts": accounts,
                "active_account_id": self.vault.get_active_account_id(),
                "pending_kick": dict(self._pending_kick_info) if self._pending_kick_info else None,
                "yielded_to_other_device": self._yielded_to_other_device,
                "yield_message": self._yield_message,
                "app_version": APP_VERSION,
                "update_info": dict(self._update_info) if self._update_info else None,
                "quota_history": history,
                "legacy_configs": self.vault.discover_legacy_configs() if not accounts else [],
                "auto_logout_at": self._auto_logout_at,
            }

    # ── Lifecycle ────────────────────────────────────────────────────────────

    def start(self) -> None:
        self._stop_event.clear()
        self.add_log("info", "GSB Pulse başlatıldı. Ağ, DNS ve portal durumu denetleniyor…")
        threading.Thread(target=self._initial_probe, daemon=True, name="pulse-init").start()
        threading.Thread(target=self._bandwidth_loop, daemon=True, name="pulse-bw").start()
        threading.Thread(target=self._autopilot_loop, daemon=True, name="pulse-autopilot").start()

    def stop(self) -> None:
        self._stop_event.set()

    def _initial_probe(self) -> None:
        self.refresh_all(force_portal=True)
        self._maybe_check_startup_update()

    def _maybe_check_startup_update(self) -> None:
        with self._lock:
            if self._startup_update_checked:
                return
            if not self.vault.get_settings().get("auto_check_updates", True):
                return
            if not self._internet.get("online"):
                return
            self._startup_update_checked = True
        threading.Thread(
            target=self.check_for_updates,
            kwargs={"manual": False},
            daemon=True,
            name="pulse-update-check",
        ).start()

    def _bandwidth_loop(self) -> None:
        while not self._stop_event.wait(1.0):
            sample = self.bandwidth.sample()
            with self._lock:
                self._bw = sample
            self._emit("bandwidth", sample)

    def _autopilot_loop(self) -> None:
        while not self._stop_event.wait(3.0):
            settings = self.vault.get_settings()
            now = time.time()

            # Check scheduled Auto-Logout timer
            if self._auto_logout_at and now >= self._auto_logout_at:
                with self._lock:
                    self._auto_logout_at = None
                self.add_log("info", "Zamanlanmış otomatik çıkış süresi doldu, oturum kapatılıyor…")
                threading.Thread(target=self.disconnect_session, daemon=True).start()

            check_interval = max(10, int(settings.get("check_interval_sec", 20)))
            if now - self._last_connectivity_check >= check_interval:
                self._last_connectivity_check = now
                self._refresh_network_and_warp()
                self._maybe_check_startup_update()

                quota_interval = max(60, int(settings.get("quota_poll_sec", 300)))
                should_poll_portal = (now - self._last_quota_poll >= quota_interval) or (
                    self._internet.get("captive_portal")
                )
                if should_poll_portal and not self._busy:
                    self._refresh_portal(quiet=True)

                if (
                    settings.get("auto_pilot", True)
                    and not self._busy
                    and not self._pending_kick
                    and not self._yielded_to_other_device
                    and now >= self._cooldown_until
                ):
                    needs_auth = autopilot_needs_auth(self._internet, self._portal)
                    if needs_auth and self.vault.get_active_account_id():
                        if now - self._last_auto_login_try >= 25:
                            self._last_auto_login_try = now
                            self.add_log("info", "Auto-Pilot: Captive portal algılandı, başka cihazı atmadan giriş kontrol ediliyor…")
                            threading.Thread(
                                target=self.connect,
                                kwargs={"source": "autopilot"},
                                daemon=True,
                            ).start()

                self._emit("state", self.get_snapshot())

    # ── Refresh Helpers ──────────────────────────────────────────────────────

    def _refresh_network_and_warp(self) -> None:
        wifi = get_wifi_info()
        inet = check_internet_connectivity(timeout=2.5)
        warp = get_warp_status()
        dns = get_current_dns()
        dns["system_gsb_ip"] = resolve_system_gsb_ip()
        with self._lock:
            wifi_now = bool(wifi.get("connected"))
            if wifi_now and not self._was_wifi_connected:
                self._yielded_to_other_device = False
                self._yield_message = ""
            self._was_wifi_connected = wifi_now
            self._wifi = wifi
            self._internet = inet
            self._warp = warp
            self._dns = dns

    def _check_quota_notifications(self, status: PortalStatus) -> None:
        if not status.authenticated:
            return
        owner_key = status.owner_name or (self.vault.get_active_account_id() or "default")
        primary = status.primary_package()
        social = status.social_package()

        with self._lock:
            if primary:
                thresh_gb = float(self.vault.get_settings().get("low_quota_warn_gb", 2.0) or 2.0)
                pkey = f"{owner_key}:primary_low"
                rem_gb = primary.remaining_mb / 1024.0
                if rem_gb <= thresh_gb:
                    if pkey not in self._quota_notified_keys:
                        self._quota_notified_keys.add(pkey)
                        emit_primary = True
                    else:
                        emit_primary = False
                else:
                    emit_primary = False
                    if rem_gb > thresh_gb + 0.25:
                        self._quota_notified_keys.discard(pkey)
            else:
                emit_primary = False

            emit_social: tuple[str, str] | None = None
            if social and social.total_mb > 0:
                empty_key = f"{owner_key}:social_empty"
                low_key = f"{owner_key}:social_low"
                if social.remaining_mb <= SOCIAL_EMPTY_WARN_MB:
                    if empty_key not in self._quota_notified_keys:
                        self._quota_notified_keys.add(empty_key)
                        self._quota_notified_keys.add(low_key)
                        emit_social = (
                            "Sosyal Medya Kotası Bitti",
                            "Sosyal medya kotanız tükendi. Genel kotanız dursa bile sosyal medya uygulamalarında kesinti yaşanabilir.",
                        )
                elif social.remaining_mb <= SOCIAL_LOW_WARN_MB:
                    if low_key not in self._quota_notified_keys:
                        self._quota_notified_keys.add(low_key)
                        emit_social = (
                            "Sosyal Medya Kotası Azaldı",
                            f"Kalan sosyal medya kotanız {social.remaining_mb:.0f} MB seviyesine düştü.",
                        )
                elif social.remaining_mb > SOCIAL_LOW_WARN_MB + 50.0:
                    self._quota_notified_keys.discard(empty_key)
                    self._quota_notified_keys.discard(low_key)

        if emit_primary and primary:
            self._emit(
                "notify",
                {
                    "level": "warn",
                    "title": "Düşük Kota Uyarısı",
                    "message": f"Kalan genel kotanız {primary.remaining_mb / 1024.0:.2f} GB seviyesine düştü.",
                },
            )
        if emit_social:
            self._emit(
                "notify",
                {
                    "level": "warn",
                    "title": emit_social[0],
                    "message": emit_social[1],
                },
            )

    def _refresh_portal(self, quiet: bool = False) -> PortalStatus:
        self.portal_client.verify_ssl = self.vault.get_settings().get("verify_ssl", True)
        status = self.portal_client.fetch_status(timeout=6.0)
        self._last_quota_poll = time.time()

        is_survey = status.error.startswith("SURVEY_REQUIRED:")
        if is_survey:
            status.error = status.error.split(":", 1)[1].strip()
            with self._lock:
                self._survey_required = True
                self._portal = status
            return status

        # Transient timeout preservation: keep last live quota during quiet polls while still online
        if (
            quiet
            and not status.reachable
            and self._portal.authenticated
            and self._internet.get("online")
            and not self._internet.get("captive_portal")
        ):
            return self._portal

        with self._lock:
            self._portal = status
            if status.authenticated:
                self._survey_required = False
        if status.authenticated:
            primary = status.primary_package()
            social = status.social_package()
            if primary:
                self.vault.update_account_quota_cache(
                    account_id=self.vault.get_active_account_id(),
                    owner_name=status.owner_name,
                    remaining_mb=primary.remaining_mb,
                    total_mb=primary.total_mb,
                )
                self.vault.record_quota_snapshot(
                    owner_key=status.owner_name or (self.vault.get_active_account_id() or "default"),
                    total_mb=primary.total_mb,
                    remaining_mb=primary.remaining_mb,
                    social_remaining_mb=social.remaining_mb if social else None,
                )
            self._check_quota_notifications(status)
        return status

    def refresh_if_stale(self, max_age_sec: float = 45.0) -> None:
        if self._busy or (time.time() - self._last_quota_poll) < max_age_sec:
            return
        threading.Thread(
            target=self.refresh_all,
            kwargs={"force_portal": True, "quiet": True},
            daemon=True,
            name="pulse-stale-refresh",
        ).start()

    def refresh_all(self, force_portal: bool = True, quiet: bool = False) -> dict[str, Any]:
        self._refresh_network_and_warp()
        if force_portal:
            self._refresh_portal(quiet=quiet)
        snap = self.get_snapshot()
        self._emit("state", snap)
        return snap

    # ── Primary Actions ──────────────────────────────────────────────────────

    def _set_busy(self, busy: bool, msg: str = "") -> None:
        with self._lock:
            self._busy = busy
            self._busy_message = msg
        self._emit("state", self.get_snapshot())

    def connect(self, account_id: str | None = None, source: str = "user") -> dict[str, Any]:
        if not self._op_lock.acquire(blocking=False):
            return {"ok": False, "status": "busy", "message": "Başka bir bağlantı işlemi zaten sürüyor."}

        warp_was_paused = False
        try:
            settings = self.vault.get_settings()
            creds = self.vault.get_account_credentials(account_id)
            if not creds:
                return {
                    "ok": False,
                    "status": "no_account",
                    "message": "Kayıtlı hesap bulunamadı. Lütfen Hesaplar kısmından bir GSB hesabı ekleyin.",
                }
            acc_id, tc, password = creds
            self.vault.set_active_account(acc_id)

            self._set_busy(True, "Ağ durumu kontrol ediliyor…")
            self._refresh_network_and_warp()

            if settings.get("auto_switch_wifi", False):
                target_ssid = settings.get("target_ssid", "GSBWIFI")
                cur_ssid = self._wifi.get("ssid", "")
                if cur_ssid.lower() != target_ssid.lower():
                    probe_portal = self.portal_client.fetch_status(timeout=2.5)
                    if not probe_portal.reachable:
                        pref_bssid = (settings.get("preferred_bssid") or "").strip()
                        self._set_busy(True, f"{target_ssid} ağına bağlanılıyor…")
                        if pref_bssid:
                            ok_wifi, msg_wifi, _ = connect_to_bssid(target_ssid, pref_bssid)
                        else:
                            ok_wifi, msg_wifi = connect_to_wifi(target_ssid)
                        self.add_log("info" if ok_wifi else "warn", msg_wifi)
                        if not ok_wifi:
                            return {"ok": False, "status": "wifi_failed", "message": msg_wifi}
                        time.sleep(1.2)

            if settings.get("pause_warp_for_login", True) and self._warp.get("connected"):
                self._set_busy(True, "Portal girişi için WARP geçici duraklatılıyor…")
                disconnect_warp(wait_sec=3.0)
                warp_was_paused = True
                time.sleep(0.5)

            self.portal_client.verify_ssl = settings.get("verify_ssl", True)
            is_autopilot = source == "autopilot"
            if not is_autopilot:
                with self._lock:
                    self._yielded_to_other_device = False
                    self._yield_message = ""
            policy = "never" if is_autopilot else settings.get("other_device_policy", "ask")
            retries = int(settings.get("aggressive_retries", 6))

            result: LoginResult = self.portal_client.login(
                tc=tc,
                password=password,
                other_device_policy=policy,
                max_retries=retries,
                peak_hour_mode=bool(settings.get("peak_hour_mode", True)),
                progress_cb=lambda m: self._set_busy(True, m),
            )

            return self._handle_login_result(result, settings, warp_was_paused, source)
        finally:
            self._set_busy(False, "")
            self._op_lock.release()

    def _handle_login_result(
        self,
        result: LoginResult,
        settings: dict[str, Any],
        warp_was_paused: bool,
        source: str,
    ) -> dict[str, Any]:
        if result.status in ("connected", "already_connected"):
            self.bandwidth.reset_session()
            with self._lock:
                self._last_connected_at = time.time()
                self._yielded_to_other_device = False
                self._yield_message = ""
                self._survey_required = False
            if result.portal_status:
                with self._lock:
                    self._portal = result.portal_status
                    self._last_quota_poll = time.time()
                primary = result.portal_status.primary_package()
                social = result.portal_status.social_package()
                if primary:
                    self.vault.update_account_quota_cache(
                        account_id=self.vault.get_active_account_id(),
                        owner_name=result.portal_status.owner_name,
                        remaining_mb=primary.remaining_mb,
                        total_mb=primary.total_mb,
                    )
                    self.vault.record_quota_snapshot(
                        owner_key=result.portal_status.owner_name or (self.vault.get_active_account_id() or "default"),
                        total_mb=primary.total_mb,
                        remaining_mb=primary.remaining_mb,
                        social_remaining_mb=social.remaining_mb if social else None,
                    )
                self._check_quota_notifications(result.portal_status)
            else:
                self._refresh_portal()

            self.add_log("success", result.message)

            if settings.get("auto_warp", False) or warp_was_paused:
                self._set_busy(True, "Cloudflare WARP etkinleştiriliyor…")
                ok_w, msg_w = connect_warp(wait_sec=5.0)
                self.add_log("info" if ok_w else "warn", msg_w)

            self._refresh_network_and_warp()
            self._emit("notify", {"level": "success", "title": "GSB Pulse", "message": result.message})
            return {"ok": True, "status": result.status, "message": result.message, "kicked": result.kicked_other_device}

        if result.status == "needs_kick_confirmation" and result.pending_kick is not None:
            with self._lock:
                self._pending_kick = result.pending_kick
                self._pending_kick_info = {
                    "device_summary": result.device_summary,
                    "source": source,
                    "created_at": result.pending_kick.created_at,
                }
            self.add_log("warn", "Başka bir cihazda aktif oturum bulundu. Kullanıcı onayı bekleniyor.")
            self._emit("kick_prompt", dict(self._pending_kick_info))
            return {
                "ok": False,
                "status": "needs_kick_confirmation",
                "message": result.message,
                "device_summary": result.device_summary,
            }

        if result.status == "ssl_error":
            self._cooldown_until = time.time() + 300
            self.add_log("error", result.message)
        elif result.status == "invalid_credentials":
            self._cooldown_until = time.time() + 120
            self.add_log("error", result.message)
        elif result.status == "captcha_required":
            self._cooldown_until = time.time() + 180
            self.add_log("warn", result.message)
        elif result.status == "survey_required":
            with self._lock:
                first_notice = not self._survey_required
                self._survey_required = True
            self._cooldown_until = time.time() + 300
            self.add_log("warn", result.message)
            if first_notice:
                self._emit("notify", {"level": "warn", "title": "Zorunlu GSB Anketi", "message": result.message})
        elif result.status == "other_device_connected":
            if source == "autopilot":
                rapid_kick = self._last_connected_at > 0 and (time.time() - self._last_connected_at) < 120
                msg = (
                    "Bağlandıktan kısa süre sonra başka bir cihaz oturumu devraldı (eski bir GSB Pulse sürümü 'Otomatik At' ile çalışıyor olabilir). Paslaşmayı önlemek için Auto-Pilot beklemeye alındı."
                    if rapid_kick
                    else "Oturum başka bir cihazınızda aktif görünüyor. Paslaşmayı önlemek için Auto-Pilot beklemeye alındı — bu bilgisayara geçmek için 'Bağlan'a tıklayın."
                )
                with self._lock:
                    self._yielded_to_other_device = True
                    self._yield_message = msg
                self._cooldown_until = time.time() + 120
                self.add_log("warn", msg)
            else:
                self._cooldown_until = time.time() + 60
                self.add_log("warn", result.message)
        else:
            self._cooldown_until = time.time() + 30
            self.add_log("error", result.message)

        self._refresh_network_and_warp()
        self._emit("state", self.get_snapshot())
        return {"ok": False, "status": result.status, "message": result.message}

    def resolve_kick_prompt(self, confirm: bool, remember_auto: bool = False) -> dict[str, Any]:
        with self._lock:
            pending = self._pending_kick
            self._pending_kick = None
            self._pending_kick_info = None

        if remember_auto and confirm:
            self.vault.update_settings({"other_device_policy": "auto"})
            self.add_log("info", "Tercih güncellendi: Başka cihaz bağlıysa artık otomatik sonlandırılacak.")

        if not confirm:
            self._cooldown_until = time.time() + 45
            self.add_log("info", "Diğer cihazın oturumunu sonlandırma iptal edildi.")
            self._emit("state", self.get_snapshot())
            return {"ok": False, "status": "cancelled", "message": "İşlem iptal edildi, diğer cihaz bağlı kaldı."}

        if pending is None:
            return self.connect(source="kick_confirm")

        if not self._op_lock.acquire(blocking=False):
            return {"ok": False, "status": "busy", "message": "Başka bir işlem sürüyor."}

        try:
            settings = self.vault.get_settings()
            self._set_busy(True, "Diğer cihazın oturumu sonlandırılıyor…")
            result = self.portal_client.complete_kick_and_login(
                pending=pending,
                max_retries=int(settings.get("aggressive_retries", 6)),
                progress_cb=lambda m: self._set_busy(True, m),
            )
            return self._handle_login_result(result, settings, warp_was_paused=False, source="kick_confirm")
        finally:
            self._set_busy(False, "")
            self._op_lock.release()

    def disconnect_session(self) -> dict[str, Any]:
        if not self._op_lock.acquire(blocking=False):
            return {"ok": False, "message": "Başka bir işlem sürüyor."}
        try:
            self._set_busy(True, "GSB oturumu sonlandırılıyor…")
            if self._warp.get("connected"):
                disconnect_warp(wait_sec=3.0)
            ok, msg = self.portal_client.end_session()
            self._cooldown_until = time.time() + 60
            self.add_log("info" if ok else "error", msg)
            time.sleep(0.8)
            self._refresh_network_and_warp()
            self._refresh_portal()
            return {"ok": ok, "message": msg}
        finally:
            self._set_busy(False, "")
            self._op_lock.release()

    def switch_account_and_connect(self, account_id: str) -> dict[str, Any]:
        if not self.vault.set_active_account(account_id):
            return {"ok": False, "message": "Hesap bulunamadı."}
        if self._portal.authenticated:
            self.disconnect_session()
            time.sleep(1.2)
        self._cooldown_until = 0.0
        return self.connect(account_id=account_id, source="account_switch")

    # ── Modem / BSSID Radar Actions ──────────────────────────────────────────

    def scan_modems(self, active_scan: bool = True) -> dict[str, Any]:
        self.add_log("info", "Etraftaki Wi-Fi erişim noktaları (BSSID) taranıyor…")
        res = scan_access_points(active_scan=active_scan)
        if res.get("ok"):
            self.add_log("info", f"Tarama tamamlandı: {res['gsb_count']} GSB modemi / toplam {res['total_count']} erişim noktası.")
        return res

    def connect_modem(self, ssid: str, bssid: str, save_preferred: bool = False) -> dict[str, Any]:
        if not self._op_lock.acquire(blocking=False):
            return {"ok": False, "message": "Başka bir ağ işlemi sürüyor."}
        try:
            self._set_busy(True, f"Modeme bağlanılıyor ({bssid})…")
            ok, msg, exact = connect_to_bssid(ssid=ssid, bssid=bssid)
            is_gsb_target = any(k in (ssid or "").lower() for k in ("gsb", "kyk"))
            if ok and not is_gsb_target:
                self._cooldown_until = time.time() + 300
            if ok and save_preferred and is_gsb_target:
                self.vault.update_settings({"preferred_bssid": bssid})
            self.add_log("success" if ok else "warn", msg)
            time.sleep(1.0)
            self._refresh_network_and_warp()
            if is_gsb_target:
                self._refresh_portal(quiet=True)
            return {"ok": ok, "message": msg, "exact_bssid": exact}
        finally:
            self._set_busy(False, "")
            self._op_lock.release()

    # ── DNS & Diagnostics Actions ────────────────────────────────────────────

    def get_dns_status(self) -> dict[str, Any]:
        dns = get_current_dns()
        with self._lock:
            self._dns = dns
        return dns

    def benchmark_dns(self) -> dict[str, Any]:
        self.add_log("info", "DNS gecikme testi başlatıldı…")
        res = benchmark_dns_presets()
        fastest = res.get("fastest")
        if fastest:
            self.add_log("info", f"En hızlı DNS: {fastest['name']} ({fastest['latency_ms']} ms)")
        return res

    def apply_dns_preset(self, preset_id: str) -> dict[str, Any]:
        preset = next((p for p in DNS_PRESETS if p["id"] == preset_id), None)
        if not preset:
            return {"ok": False, "message": "Geçersiz DNS profili."}
        if preset_id != "dhcp":
            self.vault.update_settings({"last_custom_dns_preset": preset_id})
        ok, msg = apply_dns(
            primary=preset["primary"],
            secondary=preset["secondary"],
            dhcp=(preset_id == "dhcp"),
        )
        self.add_log("success" if ok else "warn", msg)
        self._refresh_network_and_warp()
        self._refresh_portal()
        self._emit("state", self.get_snapshot())
        return {"ok": ok, "message": msg, "dns": self._dns}

    def toggle_custom_dns(self, enable: bool) -> dict[str, Any]:
        """Turn custom DNS OFF (DHCP / raw network DNS so GSB quota works) or back ON."""
        if not enable:
            return self.apply_dns_preset("dhcp")
        last_id = self.vault.get_settings().get("last_custom_dns_preset", "cloudflare")
        if last_id == "dhcp":
            last_id = "cloudflare"
        return self.apply_dns_preset(last_id)

    def see_quota_disable_dns(self) -> dict[str, Any]:
        """One-click recovery: disable static DNS (single UAC if needed) and refresh portal quota."""
        cur_dns = get_current_dns()
        if cur_dns.get("custom_dns_on"):
            self.add_log("info", "Kotayı görmek için özel DNS kapatılıyor (tek yönetici izniyle)…")
            ok, msg = apply_dns(dhcp=True)
            if not ok:
                self.add_log("warn", msg)
                return {"ok": False, "message": msg}
            time.sleep(0.7)
        else:
            self.add_log("info", "Özel DNS zaten kapalı; DNS önbelleği temizlenip portal yenileniyor…")
            flush_dns_cache()

        self._refresh_network_and_warp()
        portal = self._refresh_portal()
        self._emit("state", self.get_snapshot())
        if portal.authenticated:
            return {"ok": True, "message": "Özel DNS kapatıldı ve canlı kotanız yüklendi!"}
        if portal.reachable:
            return {"ok": True, "message": "Özel DNS kapatıldı, GSB portalı artık erişilebilir."}
        return {
            "ok": False,
            "message": "Özel DNS kapatıldı ancak ağın kendi DHCP sunucusu (ör. 1.1.1.1) hâlâ wifi.gsb.gov.tr adresini çözemiyor.",
        }

    def request_admin_relaunch(self) -> dict[str, Any]:
        ok, msg = relaunch_as_admin()
        return {"ok": ok, "message": msg}

    def apply_custom_dns(self, primary: str, secondary: str = "") -> dict[str, Any]:
        ok, msg = apply_dns(primary=primary, secondary=secondary, dhcp=False)
        self.add_log("success" if ok else "warn", msg)
        self._refresh_network_and_warp()
        self._emit("state", self.get_snapshot())
        return {"ok": ok, "message": msg, "dns": self._dns}

    def flush_dns(self) -> dict[str, Any]:
        ok, msg = flush_dns_cache()
        self.add_log("info" if ok else "error", msg)
        return {"ok": ok, "message": msg}

    def run_ping_suite(self) -> dict[str, Any]:
        """Measure TCP connect latency to key targets (GSB Portal, Cloudflare, Google, Steam)."""
        targets = [
            ("GSB Portal", "wifi.gsb.gov.tr", 443),
            ("Cloudflare", "1.1.1.1", 443),
            ("Google DNS", "8.8.8.8", 443),
            ("Steam CDN", "store.steampowered.com", 443),
        ]
        results = []
        for name, host, port in targets:
            t0 = time.perf_counter()
            ms = None
            ok = False
            try:
                with socket.create_connection((host, port), timeout=2.2):
                    ms = max(1, int(round((time.perf_counter() - t0) * 1000)))
                    ok = True
            except OSError:
                pass
            results.append({"name": name, "host": host, "ok": ok, "ms": ms})
        return {"results": results, "ts": int(time.time())}

    def run_speed_test(self) -> dict[str, Any]:
        self.add_log("info", "İnternet hız testi (Download / Upload / Ping) başlatıldı…")
        res = run_speed_test()
        self.add_log("success" if res.get("ok") else "warn", res.get("message", ""))
        return res

    # ── Auto-Logout Timer ────────────────────────────────────────────────────

    def set_auto_logout(self, minutes: int) -> dict[str, Any]:
        mins = max(1, min(720, int(minutes)))
        with self._lock:
            self._auto_logout_at = time.time() + mins * 60
        self.add_log("info", f"Otomatik oturum kapatma zamanlayıcısı ayarlandı: {mins} dakika.")
        self._emit("state", self.get_snapshot())
        return {"ok": True, "auto_logout_at": self._auto_logout_at, "message": f"{mins} dakika sonra oturum otomatik kapatılacak."}

    def cancel_auto_logout(self) -> dict[str, Any]:
        with self._lock:
            self._auto_logout_at = None
        self.add_log("info", "Otomatik çıkış zamanlayıcısı iptal edildi.")
        self._emit("state", self.get_snapshot())
        return {"ok": True, "message": "Zamanlayıcı iptal edildi."}

    # ── WARP / Wi-Fi / Settings ──────────────────────────────────────────────

    def toggle_warp(self) -> dict[str, Any]:
        st = get_warp_status()
        if not st["installed"]:
            return {"ok": False, "message": "Cloudflare WARP bu bilgisayarda kurulu değil."}
        if st["connected"]:
            ok, msg = disconnect_warp()
        else:
            ok, msg = connect_warp()
        self.add_log("info" if ok else "error", msg)
        self._refresh_network_and_warp()
        self._emit("state", self.get_snapshot())
        return {"ok": ok, "message": msg, "warp": self._warp}

    def connect_wifi_now(self, ssid: str | None = None) -> dict[str, Any]:
        target = ssid or self.vault.get_settings().get("target_ssid", "GSBWIFI")
        self._set_busy(True, f"{target} Wi-Fi ağına bağlanılıyor…")
        try:
            ok, msg = connect_to_wifi(target)
            self.add_log("info" if ok else "warn", msg)
            self._refresh_network_and_warp()
            self._refresh_portal()
            return {"ok": ok, "message": msg}
        finally:
            self._set_busy(False, "")

    def scan_wifi(self) -> list[str]:
        return scan_available_ssids()

    def update_settings(self, patch: dict[str, Any]) -> dict[str, Any]:
        if "start_with_windows" in patch:
            minimized = bool(patch.get("start_minimized", self.vault.get_settings().get("start_minimized", False)))
            set_autostart(bool(patch["start_with_windows"]), minimized=minimized)
        elif "start_minimized" in patch and self.vault.get_settings().get("start_with_windows", False):
            set_autostart(True, minimized=bool(patch["start_minimized"]))

        updated = self.vault.update_settings(patch)
        self.portal_client.verify_ssl = updated.get("verify_ssl", True)
        self._emit("state", self.get_snapshot())
        return updated

    def check_for_updates(self, manual: bool = True) -> dict[str, Any]:
        """Platform-aware, read-only update check.

        Startup checks (manual=False) ONLY fetch the static rate-limit-free version.json
        manifest and fail silently if unavailable. Manual checks fall back to scanning
        GitHub Releases assets for the current platform so Android-only tags never
        trigger false update prompts on Windows or Linux.
        """
        platform_key = "windows" if sys.platform == "win32" else "linux"
        platform_label = "Windows" if platform_key == "windows" else "Linux"

        selected: tuple[str, str] | None = None
        last_error_msg = ""

        # Tier 1: static public manifest on GitHub Pages (zero NAT rate limit)
        try:
            resp = requests.get(
                UPDATE_MANIFEST_URL,
                headers={"Accept": "application/json", "User-Agent": "GSBPulse"},
                timeout=5.0 if manual else 4.0,
            )
            if resp.status_code == 200:
                selected = select_platform_release_from_manifest(resp.json(), platform_key)
        except Exception as exc:
            last_error_msg = f"Sürüm dosyasına ulaşılamadı ({exc.__class__.__name__})."

        # Tier 2: manual fallback only — scan releases by platform asset
        if selected is None:
            if not manual:
                return {"ok": False, "silent": True}
            try:
                resp = requests.get(
                    GITHUB_RELEASES_API_URL,
                    headers={"Accept": "application/vnd.github+json", "User-Agent": f"GSBPulse/{APP_VERSION}"},
                    timeout=6.0,
                )
                if resp.status_code == 403:
                    return {"ok": False, "message": "GitHub istek limiti dolu, biraz sonra tekrar deneyin."}
                if resp.status_code != 200:
                    return {"ok": False, "message": f"GitHub sürüm bilgisi alınamadı (HTTP {resp.status_code})."}
                selected = select_platform_release_from_github_list(resp.json(), platform_key)
                if selected is None:
                    return {"ok": False, "message": f"{platform_label} için yayınlanmış sürüm bulunamadı."}
            except Exception as exc:
                return {"ok": False, "message": last_error_msg or f"GitHub'a ulaşılamadı ({exc.__class__.__name__})."}

        tag, url = selected
        tag_display = tag if tag.lower().startswith("v") else f"v{tag}"
        has_new = is_newer_version(tag, APP_VERSION)
        msg = (
            f"Yeni {platform_label} sürümü yayınlandı: {tag_display} (Mevcut: v{APP_VERSION})"
            if has_new
            else f"Güncelsiniz (v{APP_VERSION} • {platform_label} son sürüm: {tag_display})"
        )
        result = {
            "ok": True,
            "has_update": has_new,
            "latest_version": tag_display,
            "current_version": f"v{APP_VERSION}",
            "platform": platform_label,
            "release_url": url,
            "message": msg,
        }
        with self._lock:
            self._update_info = dict(result)
        if manual or has_new:
            self.add_log("info", f"Güncelleme kontrolü: {msg}")
        if not manual and has_new:
            self._emit("state", self.get_snapshot())
        return result
