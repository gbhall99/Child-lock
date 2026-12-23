package com.gbhall.childlock.guard

import android.accessibilityservice.AccessibilityGestureEvent
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.gbhall.childlock.R
import com.gbhall.childlock.billing.FeatureGate
import com.gbhall.childlock.gesture.GestureEvent
import com.gbhall.childlock.gesture.HardwareKey
import com.gbhall.childlock.gesture.UnlockGesture
import com.gbhall.childlock.gesture.VolumeSequenceGesture
import com.gbhall.childlock.lock.LockController
import com.gbhall.childlock.lock.LockState
import com.gbhall.childlock.lock.UnlockReason
import com.gbhall.childlock.lock.lockRefusal
import com.gbhall.childlock.settings.GestureType
import com.gbhall.childlock.settings.LockSettings
import com.gbhall.childlock.settings.SettingsRepository
import com.gbhall.childlock.ui.SetupActivity

/**
 * The "Child Lock helper". While unlocked it only remembers the foreground app,
 * listens (without consuming) for the volume pattern that locks, and runs the
 * auto-lock engine. While locked it swallows back and volume keys, blocks
 * system gestures, closes the notifications panel, brings the protected app
 * back, recognises the volume gesture that unlocks, and optionally taps
 * "Skip ad" buttons in the app the child is watching.
 */
class GuardAccessibilityService : AccessibilityService(), AutoLockEngine.Listener {
    private val handler = Handler(Looper.getMainLooper())
    private var settings = LockSettings()
    private var keyGesture: UnlockGesture? = null
    private var lastRelaunchMs = 0L
    private var lastShadeDismissMs = 0L
    private val launchable = HashMap<String, Boolean>()
    private val consumedKeys = HashSet<Int>()
    private var lastState: LockState = LockState.Unlocked
    private var screenOn = true

    /**
     * Flags we last asked the system for, so tests and rebuilds can reason about them.
     * They start at what the manifest already declares, so a run that needs nothing
     * extra never calls setServiceInfo at all.
     */
    @Volatile
    var requestedFlags: Int = BASE_FLAGS
        private set
    /** Event types we last asked for, likewise. */
    var requestedEvents: Int = MANIFEST_EVENTS
        private set

    // ---- auto-lock ------------------------------------------------------------

    internal val engine = AutoLockEngine(this)

    /** Cameras some app currently holds open; a video call shows up here. Visible for tests. */
    internal val camerasInUse = HashSet<String>()
    private var cameraCallback: android.hardware.camera2.CameraManager.AvailabilityCallback? = null

    private val autoLockTick = object : Runnable {
        override fun run() {
            if (!screenOn) return
            val trigger = engine.trigger
            if (trigger != null) {
                engine.onTick(GuardPolicy.triggerSatisfied(trigger, audioMode(), mediaPlaying(), statusBarVisible(), camerasInUse.isNotEmpty()))
            }
            if (engine.wantsTicks) handler.postDelayed(this, WATCH_MS)
        }
    }

    private fun ensureAutoLockTicking() {
        handler.removeCallbacks(autoLockTick)
        if (engine.wantsTicks && screenOn) handler.post(autoLockTick)
    }

    override fun requestArm(packageName: String) {
        // A lock nobody could leave is refused here as it is on the Lock button, and
        // this app is then left alone until the parent goes elsewhere and comes back.
        val refusal = lockRefusal(this, settings)
        if (refusal != null) {
            Toast.makeText(this, refusal, Toast.LENGTH_LONG).show()
            engine.onUnlocked(byParent = true)
            return
        }
        if (!FeatureGate.isUnlocked(this) || !Settings.canDrawOverlays(this) ||
            !LockController.requestLock(this, packageName, settings.autoLockDelaySec * 1000L, auto = true)
        ) {
            engine.onUnlocked(byParent = false)
        }
    }

    override fun cancelArm() {
        if (LockController.state is LockState.Arming) LockController.unlock()
    }

    // ---- lifecycle ----------------------------------------------------------

    private val stateListener: (LockState) -> Unit = { state ->
        val previous = lastState
        lastState = state
        when (state) {
            is LockState.Locked -> {
                engine.onLocked()
            }
            is LockState.Unlocked -> if (previous !is LockState.Unlocked) engine.onUnlocked(byParent = previous is LockState.Locked)
            is LockState.Arming -> Unit
        }
        rebuildKeyGesture()
        ensureAutoLockTicking()
    }
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> rebuildKeyGesture() }

    /**
     * Screen off, screen on and the keyguard going away all change whether the
     * device lock screen is in front, and the gesture-blocking flags must follow:
     * left on, explore-by-touch turns the PIN pad and swipe-to-unlock into
     * hover, and a parent who pressed the power button mid-lock cannot get back
     * into the phone at all.
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF || intent.action == Intent.ACTION_SCREEN_ON) {
                screenOn = intent.action == Intent.ACTION_SCREEN_ON
            }
            rebuildKeyGesture()
            ensureAutoLockTicking()
        }
    }

    /** The device lock screen (or a dark screen about to show it) is the user's, never ours to block. */
    private fun onDeviceLockScreen(): Boolean = !screenOn || keyguardLocked()

    private val tick = object : Runnable {
        override fun run() {
            val g = keyGesture ?: return
            g.onTick(SystemClock.uptimeMillis())
            if (g.wantsTicks) handler.postDelayed(this, TICK_MS)
        }
    }

    public override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        ForegroundTracker.probe = ::inFront
        keyToolActive = keyFilteringToolActive()
        // Never inherit a stored touch-exploration request from a previous run.
        applyServiceFlags(locked = false)
        startCameraTracking()
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenReceiver, filter)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Screen receiver not registered", e)
        }
        SettingsRepository.get(this).addChangeListener(settingsListener)
        LockController.addListener(stateListener)
        rebuildKeyGesture()
        SetupActivity.returnIfWaiting(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isConnected = false
        ForegroundTracker.probe = null
        keyToolActive = false
        // Leaving the phone in explore-by-touch would strand the user.
        try {
            applyServiceFlags(locked = false)
        } catch (e: Exception) {
            Log.w(TAG, "Could not clear service flags", e)
        }
        LockController.removeListener(stateListener)
        SettingsRepository.get(this).removeChangeListener(settingsListener)
        try { unregisterReceiver(screenReceiver) } catch (e: Exception) { Log.w(TAG, "Screen receiver already gone") }
        keyGesture = null
        handler.removeCallbacks(tick)
        handler.removeCallbacks(autoLockTick)
        engine.reset()
        stopCameraTracking()
        return super.onUnbind(intent)
    }

    /** Which key gesture applies right now depends on both settings and lock state. */
    private fun rebuildKeyGesture() {
        settings = SettingsRepository.get(this).load()
        keyToolActive = keyFilteringToolActive()
        engine.rules = settings.autoLockRules
        engine.relockEnabled = settings.relockSameApp
        handler.removeCallbacks(tick)
        val locked = LockController.isLocked
        applyServiceFlags(locked)
        val parts = buildList<UnlockGesture> {
            if (GestureType.VOLUME_SEQUENCE in settings.gestures) {
                add(VolumeSequenceGesture(settings.volumePattern, settings.volumeRepeats, ::onKeyGestureEvent))
            }
        }
        keyGesture = when (parts.size) {
            0 -> null
            1 -> parts[0]
            else -> com.gbhall.childlock.gesture.CompositeGesture(parts)
        }
    }

    /**
     * Base flags always; touch-exploration + multi-finger only while locked with a
     * volume gesture (blocks one-finger home/back swipes) and the device lock
     * screen is not in front; content-change events and view ids only while
     * skip-ad tapping can actually run; touch-start events only while locked,
     * for the shield's hint.
     */
    private fun applyServiceFlags(locked: Boolean) {
        val extra = if (otherScreenReaderActive()) {
            0 // TalkBack and friends own explore-by-touch; competing breaks both.
        } else {
            GuardPolicy.gestureBlockFlags(locked && !onDeviceLockScreen(), settings.blockGestures, settings.hasVolumeGesture, Build.VERSION.SDK_INT)
        }
        val wanted = BASE_FLAGS or extra or (if (skipAdsActive()) AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS else 0)
        val events = MANIFEST_EVENTS or
            (if (skipAdsActive()) AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED else 0) or
            (if (locked) AccessibilityEvent.TYPE_TOUCH_INTERACTION_START or AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED else 0)
        if (wanted == requestedFlags && events == requestedEvents) return
        // Mutate the info the system granted us where we can: it carries the manifest's
        // settings, and only the handful of properties in MUTABLE_FLAGS are ours to change.
        val info = serviceInfo ?: AccessibilityServiceInfo().apply {
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 50
        }
        info.eventTypes = events
        info.flags = (info.flags and MUTABLE_FLAGS.inv()) or wanted
        serviceInfo = info
        // Only record what actually took effect.
        requestedFlags = wanted
        requestedEvents = events
    }

    /** When the last three-finger triple tap landed, or null if none is waiting for its partner. */
    private var lastTripleTapMs: Long? = null

    /**
     * With multi-finger gestures on, a three-finger triple tap is the touch
     * fallback to unlock. It has to happen twice within [TRIPLE_TAP_REPEAT_MS]:
     * one is within reach of a small hand mashing the screen, two in a row
     * is not, and a parent who knows the trick does it without thinking.
     */
    override fun onGesture(gestureEvent: AccessibilityGestureEvent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            gestureEvent.gestureId == GESTURE_3_FINGER_TRIPLE_TAP &&
            LockController.isLocked &&
            settings.blockGestures && settings.hasVolumeGesture && // the one mode whose hint names it
            !otherScreenReaderActive()
        ) {
            val now = SystemClock.uptimeMillis()
            val first = lastTripleTapMs
            if (first != null && now - first <= TRIPLE_TAP_REPEAT_MS) {
                lastTripleTapMs = null
                LockController.unlock(UnlockReason.FALLBACK)
            } else {
                lastTripleTapMs = now
            }
            return true
        }
        return false
    }

    private fun onKeyGestureEvent(event: GestureEvent) {
        if (event != GestureEvent.Unlocked) return
        val stateAtPress = LockController.state
        handler.post { toggleLock(stateAtPress) }
    }

    private fun toggleLock(stateAtPress: LockState) {
        when (stateAtPress) {
            is LockState.Locked -> LockController.unlock()
            is LockState.Arming -> LockController.unlock() // the pattern during a countdown cancels it
            LockState.Unlocked -> {
                if (!FeatureGate.isUnlocked(this)) {
                    Toast.makeText(this, R.string.toast_trial_over, Toast.LENGTH_SHORT).show()
                } else if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, R.string.toast_no_overlay_permission, Toast.LENGTH_SHORT).show()
                } else if (!LockController.requestLock(this, ForegroundTracker.current, 0)) {
                    Toast.makeText(this, R.string.toast_lock_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // ---- events -------------------------------------------------------------

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
            // Explore-by-touch keeps this touch from the shield; show the hint for it.
            LockController.touchedWhileLocked()
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            onNotification(event)
            return
        }
        val pkg = event.packageName?.toString()
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> if (pkg != null) onWindowChanged(pkg)
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> if (pkg != null) onContentChanged(pkg)
        }
        val locked = LockController.state as? LockState.Locked ?: return
        if (keyguardLocked()) return // the device lock screen is the user's, not ours
        // Window changes are the only events worth this cost; content churn is not.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        if (settings.blockShade && isShadeOpen()) {
            dismissShade()
            return
        }
        if (settings.relaunchApp) maybeRelaunch(locked.protectedPackage)
    }

    /**
     * A call ringing in an app (WhatsApp and the like) ends the lock, as a phone
     * call does: with swipes blocked, the Answer button cannot be pressed. Only
     * the notification's category and call type are looked at, never its text.
     */
    private fun onNotification(event: AccessibilityEvent) {
        if (!LockController.isLocked) return
        val n = event.parcelableData as? Notification ?: return
        val callType = n.extras?.getInt(Notification.EXTRA_CALL_TYPE, 0) ?: 0
        val inAppCall = try {
            getSystemService(android.media.AudioManager::class.java)?.mode == android.media.AudioManager.MODE_IN_COMMUNICATION
        } catch (e: Exception) {
            false
        }
        if (GuardPolicy.isIncomingCall(n.category, callType, n.fullScreenIntent != null, inAppCall)) {
            Log.i(TAG, "A call is ringing in ${event.packageName}; unlocking so it can be answered")
            LockController.unlock(UnlockReason.CALL)
        }
    }

    /** Only real apps and the home screen count as "the user moved"; dialogs, keyboards and SystemUI do not. */
    private fun onWindowChanged(pkg: String) {
        // Locking from inside Child Lock goes back to the last app, as its button does.
        if (pkg == packageName) ForegroundTracker.homeInFront = false
        if (isIgnoredForeground(pkg)) return
        val app = isLaunchable(pkg)
        val home = isHome(pkg)
        if (!app && !home) return // a system dialog or a transient window over the app
        ForegroundTracker.homeInFront = home
        // Settings and system dialogs are never the app to hand over.
        if (!home && GuardPolicy.canBeProtected(pkg)) ForegroundTracker.lastApp = pkg
        engine.onForeground(pkg)
        ensureAutoLockTicking()
    }

    // ---- skip ads -------------------------------------------------------------

    private var lastScanMs = 0L
    private var lastClickMs = 0L
    private val clickTimes = ArrayDeque<Long>()
    private var scanFailures = 0

    private fun skipAdsActive(): Boolean {
        if (!SkipAdFeature.AVAILABLE) return false
        val locked = LockController.state as? LockState.Locked ?: return false
        val pkg = locked.protectedPackage ?: return false
        return settings.skipAds && SkipAdFeature.isSupported(pkg) && scanFailures < 3
    }

    private fun onContentChanged(pkg: String) {
        if (!skipAdsActive()) return
        val locked = LockController.state as? LockState.Locked ?: return
        if (pkg != locked.protectedPackage) return
        val now = SystemClock.uptimeMillis()
        if (now - lastScanMs < SCAN_MS || now - lastClickMs < CLICK_COOLDOWN_MS) return
        while (clickTimes.isNotEmpty() && now - clickTimes.first() > 60_000) clickTimes.removeFirst()
        if (clickTimes.size >= MAX_CLICKS_PER_MINUTE) return
        lastScanMs = now
        try {
            val root = rootInActiveWindow ?: return
            if (root.packageName?.toString() != pkg) return
            val bounds = windowBounds()
            if (SkipAdFeature.clickSkip(root, pkg, bounds.width(), bounds.height())) {
                lastClickMs = now
                clickTimes.addLast(now)
            }
            scanFailures = 0
        } catch (e: Exception) {
            scanFailures++
            Log.w(TAG, "Skip-ad scan failed", e)
        }
    }

    // ---- keys -----------------------------------------------------------------

    /**
     * Must answer fast: the system gives us 500 ms, then treats the key as not
     * consumed. So no heavy work happens here; gesture results are posted.
     * Only presses (and their auto-repeats) are ever consumed; a release always
     * passes through, otherwise the input dispatcher believes the key is held.
     */
    public override fun onKeyEvent(event: KeyEvent): Boolean {
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> HardwareKey.VOLUME_UP
            KeyEvent.KEYCODE_VOLUME_DOWN -> HardwareKey.VOLUME_DOWN
            KeyEvent.KEYCODE_BACK -> HardwareKey.BACK
            else -> return false
        }
        val down = event.action == KeyEvent.ACTION_DOWN
        // On the device lock screen the keys belong to the user (alarms, the PIN pad).
        if (keyguardLocked()) return false
        if (down && event.repeatCount > 0) return event.keyCode in consumedKeys
        keyGesture?.let { g ->
            g.onKey(key, down, event.eventTime)
            handler.removeCallbacks(tick)
            if (g.wantsTicks) handler.postDelayed(tick, TICK_MS)
        }
        if (!down) {
            consumedKeys.remove(event.keyCode)
            return false
        }
        val consume = LockController.isLocked && GuardPolicy.consumeKey(key, settings.blockKeys, chordActive = keyGesture != null)
        if (consume) consumedKeys.add(event.keyCode) else consumedKeys.remove(event.keyCode)
        return consume
    }

    override fun onInterrupt() = Unit

    // ---- signals ----------------------------------------------------------------

    private fun startCameraTracking() {
        if (cameraCallback != null) return
        val cm = getSystemService(android.hardware.camera2.CameraManager::class.java) ?: return
        val cb = object : android.hardware.camera2.CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) { camerasInUse.remove(cameraId) }
            override fun onCameraUnavailable(cameraId: String) { camerasInUse.add(cameraId) }
        }
        try {
            cm.registerAvailabilityCallback(cb, handler)
            cameraCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "Camera availability not tracked", e)
        }
    }

    private fun stopCameraTracking() {
        val cb = cameraCallback ?: return
        cameraCallback = null
        try {
            getSystemService(android.hardware.camera2.CameraManager::class.java)?.unregisterAvailabilityCallback(cb)
        } catch (e: Exception) {
            Log.w(TAG, "Camera callback already gone", e)
        }
        camerasInUse.clear()
    }

    /**
     * The window's own bounds. A Service's displayMetrics is wrong in split
     * screen and on foldables, so the window metrics come first; an empty
     * answer would make the shade and the status bar undetectable, so it is
     * never trusted.
     */
    private fun windowBounds(): android.graphics.Rect {
        val fromMetrics = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Rect(getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds)
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
        if (fromMetrics != null && !fromMetrics.isEmpty) return fromMetrics
        val dm = resources.displayMetrics
        return android.graphics.Rect(0, 0, dm.widthPixels, dm.heightPixels)
    }

    private fun keyguardLocked(): Boolean =
        try {
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        } catch (e: Exception) {
            false
        }

    /**
     * Another enabled accessibility tool is filtering key events. Switch Access
     * commonly maps physical switches to the volume keys, so consuming them
     * would take away the person's only means of operating the phone.
     */
    internal fun keyFilteringToolActive(): Boolean =
        try {
            val am = getSystemService(android.view.accessibility.AccessibilityManager::class.java)
            val mine = packageName
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any {
                    it.resolveInfo?.serviceInfo?.packageName != mine &&
                        (it.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0
                } == true
        } catch (e: Exception) {
            false
        }

    /**
     * True when some *other* tool is already exploring by touch. Once we ask for
     * touch exploration ourselves the system reports it as on, so asking the
     * question naively makes us stand down from our own request a moment after
     * making it, and the flags flip back and forth for as long as the lock lasts.
     */
    internal fun otherScreenReaderActive(): Boolean {
        val on = try {
            getSystemService(android.view.accessibility.AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
        } catch (e: Exception) {
            return false
        }
        return on && (requestedFlags and GuardPolicy.FLAG_TOUCH_EXPLORATION) == 0
    }

    private fun audioMode(): Int =
        try { getSystemService(android.media.AudioManager::class.java)?.mode ?: 0 } catch (e: Exception) { 0 }

    private fun mediaPlaying(): Boolean =
        try { getSystemService(android.media.AudioManager::class.java)?.isMusicActive == true } catch (e: Exception) { false }

    private fun statusBarVisible(): Boolean {
        val screenHeight = windowBounds().height()
        val bounds = android.graphics.Rect()
        return try {
            windows.any { w ->
                w.getBoundsInScreen(bounds)
                GuardPolicy.isStatusBarWindow(w.type == AccessibilityWindowInfo.TYPE_SYSTEM, bounds.top, bounds.height(), screenHeight)
            }
        } catch (e: Exception) {
            true
        }
    }

    private var imePackages: Set<String> = emptySet()
    private var imeCheckedMs = 0L

    private fun imePackages(): Set<String> {
        val now = SystemClock.uptimeMillis()
        if (now - imeCheckedMs > 60_000) {
            imeCheckedMs = now
            imePackages = try {
                getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    ?.enabledInputMethodList?.map { it.packageName }?.toSet() ?: emptySet()
            } catch (e: Exception) {
                emptySet()
            }
        }
        return imePackages
    }

    private var homePackagesCache: Set<String>? = null
    private var homeCheckedMs = 0L

    private val homePackages: Set<String>
        get() {
            val now = SystemClock.uptimeMillis()
            val cached = homePackagesCache
            if (cached != null && now - homeCheckedMs < CACHE_MS) return cached
            homeCheckedMs = now
            return loadHomePackages().also { homePackagesCache = it }
        }

    private fun loadHomePackages(): Set<String> {
        try {
            @Suppress("DEPRECATION")
            return packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                .map { it.activityInfo.packageName }.toSet()
        } catch (e: Exception) {
            return emptySet()
        }
    }

    private fun isHome(pkg: String) = pkg in homePackages

    private fun isIgnoredForeground(pkg: String): Boolean =
        pkg == packageName || pkg == GuardPolicy.SYSTEM_UI || pkg in imePackages()

    private fun isLaunchable(pkg: String): Boolean {
        // Bounded so a long session cannot grow it without limit, and cheap to rebuild.
        if (launchable.size > MAX_CACHED_PACKAGES) launchable.clear()
        return launchable.getOrPut(pkg) { packageManager.getLaunchIntentForPackage(pkg) != null }
    }

    /**
     * What is on screen right now, read from the windows themselves rather than
     * remembered from events. The app windows are looked at from the front
     * (the focused one first, for split screen). Dialogs, keyboards and other
     * windows that are not an app in their own right are looked through to the
     * app beneath; a picture-in-picture video floating over something else is
     * not what is in front.
     */
    internal fun inFront(): ForegroundTracker.Front {
        val candidates = try {
            windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !it.isInPictureInPictureMode }
                .sortedWith(compareByDescending<AccessibilityWindowInfo> { it.isFocused }.thenByDescending { it.layer })
        } catch (e: Exception) {
            return ForegroundTracker.Front.Unknown
        }
        for (w in candidates) {
            val pkg = (try { w.root?.packageName?.toString() } catch (e: Exception) { null }) ?: continue
            if (pkg == packageName) return ForegroundTracker.Front.Other
            if (pkg == GuardPolicy.SYSTEM_UI || pkg in imePackages()) continue
            if (isHome(pkg)) return ForegroundTracker.Front.Home
            if (!isLaunchable(pkg)) continue
            return if (GuardPolicy.canBeProtected(pkg)) ForegroundTracker.Front.App(pkg) else ForegroundTracker.Front.Other
        }
        return ForegroundTracker.Front.Unknown
    }

    private fun isShadeOpen(): Boolean {
        val screenHeight = windowBounds().height()
        val bounds = android.graphics.Rect()
        for (w in windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            w.getBoundsInScreen(bounds)
            if (!GuardPolicy.isShadeWindow(true, bounds.height(), screenHeight, GuardPolicy.SYSTEM_UI)) continue
            val pkg = w.root?.packageName?.toString()
            if (GuardPolicy.isShadeWindow(true, bounds.height(), screenHeight, pkg)) return true
        }
        return false
    }

    /**
     * Every time, for as long as the lock lasts. An earlier version gave up
     * after a few pull-downs so a parent could reach the notification's Unlock
     * button, and that gave a child a panel that stayed open. The button is
     * reachable exactly when this service is not running to close the panel,
     * which is the one case a parent needs it.
     */
    private fun dismissShade() {
        val now = SystemClock.uptimeMillis()
        if (now - lastShadeDismissMs < GuardPolicy.SHADE_DISMISS_DEBOUNCE_MS) return
        lastShadeDismissMs = now
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun maybeRelaunch(protectedPackage: String?) {
        if (protectedPackage == null) return
        val now = SystemClock.uptimeMillis()
        val foreground = rootInActiveWindow?.packageName?.toString()
        // A keyboard is part of whatever app it is typing into, never somewhere the child went.
        if (foreground != null && foreground in imePackages()) return
        val decision = GuardPolicy.relaunchDecision(
            protectedPackage = protectedPackage,
            foregroundPackage = foreground,
            selfPackage = packageName,
            dialerPackage = defaultDialer(),
            keyguardLocked = getSystemService(KeyguardManager::class.java).isKeyguardLocked,
            nowMs = now,
            lastRelaunchMs = lastRelaunchMs,
        )
        if (decision !is GuardPolicy.RelaunchDecision.Relaunch) return
        lastRelaunchMs = now
        val intent = packageManager.getLaunchIntentForPackage(protectedPackage) ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Relaunch of $protectedPackage failed", e)
        }
    }

    private fun defaultDialer(): String? =
        try { getSystemService(TelecomManager::class.java)?.defaultDialerPackage } catch (e: Exception) { null }

    companion object {
        private const val TAG = "GuardService"
        private const val TICK_MS = 33L
        private const val WATCH_MS = 1000L
        /** The second three-finger triple tap must land within this of the first. */
        const val TRIPLE_TAP_REPEAT_MS = 3000L
        private const val CACHE_MS = 5 * 60 * 1000L
        private const val MAX_CACHED_PACKAGES = 200
        private const val SCAN_MS = 500L
        private const val CLICK_COOLDOWN_MS = 3000L
        private const val MAX_CLICKS_PER_MINUTE = 6
        /** Event types the manifest already declares, so requesting them is a no-op. */
        private const val MANIFEST_EVENTS =
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED

        /** The only flags we ever add or remove at runtime; everything else stays as granted. */
        private const val MUTABLE_FLAGS =
            GuardPolicy.FLAG_TOUCH_EXPLORATION or GuardPolicy.FLAG_MULTI_FINGER or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS

        private const val BASE_FLAGS =
            AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS

        @Volatile
        var isConnected: Boolean = false
            internal set // internal, not private, so tests can stand in for a running helper

        /** Set while the helper is running, so the UI can pre-flight a lock. */
        @Volatile
        var keyToolActive: Boolean = false
            private set

        private fun component(context: Context) = ComponentName(context, GuardAccessibilityService::class.java)

        /** True when Android's floating accessibility button is pointed at this service. */
        fun isShortcutButtonOn(context: Context): Boolean {
            val flat = component(context).flattenToString()
            val targets = Settings.Secure.getString(context.contentResolver, "accessibility_button_targets") ?: return false
            return targets.split(':').any { it.equals(flat, ignoreCase = true) }
        }

        /** Opens accessibility settings scrolled to (and highlighting) this service where the OS supports it. */
        fun settingsIntent(context: Context): Intent {
            val flat = component(context).flattenToString()
            return Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                putExtra(EXTRA_FRAGMENT_ARG_KEY, flat)
                putExtra(EXTRA_SHOW_FRAGMENT_ARGS, android.os.Bundle().apply { putString(EXTRA_FRAGMENT_ARG_KEY, flat) })
            }
        }

        private const val EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
        private const val EXTRA_SHOW_FRAGMENT_ARGS = ":settings:show_fragment_args"

        /** True when the user has enabled this service in accessibility settings. */
        fun isEnabled(context: Context): Boolean {
            val expected = component(context).flattenToString()
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
