package com.smsread.app.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** An explicit, out-of-band SHA-256 leaf certificate pin; never trust on first use. */
internal object TlsTransport {
    fun fingerprint(input: String): String {
        val clean = input.trim().replace(":", "").lowercase(java.util.Locale.ROOT)
        require(clean.matches(Regex("[0-9a-f]{64}"))) { "Invalid SHA-256 fingerprint" }
        return clean
    }

    fun trustManager(pin: String): X509TrustManager {
        val expected = fingerprint(pin).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates are not accepted")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("Missing server certificate")
                if (!MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(leaf.encoded)))
                    throw CertificateException("Server certificate does not match the configured fingerprint")
                leaf.checkValidity()
                if (leaf.basicConstraints >= 0 ||
                    leaf.extendedKeyUsage?.contains("1.3.6.1.5.5.7.3.1") != true ||
                    leaf.keyUsage?.getOrNull(0) != true ||
                    (leaf.publicKey as? java.security.interfaces.RSAPublicKey)?.modulus?.bitLength()?.let { it < 2048 } != false)
                    throw CertificateException("Invalid private server certificate")
            }
        }
    }

    // Only for a literal private IPv4 (no DNS). Prefer a directly connected Wi-Fi network
    // even if Android has not validated Internet access. Never bypass an active VPN.
    internal fun privateAddress(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4 || parts.any { !it.matches(Regex("0|[1-9][0-9]{0,2}")) }) return null
        val n = parts.map { it.toInt() }
        if (n.any { it !in 0..255 }) return null
        if (!(n[0] == 10 || n[0] == 172 && n[1] in 16..31 || n[0] == 192 && n[1] == 168)) return null
        return n.map { it.toByte() }.toByteArray()
    }

    internal fun sameSubnet(a: ByteArray, b: ByteArray, bits: Int): Boolean {
        if (a.size != 4 || b.size != 4 || bits !in 1..32) return false
        return (0 until bits).all { bit ->
            val mask = 1 shl (7 - bit % 8)
            (a[bit / 8].toInt() and mask) == (b[bit / 8].toInt() and mask)
        }
    }

    private fun connection(url: URL, pin: String?, context: Context?): HttpsURLConnection {
        val address = if (pin != null) privateAddress(url.host) else null
        if (address != null && context != null) {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                val active = cm.getNetworkCapabilities(cm.activeNetwork)
                if (active?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) {
                    val wifi = cm.allNetworks.firstOrNull { network ->
                        cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                            cm.getLinkProperties(network)?.linkAddresses?.any { link ->
                                link.address is Inet4Address && sameSubnet(address, link.address.address, link.prefixLength)
                            } == true
                    }
                    if (wifi != null) return wifi.openConnection(url, Proxy.NO_PROXY) as HttpsURLConnection
                }
            }
        }
        return url.openConnection() as HttpsURLConnection
    }

    fun open(url: URL, pin: String?, context: Context? = null): HttpsURLConnection {
        require(url.protocol == "https" && url.host.isNotBlank() && url.userInfo == null && url.ref == null)
        val manager = pin?.let { trustManager(it) }
        return connection(url, pin, context).apply {
            instanceFollowRedirects = false
            // Keep the platform hostname/IP SAN verifier unchanged. No global TLS changes.
            if (manager != null) sslSocketFactory = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(manager), null)
            }.socketFactory
        }
    }

    /** A renewal is checked without transmitting account/device credentials. */
    fun verifyHealth(endpoint: String, pin: String, context: Context) {
        val base = URL(endpoint.trimEnd('/'))
        require(base.query == null && base.ref == null)
        val connection = open(URL(base.toString() + "/health"), pin, context)
        try {
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.useCaches = false
            check(connection.responseCode == 200)
        } finally {
            connection.disconnect()
        }
    }
}
