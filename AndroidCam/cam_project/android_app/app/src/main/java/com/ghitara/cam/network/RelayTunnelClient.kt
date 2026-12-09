package com.ghitara.cam.network

import kotlinx.coroutines.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

class RelayTunnelClient(
    private val config: AppConfig,
    private val onStatusChange: (String) -> Unit
) {
    private var job: Job? = null
    private val writeLock = Any()

    fun start(scope: CoroutineScope) {
        stop()
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    onStatusChange("Connecting to ${config.serverDomain}:${config.serverTcpPort}...")
                    val socket = Socket()
                    socket.connect(InetSocketAddress(config.serverDomain, config.serverTcpPort), 5000)
                    val input = DataInputStream(socket.getInputStream())
                    val output = DataOutputStream(socket.getOutputStream())

                    val authLine = "AUTH ${config.authToken} ${config.cameraId} ${config.cameraId}\n"
                    output.write(authLine.toByteArray(Charsets.UTF_8))
                    output.flush()

                    val resp = readLineAscii(input)
                    if (resp != "OK") {
                        onStatusChange("Relay Auth Failed: $resp")
                        socket.close()
                        delay(5000)
                        continue
                    }

                    onStatusChange("Connected to ${config.serverDomain}:${config.serverTcpPort}")

                    val activeStreams = ConcurrentHashMap<Int, Socket>()

                    while (isActive && !socket.isClosed) {
                        val streamId = input.readInt()
                        val payloadLen = input.readInt()
                        val reqBytes = ByteArray(payloadLen)
                        if (payloadLen > 0) {
                            input.readFully(reqBytes)
                        }

                        launch(Dispatchers.IO) {
                            try {
                                val localSock = Socket("127.0.0.1", config.localTcpPort)
                                activeStreams[streamId] = localSock
                                localSock.getOutputStream().write(reqBytes)
                                localSock.getOutputStream().flush()

                                val buf = ByteArray(8192)
                                val localIn = localSock.getInputStream()
                                while (true) {
                                    val n = localIn.read(buf)
                                    if (n <= 0) break
                                    synchronized(writeLock) {
                                        output.writeInt(streamId)
                                        output.writeInt(n)
                                        output.write(buf, 0, n)
                                        output.flush()
                                    }
                                }
                                synchronized(writeLock) {
                                    output.writeInt(streamId)
                                    output.writeInt(0)
                                    output.flush()
                                }
                                localSock.close()
                            } catch (e: Exception) {
                                synchronized(writeLock) {
                                    try {
                                        output.writeInt(streamId)
                                        output.writeInt(0)
                                        output.flush()
                                    } catch (_: Exception) {}
                                }
                            } finally {
                                activeStreams.remove(streamId)
                            }
                        }
                    }
                } catch (e: Exception) {
                    onStatusChange("Relay Disconnected (${e.message ?: "retrying"})")
                    delay(4000)
                }
            }
        }
    }

    fun sendUdpFrame(jpegBytes: ByteArray) {
        if (config.serverUdpPort <= 0) return
        try {
            val header = "${config.authToken}|${config.cameraId}|".toByteArray(Charsets.UTF_8)
            val packetData = header + jpegBytes
            if (packetData.size > 65000) return
            val addr = InetAddress.getByName(config.serverDomain)
            val packet = DatagramPacket(packetData, packetData.size, addr, config.serverUdpPort)
            DatagramSocket().use { it.send(packet) }
        } catch (_: Exception) {}
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun readLineAscii(input: DataInputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1 || b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    companion object {
        suspend fun testConnection(config: AppConfig): Result<Long> = withContext(Dispatchers.IO) {
            try {
                val start = System.currentTimeMillis()
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(config.serverDomain, config.serverTcpPort), 4000)
                    val out = sock.getOutputStream()
                    val inp = DataInputStream(sock.getInputStream())
                    out.write("AUTH ${config.authToken} TEST TestProbe\n".toByteArray())
                    out.flush()
                    val sb = StringBuilder()
                    while (true) {
                        val b = inp.read()
                        if (b == -1 || b == '\n'.code) break
                        if (b != '\r'.code) sb.append(b.toChar())
                    }
                    val elapsed = System.currentTimeMillis() - start
                    if (sb.toString() == "OK") Result.success(elapsed)
                    else Result.failure(Exception("Server rejected auth: $sb"))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
}
