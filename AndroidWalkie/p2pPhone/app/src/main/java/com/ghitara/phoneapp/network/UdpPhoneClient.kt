package com.ghitara.phoneapp.network

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.util.Base64
import com.ghitara.phoneapp.crypto.CryptoHelper
import com.ghitara.phoneapp.model.ContactUser
import com.ghitara.phoneapp.model.ServerConfig
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class UdpPhoneClient(
    private val context: Context,
    private val onRegistered: (String) -> Unit,
    private val onNameTaken: (String) -> Unit,
    private val onAuthFailed: (String) -> Unit,
    private val onUsersListUpdated: (List<ContactUser>) -> Unit,
    private val onLocalPeersUpdated: (List<ContactUser>) -> Unit,
    private val onServerReachable: (Boolean) -> Unit,
    private val onIncomingCall: (String) -> Unit,
    private val onCallAccepted: (String) -> Unit,
    private val onCallEnded: () -> Unit,
    private val onChatReceived: (String, String) -> Unit,
    private val onError: (String) -> Unit
) {
    private var tcpSocket: Socket? = null
    private var tcpWriter: PrintWriter? = null
    private var udpSocket: DatagramSocket? = null
    private var serverAddress: InetAddress? = null
    private var config: ServerConfig? = null
    private var crypto: CryptoHelper? = null

    private val running = AtomicBoolean(false)
    private val inAudioCall = AtomicBoolean(false)
    private val isMuted = AtomicBoolean(false)

    private var activePeer: String = ""
    private var peerUdpAddress: InetAddress? = null
    private var peerUdpPort: Int = 0
    private var incomingLocalCall: Boolean = false

    private var ioExecutor = Executors.newCachedThreadPool()
    private var scheduler: ScheduledExecutorService? = null

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    private var ringtone: Ringtone? = null

    private var localIp: String = "0.0.0.0"
    private var localNetmask: String = "255.255.255.0"
    private var localUdpPort: Int = 0
    private val localPeers = mutableMapOf<String, ContactUser>()

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val FRAME_BYTES = 640 // 20ms of 16-bit mono PCM at 16kHz
    }

    private fun detectLocalNetwork() {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address) {
                        localIp = addr.hostAddress ?: continue
                        val prefix = iface.interfaceAddresses
                            .find { it.address == addr }?.networkPrefixLength?.toInt() ?: 24
                        localNetmask = prefixToMask(prefix)
                        return
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun prefixToMask(prefix: Int): String {
        val mask = (0xFFFFFFFF.toInt() shl (32 - prefix))
        return "${(mask shr 24) and 0xFF}.${(mask shr 16) and 0xFF}.${(mask shr 8) and 0xFF}.${mask and 0xFF}"
    }

    fun connectAndRegister(serverConfig: ServerConfig, reconnect: Boolean) {
        stop()
        config = serverConfig
        crypto = CryptoHelper(serverConfig.serverPassword)
        running.set(true)
        detectLocalNetwork()

        if (ioExecutor.isShutdown) {
            ioExecutor = Executors.newCachedThreadPool()
        }

        ioExecutor.execute {
            try {
                serverAddress = InetAddress.getByName(serverConfig.serverIp)
                udpSocket = try {
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        setBroadcast(true)
                        bind(InetSocketAddress(serverConfig.serverPort))
                    }
                } catch (_: Exception) {
                    DatagramSocket()
                }
                localUdpPort = udpSocket?.localPort ?: serverConfig.serverPort

                startUdpReceiveLoop()
                refreshLocalDiscovery()

                tcpSocket = Socket().apply {
                    connect(InetSocketAddress(serverAddress, serverConfig.serverPort), 4000)
                }
                tcpWriter = PrintWriter(tcpSocket!!.getOutputStream(), true)

                startTcpReceiveLoop()
                startKeepAliveLoop()

                // First PING registers / announces presence
                sendPing()
            } catch (e: Exception) {
                onServerReachable(false)
                onError("Network error: ${e.message ?: "Cannot connect to server"}")
            }
        }
    }

    private fun sendPing() {
        val cfg = config ?: return
        sendTcpJson(JSONObject().apply {
            put("type", "PING")
            put("id", cfg.name.trim())
            put("password", cfg.serverPassword)
            put("local_ip", localIp)
            put("local_netmask", localNetmask)
            put("local_udp_port", localUdpPort)
        })
        // Also send UDP hello so server learns public endpoint
        sendUdpJson(JSONObject().apply {
            put("type", "UDP_HELLO")
            put("id", cfg.name.trim())
        })
    }

    fun requestUsersList() {
        val cfg = config ?: return
        sendTcpJson(JSONObject().apply {
            put("type", "GET_USERS")
            put("from", cfg.name)
            put("password", cfg.serverPassword)
        })
    }

    fun startCall(targetUser: String, localIp: String = "", localPort: Int = 0) {
        val cfg = config ?: return
        activePeer = targetUser
        if (localIp.isNotBlank() && localPort > 0) {
            try {
                peerUdpAddress = InetAddress.getByName(localIp)
                peerUdpPort = localPort
                sendLanJson(JSONObject().apply {
                    put("type", "GHITARA_LOCAL_CALL_REQUEST")
                    put("from", cfg.name)
                    put("to", targetUser)
                }, peerUdpAddress!!, peerUdpPort)
            } catch (_: Exception) {}
            return
        }
        sendTcpJson(JSONObject().apply {
            put("type", "CALL_REQUEST")
            put("from", cfg.name)
            put("to", targetUser)
            put("password", cfg.serverPassword)
        })
    }

    fun acceptCall(callerUser: String) {
        stopRingAlert()
        val cfg = config ?: return
        activePeer = callerUser
        val localPeer = localPeers[callerUser]
        if (incomingLocalCall || localPeer?.isLocal == true) {
            incomingLocalCall = false
            if (!incomingLocalCall && localPeer != null) {
                peerUdpAddress = InetAddress.getByName(localPeer.ipAddress)
                peerUdpPort = localPeer.discoveryPort
            }
            sendLanJson(JSONObject().apply {
                put("type", "GHITARA_LOCAL_CALL_ACCEPT")
                put("from", cfg.name)
                put("to", callerUser
                )
            }, peerUdpAddress!!, peerUdpPort)
            startFullDuplexAudio(callerUser)
            onCallAccepted(callerUser)
            return
        }
        sendTcpJson(JSONObject().apply {
            put("type", "CALL_ACCEPT")
            put("from", cfg.name)
            put("to", callerUser)
            put("password", cfg.serverPassword)
        })
    }

    fun endCall() {
        stopRingAlert()
        val cfg = config
        if (cfg != null && activePeer.isNotEmpty()) {
            sendTcpJson(JSONObject().apply {
                put("type", "CALL_END")
                put("from", cfg.name)
                put("to", activePeer)
                put("password", cfg.serverPassword)
            })
        }
        stopFullDuplexAudio()
        peerUdpAddress = null
        peerUdpPort = 0
        activePeer = ""
        ringtone?.stop()
        onCallEnded()
        incomingLocalCall = false
    }

    fun setMuted(muted: Boolean) {
        isMuted.set(muted)
    }

    fun sendChatMessage(targetUser: String, plainText: String) {
        val cfg = config ?: return
        val enc = crypto?.encrypt(plainText.toByteArray(Charsets.UTF_8)) ?: return
        val b64 = Base64.encodeToString(enc, Base64.NO_WRAP)
        sendTcpJson(JSONObject().apply {
            put("type", "CHAT")
            put("from", cfg.name)
            put("to", targetUser)
            put("cipher", b64)
            put("password", cfg.serverPassword)
        })
    }

    private fun startTcpReceiveLoop() {
        ioExecutor.execute {
            try {
                val reader = BufferedReader(InputStreamReader(tcpSocket!!.getInputStream()))
                while (running.get()) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    try {
                        val decoded = Base64.decode(line, Base64.NO_WRAP)
                        val plainBytes = crypto?.decrypt(decoded) ?: continue
                        val json = JSONObject(String(plainBytes, Charsets.UTF_8))
                        handleIncomingJson(json)
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {
                if (running.get()) {
                    onServerReachable(false)
                    onError("TCP connection lost")
                }
            }
        }
    }

    private fun startUdpReceiveLoop() {
        ioExecutor.execute {
            val buffer = ByteArray(4096)
            while (running.get()) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    udpSocket?.receive(packet)
                    val len = packet.length
                    if (len <= 0) continue

                    val data = buffer.copyOf(len)
                    if (data[0] == 0x01.toByte() && len > 4) {
                        handleIncomingAudio(data, len)
                    } else {
                        val raw = String(data, Charsets.UTF_8)
                        if (raw.startsWith("UDP_TEST")) {
                            // Reply so server sees the tunnel is open
                            val reply = "UDP_REPLY"
                            val replyPacket = DatagramPacket(reply.toByteArray(), reply.length, packet.address, packet.port)
                            udpSocket?.send(replyPacket)
                        } else if (raw.startsWith("{")) {
                            try {
                                val json = JSONObject(raw)
                                if (!handleLanPacket(json, packet.address, packet.port)) {
                                    handleIncomingJson(json)
                                }
                            } catch (_: Exception) {}
                        }
                    }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
    }

    private fun handleIncomingJson(json: JSONObject) {
        when (json.optString("type")) {
            "PONG", "REGISTERED" -> {
                onServerReachable(true)
                val confirmedName = json.optString("name", config?.name ?: "")
                onRegistered(confirmedName)
                requestUsersList()
            }
            "NAME_TAKEN" -> onNameTaken(json.optString("reason", "Name already registered"))
            "AUTH_FAILED" -> onAuthFailed(json.optString("reason", "Invalid server password"))
            "USERS_LIST" -> {
                val arr = json.getJSONArray("users")
                val myName = config?.name ?: ""
                val list = mutableListOf<ContactUser>()
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val name = item.getString("name")
                    if (name != myName) {
                        list.add(ContactUser(name = name, online = item.optBoolean("online", false)))
                    }
                }
                onUsersListUpdated(list.sortedByDescending { it.online })
            }
            "RINGING" -> {
                val from = json.getString("from")
                activePeer = from
                startRingAlert()
                onIncomingCall(from)
            }
            "P2P_CONNECT" -> {
                stopRingAlert()
                val peer = json.getString("peer")
                val ip = json.getString("ip")
                val port = json.getInt("port")
                val mode = json.optString("mode", "punch")
                activePeer = peer
                try {
                    peerUdpAddress = InetAddress.getByName(ip)
                    peerUdpPort = port
                    // Punch a few packets
                    val punch = "PUNCH".toByteArray()
                    repeat(5) {
                        val p = DatagramPacket(punch, punch.size, peerUdpAddress, peerUdpPort)
                        udpSocket?.send(p)
                    }
                    startFullDuplexAudio(peer)
                    onCallAccepted(peer)
                } catch (e: Exception) {
                    onError("P2P connect failed: ${e.message}")
                }
            }
            "CALL_END" -> {
                stopRingAlert()
                stopFullDuplexAudio()
                activePeer = ""
                peerUdpAddress = null
                onCallEnded()
                incomingLocalCall = false
            }
            "CHAT" -> {
                val from = json.getString("from")
                val b64 = json.optString("cipher", "")
                val decoded = Base64.decode(b64, Base64.NO_WRAP)
                val plainBytes = crypto?.decrypt(decoded)
                if (plainBytes != null) {
                    onChatReceived(from, String(plainBytes, Charsets.UTF_8))
                }
            }
            "ERROR" -> onError(json.optString("reason", "Server error"))
        }
    }

    private fun handleIncomingAudio(data: ByteArray, len: Int) {
        if (!inAudioCall.get()) return
        var pos = 1
        val senderLen = data[pos++].toInt() and 0xFF
        if (pos + senderLen + 1 >= len) return
        pos += senderLen
        val targetLen = data[pos++].toInt() and 0xFF
        if (pos + targetLen >= len) return
        pos += targetLen

        val encryptedPcm = data.copyOfRange(pos, len)
        val pcm = crypto?.decrypt(encryptedPcm) ?: return
        audioTrack?.write(pcm, 0, pcm.size)
    }

    @SuppressLint("MissingPermission")
    private fun startFullDuplexAudio(peerName: String) {
        if (inAudioCall.getAndSet(true)) return
        val cfg = config ?: return
        if (peerUdpAddress == null || peerUdpPort == 0) return

        setSpeakerMode(true)

        val minPlayBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minPlayBuf, FRAME_BYTES * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack?.play()

        val minRecBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minRecBuf, FRAME_BYTES * 4)
        )
        audioRecord?.startRecording()

        ioExecutor.execute {
            val pcmFrame = ByteArray(FRAME_BYTES)
            val senderBytes = cfg.name.toByteArray(Charsets.UTF_8)
            val targetBytes = peerName.toByteArray(Charsets.UTF_8)

            while (inAudioCall.get() && running.get()) {
                val read = audioRecord?.read(pcmFrame, 0, pcmFrame.size) ?: -1
                if (read > 0 && !isMuted.get() && peerUdpAddress != null) {
                    val encPcm = crypto?.encrypt(pcmFrame.copyOf(read)) ?: continue
                    val out = ByteArrayOutputStream()
                    out.write(0x01)
                    out.write(senderBytes.size)
                    out.write(senderBytes)
                    out.write(targetBytes.size)
                    out.write(targetBytes)
                    out.write(encPcm)
                    val packet = DatagramPacket(out.toByteArray(), out.size(), peerUdpAddress, peerUdpPort)
                    try {
                        udpSocket?.send(packet)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun stopFullDuplexAudio() {
        inAudioCall.set(false)
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null

        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null

        setSpeakerMode(false)
    }

    private fun setSpeakerMode(enabled: Boolean) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (enabled) {
                val speaker = audioManager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) audioManager.setCommunicationDevice(speaker)
            } else {
                audioManager.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = enabled
        }
    }

    private fun startKeepAliveLoop() {
        scheduler?.shutdownNow()
        scheduler = Executors.newSingleThreadScheduledExecutor()
        scheduler?.scheduleWithFixedDelay({
            if (running.get()) {
                sendPing()
            }
        }, 10, 10, TimeUnit.SECONDS)
    }

    private fun sendTcpJson(json: JSONObject) {
        val plain = json.toString()
        val enc = crypto?.encrypt(plain.toByteArray(Charsets.UTF_8)) ?: return
        val b64 = Base64.encodeToString(enc, Base64.NO_WRAP)
        ioExecutor.execute {
            try {
                tcpWriter?.println(b64)
            } catch (_: Exception) {}
        }
    }

    private fun sendLanJson(json: JSONObject, address: InetAddress, port: Int) {
        ioExecutor.execute {
            try {
                val bytes = json.toString().toByteArray(Charsets.UTF_8)
                udpSocket?.send(DatagramPacket(bytes, bytes.size, address, port))
            } catch (_: Exception) {}
        }
    }

    private fun sendUdpJson(json: JSONObject) {
        val plain = json.toString()
        val enc = crypto?.encrypt(plain.toByteArray(Charsets.UTF_8)) ?: return
        val b64 = Base64.encodeToString(enc, Base64.NO_WRAP)
        val addr = serverAddress ?: return
        val port = config?.serverPort ?: return
        ioExecutor.execute {
            try {
                val packet = DatagramPacket(b64.toByteArray(), b64.length, addr, port)
                udpSocket?.send(packet)
            } catch (_: Exception) {}
        }
    }

    fun stop() {
        stopRingAlert()
        val cfg = config
        if (running.get() && cfg != null) {
            sendTcpJson(JSONObject().apply {
                put("type", "LOGOFF")
                put("from", cfg.name)
                put("password", cfg.serverPassword)
            })
        }
        stopFullDuplexAudio()
        running.set(false)
        scheduler?.shutdownNow()
        try { tcpSocket?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        tcpSocket = null
        udpSocket = null
        tcpWriter = null
    }

    private fun playRingtone() {
        try {
            if (ringtone == null) {
                val ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ringtone = RingtoneManager.getRingtone(context, ringtoneUri)
            }
            ringtone?.play()
        } catch (e: Exception) {
            onError("Error playing ringtone: ${e.message}")
        }
    }

    private fun startRingAlert() {
        try {
            stopRingAlert()
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(context, uri)?.apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    isLooping = true
                }
                play()
            }
        } catch (_: Exception) {}
    }

    private fun stopRingAlert() {
        try {
            ringtone?.stop()
        } catch (_: Exception) {}
        ringtone = null
    }

    fun refreshLocalDiscovery() {
        val cfg = config ?: return
        val socket = udpSocket ?: return
        val port = cfg.serverPort
        val query = JSONObject().apply {
            put("type", "GHITARA_DISCOVERY_QUERY")
            put("app_id", "ghitara_phone")
            put("name", cfg.name.trim())
            put("port", port)
        }.toString().toByteArray(Charsets.UTF_8)

        ioExecutor.execute {
            var broadcastAddress: InetAddress? = null
            try {
                val ipParts = localIp.split(".").map { it.toIntOrNull() ?: 0 }
                val maskParts = localNetmask.split(".").map { it.toIntOrNull() ?: 0 }
                if (ipParts.size == 4 && maskParts.size == 4) {
                    val broadcast = ipParts.indices.joinToString(".") {
                        ((ipParts[it].toInt() or (maskParts[it].toInt().inv())) and 0xFF).toString()
                    }
                    broadcastAddress = InetAddress.getByName(broadcast)
                }
            } catch (_: Exception) {}

            repeat(4) { attempt ->
                try {
                    socket.setBroadcast(true)
                    socket.send(DatagramPacket(query, query.size, InetAddress.getByName("255.255.255.255"), port))
                    broadcastAddress?.let {
                        socket.send(DatagramPacket(query, query.size, it, port))
                    }
                } catch (e: Exception) {
                    onError("UDP discovery send failed: ${e.message ?: "broadcast unavailable"}")
                }
                if (attempt < 3) {
                    try { Thread.sleep(250) } catch (_: InterruptedException) {}
                }
            }
        }
    }

    private fun handleLanPacket(json: JSONObject, senderAddress: InetAddress, senderPort: Int): Boolean {
        val cfg = config ?: return false
        val myName = cfg.name.trim()
        return when (json.optString("type")) {
            "GHITARA_DISCOVERY_QUERY" -> {
                if (json.optString("app_id") == "ghitara_phone") {
                    val reply = JSONObject().apply {
                        put("type", "GHITARA_DISCOVERY_REPLY")
                        put("app_id", "ghitara_phone")
                        put("name", myName)
                        put("ip", localIp)
                        put("port", cfg.serverPort)
                    }.toString().toByteArray(Charsets.UTF_8)
                    try {
                        repeat(3) {
                            udpSocket?.send(DatagramPacket(reply, reply.size, senderAddress, senderPort))
                            try { Thread.sleep(100) } catch (_: InterruptedException) {}
                        }
                    } catch (_: Exception) {}
                }
                true
            }
            "GHITARA_DISCOVERY_REPLY" -> {
                if (json.optString("app_id") == "ghitara_phone") {
                    val name = json.optString("name").trim()
                    val ip = json.optString("ip", senderAddress.hostAddress ?: "")
                    val port = json.optInt("port", cfg.serverPort)
                    if (name.isNotEmpty() && name != myName) {
                        localPeers[name] = ContactUser(name, true, true, ip, port)
                        onLocalPeersUpdated(localPeers.values.sortedBy { it.name })
                    }
                }
                true
            }
            "GHITARA_LOCAL_CALL_REQUEST" -> {
                val from = json.optString("from")
                val to = json.optString("to")
                if (from.isNotEmpty() && (to.isEmpty() || to == myName)) {
                    activePeer = from
                    peerUdpAddress = senderAddress
                    peerUdpPort = senderPort
                    incomingLocalCall = true
                    startRingAlert()
                    onIncomingCall(from)
                }
                true
            }
            "GHITARA_LOCAL_CALL_ACCEPT" -> {
                stopRingAlert()
                val peer = json.optString("from", json.optString("peer", ""))
                if (peer.isNotEmpty()) {
                    activePeer = peer
                    peerUdpAddress = senderAddress
                    peerUdpPort = senderPort
                    startFullDuplexAudio(peer)
                    onCallAccepted(peer)
                }
                true
            }
            else -> false
        }
    }
}
