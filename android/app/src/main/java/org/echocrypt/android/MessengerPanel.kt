package org.echocrypt.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun MessengerPanel(
    title: String,
    status: String,
    messages: List<String>,
    error: String?,
    publicRoom: Boolean,
    inputEnabled: Boolean,
    exitLabel: String,
    onExit: () -> Unit,
    onSend: (String) -> Unit,
    sending: Boolean = false,
    onCancelSend: (() -> Unit)? = null,
    onAttachFile: (() -> Unit)? = null
) {
    var draft by remember { mutableStateOf("") }
    val scroll = rememberScrollState()
    LaunchedEffect(messages.size) { scroll.animateScrollTo(scroll.maxValue) }

    Column(
        Modifier.fillMaxSize().imePadding().padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Surface(
            color = Color(0xFF151D29),
            shape = RoundedCornerShape(7.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(status, color = Color(0xFF9BA6B5), fontSize = 9.sp, lineHeight = 12.sp)
                }
                if (sending && onCancelSend != null) {
                    OutlinedButton(
                        onClick = onCancelSend,
                        modifier = Modifier.height(34.dp),
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF8585))
                    ) { Text("Cancel send", fontSize = 10.sp) }
                }
                OutlinedButton(
                    onClick = onExit,
                    modifier = Modifier.height(34.dp),
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                ) { Text(exitLabel, fontSize = 10.sp) }
            }
        }

        if (publicRoom) {
            Surface(
                color = Color(0xFF2C281E),
                shape = RoundedCornerShape(5.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "OPEN CHANNEL — NOT CONFIDENTIAL. Broadcast has no private key or authenticated sender identity.",
                    color = Color(0xFFE4C987),
                    fontSize = 9.sp,
                    lineHeight = 13.sp,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp)
                )
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0E141D)),
            shape = RoundedCornerShape(7.dp),
            modifier = Modifier.weight(1f).fillMaxWidth()
        ) {
            if (messages.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("No messages.", color = Color(0xFF8995A7), fontSize = 11.sp)
                }
            } else {
                Column(
                    Modifier.fillMaxSize().verticalScroll(scroll).padding(9.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    messages.forEach { message ->
                        val local = message.startsWith("Me:")
                        val label = message.substringBefore(":").ifBlank { "Peer" }
                        val body = message.substringAfter(":", message).trim()
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = if (local) Arrangement.End else Arrangement.Start
                        ) {
                            Column(
                                Modifier.fillMaxWidth(0.9f),
                                horizontalAlignment = if (local) Alignment.End else Alignment.Start,
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    if (local) "YOU" else label.uppercase(),
                                    color = if (local) Color(0xFFC6A765) else Color(0xFF8995A7),
                                    fontSize = 8.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Surface(
                                    color = if (local) Color(0xFF302B21) else Color(0xFF202B3A),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        body,
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        error?.let { Text(it, color = Color(0xFFFF7777), fontSize = 10.sp) }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (publicRoom && onAttachFile != null) {
                OutlinedButton(
                    onClick = onAttachFile,
                    enabled = inputEnabled && !sending,
                    modifier = Modifier.height(48.dp),
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 5.dp)
                ) { Text("File", fontSize = 11.sp) }
            }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                enabled = inputEnabled && !sending,
                modifier = Modifier.weight(1f),
                label = { Text("Message", fontSize = 11.sp) },
                singleLine = true
            )
            Button(
                onClick = {
                    val value = draft.trim()
                    if (value.isNotEmpty()) {
                        onSend(value)
                        draft = ""
                    }
                },
                enabled = inputEnabled && !sending && draft.isNotBlank(),
                modifier = Modifier.height(48.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp)
            ) { Text("Send", fontSize = 11.sp) }
        }
    }
}

@Composable
fun BroadcastRoomScreen(
    joined: Boolean,
    sending: Boolean,
    audioReady: Boolean,
    messages: List<String>,
    status: String,
    error: String?,
    onJoin: () -> Unit,
    onLeave: () -> Unit,
    onCancelSend: () -> Unit,
    onSend: (String) -> Unit,
    onSendFile: () -> Unit,
    onOpenAudio: () -> Unit
) {
    if (joined) {
        MessengerPanel(
            title = "Broadcast",
            status = status,
            messages = messages,
            error = error,
            publicRoom = true,
            inputEnabled = audioReady,
            exitLabel = "Leave",
            onExit = onLeave,
            onSend = onSend,
            sending = sending,
            onCancelSend = onCancelSend,
            onAttachFile = onSendFile
        )
    } else {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Text("Broadcast", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
            Text(
                "Open acoustic room. No peer handshake is used.",
                color = Color(0xFF8995A7),
                fontSize = 11.sp
            )
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF151D29)),
                shape = RoundedCornerShape(7.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("OPEN PUBLIC ROOM", color = Color(0xFFE5B85C), fontWeight = FontWeight.SemiBold, fontSize = 11.sp)
                    Text(
                        "Broadcast packets are readable and forgeable by anyone using the same protocol. Do not send confidential data here.",
                        color = Color.White,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                    Button(
                        onClick = onJoin,
                        enabled = audioReady,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 7.dp)
                    ) { Text("Join room", fontSize = 12.sp) }
                    if (!audioReady) {
                        Text("Start Full Duplex before joining.", color = Color(0xFFFFC56A), fontSize = 10.sp)
                        OutlinedButton(
                            onClick = onOpenAudio,
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(vertical = 6.dp)
                        ) { Text("Audio controls", fontSize = 11.sp) }
                    }
                }
            }
            error?.let { Text(it, color = Color(0xFFFF7777), fontSize = 10.sp) }
        }
    }
}
