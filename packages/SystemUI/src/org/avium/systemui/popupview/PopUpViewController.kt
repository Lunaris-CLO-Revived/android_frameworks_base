/*
 * Copyright (C) 2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.systemui.popupview

import android.content.Context
import android.content.res.Configuration
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.SystemProperties
import android.os.UserHandle
import android.provider.Settings
import android.text.TextUtils

/**
 * SystemUI helper that tracks Pop-Up View notification-jump settings and blacklist per user and
 * orientation, with zero direct coupling to SystemUI Dagger internals so it compiles cleanly in
 * the standalone {@code avium-popupview-shell} static library.
 */
class PopUpViewController(
    private val context: Context,
    mainHandler: Handler,
    initialUserId: Int = UserHandle.USER_CURRENT
) {

    companion object {
        private const val SETTING_JUMP_PORTRAIT = "pop_up_notification_jump_portrait"
        private const val SETTING_JUMP_LANDSCAPE = "pop_up_notification_jump_landscape"
        private const val SETTING_BLACKLIST = "pop_up_notification_blacklist"

        private val FEATURE_SUPPORTED: Boolean =
            SystemProperties.getBoolean("ro.avium.feature.pop_up_view", true)

        private val SYSTEM_BLACKLIST: Set<String> = setOf(
            "android",
            "com.android.chrome",
            "com.android.packageinstaller",
            "com.google.android.gms",
            "com.google.android.packageinstaller"
        )
    }

    @Volatile
    private var currentUserId: Int = initialUserId

    @Volatile
    private var notificationJumpPortrait: Boolean = false

    @Volatile
    private var notificationJumpLandscape: Boolean = false

    @Volatile
    private var userBlacklist: Set<String> = emptySet()

    @Volatile
    private var isLandscape: Boolean =
        context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private val settingsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            when (uri?.lastPathSegment) {
                SETTING_JUMP_PORTRAIT -> updateNotificationJumpPortrait()
                SETTING_JUMP_LANDSCAPE -> updateNotificationJumpLandscape()
                SETTING_BLACKLIST -> updateNotificationBlacklist()
                else -> updateAllSettings()
            }
        }
    }

    init {
        if (FEATURE_SUPPORTED) {
            val resolver = context.contentResolver
            resolver.registerContentObserver(
                Settings.System.getUriFor(SETTING_JUMP_PORTRAIT),
                false,
                settingsObserver,
                UserHandle.USER_ALL
            )
            resolver.registerContentObserver(
                Settings.System.getUriFor(SETTING_JUMP_LANDSCAPE),
                false,
                settingsObserver,
                UserHandle.USER_ALL
            )
            resolver.registerContentObserver(
                Settings.System.getUriFor(SETTING_BLACKLIST),
                false,
                settingsObserver,
                UserHandle.USER_ALL
            )
            updateAllSettings()
        }
    }

    fun onUserChanged(newUserId: Int) {
        currentUserId = newUserId
        updateAllSettings()
    }

    fun onConfigChanged(newConfig: Configuration?) {
        if (newConfig != null) {
            isLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
    }

    fun destroy() {
        context.contentResolver.unregisterContentObserver(settingsObserver)
    }

    fun isPackageBlacklisted(packageName: String?): Boolean {
        if (TextUtils.isEmpty(packageName)) {
            return false
        }
        return SYSTEM_BLACKLIST.contains(packageName) || userBlacklist.contains(packageName)
    }

    fun shouldJumpNotificationWithPopUp(): Boolean {
        if (!FEATURE_SUPPORTED) {
            return false
        }
        return if (isLandscape) notificationJumpLandscape else notificationJumpPortrait
    }

    fun shouldJumpNotificationWithPopUp(packageName: String?): Boolean {
        return shouldJumpNotificationWithPopUp() && !isPackageBlacklisted(packageName)
    }

    private fun updateAllSettings() {
        updateNotificationJumpPortrait()
        updateNotificationJumpLandscape()
        updateNotificationBlacklist()
    }

    private fun updateNotificationJumpPortrait() {
        notificationJumpPortrait = Settings.System.getIntForUser(
            context.contentResolver,
            SETTING_JUMP_PORTRAIT,
            0,
            currentUserId
        ) == 1
    }

    private fun updateNotificationJumpLandscape() {
        notificationJumpLandscape = Settings.System.getIntForUser(
            context.contentResolver,
            SETTING_JUMP_LANDSCAPE,
            0,
            currentUserId
        ) == 1
    }

    private fun updateNotificationBlacklist() {
        val raw = Settings.System.getStringForUser(
            context.contentResolver,
            SETTING_BLACKLIST,
            currentUserId
        )
        if (TextUtils.isEmpty(raw)) {
            userBlacklist = emptySet()
            return
        }
        userBlacklist = raw.split(";").filter { it.isNotEmpty() }.toSet()
    }
}
