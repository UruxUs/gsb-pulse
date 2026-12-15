# GSB Pulse — Mobil (Android / iOS) Hazırlık Mimarisi

GSB Pulse, ileride Android (ve kısıtlı da olsa iOS) sürümüne kolayca taşınabilecek şekilde **çekirdek protokol katmanı** ile **işletim sistemi adaptörleri** ayrı tutularak kurgulandı.

## 1. Platformdan Bağımsız Çekirdek (`core/portal.py`)
`core/portal.py` hiçbir Windows API'si (`ctypes`, `winreg`, `netsh`, `pystray`) kullanmaz. Yalnızca standart HTTPS + HTML/PrimeFaces protokolüyle çalışır:
- `GSBPortalClient.fetch_status()` — Canlı oturum, Genel & Sosyal Medya kotası, kalan süre ve günlük bütçe
- `GSBPortalClient.login()` — Fail-fast giriş, CAPTCHA algılama, `maksimumCihazHakkiDolu` ayrıştırma (`ask` / `auto` / `never`)
- `GSBPortalClient.execute_kick()` & `complete_kick_and_login()` — Diğer cihazın oturumunu sonlandırma
- `GSBPortalClient.end_session()` — Güvenli PrimeFaces oturum kapatma

## 2. Platform Adaptör Sözleşmesi (`core/platform_base.py`)
Yeni bir platform eklerken yalnızca 3 küçük adaptör uygulanır:

| Adaptör | Windows (Mevcut) | Android (Planlanan) | iOS (Planlanan) |
|---|---|---|---|
| `SecretStoreAdapter` | Windows DPAPI (`crypt32.dll`) | Android Keystore / `EncryptedSharedPreferences` | iOS Keychain |
| `WifiAdapter` | `wlanapi.dll` + `netsh wlan` | `WifiManager` + `WifiNetworkSpecifier` (BSSID destekli!) | `NEHotspotConfigurationManager` |
| `NotifierAdapter` | `pystray` Sistem Tepsisi | Android Foreground Service + Bildirim Kanalı | Local Notifications |

## 3. Android Özel Notları (Mobil Veri & Captive Portal)
- Android'de GSB Wi-Fi ağına bağlıyken mobil veri açık olursa sistem istekleri hücresel ağdan yönlendirebilir.
- Mobil istemcide `ConnectivityManager.bindProcessToNetwork(wifiNetwork)` kullanılarak `wifi.gsb.gov.tr` isteklerinin **mobil veriyi kapatmadan** doğrudan GSB Wi-Fi arayüzüne bağlanması sağlanabilir.
- Mevcut `ui/` JSON durum şeması (`overall_status`, `portal`, `wifi`, `settings`, `accounts`, `pending_kick`) hem masaüstü WebView2 hem de Flutter / Capacitor / WebView mobil arayüzleriyle birebir uyumludur.
