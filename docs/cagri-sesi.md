# Çağrı sesini rootsuz aktarma — araştırma ve plan

Bu not, çağrı sesinin iki telefon arasında **root olmadan** aktarılıp
aktarılamayacağına dair araştırmayı, Samsung uygulamasının ters mühendislik
sonucunu ve MNotify'a eklenecek shell (uid 2000) tabanlı yolun planını topluyor.

Durum (31 Ara 2026): **uygulandı, deneysel, varsayılan kapalı.** Android 14
emülatöründe uçtan uca çalıştı; SIM takılı gerçek bir Android 13+ telefonda
**henüz denenmedi** (SIM Android 10 LG G7'de). Ne yapıldığı ve ne denendiği:
[Uygulama](#uygulama).

## Özet

- Rootsuz çağrı sesi aktarımı **yalnızca Android 13+ cihazda** mümkün; gizli
  ama shell kullanıcısına açık `AudioManager` API'leriyle. SIM'li telefon o
  cihaz olmalı.
- **LG G7 (Android 10) bunu yapamaz.** API'ler yok, çağrı sesi aygıtlarına
  erişim yok.
- **Samsung'un uygulamasından alınacak bir şey yok** (aşağıda, ters mühendislik).
- Root'lu yol ayrı ve gerçek: açık kaynak [TosbiSim](https://github.com/Mert-Eren-Karabulut/tosbisim)
  Qualcomm'da ALSA mikseri üzerinden (`MultiMedia1 Mixer VOC_REC_DL` ile
  karşı tarafın sesi, `Incall_Music Audio Mixer` ile çağrıya ses) çalışıyor;
  Android 11+ ve açılabilir bootloader istiyor, LG G7 ikisinde de dışarıda.
  Host kodu GPLv3: buraya kopyalanmamalı, yalnızca yöntem ve mikser adları referans.
- Yol: SIM'li telefonda shell kullanıcısı (uid 2000) olarak çalışan bir
  yardımcı süreç çağrı sesini yakalar ve çağrıya ses verir; MNotify
  protokolüne bir ses akışı kanalı eklenir; karşı telefon sesi hoparlörden
  çalar ve mikrofonu geri yollar. Yardımcıyı başlatmak için Shizuku şart
  değil: uygulama telefonun kendi kablosuz hata ayıklamasına bağlanıp
  `app_process` ile kendi sınıfını başlatabiliyor (Tether ve EZcall böyle).
- **S24 Ultra Samsung + Qualcomm**: Tether'in bu sınıftaki telefonlarda
  (A73, A52s) bulduğu tuzaklar aşağıda; en önemlisi Samsung'un
  `l_voice_*_control_mode` anahtarlarına **asla** yazılmamalı.

## Samsung "Diğer cihazlarda arama ve mesaj" — ters mühendislik

S24'ten `com.samsung.android.mdecservice` (MdecService.apk, 21 MB) çekilip
JADX ile incelendi.

Bulgular:

- Uygulama **sistem kullanıcısı** olarak çalışıyor: `uid:1000`
  (`android.uid.system`), `com.android.server.telecom`, `com.sec.imsservice`
  dahil yüzlerce Samsung sistem bileşeniyle aynı kimliği paylaşıyor. Platform
  anahtarıyla imzalı, `/system/app` içinde.
- **Çağrı sesini kendi Java kodunda yakalamıyor.** `CallAudio*` diye bir sınıf
  yok (0 eşleşme). Tek ses sınıfları genel `libstreaming` MediaCodec/RTSP
  aktarım yardımcıları (`...mcf.continuity.streaming...AudioStream`,
  `AudioQuality`, `AudioStreamClient`) — bunlar ekran/medya yansıtma yolu, çağrı
  yolu değil.
- Çağrı aktarımı **IMS/modem katmanında ve Samsung sunucusunda** yapılıyor,
  uygulama yalnızca yönetiyor: yayınlarda `CMC_ACTIVATED`, `CALL_BINDING`,
  `CALL_UNBINDING`, `REQUEST_BACKUP_CMC`, Samsung Account, Samsung Push (SMP),
  entitlement bileşenleri görülüyor. Yani CMC (Consumer Mobile Connectivity)
  stack'i: iki Galaxy cihaz + aynı Samsung hesabı + sunucu.

Sonuç: **taşınabilir hiçbir parça yok.** Ne izinler (sistem imzası gerekiyor),
ne çağrı sesi (uygulamada yok, modem/sunucuda), ne de protokol (eşli Galaxy
ister). LG'de çalıştırmak ya da parçasını almak mümkün değil.

## Rootsuz yol: Shizuku + Android 13+ ses API'leri

Kaynak: bir geliştiricinin rootsuz telefonu Shizuku ile hücresel–SIP köprüsüne
çevirdiği çalışma (sparktour.me, Ekim 2026) ve ShizuCallRecorder (Android 12+).
Mekanizma genel AOSP; Samsung'a özel değil.

### İzinler neden shell'de var

`adb shell dumpsys package com.android.shell` ile doğrulandı — shell kullanıcısı
(uid 2000) şu izinleri tutuyor:

- `CALL_AUDIO_INTERCEPTION`
- `CAPTURE_AUDIO_OUTPUT`
- `MODIFY_PHONE_STATE`
- `MODIFY_AUDIO_ROUTING`

Shizuku, kodu shell kullanıcısı olarak çalıştırdığı için bu izinler bir
`UserService` içinde geçerli oluyor. Normal uygulama bunları alamaz.

### S24'te ön koşullar (doğrulandı, 2026-11)

- Ses politikasında `AUDIO_DEVICE_OUT_TELEPHONY_TX` (Port 15) ve
  `AUDIO_DEVICE_IN_TELEPHONY_RX` (Port 26) aygıtları var — çağrı sesine giriş
  ve çıkış noktaları mevcut.
- shell dört iznin dördünü de tutuyor.

Bu, çalışacağının kanıtı değil; gerçek çağrıda denenmeli. Shizuku henüz kurulu
değil.

### Karşı tarafın sesini yakalama (downlink)

- `AudioManager.getCallDownlinkExtractionAudioRecord(AudioFormat)` → bir
  `AudioRecord` döner (Android 13 / API 33, gizli SystemApi). Yalnızca çağrı
  sırasında (MODE_IN_CALL) veri verir.
- `setInternalCapturePreset(VOICE_DOWNLINK = 3)` yansımayla; eksikse sessizce
  mikrofona düşer.
- Dikkat: `AudioRecord.Builder` Context'siz kurulunca, uid 2000 + uygulamanın
  paket adıyla AudioFlinger `invalid attr` ile reddediyor. Çözüm: paket adı
  olarak `com.android.shell` döndüren bir `ShellContext` ContextWrapper ve
  `AttributionSource.Builder(2000).setPackageName("com.android.shell")`.
- Biçim: 8 kHz, mono, 16-bit, 20 ms çerçeveler (320 bayt). EZcall önce 48 kHz,
  olmazsa 16, en son 8 kHz deniyor; yalnızca 8 kHz'e sabitlemek gereksiz kalite kaybı.

### Çağrıya ses verme (uplink)

- `AudioManager.getCallUplinkInjectionAudioTrack(AudioFormat)` → bir
  `AudioTrack` döner.
- Nitelikler: `CONTENT_TYPE_SPEECH`, sistem kullanımı `USAGE_CALL_ASSISTANT`
  (17), yansımayla `setSystemUsage`. Hem kayıt hem track `setCallRedirectionMode(
  CALL_REDIRECT_PSTN)`.
- Yönlendirme: enjekte edilen ses `telephony-tx`'e gidiyor ama mikrofon da
  oraya karışıyor. `InCallService.setMuted(true)` ile mikrofon uplink'ten
  çıkıyor, enjekte ses etkilenmiyor — **bu yalnızca bazı yollarda doğru**:
  Tether'in bulgusuna göre Qualcomm'da Telecom mikrofon susturması
  yakalama/enjeksiyon izi (`intercept`) ile enjekte sesi de öldürüyor;
  "in-call music" yolu (`telephony_tx`) ile yalnızca mikrofonu susturuyor.
  MediaTek'te hiç kullanılmamalı (bütün uplink'i susturuyor). Ayrıntı aşağıda.
- Kulaklık sesini kesmek için `AudioManager.setMode(MODE_CALL_REDIRECT)`
  (MODIFY_PHONE_STATE ister); shell süreci ölürse mod geri alınmalı.
- Cihaza bağlı: `isPstnCallAudioInterceptable()` ile TELEPHONY_TX ve
  TELEPHONY_RX varlığı kontrol edilmeli. Yalnızca Pixel 11 Pro ve moto X40'ta
  denenmiş; Samsung denenmemiş.

### Çağrı kontrolü

- Companion `InCallService` (varsayılan çevirici olmadan): manifestte
  `CALL_COMPANION_APP`, `appops set <pkg> MANAGE_ONGOING_CALLS allow`,
  `cmd telecom add-or-remove-call-companion-app <pkg> 1`.
- Cevapla/kapat/DTMF/mute public `Call`/`InCallService` metotları; giden için
  `TelecomManager.placeCall()`.

## Uygulama

```
çağrı <-> ShellAudio (shell, uid 2000) <-> AudioHost <-> bağlantı <-> CallAudioService
          stdin/stdout, adb kanalı        SIM'li tel.  WiFi ya da BT   ikinci telefon
```

- **Yardımcı** (`ShellAudio.kt`): `ShellMain audio [test] [quiet]`. Yakalama
  sırası `intercept` → `voice_downlink` → `telephony_rx`; 6 saniye tam sıfır
  gelirse sonrakine geçer. Verme sırası `intercept` → `telephony_tx`,
  Samsung + Snapdragon'da tersi; Qualcomm mikser ayarında `afe-proxy-playback`
  yoksa `intercept` hiç denenmez. Açılan iz `TYPE_TELEPHONY`'ye yönlenmediyse
  kapatılır: ses hoparlörden odaya çalmasın.
- **Ayrı soket yok.** Yardımcı MNotify'la adb akışının stdin/stdout'u üzerinden
  konuşur; telefondaki başka bir uygulama sese ulaşamaz. Akış kapanınca
  yardımcı kendini toparlayıp çıkar. adbd o anda sürece sinyal yolluyor, bu
  yüzden komut `trap '' HUP PIPE` ile başlıyor (yoksa susturma geri alınmadan
  ölüyordu, emülatörde görüldü).
- **Taşıma**: mevcut bağlantı, 40 ms'lik ADPCM paketleri, AES-GCM. İki yön ~25
  KB/sn; RFCOMM'un ölçülen ~120 KB/sn'sine sığar. Opus yerine ADPCM: gecikmesi
  cihaza göre değişmiyor ve JVM'de sınanabiliyor. BLE yavaş, reddedilir.
- **İkinci telefon** (`CallAudioService`): mikrofon türünde ön plan servisi,
  yankı giderme, kulaklık/hoparlör seçimi, 100 ms tampon. Bağlantı koparsa 20
  saniye bekler, dönünce sesi yeniden ister.
- **"Bu telefonu sustur"** (varsayılan kapalı): kulaklık Qualcomm'da
  `device_mute`, ötekilerde en alt ses adımı; mikrofon yalnızca Qualcomm +
  `telephony_tx` iken. Değişenler `/data/local/tmp/mnotify-ses`'e yazılır, ani
  ölümde sonraki başlangıç geri alır. `l_voice_*_control_mode` ve
  `MODE_CALL_REDIRECT` bilerek kullanılmadı.

### Denenenler (Android 14 emülatörü, 31 Ara 2026)

| Deneme | Sonuç |
|---|---|
| Köprü testi (yankı), PC istemcisi | 176 paket, 0 kayıp; ton düzeyi 5671 (beklenen 5657); 1 sn'lik yankının üstüne ~70-100 ms |
| Emülatör çağrısı | `intercept` iki yönde açıldı, giden iz `TELEPHONY_TX`'te; açılma 0,7-1,1 sn (bir kez 2,3) |
| Bitirme: ikinci telefon, karşı taraf, uygulamanın ölmesi | Yardımcı kapandı, ses düzeyi geri geldi |
| İstemci ekranı, sahte sunucuyla | Cevaplama, izin, arka planda mikrofon, kopup sürme, kapatma |

Emülatörün "karşı tarafı" yapay bir ton; konuşma kalitesi, yankı ve gerçek
modemin sesi verip vermediği bilinmiyor.

### Gerçek telefonda ilk bakılacaklar

1. "Yetki testi": dört izin, `çağrı sesi yakalanabilir`, iki çağrı aygıtı.
2. "Köprüyü test et": gecikme ve yankı.
3. Gerçek çağrı, "Bu telefonu sustur" kapalı. Sorun raporundaki `[ses]`
   satırları hangi yolun açıldığını yazar.
4. Karşı taraf duymuyorsa: yol açılmış görünse de sessiz olabilir (Tether'in
   bulgusu). Şu an bunu kendiliğinden fark eden bir sınama yok.

## Tether, EZcall ve SimBridge'den öğrenilenler (24 Ara 2026)

Üç açık kaynak proje aynı işi yapıyor: SIM'li Android telefonu bir köprüye
çevirip aramaları, SMS'i ve (Android 13+'ta) çağrı sesini başka cihaza
taşıyor. İncelenen kopyalar önce yalnızca okundu; 31 Aralık'ta
`ShellAudio.kt` Tether'in (MIT) shell ortamı ve iz açma kodundan uyarlandı,
lisansı NOTICE'ta. SimBridge'den (GPLv2) kod alınmadı.

- [Tether](https://github.com/amirwmr/tether) (MIT): SIM'li Android → iPhone
  ya da ikinci Android. Uyumluluk tablosunda **Android 10: çağrı sesi hariç
  her şey** yazıyor; yani LG G7 için sonuç değişmiyor. Android 11-12 için
  "en iyi çaba" bir yakalama yolu var, denenmemiş.
- [EZcall](https://github.com/ehsatn/EZcall) (MIT): aynı fikir, ses yolu
  ayrıntılı (aşağıda).
- [SimBridge](https://github.com/ttabouch12/simbridge) (GPLv2): SIP ağ
  geçidi. Lisansı yüzünden **yalnızca fikir**; kod kopyalanmamalı. Shizuku
  kullanıyor ve kullanıcıya Shizuku'nun thedjchi çatalını öneriyor (her
  yeniden başlatmada kendisi açılıyor).

### Shizuku'suz shell (uygulandı)

Tether ve EZcall Shizuku istemiyor: uygulama, telefonun **kendi kablosuz hata
ayıklamasına** bir adb istemcisi gibi bağlanıyor ([libadb-android](https://github.com/MuntashirAkon/libadb-android),
Apache-2.0; eşleşme için Conscrypt ile TLS 1.3). Bir kez eşleşme koduyla
eşleşiliyor; adbd uygulamanın anahtarını hatırlıyor. Android 10'da kablosuz
hata ayıklama yok: bilgisayardan `adb tcpip 5555` sonrası `127.0.0.1:5555`'e
bağlanılıyor (her yeniden başlatmada tekrar).

MNotify'da bu artık var (Ayarlar → "Shell yetkisi"): bağlanınca role göre sabit
bir liste uyguluyor — `appops set … WRITE_SMS allow` (varsayılan SMS uygulaması
olmadan Okundu ve silme), `cmd notification allow_listener`, `cmd role
add-role-holder android.app.role.CALL_SCREENING`, konum/yakındaki cihaz izni,
`SCHEDULE_EXACT_ALARM`, `deviceidle whitelist`. Ağdan komut alınmıyor.
"Yetki testi" `ShellMain probe` çalıştırıp shell'in çağrı sesi izinlerini ve
`isPstnCallAudioInterceptable()` sonucunu yazıyor; Android 13+ SIM'li telefon
çıktığında ilk bakılacak şey bu.

**LG G7'de (Android 10) denendi, 25 Ara 2026.** `adb tcpip 5555` sonrası
kurulum 6/6. Yetki testi: shell'de `MODIFY_PHONE_STATE` var;
`CALL_AUDIO_INTERCEPTION`, `CAPTURE_AUDIO_OUTPUT`, `MODIFY_AUDIO_ROUTING` yok,
çağrı sesi yakalanamıyor (API 29). Yani LG için ses yolu shell'le de kapalı;
beklenen buydu. Bir tuhaflık: LG'nin adbd'si "USB hata ayıklamaya izin ver"
onaylanınca `adb client authorized` yazıyor ama soruyu açan TCP bağlantısına
CNXN göndermiyor; bağlantı asılı kalıyor (iki kez görüldü). `Adb.connectRsa`
bu yüzden o bağlantıyı beklemiyor, soru açmayan (imza reddedilince anahtar
göndermeyen) yeni bağlantılarla yokluyor; "Her zaman izin ver" işaretliyse
onaydan ~3 sn sonra bağlanıyor.

### Samsung + Qualcomm (S24 Ultra bu sınıfta) — Tether'in bulguları

Tether bunları Galaxy A73 5G (SM7325, Android 16, One UI 8) ve A52s 5G
kullanıcı raporlarından çıkarmış. S24 Ultra Snapdragon, yani aynı sınıf. S24 bir
gün SIM'li telefon olursa:

- **`l_voice_rx_control_mode` / `l_voice_tx_control_mode` anahtarlarına asla
  yazma.** Samsung'un Text Call özelliğinin kullandığı bu parametreler
  Exynos'ta çalışıyor (Tether'in referans telefonu), ama Samsung'un Qualcomm
  modellerinde A73'te ses PCM aygıtını meşgul bıraktı (`voice_start_usecase:
  cannot open device pcmC0D15c: Device or resource busy`): sonraki her
  çağrıda telefonun kendisinde ses yoktu, **yeniden başlatana kadar**.
- **Kulaklığı susturmak**: Qualcomm HAL'ının kendi Rx aygıt susturması,
  `AudioManager.setParameters("device_mute=true;direction=rx")` (geri almak
  için `false`). A73'te kulaklık hemen sustu, downlink yakalama ve enjekte
  uplink etkilenmedi.
- **Sesli arama akışını (STREAM_VOICE_CALL) susturma.** Çağrıdayken
  AudioPolicyManager her akışı sesli arama düzeyiyle sınırlıyor ("in-call:
  always cap volume by voice volume"); akış susunca enjekte edilen ses de
  sıfırdan gidiyor (Honor 200'de karşı taraf hiçbir şey duymadı). One UI 8 o
  susturmayı zaten yok sayıyor. Tether bunun yerine kulaklık sesini en alt adımda tutuyor.
- **Mikrofon**: Samsung-Qualcomm'da kaynağında susturan bir anahtar yok.
  Telecom'un mikrofon susturması (`InCallService.setMuted`) yalnızca enjeksiyon
  `telephony_tx` (in-call music) yolundaysa enjekte sesi bırakıyor; `intercept`
  izinde onu da susturuyor. Tether bu yüzden susturmayı çağrı sırasında
  VOICE_UPLINK'i dinleyerek doğruluyor, tutmazsa bir daha denemiyor.
- **Çalışan birleşim (A73, A52s)**: yakalama `intercept`
  (`getCallDownlinkExtractionAudioRecord`), enjeksiyon `telephony_tx`.
  Enjeksiyon yolları sırayla denenmeli (`intercept` → `telephony_tx` →
  `policy_mix`) ve açılan yolun gerçekten çağrıya yönlendiği
  (`getRoutedDevice` → TYPE_TELEPHONY) doğrulanmalı; bazı telefonlarda
  `telephony_tx` hoparlöre çıkıyor.
- **Diğer üreticiler**: Exynos Samsung'da mikrofon anahtarı
  `l_voice_tx_control_mode` güvenli. MediaTek'te `Set_SpeechCall_DL_Mute` /
  `Set_SpeechCall_UL_Mute`; Android'in mikrofon susturması orada bütün
  uplink'i kesiyor.
- **Kendi mikrofonunu ve kulaklığını çağrıdan çıkarmak**: Android 13'ün
  `MODE_CALL_REDIRECT` modu (yardımcı MODIFY_PHONE_STATE ile kuruyor), her
  çağrıda doğrulanarak.
- Aynı yonga, farklı sonuç: Xiaomi Mi 8 (Snapdragon 845, LG G7 ile aynı) özel
  Android 13 ROM'la karşı tarafın sesini verdi, ama ses enjeksiyonu
  `afe-proxy-playback` mikser yolu olmadığı için ancak root'la (Magisk) çalıştı.

## Kısıtlar

- Shell bağlantısı Android 11+'ta WiFi ve açık kablosuz hata ayıklama ister;
  Android 10'da her yeniden başlatmadan sonra bilgisayardan `adb tcpip 5555`
  gerekiyor. Verilen izinler (app-op, rol, bildirim erişimi) kalıcı.
- Gizli API'ler ve ShellContext hilesi sonraki Android sürümünde bozulabilir.
- Ses 8 kHz telefon kalitesinde; tek çağrı; yankı/gecikme cihaza bağlı.
- Yasal: çağrı kaydı/aktarımı birçok yerde karşı tarafın rızasını gerektirir.

## Kaynaklar

- https://github.com/amirwmr/tether (README uyumluluk tablosu; `helper/CallAudio.kt`,
  `helper/LocalMutes.kt` açıklamaları)
- https://github.com/ehsatn/EZcall (`TelephonyPcm.kt`, `CallAudio.kt`)
- https://github.com/ttabouch12/simbridge (GPLv2, yalnızca fikir)
- https://github.com/MuntashirAkon/libadb-android
- https://blog.sparktour.me/en/posts/2026/10/10/android-shizuku-cellular-sip-gateway/
- https://github.com/sparkcyf/android-voice-sip-agent
- https://github.com/kitsumed/ShizuCallRecorder
