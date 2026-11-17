package ai.pa.android.local

import android.test.InstrumentationTestCase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Pure wire-message checks: no storage, settings, network requests, or provider calls. */
@Suppress("DEPRECATION")
class MainChatProtocolTest : InstrumentationTestCase() {
    fun testPlainAssistantReplyBecomesFourFieldJson() {
        val reply = "你好，我是你的个人助理。"
        val messages = mainChatMessages("synthetic system", listOf(CloudModel.Message("assistant", reply)))

        assertEquals("one system and one historical reply", 2, messages.size)
        assertEquals("assistant role preserved", "assistant", messages[1].role)
        assertReplyOnly(messages[1], reply)
    }

    fun testAssistantQuotesAndNewlinesRoundTripWithoutLoss() {
        val reply = "他说：\"你好\"\n第二行\\路径\r\n\t末行"
        val message = mainChatMessages("synthetic system", listOf(CloudModel.Message("assistant", reply)))[1]

        assertReplyOnly(message, reply)
        assertTrue("quotes must be JSON-escaped on the wire", message.content.contains("\\\"你好\\\""))
        assertTrue("newlines must be JSON-escaped on the wire", message.content.contains("\\n"))
        assertFalse("wire JSON contains no raw line breaks", message.content.contains('\n'))
    }

    fun testJsonLookingAssistantContentRemainsLiteralReply() {
        val reply = """{"reply":"old answer","tasks":[{"title":"old task"}],"memory":[{"content":"old memory"}],"todos":[{"title":"old todo"}]}"""
        val message = mainChatMessages("synthetic system", listOf(CloudModel.Message("assistant", reply)))[1]

        assertReplyOnly(message, reply)
        assertFalse("historical JSON is not interpreted as a new answer",
            Json.parseToJsonElement(message.content).jsonObject["reply"]!!.jsonPrimitive.content == "old answer")
    }

    fun testEveryAssistantTurnGetsFreshEmptyActionArrays() {
        val replies = listOf(
            """{"tasks":[{"title":"first task"}],"memory":["first memory"],"todos":["first todo"]}""",
            """{"reply":"second","tasks":["second task"],"memory":["second memory"],"todos":["second todo"]}""",
            "",
        )
        val history = replies.map { CloudModel.Message("assistant", it) }
        val original = history.toList()
        val messages = mainChatMessages("synthetic system", history)

        assertEquals("every historical assistant turn survives", replies.size + 1, messages.size)
        replies.forEachIndexed { index, reply -> assertReplyOnly(messages[index + 1], reply) }
        assertEquals("normalization leaves original history untouched", original, history)
    }

    fun testUserContentAndRoleStayUnchanged() {
        val user = CloudModel.Message("user", "  原样保留\n\"引号\"\\路径\t{\"tasks\":[1]}  ")
        val history = listOf(user)
        val messages = mainChatMessages("synthetic system", history)

        assertEquals("user message is not wrapped, trimmed, or parsed", user, messages[1])
        assertEquals("caller history remains unchanged", listOf(user), history)
    }

    fun testOtherRolesIncludingStateAndTaskAreFiltered() {
        val user = CloudModel.Message("user", "current question")
        val history = listOf(
            CloudModel.Message("state", "state snapshot"),
            CloudModel.Message("task", "task result"),
            CloudModel.Message("system", "historical system"),
            user,
            CloudModel.Message("tool", "tool result"),
            CloudModel.Message("reply", "stored event role"),
            CloudModel.Message("", "empty role"),
        )
        val original = history.toList()
        val messages = mainChatMessages("synthetic system", history)

        assertEquals("only the new system and supported history remain", listOf("system", "user"),
            messages.map { it.role })
        assertEquals("supported user is retained in place", user, messages[1])
        assertEquals("filtering does not delete caller history", original, history)
    }

    fun testSystemKeepsOriginalDataThenAppendsValidJsonExample() {
        val system = "个人资料：喜欢茶。\n领域摘要：{\"reply\":\"background\",\"tasks\":[1]}\n  原文末尾  "
        val messages = mainChatMessages(system, emptyList())
        val content = messages.single().content
        val example = """{"reply":"你好，有什么可以帮你？","tasks":[],"memory":[],"todos":[]}"""

        assertEquals("system is the first message", "system", messages.single().role)
        assertEquals("system data is preserved byte for byte", system, content.take(system.length))
        val contract = content.drop(system.length)
        assertTrue("output contract follows all personal and domain data", contract.isNotBlank())
        assertTrue("output contract explicitly names JSON", contract.contains("JSON"))
        assertTrue("final protocol includes the exact valid greeting example", contract.contains(example))
        assertTrue("example occurs after the original data", content.lastIndexOf(example) >= system.length)
        val exampleLine = contract.lineSequence().map { it.trim() }.first { it.startsWith("{") }
        assertEquals("appended example is standalone valid JSON", example, exampleLine)
        assertReplyObject(Json.parseToJsonElement(exampleLine).jsonObject, "你好，有什么可以帮你？")
    }

    fun testMessageOrderAndEmptyHistory() {
        val firstUser = CloudModel.Message("user", "first question")
        val secondUser = CloudModel.Message("user", "second question")
        val history = listOf(
            firstUser,
            CloudModel.Message("assistant", "first answer"),
            CloudModel.Message("state", "filtered state"),
            secondUser,
            CloudModel.Message("assistant", "second answer"),
        )
        val original = history.toList()
        val messages = mainChatMessages("synthetic system", history)

        assertEquals("system is followed by all supported turns in order",
            listOf("system", "user", "assistant", "user", "assistant"), messages.map { it.role })
        assertEquals("first question retains position", firstUser, messages[1])
        assertReplyOnly(messages[2], "first answer")
        assertEquals("second question retains position", secondUser, messages[3])
        assertReplyOnly(messages[4], "second answer")
        assertEquals("all caller turns remain available", original, history)

        val empty = mainChatMessages("synthetic system", emptyList())
        assertEquals("empty history yields only the system message", 1, empty.size)
        assertEquals("empty and populated history use the same system contract", messages[0], empty[0])
    }

    fun testCurrentDocumentsOutrankOutdatedHistoryWithoutRewritingIt() {
        val history = listOf(CloudModel.Message("user", "OLD_FACT"), CloudModel.Message("assistant", "OLD_FACT"))
        val messages = mainChatMessages("CURRENT_FACT", history)
        assertTrue(messages[0].content.contains("当前文档"))
        assertTrue(messages[0].content.contains("优先于历史对话"))
        assertTrue(messages[0].content.contains("撤销或归档"))
        assertEquals(history[0], messages[1])
        assertReplyOnly(messages[2], "OLD_FACT")
        assertTrue(messages[0].content.startsWith("CURRENT_FACT"))
    }

    private fun assertReplyOnly(message: CloudModel.Message, reply: String) {
        assertEquals("wrapped reply retains assistant role", "assistant", message.role)
        assertReplyObject(Json.parseToJsonElement(message.content).jsonObject, reply)
    }

    private fun assertReplyObject(value: JsonObject, reply: String) {
        assertEquals("exactly the four protocol fields", setOf("reply", "tasks", "memory", "todos"), value.keys)
        assertTrue("reply is a JSON string", value["reply"]!!.jsonPrimitive.isString)
        assertEquals("reply content is preserved literally", reply, value["reply"]!!.jsonPrimitive.content)
        for (key in listOf("tasks", "memory", "todos")) {
            assertEquals("historical $key must always be an empty array", JsonArray(emptyList()), value[key])
        }
    }
}
