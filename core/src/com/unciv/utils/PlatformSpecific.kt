package com.unciv.utils

import java.io.File
import java.util.Locale

interface PlatformSpecific {

    /** Whether online multiplayer transport features are available on this platform. */
    val supportsOnlineMultiplayer: Boolean get() = true

    /** Notifies player that his multiplayer turn started */
    fun notifyTurnStarted() {}

    /** Install system audio hooks */
    fun installAudioHooks() {}

    /** If not null, this is the path to the directory in which to store the local files - mods, saves, maps, etc */
    var customDataDirectory: String?

    /** If the OS localizes all error messages, this should provide a lookup */
    fun getSystemErrorMessage(errorCode: Int): String? = null

    /** Completed garbage collections, or null when the platform does not expose this metric. */
    fun getGcCount(): Int?

    /** Get system locale, on Android 13+ app-specific locale */
    fun getDefaultLocale(): Locale = Locale.getDefault()

    // region Unciv Online: in-game APK update (com.unciv.online.AppUpdater) - Android only

    /** Whether this platform can download and install the APK published on our server */
    val supportsAppUpdate: Boolean get() = false

    /** Where the APK of [build] is downloaded to (its folder holds only update downloads); null when unsupported */
    fun appUpdateFile(build: Int): File? = null

    /** Whether the system lets this app install packages (Android 8+: "Install unknown apps" for this app) */
    fun canInstallAppUpdate(): Boolean = false

    /** Opens the system setting where the player allows this app to install packages */
    fun openAppUpdatePermissionSettings() {}

    /** Hands [apk] to the system installer, which asks the player to confirm; false when it could not be started */
    fun installAppUpdate(apk: File): Boolean = false

    // endregion
}
