package com.mtlive.mnotify

import android.Manifest
import android.app.AlarmManager
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/*
 * İstemcinin "Araçlar" sekmesi ve yeni yetkilerin ayar parçaları. Komutlar
 * SIM'li telefonda çalışıyor; bu ekran yalnızca isteği gönderip sunucunun
 * bildirdiği durumu (Remote) gösteriyor.
 */

// ------------------------------------------------------------ ortak parçalar

@Composable
private fun ToolCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Hint(text: String, warn: Boolean = false) = Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
)

private val whenFmt = SimpleDateFormat("d MMM HH:mm", Locale.getDefault())
private val hmFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

/** "Bugün 09:00", "Yarın 09:00", "25 Ara 09:00". */
internal fun whenLabel(ts: Long): String {
    val day = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    return when (ts) {
        in day until day + 86_400_000L -> "Bugün " + hmFmt.format(Date(ts))
        in day + 86_400_000L until day + 2 * 86_400_000L -> "Yarın " + hmFmt.format(Date(ts))
        else -> whenFmt.format(Date(ts))
    }
}

/** Sunucu bu sürümü tanımıyorsa düğme yerine bu satır. */
private const val OLD_SERVER = "SIM'li telefondaki MNotify bunu bilmiyor; önce onu güncelle (Ayarlar → Sürüm)."

// ------------------------------------------------------------ Araçlar sekmesi

@Composable
fun ColumnScope.ToolsTab(tick: Int) {
    val connected = ClientService.connected
    val caps = remember(tick) { Remote.caps }
    val flags = remember(tick) { Remote.flags }
    val events = remember(tick) { Remote.events() }

    LazyColumn(
        Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp)
    ) {
        item { StatusCard(connected, caps, flags, events, remember(tick) { Remote.bootAt }) }
        if (caps.isEmpty()) return@LazyColumn
        if ("ring" in caps) item { RingCard(connected, remember(tick) { Remote.ringing }) }
        if ("audio" in caps) item { CallAudioCard(connected, "audio" in flags) }
        if ("ussd" in caps) item { UssdCard(connected, remember(tick) { Remote.ussd() }) }
        if ("block" in caps) item {
            BlockCard(connected, remember(tick) { Remote.blocked }, remember(tick) { Remote.blockRole })
        }
        if ("sched" in caps) item { ScheduledCard(connected, remember(tick) { Remote.scheduled }) }
        if ("apps" in caps) item {
            AppsCard(connected, remember(tick) { Remote.apps }, remember(tick) { Remote.appsAccess },
                remember(tick) { Remote.notes() })
        }
        if ("fwd" in caps) item {
            ForwardCard(connected, remember(tick) { Remote.fwd }, remember(tick) { Remote.fwdResult },
                remember(tick) { Remote.fwdChat })
        }
        if ("shell" in caps) item { RemoteShellCard(connected, "adb" in flags, remember(tick) { Remote.shellResult }) }
    }
}

@Composable
private fun StatusCard(
    connected: Boolean, caps: Set<String>, flags: Set<String>, events: List<Remote.Event>, bootAt: Long
) = ToolCard("SIM'li telefon") {
    when {
        !connected && caps.isEmpty() -> Hint("Bağlanınca SIM'li telefonun durumu burada görünür.")
        caps.isEmpty() -> Hint(OLD_SERVER, warn = true)
        else -> {
            if (bootAt > 0) Hint("Son açılış: ${whenLabel(bootAt)}")
            // Yetkinin o anki hali; eksikse ne işe yaramadığı yazıyor.
            listOf(
                "smsw" to "SMS yazma: Okundu ve konuşma silme",
                "screen" to "Arama tarama rolü: numara engelleme",
                "nacc" to "Bildirim erişimi: uygulama bildirimleri",
                "fastok" to "Konum izni: hızlı aktarım",
                "adb" to "Shell bağlantısı"
            ).forEach { (f, label) ->
                Text((if (f in flags) "✓ " else "✗ ") + label, style = MaterialTheme.typography.bodyMedium)
            }
            if (!flags.containsAll(listOf("smsw", "screen", "nacc"))) Hint(
                "Eksikler SIM'li telefonda Ayarlar → \"SIM'li telefon yetkileri\"nden ya da " +
                        "\"Shell yetkisi\" kurulumuyla verilir."
            )
        }
    }
    if (events.isNotEmpty()) {
        Text("Son uyarılar", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp))
        events.take(5).forEach { e ->
            Text("${if (e.ts > 0) stamp(e.ts) + " · " else ""}${e.title}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RingCard(connected: Boolean, ringing: Boolean) = ToolCard("Telefonu bul") {
    Hint("SIM'li telefon sessizde olsa da bir dakika en yüksek alarm sesiyle çalar ve titrer.")
    if (ringing) FilledTonalButton({ ClientService.send(msg("ring", "on" to false)) }, Modifier.fillMaxWidth()) {
        Text("Durdur")
    } else Button({ ClientService.send(msg("ring", "on" to true)) }, Modifier.fillMaxWidth(), enabled = connected) {
        Text("Çaldır")
    }
}

@Composable
private fun SimChips(selected: Int, pick: (Int) -> Unit) {
    val sims = ClientService.sims
    if (sims.size < 2) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        sims.forEach { s ->
            FilterChip(
                selected = selected == s.slot,
                onClick = { pick(s.slot) },
                label = { Text(ClientService.simLabel(s.slot), maxLines = 1) }
            )
        }
    }
}

@Composable
private fun UssdCard(connected: Boolean, replies: List<Remote.UssdReply>) = ToolCard("USSD (bakiye, paket)") {
    var code by remember { mutableStateOf("") }
    var slot by remember { mutableIntStateOf(ClientService.sims.firstOrNull()?.slot ?: -1) }
    var sentAt by remember { mutableLongStateOf(0L) }
    val busy = sentAt > 0 && (replies.firstOrNull()?.ts ?: 0L) < sentAt
    // Sunucu 40 saniyede cevap vermezse kendisi "zaman aşımı" diyor; bağlantı koptuysa o da gelmez.
    LaunchedEffect(sentAt) {
        if (sentAt > 0) {
            delay(45_000)
            sentAt = 0
        }
    }
    Field(
        code, { code = it.filter { ch -> ch.isDigit() || ch == '*' || ch == '#' } }, "Kod, ör. *123#",
        Modifier.fillMaxWidth(), keyboard = KeyboardType.Phone
    )
    SimChips(slot) { slot = it }
    Button(
        {
            val sim = if (ClientService.sims.size >= 2) slot else -1
            if (ClientService.send(msg("ussd", "code" to code).sim(sim))) sentAt = System.currentTimeMillis()
        },
        Modifier.fillMaxWidth(),
        enabled = connected && UssdRules.valid(code) && !busy
    ) { Text(if (busy) "Cevap bekleniyor…" else "Gönder") }
    Hint("Yalnızca tek adımlı kodlar: menü açan kodlarda ilk ekran gelir, seçim yapılamaz.")
    replies.take(5).forEach { r ->
        Text("${r.code} · ${clock(r.ts)}", style = MaterialTheme.typography.labelMedium)
        Text(
            r.text, style = MaterialTheme.typography.bodyMedium,
            color = if (r.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
        )
    }
}

@Composable
private fun BlockCard(connected: Boolean, blocked: List<Remote.Blocked>, role: Boolean) = ToolCard("Engellenen numaralar") {
    var number by remember { mutableStateOf("") }
    Hint(
        "Engellenen numaranın SMS'i bu telefona gelmez, iletilmez. Araması sessizce reddedilir " +
                "ve SIM'li telefonun çağrı geçmişine yazılır."
    )
    if (!role) Hint(
        "Aramaları reddetmek için SIM'li telefonda \"arama tarama\" rolü gerekiyor; şu an yalnızca SMS engelleniyor.",
        warn = true
    )
    blocked.forEach { b ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(b.name.ifBlank { Directory.name(b.number) }.ifBlank { b.number })
                if (b.name.isNotBlank() || Directory.name(b.number).isNotBlank()) {
                    Text(b.number, style = MaterialTheme.typography.bodySmall)
                }
            }
            TextButton({ ClientService.send(msg("block", "number" to b.number, "on" to false)) }, enabled = connected) {
                Text("Kaldır")
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Field(number, { number = it }, "Numara", Modifier.weight(1f), keyboard = KeyboardType.Phone)
        FilledTonalButton(
            {
                if (ClientService.send(msg("block", "number" to number.trim(), "on" to true))) number = ""
            },
            enabled = connected && BlockRules.keyOf(number) != null
        ) { Text("Engelle") }
    }
}

@Composable
private fun ScheduledCard(connected: Boolean, items: List<Remote.Sched>) = ToolCard("Zamanlanmış mesajlar") {
    Hint(
        "Konuşma ekranındaki takvim düğmesiyle eklenir. SIM'li telefon zamanı gelince gönderir; " +
                "bu telefonun o an açık ya da bağlı olması gerekmez."
    )
    if (items.isEmpty()) Hint("Bekleyen mesaj yok.")
    items.forEach { s -> ScheduledRow(s, connected) }
}

@Composable
private fun ScheduledRow(s: Remote.Sched, connected: Boolean, showWho: Boolean = true) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                if (showWho) whenLabel(s.at) + " · " + displayName(s.name, s.to) else "Zamanlandı: " + whenLabel(s.at),
                style = MaterialTheme.typography.labelLarge
            )
            Text(s.body, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        TextButton({ ClientService.send(msg("sms_unschedule", "id" to s.id)) }, enabled = connected) { Text("İptal") }
    }
}

@Composable
private fun AppsCard(
    connected: Boolean, apps: List<Remote.App>, access: Boolean, notes: List<Remote.AppNote>
) = ToolCard("Uygulama bildirimleri") {
    Hint(
        "SIM'li telefondaki seçili uygulamaların bildirimleri buraya da gelir (ör. banka, " +
                "kargo, WhatsApp). SMS ve arama zaten geliyor, listede yok."
    )
    when {
        !access -> Hint("SIM'li telefonda MNotify'a bildirim erişimi verilmemiş.", warn = true)
        apps.isEmpty() -> Hint("SIM'li telefona bildirim gelen uygulamalar burada listelenir; henüz yok.")
    }
    apps.forEach { a ->
        Toggle(a.label.ifBlank { a.pkg }, a.pkg, a.on, enabled = connected) { on ->
            ClientService.send(msg("app_fwd", "p" to a.pkg, "on" to on))
        }
    }
    if (notes.isNotEmpty()) {
        Text("Son gelenler", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp))
        notes.take(3).forEach { n ->
            Text(
                "${n.app}: ${listOf(n.title, n.text).filter { it.isNotBlank() }.joinToString(" - ")}",
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** ntfy.sh herkese açık; konu adı tahmin edilemez olmalı. */
private fun randomTopic(): String {
    val chars = "abcdefghijkmnpqrstuvwxyz23456789"
    val r = SecureRandom()
    return "mn-" + (1..20).map { chars[r.nextInt(chars.length)] }.joinToString("")
}

@Composable
private fun ForwardCard(connected: Boolean, cfg: JSONObject?, result: String, foundChat: String) =
    ToolCard("İnternete iletme (Telegram / ntfy)") {
        Hint(
            "Bu telefon menzil dışındayken SIM'li telefon gelen SMS'i ve cevapsız çağrıyı kendi " +
                    "mobil verisiyle Telegram'a ya da ntfy'ye gönderir."
        )
        if (cfg == null) {
            Hint(if (connected) "Ayar bekleniyor…" else "Bağlanınca ayar görünür.")
            return@ToolCard
        }
        // Sunucudaki ayar her değişince alanlar baştan; anahtarlar maskeli geliyor, alan boş başlar.
        val key = cfg.toString()
        var on by remember(key) { mutableStateOf(cfg.optBoolean("on")) }
        var always by remember(key) { mutableStateOf(cfg.optString("mode") == "always") }
        var calls by remember(key) { mutableStateOf(cfg.optBoolean("calls", true)) }
        var apps by remember(key) { mutableStateOf(cfg.optBoolean("apps")) }
        var tgToken by remember(key) { mutableStateOf("") }
        var tgChat by remember(key) { mutableStateOf(cfg.optString("tgChat")) }
        var ntfyUrl by remember(key) { mutableStateOf(cfg.optString("ntfyUrl", "https://ntfy.sh")) }
        var ntfyTopic by remember(key) { mutableStateOf(cfg.optString("ntfyTopic")) }
        var ntfyToken by remember(key) { mutableStateOf("") }
        val clear = remember(key) { mutableStateOf(setOf<String>()) }

        LaunchedEffect(foundChat) {
            if (foundChat.isNotBlank()) {
                tgChat = foundChat
                Remote.fwdChat = ""
            }
        }

        fun body() = msg(
            "fwd_set", "on" to on, "mode" to if (always) "always" else "away", "calls" to calls, "apps" to apps,
            "tgToken" to tgToken, "tgChat" to tgChat, "ntfyUrl" to ntfyUrl, "ntfyTopic" to ntfyTopic,
            "ntfyToken" to ntfyToken, "clear" to JSONArray(clear.value.toList())
        )

        Toggle("İlet", "Kapalıyken hiçbir şey gönderilmez.", on) { on = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!always, { always = false }, label = { Text("Uzaktayken") })
            FilterChip(always, { always = true }, label = { Text("Her zaman") })
        }
        Hint(
            if (always) "Her olay gider, bu telefon bağlıyken de."
            else "Olay anında bu telefon bağlı değilse 90 saniye beklenir; o arada bağlanırsa gönderilmez."
        )
        Toggle("Cevapsız çağrılar", "SMS her zaman gider.", calls) { calls = it }
        Toggle("Uygulama bildirimleri", "Yukarıda seçili uygulamalarınki.", apps) { apps = it }

        Text("Telegram", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp))
        val tgMask = cfg.optString("tgToken")
        Field(tgToken, { tgToken = it.trim() }, if (tgMask.isBlank()) "Bot anahtarı" else "Bot anahtarı (kayıtlı $tgMask)", Modifier.fillMaxWidth())
        Field(tgChat, { tgChat = it.trim() }, "Sohbet kimliği", Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ ClientService.send(msg("fwd_find_chat", "token" to tgToken)) }, enabled = connected) {
                Text("Sohbet kimliğini bul")
            }
            if (tgMask.isNotBlank()) TextButton({ clear.value = clear.value + "tgToken"; tgChat = "" }) { Text("Telegram'ı sil") }
        }
        Hint("BotFather'dan bir bot oluştur, anahtarını yaz, bota Telegram'dan bir mesaj at ve \"Sohbet kimliğini bul\"a bas.")

        Text("ntfy", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp))
        Field(ntfyUrl, { ntfyUrl = it.trim() }, "Sunucu", Modifier.fillMaxWidth(), keyboard = KeyboardType.Uri)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(ntfyTopic, { ntfyTopic = it.trim() }, "Konu", Modifier.weight(1f))
            TextButton({ ntfyTopic = randomTopic() }) { Text("Rastgele") }
        }
        val ntfyMask = cfg.optString("ntfyToken")
        Field(ntfyToken, { ntfyToken = it.trim() }, if (ntfyMask.isBlank()) "Erişim anahtarı (isteğe bağlı)" else "Erişim anahtarı (kayıtlı $ntfyMask)", Modifier.fillMaxWidth())
        Hint(
            "Telefona ntfy uygulamasını kurup aynı konuya abone ol. ntfy.sh herkese açık: konuyu bilen " +
                    "mesajları okuyabilir, \"Rastgele\" tahmin edilemez bir ad üretir. Metinler Telegram'ın ya da " +
                    "ntfy sunucusunun üstünden geçer."
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ ClientService.send(body()) }, Modifier.weight(1f), enabled = connected) { Text("Kaydet") }
            OutlinedButton(
                {
                    ClientService.send(body())
                    ClientService.send(msg("fwd_test"))
                },
                Modifier.weight(1f), enabled = connected
            ) { Text("Kaydet ve dene") }
        }
        if (result.isNotBlank()) Text(result, style = MaterialTheme.typography.bodySmall)
    }

@Composable
private fun RemoteShellCard(connected: Boolean, adb: Boolean, result: String) = ToolCard("SIM'li telefonda shell") {
    Hint(
        if (adb) "SIM'li telefon kendi hata ayıklama bağlantısına bağlı. Eksik izinler buradan yeniden verilebilir."
        else "SIM'li telefonda shell bağlantısı yok. Orada Ayarlar → \"Shell yetkisi\"nden bir kez kurulur; " +
                "Android 10'da önce bilgisayardan `adb tcpip 5555` gerekiyor (her yeniden başlatmada)."
    )
    OutlinedButton({ ClientService.send(msg("shell_setup")) }, Modifier.fillMaxWidth(), enabled = connected) {
        Text("SIM'li telefonda izinleri kur")
    }
    if (result.isNotBlank()) Text(result, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
}

// ------------------------------------------------------------ konuşma ekranı

/** Açık konuşmanın üst çubuk menüsü: engelle ve sil. */
@Composable
fun ChatMenu(chat: Chats.Chat, close: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val blocked = Remote.isBlocked(chat.addr)
    val canBlock = Remote.has("block")
    val canDelete = Remote.has("del")
    IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "Diğer") }
    DropdownMenu(menu, { menu = false }) {
        DropdownMenuItem(
            text = { Text(if (blocked) "Engeli kaldır" else "Engelle") },
            enabled = canBlock && ClientService.connected,
            onClick = {
                menu = false
                ClientService.send(msg("block", "number" to chat.addr, "on" to !blocked))
                if (!blocked) close()
            }
        )
        DropdownMenuItem(
            text = { Text("Konuşmayı sil") },
            enabled = canDelete && ClientService.connected,
            onClick = { menu = false; confirm = true }
        )
        if (!canBlock || !canDelete) DropdownMenuItem(
            text = { Text("SIM'li telefonu güncelle", style = MaterialTheme.typography.bodySmall) },
            enabled = false, onClick = {}
        )
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Konuşma silinsin mi?") },
        text = {
            Text(
                "${chat.title} ile bütün mesajlar SIM'li telefonun SMS kaydından da silinir; geri alınamaz." +
                        if (!Remote.flag("smsw")) "\n\nSIM'li telefonda SMS yazma izni yok, silme çalışmayacak." else ""
            )
        },
        confirmButton = {
            TextButton({
                confirm = false
                // Konuşma sunucu "silindi" deyince listeden kalkıyor; boş bir
                // "yeni mesaj" ekranında kalınmasın diye listeye dönülür.
                if (ClientService.send(msg("sms_delete", "addr" to chat.addr))) close()
            }) { Text("Sil") }
        },
        dismissButton = { TextButton({ confirm = false }) { Text("Vazgeç") } }
    )
}

/** Mesajı şimdi değil, seçilen zamanda gönder. */
@Composable
fun ScheduleButton(to: String, body: String, sim: Int, done: (String?) -> Unit) {
    val ctx = LocalContext.current
    if (!Remote.has("sched")) return
    IconButton(
        {
            val now = Calendar.getInstance()
            // Saat seçicide varsayılan: on dakika sonrası.
            val soon = Calendar.getInstance().apply { add(Calendar.MINUTE, 10) }
            DatePickerDialog(ctx, { _, y, m, d ->
                TimePickerDialog(ctx, { _, h, min ->
                    val at = Calendar.getInstance().apply {
                        set(y, m, d, h, min, 0)
                        set(Calendar.MILLISECOND, 0)
                    }.timeInMillis
                    val why = ScheduleRules.reject(at, System.currentTimeMillis(), Remote.scheduled.size)
                    if (why != null) done("Zamanlanamadı: $why")
                    else if (!ClientService.send(
                            msg("sms_schedule", "id" to UUID.randomUUID().toString(), "to" to to, "body" to body, "at" to at)
                                .sim(sim)
                        )
                    ) done("Bağlantı yok, zamanlanamadı.")
                    else done(null)
                }, soon.get(Calendar.HOUR_OF_DAY), soon.get(Calendar.MINUTE), true).show()
            }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH)).apply {
                datePicker.minDate = now.timeInMillis - 1000
            }.show()
        },
        enabled = to.isNotBlank() && body.isNotBlank() && ClientService.connected
    ) { Icon(Icons.Default.DateRange, "Zamanla") }
}

/** Konuşmanın bekleyen zamanlanmış mesajları; giriş alanının üstünde. */
@Composable
fun ScheduledStrip(addr: String, tick: Int) {
    val items = remember(addr, tick) { if (addr.isBlank()) emptyList() else Remote.scheduledFor(addr) }
    items.forEach { s -> ScheduledRow(s, ClientService.connected, showWho = false) }
}

// ------------------------------------------------------------ ayarlar

/** SIM'li telefonda yeni özelliklerin istediği izinler; her biri ayrı ve isteğe bağlı. */
@Composable
fun ServerPermsSection(ctx: Context) {
    var tick by remember { mutableIntStateOf(0) }
    val refresh = { tick++ }
    val role = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }
    // Ayar ekranından dönüşte de tazelensin.
    LaunchedEffect(Unit) {
        while (true) {
            delay(1500)
            tick++
        }
    }
    val smsw = remember(tick) { Sms.canWrite(ctx) }
    val screen = remember(tick) { Blocked.hasRole(ctx) }
    val nacc = remember(tick) { AppNotifs.access(ctx) }
    val fast = remember(tick) { FastAp.permitted(ctx) }
    val loc = remember(tick) { FastAp.locationOk(ctx) }
    val exact = remember(tick) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ctx.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    }

    Section("SIM'li telefon yetkileri")
    Hint("Hepsi isteğe bağlı; verilmeyen özellik çalışmaz, köprünün geri kalanı etkilenmez. Shell yetkisi kuruluysa hepsini o verir.")

    PermRow(
        "SMS yazma", "İkinci telefonda Okundu ve konuşma silme bu telefona da işlensin. " +
                "Varsayılan SMS uygulaması olmadan da Shell kurulumu verebiliyor.", smsw, null
    ) {}
    PermRow("Arama tarama rolü", "Engellenen numaraların araması reddedilsin.", screen, "Rolü iste") {
        val rm = ctx.getSystemService(RoleManager::class.java)
        if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) {
            role.launch(rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
        }
    }
    PermRow("Bildirim erişimi", "Seçilen uygulamaların bildirimleri ikinci telefona gitsin.", nacc, "Ayarı aç") {
        val detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(ctx, NotifListener::class.java).flattenToString()
            ) else null
        openSettings(ctx, *listOfNotNull(detail, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)).toTypedArray())
    }
    PermRow(
        "Konum izni", "Hızlı aktarım için geçici yerel WiFi açabilmek (konum okunmuyor; Android 12'ye kadar şart)." +
                if (fast && !loc) " Konum servisi de açık olmalı." else "",
        fast && loc, if (!fast) "İzin ver" else "Konumu aç"
    ) {
        if (!fast) perm.launch(fastPerms())
        else openSettings(ctx, Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PermRow(
        "Tam zamanlı alarm", "Zamanlanmış SMS dakikasında gitsin; yoksa birkaç dakika kayabilir.", exact, "Ayarı aç"
    ) {
        openSettings(ctx, Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${ctx.packageName}")))
    }
}

internal fun fastPerms(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

@Composable
private fun PermRow(title: String, desc: String, ok: Boolean, action: String?, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text((if (ok) "✓ " else "✗ ") + title)
            Hint(desc)
        }
        if (!ok && action != null) TextButton(onAction) { Text(action) }
    }
}

/**
 * Shizuku'suz shell yetkisi: uygulama telefonun kendi hata ayıklama
 * bağlantısına bağlanıyor. Bkz. Adb.kt.
 */
@Composable
fun ShellSection(ctx: Context, role: String) {
    var status by remember { mutableStateOf(Adb.status) }
    var output by remember { mutableStateOf(Adb.output) }
    var busy by remember { mutableStateOf(Adb.busy) }
    LaunchedEffect(Unit) {
        while (true) {
            status = Adb.status
            output = Adb.output
            busy = Adb.busy
            delay(700)
        }
    }
    Section("Shell yetkisi (Shizuku'suz)")
    Hint(
        if (Adb.tls)
            "MNotify telefonun kendi kablosuz hata ayıklamasına bağlanıp kendine normal uygulamanın " +
                    "alamadığı izinleri verir" + (if (role == "server") " (SMS yazma, arama tarama, bildirim erişimi)" else "") +
                    ". Geliştirici seçenekleri → Kablosuz hata ayıklama açık olmalı ve telefon bir WiFi'a bağlı olmalı. " +
                    "İlk sefer: \"Eşleş\"e bas, açılan ekranda \"Eşleşme koduyla cihaz eşle\"yi seç, kodu bildirime yaz."
        else
            "Bu Android sürümünde kablosuz hata ayıklama yok. Telefon USB ile bilgisayara bağlıyken bir kez " +
                    "`adb tcpip 5555` çalıştır, sonra \"Bağlan ve kur\"a bas; telefonda çıkan hata ayıklama " +
                    "sorusunda \"Her zaman izin ver\"i işaretleyip onayla (işaretsiz onay işe yaramaz). Telefon yeniden " +
                    "başlayınca tcpip kapanır, ama verilen izinler kalır."
    )
    Hint("Yalnızca uygulamanın içindeki sabit komutlar çalışır; ikinci telefondan komut gönderilemez.")
    Text("Durum: $status", style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (Adb.tls) OutlinedButton({ Adb.startPairing(ctx) }, enabled = !busy) { Text("Eşleş") }
        FilledTonalButton({ Adb.connectAndSetup(ctx) }, enabled = !busy) { Text("Bağlan ve kur") }
        TextButton({ Adb.probe(ctx) }, enabled = !busy) { Text("Yetki testi") }
    }
    if (output.isNotBlank()) Text(output, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
}

/** SIM'li telefonda çağrı sesi köprüsünün anahtarı. Bkz. CallAudio.kt. */
@Composable
fun CallAudioSection(ctx: Context) {
    var on by remember { mutableStateOf(Prefs.callAudio(ctx)) }
    var quiet by remember { mutableStateOf(Prefs.callQuiet(ctx)) }
    Section("Çağrı sesi (deneysel)")
    if (Build.VERSION.SDK_INT < 33) {
        Hint("Çağrı sesini ikinci telefona taşımak için SIM'li telefonda Android 13 ya da üstü gerekiyor.")
        return
    }
    Toggle(
        "Görüşme sesini ikinci telefona ver",
        "Shell yetkisi kurulu ve kablosuz hata ayıklama açık olmalı. Açıkken eşleşmiş telefon görüşmeleri " +
                "duyabilir ve konuşabilir. Çalışması telefon modeline bağlı; önce \"Yetki testi\"ne bak.",
        on
    ) {
        on = it
        Prefs.setCallAudio(ctx, it)
        if (it) AudioHost.warm(ctx) else AudioHost.stop("köprü kapatıldı")
    }
    if (on) Toggle(
        "Bu telefonu sustur",
        "Ses ikinci telefondayken buradaki kulaklık, mümkünse mikrofon da susar. Karşı taraf seni duymazsa kapat.",
        quiet
    ) {
        quiet = it
        Prefs.setCallQuiet(ctx, it)
    }
}

/** İkinci telefonda: köprünün durumu ve çağrısız deneme. */
@Composable
private fun CallAudioCard(connected: Boolean, on: Boolean) = ToolCard("Çağrı sesi (deneysel)") {
    val ctx = LocalContext.current
    Hint(
        if (on) "Açık. Çağrıyı cevaplayınca ya da görüşme sırasında \"Ses burada\"ya basınca bu telefondan konuşursun. " +
                "Test: konuş, sesin bir saniye sonra geri gelir (çağrı gerekmez, kulaklık önerilir)."
        else "Kapalı. SIM'li telefonda Ayarlar → \"Çağrı sesi\"nden açılır."
    )
    if (on) OutlinedButton(
        { ctx.startActivity(AudioCallActivity.intent(ctx, test = true)) }, Modifier.fillMaxWidth(), enabled = connected
    ) { Text("Köprüyü test et") }
}

/** Sürüm bölümündeki hızlı aktarım anahtarı; istemcide izin de ister. */
@Composable
fun FastToggle(ctx: Context) {
    var on by remember { mutableStateOf(Prefs.fast(ctx)) }
    var ok by remember { mutableStateOf(FastAp.permitted(ctx)) }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ok = FastAp.permitted(ctx)
    }
    Toggle(
        "Hızlı aktarım (yerel WiFi)",
        "Bluetooth'la bağlıyken güncelleme geçici bir WiFi ağından saniyeler içinde gider. SIM'li telefonda " +
                "konum izni, bu telefonda ağa katılma onayı gerekir; olmazsa Bluetooth'tan gider.",
        on
    ) {
        on = it
        Prefs.setFast(ctx, it)
        if (it && !ok) perm.launch(fastPerms())
    }
    // Anahtar yalnızca gönderen tarafı ilgilendiriyor; ağa katılan telefon izni
    // anahtar kapalıyken de ister. Anahtar önceden açıksa izin istemenin tek yolu bu.
    if (!ok) TextButton({ perm.launch(fastPerms()) }) {
        Text(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) "Hızlı aktarım için yakındaki cihazlar izni ver"
            else "Hızlı aktarım için konum izni ver"
        )
    }
}
