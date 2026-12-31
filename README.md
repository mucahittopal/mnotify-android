# MNotify

**Use your SIM card from a second phone.** MNotify bridges SMS, calls and
notifications from the Android phone that holds your SIM card to another
Android phone nearby. The two phones talk directly over Bluetooth or WiFi:
no cloud, no account, no root.

**Türkçe:** [README.tr.md](README.tr.md) · **Technical reference (Turkish):** [docs/teknik.md](docs/teknik.md)

One APK, two roles. Install it on both phones, make one the **SIM phone** and
the other the **second phone**, scan a QR code, and you're done.

## Why

Phones brought into Turkey from abroad are cut off from the cellular network
after 120 days unless their IMEI is registered. The phone itself keeps working
(WiFi, Bluetooth, apps, camera); only the SIM stops working. So you end up with:

- a good phone you want to use every day, which can't take your SIM, and
- an old phone that can take the SIM, which you don't want to carry around.

With MNotify the old phone stays in a bag or a drawer with the SIM in it. You
read and answer messages and see your calls on the good phone. The same setup
also works for:

- keeping a work line on a separate phone and following it on your main phone,
- reading and sending SMS from a tablet or another WiFi-only device,
- two phones of different brands. Vendor features such as Samsung's "Call &
  text on other devices" need two phones of the same brand and an account.

Most existing solutions upload your messages to a cloud service or need a
subscription. MNotify connects the two devices directly; nothing sits in
between.

## Features

✅ works · 🧪 experimental · ❌ not possible on Android

### Messages

| Feature | What it's for | How it works |
|---|---|---|
| SMS forwarding | Incoming SMS appear on the second phone at once, with the sender's contact name | The SIM phone catches each incoming SMS and sends it over the link as a JSON event. Every event is first written to a journal on disk, so messages that arrive while the phones are apart are delivered when they reconnect |
| Send and reply | Write SMS from the second phone, also straight from the notification (Reply, Mark as read) | The second phone sends a command; the SIM phone sends the SMS from its own line |
| Conversation history | Browse all conversations, not only new messages | The last 3 days sync on connect. Older conversations and messages load page by page (50 at a time) from the SIM phone's SMS database when you open them |
| Copy verification codes | One-tap "Copy" for one-time codes in the notification | A pattern matcher finds the code and ignores amounts, order numbers, dates and phone numbers |
| Scheduled SMS | Send a message at a set time, even if the second phone is off by then | The schedule is stored on the SIM phone and fired there by an exact alarm |
| Delete and mark as read on the SIM phone | Keep the SIM phone's own inbox in sync | Uses the `WRITE_SMS` app-op granted by the shell setup, so MNotify doesn't have to be the default SMS app |
| Contacts and T9 search | Pick contacts from both phones; search names from the dial pad (Turkish letters included) | The contact lists of both phones are merged by number |

### Calls

| Feature | What it's for | How it works |
|---|---|---|
| Incoming call alerts | See who's calling on the second phone, with its ringtone and a full-screen call screen over the lock screen | Phone-state broadcasts plus the call log for the number, shown as a system call-style notification |
| Answer, reject, hang up, dial | Control calls on the SIM phone from the second phone | Android's `TelecomManager` on the SIM phone. **The conversation itself happens on the SIM phone**: pick it up, or use its speaker or headset |
| Call history | Incoming, outgoing and missed calls with their result (rejected, unanswered, duration) | Read back from the SIM phone's call log after each call |
| Number blocking | Calls from blocked numbers are rejected before they ring, and their SMS are not forwarded | A call screening service on the SIM phone; the role is granted by the shell setup |
| Call audio | Hearing the caller and talking through the second phone | 🧪 Needs **Android 13+ on the SIM phone** and shell setup; off by default. A helper with shell rights takes the caller's voice from the call and feeds yours back in, encrypted between the phones. Tried on an Android 14 emulator only, not yet on a real phone. See [Call audio](#call-audio) |

### Connection

| Feature | What it's for | How it works |
|---|---|---|
| Bluetooth, WiFi or hotspot | Works without internet, over whatever link is available | Bluetooth RFCOMM to the already-paired SIM phone (no scanning), or TCP on the same WiFi network (found via mDNS) or on the SIM phone's hotspot. The cheapest radio is tried first, and the link moves back to Bluetooth when the phones are in range again |
| QR pairing | Pair once by scanning a code | The QR code carries an 8-character key plus the address and port. Every connection is authenticated with an HMAC challenge–response on a fresh nonce |
| Offline queue | Nothing is lost while the phones are apart | The SIM phone keeps the last 500 events in its journal; the second phone resumes from the last sequence number it saw |
| Always on | Survives reboots, sleep and dropped links | Foreground services, start on boot, a heartbeat every 20 s, dead-link detection after 45 s, automatic reconnect |
| Several second phones | Phone and tablet at the same time | The SIM phone serves several authenticated clients at once |
| Bluetooth tethering keeper | The second phone gets internet from the SIM phone's mobile data over Bluetooth | Android keeps switching Bluetooth tethering off; the SIM phone checks every minute and turns it back on (Android 12 and older; tested on Android 10) |
| Bluetooth LE | 🧪 Lower-power transport, off by default | A GATT server and client carrying the same protocol |

### SIM phone tools (Tools tab)

| Feature | What it's for | How it works |
|---|---|---|
| Status and alerts | Battery and signal; a notice when the SIM phone has rebooted, been unplugged or is low on battery | Sent with the heartbeat; alerts go through the journal so they aren't missed |
| Find my phone | Make the SIM phone ring for a minute, even when it's on silent | Plays an alarm sound and vibrates on the SIM phone, with a Stop button on both phones |
| USSD | Check your balance or packages with `*123#`-style codes | `sendUssdRequest` on the SIM phone; codes that answer in a single step only |
| App notifications | See notifications of selected apps on the SIM phone, such as a banking app that only runs there | A notification listener on the SIM phone; you choose the apps |
| Forward when away | Get SMS and calls on Telegram or ntfy when you're out of range | Off by default. In the default mode an event is forwarded only if no second phone is connected for the next 90 s (an "always" mode exists too); failed sends are retried for a day. **This sends your data through a third party** |
| Dual SIM | See which line an event came in on; choose the line to text or call from | Per-slot subscription info (tested with a single SIM so far) |

### Maintenance

| Feature | What it's for | How it works |
|---|---|---|
| Update over the bridge | Install a new build on one phone by cable, then send it to the other from Settings | The APK travels in chunks over the link. The receiver checks the size, SHA-256, package name and signature, then installs it (without asking on Android 12+ once allowed) |
| Fast transfer | The ~40 MB update in seconds instead of minutes | The SIM phone opens a temporary local WiFi network with no internet and passes its name and password over the authenticated link; the other phone joins it for this app only. Measured: 41.8 MB in 7.8 s, against ~345 s over Bluetooth |
| Shell setup without Shizuku | Grants the permissions a normal app can't give itself: call screening, notification access, SMS write, exact alarms | The app connects to the phone's own `adbd` as an adb client ([libadb-android](https://github.com/MuntashirAkon/libadb-android)): through Wireless debugging on Android 11+, or after a one-time `adb tcpip 5555` on Android 10. It then runs a fixed list of commands. It never accepts commands from the network |
| Problem report | Debug without a USB cable | Both phones' diagnostic logs in one text file. Phone numbers, e-mail addresses, IPs and the pairing key are masked; message text and contact names are never logged |

## How it works

```mermaid
flowchart LR
    subgraph SIM["SIM phone (server)"]
        R["SMS, call and notification<br/>receivers"] --> J[("Journal")]
        J --> S["ServerService"]
    end
    subgraph C["Second phone (client)"]
        CS["ClientService"] --> N["Notifications and UI"]
    end
    S <-->|"Bluetooth RFCOMM or TCP :8765<br/>(same WiFi or hotspot)<br/>JSON lines, HMAC handshake"| CS
    S -.->|"opt-in, only when away"| T["Telegram / ntfy"]
```

Both phones run the same app. The SIM phone listens on TCP port 8765 and on a
Bluetooth RFCOMM service at the same time. The second phone connects over the
best available link and reconnects on its own when the link drops. Messages are
one JSON object per line, the same on every transport.
[docs/teknik.md](docs/teknik.md) (Turkish) documents the protocol, the
architecture, every permission and the reasoning behind each design decision.

## Getting started

**You need:**

- two Android phones with Android 10 or newer, 64-bit (`arm64-v8a`; `x86_64`
  for emulators),
- to build it yourself: JDK 17 or newer and the Android SDK (compileSdk 35).
  Android Studio is optional; the Gradle wrapper is included.

**Download:** the APK is on the
[Releases](https://github.com/mucahittopal/mnotify-android/releases/latest)
page. SMS permissions keep this kind of app out of the Play Store, so you
install it from the file; Android and Play Protect may warn you about that.

**Or build it yourself:**

```bash
git clone https://github.com/mucahittopal/mnotify-android.git
cd mnotify-android/mnotify
./gradlew assembleDebug   # → app/build/outputs/apk/debug/app-debug.apk
./gradlew test            # 103 unit tests, pure JVM
```

A build you compile is signed with your own key, so it can't update an APK
downloaded from Releases, or the other way round. Uninstall first when
switching.

**Set up:**

1. Install the same APK on both phones: open the downloaded file, or
   `adb install -r app-debug.apk`.
2. **SIM phone:** open MNotify, choose **"Eski telefon (SIM var)"**, then grant
   the permissions and the battery exemption. A pairing key and a QR code appear.
3. **Second phone:** choose **"İkinci telefon (SIM yok)"** and scan the QR code.
4. For the Bluetooth link (recommended: lowest power, no WiFi needed), pair the
   two phones once in Android's Bluetooth settings.
5. Optional: run **Ayarlar → Shell yetkisi → Bağlan ve kur** once on the SIM
   phone. This unlocks blocking, app notifications, deleting on the SIM phone
   and exact scheduling.

On Android 13+, if a setting such as notification access is greyed out for an
app installed from a file, open **App info → ⋮ → Allow restricted settings**.

The app's interface is in Turkish only.

## Security and privacy

- **No server in between.** The phones talk directly. The only exception is the
  opt-in Telegram/ntfy forwarding, which is off by default.
- **Authenticated, but not encrypted over TCP.** Every connection must pass a
  challenge–response with the shared key, so a recorded handshake can't be
  replayed and unauthenticated sockets never receive anything. The TCP traffic
  itself is plain JSON, though: on WiFi, anyone who can sniff that network can
  read your messages. Call audio is the exception: it is always encrypted
  (AES-GCM with a key derived from the 8-character pairing key, enough against
  casual sniffing, not against a determined attacker). Use Bluetooth (encrypted by pairing), your own hotspot
  (WPA2) or a home network you trust, and never a public or shared WiFi.
- **Shell rights are powerful.** That's why the shell setup runs only a fixed
  list of commands. On Android 10, `adb tcpip 5555` makes `adbd` listen on the
  network until the next reboot, so decline any "Allow USB debugging?" prompt
  you didn't expect.
- Use it only with your own phones and your own line. Reading someone else's
  messages is a crime in most countries.

## Call audio

A normal Android app can neither read nor inject call audio. On **Android 13+**
the `shell` user can, through hidden system APIs, so MNotify starts a small
helper over the phone's own wireless debugging. No root is needed.

1. On the SIM phone: Ayarlar → "Shell yetkisi" (pair and set up), then turn on
   "Görüşme sesini ikinci telefona ver".
2. On the second phone: Araçlar → "Köprüyü test et". Speak, and you hear
   yourself one second later. This checks everything except the call itself.
3. Answer a call from the second phone, or tap "Ses burada" during one.

Good to know:

- **Experimental.** It ran end to end on an Android 14 emulator. No real
  Android 13+ phone with a SIM has been tried, and whether it works depends on
  the phone's audio hardware. "Yetki testi" in the shell section shows what
  yours reports.
- The SIM phone needs WiFi on, because wireless debugging needs it.
- While it is on, the paired phone can listen to your calls.
- Android 12 and older (including the LG G7 used here) can't do this; take the
  call on the SIM phone.
- Nothing is recorded. Forwarding a call may still need the other party's
  consent where you live.

Background and what other projects found is in
[docs/cagri-sesi.md](docs/cagri-sesi.md) (Turkish).

## Limitations

- The interface is Turkish only.
- No MMS or group messages.
- Messages you send appear in MNotify, but not in the SIM phone's own messaging
  app (unless MNotify is the default SMS app there).
- Some vendor skins (Xiaomi, Huawei, Oppo) can block call control even with the
  permission granted. They also need autostart and background settings changed
  by hand.
- USSD works only with codes that answer in a single step.
- Updates over the bridge only work between builds signed with the same key,
  for example both built on the same computer.

The full list is in [docs/teknik.md](docs/teknik.md#bilinen-sınırlar).

## Tested on

- LG G7 ThinQ (Android 10) as the SIM phone and Galaxy S24 Ultra (Android 16) as
  the second phone
- Android 14 emulators

## Project layout

```
mnotify/            Android project (open this folder in Android Studio)
  app/src/main/     Kotlin sources, one file per feature
  app/src/test/     unit tests (pure JVM)
docs/teknik.md      technical reference (Turkish): protocol, architecture, permissions, limits
docs/cagri-sesi.md  call audio bridge: design, findings, open questions (Turkish)
```

## License

[Apache License 2.0](LICENSE). Copyright 2026 mucahittopal. The third-party
libraries (AndroidX, CameraX, ZXing, libadb-android, Conscrypt, Bouncy Castle)
keep their own licenses.
