package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.WebDAVConfigStore
import io.nekohasekai.sagernet.database.WebDAVServerConfig
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URL
import java.util.concurrent.TimeUnit

class WebDAVSettingsActivity : ThemedActivity() {

    private lateinit var toolbar: Toolbar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.layout_webdav_settings)
        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.apply {
            setTitle(R.string.webdav_settings)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        supportFragmentManager.beginTransaction()
            .replace(R.id.settings, WebDAVSettingsFragment())
            .commit()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    class WebDAVSettingsFragment : PreferenceFragmentCompat(), PreferenceFragmentCompat.OnPreferenceStartFragmentCallback {
        private var lastClickTime = 0L
        private val DEBOUNCE_TIME = 1000L  // 1秒内不允许重复点击
        private var isFragmentAlive = true

        private fun isClickAllowed(): Boolean {
            val currentTime = System.currentTimeMillis()
            val isAllowed = currentTime - lastClickTime > DEBOUNCE_TIME
            if (isAllowed) {
                lastClickTime = currentTime
            }
            return isAllowed
        }

        override fun onDestroy() {
            isFragmentAlive = false
            super.onDestroy()
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.preferenceDataStore = DataStore.configurationStore
            addPreferencesFromResource(R.xml.webdav_preferences)
            buildPreferences()
        }

        private fun buildPreferences() {
            val screen = preferenceScreen ?: return
            val context = requireContext()
            screen.removeAll()

            val servers = WebDAVConfigStore.load()
            if (servers.isEmpty()) {
                screen.addPreference(Preference(context).apply {
                    key = "webdavEmpty"
                    title = getString(R.string.webdav_no_servers)
                    summary = getString(R.string.webdav_no_servers_summary)
                    isSelectable = false
                })
            }

            servers.forEach { config ->
                screen.addPreference(Preference(context).apply {
                    key = "webdavServer_${config.id}"
                    title = config.displayName()
                    summary = config.displaySummary()
                    setIcon(R.drawable.ic_file_cloud_queue)
                    setOnPreferenceClickListener {
                        showEditDialog(config)
                        true
                    }
                })
            }

            screen.addPreference(Preference(context).apply {
                key = "webdavAddServer"
                title = getString(R.string.webdav_add_server)
                summary = getString(R.string.webdav_add_server_summary)
                setIcon(R.drawable.ic_action_note_add)
                setOnPreferenceClickListener {
                    showEditDialog(null)
                    true
                }
            })

            screen.addPreference(Preference(context).apply {
                key = "webdavTest"
                title = getString(R.string.webdav_test)
                summary = getString(R.string.webdav_test_all_summary)
                setIcon(R.drawable.ic_baseline_cast_connected_24)
                setOnPreferenceClickListener {
                    if (isClickAllowed()) {
                        testAllWebDAV()
                    } else {
                        Snackbar.make(requireView(), "请稍后再试", Snackbar.LENGTH_SHORT).show()
                    }
                    true
                }
            })
        }

        private fun showEditDialog(existing: WebDAVServerConfig?) {
            val context = requireContext()
            val dialogView = layoutInflater.inflate(R.layout.layout_webdav_server_dialog, null)
            val nameEdit = dialogView.findViewById<EditText>(R.id.webdav_name)
            val serverEdit = dialogView.findViewById<EditText>(R.id.webdav_server)
            val usernameEdit = dialogView.findViewById<EditText>(R.id.webdav_username)
            val passwordEdit = dialogView.findViewById<EditText>(R.id.webdav_password)
            val pathEdit = dialogView.findViewById<EditText>(R.id.webdav_path)

            passwordEdit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (existing != null) {
                nameEdit.setText(existing.name)
                serverEdit.setText(existing.server)
                usernameEdit.setText(existing.username)
                passwordEdit.setText(existing.password)
                pathEdit.setText(existing.path)
            } else {
                pathEdit.setText("NekoBox")
            }

            val builder = MaterialAlertDialogBuilder(context)
                .setTitle(
                    if (existing == null) R.string.webdav_add_server else R.string.webdav_edit_server
                )
                .setView(dialogView)
                .setPositiveButton(R.string.save, null)
                .setNegativeButton(android.R.string.cancel, null)
            if (existing != null) {
                builder.setNeutralButton(R.string.delete, null)
            }

            val dialog = builder.create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val server = serverEdit.text.toString().trim()
                    if (server.isEmpty() ||
                        (!server.startsWith("http://") && !server.startsWith("https://"))
                    ) {
                        serverEdit.error = getString(R.string.webdav_invalid_server)
                        return@setOnClickListener
                    }

                    val path = pathEdit.text.toString().trim().trim('/').ifEmpty { "NekoBox" }
                    val saved = existing?.copy(
                        name = nameEdit.text.toString().trim(),
                        server = server,
                        username = usernameEdit.text.toString().trim(),
                        password = passwordEdit.text.toString(),
                        path = path
                    ) ?: WebDAVServerConfig(
                        name = nameEdit.text.toString().trim(),
                        server = server,
                        username = usernameEdit.text.toString().trim(),
                        password = passwordEdit.text.toString(),
                        path = path
                    )

                    val servers = WebDAVConfigStore.load()
                    val index = servers.indexOfFirst { it.id == saved.id }
                    if (index >= 0) {
                        servers[index] = saved
                    } else {
                        servers.add(saved)
                    }
                    WebDAVConfigStore.save(servers)
                    dialog.dismiss()
                    buildPreferences()
                }

                if (existing != null) {
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        MaterialAlertDialogBuilder(context)
                            .setTitle(R.string.webdav_delete_server)
                            .setMessage(
                                getString(
                                    R.string.webdav_delete_server_confirm,
                                    existing.displayName()
                                )
                            )
                            .setPositiveButton(R.string.delete) { _, _ ->
                                val servers = WebDAVConfigStore.load()
                                servers.removeAll { it.id == existing.id }
                                WebDAVConfigStore.save(servers)
                                dialog.dismiss()
                                buildPreferences()
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                }
            }
            dialog.show()
        }

        private fun testAllWebDAV() {
            val servers = WebDAVConfigStore.load()
            if (servers.isEmpty()) {
                Snackbar.make(requireView(), R.string.webdav_server_empty, Snackbar.LENGTH_SHORT).show()
                return
            }
            val successLabel = getString(R.string.webdav_test_success)
            runOnDefaultDispatcher {
                val client = OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .writeTimeout(10, TimeUnit.SECONDS)
                    .build()
                val lines = mutableListOf<String>()
                for (config in servers) {
                    try {
                        testSingleWebDAV(config, client)
                        lines.add("✓ ${config.displayName()}: $successLabel")
                    } catch (e: Exception) {
                        lines.add("✗ ${config.displayName()}: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
                onMainDispatcher {
                    if (!isFragmentAlive || !isAdded) return@onMainDispatcher
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.webdav_test_result_title)
                        .setMessage(lines.joinToString("\n"))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }

        private fun testSingleWebDAV(config: WebDAVServerConfig, client: OkHttpClient) {
            val server = config.server.trim()
            if (server.isBlank()) {
                throw Exception(getString(R.string.webdav_server_empty))
            }

            val url = URL(server)
            val authHeader = Credentials.basic(config.username, config.password)

            val authRequest = Request.Builder()
                .url(url)
                .method("PROPFIND", null)
                .header("Authorization", authHeader)
                .header("Depth", "0")
                .build()

            client.newCall(authRequest).execute().use { response ->
                when (response.code) {
                    401 -> throw Exception(getString(R.string.webdav_auth_error))
                    403 -> throw Exception(getString(R.string.webdav_permission_denied))
                    404 -> throw Exception(getString(R.string.webdav_server_not_found))
                    in 500..599 -> throw Exception(getString(R.string.webdav_server_error))
                }
                if (!response.isSuccessful) {
                    throw Exception(getString(R.string.webdav_connect_failed, response.code))
                }
            }

            val path = config.path.trim().trim('/')
            if (path.isNotBlank()) {
                val baseHttpUrl = server.trimEnd('/').toHttpUrlOrNull()
                    ?: throw Exception(getString(R.string.webdav_server_not_found))

                val dirUrl = baseHttpUrl.newBuilder().apply {
                    path.split('/').filter { it.isNotEmpty() }.forEach { segment ->
                        addPathSegment(segment)
                    }
                }.build()

                val dirRequest = Request.Builder()
                    .url(dirUrl)
                    .method("MKCOL", null)
                    .header("Authorization", authHeader)
                    .build()

                client.newCall(dirRequest).execute().use { response ->
                    if (!response.isSuccessful && response.code != 405) {  // 405 表示目录已存在
                        throw Exception(getString(R.string.webdav_create_dir_failed))
                    }
                }
            }
        }

        override fun onPreferenceStartFragment(caller: PreferenceFragmentCompat, pref: Preference): Boolean {
            return false
        }
    }
}
