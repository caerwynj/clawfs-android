package dev.clawfs.android.data

import android.content.Context

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): ConnectionConfig {
        return ConnectionConfig(
            registryHost = prefs.getString(KEY_REG_HOST, InfernoRegistry.DEFAULT_HOST)
                ?: InfernoRegistry.DEFAULT_HOST,
            registryPort = prefs.getInt(KEY_REG_PORT, InfernoRegistry.DEFAULT_PORT),
            directAddress = prefs.getString(KEY_DIRECT_ADDR, "") ?: "",
            username = prefs.getString(KEY_USERNAME, "android") ?: "android",
            autoConnect = prefs.getBoolean(KEY_AUTO_CONNECT, true)
        )
    }

    fun save(config: ConnectionConfig) {
        prefs.edit()
            .putString(KEY_REG_HOST, config.registryHost.trim())
            .putInt(KEY_REG_PORT, config.registryPort)
            .putString(KEY_DIRECT_ADDR, config.directAddress.trim())
            .putString(KEY_USERNAME, config.username.trim().ifEmpty { "android" })
            .putBoolean(KEY_AUTO_CONNECT, config.autoConnect)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "clawfs_settings"
        private const val KEY_REG_HOST = "registry_host"
        private const val KEY_REG_PORT = "registry_port"
        private const val KEY_DIRECT_ADDR = "direct_address"
        private const val KEY_USERNAME = "username"
        private const val KEY_AUTO_CONNECT = "auto_connect"
    }
}
