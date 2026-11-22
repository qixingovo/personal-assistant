package ai.pa.android.local

import kotlinx.serialization.json.*

/** Pure parser shared by local reads and backup preview. */
internal object TodoDocumentParser {
    fun parse(documents: List<Pair<String, String>>): List<JsonObject> {
        val ids = mutableSetOf<String>()
        return documents.filter { it.first.startsWith("todo/active/") }.mapNotNull { (path, original) ->
            val content = original.replace("\r\n", "\n")
            val lines = content.split('\n')
            if (lines.firstOrNull() != "---") return@mapNotNull null
            val end = lines.drop(1).indexOf("---") + 1
            if (end == 0) throw LocalStore.StoreException("TODO_INVALID", "Unclosed todo front matter: $path")
            val fields = mutableMapOf<String, String>()
            for (line in lines.subList(1, end)) {
                if (!line.contains(':')) continue
                val key = line.substringBefore(':').trim()
                if (key !in setOf("id", "title", "status", "due", "due_at", "source", "operation_id", "reminder_status", "reminder_text",
                        "input_title", "input_due", "input_reminder_status", "input_reminder_text", "created_at", "completed_at")) continue
                if (fields.containsKey(key)) throw LocalStore.StoreException("TODO_INVALID", "Duplicate todo field: $path")
                val raw = line.substringAfter(':').trim()
                fields[key] = when {
                    raw.startsWith('"') -> try {
                        val value = Json.parseToJsonElement(raw)
                        require(value is JsonPrimitive && value.isString)
                        value.content
                    } catch (e: Exception) { throw LocalStore.StoreException("TODO_INVALID", "Invalid quoted todo field: $path", e) }
                    raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2 -> raw.substring(1, raw.length - 1).replace("''", "'")
                    else -> raw
                }
            }
            val id = fields["id"] ?: return@mapNotNull null
            if (id.isBlank() || fields["title"].isNullOrBlank() || fields["status"] !in setOf("pending", "done") || !ids.add(id)) {
                throw LocalStore.StoreException("TODO_INVALID", "Invalid or duplicate todo: $path")
            }
            buildJsonObject {
                put("id", id); put("title", fields.getValue("title")); put("status", fields.getValue("status"))
                put("due", fields["due"].orEmpty()); put("due_at", fields["due_at"].orEmpty()); put("path", path)
                put("source", fields["source"] ?: "user"); put("operation_id", fields["operation_id"].orEmpty())
                put("reminder_status", fields["reminder_status"].orEmpty()); put("reminder_text", fields["reminder_text"].orEmpty())
                for (key in listOf("input_title", "input_due", "input_reminder_status", "input_reminder_text", "created_at", "completed_at")) {
                    fields[key]?.let { put(key, it) }
                }
            }
        }
    }

}
