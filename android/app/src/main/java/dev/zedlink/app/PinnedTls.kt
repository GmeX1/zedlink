package dev.zedlink.app

import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Cryptographic TLS certificate pinning for direct LAN / hotspot connections.
 * Public/Funnel/zrok routes ALWAYS use the standard Android WebPKI TrustManager.
 * All derived OkHttpClients share a single Dispatcher and ConnectionPool to avoid thread leaks.
 */
object PinnedTls {
    private val hexPinPattern = Regex("^[0-9a-f]{64}$")

    private val sharedBaseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .pingInterval(25L, TimeUnit.SECONDS)
            .connectTimeout(10_000L, TimeUnit.MILLISECONDS)
            .readTimeout(20_000L, TimeUnit.MILLISECONDS)
            .writeTimeout(20_000L, TimeUnit.MILLISECONDS)
            .build()
    }

    private data class PinnedSslBundle(
        val socketFactory: SSLSocketFactory,
        val trustManager: X509TrustManager,
        val hostnameVerifier: HostnameVerifier,
    )

    private val pinnedBundles = ConcurrentHashMap<String, PinnedSslBundle>()

    fun normalizePin(pin: String?): String? =
        pin?.trim()?.lowercase()?.takeIf { hexPinPattern.matches(it) }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun isPrivateIpLiteral(host: String): Boolean {
        val bare = host.trim().removePrefix("[").removeSuffix("]")
        if (bare.isEmpty()) return false
        val looksIp = bare.all { it in '0'..'9' || it == '.' } || bare.contains(':')
        if (!looksIp) return false
        val addr = runCatching { InetAddress.getByName(bare) }.getOrNull() ?: return false
        return isPrivateInetAddress(addr)
    }

    fun isPrivateInetAddress(addr: InetAddress): Boolean = when (addr) {
        is Inet4Address -> {
            val b = addr.address
            val o0 = b[0].toInt() and 0xff
            val o1 = b[1].toInt() and 0xff
            addr.isLoopbackAddress ||
                addr.isSiteLocalAddress ||
                addr.isLinkLocalAddress ||
                (o0 == 100 && o1 in 64..127)
        }
        is Inet6Address -> {
            val b = addr.address
            val first = ((b[0].toInt() and 0xff) shl 8) or (b[1].toInt() and 0xff)
            addr.isLoopbackAddress ||
                addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress ||
                ((first and 0xfe00) == 0xfc00)
        }
        else -> false
    }

    fun standardClient(connectTimeoutMs: Long = 10_000L, readTimeoutMs: Long = 20_000L): OkHttpClient =
        sharedBaseClient.newBuilder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

    fun pinnedLanClient(
        expectedSha256Hex: String,
        connectTimeoutMs: Long = 4_000L,
        readTimeoutMs: Long = 20_000L,
    ): OkHttpClient {
        val expected = normalizePin(expectedSha256Hex)
            ?: throw IllegalArgumentException("Invalid LAN TLS SHA-256 fingerprint")
        val bundle = pinnedBundles.computeIfAbsent(expected) { buildPinnedBundle(it) }
        return sharedBaseClient.newBuilder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .sslSocketFactory(bundle.socketFactory, bundle.trustManager)
            .hostnameVerifier(bundle.hostnameVerifier)
            .build()
    }

    private fun buildPinnedBundle(expectedHex: String): PinnedSslBundle {
        val expectedBytes = expectedHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates are not supported")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("LAN gateway presented an empty certificate chain")
                val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                if (!MessageDigest.isEqual(actual, expectedBytes)) {
                    throw CertificateException("LAN gateway TLS certificate fingerprint did not match expected pin")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), SecureRandom())
        }
        val hostnameVerifier = HostnameVerifier { hostname, session ->
            if (!isPrivateIpLiteral(hostname)) return@HostnameVerifier false
            val leaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                ?: throw SSLPeerUnverifiedException("Missing LAN peer certificate")
            val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
            MessageDigest.isEqual(actual, expectedBytes)
        }
        return PinnedSslBundle(sslContext.socketFactory, trustManager, hostnameVerifier)
    }
}
