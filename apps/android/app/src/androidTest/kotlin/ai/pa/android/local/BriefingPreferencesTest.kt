package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.test.InstrumentationTestCase
import java.util.UUID

@Suppress("DEPRECATION")
class BriefingPreferencesTest : InstrumentationTestCase() {
    private lateinit var isolated: PreferenceContext

    override fun setUp() {
        super.setUp()
        isolated = PreferenceContext(instrumentation.targetContext)
    }

    override fun tearDown() {
        try {
            isolated.cleanUp()
        } finally {
            super.tearDown()
        }
    }

    fun testPeriodsAreIndependentAndSurviveStoreRecreation() {
        val store = BriefingPreferences(isolated)
        assertEquals(BriefingPreference(), store.load("morning"))
        assertEquals(BriefingPreference(), store.load("evening"))
        val morning = BriefingPreference("科技资讯", true, "08:30")
        val evening = BriefingPreference("学英语与长知识", false, "22:15")
        store.save("morning", morning)
        assertEquals(BriefingPreference(), store.load("evening"))
        store.save("evening", evening)

        val recreated = BriefingPreferences(isolated)
        assertEquals(morning, recreated.load("morning"))
        assertEquals(evening, recreated.load("evening"))
        recreated.save("morning", morning.copy(content = "行业动态"))
        assertEquals(evening, BriefingPreferences(isolated).load("evening"))
    }

    fun testContentBoundaryRejectsOverflowWithoutChangingSavedPreference() {
        val store = BriefingPreferences(isolated)
        val maximum = BriefingPreference(content = "好".repeat(2000))
        store.save("morning", maximum)
        assertEquals(maximum, store.load("morning"))
        expectInvalid { store.save("morning", maximum.copy(content = "好".repeat(2001))) }
        assertEquals(maximum, BriefingPreferences(isolated).load("morning"))
        store.save("morning", BriefingPreference())
        assertEquals(BriefingPreference(), store.load("morning"))
    }

    fun testTimeIsStrictAndEmptyNeverBecomesAnAutomaticDefault() {
        val store = BriefingPreferences(isolated)
        listOf("", "00:00", "09:00", "23:59").forEach { time ->
            store.save("morning", BriefingPreference(time = time))
            assertEquals(time, store.load("morning").time)
        }
        store.save("morning", BriefingPreference(time = "12:34"))
        listOf("9:00", "24:00", "23:60", "-1:00", "00:0", "00:000", "12:34:00", " 09:00", "09:00 ", "09:00\n", "０９:００").forEach { time ->
            expectInvalid { store.save("morning", BriefingPreference(time = time)) }
            assertEquals("12:34", store.load("morning").time)
        }
        store.save("morning", BriefingPreference(notificationRequested = true))
        assertEquals("", BriefingPreferences(isolated).load("morning").time)
    }

    fun testInvalidPeriodsAreRejectedForBothLoadAndSave() {
        val store = BriefingPreferences(isolated)
        listOf("", "Morning", "night", " morning", "evening ", "morning_content").forEach { period ->
            expectInvalid { store.load(period) }
            expectInvalid { store.save(period, BriefingPreference("invalid")) }
        }
        assertTrue(isolated.rawPrefs.all.isEmpty())
    }

    fun testNotificationChoiceOnlyPersistsIntentInDedicatedPreferences() {
        val store = BriefingPreferences(isolated)
        assertFalse(store.load("morning").notificationRequested)
        assertEquals("", store.load("morning").time)
        val intent = BriefingPreference("仅记录偏好", notificationRequested = true)
        store.save("morning", intent)
        assertEquals(intent, BriefingPreferences(isolated).load("morning"))
        assertEquals(
            setOf("morning_content", "morning_notification_requested", "morning_time"),
            isolated.rawPrefs.all.keys,
        )
        assertEquals(setOf("briefing_preferences"), isolated.requestedNames.toSet())
        assertTrue("Saving user intent must not request system services", isolated.serviceRequests.isEmpty())
        assertEquals(1, isolated.commitCount)
    }

    fun testFailedSynchronousCommitReportsReadableError() {
        val store = BriefingPreferences(isolated)
        isolated.failCommit = true
        try {
            store.save("morning", BriefingPreference("draft", true, "10:00"))
            fail("A failed commit must throw")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("保存失败"))
        }
        assertEquals(1, isolated.commitCount)
        assertTrue(isolated.rawPrefs.all.isEmpty())
    }

    private fun expectInvalid(action: () -> Unit) {
        try {
            action()
            fail("Invalid input must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue("Validation should explain the error", !expected.message.isNullOrBlank())
        }
    }

    /** All preferences are redirected; tests never open the user's actual configuration. */
    private class PreferenceContext(private val target: Context) : ContextWrapper(target) {
        private val namespace = "test_briefing_${UUID.randomUUID()}"
        val rawPrefs: SharedPreferences = target.getSharedPreferences(namespace, Context.MODE_PRIVATE)
        val requestedNames = mutableListOf<String>()
        val serviceRequests = mutableListOf<String>()
        var failCommit = false
        var commitCount = 0

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            requestedNames += name
            check(name == "briefing_preferences") { "Unexpected preferences namespace: $name" }
            return object : SharedPreferences by rawPrefs {
                override fun edit(): SharedPreferences.Editor {
                    val editor = rawPrefs.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(key: String, value: String?): SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }

                        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                            editor.putBoolean(key, value)
                            return this
                        }

                        override fun commit(): Boolean {
                            commitCount += 1
                            return if (failCommit) false else editor.commit()
                        }

                        override fun apply() {
                            throw AssertionError("The store must use synchronous commit")
                        }
                    }
                }
            }
        }

        override fun getSystemService(name: String): Any? {
            serviceRequests += name
            throw AssertionError("Preference storage must not access a system service: $name")
        }

        fun cleanUp() {
            check(target.deleteSharedPreferences(namespace)) { "Failed to remove isolated test preferences" }
        }
    }
}
