package com.ghitara.phoneapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import com.ghitara.phoneapp.model.CallState
import com.ghitara.phoneapp.model.ChatMessage
import com.ghitara.phoneapp.model.ContactUser
import com.ghitara.phoneapp.model.ServerConfig
import com.ghitara.phoneapp.network.UdpPhoneClient
import com.ghitara.phoneapp.service.PhoneCallService
import com.ghitara.phoneapp.storage.ConfigStore
import com.ghitara.phoneapp.ui.ContactsListScreen
import com.ghitara.phoneapp.ui.ConversationAndCallScreen
import com.ghitara.phoneapp.ui.SetupPromptScreen

class MainActivity : ComponentActivity() {

    private lateinit var configStore: ConfigStore
    private lateinit var udpClient: UdpPhoneClient

    private var savedConfig by mutableStateOf<ServerConfig?>(null)
    private var isRegistered by mutableStateOf(false)
    private var showSetup by mutableStateOf(false)
    private var setupError by mutableStateOf<String?>(null)
    private var listError by mutableStateOf<String?>(null)

    private var contacts by mutableStateOf<List<ContactUser>>(emptyList())
    private var serverContacts by mutableStateOf<List<ContactUser>>(emptyList())
    private var localContacts by mutableStateOf<List<ContactUser>>(emptyList())
    private var selectedContact by mutableStateOf<ContactUser?>(null)
    private var callState by mutableStateOf(CallState.IDLE)
    private var isMuted by mutableStateOf(false)

    private val chatsByUser = mutableStateMapOf<String, MutableList<ChatMessage>>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissionsIfNeeded()

        configStore = ConfigStore(applicationContext)
        savedConfig = configStore.loadConfig()

        udpClient = UdpPhoneClient(
            context = applicationContext,
            onRegistered = { confirmedName ->
                runOnUiThread {
                    val cfg = savedConfig
                    if (cfg != null) {
                        val updated = cfg.copy(name = confirmedName)
                        savedConfig = updated
                        configStore.saveConfig(updated)
                    }
                    isRegistered = true
                    setupError = null
                }
            },
            onNameTaken = { reason ->
                runOnUiThread {
                    isRegistered = false
                    setupError = reason
                }
            },
            onAuthFailed = { reason ->
                runOnUiThread {
                    isRegistered = false
                    setupError = reason
                }
            },
            onUsersListUpdated = { users ->
                runOnUiThread {
                    serverContacts = users
                    contacts = (users + localContacts).distinctBy { it.name }.sortedByDescending { it.online }
                    selectedContact?.let { sel ->
                        contacts.find { it.name == sel.name }?.let { selectedContact = it }
                    }
                }
            },
            onLocalPeersUpdated = { users ->
                runOnUiThread {
                    localContacts = users
                    contacts = (serverContacts + users).distinctBy { it.name }.sortedByDescending { it.online }
                    selectedContact?.let { sel ->
                        contacts.find { it.name == sel.name }?.let { selectedContact = it }
                    }
                }
            },
            onServerReachable = { reachable ->
                runOnUiThread {
                    if (reachable) {
                        isRegistered = true
                    } else {
                        listError = "Server unreachable. Local discovery is active."
                    }
                }
            },
            onIncomingCall = { callerName ->
                runOnUiThread {
                    val peer = contacts.find { it.name == callerName }
                        ?: ContactUser(name = callerName, online = true)
                    selectedContact = peer
                    callState = CallState.INCOMING_RINGING
                }
            },
            onCallAccepted = { peerName ->
                runOnUiThread {
                    callState = CallState.IN_CALL
                    startCallForegroundService(peerName)
                }
            },
            onCallEnded = {
                runOnUiThread {
                    callState = CallState.IDLE
                    isMuted = false
                    stopCallForegroundService()
                }
            },
            onChatReceived = { fromUser, text ->
                runOnUiThread {
                    val list = chatsByUser.getOrPut(fromUser) { mutableStateListOf() }
                    list.add(ChatMessage(sender = fromUser, text = text, isMe = false))
                }
            },
            onError = { err ->
                runOnUiThread {
                    if (!isRegistered) setupError = err else listError = err
                }
            }
        )

        savedConfig?.let { config ->
            isRegistered = true
            udpClient.connectAndRegister(config, reconnect = true)
        }

        setContent {
            val activeContact = selectedContact
            if (showSetup || savedConfig == null) {
                SetupPromptScreen(
                    initialConfig = savedConfig,
                    errorMessage = setupError,
                    onConnect = { newConfig ->
                        val isSameSavedUser = savedConfig?.name == newConfig.name
                        savedConfig = newConfig
                        setupError = null
                        showSetup = false
                        isRegistered = true
                        udpClient.connectAndRegister(newConfig, reconnect = isSameSavedUser)
                    },
                    onClose = if (savedConfig != null) {
                        {
                            showSetup = false
                            isRegistered = true
                        }
                    } else null
                )
            } else if (activeContact != null) {
                val thread = chatsByUser.getOrPut(activeContact.name) { mutableStateListOf() }
                ConversationAndCallScreen(
                    contact = activeContact,
                    messages = thread,
                    callState = callState,
                    isMuted = isMuted,
                    onBack = {
                        if (callState != CallState.IDLE) {
                            udpClient.endCall()
                        }
                        selectedContact = null
                    },
                    onStartCall = {
                        callState = CallState.OUTGOING_RINGING
                        udpClient.startCall(activeContact.name, activeContact.ipAddress, activeContact.discoveryPort)
                    },
                    onAcceptCall = {
                        callState = CallState.IN_CALL
                        udpClient.acceptCall(activeContact.name)
                        startCallForegroundService(activeContact.name)
                    },
                    onEndCall = {
                        udpClient.endCall()
                    },
                    onToggleMute = {
                        isMuted = !isMuted
                        udpClient.setMuted(isMuted)
                    },
                    onSendMessage = { text ->
                        udpClient.sendChatMessage(activeContact.name, text)
                        thread.add(
                            ChatMessage(
                                sender = savedConfig?.name ?: "Me",
                                text = text,
                                isMe = true
                            )
                        )
                    }
                )
            } else {
                ContactsListScreen(
                    myName = savedConfig?.name ?: "",
                    contacts = contacts,
                    errorMessage = listError,
                    onRefresh = {
                        listError = null
                        udpClient.requestUsersList()
                        udpClient.refreshLocalDiscovery()
                    },
                    onOpenSettings = {
                        udpClient.stop()
                        showSetup = true
                    },
                    onSelectContact = { contact ->
                        selectedContact = contact
                    },
                    onCallContact = { contact ->
                        selectedContact = contact
                        callState = CallState.OUTGOING_RINGING
                        udpClient.startCall(contact.name, contact.ipAddress, contact.discoveryPort)
                    }
                )
            }
        }
    }

    private fun requestPermissionsIfNeeded() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startCallForegroundService(peer: String) {
        val intent = Intent(this, PhoneCallService::class.java).apply {
            action = PhoneCallService.ACTION_START
            putExtra(PhoneCallService.EXTRA_PEER, peer)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopCallForegroundService() {
        val intent = Intent(this, PhoneCallService::class.java).apply {
            action = PhoneCallService.ACTION_STOP
        }
        startService(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        udpClient.stop()
        stopCallForegroundService()
    }
}
