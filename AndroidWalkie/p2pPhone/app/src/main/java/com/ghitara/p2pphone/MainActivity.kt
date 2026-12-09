package com.ghitara.p2pphone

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
import com.ghitara.p2pphone.model.CallState
import com.ghitara.p2pphone.model.ChatMessage
import com.ghitara.p2pphone.model.ContactUser
import com.ghitara.p2pphone.model.ServerConfig
import com.ghitara.p2pphone.network.P2PTcpUdpEngine
import com.ghitara.p2pphone.service.P2PCallService
import com.ghitara.p2pphone.storage.ConfigStore
import com.ghitara.p2pphone.ui.ChatAndCallScreen
import com.ghitara.p2pphone.ui.ConnectingScreen
import com.ghitara.p2pphone.ui.ContactsScreen
import com.ghitara.p2pphone.ui.SetupScreen

class MainActivity : ComponentActivity() {

    private lateinit var configStore: ConfigStore
    private lateinit var engine: P2PTcpUdpEngine

    private var savedConfig by mutableStateOf<ServerConfig?>(null)
    private var isRegistered by mutableStateOf(false)
    private var isEditingRegistration by mutableStateOf(false)
    private var setupError by mutableStateOf<String?>(null)
    private var listError by mutableStateOf<String?>(null)

    private var contacts by mutableStateOf<List<ContactUser>>(emptyList())
    private var selectedContact by mutableStateOf<ContactUser?>(null)
    private var callState by mutableStateOf(CallState.IDLE)
    private var isMuted by mutableStateOf(false)
    private var connectedPeerIp by mutableStateOf("")
    private var connectedPeerPort by mutableStateOf(0)
    private val chatsByPeer = mutableStateMapOf<String, MutableList<ChatMessage>>()

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions()

        configStore = ConfigStore(applicationContext)
        savedConfig = configStore.loadConfig()

        engine = P2PTcpUdpEngine(
            context = applicationContext,
            onRegistered = { confirmedName ->
                runOnUiThread {
                    savedConfig?.let {
                        val updated = it.copy(name = confirmedName)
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
            onUsersUpdated = { list ->
                runOnUiThread {
                    contacts = list
                    selectedContact?.let { cur ->
                        list.find { it.name == cur.name }?.let { selectedContact = it }
                    }
                }
            },
            onIncomingRing = { caller ->
                runOnUiThread {
                    val peer = contacts.find { it.name == caller } ?: ContactUser(caller, true)
                    selectedContact = peer
                    callState = CallState.INCOMING_RINGING
                }
            },
            onP2PPaired = { peerName, peerIp, peerPort ->
                runOnUiThread {
                    connectedPeerIp = peerIp
                    connectedPeerPort = peerPort
                    callState = CallState.P2P_CONNECTED
                    startForegroundCall(peerName)
                }
            },
            onPeerEndpointUpdated = { peerIp, peerPort ->
                runOnUiThread {
                    connectedPeerIp = peerIp
                    connectedPeerPort = peerPort
                }
            },
            onCallEnded = {
                runOnUiThread {
                    callState = CallState.IDLE
                    isMuted = false
                    connectedPeerIp = ""
                    connectedPeerPort = 0
                    stopForegroundCall()
                }
            },
            onChatReceived = { fromPeer, text ->
                runOnUiThread {
                    chatsByPeer.getOrPut(fromPeer) { mutableStateListOf() }
                        .add(ChatMessage(sender = fromPeer, text = text, isMe = false))
                }
            },
            onError = { err ->
                runOnUiThread {
                    if (!isRegistered) setupError = err else listError = err
                }
            }
        )

        savedConfig?.let { engine.connectAndRegister(it, reconnect = true) }

        setContent {
            val activePeer = selectedContact
            if (savedConfig == null || setupError != null || isEditingRegistration) {
                SetupScreen(
                    initialConfig = savedConfig,
                    errorMessage = setupError,
                    onConnect = { cfg ->
                        val isSameUser = savedConfig?.name == cfg.name
                        savedConfig = cfg
                        isEditingRegistration = false
                        setupError = null
                        engine.connectAndRegister(cfg, reconnect = isSameUser)
                    }
                )
            } else if (!isRegistered) {
                ConnectingScreen(name = savedConfig?.name.orEmpty())
            } else if (activePeer != null) {
                val thread = chatsByPeer.getOrPut(activePeer.name) { mutableStateListOf() }
                ChatAndCallScreen(
                    contact = activePeer,
                    messages = thread,
                    callState = callState,
                    isMuted = isMuted,
                    peerIp = connectedPeerIp,
                    peerPort = connectedPeerPort,
                    onBack = {
                        if (callState != CallState.IDLE) engine.endCall()
                        selectedContact = null
                    },
                    onCall = {
                        callState = CallState.OUTGOING_RINGING
                        engine.callPeer(activePeer.name)
                    },
                    onAnswer = {
                        engine.acceptIncomingCall(activePeer.name)
                    },
                    onEndCall = {
                        engine.endCall()
                    },
                    onToggleMute = {
                        isMuted = !isMuted
                        engine.setMuted(isMuted)
                    },
                    onSendChat = { msg ->
                        if (engine.sendDirectP2PChat(msg)) {
                            thread.add(ChatMessage(sender = savedConfig?.name ?: "Me", text = msg, isMe = true))
                        }
                    }
                )
            } else {
                ContactsScreen(
                    myName = savedConfig?.name ?: "",
                    contacts = contacts,
                    errorMessage = listError,
                    onRefresh = {
                        listError = null
                        engine.requestUsers()
                    },
                    onOpenSettings = {
                        engine.stopAll()
                        isRegistered = false
                        isEditingRegistration = true
                    },
                    onSelectContact = { selectedContact = it },
                    onCallContact = { target ->
                        selectedContact = target
                        callState = CallState.OUTGOING_RINGING
                        engine.callPeer(target.name)
                    }
                )
            }
        }
    }

    private fun requestPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startForegroundCall(peer: String) {
        val intent = Intent(this, P2PCallService::class.java).apply {
            action = P2PCallService.ACTION_START
            putExtra(P2PCallService.EXTRA_PEER, peer)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopForegroundCall() {
        val intent = Intent(this, P2PCallService::class.java).apply {
            action = P2PCallService.ACTION_STOP
        }
        startService(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        engine.stopAll()
        stopForegroundCall()
    }
}
