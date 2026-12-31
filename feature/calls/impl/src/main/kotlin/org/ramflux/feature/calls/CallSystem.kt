// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.ramflux.data.ActiveCallGuard
import org.ramflux.feature.calls.impl.R

/**
 * Self-managed system call integration: the phone shows Ramflux calls in its call surfaces and gives them
 * priority audio routing. Nothing here signals the call; the call manager stays the only caller of
 * `call.*`. [CallTelecom.declared] keeps every entry point inert unless declared.
 */
class RamfluxConnectionService : ConnectionService() {
    override fun onCreateOutgoingConnection(account: PhoneAccountHandle?, request: ConnectionRequest?): Connection {
        val extras = request?.extras
        val accountId = extras?.getString(EXTRA_ACCOUNT).orEmpty()
        val callId = extras?.getString(EXTRA_CALL_ID).orEmpty()
        return CallConnection(accountId, callId).apply {
            setDialing()
            activeConnection.set(this)
        }
    }

    override fun onCreateIncomingConnection(account: PhoneAccountHandle?, request: ConnectionRequest?): Connection {
        val extras = request?.extras
        val accountId = extras?.getString(EXTRA_ACCOUNT).orEmpty()
        val callId = extras?.getString(EXTRA_CALL_ID).orEmpty()
        return CallConnection(accountId, callId).apply {
            setRinging()
            activeConnection.set(this)
        }
    }

    companion object {
        internal const val EXTRA_ACCOUNT = "org.ramflux.feature.calls.telecom.account"
        internal const val EXTRA_CALL_ID = "org.ramflux.feature.calls.telecom.call_id"

        private val activeConnection = AtomicReference<CallConnection?>(null)

        internal fun hasActiveConnection(): Boolean = activeConnection.get() != null

        internal fun markActive() {
            runCatching { activeConnection.get()?.setActive() }
        }

        internal fun endActive(cause: Int = DisconnectCause.LOCAL) {
            val connection = activeConnection.getAndSet(null) ?: return
            runCatching {
                connection.setDisconnected(DisconnectCause(cause))
                connection.destroy()
            }
        }

        internal fun clearIfSame(connection: CallConnection) {
            activeConnection.compareAndSet(connection, null)
        }
    }
}

/** One system call; it only mirrors what the call session decided and forwards system disconnect/reject back. */
class CallConnection(
    private val accountId: String = "",
    private val callId: String = ""
) : Connection() {
    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        audioModeIsVoip = true
    }

    override fun onDisconnect() {
        RamfluxConnectionService.clearIfSame(this)
        if (accountId.isNotBlank() && callId.isNotBlank()) {
            CallNotificationBus.emit(accountId, callId, CallNotificationCommand.HANGUP)
        }
        setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
        destroy()
    }

    override fun onReject() {
        RamfluxConnectionService.clearIfSame(this)
        if (accountId.isNotBlank() && callId.isNotBlank()) {
            CallNotificationBus.emit(accountId, callId, CallNotificationCommand.DECLINE)
        }
        setDisconnected(DisconnectCause(DisconnectCause.REJECTED))
        destroy()
    }
}

class CallTelecom(private val context: Context) {
    private val handle = PhoneAccountHandle(ComponentName(context, RamfluxConnectionService::class.java), ACCOUNT_ID)

    @Volatile private var registered = false

    fun declared(): Boolean = try {
        context.packageManager.getServiceInfo(ComponentName(context, RamfluxConnectionService::class.java), 0)
        context.checkSelfPermission(MANAGE_OWN_CALLS) == PackageManager.PERMISSION_GRANTED
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    /** Registers the self-managed account once the service is declared; fails gracefully if Telecom rejects. */
    fun register() {
        if (registered || !declared()) return
        runCatching {
            val telecom = context.getSystemService(TelecomManager::class.java) ?: return
            val account = PhoneAccount.builder(handle, context.getString(R.string.call_system_label))
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .build()
            telecom.registerPhoneAccount(account)
            registered = true
        }
    }

    @SuppressLint("MissingPermission")
    fun placeOutgoing(conversation: String, accountId: String = "", callId: String = "") {
        if (!declared()) return
        register()
        val extras = Bundle().apply {
            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            putBundle(
                TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS,
                Bundle().apply {
                    putString(RamfluxConnectionService.EXTRA_ACCOUNT, accountId)
                    putString(RamfluxConnectionService.EXTRA_CALL_ID, callId)
                }
            )
        }
        // The permission or Telecom binding can be rejected on restricted devices; fall back gracefully.
        runCatching {
            context.getSystemService(TelecomManager::class.java)?.placeCall(
                Uri.fromParts(SCHEME, conversation.hashCode().toString(), null),
                extras
            )
        }
    }

    fun reportIncoming(accountId: String = "", callId: String = "") {
        if (!declared()) return
        register()
        val extras = Bundle().apply {
            putString(RamfluxConnectionService.EXTRA_ACCOUNT, accountId)
            putString(RamfluxConnectionService.EXTRA_CALL_ID, callId)
        }
        runCatching {
            context.getSystemService(TelecomManager::class.java)?.addNewIncomingCall(handle, extras)
        }
    }

    fun markActive() {
        RamfluxConnectionService.markActive()
    }

    fun endActive() {
        RamfluxConnectionService.endActive()
    }

    private companion object {
        const val ACCOUNT_ID = "ramflux"
        const val SCHEME = "ramflux"
        const val MANAGE_OWN_CALLS = Manifest.permission.MANAGE_OWN_CALLS
    }
}

enum class CallNotificationCommand {
    ANSWER,
    ANSWER_VIDEO,
    DECLINE,
    HANGUP
}

data class CallNotificationAction(
    val accountId: String,
    val callId: String,
    val command: CallNotificationCommand
) {
    override fun toString() = "CallNotificationAction(<redacted>)"
}

/** Process-local bridge delivering notification Answer/Decline/HangUp actions back to [CallSessionViewModel]. */
object CallNotificationBus {
    private val _actions = MutableSharedFlow<CallNotificationAction>(extraBufferCapacity = 8)
    val actions: SharedFlow<CallNotificationAction> = _actions.asSharedFlow()

    fun emit(accountId: String, callId: String, command: CallNotificationCommand) {
        _actions.tryEmit(CallNotificationAction(accountId, callId, command))
    }
}

/**
 * Process-local handshake between [AndroidCallSystemController] and [CallForegroundService] so a stop
 * never races a pending `startForegroundService` before `onStartCommand` calls `startForeground`.
 */
internal class CallForegroundGate {
    private enum class State { IDLE, STARTING, STARTING_THEN_STOP, FOREGROUND }

    private val lock = Any()
    private var state = State.IDLE

    fun requestStart(): Boolean = synchronized(lock) {
        when (state) {
            State.IDLE -> {
                state = State.STARTING
                true
            }
            State.STARTING_THEN_STOP -> {
                state = State.STARTING
                false
            }
            State.STARTING, State.FOREGROUND -> false
        }
    }

    fun isActiveOrStarting(): Boolean = synchronized(lock) {
        state == State.STARTING || state == State.FOREGROUND
    }

    fun requestStop(): Boolean = synchronized(lock) {
        when (state) {
            State.FOREGROUND -> {
                state = State.IDLE
                true
            }
            State.STARTING -> {
                state = State.STARTING_THEN_STOP
                false
            }
            State.IDLE, State.STARTING_THEN_STOP -> false
        }
    }

    fun refused() = synchronized(lock) { state = State.IDLE }

    fun inForeground(): Boolean = synchronized(lock) {
        when (state) {
            State.STARTING_THEN_STOP -> {
                state = State.IDLE
                true
            }
            State.IDLE -> true
            State.STARTING, State.FOREGROUND -> {
                state = State.FOREGROUND
                false
            }
        }
    }

    fun destroyed() = synchronized(lock) {
        if (state == State.STARTING || state == State.STARTING_THEN_STOP || state == State.FOREGROUND) {
            state = State.IDLE
        }
    }
}

internal object CallForegroundState {
    val gate = CallForegroundGate()
}

/**
 * Manages incoming ringtone (respecting device ringer mode) and outgoing ringback tone, stopping
 * cleanly on answer, decline, hangup, or call end.
 */
internal class CallTonePlayer(context: Context) {
    private val app = context.applicationContext
    private val lock = Any()
    private var ringtone: Ringtone? = null
    private var ringback: ToneGenerator? = null
    private var mode = Mode.NONE

    private enum class Mode { NONE, INCOMING, OUTGOING }

    fun startIncomingRing() {
        synchronized(lock) {
            if (mode == Mode.INCOMING) return
            stopLocked()
            val audio = app.getSystemService(AudioManager::class.java)
            if (audio?.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                val player = runCatching { RingtoneManager.getRingtone(app, uri) }.getOrNull()
                if (player != null) {
                    runCatching {
                        player.audioAttributes = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                        player.isLooping = true
                        player.play()
                    }
                    ringtone = player
                }
            }
            mode = Mode.INCOMING
        }
    }

    fun startOutgoingRingback() {
        synchronized(lock) {
            if (mode == Mode.OUTGOING) return
            stopLocked()
            val generator = runCatching {
                ToneGenerator(AudioManager.STREAM_VOICE_CALL, RINGBACK_VOLUME).apply {
                    startTone(ToneGenerator.TONE_SUP_RINGTONE)
                }
            }.getOrNull()
            ringback = generator
            mode = Mode.OUTGOING
        }
    }

    fun stopAll() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        ringtone?.let { runCatching { it.stop() } }
        ringtone = null
        ringback?.let {
            runCatching { it.stopTone() }
            runCatching { it.release() }
        }
        ringback = null
        mode = Mode.NONE
    }

    private companion object {
        const val RINGBACK_VOLUME = 70
    }
}

/**
 * Keeps a live 1:1 voice or video call in the foreground (`phoneCall|microphone|camera`, only
 * requesting `camera` while local camera is active) and presents the high-importance incoming call
 * notification (`CallStyle.forIncomingCall` with full-screen intent and Answer/Decline actions) or
 * ongoing call notification (`CallStyle.forOngoingCall`).
 */
class CallForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val accountId = intent?.getStringExtra(EXTRA_ACCOUNT).orEmpty()
        val callId = intent?.getStringExtra(EXTRA_CALL_ID).orEmpty()

        if (action == ACTION_DECLINE || action == ACTION_HANGUP) {
            if (accountId.isNotBlank() && callId.isNotBlank()) {
                val cmd = if (action == ACTION_DECLINE) CallNotificationCommand.DECLINE else CallNotificationCommand.HANGUP
                CallNotificationBus.emit(accountId, callId, cmd)
            }
            CallForegroundState.gate.destroyed()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        ensureCallsChannel(this)
        val incoming = intent?.getBooleanExtra(EXTRA_INCOMING, false) == true
        val videoOffered = intent?.getBooleanExtra(EXTRA_VIDEO_OFFERED, false) == true
        val routeTag = intent?.getStringExtra(EXTRA_ROUTE_TAG).orEmpty()
        val cameraActive = intent?.getBooleanExtra(EXTRA_CAMERA_ACTIVE, false) == true
        val micActive = intent?.getBooleanExtra(EXTRA_MIC_ACTIVE, false) == true
        val notification = buildNotification(this, accountId, callId, incoming, videoOffered, routeTag)

        val started = startForegroundWithFallback(notification, cameraActive, micActive)
        if (!started) {
            CallForegroundState.gate.refused()
            stopSelf()
            return START_NOT_STICKY
        }
        if (CallForegroundState.gate.inForeground()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        CallForegroundState.gate.destroyed()
        super.onDestroy()
    }

    private fun startForegroundWithFallback(notification: Notification, cameraActive: Boolean, micActive: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return tryStartForeground(notification, 0)
        }
        val hasMic = micActive && ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val hasCam = cameraActive && ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        val candidates = buildList {
            var full = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            if (hasMic) full = full or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (hasCam) full = full or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            add(full)
            if (hasMic) {
                val phoneAndMic = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (phoneAndMic != full) add(phoneAndMic)
                add(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            }
            if (ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL != full) {
                add(ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
            }
        }
        for (type in candidates) {
            if (tryStartForeground(notification, type)) return true
        }
        return false
    }

    private fun tryStartForeground(notification: Notification, type: Int): Boolean = try {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        true
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

    companion object {
        const val CHANNEL_CALLS = "calls"
        const val ACTION_START = "org.ramflux.feature.calls.action.start"
        const val ACTION_ANSWER = "org.ramflux.feature.calls.action.answer"
        const val ACTION_ANSWER_VIDEO = "org.ramflux.feature.calls.action.answer_video"
        const val ACTION_DECLINE = "org.ramflux.feature.calls.action.decline"
        const val ACTION_HANGUP = "org.ramflux.feature.calls.action.hangup"
        const val EXTRA_ACCOUNT = "org.ramflux.feature.calls.extra.account"
        const val EXTRA_CALL_ID = "org.ramflux.feature.calls.extra.call_id"
        const val EXTRA_INCOMING = "org.ramflux.feature.calls.extra.incoming"
        const val EXTRA_VIDEO_OFFERED = "org.ramflux.feature.calls.extra.video_offered"
        const val EXTRA_ROUTE_TAG = "org.ramflux.feature.calls.extra.route_tag"
        const val EXTRA_CAMERA_ACTIVE = "org.ramflux.feature.calls.extra.camera_active"
        const val EXTRA_MIC_ACTIVE = "org.ramflux.feature.calls.extra.mic_active"
        const val EXTRA_CALL_ACTION = "org.ramflux.feature.calls.extra.action"

        private const val NOTIFICATION_ID = 0x4341
        private const val REQ_OPEN = 1
        private const val REQ_ANSWER = 2
        private const val REQ_DECLINE = 3
        private const val REQ_HANGUP = 4
        private const val REQ_FULL_SCREEN = 5

        /** Starts the incoming call foreground service immediately on a push call wake so full-screen ring appears right away. */
        fun startIncomingWake(context: Context, routeTag: String) {
            val app = context.applicationContext
            val shouldStart = CallForegroundState.gate.requestStart()
            val intent = Intent(app, CallForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_INCOMING, true)
                putExtra(EXTRA_ROUTE_TAG, routeTag)
            }
            try {
                if (shouldStart || !CallForegroundState.gate.isActiveOrStarting()) {
                    ContextCompat.startForegroundService(app, intent)
                } else {
                    app.startService(intent)
                }
            } catch (_: IllegalStateException) {
                CallForegroundState.gate.refused()
            } catch (_: SecurityException) {
                CallForegroundState.gate.refused()
            }
        }

        private fun ensureCallsChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_CALLS) != null) return
            val channel = NotificationChannel(
                CHANNEL_CALLS,
                context.getString(R.string.call_system_label),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                // CallTonePlayer owns incoming ringtone so channel + CallTonePlayer never play two ringtones at once.
                setSound(null, null)
                enableVibration(true)
            }
            runCatching { manager.createNotificationChannel(channel) }
        }

        fun buildNotification(
            context: Context,
            accountId: String,
            callId: String,
            incoming: Boolean,
            videoOffered: Boolean = false,
            routeTag: String = ""
        ): Notification {
            val caller = Person.Builder()
                .setName(context.getString(R.string.call_system_label))
                .setImportant(true)
                .build()
            val openPending = if (incoming) {
                incomingActivityPendingIntent(context, REQ_OPEN, accountId, callId, videoOffered, routeTag)
            } else {
                activityPendingIntent(context, REQ_OPEN, accountId, callId, callAction = null)
            }
            val builder = NotificationCompat.Builder(context, CHANNEL_CALLS)
                .setSmallIcon(if (incoming) android.R.drawable.sym_call_incoming else android.R.drawable.sym_call_outgoing)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                // Single ringtone owner: CallTonePlayer plays the ringtone respecting device ringer mode,
                // so the notification itself stays silent and never causes a double ringtone.
                .setSilent(true)
                .setOnlyAlertOnce(true)
            if (openPending != null) {
                builder.setContentIntent(openPending)
            }
            if (incoming) {
                val fullScreenPending = incomingActivityPendingIntent(context, REQ_FULL_SCREEN, accountId, callId, videoOffered, routeTag)
                val answerPending = activityPendingIntent(context, REQ_ANSWER, accountId, callId, callAction = ACTION_ANSWER)
                val declinePending = broadcastPendingIntent(context, REQ_DECLINE, ACTION_DECLINE, accountId, callId)
                builder.setContentTitle(context.getString(R.string.call_stage_incoming))
                if (fullScreenPending != null) {
                    builder.setFullScreenIntent(fullScreenPending, true)
                }
                if (answerPending != null) {
                    builder.setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, declinePending, answerPending))
                }
                return builder.build()
            }
            val hangupPending = broadcastPendingIntent(context, REQ_HANGUP, ACTION_HANGUP, accountId, callId)
            builder
                .setContentTitle(context.getString(R.string.call_ongoing))
                .setStyle(NotificationCompat.CallStyle.forOngoingCall(caller, hangupPending))
            return builder.build()
        }

        private fun incomingActivityPendingIntent(
            context: Context,
            requestCode: Int,
            accountId: String,
            callId: String,
            videoOffered: Boolean,
            routeTag: String
        ): PendingIntent? {
            val intent = Intent(context, IncomingCallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (accountId.isNotBlank()) putExtra(EXTRA_ACCOUNT, accountId)
                if (callId.isNotBlank()) putExtra(EXTRA_CALL_ID, callId)
                putExtra(EXTRA_VIDEO_OFFERED, videoOffered)
                if (routeTag.isNotBlank()) putExtra(EXTRA_ROUTE_TAG, routeTag)
            }
            return PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        private fun activityPendingIntent(
            context: Context,
            requestCode: Int,
            accountId: String,
            callId: String,
            callAction: String?
        ): PendingIntent? {
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
            launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            launch.putExtra(EXTRA_ACCOUNT, accountId)
            launch.putExtra(EXTRA_CALL_ID, callId)
            if (callAction != null) {
                launch.putExtra(EXTRA_CALL_ACTION, callAction)
            }
            return PendingIntent.getActivity(
                context,
                requestCode,
                launch,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        private fun broadcastPendingIntent(
            context: Context,
            requestCode: Int,
            action: String,
            accountId: String,
            callId: String
        ): PendingIntent {
            val intent = Intent(context, CallNotificationActionReceiver::class.java).apply {
                this.action = action
                putExtra(EXTRA_ACCOUNT, accountId)
                putExtra(EXTRA_CALL_ID, callId)
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }
}

/**
 * Safe Android 12+ BroadcastReceiver for Decline / Hang Up notification buttons.
 * Dispatches to [CallNotificationBus] and stops [CallForegroundService] via `stopService` without ever
 * invoking `startService` from a background PendingIntent (preventing `BackgroundServiceStartNotAllowedException`).
 */
class CallNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != CallForegroundService.ACTION_DECLINE && action != CallForegroundService.ACTION_HANGUP) return
        val accountId = intent.getStringExtra(CallForegroundService.EXTRA_ACCOUNT).orEmpty()
        val callId = intent.getStringExtra(CallForegroundService.EXTRA_CALL_ID).orEmpty()
        if (accountId.isNotBlank() && callId.isNotBlank()) {
            val cmd = if (action == CallForegroundService.ACTION_DECLINE) {
                CallNotificationCommand.DECLINE
            } else {
                CallNotificationCommand.HANGUP
            }
            CallNotificationBus.emit(accountId, callId, cmd)
        }
        val app = context.applicationContext
        CallForegroundState.gate.destroyed()
        runCatching { app.stopService(Intent(app, CallForegroundService::class.java)) }
    }
}

/** Coordinates foreground call service, call notifications, Telecom, tones, and [ActiveCallGuard]. */
interface CallSystemController {
    fun onCallState(accountId: String, callId: String, stage: CallStage, localVideoActive: Boolean, videoOffered: Boolean = false)
    fun stop()
}

object NoOpCallSystemController : CallSystemController {
    override fun onCallState(accountId: String, callId: String, stage: CallStage, localVideoActive: Boolean, videoOffered: Boolean) = Unit
    override fun stop() = Unit
}

internal class AndroidCallSystemController(context: Context) : CallSystemController {
    private val app = context.applicationContext
    private val tones = CallTonePlayer(app)
    private val telecom = CallTelecom(app)
    private val gate = CallForegroundState.gate
    private var lastSignature: ServiceSignature? = null
    private var telecomCallId: String? = null

    private data class ServiceSignature(
        val accountId: String,
        val callId: String,
        val incoming: Boolean,
        val videoOffered: Boolean,
        val cameraActive: Boolean,
        val micActive: Boolean
    )

    override fun onCallState(accountId: String, callId: String, stage: CallStage, localVideoActive: Boolean, videoOffered: Boolean) {
        val live = stage in ACTIVE_CALL_STAGES
        ActiveCallGuard.setActive(live)
        when (stage) {
            CallStage.INCOMING -> {
                tones.startIncomingRing()
                if (callId.isNotBlank() && telecomCallId != callId) {
                    telecomCallId = callId
                    telecom.reportIncoming(accountId, callId)
                }
            }
            CallStage.OUTGOING -> {
                tones.startOutgoingRingback()
                if (callId.isNotBlank() && telecomCallId != callId) {
                    telecomCallId = callId
                    telecom.placeOutgoing(callId, accountId, callId)
                }
            }
            CallStage.IN_CALL -> {
                tones.stopAll()
                telecom.markActive()
            }
            else -> tones.stopAll()
        }
        if (!live) {
            telecomCallId = null
            telecom.endActive()
            stopService()
            return
        }
        if (!serviceDeclared()) return
        val signature = ServiceSignature(
            accountId = accountId,
            callId = callId,
            incoming = stage == CallStage.INCOMING,
            videoOffered = videoOffered,
            cameraActive = localVideoActive,
            micActive = stage == CallStage.CONNECTING || stage == CallStage.IN_CALL
        )
        val shouldStart = gate.requestStart()
        if (!shouldStart && lastSignature == signature) return
        lastSignature = signature
        val intent = Intent(app, CallForegroundService::class.java).apply {
            action = CallForegroundService.ACTION_START
            putExtra(CallForegroundService.EXTRA_ACCOUNT, accountId)
            putExtra(CallForegroundService.EXTRA_CALL_ID, callId)
            putExtra(CallForegroundService.EXTRA_INCOMING, signature.incoming)
            putExtra(CallForegroundService.EXTRA_VIDEO_OFFERED, signature.videoOffered)
            putExtra(CallForegroundService.EXTRA_CAMERA_ACTIVE, signature.cameraActive)
            putExtra(CallForegroundService.EXTRA_MIC_ACTIVE, signature.micActive)
        }
        try {
            if (shouldStart || !gate.isActiveOrStarting()) {
                ContextCompat.startForegroundService(app, intent)
            } else {
                app.startService(intent)
            }
        } catch (_: IllegalStateException) {
            gate.refused()
            lastSignature = null
        } catch (_: SecurityException) {
            gate.refused()
            lastSignature = null
        }
    }

    override fun stop() {
        ActiveCallGuard.setActive(false)
        telecomCallId = null
        telecom.endActive()
        tones.stopAll()
        stopService()
    }

    private fun stopService() {
        lastSignature = null
        if (gate.requestStop()) {
            runCatching { app.stopService(Intent(app, CallForegroundService::class.java)) }
        }
    }

    private fun serviceDeclared(): Boolean = try {
        app.packageManager.getServiceInfo(ComponentName(app, CallForegroundService::class.java), PackageManager.GET_META_DATA)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}
