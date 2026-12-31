package com.mtlive.mnotify

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.concurrent.thread
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.TimeZone
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    companion object {
        /**
         * Ekranda mı. Arka plandan etkinlik başlatılamıyor; kurulum onayı
         * ekran açıksa doğrudan, değilse bildirimle geliyor. Bkz. ApkShare.
         */
        @Volatile
        var visible = false
    }

    override fun onResume() {
        super.onResume()
        visible = true
    }

    override fun onPause() {
        visible = false
        super.onPause()
    }

    private lateinit var perms: ActivityResultLauncher<Array<String>>

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        enableEdgeToEdge()

        perms = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { askBatteryExemption() }

        ask()
        ensureService()

        setContent {
            MNotifyTheme {
                var role by remember { mutableStateOf(Prefs.role(this)) }
                var keyed by remember { mutableStateOf(Prefs.key(this).isNotBlank()) }

                when {
                    role.isBlank() -> RolePicker { r ->
                        Prefs.setRole(this, r)
                        role = r
                        keyed = Prefs.key(this).isNotBlank()
                        // İstemci önce anahtarı girmeli, servisi ondan sonra başlatıyoruz.
                        if (r == "server") startForegroundService(
                            Intent(this, ServerService::class.java)
                        )
                    }

                    role == "server" -> ServerScreen(this) { role = "" }

                    !keyed -> PairScreen(this) { k ->
                        Prefs.setKey(this, k)
                        keyed = true
                        startForegroundService(Intent(this, ClientService::class.java))
                    }

                    else -> ClientScreen { role = "" }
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
     * Açılışta eksik olan bütün izinler isteniyor, rol ayrımı yapılmadan.
     *
     * Rol ayarlardan değiştirilebildiği için role göre istemek, sunucuya
     * geçildiğinde izinlerin eksik kalmasına yol açıyordu. Zaten verilmiş
     * izinler listeden düşürülüyor, yani her açılışta diyalog çıkmıyor.
     */
    private fun ask() {
        val want = mutableListOf(
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            want += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            want += Manifest.permission.BLUETOOTH_CONNECT
        }

        val missing = want.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) askBatteryExemption() else perms.launch(missing.toTypedArray())
    }

    /**
     * Pil optimizasyonu muafiyeti. Ekran kapalıyken bağlantının ayakta kalması
     * için izinler kadar önemli; muaf değilken sistem servisi kısıtlıyor.
     */
    private fun askBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            // Pil muafiyeti alınmış; sıradaki açılışta bir sonraki özel erişim.
            askFullScreen()
            return
        }
        runCatching {
            @SuppressLint("BatteryLife")
            val i = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(i)
        }
    }

    /**
     * Android 14+ tam ekran bildirimi ayrı bir özel erişim olarak yönetiyor.
     * Kapalıysa çalan çağrı kilitli ekranda yalnızca sessiz bir satır oluyor,
     * ekran yanmıyor. Sistem ayar sayfası açılır, kullanıcı anahtarı kendisi
     * çevirir.
     */
    private fun askFullScreen() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.canUseFullScreenIntent()) return
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }
}

// ------------------------------------------------------------- ortak parçalar

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Bar(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {}
) {
    TopAppBar(
        title = { Text(title, fontWeight = FontWeight.SemiBold) },
        navigationIcon = {
            if (onBack != null) IconButton(onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Geri")
            }
        },
        actions = { actions() }
    )
}

/** Bağlantı durumunu tek bakışta veren renkli şerit. */
@Composable
private fun StatusStrip(ok: Boolean, detail: String) {
    val bg = if (ok) MaterialTheme.colorScheme.primaryContainer
    else MaterialTheme.colorScheme.errorContainer
    val fg = if (ok) MaterialTheme.colorScheme.onPrimaryContainer
    else MaterialTheme.colorScheme.onErrorContainer

    Surface(color = bg, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(8.dp).background(fg, CircleShape))
            Spacer(Modifier.size(10.dp))
            Text(detail, color = fg, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/**
 * Uygulama genelinde tek tip giriş alanı: yuvarlak köşe, baştaki ikon ve
 * doluyken beliren temizle düğmesi.
 */
@Composable
internal fun Field(
    value: String,
    onValue: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    keyboard: KeyboardType = KeyboardType.Text
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        modifier = modifier,
        label = { Text(label) },
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
        leadingIcon = icon?.let { { Icon(it, null) } },
        trailingIcon = {
            if (value.isNotEmpty()) IconButton({ onValue("") }) {
                Icon(Icons.Default.Close, "Temizle")
            }
        },
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done)
    )
}

/** İki listenin de kullandığı boş durum metni. */
@Composable
private fun ColumnScope.EmptyHint(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge
        )
    }
}

/** Yüzen düğmenin son satırı örtmemesi için listelerin alt boşluğu. */
private val listBottom = PaddingValues(bottom = 88.dp)

/** İsmin baş harfiyle daire. Rehber fotoğrafı istemciye gelmiyor. */
@Composable
internal fun Avatar(name: String, size: Dp = 44.dp) {
    val letter = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    // Renk isimden türüyor: aynı kişi her yerde aynı renkte, liste tek renk
    // dairelerden oluşan bir sütun olmuyor.
    val tone = avatarTones[(name.hashCode() and 0x7fffffff) % avatarTones.size]
    Box(
        Modifier.size(size).background(tone.copy(alpha = 0.22f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            letter,
            color = tone,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.titleMedium
        )
    }
}

private val avatarTones = listOf(
    Color(0xFF4F8DF5), Color(0xFF2FA58E), Color(0xFFE2725B), Color(0xFF9A6FD8),
    Color(0xFFD99A2B), Color(0xFF3F9FD0), Color(0xFFD0639F), Color(0xFF63A84F)
)

// ------------------------------------------------------------- rol seçimi

@Composable
fun RolePicker(pick: (String) -> Unit) {
    Scaffold(topBar = { Bar("MNotify") }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                "Bu cihaz hangisi?",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "Aynı uygulama iki telefona da kurulur. SIM'in takılı olduğu " +
                        "telefon sunucu, diğeri istemci olur.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            RoleCard(
                "SIM'li telefon",
                "Mesajları ve çağrıları yakalar, diğerine iletir."
            ) { pick("server") }
            RoleCard(
                "İkinci telefon",
                "Bildirimleri gösterir, buradan cevap yazılır."
            ) { pick("client") }
        }
    }
}

@Composable
private fun RoleCard(title: String, desc: String, onClick: () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(20.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                desc,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ------------------------------------------------------------- sunucu ekranı

@Composable
fun ServerScreen(ctx: Context, onRoleReset: () -> Unit) {
    // Anahtarı servis üretir; ekran yalnızca okur. Servis daha yeni başladıysa
    // bir an boş görünebilir, o yüzden kısa aralıkla tazeleniyor.
    var key by remember { mutableStateOf(Prefs.key(ctx)) }
    var peers by remember { mutableStateOf(Bus.names()) }
    var settings by remember { mutableStateOf(false) }

    // Bus gözlemlenebilir değil; ekran açıkken iki saniyede bir bakılıyor.
    LaunchedEffect(Unit) {
        while (true) {
            peers = Bus.names()
            if (key.isBlank()) key = Prefs.key(ctx)
            delay(2000)
        }
    }

    if (settings) {
        BackHandler { settings = false }
        SettingsScreen(ctx, "server", { settings = false }, onRoleReset)
        return
    }

    val payload = remember(key) { Pairing.encode(key, Pairing.localIp(), Prefs.port(ctx)) }
    val qr = remember(payload) { qrBitmap(payload) }

    Scaffold(topBar = {
        Bar("Sunucu") {
            IconButton({ settings = true }) { Icon(Icons.Default.Settings, "Ayarlar") }
        }
    }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            StatusStrip(
                ok = peers.isNotEmpty(),
                detail = if (peers.isEmpty()) "Port ${Prefs.port(ctx)} dinleniyor, istemci yok"
                else "Bağlı: " + peers.joinToString(", ")
            )

            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.fillMaxWidth().padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "EŞLEŞME ANAHTARI",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        key,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 30.sp,
                        letterSpacing = 4.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(16.dp))
                    qr?.let {
                        // Kare kod her temada okunabilsin diye beyaz zemin.
                        Surface(shape = RoundedCornerShape(12.dp), color = Color.White) {
                            Image(
                                it.asImageBitmap(), "Eşleşme kare kodu",
                                Modifier.size(210.dp).padding(8.dp)
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                    Text(
                        "İkinci telefonda kare kodu okut ya da anahtarı elle yaz.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            OutlinedButton(
                { key = Auth.newKey().also { Prefs.setKey(ctx, it) } },
                Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text("Yeni anahtar üret")
            }
            Text(
                "Yeni anahtar bağlı istemcileri dışarıda bırakır, yeniden eşleşmek gerekir.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ------------------------------------------------------------- eşleşme

@Composable
fun PairScreen(ctx: Context, done: (String) -> Unit) {
    var k by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var bad by remember { mutableStateOf(false) }

    if (scanning) {
        QrScanner(
            onResult = { text ->
                val info = Pairing.decode(text)
                scanning = false
                if (info == null) bad = true else {
                    // QR'daki adres öğrenilen adres sayılır: bayatlarsa mDNS
                    // onu değiştirebilsin diye host değil found alanına yazılır.
                    if (info.host.isNotBlank()) Prefs.setFound(ctx, info.host)
                    Prefs.setPort(ctx, info.port)
                    done(info.key)
                }
            },
            onCancel = { scanning = false }
        )
        return
    }

    Scaffold(topBar = { Bar("Eşleşme") }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                "SIM'li telefondaki kare kodu okut ya da 8 karakterlik anahtarı yaz.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button({ bad = false; scanning = true }, Modifier.fillMaxWidth()) {
                Text("QR okut")
            }
            if (bad) Text(
                "Bu kare kod MNotify eşleşme kodu değil.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium
            )

            HorizontalDivider(Modifier.padding(vertical = 4.dp))

            Field(
                k, { k = it.uppercase() }, "Anahtar",
                Modifier.fillMaxWidth(), icon = Icons.Default.Lock
            )
            FilledTonalButton(
                { if (k.isNotBlank()) done(k) },
                Modifier.fillMaxWidth(),
                enabled = Auth.normalize(k).length >= 8
            ) { Text("Bağlan") }
        }
    }
}

// ------------------------------------------------------------- istemci ekranı

/**
 * İstemci arayüzü. İki kademe: konuşma listesi ve tek konuşma.
 *
 * Depolar gözlemlenebilir değil; [Stores] değişimi duyuruyor ve [tick] o sinyalle
 * artıp türetilen listeleri yeniden hesaplatıyor. Tazeleme kaynağı olayın
 * kendisi değil verinin değişmesi: bildirimden hızlı cevap yazma yolu servisten
 * hiç geçmiyor ama depoyu değiştirdiği için artık o da ekrana yansıyor.
 *
 * Sinyal soket thread'inden ve yayın alıcılarından gelebildiği için ana thread'e
 * post ediliyor.
 */
@Composable
fun ClientScreen(onRoleReset: () -> Unit) {
    val ctx = LocalContext.current
    val main = remember { Handler(Looper.getMainLooper()) }
    var tick by remember { mutableIntStateOf(0) }
    var ok by remember { mutableStateOf(ClientService.connected) }
    var call by remember { mutableStateOf<JSONObject?>(null) }
    var open by remember { mutableStateOf<String?>(null) }
    var settings by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf(ClientService.statusLine()) }
    var noNet by remember { mutableStateOf(false) }

    // Bluetooth'la bağlıyken bu telefonun interneti var mı, ekran açıkken
    // izleniyor; tethering'i kullanıcı sistem ayarından açınca uyarı kalkar.
    LaunchedEffect(ok) {
        while (ok && ClientService.transport == "bt") {
            noNet = !hasInternet(ctx)
            delay(5000)
        }
        noNet = false
    }

    DisposableEffect(Unit) {
        // Veri değişimi -> listeleri tazele.
        Stores.observe { main.post { tick++ } }

        // Servis olayları yalnızca depoya girmeyen durumu taşıyor.
        ClientService.onEvent = { o ->
            main.post {
                when (o.optString("t")) {
                    "_state" -> ok = o.optBoolean("ok")
                    "status" -> status = ClientService.statusLine()
                    "call" -> call = if (o.optString("state") == "IDLE") null else o
                }
            }
        }
        onDispose {
            ClientService.onEvent = null
            Stores.observe(null)
        }
    }

    if (settings) {
        BackHandler { settings = false }
        SettingsScreen(ctx, "client", { settings = false }, onRoleReset)
        return
    }

    val current = open
    if (current != null) BackHandler { open = null }
    val chat = remember(tick, current) {
        current?.takeIf { it.isNotBlank() }?.let { Chats.get(it) }
    }
    // Her tazelemede yeni liste: Chat nesnesi aynı kaldığı için konuşma ekranı
    // atlanıyor, açıkken gelen mesaj görünmüyordu.
    val lines = remember(tick, current) {
        current?.takeIf { it.isNotBlank() }?.let { Chats.lines(it) }.orEmpty()
    }

    // Açılan konuşma okunmuş sayılır, bildirimi de kalkar.
    LaunchedEffect(current, tick) {
        current?.takeIf { it.isNotBlank() }?.let { ClientService.read(ctx, it) }
    }
    val missed = remember(tick) { Calls.missedCount() }
    val unread = remember(tick) { Chats.unreadTotal() }

    Scaffold(
        topBar = {
            if (current == null) Bar("MNotify") {
                IconButton({ settings = true }) { Icon(Icons.Default.Settings, "Ayarlar") }
            } else Bar(chat?.title ?: "Yeni mesaj", onBack = { open = null }) {
                if (chat != null) ChatMenu(chat) { open = null }
            }
        },
        floatingActionButton = {
            if (current == null && tab != 2) FloatingActionButton({ open = "" }) {
                Icon(Icons.Default.Add, "Yeni mesaj")
            }
        },
        bottomBar = {
            if (current == null) NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Counted(unread) { Icon(Icons.Default.Email, null) } },
                    label = { Text("Mesajlar") }
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Counted(missed) { Icon(Icons.Default.Call, null) } },
                    label = { Text("Çağrılar") }
                )
                // SIM'li telefondaki araçlar: bul, USSD, engelleme, zamanlama, iletim.
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Default.Build, null) },
                    label = { Text("Araçlar") }
                )
            }
        }
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(horizontal = 12.dp)) {
            StatusStrip(
                ok = ok,
                detail = when {
                    !ok -> ClientService.authError ?: "Bağlantı yok"
                    // Pil ve sinyal bu telefonun değil, SIM'li telefonun.
                    else -> listOf(
                        "SIM'li telefon",
                        when (ClientService.transport) {
                            "bt" -> "Bluetooth"
                            "ble" -> "Bluetooth LE"
                            "wifi" -> "WiFi"
                            else -> ""
                        },
                        status
                    ).filter { it.isNotBlank() }.joinToString("  ·  ")
                }
            )
            Spacer(Modifier.height(8.dp))

            if (noNet) NoInternetHint(ctx)
            call?.let { c -> CallCard(c) { call = null } }

            if (current == null) {
                // Sekmeye bakıldığında cevapsızlar görülmüş sayılır; yoksa rozet
                // sonsuza dek birikiyordu.
                LaunchedEffect(tab, tick) { if (tab == 1) Calls.markSeen() }
                when (tab) {
                    // Engellenen numaranın eski konuşması listede kalmasın; engel kalkınca geri gelir.
                    0 -> ChatList(remember(tick) { Chats.all().filterNot { Remote.isBlocked(it.addr) } }) { open = it }
                    1 -> CallList(remember(tick) { Calls.all() }) { open = it }
                    else -> ToolsTab(tick)
                }
            } else {
                ChatThread(current, chat, lines, tick)
            }
        }
    }
}

/** Sayı sıfırdan büyükse ikonun köşesinde rozet. */
@Composable
private fun Counted(n: Int, icon: @Composable () -> Unit) {
    if (n <= 0) icon()
    else BadgedBox(badge = { Badge { Text(if (n > 99) "99+" else n.toString()) } }) { icon() }
}

/**
 * Bluetooth üzerinden bağlıyken bu telefonun interneti yoksa gösterilir.
 *
 * Uygulama tethering'i kendisi açamıyor, karşı cihazı PAN'a da bağlayamıyor;
 * ikisi de sistem izni istiyor. Yapılabilecek tek şey kullanıcıyı doğru
 * sistem ayarına götürmek - bir kez ayarlanınca kalıyor.
 */
@Composable
private fun NoInternetHint(ctx: Context) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        )
    ) {
        Column(Modifier.padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
            Text("Bluetooth'la bağlısın, internet yok", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                "SIM'li telefonda Bluetooth internet paylaşımı, burada \"${ClientService.peer}\" " +
                        "için \"İnternet erişimi\" açılırsa internet de bu bağlantıdan gelir.",
                style = MaterialTheme.typography.bodySmall
            )
            TextButton(
                { openSettings(ctx, Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
                Modifier.align(Alignment.End)
            ) { Text("Bluetooth ayarları") }
        }
    }
    Spacer(Modifier.height(8.dp))
}

/** Etkin ağ gerçekten internete çıkıyor mu (doğrulanmış), yalnızca bağlı mı. */
private fun hasInternet(ctx: Context): Boolean {
    val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return true
    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

/**
 * Sıradaki ilk açılabilen sistem ayar ekranı; üreticiler bazı eylemleri
 * taşımıyor. Ekran kendi görevimizde açılıyor ki geri tuşu uygulamaya dönsün;
 * ayrı görev açmak Samsung'da Ayarlar'ın en son kaldığı sayfayı öne
 * getiriyordu.
 */
internal fun openSettings(ctx: Context, vararg intents: Intent) {
    for (i in intents) {
        try {
            if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            return
        } catch (ignored: Exception) {
            // Eylemi karşılayan yok ya da bileşen dışa kapalı; sıradakine geç.
        }
    }
}

/**
 * Sistemin internet paylaşımı ekranı. Eylem adı gizli API ve LG'de yok;
 * bileşen adı AOSP'den geliyor ve orada da açılıyor. İkisi de tutmazsa
 * ağ ayarlarının ana sayfası, paylaşım orada bir dokunuş uzakta.
 */
private fun tetherIntents() = arrayOf(
    Intent("android.settings.TETHER_SETTINGS"),
    Intent().setClassName(
        "com.android.settings", "com.android.settings.Settings\$TetherSettingsActivity"
    ),
    Intent(Settings.ACTION_WIRELESS_SETTINGS)
)

@Composable
private fun CallCard(c: JSONObject, dismiss: () -> Unit) {
    val ctx = LocalContext.current
    val ringing = c.optString("state") == "RINGING"
    val sim = ClientService.simLabel(c.optInt("sim", -1).takeIf { it >= 0 } ?: Calls.openSim())
    ElevatedCard(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer
        )
    ) {
        Column(Modifier.padding(18.dp)) {
            Text(
                when (c.optString("state")) {
                    "RINGING" -> "GELEN ÇAĞRI"
                    "DIALING" -> "ARANIYOR"
                    else -> "GÖRÜŞME SÜRÜYOR"
                },
                style = MaterialTheme.typography.labelMedium
            )
            Spacer(Modifier.height(6.dp))
            Text(
                displayName(c.optString("name"), c.optString("number")),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold
            )
            if (sim.isNotBlank()) Text(sim, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.height(4.dp))
            // Ses köprüsü kapalıysa çağrı diğer telefonda açılır, ses bu cihaza gelmez.
            val voice = Remote.flag("audio")
            Text(
                if (!voice) "Ses SIM'li telefonda kalır, konuşmak için onu al."
                else if (ringing) "Cevaplayınca ses bu telefona gelir."
                else if (CallAudioService.active) "Ses bu telefonda."
                else "Ses SIM'li telefonda; istersen buraya al.",
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (voice && !ringing) Button({ ctx.startActivity(AudioCallActivity.intent(ctx)) }) {
                    Icon(Icons.Default.Call, null, Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text(if (CallAudioService.active) "Ses ekranı" else "Ses burada")
                }
                if (ringing) Button({
                    if (voice) ctx.startActivity(AudioCallActivity.intent(ctx, answer = true))
                    else ClientService.answer(ctx)
                }) {
                    Icon(Icons.Default.Call, null, Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text("Cevapla")
                }
                OutlinedButton({
                    // Çalarken kapatmak reddetmek; cevapsız sayılmasın.
                    if (ringing) Calls.rejectOpen()
                    ClientService.send(msg("call_hangup"))
                    dismiss()
                }) {
                    Icon(Icons.Default.Close, null, Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text(if (ringing) "Reddet" else "Kapat")
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.ChatList(chats: List<Chats.Chat>, onOpen: (String) -> Unit) {
    if (chats.isEmpty()) {
        EmptyHint("Henüz mesaj yok.")
        return
    }

    LazyColumn(Modifier.weight(1f), contentPadding = listBottom) {
        items(chats, key = { Chats.key(it.addr) }) { chat ->
            ListItem(
                leadingContent = { Avatar(chat.title) },
                headlineContent = {
                    Text(
                        chat.title,
                        fontWeight = if (chat.unread > 0) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                supportingContent = {
                    chat.last?.let {
                        Text(
                            (if (it.out) "Sen: " else "") + it.body,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (chat.unread > 0) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                trailingContent = {
                    Column(horizontalAlignment = Alignment.End) {
                        chat.last?.let {
                            Text(
                                stamp(it.ts),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (chat.unread > 0) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (chat.unread > 0) {
                            Spacer(Modifier.height(4.dp))
                            Badge(containerColor = MaterialTheme.colorScheme.primary) {
                                Text(if (chat.unread > 99) "99+" else chat.unread.toString())
                            }
                        }
                    }
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { onOpen(Chats.key(chat.addr)) }
            )
        }
    }
}

/**
 * Çağrı geçmişi. Cevapsız çağrılar vurgulanıyor; dokununca o numaranın
 * konuşması açılıyor, yanındaki düğme geri arıyor.
 */
@Composable
private fun ColumnScope.CallList(calls: List<Calls.Entry>, onOpen: (String) -> Unit) {
    if (calls.isEmpty()) {
        EmptyHint("Henüz çağrı yok.")
        return
    }

    val multi = ClientService.sims.size >= 2
    // key olmadan liste kimliği her tazelemede değişiyor ve görünen satırların
    // tamamı yeniden besteleniyordu. Çağrı kaydından sonradan eklenen satır
    // aynı milisaniyeye düşebilir; numara da anahtara giriyor.
    LazyColumn(Modifier.weight(1f), contentPadding = listBottom) {
        items(calls, key = { "${it.ts}|${it.number}" }) { e ->
            val missed = e.kind == Calls.Kind.CEVAPSIZ
            ListItem(
                leadingContent = { Avatar(e.title) },
                headlineContent = {
                    Text(
                        e.title,
                        fontWeight = if (missed) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (missed) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1
                    )
                },
                supportingContent = {
                    // "Giden çağrı · Cevaplanmadı", "Gelen çağrı · 2 dk 13 sn · SIM 2"
                    Text(
                        listOf(
                            when (e.kind) {
                                Calls.Kind.CEVAPSIZ -> "Cevapsız çağrı"
                                Calls.Kind.GELEN -> "Gelen çağrı"
                                Calls.Kind.GIDEN -> "Giden çağrı"
                                Calls.Kind.REDDEDILDI -> "Reddedildi"
                            },
                            e.note,
                            if (e.dur > 0) duration(e.dur) else "",
                            if (multi && e.sim >= 0) "SIM ${e.sim + 1}" else ""
                        ).filter { it.isNotBlank() }.joinToString(" · "),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stamp(e.ts),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        // Geri arama çağrının geldiği hattan.
                        IconButton({
                            ClientService.send(
                                msg("call_dial", "number" to e.number).sim(if (multi) e.sim else -1)
                            )
                        }) { Icon(Icons.Default.Call, "Geri ara") }
                    }
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable {
                    if (e.number.isNotBlank()) onOpen(Chats.key(e.number))
                }
            )
        }
    }
}

/** key boş ise yeni konuşma: numara elle girilir ya da rehberden seçilir. */
@Composable
private fun ColumnScope.ChatThread(key: String, chat: Chats.Chat?, lines: List<Chats.Line>, tick: Int) {
    var to by remember(key) { mutableStateOf(chat?.addr ?: "") }
    var body by remember(key) { mutableStateOf("") }
    var failed by remember(key) { mutableStateOf(false) }
    // Zamanlama sonucu: null = sorun yok, aksi halde neden olmadığı.
    var schedNote by remember(key) { mutableStateOf<String?>(null) }

    // Çift SIM: varsayılan hat konuşmanın son kullandığı, yoksa ilki.
    val sims = ClientService.sims
    val multi = sims.size >= 2
    var picked by remember(key) { mutableIntStateOf(chat?.lastSim ?: -1) }
    val sim = if (!multi) -1 else picked.takeIf { p -> sims.any { it.slot == p } } ?: sims.first().slot

    // Yeni mesajda alıcı seçimi önce gelmeli; boş listenin altında kalıyordu.
    if (chat == null) {
        Field(
            to, { to = it }, "Numara ya da tuşlarla isim",
            Modifier.fillMaxWidth(),
            icon = Icons.Default.Call,
            // Çağrı için aranan şey numara; isim T9 ile aynı tuşlardan bulunuyor.
            keyboard = KeyboardType.Phone
        )
        // Tuş takımı açıkken harf yazılamıyor; isim T9 ile aranıyor (Directory)
        // ve sorgu boşken rehberin tamamı listeleniyor.
        val hits = remember(to) {
            if (Directory.name(to).isNotBlank()) emptyList() else Directory.search(to)
        }
        if (hits.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 220.dp)) {
            items(hits) { e ->
                ListItem(
                    leadingContent = { Avatar(e.name) },
                    headlineContent = { Text(e.name) },
                    supportingContent = {
                        Text(if (e.local) e.number + "  ·  bu telefonun rehberi" else e.number)
                    },
                    modifier = Modifier.clickable { to = e.number }
                )
            }
        }
    }

    // Ters listede son öğe en üstte; o göründüyse konuşmanın başına gelindi
    // ve SIM'li telefondan bir sayfa daha eskisi istenir. Görünürlük çizimden
    // okunuyor: sayfa gelip başlık ekrandan çıkınca istek de duruyor.
    val list = remember(key) { LazyListState() }
    val atTop by remember(list) {
        derivedStateOf {
            val info = list.layoutInfo
            info.totalItemsCount > 0 &&
                    info.visibleItemsInfo.lastOrNull()?.index == info.totalItemsCount - 1
        }
    }
    val more = chat?.more == true
    var retry by remember(key) { mutableIntStateOf(0) }
    LaunchedEffect(key, atTop, more, retry) {
        if (chat == null || !atTop || !more) return@LaunchedEffect
        ClientService.askOlder(chat)
        // Cevap gelmezse (bağlantı koptu) bir süre sonra yeniden.
        delay(Chats.ASK_MS)
        retry++
    }

    LazyColumn(Modifier.weight(1f), state = list, reverseLayout = true) {
        items(lines.size) { i ->
            val at = lines.size - 1 - i
            val line = lines[at]
            // Günün ilk mesajının üstünde tarih. Column şart: ters listede bir
            // öğenin parçaları da ters diziliyor, tarih mesajın altına düşüyordu.
            Column {
                if (at == 0 || dayOf(lines[at - 1].ts) != dayOf(line.ts)) DayChip(line.ts)
                Bubble(line, multi)
            }
        }
        if (chat != null) item(key = "older") { OlderHeader(more) }
    }

    if (failed) Text(
        "Bağlantı yok, mesaj gönderilemedi.",
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall
    )
    schedNote?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    ScheduledStrip(to, tick)

    if (multi) Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        sims.forEach { s ->
            FilterChip(
                selected = sim == s.slot,
                onClick = { picked = s.slot },
                label = { Text(ClientService.simLabel(s.slot), maxLines = 1) }
            )
        }
    }

    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedTextField(
            body, { body = it }, Modifier.weight(1f),
            placeholder = { Text("Mesaj") },
            maxLines = 4,
            shape = RoundedCornerShape(24.dp)
        )
        if (to.isNotBlank() && body.isBlank()) IconButton({
            ClientService.send(msg("call_dial", "number" to to).sim(sim))
        }) { Icon(Icons.Default.Call, "Ara") }
        // Yazılmış mesajı sonra göndermek; ara düğmesinin yerini alıyor.
        if (body.isNotBlank()) ScheduleButton(to, body, sim) { why ->
            schedNote = why
            if (why == null) body = ""
        }
        FloatingActionButton(
            {
                if (to.isNotBlank() && body.isNotBlank()) {
                    // Bağlantı yokken listeye eklemek mesaj gitmiş izlenimi verirdi.
                    if (ClientService.send(msg("send_sms", "to" to to, "body" to body).sim(sim))) {
                        Chats.add(to, "", body, true, System.currentTimeMillis(), sim)
                        body = ""
                        failed = false
                    } else failed = true
                }
            },
            Modifier.size(48.dp)
        ) { Icon(Icons.AutoMirrored.Filled.Send, "Gönder") }
    }
}

/** Konuşmanın en üstü: daha eskisi yükleniyor mu, başa mı gelindi. */
@Composable
private fun OlderHeader(more: Boolean) {
    val text = when {
        !more -> "Konuşmanın başı"
        !ClientService.connected -> "Bağlanınca daha eski mesajlar yüklenir"
        ClientService.peerApp.isBlank() -> "Eski mesajlar için SIM'li telefondaki MNotify'ı güncelle"
        else -> "Daha eski mesajlar yükleniyor…"
    }
    Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** Konuşmada gün değişimini gösteren ortalanmış etiket. */
@Composable
private fun DayChip(ts: Long) {
    Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            shape = CircleShape
        ) {
            Text(
                dayLabel(ts),
                Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun Bubble(line: Chats.Line, multi: Boolean) {
    val mine = line.out
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            color = if (mine) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(
                topStart = 16.dp, topEnd = 16.dp,
                bottomStart = if (mine) 16.dp else 4.dp,
                bottomEnd = if (mine) 4.dp else 16.dp
            ),
            modifier = Modifier.widthIn(max = 300.dp)
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                Text(line.body, style = MaterialTheme.typography.bodyMedium)
                Text(
                    clock(line.ts) + if (multi && line.sim >= 0) "  ·  SIM ${line.sim + 1}" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.End)
                )
            }
        }
    }
}

// ------------------------------------------------------------- ayarlar

@Composable
internal fun Section(title: String) {
    Text(
        title.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp)
    )
}

@Composable
internal fun Toggle(
    title: String,
    desc: String,
    on: Boolean,
    enabled: Boolean = true,
    set: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(on, set, enabled = enabled)
    }
}

/**
 * Her iki rol de buraya girebiliyor; gösterilen ayarlar role göre değişiyor.
 * Rol de buradan değiştirilebiliyor - eskiden yalnızca sıfırlama vardı ve
 * sunucu ekranından ayarlara hiç girilemiyordu.
 */
@Composable
fun SettingsScreen(ctx: Context, role: String, onBack: () -> Unit, onRoleReset: () -> Unit) {
    var host by remember { mutableStateOf(Prefs.host(ctx)) }
    var port by remember { mutableStateOf(Prefs.port(ctx).toString()) }
    var days by remember { mutableStateOf(Prefs.historyDays(ctx).toString()) }
    var key by remember { mutableStateOf(Prefs.key(ctx)) }
    var bt by remember { mutableStateOf(Prefs.bluetooth(ctx)) }
    var btFirst by remember { mutableStateOf(Prefs.btFirst(ctx)) }
    var scanning by remember { mutableStateOf(false) }
    var bad by remember { mutableStateOf(false) }
    var smsDefault by remember { mutableStateOf(Sms.isDefault(ctx)) }
    var ble by remember { mutableStateOf(Prefs.ble(ctx)) }
    var keepTether by remember { mutableStateOf(Prefs.keepTether(ctx)) }
    // LE taraması ve ilanı Android 12+ ayrı izin istiyor; anahtar açılınca sorulur.
    val blePerms = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }
    // Rol isteği sistem diyaloğu açıyor; dönüşte durumu yeniden oku.
    val smsRole = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { smsDefault = Sms.isDefault(ctx) }

    if (scanning) {
        QrScanner(
            onResult = { text ->
                val info = Pairing.decode(text)
                scanning = false
                if (info == null) bad = true else {
                    key = info.key
                    if (info.host.isNotBlank()) Prefs.setFound(ctx, info.host)
                    port = info.port.toString()
                }
            },
            onCancel = { scanning = false }
        )
        return
    }

    fun save() {
        Prefs.setHost(ctx, host.trim())
        Prefs.setPort(ctx, port.toIntOrNull()?.coerceIn(1, 65535) ?: DEFAULT_PORT)
        Prefs.setHistoryDays(ctx, days.toIntOrNull()?.coerceIn(1, 90) ?: 3)
        Prefs.setKey(ctx, key)
        Prefs.setBluetooth(ctx, bt)
        Prefs.setBtFirst(ctx, btFirst)
        Prefs.setBle(ctx, ble)
        Prefs.setKeepTether(ctx, keepTether)
        restart(ctx, role)
    }

    Scaffold(topBar = { Bar("Ayarlar", onBack = onBack) }) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Section("Bu cihazın rolü")
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            if (role == "server") "SIM'li telefon (sunucu)"
                            else "İkinci telefon (istemci)",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Rolü değiştirmek çalışan servisi durdurur ve diğerini başlatır.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(12.dp))
                        FilledTonalButton({
                            val other = if (role == "server") "client" else "server"
                            stop(ctx, role)
                            wipe(ctx)
                            Prefs.setRole(ctx, other)
                            // İstemciye geçerken anahtar sunucununkiyle eşleşmeli.
                            if (other != "client") Prefs.setKey(ctx, key)
                            (ctx as? Activity)?.recreate()
                        }, Modifier.fillMaxWidth()) {
                            Text(if (role == "server") "İstemciye geç" else "Sunucuya geç")
                        }
                    }
                }
            }

            if (role == "client") item {
                Section("Bağlantı")
                Field(
                    host, { host = it }, "Sunucu IP (boş = otomatik)",
                    Modifier.fillMaxWidth(),
                    // Telefon tuş takımında nokta yok, IP yazılamıyordu.
                    keyboard = KeyboardType.Decimal
                )
            }

            item {
                Field(
                    port, { port = it.filter(Char::isDigit) }, "Port",
                    Modifier.fillMaxWidth(), keyboard = KeyboardType.Number
                )
            }

            if (role == "client") {
                item {
                    Field(
                        days, { days = it.filter(Char::isDigit) }, "Geçmiş (gün)",
                        Modifier.fillMaxWidth(), keyboard = KeyboardType.Number
                    )
                }
                item {
                    Field(
                        key, { key = it.uppercase() }, "Eşleşme anahtarı",
                        Modifier.fillMaxWidth(), icon = Icons.Default.Lock
                    )
                }
                item {
                    OutlinedButton({ bad = false; scanning = true }, Modifier.fillMaxWidth()) {
                        Text("QR ile yeniden eşleş")
                    }
                    if (bad) Text(
                        "Bu kare kod MNotify eşleşme kodu değil.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                item {
                    Text(
                        "Rehber: ${Directory.size()} kayıt, ${Directory.localOnly()} tanesi " +
                                "yalnızca bu telefonda kayıtlı. İki rehber birleştiriliyor; " +
                                "numara birinde varsa isim görünür.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                item {
                    // Kaydet beklemeden; servis her olayda tercihe bakıyor.
                    var alerts by remember { mutableStateOf(Prefs.phoneAlerts(ctx)) }
                    Toggle(
                        "SIM'li telefon uyarıları",
                        "Yeniden başladığında, şarjdan çıkarıldığında ve pili %15'e düştüğünde bildirim.",
                        alerts
                    ) {
                        alerts = it
                        Prefs.setPhoneAlerts(ctx, it)
                    }
                }
            }

            item {
                Section("Taşıyıcı")
                Toggle(
                    "Bluetooth yedeği",
                    "WiFi yoksa eşleşmiş cihaz üzerinden bağlan.",
                    bt
                ) { bt = it }
            }
            item {
                Toggle(
                    "Önce Bluetooth",
                    "Radyo olarak en az tüketen yol. Menzil kısaysa kapat, WiFi öne geçsin.",
                    btFirst,
                    enabled = bt
                ) { btFirst = it }
            }
            item {
                Toggle(
                    "Bluetooth LE (deneysel)",
                    "İki telefonda da açılmalı. Pil kazancı ölçülmedi; eşitleme yavaş, " +
                            "güncelleme ve rapor bu yoldan gitmez. İkinci telefon Android 12+ ister. " +
                            "İlk bağlantıda eşleşme onayı sorulabilir.",
                    ble
                ) { on ->
                    ble = on
                    if (on && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) blePerms.launch(
                        arrayOf(
                            Manifest.permission.BLUETOOTH_SCAN,
                            Manifest.permission.BLUETOOTH_ADVERTISE,
                            Manifest.permission.BLUETOOTH_CONNECT
                        )
                    )
                }
            }

            item {
                Section("Varsayılan SMS uygulaması")
                Text(
                    if (smsDefault)
                        "MNotify bu telefonun varsayılan SMS uygulaması. Gelen ve giden " +
                                "mesajları o kaydediyor; ikinci telefonda Okundu denince " +
                                "burada da okundu oluyor."
                    else
                        "Varsayılan yapılırsa gelen ve giden mesajları MNotify kaydeder ve " +
                                "ikinci telefonda Okundu denince bu telefonda da okundu olur. " +
                                "Yalnızca SIM'li telefonda anlamlı. Okundu ve silme için artık " +
                                "şart değil: Shell kurulumu SMS yazma iznini ayrıca veriyor.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Dikkat: MMS ve grup mesajları alınmaz, varsayılanken gelen MMS kaybolur. " +
                            "Bu telefonda mesaj okumak için eski SMS uygulaması yine kullanılabilir.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                OutlinedButton({
                    val rm = ctx.getSystemService(RoleManager::class.java)
                    if (!smsDefault && rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS)) {
                        smsRole.launch(rm.createRequestRoleIntent(RoleManager.ROLE_SMS))
                    } else {
                        // Geri almak başka bir uygulamayı seçmekle olur; sistem ekranı.
                        openSettings(ctx, Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                    }
                }, Modifier.fillMaxWidth()) {
                    Text(if (smsDefault) "Varsayılan uygulamaları aç" else "MNotify'ı varsayılan yap")
                }
            }

            item {
                Section("İnternet paylaşımı")
                Text(
                    if (role == "server")
                        "Hotspot'u uygulama açamıyor, sistem izni gerekiyor; açıkken mobil " +
                                "veri zaten paylaşılıyor. Bluetooth paylaşımını ise Android " +
                                "Bluetooth kapanıp açılınca ya da telefon yeniden başlayınca " +
                                "kapatıyor; aşağıdaki anahtar açıksa MNotify dakikada bir bakıp " +
                                "geri açar. İkinci telefon da Bluetooth ayarlarında bu cihaz " +
                                "için \"İnternet erişimi\"ni açsın."
                    else
                        "Paylaşımı uygulama açamıyor, sistem izni gerekiyor. Hotspot'tayken " +
                                "internet zaten geliyor. Bluetooth'tayken SIM'li telefonda " +
                                "Bluetooth internet paylaşımı açık olmalı; sonra burada o " +
                                "cihaz için \"İnternet erişimi\"ni aç. Bir kez ayarlanınca kalıyor.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (role == "server") {
                    Toggle(
                        "Bluetooth paylaşımını açık tut",
                        "Açıkken paylaşımı elle kapatırsan geri açılır; kapatmak için önce " +
                                "bunu kapat. Android 10'da denendi.",
                        keepTether
                    ) { keepTether = it }
                    TetherStatus(keepTether)
                }
                OutlinedButton({
                    if (role == "server") openSettings(ctx, *tetherIntents())
                    else openSettings(ctx, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }, Modifier.fillMaxWidth()) {
                    Text(if (role == "server") "Paylaşım ayarlarını aç" else "Bluetooth ayarlarını aç")
                }
            }

            item {
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button({ save(); onBack() }, Modifier.weight(1f)) { Text("Kaydet") }
                    TextButton(onBack) { Text("Vazgeç") }
                }
            }

            if (role == "server") item { ServerPermsSection(ctx) }
            item { ShellSection(ctx, role) }
            if (role == "server") item { CallAudioSection(ctx) }
            item { VersionSection(ctx, role) }
            item { ReportSection(ctx) }

            item {
                Section("Sıfırlama")
                Text(
                    "Rolü sıfırlamak konuşmaları ve anahtarı da siler.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton({
                    stop(ctx, role)
                    wipe(ctx)
                    Prefs.setRole(ctx, "")
                    onRoleReset()
                }, Modifier.fillMaxWidth().padding(bottom = 24.dp)) { Text("Rolü sıfırla") }
            }
        }
    }
}

/** Paylaşım bekçisinin canlı durumu; kaydedilmemiş anahtar değişikliğini de söyler. */
@Composable
private fun TetherStatus(wanted: Boolean) {
    var status by remember { mutableStateOf(Tether.status) }
    var running by remember { mutableStateOf(Tether.active) }
    LaunchedEffect(Unit) {
        while (true) {
            status = Tether.status
            running = Tether.active
            delay(1000)
        }
    }
    Text(
        when {
            wanted && !running -> "Kaydedince başlar."
            !wanted && running -> "Kaydedince durur. Şu an: $status"
            else -> "Durum: $status"
        },
        style = MaterialTheme.typography.bodySmall
    )
}

/**
 * Kendi ve karşı telefonun sürümü; bu sürümü köprü üzerinden diğerine
 * gönderme. Bilgisayarda tek USB yuvası olduğu için: biri kabloyla
 * güncellenir, diğeri buradan.
 */
@Composable
private fun VersionSection(ctx: Context, role: String) {
    var mine by remember { mutableStateOf("") }
    var status by remember { mutableStateOf(ApkShare.status) }
    var peers by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
    var canInstall by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        // İlk seferde ~40 MB okunup özetleniyor.
        mine = withContext(Dispatchers.IO) { ApkShare.sha(ctx) }
        while (true) {
            status = ApkShare.status
            peers = peerVersions(role)
            canInstall = ctx.packageManager.canRequestPackageInstalls()
            delay(1000)
        }
    }

    Section("Sürüm")
    Text(
        "Bu telefon: ${ApkShare.versionName(ctx)} (${mine.take(8).ifBlank { "…" }})",
        style = MaterialTheme.typography.bodyMedium
    )
    if (peers.isEmpty()) Text(
        "Diğer telefon bağlı değil.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    peers.forEach { (who, sha) ->
        Text(
            "$who: " + when {
                sha.isBlank() -> "eski sürüm (kimlik bildirmiyor)"
                sha == mine -> "aynı sürüm"
                else -> "farklı (${sha.take(8)})"
            },
            style = MaterialTheme.typography.bodyMedium
        )
    }
    Text(
        "Yeni sürümü kabloyla bir telefona kurduktan sonra buradan diğerine gönder. " +
                "Alan telefonda kurma izni açıksa Android 12 ve sonrası sormadan kurar; " +
                "izin kapalıysa ya da Android 10'da o telefonun ekranında onay istenir.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    FastToggle(ctx)
    OutlinedButton(
        // Hızlı aktarım açıksa ve Bluetooth'taysak önce yerel WiFi; bkz. ApkShare.send.
        { thread { ApkShare.send(ctx, role) } },
        Modifier.fillMaxWidth(),
        enabled = mine.isNotBlank() && peers.any { it.second != mine }
    ) { Text("Bu sürümü diğer telefona gönder") }
    if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall)
    // Android 10'da onay ekranı bu izin olmadan kurulumu reddediyor.
    if (!canInstall) TextButton({
        openSettings(
            ctx,
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
        )
    }) { Text("Kurma iznini aç (güncelleme sormadan kurulsun)") }
}

private fun peerVersions(role: String): List<Pair<String, String>> =
    if (role == "client") {
        if (ClientService.connected) listOf("SIM'li telefon" to ClientService.peerApp) else emptyList()
    } else Bus.authed().map { it.name to it.app }

/**
 * USB'siz hata ayıklama: iki telefonun günlüğü tek dosyada, paylaşım
 * menüsüyle (e-posta, mesajlaşma, Drive) dışarı.
 */
@Composable
private fun ReportSection(ctx: Context) {
    var busy by remember { mutableStateOf(false) }
    val main = remember { Handler(Looper.getMainLooper()) }
    Section("Sorun raporu")
    Text(
        "Bu telefonun ve bağlıysa diğerinin günlüğünü tek dosya olarak paylaşır. " +
                "Mesaj metinleri ve kişi adları rapora girmez; numaralar, e-postalar ve " +
                "eşleşme anahtarı maskelenir. Göndermeden önce dosyaya bakabilirsin.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    OutlinedButton(
        {
            busy = true
            thread {
                val f = runCatching { Diag.bundle(ctx) }.getOrNull()
                main.post {
                    busy = false
                    if (f != null) shareFile(ctx, f)
                }
            }
        },
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        enabled = !busy
    ) { Text(if (busy) "Hazırlanıyor, diğer telefon bekleniyor…" else "Raporu paylaş") }
}

private fun shareFile(ctx: Context, f: File) {
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, "MNotify sorun raporu")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // Seçici üzerinden geçen izin ClipData ile taşınıyor.
    send.clipData = ClipData.newRawUri("", uri)
    runCatching { ctx.startActivity(Intent.createChooser(send, "Raporu paylaş")) }
}

/** Görüşme süresi: "45 sn", "2 dk 13 sn", "1 sa 5 dk". */
private fun duration(sec: Int): String = when {
    sec < 60 -> "$sec sn"
    sec < 3600 -> "${sec / 60} dk" + if (sec % 60 > 0) " ${sec % 60} sn" else ""
    else -> "${sec / 3600} sa" + if (sec % 3600 / 60 > 0) " ${sec % 3600 / 60} dk" else ""
}

/**
 * Eşleşmeye bağlı her şeyi siler. Tek yerde toplanmasının sebebi: rol
 * değiştirme ve rolü sıfırlama akışları bu diziyi kopyalıyordu ve çağrı
 * geçmişi ikisinde de silinmeden kalmıştı.
 */
private fun wipe(ctx: Context) {
    Prefs.setKey(ctx, "")
    Prefs.setSeq(ctx, 0)
    Chats.clear()
    Calls.clear()
    Directory.clear()
}

private fun stop(ctx: Context, role: String) {
    ctx.stopService(
        Intent(ctx, if (role == "server") ServerService::class.java else ClientService::class.java)
    )
}

private fun restart(ctx: Context, role: String) {
    val cls = if (role == "server") ServerService::class.java else ClientService::class.java
    ctx.stopService(Intent(ctx, cls))
    ctx.startForegroundService(Intent(ctx, cls))
}

private val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault())
private val dayMonth = SimpleDateFormat("d MMM", Locale.getDefault())
private val dayMonthYear = SimpleDateFormat("d MMM yy", Locale.getDefault())

/** Sohbet balonunda saat yeterli. */
internal fun clock(ts: Long): String = if (ts <= 0) "" else hhmm.format(Date(ts))

/**
 * Konuşma listesinde yalnızca saat göstermek dünkü mesajı bugünkü gibi
 * gösteriyordu. Gün geçtikçe tarihe düşülüyor.
 */
internal fun stamp(ts: Long): String {
    if (ts <= 0) return ""

    // Calendar.getInstance() her çağrıda zaman dilimi ve yerel ayar klonluyor;
    // 200 satırlık bir listede satır başına iki tane kurmak pahalı. Günün
    // sınırları bir kez hesaplanıp gün değişene kadar saklanıyor.
    val now = System.currentTimeMillis()
    if (now < dayStart || now >= dayStart + 86_400_000L) refreshDay(now)

    return when {
        ts >= dayStart -> hhmm.format(Date(ts))
        ts >= dayStart - 86_400_000L -> "Dün"
        ts >= yearStart -> dayMonth.format(Date(ts))
        else -> dayMonthYear.format(Date(ts))
    }
}

/** Yerel takvim günü; iki mesajın aynı güne düşüp düşmediğini söyler. */
private fun dayOf(ts: Long): Long = (ts + TimeZone.getDefault().getOffset(ts)) / 86_400_000L

/** Konuşmadaki gün ayracı: Bugün, Dün ya da tarih. */
private fun dayLabel(ts: Long): String {
    val now = System.currentTimeMillis()
    if (now < dayStart || now >= dayStart + 86_400_000L) refreshDay(now)
    return when {
        ts >= dayStart -> "Bugün"
        ts >= dayStart - 86_400_000L -> "Dün"
        ts >= yearStart -> dayMonth.format(Date(ts))
        else -> dayMonthYear.format(Date(ts))
    }
}

private var dayStart = 0L
private var yearStart = 0L

private fun refreshDay(now: Long) {
    val c = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    dayStart = c.timeInMillis
    c.set(Calendar.DAY_OF_YEAR, 1)
    yearStart = c.timeInMillis
}
