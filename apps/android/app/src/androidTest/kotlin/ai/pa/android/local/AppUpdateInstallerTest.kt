package ai.pa.android.local

import android.accessibilityservice.AccessibilityService
import android.test.InstrumentationTestCase

/** Requires the release APK in the app update cache; downloads it when absent. */
@Suppress("DEPRECATION")
class AppUpdateInstallerTest : InstrumentationTestCase() {
    fun testVerifiedFileOpensSystemPackageInstaller() {
        val context = instrumentation.targetContext
        val repository = AppUpdateRepository(context)
        val release = repository.fetchLatest()
        val file = repository.download(release)
        val automation = instrumentation.uiAutomation
        try {
            context.startActivity(repository.installIntent(file, release))
            var installerPackage: String? = null
            for(i in 0 until 40) {
                val current = automation.rootInActiveWindow?.packageName?.toString()
                if(current?.contains("packageinstaller") == true) {
                    installerPackage = current
                    break
                }
                Thread.sleep(250)
            }
            assertNotNull("System package installer did not open", installerPackage)
        } finally {
            automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            file.delete()
        }
    }
}
