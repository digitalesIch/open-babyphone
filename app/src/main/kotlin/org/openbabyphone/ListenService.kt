/*
 * This file is part of Child Monitor.
 *
 * Child Monitor is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Child Monitor is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Child Monitor. If not, see <http://www.gnu.org/licenses/>.
 */
package org.openbabyphone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.openbabyphone.BuildConfig
import org.openbabyphone.audio.FrameCodec
import org.openbabyphone.audio.FrameHeader
import org.openbabyphone.audio.FrameSequence
import org.openbabyphone.audio.FrameSequenceDecision
import org.openbabyphone.audio.JitterBuffer
import org.openbabyphone.audio.AudioFrameTiming
import org.openbabyphone.audio.LiveLoudEnvelope
import org.openbabyphone.audio.PacketLossConcealer
import org.openbabyphone.audio.SenderTimestampClock
import org.openbabyphone.audio.AudioDeliveryHealth
import org.openbabyphone.audio.AudioDeliveryStatus
import org.openbabyphone.audio.AudioPlaybackSink
import org.openbabyphone.audio.AudioWriteResult
import org.openbabyphone.audio.LoudSoundAlertThresholds
import org.openbabyphone.audio.LoudSoundConfig
import org.openbabyphone.audio.LoudSoundDetector
import org.openbabyphone.audio.createAudioPlaybackSink
import org.openbabyphone.audio.writeAllAudioSamples
import org.openbabyphone.audio.indicatesOverflow
import org.openbabyphone.service.ListenServiceRepository
import org.openbabyphone.service.ListenSessionError
import org.openbabyphone.service.ListenSessionState
import org.openbabyphone.service.TerminalConnectionFailure
import org.openbabyphone.service.classifyTerminalConnectionFailure
import org.openbabyphone.service.shouldConsumePendingConnection
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ListenService : Service() {
    private val frequency: Int = AudioCodecDefines.FREQUENCY
    private val channelConfiguration: Int = AudioCodecDefines.CHANNEL_CONFIGURATION_OUT
    private val audioEncoding: Int = AudioCodecDefines.ENCODING
    private val binder: IBinder = ListenBinder()
    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager
    private lateinit var connectivityManager: ConnectivityManager
    private var listenThread: Thread? = null
    private var deliveryHealthThread: Thread? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var currentSocket: Socket? = null
    @Volatile private var isRunning = false
    @Volatile private var hasAudioFocus = false
    val volumeHistory = VolumeHistory(16384)
    var childDeviceName: String? = null
        private set
    private var activeRequestId: String? = null
    private var registeredSessionToken: Long? = null
    private var wifiDirectOwnershipToken: Long? = null
    private val deliveryHealth = AudioDeliveryHealth(SystemClock::elapsedRealtime)
    private var lossAlertSent = false // Guarded by sessionStateLock.
    @Volatile private var alertNotificationVisible = false
    @Volatile private var loudSoundAlertVisible = false
    internal var loudSoundAlertSettings: () -> LoudSoundAlertSettings = {
        LoudSoundAlertPreferences.read(this)
    }
    internal var loudSoundElapsedRealtime: () -> Long = SystemClock::elapsedRealtime
    internal var loudSoundConfigProvider: () -> LoudSoundConfig? = {
        LoudSoundAlertThresholds.current()
    }
    @Volatile private var lastUiUpdateAt = 0L
    private val sessionStateLock = Any()
    private var terminalFailure = false
    private val workerGeneration = WorkerGeneration()
    private val redeliveryTracker = ServiceRedeliveryTracker()
    internal var audioPlaybackFactory: () -> AudioPlaybackSink? = {
        createAudioPlaybackSink(
            frequency,
            channelConfiguration,
            audioEncoding,
            monitoringAudioAttributes,
            MAX_AUDIO_TRACK_BUFFER_BYTES
        )
    }
    internal var audioWriteElapsedRealtime: () -> Long = SystemClock::elapsedRealtime
    internal var audioWriteRetryPause: () -> Unit = { Thread.sleep(AUDIO_WRITE_RETRY_MS) }
    internal var playAlertTone: () -> Unit = ::playMediaAlert

    private val monitoringAudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val audioFocusRequest: AudioFocusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(monitoringAudioAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { change ->
                Log.i(TAG, "Audio focus changed: $change")
            }
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        this.notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        this.audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        this.connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        createAlertNotificationChannel()
        createLoudSoundNotificationChannels()
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        Log.i(TAG, "Received start id $startId")
        val redelivered = flags and START_FLAG_REDELIVERY != 0

        val claim = synchronized(sessionStateLock) {
            workerGeneration.claim(startId).also {
                redeliveryTracker.record(it, redelivered)
                terminalFailure = false
                isRunning = true
                deliveryHealth.disarm()
            }
        }
        ActiveListenSessionRegistry.markInactive(registeredSessionToken)
        registeredSessionToken = null
        wifiDirectOwnershipToken = wifiDirectCleanupCoordinator().claimForListenSession()
        stopListenThread()
        stopDeliveryHealthWatchdog()

        var connection: ListenConnection? = null
        return try {
            createNotificationChannel()
            // A terminal alert can outlive the service instance that posted it.
            cancelAlertNotification(force = true)
            cancelLoudSoundAlert(force = true)
            val requestId = intent.getStringExtra("requestId").orEmpty()
            val expectedChildId = intent.getStringExtra("expectedChildId").orEmpty()
            val expectedPairingId = intent.getStringExtra("expectedPairingId").orEmpty()
            val resolution = resolveConnection(requestId, expectedChildId, expectedPairingId)
            connection = (resolution as? ConnectionResolution.Available)?.connection
            val name = connection?.name
            childDeviceName = name
            ListenServiceRepository.updateChildDeviceName(name ?: "")
            activeRequestId = requestId.takeIf { it.isNotBlank() }
            val resumableIdentity = when {
                connection != null -> connection.expectedIdentity
                expectedChildId.isNotBlank() && expectedPairingId.isNotBlank() ->
                    ExpectedChildIdentity(expectedChildId, expectedPairingId)
                else -> null
            }
            registeredSessionToken = ActiveListenSessionRegistry.register(
                resumableIdentity,
                activeRequestId
            )
            if (BuildConfig.DEBUG) {
                connection?.let { Log.d(TAG, "Connecting to ${it.address}:${it.port}") }
            }
            ListenServiceRepository.startConnecting(name ?: "")
            val notification = buildForegroundNotification(name)
            ServiceCompat.startForeground(
                this,
                ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
            ServiceRecoveryNotifier.cancelListenActionRequired(this)
            registerNetworkCallback()
            if (connection == null) {
                val error = when (resolution) {
                    ConnectionResolution.CredentialUnavailable -> ListenSessionError.CredentialUnavailable
                    ConnectionResolution.CredentialCorrupt -> ListenSessionError.CredentialCorrupt
                    else -> ListenSessionError.Unreachable
                }
                handleTerminalFailure(error, claim)
                if (redelivered) {
                    START_NOT_STICKY
                } else {
                    START_REDELIVER_INTENT
                }
            } else {
                doListen(connection, claim)
                START_REDELIVER_INTENT
            }
        } catch (exception: RuntimeException) {
            connection?.pairingCode?.fill('\u0000')
            Log.e(TAG, "Failed to start listening service", exception)
            handleTerminalFailure(ListenSessionError.Unreachable, claim)
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        isRunning = false
        synchronized(sessionStateLock) {
            workerGeneration.invalidate()
            redeliveryTracker.clear()
            deliveryHealth.disarm()
        }
        unregisterNetworkCallback()
        stopListenThread()
        stopDeliveryHealthWatchdog()
        abandonAudioFocus()
        activeRequestId = null
        ActiveListenSessionRegistry.markInactive(registeredSessionToken)
        registeredSessionToken = null
        val terminalError = ListenServiceRepository.sessionState.value.let {
            it is ListenSessionState.Error || it is ListenSessionState.Lost
        }
        ListenServiceRepository.updateStopped()

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        cancelLoudSoundAlert(force = true)
        if (!terminalError) {
            Toast.makeText(this, R.string.stopped, Toast.LENGTH_SHORT).show()
        }
        wifiDirectOwnershipToken?.let(wifiDirectCleanupCoordinator()::cleanup)
        wifiDirectOwnershipToken = null
        super.onDestroy()
    }

    private fun stopListenThread() {
        listenThread?.let { lt ->
            lt.interrupt()
            currentSocket?.let { socket ->
                try {
                    socket.close()
                } catch (e: IOException) {
                    Log.d(TAG, "Failed to close socket during stop", e)
                }
            }
            if (lt !== Thread.currentThread()) {
                try {
                    lt.join(1000)
                } catch (e: InterruptedException) {
                    Log.d(TAG, "Interrupted while waiting for listen thread to stop")
                    Thread.currentThread().interrupt()
                }
            }
        }
        listenThread = null
        currentSocket = null
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "Network available, waking reconnect loop")
                reconnectWakeSignal.signal()
            }

            override fun onLost(network: Network) {
                if (isRunning) {
                    Log.i(TAG, "Network lost during listening session")
                    ListenServiceRepository.updateDisrupted()
                }
            }
        }

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .build()

        try {
            connectivityManager.registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to register network callback", e)
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        try {
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (e: RuntimeException) {
            Log.d(TAG, "Network callback already unregistered", e)
        } finally {
            networkCallback = null
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    private fun buildForegroundNotification(name: String?): Notification {
        val text = getText(R.string.listening)
        val resumeIntent = Intent(this, ListenResumeActivity::class.java).apply {
            registeredSessionToken?.let { putExtra(ListenResumeActivity.EXTRA_SESSION_TOKEN, it) }
            ListenResumeActivity.putExpectedIdentity(this, registeredIdentity())
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            FOREGROUND_REQUEST_CODE,
            resumeIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.listening_notification)
            .setOngoing(true)
            .setTicker(text)
            .setContentTitle(text)
            .setContentText(name)
            .setContentIntent(contentIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val serviceChannel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.foreground_service_channel),
            NotificationManager.IMPORTANCE_DEFAULT
        )
        notificationManager.createNotificationChannel(serviceChannel)
    }

    private fun createAlertNotificationChannel() {
        val alertChannel = NotificationChannel(
            ALERT_CHANNEL_ID,
            getString(R.string.connection_lost_alert_channel),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 500, 200, 500, 200, 500)
            enableLights(true)
            lightColor = android.graphics.Color.RED
        }
        notificationManager.createNotificationChannel(alertChannel)
    }

    private fun cancelAlertNotification(force: Boolean = false) {
        if (!force && !alertNotificationVisible) return
        alertNotificationVisible = false
        notificationManager.cancel(ALERT_NOTIFICATION_ID)
    }

    /**
     * Creates both loud-sound channels up front. On API 26+ the channel owns vibration, and
     * an existing channel's vibration cannot be changed by the app, so the opt-in selects the
     * channel instead of mutating one (ADR 0001). Neither channel is deleted or mutated later.
     */
    private fun createLoudSoundNotificationChannels() {
        val silentChannel = NotificationChannel(
            LOUD_SOUND_CHANNEL_ID,
            getString(R.string.loud_sound_alert_channel),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val vibrateChannel = NotificationChannel(
            LOUD_SOUND_VIBRATE_CHANNEL_ID,
            getString(R.string.loud_sound_alert_channel_vibrate),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setSound(null, null)
            enableVibration(true)
            vibrationPattern = LOUD_SOUND_VIBRATION_PATTERN
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannels(listOf(silentChannel, vibrateChannel))
    }

    private fun cancelLoudSoundAlert(force: Boolean = false) {
        if (!force && !loudSoundAlertVisible) return
        loudSoundAlertVisible = false
        notificationManager.cancel(LOUD_SOUND_NOTIFICATION_ID)
    }

    internal fun buildLoudSoundNotification(channelId: String): Notification {
        val contentIntent = buildResumePendingIntent(LOUD_SOUND_REQUEST_CODE)
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.listening_notification)
            .setContentTitle(getString(R.string.loud_sound_alert_title))
            .setContentText(getString(R.string.loud_sound_alert_text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun postLoudSoundAlert(settings: LoudSoundAlertSettings) {
        val channelId = if (settings.vibration) {
            LOUD_SOUND_VIBRATE_CHANNEL_ID
        } else {
            LOUD_SOUND_CHANNEL_ID
        }
        try {
            notificationManager.notify(
                LOUD_SOUND_NOTIFICATION_ID,
                buildLoudSoundNotification(channelId)
            )
            loudSoundAlertVisible = true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to post loud sound alert", e)
        }
    }

    /**
     * Feeds one delivered, decoded real frame to the loud-sound detector and posts or clears
     * the alert according to the opt-in settings. Call from the playback thread only.
     */
    internal fun processLoudSoundFrame(
        detector: LoudSoundDetector,
        samples: ShortArray,
        sampleCount: Int
    ) {
        val settings = loudSoundAlertSettings()
        if (!settings.enabled) {
            detector.reset()
            cancelLoudSoundAlert()
            return
        }
        val result = try {
            detector.onFrame(samples, 0, sampleCount, loudSoundElapsedRealtime())
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Failed to process loud sound frame", e)
            return
        }
        if (result.alertTriggered) {
            postLoudSoundAlert(settings)
        } else if (result.conditionEnded) {
            cancelLoudSoundAlert()
        }
    }

    /**
     * Notifies the UI at most once per [UI_UPDATE_INTERVAL_MS]. Audio arrives
     * around 50 times per second; a per-frame UI notification would allocate a
     * full volume-history snapshot on every delivered frame.
     */
    private fun notifyUiThrottled() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastUiUpdateAt < UI_UPDATE_INTERVAL_MS) return
        lastUiUpdateAt = now
        onUpdate?.invoke()
    }

    private enum class ListenAlert(val title: Int, val text: Int) {
        Interrupted(R.string.audio_interrupted_alert_title, R.string.audio_interrupted_alert_text),
        ConnectionLost(R.string.connection_lost_alert_title, R.string.connection_lost_alert_text),
        Stopped(R.string.listening_stopped, R.string.audio_stopped_alert_text)
    }

    internal fun buildAlertNotification(titleRes: Int, textRes: Int): Notification {
        val contentIntent = buildResumePendingIntent(ALERT_REQUEST_CODE)
        return NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.listening_notification)
            .setContentTitle(getString(titleRes))
            .setContentText(getString(textRes))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
    }

    private fun buildResumePendingIntent(requestCode: Int): PendingIntent {
        val resumeIntent = Intent(this, ListenResumeActivity::class.java).apply {
            registeredSessionToken?.let { putExtra(ListenResumeActivity.EXTRA_SESSION_TOKEN, it) }
            ListenResumeActivity.putExpectedIdentity(this, registeredIdentity())
        }
        return PendingIntent.getActivity(
            this,
            requestCode,
            resumeIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun registeredIdentity(): ExpectedChildIdentity? = registeredSessionToken
        ?.let(ActiveListenSessionRegistry::resolve)
        ?.identity

    inner class ListenBinder : Binder() {
        val service: ListenService
            get() = this@ListenService
    }

    var onError: (() -> Unit)? = null
    var onUpdate: (() -> Unit)? = null
    var onStatusChange: ((String) -> Unit)? = null

    fun clearCallbacks() {
        onError = null
        onUpdate = null
        onStatusChange = null
    }

    fun clearCallbacksOwnedBy(update: () -> Unit, error: () -> Unit) {
        if (onUpdate === update) onUpdate = null
        if (onError === error) onError = null
    }

    internal var reconnectBackoff = ReconnectBackoff()
    private val reconnectWakeSignal = ReconnectWakeSignal()

    private fun resolveConnection(
        requestId: String,
        expectedChildId: String,
        expectedPairingId: String
    ): ConnectionResolution {
        if ((expectedChildId.isEmpty()) != (expectedPairingId.isEmpty())) return ConnectionResolution.Missing
        val requestedIdentity = if (expectedChildId.isNotEmpty()) {
            ExpectedChildIdentity(expectedChildId, expectedPairingId)
        } else {
            null
        }
        val pending = requestId.takeIf { it.isNotBlank() }?.let(PendingConnections.store::lease)
        if (pending != null) {
            if (pending.address.isBlank() || pending.port !in VALID_PORT_RANGE) return ConnectionResolution.Missing
            val pendingIdentity = pending.expectedChildId?.let { childId ->
                ExpectedChildIdentity(childId, checkNotNull(pending.expectedPairingId))
            }
            if (requestedIdentity != null && requestedIdentity != pendingIdentity) return ConnectionResolution.Missing
            val identity = pendingIdentity ?: requestedIdentity
            val pairingCode = pending.pairingCode?.copyOf() ?: identity?.let {
                when (val trusted = trustedChildStore().resolveConnection(it.childId, it.pairingId)) {
                    is TrustedConnectionResult.Available -> trusted.pairingCode
                    TrustedConnectionResult.Missing -> null
                    TrustedConnectionResult.Unavailable -> return ConnectionResolution.CredentialUnavailable
                    TrustedConnectionResult.Corrupt -> return ConnectionResolution.CredentialCorrupt
                }
            } ?: return ConnectionResolution.Missing
            return ConnectionResolution.Available(
                ListenConnection(
                    requestId = requestId,
                    address = pending.address,
                    port = pending.port,
                    name = pending.name,
                    pairingCode = pairingCode,
                    expectedIdentity = identity,
                    rememberAfterAuthentication = pending.rememberAfterAuthentication
                )
            )
        }
        val identity = requestedIdentity ?: return ConnectionResolution.Missing
        return when (val trusted = trustedChildStore().resolveConnection(identity.childId, identity.pairingId)) {
            TrustedConnectionResult.Missing -> ConnectionResolution.Missing
            TrustedConnectionResult.Unavailable -> ConnectionResolution.CredentialUnavailable
            TrustedConnectionResult.Corrupt -> ConnectionResolution.CredentialCorrupt
            is TrustedConnectionResult.Available -> {
                val address = trusted.child.lastKnownAddress
                val port = trusted.child.lastKnownPort
                if (address == null || port == null) {
                    trusted.pairingCode.fill('\u0000')
                    return ConnectionResolution.Missing
                }
                ConnectionResolution.Available(
                    ListenConnection(
                        requestId = null,
                        address = address,
                        port = port,
                        name = trusted.child.displayName,
                        pairingCode = trusted.pairingCode,
                        expectedIdentity = identity,
                        rememberAfterAuthentication = false
                    )
                )
            }
        }
    }

    private fun doListen(connection: ListenConnection, claim: WorkerClaim) {
        val address = connection.address
        val port = connection.port
        synchronized(sessionStateLock) {
            deliveryHealth.disarm()
        }
        if (port !in VALID_PORT_RANGE) {
            connection.pairingCode.fill('\u0000')
            Log.e(TAG, "Invalid socket port")
            handleTerminalFailure(ListenSessionError.Unreachable, claim)
            return
        }
        startDeliveryHealthWatchdog(claim)
        val lt = Thread {
            try {
            var reconnectAttempts = 0
            var shouldReconnect: Boolean
            var trustPersisted = !connection.rememberAfterAuthentication
            do {
                if (!isWorkerActive(claim)) break
                try {
                    val socket = Socket()
                    val canConnect = synchronized(sessionStateLock) {
                        if (!isWorkerActive(claim)) {
                            false
                        } else {
                            currentSocket = socket
                            true
                        }
                    }
                    if (!canConnect) {
                        socket.close()
                        break
                    }
                    socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
                    socket.soTimeout = SOCKET_READ_TIMEOUT_MS

                    val sessionInfo = performHandshake(socket, connection.pairingCode, connection.expectedIdentity)
                    if (sessionInfo == null) {
                        Log.e(TAG, "Handshake failed")
                        socket.close()
                        clearCurrentSocket(socket)
                        if (isWorkerActive(claim)) {
                            handleTerminalFailure(ListenSessionError.Authentication, claim)
                        }
                        shouldReconnect = false
                    } else {
                        if (!isWorkerActive(claim)) {
                            sessionInfo.streamKey.fill(0)
                            socket.close()
                            break
                        }
                        val verifiedAudioThisConnection = AtomicBoolean(false)
                        val streamResult = try {
                            val connectedAddress = address
                            val trustedChildStore = trustedChildStore()
                            val storageResult = if (!trustPersisted) {
                                trustedChildStore.trustAuthenticated(
                                        childId = sessionInfo.childId,
                                        pairingId = sessionInfo.pairingId,
                                        displayName = connection.name,
                                        pairingCode = connection.pairingCode,
                                        address = connectedAddress,
                                        port = port
                                    )
                            } else {
                                trustedChildStore.updateLastKnownAuthenticated(
                                        sessionInfo.childId,
                                        sessionInfo.pairingId,
                                        connectedAddress,
                                        port
                                    )
                                CredentialStorageResult.Success
                            }
                            if (storageResult != CredentialStorageResult.Success) {
                                socket.close()
                                clearCurrentSocket(socket)
                                handleTerminalFailure(ListenSessionError.CredentialStorage, claim)
                                StreamResult.Stopped
                            } else {
                                trustPersisted = true
                                if (shouldConsumePendingConnection(connection.expectedIdentity != null)) {
                                    connection.requestId?.let(PendingConnections.store::consume)
                                }
                                val trustedIdentity = connection.expectedIdentity
                                if (trustedIdentity != null) {
                                    if (registeredSessionToken == null) {
                                        registeredSessionToken = ActiveListenSessionRegistry.register(
                                            trustedIdentity,
                                            connection.requestId
                                        )
                                    }
                                }
                                synchronized(sessionStateLock) {
                                    if (isWorkerActive(claim) && !terminalFailure) {
                                        notificationManager.notify(ID, buildForegroundNotification(childDeviceName))
                                    }
                                }
                                streamAudio(
                                    socket,
                                    sessionInfo,
                                    claim,
                                    verifiedAudioThisConnection
                                )
                            }
                        } finally {
                            sessionInfo.streamKey.fill(0)
                        }
                        if (verifiedAudioThisConnection.get()) reconnectAttempts = 0
                        shouldReconnect = if (!isWorkerActive(claim)) {
                            false
                        } else when (streamResult) {
                            StreamResult.Reconnect -> true
                            StreamResult.Stopped -> false
                            is StreamResult.Fatal -> {
                                handleTerminalFailure(streamResult.type, claim)
                                false
                            }
                        }
                    }

                    if (shouldReconnect && isWorkerActive(claim)) {
                        reconnectAttempts++
                        if (reconnectAttempts <= MAX_RECONNECT_ATTEMPTS) {
                            postReconnecting(reconnectAttempts, claim)
                            try {
                                waitBeforeReconnect(reconnectAttempts, claim)
                            } catch (ie: InterruptedException) {
                                Thread.currentThread().interrupt()
                                shouldReconnect = false
                            }
                        } else {
                            Log.e(TAG, "Max reconnect attempts reached")
                            handleConnectionFailure(claim)
                            shouldReconnect = false
                        }
                    }
                } catch (e: IOException) {
                    closeCurrentSocket(claim)
                    shouldReconnect = isWorkerActive(claim)
                    if (shouldReconnect) {
                        reconnectAttempts++
                        if (reconnectAttempts <= MAX_RECONNECT_ATTEMPTS) {
                            postReconnecting(reconnectAttempts, claim)
                            try {
                                waitBeforeReconnect(reconnectAttempts, claim)
                            } catch (ie: InterruptedException) {
                                Thread.currentThread().interrupt()
                                shouldReconnect = false
                            }
                        } else {
                            if (BuildConfig.DEBUG) {
                                Log.e(TAG, "Error opening socket to $address on port $port", e)
                            } else {
                                Log.e(TAG, "Connection failed after $MAX_RECONNECT_ATTEMPTS attempts")
                            }
                            handleConnectionFailure(claim)
                            shouldReconnect = false
                        }
                    }
                } catch (e: IllegalArgumentException) {
                    closeCurrentSocket(claim)
                    Log.e(TAG, "Invalid socket parameters", e)
                    if (isWorkerActive(claim)) {
                        handleConnectionFailure(claim)
                    }
                    shouldReconnect = false
                } catch (e: RuntimeException) {
                    closeCurrentSocket(claim)
                    Log.e(TAG, "Unexpected listen worker failure", e)
                    if (isWorkerActive(claim)) {
                        handleConnectionFailure(claim)
                    }
                    shouldReconnect = false
                }
            } while (shouldReconnect && isWorkerActive(claim))
            } finally {
                connection.pairingCode.fill('\u0000')
            }
        }
        synchronized(sessionStateLock) {
            if (!isWorkerActive(claim)) {
                connection.pairingCode.fill('\u0000')
                return
            }
            listenThread = lt
            lt.start()
        }
    }

    private fun waitBeforeReconnect(attempt: Int, claim: WorkerClaim) {
        reconnectWakeSignal.waitFor(reconnectBackoff.delayForAttempt(attempt)) {
            isWorkerActive(claim)
        }
    }

    private fun isWorkerActive(claim: WorkerClaim): Boolean =
        isRunning && workerGeneration.isCurrent(claim)

    private fun closeCurrentSocket(claim: WorkerClaim) {
        val socket = synchronized(sessionStateLock) {
            if (!workerGeneration.isCurrent(claim)) return
            currentSocket.also { currentSocket = null }
        }
        try {
            socket?.close()
        } catch (exception: IOException) {
            Log.d(TAG, "Failed to close current listen socket", exception)
        }
    }

    private fun clearCurrentSocket(socket: Socket) {
        synchronized(sessionStateLock) {
            if (currentSocket === socket) currentSocket = null
        }
    }

    private fun startDeliveryHealthWatchdog(claim: WorkerClaim) {
        val thread = synchronized(sessionStateLock) {
            if (!isWorkerActive(claim)) return
            deliveryHealth.disarm()
            lossAlertSent = false
            if (deliveryHealthThread?.isAlive == true) return
            Thread {
                runDeliveryHealthWatchdog(claim)
            }.also { deliveryHealthThread = it }
        }
        thread.start()
    }

    private fun runDeliveryHealthWatchdog(claim: WorkerClaim) {
        var previousStatus = AudioDeliveryStatus.Disarmed
        while (isWorkerActive(claim) && !Thread.currentThread().isInterrupted) {
            var lossTransition = false
            synchronized(sessionStateLock) {
                val status = deliveryHealth.status()
                when {
                    status == AudioDeliveryStatus.Disrupted && previousStatus != AudioDeliveryStatus.Disrupted -> {
                        Log.w(TAG, "Audio delivery disrupted")
                        ListenServiceRepository.updateDisrupted()
                    }
                    status == AudioDeliveryStatus.Lost && previousStatus != AudioDeliveryStatus.Lost -> {
                        Log.e(TAG, "Audio delivery lost")
                        ListenServiceRepository.updateDisrupted()
                        lossTransition = true
                    }
                }
                previousStatus = status
            }
            if (lossTransition) {
                synchronized(sessionStateLock) {
                    if (isWorkerActive(claim) && !terminalFailure &&
                        deliveryHealth.status() == AudioDeliveryStatus.Lost
                    ) {
                        raiseAlertOnce(ListenAlert.Interrupted)
                        closeCurrentSocket(claim)
                    }
                }
            }
            try {
                Thread.sleep(DELIVERY_HEALTH_POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun stopDeliveryHealthWatchdog() {
        val thread = deliveryHealthThread ?: return
        deliveryHealthThread = null
        thread.interrupt()
        if (thread !== Thread.currentThread()) {
            try {
                thread.join(1000)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun handleConnectionFailure(claim: WorkerClaim) {
        when (classifyTerminalConnectionFailure(deliveryHealth.hasDeliveredAudio)) {
            TerminalConnectionFailure.Unreachable ->
                handleTerminalFailure(ListenSessionError.Unreachable, claim)
            TerminalConnectionFailure.Lost -> handleTerminalLoss(claim)
        }
    }

    private fun handleTerminalLoss(claim: WorkerClaim) {
        handleTerminalState(claim, ListenAlert.ConnectionLost) {
            ListenServiceRepository.updateLost()
        }
    }

    private fun handleTerminalFailure(type: ListenSessionError, claim: WorkerClaim) {
        handleTerminalState(claim, ListenAlert.Stopped) {
            ListenServiceRepository.updateError(type, getString(R.string.disconnected))
        }
    }

    private fun handleTerminalState(
        claim: WorkerClaim,
        alert: ListenAlert,
        publishState: () -> Unit
    ) {
        val terminalOwnership = synchronized(sessionStateLock) {
            if (!workerGeneration.isCurrent(claim) || terminalFailure) {
                null
            } else {
                terminalFailure = true
                isRunning = false
                val hadAudio = deliveryHealth.hasDeliveredAudio
                deliveryHealth.disarm()
                publishState()
                TerminalOwnership(
                    registeredSessionToken,
                    wifiDirectOwnershipToken,
                    redeliveryTracker.consumeFailure(claim),
                    hadAudio
                )
            }
        }
        if (terminalOwnership == null) return

        cancelLoudSoundAlert(force = true)
        ActiveListenSessionRegistry.markInactive(terminalOwnership.sessionToken)
        if (terminalOwnership.recoveryRequired) {
            ServiceRecoveryNotifier.notifyListenActionRequired(this, terminalOwnership.sessionToken)
        }
        terminalOwnership.wifiDirectToken?.let(wifiDirectCleanupCoordinator()::cleanup)
        closeCurrentSocket(claim)
        synchronized(sessionStateLock) {
            if (!workerGeneration.isCurrent(claim)) return
            if (terminalOwnership.hadAudio) raiseAlertOnce(alert)
        }
        if (!workerGeneration.isCurrent(claim)) return
        try {
            onError?.invoke()
        } catch (e: RuntimeException) {
            Log.e(TAG, "Listen error callback failed", e)
        } finally {
            synchronized(sessionStateLock) {
                if (workerGeneration.isCurrent(claim)) {
                    try {
                        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    } finally {
                        stopSelfResult(claim.startId)
                    }
                }
            }
        }
    }

    private sealed interface StreamResult {
        data object Reconnect : StreamResult
        data object Stopped : StreamResult
        data class Fatal(val type: ListenSessionError) : StreamResult
    }

    private data class TerminalOwnership(
        val sessionToken: Long?,
        val wifiDirectToken: Long?,
        val recoveryRequired: Boolean,
        val hadAudio: Boolean
    )

    // Transport exceptions propagate to the bounded reconnect loop. Returning
    // null here ends the session and directs the parent to pair again.
    private fun performHandshake(
        socket: Socket,
        pairingCode: CharArray,
        expectedIdentity: ExpectedChildIdentity?
    ): SessionInfo? {
        val code = PairingCode.normalize(pairingCode.concatToString())
        if (!PairingCode.isValid(code)) {
            Log.e(TAG, "A valid pairing code is required")
            return null
        }
        var baseKey: ByteArray? = null
        var authKey: ByteArray? = null
        return try {
            val deadline = HandshakeDeadline(AUTH_TIMEOUT_MS, SystemClock::elapsedRealtime)
            val input = deadline.input(socket.getInputStream()) { socket.soTimeout = it }
            val hello = Handshake.readChildHello(input)
                ?: run {
                    Log.e(TAG, "Failed to read handshake from child device")
                    return null
                }
            if (!Handshake.isCompatible(hello.protocolVersion, hello.capabilities)) {
                Log.e(TAG, "Child protocol or capabilities are not supported")
                return null
            }
            if (expectedIdentity != null && !expectedIdentity.matches(hello)) {
                Log.e(TAG, "Authenticated child identity does not match the trusted child")
                return null
            }
            deadline.check()
            baseKey = CryptoHelper.deriveKey(code, hello.kdfSalt)
            deadline.check()
            authKey = CryptoHelper.deriveAuthKey(baseKey)
            val response = Handshake.createParentResponse(hello, authKey)
            Handshake.writeParentResponse(socket.getOutputStream(), response)
            deadline.check()
            val ack = Handshake.readChildAck(input)
                ?: run {
                    Log.e(TAG, "Child did not authenticate the session")
                    return null
                }
            if (!Handshake.verifyChildAck(hello, response, ack, authKey)) {
                Log.e(TAG, "Child authentication proof is invalid")
                return null
            }
            deadline.check()
            val streamKey = CryptoHelper.deriveStreamKey(baseKey, Handshake.streamKeyContext(hello))
            deadline.check()
            socket.soTimeout = SOCKET_READ_TIMEOUT_MS
            SessionInfo(
                hello.sessionId,
                streamKey,
                ack.firstSequence,
                hello.childId,
                hello.pairingId
            )
        } finally {
            authKey?.fill(0)
            baseKey?.fill(0)
        }
    }

    private fun postReconnecting(attempt: Int, claim: WorkerClaim) {
        val status = getString(R.string.reconnecting_status, attempt, MAX_RECONNECT_ATTEMPTS)
        val published = synchronized(sessionStateLock) {
            if (!isWorkerActive(claim) || terminalFailure) {
                false
            } else {
                Log.i(TAG, status)
                ListenServiceRepository.updateReconnecting(attempt, MAX_RECONNECT_ATTEMPTS)
                true
            }
        }
        if (!published) return
        onStatusChange?.let { callback ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (isWorkerActive(claim)) callback(status)
            }
        }
    }

    private fun streamAudio(
        socket: Socket,
        sessionInfo: SessionInfo,
        claim: WorkerClaim,
        verifiedAudioThisConnection: AtomicBoolean
    ): StreamResult {
        Log.i(TAG, "Setting up stream")
        cancelLoudSoundAlert(force = true)
        requestAudioFocus()
        val audioSink = try {
            audioPlaybackFactory()
        } catch (e: RuntimeException) {
            Log.e(TAG, "Audio playback initialization failed", e)
            return StreamResult.Fatal(ListenSessionError.Playback)
        }
        if (audioSink == null) {
            Log.e(TAG, "Audio playback sink is unavailable")
            return StreamResult.Fatal(ListenSessionError.Playback)
        }

        try {
            audioSink.start()
        } catch (e: IllegalStateException) {
            Log.e(TAG, "Failed to start audio playback", e)
            audioSink.release()
            return StreamResult.Fatal(ListenSessionError.Playback)
        }

        val inputStream = try {
            socket.getInputStream()
        } catch (e: IOException) {
            Log.e(TAG, "Failed to get input stream from socket", e)
            try {
                audioSink.stop()
            } catch (stopError: IllegalStateException) {
                Log.d(TAG, "AudioTrack already stopped")
            }
            audioSink.release()
            return StreamResult.Reconnect
        }

        val streamActive = synchronized(sessionStateLock) {
            if (!isWorkerActive(claim) || terminalFailure) {
                false
            } else {
                deliveryHealth.armIfDisarmed()
                // Guarantee the first delivered frame notifies the UI immediately.
                lastUiUpdateAt = SystemClock.elapsedRealtime() - UI_UPDATE_INTERVAL_MS - 1
                true
            }
        }
        if (!streamActive) {
            try {
                audioSink.stop()
            } catch (e: IllegalStateException) {
                Log.d(TAG, "AudioTrack already stopped")
            }
            audioSink.release()
            return StreamResult.Stopped
        }
        ListenServiceRepository.updateLiveCueLevel(0f)

        val frameSequence = FrameSequence(sessionInfo.firstSequence)
        val jitterBuffer = JitterBuffer()
        // Live loud-sound cue: relative to the room background of this connection, no state
        // machine. Only real decoded frames are fed; concealment frames must not drive it.
        val liveLoudEnvelope = LiveLoudEnvelope()
        val loudSoundDetector = loudSoundConfigProvider()?.let(::LoudSoundDetector)
        val encryptedPayloadBuffer = ByteArray(FrameCodec.MAX_ENCRYPTED_AUDIO_SIZE)
        val headerBuffer = ByteArray(FrameHeader.SIZE)
        val associatedDataBuffer = ByteArray(FrameHeader.SIZE)
        val plaintextBuffer = ByteArray(FrameCodec.MAX_G711_AUDIO_SIZE)

        val streamRunning = AtomicBoolean(true)
        val playbackFailure = AtomicReference<ListenSessionError?>(null)
        val reconnectOrPlaybackFailure = {
            playbackFailure.get()?.let(StreamResult::Fatal) ?: StreamResult.Reconnect
        }
        val playbackFailureOr: (ListenSessionError) -> StreamResult = { fallback ->
            StreamResult.Fatal(playbackFailure.get() ?: fallback)
        }
        val failPlayback: (ListenSessionError) -> Unit = { type ->
            playbackFailure.compareAndSet(null, type)
            streamRunning.set(false)
            try {
                socket.close()
            } catch (e: IOException) {
                Log.d(TAG, "Failed to close socket after playback failure", e)
            }
        }
        val playbackThread = Thread {
            val decodedBuffer = ShortArray(FrameCodec.MAX_G711_AUDIO_SIZE)
            val concealmentBuffer = ShortArray(AudioFrameTiming.FRAME_SAMPLES)
            val concealer = PacketLossConcealer()
            var sinkMuted = false
            Log.i(TAG, "Starting playback from jitter buffer")
            try {
                playbackLoop@ while (streamRunning.get() && isWorkerActive(claim) && !Thread.currentThread().isInterrupted) {
                    val requestedMute = ListenServiceRepository.muted.value
                    if (requestedMute != sinkMuted) {
                        try {
                            audioSink.setMuted(requestedMute)
                        } catch (e: RuntimeException) {
                            Log.w(TAG, "Failed to apply mute state to audio sink", e)
                        }
                        sinkMuted = requestedMute
                    }
                    val jitterFrame = jitterBuffer.getFrame(AudioFrameTiming.FRAME_DURATION_MS.toLong())
                    if (jitterFrame != null && jitterFrame.gapBefore > 0) {
                        // Only conceal gaps observed by the authenticated receiver,
                        // not local latency trimming or known heartbeat frames.
                        val gapToConceal = jitterFrame.gapBefore.coerceAtMost(MAX_SEQUENCE_GAP_CONCEAL_FRAMES)
                        for (concealed in 0 until gapToConceal) {
                            val concealedSamples = concealer.concealInto(concealmentBuffer)
                            val concealWrite = writeAllAudioSamples(
                                sampleCount = concealedSamples,
                                write = { offset, count ->
                                    audioSink.write(concealmentBuffer, offset, count)
                                },
                                elapsedRealtime = audioWriteElapsedRealtime,
                                pauseAfterNoProgress = audioWriteRetryPause
                            )
                            if (concealWrite != AudioWriteResult.Complete) {
                                jitterBuffer.releaseFrame(jitterFrame)
                                if (concealWrite == AudioWriteResult.Interrupted) break@playbackLoop
                                failPlayback(ListenSessionError.Playback)
                                break@playbackLoop
                            }
                        }
                        if (jitterFrame.gapBefore > gapToConceal) {
                            Log.i(
                                TAG,
                                "Skipped ${jitterFrame.gapBefore - gapToConceal} frame(s) after a large sequence gap at ${jitterFrame.seqNum}"
                            )
                        } else {
                            Log.d(TAG, "Concealed ${jitterFrame.gapBefore} missing frame(s) before sequence ${jitterFrame.seqNum}")
                        }
                    }
                    val realFrame = jitterFrame != null
                    val playbackBuffer: ShortArray
                    val sampleCount: Int
                    if (jitterFrame != null) {
                        try {
                            playbackBuffer = decodedBuffer
                            sampleCount = AudioCodecDefines.CODEC.decode(
                                decodedBuffer,
                                jitterFrame.ulawData,
                                jitterFrame.ulawLength,
                                jitterFrame.ulawOffset
                            )
                        } catch (e: RuntimeException) {
                            Log.e(TAG, "Audio frame decoding failed", e)
                            jitterBuffer.releaseFrame(jitterFrame)
                            failPlayback(ListenSessionError.Decoding)
                            break@playbackLoop
                        }
                        if (sampleCount <= 0) {
                            Log.e(TAG, "Audio decoder produced no samples")
                            jitterBuffer.releaseFrame(jitterFrame)
                            failPlayback(ListenSessionError.Decoding)
                            break@playbackLoop
                        }
                    } else {
                        if (!jitterBuffer.hasPlaybackStarted()) continue
                        playbackBuffer = concealmentBuffer
                        sampleCount = concealer.concealInto(concealmentBuffer)
                    }

                    val writeResult = writeAllAudioSamples(
                        sampleCount = sampleCount,
                        write = { offset, count ->
                            audioSink.write(playbackBuffer, offset, count)
                        },
                        elapsedRealtime = audioWriteElapsedRealtime,
                        pauseAfterNoProgress = audioWriteRetryPause
                    )
                    if (realFrame) {
                        jitterBuffer.releaseFrame(jitterFrame)
                    }
                    when (writeResult) {
                        AudioWriteResult.Complete -> {
                            if (!realFrame) continue
                            val concealmentSamples = sampleCount.coerceAtMost(AudioFrameTiming.FRAME_SAMPLES)
                            concealer.onRealFrame(
                                decodedBuffer,
                                concealmentSamples,
                                sampleCount - concealmentSamples
                            )
                            val delivered = synchronized(sessionStateLock) {
                                if (isWorkerActive(claim) && !terminalFailure && streamRunning.get() &&
                                    deliveryHealth.markDelivered()
                                ) {
                                    volumeHistory.onAudioData(decodedBuffer, 0, sampleCount)
                                    ListenServiceRepository.updateLiveCueLevel(
                                        liveLoudEnvelope.onFrame(
                                            decodedBuffer,
                                            0,
                                            sampleCount,
                                            jitterFrame?.let { it.timestampMs.toLong() } ?: 0L
                                        )
                                    )
                                    verifiedAudioThisConnection.set(true)
                                    lossAlertSent = false
                                    redeliveryTracker.markRecovered(claim)
                                    ListenServiceRepository.updateListening()
                                    cancelAlertNotification()
                                    true
                                } else {
                                    false
                                }
                            }
                            if (delivered && isWorkerActive(claim)) {
                                loudSoundDetector?.let { detector ->
                                    processLoudSoundFrame(detector, decodedBuffer, sampleCount)
                                }
                                notifyUiThrottled()
                            }
                        }
                        AudioWriteResult.Failed,
                        AudioWriteResult.Stalled -> {
                            Log.e(TAG, "AudioTrack failed to write a complete decoded frame: $writeResult")
                            failPlayback(ListenSessionError.Playback)
                            break@playbackLoop
                        }
                        AudioWriteResult.Interrupted -> break@playbackLoop
                    }
                }
            } catch (e: InterruptedException) {
                Log.d(TAG, "Playback thread interrupted")
                Thread.currentThread().interrupt()
            } catch (e: RuntimeException) {
                Log.e(TAG, "Playback thread failed", e)
                failPlayback(ListenSessionError.Playback)
            } finally {
                if (streamRunning.get() && isWorkerActive(claim)) {
                    Log.e(TAG, "Playback worker stopped unexpectedly")
                    failPlayback(ListenSessionError.Playback)
                }
            }
        }

        try {
            playbackThread.start()
            val senderClock = SenderTimestampClock()
            while (streamRunning.get() && isWorkerActive(claim) && !Thread.currentThread().isInterrupted) {
                val header = try {
                    FrameHeader.readInto(inputStream, headerBuffer)
                } catch (e: SocketTimeoutException) {
                    Log.w(TAG, "Timed out while reading frame header; reconnecting")
                    return reconnectOrPlaybackFailure()
                } ?: run {
                    Log.e(TAG, "Failed to read frame header")
                    return playbackFailure.get()?.let(StreamResult::Fatal) ?: StreamResult.Reconnect
                }

                if (!FrameCodec.isValidHeader(header)) {
                    Log.e(TAG, "Rejected frame with invalid flags or payload length")
                    return playbackFailureOr(ListenSessionError.Decoding)
                }
                val sequenceDecision = frameSequence.classify(header.seqNum)
                if (sequenceDecision is FrameSequenceDecision.Replay ||
                    sequenceDecision is FrameSequenceDecision.InvalidFirst
                ) {
                    Log.e(TAG, "Rejected replayed or invalid initial frame sequence")
                    return playbackFailureOr(ListenSessionError.Decoding)
                }

                var bytesRead = 0
                while (bytesRead < header.payloadLength) {
                    val chunk = inputStream.read(
                        encryptedPayloadBuffer,
                        bytesRead,
                        header.payloadLength - bytesRead
                    )
                    if (chunk < 0) {
                        Log.e(TAG, "Incomplete payload read")
                        return playbackFailure.get()?.let(StreamResult::Fatal) ?: StreamResult.Reconnect
                    }
                    bytesRead += chunk
                }

                header.writeTo(associatedDataBuffer, 0)
                val plaintext = try {
                    FrameCodec.decodeFrameInto(
                        header,
                        encryptedPayloadBuffer,
                        0,
                        header.payloadLength,
                        sessionInfo.streamKey,
                        sessionInfo.sessionId,
                        associatedDataBuffer,
                        plaintextBuffer
                    )
                } catch (e: RuntimeException) {
                    Log.e(TAG, "Failed to decode frame", e)
                    return playbackFailureOr(ListenSessionError.Decoding)
                }
                    ?: run {
                        Log.e(TAG, "Failed to decode frame")
                        return playbackFailureOr(ListenSessionError.Decoding)
                    }

                val acceptedSequence = frameSequence.acceptAuthenticated(header.seqNum)
                if (acceptedSequence is FrameSequenceDecision.InvalidFirst ||
                    acceptedSequence is FrameSequenceDecision.Replay
                ) {
                    Log.e(TAG, "Stream sequence space exhausted")
                    return playbackFailureOr(ListenSessionError.Decoding)
                }
                if (acceptedSequence is FrameSequenceDecision.ForwardGap) {
                    Log.w(
                        TAG,
                        "Authenticated stream sequence gap: ${acceptedSequence.missingFrames} value(s) skipped"
                    )
                }

                if (plaintext.isHeartbeat) {
                    Log.d(TAG, "Received authenticated heartbeat frame")
                    continue
                }

                val receiveTime = SystemClock.elapsedRealtime()
                val frameAge = senderClock.frameAgeMillis(receiveTime, plaintext.timestampMs)
                if (frameAge > AudioCodecDefines.MAX_FRAME_AGE_MS) {
                    Log.d(TAG, "Dropping stale frame: ${frameAge}ms old")
                    continue
                }

                val addResult = synchronized(sessionStateLock) {
                    jitterBuffer.addFrameFromScratch(
                        plaintextBuffer,
                        0,
                        plaintext.plaintextLength,
                        header.seqNum,
                        plaintext.timestampMs,
                        receiveTime,
                        gapBefore = (acceptedSequence as? FrameSequenceDecision.ForwardGap)?.missingFrames ?: 0
                    )
                }
                // Dropping queued audio bounds latency; it does not prove that
                // delivery stopped. The watchdog judges actual delivery age.
                if (addResult != JitterBuffer.AddResult.Accepted) {
                    val droppedFrames = jitterBuffer.getDroppedFrameCount()
                    if (addResult.indicatesOverflow() &&
                        (droppedFrames == 1 || droppedFrames % JITTER_OVERFLOW_LOG_INTERVAL == 0)
                    ) {
                        Log.w(TAG, "Jitter buffer full; dropped $droppedFrames frame(s) total")
                    }
                }
            }

            return playbackFailure.get()?.let(StreamResult::Fatal)
                ?: if (isWorkerActive(claim)) StreamResult.Reconnect else StreamResult.Stopped
        } catch (e: Exception) {
            Log.e(TAG, "Connection failed", e)
            return playbackFailure.get()?.let(StreamResult::Fatal)
                ?: if (isWorkerActive(claim)) StreamResult.Reconnect else StreamResult.Stopped
        } finally {
            streamRunning.set(false)
            playbackThread.interrupt()
            try {
                playbackThread.join(1000)
            } catch (e: InterruptedException) {
                Log.d(TAG, "Interrupted while waiting for playback thread to stop")
                Thread.currentThread().interrupt()
            }
            jitterBuffer.clear()
            try {
                audioSink.stop()
            } catch (e: IllegalStateException) {
                Log.d(TAG, "AudioTrack already stopped")
            }
            audioSink.release()
            try {
                socket.close()
            } catch (e: IOException) {
                Log.d(TAG, "Failed to close socket", e)
            }
            clearCurrentSocket(socket)
        }
    }

    /** Called under sessionStateLock so the watchdog and terminal errors share one alert per outage. */
    private fun raiseAlertOnce(alert: ListenAlert) {
        if (lossAlertSent) return
        lossAlertSent = true
        try {
            notificationManager.notify(ALERT_NOTIFICATION_ID, buildAlertNotification(alert.title, alert.text))
            alertNotificationVisible = true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to post $alert notification", e)
        }
        try {
            playAlertTone()
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to play $alert tone", e)
        }
    }

    private fun playMediaAlert() {
        requestAudioFocus()
        val mp = MediaPlayer.create(this, R.raw.upward_beep_chromatic_fifths, monitoringAudioAttributes, 0)
        if (mp != null) {
            Log.i(TAG, "Playing alert")
            mp.setOnCompletionListener { obj: MediaPlayer -> obj.release() }
            mp.start()
        } else {
            Log.e(TAG, "Failed to play alert")
        }
    }

    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        val result = audioManager.requestAudioFocus(audioFocusRequest)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!hasAudioFocus) {
            Log.w(TAG, "Audio focus request was not granted: $result")
        }
    }

    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        audioManager.abandonAudioFocusRequest(audioFocusRequest)
        hasAudioFocus = false
    }

    companion object {
        private const val TAG = "ListenService"
        const val CHANNEL_ID = TAG
        const val ALERT_CHANNEL_ID = "connection_lost_alert"
        const val LOUD_SOUND_CHANNEL_ID = "loud_sound"
        const val LOUD_SOUND_VIBRATE_CHANNEL_ID = "loud_sound_vibrate"
        const val ID = 902938409
        private const val ALERT_NOTIFICATION_ID = 902938410
        private const val LOUD_SOUND_NOTIFICATION_ID = 902938411
        private const val ALERT_REQUEST_CODE = 1
        private const val LOUD_SOUND_REQUEST_CODE = 2
        private val LOUD_SOUND_VIBRATION_PATTERN = longArrayOf(0, 400, 200, 400, 200, 400)
        private const val FOREGROUND_REQUEST_CODE = 0
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val SOCKET_READ_TIMEOUT_MS = 1000
        private const val AUTH_TIMEOUT_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val DELIVERY_HEALTH_POLL_MS = 250L
        private const val UI_UPDATE_INTERVAL_MS = 250L
        private const val AUDIO_WRITE_RETRY_MS = 5L
        private const val JITTER_OVERFLOW_LOG_INTERVAL = 50
        private const val MAX_SEQUENCE_GAP_CONCEAL_FRAMES = 10
        private const val MAX_AUDIO_TRACK_BUFFER_BYTES = 128_000
        private val VALID_PORT_RANGE = 1..65535
    }

    private data class ListenConnection(
        val requestId: String?,
        val address: String,
        val port: Int,
        val name: String,
        val pairingCode: CharArray,
        val expectedIdentity: ExpectedChildIdentity?,
        val rememberAfterAuthentication: Boolean
    )

    private sealed interface ConnectionResolution {
        data class Available(val connection: ListenConnection) : ConnectionResolution
        data object Missing : ConnectionResolution
        data object CredentialUnavailable : ConnectionResolution
        data object CredentialCorrupt : ConnectionResolution
    }
}
