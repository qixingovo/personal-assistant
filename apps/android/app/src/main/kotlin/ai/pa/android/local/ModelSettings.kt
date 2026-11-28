package ai.pa.android.local

import android.content.Context
import android.content.pm.ApplicationInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A request snapshot. Never put this object's apiKey in UI state or logs. */
data class ModelConfig(
    val endpoint: String = DEFAULT_ENDPOINT,
    val model: String = DEFAULT_MODEL,
    val apiKey: String = "",
    internal val keyOrigin: String = "",
    /** Optional multimodal model on the same endpoint; blank never implies vision support. */
    val visionModel: String = "",
) {
    val configured: Boolean get() = apiKey.isNotBlank() && model.isNotBlank()
    val hasKey: Boolean get() = apiKey.isNotBlank()
    val visionConfigured: Boolean get() = configured && visionModel.isNotBlank()
    override fun toString(): String = "ModelConfig(endpoint=$endpoint, model=$model, apiKey=[redacted], visionModel=$visionModel)"

    companion object {
        const val DEFAULT_ENDPOINT = "https://api.deepseek.com/v1"
        const val DEFAULT_MODEL = "deepseek-chat"
    }
}

/** UI-safe settings; no decrypted secret is present. */
data class ModelSettingsView(
    val endpoint: String,
    val model: String,
    val hasKey: Boolean,
    val advancedTestMode: Boolean,
    val visionModel: String = "",
) {
    val configured: Boolean get() = hasKey && model.isNotBlank()
}

class ModelSettings(context: Context) {
    private val app = context.applicationContext
    internal val appContext: Context get() = app
    private val prefs = app.getSharedPreferences("local_model", Context.MODE_PRIVATE)
    private val lock = Any()
    private val debug = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    val hasKey: Boolean get() = synchronized(lock) {
        prefs.contains("key_cipher") && prefs.contains("key_iv") &&
            runCatching { origin(normalize(prefs.getString("endpoint", null) ?: ModelConfig.DEFAULT_ENDPOINT)) }
                .getOrNull() == prefs.getString("key_origin", null)
    }

    fun view(): ModelSettingsView = synchronized(lock) {
        val endpoint = normalize(prefs.getString("endpoint", null) ?: ModelConfig.DEFAULT_ENDPOINT)
        ModelSettingsView(endpoint, prefs.getString("model", null) ?: ModelConfig.DEFAULT_MODEL,
            hasKey, endpoint.startsWith("http://"), prefs.getString("vision_model", null).orEmpty())
    }

    /** Only the runtime should call this; UI uses view()/hasKey. */
    fun load(): ModelConfig = synchronized(lock) {
        val endpoint = normalize(prefs.getString("endpoint", null) ?: ModelConfig.DEFAULT_ENDPOINT)
        val model = prefs.getString("model", null) ?: ModelConfig.DEFAULT_MODEL
        val cipherText = prefs.getString("key_cipher", null)
        val iv = prefs.getString("key_iv", null)
        val secret = if (cipherText != null && iv != null &&
            prefs.getString("key_origin", null) == origin(endpoint)) {
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
                cipher.updateAAD(origin(endpoint).toByteArray(Charsets.UTF_8))
                String(cipher.doFinal(Base64.decode(cipherText, Base64.NO_WRAP)), Charsets.UTF_8)
            } catch (_: Exception) {
                throw IllegalStateException("模型密钥解密失败，请在设置中重新填写密钥")
            }
        } else ""
        ModelConfig(endpoint, model, secret, if (secret.isEmpty()) "" else origin(endpoint),
            prefs.getString("vision_model", null).orEmpty())
    }

    /** Blank newKey preserves a key only for the same scheme/host/port origin. */
    fun save(baseUrl: String, model: String, newKey: String, clearKey: Boolean, visionModel: String? = null) = synchronized(lock) {
        val endpoint = normalize(baseUrl)
        val cleanModel = model.trim()
        require(cleanModel.isNotEmpty() && cleanModel.length <= 200 && cleanModel.none { it.isISOControl() }) {
            "请填写有效的模型名称"
        }
        val cleanVision = visionModel?.trim()
        require(cleanVision == null || (cleanVision.length <= 200 && cleanVision.none { it.isISOControl() })) {
            "视觉模型名称格式错误"
        }
        val cleanKey = newKey.trim()
        require(cleanKey.length <= 8192 && cleanKey.none { it.isISOControl() }) { "密钥格式错误" }
        val oldOrigin = prefs.getString("key_origin", null)
        val cipherExists = prefs.contains("key_cipher")
        require(clearKey || cleanKey.isNotEmpty() || !cipherExists || oldOrigin == origin(endpoint)) {
            "更换服务来源时请明确填写新密钥，或选择清除密钥"
        }
        val editor = prefs.edit().putString("endpoint", endpoint).putString("model", cleanModel)
        if(cleanVision != null) editor.putString("vision_model", cleanVision)
        when {
            clearKey -> editor.remove("key_cipher").remove("key_iv").remove("key_origin")
            cleanKey.isNotEmpty() -> {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, secretKey())
                cipher.updateAAD(origin(endpoint).toByteArray(Charsets.UTF_8))
                val encrypted = cipher.doFinal(cleanKey.toByteArray(Charsets.UTF_8))
                editor.putString("key_cipher", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                    .putString("key_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                    .putString("key_origin", origin(endpoint))
            }
        }
        check(editor.commit()) { "模型配置保存失败" }
        Unit
    }

    internal fun validate(config: ModelConfig): HttpUrl {
        val endpoint = normalize(config.endpoint)
        require(config.keyOrigin.isNotEmpty() && config.keyOrigin == origin(endpoint)) {
            "密钥与服务来源未绑定，请在设置中保存配置后显式重试"
        }
        return endpoint.toHttpUrlOrNull() ?: throw IllegalArgumentException("模型地址格式错误")
    }

    private fun normalize(raw: String): String {
        val text = raw.trim()
        require(text.length <= 2048 && text.none { it.isISOControl() } && !text.contains('\\') &&
            Regex("https?://.*", RegexOption.IGNORE_CASE).matches(text)) { "模型地址格式错误" }
        val url = text.toHttpUrlOrNull() ?: throw IllegalArgumentException("请填写完整模型服务地址")
        require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
            "模型地址只接受协议、域名、端口与 API 基础路径"
        }
        val authority = text.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
        require(!authority.contains('@')) { "模型地址应使用纯服务域名" }
        require(url.isHttps || (debug && url.scheme == "http" && isFixtureHost(url.host))) {
            "模型地址须使用 HTTPS；调试包的高级测试模式仅支持本机或私有网络 HTTP"
        }
        val path = url.encodedPath.trimEnd('/')
        require(path.matches(Regex("(?:/(?:api|openai|compatible-mode))?(?:/v[0-9]+)?"))) {
            "请填写 API 基础地址（例如 /v1），而非任意资源或 chat/completions 路径"
        }
        return url.newBuilder().encodedPath(if (path.isEmpty()) "/" else path).build().toString().trimEnd('/')
    }

    private fun origin(endpoint: String): String {
        val url = endpoint.toHttpUrlOrNull() ?: throw IllegalArgumentException("模型地址格式错误")
        return "${url.scheme}://${url.host}:${url.port}"
    }

    private fun isFixtureHost(host: String): Boolean {
        if (host == "localhost" || host == "::1") return true
        val parts = host.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 127 || parts[0] == 10 ||
            (parts[0] == 172 && parts[1] in 16..31) || (parts[0] == 192 && parts[1] == 168)
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }

    private companion object { const val KEY_ALIAS = "pa.local_model.api_key.v1" }
}
