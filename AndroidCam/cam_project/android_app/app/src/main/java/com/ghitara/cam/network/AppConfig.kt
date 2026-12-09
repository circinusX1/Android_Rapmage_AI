package com.ghitara.cam.network

import android.content.Context

data class AppConfig(
    val serverDomain: String = "ghitara.com",
    val serverTcpPort: Int = 9900,
    val serverUdpPort: Int = 9901,
    val localTcpPort: Int = 8981,
    val cameraId: String = "cam_front_door",
    val authToken: String = "marius"
) {
    fun save(context: Context) {
        context.getSharedPreferences("ghitara_prefs", Context.MODE_PRIVATE).edit()
            .putString("serverDomain", serverDomain)
            .putInt("serverTcpPort", serverTcpPort)
            .putInt("serverUdpPort", serverUdpPort)
            .putInt("localTcpPort", localTcpPort)
            .putString("cameraId", cameraId)
            .putString("authToken", authToken)
            .apply()
    }

    companion object {
        fun load(context: Context): AppConfig {
            val prefs = context.getSharedPreferences("ghitara_prefs", Context.MODE_PRIVATE)
            return AppConfig(
                serverDomain = prefs.getString("serverDomain", "ghitara.com") ?: "ghitara.com",
                serverTcpPort = prefs.getInt("serverTcpPort", 9900),
                serverUdpPort = prefs.getInt("serverUdpPort", 9901),
                localTcpPort = prefs.getInt("localTcpPort", 8981).let { if (it == 8081) 8981 else it },
                cameraId = prefs.getString("cameraId", "cam_front_door") ?: "cam_front_door",
                authToken = prefs.getString("authToken", "marius") ?: "marius"
            )
        }
    }
}
