package com.mtlive.relay

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)

        val perms = mutableListOf(
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) {}.launch(perms.toTypedArray())

        setContent {
            MaterialTheme {
                var role by remember { mutableStateOf(Prefs.role(this)) }
                when (role) {
                    "" -> RolePicker { r ->
                        Prefs.setRole(this, r)
                        role = r
                        startForegroundService(
                            Intent(
                                this,
                                if (r == "server") ServerService::class.java
                                else ClientService::class.java
                            )
                        )
                    }

                    "server" -> ServerUi()
                    else -> ClientUi()
                }
            }
        }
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
fun ServerUi() {
    Column(Modifier.fillMaxSize().padding(24.dp)) {
        Spacer(Modifier.height(48.dp))
        Text("Server aktif", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text("Hotspot acik kalmali. Port $PORT dinleniyor.")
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
                "call" -> call = if (o.optString("state") == "RINGING") o else null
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
        Text(if (ok) "Bagli" else "Baglanti yok")

        call?.let { c ->
            Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text("Gelen cagri")
                    Text(
                        c.optString("name")
                            .ifBlank { c.optString("number").ifBlank { "Bilinmeyen" } },
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Text("Diger telefondan cevapla")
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
        Button({
            if (to.isNotBlank() && body.isNotBlank()) {
                ClientService.send(msg("send_sms", "to" to to, "body" to body))
                body = ""
            }
        }, Modifier.padding(top = 8.dp)) { Text("Gonder") }
    }
}
