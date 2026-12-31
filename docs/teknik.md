# MNotify — teknik başvuru

> Kısa tanıtım ve özellik tablosu için [README.tr.md](../README.tr.md)
> (English: [README.md](../README.md)). Bu belge mimariyi, protokolü, izinleri
> ve tasarım kararlarını ayrıntısıyla anlatıyor.

İki Android telefon arasında SMS ve çağrı bildirimi köprüleyen kişisel kullanım uygulaması.
SIM kartın takılı olduğu telefona gelen mesajlar ve çağrılar, aynı ağdaki ikinci telefona
anlık olarak iletilir. İkinci telefondan SMS yazılıp gönderilebilir.

Tek APK, iki rol. Root gerekmez, üçüncü parti servis kullanmaz, veri cihazlardan dışarı çıkmaz
(isteğe bağlı Telegram/ntfy iletimi açılmadıkça).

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
| Eski konuşmalar ve konuşmanın tamamı (sayfa sayfa, açıldıkça) | ✅ |
| Gelen çağrı bildirimi (arayan numara ve isim) | ✅ |
| Bağlantı koptuğunda otomatik yeniden bağlanma | ✅ |
| Yeniden başlatmada otomatik açılma | ✅ |
| Paylaşılan anahtarla kimlik doğrulama | ✅ |
| QR ile eşleşme (anahtar + adres + port) | ✅ |
| İstemci bağlı değilken mesajları biriktirme | ✅ |
| Bildirimden hızlı cevap yazma | ✅ |
| Konuşma bazlı gruplanmış mesaj listesi | ✅ |
| Çağrı geçmişi ve cevapsız çağrı bildirimi | ✅ |
| Sunucu telefonun pil ve sinyal durumu | ✅ |
| Rehber senkronizasyonu ve kişi seçici | ✅ |
| Aynı WiFi ağı üzerinden çalışma (hotspot gerekmez) | ✅ |
| Hotspot kapalıyken Bluetooth'a düşme | ✅ |
| mDNS ile sunucuyu otomatik bulma | ✅ |
| Ayarlardan sunucu/istemci rolünü değiştirme | ✅ |
| Cihazın kendi bildirim ve zil seslerini kullanma | ✅ |
| Aynı anda birden fazla istemci | ✅ |
| Çağrı sesini aktarma | ❌ [neden](#ne-yapmaz-ve-neden) |
| Uzaktan çağrı cevaplama ve kapatma | ✅ |
| Uzaktan arama başlatma | ✅ |
| Çağrı sonucu: reddedildi / cevaplanmadı / süre (çağrı kaydından) | ✅ |
| Doğrulama kodu için bildirimde "Kopyala" düğmesi | ✅ |
| Çift SIM: olayda hat bilgisi, gönderme ve arama hattı seçimi | ✅ (tek SIM'le denendi) |
| Uygulamayı köprüden diğer telefona gönderip kurma | ✅ |
| USB'siz sorun raporu (iki telefonun günlüğü, numaralar maskeli) | ✅ |
| Bluetooth LE taşıyıcısı | 🧪 deneysel, varsayılan kapalı |
| USSD (bakiye, paket sorgusu) ikinci telefondan | ✅ tek adımlı kodlar |
| SIM'li telefon uyarıları: yeniden başladı, şarjdan çıkarıldı, pil azaldı | ✅ |
| Telefonu bul (bir dakika alarm sesiyle çalar, sessizdeyken de) | ✅ |
| Numara engelleme: çağrı çalmadan reddedilir, SMS'i iletilmez | ✅ arama tarama rolü gerekir |
| Konuşmayı SIM'li telefondan silme, Okundu'yu oraya da işleme | ✅ SMS yazma yetkisi gerekir |
| Zamanlanmış SMS (SIM'li telefon gönderir, ikinci telefon kapalı olabilir) | ✅ |
| SIM'li telefondaki seçili uygulamaların bildirimlerini aktarma | ✅ bildirim erişimi gerekir |
| Menzil dışındayken Telegram ya da ntfy'ye iletme | ✅ isteğe bağlı, varsayılan kapalı |
| Güncellemeyi geçici yerel WiFi'dan hızlı gönderme | ✅ (LG G7 → S24 Ultra, 41,8 MB 7,8 sn) |
| Shizuku'suz shell kurulumu (kendi adb bağlantısıyla izinleri verme) | ✅ [ayrıntı](#shell-kurulumu) |

Tipik kullanım: eski telefon cebinde, hotspot açık. Yeni telefon o hotspot'a bağlı.
Mesaj gelince yeni telefonda bildirim düşüyor, oradan cevap yazıyorsun. Çağrı gelince
kimin aradığını yeni telefonda görüyorsun, konuşmak için eski telefonu elden alıyorsun.

## Ne yapmaz ve neden

> **Güncel durum (31 Ara 2026).** SIM'li telefon Android 13+ ise ses artık
> deneysel olarak aktarılıyor (shell yetkisiyle, varsayılan kapalı); bkz.
> [cagri-sesi.md](cagri-sesi.md). Aşağıdakiler shell yetkisi olmayan normal
> bir uygulama ve Android 12 öncesi için hâlâ geçerli.

**Normal uygulama yetkisiyle çağrı sesini aktarmıyor.** Bu bir eksiklik değil,
Android'in mimari sınırı. Aynı soruyu tekrar sormamak için nedenini kayda
geçiriyorum.

**Gelen ses (downlink).** `AudioRecord` ile `MediaRecorder.AudioSource.VOICE_CALL`
kaynağından okumak gerekiyor. Bu kaynak `CAPTURE_AUDIO_OUTPUT` izni istiyor, o da
`signature|privileged` seviyesinde — normal APK alamıyor. Root ile sistem uygulaması
yapıp `/system/priv-app` altına koyarsan izni alabilirsin, ancak modern Qualcomm
cihazlarda çağrı sesi modem ile codec arasında donanım seviyesinde akıyor ve
`AudioFlinger` kayıt yoluna hiç uğramıyor. Çoğu cihazda sessizlik veya hata döner.

**Giden ses (uplink).** Daha kesin bir duvar: kullanıcı alanından çağrının uplink
yoluna ses enjekte etmenin hiçbir yolu yok. Audio HAL değiştirmek gerekir, yani
vendor veya kernel seviyesinde iş. Cihaza özel ve her güncellemede kırılır.

> **Düzeltme (Aralık 2026).** Yukarıdaki iki paragraf rootsuz bir uygulama için
> doğru, root için fazla kesin. Açık kaynak [TosbiSim](https://github.com/Mert-Eren-Karabulut/tosbisim)
> root'lu Qualcomm cihazlarda sesi AudioFlinger'a hiç uğramadan ALSA mikser
> yolundan alıyor: `MultiMedia1 Mixer VOC_REC_DL` ile karşı tarafın sesini
> kaydediyor, `Incall_Music Audio Mixer` ile çağrıya ses veriyor; HAL
> değişmiyor. Bu yol bootloader'ı açılabilen, Android 11+ bir SIM'li telefon
> istiyor. LG G7 ikisini de karşılamıyor (LG kilit açmayı 2021'de kapattı,
> stok yazılım Android 10). Rootsuz yol için bkz. [cagri-sesi.md](cagri-sesi.md)
> (Android 13+ ve shell yetkisi; Shizuku artık gerekmiyor, bkz. [Shell kurulumu](#shell-kurulumu)).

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
│      │                  │  TCP :8765   │      ▼                  │
│      ▼                  │◄────────────►│  Notif + Compose UI     │
│  Bus (broadcast)        │  veya RFCOMM │                         │
│      │                  │    JSONL     │  otomatik reconnect     │
│      ▼                  │              │                         │
│  ServerService          │              │                         │
│  ServerSocket           │              │                         │
└─────────────────────────┘              └─────────────────────────┘
      hotspot ──────────────────────────────────► bağlı
      (kapalıysa eşleşmiş Bluetooth cihazı üzerinden RFCOMM)
```

**Rol seçimi** ilk açılışta yapılır ve `SharedPreferences`'a yazılır.
Aynı APK her iki cihaza kurulur.

**Bus** bağlı istemcileri tutar. `BroadcastReceiver`'lar bir olay yakaladığında
`Bus.push()` çağırır; olay önce **journal**'a yazılır, sonra doğrulanmış
istemcilere JSON olarak gider. Yazma hatası veren istemci listeden düşer.
Doğrulanmamış soketler hiçbir olay görmez.

**Journal** sunucudan çıkan olayların diskteki JSONL günlüğü
(`filesDir/journal.jsonl`, son 500 kayıt). Her olaya artan bir `seq` basar.
İstemci bağlı değilken gelen SMS ve çağrılar burada bekler; istemci
bağlandığında `resume` ile kaldığı yerden devam eder. Sunucu süreci ölse bile
kayıt kaybolmaz.

**ClientService** sonsuz döngüde bağlanmayı dener, kopunca 3 saniye bekleyip
tekrar dener; anahtar reddedilmişse 15 saniye bekler. Bağlandığında önce
`resume` ile birikenleri, sonra `sync` ile son 3 günün SMS geçmişini, `threads`
ile her konuşmanın en yeni mesajını çeker. Bir konuşmanın daha eskisi açılınca
`history` ile 50'şer iner. En son işlediği `seq` değerini `SharedPreferences`'a
yazar.

**Taşıyıcı** iki seçenekli: TCP ve Bluetooth RFCOMM. Protokol (el sıkışma dahil)
taşıyıcıdan bağımsız — ikisi de `Link` arayüzünü konuşur, aynı JSONL akar.
Sunucu her iki dinleyiciyi de aynı anda açık tutar.

**Sıralama pil tüketimine göre**, en ucuzdan pahalıya:

| Yol | Radyo maliyeti | Notlar |
|---|---|---|
| Bluetooth RFCOMM | en düşük | menzil ~10 m, bant genişliği düşük |
| Aynı WiFi ağı | orta | iki cihaz da mevcut bir ağa bağlı |
| Sunucunun hotspot'u | en yüksek | SoftAP sürekli açık radyo demek |

İstemci önce Bluetooth dener, sonra TCP'ye geçer. Ama Bluetooth menzili kısa:
telefonlar ayrı odadaysa her turda eşleşmiş cihaz başına saniyeler harcamanın
anlamı yok, o yüzden **üst üste üç başarısızlıktan sonra Bluetooth beş dakika
atlanır** ve WiFi öne geçer. Ayarlardan hem Bluetooth tamamen kapatılabilir hem
de sıra ("Önce Bluetooth") değiştirilebilir.

Bluetooth yolu **tarama yapmaz**, yalnızca daha önce eşleştirilmiş cihazları
dener — ama hepsini değil. Eşleşmiş listede kulaklık, araç kiti, bilgisayar da
olur ve hiçbiri sunucu olamaz; bağlanamayan her cihaz RFCOMM'da on saniyeye
yakın bekletir. O yüzden aday yalnızca **en son çalışan adres, SDP önbelleğinde
MNotify hizmeti görünenler ve telefon sınıfındaki cihazlar**. En son çalışan
adres başa alınır ve `SharedPreferences`'a yazılır.

Bağlanmadan önce `cancelDiscovery()` çağrılmıyor: API 31 ve sonrasında o çağrı
`BLUETOOTH_SCAN` istiyor, uygulama tarama yapmadığı için o izin yok ve çağrı
`SecurityException` fırlatıp her adayı daha `connect()` denenmeden eliyordu.
Bluetooth'un "hiç bağlanmaması"nın sebebi buydu.

**WiFi'dan Bluetooth'a yükseltme.** "Önce Bluetooth" yalnızca bağlanma anında
geçerli olsa, o anda menzil dışında kalan sunucu sonradan yaklaşsa da istemci
WiFi'da kalırdı — bağlantı kopana kadar, belki günlerce. Bu yüzden WiFi
üzerinden bağlıyken **beş dakikada bir Bluetooth yeniden denenir**; tutarsa
WiFi soketi kapatılır ve oturum Bluetooth üzerinden devam eder. "Önce
Bluetooth" kapalıysa bu deneme yapılmaz.

**Hotspot artık zorunlu değil.** İki cihaz aynı WiFi ağındaysa o yeterli;
sunucunun adresi QR ile gelir. Adres bayatlarsa (DHCP yenilemesi, ağ değişimi)
istemci **mDNS** ile sunucuyu yeniden bulur ve kaydı günceller. Denenen adres
sırası: **elle girilen adres → öğrenilen adres → mDNS keşfi → ağ geçidi →
`192.168.43.1`**. Keşif tahminlerden önce geliyor çünkü ilan sunucunun
kendisinden çıkıyor; ağ geçidi ve `192.168.43.1` yalnızca hotspot senaryosu
için son çare.

QR ve mDNS sonuçları *öğrenilen adres* alanına yazılır, kullanıcının elle
girdiği alana değil. Önceden ikisi aynı yere yazılıyordu ve sunucunun IP'si
DHCP ile değişince bayat adres listede kalıcı olarak birinci sırada kalıyordu.

**WiFi kilidi koşullu.** `WIFI_MODE_FULL_HIGH_PERF` WiFi güç tasarrufunu
kapattığı için sürekli tutmak pahalı. Kilit yalnızca TCP üzerinden bağlı bir
istemci varken alınır; Bluetooth istemcisi veya hiç istemci yokken bırakılır.

**Sunucu IP'si** hotspot'un varsayılan ağ geçidinden otomatik bulunur
(`ConnectivityManager.getLinkProperties`). Bulamazsa `192.168.43.1` denenir.
`Prefs.setHost()` ile sabitlenebilir.

**Ayakta kalma:** her iki servis de foreground service olarak çalışır ve
`PARTIAL_WAKE_LOCK` alır. İstemci ayrıca bir **WiFi kilidi** tutar —
`PARTIAL_WAKE_LOCK` yalnızca CPU'yu ayakta tutuyor, radyoyu tutmuyor.

**Ölü bağlantı tespiti.** El sıkışmadan sonra okumanın zaman aşımı olmadığında,
WiFi uykuya dalıp soket yarı açık kaldığında `readLine()` sonsuza kadar
blokluyordu: servis kendini hâlâ bağlı sanıyor, olay gelmiyor ve yeniden
bağlanma hiç tetiklenmiyordu. TCP keepalive varsayılanı saatler sürdüğü için
kurtarmıyor. İstemci artık 45 saniyelik boşta kalma zaman aşımı uyguluyor
(sunucunun 20 saniyelik nabzının iki katı); süre dolarsa bağlantı ölü sayılıp
yeniden kuruluyor. Bu arada kaçan olaylar kaybolmaz, `resume` ile gelir. Sunucu ayrıca `WIFI_MODE_FULL_HIGH_PERF` kilidi tutar
ve 20 saniyede bir `status` göndererek soketin ölmesini engeller. Bu mesaj aynı
zamanda sunucu telefonun pil seviyesini ve sinyal gücünü taşır; istemci bunu
bildirim satırında ve arayüzde gösterir.

## Bildirimler

Ekran kapalıyken sessiz bir bildirim görünmez olduğu için sesler açıkça
tanımlanıyor ve cihazın kendi ayarları kullanılıyor:

| Kanal | Önem | Ses | Kullanım |
|---|---|---|---|
| `mn_bg` | MIN | yok | servisi ayakta tutan kalıcı bildirim |
| `mn_sms` | HIGH | cihazın **bildirim sesi** | gelen SMS |
| `mn_call` | HIGH | cihazın **zil sesi** | çalan çağrı |
| `mn_call_on` | LOW | yok | süren çağrı |
| `mn_phone` | DEFAULT | cihazın bildirim sesi | SIM'li telefon uyarıları, USSD cevabı, shell eşleşme kodu |
| `mn_app` | HIGH | cihazın bildirim sesi | SIM'li telefondan aktarılan uygulama bildirimleri (kilit ekranında gizli) |
| `mn_ring` | LOW | yok | SIM'li telefonda "Telefon çalıyor", Durdur düğmesiyle (sesi çalar kendisi veriyor) |

Çalan çağrı ve süren çağrı **ayrı bildirim kimlikleri** kullanıyor. Önce
aynı kimlik sessiz kanala güncelleniyordu; Samsung'da bu, çalmakta olan zili
kesmiyor ve görüşme boyunca zil çalmaya devam ediyordu. Çağrı cevaplanınca
(OFFHOOK) zil bildirimi iptal ediliyor — ses ancak böyle kesiliyor — ve süren
çağrı sessiz kanalda yeni bildirim olarak açılıyor. Yanıtla'ya basıldığı anda
da aynı şey yapılıyor ("Bağlanıyor"); sunucudan OFFHOOK gelmesini beklemek bir
iki saniye daha zil demekti. `setOnlyAlertOnce` ile aynı bildirimin tazelenmesi
uyarı üretmiyor.

Çağrı bildirimi `CallStyle` kullanıyor, yani sistem onu gerçek bir çağrı gibi
gösteriyor: kilit ekranında cevapla/reddet düğmeleriyle ve `USAGE_NOTIFICATION_RINGTONE`
ses akışıyla. Çalarken ayrıca **tam ekran niyeti** veriliyor; izin verilmemişse
sistem sessizce yüksek öncelikli bildirime düşürüyor.

Tam ekran niyeti `CallActivity`'ye gidiyor: `showWhenLocked` + `turnScreenOn`
ile kilidin üstünde açılan, ekranı yakan, cevapla/reddet düğmeli çağrı ekranı.
Önce `MainActivity`'ye gidiyordu ve etkinlik kilidin arkasında açılıyordu —
ekran karanlık kalıyor, kullanıcı zili duyup hiçbir şey görmüyordu. Ekran
kimliği canlı okuyor (RINGING önce numarasız geliyor) ve çağrı başka yerden
cevaplanınca ya da bitince kendini kapatıyor. Android 14+ tam ekran bildirimi
ayrı bir özel erişim olarak yönetiyor; kapalıysa uygulama pil muafiyetinden
sonraki açılışta sistem ayar sayfasını açıyor.

Kanal ayarları oluşturulduktan sonra değiştirilemediği için ses eklenirken kanal
kimlikleri `_v2` ile yenilendi, eskiler siliniyor.

Mesaj bildirimi `MessagingStyle` ile son sekiz mesajı birlikte gösteriyor ve
`RemoteInput` ile içinden cevap yazılabiliyor.

**Kuyruktan gelen olaylar ve bildirim.** Canlı olay her zaman bildirim açar.
Kuyruktan (`replay`) gelen olay yalnızca **30 dakikadan yeniyse** açar: bağlantı
sessizce ölüp istemci bunu fark edene kadar gelen mesaj ya da cevapsız çağrı
böylece kaçmıyor, ama bir haftalık geçmişle yeniden eşleşince bildirim yağmuru
da olmuyor. Kuyruktan gelen bir çağrı için zil hiç çalmaz — bitmiş bir çağrıya
zil çalmanın anlamı yok — yalnızca cevapsız çağrı bildirimi düşer. Kuyruktan
gelen `IDLE` ise açık çağrı kalmadıysa asılı çağrı bildirimini kaldırır;
kuyruk bildirim açmaz ama kapatabilir.

**Okundu.** Mesaj bildiriminde Cevapla'nın yanında Okundu düğmesi var:
konuşmayı okunmuş sayar, bildirimi kaldırır ve sunucuya `mark_read` yollar.
Sunucunun SMS yazma yetkisi varsa o numaranın okunmamış mesajlarını kendi
SMS veritabanında da okundu yapar; yoksa komut yok sayılır. Yetki iki yoldan
gelir: varsayılan SMS uygulaması olmak ya da shell kurulumunun verdiği
`WRITE_SMS` app-op'u (`appops set com.mtlive.mnotify WRITE_SMS allow`).
İkincisinde varsayılan uygulama değişmez; konuşma ekranının menüsündeki
**Konuşmayı sil** de aynı yetkiyle SIM'li telefondaki mesajları siler.

**Varsayılan SMS uygulaması (isteğe bağlı).** Ayarlardan MNotify varsayılan
SMS uygulaması seçilebilir (`RoleManager.ROLE_SMS`). Bunun için gereken
bileşenler manifestte: `SMS_DELIVER` ve `WAP_PUSH_DELIVER` alıcıları,
`RESPOND_VIA_MESSAGE` servisi ve `SENDTO` niyeti. Varsayılanken sistem
mesajları kendisi kaydetmediği için gelen ve giden SMS'i uygulama yazar;
`SMS_RECEIVED` alıcısı o durumda susar, yoksa mesaj istemciye iki kez
giderdi. **MMS ve grup mesajı desteği yok**: varsayılanken gelen MMS kaybolur.

**Rehber iki telefonun birleşimi.** Numara SIM'li telefonda kayıtlı değilse
olay isimsiz gelir; istemci kendi rehberini de okur ve ikisini numaraya göre
birleştirir. Çakışmada SIM'li telefondaki isim geçerlidir; yalnızca bu
telefonda kayıtlı olanlar kişi seçicide işaretlidir.

## Arayüz

Material 3. Android 12+ cihazlarda sistem duvar kağıdından türetilen dinamik
renkler, altında uygulama ikonunun turkuazına dayanan açık/koyu tema.

- Üç sekme: **Mesajlar**, **Çağrılar** ve **Araçlar**; cevapsız çağrı sayısı sekmede
- Araçlar sekmesi SIM'li telefonun sunduğu araçları gösterir (sunucu `status`
  içinde `caps` ile ne bildiriyorsa; eski sunucuda yalnızca durum kartı kalır): durum ve
  son uyarılar, Telefonu bul, USSD, engellenen numaralar, zamanlanmış mesajlar,
  uygulama bildirimleri, Telegram/ntfy iletimi, SIM'li telefonda shell kurulumu.
  Bir araç yetki istiyorsa (`flags`'te yoksa) kartı bunu ve nasıl verileceğini söyler
- Konuşma ekranı: yazı alanı boşken arama, doluyken **zamanla** düğmesi
  (tarih ve saat seçilir); bekleyen zamanlanmış mesajlar yazı alanının üstünde.
  Üç nokta menüsünde **Engelle** ve **Konuşmayı sil**
- Numara alanı tuş takımı açıyor, isim **T9 ile** aranıyor: `24638` → Ahmet.
  Türkçe harf dağılımı (ç 2'de, ğ ve ı/i 4'te, ö 6'da, ş 7'de, ü 8'de), her
  kelime ayrı eşleşiyor, yani soyadın tuşlarından da bulunabiliyor
- Konuşma listesi: baş harf avatarı, son mesaj, tarih/saat
- Çağrı listesi: gelen / cevapsız / giden ayrımı, tek dokunuşla geri arama.
  Cevapsız rozeti sekmeye bakılınca sıfırlanır; her arayanın cevapsız çağrısı
  ayrı bildirim alır
- Konuşma: hizalanmış mesaj balonları
- Bağlantı durumu: yeşil/kırmızı şerit, sunucunun pili ve sinyali
- Sunucu ekranı: anahtar (tek aralıklı yazı tipi) ve kare kod
- Ayarlar: **rol buradan değiştirilebilir** (sunucu ⇄ istemci); gösterilen
  alanlar role göre değişir ve her iki rol de ayarlara girebilir

## Protokol

Port **8765**, TCP, UTF-8, satır başına bir JSON nesnesi (JSONL).
Her mesajda `t` (tip) ve `ts` (unix milisaniye) alanı bulunur.

### El sıkışma

Bağlantı kurulur kurulmaz sunucu bir nonce yollar, istemci bunu paylaşılan
anahtarla HMAC-SHA256 ile imzalar. **Anahtarın kendisi ağdan geçmez.**

```json
S→C  {"t":"hello", "v":2, "nonce":"<base64 18 bayt>"}
C→S  {"t":"auth",  "v":2, "name":"SM-S921B", "mac":"<base64 HMAC-SHA256(anahtar, nonce)>", "app":"<APK SHA-256>"}
S→C  {"t":"ready", "seq":142, "app":"<APK SHA-256>", "ver":"1.0"}
```

Yeni istemci `auth` içine `"caps":["fast"]` ekler: hızlı aktarımı (geçici
yerel WiFi) bildiğini söyler; sunucu yalnızca bunu görünce o yolu önerir.

`app` iki tarafın kurulu APK'sının SHA-256'sı. `versionCode` her derlemede
aynı kaldığı için sürüm kimliği bu; ayarlardaki **Sürüm** bölümü iki telefonun
aynı derlemede olup olmadığını buradan gösteriyor. Alan eski sürümlerde yok ve
yok sayılıyor, yani bu ekleme protokol sürümünü (`v`) değiştirmedi.

İmza tutmazsa veya protokol sürümü uyuşmazsa sunucu bağlantıyı kapatır:

```json
S→C  {"t":"denied", "reason":"anahtar"}   // veya "surum"
```

Doğrulanmamış bir soket `Bus`'a hiç eklenmez, yani hiçbir olay göremez ve
gönderdiği komut işlenmez. El sıkışma 10 saniyede bitmezse soket düşer.

Aynı anda birden fazla istemci bağlanabilir; her biri kendi `seq` değerinden
devam eder, olaylar hepsine gider. `auth` içindeki `name` (cihaz modeli) sunucu
ekranında ve bildiriminde görünür.

Anahtar sunucu ilk açıldığında üretilir (8 karakter, karıştırılmayan alfabe:
`I`, `O`, `0`, `1` yok) ve sunucu ekranında hem yazıyla hem kare kod olarak
gösterilir. İstemci ya elle yazar ya da kodu okutur.

Kare kodun içeriği düz metin:

```
mnotify://pair?k=X9ZZ8N4S&h=192.168.1.113&p=8765
```

Anahtarın yanında sunucunun adresini ve portunu da taşıdığı için istemcinin ağ
geçidini tahmin etmesi gerekmiyor. Adres alanına yalnızca özel ağ adresleri
(10/8, 172.16/12, 192.168/16) yazılır; telefonda aynı anda açık olan mobil veri
arayüzlerinin adresi istemciye ulaşmaz. Tanınmayan bir kare kod sessizce kabul
edilmez, uyarı gösterilir.

### Olay mesajları

**Server → Client**

```json
{"t":"sms_in",  "seq":143, "from":"+90...", "name":"Ahmet", "body":"...", "sim":1}
{"t":"sms_out", "seq":144, "to":"+90...",   "body":"...", "sim":1}
{"t":"call",    "seq":145, "number":"+90...", "name":"Ahmet", "state":"RINGING", "sim":0}
{"t":"call_result", "seq":146, "number":"+90...", "name":"Ahmet", "date":0, "type":5, "dur":0, "sim":0}
{"t":"backlog", "items":[{"addr":"...","name":"...","body":"...","ts":0,"out":false,"sim":1}]}
{"t":"threads", "items":[ /* backlog biçiminde, konuşma başına en yeni mesaj */ ]}
{"t":"history", "addr":"+90...", "items":[ /* backlog biçiminde, yeniden eskiye */ ], "more":true}
{"t":"error",   "detail":"..."}
{"t":"status",  "batt":72, "charging":true, "signal":3, "call":0,
                "caps":["ussd","ring","block","del","sched","apps","fwd","fast","shell","events"],
                "flags":["smsw","screen","nacc","adb","fastok"], "boot":1798124991307}
{"t":"contacts","items":[{"n":"Ahmet Yılmaz","p":"+90..."}]}
{"t":"sims",    "items":[{"slot":0,"label":"Turkcell"},{"slot":1,"label":"İş"}]}
```

`sim` 0'dan başlayan SIM yuvası ve **yalnızca çift SIM'de** gönderiliyor; tek
SIM'de hiçbir olayda yok. `sims` el sıkışmadan hemen sonra ve SIM takılıp
çıkarıldığında gider; istemci iki hat görünce konuşma ekranında hat seçici
açar. Gelen çağrının hattı `PHONE_STATE` yayınından her zaman okunamıyor
(Telecom'un genel yayını abonelik taşımıyor); sunucu hat başına çağrı
durumu dinleyicisi kurup son çalan hattı oradan alıyor, kesin değeri sonra
çağrı kaydı veriyor.

`call_result` SIM'li telefonun çağrı kaydından (`CallLog.Calls`) gelir: `type`
Android'in kayıt türü (1 gelen, 2 giden, 3 cevapsız, 4 sesli mesaj, 5
reddedildi, 6 engellendi, 7 başka cihazda cevaplandı), `dur` saniye. Durum
olayları reddedilen ile cevapsız kalanı ayırt edemiyor — ikisi de `RINGING`
sonra `IDLE`. İstemci kaydı eşleşen çağrıya uygular: cevapsız sanılıp
reddedildiği anlaşılan çağrının bildirimi kalkar, süre ve "Cevaplanmadı"
notu listeye düşer. Sunucu ilk açılışta mevcut kaydı geçmiş sayar, istemciye
yağdırmaz.

**Bilinmeyen:** karşı tarafın çaldığı an (alerting) ve meşgul. İkisi de
`READ_PRECISE_PHONE_STATE` istiyor, o da ayrıcalıklı; giden çağrının
cevaplanmadığı ancak çağrı bitince (`dur` 0) anlaşılıyor.

`state` değerleri: `RINGING`, `OFFHOOK`, `DIALING`, `IDLE`. `DIALING` yalnızca
sunucu istemci adına aradığında gönderilir; SIM'li telefonun kendisinden
yapılan giden çağrı için `PHONE_STATE` doğrudan `OFFHOOK` yayınlar. İstemci
`RINGING`/`DIALING` görmeden gelen `OFFHOOK`'u giden çağrı olarak açar, yoksa
bu çağrılar listeye hiç girmiyordu.

Kalıcı olayların (`sms_in`, `sms_out`, `call`, `call_result`) artan bir `seq`
alanı vardır. `backlog`, `threads`, `history`, `status` ve `sims` anlıktır,
`seq` taşımaz.

`status` aynı zamanda nabız görevi görüyor: 20 saniyede bir gidiyor ve soketin
ölmesini engelliyor. Eski `ping` mesajının yerini aldı — bilgi taşıdığı için
daha faydalı bir keepalive. `signal` değeri `SignalStrength.getLevel()` (0-4),
izin yoksa veya SIM takılı değilse `-1` gelir ve istemci alanı gizler.

`call` sunucu telefonun o anki çağrı durumu (`TelephonyManager.getCallState`:
0 boşta, 1 çalıyor, 2 görüşmede). İstemci bir `IDLE` olayını kaçırmışsa —
bağlantı tam o anda koptu ya da sunucu yeniden kuruldu — süren çağrı sanmaya
devam ediyor ve çağrı bildirimi asılı kalıyordu. Nabız `0` diyorsa istemci
açık görünen çağrıyı sonuçlandırır (cevapsızsa bildirimini açar) ve çağrı
bildirimini kaldırır. Çağrı başlangıcından 3 saniyeden yeni bir nabız bunu
yapmaz: nabız çağrıdan hemen önce hesaplanıp ondan sonra ulaşmış olabilir.

**Client → Server**

```json
{"t":"send_sms",    "to":"+90...", "body":"...", "sim":1}
{"t":"call_answer"}
{"t":"call_hangup"}
{"t":"call_dial",   "number":"+90...", "sim":0}
{"t":"resume",      "since":142}
{"t":"sync",        "since":1735689600000}
{"t":"contacts_sync"}
{"t":"threads",     "limit":100}
{"t":"history",     "addr":"+90...", "before":1735689600000, "limit":50}
```

`sim` verilmezse ya da tek SIM varsa telefon kendi varsayılan hattını kullanır.
Arama hattı Android 11+ sunucuda `TelephonyManager.getSubscriptionId(handle)`
ile, Android 10'da SIM hesaplarının yuva sırasıyla eşleniyor; sayılar
tutmazsa hat zorlanmıyor.

**İki yönlü** (her iki taraf da gönderebilir)

```json
{"t":"apk_offer", "sha":"<64 hex>", "size":28415744, "ver":"1.0"}
{"t":"apk_want",  "sha":"...", "ok":true}                 // ya da "ok":false, "why":"..."
{"t":"apk_chunk", "sha":"...", "off":0, "d":"<base64 48 KB>"}
{"t":"apk_end",   "sha":"...", "size":28415744}
{"t":"apk_state", "stage":"installing", "detail":"Kuruluyor"}  // received/confirm/done/failed
{"t":"diag_req"}
{"t":"diag",      "text":"<ayıklanmış rapor>"}
```

`apk_*` uygulamanın kendisini diğer telefona aktarır (bkz.
[Güncellemeyi köprüden gönderme](#güncellemeyi-köprüden-gönderme)); günlüğe
yazılmaz. `diag_req` karşı telefonun sorun raporunu ister.

Sunucu ayrıca `_mnotify._tcp` mDNS servisini ilan eder; aynı ağdaki istemci
adres tahmin etmeden onu bulabilir.

Kuyruk oynatmasında gönderilen olaylar `"replay": true` taşır. İstemci canlı
bir çağrıyı saatler öncesinin kaydından ancak böyle ayırt edebiliyor: önceden
bu ayrım olayın zaman damgasıyla tahmin ediliyordu ve iki telefon arasındaki
bir dakikalık saat farkı bile hayalet zil çaldırmaya ya da gerçek bildirimi
yutmaya yetiyordu.

`resume` bağlı olunmayan sürede biriken olayları kaldığı yerden ister,
`sync` ise sunucunun SMS veritabanından geçmişi çeker. İkisi farklı kaynak.
`contacts_sync` rehberi çeker (en fazla 2000 kayıt, tek mesajda).

`sync` yalnızca son birkaç günü getiriyor (Ayarlar → Geçmiş, varsayılan 3);
eskisini her bağlantıda taşımak Bluetooth'ta yavaş olurdu. Onun yerine
`threads` her konuşmanın en yeni mesajını verir (en yeni 100 konuşma), böylece
haftalardır yazışılmamış kişiler de listede görünür. Konuşma açılıp başına
gelinince istemci `history` ile `before` (elindeki en eski mesajın zamanı)
öncesini ister; sunucu konuşmayı istemci gibi numaranın son 9 hanesiyle bulur
(+90 ve 0 ile iki ayrı thread'e düşmüş yazışma birleşir), `more` daha eskisi
kaldı mı der. Taslaklar hiçbir sorguda gelmez; gönderilemeyen ve kuyruktaki
giden mesajlar giden sayılır. Eski sunucu bu iki komutu tanımadığı için yok
sayar; istemci kimlik bildirmeyen sunucuya `history` göndermez.

İstemci bağlandığında `resume`, `sync`, `contacts_sync`, `threads` sırasıyla
gönderir. Rehber istemcide bellekte tutulur, her bağlantıda tazelenir; kalıcı
kayıt SIM'li telefonun kendi rehberidir. Giden mesajlarda sunucu isim
göndermediği için isim bu kopyadan çözülür.

### Araç mesajları

Araçlar sekmesinin mesajları. Hepsi isteğe bağlı; protokol sürümü (`v`)
değişmedi, eski taraf tanımadığını yok sayar. Sunucu ne sunduğunu `status`
içinde `caps` ile, o an hangi yetkiye sahip olduğunu `flags` ile bildirir:

| `flags` | Anlamı |
|---|---|
| `smsw` | SMS veritabanına yazabiliyor (varsayılan SMS uygulaması ya da `WRITE_SMS` app-op) |
| `screen` | arama tarama rolü onda (engelleme çağrıda da çalışır) |
| `nacc` | bildirim erişimi var (uygulama bildirimleri) |
| `adb` | kendi adb bağlantısı açık |
| `fastok` | yerel WiFi açabilir (konum izni ve konum açık) |
| `ring` | şu an çalıyor |

`boot` telefonun açıldığı an (unix ms); istemci "son açılış"ı buradan gösterir.

**Server → Client**

```json
{"t":"phone_event",  "seq":150, "kind":"boot", "at":1798124991307, "batt":64}   // "unplug", "low"
{"t":"app_notif",    "seq":151, "p":"com.banka", "app":"Banka", "title":"...", "text":"..."}
{"t":"ussd_result",  "code":"*123#", "ok":true, "text":"...", "sim":0}
{"t":"ring_state",   "on":true}
{"t":"blocked",      "items":[{"n":"+90...","name":"..."}], "role":true}
{"t":"scheduled",    "items":[{"id":"<uuid>","to":"+90...","body":"...","at":0,"sim":-1,"name":"..."}]}
{"t":"apps",         "access":true, "items":[{"p":"com.banka","l":"Banka","on":true}]}
{"t":"fwd",          "on":true, "mode":"away", "calls":true, "apps":false, "tgChat":"...",
                     "tgToken":"…1234", "ntfyUrl":"https://ntfy.sh", "ntfyTopic":"...", "ntfyToken":""}
{"t":"fwd_result",   "ok":true, "detail":"Gönderildi"}                    // sohbet bulununca "chat":"<id>"
{"t":"sms_deleted",  "addr":"+90...", "n":12, "ok":true, "why":""}
{"t":"fast_ap",      "ssid":"AndroidShare_4255", "pass":"..."}
{"t":"fast_err",     "why":"..."}
{"t":"shell_result", "text":"✓ SMS yazma\n✓ Arama tarama rolü\n..."}
```

`phone_event` ve `app_notif` kalıcı (`seq` taşır, kuyruğa yazılır): istemci o an
bağlı değilse bağlanınca alır, bildirimi yalnızca tazeyse açar. Diğerleri
anlık; listeler (`blocked`, `scheduled`, `apps`, `fwd`) el sıkışmadan hemen
sonra ve her değişiklikte tamamıyla gider. `fwd` anahtarları yalnızca son
dört haneyle taşır; istemci anahtarı bir daha göremez.

**Client → Server**

```json
{"t":"ussd",           "code":"*123#", "sim":0}
{"t":"ring",           "on":true}
{"t":"block",          "number":"+90...", "on":true}
{"t":"sms_delete",     "addr":"+90..."}
{"t":"sms_schedule",   "id":"<uuid>", "to":"+90...", "body":"...", "at":1798200000000, "sim":0}
{"t":"sms_unschedule", "id":"<uuid>"}
{"t":"app_fwd",        "p":"com.banka", "on":true}
{"t":"fwd_set",        "on":true, "mode":"away", "calls":true, "apps":false, "tgToken":"", "tgChat":"...",
                       "ntfyUrl":"https://ntfy.sh", "ntfyTopic":"...", "ntfyToken":"", "clear":["tgToken"]}
{"t":"fwd_test"}
{"t":"fwd_find_chat",  "token":"<bot anahtarı>"}
{"t":"fast_req"}
{"t":"fast_done",      "failed":false}
{"t":"shell_setup"}
{"t":"audio_start",    "salt":"<base64>", "test":false}
{"t":"audio_stop"}
```

Çağrı sesi (`caps` içinde `audio`: Android 13+; `flags` içinde `audio`: köprü
açık). Sunucu `audio_state` ile cevap verir: `s` = `starting` (yanında kendi
`salt`'ı), `on` (`cap`/`inj`: hangi yön açıldı), `off` (`why`). Sonra iki yönde
de saniyede 25 kez `{"t":"af","d":"<base64>"}` gider: 4 bayt sayaç + AES-256-GCM
ile şifreli 40 ms ADPCM (16 kHz mono). Anahtar
`HMAC-SHA256(eşleşme anahtarı, "mnotify-ses|istemci salt|sunucu salt")`; nonce
yön baytı ve sayaçtan. Günlüğe yazılmaz, kuyruğa girmez.

`fwd_set` içinde boş gelen anahtar eskisini korur, `clear` listesindekiler
silinir. `fwd_find_chat` bota en son yazılan sohbetin kimliğini bulur.
`shell_setup` SIM'li telefonda yalnızca sabit kurulum komutlarını çalıştırır;
ağdan shell komutu gönderilemez (bkz. [Shell kurulumu](#shell-kurulumu)).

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
git clone https://github.com/mucahittopal/mnotify-android.git
cd mnotify-android/mnotify
```

Android Studio ile: **Open** → `mnotify` klasörünü seç → Sync → **Build > Build APK(s)**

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

### Test

Birim testleri `Auth`, `Pairing`, `Chats`, `Directory`, `Calls`, `Otp`,
`Scrub` ve araçların saf kurallarını (`ToolRulesTest`) kapsıyor — hepsi saf
Kotlin, Android bağımlılığı yok (JSON için test bağımlılığı olarak `org.json`).

```bash
./gradlew test
```

103 test. Araçlar için: USSD kodu doğrulama, iletim metinleri ve anahtar
maskeleme, zamanlanmış SMS'in kuralları (geçmiş zaman, sınır, sıradaki),
engelleme eşlemesi, eşleşme kodu ayrıştırma, düşük pil uyarısının bir kez
çıkıp şarjla sıfırlanması. Öncekiler: anahtar normalizasyonu ve HMAC imzalama, QR yükü, numara eşleştirme
(`+905321234567` ile `05321234567` aynı konuşma), `resume`/`sync` çakışmasında
tekrar eleme, konuşma sıralaması, rehberden isim çözme ve arama, çağrı
sınıflandırma ve çağrı kaydı sonucunun eşlenmesi, doğrulama kodu bulma
(tutar, sipariş numarası, tarih ve saat yanlış pozitif sayılmıyor), rapordaki
numara/e-posta/IP/anahtar maskeleme.

> Windows'ta `PATH` içinde tırnak veya bozuk girdi varsa Gradle test worker'ı
> "Could not find or load main class" ile düşer. Derleme etkilenmez, yalnızca
> test görevi. `PATH`'i düzeltmek çözer.

### Yükleme

Aynı APK iki telefona da kurulur.

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**Eski telefon (SERVER)** — uygulamayı aç, "Eski telefon (SIM var)" seç.
Ekranda 8 karakterlik bir **eşleşme anahtarı** görünecek; bunu not al.

```bash
PKG=com.mtlive.mnotify
for P in RECEIVE_SMS READ_SMS SEND_SMS READ_PHONE_STATE READ_CALL_LOG \n         READ_CONTACTS ANSWER_PHONE_CALLS CALL_PHONE; do
  adb shell pm grant $PKG android.permission.$P
done
adb shell dumpsys deviceidle whitelist +$PKG
adb shell cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow
adb shell settings put global soft_ap_timeout_enabled 0
```

Hotspot'u aç ve açık bırak.

**Yeni telefon (CLIENT)** — hotspot'a bağlan, uygulamayı aç,
"İkinci telefon (SIM yok)" seç, sonra **QR okut** ile eski telefondaki kare kodu
tara (ya da anahtarı elle yaz). Anahtar tutmazsa sunucu bağlantıyı kapatır ve
istemci "Anahtar hatali" yazar.

```bash
PKG=com.mtlive.mnotify
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
adb shell dumpsys deviceidle whitelist +$PKG
adb shell cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow
```

Rolü sıfırlamak için uygulama verisini temizle:

```bash
adb shell pm clear com.mtlive.mnotify
```

### Güncellemeyi köprüden gönderme

Bilgisayarda tek USB yuvası varsa: yeni sürümü kabloyla bir telefona kur,
sonra o telefonda **Ayarlar → Sürüm → Bu sürümü diğer telefona gönder**.
APK 48 KB'lık parçalar halinde mevcut bağlantıdan gider (WiFi'da saniyeler,
klasik Bluetooth'ta birkaç dakika; BLE üzerinden gönderilmez).

Alan taraf boyutu, SHA-256'yı, paket adını ve imzayı kendisininkiyle
karşılaştırır, sonra `PackageInstaller` ile kurar:

- **Android 12+** (`UPDATE_PACKAGES_WITHOUT_USER_ACTION`): alan telefonda
  MNotify için "bilinmeyen uygulama yükleme" izni bir kez açıldıysa kendi
  güncellemesini **sormadan** kurar. İzin kapalıysa sistem onay ekranı açar.
  (Android 14 emülatörde ikisi de denendi.) Sürüm bölümünde bu izne giden
  düğme var.
- **Android 10** (LG G7): her seferinde sistem onay ekranı açılır.

Onay gerektiğinde uygulama ekrandaysa onay ekranı doğrudan, değilse
"Güncelleme hazır" bildirimiyle gelir.

**Hızlı aktarım.** APK ~40 MB; klasik Bluetooth'ta bu dakikalar demek.
Bluetooth'la bağlıyken ve ayarlarda **Hızlı aktarım** açıksa istemci önce
`fast_req` yollar: SIM'li telefon `LocalOnlyHotspot` ile geçici, internetsiz
bir WiFi ağı açar, adını ve şifresini kimliği doğrulanmış bağlantıdan verir
(`fast_ap`); ikinci telefon o ağa `WifiNetworkSpecifier` ile yalnızca bu
uygulama için katılır, oraya yeni bir oturum açar ve APK saniyeler içinde
gider. Bitince `fast_done` ile ağ kapanır, oturum Bluetooth'a döner. Ağ
açılamaz ya da katılınamazsa (`fast_err`; `"failed":true` ve sebebi `"why"`)
aktarım eski Bluetooth yoluyla sürer, sebep gönderenin durum satırına yazılır.
Android ikinci telefonda "bu ağa bağlansın mı" diye sorabilir. SIM'li telefonda
konum izni ve konumun açık olması (Android 8–12), ikinci telefonda yakındaki
cihazlar izni (Android 13+) gerekir; shell kurulumu bunları da verir, Ayarlar →
Sürüm'de izin yoksa ayrıca bir düğme çıkar. Gönderen süreyi ve hızı günlüğe ve
durum satırına yazar. LG G7'den S24 Ultra'ya (28 Ara 2026): 41,8 MB hızlı
WiFi'dan 7,8 sn (5,3 MB/sn), Bluetooth'tan ~345 sn (0,12 MB/sn); ağa geçiş ve
geri dönüş ~13 sn daha.

Güncelleme süreci öldürüyor; `MY_PACKAGE_REPLACED` servisi yeniden başlatır.
Gönderen taraf, karşı telefon yeni kimlikle bağlanınca "Diğer telefon
güncellendi" yazar. Farklı bilgisayarda (başka debug anahtarıyla) derlenmiş
APK reddedilir; sistem de zaten kurmaz.

### Sorun raporu

**Ayarlar → Sorun raporu → Raporu paylaş** bu telefonun ve bağlıysa
diğerinin raporunu tek `.txt` dosyasında paylaşım menüsüne verir. İçinde:
durum özeti (rol, taşıyıcı, izinler, pil muafiyeti, SIM'ler), uygulamanın
kendi tanı günlüğü (`filesDir/diag.log`, en çok 1500 satır; bağlantı
denemeleri, kopmalar, el sıkışma, çökmeler) ve logcat'teki uyarı/hata ile
çökme satırları. Uygulama logcat'te yalnızca kendi satırlarını görebiliyor.

Mesaj metni ve kişi adı günlüğe hiç yazılmıyor. Paylaşmadan önce rapor
ayıklanıyor: 9–15 haneli numaralar son iki hane dışında, e-postalar,
genel IP adresleri, Bluetooth adreslerinin ilk beş baytı ve eşleşme
anahtarı maskeleniyor.

### Shell kurulumu

Bazı araçlar normal uygulamanın kendine veremediği yetkiler istiyor. Bunları
Shizuku kurmadan vermek için uygulama telefonun **kendi adbd'sine** bir adb
istemcisi gibi bağlanıyor ([libadb-android](https://github.com/MuntashirAkon/libadb-android),
Tether ve EZcall'daki yol) ve shell kullanıcısı (uid 2000) olarak sabit bir
komut listesini çalıştırıyor:

| Komut | Rol | Ne açılıyor |
|---|---|---|
| `appops set <pkg> WRITE_SMS allow` | Server | Okundu ve konuşma silme, varsayılan SMS uygulaması olmadan |
| `cmd notification allow_listener <pkg>/<pkg>.NotifListener` | Server | Uygulama bildirimlerini aktarma |
| `cmd role add-role-holder android.app.role.CALL_SCREENING <pkg>` | Server | Engellenen numaranın çağrısını reddetme |
| `appops set <pkg> SCHEDULE_EXACT_ALARM allow` | Server, Android 12+ | Zamanlanmış SMS'in dakikasında gitmesi |
| `pm grant <pkg> NEARBY_WIFI_DEVICES` (13+) ya da konum izinleri | İkisi | Hızlı aktarım |
| `dumpsys deviceidle whitelist +<pkg>` | İkisi | Pil kısıtlamasından muafiyet |

Her adımın sonucu komut çıktısına değil Android'e sorularak doğrulanıyor
(`✓`/`✗`). Verilen yetkiler kalıcı; kurulum bir kez yeter. Ağdan shell komutu
gelmez: istemci SIM'li telefonda yalnızca bu listeyi tetikleyebilir
(`shell_setup`). Uygulamanın adb anahtarı ve sertifikası kendi veri
klasöründe (`adb_key.pk8`, `adb_cert.der`).

**Ayarlar → Shell yetkisi (Shizuku'suz)** iki yolu kendisi seçer:

- **Android 11+ (S24):** telefonda Geliştirici seçenekleri → Kablosuz hata
  ayıklama açılır. **Eşleş**'e basınca uygulama bir bildirim açar ve geliştirici
  ayarlarını gösterir; "Eşleme koduyla cihaz eşle"nin verdiği altı haneli kod
  bildirime yazılır (port mDNS ile bulunur). Sonra **Bağlan ve kur**. Eşleşme
  bir kez yapılır; sonraki bağlantılarda WiFi ve kablosuz hata ayıklamanın
  açık olması yeter.
- **Android 10 (LG G7):** kablosuz hata ayıklama yok. Telefon USB'yle
  bilgisayara takılıyken bir kez `adb tcpip 5555` çalıştırılır; uygulama
  `127.0.0.1:5555`'e bağlanır, ilk seferde telefonda "USB hata ayıklamaya
  izin ver" sorusu çıkar. **"Her zaman izin ver" işaretlenmeli**: LG'nin
  adbd'si onaydan sonra soruyu açan bağlantıyı hiç kabul etmiyor (onay
  "yetkilendirildi" diye günlüğe düşüyor, bağlantı asılı kalıyor). Uygulama
  o bağlantıyı beklemiyor, soru açmayan yeni bağlantılarla yokluyor; anahtar
  kaydolduysa onaydan 2–3 saniye sonra bağlanır. İşaretsiz onayda anahtar
  kaydolmadığı için bağlanamaz. **Telefon yeniden başlayınca tcpip modu
  kapanır**; yetkiler kalıcı olduğu için çoğu zaman tekrar gerekmez, gerekirse
  `adb tcpip 5555` yeniden çalıştırılır. LG G7'de denendi (25 Ara 2026): 6/6.

İstemcinin Araçlar sekmesindeki **SIM'li telefonda izinleri kur** düğmesi,
SIM'li telefonda bağlantı açıksa (ya da açılabiliyorsa) aynı listeyi oradan
çalıştırır ve sonucu gösterir.

**Yetki testi** düğmesi uygulamanın kendi kodunu shell kullanıcısıyla
`app_process` üstünden çalıştırır (`ShellMain probe`) ve çağrı sesi için
gereken izinlerin shell'de olup olmadığını yazar; bkz.
[cagri-sesi.md](cagri-sesi.md). Çağrı sesi köprüsü de aynı yolla başlar
(`ShellMain audio`) ve yalnızca Ayarlar'daki anahtar açıkken çalışır.

Kütüphane yüzünden APK büyüdü (27 MB → ~40 MB; BouncyCastle ve Conscrypt).
Yalnızca `arm64-v8a` ve `x86_64` kitaplıkları paketleniyor, 32-bit ARM
telefonlarda uygulama kurulmaz.

## İzinler

| İzin | Rol | Neden |
|---|---|---|
| `RECEIVE_SMS` | Server | Gelen SMS broadcast'ini yakalamak |
| `READ_SMS` | Server | Geçmiş senkronizasyonu (`backlog`) |
| `SEND_SMS` | Server | İstemciden gelen gönderme komutu |
| `READ_PHONE_STATE` | Server | Çağrı durumu değişimini dinlemek |
| `READ_CALL_LOG` | Server | **Android 9+ bu izin olmadan arayan numarayı boş döndürür** |
| `READ_CONTACTS` | Server | Numaradan isim çözmek |
| `ANSWER_PHONE_CALLS` | Server | Uzaktan çağrı cevaplama ve kapatma |
| `CALL_PHONE` | Server | Uzaktan arama başlatma (`placeCall`) |
| `BLUETOOTH_CONNECT` | İkisi | Hotspot kapalıyken RFCOMM yedeği (API 31+) |
| `BLUETOOTH_SCAN` (`neverForLocation`) | Client | Deneysel BLE: sunucu ilanını bulmak (API 31+) |
| `BLUETOOTH_ADVERTISE` | Server | Deneysel BLE: ilan yapmak (API 31+) |
| `REQUEST_INSTALL_PACKAGES` | İkisi | Diğer telefondan gelen güncellemeyi kurmak |
| `UPDATE_PACKAGES_WITHOUT_USER_ACTION` | İkisi | Android 12+ kendi güncellemesini sormadan kurmak |
| `INTERNET` | İkisi | TCP soket |
| `ACCESS_NETWORK_STATE` | Client | Ağ geçidi IP'sini bulmak |
| `WAKE_LOCK` | İkisi | Uykuda soketi ayakta tutmak |
| `FOREGROUND_SERVICE*` | İkisi | Arka planda öldürülmemek |
| `POST_NOTIFICATIONS` | Client | Android 13+ bildirim |
| `RECEIVE_BOOT_COMPLETED` | İkisi | Yeniden başlatmada otomatik açılış |
| `VIBRATE` | Server | Telefonu bul: titreşim |
| `ACCESS_FINE/COARSE_LOCATION` (en çok API 32) | İkisi | Hızlı aktarım: yerel WiFi açmak ve ona katılmak (Android 8–12) |
| `NEARBY_WIFI_DEVICES` (`neverForLocation`) | İkisi | Hızlı aktarım, Android 13+ |
| `RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, `FOREGROUND_SERVICE_MICROPHONE` | Client | Görüşme sesi bu telefondayken mikrofon; ilk kullanımda sorulur |
| `CHANGE_NETWORK_STATE` | Client | Hızlı aktarım: yerel WiFi'a katılma isteği (`requestNetwork`) |
| `SCHEDULE_EXACT_ALARM` | Server | Zamanlanmış SMS'in dakikasında gitmesi (yoksa birkaç dakika gecikebilir) |
| `BIND_SCREENING_SERVICE` (servis) | Server | `BlockService`: engellenen çağrıyı çalmadan reddetmek (arama tarama rolü) |
| `BIND_NOTIFICATION_LISTENER_SERVICE` (servis) | Server | `NotifListener`: seçili uygulamaların bildirimlerini okumak (bildirim erişimi) |

Son ikisi uygulamanın istediği değil, sistemin servise bağlanırken taşıdığı
izinler; asıl yetki rol ve bildirim erişimi, ikisi de SIM'li telefonun
Ayarlar → **SIM'li telefon yetkileri** bölümünden ya da shell kurulumuyla verilir.
USSD için ayrı izin yok, `CALL_PHONE` yetiyor.

## İzin akışı

Uygulama açılışında **eksik olan bütün izinler** isteniyor, rol ayrımı
yapılmadan. Rol ayarlardan değiştirilebildiği için role göre istemek, sunucuya
geçildiğinde izinlerin eksik kalmasına yol açıyordu. Zaten verilmiş izinler
listeden düşürülür, yani her açılışta diyalog çıkmaz.

Ardından **pil optimizasyonu muafiyeti** isteniyor; ekran kapalıyken bağlantının
ayakta kalması için izinler kadar önemli. Kullanıcı reddederse uygulama yine
çalışır, yalnızca sistem servisi daha agresif kısıtlayabilir.

## Bilinen sınırlar

- **Çağrı sesi aktarılmıyor.** Gerekçe yukarıda.
- **Giden mesaj sistem veritabanına yazılmıyor.** `Telephony.Sms.Sent` tablosuna
  insert için varsayılan SMS uygulaması olmak gerekiyor. Gönderilen mesaj
  yalnızca MNotify arayüzünde görünür, eski telefonun kendi mesaj uygulamasında
  görünmez.
- **MMS desteklenmiyor.** Sadece metin SMS.
- **Ekran kapalıyken bildirim gecikebilir.** Bağlantı sessizce ölürse fark
  edilmesi en kötü 45 saniye sürer; mesaj kaybolmaz ama bildirimi o kadar
  gecikebilir.
- **Aynı WiFi ağında router istemcileri ayırmamalı.** Bazı router'larda açık
  olan "AP isolation" ayarı cihazların birbirine erişmesini engeller; o durumda
  hotspot ya da Bluetooth kullanmak gerekir.
- **Bluetooth yedeği önceden eşleştirme istiyor.** Tarama yapılmıyor; iki cihaz
  Android ayarlarından birbiriyle eşleştirilmiş olmalı ve sunucu Bluetooth
  sınıfı olarak "telefon" görünmeli (tablet ya da başka sınıf bir cihaz ancak
  bir kez bağlandıktan sonra aday olur). RFCOMM bant genişliği WiFi'nin çok
  altında, büyük `backlog` ve rehber senkronu belirgin şekilde yavaş. Menzil de
  kısa.
- **Hotspot'u uygulama açamıyor, Bluetooth paylaşımını yalnızca açık
  tutabiliyor.** Hotspot `TETHER_PRIVILEGED`, karşı cihazı PAN'a bağlamak
  `BLUETOOTH_PRIVILEGED` ister; ikisi de sistem izni. Hotspot'tayken mobil
  veri zaten paylaşılıyor, aynı WiFi'da interneti router veriyor.
  Bluetooth'tayken SIM'li telefonda Bluetooth internet paylaşımı, ikinci
  telefonda o cihaz için "İnternet erişimi" açık olmalı. Android paylaşım
  anahtarını kalıcı tutmuyor (Bluetooth kapanıp açılınca, telefon yeniden
  başlayınca kapalı gelir); sunucuda **Bluetooth paylaşımını açık tut**
  açıksa `Tether` dakikada bir ve Bluetooth her açıldığında bakıp gizli
  `BluetoothPan.setBluetoothTethering` ile geri açar. Android 10'da
  `BLUETOOTH_ADMIN` yetiyor (LG'de denendi); Android 13'ten itibaren sistem
  iznine bağlandı, orada ayar ekranı "izin vermiyor" der. Paylaşım
  kapandığında ikinci telefonun PAN bağlantısı düşer ve geri açılması onu
  kendiliğinden bağlamaz: bağlantıyı yalnızca internet alan taraf
  başlatabiliyor. Açılıp kapanmalar ve PAN bağlanıp kopmaları sorun
  raporuna `[paylaşım]` etiketiyle düşer. Ayarlardaki **İnternet paylaşımı**
  bölümü her rolde doğru sistem ekranına götürür; istemci Bluetooth'la
  bağlıyken interneti yoksa ana ekranda uyarır.
- **Çağrı kontrolü üretici katmanına takılabilir.** `acceptRingingCall()` ve
  `endCall()` API 29'da deprecate edildi; yerlerine gelen `InCallService` yolu
  varsayılan telefon uygulaması olmayı gerektiriyor. `ANSWER_PHONE_CALLS` ile
  çalışan mevcut yol stok Android'de sorunsuz, ancak Xiaomi/Huawei/Oppo
  katmanları izni verse bile işlemi engelleyebiliyor. Hata istemciye `error`
  olarak döner.
- **Şifreleme yok.** Kimlik doğrulama var ama trafiğin kendisi düz JSON.
  Ağı dinleyebilen biri mesajları okuyabilir. Hotspot WPA2 ile korunduğu
  varsayılıyor; paylaşılan bir ağda kullanma.
- **Anahtar tekrar oynatmaya karşı korur, oturumu şifrelemez.** Her bağlantıda
  yeni nonce üretildiği için kaydedilmiş bir el sıkışma tekrar kullanılamaz,
  ancak açık oturuma araya girip komut enjekte etmeye karşı koruma yok.
- **Çift SIM gerçek cihazda denenmedi.** Test cihazı tek SIM; kod tek SIM'de
  hiçbir olaya hat bilgisi eklemiyor. Android 10'da arama hattının hesabı
  yuva sırasıyla tahmin ediliyor, üretici sırayı farklı tutarsa hat zorlanmaz.
- **Karşı tarafın çaldığı ve meşgul ayrımı yok.** İkisi de ayrıcalıklı
  `READ_PRECISE_PHONE_STATE` istiyor. Giden çağrının cevaplanmadığı ancak
  çağrı bitince, çağrı kaydındaki süreden anlaşılıyor.
- **BLE taşıyıcısı deneysel.** Klasik Bluetooth'tan az pil harcadığı ölçülmedi
  ve kesin değil: Android'in düşük güç bağlantı aralığı 100–125 ms, yani
  merkez cihaz saniyede 8–10 kez uyanıyor; boştaki RFCOMM bağlantısı sniff
  kipinde daha seyrek uyanabiliyor. Bant genişliği düşük, ilk eşitleme
  yavaş; APK ve rapor bu yoldan gitmiyor. İki telefonda da açılmalı,
  istemci Android 12+ istiyor (öncesinde LE taraması konum izni ister),
  ilk bağlantıda LE eşleşme onayı sorulabilir. Nitelikler şifreli erişim
  istediği için trafik bağlantı katmanında şifreli.
- **USSD yalnızca tek adımlı.** `sendUssdRequest` operatörün cevap bekleyen
  menülerini açmıyor; `*123#` gibi doğrudan cevap veren kodlar çalışır. 40
  saniyede cevap gelmezse istemciye zaman aşımı döner. Emülatörde operatör
  cevabı olmadığı için yalnızca bu zaman aşımı yolu denendi.
- **Telegram/ntfy iletimi veriyi dışarı çıkarır.** Açıksa SMS metni ve arayan
  numara Telegram'ın ya da ntfy sunucusunun üstünden geçer. ntfy.sh herkese
  açık: konuyu bilen herkes okuyabilir, "Rastgele" tahmin edilemez bir konu
  üretir. Varsayılan kapalı; "uzaktayken" kipinde olay ancak 90 saniye boyunca
  hiçbir istemci bağlı değilse gider. Gönderilemeyen bir gün boyunca yeniden
  denenir. Gerçek Telegram ve ntfy.sh'e karşı denenmedi; yerel bir sahte
  sunucuyla denendi.
- **Shell bağlantısı güçlü bir yetki.** Uygulama shell kullanıcısıyla komut
  çalıştırabiliyor; bu yüzden komut listesi sabit ve ağdan komut kabul
  edilmiyor. Android 10'da `adb tcpip 5555` açıkken adbd bütün ağ
  arayüzlerinde dinler: aynı ağdaki başka bir cihaz bağlanmayı denerse
  telefonda izin sorusu çıkar, onaylanmamalı. Kurulum bitince tcpip modunu
  kapatmak için telefonu yeniden başlatmak yeter (`adb usb` de olur).
- **Zamanlanmış SMS dakikasında gitmeyebilir.** Tam zamanlı alarm izni
  (Android 12+) yoksa Android alarmı birkaç dakika kaydırabilir. Telefon o
  an kapalıysa açılınca, zamanı geçenler hemen gönderilir.
- **Engelleme, SMS silme ve uygulama bildirimleri yetki istiyor.** Arama
  tarama rolü, SMS yazma ve bildirim erişimi verilmeden bu araçlar yarım
  çalışır (engellenen numaranın SMS'i yine iletilmez ama çağrısı çalar); kart
  hangisinin eksik olduğunu söyler. LG G7'de (Android 10) henüz denenmedi.
- **Hotspot pil tüketimi.** Sunucu telefonun günü çıkarması için geniş batarya
  veya powerbank gerekebilir.
- **Üretici kısıtları.** Xiaomi, Huawei, Oppo gibi markalarda ADB komutlarına ek
  olarak otomatik başlatma ve arka plan kısıtlaması ayarlarının elle açılması
  gerekiyor.

## Yol haritası

**Kısa vadeli**

- [x] Paylaşılan anahtarla el sıkışma (kimlik doğrulama)
- [x] Uzaktan çağrı cevaplama ve kapatma (`ANSWER_PHONE_CALLS` + `TelecomManager`)
- [x] Uzaktan arama başlatma (`placeCall`)
- [x] Konuşma bazlı gruplanmış mesaj listesi
- [x] Bildirimden hızlı cevap (`RemoteInput`)
- [x] Pil seviyesi ve sinyal gücü senkronizasyonu

**Orta vadeli**

- [x] Bluetooth RFCOMM'a fallback (hotspot kapalıyken)
- [x] Çoklu istemci desteği (tablet ve telefon aynı anda)
- [x] Rehber senkronizasyonu
- [x] Sunucu tarafında mesaj kuyruğu (istemci bağlı değilken biriktirme)
- [x] Ayarlar ekranı (port, host, geçmiş süresi)

Kısa ve orta vadenin tamamı bitti.

**Uzun vadeli — uygulama kodu ile çözülemeyenler**

Bu iki madde "yazılmayı bekleyen özellik" değil; ikisi de bu uygulamanın
dışında bir şeye bağımlı. Yarım bir iskelet bırakmamak için yazılmadılar.

- [ ] **SIP katmanı.** Android'in kendi SIP yığını (`android.net.sip`) API 31'de
      deprecate edildi ve Android 12'den itibaren cihazlarda bulunmuyor;
      `SipManager.isApiSupported()` çoğu telefonda `false` dönüyor. Gerçekten
      yapmak için üçüncü parti bir yığın (linphone-sdk veya PJSIP) gerekiyor,
      buna ek olarak bir SIP hesabı ve SIM hattında koşulsuz çağrı yönlendirme.
      Yani bir kod değişikliği değil, dışarıdan bir servise bağımlı ayrı bir
      proje. Mimari buna kapalı değil — `Link` soyutlaması yeni bir taşıyıcıyı
      kabul eder — ama hesap olmadan yazılan kod test edilemez.

- [ ] **Root'lu cihazlarda HFP-HF rolü.** Bu profil AOSP'de var ama normal
      telefon build'lerinde kapalı; açmak için root, sysprop değişikliği ve
      `priv-app` whitelist gerekiyor. Hepsi cihaz yapılandırması, uygulama
      kodu değil. Üstelik açılması gereken cihaz SIM'siz olan, yani genelde
      bootloader'ı kilitli asıl telefon. Uygulama en fazla profilin var olup
      olmadığını raporlayabilir, ki bu bir özellik değil teşhis olur.

## Proje yapısı

```
.
├── README.md                         kısa tanıtım (İngilizce)
├── README.tr.md                      kısa tanıtım (Türkçe)
├── LICENSE  NOTICE                   Apache-2.0
├── docs/
│   ├── teknik.md                     bu belge
│   └── cagri-sesi.md                 çağrı sesi köprüsü ve araştırması
└── mnotify/                          Android projesi (Studio bunu açar)
    ├── app/
    │   ├── build.gradle.kts
    │   ├── proguard-rules.pro
    │   └── src/main/
    │       ├── AndroidManifest.xml
    │       ├── java/com/mtlive/mnotify/
    │       │   ├── Core.kt          Prefs, Auth, Journal, Bus, Notif
    │       │   ├── Chats.kt         istemcide konuşma, çağrı ve rehber deposu
    │       │   ├── Link.kt          taşıyıcı soyutlaması (TCP / Bluetooth)
    │       │   ├── Ble.kt           deneysel BLE taşıyıcısı (GATT sunucu/istemci)
    │       │   ├── Sims.kt          çift SIM: hatlar, hat başına çağrı dinleyicisi
    │       │   ├── Tether.kt        Bluetooth internet paylaşımını açık tutma
    │       │   ├── ApkShare.kt      APK'yı köprüden gönderme ve kurma
    │       │   ├── Diag.kt          App, tanı günlüğü, sorun raporu
    │       │   ├── Scrub.kt         rapordaki numara/e-posta/IP/anahtar maskeleme
    │       │   ├── Otp.kt           SMS'te doğrulama kodu bulma
    │       │   ├── Pairing.kt       QR yükü: anahtar + adres + port
    │       │   ├── Qr.kt            kare kod üretimi ve kamera okuyucu
    │       │   ├── Discovery.kt     mDNS ilanı ve keşfi
    │       │   ├── Theme.kt         Material 3 renk şeması
    │       │   ├── Receivers.kt     SmsReceiver, CallReceiver, BootReceiver, CopyReceiver
    │       │   ├── ServerService.kt ServerSocket, komut işleme
    │       │   ├── ClientService.kt reconnect döngüsü, bildirim üretimi
    │       │   ├── MainActivity.kt  Compose arayüz, rol seçimi
    │       │   ├── PhoneScreen.kt   Araçlar sekmesi, konuşma menüsü, zamanlama, yetki bölümleri
    │       │   ├── Remote.kt        istemcide SIM'li telefonun araç durumu (caps, flags, listeler)
    │       │   ├── PhoneWatch.kt    yeniden başladı / şarjdan çıktı / pil azaldı uyarıları
    │       │   ├── Ussd.kt          USSD isteği
    │       │   ├── Ring.kt          Telefonu bul
    │       │   ├── Blocking.kt      engellenen numaralar, BlockService (arama tarama)
    │       │   ├── Schedule.kt      zamanlanmış SMS, alarm alıcısı
    │       │   ├── AppNotifs.kt     uygulama bildirimi aktarma, NotifListener
    │       │   ├── Forward.kt       Telegram/ntfy iletimi ve yeniden deneme kuyruğu
    │       │   ├── FastLink.kt      hızlı aktarım: yerel WiFi açma (FastAp) ve katılma (FastJoin)
    │       │   ├── Adb.kt           Shizuku'suz shell: kendi adbd'sine bağlanma, sabit kurulum
    │       │   ├── ShellMain.kt     shell kullanıcısıyla çalışan giriş noktası: yetki testi, ses (app_process)
    │       │   ├── ShellAudio.kt    shell tarafı: çağrıdan ses alma, çağrıya ses verme
    │       │   ├── CallAudio.kt     ses köprüsü: sunucu (AudioHost), istemci servisi ve görüşme ekranı
    │       │   └── AudioCodec.kt    ADPCM, şifre, gecikme tamponu, yol seçimi (saf Kotlin)
    │       ├── res/
    │       │   ├── drawable/        vektör ikonlar (launcher + bildirim)
    │       │   ├── mipmap-anydpi-v26/
    │       │   ├── values/
    │       │   └── xml/share_paths.xml  rapor paylaşımı (FileProvider)
    │       └── (src/test/)          Auth, Pairing, Chats, Calls, Otp, Scrub, ToolRules, AudioCodec — saf JVM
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
| El sıkışma / kimlik doğrulama | `Core.kt` → `Auth`, iki servisin `handshake()` |
| Eşleşme kare kodu | `Pairing.kt` (yük) + `Qr.kt` (üretim/okuma) |
| Kuyruk davranışı | `Core.kt` → `Journal` |
| Yeni telefon olayı yakalamak | `Receivers.kt` + manifest `<receiver>` |
| Bildirim görünümü ve sesleri | `Core.kt` → `Notif` |
| Konuşma gruplama / tekrar eleme | `Chats.kt` → `Chats` |
| Çağrı geçmişi ve sınıflandırma | `Chats.kt` → `Calls` |
| Rehber kopyası ve kişi arama | `Chats.kt` → `Directory` |
| Arayüz | `MainActivity.kt` → `ClientScreen()` |
| Ayarlar ve rol değişimi | `MainActivity.kt` → `SettingsScreen()` |
| Bağlantı davranışı | `ClientService.loop()` |
| Yeni taşıyıcı eklemek | `Link.kt` + iki servisin accept/connect kısmı |
| Taşıyıcı sırası / geri çekilme | `ClientService.connect()` |
| Sunucu keşfi | `Discovery.kt` |
| Çağrı sonucu (reddedildi, süre) | `ServerService.scanCallLog()` + `Calls.onResult()` |
| Çift SIM | `Sims.kt` |
| Bluetooth paylaşımını açık tutma | `Tether.kt` |
| Kod kopyalama | `Otp.kt` + `Notif.chat()` + `CopyReceiver` |
| Güncelleme aktarımı | `ApkShare.kt` |
| Tanı günlüğü ve rapor | `Diag.kt` + `Scrub.kt` |
| Yeni bir araç (Araçlar sekmesi) | `ServerService` `CAPS` + `cmd()`, `ClientService.dispatch()` → `Remote`, `PhoneScreen.ToolsTab()` |
| Shell kurulumunun komutları | `Adb.kt` → `setup()` |
| Hızlı aktarım | `FastLink.kt` + `ApkShare.send()` |

## Notlar

Kişisel kullanım için yazıldı, mağazaya dağıtım hedeflenmedi. `SEND_SMS` ve
`READ_SMS` izinleri Play Store'da özel onay gerektirir.

Kendi cihazlarında, kendi hattınla kullan. Başkasının mesajlarını izlemek için
kullanmak birçok ülkede suç.
