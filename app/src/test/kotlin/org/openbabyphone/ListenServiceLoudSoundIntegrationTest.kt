/*
 * This file is part of Open Babyphone.
 *
 * Open Babyphone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.openbabyphone

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openbabyphone.audio.AudioFrameTiming
import org.openbabyphone.audio.AudioPlaybackSink
import org.openbabyphone.audio.FrameCodec
import org.openbabyphone.audio.LoudSoundConfig
import org.openbabyphone.service.ListenServiceRepository
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end wiring check: decoded PCM frames from the authenticated stream reach the
 * loud-sound detector and the opt-in setting decides whether a notification is posted.
 */
@RunWith(RobolectricTestRunner::class)
class ListenServiceLoudSoundIntegrationTest {
    private lateinit var application: Application

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        application.getSharedPreferences(TrustedChildStore.METADATA_PREFS_NAME, 0).edit().clear().commit()
        application.getSharedPreferences(ProtectedTrustedCredentialStore.PREFS_NAME, 0).edit().clear().commit()
        application.getSharedPreferences(
            OpenBabyphoneApplication.SETTINGS_PREFS_NAME,
            Application.MODE_PRIVATE
        ).edit().clear().commit()
        ActiveListenSessionRegistry.clearForTests()
        PendingConnections.store.clear()
        ListenServiceRepository.reset()
    }

    @After
    fun tearDown() {
        application.getSharedPreferences(TrustedChildStore.METADATA_PREFS_NAME, 0).edit().clear().commit()
        application.getSharedPreferences(ProtectedTrustedCredentialStore.PREFS_NAME, 0).edit().clear().commit()
        ActiveListenSessionRegistry.clearForTests()
        PendingConnections.store.clear()
        ListenServiceRepository.reset()
    }

    @Test
    fun `decoded loud frames post the alert only with opt-in and clear it when quiet`() {
        LoudSoundAlertPreferences.writeEnabled(application, true)
        ServerSocket(0).use { server ->
            val sendQuiet = CountDownLatch(1)
            val closeChild = CountDownLatch(1)
            val child = startAuthenticatedChild(server) { _, output, key, session ->
                writeFrames(
                    output, key, session, 0 until LOUD_FRAMES, encodeFrame(LOUD_SAMPLES)
                )
                check(sendQuiet.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                writeFrames(
                    output,
                    key,
                    session,
                    LOUD_FRAMES until LOUD_FRAMES + QUIET_FRAMES,
                    encodeFrame(QUIET_SAMPLES)
                )
                check(closeChild.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            }
            val intent = listenIntent(server.localPort)
            val controller = Robolectric.buildService(ListenService::class.java, intent).create()
            val service = controller.get()
            val alertCheckpoint = CountDownLatch(1)
            val quietCheckpoint = CountDownLatch(1)
            service.audioPlaybackFactory = {
                CheckpointSink(
                    checkpoints = listOf(
                        ALERT_CHECK_FRAMES to alertCheckpoint,
                        LOUD_FRAMES + QUIET_FRAMES to quietCheckpoint
                    )
                )
            }
            service.loudSoundConfigProvider = {
                LoudSoundConfig(
                    triggerThresholdDbfs = TEST_TRIGGER_DBFS,
                    releaseThresholdDbfs = TEST_RELEASE_DBFS,
                    sustainMs = TEST_SUSTAIN_MS,
                    cooldownMs = TEST_COOLDOWN_MS
                )
            }
            try {
                service.onStartCommand(intent, 0, 1)
                assertTrue(
                    "Playback should deliver the loud frames",
                    alertCheckpoint.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                )
                val alert = loudSoundNotification()
                assertNotNull("Loud-sound alert should be posted after sustained loud frames", alert)
                val posted = alert!!
                assertEquals(ListenService.LOUD_SOUND_CHANNEL_ID, posted.channelId)
                assertEquals(
                    application.getString(R.string.loud_sound_alert_title),
                    posted.extras.getString(Notification.EXTRA_TITLE)
                )

                sendQuiet.countDown()
                assertTrue(
                    "Playback should deliver the quiet frames",
                    quietCheckpoint.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                )
                assertNull(
                    "Alert should clear once the level drops below release",
                    loudSoundNotification()
                )
            } finally {
                sendQuiet.countDown()
                closeChild.countDown()
                controller.destroy()
                child.thread.join(CHILD_JOIN_TIMEOUT_MILLIS)
            }
            assertFalse(child.thread.isAlive)
            child.failure.get()?.let { failure ->
                if (failure !is java.net.SocketException) throw failure
            }
        }
    }

    @Test
    fun `default configuration does not arm the alert even with the opt-in on`() {
        LoudSoundAlertPreferences.writeEnabled(application, true)
        ServerSocket(0).use { server ->
            val closeChild = CountDownLatch(1)
            val child = startAuthenticatedChild(server) { _, output, key, session ->
                writeFrames(
                    output, key, session, 0 until LOUD_FRAMES, encodeFrame(LOUD_SAMPLES)
                )
                check(closeChild.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            }
            val intent = listenIntent(server.localPort)
            val controller = Robolectric.buildService(ListenService::class.java, intent).create()
            val service = controller.get()
            val framesWritten = CountDownLatch(LOUD_FRAMES)
            service.audioPlaybackFactory = {
                CheckpointSink(checkpoints = listOf(LOUD_FRAMES to framesWritten))
            }
            try {
                service.onStartCommand(intent, 0, 1)
                assertTrue(
                    "Playback should deliver the loud frames",
                    framesWritten.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                )
                assertNull(
                    "Alert must stay disarmed without measured thresholds (ADR 0001, #128-3)",
                    loudSoundNotification()
                )
            } finally {
                closeChild.countDown()
                controller.destroy()
                child.thread.join(CHILD_JOIN_TIMEOUT_MILLIS)
            }
            child.failure.get()?.let { failure ->
                if (failure !is java.net.SocketException) throw failure
            }
        }
    }

    private fun loudSoundNotification(): Notification? {
        val manager = application.getSystemService(NotificationManager::class.java)
        return shadowOf(manager).activeNotifications.firstOrNull { entry ->
            entry.notification.channelId == ListenService.LOUD_SOUND_CHANNEL_ID ||
                entry.notification.channelId == ListenService.LOUD_SOUND_VIBRATE_CHANNEL_ID
        }?.notification
    }

    private fun listenIntent(port: Int): Intent {
        val requestId = PendingConnections.store.put(
            PendingConnection(
                address = "127.0.0.1",
                port = port,
                name = "Nursery",
                pairingCode = PAIRING_CODE.toCharArray(),
                expectedChildId = CHILD_ID,
                expectedPairingId = PAIRING_ID
            )
        )
        return Intent(application, ListenService::class.java)
            .putExtra("requestId", requestId)
            .putExtra("expectedChildId", CHILD_ID)
            .putExtra("expectedPairingId", PAIRING_ID)
    }

    private fun startAuthenticatedChild(
        server: ServerSocket,
        stream: (Socket, OutputStream, ByteArray, ByteArray) -> Unit
    ): ChildHandle {
        val failure = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = CHILD_SOCKET_TIMEOUT_MILLIS.toInt()
                    val sessionId = ByteArray(CryptoHelper.SESSION_ID_SIZE) { 2 }
                    val salt = ByteArray(CryptoHelper.SALT_SIZE) { 1 }
                    val hello = Handshake.createChildHello(
                        ChildDeviceIdentity(CHILD_ID, PAIRING_ID),
                        sessionId,
                        salt,
                        ByteArray(CryptoHelper.CHALLENGE_SIZE) { 3 }
                    )
                    val output = socket.getOutputStream()
                    Handshake.writeChildHello(output, hello)
                    val response = checkNotNull(Handshake.readParentResponse(socket.getInputStream()))
                    val baseKey = CryptoHelper.deriveKey(PAIRING_CODE, salt)
                    val authKey = CryptoHelper.deriveAuthKey(baseKey)
                    val streamKey = CryptoHelper.deriveStreamKey(baseKey, Handshake.streamKeyContext(hello))
                    try {
                        check(Handshake.verifyParentResponse(hello, response, authKey))
                        Handshake.writeChildAck(
                            output,
                            Handshake.createChildAck(
                                hello,
                                response,
                                0,
                                authKey,
                                ByteArray(CryptoHelper.NONCE_SIZE) { 4 }
                            )
                        )
                        stream(socket, output, streamKey, sessionId)
                    } finally {
                        streamKey.fill(0)
                        authKey.fill(0)
                        baseKey.fill(0)
                    }
                }
            } catch (throwable: Throwable) {
                failure.set(throwable)
            }
        }.also(Thread::start)
        return ChildHandle(thread, failure)
    }

    private fun writeFrames(
        output: OutputStream,
        streamKey: ByteArray,
        sessionId: ByteArray,
        sequences: IntRange,
        ulawFrame: ByteArray
    ) {
        sequences.forEach { sequence ->
            output.write(
                FrameCodec.encodeFrame(
                    ulawFrame,
                    sequence,
                    sequence * AudioFrameTiming.FRAME_DURATION_MS,
                    streamKey,
                    sessionId
                )
            )
            output.flush()
            // Pace the child so the 6-frame jitter buffer does not overflow and every
            // frame actually reaches the playback loop (and the detector).
            Thread.sleep(FRAME_PACING_MS)
        }
        output.flush()
    }

    private fun encodeFrame(samples: ShortArray): ByteArray {
        val encoded = ByteArray(samples.size)
        AudioCodecDefines.CODEC.encode(samples, samples.size, encoded, 0)
        return encoded
    }

    private data class ChildHandle(
        val thread: Thread,
        val failure: AtomicReference<Throwable?>
    )

    private class CheckpointSink(
        private val checkpoints: List<Pair<Int, CountDownLatch>>
    ) : AudioPlaybackSink {
        private var writes = 0

        override fun start() = Unit

        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            writes += 1
            checkpoints.forEach { (target, latch) ->
                if (writes >= target) latch.countDown()
            }
            return count
        }

        override fun stop() = Unit
        override fun setMuted(muted: Boolean) = Unit
        override fun release() = Unit
    }

    private companion object {
        const val PAIRING_CODE = "ABCDEF12"
        const val CHILD_ID = "abcdefghijklmnop"
        const val PAIRING_ID = "1234567890abcdef"
        const val TEST_TIMEOUT_SECONDS = 8L
        const val FRAME_PACING_MS = 15L
        const val CHILD_SOCKET_TIMEOUT_MILLIS = 5_000L
        const val CHILD_JOIN_TIMEOUT_MILLIS = 7_000L
        const val TEST_TRIGGER_DBFS = -20f
        const val TEST_RELEASE_DBFS = -26f
        const val TEST_SUSTAIN_MS = 200L
        const val TEST_COOLDOWN_MS = 1_000L
        const val LOUD_FRAMES = 24
        const val ALERT_CHECK_FRAMES = 16
        const val QUIET_FRAMES = 10
        val LOUD_SAMPLES = ShortArray(AudioFrameTiming.FRAME_SAMPLES) { index ->
            if (index % 2 == 0) 20_000 else -20_000
        }
        val QUIET_SAMPLES = ShortArray(AudioFrameTiming.FRAME_SAMPLES)
    }
}
