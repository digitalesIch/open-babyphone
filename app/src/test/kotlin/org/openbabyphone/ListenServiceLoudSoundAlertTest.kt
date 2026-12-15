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
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openbabyphone.audio.AudioFrameTiming
import org.openbabyphone.audio.LoudSoundConfig
import org.openbabyphone.audio.LoudSoundDetector
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ListenServiceLoudSoundAlertTest {
    private lateinit var application: Application
    private lateinit var notificationManager: NotificationManager

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        application.getSharedPreferences(
            OpenBabyphoneApplication.SETTINGS_PREFS_NAME,
            Context.MODE_PRIVATE
        ).edit().clear().commit()
        notificationManager = application.getSystemService(NotificationManager::class.java)
    }

    @Test
    fun `creates both silent loud sound channels up front`() {
        val controller = Robolectric.buildService(ListenService::class.java).create()

        val silent = notificationManager.getNotificationChannel(ListenService.LOUD_SOUND_CHANNEL_ID)
        val vibrate = notificationManager.getNotificationChannel(
            ListenService.LOUD_SOUND_VIBRATE_CHANNEL_ID
        )
        assertNotNull("Silent loud-sound channel must exist", silent)
        assertNotNull("Vibrating loud-sound channel must exist", vibrate)
        val silentChannel = silent!!
        val vibrateChannel = vibrate!!
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, silentChannel.importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, vibrateChannel.importance)
        assertNull("Loud-sound channel must not play a sound", silentChannel.sound)
        assertNull("Vibrating loud-sound channel must not play a sound", vibrateChannel.sound)
        assertFalse(silentChannel.shouldVibrate())
        assertTrue(vibrateChannel.shouldVibrate())
        assertNotNull(vibrateChannel.vibrationPattern)
        assertEquals(Notification.VISIBILITY_PUBLIC, silentChannel.lockscreenVisibility)
        assertEquals(Notification.VISIBILITY_PUBLIC, vibrateChannel.lockscreenVisibility)
        assertNotNull(
            "Connection alert channel stays separate",
            notificationManager.getNotificationChannel(ListenService.ALERT_CHANNEL_ID)
        )

        controller.destroy()
    }

    @Test
    fun `no alert is posted without opt-in`() {
        val controller = Robolectric.buildService(ListenService::class.java).create()
        val service = controller.get()
        val detector = newDetector()

        repeat(SUSTAIN_FRAMES + 5) {
            service.processLoudSoundFrame(detector, loudFrame(), loudFrame().size)
        }

        assertNull(loudSoundNotification())
        controller.destroy()
    }

    @Test
    fun `opt-in posts a silent public alert and clears it when the condition ends`() {
        assertTrue(LoudSoundAlertPreferences.writeEnabled(application, true))
        val controller = Robolectric.buildService(ListenService::class.java).create()
        val service = controller.get()
        val detector = newDetector()

        repeat(SUSTAIN_FRAMES - 1) {
            service.processLoudSoundFrame(detector, loudFrame(), loudFrame().size)
            assertNull("Alert must wait for the sustain window", loudSoundNotification())
        }
        service.processLoudSoundFrame(detector, loudFrame(), loudFrame().size)

        val alert = loudSoundNotification()
        assertNotNull("Alert must be posted after the sustain window", alert)
        val posted = alert!!
        assertEquals(ListenService.LOUD_SOUND_CHANNEL_ID, posted.channelId)
        assertEquals(
            application.getString(R.string.loud_sound_alert_title),
            posted.extras.getString(Notification.EXTRA_TITLE)
        )
        assertEquals(Notification.VISIBILITY_PUBLIC, posted.visibility)
        assertEquals(0, posted.flags and Notification.FLAG_TURN_SCREEN_ON)
        assertEquals(0, posted.flags and Notification.FLAG_SHOW_WHEN_LOCKED)
        assertNull("No full-screen intent may be attached", posted.fullScreenIntent)

        service.processLoudSoundFrame(detector, quietFrame(), quietFrame().size)

        assertNull("Alert must be cleared when the loud condition ends", loudSoundNotification())
        controller.destroy()
    }

    @Test
    fun `vibration opt-in posts to the vibrating channel`() {
        LoudSoundAlertPreferences.writeEnabled(application, true)
        LoudSoundAlertPreferences.writeVibration(application, true)
        val controller = Robolectric.buildService(ListenService::class.java).create()
        val service = controller.get()
        val detector = newDetector()

        repeat(SUSTAIN_FRAMES) {
            service.processLoudSoundFrame(detector, loudFrame(), loudFrame().size)
        }

        val alert = loudSoundNotification()
        assertNotNull(alert)
        assertEquals(ListenService.LOUD_SOUND_VIBRATE_CHANNEL_ID, alert!!.channelId)
        controller.destroy()
    }

    @Test
    fun `alert is cleared when the listen session ends`() {
        LoudSoundAlertPreferences.writeEnabled(application, true)
        val controller = Robolectric.buildService(ListenService::class.java).create()
        val service = controller.get()
        val detector = newDetector()
        repeat(SUSTAIN_FRAMES) {
            service.processLoudSoundFrame(detector, loudFrame(), loudFrame().size)
        }
        assertNotNull(loudSoundNotification())

        controller.destroy()

        assertNull("Alert must be cleared when the session ends", loudSoundNotification())
    }

    @Test
    fun `disabling the opt-in clears a visible alert and re-arms only after the sustain window`() {
        LoudSoundAlertPreferences.writeEnabled(application, true)
        val controller = Robolectric.buildService(ListenService::class.java).create()
        val service = controller.get()
        val detector = newDetector()
        repeat(SUSTAIN_FRAMES) {
            service.processLoudSoundFrame(detector, loudFrame(), loudFrame().size)
        }
        assertNotNull(loudSoundNotification())

        LoudSoundAlertPreferences.writeEnabled(application, false)
        service.processLoudSoundFrame(detector, loudFrame(), loudFrame().size)
        assertNull("Disabling the opt-in must remove the alert", loudSoundNotification())

        // Frames while disabled must not count towards the sustain window.
        LoudSoundAlertPreferences.writeEnabled(application, true)
        repeat(SUSTAIN_FRAMES - 1) {
            service.processLoudSoundFrame(detector, loudFrame(), loudFrame().size)
        }
        assertNull(loudSoundNotification())
        service.processLoudSoundFrame(detector, loudFrame(), loudFrame().size)
        assertNotNull(loudSoundNotification())
        controller.destroy()
    }

    private fun newDetector(): LoudSoundDetector = LoudSoundDetector(
        LoudSoundConfig(
            triggerThresholdDbfs = TEST_TRIGGER_DBFS,
            releaseThresholdDbfs = TEST_RELEASE_DBFS,
            sustainMs = TEST_SUSTAIN_MS,
            cooldownMs = 30_000L
        )
    )

    private fun loudFrame(): ShortArray =
        ShortArray(AudioFrameTiming.FRAME_SAMPLES) { LOUD_SAMPLE }

    private fun quietFrame(): ShortArray = ShortArray(AudioFrameTiming.FRAME_SAMPLES)

    private fun loudSoundNotification(): Notification? =
        shadowOf(notificationManager).activeNotifications.firstOrNull { entry ->
            entry.notification.channelId == ListenService.LOUD_SOUND_CHANNEL_ID ||
                entry.notification.channelId == ListenService.LOUD_SOUND_VIBRATE_CHANNEL_ID
        }?.notification

    private companion object {
        const val TEST_TRIGGER_DBFS = -20f
        const val TEST_RELEASE_DBFS = -26f
        const val TEST_SUSTAIN_MS = 200L
        const val SUSTAIN_FRAMES =
            (TEST_SUSTAIN_MS * AudioFrameTiming.SAMPLE_RATE_HZ / 1000 /
                AudioFrameTiming.FRAME_SAMPLES).toInt()
        const val LOUD_SAMPLE: Short = 20_000
    }
}
