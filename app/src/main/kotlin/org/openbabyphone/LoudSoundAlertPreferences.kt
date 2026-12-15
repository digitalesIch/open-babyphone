/*
 * This file is part of Open Babyphone.
 *
 * Open Babyphone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.openbabyphone

import android.content.Context

data class LoudSoundAlertSettings(
    val enabled: Boolean,
    val vibration: Boolean
)

/**
 * Opt-in settings for the off-screen loud-sound alert. Both switches default
 * to off; [vibration] is a second opt-in and only effective while [enabled]
 * is on.
 */
object LoudSoundAlertPreferences {
    const val KEY_ENABLED = "loud_sound_alert_enabled"
    const val KEY_VIBRATION = "loud_sound_alert_vibration"

    fun read(context: Context): LoudSoundAlertSettings {
        val prefs = context.getSharedPreferences(
            OpenBabyphoneApplication.SETTINGS_PREFS_NAME,
            Context.MODE_PRIVATE
        )
        return LoudSoundAlertSettings(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            vibration = prefs.getBoolean(KEY_VIBRATION, false)
        )
    }

    fun readEnabled(context: Context): Boolean = read(context).enabled

    fun readVibration(context: Context): Boolean = read(context).vibration

    fun writeEnabled(context: Context, enabled: Boolean): Boolean = context.getSharedPreferences(
        OpenBabyphoneApplication.SETTINGS_PREFS_NAME,
        Context.MODE_PRIVATE
    ).edit().putBoolean(KEY_ENABLED, enabled).commit()

    fun writeVibration(context: Context, vibration: Boolean): Boolean = context.getSharedPreferences(
        OpenBabyphoneApplication.SETTINGS_PREFS_NAME,
        Context.MODE_PRIVATE
    ).edit().putBoolean(KEY_VIBRATION, vibration).commit()
}
