package ai.pa.android.local

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

internal data class CloudBackupSnapshot(
    val id: String,
    val createdAt: String,
    val appVersion: String,
    val deviceLabel: String,
    val trigger: String,
    val cipherBytes: Long,
    val cipherSha256: String,
    val plaintextSha256: String,
    val documents: Int,
    val todos: Int,
    val events: Int,
)

internal data class CloudBackupUploadResult(
    val snapshot: CloudBackupSnapshot,
    val keptCount: Int,
    val retention: Int,
)

internal data class CloudAccountAuthResult(
    val userId: String,
    val username: String,
    val token: String,
    val derivedPassphrase: String,
)

internal object CloudBackupClient {
    private const val MAX_CIPHER_BYTES = 10L * 1024 * 1024
    private val octetStream = "application/octet-stream".toMediaType()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun registerAccount(
        endpoint: String,
        rawUsername: String,
        rawPassword: String,
        deviceLabel: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
    ): CloudAccountAuthResult = authenticateAccount(endpoint, "register", rawUsername, rawPassword, deviceLabel)

    fun loginAccount(
        endpoint: String,
        rawUsername: String,
        rawPassword: String,
        deviceLabel: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
    ): CloudAccountAuthResult = authenticateAccount(endpoint, "login", rawUsername, rawPassword, deviceLabel)

    private fun authenticateAccount(
        endpoint: String,
        action: String,
        rawUsername: String,
        rawPassword: String,
        deviceLabel: String,
    ): CloudAccountAuthResult {
        val username = CloudBackupCrypto.normalizeUsername(rawUsername)
        val (authVerifier, vaultPassphrase) = CloudBackupCrypto.deriveAccountSecrets(username, rawPassword)
        val cleanDevice = deviceLabel.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(60)
        val bodyJson = kotlinx.serialization.json.buildJsonObject {
            put("username", kotlinx.serialization.json.JsonPrimitive(username))
            put("authVerifier", kotlinx.serialization.json.JsonPrimitive(authVerifier))
            put("deviceLabel", kotlinx.serialization.json.JsonPrimitive(cleanDevice))
        }.toString()
        val req = Request.Builder()
            .url("${endpoint.trimEnd('/')}/auth/$action")
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (!resp.isSuccessful) {
                val serverMsg = obj?.str("message").orEmpty()
                val fallback = when (resp.code) {
                    401 -> "用户名或密码错误"
                    409 -> "该用户名已注册，请直接登录"
                    429 -> "尝试次数过多，请稍后再试"
                    else -> "账号${if (action == "register") "注册" else "登录"}失败（HTTP ${resp.code}）"
                }
                throw CloudBackupException(serverMsg.ifBlank { fallback })
            }
            val token = obj?.str("token").orEmpty()
            val userObj = obj?.get("user")?.jsonObject
            val userId = userObj?.str("id").orEmpty()
            val resolvedUsername = userObj?.str("username").orEmpty().ifBlank { username }
            if (token.length < 16) throw CloudBackupException("服务器未返回有效的访问 Token")
            return CloudAccountAuthResult(userId, resolvedUsername, token, vaultPassphrase)
        }
    }

    fun logoutAccount(config: CloudBackupConfig) {
        if (!config.hasToken) return
        val req = Request.Builder()
            .url("${config.endpoint}/auth/logout")
            .header("Authorization", "Bearer ${config.token}")
            .post(ByteArray(0).toRequestBody(jsonMediaType))
            .build()
        runCatching { http.newCall(req).execute().close() }
    }

    fun listSnapshots(config: CloudBackupConfig): Pair<Int, List<CloudBackupSnapshot>> {
        requireAuth(config)
        val req = Request.Builder()
            .url("${config.endpoint}/backups")
            .header("Authorization", "Bearer ${config.token}")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 401) throw CloudBackupException("云备份访问 Token 无效，请检查设置")
            if (!resp.isSuccessful) throw CloudBackupException("获取云端备份列表失败（HTTP ${resp.code}）")
            val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: throw CloudBackupException("云端备份列表响应格式错误")
            val retention = obj["retention"]?.jsonPrimitive?.intOrNull ?: 10
            val rows = obj["backups"]?.jsonArray?.mapNotNull { runCatching { parseSnapshot(it.jsonObject) }.getOrNull() }
                ?: emptyList()
            return retention to rows
        }
    }

    fun uploadBackup(
        store: LocalStore,
        config: CloudBackupConfig,
        appVersion: String,
        trigger: String = "manual",
        passphraseOverride: String = "",
        deviceLabel: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
    ): CloudBackupUploadResult {
        requireAuth(config)
        val passphrase = passphraseOverride.trim().ifBlank { config.passphrase }
        CloudBackupCrypto.validatePassphrase(passphrase)

        val files = store.exportFiles()
        val snapshot = store.snapshot()
        val zipOut = ByteArrayOutputStream()
        BackupArchive.write(zipOut, files, appVersion)
        val plainZip = zipOut.toByteArray()
        val plainSha = CloudBackupCrypto.sha256Hex(plainZip)

        val cipherBytes = CloudBackupCrypto.encrypt(plainZip, passphrase)
        if (cipherBytes.size > MAX_CIPHER_BYTES) {
            throw CloudBackupException("加密备份体积超过云端上限（10 MB）")
        }
        val cipherSha = CloudBackupCrypto.sha256Hex(cipherBytes)

        val docCount = files.count { it.first.startsWith("personal/") }
        val todoCount = snapshot.rows("todos").size
        val eventCount = snapshot.rows("events").size
        val cleanDevice = deviceLabel.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(60)

        val req = Request.Builder()
            .url("${config.endpoint}/backups")
            .header("Authorization", "Bearer ${config.token}")
            .header("X-Backup-Sha256", cipherSha)
            .header("X-Plaintext-Sha256", plainSha)
            .header("X-App-Version", appVersion.take(40))
            .header("X-Device-Label", cleanDevice)
            .header("X-Doc-Count", docCount.toString())
            .header("X-Todo-Count", todoCount.toString())
            .header("X-Event-Count", eventCount.toString())
            .header("X-Backup-Trigger", trigger)
            .post(cipherBytes.toRequestBody(octetStream))
            .build()

        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 401) throw CloudBackupException("云备份访问 Token 无效，上传被拒绝")
            if (resp.code == 413) throw CloudBackupException("备份体积超过服务器上限")
            if (!resp.isSuccessful) throw CloudBackupException("云端备份上传失败（HTTP ${resp.code}）")
            val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: throw CloudBackupException("云端上传响应格式错误")
            val backupObj = obj["backup"]?.jsonObject
                ?: throw CloudBackupException("云端响应缺少快照元数据")
            val created = parseSnapshot(backupObj)
            if (created.cipherSha256 != cipherSha) {
                throw CloudBackupException("服务器返回的密文校验值与本地不一致")
            }
            val keptCount = obj["keptCount"]?.jsonPrimitive?.intOrNull ?: 1
            val retention = obj["retention"]?.jsonPrimitive?.intOrNull ?: 10
            return CloudBackupUploadResult(created, keptCount, retention)
        }
    }

    fun downloadAndDecrypt(
        config: CloudBackupConfig,
        snapshot: CloudBackupSnapshot,
        passphraseOverride: String = "",
    ): ByteArray {
        requireAuth(config)
        val passphrase = passphraseOverride.trim().ifBlank { config.passphrase }
        if (passphrase.isBlank()) {
            throw CloudBackupException("请输入备份加密口令以解密云端快照")
        }
        val req = Request.Builder()
            .url("${config.endpoint}/backups/${snapshot.id}")
            .header("Authorization", "Bearer ${config.token}")
            .get()
            .build()
        val cipherBytes = http.newCall(req).execute().use { resp ->
            if (resp.code == 401) throw CloudBackupException("云备份访问 Token 无效")
            if (resp.code == 404) throw CloudBackupException("云端快照不存在或已被清理")
            if (!resp.isSuccessful) throw CloudBackupException("下载云端快照失败（HTTP ${resp.code}）")
            val bytes = resp.body?.bytes() ?: throw CloudBackupException("云端快照内容为空")
            if (bytes.size > MAX_CIPHER_BYTES) throw CloudBackupException("下载的快照超出大小上限")
            bytes
        }
        val actualSha = CloudBackupCrypto.sha256Hex(cipherBytes)
        if (snapshot.cipherSha256.isNotBlank() && actualSha != snapshot.cipherSha256) {
            throw CloudBackupException("云端密文 SHA-256 校验失败，已中止恢复（本机数据未受影响）")
        }
        return CloudBackupCrypto.decrypt(cipherBytes, passphrase)
    }

    fun deleteSnapshot(config: CloudBackupConfig, id: String) {
        requireAuth(config)
        val req = Request.Builder()
            .url("${config.endpoint}/backups/$id")
            .header("Authorization", "Bearer ${config.token}")
            .delete()
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 401) throw CloudBackupException("云备份访问 Token 无效")
            if (resp.code == 404) return
            if (!resp.isSuccessful) throw CloudBackupException("删除云端快照失败（HTTP ${resp.code}）")
        }
    }

    private fun requireAuth(config: CloudBackupConfig) {
        if (!config.hasToken) {
            throw CloudBackupException("请先在设置中配置云备份访问 Token")
        }
    }

    private fun parseSnapshot(obj: JsonObject): CloudBackupSnapshot = CloudBackupSnapshot(
        id = obj.str("id"),
        createdAt = obj.str("createdAt"),
        appVersion = obj.str("appVersion"),
        deviceLabel = obj.str("deviceLabel"),
        trigger = obj.str("trigger"),
        cipherBytes = obj["cipherBytes"]?.jsonPrimitive?.longOrNull ?: 0L,
        cipherSha256 = obj.str("cipherSha256"),
        plaintextSha256 = obj.str("plaintextSha256"),
        documents = obj["documents"]?.jsonPrimitive?.intOrNull ?: 0,
        todos = obj["todos"]?.jsonPrimitive?.intOrNull ?: 0,
        events = obj["events"]?.jsonPrimitive?.intOrNull ?: 0,
    )
}

/** Schedules or cancels the optional daily Wi-Fi-only encrypted backup via Android JobScheduler (CR-028 1A). */
internal object CloudBackupScheduler {
    private const val JOB_ID = 20261125
    private const val PERIOD_MILLIS = 24L * 60 * 60 * 1000
    internal const val MIN_AUTO_INTERVAL_MILLIS = 20L * 60 * 60 * 1000

    fun syncSchedule(context: Context) {
        val app = context.applicationContext ?: context
        if (LocalReminderScheduler.isIsolatedTestStore(app)) return
        val scheduler = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val view = CloudBackupSettings(app).view()
        if (!view.autoWifiEnabled || !view.configured) {
            runCatching { scheduler.cancel(JOB_ID) }
            return
        }
        val info = JobInfo.Builder(JOB_ID, ComponentName(app, CloudBackupJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setPeriodic(PERIOD_MILLIS)
            .setPersisted(true)
            .build()
        runCatching { scheduler.schedule(info) }
    }
}

/** Background daily Wi-Fi encrypted cloud backup service; never runs unless user enables the toggle. */
class CloudBackupJobService : JobService() {
    private var scope: CoroutineScope? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext
        val settings = CloudBackupSettings(app)
        val view = settings.view()
        if (!view.autoWifiEnabled || !view.configured) {
            CloudBackupScheduler.syncSchedule(app)
            return false
        }
        val elapsed = System.currentTimeMillis() - view.lastBackupAtMillis
        if (view.lastBackupAtMillis > 0L && elapsed in 0 until CloudBackupScheduler.MIN_AUTO_INTERVAL_MILLIS) {
            return false
        }
        val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = jobScope
        jobScope.launch {
            var reschedule = false
            try {
                val config = settings.load()
                if (config.autoWifiEnabled && config.readyForUpload) {
                    val version = runCatching {
                        app.packageManager.getPackageInfo(app.packageName, 0).versionName
                    }.getOrNull().orEmpty()
                    val res = CloudBackupClient.uploadBackup(
                        store = LocalStore(app),
                        config = config,
                        appVersion = version,
                        trigger = "auto_wifi",
                    )
                    settings.recordBackupResult(
                        success = true,
                        status = "Wi-Fi 自动加密备份成功（云端保留 ${res.keptCount}/${res.retention} 份）",
                        backupId = res.snapshot.id,
                        trigger = "auto_wifi",
                        atIso = res.snapshot.createdAt,
                    )
                }
            } catch (e: Exception) {
                reschedule = true
                settings.recordBackupResult(
                    success = false,
                    status = "Wi-Fi 自动备份失败：${e.message ?: "网络或凭据异常"}",
                    trigger = "auto_wifi",
                )
            } finally {
                jobFinished(params, reschedule)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        scope?.cancel()
        scope = null
        return true
    }
}
