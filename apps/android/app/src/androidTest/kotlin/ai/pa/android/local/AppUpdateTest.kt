package ai.pa.android.local

import android.content.Intent
import android.test.InstrumentationTestCase
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

@Suppress("DEPRECATION")
class AppUpdateTest : InstrumentationTestCase() {
    fun testManifestParsingAndTrustedHttpsUrl() {
        val release = parseAppRelease(manifest(release()))
        assertEquals("ai.pa.android.cowork", release.packageName)
        assertEquals(49L, release.versionCode)
        assertEquals("0.7.4", release.versionName)
        assertEquals("新增应用内更新通道。", release.notes)
        assertTrue(isTrustedAppUpdateUrl(release.apkUrl))
        assertTrue(isTrustedAppUpdateUrl(APP_UPDATE_MANIFEST_URL))
    }

    fun testUntrustedHostsSchemesAndTraversalAreRejected() {
        val invalid = listOf(
            "http://photo.qixingovo.cn/app-updates/personal-assistant/app.apk",
            "https://example.com/app-updates/personal-assistant/app.apk",
            "https://photo.qixingovo.cn/app-updates/other-app/app.apk",
            "https://photo.qixingovo.cn/app-updates/personal-assistant/../other.apk",
            "https://photo.qixingovo.cn/app-updates/personal-assistant/%2e%2e/other.apk",
            "https://user@photo.qixingovo.cn/app-updates/personal-assistant/app.apk",
        )
        invalid.forEach { url ->
            assertFalse(url, isTrustedAppUpdateUrl(url))
            expectFailure { parseAppRelease(manifest(release(apkUrl = url))) }
        }
    }

    fun testInvalidShaAndOversizeManifestAreRejected() {
        expectFailure { parseAppRelease(manifest(release(sha256 = "not-a-hash"))) }
        expectFailure { parseAppRelease(manifest(release(size = 0))) }
        expectFailure { parseAppRelease(manifest(release(size = 201L * 1024 * 1024))) }
        expectFailure { parseAppRelease("not-json") }
    }

    fun testDownloadMustMatchBothSizeAndSha256() {
        val file = File(instrumentation.targetContext.cacheDir, "update-fixture.apk").apply { writeText("synthetic update") }
        val valid = release(size = file.length(), sha256 = sha256(file))
        verifyAppDownload(file, valid)
        expectFailure { verifyAppDownload(file, valid.copy(size = valid.size + 1)) }
        expectFailure { verifyAppDownload(file, valid.copy(sha256 = "0".repeat(64))) }
        file.delete()
    }

    fun testInstallIntentUsesVerifiedReadOnlyContentUri() {
        val dir = File(instrumentation.targetContext.cacheDir, "updates").apply { mkdirs() }
        val file = File(dir, "personal-assistant-test.apk").apply { writeText("synthetic update") }
        val release = release(size = file.length(), sha256 = sha256(file))
        val intent = AppUpdateRepository(instrumentation.targetContext).installIntent(file, release)
        assertEquals("content", intent.data?.scheme)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertNotNull(intent.clipData)
        file.delete()
    }

    private fun release(
        apkUrl: String = "https://photo.qixingovo.cn/app-updates/personal-assistant/personal-assistant-0.7.4.apk",
        sha256: String = "a".repeat(64),
        size: Long = 12345,
    ) = AppRelease(
        packageName = "ai.pa.android.cowork",
        versionCode = 49,
        versionName = "0.7.4",
        apkUrl = apkUrl,
        sha256 = sha256,
        size = size,
        notes = "新增应用内更新通道。",
    )

    private fun manifest(release: AppRelease) = buildJsonObject {
        put("package", release.packageName)
        put("versionCode", release.versionCode)
        put("versionName", release.versionName)
        put("apkUrl", release.apkUrl)
        put("sha256", release.sha256)
        put("size", release.size)
        put("notes", release.notes)
    }.toString()

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024)
            while(true) {
                val count = input.read(buffer)
                if(count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun expectFailure(block: () -> Unit) {
        try { block(); fail("Expected update validation failure") }
        catch(_: AppUpdateException) { }
    }
}
