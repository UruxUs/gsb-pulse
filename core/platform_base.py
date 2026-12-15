"""Platform-agnostic adapter contracts preparing GSB Pulse core for future mobile (Android/iOS) ports.

`core/portal.py` has ZERO Windows-specific imports and can be reused directly (e.g. via Chaquopy /
Kivy / BeeWare) or ported 1:1 to Dart/Flutter using the exact state contract defined here.
"""

from __future__ import annotations

from abc import ABC, abstractmethod
from typing import Any

PROTOCOL_CONTRACT_VERSION = "2.0"


class SecretStoreAdapter(ABC):
    """OS-backed credential encryption (Windows: DPAPI, Android: Keystore/EncryptedSharedPrefs, iOS: Keychain)."""

    @abstractmethod
    def encrypt(self, plaintext: str) -> str: ...

    @abstractmethod
    def decrypt(self, ciphertext: str) -> str: ...


class WifiAdapter(ABC):
    """OS Wi-Fi inspection & AP switching (Windows: netsh/wlanapi, Android: WifiManager/NetworkSpecifier)."""

    @abstractmethod
    def get_wifi_info(self) -> dict[str, Any]: ...

    @abstractmethod
    def scan_access_points(self, active_scan: bool = True) -> dict[str, Any]: ...

    @abstractmethod
    def connect_ssid(self, ssid: str, timeout_sec: int = 18) -> tuple[bool, str]: ...

    @abstractmethod
    def connect_bssid(self, ssid: str, bssid: str, timeout_sec: int = 14) -> tuple[bool, str, bool]: ...


class NotifierAdapter(ABC):
    """OS notifications & foreground status indicator (Windows: System Tray, Android: Foreground Notification)."""

    @abstractmethod
    def notify(self, title: str, message: str) -> None: ...

    @abstractmethod
    def update_status(self, snapshot: dict[str, Any]) -> None: ...
