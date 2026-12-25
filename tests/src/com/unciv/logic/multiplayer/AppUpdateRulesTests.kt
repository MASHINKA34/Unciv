package com.unciv.logic.multiplayer

import com.unciv.UncivGame
import com.unciv.models.metadata.GameSettings
import com.unciv.models.translations.Translations
import com.unciv.models.translations.tr
import com.unciv.logic.multiplayer.storage.SimpleHttp
import com.unciv.online.AppUpdater
import com.unciv.online.HomeRoute
import com.unciv.online.OnlineKeyRejectedException
import com.unciv.online.OnlineServer
import com.unciv.online.UpdateRequiredException
import com.unciv.online.shared.OnlineUpdateRules
import com.unciv.online.shared.OnlineUpdateRules.Verdict
import com.unciv.testing.BaseTestRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Unciv Online, stage 7: who the server refuses once the host published an APK build ([OnlineUpdateRules] is compiled
 * into the server as well), how the client reads the refusal, and the checksum used for downloads.
 */
@RunWith(BaseTestRunner::class)
class AppUpdateRulesTests {

    @Test
    fun `a failed gateway check tries the original server once and offers the newer build`() {
        for (code in listOf(null, 502, 503, 504)) {
            val routes = mutableListOf<Boolean>()
            val available = HomeRoute.withUpdateFallback("GET", OnlineUpdateRules.UPDATE_INFO_PATH, true) { home ->
                routes.add(home)
                if (home) throw SimpleHttp.HttpStatusException(code, "gateway unavailable", IOException())
                21
            }
            assertEquals(listOf(true, false), routes)
            assertTrue(OnlineUpdateRules.isNewer(available, 20))
            assertFalse(OnlineUpdateRules.isNewer(available, 21))
        }
    }

    @Test
    fun `never retry writes, ordinary requests, auth failures or the fallback itself`() {
        fun check(method: String, path: String, viaHome: Boolean, code: Int?, expected: List<Boolean>) {
            val routes = mutableListOf<Boolean>()
            val failure = SimpleHttp.HttpStatusException(code, "request failed", IOException())
            val result = runCatching {
                HomeRoute.withUpdateFallback(method, path, viaHome) { home ->
                    routes.add(home)
                    throw failure
                }
            }
            assertEquals(failure, result.exceptionOrNull())
            assertEquals(expected, routes)
        }
        val path = OnlineUpdateRules.UPDATE_INFO_PATH
        check("GET", path, true, 401, listOf(true))
        check("GET", path, true, null, listOf(true, false))
        check("GET", path, false, null, listOf(false))
        check("GET", "/lobbies", true, null, listOf(true))
        check("PUT", "/files/game", true, null, listOf(true))
        check("POST", path, true, null, listOf(true))
    }

    private fun judge(method: String, path: String, platform: String?, build: String?, published: Int?) =
        OnlineUpdateRules.judge(method, path, platform, build, published)

    @Test
    fun `nothing published blocks nobody`() {
        assertEquals(Verdict.NothingPublished, judge("GET", "/lobbies", null, null, null))
        assertEquals(Verdict.NothingPublished, judge("GET", "/files/2e6dd3d9-61f8-4e39-a46b-0ba0f2d3b6a2", "android", "1", null))
    }

    @Test
    fun `outdated android app may not open lobbies or whole games`() {
        for ((method, path) in listOf(
            "GET" to "/lobbies", "POST" to "/lobbies", "GET" to "/lobbies/abc", "POST" to "/lobbies/abc/join",
            "POST" to "/lobbies/abc/start", "DELETE" to "/lobbies/abc", "GET" to "/lobby-games",
            "GET" to "/files/2e6dd3d9-61f8-4e39-a46b-0ba0f2d3b6a2",
        )) {
            val verdict = judge(method, path, "android", "11", 12)
            assertEquals("$method $path", Verdict.Outdated, verdict)
            assertTrue(verdict.blocked)
        }
    }

    @Test
    fun `outdated android app may still send its turn, read previews, chat and update`() {
        for ((method, path) in listOf(
            "PUT" to "/files/2e6dd3d9-61f8-4e39-a46b-0ba0f2d3b6a2",
            "PUT" to "/files/2e6dd3d9-61f8-4e39-a46b-0ba0f2d3b6a2_Preview",
            "GET" to "/files/2e6dd3d9-61f8-4e39-a46b-0ba0f2d3b6a2_Preview",
            "GET" to "/isalive", "GET" to "/auth", "PUT" to "/auth", "GET" to "/chat",
            "GET" to OnlineUpdateRules.UPDATE_INFO_PATH, "GET" to OnlineUpdateRules.UPDATE_APK_PATH,
        )) {
            val verdict = judge(method, path, "android", "3", 12)
            assertEquals("$method $path", Verdict.OpenRoute, verdict)
            assertFalse(verdict.blocked)
        }
    }

    @Test
    fun `current or newer android app passes`() {
        assertEquals(Verdict.UpToDate, judge("GET", "/lobbies", "android", "12", 12))
        assertEquals(Verdict.UpToDate, judge("GET", "/lobbies", "android", "13", 12))
    }

    @Test
    fun `app without headers counts as android build 0`() {
        assertEquals(Verdict.Outdated, judge("GET", "/lobbies", null, null, 1))
        assertEquals(Verdict.Outdated, judge("GET", "/lobbies", "android", "garbage", 1))
        assertEquals(0, OnlineUpdateRules.parseBuild(null))
        assertEquals(0, OnlineUpdateRules.parseBuild("-5"))
        assertEquals(7, OnlineUpdateRules.parseBuild(" 7 "))
    }

    @Test
    fun `desktop game is never refused`() {
        assertEquals(Verdict.NotAndroid, judge("GET", "/lobbies", "desktop", "0", 12))
        assertEquals(Verdict.NotAndroid, judge("GET", "/files/2e6dd3d9-61f8-4e39-a46b-0ba0f2d3b6a2", "Desktop", null, 12))
    }

    @Test
    fun `refusal carries both markers and the required build`() {
        val body = OnlineUpdateRules.refusalBody(12, 3)
        assertTrue("old apps look for the key marker", body.contains(OnlineServer.BAD_KEY_MARKER))
        assertTrue(body.contains(OnlineUpdateRules.UPDATE_REQUIRED_MARKER))
        assertEquals(12, OnlineUpdateRules.parseRequiredBuild(body))
        assertNull(OnlineUpdateRules.parseRequiredBuild("unciv-online-bad-key: missing or wrong server key"))
        assertNull(OnlineUpdateRules.parseRequiredBuild(null))
    }

    @Test
    fun `client turns the refusal into an update request, a wrong key stays a key error`() {
        val update = OnlineServer.classifyFailure("Lobby list", "http://x/lobbies", 401, OnlineUpdateRules.refusalBody(12, 3))
        assertTrue(update is UpdateRequiredException)
        assertEquals(12, (update as UpdateRequiredException).requiredBuild)

        val badKey = OnlineServer.classifyFailure("Lobby list", "http://x/lobbies", 401, "unciv-online-bad-key: missing or wrong server key")
        assertTrue(badKey is OnlineKeyRejectedException)
    }

    @Test
    fun `app headers name the build and the platform`() {
        val headers = OnlineServer.keyHeader()
        assertTrue(headers.containsKey(OnlineUpdateRules.BUILD_HEADER))
        assertEquals(OnlineServer.platformName, headers[OnlineUpdateRules.PLATFORM_HEADER])
        assertTrue(OnlineServer.withKey(mapOf("Authorization" to "x")).containsKey(OnlineUpdateRules.PLATFORM_HEADER))
    }

    @Test
    fun `sha256 of a file matches the known value`() {
        val file: File = Files.createTempFile("unciv-update-test", ".apk").toFile()
        try {
            file.writeText("abc", Charsets.US_ASCII)
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", AppUpdater.sha256Hex(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `only an open range bytes=N- is continued`() {
        assertEquals("bytes=1310720-", OnlineUpdateRules.rangeRequest(1_310_720))
        assertEquals(1_310_720L, OnlineUpdateRules.parseRangeStart("bytes=1310720-"))
        assertEquals(0L, OnlineUpdateRules.parseRangeStart(" bytes=0- "))
        assertEquals(1_310_720L, OnlineUpdateRules.parseRangeStart(OnlineUpdateRules.rangeRequest(1_310_720)))
        // everything else gets the whole file
        assertNull(OnlineUpdateRules.parseRangeStart(null))
        assertNull(OnlineUpdateRules.parseRangeStart(""))
        assertNull(OnlineUpdateRules.parseRangeStart("bytes=0-99"))
        assertNull(OnlineUpdateRules.parseRangeStart("bytes=-500"))
        assertNull(OnlineUpdateRules.parseRangeStart("bytes=0-,100-"))
        assertNull(OnlineUpdateRules.parseRangeStart("items=5-"))
        assertNull(OnlineUpdateRules.parseRangeStart("bytes=abc-"))
    }

    @Test
    fun `content range names the rest of the file`() {
        assertEquals("bytes 1310720-28000764/28000765", OnlineUpdateRules.contentRange(1_310_720, 28_000_765))
        assertEquals("bytes 0-9/10", OnlineUpdateRules.contentRange(0, 10))
    }

    @Test
    fun `network timeouts leave room for a slow relay`() {
        // 2026-12-03: the TLS handshake through a Funnel relay took 7-9 s, a whole update check 25 s
        assertTrue(OnlineServer.CONNECT_TIMEOUT_MS >= 15_000)
        assertTrue(OnlineServer.READ_TIMEOUT_MS >= 30_000)
        assertTrue(OnlineServer.REQUEST_TIMEOUT_MS >= OnlineServer.CONNECT_TIMEOUT_MS + OnlineServer.READ_TIMEOUT_MS)
    }

    @Test
    fun `update texts translate to Russian`() {
        UncivGame.Current = UncivGame()
        UncivGame.Current.settings = GameSettings()
        val translations = Translations()
        translations.readAllLanguagesTranslation()
        for ((key, value) in translations) UncivGame.Current.translations[key] = value

        assertEquals("Вышла новая версия Unciv Online: сборка 12 (у вас 11). Для сетевой игры нужно обновиться.",
            "A new version of Unciv Online is out: build [12] (you have [11]). You need to update to play online.".tr("Russian"))
        assertEquals("Версия 5.0.1 (сборка 12)", "{Version} 5.0.1 {(build [12])}".tr("Russian"))
        assertEquals("Не удалось скачать обновление: нет связи с сервером - проверьте интернет или попробуйте позже. " +
                "Загрузка продолжится с места обрыва.",
            "Could not download the update: [${AppUpdater.NO_CONNECTION_MESSAGE.tr("Russian")}]".tr("Russian"))
    }
}
