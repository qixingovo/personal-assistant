package ai.pa.android.local

import android.test.InstrumentationTestCase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

@Suppress("DEPRECATION")
class DiagnosticSummaryTest : InstrumentationTestCase() {
    fun testUntrustedMetadataCannotLeakThroughSummary() {
        val raw = """{"id":"secret-id","choices":[{"finish_reason":"secret-finish","message":{"content":"secret-answer","reasoning_content":"secret-thought"}}],"usage":{"prompt_tokens":"secret-tokens","completion_tokens":-5,"total_tokens":999999999999}}"""
        val result = cloudDiagnosticSummary(Json.parseToJsonElement(raw).jsonObject, true, -20)
        assertFalse(result, result.contains("secret"))
        assertTrue(result.contains("finish_reason=other"))
        assertTrue(result.contains("plan_shape=invalid"))
        assertTrue(result.contains("prompt_tokens=unknown"))
        assertTrue(result.contains("completion_tokens=unknown"))
        assertTrue(result.contains("total_tokens=unknown"))
        assertTrue(result.contains("耗时=0ms"))
    }
}
