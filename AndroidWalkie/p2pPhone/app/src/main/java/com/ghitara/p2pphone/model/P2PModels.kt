package com.ghitara.p2pphone.model

data class ServerConfig(
    val name: String,
    val serverIp: String,
    val serverPort: Int,
    val serverPassword: String
)

data class ContactUser(
    val name: String,
    val online: Boolean
)

data class ChatMessage(
    val id: Long = System.nanoTime(),
    val sender: String,
    val text: String,
    val isMe: Boolean,
    val timestamp: Long = System.currentTimeMillis()
)

enum class CallState {
    IDLE,
    OUTGOING_RINGING,
    INCOMING_RINGING,
    P2P_CONNECTED
}
