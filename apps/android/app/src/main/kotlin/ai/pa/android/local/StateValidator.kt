package ai.pa.android.local

import kotlinx.serialization.json.*

/** Shared pure state validation; callbacks validate paths/content, never resolve archive files. */
internal object StateValidator {
    fun validate(state: JsonObject, requireProposalPath: (String) -> Unit, requireContentSize: (String) -> Unit) {
        require(state["schemaVersion"] == JsonPrimitive(1)) { "Unsupported state schema" }
        require(state.text("chatStatus") in chatStatuses)
        requireString(state, "error")
        fun events(value: JsonArray) {
            val ids = mutableSetOf<String>()
            val operations = mutableSetOf<String>()
            value.forEach { item ->
                val event = item.jsonObject
                requireString(event, "id"); require(ids.add(event.text("id")))
                require(event.text("type") in eventTypes)
                requireString(event, "content"); requireString(event, "created_at")
                if (event["operation_id"] != null) requireString(event, "operation_id")
                if (event.text("operation_id").isNotEmpty()) require(operations.add(event.text("operation_id"))) { "Duplicate event operation" }
                if(event["attachments"] != null) {
                    require(event["attachments"] is JsonArray && event["attachments"]!!.jsonArray.size <= AttachmentLimits.TOTAL_PER_TURN) { "Invalid attachments" }
                    AttachmentAsset.fromEvent(event)
                }
            }
        }
        events(state.array("events"))
        val planOperations = mutableSetOf<String>()
        state.array("chatPlans").forEach { item ->
            val plan = item.jsonObject
            for (key in listOf("operation_id", "status", "created_at")) requireString(plan, key)
            require(plan.text("operation_id").isNotEmpty() && planOperations.add(plan.text("operation_id"))) { "Duplicate or empty chat plan operation" }
            require(plan["payload"] is JsonObject && plan.text("status") in setOf("pending", "completed"))
        }
        val taskIds = mutableSetOf<String>()
        val taskOperations = mutableSetOf<Pair<String, String>>()
        state.array("tasks").forEach { item ->
            val task = item.jsonObject
            for (key in listOf("id", "title", "prompt", "result", "error", "created_at")) requireString(task, key)
            require(taskIds.add(task.text("id")) && task.text("id").isNotBlank())
            require(task.text("kind") in taskKinds && task.text("domain") in contextDomains && task.text("status") in taskStatuses)
            for (key in listOf("source", "operation_id", "input_title", "input_prompt", "input_kind", "input_domain", "archived_at")) {
                if (task[key] != null) requireString(task, key)
            }
            if (task["archived"] != null) {
                require(task["archived"] is JsonPrimitive && task["archived"]!!.jsonPrimitive.booleanOrNull != null) { "Expected boolean field: archived" }
            }
            if (task["role"] != null) {
                require(task.text("role") in setOf("explore", "plan", "verification", "implement")) { "Invalid task role" }
            }
            if (task["pipeline"] != null) {
                require(task["pipeline"] is JsonPrimitive && task["pipeline"]!!.jsonPrimitive.booleanOrNull != null) { "Expected boolean field: pipeline" }
            }
            if (task["scope_paths"] != null) {
                val arr = task["scope_paths"] as? JsonArray ?: error("Expected array: scope_paths")
                arr.forEach { el -> require(el is JsonPrimitive && el.isString) { "Expected string in scope_paths" } }
            }
            if (task.text("source").isNotEmpty() && task.text("operation_id").isNotEmpty()) {
                require(taskOperations.add(task.text("source") to task.text("operation_id"))) { "Duplicate task operation" }
            }
            events(task.array("events"))
        }
        val proposalIds = mutableSetOf<String>()
        state.array("proposals").forEach { item ->
            val proposal = item.jsonObject
            for (key in listOf("id", "path", "content", "source", "status")) requireString(proposal, key)
            require(proposalIds.add(proposal.text("id")) && proposal.text("id").isNotBlank())
            requireProposalPath(proposal.text("path")); requireContentSize(proposal.text("content"))
            require(proposal["revision"] == JsonNull || (proposal["revision"] is JsonPrimitive && proposal["revision"]!!.jsonPrimitive.isString))
            require(proposal.text("status") in setOf("pending", "applied", "rejected", "undone"))
            for (key in listOf(
                "operation_id", "input_content", "memory_mode", "created_at", "applied_at", "undone_at", "applied_revision",
                "memory_category", "confidence_note", "scope_label", "superseded_count", "superseded_summary",
                "action_kind", "action_summary",
            )) {
                if (proposal[key] != null) requireString(proposal, key)
            }
            if (proposal["memory_category"] != null) {
                require(proposal.text("memory_category") in setOf("fact", "preference", "goal", "temporary"))
            }
            if (proposal["input_revision"] != null) {
                require(proposal["input_revision"] == JsonNull || (proposal["input_revision"] as? JsonPrimitive)?.isString == true)
            }
            if (proposal["memory_mode"] != null) require(proposal.text("memory_mode") in setOf("append", "proposal"))
            if (proposal["before_exists"] != null) {
                val existed = proposal.getValue("before_exists").jsonPrimitive.boolean
                requireString(proposal, "before_content")
                val before = proposal.text("before_content")
                requireContentSize(before)
                require(if (existed) hash(before.toByteArray(Charsets.UTF_8)) == proposal.optionalText("revision") else before.isEmpty() && proposal["revision"] == JsonNull)
            }
            if (proposal.text("status") == "undone") require(proposal["before_exists"] != null)
        }
        val memoryOperations = mutableSetOf<Pair<String, String>>()
        state.array("proposals").forEach { item ->
            val proposal = item.jsonObject
            if (proposal.text("operation_id").isNotEmpty()) {
                require(memoryOperations.add(proposal.text("source") to proposal.text("operation_id"))) { "Duplicate memory operation" }
            }
        }
        state["schedules"]?.let { raw ->
            val scheduleIds = mutableSetOf<String>()
            val scheduleOperations = mutableSetOf<Pair<String, String>>()
            (raw as? JsonArray ?: error("Expected array: schedules")).forEach { item ->
                val schedule = item.jsonObject
                for (key in listOf("id", "title", "schedule", "prompt", "domain", "status", "source", "operation_id", "created_at")) {
                    requireString(schedule, key)
                }
                require(scheduleIds.add(schedule.text("id")) && schedule.text("id").isNotBlank())
                require(schedule.text("title").isNotBlank() && schedule.text("schedule").isNotBlank() && schedule.text("prompt").isNotBlank())
                require(schedule.text("domain") in contextDomains && schedule.text("status") in scheduleStatuses)
                for (key in listOf("input_title", "input_schedule", "input_prompt", "input_domain", "auto_execute", "last_triggered_at", "last_outcome", "last_result_preview")) {
                    if (schedule[key] != null) requireString(schedule, key)
                }
                if (schedule["auto_execute"] != null) {
                    require(schedule.text("auto_execute") in setOf("true", "false"))
                }
                if (schedule.text("source").isNotEmpty() && schedule.text("operation_id").isNotEmpty()) {
                    require(scheduleOperations.add(schedule.text("source") to schedule.text("operation_id"))) { "Duplicate schedule operation" }
                }
            }
        }
        state["fileTransaction"]?.let { value ->
            val intent = value.jsonObject
            requireProposalPath(intent.text("path")); requireContentSize(intent.text("content"))
            val proposal = state.array("proposals").map { it.jsonObject }.single { it.text("id") == intent.text("proposalId") }
            require(proposal["path"] == intent["path"])
            if (intent.text("action") == "undo") {
                require(proposal.text("status") == "applied" && proposal["applied_revision"] == intent["revision"])
                require(proposal["before_content"] == intent["content"] && proposal["before_exists"] == intent["target_exists"])
                if (!intent.getValue("target_exists").jsonPrimitive.boolean) {
                    require(intent.text("archive_path") == undoArchivePath(proposal.text("id"), proposal.text("path")))
                }
            } else {
                require(intent.text("action").isEmpty() || intent.text("action") == "apply")
                require(proposal.text("status") == "pending" && proposal["content"] == intent["content"] && proposal["revision"] == intent["revision"])
            }
        }
    }

    private fun JsonObject.text(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.optionalText(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.array(key: String): JsonArray = get(key) as? JsonArray ?: error("Expected array: $key")
    private fun requireString(value: JsonObject, key: String) { require((value[key] as? JsonPrimitive)?.isString == true) { "Expected string field: $key" } }
    private fun hash(bytes: ByteArray) = "sha256-" + java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun undoArchivePath(id: String, path: String) = "memory-undo-${hash(id.toByteArray(Charsets.UTF_8)).removePrefix("sha256-")}/$path"
    private val taskKinds = setOf("general", "coding", "research")
    private val contextDomains = setOf("learning", "life", "projects")
    private val taskStatuses = setOf("draft", "queued", "running", "completed", "failed", "interrupted", "waiting_computer", "cancelled")
    private val scheduleStatuses = setOf("draft", "active", "paused")
    private val chatStatuses = setOf("idle", "running", "queued", "failed", "interrupted")
    private val eventTypes = setOf("user", "reply", "state", "tool_start", "tool_end", "error")
}
