package com.unciv.logic.multiplayer

import com.sun.net.httpserver.HttpServer
import com.unciv.online.AppUpdater
import com.unciv.online.OnlineServer
import com.unciv.online.ResumableDownload
import com.unciv.online.shared.OnlineUpdateRules
import com.unciv.testing.BaseTestRunner
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import kotlin.random.Random

/**
 * Unciv Online: the APK download survives a broken connection ([ResumableDownload]) - against a local HTTP server that
 * answers `Range: bytes=N-` like our server does and can cut the connection in the middle of the file.
 */
@RunWith(BaseTestRunner::class)
class ResumableDownloadTests {
    private val content = Random(42).nextBytes(200_000)
    private lateinit var server: HttpServer
    private lateinit var folder: File
    private lateinit var part: File

    /** Per request, in order: send only this many bytes of the body and drop the connection (missing = whole body) */
    private val cuts = Collections.synchronizedList(mutableListOf<Int>())
    /** The Range header of every request ("" = none) */
    private val ranges = Collections.synchronizedList(mutableListOf<String>())
    private var ignoreRange = false
    private var answer416Once = false
    private var answer404 = false
    private val sleeps = mutableListOf<Long>()

    @Before
    fun startServer() {
        folder = Files.createTempDirectory("unciv-resume-test").toFile()
        part = File(folder, "UncivOnline-b6.apk.part")
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/update/android/apk") { exchange ->
            try {
                val range = exchange.requestHeaders.getFirst("Range")
                ranges += range ?: ""
                if (answer404) {
                    exchange.sendResponseHeaders(404, -1)
                    return@createContext
                }
                if (answer416Once && range != null) {
                    answer416Once = false
                    exchange.responseHeaders.add("Content-Range", "bytes */${content.size}")
                    exchange.sendResponseHeaders(416, -1)
                    return@createContext
                }
                val start = if (ignoreRange) 0 else (OnlineUpdateRules.parseRangeStart(range) ?: 0L).toInt()
                val length = content.size - start
                if (start > 0) exchange.responseHeaders.add("Content-Range", OnlineUpdateRules.contentRange(start.toLong(), content.size.toLong()))
                exchange.sendResponseHeaders(if (start > 0) 206 else 200, length.toLong())
                val cut = if (cuts.isEmpty()) -1 else cuts.removeAt(0)
                val toSend = if (cut in 0 until length) cut else length
                exchange.responseBody.write(content, start, toSend)
                exchange.responseBody.flush()
            } catch (_: IOException) {
                // the client went away - expected when the test cancels
            } finally {
                try { exchange.close() } catch (_: IOException) { /* fewer bytes than announced: the cut we wanted */ }
            }
        }
        server.start()
    }

    @After
    fun stopServer() {
        server.stop(0)
        folder.deleteRecursively()
    }

    /** [pauseStepMs]: by default a pause is one sleep, so [sleeps] lists the pauses */
    private fun downloader(maxAttempts: Int = 6, pauseStepMs: Long = Long.MAX_VALUE) =
        ResumableDownload(
            url = "http://127.0.0.1:${server.address.port}/update/android/apk",
            headers = mapOf("X-Test" to "1"),
            part = part,
            expectedSize = content.size.toLong(),
            label = "test build",
            connectTimeoutMs = 5_000,
            readTimeoutMs = 5_000,
            maxAttempts = maxAttempts,
            retryDelayMs = 3_000,
            maxRetryDelayMs = 20_000,
            pauseStepMs = pauseStepMs,
            sleep = { sleeps += it },
        )

    private fun download(maxAttempts: Int = 6, isCancelled: () -> Boolean = { false }, pauseStepMs: Long = Long.MAX_VALUE): ResumableDownload.Stats =
        downloader(maxAttempts, pauseStepMs).run(onProgress = { _, _ -> }, isCancelled = isCancelled)

    private fun assertPartIsTheWholeFile() {
        assertEquals(content.size.toLong(), part.length())
        assertArrayEquals(content, part.readBytes())
    }

    @Test
    fun `downloads the whole file in one go`() {
        val stats = download()
        assertPartIsTheWholeFile()
        assertEquals(listOf(""), ranges)
        assertEquals(1, stats.attempts)
        assertEquals(0L, stats.resumedFrom)
        assertEquals(0, stats.restarts)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun `continues from where the connection broke`() {
        cuts += listOf(50_000, 70_000)
        val stats = download()
        assertPartIsTheWholeFile()
        assertEquals(listOf("", "bytes=50000-", "bytes=120000-"), ranges)
        assertEquals(3, stats.attempts)
        assertEquals(0, stats.restarts)
        assertEquals("the second pause is twice as long", listOf(3_000L, 6_000L), sleeps)
    }

    @Test
    fun `the pauses grow to about a minute in all`() {
        cuts += listOf(10_000, 10_000, 10_000, 10_000, 10_000)
        val stats = download()
        assertPartIsTheWholeFile()
        assertEquals(6, stats.attempts)
        assertEquals(listOf(3_000L, 6_000L, 12_000L, 20_000L, 20_000L), sleeps)
        assertEquals(61_000L, sleeps.sum())
        val defaults = ResumableDownload("http://127.0.0.1/", emptyMap(), part, 1, "defaults")
        assertEquals(listOf(3_000L, 6_000L, 12_000L, 20_000L, 20_000L), (1..5).map { defaults.getRetryDelay(it) })
    }

    @Test
    fun `cancelling during a pause stops at once and keeps the bytes`() {
        cuts += 10_000
        try {
            download(isCancelled = { sleeps.isNotEmpty() }, pauseStepMs = 500)
            fail("the download should have been cancelled")
        } catch (ex: ResumableDownload.Cancelled) {
            assertEquals(10_000L, ex.bytesKept)
        }
        assertEquals("one step of the pause, not the whole pause", listOf(500L), sleeps)
        assertEquals(1, ranges.size)
    }

    @Test
    fun `no answer at all is retried with pauses and shown as no connection`() {
        server.stop(0)
        try {
            download(maxAttempts = 3)
            fail("the download should have given up")
        } catch (ex: ResumableDownload.HttpFailure) {
            assertEquals(null, ex.code)
            assertEquals(AppUpdater.NO_CONNECTION_MESSAGE, AppUpdater.getDownloadFailureReason(ex.code))
        }
        assertEquals(listOf(3_000L, 6_000L), sleeps)
        assertEquals(OnlineServer.SERVER_OFFLINE_MESSAGE, AppUpdater.getDownloadFailureReason(502))
        assertEquals("no update is published on the server", AppUpdater.getDownloadFailureReason(404))
        assertEquals("the server answered [500]", AppUpdater.getDownloadFailureReason(500))
    }

    @Test
    fun `a part file from an earlier try is continued`() {
        part.writeBytes(content.copyOfRange(0, 30_000))
        val stats = download()
        assertPartIsTheWholeFile()
        assertEquals(listOf("bytes=30000-"), ranges)
        assertEquals(30_000L, stats.resumedFrom)
    }

    @Test
    fun `a server ignoring the range sends the whole file again`() {
        ignoreRange = true
        part.writeBytes(content.copyOfRange(0, 30_000))
        val stats = download()
        assertPartIsTheWholeFile()
        assertEquals(listOf("bytes=30000-"), ranges)
        assertEquals(1, stats.restarts)
    }

    @Test
    fun `too many breaks keep the bytes for the next try`() {
        cuts += listOf(10_000, 10_000, 10_000)
        try {
            download(maxAttempts = 3)
            fail("the download should have given up")
        } catch (ex: ResumableDownload.ConnectionLost) {
            assertEquals(3, ex.attempts)
            assertEquals(30_000L, ex.bytesKept)
        }
        assertEquals(30_000L, part.length())
        // the player's "Retry"
        val stats = download()
        assertPartIsTheWholeFile()
        assertEquals("bytes=30000-", ranges.last())
        assertEquals(30_000L, stats.resumedFrom)
    }

    @Test
    fun `answer 416 starts over from the first byte`() {
        answer416Once = true
        part.writeBytes(content.copyOfRange(0, 30_000))
        val stats = download()
        assertPartIsTheWholeFile()
        assertEquals(listOf("bytes=30000-", ""), ranges)
        assertEquals(1, stats.restarts)
    }

    @Test
    fun `a part file larger than the APK is thrown away`() {
        part.writeBytes(content + ByteArray(10))
        val stats = download()
        assertPartIsTheWholeFile()
        assertEquals(listOf(""), ranges)
        assertEquals(1, stats.restarts)
    }

    @Test
    fun `404 is not retried`() {
        answer404 = true
        try {
            download()
            fail("404 should end the download")
        } catch (ex: ResumableDownload.HttpFailure) {
            assertEquals(404, ex.code)
        }
        assertEquals(1, ranges.size)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun `cancelling keeps what arrived`() {
        try {
            download(isCancelled = { part.length() > 0 })
            fail("the download should have been cancelled")
        } catch (ex: ResumableDownload.Cancelled) {
            assertTrue(ex.bytesKept > 0)
        }
        assertTrue(part.isFile)
        assertFalse(part.length() >= content.size)
    }
}
