# GSB Pulse

> **Not:** Bu proje baştan sona **vibecoding** ile geliştirilmiştir. Yurt internetiyle uğraşırken hayatı kolaylaştırmak için ortaya çıktı — umarım sizin de işinizi görür.

KYK / GSB yurt ağları (`GSBWIFI` / `wifi.gsb.gov.tr`) için **Windows**, **Android** ve **Linux** destekli açık kaynak bağlantı, canlı kota takip ve ağ yönetim aracı.

---

## Görseller

![Genel Bakış (Windows)](docs/screenshots/dashboard.png)

<details>
<summary>Diğer ekran görüntüleri (Modem & Radar, Sade Mod)</summary>

| Modem & Sinyal Radarı | Sade Mod |
|---|---|
| ![Modem & Radar](docs/screenshots/modem-radar.png) | ![Sade Mod](docs/screenshots/simple-mode.png) |

</details>

---

## Özellikler

### Windows & Android Ortak
- **Tek Tıkla Bağlan & Yoğun Saat Modu:** Akşam yoğunluğunda hızlı yeniden deneme, çift kapı yarışı ve ViewState yedeğiyle tarayıcı beklemeden giriş yapar.
- **Canlı Kota & Günlük Bütçe:** Genel ve Sosyal Medya kotanızı, kalan süreyi ve günlük harcama sınırınızı canlı gösterir.
- **Başka Cihaz Yönetimi & Paslaşma Koruması:** **Bana Sor**, **Otomatik At** veya **Dokunma** seçenekleriyle diğer cihazı yönetir. Hem PC hem telefonda kullananlar için arka plan Auto-Pilot hiçbir cihazlar arası iletişim olmadan paslaşmayı otomatik engeller.
- **Sade / Gelişmiş Mod & 4 Tema:** Günlük kullanım için tek ekranlı *Sade Mod*, detay sevenler için *Gelişmiş Mod* ve 4 düz tema (`Komuta`, `Kâğıt`, `Fosfor`, `Grafit`).
- **Kota Dostu Hız Testi & Otomatik Çıkış:** ~1.8 MB ile anlık indirme/yükleme/ping ölçer; uyurken oturumu kapatmak için zamanlayıcı kurabilirsiniz.

### Android Sürümü (`1.5 MB` Yerel Kotlin + Jetpack Compose)
- **Mobil Veriyi Kapatmadan Giriş:** Portal isteklerini doğrudan Android'in Wi-Fi arayüzüne bağlar; mobil veri açıkken bile `wifi.gsb.gov.tr` girişi ve kota takibi çalışır.
- **Bildirim Çubuğunda Canlı Kota & Auto-Pilot:** GSB Wi-Fi'ye bağlanınca arka planda oturum açar, kalan kotayı bildirim çubuğunda canlı tutar.
- **Özel DNS Algılama:** Telefonunuzdaki Özel DNS kotayı gizliyorsa sizi uyarır ve tek dokunuşla ilgili ayara götürür.
- **5 GHz / 2.4 GHz Modem Radarı:** Çevredeki GSB modemlerini skorlar *(Android'in Wi-Fi/sinyal kısıtları nedeniyle BSSID kilidi her cihazda aynı verimde çalışmayabilir)*.

### Windows Sürümü
- **Modem & Sinyal Radarı:** Çevredeki 2.4 GHz / 5 GHz erişim noktalarını bağlı cihaz sayısı ve kanal yoğunluğuna göre puanlar.
- **DNS Yönetimi & Cloudflare WARP:** Tek tıkla özel DNS aç/kapat, DNS hız ölçümü, önbellek temizleme ve WARP kontrolü.
- **Sistem Tepsisi & Eski Hesap Aktarımı:** Arka planda düşük kaynakla çalışır; eski `gsbwifi-bypass` `config.ini` dosyalarını tek tıkla şifreli kasaya aktarır.

### Linux Sürümü (Ubuntu / Debian / Mint / Pardus / Fedora / Arch)
- **Dağıtım Bağımsız Sıfır Çökme Arayüzü:** GTK/WebKit2GTK çakışmaları olmadan yalnızca `127.0.0.1` üzerinde oturum anahtarlı (CSRF korumalı) yerel arayüz sunar; Chromium/Chrome/Brave varsa çerçevesiz masaüstü uygulama penceresinde, yoksa varsayılan tarayıcıda açılır (`--no-browser` ile uçbirim/arka plan desteği).
- **NetworkManager (`nmcli`) Entegrasyonu:** Wi-Fi durumu, 5 GHz / 2.4 GHz modem radarı + doğrudan BSSID kilidi, DNS geçişi (`nmcli` + `resolvectl`), XDG otomatik başlatma ve `warp-cli` desteği.

---

## İndirme & Kurulum

[Releases](https://github.com/UruxUs/gsb-pulse/releases/latest) sayfasından cihazınıza uygun dosyayı indirin:

| Platform | Dosya | Açıklama |
|---|---|---|
| **Windows** | `GSB-Pulse-Setup.exe` | Klasik kurulum sihirbazı (Başlat Menüsü, Masaüstü kısayolu, kaldırma) |
| **Windows** | `GSB-Pulse-Portable.exe` | Kurulumsuz, tek dosya taşınabilir sürüm |
| **Android** | `GSB-Pulse-Android.apk` | Android 8.0+ (API 26+) yerel uygulama (`~1.5 MB`) |
| **Linux (Debian/Ubuntu/Pardus)** | `GSB-Pulse-Linux-amd64.deb` | `sudo dpkg -i GSB-Pulse-Linux-amd64.deb` ile menü kısayollu kurulum |
| **Linux (Tüm Dağıtımlar)** | `GSB-Pulse-Linux-x86_64` | `chmod +x GSB-Pulse-Linux-x86_64 && ./GSB-Pulse-Linux-x86_64` |

### Kaynak Koddan Çalıştırma (Windows)
```bash
git clone https://github.com/UruxUs/gsb-pulse.git
cd gsb-pulse
python -m venv .venv
.venv\Scripts\activate
pip install -r requirements.txt
python app.py
```

---

## Gizlilik & Güvenlik

- **Yerel Şifreleme:** T.C. Kimlik numaranız ve şifreniz Windows'ta **DPAPI**, Android'de **Android Keystore (AES-256-GCM)**, Linux'ta kullanıcıya özel `0600` anahtar + makine kimliğine bağlı doğrulamalı şifreleme (`~/.config/gsb-pulse/`) ile yalnızca kendi cihazınızda saklanır; log dosyalarına asla yazılmaz.
- **Sıkı SSL Sertifika Doğrulaması:** Kimlik bilgileri yalnızca `https://wifi.gsb.gov.tr` adresine ve geçerli sertifika doğrulamasıyla gönderilir. Sertifika doğrulanamazsa giriş durdurulur (Windows'ta yerel sertifika deposu `truststore` kullanılır; yalnızca sertifika hatası yaşanırsa Ayarlar'dan açık risk uyarısıyla yedek mod açılabilir).
- **Sıfır Arka Plan Telemetrisi:** Uygulama dış sunuculara hiçbir kişisel veri veya kullanım istatistiği göndermez. ~~Güncelleme kontrolü yalnızca siz Ayarlar'dan *"Kontrol Et"* düğmesine bastığınızda GitHub Releases API'sinden son sürüm numarasını salt-okunur biçimde okur ve dosya indirmez.~~ Güncelleme kontrolü, açılışta oturum başına en fazla bir kez yalnızca salt-okunur ve platforma özel `version.json` dosyasını okuyarak mevcut sürümünüzün güncel olup olmadığını denetler (dosya indirmez, veri göndermez; Ayarlar'dan *"Açılışta Güncelleme Kontrol Et"* seçeneğiyle istediğiniz zaman kapatılabilir).

---

## Teşekkürler

Bu projenin daha güvenli ve sorunsuz hale gelmesinde değerli katkıları bulunan:

- **[@salihogz](https://github.com/salihogz)** — Sıkı SSL sertifika doğrulaması, hata bildirimi ve güvenlik iyileştirmeleri ([#1](https://github.com/UruxUs/gsb-pulse/pull/1)) için,
- **[@ibrahim.ky02](https://instagram.com/ibrahim.ky02)** *(Instagram)* — Android sürümündeki sertifika ve kota sorunlarını farklı cihazlarda test edip yakalanmasına yardımcı olduğu için

özel teşekkürler!

---

Umarım işinizi görür! Öneri veya hata bildirimi için Issue / PR açabilirsiniz.
