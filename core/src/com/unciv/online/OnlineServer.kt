package com.unciv.online

import com.badlogic.gdx.Application
import com.badlogic.gdx.Gdx
import com.unciv.logic.UncivKtor
import com.unciv.logic.UncivShowableException
import com.unciv.online.shared.OnlineUpdateRules
import com.unciv.utils.Log
import com.unciv.utils.Tag
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Unciv Online: everything the client needs to talk to our own server.
 *
 * - The default server URL and the shared key are baked in at build time ([OnlineBuildConfig]).
 * - Every request to the multiplayer server carries the key in [KEY_HEADER]; the server answers 401 without it.
 * - Every request also says which app sent it ([OnlineUpdateRules.BUILD_HEADER], [OnlineUpdateRules.PLATFORM_HEADER]):
 *   an Android app older than the APK published by the host is refused lobbies and game downloads ([UpdateRequiredException]).
 * - Network failures and proxy errors are mapped to [MultiplayerServerOfflineException] so the player sees
 *   "the server is off" instead of a stack trace: when the host PC is off, Tailscale Funnel cannot reach it.
 */
object OnlineServer {
    val tag = Tag("UncivOnline")

    /** Header with the shared key - must match the server (server/src/com/unciv/app/server/OnlineSecurity.kt) */
    const val KEY_HEADER = "X-Unciv-Online-Key"
    /** Marker the server puts into the 401 body when the shared key is missing or wrong */
    const val BAD_KEY_MARKER = "unciv-online-bad-key"

    const val SERVER_OFFLINE_MESSAGE = "The server is off: the host is offline. Try again later."
    const val BAD_KEY_MESSAGE = "This app version is not accepted by the server. Ask the host for the current APK."

    /**
     * How long every request to our server may wait to connect (TCP and TLS). Tailscale Funnel relays were seen taking
     * 7-9 s for the TLS handshake alone (2026-12-03), so the old 5 s failed for a working server. Not much longer than
     * needed: when one relay is dead, the next address is only tried after this time.
     */
    const val CONNECT_TIMEOUT_MS = 20_000
    /** How long a request may wait for the next bytes of an answer (a slow relay stalls between packets, not forever) */
    const val READ_TIMEOUT_MS = 60_000
    /** Upper bound for a whole small request through [httpClient] (connect + send + answer) */
    const val REQUEST_TIMEOUT_MS = 120_000L

    /**
     * HTTP client for our server: the shared Unciv client plus our timeouts and a single retry.
     * A host PC that is off is still reported quickly: the Funnel relay answers 502 at once.
     */
    val httpClient: HttpClient by lazy {
        UncivKtor.client.config {
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS.toLong()
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
                socketTimeoutMillis = READ_TIMEOUT_MS.toLong()
            }
            install(HttpRequestRetry) {
                maxRetries = 1
                retryOnException()
            }
        }
    }

    val defaultServerUrl: String get() = OnlineBuildConfig.SERVER_URL
    val hasSharedKey: Boolean get() = OnlineBuildConfig.SHARED_KEY.isNotEmpty()

    /** "android", "desktop", ... - sent in [OnlineUpdateRules.PLATFORM_HEADER] */
    val platformName: String get() = when (Gdx.app?.type) {
        Application.ApplicationType.Android -> OnlineUpdateRules.PLATFORM_ANDROID
        Application.ApplicationType.Desktop, Application.ApplicationType.HeadlessDesktop -> "desktop"
        null -> if (System.getProperty("java.vm.name") == "Dalvik") OnlineUpdateRules.PLATFORM_ANDROID else "desktop" // e.g. the background turn checker
        else -> Gdx.app.type.name.lowercase()
    }

    /** The headers telling our server which app this is (build number and platform) */
    fun appHeaders(): Map<String, String> = mapOf(
        OnlineUpdateRules.BUILD_HEADER to OnlineBuildConfig.BUILD_NUMBER.toString(),
        OnlineUpdateRules.PLATFORM_HEADER to platformName,
    )

    /** The key header (when the build has a key) plus [appHeaders] - for every request to our server */
    fun keyHeader(): Map<String, String> =
        (if (hasSharedKey) mapOf(KEY_HEADER to OnlineBuildConfig.SHARED_KEY) else emptyMap()) + appHeaders()

    /** [headers] plus the key header and [appHeaders] */
    fun withKey(headers: Map<String, String>?): Map<String, String> = headers.orEmpty() + keyHeader()

    /** 502/503/504 come from the reverse proxy (Tailscale serve/Funnel) when our server process is not running */
    fun isOfflineStatus(code: Int?): Boolean = code == 502 || code == 503 || code == 504

    /** True if the 401 was caused by the shared key, not by the player's password */
    fun isBadKeyResponse(code: Int?, body: String?): Boolean = code == 401 && body?.contains(BAD_KEY_MARKER) == true

    /**
     * True for failures where no HTTP answer arrived at all: refused or timed out connection, unknown host,
     * TLS handshake cut off by the relay, connection reset. Walks the cause chain.
     */
    fun isOfflineCause(throwable: Throwable?): Boolean {
        var current = throwable
        var depth = 0
        while (current != null && depth < 10) {
            if (current is ConnectException || current is SocketTimeoutException || current is UnknownHostException
                || current is NoRouteToHostException || current is SSLException || current is SocketException
                || current is EOFException
            ) return true
            // ktor wraps timeouts in its own types (ConnectTimeoutException, HttpRequestTimeoutException)
            val name = current::class.java.simpleName
            if (name == "ConnectTimeoutException" || name == "HttpRequestTimeoutException" || name == "UnresolvedAddressException")
                return true
            current = current.cause
            depth++
        }
        return false
    }

    /**
     * Converts a failed HTTP call into the exception the UI should show, or returns null when the failure
     * is not about server availability or the key (the caller then keeps its own handling).
     * @param code HTTP status, null when no response arrived
     */
    fun classifyFailure(operation: String, url: String, code: Int?, body: String?, cause: Throwable? = null): UncivShowableException? {
        val requiredBuild = if (code == 401) OnlineUpdateRules.parseRequiredBuild(body) else null
        return when {
            // Checked before the key: the update refusal carries the key marker too, so that old apps show "ask for the current APK"
            requiredBuild != null -> {
                Log.warn(tag, "%s refused: the server requires app build %d, this app is build %d (%s) url=%s", operation,
                    requiredBuild, OnlineBuildConfig.BUILD_NUMBER, platformName, url)
                AppUpdater.onServerRequiresUpdate(requiredBuild, operation)
                UpdateRequiredException(requiredBuild, Exception("$operation: $code $body"))
            }
            code == null || isOfflineStatus(code) -> {
                Log.warn(tag, "%s failed: server unreachable url=%s code=%s reason=%s", operation, url, code, body ?: cause?.message)
                MultiplayerServerOfflineException(cause ?: Exception("$operation: $code $body"))
            }
            isBadKeyResponse(code, body) -> {
                Log.error(tag, "%s rejected: server does not accept our shared key url=%s (keyPresent=%s)", operation, url, hasSharedKey)
                OnlineKeyRejectedException(Exception("$operation: $code $body"))
            }
            else -> null
        }
    }
}

/** The multiplayer server cannot be reached: the host PC is off or the server is not running */
class MultiplayerServerOfflineException(cause: Throwable?) : UncivShowableException(OnlineServer.SERVER_OFFLINE_MESSAGE, cause)

/** The host published a newer APK: lobbies and game downloads are closed until the player updates ([AppUpdater]) */
class UpdateRequiredException(val requiredBuild: Int, cause: Throwable?) : UncivShowableException(
    "A new version of Unciv Online is needed to play online: build [$requiredBuild] (you have [${OnlineBuildConfig.BUILD_NUMBER}]).", cause)

/** The server rejected the shared key built into this APK (old APK after a key change) */
class OnlineKeyRejectedException(cause: Throwable?) : UncivShowableException(OnlineServer.BAD_KEY_MESSAGE, cause)
