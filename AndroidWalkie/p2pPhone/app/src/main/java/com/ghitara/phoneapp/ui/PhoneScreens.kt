package com.ghitara.phoneapp.ui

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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wifi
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
import com.ghitara.phoneapp.model.CallState
import com.ghitara.phoneapp.model.ChatMessage
import com.ghitara.phoneapp.model.ContactUser
import com.ghitara.phoneapp.model.ServerConfig

@Composable
fun SetupPromptScreen(
    initialConfig: ServerConfig?,
    errorMessage: String?,
    onConnect: (ServerConfig) -> Unit,
    onClose: (() -> Unit)? = null
) {
    var name by remember { mutableStateOf(initialConfig?.name ?: "") }
    var serverIp by remember { mutableStateOf(initialConfig?.serverIp ?: "ghitara.com") }
    var serverPort by remember { mutableStateOf((initialConfig?.serverPort ?: 8084).toString()) }
    var password by remember { mutableStateOf(initialConfig?.serverPassword ?: "") }

    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0B141A)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center
        ) {
            if (initialConfig != null && onClose != null) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Default.Close, contentDescription = "Close settings", tint = Color.White)
                    }
                }
            }
            Text(
                text = "Ghitara Phone Setup",
                color = Color(0xFF25D366),
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Enter your name and TCP server details to register.",
                color = Color(0xFF8696A0),
                fontSize = 14.sp
            )

            Spacer(modifier = Modifier.height(20.dp))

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
                label = { Text("Server IP / Hostname") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = editTextFieldColors()
            )
            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = serverPort,
                onValueChange = { serverPort = it.filter { ch -> ch.isDigit() } },
                label = { Text("Server Port (TCP)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = editTextFieldColors()
            )
            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Server Password") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = editTextFieldColors()
            )

            if (errorMessage != null) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(text = errorMessage, color = Color(0xFFEF4444), fontSize = 13.sp)
            }

            Spacer(modifier = Modifier.height(20.dp))

            Button(
                onClick = {
                    val portNum = serverPort.toIntOrNull() ?: 8084
                    if (name.isNotBlank() && serverIp.isNotBlank() && password.isNotBlank()) {
                        onConnect(ServerConfig(name.trim(), serverIp.trim(), portNum, password))
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00A884)),
                modifier = Modifier.fillMaxWidth().height(50.dp)
            ) {
                Text("Register & Connect", color = Color.White, fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Close button to return to the application
            if (onClose != null) {
                Button(
                    onClick = onClose,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444)),
                    modifier = Modifier.fillMaxWidth().height(50.dp)
                ) {
                    Text("Close", color = Color.White, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactsListScreen(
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
                        Text("Signed in as $myName", color = Color(0xFF8696A0), fontSize = 12.sp)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF1F2C34)),
                actions = {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = Color.White)
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Server Settings", tint = Color.White)
                    }
                }
            )
        },
        bottomBar = {
            BottomAppBar(containerColor = Color(0xFF1F2C34)) {
                Spacer(modifier = Modifier.weight(1f))
                Button(
                    onClick = onRefresh,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00A884)),
                    modifier = Modifier.padding(horizontal = 16.dp)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, tint = Color.White)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Refresh", color = Color.White, fontWeight = FontWeight.Bold)
                }
                Spacer(modifier = Modifier.weight(1f))
            }
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (errorMessage != null) {
                Text(
                    text = errorMessage,
                    color = Color(0xFFEF4444),
                    fontSize = 13.sp,
                    modifier = Modifier.padding(12.dp)
                )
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
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF2A3942)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = contact.name.take(1).uppercase(),
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 18.sp
                                )
                            }

                            Spacer(modifier = Modifier.width(14.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = contact.name,
                                    color = Color.White,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = if (contact.online) "Online" else "Offline",
                                    color = if (contact.online) Color(0xFF25D366) else Color(0xFF8696A0),
                                    fontSize = 12.sp
                                )
                            }

                            if (contact.isLocal) {
                                Icon(
                                    imageVector = Icons.Default.Wifi,
                                    contentDescription = "Local network peer",
                                    tint = Color(0xFF25D366),
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                            }

                            IconButton(
                                onClick = { onCallContact(contact) },
                                enabled = contact.online
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Call,
                                    contentDescription = "Call ${contact.name}",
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
fun ConversationAndCallScreen(
    contact: ContactUser,
    messages: List<ChatMessage>,
    callState: CallState,
    isMuted: Boolean,
    onBack: () -> Unit,
    onStartCall: () -> Unit,
    onAcceptCall: () -> Unit,
    onEndCall: () -> Unit,
    onToggleMute: () -> Unit,
    onSendMessage: (String) -> Unit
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
                                CallState.IN_CALL -> "UDP Voice Call Active"
                                CallState.OUTGOING_RINGING -> "Calling..."
                                CallState.INCOMING_RINGING -> "Incoming Call..."
                                CallState.IDLE -> if (contact.online) "Online" else "Offline"
                            },
                            color = if (callState != CallState.IDLE) Color(0xFF25D366) else Color(0xFF8696A0),
                            fontSize = 12.sp
                        )
                    }
                },
                actions = {
                    if (callState == CallState.IDLE) {
                        IconButton(onClick = onStartCall, enabled = contact.online) {
                            Icon(
                                Icons.Default.Call,
                                contentDescription = "Call",
                                tint = if (contact.online) Color(0xFF25D366) else Color.Gray
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF1F2C34))
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
        ) {
            // Active Phone Call Controls Banner (Full-duplex phone UI, no Hold-to-Talk button)
            if (callState != CallState.IDLE) {
                Surface(
                    color = Color(0xFF1F2C34),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (callState == CallState.INCOMING_RINGING) {
                            Button(
                                onClick = onAcceptCall,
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
                                Icon(
                                    imageVector = if (isMuted) Icons.Default.MicOff else Icons.Default.Mic,
                                    contentDescription = "Mute"
                                )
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

            // WhatsApp-style Chat Bubbles
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(12.dp),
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
                            Text(
                                text = msg.text,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                fontSize = 15.sp
                            )
                        }
                    }
                }
            }

            // Bottom Message Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text("Message ${contact.name}") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp),
                    colors = editTextFieldColors()
                )
                Spacer(modifier = Modifier.width(8.dp))
                FilledIconButton(
                    onClick = {
                        if (draft.isNotBlank()) {
                            onSendMessage(draft.trim())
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
