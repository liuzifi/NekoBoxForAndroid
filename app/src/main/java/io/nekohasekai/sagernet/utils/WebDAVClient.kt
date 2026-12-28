package io.nekohasekai.sagernet.utils

import io.nekohasekai.sagernet.database.WebDAVServerConfig
import io.nekohasekai.sagernet.ktx.Logs
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

object WebDAVClient {

    fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun directoryUrl(config: WebDAVServerConfig): HttpUrl {
        val baseUrl = config.server.trim().trimEnd('/')
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            throw IllegalArgumentException("Invalid server URL: must start with http:// or https://")
        }
        val baseHttpUrl = baseUrl.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid server URL: $baseUrl")
        val folder = config.path.trim().trim('/').ifEmpty { "NekoBox" }
        return baseHttpUrl.newBuilder().apply {
            folder.split('/').filter { it.isNotEmpty() }.forEach { segment ->
                addPathSegment(segment)
            }
        }.build()
    }

    private fun auth(config: WebDAVServerConfig): String {
        return Credentials.basic(config.username, config.password)
    }

    fun uploadBackup(
        config: WebDAVServerConfig,
        backupData: ByteArray,
        fileName: String,
        client: OkHttpClient = defaultClient()
    ) {
        val dirUrl = directoryUrl(config)
        val authHeader = auth(config)
        val fileUrl = dirUrl.newBuilder()
            .addPathSegment(fileName)
            .build()

        Logs.d("WebDAV backup - Directory URL: $dirUrl")
        Logs.d("WebDAV backup - File URL: $fileUrl")

        // Check whether the backup directory exists.
        val propfindRequest = Request.Builder()
            .url(dirUrl)
            .method("PROPFIND", null)
            .header("Authorization", authHeader)
            .header("Depth", "0")
            .build()

        var needCreateDir = false
        client.newCall(propfindRequest).execute().use { response ->
            Logs.d("WebDAV backup - PROPFIND response: ${response.code}")
            when (response.code) {
                404 -> needCreateDir = true
                207 -> needCreateDir = false
                401 -> throw Exception("Authentication failed")
                else -> {
                    if (!response.isSuccessful) {
                        val errorBody = response.body?.string()
                        Logs.e("WebDAV backup - PROPFIND error: $errorBody")
                        throw Exception("Failed to check directory (${response.code}): ${response.message}")
                    }
                }
            }
        }

        if (needCreateDir) {
            Logs.d("WebDAV backup - Creating directory")
            val mkcolRequest = Request.Builder()
                .url(dirUrl)
                .method("MKCOL", null)
                .header("Authorization", authHeader)
                .build()

            client.newCall(mkcolRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    val errorBody = response.body?.string()
                    Logs.e("WebDAV backup - MKCOL error: $errorBody")
                    throw Exception("Failed to create directory (${response.code}): ${response.message}")
                }
            }
        }

        val putRequest = Request.Builder()
            .url(fileUrl)
            .put(backupData.toRequestBody("application/zip".toMediaType()))
            .header("Authorization", authHeader)
            .build()

        client.newCall(putRequest).execute().use { response ->
            if (!response.isSuccessful) {
                val errorBody = response.body?.string()
                Logs.e("WebDAV backup - PUT error: $errorBody")
                throw Exception("Upload failed (${response.code}): ${response.message}\n$errorBody")
            }
            Logs.d("WebDAV backup - Upload successful")
        }
    }

    fun downloadLatestBackup(
        config: WebDAVServerConfig,
        client: OkHttpClient = defaultClient()
    ): String {
        val dirUrl = directoryUrl(config)
        val authHeader = auth(config)

        Logs.d("WebDAV restore - Directory URL: $dirUrl")

        val propfindRequest = Request.Builder()
            .url(dirUrl)
            .method("PROPFIND", null)
            .header("Authorization", authHeader)
            .header("Depth", "1")
            .build()

        val latestBackup = client.newCall(propfindRequest).execute().use { response ->
            if (!response.isSuccessful && response.code != 207) {
                val errorBody = response.body?.string()
                Logs.e("WebDAV restore - PROPFIND error: $errorBody")
                throw Exception("Failed to list directory: ${response.message}")
            }

            val responseBody = response.body?.string() ?: throw Exception("Empty response")
            Logs.d("WebDAV restore - Directory listing: $responseBody")

            val patterns = listOf(
                """<D:href>[^<]*?nekobox_backup_[^<]*?\d{8}_\d{6}\.(json|zip)</D:href>""".toRegex(),
                """<d:href>[^<]*?nekobox_backup_[^<]*?\d{8}_\d{6}\.(json|zip)</d:href>""".toRegex(),
                """<href>[^<]*?nekobox_backup_[^<]*?\d{8}_\d{6}\.(json|zip)</href>""".toRegex()
            )

            val backupFiles = mutableListOf<String>()
            for (pattern in patterns) {
                pattern.findAll(responseBody).forEach { match ->
                    val href = match.value
                    Logs.d("WebDAV restore - Found backup file with pattern ${pattern.pattern}: $href")
                    val fileName = """nekobox_backup_[^<]*?\d{8}_\d{6}\.(json|zip)""".toRegex()
                        .find(href)?.value
                    if (fileName != null) {
                        backupFiles.add(fileName)
                    }
                }
                if (backupFiles.isNotEmpty()) break
            }

            Logs.d("WebDAV restore - Found ${backupFiles.size} backup files: ${backupFiles.joinToString()}")

            backupFiles.maxByOrNull { fileName ->
                """(\d{8}_\d{6})""".toRegex().find(fileName)?.value ?: ""
            } ?: throw Exception("No backup found")
        }

        val fileUrl = dirUrl.newBuilder()
            .addPathSegment(latestBackup)
            .build()
        Logs.d("WebDAV restore - File URL: $fileUrl")

        val getRequest = Request.Builder()
            .url(fileUrl)
            .get()
            .header("Authorization", authHeader)
            .build()

        val content = client.newCall(getRequest).execute().use { response ->
            if (!response.isSuccessful) {
                val errorBody = response.body?.string()
                Logs.e("WebDAV restore - GET error: $errorBody")
                throw Exception("Download failed (${response.code}): ${response.message}")
            }
            response.body?.bytes() ?: throw Exception("Empty backup file")
        }

        Logs.d("WebDAV restore - Successfully downloaded backup file, size: ${content.size}")

        return if (latestBackup.endsWith(".zip")) {
            ZipInputStream(content.inputStream()).use { zis ->
                zis.nextEntry?.let { entry ->
                    if (entry.name.endsWith(".json")) {
                        zis.readBytes().toString(Charsets.UTF_8)
                    } else {
                        throw Exception("Invalid backup file format")
                    }
                } ?: throw Exception("Invalid backup file format")
            }
        } else {
            content.toString(Charsets.UTF_8)
        }
    }
}
