package com.ghitara.phoneapp.model

data class ServerConfig(
    val name: String,
    val serverIp: String,
    val serverPort: Int,
    val serverPassword: String
)

data class ContactUser(
    val name: String,
    val online: Boolean,
    val isLocal: Boolean = false,
    val ipAddress: String = "",
    val discoveryPort: Int = 0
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
    IN_CALL
}
