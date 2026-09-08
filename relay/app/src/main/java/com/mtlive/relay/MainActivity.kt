package com.mtlive.relay

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    private lateinit var perms: ActivityResultLauncher<Array<String>>

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)

        perms = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) {}
        // Rol biliniyorsa hemen iste, bilinmiyorsa seçimden sonra.
        Prefs.role(this).takeIf { it.isNotBlank() }?.let { ask(it) }
        ensureService()

        setContent {
            MaterialTheme {
                var role by remember { mutableStateOf(Prefs.role(this)) }
                var keyed by remember { mutableStateOf(Prefs.key(this).isNotBlank()) }

                when {
                    role.isBlank() -> RolePicker { r ->
                        Prefs.setRole(this, r)
                        role = r
                        ask(r)
                        // İstemci önce anahtarı girmeli, servisi ondan sonra başlatıyoruz.
                        if (r == "server") startForegroundService(
                            Intent(this, ServerService::class.java)
                        )
                    }

                    role == "server" -> ServerUi(this)

                    !keyed -> KeyEntry(this) { k ->
                        Prefs.setKey(this, k)
                        keyed = true
                        startForegroundService(Intent(this, ClientService::class.java))
                    }

                    else -> ClientUi()
                }
            }
        }
    }

    /**
     * Rol ve anahtar zaten kayıtlıysa servisi ayağa kaldırır.
     *
     * Servis daha önce yalnızca rol seçilirken ya da anahtar ilk girilirken
     * başlatılıyordu. Uygulama zorla kapatıldıktan (veya süreç öldükten) sonra
     * açıldığında arayüz çiziliyor ama hiçbir şey bağlanmıyordu. START_STICKY
     * çoğu durumda kurtarıyor, force-stop sonrası kurtarmıyor.
     *
     * startForegroundService çalışan bir servise yalnızca onStartCommand yollar,
     * yani tekrar çağrılması zararsız.
     */
    private fun ensureService() {
        when (Prefs.role(this)) {
            "server" -> startForegroundService(Intent(this, ServerService::class.java))
            "client" -> if (Prefs.key(this).isNotBlank()) {
                startForegroundService(Intent(this, ClientService::class.java))
            }
        }
    }

    /**
     * İstemcinin SMS ve çağrı izinlerine ihtiyacı yok - işi sunucu yapıyor.
     * Her cihazdan yalnızca rolünün gerektirdiği izinler istenir.
     */
    private fun ask(role: String) {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.POST_NOTIFICATIONS
        }
        // Hotspot kapalıyken RFCOMM'a düşmek için; iki rol de kullanıyor.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (role == "server") list += listOf(
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.CALL_PHONE
        )
        perms.launch(list.toTypedArray())
    }
}

@Composable
fun RolePicker(pick: (String) -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Spacer(Modifier.height(48.dp))
        Text("Bu cihaz hangisi?", style = MaterialTheme.typography.headlineSmall)
        Button({ pick("server") }, Modifier.fillMaxWidth()) {
            Text("Eski telefon (SIM var)")
        }
        Button({ pick("client") }, Modifier.fillMaxWidth()) {
            Text("İkinci telefon (SIM yok)")
        }
    }
}

@Composable
fun ServerUi(ctx: Context) {
    // Anahtar servis başlarken üretiliyor; kullanıcı bunu ikinci telefona yazacak.
    var key by remember { mutableStateOf(Prefs.orCreateKey(ctx)) }
    var peers by remember { mutableStateOf(Bus.names()) }

    // Bus gözlemlenebilir değil; ekran açıkken iki saniyede bir bakıyoruz.
    LaunchedEffect(Unit) {
        while (true) {
            peers = Bus.names()
            delay(2000)
        }
    }

    Column(Modifier.fillMaxSize().padding(24.dp)) {
        Spacer(Modifier.height(48.dp))
        Text("Sunucu aktif", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text("Hotspot açık kalmalı. Port ${Prefs.port(ctx)} dinleniyor.")

        Spacer(Modifier.height(12.dp))
        Text(
            if (peers.isEmpty()) "Bağlı istemci yok."
            else "Bağlı istemciler: " + peers.joinToString(", ")
        )

        // QR anahtarın yanında IP ve portu da taşıyor, istemci tahmin etmesin.
        val payload = remember(key) {
            Pairing.encode(key, Pairing.localIp(), Prefs.port(ctx))
        }
        val qr = remember(payload) { qrBitmap(payload) }

        Spacer(Modifier.height(24.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Eşleşme anahtarı")
                Text(key, style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(12.dp))
                qr?.let {
                    Image(it.asImageBitmap(), "Eşleşme kare kodu", Modifier.size(200.dp))
                    Spacer(Modifier.height(12.dp))
                }
                Text("İkinci telefonda kare kodu okut ya da anahtarı elle yaz.")
                Text(
                    "Anahtar ağdan geçmez.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Button({
            // Yeni anahtar eski istemcileri dışarıda bırakır, yeniden eşleşmek gerekir.
            key = Auth.newKey().also { Prefs.setKey(ctx, it) }
        }) { Text("Yeni anahtar üret") }
    }
}

@Composable
fun KeyEntry(ctx: Context, done: (String) -> Unit) {
    var k by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var bad by remember { mutableStateOf(false) }

    if (scanning) {
        QrScanner(
            onResult = { text ->
                val info = Pairing.decode(text)
                scanning = false
                if (info == null) {
                    bad = true
                } else {
                    // QR sunucunun adresini de taşıyor; ağ geçidi tahminine gerek kalmıyor.
                    if (info.host.isNotBlank()) Prefs.setHost(ctx, info.host)
                    Prefs.setPort(ctx, info.port)
                    done(info.key)
                }
            },
            onCancel = { scanning = false }
        )
        return
    }

    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Spacer(Modifier.height(48.dp))
        Text("Eşleşme", style = MaterialTheme.typography.headlineSmall)
        Text("Eski telefondaki kare kodu okut ya da 8 karakterlik anahtarı yaz.")

        Button({ bad = false; scanning = true }, Modifier.fillMaxWidth()) {
            Text("QR okut")
        }
        if (bad) Text("Bu kare kod Relay eşleşme kodu değil.")

        OutlinedTextField(
            k, { k = it.uppercase() }, Modifier.fillMaxWidth(),
            label = { Text("Anahtar") }, singleLine = true
        )
        Button(
            { if (k.isNotBlank()) done(k) },
            Modifier.fillMaxWidth(),
            enabled = Auth.normalize(k).length >= 8
        ) { Text("Bağlan") }
    }
}


/**
 * İstemci arayüzü. İki kademe: konuşma listesi ve tek konuşma.
 *
 * [Chats] gözlemlenebilir bir yapı değil; servisten olay geldikçe [tick]
 * artıyor ve türetilen listeler yeniden hesaplanıyor. Olaylar soket
 * thread'inden geldiği için ana thread'e post ediliyor.
 */
@Composable
fun ClientUi() {
    val ctx = LocalContext.current
    val main = remember { Handler(Looper.getMainLooper()) }
    var tick by remember { mutableIntStateOf(0) }
    var ok by remember { mutableStateOf(ClientService.connected) }
    var call by remember { mutableStateOf<JSONObject?>(null) }
    var open by remember { mutableStateOf<String?>(null) }
    var settings by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        ClientService.onEvent = { o ->
            main.post {
                when (o.optString("t")) {
                    "_state" -> ok = o.optBoolean("ok")
                    "call" -> call = if (o.optString("state") == "IDLE") null else o
                }
                tick++
            }
        }
        onDispose { ClientService.onEvent = null }
    }

    if (settings) {
        SettingsUi(ctx) { settings = false }
        return
    }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Spacer(Modifier.height(32.dp))

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(if (ok) "Bağlı" else ClientService.authError ?: "Bağlantı yok")
                // Eski telefonun pil ve sinyali; hotspot açık telefon cepte kalıyor.
                if (ok) ClientService.statusLine().takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
            }
            TextButton({ settings = true }) { Text("Ayarlar") }
        }

        call?.let { c -> CallCard(c) { call = null } }

        val current = open
        if (current == null) {
            ChatList(
                chats = remember(tick) { Chats.all() },
                onOpen = { open = it },
                onNew = { open = "" }
            )
        } else {
            ChatThread(
                key = current,
                chat = remember(tick, current) { Chats.get(current) },
                onBack = { open = null },
                onSent = { tick++ }
            )
        }
    }
}

@Composable
private fun CallCard(c: JSONObject, dismiss: () -> Unit) {
    val ringing = c.optString("state") == "RINGING"
    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(
                when (c.optString("state")) {
                    "RINGING" -> "Gelen çağrı"
                    "DIALING" -> "Aranıyor"
                    else -> "Görüşme sürüyor"
                }
            )
            Text(
                c.optString("name")
                    .ifBlank { c.optString("number").ifBlank { "Bilinmeyen" } },
                style = MaterialTheme.typography.headlineSmall
            )
            Spacer(Modifier.height(8.dp))
            // Çağrı diğer telefonda açılır, ses bu cihaza gelmez.
            Text("Ses eski telefonda kalır, konuşmak için onu al.")
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ringing) Button({
                    ClientService.send(msg("call_answer"))
                }) { Text("Cevapla") }
                Button({
                    ClientService.send(msg("call_hangup"))
                    dismiss()
                }) { Text(if (ringing) "Reddet" else "Kapat") }
            }
        }
    }
}

@Composable
private fun ColumnScope.ChatList(
    chats: List<Chats.Chat>,
    onOpen: (String) -> Unit,
    onNew: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Konuşmalar", style = MaterialTheme.typography.titleMedium)
        Button(onNew) { Text("Yeni") }
    }

    if (chats.isEmpty()) {
        Text("Henüz mesaj yok.")
        return
    }

    LazyColumn(Modifier.weight(1f)) {
        items(chats, key = { Chats.key(it.addr) }) { chat ->
            ListItem(
                headlineContent = { Text(chat.title) },
                supportingContent = {
                    chat.last?.let {
                        Text(
                            (if (it.out) "-> " else "") + it.body,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                trailingContent = { chat.last?.let { Text(clock(it.ts)) } },
                modifier = Modifier.clickable { onOpen(Chats.key(chat.addr)) }
            )
            HorizontalDivider()
        }
    }
}

/** key boş ise yeni konuşma: numara elle girilir. */
@Composable
private fun ColumnScope.ChatThread(
    key: String,
    chat: Chats.Chat?,
    onBack: () -> Unit,
    onSent: () -> Unit
) {
    var to by remember(key) { mutableStateOf(chat?.addr ?: "") }
    var body by remember(key) { mutableStateOf("") }

    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onBack) { Text("< Geri") }
        Text(chat?.title ?: "Yeni mesaj", style = MaterialTheme.typography.titleMedium)
        TextButton({
            if (to.isNotBlank()) ClientService.send(msg("call_dial", "number" to to))
        }) { Text("Ara") }
    }

    LazyColumn(Modifier.weight(1f), reverseLayout = true) {
        items(chat?.lines.orEmpty().reversed()) { line ->
            ListItem(
                overlineContent = {
                    Text((if (line.out) "Ben" else chat?.title.orEmpty()) + "  " + clock(line.ts))
                },
                headlineContent = { Text(line.body) }
            )
            HorizontalDivider()
        }
    }

    // Mevcut konuşmada numara sabit, yeni mesajda kullanıcı giriyor.
    if (chat == null) {
        OutlinedTextField(
            to, { to = it }, Modifier.fillMaxWidth(),
            label = { Text("Numara veya rehberde ara") }, singleLine = true
        )

        // Sunucudan çekilen rehber. Tam numara yazıldıysa listeyi gösterme.
        val hits = remember(to) {
            if (to.isBlank() || Directory.name(to).isNotBlank()) emptyList()
            else Directory.search(to)
        }
        if (hits.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 160.dp)) {
            items(hits) { e ->
                ListItem(
                    headlineContent = { Text(e.name) },
                    supportingContent = { Text(e.number) },
                    modifier = Modifier.clickable { to = e.number }
                )
                HorizontalDivider()
            }
        }
    }
    OutlinedTextField(
        body, { body = it }, Modifier.fillMaxWidth(), label = { Text("Mesaj") }
    )
    var failed by remember(key) { mutableStateOf(false) }

    if (failed) Text("Bağlantı yok, mesaj gönderilemedi.")

    Button({
        if (to.isNotBlank() && body.isNotBlank()) {
            // Bağlantı yokken listeye eklemek mesaj gitmiş izlenimi verirdi.
            if (ClientService.send(msg("send_sms", "to" to to, "body" to body))) {
                // Sunucu sms_out ile onaylayacak ama ekranda hemen görünsün.
                Chats.add(to, "", body, true, System.currentTimeMillis())
                body = ""
                failed = false
                onSent()
            } else {
                failed = true
            }
        }
    }, Modifier.padding(top = 8.dp)) { Text("Gönder") }
}

/**
 * İstemci ayarları. Host, port ve anahtar değişikliği bağlantıyı etkilediği
 * için kaydedince servis yeniden başlatılır.
 */
@Composable
fun SettingsUi(ctx: Context, onBack: () -> Unit) {
    var host by remember { mutableStateOf(Prefs.host(ctx)) }
    var port by remember { mutableStateOf(Prefs.port(ctx).toString()) }
    var days by remember { mutableStateOf(Prefs.historyDays(ctx).toString()) }
    var key by remember { mutableStateOf(Prefs.key(ctx)) }
    var bt by remember { mutableStateOf(Prefs.bluetooth(ctx)) }
    var btFirst by remember { mutableStateOf(Prefs.btFirst(ctx)) }
    var scanning by remember { mutableStateOf(false) }
    var bad by remember { mutableStateOf(false) }

    // Sunucu yeni anahtar ürettiğinde yeniden eşleşmek gerekiyor.
    if (scanning) {
        QrScanner(
            onResult = { text ->
                val info = Pairing.decode(text)
                scanning = false
                if (info == null) bad = true else {
                    key = info.key
                    if (info.host.isNotBlank()) host = info.host
                    port = info.port.toString()
                }
            },
            onCancel = { scanning = false }
        )
        return
    }

    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Spacer(Modifier.height(32.dp))
        Text("Ayarlar", style = MaterialTheme.typography.headlineSmall)

        OutlinedTextField(
            host, { host = it }, Modifier.fillMaxWidth(),
            label = { Text("Sunucu IP (boş = otomatik)") }, singleLine = true
        )
        OutlinedTextField(
            port, { port = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(),
            label = { Text("Port") }, singleLine = true
        )
        OutlinedTextField(
            days, { days = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(),
            label = { Text("Geçmiş (gün)") }, singleLine = true
        )
        OutlinedTextField(
            key, { key = it.uppercase() }, Modifier.fillMaxWidth(),
            label = { Text("Eşleşme anahtarı") }, singleLine = true
        )

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Bluetooth yedeği")
                Text(
                    "Hotspot kapalıysa eşleşmiş cihaz üzerinden bağlan.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(bt, { bt = it })
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Önce Bluetooth")
                Text(
                    "Radyo olarak en az tüketen yol. Menzil kısaysa kapat, " +
                            "WiFi öne geçsin.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(btFirst, { btFirst = it }, enabled = bt)
        }

        Button({ bad = false; scanning = true }, Modifier.fillMaxWidth()) {
            Text("QR ile yeniden eşleş")
        }
        if (bad) Text("Bu kare kod Relay eşleşme kodu değil.")

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({
                Prefs.setHost(ctx, host.trim())
                Prefs.setPort(ctx, port.toIntOrNull()?.coerceIn(1, 65535) ?: DEFAULT_PORT)
                Prefs.setHistoryDays(ctx, days.toIntOrNull()?.coerceIn(1, 90) ?: 3)
                Prefs.setKey(ctx, key)
                Prefs.setBluetooth(ctx, bt)
                Prefs.setBtFirst(ctx, btFirst)
                // Yeni ayarlarla bağlanması için döngünün baştan kurulması gerekiyor.
                ctx.stopService(Intent(ctx, ClientService::class.java))
                ctx.startForegroundService(Intent(ctx, ClientService::class.java))
                onBack()
            }) { Text("Kaydet") }
            TextButton(onBack) { Text("Vazgeç") }
        }

        Text("Rehberden ${Directory.size()} kayıt alındı.")

        Spacer(Modifier.height(24.dp))
        Text("Rolü sıfırlamak konuşmaları ve anahtarı da siler.")
        Button({
            ctx.stopService(Intent(ctx, ClientService::class.java))
            Prefs.setRole(ctx, "")
            Prefs.setKey(ctx, "")
            Prefs.setSeq(ctx, 0)
            Chats.clear()
            Directory.clear()
            (ctx as? Activity)?.recreate()
        }) { Text("Rolü sıfırla") }
    }
}

private val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault())

private fun clock(ts: Long): String = if (ts <= 0) "" else hhmm.format(Date(ts))
