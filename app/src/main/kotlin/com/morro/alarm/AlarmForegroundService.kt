package com.morro.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * Pure decision helper for swipe-from-Recents ring recovery.
 *
 * Returns `true` only when a ring is legitimately still in progress ([isRinging]) AND is not
 * already actively ringing on screen ([ringAlreadyActive]).
 */
fun recoveryNeeded(isRinging: Boolean, ringAlreadyActive: Boolean): Boolean =
    isRinging && !ringAlreadyActive

/**
 * Pure decision helper preventing a redelivered intent or stale recovery broadcast from
 * resurrecting the floor watchdog once the gate has been solved or the ring dismissed.
 */
fun shouldStartWatchdogForRing(
    ringId: String,
    releasedRingId: String?,
    isRecovery: Boolean,
    persistedRingActive: Boolean,
): Boolean {
    if (ringId.isBlank()) return false
    if (ringId == releasedRingId) return false
    if (isRecovery && !persistedRingActive) return false
    return true
}

/**
 * AlarmForegroundService: Keeps the alarm process alive during ringing.
 *
 * - Runs with `android:stopWithTask="false"` and returns `START_REDELIVER_INTENT`.
 * - Persists `isAlarmRinging`, immutable `ringId`, and ring-keyed floor synchronously via `commit()`.
 * - Guards `STREAM_ALARM` with a monotonic 500ms floor watchdog (never raises above ring-start floor).
 * - Schedules an idempotent recovery alarm on [onTaskRemoved] if swiped from Recents.
 *
 * Honest reliability limit: this survives a swipe from Recents. It does NOT survive a Force Stop
 * from Android Settings, which cancels every scheduled alarm across the app; [MainActivity]'s
 * launch-time stale-alarm re-arm recovers after a Force Stop.
 */
class AlarmForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "morro_alarm_service"
        const val NOTIFICATION_ID = 1002
        const val TAG = "AlarmForegroundService"
        const val ACTION_STOP_FLOOR_WATCHDOG = "com.morro.alarm.ACTION_STOP_FLOOR_WATCHDOG"
        const val ACTION_RELAUNCH_GATE = "com.morro.alarm.ACTION_RELAUNCH_GATE"
        const val ACTION_GATE_RESUMED = "com.morro.alarm.ACTION_GATE_RESUMED"
        const val EXTRA_ALARM_ID = "com.morro.alarm.EXTRA_ALARM_ID"
        const val EXTRA_IS_RECOVERY = "com.morro.alarm.EXTRA_IS_RECOVERY"

        private const val PREFS_NAME = "morro_prefs"
        private const val KEY_IS_ALARM_RINGING = "is_alarm_ringing"
        private const val KEY_RING_ID = "ring_session_id"
        private const val KEY_WATCHDOG_RELEASED_RING_ID = "watchdog_released_ring_id"
        private const val POLL_INTERVAL_MS = 500L
        private const val LIVENESS_TICK_MS = 600L
        private const val KEY_RELAUNCH_FAILED_COUNT = "relaunch_failed_count"
        private const val KEY_FSI_REVOKED_LATCH_RING_ID = "fsi_revoked_latch_ring_id"
        private const val RELAUNCH_REQUEST_CODE = 2003

        @Volatile
        private var releasedRingIdInProcess: String? = null

        private fun prefs(context: Context): SharedPreferences =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun isPersistedRingActive(context: Context): Boolean =
            prefs(context).getBoolean(KEY_IS_ALARM_RINGING, false)

        fun persistedRingId(context: Context): String? =
            prefs(context).getString(KEY_RING_ID, null)?.takeIf { it.isNotBlank() }

        fun persistedReleasedRingId(context: Context): String? =
            releasedRingIdInProcess ?: prefs(context).getString(KEY_WATCHDOG_RELEASED_RING_ID, null)

        /**
         * Marks the current ring's gate as solved so the volume floor watchdog stops polling
         * immediately and cannot be resurrected by a redelivered intent or stale swipe recovery
         * carrying the same [ringId].
         */
        fun stopFloorWatchdog(context: Context) {
            val activeId = persistedRingId(context)
            if (activeId != null) {
                releasedRingIdInProcess = activeId
                prefs(context).edit()
                    .putString(KEY_WATCHDOG_RELEASED_RING_ID, activeId)
                    .remove(AlarmActivity.KEY_GATE_RESUMED_AT)
                    .remove(AlarmActivity.KEY_GATE_PAUSED_AT)
                    .remove(KEY_RELAUNCH_FAILED_COUNT)
                    .remove(KEY_FSI_REVOKED_LATCH_RING_ID)
                    .commit()
            }
            RingFloorStore(prefs(context)).clear()
            RingStartStore(prefs(context)).clear()
            try {
                context.startService(
                    Intent(context, AlarmForegroundService::class.java).apply {
                        action = ACTION_STOP_FLOOR_WATCHDOG
                        if (activeId != null) putExtra(EXTRA_ALARM_ID, activeId)
                    }
                )
            } catch (_: Exception) {
            }
        }

        /**
         * Requests an immediate gate relaunch (e.g. from [AlarmActivity.onUserLeaveHint])
         * routed through the foreground service's FSI notification path.
         */
        fun requestImmediateRelaunch(context: Context) {
            if (!isPersistedRingActive(context)) return
            val activeId = persistedRingId(context) ?: return
            if (activeId == persistedReleasedRingId(context)) return
            try {
                context.startService(
                    Intent(context, AlarmForegroundService::class.java).apply {
                        action = ACTION_RELAUNCH_GATE
                    }
                )
            } catch (_: Exception) {
            }
        }

        /**
         * Notifies the foreground service that [AlarmActivity.onResume] ran while the ring is
         * still active, resetting any failure count (even at cap) and re-arming gate liveness.
         */
        fun notifyGateResumed(context: Context) {
            if (!isPersistedRingActive(context)) return
            val activeId = persistedRingId(context) ?: return
            if (activeId == persistedReleasedRingId(context)) return
            try {
                context.startService(
                    Intent(context, AlarmForegroundService::class.java).apply {
                        action = ACTION_GATE_RESUMED
                    }
                )
            } catch (_: Exception) {
            }
        }

        /**
         * Clears persisted ring state synchronously (`commit()`), cancels any pending swipe-recovery
         * trigger, and permanently retires the ring's floor watchdog. Called ONLY on legitimate
         * dismiss or snooze.
         */
        fun markRingDismissedOrSnoozed(context: Context) {
            val activeId = persistedRingId(context)
            if (activeId != null) {
                releasedRingIdInProcess = activeId
            }
            AlarmScheduler.cancelRecoveryAlarm(context)
            try {
                val editor = prefs(context).edit()
                    .putBoolean(KEY_IS_ALARM_RINGING, false)
                    .remove(KEY_RING_ID)
                    .remove(AlarmActivity.KEY_GATE_RESUMED_AT)
                    .remove(AlarmActivity.KEY_GATE_PAUSED_AT)
                    .remove(KEY_RELAUNCH_FAILED_COUNT)
                    .remove(KEY_FSI_REVOKED_LATCH_RING_ID)
                if (activeId != null) {
                    editor.putString(KEY_WATCHDOG_RELEASED_RING_ID, activeId)
                }
                editor.commit()
                RingFloorStore(prefs(context)).clear()
                RingStartStore(prefs(context)).clear()
            } catch (_: Exception) {
            }
            try {
                context.startService(
                    Intent(context, AlarmForegroundService::class.java).apply {
                        action = ACTION_STOP_FLOOR_WATCHDOG
                        if (activeId != null) putExtra(EXTRA_ALARM_ID, activeId)
                    }
                )
            } catch (_: Exception) {
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var notification: Notification? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val relaunchMutex = Mutex()
    private var watchdogJob: Job? = null
    private var livenessJob: Job? = null          // gate liveness watchdog
    private var screenReceiver: BroadcastReceiver? = null  // ACTION_SCREEN_ON / _OFF / USER_PRESENT
    private var audioManager: AudioManager? = null
    private var deviceCallback: AudioDeviceCallback? = null

    @Volatile
    private var activeRingId: String? = null

    @Volatile
    private var watchdogBoundRingId: String? = null

    @Volatile
    private var livenessBoundRingId: String? = null

    @Volatile
    private var routeCallbackBoundRingId: String? = null

    @Volatile
    private var screenReceiverBoundRingId: String? = null

    @Volatile
    private var ringFloorVolume: Int = -1

    @Volatile
    private var lastRouteSignature: String = ""

    private fun latchedFsiRevokedRingId(): String? =
        FsiRevokedLatchStore(prefs(this)).latchedRingId()

    private fun latchFsiRevoked(ringId: String) {
        FsiRevokedLatchStore(prefs(this)).latchIfFirst(ringId) {
            MissedAlarmLog.recordFsiRevoked(this, ringId)
        }
    }

    private fun clearFsiRevokedLatch() {
        FsiRevokedLatchStore(prefs(this)).clear()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLock()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_FLOOR_WATCHDOG) {
            val stopRingId = intent.getStringExtra(EXTRA_ALARM_ID)?.takeIf { it.isNotBlank() }
            if (GateLivenessGuard.shouldTeardownOnStopIntent(stopRingId, activeRingId)) {
                cancelFloorWatchdog()
            } else {
                Log.w(
                    TAG,
                    "Ignoring stale ACTION_STOP_FLOOR_WATCHDOG for ringId=$stopRingId while activeRingId=$activeRingId"
                )
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_GATE_RESUMED) {
            val activeId = activeRingId ?: persistedRingId(this)
            if (activeId != null &&
                activeId != persistedReleasedRingId(this) &&
                isPersistedRingActive(this)
            ) {
                val p = prefs(this)
                val resumedAt = p.getLong(AlarmActivity.KEY_GATE_RESUMED_AT, 0L)
                val pausedAt = p.getLong(AlarmActivity.KEY_GATE_PAUSED_AT, 0L)
                val ringStartedAt = RingStartStore(p).captureOrRestore(activeId, SystemClock.elapsedRealtime())
                val prevFailed = p.getInt(KEY_RELAUNCH_FAILED_COUNT, 0)
                if (GateLivenessGuard.shouldResetFailureCount(
                        isRinging = true,
                        resumedAt = resumedAt,
                        pausedAt = pausedAt,
                        ringStartedAt = ringStartedAt,
                        failedAttempts = prevFailed,
                    )
                ) {
                    p.edit().putInt(KEY_RELAUNCH_FAILED_COUNT, 0).commit()
                    Log.i(TAG, "Gate recovered for ringId=$activeId; reset failure counter from $prevFailed to 0")
                }
                if (canUseFullScreenIntentCompat() && latchedFsiRevokedRingId() == activeId) {
                    clearFsiRevokedLatch()
                }
                startLivenessWatchdog(activeId)
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_RELAUNCH_GATE) {
            val activeId = activeRingId ?: persistedRingId(this)
            if (activeId != null &&
                activeId != persistedReleasedRingId(this) &&
                isPersistedRingActive(this)
            ) {
                serviceScope.launch {
                    triggerRelaunchFromEvent(activeId, reason = "onUserLeaveHint")
                }
            }
            return START_NOT_STICKY
        }

        // Promote to foreground immediately so the OS does not kill a re-delivered service.
        val notification = notification ?: buildNotification().also { notification = it }
        val promoted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to startForeground with mediaPlayback type, retrying plainly", e)
            try {
                startForeground(NOTIFICATION_ID, notification)
                true
            } catch (retry: Exception) {
                Log.e(TAG, "Could not promote service to foreground", retry)
                false
            }
        }

        if (!promoted) {
            if (activeRingId == null) {
                cancelFloorWatchdog()
            }
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        val previousPersistedId = persistedRingId(this)
        val wasPersistedActive = isPersistedRingActive(this)

        val isRecovery = intent?.getBooleanExtra(EXTRA_IS_RECOVERY, false) == true
        val incomingRingId = intent?.getStringExtra(EXTRA_ALARM_ID)?.takeIf { it.isNotBlank() }
        val resolvedRingId = when {
            incomingRingId != null -> incomingRingId
            isRecovery -> previousPersistedId.orEmpty()
            else -> UUID.randomUUID().toString()
        }

        if (!shouldStartWatchdogForRing(
                ringId = resolvedRingId,
                releasedRingId = persistedReleasedRingId(this),
                isRecovery = isRecovery,
                persistedRingActive = wasPersistedActive,
            )
        ) {
            if (GateLivenessGuard.shouldTeardownOnRefusal(
                    refusedRingId = resolvedRingId,
                    currentActiveRingId = activeRingId,
                    persistedRingActive = wasPersistedActive,
                    currentPersistedRingId = previousPersistedId,
                    releasedRingId = persistedReleasedRingId(this),
                )
            ) {
                Log.d(TAG, "Refusing retired/dismissed ringId=$resolvedRingId; tearing down watchdogs")
                cancelFloorWatchdog()
                stopSelfResult(startId)
            } else {
                Log.w(
                    TAG,
                    "Ignoring stale refusal for retired ringId=$resolvedRingId while activeRingId=$activeRingId is ringing"
                )
            }
            return START_NOT_STICKY
        }

        val isSameRingContinuation = (resolvedRingId == previousPersistedId)
        activeRingId = resolvedRingId
        // Commit synchronously: a swipe-from-Recents or service restart can happen immediately after.
        val editor = prefs(this).edit()
            .putBoolean(KEY_IS_ALARM_RINGING, true)
            .putString(KEY_RING_ID, resolvedRingId)
        if (!isSameRingContinuation) {
            editor.putInt(KEY_RELAUNCH_FAILED_COUNT, 0)
            editor.remove(KEY_FSI_REVOKED_LATCH_RING_ID)
        }
        editor.commit()

        RingStartStore(prefs(this)).captureOrRestore(resolvedRingId, SystemClock.elapsedRealtime())
        startFloorWatchdogIfNeeded(resolvedRingId)
        startLivenessWatchdog(resolvedRingId)
        // START_REDELIVER_INTENT ensures Android restarts with the original alarm intent & ringId.
        return START_REDELIVER_INTENT
    }

    /**
     * Triggered when the user swipes Morro from Recents.
     *
     * Honest limit: this survives a Recents swipe (arming a 1s recovery trigger on requestCode 1007
     * when `isAlarmRinging` is still true and the ring is not already live on screen). It does NOT
     * survive Force Stop from Settings, which cancels all alarms; MainActivity's launch-time re-arm
     * recovers after Force Stop.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val ringing = isPersistedRingActive(this)
        val ringAlreadyActive =
            (watchdogJob?.isActive == true) && AlarmActivity.isForegroundActive && AlarmSoundPlayer.isPlaying()
        val ringId = persistedRingId(this)
        if (ringId != null &&
            ringId != persistedReleasedRingId(this) &&
            recoveryNeeded(isRinging = ringing, ringAlreadyActive = ringAlreadyActive)
        ) {
            val scheduled = AlarmScheduler.scheduleRecoveryAlarm(this, delayMs = 1_000L, ringId = ringId)
            Log.w(TAG, "Task removed mid-ring (ringId=$ringId); recovery scheduled=$scheduled")
        }
    }

    override fun onDestroy() {
        cancelFloorWatchdog()
        serviceScope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Starts the 500ms monotonic `STREAM_ALARM` floor watchdog if not already running.
     *
     * Note on composition: this watchdog monitors and restores the system `STREAM_ALARM` index
     * (`AudioManager.getStreamVolume` / `setStreamVolume(..., 0)`). [GraceWindow] and
     * [GateSilenceController] attenuate only Morro's `MediaPlayer` gain (`player.setVolume(0.30f)`)
     * without changing the system stream index, so player ducking never triggers a floor restore
     * and the two defenses compose cleanly without fighting.
     *
     * Limitation (per-device awareness): `AudioManager.getStreamVolume(STREAM_ALARM)` only reports
     * the currently active output route. If headphones/Bluetooth connect mid-ring, [AudioDeviceCallback]
     * and route signature checks re-sample the active route's current volume as the new conservative
     * floor rather than forcing a loud speaker level onto a headset.
     */
    private fun startFloorWatchdogIfNeeded(ringId: String) {
        when (GateLivenessGuard.watchdogAction(watchdogBoundRingId, ringId, watchdogJob?.isActive == true)) {
            GateLivenessGuard.WatchdogAction.NOOP -> return
            GateLivenessGuard.WatchdogAction.RESTART -> {
                Log.i(TAG, "Rebinding floor watchdog from $watchdogBoundRingId to $ringId")
                watchdogJob?.cancel()
                watchdogJob = null
                watchdogBoundRingId = null
                unregisterRouteCallback()
            }
            GateLivenessGuard.WatchdogAction.START -> Unit
        }
        val am = audioManager ?: return

        val store = RingFloorStore(prefs(this))
        val currentRoute = AlarmVolumeGuard.outputRouteSignature(am)
        val current = am.getStreamVolume(AudioManager.STREAM_ALARM)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)

        ringFloorVolume = store.captureOrRestore(
            ringId = ringId,
            currentVolume = current,
            maxVolume = max,
            currentRoute = currentRoute,
        )
        lastRouteSignature = currentRoute
        registerRouteCallback(am, ringId)

        watchdogBoundRingId = ringId
        watchdogJob = serviceScope.launch {
            try {
                var nextTickAt = SystemClock.elapsedRealtime() + POLL_INTERVAL_MS
                while (isActive && ringId != persistedReleasedRingId(this@AlarmForegroundService)) {
                    val now = SystemClock.elapsedRealtime()
                    val waitMs = (nextTickAt - now).coerceAtLeast(0L)
                    if (waitMs > 0L) delay(waitMs)
                    if (!isActive || ringId == persistedReleasedRingId(this@AlarmForegroundService)) break

                    enforceFloorOnTick(am, ringId)

                    val after = SystemClock.elapsedRealtime()
                    nextTickAt += POLL_INTERVAL_MS
                    if (nextTickAt <= after) nextTickAt = after + POLL_INTERVAL_MS
                }
            } finally {
                if (routeCallbackBoundRingId == ringId) {
                    unregisterRouteCallback()
                }
                if (watchdogBoundRingId == ringId) {
                    watchdogBoundRingId = null
                }
            }
        }
    }

    private fun handleRouteChanged(am: AudioManager, ringId: String) {
        val newRoute = AlarmVolumeGuard.outputRouteSignature(am)
        val current = am.getStreamVolume(AudioManager.STREAM_ALARM)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val safeFloor = current.coerceIn(0, max)
        ringFloorVolume = safeFloor
        lastRouteSignature = newRoute
        RingFloorStore(prefs(this)).save(ringId, safeFloor, newRoute)
        Log.d(TAG, "Audio route changed; re-sampled conservative alarm floor=$safeFloor/$max")
    }

    private fun enforceFloorOnTick(am: AudioManager, ringId: String) {
        if (ringId == persistedReleasedRingId(this)) return
        val currentRoute = AlarmVolumeGuard.outputRouteSignature(am)
        if (currentRoute != lastRouteSignature) {
            handleRouteChanged(am, ringId)
            return
        }
        val current = am.getStreamVolume(AudioManager.STREAM_ALARM)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val target = floorRestoreTarget(current = current, floor = ringFloorVolume, max = max)
        if (target != null) {
            try {
                am.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Could not restore STREAM_ALARM floor to $target", e)
            }
        }
    }

    private fun registerRouteCallback(am: AudioManager, ringId: String) {
        when (GateLivenessGuard.watchdogAction(routeCallbackBoundRingId, ringId, deviceCallback != null)) {
            GateLivenessGuard.WatchdogAction.NOOP -> return
            GateLivenessGuard.WatchdogAction.RESTART -> unregisterRouteCallback()
            GateLivenessGuard.WatchdogAction.START -> Unit
        }
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (addedDevices.any { it.isSink } && ringId != persistedReleasedRingId(this@AlarmForegroundService)) {
                    handleRouteChanged(am, ringId)
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (removedDevices.any { it.isSink } && ringId != persistedReleasedRingId(this@AlarmForegroundService)) {
                    handleRouteChanged(am, ringId)
                }
            }
        }
        deviceCallback = callback
        routeCallbackBoundRingId = ringId
        am.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
    }

    private fun unregisterRouteCallback() {
        val cb = deviceCallback ?: run {
            routeCallbackBoundRingId = null
            return
        }
        deviceCallback = null
        routeCallbackBoundRingId = null
        try {
            audioManager?.unregisterAudioDeviceCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun cancelFloorWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
        watchdogBoundRingId = null
        unregisterRouteCallback()
        ringFloorVolume = -1
        activeRingId = null
        // RingFloorStore, RingStartStore, and FsiRevokedLatchStore are ring-keyed and cleared
        // only when the ring is actually retired (stopFloorWatchdog / markRingDismissedOrSnoozed),
        // so generic teardown + redelivery for the same ring preserves the original floor, start
        // timestamp, and FSI-revoked latch.
        cancelLivenessWatchdog()
    }

    // ── Gate liveness watchdog ────────────────────────────────────────────────────────────────────
    //
    // The invariant: while the persisted ring flag is true a gate must be on screen. If the gate
    // has been absent for > LIVENESS_THRESHOLD_MS we re-post the FSI notification (the sanctioned
    // Android 10+ path that lets the system surface AlarmActivity from the background). A bare
    // startActivity() is added as a best-effort second path; on many API 28- devices it succeeds.
    //
    // Only an advancing KEY_GATE_RESUMED_AT heartbeat counts as relaunch success. Failure counts
    // reset to 0 on verified recovery (including at cap) and re-arm the defense.

    private fun canUseFullScreenIntentCompat(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nm?.canUseFullScreenIntent() ?: true
        } else {
            true
        }
    }

    private fun startLivenessWatchdog(ringId: String) {
        if (GateLivenessGuard.isFsiRelaunchSuppressed(
                canUseFsi = canUseFullScreenIntentCompat(),
                latchedRevokedRingId = latchedFsiRevokedRingId(),
                ringId = ringId,
            )
        ) {
            if (!canUseFullScreenIntentCompat()) {
                latchFsiRevoked(ringId)
            }
            cancelLivenessWatchdog()
            return
        }
        when (GateLivenessGuard.watchdogAction(livenessBoundRingId, ringId, livenessJob?.isActive == true)) {
            GateLivenessGuard.WatchdogAction.NOOP -> {
                registerScreenReceiver(ringId)
                return
            }
            GateLivenessGuard.WatchdogAction.RESTART -> {
                Log.i(TAG, "Rebinding liveness watchdog from $livenessBoundRingId to $ringId")
                cancelLivenessWatchdog()
            }
            GateLivenessGuard.WatchdogAction.START -> Unit
        }
        val p = prefs(this)
        val ringStartedAt = RingStartStore(p).captureOrRestore(ringId, SystemClock.elapsedRealtime())
        registerScreenReceiver(ringId)
        livenessBoundRingId = ringId
        livenessJob = serviceScope.launch {
            try {
                var nextTickAt = SystemClock.elapsedRealtime() + LIVENESS_TICK_MS
                while (isActive && ringId != persistedReleasedRingId(this@AlarmForegroundService)) {
                    val now = SystemClock.elapsedRealtime()
                    val waitMs = (nextTickAt - now).coerceAtLeast(0L)
                    if (waitMs > 0L) delay(waitMs)
                    if (!isActive || ringId == persistedReleasedRingId(this@AlarmForegroundService)) break

                    val isRinging = isPersistedRingActive(this@AlarmForegroundService)
                    if (!isRinging) break

                    if (GateLivenessGuard.isFsiRelaunchSuppressed(
                            canUseFsi = canUseFullScreenIntentCompat(),
                            latchedRevokedRingId = latchedFsiRevokedRingId(),
                            ringId = ringId,
                        )
                    ) {
                        if (!canUseFullScreenIntentCompat()) {
                            latchFsiRevoked(ringId)
                        }
                        Log.e(
                            TAG,
                            "Full-screen intent permission revoked for ringId=$ringId; pausing inert relaunch loop (audio & notification continue)."
                        )
                        break
                    }

                    val resumedAt = p.getLong(AlarmActivity.KEY_GATE_RESUMED_AT, 0L)
                    val pausedAt = p.getLong(AlarmActivity.KEY_GATE_PAUSED_AT, 0L)
                    var failedAttempts = p.getInt(KEY_RELAUNCH_FAILED_COUNT, 0)

                    // Reset unconditionally when the gate has verifiably resumed for this ring
                    // (including if the loop was previously at cap and later recovered).
                    if (GateLivenessGuard.shouldResetFailureCount(
                            isRinging = isRinging,
                            resumedAt = resumedAt,
                            pausedAt = pausedAt,
                            ringStartedAt = ringStartedAt,
                            failedAttempts = failedAttempts,
                        )
                    ) {
                        p.edit().putInt(KEY_RELAUNCH_FAILED_COUNT, 0).commit()
                        failedAttempts = 0
                    }

                    val checkNow = SystemClock.elapsedRealtime()
                    val needed = GateLivenessGuard.relaunchNeeded(
                        isRinging = isRinging,
                        resumedAt = resumedAt,
                        pausedAt = pausedAt,
                        now = checkNow,
                        failedAttempts = failedAttempts,
                        ringStartedAt = ringStartedAt,
                    )

                    if (needed) {
                        val outcome = performGateRelaunch(ringId, reason = "liveness_watchdog")
                        val updatedFailed = p.getInt(KEY_RELAUNCH_FAILED_COUNT, 0)
                        val canUseFsi = canUseFullScreenIntentCompat()
                        val latchedRingId = latchedFsiRevokedRingId()
                        if (GateLivenessGuard.shouldTeardownAfterRelaunch(
                                outcome = outcome,
                                canUseFsi = canUseFsi,
                                latchedRevokedRingId = latchedRingId,
                                ringId = ringId,
                                failedAttempts = updatedFailed,
                            )
                        ) {
                            if (GateLivenessGuard.capReached(updatedFailed)) {
                                Log.e(
                                    TAG,
                                    "Liveness cap (${GateLivenessGuard.MAX_RELAUNCH_ATTEMPTS}) reached for ringId=$ringId; pausing loop until gate resumes (audio & notification continue)."
                                )
                            } else {
                                Log.e(
                                    TAG,
                                    "Full-screen intent permission revoked for ringId=$ringId; pausing inert relaunch loop (audio & notification continue)."
                                )
                            }
                            break
                        }
                    }

                    val after = SystemClock.elapsedRealtime()
                    nextTickAt += LIVENESS_TICK_MS
                    if (nextTickAt <= after) nextTickAt = after + LIVENESS_TICK_MS
                }
            } finally {
                if (screenReceiverBoundRingId == ringId) {
                    unregisterScreenReceiver()
                }
                if (livenessBoundRingId == ringId) {
                    livenessBoundRingId = null
                }
            }
        }
    }

    private suspend fun triggerRelaunchFromEvent(ringId: String, reason: String) {
        if (ringId == persistedReleasedRingId(this) || !isPersistedRingActive(this)) return
        val p = prefs(this)
        if (GateLivenessGuard.isFsiRelaunchSuppressed(
                canUseFsi = canUseFullScreenIntentCompat(),
                latchedRevokedRingId = latchedFsiRevokedRingId(),
                ringId = ringId,
            )
        ) {
            if (!canUseFullScreenIntentCompat()) {
                latchFsiRevoked(ringId)
            }
            cancelLivenessWatchdog()
            return
        }
        if (GateLivenessGuard.capReached(p.getInt(KEY_RELAUNCH_FAILED_COUNT, 0))) return
        val outcome = performGateRelaunch(ringId, reason = reason)
        if (GateLivenessGuard.shouldTeardownAfterRelaunch(
                outcome = outcome,
                canUseFsi = canUseFullScreenIntentCompat(),
                latchedRevokedRingId = latchedFsiRevokedRingId(),
                ringId = ringId,
                failedAttempts = p.getInt(KEY_RELAUNCH_FAILED_COUNT, 0),
            )
        ) {
            cancelLivenessWatchdog()
        }
    }

    /**
     * Enforces the gate liveness invariant using the sanctioned Android 10+ path FIRST and
     * verifies the outcome solely from [AlarmActivity.KEY_GATE_RESUMED_AT] advancing after one
     * liveness tick:
     *  - Confirmed resume -> resets failure count to 0 and returns `true`.
     *  - Unchanged heartbeat -> increments failure count (unless `!canUseFsi`, which is recorded
     *    directly to [MissedAlarmLog] and latched once per ring rather than spamming notifications
     *    or counting inert attempts) and returns `false`.
     *  - Coalesced (`relaunchMutex` already held) -> returns `null` so callers skip accounting
     *    and teardown.
     */
    private suspend fun performGateRelaunch(ringId: String, reason: String): Boolean? {
        return GateLivenessGuard.tryRunCoalesced(
            mutex = relaunchMutex,
            onCoalesced = {
                Log.d(TAG, "Relaunch already in flight for ringId=$ringId; coalescing ($reason)")
            },
        ) {
            if (ringId == persistedReleasedRingId(this) || !isPersistedRingActive(this)) {
                return@tryRunCoalesced true
            }
            val p = prefs(this)
            val prevFailed = p.getInt(KEY_RELAUNCH_FAILED_COUNT, 0)
            if (GateLivenessGuard.capReached(prevFailed)) {
                return@tryRunCoalesced false
            }

            val canUseFsi = canUseFullScreenIntentCompat()
            if (GateLivenessGuard.isFsiRelaunchSuppressed(canUseFsi, latchedFsiRevokedRingId(), ringId)) {
                if (!canUseFsi) {
                    latchFsiRevoked(ringId)
                }
                Log.e(
                    TAG,
                    "Gate relaunch ($reason) suppressed for ringId=$ringId: FSI revoked (keeping ongoing foreground notification; not re-posting or incrementing counter)"
                )
                return@tryRunCoalesced false
            }

            val resumedAtBefore = p.getLong(AlarmActivity.KEY_GATE_RESUMED_AT, 0L)
            val fsiPosted = tryPostFsiNotification(RELAUNCH_REQUEST_CODE)
            val bareActivityStarted = tryBareStartActivity()

            // Wait one liveness tick before judging whether AlarmActivity actually resumed.
            delay(LIVENESS_TICK_MS)

            if (ringId == persistedReleasedRingId(this) || !isPersistedRingActive(this)) {
                return@tryRunCoalesced true
            }

            val resumedAtAfter = p.getLong(AlarmActivity.KEY_GATE_RESUMED_AT, 0L)
            val succeeded = GateLivenessGuard.didRelaunchSucceed(resumedAtBefore, resumedAtAfter)

            val canUseFsiAfter = canUseFullScreenIntentCompat()
            if (canUseFsiAfter || succeeded) {
                val nextFailed = GateLivenessGuard.nextFailureCount(prevFailed, succeeded)
                p.edit().putInt(KEY_RELAUNCH_FAILED_COUNT, nextFailed).commit()
                if (!succeeded && GateLivenessGuard.capReached(nextFailed)) {
                    MissedAlarmLog.recordRelaunchCapReached(this, ringId)
                }
                Log.w(
                    TAG,
                    "Gate relaunch ($reason) ringId=$ringId succeeded=$succeeded " +
                        "resumedBefore=$resumedAtBefore resumedAfter=$resumedAtAfter " +
                        "failedCount=$nextFailed/${GateLivenessGuard.MAX_RELAUNCH_ATTEMPTS} " +
                        "fsiPosted=$fsiPosted canUseFsi=$canUseFsiAfter bareActivityStarted=$bareActivityStarted"
                )
            } else {
                latchFsiRevoked(ringId)
                Log.e(
                    TAG,
                    "Gate relaunch ($reason) ringId=$ringId succeeded=false canUseFsi=false " +
                        "(recorded to MissedAlarmLog and latched; not counting inert attempts) " +
                        "resumedBefore=$resumedAtBefore resumedAfter=$resumedAtAfter " +
                        "fsiPosted=$fsiPosted bareActivityStarted=$bareActivityStarted"
                )
            }

            succeeded
        }
    }

    /** Re-posts the full-screen-intent notification — the sanctioned background path on API 29+. */
    private fun tryPostFsiNotification(requestCode: Int = RELAUNCH_REQUEST_CODE): Boolean {
        return try {
            val builtNotification = buildNotification(requestCode = requestCode)
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, builtNotification)
            true
        } catch (e: Exception) {
            Log.w(TAG, "FSI re-post failed", e)
            false
        }
    }

    /** Best-effort bare startActivity; silently blocked on API 29+ background, may succeed on 26-28. */
    private fun tryBareStartActivity(): Boolean {
        return try {
            val intent = Intent(this, AlarmActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
            true
        } catch (e: Exception) {
            Log.d(TAG, "Bare startActivity blocked (expected on API 29+): ${e.message}")
            false
        }
    }

    private fun registerScreenReceiver(ringId: String) {
        if (GateLivenessGuard.isFsiRelaunchSuppressed(
                canUseFsi = canUseFullScreenIntentCompat(),
                latchedRevokedRingId = latchedFsiRevokedRingId(),
                ringId = ringId,
            )
        ) {
            if (!canUseFullScreenIntentCompat()) {
                latchFsiRevoked(ringId)
            }
            unregisterScreenReceiver()
            return
        }
        when (GateLivenessGuard.watchdogAction(screenReceiverBoundRingId, ringId, screenReceiver != null)) {
            GateLivenessGuard.WatchdogAction.NOOP -> return
            GateLivenessGuard.WatchdogAction.RESTART -> unregisterScreenReceiver()
            GateLivenessGuard.WatchdogAction.START -> Unit
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                val p = prefs(this@AlarmForegroundService)
                if (GateLivenessGuard.isFsiRelaunchSuppressed(
                        canUseFsi = canUseFullScreenIntentCompat(),
                        latchedRevokedRingId = latchedFsiRevokedRingId(),
                        ringId = ringId,
                    )
                ) {
                    if (!canUseFullScreenIntentCompat()) {
                        latchFsiRevoked(ringId)
                    }
                    cancelLivenessWatchdog()
                    return
                }
                val activeAndNotCapped =
                    ringId != persistedReleasedRingId(this@AlarmForegroundService) &&
                        isPersistedRingActive(this@AlarmForegroundService) &&
                        !GateLivenessGuard.capReached(p.getInt(KEY_RELAUNCH_FAILED_COUNT, 0))
                if (!activeAndNotCapped) return

                when (action) {
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                        if (!AlarmActivity.isForegroundActive) {
                            serviceScope.launch {
                                triggerRelaunchFromEvent(ringId, reason = "screen_$action")
                            }
                        }
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        // Re-assert the gate immediately when the screen is locked during an active ring.
                        serviceScope.launch {
                            triggerRelaunchFromEvent(ringId, reason = "screen_ACTION_SCREEN_OFF")
                        }
                    }
                }
            }
        }
        screenReceiver = receiver
        screenReceiverBoundRingId = ringId
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not register screen receiver", e)
            screenReceiver = null
            screenReceiverBoundRingId = null
        }
    }

    private fun unregisterScreenReceiver() {
        val r = screenReceiver ?: run {
            screenReceiverBoundRingId = null
            return
        }
        screenReceiver = null
        screenReceiverBoundRingId = null
        try { unregisterReceiver(r) } catch (_: Exception) {}
    }

    private fun cancelLivenessWatchdog() {
        livenessJob?.cancel()
        livenessJob = null
        livenessBoundRingId = null
        unregisterScreenReceiver()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Alarm Service",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                // Intentionally omit setBypassDnd(true): Android ignores it without
                // ACCESS_NOTIFICATION_POLICY (which Morro never requests). Alarm playback carries
                // its own DND exemption via AudioAttributes.USAGE_ALARM (STREAM_ALARM); see WakeUpCheck.
                description = "Keeps the alarm alive during ringing"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(requestCode: Int = 2002): Notification {
        val fullScreenIntent = Intent(this, AlarmActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            this,
            requestCode,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Morro Alarm")
            .setContentText("Alarm is active")
            .setSmallIcon(R.drawable.ic_morro_notification)
            .setWhen(System.currentTimeMillis())
            .setContentIntent(fullScreenPendingIntent)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .build()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "morro:alarm_wakelock"
        ).apply {
            acquire(10 * 60 * 1000L) // 10-minute hard cap
        }
        Log.d(TAG, "WakeLock acquired")
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                Log.d(TAG, "WakeLock released")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing WakeLock: ${e.message}")
        }
        wakeLock = null
    }
}
