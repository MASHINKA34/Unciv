package com.unciv.online.shared

/**
 * Unciv Online: rules of the in-game APK update, shared by the client (core) and the server.
 *
 * The server compiles this folder as an extra source root (see server/build.gradle.kts), so both sides always agree
 * on header names, markers and on who is refused. Plain Kotlin only - no Unciv, libGDX or Ktor classes in here.
 *
 * Who is refused ([judge]): when the host published an APK build (publish-update.ps1), an Android app with a lower
 * build may not open lobbies or download a whole multiplayer game. Sending a finished turn, the short `_Preview`
 * file ("whose turn is it"), `/isalive`, `/auth`, the chat and the update itself stay open, so no turn gets lost
 * and the background "your turn" notification keeps working. Apps from before the update feature send no headers
 * and count as Android build 0. Other platforms (the desktop game) are never refused.
 */
object OnlineUpdateRules {
    /** Build number of the client app ([com.unciv.online.OnlineBuildConfig.BUILD_NUMBER]) */
    const val BUILD_HEADER = "X-Unciv-Online-Build"
    /** "android", "desktop", ... - only Android is ever refused */
    const val PLATFORM_HEADER = "X-Unciv-Online-Platform"
    const val PLATFORM_ANDROID = "android"

    /** Same text as the server's missing/wrong key marker: apps from before stage 7 show "ask the host for the current APK" for it */
    const val BAD_KEY_MARKER = "unciv-online-bad-key"
    /** Newer apps recognize this marker (followed by `build=N`) and offer the update instead of an error */
    const val UPDATE_REQUIRED_MARKER = "unciv-online-update-required"

    /** GET: JSON with build, versionName, size and sha256 of the published Android build; 204 when nothing is published */
    const val UPDATE_INFO_PATH = "/update/android"
    /**
     * GET: the published APK file. Resumable: with `Range: bytes=N-` the server answers 206 with the bytes from N on
     * ([rangeRequest], [parseRangeStart], [contentRange]); without it - 200 and the whole file.
     */
    const val UPDATE_APK_PATH = "/update/android/apk"

    private const val PREVIEW_SUFFIX = "_Preview"
    private val requiredBuildRegex = Regex("""$UPDATE_REQUIRED_MARKER build=(\d+)""")
    private val openRangeRegex = Regex("""^bytes=(\d+)-$""")

    /** Value of the `Range` header asking for the file from byte [start] (0-based) to its end */
    fun rangeRequest(start: Long): String = "bytes=$start-"

    /**
     * The first byte asked for by a `Range` header of the form `bytes=N-` (what [rangeRequest] sends); null for a missing
     * header and for every other form (closed or suffix ranges, several ranges, garbage) - those get the whole file.
     */
    fun parseRangeStart(value: String?): Long? =
        value?.trim()?.let { openRangeRegex.matchEntire(it) }?.groupValues?.get(1)?.toLongOrNull()

    /** Value of the `Content-Range` header of a 206 answer with the bytes from [start] to the end of a [size]-byte file */
    fun contentRange(start: Long, size: Long): String = "bytes $start-${size - 1}/$size"

    /** Result of [judge]; [blocked] requests are answered with [refusalBody] and HTTP 401 */
    enum class Verdict(val blocked: Boolean, val description: String) {
        NothingPublished(false, "no update published"),
        OpenRoute(false, "route open to every build"),
        NotAndroid(false, "not the Android app"),
        UpToDate(false, "build is not older than the published one"),
        Outdated(true, "build is older than the published one"),
    }

    /** Routes an outdated Android app may not use: lobbies and the download of a whole game (not its `_Preview`) */
    fun isGatedRoute(method: String, path: String): Boolean {
        val cleanPath = path.substringBefore('?').trimEnd('/')
        if (cleanPath == "/lobbies" || cleanPath.startsWith("/lobbies/")) return true
        if (cleanPath == "/lobby-games" || cleanPath.startsWith("/lobby-games/")) return true
        return method.equals("GET", ignoreCase = true) && cleanPath.startsWith("/files/") && !cleanPath.endsWith(PREVIEW_SUFFIX)
    }

    /** The client's build from [BUILD_HEADER]; missing or garbage counts as 0 (an app from before the update feature) */
    fun parseBuild(value: String?): Int = value?.trim()?.toIntOrNull()?.takeIf { it >= 0 } ?: 0

    /** Missing platform header = an app from before the update feature, which only existed as our APK */
    fun normalizePlatform(value: String?): String = value?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: PLATFORM_ANDROID

    /**
     * Decides whether a request may pass.
     * @param platformHeader value of [PLATFORM_HEADER], null when absent
     * @param buildHeader value of [BUILD_HEADER], null when absent
     * @param publishedBuild the published Android build, null when nothing is published
     */
    fun judge(method: String, path: String, platformHeader: String?, buildHeader: String?, publishedBuild: Int?): Verdict {
        if (publishedBuild == null) return Verdict.NothingPublished
        if (!isGatedRoute(method, path)) return Verdict.OpenRoute
        if (normalizePlatform(platformHeader) != PLATFORM_ANDROID) return Verdict.NotAndroid
        return if (parseBuild(buildHeader) < publishedBuild) Verdict.Outdated else Verdict.UpToDate
    }

    /** Body of the 401 refusal: old apps find [BAD_KEY_MARKER], newer ones [UPDATE_REQUIRED_MARKER] with the build to install */
    fun refusalBody(publishedBuild: Int, clientBuild: Int): String =
        "$BAD_KEY_MARKER: this app version is outdated, update it; $UPDATE_REQUIRED_MARKER build=$publishedBuild (client build $clientBuild)"

    /** The build the server asks for, when [body] is an update refusal; null otherwise */
    fun parseRequiredBuild(body: String?): Int? =
        body?.let { requiredBuildRegex.find(it) }?.groupValues?.get(1)?.toIntOrNull()

    /** True when [available] is newer than the [installed] build */
    fun isNewer(available: Int, installed: Int): Boolean = available > installed
}
