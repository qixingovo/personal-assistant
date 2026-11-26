package ai.pa.android.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.nio.charset.Charset
import java.security.KeyStore
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

@Serializable
internal data class MailSummaryItem(
    val uid: Long,
    val from: String,
    val subject: String,
    val date: String,
    val unseen: Boolean = false,
)

internal data class NeteaseMailSnapshot(
    val enabled: Boolean = false,
    val configured: Boolean = false,
    val email: String = "",
    val host: String = "",
    val totalInboxCount: Int = 0,
    val unreadCount: Int = 0,
    val recentMails: List<MailSummaryItem> = emptyList(),
    val lastSyncAt: String = "",
    val error: String = "",
)

/**
 * Hardware-backed Android Keystore AES-256-GCM storage for NetEase IMAP authorization code.
 * Never logs or exposes decrypted credentials to UI state or cloud backups.
 */
internal class NeteaseMailSecretStore(context: Context) {
    private val app = context.applicationContext ?: context
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    fun saveAuthCode(email: String, authCode: String) = synchronized(lock) {
        val cleanEmail = email.trim().lowercase()
        val cleanCode = authCode.trim()
        require(cleanEmail.isNotBlank() && cleanCode.isNotBlank()) { "邮箱与授权码不能为空" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        cipher.updateAAD(cleanEmail.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(cleanCode.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(KEY_EMAIL, cleanEmail)
            .putString(KEY_CIPHER, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .apply()
    }

    fun loadAuthCode(email: String): String? = synchronized(lock) {
        val cleanEmail = email.trim().lowercase()
        val savedEmail = prefs.getString(KEY_EMAIL, null) ?: return null
        if (savedEmail != cleanEmail) return null
        val cipherText = prefs.getString(KEY_CIPHER, null) ?: return null
        val iv = prefs.getString(KEY_IV, null) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            cipher.updateAAD(cleanEmail.toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(Base64.decode(cipherText, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrNull()
    }

    fun hasAuthCode(email: String): Boolean = synchronized(lock) {
        val cleanEmail = email.trim().lowercase()
        cleanEmail.isNotBlank() &&
            prefs.getString(KEY_EMAIL, null) == cleanEmail &&
            prefs.contains(KEY_CIPHER) &&
            prefs.contains(KEY_IV)
    }

    fun clear() = synchronized(lock) {
        prefs.edit().clear().apply()
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "pa_netease_mail_secret_v1"
        private const val KEY_EMAIL = "email"
        private const val KEY_CIPHER = "code_cipher"
        private const val KEY_IV = "code_iv"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "pa_netease_mail_key_v1"
    }
}

/**
 * Pure-Kotlin TLS IMAP4rev1 read-only connector for NetEase Mail (163.com / 126.com / yeah.net).
 *
 * Key guarantees:
 * - Sends mandatory RFC 2971 IMAP ID right after LOGIN (required by NetEase Mail to avoid "Unsafe Login").
 * - Uses EXAMINE INBOX and BODY.PEEK[...] exclusively: strictly read-only, never marks unread emails as read.
 * - Decodes RFC 2047 MIME headers (UTF-8 / GBK / GB18030 / GB2312, Base64 & Quoted-Printable).
 */
internal object NeteaseMailConnector {
    data class SyncResult(
        val totalInboxCount: Int,
        val recentMails: List<MailSummaryItem>,
        val syncedAt: String,
    )

    private val EMAIL_RE = Regex("^[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{2,120}$")

    fun resolveImapHost(email: String): String {
        val clean = email.trim().lowercase()
        require(EMAIL_RE.matches(clean)) { "请输入正确的网易邮箱地址（例如 name@163.com）" }
        val domain = clean.substringAfter('@')
        return when (domain) {
            "163.com" -> "imap.163.com"
            "126.com" -> "imap.126.com"
            "yeah.net" -> "imap.yeah.net"
            "vip.163.com" -> "imap.vip.163.com"
            "vip.126.com" -> "imap.vip.126.com"
            "188.com" -> "imap.188.com"
            else -> throw IllegalArgumentException("当前仅支持网易邮箱域名（@163.com / @126.com / @yeah.net / @188.com）")
        }
    }

    fun readSnapshot(context: Context, settings: ConnectorSettings, enabled: Boolean): NeteaseMailSnapshot {
        val email = settings.loadNeteaseMailEmail()
        val hasSecret = email.isNotBlank() && NeteaseMailSecretStore(context).hasAuthCode(email)
        val host = runCatching { if (email.isNotBlank()) resolveImapHost(email) else "" }.getOrDefault("")
        if (!enabled) {
            return NeteaseMailSnapshot(enabled = false, configured = false)
        }
        val cached = settings.loadNeteaseMailCache()
        return NeteaseMailSnapshot(
            enabled = true,
            configured = hasSecret,
            email = email,
            host = host,
            totalInboxCount = settings.loadNeteaseMailTotal(),
            unreadCount = cached.count { it.unseen },
            recentMails = cached,
            lastSyncAt = settings.loadNeteaseMailLastSync(),
        )
    }

    fun syncInbox(email: String, authCode: String, limit: Int = 20): SyncResult {
        val cleanEmail = email.trim().lowercase()
        val cleanCode = authCode.trim()
        require(cleanCode.isNotBlank() && cleanCode.none { it.isISOControl() }) { "请填写有效的网易邮箱 IMAP 授权码" }
        val host = resolveImapHost(cleanEmail)
        val socket = openImapSocket(host, 993)
        socket.use { sock ->
            val reader = ImapStreamReader(BufferedInputStream(sock.getInputStream()))
            val writer = OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8)
            val greeting = reader.readLine().orEmpty()
            if (!greeting.startsWith("* OK", ignoreCase = true)) {
                throw IllegalStateException("网易邮箱 IMAP 服务未就绪：$greeting")
            }
            val loginResp = sendCommand(writer, reader, "A001", "LOGIN ${imapQuote(cleanEmail)} ${imapQuote(cleanCode)}")
            if (!loginResp.ok) {
                throw IllegalStateException("网易邮箱登录失败，请核对邮箱地址及 IMAP 授权码（非网页登录密码）：${loginResp.statusLine}")
            }
            // Mandatory RFC 2971 ID command for NetEase 163/126/yeah.net (prevents "NO Unsafe Login")
            sendCommand(
                writer,
                reader,
                "A002",
                """ID ("name" "PersonalAssistant" "version" "1.0" "vendor" "PersonalAssistant" "support-email" "pa@local")""",
            )
            val examResp = sendCommand(writer, reader, "A003", "EXAMINE INBOX")
            if (!examResp.ok) {
                throw IllegalStateException("打开收件箱失败（请在网易邮箱设置中开启 IMAP 服务）：${examResp.statusLine}")
            }
            val exists = Regex("\\*\\s+(\\d+)\\s+EXISTS", RegexOption.IGNORE_CASE)
                .find(examResp.rawText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val mails = if (exists > 0) {
                val startSeq = (exists - limit + 1).coerceAtLeast(1)
                val fetchResp = sendCommand(
                    writer,
                    reader,
                    "A004",
                    "FETCH $startSeq:$exists (UID FLAGS INTERNALDATE BODY.PEEK[HEADER.FIELDS (FROM SUBJECT DATE)])",
                )
                if (!fetchResp.ok) {
                    throw IllegalStateException("读取收件箱列表失败：${fetchResp.statusLine}")
                }
                parseFetchHeaders(fetchResp.rawText).sortedByDescending { it.uid }
            } else emptyList()
            runCatching { sendCommand(writer, reader, "A005", "LOGOUT") }
            val syncedAt = LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            return SyncResult(totalInboxCount = exists, recentMails = mails, syncedAt = syncedAt)
        }
    }

    fun fetchBodySnippet(email: String, authCode: String, uid: Long): String {
        if (uid <= 0L) return ""
        val cleanEmail = email.trim().lowercase()
        val host = resolveImapHost(cleanEmail)
        val socket = openImapSocket(host, 993)
        socket.use { sock ->
            val reader = ImapStreamReader(BufferedInputStream(sock.getInputStream()))
            val writer = OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8)
            reader.readLine()
            val loginResp = sendCommand(writer, reader, "B001", "LOGIN ${imapQuote(cleanEmail)} ${imapQuote(authCode.trim())}")
            if (!loginResp.ok) return ""
            sendCommand(writer, reader, "B002", """ID ("name" "PersonalAssistant" "version" "1.0" "vendor" "PersonalAssistant")""")
            val examResp = sendCommand(writer, reader, "B003", "EXAMINE INBOX")
            if (!examResp.ok) return ""
            val fetchResp = sendCommand(writer, reader, "B004", "UID FETCH $uid (BODY.PEEK[TEXT]<0.6144>)")
            runCatching { sendCommand(writer, reader, "B005", "LOGOUT") }
            if (!fetchResp.ok) return ""
            return extractCleanBodySnippet(fetchResp.rawText)
        }
    }

    private fun openImapSocket(host: String, port: Int): SSLSocket {
        val rawFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val sock = rawFactory.createSocket() as SSLSocket
        sock.connect(InetSocketAddress(host, port), 10_000)
        sock.soTimeout = 12_000
        sock.startHandshake()
        return sock
    }

    private data class ImapResponse(val ok: Boolean, val statusLine: String, val rawText: String)

    private fun sendCommand(
        writer: OutputStreamWriter,
        reader: ImapStreamReader,
        tag: String,
        command: String,
    ): ImapResponse {
        writer.write("$tag $command\r\n")
        writer.flush()
        val sb = StringBuilder()
        var statusLine = ""
        while (true) {
            val line = reader.readLine() ?: break
            if (line.startsWith("$tag ", ignoreCase = true)) {
                statusLine = line.removePrefix("$tag ").trim()
                break
            }
            sb.append(line).append('\n')
            // Handle IMAP literal `{N}` cleanly so embedded CRLFs never confuse tag detection.
            val literalLen = Regex("\\{(\\d+)\\}$").find(line)?.groupValues?.get(1)?.toIntOrNull()
            if (literalLen != null && literalLen in 1..256_000) {
                val litBytes = reader.readExact(literalLen)
                sb.append(String(litBytes, Charsets.ISO_8859_1)).append('\n')
            }
        }
        val ok = statusLine.startsWith("OK", ignoreCase = true)
        return ImapResponse(ok = ok, statusLine = statusLine, rawText = sb.toString())
    }

    private fun imapQuote(value: String): String {
        val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }

    private class ImapStreamReader(private val input: BufferedInputStream) {
        fun readLine(): String? {
            val out = ByteArrayOutputStream()
            var prev = -1
            while (true) {
                val b = input.read()
                if (b == -1) return if (out.size() == 0) null else out.toString("ISO-8859-1")
                if (b == '\n'.code) {
                    val bytes = out.toByteArray()
                    val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, end, Charsets.ISO_8859_1)
                }
                out.write(b)
                prev = b
            }
        }

        fun readExact(count: Int): ByteArray {
            val buf = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(buf, offset, count - offset)
                if (read <= 0) break
                offset += read
            }
            return if (offset == count) buf else buf.copyOf(offset)
        }
    }

    /** Pure, testable parser for IMAP FETCH responses containing UID, FLAGS, INTERNALDATE & HEADER.FIELDS. */
    internal fun parseFetchHeaders(raw: String): List<MailSummaryItem> {
        val blocks = raw.split(Regex("(?=\\*\\s+\\d+\\s+FETCH\\b)", RegexOption.IGNORE_CASE))
            .map { it.trim() }
            .filter { it.startsWith("*") && it.contains("FETCH", ignoreCase = true) }
        val out = mutableListOf<MailSummaryItem>()
        for (block in blocks) {
            val uid = Regex("\\bUID\\s+(\\d+)", RegexOption.IGNORE_CASE).find(block)?.groupValues?.get(1)?.toLongOrNull() ?: continue
            val flagsRaw = Regex("\\bFLAGS\\s*\\(([^)]*)\\)", RegexOption.IGNORE_CASE).find(block)?.groupValues?.get(1).orEmpty()
            val unseen = !flagsRaw.contains("\\Seen", ignoreCase = true)
            val internalDate = Regex("\\bINTERNALDATE\\s+\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(block)?.groupValues?.get(1).orEmpty()

            // Unfold RFC 5322 folded headers (CRLF + whitespace)
            val headerPart = block.substringAfter('\n', "")
                .replace(Regex("\\r?\\n[ \\t]+"), " ")
            var rawFrom = ""
            var rawSubject = ""
            var rawDate = ""
            for (line in headerPart.lines()) {
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("From:", ignoreCase = true) -> rawFrom = trimmed.substringAfter(':').trim()
                    trimmed.startsWith("Subject:", ignoreCase = true) -> rawSubject = trimmed.substringAfter(':').trim()
                    trimmed.startsWith("Date:", ignoreCase = true) -> rawDate = trimmed.substringAfter(':').trim()
                }
            }
            val from = decodeMimeHeader(rawFrom).ifBlank { "未知发件人" }.take(80)
            val subject = decodeMimeHeader(rawSubject).ifBlank { "（无主题）" }.take(120)
            val date = formatShortMailDate(internalDate.ifBlank { rawDate })
            out += MailSummaryItem(uid = uid, from = from, subject = subject, date = date, unseen = unseen)
        }
        return out
    }

    /** Pure, testable RFC 2047 MIME encoded-word decoder supporting UTF-8, GBK, GB18030, GB2312 (B & Q). */
    internal fun decodeMimeHeader(raw: String): String {
        if (raw.isBlank()) return ""
        // Remove whitespace between adjacent RFC 2047 encoded-words per spec.
        val collapsed = raw.replace(Regex("(\\?=)\\s+(=\\?)"), "$1$2")
        val regex = Regex("=\\?([^?]+)\\?([BbQq])\\?([^?]*)\\?=")
        val decoded = regex.replace(collapsed) { m ->
            val charsetName = normalizeCharsetName(m.groupValues[1])
            val encoding = m.groupValues[2].uppercase()
            val payload = m.groupValues[3]
            val cs = runCatching { Charset.forName(charsetName) }.getOrDefault(Charsets.UTF_8)
            val bytes = if (encoding == "B") {
                runCatching { Base64.decode(payload, Base64.DEFAULT) }.getOrNull()
            } else {
                decodeQuotedPrintableBytes(payload.replace('_', ' '))
            }
            if (bytes != null) String(bytes, cs) else m.value
        }
        // If unencoded UTF-8 bytes arrived via ISO-8859-1 transport, repair cleanly.
        return repairIso8859Utf8(decoded).replace(Regex("\\s+"), " ").trim()
    }

    private fun normalizeCharsetName(raw: String): String = when (raw.trim().uppercase()) {
        "GB2312", "GBK", "X-GBK" -> "GB18030"
        "UTF8" -> "UTF-8"
        else -> raw.trim()
    }

    private fun decodeQuotedPrintableBytes(input: String): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '=' && i + 2 < input.length) {
                val hex = input.substring(i + 1, i + 3)
                val v = hex.toIntOrNull(16)
                if (v != null) {
                    out.write(v)
                    i += 3
                    continue
                }
            }
            out.write(ch.code and 0xFF)
            i++
        }
        return out.toByteArray()
    }

    private fun repairIso8859Utf8(text: String): String {
        if (text.all { it.code < 128 } || text.any { it.code > 255 }) return text
        val bytes = text.toByteArray(Charsets.ISO_8859_1)
        val utf8 = String(bytes, Charsets.UTF_8)
        return if (!utf8.contains('\uFFFD')) utf8 else text
    }

    private fun formatShortMailDate(raw: String): String {
        val clean = raw.trim()
        if (clean.isBlank()) return ""
        // Match "26-Nov-2026 17:45:00 +0800" or "Thu, 26 Nov 2026 17:45:00 +0800"
        val m = Regex("(\\d{1,2})[- ]+([A-Za-z]{3})[- ]+(\\d{4})\\s+(\\d{2}:\\d{2})").find(clean)
        if (m != null) {
            val day = m.groupValues[1].padStart(2, '0')
            val mon = when (m.groupValues[2].lowercase()) {
                "jan" -> "01"; "feb" -> "02"; "mar" -> "03"; "apr" -> "04"
                "may" -> "05"; "jun" -> "06"; "jul" -> "07"; "aug" -> "08"
                "sep" -> "09"; "oct" -> "10"; "nov" -> "11"; "dec" -> "12"
                else -> "00"
            }
            val hm = m.groupValues[4]
            return "$mon-$day $hm"
        }
        return clean.take(20)
    }

    internal fun extractCleanBodySnippet(rawFetch: String): String {
        val body = rawFetch.substringAfter('\n', "").substringBeforeLast("\n)").trim()
        if (body.isBlank()) return ""
        // Pick first text/plain or text/html part if multipart
        val chosen = if (body.contains("Content-Type:", ignoreCase = true)) {
            val parts = body.split(Regex("(?m)^--[A-Za-z0-9'()+_,./:=?-]+"))
            parts.firstOrNull { it.contains("text/plain", ignoreCase = true) }
                ?: parts.firstOrNull { it.contains("text/html", ignoreCase = true) }
                ?: body
        } else body

        val headerEnd = chosen.indexOf("\r\n\r\n").takeIf { it >= 0 } ?: chosen.indexOf("\n\n")
        val headers = if (headerEnd >= 0) chosen.substring(0, headerEnd) else ""
        val payload = if (headerEnd >= 0) chosen.substring(headerEnd).trim() else chosen

        val charsetName = Regex("charset\\s*=\\s*\"?([A-Za-z0-9_-]+)\"?", RegexOption.IGNORE_CASE)
            .find(headers)?.groupValues?.get(1)?.let { normalizeCharsetName(it) } ?: "UTF-8"
        val cs = runCatching { Charset.forName(charsetName) }.getOrDefault(Charsets.UTF_8)

        val decoded = when {
            headers.contains("base64", ignoreCase = true) -> {
                val b64 = payload.replace(Regex("\\s+"), "")
                runCatching { String(Base64.decode(b64, Base64.DEFAULT), cs) }.getOrDefault(payload)
            }
            headers.contains("quoted-printable", ignoreCase = true) -> {
                val joined = payload.replace("=\r\n", "").replace("=\n", "")
                String(decodeQuotedPrintableBytes(joined), cs)
            }
            else -> repairIso8859Utf8(payload)
        }
        return decoded
            .replace(Regex("(?is)<style[^>]*>.*?</style>"), " ")
            .replace(Regex("(?is)<script[^>]*>.*?</script>"), " ")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(1200)
    }

    internal fun searchCached(mails: List<MailSummaryItem>, query: String, maxResults: Int = 10): List<MailSummaryItem> {
        if (mails.isEmpty()) return emptyList()
        val tokens = query
            .replace(Regex("帮我|给我|请|查一下|查找|找一下|搜一下|看看|梳理|总结|最近|网易邮箱|163|126|邮箱|邮件|收件箱|有什么|有没有|重要|内容|写了什么|的"), " ")
            .split(Regex("[\\s，,。.？?！!：:、]+"))
            .map { it.trim().lowercase() }
            .filter { it.length >= 2 }
        if (tokens.isEmpty()) return mails.take(maxResults)
        val matched = mails.filter { m ->
            val hay = "${m.subject} ${m.from}".lowercase()
            tokens.any { it in hay }
        }
        return if (matched.isNotEmpty()) matched.take(maxResults) else mails.take(maxResults)
    }
}
