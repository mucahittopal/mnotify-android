# Çağrı sesini rootsuz aktarma — araştırma ve plan

Bu not, çağrı sesinin iki telefon arasında **root olmadan** aktarılıp
aktarılamayacağına dair araştırmayı, Samsung uygulamasının ters mühendislik
sonucunu ve MNotify'a eklenecek Shizuku tabanlı yolun planını topluyor.

Durum: **henüz uygulanmadı.** Elde Android 13+ ve SIM'li bir cihaz yok (SIM
Android 10 LG G7'de). Bu belge, öyle bir cihaz çıktığında hızlı uygulamak için.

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
- Yol: SIM'li telefonda bir **Shizuku UserService** (shell uid 2000) çağrı
  sesini yakalar ve çağrıya ses verir; MNotify protokolüne bir ses akışı
  kanalı eklenir; karşı telefon sesi hoparlörden çalar ve mikrofonu geri yollar.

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
- Biçim: 8 kHz, mono, 16-bit, 20 ms çerçeveler (320 bayt).

### Çağrıya ses verme (uplink)

- `AudioManager.getCallUplinkInjectionAudioTrack(AudioFormat)` → bir
  `AudioTrack` döner.
- Nitelikler: `CONTENT_TYPE_SPEECH`, sistem kullanımı `USAGE_CALL_ASSISTANT`
  (17), yansımayla `setSystemUsage`. Hem kayıt hem track `setCallRedirectionMode(
  CALL_REDIRECT_PSTN)`.
- Yönlendirme: enjekte edilen ses `telephony-tx`'e gidiyor ama mikrofon da
  oraya karışıyor. `InCallService.setMuted(true)` ile mikrofon uplink'ten
  çıkıyor, enjekte ses etkilenmiyor.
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

## MNotify'a eklenecekler (yapılacak)

1. **Gradle**: `dev.rikka.shizuku:api` ve `:provider` bağımlılıkları; Shizuku
   sağlayıcısı yalnızca Android 13+ ile derlenip paketlensin (mevcut minSdk 29
   korunur, kod `Build.VERSION` ile geçitli).
2. **AudioBridgeService** (Shizuku UserService, shell uid 2000): yukarıdaki
   downlink yakalama + uplink enjeksiyon; ses 8 kHz mono 16-bit çerçeveler
   halinde MNotify sürecine bir yerel sokete akar.
3. **Protokol**: yeni `audio` çerçeve türü (PROTO artışı). Sunucu→istemci
   downlink, istemci→sunucu uplink. RFCOMM'da bant dar; WiFi tercih edilmeli.
4. **İstemci**: gelen ses `AudioTrack` (USAGE_VOICE_COMMUNICATION) ile hoparlöre;
   mikrofon `AudioRecord` ile okunup sunucuya. Akustik yankı sorun olursa
   kulaklık/eller-serbest önerilir.
5. **Yetenek testi**: istemci ekranında yalnızca Android 13+ ve Shizuku varken
   görünen "Çağrı sesi (deneysel)" bölümü; `isPstnCallAudioInterceptable()` ve
   Shizuku durumunu raporlar, kurulmadan açılmaz.
6. **Rol**: ses yakalama SIM'li (sunucu) tarafta; o yüzden bu özellik yalnızca
   sunucu Android 13+ iken anlamlı.

## Kısıtlar

- Shizuku her yeniden başlatmadan sonra elle açılmalı (cihaz BFU durumunda).
- Gizli API'ler ve ShellContext hilesi sonraki Android sürümünde bozulabilir.
- Ses 8 kHz telefon kalitesinde; tek çağrı; yankı/gecikme cihaza bağlı.
- Yasal: çağrı kaydı/aktarımı birçok yerde karşı tarafın rızasını gerektirir.

## Kaynaklar

- https://blog.sparktour.me/en/posts/2026/10/10/android-shizuku-cellular-sip-gateway/
- https://github.com/sparkcyf/android-voice-sip-agent
- https://github.com/kitsumed/ShizuCallRecorder
