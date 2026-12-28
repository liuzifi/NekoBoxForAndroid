package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.ktx.Logs
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class WebDAVServerConfig(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var server: String = "",
    var username: String = "",
    var password: String = "",
    var path: String = "NekoBox"
) {
    fun displayName(): String {
        if (name.isNotBlank()) return name.trim()
        val host = server.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
        return host.ifBlank { server.trim() }
    }

    fun displaySummary(): String {
        val base = server.trim().trimEnd('/')
        val folder = path.trim().trim('/').ifEmpty { "NekoBox" }
        val userPart = username.takeIf { it.isNotBlank() }?.let { "$it@" } ?: ""
        return "$userPart$base/$folder"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("server", server)
        put("username", username)
        put("password", password)
        put("path", path)
    }

    companion object {
        fun fromJson(json: JSONObject): WebDAVServerConfig {
            return WebDAVServerConfig(
                id = json.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = json.optString("name"),
                server = json.optString("server"),
                username = json.optString("username"),
                password = json.optString("password"),
                path = json.optString("path").ifBlank { "NekoBox" }
            )
        }
    }
}

object WebDAVConfigStore {
    private const val KEY_SERVERS = "webdavServers"

    fun load(): MutableList<WebDAVServerConfig> {
        val servers = mutableListOf<WebDAVServerConfig>()
        val raw = DataStore.configurationStore.getString(KEY_SERVERS)
        if (!raw.isNullOrBlank()) {
            try {
                val array = JSONArray(raw)
                for (i in 0 until array.length()) {
                    val json = array.optJSONObject(i) ?: continue
                    val config = WebDAVServerConfig.fromJson(json)
                    if (config.server.isNotBlank()) {
                        servers.add(config)
                    }
                }
            } catch (e: Exception) {
                Logs.w("Failed to parse WebDAV servers", e)
            }
        }

        if (servers.isEmpty()) {
            val legacyServer = DataStore.webdavServer?.trim().orEmpty()
            if (legacyServer.isNotEmpty()) {
                servers.add(
                    WebDAVServerConfig(
                        id = "legacy",
                        name = "",
                        server = legacyServer,
                        username = DataStore.webdavUsername.orEmpty(),
                        password = DataStore.webdavPassword.orEmpty(),
                        path = DataStore.webdavPath?.trim().orEmpty().ifEmpty { "NekoBox" }
                    )
                )
            }
        }
        return servers
    }

    fun save(servers: List<WebDAVServerConfig>) {
        val array = JSONArray()
        servers.forEach { array.put(it.toJson()) }
        DataStore.configurationStore.putString(KEY_SERVERS, array.toString())

        // Keep the legacy single-server keys in sync for compatibility.
        val first = servers.firstOrNull()
        DataStore.webdavServer = first?.server
        DataStore.webdavUsername = first?.username
        DataStore.webdavPassword = first?.password
        DataStore.webdavPath = first?.path ?: "NekoBox"
    }
}
