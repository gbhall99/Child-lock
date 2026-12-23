package com.gbhall.childlock.ui

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.gbhall.childlock.R
import com.gbhall.childlock.TestSupport
import com.gbhall.childlock.settings.SettingsRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class SetupActivityTest {
    @Before fun setUp() { TestSupport.clearSettings(); TestSupport.resetLock() }

    private fun texts(v: View, out: MutableList<String> = ArrayList()): List<String> {
        if (v is TextView) out += v.text.toString()
        if (v is ViewGroup) for (i in 0 until v.childCount) texts(v.getChildAt(i), out)
        return out
    }

    private fun button(activity: SetupActivity, label: String): Button? {
        fun find(v: View): Button? {
            if (v is Button && v.text == label) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        return find(activity.window.decorView)
    }

    @Test
    fun `nothing granted, first step is overlay and finishing is blocked`() {
        ShadowSettings.setCanDrawOverlays(false)
        val a = Robolectric.buildActivity(SetupActivity::class.java).setup().get()
        val done = button(a, a.getString(com.gbhall.childlock.R.string.done))
        assertNotNull(done)
        assertFalse(done!!.isEnabled)
        assertTrue(texts(a.window.decorView).any { it.contains(a.getString(com.gbhall.childlock.R.string.perm_overlay)) })
    }

    private fun enableHelper(on: Boolean) {
        val flat = android.content.ComponentName(TestSupport.app, com.gbhall.childlock.guard.GuardAccessibilityService::class.java).flattenToString()
        android.provider.Settings.Secure.putString(TestSupport.app.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, if (on) flat else "")
    }

    private fun shows(a: SetupActivity, id: Int): Boolean = texts(a.window.decorView).contains(a.getString(id))

    private fun openButtons(a: SetupActivity): Int {
        fun count(v: View): Int = (if (v is Button && v.text == a.getString(R.string.setup_open)) 1 else 0) +
            (if (v is ViewGroup) (0 until v.childCount).sumOf { count(v.getChildAt(it)) } else 0)
        return count(a.window.decorView)
    }

    @Test
    fun `only the current step has a button, so steps cannot be done out of order`() {
        ShadowSettings.setCanDrawOverlays(false)
        enableHelper(false)
        val a = Robolectric.buildActivity(SetupActivity::class.java).setup().get()
        assertEquals(1, openButtons(a))
        assertEquals(null, button(a, a.getString(R.string.setup_escape_ack)))
        assertTrue(texts(a.window.decorView).any { it.contains(a.getString(R.string.setup_overlay_flip)) })
        assertTrue(shows(a, R.string.setup_step_later))
    }

    @Test
    @Config(sdk = [35])
    fun `where Android lists every app, the step says to find Child Lock first`() {
        ShadowSettings.setCanDrawOverlays(false)
        val a = Robolectric.buildActivity(SetupActivity::class.java).setup().get()
        assertTrue(texts(a.window.decorView).contains("1. " + a.getString(R.string.setup_overlay_find_tap)))
        assertTrue(texts(a.window.decorView).contains("2. " + a.getString(R.string.setup_overlay_flip)))
    }

    // Before Android 13, where a sideloaded install (as the tests are) has no "Restricted setting" hint to show instead.
    @Test
    @Config(sdk = [26])
    fun `coming back without the switch on says what was missed`() {
        ShadowSettings.setCanDrawOverlays(false)
        val c = Robolectric.buildActivity(SetupActivity::class.java).setup()
        val a = c.get()
        assertFalse(shows(a, R.string.setup_overlay_missed))
        button(a, a.getString(R.string.setup_open))!!.performClick()
        assertEquals(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, shadowOf(a).nextStartedActivity.action)
        c.pause().resume()
        assertTrue(shows(a, R.string.setup_overlay_missed))
        ShadowSettings.setCanDrawOverlays(true)
        c.pause().resume()
        assertFalse(shows(a, R.string.setup_overlay_missed))
    }

    @Test
    fun `the shortcut on without the helper is named as the mistake`() {
        ShadowSettings.setCanDrawOverlays(true)
        enableHelper(false)
        val flat = android.content.ComponentName(TestSupport.app, com.gbhall.childlock.guard.GuardAccessibilityService::class.java).flattenToString()
        android.provider.Settings.Secure.putString(TestSupport.app.contentResolver, "accessibility_button_targets", flat)
        val a = Robolectric.buildActivity(SetupActivity::class.java).setup().get()
        assertTrue(shows(a, R.string.setup_guard_shortcut_only))
    }

    @Test
    fun `the overlay switch brings the guide back without a press of back`() {
        ShadowSettings.setCanDrawOverlays(false)
        val c = Robolectric.buildActivity(SetupActivity::class.java).setup()
        val a = c.get()
        button(a, a.getString(R.string.setup_open))!!.performClick()
        c.pause()
        shadowOf(TestSupport.app).clearNextStartedActivities()
        TestSupport.idle(2_000)
        assertEquals("not before the switch is on", null, shadowOf(TestSupport.app).nextStartedActivity)
        ShadowSettings.setCanDrawOverlays(true)
        TestSupport.idle(1_000)
        assertEquals(SetupActivity::class.java.name, shadowOf(TestSupport.app).nextStartedActivity?.component?.className)
    }

    @Test
    fun `the guide comes back by itself only while it is waiting`() {
        ShadowSettings.setCanDrawOverlays(false)
        SetupActivity.returnIfWaiting(TestSupport.app)
        assertEquals("never pops up unasked", null, shadowOf(TestSupport.app).nextStartedActivity)
        val c = Robolectric.buildActivity(SetupActivity::class.java).setup()
        val a = c.get()
        button(a, a.getString(R.string.setup_open))!!.performClick()
        shadowOf(TestSupport.app).clearNextStartedActivities()
        c.pause()
        SetupActivity.returnIfWaiting(TestSupport.app)
        assertEquals(SetupActivity::class.java.name, shadowOf(TestSupport.app).nextStartedActivity?.component?.className)
        c.resume()
        SetupActivity.returnIfWaiting(TestSupport.app)
        assertEquals("once back, it stays quiet", null, shadowOf(TestSupport.app).nextStartedActivity)
    }

    @Test
    fun `main hands off to the assistant until required steps are done`() {
        ShadowSettings.setCanDrawOverlays(false)
        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val next = shadowOf(main).nextStartedActivity
        assertNotNull(next)
        assertEquals(SetupActivity::class.java.name, next.component?.className)
    }

    @Test
    fun `skip dismisses the assistant and main stops handing off`() {
        ShadowSettings.setCanDrawOverlays(false)
        val a = Robolectric.buildActivity(SetupActivity::class.java).setup().get()
        fun findText(v: View, label: String): TextView? {
            if (v is TextView && v.text == label) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) findText(v.getChildAt(i), label)?.let { return it }
            return null
        }
        findText(a.window.decorView, a.getString(com.gbhall.childlock.R.string.setup_skip))!!.performClick()
        assertTrue(a.isFinishing)
        assertTrue(SettingsRepository.get(TestSupport.app).setupDismissed)
        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertEquals(null, shadowOf(main).nextStartedActivity)
    }

    @Test
    fun `all required done enables finishing, and knowing the way out is required`() {
        ShadowSettings.setCanDrawOverlays(true)
        val flat = android.content.ComponentName(TestSupport.app, com.gbhall.childlock.guard.GuardAccessibilityService::class.java).flattenToString()
        android.provider.Settings.Secure.putString(TestSupport.app.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, flat)
        val a = Robolectric.buildActivity(SetupActivity::class.java).setup().get()
        val done = button(a, a.getString(com.gbhall.childlock.R.string.done))
        assertNotNull(done)
        assertFalse("permissions alone are not enough", done!!.isEnabled)
        val shown = texts(a.window.decorView)
        assertTrue(shown.contains(a.getString(com.gbhall.childlock.R.string.setup_escape_title)))
        val s = SettingsRepository.get(TestSupport.app).load()
        val expected = a.getString(com.gbhall.childlock.R.string.setup_escape_unlock, (com.gbhall.childlock.settings.GestureText.unlockHint(a, s) + " " + com.gbhall.childlock.settings.GestureText.fallbackHint(a, s)).trim()) +
            "\n\n" + a.getString(com.gbhall.childlock.R.string.setup_escape_restart, com.gbhall.childlock.settings.GestureText.forceRestart(a))
        assertTrue("says how to unlock and how to force a restart", shown.contains(expected))
        assertTrue(expected.contains("10 to 30 seconds"))
        button(a, a.getString(com.gbhall.childlock.R.string.setup_escape_ack))!!.performClick()
        assertTrue(SettingsRepository.get(TestSupport.app).escapeAcknowledged)
        val doneNow = button(a, a.getString(com.gbhall.childlock.R.string.done))!!
        assertTrue(doneNow.isEnabled)
        doneNow.performClick()
        assertTrue(a.isFinishing)
        assertFalse(SetupActivity.isNeeded(a))
    }

    @Test
    fun `app picker lists launchable apps and toggles selection`() {
        val pm = shadowOf(TestSupport.app.packageManager)
        val call = android.content.ComponentName("com.example.call", "com.example.call.Main")
        pm.addActivityIfNotPresent(call)
        pm.addIntentFilterForActivity(call, android.content.IntentFilter(android.content.Intent.ACTION_MAIN).apply { addCategory(android.content.Intent.CATEGORY_LAUNCHER) })
        val a = Robolectric.buildActivity(AppPickerActivity::class.java).setup().get()
        fun findList(v: View): android.widget.ListView? {
            if (v is android.widget.ListView) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) findList(v.getChildAt(i))?.let { return it }
            return null
        }
        val list = findList(a.window.decorView)!!
        assertTrue(list.adapter.count >= 1)
        val row = list.adapter.getView(0, null, list)
        list.performItemClick(row, 0, 0)
        val rules = SettingsRepository.get(TestSupport.app).load().autoLockRules
        assertEquals("unknown 'call' package gets the keyword default", com.gbhall.childlock.settings.AutoLockTrigger.OPEN, rules["com.example.call"])
        assertNotNull("editor opens straight away", org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test
    fun `floating accessibility button is detected`() {
        val ctx = TestSupport.app
        val flat = android.content.ComponentName(ctx, com.gbhall.childlock.guard.GuardAccessibilityService::class.java).flattenToString()
        assertFalse(com.gbhall.childlock.guard.GuardAccessibilityService.isShortcutButtonOn(ctx))
        android.provider.Settings.Secure.putString(ctx.contentResolver, "accessibility_button_targets", "com.other/.Menu:$flat")
        assertTrue(com.gbhall.childlock.guard.GuardAccessibilityService.isShortcutButtonOn(ctx))
    }
}
