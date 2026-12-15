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
import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LoudSoundAlertPreferencesTest {
    private lateinit var application: Application

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        application.getSharedPreferences(
            OpenBabyphoneApplication.SETTINGS_PREFS_NAME,
            Context.MODE_PRIVATE
        ).edit().clear().commit()
    }

    @Test
    fun `alert and vibration default to off`() {
        assertFalse(LoudSoundAlertPreferences.readEnabled(application))
        assertFalse(LoudSoundAlertPreferences.readVibration(application))
    }

    @Test
    fun `alert and vibration persist independently`() {
        assertTrue(LoudSoundAlertPreferences.writeEnabled(application, true))
        assertTrue(LoudSoundAlertPreferences.readEnabled(application))
        assertFalse(LoudSoundAlertPreferences.readVibration(application))

        assertTrue(LoudSoundAlertPreferences.writeVibration(application, true))
        assertTrue(LoudSoundAlertPreferences.readVibration(application))

        assertTrue(LoudSoundAlertPreferences.writeEnabled(application, false))
        assertFalse(LoudSoundAlertPreferences.readEnabled(application))
        assertTrue(LoudSoundAlertPreferences.readVibration(application))
    }
}
