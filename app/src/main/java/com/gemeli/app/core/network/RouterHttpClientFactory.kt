package com.gemeli.app.core.network

import okhttp3.ConnectionSpec
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.TlsVersion
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * In-memory cookie jar scoped to a single router session.
 */
class InMemoryCookieJar : CookieJar {
    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val host = url.host
        val existing = store.getOrPut(host) { mutableListOf() }
        synchronized(existing) {
            cookies.forEach { incoming ->
                existing.removeAll { it.name == incoming.name && it.path == incoming.path }
                existing.add(incoming)
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val list = store[url.host] ?: return emptyList()
        val now = System.currentTimeMillis()
        synchronized(list) {
            list.removeAll { it.expiresAt < now }
            return list.filter { it.matches(url) }
        }
    }

    fun clear() {
        store.clear()
    }
}

/**
 * Builds OkHttpClients strictly confined to the local LAN gateway IP,
 * bound to the Wi-Fi SocketFactory, and accepting self-signed certs + TLS 1.0/1.1
 * (required by many older home routers) strictly for the detected local gateway IP.
 */
object RouterHttpClientFactory {

    fun create(
        allowedGatewayHost: String,
        wifiSocketFactory: SocketFactory? = null,
        allowLoopbackForTest: Boolean = false,
        forceTls10: Boolean = false,
        cookieJar: InMemoryCookieJar = InMemoryCookieJar()
    ): OkHttpClient {
        val lanOnlyInterceptor = Interceptor { chain ->
            val request = chain.request()
            val host = request.url.host
            if (!PrivateIpGuard.isPrivateLanIp(host, allowLoopbackForTest)) {
                throw IOException("Blocked non-local host: $host")
            }
            if (host != allowedGatewayHost) {
                throw IOException("Blocked unexpected host: $host (expected $allowedGatewayHost)")
            }
            chain.proceed(request)
        }

        @Suppress("DEPRECATION")
        val compatAllSpec = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
            .tlsVersions(
                TlsVersion.TLS_1_3,
                TlsVersion.TLS_1_2,
                TlsVersion.TLS_1_1,
                TlsVersion.TLS_1_0
            )
            .allEnabledCipherSuites()
            .build()

        val tls12Spec = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
            .tlsVersions(TlsVersion.TLS_1_2)
            .allEnabledCipherSuites()
            .build()

        @Suppress("DEPRECATION")
        val tls10Spec = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
            .tlsVersions(TlsVersion.TLS_1_0, TlsVersion.TLS_1_1)
            .allEnabledCipherSuites()
            .build()

        @Suppress("DEPRECATION")
        val tls10OnlySpec = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
            .tlsVersions(TlsVersion.TLS_1_0)
            .allEnabledCipherSuites()
            .build()

        val specs = if (forceTls10) {
            listOf(tls10OnlySpec, ConnectionSpec.CLEARTEXT)
        } else {
            listOf(compatAllSpec, tls12Spec, tls10Spec, ConnectionSpec.CLEARTEXT)
        }

        val builder = OkHttpClient.Builder()
            .cookieJar(cookieJar)
            .addInterceptor(lanOnlyInterceptor)
            .addNetworkInterceptor(lanOnlyInterceptor)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionSpecs(specs)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        if (wifiSocketFactory != null) {
            builder.socketFactory(wifiSocketFactory)
        }

        // Support older routers with self-signed certs & TLS 1.0/1.1 ONLY when host == allowedGatewayHost
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = runCatching {
            SSLContext.getInstance(if (forceTls10) "TLSv1" else "TLS")
        }.getOrElse {
            SSLContext.getInstance("TLS")
        }.apply {
            init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        }
        builder.sslSocketFactory(LegacyTlsSocketFactory(sslContext.socketFactory, forceTls10), trustManager)
        builder.hostnameVerifier { hostname, _ ->
            hostname == allowedGatewayHost && PrivateIpGuard.isPrivateLanIp(hostname, allowLoopbackForTest)
        }

        return builder.build()
    }
}

private class LegacyTlsSocketFactory(
    private val delegate: SSLSocketFactory,
    private val forceTls10: Boolean
) : SSLSocketFactory() {

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        enableLegacyProtocols(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(host: String, port: Int): Socket =
        enableLegacyProtocols(delegate.createSocket(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        enableLegacyProtocols(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        enableLegacyProtocols(delegate.createSocket(host, port))

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        enableLegacyProtocols(delegate.createSocket(address, port, localAddress, localPort))

    private fun enableLegacyProtocols(socket: Socket): Socket {
        if (socket is SSLSocket) {
            val supported = socket.supportedProtocols?.toSet().orEmpty()
            val preferred = if (forceTls10) {
                listOf("TLSv1")
            } else {
                listOf("TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1")
            }
            val enabled = preferred.filter { it in supported }
            if (enabled.isNotEmpty()) {
                socket.enabledProtocols = enabled.toTypedArray()
            }
            val compatibleCiphers = socket.supportedCipherSuites.filter { it in legacyCipherSuites }
            socket.enabledCipherSuites = (socket.enabledCipherSuites.asList() + compatibleCiphers)
                .distinct()
                .toTypedArray()
        }
        return socket
    }

    private companion object {
        val legacyCipherSuites = setOf(
            "TLS_RSA_WITH_AES_128_CBC_SHA",
            "TLS_RSA_WITH_AES_256_CBC_SHA",
            "TLS_RSA_WITH_3DES_EDE_CBC_SHA",
            "SSL_RSA_WITH_3DES_EDE_CBC_SHA",
            "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
            "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA"
        )
    }
}
