package com.edusing.chamcongtvbox.data.remote

import android.util.Log
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.TlsVersion
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertPathValidator
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Khởi tạo [OkHttpClient] tối ưu cho máy chủ API (khớp hành vi `ApiClient.cs` trên Windows):
 * - Cố định **HTTP/1.1** và ưu tiên **TLS 1.2** (kèm dự phòng TLS 1.3 / `COMPATIBLE_TLS`) để
 *   không bị lỗi bắt tay SSL trên TV Box đời cũ hoặc bộ định tuyến chặn TLS 1.3 / HTTP/2.
 * - Ưu tiên địa chỉ **IPv4** trước IPv6 để tránh treo mạng khi Wi-Fi cấp DNS IPv6 không đi ra ngoài được.
 */
internal object HttpClientFactory {

    private const val TAG = "AttendanceApiClient"
    internal const val SAFE_MIN_VALID_CLOCK_MS = 1_735_689_600_000L // 2025-01-01T00:00:00Z

    private const val ISRG_ROOT_X1_PEM =
        "-----BEGIN CERTIFICATE-----\n" +
            "MIIFazCCA1OgAwIBAgIRAIIQz7DSQONZRGPgu2OCiwAwDQYJKoZIhvcNAQELBQAw\n" +
            "TzELMAkGA1UEBhMCVVMxKTAnBgNVBAoTIEludGVybmV0IFNlY3VyaXR5IFJlc2Vh\n" +
            "cmNoIEdyb3VwMRUwEwYDVQQDEwxJU1JHIFJvb3QgWDEwHhcNMTUwNjA0MTEwNDM4\n" +
            "WhcNMzUwNjA0MTEwNDM4WjBPMQswCQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJu\n" +
            "ZXQgU2VjdXJpdHkgUmVzZWFyY2ggR3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBY\n" +
            "MTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAK3oJHP0FDfzm54rVygc\n" +
            "h77ct984kIxuPOZXoHj3dcKi/vVqbvYATyjb3miGbESTtrFj/RQSa78f0uoxmyF+\n" +
            "0TM8ukj13Xnfs7j/EvEhmkvBioZxaUpmZmyPfjxwv60pIgbz5MDmgK7iS4+3mX6U\n" +
            "A5/TR5d8mUgjU+g4rk8Kb4Mu0UlXjIB0ttov0DiNewNwIRt18jA8+o+u3dpjq+sW\n" +
            "T8KOEUt+zwvo/7V3LvSye0rgTBIlDHCNAymg4VMk7BPZ7hm/ELNKjD+Jo2FR3qyH\n" +
            "B5T0Y3HsLuJvW5iB4YlcNHlsdu87kGJ55tukmi8mxdAQ4Q7e2RCOFvu396j3x+UC\n" +
            "B5iPNgiV5+I3lg02dZ77DnKxHZu8A/lJBdiB3QW0KtZB6awBdpUKD9jf1b0SHzUv\n" +
            "KBds0pjBqAlkd25HN7rOrFleaJ1/ctaJxQZBKT5ZPt0m9STJEadao0xAH0ahmbWn\n" +
            "OlFuhjuefXKnEgV4We0+UXgVCwOPjdAvBbI+e0ocS3MFEvzG6uBQE3xDk3SzynTn\n" +
            "jh8BCNAw1FtxNrQHusEwMFxIt4I7mKZ9YIqioymCzLq9gwQbooMDQaHWBfEbwrbw\n" +
            "qHyGO0aoSCqI3Haadr8faqU9GY/rOPNk3sgrDQoo//fb4hVC1CLQJ13hef4Y53CI\n" +
            "rU7m2Ys6xt0nUW7/vGT1M0NPAgMBAAGjQjBAMA4GA1UdDwEB/wQEAwIBBjAPBgNV\n" +
            "HRMBAf8EBTADAQH/MB0GA1UdDgQWBBR5tFnme7bl5AFzgAiIyBpY9umbbjANBgkq\n" +
            "hkiG9w0BAQsFAAOCAgEAVR9YqbyyqFDQDLHYGmkgJykIrGF1XIpu+ILlaS/V9lZL\n" +
            "ubhzEFnTIZd+50xx+7LSYK05qAvqFyFWhfFQDlnrzuBZ6brJFe+GnY+EgPbk6ZGQ\n" +
            "3BebYhtF8GaV0nxvwuo77x/Py9auJ/GpsMiu/X1+mvoiBOv/2X/qkSsisRcOj/KK\n" +
            "NFtY2PwByVS5uCbMiogziUwthDyC3+6WVwW6LLv3xLfHTjuCvjHIInNzktHCgKQ5\n" +
            "ORAzI4JMPJ+GslWYHb4phowim57iaztXOoJwTdwJx4nLCgdNbOhdjsnvzqvHu7Ur\n" +
            "TkXWStAmzOVyyghqpZXjFaH3pO3JLF+l+/+sKAIuvtd7u+Nxe5AW0wdeRlN8NwdC\n" +
            "jNPElpzVmbUq4JUagEiuTDkHzsxHpFKVK7q4+63SM1N95R1NbdWhscdCb+ZAJzVc\n" +
            "oyi3B43njTOQ5yOf+1CceWxG1bQVs5ZufpsMljq4Ui0/1lvh+wjChP4kqKOJ2qxq\n" +
            "4RgqsahDYVvTH9w7jXbyLeiNdd8XM2w9U/t7y0Ff/9yi0GE44Za4rF2LN9d11TPA\n" +
            "mRGunUHBcnWEvgJBQl9nJEiU0Zsnvgc/ubhPgXRR4Xq37Z0j4r7g1SgEEzwxA57d\n" +
            "emyPxgcYxn/eR44/KJ4EBs+lVDR3veyJm+kXQ99b21/+jh5Xos1AnX5iItreGCc=\n" +
            "-----END CERTIFICATE-----"

    @Volatile
    private var cachedNetworkTimeOffsetMs: Long = 0L

    @Volatile
    private var lastNetworkProbeMonoMs: Long = 0L

    internal fun validateChainWithPkixAtDate(
        chain: Array<out X509Certificate>,
        acceptedRoots: Collection<X509Certificate>,
        validationDate: Date,
    ) {
        if (chain.isEmpty()) throw CertificateException("Chuỗi chứng chỉ trống")
        val anchors = HashSet<TrustAnchor>(acceptedRoots.size)
        for (root in acceptedRoots) anchors.add(TrustAnchor(root, null))
        if (anchors.isEmpty()) throw CertificateException("Không có TrustAnchor hợp lệ")
        val certList = if (chain.size > 1 && chain.last().subjectX500Principal == chain.last().issuerX500Principal) {
            chain.dropLast(1)
        } else {
            chain.toList()
        }
        val certPath = CertificateFactory.getInstance("X.509").generateCertPath(certList)
        val params = PKIXParameters(anchors).apply {
            isRevocationEnabled = false
            date = validationDate
        }
        CertPathValidator.getInstance("PKIX").validate(certPath, params)
    }

    private fun resolveNetworkFallbackDateIfClockSkewed(systemNowMs: Long = System.currentTimeMillis()): Date? {
        if (systemNowMs >= SAFE_MIN_VALID_CLOCK_MS) return null
        val offset = cachedNetworkTimeOffsetMs
        if (offset != 0L && systemNowMs + offset >= SAFE_MIN_VALID_CLOCK_MS) return Date(systemNowMs + offset)
        val nowMono = System.nanoTime() / 1_000_000L
        if (lastNetworkProbeMonoMs != 0L && nowMono - lastNetworkProbeMonoMs < 15_000L) return null
        lastNetworkProbeMonoMs = nowMono
        for (probeUrl in listOf(
            "http://connectivitycheck.gstatic.com/generate_204",
            "http://cmis.io.vn/api/health",
            "http://paluzz.com"
        )) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(probeUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 2_200
                    readTimeout = 2_200
                    requestMethod = "HEAD"
                }
                conn.connect()
                val srvMs = conn.date
                if (srvMs >= SAFE_MIN_VALID_CLOCK_MS) {
                    cachedNetworkTimeOffsetMs = srvMs - System.currentTimeMillis()
                    trySyncRootSystemClockIfAvailable(srvMs)
                    return Date(srvMs)
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        return null
    }

    private fun trySyncRootSystemClockIfAvailable(epochMs: Long) {
        val sec = epochMs / 1000L
        for (suPath in listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su")) {
            runCatching {
                val f = File(suPath)
                if (!f.exists() || !f.canExecute()) return@runCatching
                val proc = Runtime.getRuntime()
                    .exec(arrayOf(suPath, "-c", "toybox date -u @$sec >/dev/null 2>&1 || date -u @$sec >/dev/null 2>&1"))
                if (!com.edusing.chamcongtvbox.data.local.AndroidApkInstaller.waitForProcessCompat(proc, 2_000L)) {
                    com.edusing.chamcongtvbox.data.local.AndroidApkInstaller.destroyProcessCompat(proc)
                }
                return
            }
        }
    }

    internal val compositeTlsBundle: Pair<SSLSocketFactory, X509TrustManager>? by lazy {
        runCatching {
            val sysTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(null as KeyStore?)
            }
            val sysTm = sysTmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull() ?: return@runCatching null
            val cf = CertificateFactory.getInstance("X.509")
            val isrgCert = ByteArrayInputStream(ISRG_ROOT_X1_PEM.toByteArray(Charsets.US_ASCII)).use {
                cf.generateCertificate(it) as X509Certificate
            }
            val extraKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("isrg_root_x1", isrgCert)
            }
            val extraTm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(extraKs)
            }.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()

            val mergedTm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    sysTm.checkClientTrusted(chain, authType)
                }

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    try {
                        sysTm.checkServerTrusted(chain, authType)
                    } catch (primaryErr: CertificateException) {
                        try {
                            if (extraTm != null) {
                                extraTm.checkServerTrusted(chain, authType)
                                return
                            }
                        } catch (_: CertificateException) {
                        }
                        val netDate = resolveNetworkFallbackDateIfClockSkewed()
                        if (netDate != null && !chain.isNullOrEmpty()) {
                            val roots = (sysTm.acceptedIssuers ?: emptyArray()).toList() + listOf(isrgCert)
                            validateChainWithPkixAtDate(chain, roots, netDate)
                            return
                        }
                        throw primaryErr
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> =
                    (sysTm.acceptedIssuers ?: emptyArray()) + (extraTm?.acceptedIssuers ?: emptyArray())
            }
            val ctx = runCatching { SSLContext.getInstance("TLSv1.2") }.getOrElse { SSLContext.getInstance("TLS") }
            ctx.init(null, arrayOf<TrustManager>(mergedTm), SecureRandom())
            ctx.socketFactory to mergedTm
        }.getOrNull()
    }

    fun applyCompositeTlsCompat(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        val bundle = compositeTlsBundle ?: return builder
        return builder.sslSocketFactory(bundle.first, bundle.second)
    }

    /** DNS ưu tiên IPv4 trước IPv6 (máy chủ `api.*` chỉ dùng IPv4). */
    val ipv4FirstDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
        }
    }

    /** Client chính: HTTP/1.1 + TLS 1.2 ưu tiên + ISRG Root X1 cho Android TV Box 6.0–15. */
    fun createPrimaryClient(): OkHttpClient = applyCompositeTlsCompat(
        OkHttpClient.Builder()
            .dns(ipv4FirstDns)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .connectionSpecs(
                listOf(
                    ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                        .tlsVersions(TlsVersion.TLS_1_2)
                        .build(),
                    ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
                        .tlsVersions(TlsVersion.TLS_1_2)
                        .build(),
                    ConnectionSpec.CLEARTEXT,
                )
            )
    ).build()

    /** Client dự phòng: tạo kết nối mới hoàn toàn (không tái dùng socket cũ) + bật cả TLS 1.2/1.3 + ISRG Root X1. */
    fun createFallbackClient(): OkHttpClient = applyCompositeTlsCompat(
        OkHttpClient.Builder()
            .dns(ipv4FirstDns)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .connectionSpecs(
                listOf(
                    ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                        .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3)
                        .build(),
                    ConnectionSpec.COMPATIBLE_TLS,
                    ConnectionSpec.CLEARTEXT,
                )
            )
    ).build()

    /** Ghi log lỗi an toàn (không vỡ trong unit test JVM thuần). */
    fun logError(context: String, error: Throwable) {
        runCatching { Log.e(TAG, "$context: ${error.javaClass.simpleName}: ${error.message}", error) }
    }

    /** Chuyển ngoại lệ mạng thành thông báo tiếng Việt rõ nguyên nhân kèm tên máy chủ để dễ xử lý. */
    fun formatConnectionError(apiDomain: String, e: Throwable): String {
        val root = rootCause(e)
        val detail = root.message?.takeIf { it.isNotBlank() } ?: root.javaClass.simpleName
        return when (root) {
            is UnknownHostException ->
                "Không phân giải được tên miền ($apiDomain). Kiểm tra Wi-Fi/DNS trên máy. [$detail]"
            is SSLHandshakeException, is SSLException ->
                "Lỗi bắt tay bảo mật HTTPS/SSL tới $apiDomain. Kiểm tra ngày giờ hệ thống hoặc tường lửa mạng. [$detail]"
            is SocketTimeoutException ->
                "Hết thời gian chờ phản hồi từ $apiDomain. Kiểm tra kết nối Internet. [$detail]"
            is ConnectException ->
                "Không thể kết nối tới $apiDomain (máy chủ từ chối hoặc bị chặn tường lửa). [$detail]"
            is EOFException ->
                "Kết nối tới $apiDomain bị ngắt giữa chừng. Vui lòng thử đăng nhập lại. [$detail]"
            is IllegalArgumentException ->
                "Địa chỉ máy chủ không hợp lệ ($apiDomain): $detail"
            else ->
                "Lỗi kết nối máy chủ ($apiDomain): $detail"
        }
    }

    private fun rootCause(t: Throwable): Throwable {
        var cur = t
        var guard = 0
        while (cur.cause != null && cur.cause !== cur && guard++ < 8) {
            cur = cur.cause!!
        }
        return cur
    }
}
