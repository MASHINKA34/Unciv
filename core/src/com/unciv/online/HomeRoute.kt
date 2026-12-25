package com.unciv.online

import com.unciv.logic.multiplayer.storage.SimpleHttp
import com.unciv.online.shared.OnlineUpdateRules
import com.unciv.utils.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Keep the logical URL, save data and password keys intact. Map only our built-in origin. */
object HomeRoute {
    private const val endpoint = "https://portmap.io:56027"
    private const val der = "MIIEczCCAtugAwIBAgIUfVUl7dMPSozQkOCsYaLDgZnfblQwDQYJKoZIhvcNAQELBQAwHTEbMBkGA1UEAwwSSG9tZSBwcml2YXRlIHJvdXRlMB4XDTI2MTIxNjA3NTk0OVoXDTMxMTIxNTA3NTk0OVowHTEbMBkGA1UEAwwSSG9tZSBwcml2YXRlIHJvdXRlMIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAvtUi+SrMGYAGQTALgQfa++c/UYsKUS1DQqwRxfg94dmP33OsQSh222Cl5OPjfVHTt1jkul21NIaT7ZvCY304igpWWGAp2llwFQWRhq6HtfZjPrnsOItLKI0nhKQtFwjfHwOb7b3pSii8hmLnCAGYllEDVCLpNjEMnBHngrgolOIMk2PbVQRj1UsH2W63H35wq8lYsXUgqQ9Ch0pRwojfE4WDo2/WrUGRsuschgpalLOmlxbYaRdQsHquH6noRPgDk5yDRUagKehJc4aa4zvcvXCObP7hRMs7t1diBRN0QbvSTR3P+0a0UNUzn1nvOxeZIkzzM91VpedzKxPijvsORSzCptuI6oj2bFsj6MAG+8T5OW519jJFUAhw6DeJ9k1OkYHLGB6qt0/xC5pbWd1bR8/cnWryNlpwquK2yGGT1N39Vj/0KdqNWC2kPfX7prp1tUsZdY0zLHMTF1+mYsj/yguRDdksorW8/zuJ4dwh2mL43BLiAEP2JYIvIKuQ0SunAgMBAAGjgaowgacwHQYDVR0OBBYEFPmqCtoR7wfB2okHs5KVC9Fk8k9rMB8GA1UdIwQYMBaAFPmqCtoR7wfB2okHs5KVC9Fk8k9rMDIGA1UdEQQrMCmCG2dsZW4yODNuLTU2MDI3LnBvcnRtYXAuaG9zdIIKcG9ydG1hcC5pbzAMBgNVHRMBAf8EAjAAMA4GA1UdDwEB/wQEAwIFoDATBgNVHSUEDDAKBggrBgEFBQcDATANBgkqhkiG9w0BAQsFAAOCAYEAUUYRRP88V7YOVxxB/6H/Om4pdePqt0V5Qk6/eYcA/5zP0QGGBYY3I6xJvMSxS2eCK+uLs9xlZnVaZKxXwn7CAPBtPTh0LOpEQwuZqgY6OktntWkT+LbxbBS2vRKOdCk50WLMxgM7YrfL29zsbYZmTGstuYB3DvaDwDRPw82BqzUH5gqDLS4MIv8nefJ7w6cId9wU+a9Tl0+qserjifr22inqRUPGNOL0N4d5ynk0/HxChYD4ZZgUoKDeB9ekcJaveL6i40NId0lvkIGySOMlA6a6naVSE7b2VfGPS5CaGOL0tunM8p6255Gj6fmmyF2NmrL2mDFJAesEXv9Vk52fh4kMwlIZuGddUk9st4n5Mb8WLi6mwxCoRV9kJepLJKXDwZZkoMeUM1PkWEbS17VzMRhWhOz2fZrdsoEN2lljJDyEWlZgIIiD9J2b0cknsEbZumztu4GRrNUfdlZC3tiXaIkfr7BLAnsF+cwTfn3AXlvj+Dr7nuym1xlS9v/BzGL+"
    @Volatile private var lastFailure: Long? = null
    private val certificate by lazy {
        val text = "-----BEGIN CERTIFICATE-----\n" + der.chunked(64).joinToString("\n") + "\n-----END CERTIFICATE-----\n"
        CertificateFactory.getInstance("X.509").generateCertificate(text.byteInputStream()) as X509Certificate
    }
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers() = arrayOf(certificate)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("No TLS clients accepted")
        }
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("No server certificate")
            leaf.checkValidity()
            if (!MessageDigest.isEqual(leaf.encoded, certificate.encoded))
                throw CertificateException("Wrong home server certificate")
        }
    }
    private val factory by lazy {
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
    }
    val statusClient by lazy {
        HttpClient(CIO) {
            followRedirects = false
            engine { https { trustManager = trust } }
            install(HttpTimeout) {
                connectTimeoutMillis = 5000
                requestTimeoutMillis = 10000
                socketTimeoutMillis = 7000
            }
        }
    }
    fun address(url: String): String? {
        val original = OnlineServer.defaultServerUrl.trimEnd('/')
        if (!original.startsWith("https://") || !original.endsWith(".ts.net") ||
            (url != original && !url.startsWith("$original/"))) return null
        val last = lastFailure
        if (last != null && System.nanoTime() - last < TimeUnit.SECONDS.toNanos(30)) {
            Log.debug(OnlineServer.tag, "Route in cooldown, using original server")
            return null
        }
        return endpoint + url.removePrefix(original)
    }
    fun failed(operation: String, e: Throwable) {
        lastFailure = System.nanoTime()
        Log.warn(OnlineServer.tag, "Home route failed ($operation), original server for next 30s", e)
    }

    /** The startup check only runs once. Retry just its read-only request on the original server. */
    fun <T> withUpdateFallback(method: String, path: String, viaHome: Boolean, request: (Boolean) -> T): T {
        if (!viaHome || method != "GET" || path != OnlineUpdateRules.UPDATE_INFO_PATH)
            return request(viaHome)
        return try {
            request(true)
        } catch (e: SimpleHttp.HttpStatusException) {
            val offline = (e.code == null && e.cause is IOException) || OnlineServer.isOfflineStatus(e.code)
            if (!offline) {
                Log.debug(OnlineLogTags.update, "GET $path returned ${e.code}, no fallback", e)
                throw e
            }
            Log.warn(OnlineLogTags.update, "GET $path failed via home gateway, trying original server (2/2)", e)
            request(false)
        }
    }

    fun open(url: URL, useGateway: Boolean): HttpURLConnection {
        val mapped = if (useGateway) address(url.toString()) else null
        if (mapped == null) return url.openConnection() as HttpURLConnection
        Log.info(OnlineServer.tag, "Opening pinned home TLS port=56027 route=%s", url.path.split('/').getOrNull(1))
        return (URL(mapped).openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = factory
            instanceFollowRedirects = false
        }
    }
}
