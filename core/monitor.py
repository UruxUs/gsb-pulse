"""Background Auto-Pilot coordinator: live quota sync, keep-alive reconnect, bandwidth ticker, and kick prompt state."""

from __future__ import annotations

from collections import deque
import datetime
import threading
import time
from typing import Any, Callable

from core.autostart import is_autostart_enabled, set_autostart
from core.network import (
    BandwidthMeter,
    check_internet_connectivity,
    connect_to_wifi,
    get_wifi_info,
    scan_available_ssids,
)
from core.portal import GSBPortalClient, LoginResult, PendingKickContext, PortalStatus
from core.vault import Vault
from core.warp import connect_warp, disconnect_warp, get_warp_status


class PulseEngine:
    """Central state machine coordinating portal, network, WARP, accounts, and UI events."""

    def __init__(self, vault: Vault | None = None) -> None:
        self.vault = vault or Vault()
        self.bandwidth = BandwidthMeter()
        self._lock = threading.RLock()
        self._op_lock = threading.Lock()
        self._stop_event = threading.Event()
        self._listeners: list[Callable[[str, dict[str, Any]], None]] = []

        self._logs: deque[dict[str, str]] = deque(maxlen=250)
        self._busy = False
        self._busy_message = ""
        self._pending_kick: PendingKickContext | None = None
        self._pending_kick_info: dict[str, Any] | None = None

        self._wifi: dict[str, Any] = {}
        self._internet: dict[str, Any] = {"online": False, "captive_portal": False, "latency_ms": None}
        self._portal: PortalStatus = PortalStatus(reachable=False, authenticated=False)
        self._warp: dict[str, Any] = {"installed": False, "state": "unknown", "connected": False, "label": "—"}
        self._bw: dict[str, Any] = self.bandwidth.sample()
        self._last_quota_poll = 0.0
        self._last_auto_login_try = 0.0
        self._last_connectivity_check = 0.0
        self._cooldown_until = 0.0

        self.portal_client = GSBPortalClient(
            verify_ssl=self.vault.get_settings().get("verify_ssl", True),
            log_cb=self.add_log,
        )

        # Sync autostart flag with actual registry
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

    # ── Snapshot for UI & Tray ───────────────────────────────────────────────

    def get_snapshot(self) -> dict[str, Any]:
        with self._lock:
            settings = self.vault.get_settings()
            accounts = self.vault.list_accounts_safe()
            portal_dict = self._portal.to_dict()
            # Live-ticking session seconds based on time since portal fetch
            if self._portal.authenticated and self._portal.fetched_at:
                elapsed = max(0, int(time.time() - self._portal.fetched_at))
                portal_dict["live_session_seconds"] = self._portal.session_seconds + elapsed
            else:
                portal_dict["live_session_seconds"] = 0

            # Compute overall connection status badge
            if self._busy:
                overall = "connecting"
            elif self._portal.authenticated and self._internet.get("online"):
                overall = "connected"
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

            return {
                "overall_status": overall,
                "busy": self._busy,
                "busy_message": self._busy_message,
                "wifi": dict(self._wifi),
                "internet": dict(self._internet),
                "portal": portal_dict,
                "warp": dict(self._warp),
                "bandwidth": dict(self._bw),
                "settings": settings,
                "accounts": accounts,
                "active_account_id": self.vault.get_active_account_id(),
                "pending_kick": dict(self._pending_kick_info) if self._pending_kick_info else None,
                "quota_history": history,
                "legacy_configs": self.vault.discover_legacy_configs() if not accounts else [],
            }

    # ── Lifecycle ────────────────────────────────────────────────────────────

    def start(self) -> None:
        self._stop_event.clear()
        self.add_log("info", "GSB Pulse başlatıldı. Ağ ve portal durumu denetleniyor…")
        threading.Thread(target=self._initial_probe, daemon=True, name="pulse-init").start()
        threading.Thread(target=self._bandwidth_loop, daemon=True, name="pulse-bw").start()
        threading.Thread(target=self._autopilot_loop, daemon=True, name="pulse-autopilot").start()

    def stop(self) -> None:
        self._stop_event.set()

    def _initial_probe(self) -> None:
        self.refresh_all(force_portal=True)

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

            # Periodic connectivity & Wi-Fi check
            check_interval = max(10, int(settings.get("check_interval_sec", 20)))
            if now - self._last_connectivity_check >= check_interval:
                self._last_connectivity_check = now
                self._refresh_network_and_warp()

                # Periodic quota sync (every 5 min by default)
                quota_interval = max(60, int(settings.get("quota_poll_sec", 300)))
                should_poll_portal = (now - self._last_quota_poll >= quota_interval) or (
                    self._internet.get("captive_portal")
                )
                if should_poll_portal and not self._busy:
                    self._refresh_portal()

                # Auto-Pilot reconnect logic
                if (
                    settings.get("auto_pilot", True)
                    and not self._busy
                    and not self._pending_kick
                    and now >= self._cooldown_until
                ):
                    needs_auth = self._internet.get("captive_portal") or (
                        self._portal.reachable and not self._portal.authenticated
                    )
                    if needs_auth and self.vault.get_active_account_id():
                        if now - self._last_auto_login_try >= 25:
                            self._last_auto_login_try = now
                            self.add_log("info", "Auto-Pilot: Captive portal algılandı, otomatik giriş başlatılıyor…")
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
        with self._lock:
            self._wifi = wifi
            self._internet = inet
            self._warp = warp

    def _refresh_portal(self) -> PortalStatus:
        self.portal_client.verify_ssl = self.vault.get_settings().get("verify_ssl", True)
        status = self.portal_client.fetch_status(timeout=6.0)
        self._last_quota_poll = time.time()
        with self._lock:
            self._portal = status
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
        return status

    def refresh_all(self, force_portal: bool = True) -> dict[str, Any]:
        self._refresh_network_and_warp()
        if force_portal:
            self._refresh_portal()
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
        """One-click connect: optional Wi-Fi switch, smart WARP pause, fail-fast login, policy-based kick."""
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
                    "message": "Kayıtlı hesap bulunamadı. Lütfen Hesaplar sekmesinden bir GSB hesabı ekleyin.",
                }
            acc_id, tc, password = creds
            self.vault.set_active_account(acc_id)

            self._set_busy(True, "Ağ durumu kontrol ediliyor…")
            self._refresh_network_and_warp()

            # Optional Wi-Fi auto-switch only if user opted in and portal isn't already reachable
            if settings.get("auto_switch_wifi", False):
                target_ssid = settings.get("target_ssid", "GSBWIFI")
                cur_ssid = self._wifi.get("ssid", "")
                if cur_ssid.lower() != target_ssid.lower():
                    probe_portal = self.portal_client.fetch_status(timeout=2.5)
                    if not probe_portal.reachable:
                        self._set_busy(True, f"{target_ssid} ağına bağlanılıyor…")
                        ok_wifi, msg_wifi = connect_to_wifi(target_ssid)
                        self.add_log("info" if ok_wifi else "warn", msg_wifi)
                        if not ok_wifi:
                            return {"ok": False, "status": "wifi_failed", "message": msg_wifi}
                        time.sleep(1.2)

            # Smart WARP pause if WARP is active and blocking portal auth
            if settings.get("pause_warp_for_login", True) and self._warp.get("connected"):
                self._set_busy(True, "Portal girişi için WARP geçici duraklatılıyor…")
                disconnect_warp(wait_sec=3.0)
                warp_was_paused = True
                time.sleep(0.5)

            self.portal_client.verify_ssl = settings.get("verify_ssl", True)
            policy = settings.get("other_device_policy", "ask")
            retries = int(settings.get("aggressive_retries", 6))

            result: LoginResult = self.portal_client.login(
                tc=tc,
                password=password,
                other_device_policy=policy,
                max_retries=retries,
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
            else:
                self._refresh_portal()

            self.add_log("success", result.message)

            # Re-enable or auto-enable Cloudflare WARP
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

        if result.status == "invalid_credentials":
            self._cooldown_until = time.time() + 120
            self.add_log("error", result.message)
        elif result.status == "captcha_required":
            self._cooldown_until = time.time() + 180
            self.add_log("warn", result.message)
        elif result.status == "other_device_connected":
            self._cooldown_until = time.time() + 60
            self.add_log("warn", result.message)
        else:
            self.add_log("error", result.message)

        self._refresh_network_and_warp()
        return {"ok": False, "status": result.status, "message": result.message}

    def resolve_kick_prompt(self, confirm: bool, remember_auto: bool = False) -> dict[str, Any]:
        """Respond to the interactive 'another device connected' confirmation modal."""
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
        """Gracefully end GSB Wi-Fi session so user can switch devices cleanly."""
        if not self._op_lock.acquire(blocking=False):
            return {"ok": False, "message": "Başka bir işlem sürüyor."}
        try:
            self._set_busy(True, "GSB oturumu sonlandırılıyor…")
            if self._warp.get("connected"):
                disconnect_warp(wait_sec=3.0)
            ok, msg = self.portal_client.end_session()
            self._cooldown_until = time.time() + 60  # Don't let Auto-Pilot immediately re-login after manual logout!
            self.add_log("info" if ok else "error", msg)
            time.sleep(0.8)
            self._refresh_network_and_warp()
            self._refresh_portal()
            return {"ok": ok, "message": msg}
        finally:
            self._set_busy(False, "")
            self._op_lock.release()

    def switch_account_and_connect(self, account_id: str) -> dict[str, Any]:
        """Switch active account, gracefully ending any existing session first, then connect."""
        if not self.vault.set_active_account(account_id):
            return {"ok": False, "message": "Hesap bulunamadı."}
        if self._portal.authenticated:
            self.disconnect_session()
            time.sleep(1.2)
        self._cooldown_until = 0.0
        return self.connect(account_id=account_id, source="account_switch")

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
