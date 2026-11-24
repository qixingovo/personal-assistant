package ai.pa.android.local

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

internal const val APP_UPDATE_MANIFEST_URL = "https://photo.qixingovo.cn/app-updates/personal-assistant/latest.json"
private const val UPDATE_HOST = "photo.qixingovo.cn"
private const val UPDATE_PATH_PREFIX = "/app-updates/personal-assistant/"
private const val MAX_APK_BYTES = 200L * 1024L * 1024L

internal data class AppRelease(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val size: Long,
    val notes: String,
)

internal class AppUpdateException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal fun isTrustedAppUpdateUrl(raw: String): Boolean = runCatching {
    val uri = URI(raw)
    val normalizedPath = URI(null, null, uri.path, null).normalize().path.orEmpty()
    uri.scheme.equals("https", true) && uri.host.equals(UPDATE_HOST, true) &&
        (uri.port == -1 || uri.port == 443) && uri.userInfo == null &&
        !normalizedPath.contains('\\') && normalizedPath.startsWith(UPDATE_PATH_PREFIX)
}.getOrDefault(false)

internal fun parseAppRelease(raw: String): AppRelease {
    val item = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrElse {
        throw AppUpdateException("更新清单不是有效 JSON")
    }
    fun text(key: String): String = (item[key]?.jsonPrimitive?.contentOrNull).orEmpty().trim()
    val versionCode = item["versionCode"]?.jsonPrimitive?.longOrNull
        ?: throw AppUpdateException("更新清单缺少有效 versionCode")
    val size = item["size"]?.jsonPrimitive?.longOrNull
        ?: throw AppUpdateException("更新清单缺少有效文件大小")
    val release = AppRelease(
        packageName = text("package"),
        versionCode = versionCode,
        versionName = text("versionName"),
        apkUrl = text("apkUrl"),
        sha256 = text("sha256").lowercase(),
        size = size,
        notes = text("notes").take(4_000),
    )
    if(release.packageName.isEmpty() || release.versionName.isEmpty()) throw AppUpdateException("更新清单缺少包名或版本号")
    if(release.versionCode <= 0) throw AppUpdateException("更新版本号无效")
    if(!isTrustedAppUpdateUrl(release.apkUrl)) throw AppUpdateException("APK 地址不在受信任的 HTTPS 更新通道内")
    if(release.size <= 0 || release.size > MAX_APK_BYTES) throw AppUpdateException("APK 大小超出允许范围")
    if(!Regex("[0-9a-f]{64}").matches(release.sha256)) throw AppUpdateException("更新清单缺少有效 SHA-256")
    return release
}

internal fun verifyAppDownload(file: File, release: AppRelease) {
    if(!file.isFile) throw AppUpdateException("更新文件不存在")
    if(file.length() != release.size) throw AppUpdateException("下载大小与更新清单不一致，已停止安装")
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(128 * 1024)
        while(true) {
            val count = input.read(buffer)
            if(count < 0) break
            if(count > 0) digest.update(buffer, 0, count)
        }
    }
    val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    if(!actual.equals(release.sha256, true)) throw AppUpdateException("SHA-256 与更新清单不一致，已停止安装")
}

internal class AppUpdateRepository(private val context: Context) {
    private val appContext = context.applicationContext
    private val updateDir get() = File(appContext.cacheDir, "updates")

    fun fetchLatest(): AppRelease {
        val connection = connect(APP_UPDATE_MANIFEST_URL)
        return try {
            requireSuccess(connection)
            val bytes = connection.inputStream.use { readBounded(it, 128 * 1024) }
            parseAppRelease(String(bytes, Charsets.UTF_8))
        } finally { connection.disconnect() }
    }

    fun download(release: AppRelease, onProgress: (Int) -> Unit = {}): File {
        if(!isTrustedAppUpdateUrl(release.apkUrl)) throw AppUpdateException("APK 地址不受信任")
        updateDir.mkdirs()
        val safeVersion = release.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(updateDir, "personal-assistant-$safeVersion.apk")
        if(target.isFile && runCatching { verifyAppDownload(target, release) }.isSuccess) {
            onProgress(100)
            return target
        }
        if(target.exists() && !target.delete()) throw AppUpdateException("无法清理旧更新文件")
        val partial = File(updateDir, "${target.name}.part")
        if(partial.length() > release.size || (partial.length() == release.size && runCatching { verifyAppDownload(partial, release) }.isFailure)) {
            if(!partial.delete()) throw AppUpdateException("无法清理无效下载缓存")
        }
        if(partial.isFile && partial.length() == release.size) {
            verifyAppDownload(partial, release)
            return publishDownload(partial, target, release, onProgress)
        }

        var lastFailure: Exception? = null
        for(attempt in 0 until 3) {
            var resumed = partial.length() > 0
            val connection = connect(release.apkUrl)
            try {
                val offset = partial.length()
                resumed = offset > 0
                if(offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
                requireSuccess(connection)
                val status = connection.responseCode
                var total = offset
                val append: Boolean
                if(status == HttpURLConnection.HTTP_PARTIAL) {
                    val range = connection.getHeaderField("Content-Range").orEmpty()
                    val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").find(range)
                    if(match == null || match.groupValues[1].toLong() != offset || match.groupValues[3].toLong() != release.size) {
                        partial.delete()
                        throw IOException("服务器断点响应无效，将重新下载")
                    }
                    append = true
                } else {
                    if(offset > 0) { total = 0; partial.delete() }
                    append = false
                }
                var lastProgress = -1
                connection.inputStream.buffered().use { input ->
                    java.io.FileOutputStream(partial, append).buffered().use { output ->
                        val buffer = ByteArray(128 * 1024)
                        while(true) {
                            val count = input.read(buffer)
                            if(count < 0) break
                            total += count
                            if(total > release.size || total > MAX_APK_BYTES) throw AppUpdateException("下载内容超过清单大小，已停止")
                            output.write(buffer, 0, count)
                            val progress = (total * 100 / release.size).toInt().coerceIn(0, 99)
                            if(progress != lastProgress) { onProgress(progress); lastProgress = progress }
                        }
                    }
                }
                if(total != release.size) throw IOException("下载提前结束：$total / ${release.size}")
                verifyAppDownload(partial, release)
                return publishDownload(partial, target, release, onProgress)
            } catch(e: Exception) {
                lastFailure = e
                val integrityFailure = e is AppUpdateException &&
                    (e.message?.contains("SHA-256") == true || e.message?.contains("大小与更新清单") == true)
                if(integrityFailure || partial.length() > release.size) {
                    partial.delete()
                    if(resumed && attempt == 0) continue
                    throw e
                }
                if(attempt == 2) break
                Thread.sleep(500L * (attempt + 1))
            } finally { connection.disconnect() }
        }
        throw AppUpdateException("下载中断，已保留进度；请点击“下载并安装”续传：${lastFailure?.message ?: "网络错误"}", lastFailure)
    }

    private fun publishDownload(partial: File, target: File, release: AppRelease, onProgress: (Int) -> Unit): File {
        verifyAppDownload(partial, release)
        if(!partial.renameTo(target)) {
            partial.copyTo(target, overwrite = true)
            partial.delete()
        }
        verifyAppDownload(target, release)
        onProgress(100)
        return target
    }

    fun installIntent(file: File, release: AppRelease): Intent {
        if(file.canonicalFile.parentFile != updateDir.canonicalFile) throw AppUpdateException("安装文件不在应用更新目录")
        verifyAppDownload(file, release)
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("app-update", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while(true) {
            val count = input.read(buffer)
            if(count < 0) break
            total += count
            if(total > maxBytes) throw AppUpdateException("更新清单过大")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun connect(url: String): HttpURLConnection {
        if(!isTrustedAppUpdateUrl(url)) throw AppUpdateException("更新地址不受信任")
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "PersonalAssistant-Android-Update/1")
            setRequestProperty("Accept-Encoding", "identity")
        }
    }

    private fun requireSuccess(connection: HttpURLConnection) {
        val status = connection.responseCode
        if(status !in 200..299) throw AppUpdateException("更新服务器返回 HTTP $status")
        if(!isTrustedAppUpdateUrl(connection.url.toString())) throw AppUpdateException("更新被重定向到不受信任的地址")
    }
}
