"""Comprehensive unit tests for GSB Pulse portal parser, max-device kick flow, and DPAPI vault."""

from __future__ import annotations

from pathlib import Path
import tempfile
import unittest
from unittest.mock import MagicMock

import requests

from core.portal import (
    GSBPortalClient,
    find_end_session_params,
    looks_like_max_device,
    page_has_captcha,
    parse_duration_seconds,
    parse_index_page,
    parse_max_device_form,
)
from core.vault import Vault, dpapi_decrypt, dpapi_encrypt, mask_tc


SAMPLE_EN_INDEX = """<?xml version='1.0' encoding='UTF-8' ?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml"><body>
<span class="myinfo">TEST KULLANICI</span>
<form id="mainPanel:kota" method="post" action="/index.html">
<table>
  <tr><td>Session Time:</td><td>0 Day 1 h 12 m 5 s</td></tr>
  <tr><td>Login Time:</td><td>16/12/2026 00:23:35</td></tr>
</table>
<table>
  <tr><td>Package Type:</td><td>Social Media</td></tr>
  <tr><td>Total Quota (MB):</td><td>5120.0</td></tr>
  <tr><td>Total Remaining Quota (MB):</td><td>4556.14</td></tr>
  <tr><td>Start Date:</td><td>01.12.2026</td></tr>
  <tr><td>Expiration Date:</td><td>31.12.2026</td></tr>
  <tr><td>Remaining Quota Time:</td><td>15 Day 23 h 36 m 24 s</td></tr>
</table>
<table>
  <tr><td>Package Type:</td><td>Total</td></tr>
  <tr><td>Total Quota (MB):</td><td>32768.0</td></tr>
  <tr><td>Total Remaining Quota (MB):</td><td>20581.72</td></tr>
  <tr><td>Start Date:</td><td>01.12.2026</td></tr>
  <tr><td>Expiration Date:</td><td>31.12.2026</td></tr>
  <tr><td>Remaining Quota Time:</td><td>15 Day 23 h 36 m 24 s</td></tr>
</table>
<input type="hidden" name="javax.faces.ViewState" value="12345:67890" />
</form>
<form id="servisUpdateForm" name="servisUpdateForm" method="post" action="/index.html">
  <button id="servisUpdateForm:j_idt127" name="servisUpdateForm:j_idt127" type="submit"><span>End Session</span></button>
  <input type="hidden" name="javax.faces.ViewState" value="12345:67890" />
</form>
<span class="myinfosmall">4.0.5 - 2026-12-11T17:37:10Z</span>
</body></html>
"""

SAMPLE_TR_INDEX = """
<html><body>
<span class="myinfo">AYSE YILMAZ</span>
<form id="mainPanel:kota" method="post" action="/index.html">
<table>
  <tr><td>Oturum Süresi:</td><td>0 Gün 0 s 45 dk 10 sn</td></tr>
  <tr><td>Giriş Zamanı:</td><td>16/12/2026 01:00:00</td></tr>
</table>
<table>
  <tr><td>Paket Tipi:</td><td>Toplam</td></tr>
  <tr><td>Toplam Kota (MB):</td><td>32.768,00</td></tr>
  <tr><td>Toplam Kalan Kota (MB):</td><td>16.384,50</td></tr>
  <tr><td>Başlangıç Tarihi:</td><td>01.12.2026</td></tr>
  <tr><td>Sona Erme Tarihi:</td><td>31.12.2026</td></tr>
  <tr><td>Kalan Kota Zamanı:</td><td>10 Gün 12 s 0 dk 0 sn</td></tr>
</table>
</form>
<form id="servisUpdateForm" name="servisUpdateForm" method="post" action="/index.html">
  <button id="servisUpdateForm:j_idt127" name="servisUpdateForm:j_idt127" type="submit"><span>Oturumu Sonlandır</span></button>
  <input type="hidden" name="javax.faces.ViewState" value="TRSTATE:99" />
</form>
</body></html>
"""

SAMPLE_MAX_DEVICE = """
<html><head><title>Maksimum Cihaz Hakkı Dolu</title></head>
<body>
<p>Maksimum giriş sayısına ulaştınız. Devam etmek için diğer oturumu sonlandırın.</p>
<table><tr><td>Aktif Oturum IP: 10.22.4.18</td><td>Giriş: 16/12/2026 00:01</td></tr></table>
<form id="maxForm" name="maxForm" method="post" action="/maksimumCihazHakkiDolu.html">
  <input type="hidden" name="maxForm" value="maxForm" />
  <input type="hidden" name="javax.faces.ViewState" value="KICK_VS_999" />
  <button id="maxForm:j_idt45" name="maxForm:j_idt45" onclick="PrimeFaces.ab({s:'maxForm:j_idt45'});return false;">
    <span>Sonlandır</span>
  </button>
</form>
</body></html>
"""

SAMPLE_LOGIN_WITH_UNUSED_CAPTCHA_SCRIPT = """
<html><head>
<script src="/javax.faces.resource/captcha/captcha.js.html?ln=primefaces"></script>
</head><body>
<form name="f" action="/j_spring_security_check" method="POST">
  <input type="text" name="j_username" />
  <input type="password" name="j_password" />
</form>
</body></html>
"""


class TestGSBPulse(unittest.TestCase):
    def test_parse_en_index(self) -> None:
        st = parse_index_page(SAMPLE_EN_INDEX)
        self.assertTrue(st.authenticated)
        self.assertEqual(st.owner_name, "TEST KULLANICI")
        self.assertEqual(st.session_seconds, 3600 + 12 * 60 + 5)
        self.assertEqual(len(st.packages), 2)
        primary = st.primary_package()
        social = st.social_package()
        self.assertIsNotNone(primary)
        self.assertIsNotNone(social)
        self.assertAlmostEqual(primary.total_mb, 32768.0)
        self.assertAlmostEqual(primary.remaining_mb, 20581.72)
        self.assertAlmostEqual(social.remaining_mb, 4556.14)
        self.assertGreater(primary.daily_budget_mb, 1000.0)

    def test_parse_tr_index(self) -> None:
        st = parse_index_page(SAMPLE_TR_INDEX)
        self.assertTrue(st.authenticated)
        self.assertEqual(st.owner_name, "AYSE YILMAZ")
        primary = st.primary_package()
        self.assertAlmostEqual(primary.total_mb, 32768.0)
        self.assertAlmostEqual(primary.remaining_mb, 16384.50)
        self.assertAlmostEqual(primary.percent_remaining, 50.0, places=1)
        params = find_end_session_params(SAMPLE_TR_INDEX)
        self.assertIsNotNone(params)
        self.assertEqual(params[2], "servisUpdateForm:j_idt127")
        self.assertEqual(params[3], "TRSTATE:99")

    def test_max_device_detection_and_form_parse(self) -> None:
        self.assertTrue(looks_like_max_device(SAMPLE_MAX_DEVICE, "/maksimumCihazHakkiDolu.html"))
        sess = requests.Session()
        ctx = parse_max_device_form(sess, SAMPLE_MAX_DEVICE, "https://wifi.gsb.gov.tr/maksimumCihazHakkiDolu.html")
        self.assertIsNotNone(ctx)
        self.assertEqual(ctx.source_id, "maxForm:j_idt45")
        self.assertEqual(ctx.view_state, "KICK_VS_999")
        self.assertIn("10.22.4.18", ctx.device_summary)

    def test_captcha_script_not_false_positive(self) -> None:
        self.assertFalse(page_has_captcha(SAMPLE_LOGIN_WITH_UNUSED_CAPTCHA_SCRIPT))
        self.assertTrue(page_has_captcha("<html><body><div>Lütfen güvenlik kodu girin</div></body></html>"))

    def test_duration_parser(self) -> None:
        self.assertEqual(parse_duration_seconds("15 Day 23 h 36 m 24 s"), 15 * 86400 + 23 * 3600 + 36 * 60 + 24)
        self.assertEqual(parse_duration_seconds("2 Gün 1 s 5 dk 10 sn"), 2 * 86400 + 3600 + 300 + 10)
        self.assertEqual(parse_duration_seconds("15 gn 23 sa 23 dk 52 sn"), 15 * 86400 + 23 * 3600 + 23 * 60 + 52)

    def test_dpapi_vault_roundtrip(self) -> None:
        secret = "GizliSifre!2026"
        enc = dpapi_encrypt(secret)
        self.assertNotEqual(enc, secret)
        self.assertEqual(dpapi_decrypt(enc), secret)
        self.assertEqual(mask_tc("12345678901"), "123******01")

        with tempfile.TemporaryDirectory() as td:
            v = Vault(Path(td) / "cfg.json", Path(td) / "hist.json")
            acc = v.add_account("Test Hesap", "12345678901", "Pass1234")
            self.assertEqual(acc["tc_masked"], "123******01")
            raw_json = (Path(td) / "cfg.json").read_text(encoding="utf-8")
            self.assertNotIn("12345678901", raw_json)
            self.assertNotIn("Pass1234", raw_json)
            creds = v.get_account_credentials()
            self.assertEqual(creds[1], "12345678901")
            self.assertEqual(creds[2], "Pass1234")

    def test_kick_policy_modes(self) -> None:
        client = GSBPortalClient()
        # Mock HTTP responses to verify ask / never / auto behavior cleanly
        resp_login_get = MagicMock(status_code=200, url="https://wifi.gsb.gov.tr/login.html", text=SAMPLE_LOGIN_WITH_UNUSED_CAPTCHA_SCRIPT, headers={})
        resp_post_max = MagicMock(status_code=302, url="https://wifi.gsb.gov.tr/j_spring_security_check", text="", headers={"Location": "/maksimumCihazHakkiDolu.html"})
        resp_get_max = MagicMock(status_code=200, url="https://wifi.gsb.gov.tr/maksimumCihazHakkiDolu.html", text=SAMPLE_MAX_DEVICE, headers={})

        # 1) Policy = "ask" -> pauses with PendingKickContext
        client._request = MagicMock(side_effect=[resp_login_get, resp_post_max, resp_get_max])
        res_ask = client.login("11111111111", "pass", other_device_policy="ask", max_retries=1)
        self.assertEqual(res_ask.status, "needs_kick_confirmation")
        self.assertIsNotNone(res_ask.pending_kick)

        # 2) Policy = "never" -> refuses without kicking
        client._request = MagicMock(side_effect=[resp_login_get, resp_post_max, resp_get_max])
        res_never = client.login("11111111111", "pass", other_device_policy="never", max_retries=1)
        self.assertEqual(res_never.status, "other_device_connected")
        self.assertIsNone(res_never.pending_kick)

    def test_bssid_parser_and_scoring(self) -> None:
        from core.wifi_bssid import parse_netsh_bssid_output

        sample = """
SSID 1 : GSBWIFI
    Authentication : Open
    BSSID 1 : 70:70:8b:57:a8:80
         Signal : 70%
         Radio type : 802.11g
         Band : 2.4 GHz
         Channel : 1
         Bss Load:
             Connected Stations: 18
             Channel Utilization: 140 (55 %)
    BSSID 2 : 70:70:8b:68:0f:41
         Signal : 68%
         Radio type : 802.11ac
         Band : 5 GHz
         Channel : 44
         Bss Load:
             Connected Stations: 2
             Channel Utilization: 10 (4 %)
"""
        aps = parse_netsh_bssid_output(sample, current_bssid="70:70:8b:57:a8:80")
        self.assertEqual(len(aps), 2)
        # 5 GHz + lightly loaded AP must beat congested 2.4 GHz AP!
        self.assertEqual(aps[0]["bssid"], "70:70:8b:68:0f:41")
        self.assertTrue(aps[0]["recommended"])
        self.assertTrue(aps[0]["is_5ghz"])
        self.assertEqual(aps[0]["connected_stations"], 2)
        self.assertEqual(aps[0]["channel_util_pct"], 4)
        self.assertTrue(aps[1]["is_current"])

        # Regression test (Windows-only): ctypes.pointer(DOT11_BSSID_LIST) assigns cleanly
        import sys
        if sys.platform == "win32":
            import ctypes
            from core.wifi_bssid import (
                DOT11_BSSID_LIST,
                DOT11_BSSID_LIST_REVISION_1,
                NDIS_OBJECT_TYPE_DEFAULT,
                WLAN_CONNECTION_PARAMETERS,
                _parse_mac_bytes,
            )
            bl = DOT11_BSSID_LIST()
            bl.Header.Type = NDIS_OBJECT_TYPE_DEFAULT
            bl.Header.Revision = DOT11_BSSID_LIST_REVISION_1
            bl.Header.Size = ctypes.sizeof(DOT11_BSSID_LIST)
            bl.uNumOfEntries = 1
            bl.uTotalNumOfEntries = 1
            for i, b in enumerate(_parse_mac_bytes("70:70:8b:68:0f:41")):
                bl.BSSIDs[0][i] = b
            p = WLAN_CONNECTION_PARAMETERS()
            p.pDesiredBssidList = ctypes.pointer(bl)
            self.assertEqual(list(p.pDesiredBssidList.contents.BSSIDs[0]), [0x70, 0x70, 0x8B, 0x68, 0x0F, 0x41])

    def test_linux_nmcli_parser_and_vault_crypto(self) -> None:
        from core.vault import _linux_decrypt, _linux_encrypt
        from core.wifi_bssid import parse_nmcli_bssid_output

        raw_nmcli = (
            "*:GSBWIFI:70\\:70\\:8b\\:57\\:a8\\:80:1:2412 MHz:72:130 Mbit/s:--\n"
            " :GSBWIFI:70\\:70\\:8b\\:68\\:0f\\:41:44:5220 MHz:70:433 Mbit/s:--\n"
        )
        aps = parse_nmcli_bssid_output(raw_nmcli, current_bssid="70:70:8b:57:a8:80")
        self.assertEqual(len(aps), 2)
        self.assertEqual(aps[0]["bssid"], "70:70:8b:68:0f:41")
        self.assertTrue(aps[0]["is_5ghz"])
        self.assertTrue(aps[0]["recommended"])
        self.assertTrue(aps[1]["is_current"])

        ct = _linux_encrypt("TestSifre!2026")
        self.assertTrue(ct.startswith("lx1:"))
        self.assertNotIn("TestSifre", ct)
        self.assertEqual(_linux_decrypt(ct), "TestSifre!2026")
        # Tamper detection must fail closed
        tampered = ct[:-2] + ("AA" if not ct.endswith("AA") else "BB")
        with self.assertRaises(ValueError):
            _linux_decrypt(tampered)

    def test_dns_validation_and_packet(self) -> None:
        from core.dns_manager import _build_dns_query_packet, _validate_ipv4
        from core.network import decode_win_bytes, humanize_win_error

        self.assertEqual(_validate_ipv4("1.1.1.1"), "1.1.1.1")
        self.assertIsNone(_validate_ipv4("999.1.1.1"))
        pkt = _build_dns_query_packet("wifi.gsb.gov.tr")
        self.assertGreater(len(pkt), 20)
        self.assertIn(b"gsb", pkt)

        tr_msg = "Bu işlem için yükseltme gerekiyor."
        self.assertEqual(decode_win_bytes(tr_msg.encode("cp1254")), tr_msg)
        self.assertEqual(decode_win_bytes(tr_msg.encode("cp857")), tr_msg)
        self.assertIn("Yönetici İzni (UAC)", humanize_win_error(tr_msg))
        self.assertIn("Yönetici İzni (UAC)", humanize_win_error("The requested operation requires elevation."))

        # Single UAC guarantee (Windows only)
        import sys
        if sys.platform == "win32":
            from unittest.mock import patch
            import core.dns_manager as dm
            with patch.object(dm, "_run_elevated_netsh", return_value=(True, "ok")) as m_netsh, \
                 patch.object(dm, "flush_dns_cache") as m_flush:
                ok, _ = dm.apply_dns(dhcp=True, interface_name="Wi-Fi")
                self.assertTrue(ok)
                self.assertEqual(m_netsh.call_count, 1)
                self.assertEqual(m_flush.call_count, 0)

    def test_no_edevlet_in_ui(self) -> None:
        ui_dir = Path(__file__).resolve().parent.parent / "ui"
        for f in ui_dir.glob("*"):
            if f.is_file():
                txt = f.read_text(encoding="utf-8").lower()
                self.assertNotIn("e-devlet", txt, f"Found e-devlet in {f.name}")
                self.assertNotIn("edevlet", txt, f"Found edevlet in {f.name}")

    def test_strict_ssl_never_falls_back_or_posts_credentials(self) -> None:
        import requests
        client = GSBPortalClient(verify_ssl=True)
        fake_session = MagicMock()
        fake_session.request.side_effect = requests.exceptions.SSLError("fake rogue AP cert")
        client._new_session = MagicMock(return_value=fake_session)

        res = client.login("11111111111", "GizliPass", max_retries=3, peak_hour_mode=True)
        self.assertEqual(res.status, "ssl_error")
        # Must abort immediately on the very first GET — NEVER retry, NEVER send POST with credentials!
        self.assertEqual(fake_session.request.call_count, 1)
        self.assertEqual(fake_session.request.call_args[0][0], "GET")

    def test_dns_rejects_unsafe_interface_name(self) -> None:
        import core.dns_manager as dm
        ok, msg = dm.apply_dns(dhcp=True, interface_name='Wi-Fi & calc.exe')
        self.assertFalse(ok)
        self.assertIn("güvenli olmayan", msg.lower())

    def test_autopilot_yields_and_never_kicks_other_device(self) -> None:
        from unittest.mock import patch
        from core.monitor import PulseEngine
        from core.portal import LoginResult

        with tempfile.TemporaryDirectory() as td:
            v = Vault(Path(td) / "cfg.json", Path(td) / "hist.json")
            v.add_account("Ana", "12345678901", "Pass1234", make_active=True)
            v.update_settings({"other_device_policy": "auto", "auto_pilot": True})
            eng = PulseEngine(vault=v)

            seen_policies: list[str] = []

            def fake_login(*args, **kwargs):
                seen_policies.append(kwargs.get("other_device_policy", ""))
                return LoginResult(status="other_device_connected", message="Başka cihaz bağlı.")

            eng.portal_client.login = fake_login  # type: ignore[method-assign]
            with patch.object(eng, "_refresh_network_and_warp"):
                out = eng.connect(source="autopilot")
            self.assertEqual(seen_policies, ["never"])
            self.assertEqual(out["status"], "other_device_connected")
            snap = eng.get_snapshot()
            self.assertTrue(snap["yielded_to_other_device"])

    def test_parser_resilience_turkish_i_gb_and_hms(self) -> None:
        html = """
        <html><body>
          <div id="mainPanel:kota">
            <table>
              <tr><td>OTURUM SÜRESİ:</td><td>00:15:30</td></tr>
              <tr><td>Toplam Kota (GB)</td><td>32 GB</td></tr>
              <tr><td>Kalan Kota (MB)</td><td>12 288 MB</td></tr>
            </table>
          </div>
        </body></html>
        """
        st = parse_index_page(html)
        self.assertTrue(st.authenticated)
        self.assertEqual(st.session_seconds, 930)
        self.assertEqual(len(st.packages), 1)
        self.assertAlmostEqual(st.packages[0].total_mb, 32768.0, places=1)
        self.assertAlmostEqual(st.packages[0].remaining_mb, 12288.0, places=1)


if __name__ == "__main__":
    unittest.main()
