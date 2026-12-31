# MNotify

**SIM kartını ikinci bir telefondan kullan.** MNotify, SIM kartın takılı
olduğu Android telefona gelen SMS'leri, çağrıları ve bildirimleri yakındaki
başka bir Android telefona taşır. İki telefon birbiriyle doğrudan, Bluetooth
ya da WiFi üzerinden konuşur: bulut yok, hesap yok, root yok.

**English:** [README.md](README.md) · **Teknik başvuru:** [docs/teknik.md](docs/teknik.md)

Tek APK, iki rol. İki telefona da kurulur; biri **SIM'li telefon**, diğeri
**ikinci telefon** olur, bir kare kod okutulur ve iş biter.

## Neden var

Türkiye'ye yurt dışından getirilen telefonlar IMEI kaydı yaptırılmazsa 120
günün sonunda şebekeden düşer. Telefonun kendisi çalışmaya devam eder (WiFi,
Bluetooth, uygulamalar, kamera); yalnızca SIM kart çalışmaz. Ortaya şöyle bir
tablo çıkar:

- her gün kullanmak istediğin iyi telefon SIM kartını kabul etmiyor,
- SIM kartı takabileceğin eski telefonu da yanında taşımak istemiyorsun.

MNotify ile eski telefon SIM kartıyla birlikte çantada ya da çekmecede kalır.
Mesajları iyi telefondan okuyup cevaplarsın, çağrıları da orada görürsün. Aynı
düzen şunlar için de işe yarar:

- iş hattını ayrı bir telefonda tutup ana telefondan takip etmek,
- tabletten ya da WiFi'lı başka bir cihazdan SMS okuyup göndermek,
- farklı markadan iki telefonu birlikte kullanmak. Samsung'un "Diğer
  cihazlarda arama ve mesaj" gibi üretici özellikleri aynı markadan iki telefon
  ve bir hesap istiyor.

Var olan çözümlerin çoğu mesajlarını bir bulut servisine yüklüyor ya da
abonelik istiyor. MNotify iki cihazı doğrudan bağlar, arada kimse yok.

## Özellikler

✅ çalışıyor · 🧪 deneysel · ❌ Android'de mümkün değil

### Mesajlar

| Özellik | Ne işe yarar | Nasıl çalışır |
|---|---|---|
| SMS aktarma | Gelen SMS ikinci telefonda anında, gönderenin rehberdeki adıyla görünür | SIM'li telefon gelen her SMS'i yakalar ve bağlantı üzerinden JSON olayı olarak yollar. Her olay önce diskteki bir günlüğe yazılır; telefonlar birbirinden uzaktayken gelen mesajlar yeniden bağlanınca teslim edilir |
| Gönderme ve cevaplama | İkinci telefondan SMS yazmak, bildirimin içinden de (Cevapla, Okundu) | İkinci telefon komut yollar, SIM'li telefon SMS'i kendi hattından gönderir |
| Konuşma geçmişi | Yalnızca yeni mesajlara değil bütün konuşmalara bakmak | Bağlanınca son 3 gün eşitlenir. Eski konuşmalar ve mesajlar açıldıkça SIM'li telefonun SMS veritabanından sayfa sayfa (50'şer) gelir |
| Doğrulama kodunu kopyalama | Tek kullanımlık kodlar için bildirimde tek dokunuşla "Kopyala" | Bir desen eşleştirici kodu bulur; tutarları, sipariş numaralarını, tarihleri ve telefon numaralarını kod saymaz |
| Zamanlanmış SMS | Mesajı belirlenen saatte göndermek, o saatte ikinci telefon kapalı olsa bile | Zamanlama SIM'li telefonda saklanır ve orada tam zamanlı bir alarmla tetiklenir |
| SIM'li telefonda silme ve okundu | SIM'li telefonun kendi gelen kutusu da güncel kalsın | Shell kurulumunun verdiği `WRITE_SMS` app-op'uyla; MNotify'ın varsayılan SMS uygulaması olması gerekmez |
| Rehber ve T9 arama | İki telefonun rehberinden kişi seçmek, tuş takımından isim aramak (Türkçe harflerle) | İki telefonun rehberi numaraya göre birleştirilir |

### Çağrılar

| Özellik | Ne işe yarar | Nasıl çalışır |
|---|---|---|
| Gelen çağrı uyarısı | Kimin aradığını ikinci telefonda görmek; zil sesi ve kilit ekranının üstünde tam ekran çağrı ekranıyla | Telefon durumu yayınları ve numara için çağrı kaydı; sistemin çağrı tarzı bildirimiyle gösterilir |
| Cevaplama, reddetme, kapatma, arama | SIM'li telefondaki çağrıyı ikinci telefondan yönetmek | SIM'li telefonda Android'in `TelecomManager`'ı. **Konuşmanın kendisi SIM'li telefonda yapılır**: telefonu eline al ya da hoparlörünü veya kulaklığını kullan |
| Çağrı geçmişi | Gelen, giden ve cevapsız çağrılar, sonuçlarıyla (reddedildi, cevaplanmadı, süre) | Her çağrıdan sonra SIM'li telefonun çağrı kaydından okunur |
| Numara engelleme | Engellenen numaranın çağrısı çalmadan reddedilir, SMS'i iletilmez | SIM'li telefonda arama tarama servisi; rolü shell kurulumu verir |
| Çağrı sesi | Karşı tarafı ikinci telefondan duymak ve oradan konuşmak | 🧪 **SIM'li telefonda Android 13+** ve shell kurulumu ister; varsayılan kapalı. Shell yetkili bir yardımcı karşı tarafın sesini çağrıdan alır, seninkini çağrıya verir; telefonlar arasında şifreli gider. Yalnızca Android 14 emülatöründe denendi, gerçek telefonda henüz değil. Bkz. [Çağrı sesi](#çağrı-sesi) |

### Bağlantı

| Özellik | Ne işe yarar | Nasıl çalışır |
|---|---|---|
| Bluetooth, WiFi ya da hotspot | İnternet olmadan, eldeki bağlantıyla çalışmak | Önceden eşleştirilmiş SIM'li telefona Bluetooth RFCOMM (tarama yapılmaz), ya da aynı WiFi ağında (mDNS ile bulunur) veya SIM'li telefonun hotspot'unda TCP. Önce en az pil harcayan radyo denenir; telefonlar yeniden yan yana gelince bağlantı Bluetooth'a geri döner |
| QR ile eşleşme | Bir kez kare kod okutarak eşleşmek | Kare kod 8 karakterlik anahtarı, adresi ve portu taşır. Her bağlantı yeni bir nonce üzerinde HMAC sorgu–cevabıyla doğrulanır |
| Çevrimdışı kuyruk | Telefonlar ayrıyken hiçbir şey kaybolmasın | SIM'li telefon son 500 olayı günlüğünde tutar; ikinci telefon gördüğü son sıra numarasından devam eder |
| Hep açık | Yeniden başlatmada, uykuda ve bağlantı koptuğunda ayakta kalmak | Ön plan servisleri, açılışta başlama, 20 saniyede bir nabız, 45 saniyede ölü bağlantı tespiti, otomatik yeniden bağlanma |
| Birden fazla ikinci telefon | Telefon ve tablet aynı anda | SIM'li telefon kimliği doğrulanmış birden çok istemciye hizmet verir |
| Bluetooth paylaşımı bekçisi | İkinci telefon internetini SIM'li telefonun mobil verisinden Bluetooth'la alsın | Android Bluetooth internet paylaşımını kendiliğinden kapatıyor; SIM'li telefon dakikada bir bakıp geri açar (Android 12 ve öncesi; Android 10'da denendi) |
| Bluetooth LE | 🧪 Daha az pil harcayan taşıyıcı denemesi, varsayılan kapalı | Aynı protokolü taşıyan GATT sunucusu ve istemcisi |

### SIM'li telefon araçları (Araçlar sekmesi)

| Özellik | Ne işe yarar | Nasıl çalışır |
|---|---|---|
| Durum ve uyarılar | Pil ve sinyal; SIM'li telefon yeniden başladığında, şarjdan çıkarıldığında ya da pili azaldığında haber | Nabızla gelir; uyarılar kaçmasın diye günlükten geçer |
| Telefonu bul | SIM'li telefonu bir dakika çaldırmak, sessizdeyken bile | SIM'li telefonda alarm sesi ve titreşim; iki telefonda da Durdur düğmesi |
| USSD | Bakiye ya da paket sorgulamak (`*123#` gibi kodlar) | SIM'li telefonda `sendUssdRequest`; yalnızca tek adımda cevap veren kodlar |
| Uygulama bildirimleri | SIM'li telefondaki seçili uygulamaların bildirimlerini görmek, örneğin yalnızca orada kurulu bir banka uygulaması | SIM'li telefonda bildirim dinleyicisi; uygulamaları sen seçersin |
| Uzaktayken iletme | Menzil dışındayken SMS ve çağrıları Telegram'dan ya da ntfy'den almak | Varsayılan kapalı. Varsayılan kipte olay, ancak sonraki 90 saniye boyunca hiçbir ikinci telefon bağlanmazsa iletilir ("her zaman" kipi de var); gönderilemeyenler bir gün boyunca yeniden denenir. **Bu, verini üçüncü bir taraftan geçirir** |
| Çift SIM | Olayın hangi hattan geldiğini görmek; mesaj ve arama hattını seçmek | Yuva başına abonelik bilgisi (şimdilik tek SIM'le denendi) |

### Bakım

| Özellik | Ne işe yarar | Nasıl çalışır |
|---|---|---|
| Köprüden güncelleme | Yeni sürümü bir telefona kabloyla kurup diğerine Ayarlar'dan göndermek | APK bağlantı üzerinden parça parça gider. Alan taraf boyutu, SHA-256'yı, paket adını ve imzayı denetler, sonra kurar (Android 12+'da izin bir kez verildiyse sormadan) |
| Hızlı aktarım | ~40 MB'lık güncelleme dakikalar yerine saniyeler içinde | SIM'li telefon internetsiz, geçici bir yerel WiFi ağı açar; adını ve şifresini kimliği doğrulanmış bağlantıdan verir, diğer telefon o ağa yalnızca bu uygulama için katılır. Ölçüm: 41,8 MB 7,8 saniyede; Bluetooth'tan ~345 saniye |
| Shizuku'suz shell kurulumu | Normal bir uygulamanın kendine veremediği izinler: arama tarama, bildirim erişimi, SMS yazma, tam zamanlı alarm | Uygulama telefonun kendi `adbd`'sine bir adb istemcisi gibi bağlanır ([libadb-android](https://github.com/MuntashirAkon/libadb-android)): Android 11+'da Kablosuz hata ayıklamayla, Android 10'da bir kez `adb tcpip 5555` çalıştırdıktan sonra. Ardından sabit bir komut listesini çalıştırır. Ağdan hiçbir komut kabul etmez |
| Sorun raporu | USB kablosu olmadan hata ayıklamak | İki telefonun tanı günlüğü tek metin dosyasında. Telefon numaraları, e-posta adresleri, IP'ler ve eşleşme anahtarı maskelenir; mesaj metni ve kişi adları günlüğe hiç yazılmaz |

## Nasıl çalışır

```mermaid
flowchart LR
    subgraph SIM["SIM'li telefon (sunucu)"]
        R["SMS, çağrı ve bildirim<br/>alıcıları"] --> J[("Günlük")]
        J --> S["ServerService"]
    end
    subgraph C["İkinci telefon (istemci)"]
        CS["ClientService"] --> N["Bildirimler ve arayüz"]
    end
    S <-->|"Bluetooth RFCOMM ya da TCP :8765<br/>(aynı WiFi ya da hotspot)<br/>satır başına JSON, HMAC el sıkışma"| CS
    S -.->|"isteğe bağlı, yalnızca uzaktayken"| T["Telegram / ntfy"]
```

İki telefonda da aynı uygulama çalışır. SIM'li telefon aynı anda hem TCP
8765 portunu hem bir Bluetooth RFCOMM servisini dinler. İkinci telefon eldeki
en iyi bağlantıyla bağlanır, bağlantı koparsa kendiliğinden yeniden bağlanır.
Mesajlar satır başına bir JSON nesnesidir ve her taşıyıcıda aynıdır. Protokol,
mimari, bütün izinler ve her tasarım kararının gerekçesi
[docs/teknik.md](docs/teknik.md)'de.

## Başlarken

**Gerekenler:**

- Android 10 ya da üstü, 64 bit (`arm64-v8a`; emülatör için `x86_64`) iki
  Android telefon,
- kendin derleyeceksen: JDK 17 ya da üstü ve Android SDK (compileSdk 35).
  Android Studio şart değil, Gradle wrapper repoda.

**İndirme:** APK
[Releases](https://github.com/mucahittopal/mnotify-android/releases/latest)
sayfasında. SMS izinleri bu tür uygulamaları Play Store'un dışında bırakıyor,
bu yüzden dosyadan kuruluyor; Android ve Play Protect bu konuda uyarabilir.

**Ya da kendin derle:**

```bash
git clone https://github.com/mucahittopal/mnotify-android.git
cd mnotify-android/mnotify
./gradlew assembleDebug   # → app/build/outputs/apk/debug/app-debug.apk
./gradlew test            # 103 birim testi, saf JVM
```

Kendi derlediğin sürüm kendi anahtarınla imzalanır; Releases'ten indirilen
APK'yı güncelleyemez, o da seninkini güncelleyemez. Geçerken önce kaldır.

**Kurulum:**

1. Aynı APK'yı iki telefona da kur: indirdiğin dosyayı aç ya da
   `adb install -r app-debug.apk`.
2. **SIM'li telefon:** MNotify'ı aç, **"Eski telefon (SIM var)"**'ı seç, izinleri
   ve pil muafiyetini ver. Bir eşleşme anahtarı ve kare kod görünür.
3. **İkinci telefon:** **"İkinci telefon (SIM yok)"**'u seç ve kare kodu okut.
4. Bluetooth bağlantısı için (önerilen: en az pil, WiFi gerekmez) iki telefonu
   Android'in Bluetooth ayarlarından bir kez eşleştir.
5. İsteğe bağlı: SIM'li telefonda bir kez **Ayarlar → Shell yetkisi → Bağlan ve
   kur**. Engelleme, uygulama bildirimleri, SIM'li telefonda silme ve dakikasında
   zamanlama bununla açılır.

Android 13+'da dosyadan kurulan uygulamada bildirim erişimi gibi bir ayar
gri görünürse **Uygulama bilgisi → ⋮ → Kısıtlanmış ayarlara izin ver**.

## Güvenlik ve gizlilik

- **Arada sunucu yok.** Telefonlar doğrudan konuşur. Tek istisna varsayılan
  kapalı, isteğe bağlı Telegram/ntfy iletimi.
- **Kimlik doğrulama var, TCP'de şifreleme yok.** Her bağlantı paylaşılan
  anahtarla sorgu–cevaptan geçmek zorunda; kaydedilmiş bir el sıkışma tekrar
  kullanılamaz, doğrulanmamış soketlere hiçbir şey gitmez. Ama TCP trafiğinin
  kendisi düz JSON: WiFi'da o ağı dinleyebilen biri mesajlarını okuyabilir.
  Çağrı sesi istisna, her zaman şifreli (AES-GCM; anahtarı 8 karakterlik
  eşleşme anahtarından türüyor: rastgele dinlemeye karşı yeter, kararlı bir
  saldırgana karşı yetmez).
  Bluetooth (eşleşmeyle şifreli), kendi hotspot'un (WPA2) ya da güvendiğin bir
  ev ağı kullan; herkese açık ya da paylaşılan bir WiFi'da kullanma.
- **Shell yetkisi güçlü bir yetki.** Shell kurulumu bu yüzden yalnızca sabit
  bir komut listesi çalıştırır. Android 10'da `adb tcpip 5555`, `adbd`'nin bir
  sonraki yeniden başlatmaya kadar ağı dinlemesi demek; beklemediğin bir "USB
  hata ayıklamaya izin verilsin mi?" sorusunu onaylama.
- Yalnızca kendi telefonlarınla ve kendi hattınla kullan. Başkasının
  mesajlarını okumak birçok ülkede suç.

## Çağrı sesi

Normal bir Android uygulaması çağrı sesini ne okuyabilir ne de çağrıya ses
verebilir. **Android 13+**'ta `shell` kullanıcısı gizli sistem API'leriyle
bunu yapabiliyor; MNotify telefonun kendi kablosuz hata ayıklaması üzerinden
küçük bir yardımcı başlatıyor. Root gerekmiyor.

1. SIM'li telefonda: Ayarlar → "Shell yetkisi" (eşleş ve kur), sonra "Görüşme
   sesini ikinci telefona ver"i aç.
2. İkinci telefonda: Araçlar → "Köprüyü test et". Konuş, sesin bir saniye
   sonra geri gelir. Çağrının kendisi dışında her şeyi sınar.
3. Çağrıyı ikinci telefondan cevapla ya da görüşme sırasında "Ses burada"ya bas.

Bilmen gerekenler:

- **Deneysel.** Android 14 emülatöründe uçtan uca çalıştı. SIM takılı gerçek
  bir Android 13+ telefonda henüz denenmedi; çalışması telefonun ses donanımına
  bağlı. Shell bölümündeki "Yetki testi" telefonunun ne bildirdiğini gösterir.
- SIM'li telefonda WiFi açık olmalı, çünkü kablosuz hata ayıklama onu istiyor.
- Açıkken eşleşmiş telefon görüşmelerini dinleyebilir.
- Android 12 ve öncesi (buradaki LG G7 dahil) bunu yapamaz; çağrıyı SIM'li
  telefondan aç.
- Hiçbir şey kaydedilmez. Yine de çağrıyı aktarmak bulunduğun yerde karşı
  tarafın rızasını gerektirebilir.

Arka planı ve diğer projelerin bulguları [docs/cagri-sesi.md](docs/cagri-sesi.md)'de.

## Sınırlar

- MMS ve grup mesajı yok.
- Gönderdiğin mesajlar MNotify'da görünür, SIM'li telefonun kendi mesaj
  uygulamasında görünmez (MNotify orada varsayılan SMS uygulaması değilse).
- Bazı üretici arayüzleri (Xiaomi, Huawei, Oppo) izin verilmiş olsa bile çağrı
  kontrolünü engelleyebiliyor; bunlarda otomatik başlatma ve arka plan
  ayarlarının da elle açılması gerekiyor.
- USSD yalnızca tek adımda cevap veren kodlarla çalışır.
- Köprüden güncelleme yalnızca aynı anahtarla imzalanmış derlemeler arasında
  çalışır, örneğin ikisi de aynı bilgisayarda derlendiyse.

Tam liste [docs/teknik.md](docs/teknik.md#bilinen-sınırlar)'de.

## Denendiği cihazlar

- SIM'li telefon olarak LG G7 ThinQ (Android 10), ikinci telefon olarak Galaxy
  S24 Ultra (Android 16)
- Android 14 emülatörleri

## Proje yapısı

```
mnotify/            Android projesi (Android Studio'da bu klasörü aç)
  app/src/main/     Kotlin kaynakları, her özellik kendi dosyasında
  app/src/test/     birim testleri (saf JVM)
docs/teknik.md      teknik başvuru: protokol, mimari, izinler, sınırlar
docs/cagri-sesi.md  çağrı sesi köprüsü: tasarım, bulgular, açık sorular
```

## Lisans

[Apache Lisansı 2.0](LICENSE). Telif 2026 mucahittopal. Üçüncü parti
kütüphaneler (AndroidX, CameraX, ZXing, libadb-android, Conscrypt, Bouncy
Castle) kendi lisanslarıyla gelir.
