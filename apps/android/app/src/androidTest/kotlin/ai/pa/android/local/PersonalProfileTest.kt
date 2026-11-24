package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID

@Suppress("DEPRECATION")
class PersonalProfileTest : InstrumentationTestCase() {
    fun testOnlyCheckedItemsEnterProfileAndAwardIndex() = isolated { context, root ->
        val local = LocalStore(context)
        val attachments = AttachmentStore(context)
        val evidence = attachments.importFile(File(root, "certificate.txt").apply { writeText("合成获奖佐证：校级一等奖") }, "certificate.txt", "text/plain")
        val personal = PersonalStore(context, local, attachments)
        val draft = personal.newDraft(
            facts = listOf(
                ProfileFactCandidate(field = "姓名", value = "合成姓名", source = "原文：姓名是合成姓名", confidence = 0.99, evidenceIds = listOf(evidence.id)),
                ProfileFactCandidate(field = "学号", value = "20260001", source = "原文：学号20260001", confidence = 0.98, evidenceIds = emptyList()),
            ),
            awards = listOf(AwardCandidate(title = "合成奖学金", date = "2026-10-01", level = "校级", issuer = "合成大学", recipient = "合成姓名", source = "原文：获合成奖学金", confidence = 0.96, evidenceIds = listOf(evidence.id))),
            sourceLabel = "合成聊天材料",
        )
        assertEquals(1, personal.pending().size)
        assertTrue(local.exportFiles().none { it.first.startsWith("personal-drafts/") })
        val result = personal.confirm(draft.id, setOf(0), setOf(0))
        assertEquals("pending", result.status)
        assertTrue(local.readFile("profile.md").str("content").contains("姓名**：合成姓名"))
        assertFalse(local.readFile("profile.md").str("content").contains("20260001"))
        val awardPath = personal.listAwards().single().path
        val awardText = local.readFile(awardPath).str("content")
        assertTrue(awardText.contains("[[attachment:${evidence.id}|certificate.txt]]"))
        assertTrue(awardText.contains(evidence.sha256))
        assertTrue(local.readFile("awards/index.md").str("content").contains(awardPath.removeSuffix(".md")))
        val remaining = personal.pending().single()
        assertEquals(listOf("学号"), remaining.facts.map { it.field })
        assertTrue(remaining.awards.isEmpty())
        assertTrue(local.exportFiles().any { it.first == "personal/$awardPath" })
        personal.confirm(draft.id, setOf(0), emptySet())
        assertTrue(personal.pending().isEmpty())
    }

    fun testConflictStopsWholeCommitBeforeAnyAwardWrite() = isolated { context, _ ->
        val local = LocalStore(context)
        val personal = PersonalStore(context, local, AttachmentStore(context))
        local.saveFile("profile.md", "姓名：已有姓名\n", null)
        val draft = personal.newDraft(
            facts = listOf(ProfileFactCandidate(field = "姓名", value = "不同姓名", source = "source", confidence = 0.9, evidenceIds = emptyList())),
            awards = listOf(AwardCandidate(title = "不应写入", date = "2026-01-01", source = "source")),
            sourceLabel = "conflict",
        )
        try { personal.confirm(draft.id, setOf(0), setOf(0)); fail("conflict accepted") }
        catch(error: IllegalArgumentException) { assertTrue(error.message.orEmpty().contains("不同")) }
        assertTrue(local.listFiles().none { it.str("path").startsWith("awards/") && it.str("path") != "awards/index.md" })
        assertEquals("姓名：已有姓名\n", local.readFile("profile.md").str("content"))
        assertEquals(1, personal.pending().size)
    }

    fun testDuplicateAwardMergesOnlyEvidenceAndMissingOrChangedEvidenceRejected() = isolated { context, root ->
        val local = LocalStore(context)
        val attachments = AttachmentStore(context)
        val evidence = attachments.importFile(File(root, "evidence.txt").apply { writeText("evidence") }, "evidence.txt", "text/plain")
        val personal = PersonalStore(context, local, attachments)
        val candidate = AwardCandidate(title = "重复奖项", date = "2026-01-02", recipient = "合成姓名", source = "source", evidenceIds = listOf(evidence.id))
        val firstDraft = personal.newDraft(emptyList(), listOf(candidate), "one")
        personal.confirm(firstDraft.id, emptySet(), setOf(0))
        val first = personal.listAwards().single().path
        val secondDraft = personal.newDraft(emptyList(), listOf(candidate), "two")
        personal.confirm(secondDraft.id, emptySet(), setOf(0))
        val second = personal.listAwards().single().path
        assertEquals(first, second)
        assertEquals(1, Regex("\\[\\[attachment:").findAll(local.readFile(first).str("content")).count())

        val bad = personal.newDraft(emptyList(), listOf(candidate.copy(title = "外部附件", evidenceIds = listOf("not-an-attachment"))), "bad-id")
        try { personal.confirm(bad.id, emptySet(), setOf(0)); fail("foreign evidence accepted") }
        catch(error: Exception) { assertTrue(error.message.orEmpty().contains("附件")) }

        val changed = personal.newDraft(emptyList(), listOf(candidate.copy(title = "变化附件")), "changed")
        attachments.originalFile(evidence).appendText("changed")
        try { personal.confirm(changed.id, emptySet(), setOf(0)); fail("changed evidence accepted") }
        catch(error: Exception) { assertTrue(error.message.orEmpty().contains("变化")) }
        assertEquals(1, personal.listAwards().size)
    }

    fun testExtractionCodecRejectsMissingSourceAndForeignEvidence() {
        val asset = AttachmentAsset(id = "allowed-id", name = "evidence.txt", kind = AttachmentKind.TEXT,
            mime = "text/plain", size = 1, sha256 = "hash", relativePath = "unused")
        val decoded = PersonalExtractionCodec.decode("""{"profile":[{"field":"姓名","value":"合成姓名","source":"原文","confidence":0.9}],"awards":[]}""", listOf(asset))
        assertEquals(listOf("allowed-id"), decoded.first.single().evidenceIds)
        try {
            PersonalExtractionCodec.decode("""{"profile":[{"field":"姓名","value":"错误关联","source":"原文","evidence_ids":["foreign"]}],"awards":[]}""", listOf(asset))
            fail("foreign evidence accepted")
        } catch(error: IllegalArgumentException) { assertTrue(error.message.orEmpty().contains("之外")) }
        try {
            PersonalExtractionCodec.decode("""{"profile":[{"field":"姓名","value":"无来源","source":"","confidence":1}],"awards":[]}""", listOf(asset))
            fail("source-less candidate accepted")
        } catch(error: AttachmentException) { assertTrue(error.message.orEmpty().contains("没有资料入库")) }
    }

    fun testRecentMaterialsRequireExplicitReference() {
        assertFalse(referencesRecentPersonalMaterials("提取个人信息：姓名是合成姓名"))
        assertFalse(referencesRecentPersonalMaterials("整理我的获奖信息"))
        assertTrue(referencesRecentPersonalMaterials("提取我刚才发的材料中的获奖信息"))
        assertTrue(referencesRecentPersonalMaterials("识别之前那份证书"))
    }

    fun testOwnershipStatementsRouteToExtractionButReadOnlyQuestionsDoNot() {
        assertTrue(isPersonalExtractionRequest("这是我的获奖信息"))
        assertTrue(isPersonalExtractionRequest("这些是我的证书"))
        assertTrue(isPersonalExtractionRequest("这是我的个人信息和获奖信息"))
        assertTrue(isPersonalExtractionRequest("我的获奖信息如下：合成奖学金"))
        assertTrue(isPersonalExtractionRequest("这些证书是我的"))
        assertFalse(isPersonalExtractionRequest("总结一下这张证书"))
        assertFalse(isPersonalExtractionRequest("这是我的证书，帮我看看"))
        assertFalse(isPersonalExtractionRequest("这是我的获奖信息吗"))
        assertTrue(referencesRecentPersonalMaterials("这是我的获奖信息"))
        assertEquals(6, AttachmentLimits.TOTAL_PER_TURN)
        assertEquals(AttachmentLimits.TOTAL_PER_TURN, AttachmentLimits.IMAGES_PER_TURN)
    }

    fun testComposerStatesOnlyChangeTheNextSendRequest() {
        val draft = "明天下午三点提交合成作业"
        assertEquals(draft, composerRequest(ComposerMode.CHAT, draft))
        assertEquals("记为待办：$draft", composerRequest(ComposerMode.TODO, draft))
        assertTrue(isPersonalExtractionRequest(composerRequest(ComposerMode.PROFILE, "姓名是合成姓名")))
        assertTrue(isPersonalExtractionRequest(composerRequest(ComposerMode.AWARDS, "合成奖学金一等奖")))
        assertTrue(isPersonalExtractionRequest(composerRequest(ComposerMode.AWARDS, "")))
        val word = composerRequest(ComposerMode.WORD, "只填空白项")
        assertTrue(word.contains("不覆盖原件"))
        assertTrue(word.contains("补充要求：只填空白项"))
    }

    fun testLibrarySummaryNeverExposesRawEvidenceTokens() {
        val document = libraryDocument(LibrarySource(
            "awards/example.md", 200,
            "# 合成奖项\n\n2026-11 · 校级\n[[attachment:123e4567-e89b-12d3-a456-426614174000|certificate.txt]]",
        ))
        assertTrue(document.summary.contains("2026-11"))
        assertFalse(document.summary.contains("attachment:"))
        assertFalse(document.summary.contains("certificate.txt"))
        assertFalse(document.summary.contains("123e4567"))
    }

    private fun isolated(action: (Context, File) -> Unit) {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "personal-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        action(context, root)
    }
}
