package com.mtlive.relay

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    private lateinit var perms: ActivityResultLauncher<Array<String>>

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)

        perms = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) {}
        // Rol biliniyorsa hemen iste, bilinmiyorsa secimden sonra.
        Prefs.role(this).takeIf { it.isNotBlank() }?.let { ask(it) }

        setContent {
            MaterialTheme {
                var role by remember { mutableStateOf(Prefs.role(this)) }
                var keyed by remember { mutableStateOf(Prefs.key(this).isNotBlank()) }

                when {
                    role.isBlank() -> RolePicker { r ->
                        Prefs.setRole(this, r)
                        role = r
                        ask(r)
                        // Istemci once anahtari girmeli, servisi ondan sonra baslatiyoruz.
                        if (r == "server") startForegroundService(
                            Intent(this, ServerService::class.java)
                        )
                    }

                    role == "server" -> ServerUi(this)

                    !keyed -> KeyEntry { k ->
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
     * Istemcinin SMS ve cagri izinlerine ihtiyaci yok - isi sunucu yapiyor.
     * Her cihazdan yalnizca rolunun gerektirdigi izinler istenir.
     */
    private fun ask(role: String) {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.POST_NOTIFICATIONS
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
            Text("S24 (SIM yok)")
        }
    }
}

@Composable
fun ServerUi(ctx: android.content.Context) {
    // Anahtar servis baslarken uretiliyor; kullanici bunu ikinci telefona yazacak.
    var key by remember { mutableStateOf(Prefs.orCreateKey(ctx)) }

    Column(Modifier.fillMaxSize().padding(24.dp)) {
        Spacer(Modifier.height(48.dp))
        Text("Server aktif", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text("Hotspot acik kalmali. Port ${Prefs.port(ctx)} dinleniyor.")

        Spacer(Modifier.height(24.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("Eslesme anahtari")
                Text(key, style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(8.dp))
                Text("Bu anahtari ikinci telefona yaz. Anahtar agdan gecmez.")
            }
        }

        Spacer(Modifier.height(12.dp))
        Button({
            // Yeni anahtar eski istemcileri disarida birakir, yeniden eslesmek gerekir.
            key = Auth.newKey().also { Prefs.setKey(ctx, it) }
        }) { Text("Yeni anahtar uret") }
    }
}

@Composable
fun KeyEntry(done: (String) -> Unit) {
    var k by remember { mutableStateOf("") }

    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Spacer(Modifier.height(48.dp))
        Text("Eslesme anahtari", style = MaterialTheme.typography.headlineSmall)
        Text("Eski telefonda gorunen 8 karakterlik anahtari gir.")
        OutlinedTextField(
            k, { k = it.uppercase() }, Modifier.fillMaxWidth(),
            label = { Text("Anahtar") }, singleLine = true
        )
        Button(
            { if (k.isNotBlank()) done(k) },
            Modifier.fillMaxWidth(),
            enabled = Auth.normalize(k).length >= 8
        ) { Text("Baglan") }
    }
}

@Composable
fun ClientUi() {
    var items by remember { mutableStateOf(ClientService.log.toList()) }
    var call by remember { mutableStateOf<JSONObject?>(null) }
    var ok by remember { mutableStateOf(ClientService.connected) }
    var to by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        ClientService.onEvent = { o ->
            when (o.optString("t")) {
                "_state" -> ok = o.optBoolean("ok")
                "call" -> call = if (o.optString("state") == "IDLE") null else o
                "backlog" -> {
                    val a = o.optJSONArray("items")
                    if (a != null) {
                        items = (a.length() - 1 downTo 0).map {
                            val e = a.getJSONObject(it)
                            msg(
                                if (e.optBoolean("out")) "sms_out" else "sms_in",
                                "from" to e.optString("addr"),
                                "to" to e.optString("addr"),
                                "body" to e.optString("body")
                            )
                        } + items
                    }
                }

                else -> items = items + o
            }
        }
        onDispose { ClientService.onEvent = null }
    }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Spacer(Modifier.height(32.dp))
        Text(if (ok) "Bagli" else ClientService.authError ?: "Baglanti yok")

        call?.let { c ->
            val ringing = c.optString("state") == "RINGING"
            Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        when (c.optString("state")) {
                            "RINGING" -> "Gelen cagri"
                            "DIALING" -> "Araniyor"
                            else -> "Gorusme suruyor"
                        }
                    )
                    Text(
                        c.optString("name")
                            .ifBlank { c.optString("number").ifBlank { "Bilinmeyen" } },
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Spacer(Modifier.height(8.dp))
                    // Cagri diger telefonda acilir; ses bu cihaza gelmez.
                    Text("Ses eski telefonda kalir, konusmak icin onu al.")
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (ringing) Button({
                            ClientService.send(msg("call_answer"))
                        }) { Text("Cevapla") }
                        Button({
                            ClientService.send(msg("call_hangup"))
                            call = null
                        }) { Text(if (ringing) "Reddet" else "Kapat") }
                    }
                }
            }
        }

        LazyColumn(Modifier.weight(1f), reverseLayout = true) {
            items(items.reversed()) { o ->
                val outgoing = o.optString("t") == "sms_out"
                ListItem(
                    overlineContent = {
                        Text(
                            if (outgoing) "-> " + o.optString("to")
                            else "<- " + o.optString("name").ifBlank { o.optString("from") }
                        )
                    },
                    headlineContent = { Text(o.optString("body")) }
                )
                HorizontalDivider()
            }
        }

        OutlinedTextField(
            to, { to = it }, Modifier.fillMaxWidth(),
            label = { Text("Numara") }, singleLine = true
        )
        OutlinedTextField(
            body, { body = it }, Modifier.fillMaxWidth(),
            label = { Text("Mesaj") }
        )
        Row(
            Modifier.padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button({
                if (to.isNotBlank() && body.isNotBlank()) {
                    ClientService.send(msg("send_sms", "to" to to, "body" to body))
                    body = ""
                }
            }) { Text("Gonder") }
            // Arama eski telefonda baslar, ses orada kalir.
            Button({
                if (to.isNotBlank()) ClientService.send(msg("call_dial", "number" to to))
            }) { Text("Ara") }
        }
    }
}
