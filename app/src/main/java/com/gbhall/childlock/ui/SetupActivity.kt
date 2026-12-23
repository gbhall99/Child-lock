package com.gbhall.childlock.ui

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.gbhall.childlock.R
import com.gbhall.childlock.guard.GuardAccessibilityService
import com.gbhall.childlock.lock.LockOverlayService
import com.gbhall.childlock.settings.GestureText
import com.gbhall.childlock.settings.SettingsRepository
import com.gbhall.childlock.tile.LockTileService

/**
 * First-run guide, one step at a time: only the current step has a button,
 * and it spells out what the Android screen behind that button will ask for,
 * with a picture of the switch to look for. Android offers no way to open
 * either switch directly, so the wording does the steering.
 *
 * Switching a permission on brings the guide back by itself where Android
 * allows it; coming back without it says what was missed. The optional
 * extras appear once the required steps are done.
 */
class SetupActivity : Activity() {
    private lateinit var repo: SettingsRepository
    private lateinit var progress: TextView
    private lateinit var required: LinearLayout
    private lateinit var optional: LinearLayout
    private lateinit var optionalHeading: View
    private lateinit var doneButton: Button
    private lateinit var skipButton: TextView

    private data class Step(
        val title: String,
        val description: String,
        val iconRes: Int,
        val required: Boolean,
        val done: Boolean,
        val actionLabel: String,
        val action: () -> Unit,
        /** What to do on the Android screen the button opens, in order. */
        val instructions: List<String> = emptyList(),
        /** The name on the switch to look for, drawn as a picture under the instructions. */
        val switchName: String? = null,
        val extra: View? = null,
    )

    /** Which permission the parent was last sent to Android settings for, so a return without it can be explained. */
    private var sentFor: String? = null
    private val main = Handler(Looper.getMainLooper())
    private var overlayWatch: AppOpsManager.OnOpChangedListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = SettingsRepository.get(this)
        sentFor = savedInstanceState?.getString(STATE_SENT_FOR)
        setContentView(buildContent())
    }

    override fun onResume() {
        super.onResume()
        waitingSince = 0L
        stopWatchingOverlay()
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SENT_FOR, sentFor)
    }

    override fun onDestroy() {
        stopWatchingOverlay()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) NotificationAsk.onResult(this, grantResults)
        render()
    }

    private fun buildContent(): View {
        val page = vertical {
            setPadding(dp(16), dp(12), dp(16), dp(24))
            addView(pageTitle(getString(R.string.setup_title)))
            progress = body("", secondary = true).apply {
                setPadding(dp(6), 0, dp(6), dp(16))
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            addView(progress)
            required = vertical {}
            addView(required)
            doneButton = primaryButton(getString(R.string.done)) { finishSetup() }
            addView(doneButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(4); bottomMargin = dp(20) })
            optionalHeading = heading(getString(R.string.setup_nice)).apply { setPadding(dp(6), 0, dp(6), dp(10)) }
            addView(optionalHeading)
            optional = vertical {}
            addView(optional)
            skipButton = TextView(context).apply {
                text = getString(R.string.setup_skip)
                textSize = Type.BODY
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(textSecondary)
                setPadding(0, dp(14), 0, dp(8))
                setOnClickListener {
                    repo.setupDismissed = true
                    finish()
                }
            }
            addView(skipButton)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(pageBackground)
            addView(page, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        scroll.setOnApplyWindowInsetsListener { _, insets ->
            val i = LockOverlayService.systemInsets(insets)
            page.setPadding(dp(16) + i[0], dp(12) + i[1], dp(16) + i[2], dp(24) + i[3])
            insets
        }
        return scroll
    }

    // ---- steps ------------------------------------------------------------

    private fun currentSteps(): List<Step> {
        val overlay = Settings.canDrawOverlays(this)
        val helper = GuardAccessibilityService.isEnabled(this)
        val shortcutOn = GuardAccessibilityService.isShortcutButtonOn(this)
        val restricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && isSideloaded() && repo.overlayAttempted && (!overlay || !helper)
        val restrictedHint = if (restricted) {
            callout(getString(R.string.restricted_desc), actionButton(getString(R.string.app_info)) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            })
        } else {
            null
        }
        val list = ArrayList<Step>()
        list += Step(
            getString(R.string.perm_overlay), getString(R.string.perm_overlay_desc), R.drawable.ic_layers,
            required = true, done = overlay, actionLabel = getString(R.string.setup_open),
            action = {
                repo.overlayAttempted = true
                watchOverlay()
                openAndroidSettings(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                    SENT_OVERLAY, R.string.setup_overlay_toast,
                )
            },
            instructions = overlayInstructions(),
            switchName = getString(R.string.app_name),
            extra = if (overlay) null else restrictedHint ?: missed(SENT_OVERLAY, R.string.setup_overlay_missed),
        )
        list += Step(
            getString(R.string.perm_accessibility), getString(R.string.setup_guard_why), R.drawable.ic_shield,
            required = true, done = helper, actionLabel = getString(R.string.setup_open),
            action = {
                Disclosures.accessibility(this) {
                    repo.overlayAttempted = true
                    openAndroidSettings(GuardAccessibilityService.settingsIntent(this), SENT_HELPER, R.string.setup_guard_toast)
                }
            },
            instructions = helperInstructions(),
            switchName = getString(R.string.setup_guard_switch),
            extra = when {
                helper -> if (shortcutOn) shortcutCallout() else null
                !overlay -> null
                // The shortcut switch sits right under the real one and is the easiest mistake to make.
                shortcutOn -> callout(getString(R.string.setup_guard_shortcut_only))
                else -> restrictedHint ?: missed(SENT_HELPER, R.string.setup_guard_missed)
            },
        )
        list += Step(
            getString(R.string.setup_escape_title), escapeText(), R.drawable.ic_lock_open,
            required = true, done = repo.escapeAcknowledged, actionLabel = getString(R.string.setup_escape_ack),
            action = {
                repo.escapeAcknowledged = true
                render()
            },
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            list += Step(
                getString(R.string.perm_notifications), getString(R.string.setup_notifications_desc), R.drawable.ic_bell,
                required = false, done = granted, actionLabel = getString(R.string.allow),
                action = { NotificationAsk.ask(this, REQUEST_NOTIFICATIONS) },
            )
        }
        list += Step(
            getString(R.string.setup_tile), getString(R.string.setup_tile_desc), R.drawable.ic_tune,
            required = false, done = repo.tileAdded, actionLabel = getString(R.string.setup_add),
            action = { requestTile() },
        )
        return list
    }

    /**
     * Since Android 11 the overlay screen ignores which app asked and lists
     * every app; before that it opens on Child Lock's own switch.
     */
    private fun overlayInstructions(): List<String> = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> listOf(getString(R.string.setup_overlay_flip))
        GestureText.isSamsung() -> listOf(getString(R.string.setup_overlay_find), getString(R.string.setup_overlay_flip_samsung))
        else -> listOf(getString(R.string.setup_overlay_find_tap), getString(R.string.setup_overlay_flip))
    }

    private fun helperInstructions(): List<String> = listOf(
        getString(if (GestureText.isSamsung()) R.string.setup_guard_find_samsung else R.string.setup_guard_find),
        getString(R.string.setup_guard_flip),
        getString(R.string.setup_guard_allow),
    )

    /** Shown after a trip to Android settings for [what] that ended without it switched on. */
    private fun missed(what: String, textRes: Int): View? = if (sentFor == what) callout(getString(textRes)) else null

    private fun openAndroidSettings(intent: Intent, what: String, toastRes: Int) {
        sentFor = what
        waitingSince = SystemClock.elapsedRealtime()
        try {
            // In a task of its own: Android 15 will not let an app bring its screen
            // forward from underneath another app's in the same task.
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            // The instructions are out of sight from here, so the first one goes along.
            Toast.makeText(this, toastRes, Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Log.w(TAG, "Could not open Android settings", e)
            waitingSince = 0L
            stopWatchingOverlay()
        }
    }

    /** Android says when the overlay switch flips; the guide then comes back without a hunt for the back button. */
    private fun watchOverlay() {
        stopWatchingOverlay()
        val ops = getSystemService(AppOpsManager::class.java) ?: return
        val listener = AppOpsManager.OnOpChangedListener { _, changed ->
            // Arrives on a binder thread, and slightly before canDrawOverlays agrees.
            if (changed == packageName) main.postDelayed({ if (Settings.canDrawOverlays(this)) returnIfWaiting(this) }, OP_SETTLE_MS)
        }
        ops.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, listener)
        overlayWatch = listener
    }

    private fun stopWatchingOverlay() {
        overlayWatch?.let { getSystemService(AppOpsManager::class.java)?.stopWatchingMode(it) }
        overlayWatch = null
        main.removeCallbacksAndMessages(null)
    }

    /** How to unlock with the current settings, the touch backup if there is one, and the forced restart. */
    private fun escapeText(): String {
        val s = repo.load()
        val unlock = (GestureText.unlockHint(this, s) + " " +
            GestureText.fallbackHint(this, s)).trim()
        val phone = if (GestureText.phoneLockIsSecure(this)) {
            "\n\n" + getString(R.string.setup_escape_phone)
        } else {
            ""
        }
        return getString(R.string.setup_escape_unlock, unlock) + phone + "\n\n" +
            getString(R.string.setup_escape_restart, GestureText.forceRestart(this))
    }

    private fun shortcutCallout() = callout(getString(R.string.shortcut_button_desc), actionButton(getString(R.string.setup_open)) {
        startActivity(GuardAccessibilityService.settingsIntent(this))
    })

    private fun requestTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = getSystemService(StatusBarManager::class.java)
            sbm.requestAddTileService(
                ComponentName(this, LockTileService::class.java),
                getString(R.string.tile_label),
                Icon.createWithResource(this, R.drawable.ic_lock),
                mainExecutor,
            ) { result ->
                if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                    result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                ) {
                    repo.tileAdded = true
                    render()
                }
            }
        } else {
            Toast.makeText(this, R.string.setup_tile_manual, Toast.LENGTH_LONG).show()
        }
    }

    private fun render() {
        val list = currentSteps()
        val requiredSteps = list.filter { it.required }
        val requiredLeft = requiredSteps.count { !it.done }
        progress.text = if (requiredLeft == 0) getString(R.string.setup_all_done) else getString(R.string.setup_progress, requiredSteps.count { it.done } + 1, requiredSteps.size)
        required.removeAllViews()
        optional.removeAllViews()
        var firstOpen = true
        list.forEachIndexed { index, step ->
            val active = step.required && !step.done && firstOpen
            if (active) firstOpen = false
            (if (step.required) required else optional).addView(stepCard(index + 1, step, active))
        }
        doneButton.isEnabled = requiredLeft == 0
        val extras = if (requiredLeft == 0) View.VISIBLE else View.GONE
        optionalHeading.visibility = extras
        optional.visibility = extras
        skipButton.visibility = if (requiredLeft == 0) View.GONE else View.VISIBLE
    }

    private fun stepCard(number: Int, step: Step, active: Boolean): View = card(null) {
        if (active) (background as GradientDrawable).setStroke(dp(2), accent)
        val pending = step.required && !step.done && !active
        addView(
            horizontal {
                gravity = Gravity.TOP
                val disc = if (step.done) {
                    iconDisc(R.drawable.ic_check, Tone.GOOD.color(context), 44, 24)
                } else {
                    FrameLayout(context).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(if (active) Palette.BLUE else tint(Palette.GREY, 0x33))
                        }
                        addView(TextView(context).apply {
                            text = number.toString()
                            textSize = Type.SECTION
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(if (active) android.graphics.Color.WHITE else Palette.GREY)
                            gravity = Gravity.CENTER
                        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    }
                }
                addView(disc, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) })
                addView(
                    vertical {
                        addView(
                            horizontal {
                                addView(label(step.title).apply { if (pending) setTextColor(textSecondary) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                                if (!step.required) addView(chip(getString(R.string.status_optional), Tone.NEUTRAL))
                            },
                        )
                        // Finished and later steps shrink to one line, so the current one is the only thing to read.
                        if (active || !step.required) {
                            addView(body(step.description, secondary = true).apply { setPadding(0, dp(4), 0, 0) })
                        } else {
                            addView(caption(getString(if (step.done) R.string.setup_step_done else R.string.setup_step_later)))
                        }
                        if (active && step.instructions.isNotEmpty()) addView(instructionList(step))
                        if (!step.done && !pending) {
                            val button: View = if (active) primaryButton(step.actionLabel) { step.action() } else actionButton(step.actionLabel) { step.action() }
                            addView(button, LinearLayout.LayoutParams(if (active) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT, if (active) dp(46) else ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
                        }
                        step.extra?.let { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }) }
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
            },
        )
    }

    /** "On the next screen": the numbered moves, and a picture of the switch as it should end up. */
    private fun instructionList(step: Step): View = vertical {
        setPadding(0, dp(12), 0, 0)
        addView(label(getString(R.string.setup_next_screen)))
        step.instructions.forEachIndexed { i, text ->
            addView(body(getString(R.string.setup_numbered, i + 1, text)).apply { setPadding(0, dp(6), 0, 0) })
        }
        step.switchName?.let { name ->
            addView(
                horizontal {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(pageBackground)
                        setStroke(dp(1), hairline)
                    }
                    addView(body(name), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(styledSwitch(true) {}.apply { isClickable = false; isFocusable = false })
                    // Only a picture: a tap on it does what the button does, and screen readers skip it.
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    setOnClickListener { step.action() }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) },
            )
        }
    }

    private fun finishSetup() {
        repo.setupDismissed = true
        finish()
    }

    companion object {
        private const val TAG = "SetupActivity"
        private const val REQUEST_NOTIFICATIONS = 1
        private const val STATE_SENT_FOR = "sent_for"
        private const val SENT_OVERLAY = "overlay"
        private const val SENT_HELPER = "helper"
        private const val OP_SETTLE_MS = 300L
        private const val WAIT_MS = 3 * 60_000L

        /** When the guide last sent the parent to Android settings; 0 once they are back. */
        private var waitingSince = 0L

        /**
         * Brings the guide back to the front after the switch it asked for was
         * turned on. Does nothing unless the guide sent the parent there within
         * the last few minutes. Where Android refuses, the back button still works.
         */
        fun returnIfWaiting(context: Context) {
            val since = waitingSince
            waitingSince = 0L
            if (since == 0L || SystemClock.elapsedRealtime() - since > WAIT_MS) return
            Log.i(TAG, "Switched on; returning to the guide")
            try {
                context.startActivity(
                    Intent(context, SetupActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            } catch (e: Exception) {
                Log.w(TAG, "Could not return to the guide", e)
            }
        }

        /** A required step is still open, so the guide should run. */
        fun isNeeded(activity: Activity): Boolean =
            !Settings.canDrawOverlays(activity) || !GuardAccessibilityService.isEnabled(activity) ||
                !SettingsRepository.get(activity).escapeAcknowledged
    }
}
