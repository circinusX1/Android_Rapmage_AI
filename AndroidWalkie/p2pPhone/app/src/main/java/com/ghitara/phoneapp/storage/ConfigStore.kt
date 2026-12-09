package com.ghitara.phoneapp.storage

import android.content.Context
import com.ghitara.phoneapp.model.ServerConfig

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("ghitara_phone_prefs", Context.MODE_PRIVATE)

    fun saveConfig(config: ServerConfig) {
        prefs.edit()
            .putString("name", config.name)
            .putString("server_ip", config.serverIp)
            .putInt("server_port", config.serverPort)
            .putString("server_password", config.serverPassword)
            .apply()
    }

    fun loadConfig(): ServerConfig? {
        val name = prefs.getString("name", null) ?: return null
        val ip = prefs.getString("server_ip", null) ?: return null
        val port = prefs.getInt("server_port", 8084)
        val pass = prefs.getString("server_password", null) ?: return null
        if (name.isBlank() || ip.isBlank() || pass.isBlank()) return null
        return ServerConfig(name, ip, port, pass)
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
