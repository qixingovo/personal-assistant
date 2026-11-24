package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID

@Suppress("DEPRECATION")
class AttachmentPickerDataTest : InstrumentationTestCase() {
    fun testRecentImportedAttachmentIsRealAndPermissionSetMatchesApi() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "picker-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        val name = "recent-${UUID.randomUUID()}.txt"
        val asset = AttachmentStore(context).importFile(File(root, "source.txt").apply { writeText("synthetic picker") }, name, "text/plain")
        val item = AttachmentPickerRepository(context).recent().single { it.name == name && it.source == "应用内附件" }
        assertEquals(asset.id, item.attachmentId)
        assertEquals(asset.size, item.size)
        assertEquals("file", item.uri.scheme)
        assertTrue(File(item.uri.path!!).isFile)
        val permissions = AttachmentPickerRepository(context).photoPermissions().toSet()
        if(Build.VERSION.SDK_INT >= 34) assertTrue(permissions.contains(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))
        if(Build.VERSION.SDK_INT >= 33) assertTrue(permissions.contains(android.Manifest.permission.READ_MEDIA_IMAGES))
    }

    fun testRecentReuseNeverDeletesExistingAttachment() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "picker-reuse-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        val runtime = LocalRuntime(context, LocalStore(context), ModelSettings(context))
        try {
            val asset = runtime.attachmentStore.importFile(File(root, "source.txt").apply { writeText("reusable") }, "已有材料.txt", "text/plain")
            lateinit var model: LocalViewModel
            instrumentation.runOnMainSync { model = LocalViewModel(real.applicationContext as android.app.Application, runtime) }
            val item = AttachmentPickerItem(Uri.fromFile(runtime.attachmentStore.originalFile(asset)), asset.name, asset.mime, asset.size, 1, false, attachmentId = asset.id)
            instrumentation.runOnMainSync { model.importPickerItems(listOf(item)) }
            waitUntil { model.pendingAttachments.size == 1 }
            instrumentation.runOnMainSync { model.importPickerItems(listOf(item)) }
            waitUntil { model.attachmentMessage?.contains("跳过") == true }
            assertEquals(1, model.pendingAttachments.size)
            assertEquals(asset.id, runtime.attachmentStore.get(asset.id).id)
            instrumentation.runOnMainSync { model.removePendingAttachment(asset.id) }
            waitUntil { model.pendingAttachments.isEmpty() }
            assertEquals(asset.id, runtime.attachmentStore.get(asset.id).id)

            val copied = runtime.attachmentStore.importUri(item.uri, "保留名称.txt", "text/plain")
            assertEquals("保留名称.txt", copied.name)
        } finally { runtime.close() }
    }

    fun testSelectionCapIncludesAlreadyPendingAttachments() {
        fun item(index: Int) = AttachmentPickerItem(android.net.Uri.parse("file:///tmp/$index.txt"), "$index.txt", "text/plain", 1, index.toLong(), false)
        val selected = mutableMapOf<String, AttachmentPickerItem>()
        var error = ""
        repeat(6) { togglePickerSelection(item(it), selected, 0) { error = it } }
        togglePickerSelection(item(6), selected, 0) { error = it }
        assertEquals(6, selected.size)
        assertTrue(error.contains("最多") && error.contains("6"))
        togglePickerSelection(item(0), selected, 0) { error = it }
        assertEquals(5, selected.size)

        selected.clear(); error = ""
        togglePickerSelection(item(1), selected, 5) { error = it }
        togglePickerSelection(item(2), selected, 5) { error = it }
        assertEquals(1, selected.size)
        assertTrue(error.contains("最多") && error.contains("6"))
    }

    private fun waitUntil(condition: () -> Boolean) {
        val end = android.os.SystemClock.uptimeMillis() + 8_000
        while(android.os.SystemClock.uptimeMillis() < end) {
            if(condition()) return
            Thread.sleep(50)
        }
        fail("Picker operation timed out")
    }
}
