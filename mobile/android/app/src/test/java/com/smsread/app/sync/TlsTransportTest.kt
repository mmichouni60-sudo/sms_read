package com.smsread.app.sync

import com.sun.net.httpserver.HttpsServer
import com.sun.net.httpserver.HttpsConfigurator
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URL
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

class TlsTransportTest {
    @Test fun fingerprintsAndPrivateSubnet() {
        val pin = "ab".repeat(32)
        assertEquals(pin, TlsTransport.fingerprint(pin.uppercase().chunked(2).joinToString(":")))
        assertTrue(runCatching { TlsTransport.fingerprint("abc") }.isFailure)
        val a = TlsTransport.privateAddress("10.23.45.67")!!
        assertTrue(TlsTransport.sameSubnet(a, TlsTransport.privateAddress("10.23.45.68")!!, 24))
        assertFalse(TlsTransport.sameSubnet(a, TlsTransport.privateAddress("10.23.46.1")!!, 24))
        assertNull(TlsTransport.privateAddress("8.8.8.8"))
        assertNull(TlsTransport.privateAddress("10.0.0.256"))
    }

    @Test fun actualHttpsRejectsWrongPinWrongHostAndUntrustedChain() {
        val directory = Files.createTempDirectory("sms-read-test-tls").toFile()
        try {
            val storeFile = directory.resolve("test.p12")
            val password = "temporary-test-only".toCharArray()
            val keytool = java.io.File(System.getProperty("java.home"), "bin/keytool").absolutePath
            val process = ProcessBuilder(keytool, "-genkeypair", "-alias", "test", "-keyalg", "RSA",
                "-keysize", "2048", "-dname", "CN=private-test", "-validity", "2", "-storetype", "PKCS12",
                "-keystore", storeFile.absolutePath, "-storepass", String(password),
                "-ext", "SAN=ip:127.0.0.1", "-ext", "EKU=serverAuth", "-ext", "KU=digitalSignature,keyEncipherment",
                "-ext", "BC=ca:false", "-noprompt").redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.waitFor())
            val store = KeyStore.getInstance("PKCS12").apply {
                storeFile.inputStream().use { load(it, password) }
            }
            val pin = MessageDigest.getInstance("SHA-256").digest(store.getCertificate("test").encoded)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            val manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
            val tls = SSLContext.getInstance("TLS").apply { init(manager.keyManagers, null, null) }
            val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.httpsConfigurator = HttpsConfigurator(tls)
            val received = AtomicInteger()
            server.createContext("/") { exchange ->
                received.incrementAndGet()
                exchange.responseHeaders.add("Location", "https://example.invalid")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            server.start()
            try {
                fun connect(host: String, fingerprint: String?): Int {
                    val conn = TlsTransport.open(URL("https://$host:${server.address.port}/"), fingerprint)
                    try {
                        conn.connectTimeout = 5000
                        conn.readTimeout = 5000
                        conn.setRequestProperty("Authorization", "Bearer synthetic-fixture")
                        return conn.responseCode
                    } finally { conn.disconnect() }
                }
                assertEquals(302, connect("127.0.0.1", pin))
                assertEquals(1, received.get())
                for ((host, fingerprint) in listOf("127.0.0.1" to "00".repeat(32), "localhost" to pin, "127.0.0.1" to null)) {
                    assertTrue(runCatching { connect(host, fingerprint) }.exceptionOrNull() is java.io.IOException)
                }
                assertEquals(1, received.get())
            } finally { server.stop(0) }
        } finally { directory.deleteRecursively() }
    }
}
