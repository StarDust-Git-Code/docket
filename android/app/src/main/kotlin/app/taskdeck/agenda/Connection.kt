package app.taskdeck.agenda

import android.content.Context
import android.content.pm.ApplicationInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

data class Credentials(val origin: String, val token: String)

class Connection(context: Context) {
    private val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    private val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    val origin: String? get() = preferences.getString("origin", null)
    var hideTitles: Boolean
        get() = preferences.getBoolean("widgetPrivacy", false)
        set(value) { preferences.edit().putBoolean("widgetPrivacy", value).apply() }

    internal var widgetTone: WidgetTone
        get() = if (preferences.getString("widgetTone", null) == WidgetTone.CREAM.name)
            WidgetTone.CREAM else WidgetTone.INK
        set(value) { preferences.edit().putString("widgetTone", value.name).apply() }

    var widgetOpaque: Boolean
        get() = preferences.getBoolean("widgetOpaque", false)
        set(value) { preferences.edit().putBoolean("widgetOpaque", value).apply() }

    fun save(input: String, token: String) {
        val value = try { URI(input.trim()) } catch (_: Exception) { throw IllegalArgumentException("Enter a valid server URL.") }
        val localDebug = debuggable && value.scheme == "http" && value.host == "127.0.0.1"
        require(localDebug || value.scheme == "https") { "Use an HTTPS server URL." }
        require(value.host != null && value.userInfo == null && value.query == null &&
            value.fragment == null && value.path in listOf("", "/")) { "Enter the server origin without a path." }
        val newOrigin = URI(value.scheme, null, value.host.lowercase(), value.port, null, null, null).toString()
        require(origin == null || origin == newOrigin) { "Changing servers requires clearing the app's local data first." }
        require(token.matches(Regex("[a-f0-9]{64}"))) { "Enter the 64-character Android token." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        check(preferences.edit().putString("origin", newOrigin)
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("token", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }

    fun credentials(): Credentials? {
        val current = origin ?: return null
        val encrypted = preferences.getString("token", null) ?: return null
        val iv = preferences.getString("iv", null) ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        return Credentials(current, cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)).toString(Charsets.UTF_8))
    }

    private fun key(): SecretKey = synchronized(Connection::class.java) {
        val alias = "taskdeck_connection_v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(alias, null)
        if (existing is SecretKey) return@synchronized existing
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
}

class ApiFailure(val status: Int, val code: String) : Exception(code)

class TaskApi(private val credentials: Credentials) {
    fun get(): JSONObject = request("/v1/tasks")
    fun mutate(item: PendingMutation): JSONObject =
        request("/v1/mutations", JSONObject().put("operations", item.operations), item.key)
    fun chat(input: JSONObject): JSONObject = request("/v1/chat/draft", input)

    private fun request(path: String, body: JSONObject? = null, key: String? = null): JSONObject {
        val network = URI(credentials.origin + path).toURL().openConnection() as HttpURLConnection
        try {
            network.instanceFollowRedirects = false
            network.connectTimeout = 12000
            network.readTimeout = 100000
            network.setRequestProperty("Authorization", "Bearer " + credentials.token)
            network.setRequestProperty("Accept", "application/json")
            if (key != null) network.setRequestProperty("Idempotency-Key", key)
            if (body != null) {
                network.requestMethod = "POST"
                network.doOutput = true
                network.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                network.setFixedLengthStreamingMode(bytes.size)
                network.outputStream.use { it.write(bytes) }
            }
            val status = network.responseCode
            if (status !in 200..299) {
                val detail = runCatching {
                    JSONObject(network.errorStream?.bufferedReader()?.use { it.readText() } ?: "{}").optString("error")
                }.getOrDefault("")
                throw ApiFailure(status, detail)
            }
            return network.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally {
            network.disconnect()
        }
    }
}
