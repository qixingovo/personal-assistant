package ai.pa.android.local

import android.content.Context
import android.content.pm.ApplicationInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Runtime-only decrypted backup credentials. Never log, serialize, or expose to UI state. */
internal data class CloudBackupConfig(
    val endpoint: String = DEFAULT_ENDPOINT,
    val username: String = "",
    val token: String = "",
    val passphrase: String = "",
    val autoWifiEnabled: Boolean = false,
) {
    val hasToken: Boolean get() = token.isNotBlank()
    val hasPassphrase: Boolean get() = passphrase.isNotBlank()
    val readyForUpload: Boolean get() = hasToken && hasPassphrase
    override fun toString(): String =
        "CloudBackupConfig(endpoint=$endpoint, username=$username, token=[redacted], passphrase=[redacted], autoWifiEnabled=$autoWifiEnabled)"

    companion object {
        const val DEFAULT_ENDPOINT = "https://photo.qixingovo.cn/pa-backup/v1"
    }
}

/** UI-safe snapshot of cloud backup configuration and last outcome; contains zero secrets. */
internal data class CloudBackupSettingsView(
    val endpoint: String = CloudBackupConfig.DEFAULT_ENDPOINT,
    val username: String = "",
    val hasToken: Boolean = false,
    val hasPassphrase: Boolean = false,
    val autoWifiEnabled: Boolean = false,
    val lastBackupAt: String = "",
    val lastBackupAtMillis: Long = 0L,
    val lastBackupId: String = "",
    val lastBackupStatus: String = "",
    val lastBackupTrigger: String = "",
) {
    val configured: Boolean get() = hasToken && hasPassphrase
    val loggedIn: Boolean get() = username.isNotBlank() && hasToken
}

/**
 * Stores R2 cloud backup endpoint, Android KeyStore-encrypted Bearer token,
 * optional KeyStore-encrypted passphrase (for Wi-Fi auto-backup / one-tap backup),
 * and honest last-run status. Excluded from exported backup ZIPs.
 */
internal class CloudBackupSettings(context: Context) {
    private val app = context.applicationContext ?: context
    private val prefs = app.getSharedPreferences("cloud_backup_v1", Context.MODE_PRIVATE)
    private val lock = Any()
    private val debug = (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    fun view(): CloudBackupSettingsView = synchronized(lock) {
        val endpoint = runCatching { normalize(prefs.getString("endpoint", null) ?: CloudBackupConfig.DEFAULT_ENDPOINT) }
            .getOrDefault(CloudBackupConfig.DEFAULT_ENDPOINT)
        val origin = runCatching { origin(endpoint) }.getOrDefault("")
        val hasTok = prefs.contains("token_cipher") && prefs.contains("token_iv") && prefs.getString("token_origin", null) == origin
        val hasPass = prefs.contains("pass_cipher") && prefs.contains("pass_iv") && prefs.getString("pass_origin", null) == origin
        CloudBackupSettingsView(
            endpoint = endpoint,
            username = prefs.getString("username", "").orEmpty(),
            hasToken = hasTok,
            hasPassphrase = hasPass,
            autoWifiEnabled = prefs.getBoolean("auto_wifi_enabled", false),
            lastBackupAt = prefs.getString("last_backup_at", "").orEmpty(),
            lastBackupAtMillis = prefs.getLong("last_backup_at_ms", 0L),
            lastBackupId = prefs.getString("last_backup_id", "").orEmpty(),
            lastBackupStatus = prefs.getString("last_backup_status", "").orEmpty(),
            lastBackupTrigger = prefs.getString("last_backup_trigger", "").orEmpty(),
        )
    }

    fun load(): CloudBackupConfig = synchronized(lock) {
        val endpoint = normalize(prefs.getString("endpoint", null) ?: CloudBackupConfig.DEFAULT_ENDPOINT)
        val origin = origin(endpoint)
        val token = decryptField("token_cipher", "token_iv", "token_origin", origin, "token|$origin", "备份 Token 解密失败，请重新登录账号")
        val pass = decryptField("pass_cipher", "pass_iv", "pass_origin", origin, "pass|$origin", "加密密钥解密失败，请重新登录账号")
        CloudBackupConfig(
            endpoint = endpoint,
            username = prefs.getString("username", "").orEmpty(),
            token = token,
            passphrase = pass,
            autoWifiEnabled = prefs.getBoolean("auto_wifi_enabled", false),
        )
    }

    /** Saves an account session returned by register/login with auto-issued token and locally derived vault key. */
    fun saveAccountSession(
        rawEndpoint: String,
        username: String,
        token: String,
        derivedPassphrase: String,
    ) = synchronized(lock) {
        val endpoint = normalize(rawEndpoint)
        val origin = origin(endpoint)
        val cleanUser = CloudBackupCrypto.normalizeUsername(username)
        val cleanToken = token.trim()
        require(cleanToken.length in 16..512 && cleanToken.none { it.isISOControl() || it.isWhitespace() }) {
            "服务器签发的访问 Token 格式无效"
        }
        CloudBackupCrypto.validatePassphrase(derivedPassphrase)
        val editor = prefs.edit()
            .putString("endpoint", endpoint)
            .putString("username", cleanUser)
        encryptField(editor, "token_cipher", "token_iv", "token_origin", origin, "token|$origin", cleanToken)
        encryptField(editor, "pass_cipher", "pass_iv", "pass_origin", origin, "pass|$origin", derivedPassphrase)
        check(editor.commit()) { "保存账号备份会话失败" }
    }

    /** Clears current account credentials and disables auto-backup; never touches local personal data. */
    fun clearAccountSession() = synchronized(lock) {
        val editor = prefs.edit()
            .remove("username")
            .remove("token_cipher").remove("token_iv").remove("token_origin")
            .remove("pass_cipher").remove("pass_iv").remove("pass_origin")
            .putBoolean("auto_wifi_enabled", false)
        check(editor.commit()) { "退出账号清理失败" }
    }

    fun save(
        rawEndpoint: String,
        newToken: String,
        clearToken: Boolean,
        newPassphrase: String,
        clearPassphrase: Boolean,
        autoWifiEnabled: Boolean? = null,
    ) = synchronized(lock) {
        val endpoint = normalize(rawEndpoint)
        val origin = origin(endpoint)
        val cleanToken = newToken.trim()
        val cleanPass = newPassphrase.trim()
        if (cleanToken.isNotEmpty()) {
            require(cleanToken.length in 16..512 && cleanToken.none { it.isISOControl() || it.isWhitespace() }) {
                "访问 Token 格式无效（应为无空格的 16～512 位字符）"
            }
        }
        if (cleanPass.isNotEmpty()) {
            CloudBackupCrypto.validatePassphrase(cleanPass)
        }
        val oldOrigin = prefs.getString("token_origin", null)
        val hasOldToken = prefs.contains("token_cipher")
        require(clearToken || cleanToken.isNotEmpty() || !hasOldToken || oldOrigin == origin) {
            "更换云备份服务器地址时请重新填写访问 Token，或选择清除 Token"
        }

        val editor = prefs.edit().putString("endpoint", endpoint)
        when {
            clearToken -> editor.remove("token_cipher").remove("token_iv").remove("token_origin")
            cleanToken.isNotEmpty() -> encryptField(editor, "token_cipher", "token_iv", "token_origin", origin, "token|$origin", cleanToken)
        }
        when {
            clearPassphrase -> editor.remove("pass_cipher").remove("pass_iv").remove("pass_origin")
            cleanPass.isNotEmpty() -> encryptField(editor, "pass_cipher", "pass_iv", "pass_origin", origin, "pass|$origin", cleanPass)
        }
        if (autoWifiEnabled != null) {
            editor.putBoolean("auto_wifi_enabled", autoWifiEnabled)
        }
        check(editor.commit()) { "云备份配置保存失败" }
    }

    fun setAutoWifiEnabled(enabled: Boolean) = synchronized(lock) {
        check(prefs.edit().putBoolean("auto_wifi_enabled", enabled).commit()) { "保存自动备份开关失败" }
    }

    fun recordBackupResult(
        success: Boolean,
        status: String,
        backupId: String = "",
        trigger: String = "manual",
        atIso: String = "",
        atMillis: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        val editor = prefs.edit()
            .putString("last_backup_status", status.take(240))
            .putString("last_backup_trigger", trigger)
        if (success) {
            editor.putString("last_backup_at", atIso)
                .putLong("last_backup_at_ms", atMillis)
                .putString("last_backup_id", backupId)
        }
        editor.commit()
    }

    internal fun normalize(raw: String): String {
        val text = raw.trim().trimEnd('/')
        require(text.length in 10..2048 && text.none { it.isISOControl() } && !text.contains('\\') &&
            Regex("https?://.*", RegexOption.IGNORE_CASE).matches(text)) { "云备份地址格式错误" }
        val url = text.toHttpUrlOrNull() ?: throw IllegalArgumentException("请填写完整的云备份服务地址")
        require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
            "云备份地址不能包含用户名、密码或查询参数"
        }
        require(url.isHttps || (debug && url.scheme == "http" && isLocalTestHost(url.host))) {
            "云备份地址必须使用 HTTPS"
        }
        val cleanPath = url.encodedPath.trimEnd('/')
        require(cleanPath.matches(Regex("^/[a-zA-Z0-9/_-]+$"))) {
            "云备份基础路径格式错误（例如 /pa-backup/v1）"
        }
        return url.newBuilder().encodedPath(cleanPath).build().toString().trimEnd('/')
    }

    private fun origin(endpoint: String): String {
        val url = endpoint.toHttpUrlOrNull() ?: throw IllegalArgumentException("云备份地址格式错误")
        return "${url.scheme}://${url.host}:${url.port}"
    }

    private fun isLocalTestHost(host: String): Boolean {
        if (host == "localhost" || host == "::1") return true
        val parts = host.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 127 || parts[0] == 10 ||
            (parts[0] == 172 && parts[1] in 16..31) || (parts[0] == 192 && parts[1] == 168)
    }

    private fun encryptField(
        editor: android.content.SharedPreferences.Editor,
        cipherKey: String,
        ivKey: String,
        originKey: String,
        origin: String,
        aad: String,
        plaintext: String,
    ) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        editor.putString(cipherKey, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .putString(ivKey, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(originKey, origin)
    }

    private fun decryptField(
        cipherKey: String,
        ivKey: String,
        originKey: String,
        origin: String,
        aad: String,
        errorMessage: String,
    ): String {
        val ct = prefs.getString(cipherKey, null) ?: return ""
        val iv = prefs.getString(ivKey, null) ?: return ""
        if (prefs.getString(originKey, null) != origin) return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            throw CloudBackupException(errorMessage, e)
        }
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val KEY_ALIAS = "pa_cloud_backup_key_v1"
    }
}
