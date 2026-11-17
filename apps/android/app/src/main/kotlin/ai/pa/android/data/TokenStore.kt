package ai.pa.android.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 配对 token 的本地保存。
 * 用 SharedPreferences：安卓手机端关掉 App 再打开不用重配。
 */
class TokenStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("pa_auth", Context.MODE_PRIVATE)

    var token: String?
        get() {
            val t = prefs.getString(KEY_TOKEN, null) ?: return null
            val expiresAt = prefs.getLong(KEY_EXPIRES, 0L)
            if (expiresAt > 0L && expiresAt <= System.currentTimeMillis()) {
                clear()
                return null
            }
            return t
        }
        set(value) {
            prefs.edit().putString(KEY_TOKEN, value).apply()
        }

    /** 服务器地址：默认局域网内的电脑，可在配对页改。 */
    var serverBaseUrl: String
        get() = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
        set(value) {
            prefs.edit().putString(KEY_BASE_URL, value.trimEnd('/')).apply()
        }

    fun save(token: String, expiresAt: Long) {
        prefs.edit()
            .putString(KEY_TOKEN, token)
            .putLong(KEY_EXPIRES, expiresAt)
            .apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_TOKEN).remove(KEY_EXPIRES).apply()
    }

    fun hasToken(): Boolean = token != null

    companion object {
        private const val KEY_TOKEN = "token"
        private const val KEY_EXPIRES = "expires_at"
        private const val KEY_BASE_URL = "base_url"

        /** 安卓模拟器访问宿主机用 10.0.2.2；真机填电脑局域网 IP。 */
        const val DEFAULT_BASE_URL = "http://10.0.2.2:8787"
    }
}
