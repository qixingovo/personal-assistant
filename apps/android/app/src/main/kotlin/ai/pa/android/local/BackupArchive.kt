package ai.pa.android.local

import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal enum class BackupDifference(val label: String) { NEW("备份独有"), SAME("内容相同"), CONFLICT("同名不同"), LOCAL_ONLY("仅手机现有") }
internal data class BackupComparison(val path: String, val difference: BackupDifference)
internal data class BackupPreview(val createdAt: String, val appVersion: String, val documents: Int,
    val diaryDocuments: Int, val bytes: Long, val events: Int, val tasks: Int, val proposals: Int,
    val todos: Int = 0, val comparisons: List<BackupComparison>? = null, val warnings: List<String> = emptyList(),
    val planInspection: BackupPlanInspection? = null,
    val blankRestore: BlankRestorePreflight? = null)

/** Integrity preview only. No extraction, state import, preference access or task execution. */
internal object BackupArchive {
    const val MANIFEST = "backup-manifest.json"
    const val STATE = "assistant-state/state.json"
    const val MAX_COMPRESSED = 8 * 1024 * 1024
    const val MAX_TOTAL = 6 * 1024 * 1024
    const val MAX_ENTRIES = 2048
    private const val MAX_MANIFEST = 1024 * 1024
    private val domains = setOf("life", "learning", "projects", "todo", "journal", "inbox", "awards")
    private val excluded = listOf("credentials", "preferences", "archives", "computer_files")

    class Invalid(val reason: String) : Exception(reason)
    private fun check(value: Boolean, reason: String = "invalid") { if(!value) throw Invalid(reason) }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun text(bytes: ByteArray): String = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    private fun allowed(path: String): Boolean {
        if(path == STATE) return true
        if(!path.startsWith("personal/") || !path.endsWith(".md") || path.length > 1033) return false
        val relative = path.removePrefix("personal/")
        val parts = relative.split('/')
        return (relative == "profile.md" || (parts.size >= 2 && parts.first() in domains)) &&
            parts.all { it.isNotBlank() && it == it.trim() && !it.startsWith('.') && !it.endsWith('.') &&
                it.lowercase().removeSuffix(".md") !in setOf("assistant-state", "assistant-archive", "credentials", "credential", "secrets", "secret", "tokens", "token", "tasks", "state.json", "con", "prn", "aux", "nul") &&
                it.none { c -> c == '\\' || c == ':' || c == '%' || c.isISOControl() } }
    }
    private fun maxSize(path: String) = when(path) { MANIFEST -> MAX_MANIFEST; STATE -> 32 * 1024 * 1024; else -> 256 * 1024 }

    fun write(output: OutputStream, files: List<Pair<String, ByteArray>>, appVersion: String) {
        check(files.size + 1 <= MAX_ENTRIES, "limit")
        check(files.map { it.first }.toSet().size == files.size)
        check(files.any { it.first == STATE })
        check(files.sumOf { it.second.size.toLong() } <= MAX_TOTAL - MAX_MANIFEST, "limit")
        files.forEach { (name, bytes) -> check(allowed(name)); check(bytes.size <= maxSize(name), "limit") }
        val manifest = buildJsonObject {
            put("format", "personal-assistant-backup"); put("version", 1); put("createdAt", Instant.now().toString())
            put("appVersion", appVersion); put("scope", "active-markdown-and-assistant-state")
            put("excluded", JsonArray(excluded.map(::JsonPrimitive)))
            put("files", JsonArray(files.map { (name, bytes) -> buildJsonObject {
                put("path", name); put("bytes", bytes.size); put("sha256", hash(bytes))
            } }))
        }.toString().toByteArray(Charsets.UTF_8)
        check(manifest.size <= MAX_MANIFEST, "limit")
        files.firstOrNull { it.first == STATE }?.let { checkJsonBudget(text(it.second)) }
        val limited = object : java.io.FilterOutputStream(output) {
            var written = 0L
            override fun write(b: Int) { check(++written <= MAX_COMPRESSED, "limit"); out.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { written += len; check(written <= MAX_COMPRESSED, "limit"); out.write(b, off, len) }
        }
        ZipOutputStream(limited).use { zip ->
            (listOf(MANIFEST to manifest) + files).forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
        }
    }

    fun previewForBlankRestore(input: InputStream, target: BackupTargetSnapshot, checkpoint: () -> Unit = {}): BackupPreview =
        inspect(input, target.fingerprints, target, checkpoint).preview

    fun preview(input: InputStream, current: Map<String, String>? = null, checkpoint: () -> Unit = {}): BackupPreview =
        inspect(input, current, null, checkpoint).preview

    // Only checked entries from this exact bounded ZIP read reach the transaction.
    internal class Checked internal constructor(val preview: BackupPreview, val archiveSha256: String, private val entries: Map<String, ByteArray>) {
        fun copyEntries(): Map<String, ByteArray> = entries.mapValues { it.value.copyOf() }
    }

    internal fun checkedForRestore(input: InputStream, checkpoint: () -> Unit = {}): Checked = inspect(input, null, null, checkpoint)

    private fun inspect(input: InputStream, current: Map<String, String>?, target: BackupTargetSnapshot?, checkpoint: () -> Unit): Checked = try {
        val raw = bounded(input, MAX_COMPRESSED, checkpoint)
        // Require a complete ordinary ZIP end record (ZIP64 intentionally unsupported).
        val footer = (raw.size - 22 downTo maxOf(0, raw.size - 65557)).firstOrNull { i ->
            u32(raw, i) == 0x06054b50L && i + 22 + u16(raw, i + 20) == raw.size
        } ?: throw Invalid("zip")
        check(u16(raw, footer + 4) == 0 && u16(raw, footer + 6) == 0, "zip")
        val count = u16(raw, footer + 10)
        check(count == u16(raw, footer + 8) && count in 2..MAX_ENTRIES, "limit")
        val centralSize = u32(raw, footer + 12); val centralOffset = u32(raw, footer + 16)
        check(centralOffset + centralSize == footer.toLong(), "zip")
        val entries = linkedMapOf<String, ByteArray>()
        val zipMetadata = mutableMapOf<String, Pair<Int, Long>>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(raw)).use { zip ->
            while(true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                check(!entry.isDirectory && (name == MANIFEST || allowed(name)), "path")
                check(name !in entries, "duplicate")
                check(entries.size < MAX_ENTRIES, "limit")
                checkpoint()
                val bytes = bounded(zip, minOf(maxSize(name), (MAX_TOTAL - total).toInt()), checkpoint)
                total += bytes.size; entries[name] = bytes; zip.closeEntry()
                zipMetadata[name] = entry.method to entry.compressedSize
            }
        }
        check(entries.size == count, "zip")
        var cursor = centralOffset.toInt()
        val centralNames = mutableSetOf<String>()
        repeat(count) {
            check(cursor >= 0 && cursor + 46 <= footer && u32(raw, cursor) == 0x02014b50L, "zip")
            val nameLength = u16(raw, cursor + 28); val extra = u16(raw, cursor + 30); val comment = u16(raw, cursor + 32)
            val end = cursor + 46 + nameLength + extra + comment
            check(end <= footer, "zip")
            val name = text(raw.copyOfRange(cursor + 46, cursor + 46 + nameLength))
            check(centralNames.add(name) && name in entries, "zip")
            checkpoint()
            check(u16(raw, cursor + 10) == zipMetadata.getValue(name).first && u32(raw, cursor + 20) == zipMetadata.getValue(name).second, "zip")
            check(u16(raw, cursor + 8) and 1 == 0, "zip") // no encrypted entries
            check(u16(raw, cursor + 34) == 0, "zip")
            val unixType = (u32(raw, cursor + 38) ushr 16).toInt() and 0xF000
            check(unixType == 0 || unixType == 0x8000, "path") // no links/devices/directories
            val bytes = entries.getValue(name)
            check(u32(raw, cursor + 24) == bytes.size.toLong(), "zip")
            check(u32(raw, cursor + 16) == java.util.zip.CRC32().apply { update(bytes) }.value, "zip")
            val local = u32(raw, cursor + 42)
            check(local + 30 <= centralOffset && u32(raw, local.toInt()) == 0x04034b50L, "zip")
            check(u16(raw, local.toInt() + 8) == u16(raw, cursor + 10) && u16(raw, local.toInt() + 6) == u16(raw, cursor + 8), "zip")
            val localNameLength = u16(raw, local.toInt() + 26)
            check(local + 30 + localNameLength <= centralOffset, "zip")
            check(text(raw.copyOfRange(local.toInt() + 30, local.toInt() + 30 + localNameLength)) == name, "zip")
            cursor = end
        }
        check(cursor == footer && centralNames == entries.keys, "zip")
        val manifestBytes = entries.remove(MANIFEST) ?: throw Invalid("legacy")
        checkpoint()
        val manifestText = text(manifestBytes); checkJsonBudget(manifestText)
        val manifest = Json.parseToJsonElement(manifestText).jsonObject
        check(manifest["format"] == JsonPrimitive("personal-assistant-backup"))
        check(manifest["version"] == JsonPrimitive(1), "version")
        check(manifest["scope"] == JsonPrimitive("active-markdown-and-assistant-state"))
        check(manifest["excluded"] == JsonArray(excluded.map(::JsonPrimitive)))
        val rows = manifest["files"]!!.jsonArray
        check(rows.size == entries.size)
        val names = mutableSetOf<String>()
        rows.forEach { value ->
            val row = value.jsonObject; val name = row["path"]!!.jsonPrimitive.content
            check(names.add(name), "duplicate")
            val bytes = entries[name] ?: throw Invalid("integrity")
            check(row["bytes"]!!.jsonPrimitive.long == bytes.size.toLong() && row["sha256"] == JsonPrimitive(hash(bytes)), "integrity")
        }
        checkpoint()
        val stateText = text(entries[STATE] ?: throw Invalid("state")); checkJsonBudget(stateText)
        val state = Json.parseToJsonElement(stateText).jsonObject
        check(state["fileTransaction"] == null, "state")
        val normalized = if(state["chatPlans"] == null) JsonObject(state + ("chatPlans" to JsonArray(emptyList()))) else state
        val warnings = mutableListOf<String>()
        val documents = entries.filterKeys { it.startsWith("personal/") }.map { (path, bytes) -> path.removePrefix("personal/") to text(bytes) }
        val todos = try {
            StateValidator.validate(normalized, { path ->
                require(allowed("personal/$path") && (path == "profile.md" || path.substringBefore('/') in setOf("life", "learning", "projects")))
            }, { content ->
                val bytes = content.toByteArray(Charsets.UTF_8)
                require(bytes.size <= 256 * 1024 && text(bytes) == content)
            })
            TodoDocumentParser.parse(documents).size
        } catch(e: Exception) { throw Invalid("state") }
        fun size(key: String) = normalized[key]!!.jsonArray.size
        val events = size("events"); val tasks = size("tasks"); val proposals = size("proposals")
        val missing = normalized["proposals"]!!.jsonArray.count { it.jsonObject["path"]!!.jsonPrimitive.content.let { path -> "personal/$path" !in entries } }
        if(missing > 0) warnings += "${missing} 条记忆记录的历史目标当前不在备份中；可能已删除或撤销，不据此判坏包，恢复时需核对。"
        val activeTasks = normalized["tasks"]!!.jsonArray.count { it.jsonObject["status"]!!.jsonPrimitive.content in setOf("queued", "running", "waiting_computer") }
        if(activeTasks > 0 || normalized["chatStatus"] == JsonPrimitive("running") || normalized["chatStatus"] == JsonPrimitive("queued")) warnings += "存在进行中状态；此预览不恢复执行，后续恢复应转为中断并由用户显式重试。"
        if(normalized["chatPlans"]!!.jsonArray.any { it.jsonObject["status"] == JsonPrimitive("pending") }) warnings += "存在待处理聊天计划，预览不会重放调用。"
        val planInspection = BackupPlanInspector.inspect(normalized, checkpoint)
        val fingerprints = entries.mapValues { (path, bytes) -> if(path == STATE) hash(normalized.toString().toByteArray(Charsets.UTF_8)) else hash(bytes) }
        val comparisons = current?.let { local -> (fingerprints.keys + local.keys).sorted().map { path ->
            BackupComparison(path, when { path !in fingerprints -> BackupDifference.LOCAL_ONLY; path !in local -> BackupDifference.NEW
                fingerprints[path] == local[path] -> BackupDifference.SAME; else -> BackupDifference.CONFLICT })
        } }
        val created = manifest["createdAt"]!!.jsonPrimitive.content
        Instant.parse(created)
        val digest = hash(raw)
        val blankRestore = target?.let {
            if(it.blank) BlankRestorePreflight.Bound(digest, it) else BlankRestorePreflight.ExistingData
        }
        Checked(BackupPreview(created, manifest["appVersion"]!!.jsonPrimitive.content.take(80), entries.size - 1,
            entries.keys.count { it.startsWith("personal/life/diary/") }, total, events, tasks, proposals, todos, comparisons, warnings, planInspection, blankRestore), digest, entries)
    } catch(e: java.util.concurrent.CancellationException) { throw e }
    catch(e: Invalid) { throw e } catch(e: Exception) { throw Invalid("invalid") }

    // Bound parser nesting and object/token allocation before materializing a JSON tree.
    internal fun checkJsonBudget(value: String) {
        var depth = 0; var tokens = 0; var quoted = false; var escaped = false
        value.forEach { c ->
            if(quoted) {
                if(escaped) escaped = false else if(c == '\\') escaped = true else if(c == '"') quoted = false
            } else when(c) {
                '"' -> { quoted = true; tokens++ }
                '{', '[' -> { depth++; tokens++; check(depth <= 64, "limit") }
                '}', ']' -> { depth--; check(depth >= 0) }
                ',', ':' -> tokens++
            }
            check(tokens <= 100_000, "limit")
        }
        check(depth == 0 && !quoted)
    }
    private fun bounded(input: InputStream, max: Int, checkpoint: () -> Unit = {}): ByteArray {
        check(max >= 0, "limit")
        val out = ByteArrayOutputStream(); val buffer = ByteArray(8192)
        while(true) {
            checkpoint()
            val n = input.read(buffer); if(n < 0) break
            check(out.size().toLong() + n <= max, "limit"); out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 255) or ((b[i+1].toInt() and 255) shl 8)
    private fun u32(b: ByteArray, i: Int) = (0..3).fold(0L) { n, j -> n or ((b[i+j].toLong() and 255) shl (j*8)) }
}
