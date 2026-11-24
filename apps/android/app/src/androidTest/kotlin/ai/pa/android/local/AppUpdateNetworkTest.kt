package ai.pa.android.local

import android.test.InstrumentationTestCase

/** Explicit public-channel verification: downloads the release but never launches the installer. */
@Suppress("DEPRECATION")
class AppUpdateNetworkTest : InstrumentationTestCase() {
    fun testPublishedManifestAndApkPassAndroidVerification() {
        val repository = AppUpdateRepository(instrumentation.targetContext)
        val release = repository.fetchLatest()
        assertEquals("ai.pa.android.cowork", release.packageName)
        assertTrue(release.versionCode >= 50)
        assertTrue(release.notes.isNotBlank())
        val file = repository.download(release)
        try {
            verifyAppDownload(file, release)
            val intent = repository.installIntent(file, release)
            assertEquals("content", intent.data?.scheme)
        } finally { file.delete() }
    }
}
