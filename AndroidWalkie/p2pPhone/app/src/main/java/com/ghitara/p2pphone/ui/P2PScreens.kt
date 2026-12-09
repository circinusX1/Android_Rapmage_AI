package com.ghitara.p2pphone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ghitara.p2pphone.model.CallState
import com.ghitara.p2pphone.model.ChatMessage
import com.ghitara.p2pphone.model.ContactUser
import com.ghitara.p2pphone.model.ServerConfig

@Composable
fun ConnectingScreen(name: String) {
    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0B141A)) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            CircularProgressIndicator(color = Color(0xFF25D366))
            Spacer(modifier = Modifier.height(16.dp))
            Text("Connecting as $name...", color = Color(0xFF8696A0))
        }
    }
}

@Composable
private fun editTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Color(0xFF25D366),
    unfocusedTextColor = Color(0xFF25D366),
    disabledTextColor = Color(0xFF8696A0),
    focusedLabelColor = Color(0xFF25D366),
    unfocusedLabelColor = Color(0xFF25D366),
    focusedPlaceholderColor = Color(0xFF25D366),
    unfocusedPlaceholderColor = Color(0xFF25D366),
    cursorColor = Color(0xFF25D366)
)

@Composable
fun SetupScreen(
    initialConfig: ServerConfig?,
    errorMessage: String?,
    onConnect: (ServerConfig) -> Unit
) {
    var name by remember { mutableStateOf(initialConfig?.name ?: "") }
    var serverIp by remember { mutableStateOf(initialConfig?.serverIp ?: "ghitara.com") }
    var serverPort by remember { mutableStateOf((initialConfig?.serverPort ?: 8084).toString()) }
    var password by remember { mutableStateOf(initialConfig?.serverPassword ?: "") }

    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0B141A)) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "Ghitara P2P Phone",
                color = Color(0xFF25D366),
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "TCP pairing server (5s ping) + direct P2P dynamic UDP call",
                color = Color(0xFF8696A0),
                fontSize = 13.sp
            )

            Spacer(modifier = Modifier.height(18.dp))

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Your Name") },
                colors = editTextFieldColors(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = serverIp,
                onValueChange = { serverIp = it },
                label = { Text("Server IP / Host") },
                colors = editTextFieldColors(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = serverPort,
                onValueChange = { serverPort = it.filter { c -> c.isDigit() } },
                label = { Text("Server TCP Port") },
                colors = editTextFieldColors(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Server Password") },
                colors = editTextFieldColors(),
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            if (errorMessage != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(text = errorMessage, color = Color(0xFFEF4444), fontSize = 13.sp)
            }

            Spacer(modifier = Modifier.height(18.dp))

            Button(
                onClick = {
                    val p = serverPort.toIntOrNull() ?: 8084
                    if (name.isNotBlank() && serverIp.isNotBlank() && password.isNotBlank()) {
                        onConnect(ServerConfig(name.trim(), serverIp.trim(), p, password))
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00A884)),
                modifier = Modifier.fillMaxWidth().height(50.dp)
            ) {
                Text("Register & Connect", color = Color.White, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactsScreen(
    myName: String,
    contacts: List<ContactUser>,
    errorMessage: String?,
    onRefresh: () -> Unit,
    onOpenSettings: () -> Unit,
    onSelectContact: (ContactUser) -> Unit,
    onCallContact: (ContactUser) -> Unit
) {
    Scaffold(
        containerColor = Color(0xFF0B141A),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Ghitara Contacts", color = Color.White, fontWeight = FontWeight.Bold)
                        Text("Signed in as $myName (TCP 5s ping)", color = Color(0xFF8696A0), fontSize = 12.sp)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF1F2C34)),
                actions = {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = Color.White)
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings", tint = Color.White)
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (errorMessage != null) {
                Text(text = errorMessage, color = Color(0xFFEF4444), fontSize = 13.sp, modifier = Modifier.padding(12.dp))
            }
            if (contacts.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("No other registered users yet.", color = Color(0xFF8696A0))
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(contacts, key = { it.name }) { contact ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectContact(contact) }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier.size(46.dp).clip(CircleShape).background(Color(0xFF2A3942)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(contact.name.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(contact.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (contact.online) "Online" else "Offline",
                                    color = if (contact.online) Color(0xFF25D366) else Color(0xFF8696A0),
                                    fontSize = 12.sp
                                )
                            }
                            IconButton(onClick = { onCallContact(contact) }, enabled = contact.online) {
                                Icon(
                                    Icons.Default.Call,
                                    contentDescription = "Call",
                                    tint = if (contact.online) Color(0xFF25D366) else Color(0xFF475569)
                                )
                            }
                        }
                        HorizontalDivider(color = Color(0xFF1F2C34))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatAndCallScreen(
    contact: ContactUser,
    messages: List<ChatMessage>,
    callState: CallState,
    isMuted: Boolean,
    peerIp: String,
    peerPort: Int,
    onBack: () -> Unit,
    onCall: () -> Unit,
    onAnswer: () -> Unit,
    onEndCall: () -> Unit,
    onToggleMute: () -> Unit,
    onSendChat: (String) -> Unit
) {
    var draft by remember { mutableStateOf("") }

    Scaffold(
        containerColor = Color(0xFF0B141A),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                    }
                },
                title = {
                    Column {
                        Text(contact.name, color = Color.White, fontWeight = FontWeight.Bold)
                        Text(
                            text = when (callState) {
                                CallState.P2P_CONNECTED -> "Direct P2P UDP Connected"
                                CallState.OUTGOING_RINGING -> "Ringing..."
                                CallState.INCOMING_RINGING -> "Incoming Call (Ringing)"
                                CallState.IDLE -> if (contact.online) "Online" else "Offline"
                            },
                            color = if (callState != CallState.IDLE) Color(0xFF25D366) else Color(0xFF8696A0),
                            fontSize = 12.sp
                        )
                        if (peerIp.isNotEmpty() && peerPort > 0) {
                            Text("Peer UDP: $peerIp:$peerPort", color = Color(0xFF25D366), fontSize = 11.sp)
                        }
                    }
                },
                actions = {
                    if (callState == CallState.IDLE) {
                        IconButton(onClick = onCall, enabled = contact.online) {
                            Icon(Icons.Default.Call, contentDescription = "Call", tint = if (contact.online) Color(0xFF25D366) else Color.Gray)
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF1F2C34))
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).imePadding()) {
            if (callState != CallState.IDLE) {
                Surface(color = Color(0xFF1F2C34), modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (callState == CallState.INCOMING_RINGING) {
                            Button(
                                onClick = onAnswer,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF25D366))
                            ) {
                                Icon(Icons.Default.Call, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Answer")
                            }
                            Button(
                                onClick = onEndCall,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                            ) {
                                Icon(Icons.Default.CallEnd, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Decline")
                            }
                        } else {
                            FilledTonalIconButton(onClick = onToggleMute) {
                                Icon(if (isMuted) Icons.Default.MicOff else Icons.Default.Mic, contentDescription = "Mute")
                            }
                            Button(
                                onClick = onEndCall,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                            ) {
                                Icon(Icons.Default.CallEnd, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("End Call")
                            }
                        }
                    }
                }
            }

            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = "UDP Status: ${if (callState == CallState.P2P_CONNECTED) "Connected" else "Disconnected"}",
                    color = if (callState == CallState.P2P_CONNECTED) Color(0xFF25D366) else Color(0xFFEF4444),
                    fontSize = 14.sp,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                if (callState == CallState.P2P_CONNECTED) {
                    Text(
                        text = "Peer: $peerIp:$peerPort",
                        color = Color.White,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(bottom = 16.dp)
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(messages, key = { it.id }) { msg ->
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = if (msg.isMe) Alignment.CenterEnd else Alignment.CenterStart
                    ) {
                        Surface(
                            color = if (msg.isMe) Color(0xFF005C4B) else Color(0xFF1F2C34),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(msg.text, color = Color.White, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), fontSize = 15.sp)
                        }
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text("Direct P2P message...") },
                    colors = editTextFieldColors(),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                FilledIconButton(
                    onClick = {
                        if (draft.isNotBlank()) {
                            onSendChat(draft.trim())
                            draft = ""
                        }
                    },
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFF00A884))
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", tint = Color.White)
                }
            }
        }
    }
}
