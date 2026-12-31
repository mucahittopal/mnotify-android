package com.mtlive.mnotify

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Kilitli ekranda çalan çağrı. Bildirimin tam ekran niyeti buraya geliyor.
 *
 * Niyet MainActivity'ye gidince etkinlik kilidin arkasında açılıyordu: ekran
 * karanlık kalıyor, kullanıcı zili duyup hiçbir şey görmüyordu. Bu etkinlik
 * kilidin üstünde açılıp ekranı yakıyor; çağrı başka yerden cevaplanınca ya
 * da bitince kendini kapatıyor.
 */
class CallActivity : ComponentActivity() {

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setShowWhenLocked(true)
        setTurnScreenOn(true)

        setContent {
            MNotifyTheme {
                // Kimlik canlı okunuyor: RINGING önce numarasız geliyor, adı
                // taşıyan kopya birkaç milisaniye sonra.
                var who by remember { mutableStateOf(title()) }
                var sim by remember { mutableStateOf(ClientService.simLabel(Calls.openSim())) }
                LaunchedEffect(Unit) {
                    while (Calls.ringing()) {
                        who = title()
                        sim = ClientService.simLabel(Calls.openSim())
                        delay(300)
                    }
                    finish()
                }

                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 64.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                "GELEN ÇAĞRI",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.height(16.dp))
                            Text(
                                who,
                                style = MaterialTheme.typography.headlineLarge,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center
                            )
                            // Çift SIM'de hangi hatta geldiği.
                            if (sim.isNotBlank()) Text(
                                sim,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.height(12.dp))
                            Text(
                                if (Remote.flag("audio")) "Cevaplayınca ses bu telefona gelir."
                                else "Ses SIM'li telefonda kalır, konuşmak için onu al.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }

                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(20.dp)
                        ) {
                            OutlinedButton(
                                {
                                    // Reddedilen çağrı cevapsız sayılmasın.
                                    Calls.rejectOpen()
                                    ClientService.send(msg("call_hangup"))
                                    Notif.clearCall(this@CallActivity)
                                    finish()
                                },
                                Modifier.weight(1f).height(56.dp)
                            ) {
                                Icon(Icons.Default.Close, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Reddet")
                            }
                            Button(
                                {
                                    if (Remote.flag("audio"))
                                        startActivity(AudioCallActivity.intent(this@CallActivity, answer = true))
                                    else ClientService.answer(this@CallActivity)
                                    finish()
                                },
                                Modifier.weight(1f).height(56.dp)
                            ) {
                                Icon(Icons.Default.Call, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Cevapla")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun title() = Calls.openTitle().ifBlank { "Bilinmeyen" }
}
