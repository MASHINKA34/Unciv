package com.unciv.online

import com.badlogic.gdx.Net
import com.unciv.logic.multiplayer.storage.SimpleHttp
import com.unciv.online.shared.OnlineUpdateRules
import com.unciv.utils.Log
import com.unciv.utils.Tag
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Unciv Online: downloads a file of a known size into [part] and survives a broken connection.
 *
 * Every attempt continues from the bytes already in [part] with `Range: bytes=N-` ([OnlineUpdateRules.rangeRequest]);
 * the server answers 206 with the rest. A server that ignores the range (200) sends the whole file again, so the part is
 * rewritten from the start. A broken or stalled stream is retried automatically up to [maxAttempts] times; the pauses grow
 * ([getRetryDelay]: 3, 6, 12, 20, 20 s - about a minute for a phone that lost its network for a while) and end at once when the
 * download is cancelled. Whatever arrived stays in [part], so a later [run] (the player's "Retry") continues as well.
 * Checking the content (size is checked here, SHA-256 by the caller) is the caller's job.
 *
 * Plain JVM code (no libGDX), covered by ResumableDownloadTests with a local HTTP server.
 * Seen on 2026-12-03: through a slow Tailscale Funnel relay a 28 MB APK broke off after 1.3 MB; before this class every
 * "Retry" started from zero. On 2026-12-08 a phone lost its network for ~20 s: the 5 retries 3 s apart were over in 15 s.
 */
class ResumableDownload(
    private val url: String,
    private val headers: Map<String, String>,
    private val part: File,
    private val expectedSize: Long,
    /** What is downloaded, for the log ("build 6") */
    private val label: String,
    private val tag: Tag = OnlineServer.tag,
    private val connectTimeoutMs: Int = OnlineServer.CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = OnlineServer.READ_TIMEOUT_MS,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    /** The pause after the first failed attempt; every next one is twice as long, up to [maxRetryDelayMs] */
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
    private val maxRetryDelayMs: Long = DEFAULT_MAX_RETRY_DELAY_MS,
    /** A pause sleeps in steps this long and checks for cancelling between them */
    private val pauseStepMs: Long = PAUSE_STEP_MS,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    /** The server answered with an HTTP error, or not at all ([code] null) on the last attempt */
    class HttpFailure(val code: Int?, message: String, cause: Throwable?) : IOException(message, cause)

    /** The connection broke on every attempt; [bytesKept] stay in the part file for the next [run] */
    class ConnectionLost(val attempts: Int, val bytesKept: Long, cause: Throwable?) :
        IOException("connection lost $attempts time(s), $bytesKept bytes kept", cause)

    /** More bytes arrived than expected - the part file was deleted */
    class TooLarge(val received: Long, val expected: Long) : IOException("received $received bytes, expected $expected")

    /** [run] was cancelled; the part file is kept */
    class Cancelled(val bytesKept: Long) : Exception("download cancelled, $bytesKept bytes kept")

    /** How a successful [run] went: [resumedFrom] = bytes already in the part file before it, [restarts] = times it had to start over */
    data class Stats(val bytes: Long, val resumedFrom: Long, val attempts: Int, val restarts: Int, val millis: Long)

    /**
     * Downloads until [part] holds [expectedSize] bytes. Blocking.
     * [onProgress] gets (bytes in the part file, expected size) at most every [PROGRESS_INTERVAL_MS] and at the end.
     * @throws HttpFailure for an HTTP error (404, 401, ...) or when the server never answered
     * @throws ConnectionLost when every attempt broke off
     * @throws TooLarge when the server sent more than [expectedSize]
     * @throws Cancelled when [isCancelled] turned true
     */
    fun run(onProgress: (Long, Long) -> Unit, isCancelled: () -> Boolean): Stats {
        val started = System.currentTimeMillis()
        val resumedFrom = partLength()
        var restarts = 0
        var lastError: Throwable? = null
        var attempt = 0
        var waited = 0L
        Log.info(tag, "Download of %s: %d bytes expected, %d already in %s, up to %d attempt(s), pauses %s ms",
            label, expectedSize, resumedFrom, part.name, maxAttempts, (1 until maxAttempts).map { getRetryDelay(it) })

        /** The pause after the failed [attempt], cut short when the download is cancelled */
        fun pause(attempt: Int) {
            val delay = getRetryDelay(attempt)
            var left = delay
            while (left > 0) {
                if (isCancelled()) throw cancelled()
                val step = minOf(left, pauseStepMs)
                sleep(step)
                left -= step
            }
            waited += delay
        }

        while (attempt < maxAttempts) {
            attempt++
            if (isCancelled()) throw cancelled()
            var offset = partLength()
            if (offset > expectedSize) {
                Log.warn(tag, "Download of %s: the part file has %d bytes, more than the expected %d - starting over",
                    label, offset, expectedSize)
                part.delete()
                offset = 0
                restarts++
            }
            if (offset == expectedSize) {
                Log.info(tag, "Download of %s: all %d bytes are already in the part file", label, offset)
                onProgress(offset, expectedSize)
                return Stats(offset, resumedFrom, attempt, restarts, System.currentTimeMillis() - started)
            }

            val requestHeaders = if (offset > 0) headers + (RANGE_HEADER to OnlineUpdateRules.rangeRequest(offset)) else headers
            val attemptStart = System.currentTimeMillis()
            Log.info(tag, "Download of %s, attempt %d/%d: GET %s from byte %d (connect timeout %dms, read timeout %dms)",
                label, attempt, maxAttempts, url, offset, connectTimeoutMs, readTimeoutMs)

            val response = try {
                SimpleHttp.openStream(Net.HttpMethods.GET, url, "", readTimeoutMs, requestHeaders, connectTimeoutMs)
            } catch (ex: SimpleHttp.HttpStatusException) {
                val elapsed = System.currentTimeMillis() - attemptStart
                when {
                    ex.code == 416 -> {
                        Log.warn(tag, "Download of %s, attempt %d/%d: the server has no bytes from %d (HTTP 416) - starting over",
                            label, attempt, maxAttempts, offset)
                        part.delete()
                        restarts++
                        lastError = ex
                        continue
                    }
                    ex.code == null || OnlineServer.isOfflineStatus(ex.code) -> {
                        lastError = ex
                        if (attempt < maxAttempts) {
                            Log.warn(tag, "Download of %s, attempt %d/%d: no answer (code %s) after %dms: %s (cause %s) - retrying in %dms",
                                label, attempt, maxAttempts, ex.code, elapsed, ex.message.take(200), ex.cause?.toString()?.take(200),
                                getRetryDelay(attempt))
                            pause(attempt)
                            continue
                        }
                        Log.warn(tag, "Download of %s, attempt %d/%d: no answer (code %s) after %dms: %s (cause %s) - giving up " +
                                "after %dms of pauses, %d bytes kept in %s",
                            label, attempt, maxAttempts, ex.code, elapsed, ex.message.take(200), ex.cause?.toString()?.take(200),
                            waited, partLength(), part.name)
                        throw HttpFailure(ex.code, ex.message, ex)
                    }
                    else -> {
                        Log.warn(tag, "Download of %s, attempt %d/%d: HTTP %s after %dms: %s - not retried",
                            label, attempt, maxAttempts, ex.code, elapsed, ex.message.take(300))
                        throw HttpFailure(ex.code, ex.message, ex)
                    }
                }
            }

            val append = offset > 0 && response.code == 206
            if (offset > 0 && !append) {
                Log.info(tag, "Download of %s: the server sent HTTP %d instead of the bytes from %d - starting over",
                    label, response.code, offset)
                restarts++
            } else if (append) {
                Log.info(tag, "Download of %s: the server continues from byte %d (HTTP 206)", label, offset)
            }
            val attemptOffset = if (append) offset else 0L
            var received = attemptOffset
            try {
                response.body.use { input ->
                    FileOutputStream(part, append).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var lastReport = 0L
                        while (true) {
                            if (isCancelled()) throw cancelled()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (received + read > expectedSize) {
                                received += read
                                throw TooLarge(received, expectedSize)
                            }
                            output.write(buffer, 0, read)
                            received += read
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                                lastReport = now
                                onProgress(received, expectedSize)
                            }
                        }
                    }
                }
            } catch (ex: TooLarge) {
                part.delete()
                Log.error(tag, "Download of %s: %d bytes arrived, only %d expected - part file deleted", label, ex.received, ex.expected)
                throw ex
            } catch (ex: IOException) {
                lastError = ex
                val elapsed = System.currentTimeMillis() - attemptStart
                Log.warn(tag, "Download of %s, attempt %d/%d broke off after %d of %d bytes (+%d in this attempt, %dms): %s",
                    label, attempt, maxAttempts, received, expectedSize, received - attemptOffset, elapsed, ex.toString())
                onProgress(received, expectedSize)
                if (attempt < maxAttempts) {
                    Log.info(tag, "Download of %s: retrying in %dms from byte %d", label, getRetryDelay(attempt), partLength())
                    pause(attempt)
                    continue
                }
                break
            }
            onProgress(received, expectedSize)
            if (received == expectedSize) {
                val stats = Stats(received, resumedFrom, attempt, restarts, System.currentTimeMillis() - started)
                Log.info(tag, "Download of %s complete: %d bytes, %d were already there, %d attempt(s), %d restart(s), %dms",
                    label, stats.bytes, stats.resumedFrom, stats.attempts, stats.restarts, stats.millis)
                return stats
            }
            lastError = IOException("the answer ended after $received of $expectedSize bytes")
            Log.warn(tag, "Download of %s, attempt %d/%d: the answer ended after %d of %d bytes", label, attempt, maxAttempts,
                received, expectedSize)
            if (attempt < maxAttempts) pause(attempt)
        }
        val kept = partLength()
        Log.warn(tag, "Download of %s failed after %d attempt(s) and %dms of pauses: %d of %d bytes kept in %s for the next try - %s",
            label, attempt, waited, kept, expectedSize, part.name, lastError?.toString())
        throw ConnectionLost(attempt, kept, lastError)
    }

    private fun partLength(): Long = if (part.isFile) part.length() else 0L

    /** The pause after the failed attempt number [attempt] (1 = the first): [retryDelayMs] doubled each time, at most [maxRetryDelayMs] */
    fun getRetryDelay(attempt: Int): Long {
        var delay = retryDelayMs
        repeat((attempt - 1).coerceIn(0, 20)) { delay = minOf(delay * 2, maxRetryDelayMs) }
        return minOf(delay, maxRetryDelayMs)
    }

    private fun cancelled(): Cancelled {
        val kept = partLength()
        Log.info(tag, "Download of %s cancelled with %d of %d bytes in %s (kept for later)", label, kept, expectedSize, part.name)
        return Cancelled(kept)
    }

    companion object {
        const val RANGE_HEADER = "Range"
        /** Attempts per [run]: a flaky relay often drops a long download several times */
        const val DEFAULT_MAX_ATTEMPTS = 6
        /** The first pause; with [DEFAULT_MAX_RETRY_DELAY_MS] and 6 attempts the pauses are 3, 6, 12, 20, 20 s - 61 s in all */
        const val DEFAULT_RETRY_DELAY_MS = 3_000L
        const val DEFAULT_MAX_RETRY_DELAY_MS = 20_000L
        private const val PAUSE_STEP_MS = 250L
        private const val PROGRESS_INTERVAL_MS = 100L
        private const val BUFFER_SIZE = 64 * 1024
    }
}
