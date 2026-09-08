# Relay

İki Android telefon arasında SMS ve çağrı bildirimi köprüleyen kişisel kullanım uygulaması.
SIM kartın takılı olduğu telefona gelen mesajlar ve çağrılar, aynı ağdaki ikinci telefona
anlık olarak iletilir. İkinci telefondan SMS yazılıp gönderilebilir.

Tek APK, iki rol. Root gerekmez, üçüncü parti servis kullanmaz, veri cihazlardan dışarı çıkmaz.

---

## İçindekiler

- [Neden var](#neden-var)
- [Ne yapar](#ne-yapar)
- [Ne yapmaz ve neden](#ne-yapmaz-ve-neden)
- [Mimari](#mimari)
- [Protokol](#protokol)
- [Kurulum](#kurulum)
- [İzinler](#izinler)
- [Bilinen sınırlar](#bilinen-sınırlar)
- [Yol haritası](#yol-haritası)
- [Proje yapısı](#proje-yapısı)

---

## Neden var

Türkiye'de yurt dışından getirilen telefonlar IMEI kaydı yaptırılmazsa 120 günlük
kullanım süresinin sonunda şebekeden düşer. Cihaz çöp olmaz — WiFi, Bluetooth,
uygulamalar, kamera, her şey çalışmaya devam eder. Sadece hücresel bağlantı kesilir.

Bu durumda ortaya şöyle bir tablo çıkıyor:

- İyi olan telefon şebekeye giremiyor ama günlük kullanmak istediğin cihaz o
- SIM kartı takabileceğin eski bir telefon var ama onu kullanmak istemiyorsun

Aynı problem başka senaryolarda da geçerli:

- İş hattını ayrı bir telefonda tutup bildirimlerini ana telefonda görmek
- Tablet veya WiFi-only bir cihazdan SMS okuyup yazmak
- Eski telefonu masada veya çantada bırakıp mesajları asıl cihazdan takip etmek

Piyasadaki çözümler ya buluta veri gönderiyor, ya abonelik istiyor, ya da
telefon markası aynı olmak zorunda. Bu proje iki cihaz arasında doğrudan
TCP soketi kuruyor, arada başka kimse yok.

## Ne yapar

| Özellik | Durum |
|---|---|
| Gelen SMS'i ikinci telefona iletme | ✅ |
| Rehberden gönderen ismini çözme | ✅ |
| İkinci telefondan SMS gönderme | ✅ |
| Son 3 günün mesaj geçmişini senkronize etme | ✅ |
| Gelen çağrı bildirimi (arayan numara ve isim) | ✅ |
| Bağlantı koptuğunda otomatik yeniden bağlanma | ✅ |
| Yeniden başlatmada otomatik açılma | ✅ |
| Çağrı sesini aktarma | ❌ [neden](#ne-yapmaz-ve-neden) |
| Uzaktan çağrı cevaplama | ⏳ [yol haritası](#yol-haritası) |

Tipik kullanım: eski telefon cebinde, hotspot açık. Yeni telefon o hotspot'a bağlı.
Mesaj gelince yeni telefonda bildirim düşüyor, oradan cevap yazıyorsun. Çağrı gelince
kimin aradığını yeni telefonda görüyorsun, konuşmak için eski telefonu elden alıyorsun.

## Ne yapmaz ve neden

**Çağrı sesini aktarmıyor.** Bu bir eksiklik değil, Android'in mimari sınırı.
Aynı soruyu tekrar sormamak için nedenini kayda geçiriyorum.

**Gelen ses (downlink).** `AudioRecord` ile `MediaRecorder.AudioSource.VOICE_CALL`
kaynağından okumak gerekiyor. Bu kaynak `CAPTURE_AUDIO_OUTPUT` izni istiyor, o da
`signature|privileged` seviyesinde — normal APK alamıyor. Root ile sistem uygulaması
yapıp `/system/priv-app` altına koyarsan izni alabilirsin, ancak modern Qualcomm
cihazlarda çağrı sesi modem ile codec arasında donanım seviyesinde akıyor ve
`AudioFlinger` kayıt yoluna hiç uğramıyor. Çoğu cihazda sessizlik veya hata döner.

**Giden ses (uplink).** Daha kesin bir duvar: kullanıcı alanından çağrının uplink
yoluna ses enjekte etmenin hiçbir yolu yok. Audio HAL değiştirmek gerekir, yani
vendor veya kernel seviyesinde iş. Cihaza özel ve her güncellemede kırılır.

**Bluetooth HFP taklidi.** `listenUsingRfcommWithServiceRecord()` ile Handsfree
UUID'siyle SDP kaydı açıp araç kiti gibi görünmek mümkün. AT komutlarını
(`AT+BRSF`, `+CLIP`, `ATA`, `AT+CHUP`) elle konuşabilirsin, root gerekmez.
Ama HFP'de kontrol RFCOMM'dan, **ses SCO/eSCO'dan** geçiyor. Android'in
`BluetoothSocket` sınıfı sadece RFCOMM ve L2CAP destekliyor; gelen bir SCO
bağlantısını kabul edecek public API yok. Kontrol var, ses yok.

**HFP-HF rolü.** AOSP'de mevcut (Android Automotive kullanıyor) ama normal
telefon build'lerinde kapalı. Root, sysprop ve priv-app whitelist ile açılabilir.
Sorun: bu rolün açılması gereken cihaz SIM'siz olan, yani genelde asıl telefonun.
Bootloader kilidi açılamayan cihazlarda bu yol kapalı.

**USB dongle.** OTG ile harici Bluetooth adaptörü takıp kendi stack'ini yazmak
akla geliyor. USB Host API kullanıcı onayıyla ham erişim veriyor, root istemiyor.
Ancak SCO paketleri dongle'larda **izokron endpoint**'ten akıyor ve
`UsbDeviceConnection` bulk ve control destekliyor, izokron desteklemiyor.

**Özet:** çağrı sesi işletim sistemi ile modem arasında, uygulama katmanının
altında akıyor. Kontrol, sinyalleşme ve metadata userspace'ten erişilebilir;
ses erişilemez. Apple'ın Handoff'u çalışıyor çünkü iki cihazın da bu alt
katmanını Apple yazıyor.

Ses gerçekten gerekiyorsa tek gerçekçi yol çağrıyı baştan internetten getirmek:
sabit numara, koşulsuz çağrı yönlendirme ve softphone. Bu proje o katmanı
içermiyor ama mimarisi engellemiyor.

## Mimari

```
┌─────────────────────────┐              ┌─────────────────────────┐
│  Eski telefon (SERVER)  │              │  Yeni telefon (CLIENT)  │
│  SIM takılı             │              │  SIM yok                │
│                         │              │                         │
│  SmsReceiver            │              │  ClientService          │
│  CallReceiver           │              │      │                  │
│      │                  │   TCP :8765  │      ▼                  │
│      ▼                  │◄────────────►│  Notif + Compose UI     │
│  Bus (broadcast)        │   JSONL      │                         │
│      │                  │              │  otomatik reconnect     │
│      ▼                  │              │                         │
│  ServerService          │              │                         │
│  ServerSocket           │              │                         │
└─────────────────────────┘              └─────────────────────────┘
      hotspot ──────────────────────────────────► bağlı
```

**Rol seçimi** ilk açılışta yapılır ve `SharedPreferences`'a yazılır.
Aynı APK her iki cihaza kurulur.

**Bus** bağlı istemcilerin `PrintWriter` listesini tutar. `BroadcastReceiver`'lar
bir olay yakaladığında `Bus.push()` çağırır, tüm bağlı istemcilere JSON gider.
Yazma hatası veren istemci listeden düşer.

**ClientService** sonsuz döngüde bağlanmayı dener, kopunca 3 saniye bekleyip
tekrar dener. Bağlandığında `sync` gönderip son 3 günün geçmişini çeker.

**Sunucu IP'si** hotspot'un varsayılan ağ geçidinden otomatik bulunur
(`ConnectivityManager.getLinkProperties`). Bulamazsa `192.168.43.1` denenir.
`Prefs.setHost()` ile sabitlenebilir.

**Ayakta kalma:** her iki servis de foreground service olarak çalışır ve
`PARTIAL_WAKE_LOCK` alır. Sunucu ayrıca `WIFI_MODE_FULL_HIGH_PERF` kilidi tutar
ve 20 saniyede bir `ping` göndererek soketin ölmesini engeller.

## Protokol

Port **8765**, TCP, UTF-8, satır başına bir JSON nesnesi (JSONL).
Her mesajda `t` (tip) ve `ts` (unix milisaniye) alanı bulunur.

**Server → Client**

```json
{"t":"sms_in",  "from":"+90...", "name":"Ahmet", "body":"..."}
{"t":"sms_out", "to":"+90...",   "body":"..."}
{"t":"call",    "number":"+90...", "name":"Ahmet", "state":"RINGING"}
{"t":"backlog", "items":[{"addr":"...","body":"...","out":false}]}
{"t":"error",   "detail":"..."}
{"t":"ping"}
```

`state` değerleri: `RINGING`, `OFFHOOK`, `IDLE`.

**Client → Server**

```json
{"t":"send_sms", "to":"+90...", "body":"..."}
{"t":"sync",     "since":1735689600000}
```

Protokol kasıtlı olarak düz metin ve şemasız. Yeni bir mesaj tipi eklemek için
`ServerService.cmd()` veya `ClientService.dispatch()` içindeki `when` bloğuna
bir dal eklemek yeterli.

## Kurulum

### Gereksinimler

- Android Studio Ladybug veya üstü
- JDK 17 veya üstü (JDK 21 ile test edildi)
- Android SDK 35 (compileSdk), minimum çalışma sürümü Android 10 / API 29

### Derleme

Gradle wrapper (8.12) repoda gömülü, ayrıca kurulum gerekmiyor.

```bash
git clone https://github.com/mucahittopal/two-device-notif-android.git
cd two-device-notif-android/relay
```

Android Studio ile: **Open** → `relay` klasörünü seç → Sync → **Build > Build APK(s)**

Komut satırı ile:

```bash
./gradlew assembleDebug
```

Çıktı: `app/build/outputs/apk/debug/app-debug.apk`

`local.properties` yoksa oluştur:

```properties
sdk.dir=/home/KULLANICI/Android/Sdk
```

Windows'ta:

```properties
sdk.dir=C\:/Users/KULLANICI/AppData/Local/Android/Sdk
```

### Yükleme

Aynı APK iki telefona da kurulur.

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**Eski telefon (SERVER)** — uygulamayı aç, "Eski telefon (SIM var)" seç.

```bash
PKG=com.mtlive.relay
for P in RECEIVE_SMS READ_SMS SEND_SMS READ_PHONE_STATE READ_CALL_LOG READ_CONTACTS; do
  adb shell pm grant $PKG android.permission.$P
done
adb shell dumpsys deviceidle whitelist +$PKG
adb shell cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow
adb shell settings put global soft_ap_timeout_enabled 0
```

Hotspot'u aç ve açık bırak.

**Yeni telefon (CLIENT)** — hotspot'a bağlan, uygulamayı aç, "S24 (SIM yok)" seç.

```bash
PKG=com.mtlive.relay
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
adb shell dumpsys deviceidle whitelist +$PKG
adb shell cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow
```

Rolü sıfırlamak için uygulama verisini temizle:

```bash
adb shell pm clear com.mtlive.relay
```

## İzinler

| İzin | Rol | Neden |
|---|---|---|
| `RECEIVE_SMS` | Server | Gelen SMS broadcast'ini yakalamak |
| `READ_SMS` | Server | Geçmiş senkronizasyonu (`backlog`) |
| `SEND_SMS` | Server | İstemciden gelen gönderme komutu |
| `READ_PHONE_STATE` | Server | Çağrı durumu değişimini dinlemek |
| `READ_CALL_LOG` | Server | **Android 9+ bu izin olmadan arayan numarayı boş döndürür** |
| `READ_CONTACTS` | Server | Numaradan isim çözmek |
| `INTERNET` | İkisi | TCP soket |
| `ACCESS_NETWORK_STATE` | Client | Ağ geçidi IP'sini bulmak |
| `WAKE_LOCK` | İkisi | Uykuda soketi ayakta tutmak |
| `FOREGROUND_SERVICE*` | İkisi | Arka planda öldürülmemek |
| `POST_NOTIFICATIONS` | Client | Android 13+ bildirim |
| `RECEIVE_BOOT_COMPLETED` | İkisi | Yeniden başlatmada otomatik açılış |

## Bilinen sınırlar

- **Çağrı sesi aktarılmıyor.** Gerekçe yukarıda.
- **Giden mesaj sistem veritabanına yazılmıyor.** `Telephony.Sms.Sent` tablosuna
  insert için varsayılan SMS uygulaması olmak gerekiyor. Gönderilen mesaj
  yalnızca relay arayüzünde görünür, eski telefonun kendi mesaj uygulamasında
  görünmez.
- **MMS desteklenmiyor.** Sadece metin SMS.
- **Şifreleme yok.** Trafik düz JSON. Hotspot WPA2 ile korunduğu ve ağda
  yalnızca iki cihaz olduğu varsayılıyor. Paylaşılan bir ağda kullanma.
- **Kimlik doğrulama yok.** Aynı ağdaki herhangi bir cihaz 8765'e bağlanıp
  SMS gönderebilir.
- **Tek SIM.** Çift SIM cihazlarda hangi hattan gönderileceği seçilemiyor.
- **Hotspot pil tüketimi.** Sunucu telefonun günü çıkarması için geniş batarya
  veya powerbank gerekebilir.
- **Üretici kısıtları.** Xiaomi, Huawei, Oppo gibi markalarda ADB komutlarına ek
  olarak otomatik başlatma ve arka plan kısıtlaması ayarlarının elle açılması
  gerekiyor.

## Yol haritası

**Kısa vadeli**

- [ ] TLS veya paylaşılan anahtarla el sıkışma (kimlik doğrulama)
- [ ] Uzaktan çağrı cevaplama ve kapatma (`ANSWER_PHONE_CALLS` + `TelecomManager`)
- [ ] Uzaktan arama başlatma (`placeCall`)
- [ ] Konuşma bazlı gruplanmış mesaj listesi
- [ ] Bildirimden hızlı cevap (`RemoteInput`)
- [ ] Pil seviyesi ve sinyal gücü senkronizasyonu

**Orta vadeli**

- [ ] Bluetooth RFCOMM'a fallback (hotspot kapalıyken)
- [ ] Çoklu istemci desteği (tablet ve telefon aynı anda)
- [ ] Rehber senkronizasyonu
- [ ] Sunucu tarafında mesaj kuyruğu (istemci bağlı değilken biriktirme)
- [ ] Ayarlar ekranı (port, host, geçmiş süresi)

**Uzun vadeli ve araştırma**

- [ ] SIP katmanı — çağrıyı yönlendirme ile internetten getirip ses problemini
      tamamen aşmak. Mevcut mimariyi bozmadan üstüne eklenebilir.
- [ ] Root'lu cihazlarda HFP-HF rolü ile gerçek araç kiti davranışı

## Proje yapısı

```
.
├── README.md
└── relay/                          Android projesi (Studio bunu açar)
    ├── app/
    │   ├── build.gradle.kts
    │   ├── proguard-rules.pro
    │   └── src/main/
    │       ├── AndroidManifest.xml
    │       ├── java/com/mtlive/relay/
    │       │   ├── Core.kt          Prefs, Bus, Sms, Contacts, Notif
    │       │   ├── Receivers.kt     SmsReceiver, CallReceiver, BootReceiver
    │       │   ├── ServerService.kt ServerSocket, komut işleme, SMS gönderme
    │       │   ├── ClientService.kt reconnect döngüsü, bildirim üretimi
    │       │   └── MainActivity.kt  Compose arayüz, rol seçimi
    │       └── res/
    │           ├── drawable/        vektör ikonlar (launcher + bildirim)
    │           ├── mipmap-anydpi-v26/
    │           └── values/
    ├── gradle/wrapper/              wrapper 8.12 (JAR dahil)
    ├── gradlew  gradlew.bat
    ├── build.gradle.kts
    ├── settings.gradle.kts
    └── gradle.properties
```

**Nereye dokunulur**

| Yapmak istediğin | Dosya |
|---|---|
| Yeni protokol mesajı | `ServerService.cmd()` / `ClientService.dispatch()` |
| Yeni telefon olayı yakalamak | `Receivers.kt` + manifest `<receiver>` |
| Bildirim görünümü | `Core.kt` → `Notif` |
| Arayüz | `MainActivity.kt` → `ClientUi()` |
| Bağlantı davranışı | `ClientService.loop()` |

## Notlar

Kişisel kullanım için yazıldı, mağazaya dağıtım hedeflenmedi. `SEND_SMS` ve
`READ_SMS` izinleri Play Store'da özel onay gerektirir.

Kendi cihazlarında, kendi hattınla kullan. Başkasının mesajlarını izlemek için
kullanmak birçok ülkede suç.
