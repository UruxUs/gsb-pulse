# GSB Pulse

> **Not:** Bu proje baştan sona **vibecoding** ile geliştirilmiştir. Yurt internetiyle uğraşırken hayatı kolaylaştırmak için ortaya çıktı — umarım sizin de işinizi görür.

KYK / GSB yurt ağları (`GSBWIFI` / `wifi.gsb.gov.tr`) için modern masaüstü bağlantı, canlı kota takip ve ağ yönetim aracı.

---

## Görseller

![Genel Bakış](docs/screenshots/dashboard.png)

<details>
<summary>Diğer ekran görüntüleri (Modem & Radar, Sade Mod)</summary>

| Modem & Sinyal Radarı | Sade Mod |
|---|---|
| ![Modem & Radar](docs/screenshots/modem-radar.png) | ![Sade Mod](docs/screenshots/simple-mode.png) |

</details>

---

## Ne İşe Yarar?

- **Tek Tıkla Bağlan & Yoğun Saat Modu:** Akşam yoğunluğunda hızlı yeniden deneme, çift kapı yarışı ve ViewState yedeğiyle tarayıcı beklemeden giriş yapar.
- **Canlı Kota & Günlük Bütçe:** Genel ve Sosyal Medya kotanızı, kalan süreyi ve günlük güvenli harcama sınırını gösterir.
- **Başka Cihaz Bağlıysa Seçenek:** Telefonunuz veya başka bir cihaz açıksa tercihlerinize göre **Bana Sor**, **Otomatik At** ya da **Sadece Bildir** modlarıyla yönetir.
- **Modem & Sinyal Radarı:** Çevredeki 2.4 GHz / 5 GHz GSB erişim noktalarını sinyal, bağlı kişi sayısı ve kanal yoğunluğuna göre puanlar; en iyisini önerir ve seçmenizi sağlar.
- **DNS Yönetimi & Anlık Hız Testi:** Tek tıkla özel DNS aç/kapat, DNS hız ölçümü, önbellek temizleme ve kota dostu indirme/yükleme hız testi.
- **Auto-Pilot & Cloudflare WARP:** 8 saatte bir düşen oturumları arka planda yeniler, isterseniz WARP tünelini yönetir, sistem tepsisinde çalışır.
- **Şifreli Çoklu Hesap:** Birden fazla hesabı Windows DPAPI ile yerel olarak şifreleyip saklar (eski `gsbwifi-bypass` `config.ini` dosyalarını tek tıkla içe aktarır).
- **Sade / Gelişmiş Mod & 4 Tema:** Teknik detay istemeyenler için tek ekranlı *Sade Mod*, detay sevenler için *Gelişmiş Mod* ve 4 farklı görünüm tarzı.

---

## Kurulum

### 1. Hazır Kurulum veya Tek Dosya (.exe)
[Releases](https://github.com/UruxUs/gsb-pulse/releases/latest) sayfasından ihtiyacınıza göre birini indirin:
- **`GSB-Pulse-Setup.exe`** — Klasik Windows kurulum sihirbazı (Başlat Menüsü, Masaüstü kısayolu, kaldırma desteği).
- **`GSB Pulse.exe`** — Kurulumsuz, tek dosya taşınabilir (portable) sürüm.

### 2. Kaynak Koddan Çalıştırma
```bash
git clone https://github.com/UruxUs/gsb-pulse.git
cd gsb-pulse
python -m venv .venv
.venv\Scripts\activate
pip install -r requirements.txt
python app.py
```

*.exe olarak derlemek için:*
```powershell
powershell -ExecutionPolicy Bypass -File build_exe.ps1
```

---

## Gizlilik & Güvenlik

- T.C. Kimlik numaranız ve şifreniz yalnızca kendi bilgisayarınızda **Windows DPAPI** ile şifrelenir (`%APPDATA%\GSBPulse\config.json`).
- Kimlik bilgileri yalnızca `https://wifi.gsb.gov.tr` adresine gönderilir; günlük dosyalarına (log) hiçbir zaman yazılmaz.

---

Umarım işinizi görür! Eksik veya fikir varsa Issue açabilirsiniz.
