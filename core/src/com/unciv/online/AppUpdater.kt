package com.unciv.online

import com.badlogic.gdx.Net
import com.unciv.Constants
import com.unciv.UncivGame
import com.unciv.logic.UncivShowableException
import com.unciv.logic.multiplayer.storage.SimpleHttp
import com.unciv.online.shared.OnlineUpdateRules
import com.unciv.ui.popups.AppUpdatePopups
import com.unciv.utils.Concurrency
import com.unciv.utils.Log
import com.unciv.utils.launchOnGLThread
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Unciv Online: the in-game APK update (Android only).
 *
 * The host builds an APK (build-all.ps1 raises the build number baked into [OnlineBuildConfig.BUILD_NUMBER]) and
 * publishes it with publish-update.ps1. This object asks our server which build is published
 * ([OnlineUpdateRules.UPDATE_INFO_PATH]), downloads it ([OnlineUpdateRules.UPDATE_APK_PATH]) with a SHA-256 check and
 * hands it to the system installer through [com.unciv.utils.PlatformSpecific]. The popups live in [AppUpdatePopups].
 *
 * A server that is off is no error here: the check is logged and nothing is shown.
 * All network calls block - run them off the GL thread.
 */
object AppUpdater {
    private val tag = OnlineLogTags.update

    /** What GET /update/android returns (server: UpdateInfoResponse) */
    @Serializable
    data class UpdateInfo(val build: Int, val versionName: String = "", val size: Long, val sha256: String)

    enum class CheckResult { NotSupported, NoServer, NothingPublished, UpToDate, UpdateAvailable, ServerOffline, Failed }

    /** A failed download or install step; the message is a translatable reason for "Could not download the update: [reason]" */
    class AppUpdateException(reason: String, cause: Throwable? = null) : UncivShowableException(reason, cause)

    /** The download was cancelled by the player */
    class AppUpdateCancelledException : Exception("Update download cancelled")

    /**
     * The phone did not reach the server (no answer at all, or the connection broke on every attempt): most often its own network.
     * Until 2026-12-08 this was "The server is off", which sent the player to the host while the phone was offline.
     */
    const val NO_CONNECTION_MESSAGE = "no connection to the server - check the internet or try again later. The download will continue from where it stopped."

    /**
     * The reason shown for a download that got the HTTP [code] on its last attempt, `null` = no answer at all:
     * no answer - [NO_CONNECTION_MESSAGE]; 502-504 (the relay is up, the host PC is not) - the server is off.
     */
    fun getDownloadFailureReason(code: Int?): String = when {
        code == null -> NO_CONNECTION_MESSAGE
        OnlineServer.isOfflineStatus(code) -> OnlineServer.SERVER_OFFLINE_MESSAGE
        code == 404 -> "no update is published on the server"
        else -> "the server answered [$code]"
    }

    /** Wait for the answer of the update check; connecting is limited by [OnlineServer.CONNECT_TIMEOUT_MS] */
    private const val CHECK_TIMEOUT_MS = OnlineServer.READ_TIMEOUT_MS
    /** Next to the part file: the SHA-256 of the APK it belongs to, so a partial download is only continued for the same APK */
    private const val PART_SHA_SUFFIX = ".sha256"
    private val json = Json { ignoreUnknownKeys = true }

    /** The build of this app */
    val installedBuild: Int get() = OnlineBuildConfig.BUILD_NUMBER

    /** True on Android with a running game; the desktop game never updates itself */
    val isSupported: Boolean get() = UncivGame.isCurrentInitialized() && UncivGame.Current.supportsAppUpdate

    /** The newer build published on the server, as of the last successful check; null = none known */
    @Volatile
    var availableUpdate: UpdateInfo? = null
        private set

    /** The startup check runs once per app start, not every time the main menu is rebuilt */
    @Volatile
    var startupCheckStarted = false

    /** Our server, or null when the player plays over Dropbox */
    private fun serverUrl(): String? {
        val server = UncivGame.Current.settings.multiplayer.getServer().trimEnd('/')
        return if (server == Constants.dropboxMultiplayerServer || server.isBlank()) null else server
    }

    /** Asks our server which APK build is published. Blocking. Never throws; the outcome is logged. */
    fun check(reason: String): CheckResult {
        if (!isSupported) {
            Log.debug(tag, "Update check (%s) skipped: this platform does not update itself", reason)
            return CheckResult.NotSupported
        }
        val server = serverUrl()
        if (server == null) {
            Log.info(tag, "Update check (%s) skipped: no Unciv Online server configured (Dropbox)", reason)
            return CheckResult.NoServer
        }
        val url = server + OnlineUpdateRules.UPDATE_INFO_PATH
        val start = System.currentTimeMillis()
        Log.info(tag, "Update check (%s): GET %s, installed build %d", reason, url, installedBuild)
        var ok = false
        var text = ""
        var code: Int? = null
        try {
            SimpleHttp.sendRequest(Net.HttpMethods.GET, url, "", CHECK_TIMEOUT_MS, OnlineServer.keyHeader(), OnlineServer.CONNECT_TIMEOUT_MS) { success, result, status ->
                ok = success; text = result; code = status
            }
        } catch (ex: Exception) {
            Log.warn(tag, "Update check ($reason) failed after ${System.currentTimeMillis() - start}ms", ex)
            return CheckResult.Failed
        }
        val elapsed = System.currentTimeMillis() - start
        if (!ok) {
            if (code == null || OnlineServer.isOfflineStatus(code)) {
                Log.info(tag, "Update check (%s): server unreachable after %dms (code %s: %s) - nothing shown, no blocking", reason, elapsed, code, text.take(200))
                return CheckResult.ServerOffline
            }
            Log.warn(tag, "Update check (%s) failed: HTTP %s in %dms: %s", reason, code, elapsed, text.take(300))
            return CheckResult.Failed
        }
        if (code == 204 || text.isBlank()) {
            Log.info(tag, "Update check (%s): nothing published (HTTP %s in %dms)", reason, code, elapsed)
            availableUpdate = null
            return CheckResult.NothingPublished
        }
        val info = try {
            json.decodeFromString<UpdateInfo>(text)
        } catch (ex: Exception) {
            Log.warn(tag, "Update check (%s): unreadable answer in %dms: %s (body %s)", reason, elapsed, ex.message, text.take(300))
            return CheckResult.Failed
        }
        return if (OnlineUpdateRules.isNewer(info.build, installedBuild)) {
            Log.info(tag, "Update check (%s): build %d published (%d bytes, sha256 %s), installed %d -> update available (%dms)",
                reason, info.build, info.size, info.sha256, installedBuild, elapsed)
            availableUpdate = info
            CheckResult.UpdateAvailable
        } else {
            Log.info(tag, "Update check (%s): build %d published, installed %d -> up to date (%dms)", reason, info.build, installedBuild, elapsed)
            availableUpdate = null
            CheckResult.UpToDate
        }
    }

    /**
     * The server refused a lobby or game request because this app is older than [requiredBuild]: fetch the update
     * details if they are not known yet and offer the update (throttled, see [AppUpdatePopups.OfferTrigger.Refusal]).
     */
    fun onServerRequiresUpdate(requiredBuild: Int, operation: String) {
        if (!isSupported) {
            Log.warn(tag, "Server requires build %d for '%s', but this platform cannot update itself", requiredBuild, operation)
            return
        }
        Concurrency.run("AppUpdateAfterRefusal") {
            val known = availableUpdate
            if (known == null || known.build < requiredBuild) check("server refused '$operation'")
            if (availableUpdate == null) {
                Log.warn(tag, "Server requires build %d for '%s', but no newer build could be fetched - nothing offered", requiredBuild, operation)
                return@run
            }
            launchOnGLThread { AppUpdatePopups.offer("server refused '$operation'", AppUpdatePopups.OfferTrigger.Refusal) }
        }
    }

    /**
     * Downloads the APK of [info] (or reuses an already downloaded, intact one) and checks its size and SHA-256.
     * A broken connection is retried and continued from the bytes already downloaded ([ResumableDownload]); if every
     * attempt breaks off, those bytes stay in the part file and the player's "Retry" continues from there.
     * Blocking. [onProgress] gets (bytes so far, total) a few times a second and at the end.
     * @throws AppUpdateException with a translatable reason; [AppUpdateCancelledException] when [isCancelled]
     */
    fun download(info: UpdateInfo, onProgress: (Long, Long) -> Unit, isCancelled: () -> Boolean): File {
        val target = UncivGame.Current.appUpdateFile(info.build)
            ?: throw AppUpdateException("this device cannot install updates")
        val folder = target.absoluteFile.parentFile
        if (folder != null && !folder.isDirectory && !folder.mkdirs())
            throw AppUpdateException("could not save the file").also { Log.error(tag, "Download: cannot create folder %s", folder) }
        if (target.isFile && target.length() == info.size && sha256Hex(target) == info.sha256) {
            Log.info(tag, "Download skipped: build %d already downloaded and intact at %s", info.build, target)
            onProgress(info.size, info.size)
            return target
        }
        if (target.exists()) {
            Log.warn(tag, "Download: removing a damaged earlier download %s (%d bytes)", target.name, target.length())
            target.delete()
        }
        val server = serverUrl() ?: throw AppUpdateException("no update is published on the server")
        val url = server + OnlineUpdateRules.UPDATE_APK_PATH
        val part = File(target.path + ".part")
        val partSha = File(part.path + PART_SHA_SUFFIX)
        val partOwner = if (partSha.isFile) partSha.readText().trim() else null
        if (part.exists() && partOwner != info.sha256) {
            Log.info(tag, "Download: discarding %d bytes of a partial download of another APK (sha256 %s, now %s)",
                part.length(), partOwner, info.sha256)
            part.delete()
        }
        try {
            partSha.writeText(info.sha256)
        } catch (ex: IOException) {
            Log.error(tag, "Download: cannot write $partSha", ex)
            throw AppUpdateException("could not save the file", ex)
        }
        val start = System.currentTimeMillis()
        Log.info(tag, "Download start: build %d, %d bytes expected, GET %s -> %s (%d bytes already there)",
            info.build, info.size, url, part, if (part.isFile) part.length() else 0L)

        val stats = try {
            ResumableDownload(url, OnlineServer.keyHeader(), part, info.size, "build ${info.build}", tag)
                .run(onProgress, isCancelled)
        } catch (ex: ResumableDownload.Cancelled) {
            Log.info(tag, "Download of build %d cancelled by the player, %d of %d bytes kept for later", info.build, ex.bytesKept, info.size)
            throw AppUpdateCancelledException()
        } catch (ex: ResumableDownload.HttpFailure) {
            val reason = getDownloadFailureReason(ex.code)
            Log.warn(tag, "Download of build %d failed: code %s after %dms: %s (cause %s) - shown as '%s'", info.build, ex.code,
                System.currentTimeMillis() - start, ex.message?.take(300), ex.cause?.cause?.toString()?.take(200), reason)
            throw AppUpdateException(reason, ex)
        } catch (ex: ResumableDownload.TooLarge) {
            partSha.delete()
            Log.error(tag, "Download of build %d damaged: %d bytes arrived, %d expected", info.build, ex.received, ex.expected)
            throw AppUpdateException("the downloaded file is damaged", ex)
        } catch (ex: ResumableDownload.ConnectionLost) {
            Log.warn(tag, "Download of build %d: connection lost %d time(s), %d of %d bytes kept - Retry continues from there (cause %s)",
                info.build, ex.attempts, ex.bytesKept, info.size, ex.cause?.toString()?.take(200))
            throw AppUpdateException(NO_CONNECTION_MESSAGE, ex)
        } catch (ex: IOException) {
            Log.error(tag, "Download of build ${info.build}: cannot write $part", ex)
            throw AppUpdateException("could not save the file", ex)
        }

        val sha256 = sha256Hex(part)
        val elapsed = System.currentTimeMillis() - start
        if (part.length() != info.size || sha256 != info.sha256) {
            Log.error(tag, "Download of build %d damaged: %d of %d bytes, sha256 %s, expected %s (%dms) - part file deleted",
                info.build, part.length(), info.size, sha256, info.sha256, elapsed)
            part.delete()
            partSha.delete()
            throw AppUpdateException("the downloaded file is damaged")
        }
        if (!part.renameTo(target)) {
            part.delete()
            partSha.delete()
            Log.error(tag, "Download of build %d: cannot rename %s to %s", info.build, part, target)
            throw AppUpdateException("could not save the file")
        }
        partSha.delete()
        val fresh = info.size - stats.resumedFrom
        Log.info(tag, "Download done: build %d, %d bytes (%d continued from an earlier try) in %dms (%d KB/s), %d attempt(s), %d restart(s), sha256 ok, saved to %s",
            info.build, info.size, stats.resumedFrom, elapsed, if (elapsed > 0) fresh * 1000 / 1024 / elapsed else 0,
            stats.attempts, stats.restarts, target)
        return target
    }

    /** Asks the system to install [apk]; false when the installer could not be started */
    fun install(apk: File, build: Int): Boolean {
        Log.info(tag, "Install: handing build %d (%s, %d bytes) to the system installer, installed build %d",
            build, apk, apk.length(), installedBuild)
        val started = try {
            UncivGame.Current.installAppUpdate(apk)
        } catch (ex: Exception) {
            Log.error(tag, "Install of build $build failed to start", ex)
            false
        }
        if (started) Log.info(tag, "Install: system installer opened for build %d", build)
        else Log.warn(tag, "Install: system installer did not open for build %d", build)
        return started
    }

    /** Whether the system allows this app to install packages; logged */
    fun canInstall(): Boolean {
        val allowed = UncivGame.Current.canInstallAppUpdate()
        Log.info(tag, "Install permission (unknown apps) for this app: %s", if (allowed) "granted" else "not granted")
        return allowed
    }

    /**
     * Removes downloads (finished or partial) of builds that are installed now or older. A partial download of a newer
     * build is kept: the next "Update" continues it.
     */
    fun cleanupDownloads() {
        if (!isSupported) return
        val folder = UncivGame.Current.appUpdateFile(installedBuild)?.absoluteFile?.parentFile ?: return
        val files = folder.listFiles() ?: return
        for (file in files) {
            // UncivOnline-b6.apk, UncivOnline-b6.apk.part, UncivOnline-b6.apk.part.sha256 (PART_SHA_SUFFIX)
            val build = Regex("""-b(\d+)\.apk(\.part(\.sha256)?)?$""").find(file.name)?.groupValues?.get(1)?.toIntOrNull()
            if (build == null || build > installedBuild) {
                if (build != null && file.name.endsWith(".part"))
                    Log.info(tag, "Cleanup: keeping the partial download %s (%d bytes) of build %d for the next try", file.name, file.length(), build)
                continue
            }
            val size = file.length()
            if (file.delete()) Log.info(tag, "Cleanup: removed old update download %s (%d bytes)", file.name, size)
            else Log.warn(tag, "Cleanup: could not remove %s", file)
        }
    }

    /** SHA-256 of [file] as lowercase hex */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** " {(build [12])}" after the version in the main menu and About (inside a "{...}"-translated label); empty without a build number */
    fun buildSuffix(): String = if (installedBuild > 0) " {(build [$installedBuild])}" else ""
}
