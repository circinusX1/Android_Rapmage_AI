package com.ghitara.p2pphone.network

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
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.NetworkCapabilities
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Base64
import com.ghitara.p2pphone.crypto.CryptoHelper
import com.ghitara.p2pphone.model.ContactUser
import com.ghitara.p2pphone.model.ServerConfig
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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * - TCP socket stays connected to the pairing server and sends TCP_PING every 5 seconds.
 * - Dynamic UDP socket bound to OS-assigned ephemeral port (port 0) for hairpin hole-punching
 *   and direct Peer-to-Peer voice + chat (never routed through server).
 */
class P2PTcpUdpEngine(
    private val context: Context,
    private val onRegistered: (String) -> Unit,
    private val onNameTaken: (String) -> Unit,
    private val onAuthFailed: (String) -> Unit,
    private val onUsersUpdated: (List<ContactUser>) -> Unit,
    private val onIncomingRing: (String) -> Unit,
    private val onP2PPaired: (String, String, Int) -> Unit,
    private val onPeerEndpointUpdated: (String, Int) -> Unit,
    private val onCallEnded: () -> Unit,
    private val onChatReceived: (String, String) -> Unit,
    private val onError: (String) -> Unit
) {
    private var config: ServerConfig? = null
    private var crypto: CryptoHelper? = null

    private var tcpSocket: Socket? = null
    private var tcpWriter: PrintWriter? = null

    // Dynamic ephemeral UDP port for direct P2P & hairpin NAT traversal
    private var udpSocket: DatagramSocket? = null
    private var localUdpPort: Int = 0
    private var peerUdpAddress: InetAddress? = null
    private var peerUdpPort: Int = 0
    private var activePeerName: String = ""

    private var localLanIp: String = ""
    private var localLanNetmask: String = ""

    private val running = AtomicBoolean(false)
    private val inP2PCall = AtomicBoolean(false)
    private val isMuted = AtomicBoolean(false)
    private val udpSendErrorReported = AtomicBoolean(false)

    private var executor = Executors.newCachedThreadPool()
    private var pingScheduler: ScheduledExecutorService? = null

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var ringtone: Ringtone? = null

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val FRAME_BYTES = 640
    }

    fun connectAndRegister(serverConfig: ServerConfig, reconnect: Boolean) {
        stopAll()
        config = serverConfig
        crypto = CryptoHelper(serverConfig.serverPassword)
        running.set(true)
        udpSendErrorReported.set(false)

        if (executor.isShutdown) {
            executor = Executors.newCachedThreadPool()
        }

        executor.execute {
            try {
                // 1. Bind dynamic UDP port (0 = OS assigns free dynamic port)
                val dSocket = DatagramSocket(0)
                udpSocket = dSocket
                localUdpPort = dSocket.localPort
                startDynamicUdpLoop(dSocket)

                // 2. Connect TCP control socket to server
                val tSocket = Socket(serverConfig.serverIp, serverConfig.serverPort)
                tcpSocket = tSocket
                tcpWriter = PrintWriter(tSocket.getOutputStream(), true)

                // 3. Register over TCP and advertise dynamic UDP port for hairpin pairing
                refreshLocalNetworkInfo()
                sendTcpJson(JSONObject().apply {
                    put("type", "REGISTER")
                    put("name", serverConfig.name.trim())
                    put("password", serverConfig.serverPassword)
                    put("reconnect", reconnect)
                    put("udp_port", localUdpPort)
                    put("local_ip", localLanIp)
                    put("local_netmask", localLanNetmask)
                })

                // 4. Start 5-second TCP ping loop
                startFiveSecondTcpPing()

                // 5. Listen for TCP server messages
                val reader = BufferedReader(InputStreamReader(tSocket.getInputStream()))
                while (running.get()) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    handleTcpMessage(JSONObject(line))
                }
            } catch (e: Exception) {
                if (running.get()) {
                    onError("TCP connection error: ${e.message ?: "Unable to connect"}")
                }
            }
        }
    }

    fun requestUsers() {
        val cfg = config ?: return
        sendTcpJson(JSONObject().apply {
            put("type", "GET_USERS")
            put("from", cfg.name)
            put("password", cfg.serverPassword)
        })
    }

    fun callPeer(targetName: String) {
        val cfg = config ?: return
        refreshLocalNetworkInfo()
        activePeerName = targetName
        sendTcpJson(JSONObject().apply {
            put("type", "CALL_REQUEST")
            put("from", cfg.name)
            put("to", targetName)
            put("password", cfg.serverPassword)
            put("udp_port", localUdpPort)
            put("local_ip", localLanIp)
            put("local_netmask", localLanNetmask)
        })
    }

    fun acceptIncomingCall(callerName: String) {
        val cfg = config ?: return
        refreshLocalNetworkInfo()
        stopRingAlert()
        activePeerName = callerName
        sendTcpJson(JSONObject().apply {
            put("type", "CALL_ACCEPT")
            put("from", cfg.name)
            put("to", callerName)
            put("password", cfg.serverPassword)
            put("udp_port", localUdpPort)
            put("local_ip", localLanIp)
            put("local_netmask", localLanNetmask)
        })
    }

    fun endCall() {
        stopRingAlert()
        val cfg = config
        if (cfg != null && activePeerName.isNotEmpty()) {
            sendTcpJson(JSONObject().apply {
                put("type", "CALL_END")
                put("from", cfg.name)
                put("to", activePeerName)
                put("password", cfg.serverPassword)
            })
        }
        stopP2PAudio()
        peerUdpAddress = null
        peerUdpPort = 0
        activePeerName = ""
        onCallEnded()
    }

    fun setMuted(muted: Boolean) {
        isMuted.set(muted)
    }

    // Sent directly Peer-to-Peer over dynamic UDP socket (bypasses server)
    fun sendDirectP2PChat(plainText: String): Boolean {
        val addr = peerUdpAddress ?: return false
        val port = peerUdpPort
        if (port <= 0) return false
        val enc = crypto?.encrypt(plainText.toByteArray(Charsets.UTF_8)) ?: return false
        val payload = JSONObject().apply {
            put("type", "P2P_CHAT")
            put("from", config?.name ?: "")
            put("cipher", Base64.encodeToString(enc, Base64.NO_WRAP))
        }.toString().toByteArray(Charsets.UTF_8)
        repeat(3) {
            sendUdpDirect("P2P_PUNCH:${config?.name ?: ""}".toByteArray(Charsets.UTF_8), addr, port)
            sendUdpDirect(payload, addr, port)
        }
        return true
    }

    private fun startFiveSecondTcpPing() {
        pingScheduler?.shutdownNow()
        pingScheduler = Executors.newSingleThreadScheduledExecutor()
        pingScheduler?.scheduleWithFixedDelay({
            val cfg = config ?: return@scheduleWithFixedDelay
            if (running.get()) {
                refreshLocalNetworkInfo()
                sendTcpJson(JSONObject().apply {
                    put("type", "TCP_PING")
                    put("from", cfg.name)
                    put("password", cfg.serverPassword)
                    put("udp_port", localUdpPort)
                    put("local_ip", localLanIp)
                    put("local_netmask", localLanNetmask)
                })
            }
        }, 5, 5, TimeUnit.SECONDS)
    }

    private fun handleTcpMessage(json: JSONObject) {
        when (json.optString("type")) {
            "REGISTERED" -> {
                onRegistered(json.getString("name"))
                requestUsers()
            }
            "NAME_TAKEN" -> onNameTaken(json.optString("reason", "Name already registered"))
            "AUTH_FAILED" -> onAuthFailed(json.optString("reason", "Invalid password"))
            "USERS_LIST" -> {
                val arr = json.getJSONArray("users")
                val myName = config?.name ?: ""
                val list = mutableListOf<ContactUser>()
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val uname = item.getString("name")
                    if (uname != myName) {
                        list.add(ContactUser(name = uname, online = item.optBoolean("online", false)))
                    }
                }
                onUsersUpdated(list.sortedByDescending { it.online })
            }
            "RINGING" -> {
                val from = json.getString("from")
                val peerIp = json.optString("peer_udp_ip", "")
                val peerPort = json.optInt("peer_udp_port", 0)
                activePeerName = from
                if (peerIp.isNotEmpty() && peerPort > 0) {
                    peerUdpAddress = InetAddress.getByName(peerIp)
                    peerUdpPort = peerPort
                }
                startRingAlert()
                onIncomingRing(from)
            }
            "P2P_PAIR" -> {
                val peer = json.getString("peer")
                val peerIp = json.optString("peer_udp_ip", "")
                val peerPort = json.optInt("peer_udp_port", 0)
                activePeerName = peer
                if (peerIp.isNotEmpty() && peerPort > 0) {
                    peerUdpAddress = InetAddress.getByName(peerIp)
                    peerUdpPort = peerPort
                    punchHairpinAndStartP2P(peerUdpAddress!!, peerUdpPort)
                }
                onP2PPaired(peer, peerIp, peerPort)
            }
            "CALL_END" -> {
                stopRingAlert()
                stopP2PAudio()
                peerUdpAddress = null
                peerUdpPort = 0
                activePeerName = ""
                onCallEnded()
            }
            "ERROR" -> onError(json.optString("reason", "Server error"))
        }
    }

    // Hairpin NAT hole-punching + direct P2P UDP media & chat loop
    private fun punchHairpinAndStartP2P(remoteAddr: InetAddress, remotePort: Int) {
        executor.execute {
            val punchMsg = "P2P_PUNCH:${config?.name ?: ""}".toByteArray(Charsets.UTF_8)
            repeat(4) {
                sendUdpDirect(punchMsg, remoteAddr, remotePort)
                Thread.sleep(60)
            }
            startP2PAudioStream(remoteAddr, remotePort)
        }
    }

    private fun startDynamicUdpLoop(socket: DatagramSocket) {
        executor.execute {
            val buf = ByteArray(4096)
            while (running.get() && !socket.isClosed) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val len = packet.length
                    if (len <= 0) continue

                    val text = if (buf[0] == '{'.code.toByte()) {
                        String(buf, 0, len, Charsets.UTF_8)
                    } else if (buf[0] == 'P'.code.toByte()) {
                        String(buf, 0, len, Charsets.UTF_8)
                    } else ""

                    if (text.startsWith("P2P_PUNCH:")) {
                        val changed = peerUdpAddress?.hostAddress != packet.address.hostAddress || peerUdpPort != packet.port
                        peerUdpAddress = packet.address
                        peerUdpPort = packet.port
                        if (changed) onPeerEndpointUpdated(packet.address.hostAddress ?: "Unknown", packet.port)
                    }

                    // 0x01 = Direct P2P Encrypted Voice Frame
                    if (buf[0] == 0x01.toByte() && len > 1 && inP2PCall.get()) {
                        val encPcm = buf.copyOfRange(1, len)
                        val pcm = crypto?.decrypt(encPcm)
                        if (pcm != null) {
                            audioTrack?.write(pcm, 0, pcm.size)
                        }
                    } else if (buf[0] == '{'.code.toByte()) {
                        val text = String(buf, 0, len, Charsets.UTF_8)
                        val obj = JSONObject(text)
                        if (obj.optString("type") == "P2P_CHAT") {
                            val from = obj.optString("from", activePeerName)
                            val b64 = obj.optString("cipher", "")
                            val dec = crypto?.decrypt(Base64.decode(b64, Base64.NO_WRAP))
                            if (dec != null) {
                                onChatReceived(from, String(dec, Charsets.UTF_8))
                            }
                        }
                    }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startP2PAudioStream(remoteAddr: InetAddress, remotePort: Int) {
        if (inP2PCall.getAndSet(true)) return
        setSpeakerMode(true)

        val minPlay = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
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
            .setBufferSizeInBytes(maxOf(minPlay, FRAME_BYTES * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack?.play()

        val minRec = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minRec, FRAME_BYTES * 4)
        )
        audioRecord?.startRecording()

        executor.execute {
            val frame = ByteArray(FRAME_BYTES)
            while (inP2PCall.get() && running.get()) {
                val read = audioRecord?.read(frame, 0, frame.size) ?: -1
                if (read > 0 && !isMuted.get()) {
                    val enc = crypto?.encrypt(frame.copyOf(read)) ?: continue
                    val out = ByteArrayOutputStream()
                    out.write(0x01)
                    out.write(enc)
                    sendUdpDirect(out.toByteArray(), remoteAddr, remotePort)
                }
            }
        }
    }

    private fun stopP2PAudio() {
        inP2PCall.set(false)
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
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (enabled) {
                val spk = am.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (spk != null) am.setCommunicationDevice(spk)
            } else {
                am.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = enabled
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRingAlert() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(context, uri)?.apply { play() }
        } catch (_: Exception) {}

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(600, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val vib = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                @Suppress("DEPRECATION")
                vib.vibrate(600)
            }
        } catch (_: Exception) {}
    }

    private fun stopRingAlert() {
        try {
            ringtone?.stop()
        } catch (_: Exception) {}
        ringtone = null
    }

    private fun sendTcpJson(obj: JSONObject) {
        executor.execute {
            try {
                tcpWriter?.println(obj.toString())
            } catch (_: Exception) {}
        }
    }

    private fun sendUdpDirect(bytes: ByteArray, addr: InetAddress, port: Int) {
        val socket = udpSocket ?: return
        if (socket.isClosed) return
        try {
            synchronized(socket) {
                if (!socket.isClosed) {
                    socket.send(DatagramPacket(bytes, bytes.size, addr, port))
                }
            }
        } catch (_: Exception) {
            if (running.get() && udpSendErrorReported.compareAndSet(false, true)) {
                onError("UDP send failed; check the peer endpoint and network")
            }
        }
    }

    private fun refreshLocalNetworkInfo() {
        var selectedIp = ""
        var selectedNetmask = ""

        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork
            val properties = network?.let { cm.getLinkProperties(it) }
            val ipv4Link = properties?.linkAddresses?.firstOrNull { link ->
                link.address is Inet4Address
            }
            if (ipv4Link != null) {
                selectedIp = ipv4Link.address.hostAddress ?: ""
                selectedNetmask = prefixLengthToNetmask(ipv4Link.prefixLength)
            }
        } catch (_: Exception) {
        }

        if (selectedIp.isEmpty()) {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                for (networkInterface in interfaces) {
                    if (!networkInterface.isUp || networkInterface.isLoopback) continue
                    val interfacesAddress = networkInterface.interfaceAddresses
                    val ipv4 = interfacesAddress.firstOrNull { ia ->
                        ia.address is Inet4Address
                    }
                    if (ipv4 != null) {
                        selectedIp = ipv4.address.hostAddress ?: ""
                        val prefix = ipv4.networkPrefixLength.toInt()
                        selectedNetmask = prefixLengthToNetmask(prefix)
                        break
                    }
                }
            } catch (_: Exception) {
            }
        }

        localLanIp = selectedIp
        localLanNetmask = selectedNetmask
    }

    private fun prefixLengthToNetmask(prefixLength: Int): String {
        val prefix = prefixLength.coerceIn(0, 32)
        val mask = if (prefix == 0) 0L else (0xffffffffL shl (32 - prefix)) and 0xffffffffL
        return listOf(24, 16, 8, 0).joinToString(".") { shift ->
            ((mask shr shift) and 0xff).toString()
        }
    }

    fun stopAll() {
        stopRingAlert()
        stopP2PAudio()
        running.set(false)
        pingScheduler?.shutdownNow()
        try { tcpSocket?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        tcpSocket = null
        udpSocket = null
    }
}
