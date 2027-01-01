package com.smsread.app.sync

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.io.IOException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLServerSocket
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
            val server = tls.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
            val received = AtomicInteger()
            val thread = kotlin.concurrent.thread(isDaemon = true, name = "test-private-tls") {
                while (!server.isClosed) {
                    try {
                        (server.accept() as SSLSocket).use { socket ->
                            socket.soTimeout = 5000
                            socket.startHandshake()
                            val reader = socket.inputStream.bufferedReader(Charsets.US_ASCII)
                            val request = reader.readLine()
                            if (request != null && request.startsWith("GET ")) {
                                while (true) {
                                    val header = reader.readLine() ?: break
                                    if (header.isEmpty()) break
                                }
                                received.incrementAndGet()
                                socket.outputStream.write(("HTTP/1.1 302 Found\r\n" +
                                    "Location: https://example.invalid\r\nContent-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                socket.outputStream.flush()
                            }
                        }
                    } catch (_: IOException) {
                        // A rejected peer can close the connection during the handshake.
                    }
                }
            }
            try {
                fun connect(host: String, fingerprint: String?): Int {
                    val conn = TlsTransport.open(URL("https://$host:${server.localPort}/"), fingerprint)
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
            } finally { server.close(); thread.join(6000) }
        } finally { directory.deleteRecursively() }
    }
}
