package ai.pa.android.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.abs

internal data class ApiUsageRecord(
    val timestampMs: Long,
    val dateKey: String,
    val scene: String,
    val model: String,
    val promptTokens: Long,
    val completionTokens: Long,
    val totalTokens: Long,
    val cacheHitTokens: Long,
    val cacheMissTokens: Long,
    val elapsedMs: Long,
    val success: Boolean,
    val httpStatus: Int,
)

internal data class ApiDailyAggregate(
    val dateKey: String,
    val calls: Int,
    val failedCalls: Int,
    val promptTokens: Long,
    val completionTokens: Long,
    val totalTokens: Long,
    val cacheHitTokens: Long,
    val cacheMissTokens: Long,
    val totalElapsedMs: Long,
)

internal data class ApiGroupAggregate(
    val key: String,
    val label: String,
    val calls: Int,
    val failedCalls: Int,
    val promptTokens: Long,
    val completionTokens: Long,
    val totalTokens: Long,
    val cacheHitTokens: Long,
    val cacheMissTokens: Long,
)

internal data class DeepSeekBalanceInfo(
    val currency: String,
    val totalBalance: String,
    val grantedBalance: String,
    val toppedUpBalance: String,
    val previousTotalBalance: String? = null,
)

internal data class DeepSeekBalanceSnapshot(
    val supported: Boolean,
    val isAvailable: Boolean,
    val balances: List<DeepSeekBalanceInfo>,
    val fetchedAtMs: Long,
    val endpointHost: String,
    val errorMessage: String = "",
)

internal data class ApiUsageWindowSummary(
    val calls: Int,
    val failedCalls: Int,
    val promptTokens: Long,
    val completionTokens: Long,
    val totalTokens: Long,
    val cacheHitTokens: Long,
    val cacheMissTokens: Long,
    val avgElapsedMs: Long,
    val cacheHitRatePercent: Int?,
    val byScene: List<ApiGroupAggregate>,
    val byModel: List<ApiGroupAggregate>,
)

internal data class ApiUsageOverview(
    val today: ApiUsageWindowSummary,
    val last7Days: ApiUsageWindowSummary,
    val allTime: ApiUsageWindowSummary,
    val dailyTrend7d: List<ApiDailyAggregate>,
    val recentRecords: List<ApiUsageRecord>,
    val cachedBalance: DeepSeekBalanceSnapshot?,
)

internal object ApiUsageBus {
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun notifyChanged() {
        _version.value = _version.value + 1L
    }
}

internal fun apiSceneLabel(scene: String): String = when (scene.trim().lowercase()) {
    "chat" -> "主对话"
    "task" -> "后台任务"
    "phone_agent" -> "手机操控"
    "briefing" -> "早晚报与定时"
    "web" -> "联网搜索"
    else -> "其他"
}

internal fun formatTokensCompact(tokens: Long): String {
    val v = tokens.coerceAtLeast(0L)
    return when {
        v < 1_000L -> v.toString()
        v < 1_000_000L -> String.format(Locale.US, "%.1fK", v / 1000.0)
        else -> String.format(Locale.US, "%.2fM", v / 1_000_000.0)
    }
}

internal fun formatCurrencySymbol(currency: String): String = when (currency.trim().uppercase(Locale.US)) {
    "CNY" -> "¥"
    "USD" -> "$"
    else -> "${currency.trim().uppercase(Locale.US)} "
}

internal fun isLowBalance(snapshot: DeepSeekBalanceSnapshot?): Boolean {
    if (snapshot == null || !snapshot.supported || snapshot.errorMessage.isNotBlank()) return false
    if (!snapshot.isAvailable) return true
    return snapshot.balances.any { info ->
        val total = info.totalBalance.toDoubleOrNull() ?: return@any false
        when (info.currency.trim().uppercase(Locale.US)) {
            "CNY" -> total < 5.0
            "USD" -> total < 1.0
            else -> false
        }
    }
}

internal fun formatBalanceDelta(current: String, previous: String?): String? {
    val cur = current.toDoubleOrNull() ?: return null
    val prev = previous?.toDoubleOrNull() ?: return null
    val diff = cur - prev
    if (abs(diff) < 0.005) return null
    return String.format(Locale.US, "%+.2f", diff)
}

internal class ApiUsageStore(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val compactJson = Json { ignoreUnknownKeys = true }

    private data class MutableCounters(
        var calls: Int = 0,
        var failedCalls: Int = 0,
        var promptTokens: Long = 0L,
        var completionTokens: Long = 0L,
        var totalTokens: Long = 0L,
        var cacheHitTokens: Long = 0L,
        var cacheMissTokens: Long = 0L,
        var totalElapsedMs: Long = 0L,
    ) {
        fun add(
            success: Boolean,
            prompt: Long,
            completion: Long,
            total: Long,
            hit: Long,
            miss: Long,
            elapsedMs: Long,
        ) {
            calls++
            if (!success) failedCalls++
            promptTokens += prompt.coerceAtLeast(0L)
            completionTokens += completion.coerceAtLeast(0L)
            totalTokens += total.coerceAtLeast(0L)
            cacheHitTokens += hit.coerceAtLeast(0L)
            cacheMissTokens += miss.coerceAtLeast(0L)
            totalElapsedMs += elapsedMs.coerceAtLeast(0L)
        }

        fun mergeFrom(other: MutableCounters) {
            calls += other.calls
            failedCalls += other.failedCalls
            promptTokens += other.promptTokens
            completionTokens += other.completionTokens
            totalTokens += other.totalTokens
            cacheHitTokens += other.cacheHitTokens
            cacheMissTokens += other.cacheMissTokens
            totalElapsedMs += other.totalElapsedMs
        }

        fun toJson(): JsonObject = buildJsonObject {
            put("calls", calls)
            put("failedCalls", failedCalls)
            put("promptTokens", promptTokens)
            put("completionTokens", completionTokens)
            put("totalTokens", totalTokens)
            put("cacheHitTokens", cacheHitTokens)
            put("cacheMissTokens", cacheMissTokens)
            put("totalElapsedMs", totalElapsedMs)
        }
    }

    private data class BucketState(
        val totals: MutableCounters = MutableCounters(),
        val byScene: MutableMap<String, MutableCounters> = linkedMapOf(),
        val byModel: MutableMap<String, MutableCounters> = linkedMapOf(),
    ) {
        fun record(
            scene: String,
            model: String,
            success: Boolean,
            prompt: Long,
            completion: Long,
            total: Long,
            hit: Long,
            miss: Long,
            elapsedMs: Long,
        ) {
            totals.add(success, prompt, completion, total, hit, miss, elapsedMs)
            byScene.getOrPut(scene) { MutableCounters() }
                .add(success, prompt, completion, total, hit, miss, elapsedMs)
            byModel.getOrPut(model) { MutableCounters() }
                .add(success, prompt, completion, total, hit, miss, elapsedMs)
        }

        fun mergeFrom(other: BucketState) {
            totals.mergeFrom(other.totals)
            other.byScene.forEach { (k, v) ->
                byScene.getOrPut(k) { MutableCounters() }.mergeFrom(v)
            }
            other.byModel.forEach { (k, v) ->
                byModel.getOrPut(k) { MutableCounters() }.mergeFrom(v)
            }
        }

        fun toJson(): JsonObject = buildJsonObject {
            put("totals", totals.toJson())
            put("byScene", buildJsonObject { byScene.forEach { (k, v) -> put(k, v.toJson()) } })
            put("byModel", buildJsonObject { byModel.forEach { (k, v) -> put(k, v.toJson()) } })
        }
    }

    private data class LedgerState(
        val allTime: BucketState = BucketState(),
        val daily: MutableMap<String, BucketState> = linkedMapOf(),
        val recent: MutableList<ApiUsageRecord> = mutableListOf(),
        var balance: DeepSeekBalanceSnapshot? = null,
    )

    fun recordUsage(
        scene: String,
        model: String,
        root: JsonObject?,
        elapsedMs: Long,
        success: Boolean,
        httpStatus: Int,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        runCatching {
            val cleanScene = scene.trim().lowercase(Locale.US).ifBlank { "other" }.take(24)
            val cleanModel = model.trim().ifBlank { "unknown" }.take(80)
            val usage = root?.get("usage") as? JsonObject
            val promptTokens = usage.safeLong("prompt_tokens")
            val completionTokens = usage.safeLong("completion_tokens")
            val totalRaw = usage.safeLong("total_tokens")
            val totalTokens = if (totalRaw > 0L) totalRaw else (promptTokens + completionTokens)
            val details = usage?.get("prompt_tokens_details") as? JsonObject
            val rawHit = usage.nullableSafeLong("prompt_cache_hit_tokens")
                ?: details.nullableSafeLong("cached_tokens")
            val rawMiss = usage.nullableSafeLong("prompt_cache_miss_tokens")
            val cacheHitTokens = rawHit ?: 0L
            val cacheMissTokens = rawMiss ?: if (rawHit != null && promptTokens >= rawHit) {
                promptTokens - rawHit
            } else {
                0L
            }
            val safeElapsed = elapsedMs.coerceIn(0L, 600_000L)
            val dateKey = formatDateKey(nowMs)
            val rec = ApiUsageRecord(
                timestampMs = nowMs,
                dateKey = dateKey,
                scene = cleanScene,
                model = cleanModel,
                promptTokens = promptTokens,
                completionTokens = completionTokens,
                totalTokens = totalTokens,
                cacheHitTokens = cacheHitTokens,
                cacheMissTokens = cacheMissTokens,
                elapsedMs = safeElapsed,
                success = success,
                httpStatus = httpStatus,
            )

            synchronized(LOCK) {
                val state = loadLedgerLocked()
                state.allTime.record(
                    scene = cleanScene,
                    model = cleanModel,
                    success = success,
                    prompt = promptTokens,
                    completion = completionTokens,
                    total = totalTokens,
                    hit = cacheHitTokens,
                    miss = cacheMissTokens,
                    elapsedMs = safeElapsed,
                )
                state.daily.getOrPut(dateKey) { BucketState() }.record(
                    scene = cleanScene,
                    model = cleanModel,
                    success = success,
                    prompt = promptTokens,
                    completion = completionTokens,
                    total = totalTokens,
                    hit = cacheHitTokens,
                    miss = cacheMissTokens,
                    elapsedMs = safeElapsed,
                )
                if (state.daily.size > MAX_DAILY_BUCKETS) {
                    val keepKeys = state.daily.keys.sortedDescending().take(MAX_DAILY_BUCKETS).toSet()
                    state.daily.keys.retainAll(keepKeys)
                }
                state.recent.add(0, rec)
                while (state.recent.size > MAX_RECENT_RECORDS) {
                    state.recent.removeAt(state.recent.lastIndex)
                }
                persistLedgerLocked(state)
            }
            ApiUsageBus.notifyChanged()
        }
    }

    fun saveBalanceSnapshot(snapshot: DeepSeekBalanceSnapshot): DeepSeekBalanceSnapshot {
        val enriched = synchronized(LOCK) {
            val state = loadLedgerLocked()
            val prevSuccess = state.balance?.takeIf { it.supported && it.errorMessage.isBlank() }
            val finalSnapshot = if (snapshot.supported && snapshot.errorMessage.isBlank()) {
                val nextBalances = snapshot.balances.map { cur ->
                    val prevInfo = prevSuccess?.balances?.firstOrNull {
                        it.currency.equals(cur.currency, ignoreCase = true)
                    }
                    val prevTotal = when {
                        prevInfo == null -> cur.previousTotalBalance
                        prevInfo.totalBalance != cur.totalBalance -> prevInfo.totalBalance
                        else -> prevInfo.previousTotalBalance
                    }
                    cur.copy(previousTotalBalance = prevTotal)
                }
                snapshot.copy(balances = nextBalances)
            } else {
                snapshot
            }
            state.balance = finalSnapshot
            persistLedgerLocked(state)
            finalSnapshot
        }
        ApiUsageBus.notifyChanged()
        return enriched
    }

    fun loadCachedBalance(): DeepSeekBalanceSnapshot? = synchronized(LOCK) {
        loadLedgerLocked().balance
    }

    fun loadOverview(nowMs: Long = System.currentTimeMillis()): ApiUsageOverview {
        val todayKey = formatDateKey(nowMs)
        val sevenDayKeys = (6 downTo 0).map { offset ->
            formatDateKey(nowMs - offset * DAY_MS)
        }
        val state = synchronized(LOCK) { loadLedgerLocked() }
        val todayBucket = state.daily[todayKey] ?: BucketState()
        val weekBucket = BucketState()
        val trend = sevenDayKeys.map { day ->
            val b = state.daily[day]
            if (b != null) weekBucket.mergeFrom(b)
            val t = b?.totals ?: MutableCounters()
            ApiDailyAggregate(
                dateKey = day,
                calls = t.calls,
                failedCalls = t.failedCalls,
                promptTokens = t.promptTokens,
                completionTokens = t.completionTokens,
                totalTokens = t.totalTokens,
                cacheHitTokens = t.cacheHitTokens,
                cacheMissTokens = t.cacheMissTokens,
                totalElapsedMs = t.totalElapsedMs,
            )
        }
        return ApiUsageOverview(
            today = toWindowSummary(todayBucket),
            last7Days = toWindowSummary(weekBucket),
            allTime = toWindowSummary(state.allTime),
            dailyTrend7d = trend,
            recentRecords = state.recent.toList(),
            cachedBalance = state.balance,
        )
    }

    fun clearLocalUsage() {
        synchronized(LOCK) {
            val state = loadLedgerLocked()
            val cleared = LedgerState(
                allTime = BucketState(),
                daily = linkedMapOf(),
                recent = mutableListOf(),
                balance = state.balance,
            )
            persistLedgerLocked(cleared)
        }
        ApiUsageBus.notifyChanged()
    }

    fun compactSettingsSubtitle(nowMs: Long = System.currentTimeMillis()): String {
        val ov = loadOverview(nowMs)
        val bal = ov.cachedBalance
        val balancePart = when {
            bal == null -> "未查询余额"
            !bal.supported -> "非 DeepSeek 官方余额"
            bal.errorMessage.isNotBlank() -> "余额待刷新"
            bal.balances.isEmpty() -> "余额已查询"
            else -> {
                val primary = bal.balances.firstOrNull { it.currency.equals("CNY", true) } ?: bal.balances.first()
                "余额 ${formatCurrencySymbol(primary.currency)}${primary.totalBalance}" +
                    if (isLowBalance(bal)) "（偏低）" else ""
            }
        }
        return "$balancePart · 今日 ${ov.today.calls} 次 / ${formatTokensCompact(ov.today.totalTokens)} tokens"
    }

    private fun toWindowSummary(bucket: BucketState): ApiUsageWindowSummary {
        val t = bucket.totals
        val avgElapsed = if (t.calls > 0) t.totalElapsedMs / t.calls else 0L
        val cacheDenom = t.cacheHitTokens + t.cacheMissTokens
        val hitPct = when {
            cacheDenom > 0L -> ((t.cacheHitTokens * 100.0) / cacheDenom).toInt().coerceIn(0, 100)
            t.promptTokens > 0L && t.cacheHitTokens > 0L -> ((t.cacheHitTokens * 100.0) / t.promptTokens).toInt().coerceIn(0, 100)
            else -> null
        }
        val scenes = bucket.byScene.entries
            .map { (k, c) ->
                ApiGroupAggregate(
                    key = k,
                    label = apiSceneLabel(k),
                    calls = c.calls,
                    failedCalls = c.failedCalls,
                    promptTokens = c.promptTokens,
                    completionTokens = c.completionTokens,
                    totalTokens = c.totalTokens,
                    cacheHitTokens = c.cacheHitTokens,
                    cacheMissTokens = c.cacheMissTokens,
                )
            }
            .sortedWith(compareByDescending<ApiGroupAggregate> { it.totalTokens }.thenByDescending { it.calls })
        val models = bucket.byModel.entries
            .map { (k, c) ->
                ApiGroupAggregate(
                    key = k,
                    label = k,
                    calls = c.calls,
                    failedCalls = c.failedCalls,
                    promptTokens = c.promptTokens,
                    completionTokens = c.completionTokens,
                    totalTokens = c.totalTokens,
                    cacheHitTokens = c.cacheHitTokens,
                    cacheMissTokens = c.cacheMissTokens,
                )
            }
            .sortedWith(compareByDescending<ApiGroupAggregate> { it.totalTokens }.thenByDescending { it.calls })
        return ApiUsageWindowSummary(
            calls = t.calls,
            failedCalls = t.failedCalls,
            promptTokens = t.promptTokens,
            completionTokens = t.completionTokens,
            totalTokens = t.totalTokens,
            cacheHitTokens = t.cacheHitTokens,
            cacheMissTokens = t.cacheMissTokens,
            avgElapsedMs = avgElapsed,
            cacheHitRatePercent = hitPct,
            byScene = scenes,
            byModel = models,
        )
    }

    private fun loadLedgerLocked(): LedgerState {
        val raw = prefs.getString(KEY_LEDGER, null).orEmpty()
        if (raw.isBlank()) return LedgerState()
        val root = runCatching { compactJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return LedgerState()
        val allTime = parseBucket(root["allTime"] as? JsonObject)
        val dailyMap = linkedMapOf<String, BucketState>()
        (root["daily"] as? JsonObject)?.forEach { (dateKey, el) ->
            (el as? JsonObject)?.let { obj -> dailyMap[dateKey] = parseBucket(obj) }
        }
        val recent = mutableListOf<ApiUsageRecord>()
        (root["recent"] as? JsonArray)?.forEach { el ->
            (el as? JsonObject)?.let(::parseRecord)?.let(recent::add)
        }
        val balance = (root["balance"] as? JsonObject)?.let(::parseBalanceSnapshotObj)
        return LedgerState(allTime = allTime, daily = dailyMap, recent = recent, balance = balance)
    }

    private fun persistLedgerLocked(state: LedgerState) {
        val json = buildJsonObject {
            put("allTime", state.allTime.toJson())
            put("daily", buildJsonObject {
                state.daily.entries.sortedByDescending { it.key }.take(MAX_DAILY_BUCKETS).forEach { (k, v) ->
                    put(k, v.toJson())
                }
            })
            put("recent", buildJsonArray {
                state.recent.take(MAX_RECENT_RECORDS).forEach { add(recordToJson(it)) }
            })
            state.balance?.let { put("balance", balanceToJson(it)) }
        }.toString()
        prefs.edit().putString(KEY_LEDGER, json).apply()
    }

    private fun parseCounters(obj: JsonObject?): MutableCounters {
        if (obj == null) return MutableCounters()
        return MutableCounters(
            calls = obj.safeInt("calls"),
            failedCalls = obj.safeInt("failedCalls"),
            promptTokens = obj.safeLong("promptTokens"),
            completionTokens = obj.safeLong("completionTokens"),
            totalTokens = obj.safeLong("totalTokens"),
            cacheHitTokens = obj.safeLong("cacheHitTokens"),
            cacheMissTokens = obj.safeLong("cacheMissTokens"),
            totalElapsedMs = obj.safeLong("totalElapsedMs"),
        )
    }

    private fun parseBucket(obj: JsonObject?): BucketState {
        if (obj == null) return BucketState()
        val totals = parseCounters(obj["totals"] as? JsonObject)
        val byScene = linkedMapOf<String, MutableCounters>()
        (obj["byScene"] as? JsonObject)?.forEach { (k, el) ->
            (el as? JsonObject)?.let { byScene[k] = parseCounters(it) }
        }
        val byModel = linkedMapOf<String, MutableCounters>()
        (obj["byModel"] as? JsonObject)?.forEach { (k, el) ->
            (el as? JsonObject)?.let { byModel[k] = parseCounters(it) }
        }
        return BucketState(totals = totals, byScene = byScene, byModel = byModel)
    }

    private fun recordToJson(r: ApiUsageRecord): JsonObject = buildJsonObject {
        put("timestampMs", r.timestampMs)
        put("dateKey", r.dateKey)
        put("scene", r.scene)
        put("model", r.model)
        put("promptTokens", r.promptTokens)
        put("completionTokens", r.completionTokens)
        put("totalTokens", r.totalTokens)
        put("cacheHitTokens", r.cacheHitTokens)
        put("cacheMissTokens", r.cacheMissTokens)
        put("elapsedMs", r.elapsedMs)
        put("success", r.success)
        put("httpStatus", r.httpStatus)
    }

    private fun parseRecord(obj: JsonObject): ApiUsageRecord = ApiUsageRecord(
        timestampMs = obj.safeLong("timestampMs"),
        dateKey = obj.safeString("dateKey"),
        scene = obj.safeString("scene").ifBlank { "other" },
        model = obj.safeString("model").ifBlank { "unknown" },
        promptTokens = obj.safeLong("promptTokens"),
        completionTokens = obj.safeLong("completionTokens"),
        totalTokens = obj.safeLong("totalTokens"),
        cacheHitTokens = obj.safeLong("cacheHitTokens"),
        cacheMissTokens = obj.safeLong("cacheMissTokens"),
        elapsedMs = obj.safeLong("elapsedMs"),
        success = obj.safeBool("success", default = true),
        httpStatus = obj.safeInt("httpStatus"),
    )

    private fun balanceToJson(b: DeepSeekBalanceSnapshot): JsonObject = buildJsonObject {
        put("supported", b.supported)
        put("isAvailable", b.isAvailable)
        put("fetchedAtMs", b.fetchedAtMs)
        put("endpointHost", b.endpointHost)
        put("errorMessage", b.errorMessage)
        put("balances", buildJsonArray {
            b.balances.forEach { info ->
                add(buildJsonObject {
                    put("currency", info.currency)
                    put("totalBalance", info.totalBalance)
                    put("grantedBalance", info.grantedBalance)
                    put("toppedUpBalance", info.toppedUpBalance)
                    info.previousTotalBalance?.let { put("previousTotalBalance", it) }
                })
            }
        })
    }

    private fun parseBalanceSnapshotObj(obj: JsonObject): DeepSeekBalanceSnapshot {
        val list = (obj["balances"] as? JsonArray)?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val currency = o.safeString("currency").ifBlank { return@mapNotNull null }
            DeepSeekBalanceInfo(
                currency = currency,
                totalBalance = o.safeString("totalBalance").ifBlank { "0.00" },
                grantedBalance = o.safeString("grantedBalance").ifBlank { "0.00" },
                toppedUpBalance = o.safeString("toppedUpBalance").ifBlank { "0.00" },
                previousTotalBalance = o.safeString("previousTotalBalance").takeIf { it.isNotBlank() },
            )
        }.orEmpty()
        return DeepSeekBalanceSnapshot(
            supported = obj.safeBool("supported", default = true),
            isAvailable = obj.safeBool("isAvailable", default = false),
            balances = list,
            fetchedAtMs = obj.safeLong("fetchedAtMs"),
            endpointHost = obj.safeString("endpointHost"),
            errorMessage = obj.safeString("errorMessage"),
        )
    }

    private fun JsonObject?.nullableSafeLong(key: String): Long? =
        (this?.get(key) as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it in 0..1_000_000_000L }

    private fun JsonObject?.safeLong(key: String): Long =
        (this?.get(key) as? JsonPrimitive)?.longOrNull?.coerceAtLeast(0L)
            ?: nullableSafeLong(key)
            ?: 0L

    private fun JsonObject?.safeInt(key: String): Int =
        (this?.get(key) as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 0

    private fun JsonObject?.safeString(key: String): String =
        (this?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject?.safeBool(key: String, default: Boolean): Boolean =
        (this?.get(key) as? JsonPrimitive)?.booleanOrNull ?: default

    companion object {
        private const val PREFS_NAME = "api_usage_v1"
        private const val KEY_LEDGER = "ledger_json"
        private const val MAX_DAILY_BUCKETS = 30
        private const val MAX_RECENT_RECORDS = 50
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private val LOCK = Any()

        fun formatDateKey(timestampMs: Long): String =
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timestampMs))

        fun formatTimeShort(timestampMs: Long): String =
            SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(timestampMs))
    }
}

internal class DeepSeekBalanceClient(private val settings: ModelSettings) {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun fetchBalance(allowLoopbackForTest: Boolean = false): DeepSeekBalanceSnapshot {
        val now = System.currentTimeMillis()
        val config = runCatching { settings.load() }.getOrElse { err ->
            return DeepSeekBalanceSnapshot(
                supported = true,
                isAvailable = false,
                balances = emptyList(),
                fetchedAtMs = now,
                endpointHost = "",
                errorMessage = err.message ?: "模型凭据读取失败，请重新保存 API Key。",
            )
        }
        if (!config.hasKey) {
            return DeepSeekBalanceSnapshot(
                supported = true,
                isAvailable = false,
                balances = emptyList(),
                fetchedAtMs = now,
                endpointHost = "",
                errorMessage = "尚未配置 API Key，请先前往「模型与电脑连接」完成配置。",
            )
        }
        val baseUrl = runCatching { settings.validate(config) }.getOrElse { err ->
            return DeepSeekBalanceSnapshot(
                supported = false,
                isAvailable = false,
                balances = emptyList(),
                fetchedAtMs = now,
                endpointHost = "",
                errorMessage = err.message ?: "模型地址校验未通过。",
            )
        }
        if (!isOfficialDeepSeekEndpoint(config.endpoint, allowLoopbackForTest)) {
            return DeepSeekBalanceSnapshot(
                supported = false,
                isAvailable = false,
                balances = emptyList(),
                fetchedAtMs = now,
                endpointHost = baseUrl.host,
                errorMessage = "当前接口（${baseUrl.host}）非 DeepSeek 官方地址，不支持官方余额查询，仅展示本地用量统计。",
            )
        }

        val balanceUrl = resolveBalanceUrl(config.endpoint)
        check(balanceUrl.host == baseUrl.host && balanceUrl.scheme == baseUrl.scheme && balanceUrl.port == baseUrl.port)
        val req = Request.Builder()
            .url(balanceUrl)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Accept", "application/json")
            .get()
            .build()
        val call = client.newCall(req)
        val rawResult = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isActive) return
                    cont.resume(
                        DeepSeekBalanceSnapshot(
                            supported = true,
                            isAvailable = false,
                            balances = emptyList(),
                            fetchedAtMs = System.currentTimeMillis(),
                            endpointHost = balanceUrl.host,
                            errorMessage = "查询余额超时或网络异常，请稍后重试。",
                        )
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!cont.isActive) return
                        try {
                            if (!res.isSuccessful) {
                                val msg = when (res.code) {
                                    in 300..399 -> "余额接口返回重定向，已终止以保护密钥。"
                                    401, 403 -> "DeepSeek 鉴权失败，请检查 API Key。"
                                    404 -> "当前接口不支持 /user/balance 查询。"
                                    429 -> "查询过于频繁，请稍后再试。"
                                    else -> "余额查询失败（HTTP ${res.code}），请稍后重试。"
                                }
                                cont.resume(
                                    DeepSeekBalanceSnapshot(
                                        supported = res.code != 404,
                                        isAvailable = false,
                                        balances = emptyList(),
                                        fetchedAtMs = System.currentTimeMillis(),
                                        endpointHost = balanceUrl.host,
                                        errorMessage = msg,
                                    )
                                )
                                return
                            }
                            val body = res.body ?: throw IOException("empty")
                            val source = body.source()
                            val maxBytes = 256L * 1024L
                            if (source.request(maxBytes + 1) || source.buffer.size > maxBytes) {
                                throw IOException("oversize")
                            }
                            val root = json.parseToJsonElement(source.readUtf8()) as? JsonObject
                                ?: throw IllegalArgumentException("not-object")
                            cont.resume(parseBalancePayload(root, balanceUrl.host, System.currentTimeMillis()))
                        } catch (_: Exception) {
                            if (cont.isActive) {
                                cont.resume(
                                    DeepSeekBalanceSnapshot(
                                        supported = true,
                                        isAvailable = false,
                                        balances = emptyList(),
                                        fetchedAtMs = System.currentTimeMillis(),
                                        endpointHost = balanceUrl.host,
                                        errorMessage = "余额响应解析失败，请稍后重试。",
                                    )
                                )
                            }
                        }
                    }
                }
            })
        }
        return if (rawResult.supported && rawResult.errorMessage.isBlank()) {
            ApiUsageStore(settings.appContext).saveBalanceSnapshot(rawResult)
        } else {
            rawResult
        }
    }

    companion object {
        fun isOfficialDeepSeekEndpoint(endpoint: String, allowLoopbackForTest: Boolean = false): Boolean {
            val url = endpoint.trim().toHttpUrlOrNull() ?: return false
            val host = url.host.lowercase(Locale.US)
            if (url.isHttps && (host == "api.deepseek.com" || host.endsWith(".deepseek.com"))) {
                return true
            }
            if (allowLoopbackForTest && url.scheme == "http" && (host == "127.0.0.1" || host == "localhost")) {
                return true
            }
            return false
        }

        fun resolveBalanceUrl(endpoint: String): HttpUrl {
            val base = endpoint.trim().toHttpUrlOrNull()
                ?: throw IllegalArgumentException("模型地址格式错误")
            return base.newBuilder()
                .encodedPath("/user/balance")
                .query(null)
                .fragment(null)
                .build()
        }

        fun parseBalancePayload(
            root: JsonObject,
            endpointHost: String,
            fetchedAtMs: Long = System.currentTimeMillis(),
        ): DeepSeekBalanceSnapshot {
            val isAvail = (root["is_available"] as? JsonPrimitive)?.booleanOrNull ?: false
            val infos = (root["balance_infos"] as? JsonArray)?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val currency = sanitizeMoneyToken((obj["currency"] as? JsonPrimitive)?.contentOrNull.orEmpty(), 12)
                    .uppercase(Locale.US)
                if (currency.isBlank()) return@mapNotNull null
                DeepSeekBalanceInfo(
                    currency = currency,
                    totalBalance = sanitizeBalanceAmount((obj["total_balance"] as? JsonPrimitive)?.contentOrNull),
                    grantedBalance = sanitizeBalanceAmount((obj["granted_balance"] as? JsonPrimitive)?.contentOrNull),
                    toppedUpBalance = sanitizeBalanceAmount((obj["topped_up_balance"] as? JsonPrimitive)?.contentOrNull),
                )
            }.orEmpty()
            return DeepSeekBalanceSnapshot(
                supported = true,
                isAvailable = isAvail,
                balances = infos,
                fetchedAtMs = fetchedAtMs,
                endpointHost = endpointHost,
                errorMessage = "",
            )
        }

        private fun sanitizeMoneyToken(raw: String, maxLen: Int): String =
            raw.trim().filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(maxLen)

        private fun sanitizeBalanceAmount(raw: String?): String {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return "0.00"
            return if (Regex("^-?\\d+(?:\\.\\d+)?$").matches(clean)) clean.take(24) else "0.00"
        }
    }
}

internal object ApiUsageChatRouter {
    private val EXCLUDE_DESIGN_OR_TODO_RE = Regex("记住|待办|提醒|写个|帮我写|开发|设计|功能|怎么实现|加上|改成|不要|别")
    private val DIRECT_QUERY_RE = Regex(
        "^(?:帮我|请)?(?:查|查一下|看看|查看|查询|统计|显示|汇报)?\\s*(?:一下|下)?\\s*(?:我的)?(?:deepseek|api|模型|接口)?\\s*(?:官方)?(?:账号|账户)?(?:余额|额度|用量|使用情况|调用次数|调用统计|token\\s*(?:统计|用量|消耗)?)[？?。！!]?$",
        RegexOption.IGNORE_CASE,
    )
    private val PHRASE_QUERY_RE = Regex(
        "(?:deepseek|api|模型|接口).{0,8}(?:余额|额度|用了多少|消耗了多少|调用了多少|用量|使用情况|还有多少|剩多少)",
        RegexOption.IGNORE_CASE,
    )
    private val PERIOD_QUERY_RE = Regex(
        "(?:今天|今日|最近|累计|总共).{0,6}(?:api|模型|deepseek|token).{0,6}(?:用了多少|消耗|调用|用量|统计)",
        RegexOption.IGNORE_CASE,
    )

    fun isApiUsageQuery(message: String): Boolean {
        val clean = message.trim()
        if (clean.isEmpty() || clean.length > 48) return false
        if (EXCLUDE_DESIGN_OR_TODO_RE.containsMatchIn(clean)) return false
        return DIRECT_QUERY_RE.matches(clean) ||
            PHRASE_QUERY_RE.containsMatchIn(clean) ||
            PERIOD_QUERY_RE.containsMatchIn(clean)
    }

    fun formatChatSummary(overview: ApiUsageOverview, balance: DeepSeekBalanceSnapshot?): String = buildString {
        append("### DeepSeek API 余额与使用情况\n\n")
        when {
            balance == null -> append("- **官方余额**：暂未查询（请先在「设置 → 模型与电脑连接」确认已填写 API Key）。\n")
            !balance.supported -> append("- **官方余额**：${balance.errorMessage}\n")
            balance.errorMessage.isNotBlank() -> {
                append("- **官方余额查询失败**：${balance.errorMessage}\n")
                overview.cachedBalance?.takeIf { it.supported && it.errorMessage.isBlank() && it.balances.isNotEmpty() }?.let { cached ->
                    append("- **上次缓存余额**（${ApiUsageStore.formatTimeShort(cached.fetchedAtMs)}）：")
                    append(cached.balances.joinToString(" / ") { "${formatCurrencySymbol(it.currency)}${it.totalBalance}" })
                    append('\n')
                }
            }
            balance.balances.isEmpty() -> append("- **官方余额**：账户可用=${if (balance.isAvailable) "是" else "否"}，暂无币种明细。\n")
            else -> {
                val statusTag = if (balance.isAvailable) "可用" else "已不可用"
                append("- **官方账户余额**（$statusTag，${ApiUsageStore.formatTimeShort(balance.fetchedAtMs)}）：")
                append(balance.balances.joinToString(" / ") { info ->
                    val sym = formatCurrencySymbol(info.currency)
                    val delta = formatBalanceDelta(info.totalBalance, info.previousTotalBalance)
                        ?.let { "，较上次 $it" }.orEmpty()
                    "**$sym${info.totalBalance}**（充值 $sym${info.toppedUpBalance} · 赠送 $sym${info.grantedBalance}$delta）"
                })
                append('\n')
                if (isLowBalance(balance)) {
                    append("- **余额预警**：当前可用余额偏低（低于 ¥5 / $1），请及时充值以免请求返回 HTTP 402。\n")
                }
            }
        }

        append('\n')
        fun appendWindowLine(label: String, w: ApiUsageWindowSummary) {
            val hitText = w.cacheHitRatePercent?.let { " · 缓存命中率 $it%" }.orEmpty()
            val failText = if (w.failedCalls > 0) "（失败 ${w.failedCalls} 次）" else ""
            append("- **$label**：${w.calls} 次请求$failText · 总 Token **${formatTokensCompact(w.totalTokens)}**")
            append("（输入 ${formatTokensCompact(w.promptTokens)} / 输出 ${formatTokensCompact(w.completionTokens)}$hitText）\n")
        }
        appendWindowLine("今日用量", overview.today)
        appendWindowLine("近 7 天", overview.last7Days)
        appendWindowLine("本机累计", overview.allTime)

        if (overview.today.byScene.isNotEmpty()) {
            val topScenes = overview.today.byScene.take(4).joinToString("、") {
                "${it.label} ${it.calls}次/${formatTokensCompact(it.totalTokens)}"
            }
            append("- **今日场景分布**：$topScenes\n")
        }
        append("\n> 本回复由本地直接统计并查询官网生成（未消耗对话 Token），详细趋势可前往 **「设置 → API 用量与余额」** 查看。")
    }
}
