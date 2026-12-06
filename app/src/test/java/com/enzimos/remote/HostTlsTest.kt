package com.enzimos.remote

import com.enzimos.remote.signaling.HostTls
import com.enzimos.remote.signaling.SignalingClient
import com.enzimos.remote.webrtc.LowLatencyDecoderFactory
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HostTlsTest {
    @Test
    fun `verification code matches host known vector`() {
        // Same vector as crates/signaling/src/identity.rs.
        assertEquals("767855", HostTls.verificationCode("00ff", "client", "host"))
        assertEquals("767855", HostTls.verificationCode("00FF", "client", "host"))
    }

    @Test
    fun `urls always use tls for bare addresses`() {
        assertEquals("wss://192.168.1.2:9470/v1", SignalingClient.urlFor("192.168.1.2:9470", pinned = false))
        assertEquals("wss://127.0.0.1:9470/v1", SignalingClient.urlFor("127.0.0.1:9470", pinned = false))
        assertEquals("wss://127.0.0.1:9470/v1", SignalingClient.urlFor("127.0.0.1:9470", pinned = true))
    }

    @Test
    fun `pin validation requires 64 hex characters`() {
        assertTrue(HostTls.isValidPin("0123456789abcdef".repeat(4)))
        assertTrue(HostTls.isValidPin("ABCDEF0123456789".repeat(4)))
        assertFalse(HostTls.isValidPin(null))
        assertFalse(HostTls.isValidPin(""))
        assertFalse(HostTls.isValidPin("0123456789abcdef"))
        assertFalse(HostTls.isValidPin("g".repeat(64)))
    }

    @Test
    fun `pinning trust manager rejects null and mismatched certificates by default`() {
        val cert = mockk<X509Certificate>()
        every { cert.encoded } returns byteArrayOf(1, 2, 3, 4)
        val fp = HostTls.fingerprint(cert)

        val unpinned = HostTls.PinningTrustManager(pin = null)
        assertThrows(CertificateException::class.java) {
            unpinned.checkServerTrusted(arrayOf(cert), "RSA")
        }

        val wrongPin = HostTls.PinningTrustManager(pin = "0".repeat(64))
        assertThrows(CertificateException::class.java) {
            wrongPin.checkServerTrusted(arrayOf(cert), "RSA")
        }

        val matchingPin = HostTls.PinningTrustManager(pin = fp)
        matchingPin.checkServerTrusted(arrayOf(cert), "RSA")
        assertEquals(fp, matchingPin.lastSeen)

        val pairingUnpinned = HostTls.PinningTrustManager(pin = null, allowUnpinned = true)
        pairingUnpinned.checkServerTrusted(arrayOf(cert), "RSA")
        assertEquals(fp, pairingUnpinned.lastSeen)
    }

    @Test
    fun `tls pin is verified during handshake before hello and pinned pairing connects`() {
        mockkObject(LowLatencyDecoderFactory.Companion)
        every { LowLatencyDecoderFactory.decodableCodecs() } returns listOf("h264")

        val keystoreFile = File.createTempFile("enzremote-pin-test-", ".p12")
        keystoreFile.delete()
        val serverSource = File.createTempFile("TlsWsPeer", ".java")
        val password = "test-store-password"
        val javaHome = System.getProperty("java.home")
        val keytool = File(javaHome, "bin/keytool").absolutePath
        val javaBin = File(javaHome, "bin/java").absolutePath

        val keyProc = ProcessBuilder(
            keytool,
            "-genkeypair",
            "-alias", "host",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "1",
            "-dname", "CN=enzremote-test",
            "-keystore", keystoreFile.absolutePath,
            "-storetype", "PKCS12",
            "-storepass", password,
            "-keypass", password,
        ).redirectErrorStream(true).start()
        val keytoolOut = keyProc.inputStream.bufferedReader().readText()
        assertEquals("keytool failed: $keytoolOut", 0, keyProc.waitFor())

        val keyStore = KeyStore.getInstance("PKCS12")
        keystoreFile.inputStream().use { keyStore.load(it, password.toCharArray()) }
        val serverPin = HostTls.fingerprint(keyStore.getCertificate("host"))

        // Run the test TLS peer in a clean child JVM so earlier Robolectric tests' Conscrypt provider cannot interfere.
        serverSource.writeText(TLS_WS_PEER_JAVA)
        val serverProc = ProcessBuilder(javaBin, serverSource.absolutePath, keystoreFile.absolutePath, password)
            .redirectErrorStream(true)
            .start()

        val ready = CountDownLatch(1)
        val port = AtomicInteger(-1)
        val capturedPayloads = CopyOnWriteArrayList<String>()
        val handshakeFailures = AtomicInteger(0)
        val outputLines = CopyOnWriteArrayList<String>()
        val readerThread = Thread {
            serverProc.inputStream.bufferedReader().forEachLine { line ->
                outputLines.add(line)
                when {
                    line.startsWith("PORT=") -> {
                        port.set(line.removePrefix("PORT=").toInt())
                        ready.countDown()
                    }
                    line == "HANDSHAKE_FAIL" -> handshakeFailures.incrementAndGet()
                    line.startsWith("PAYLOAD:") -> capturedPayloads.add(line.removePrefix("PAYLOAD:"))
                }
            }
            ready.countDown()
        }.apply { isDaemon = true; start() }

        try {
            assertTrue("TLS peer did not start: $outputLines", ready.await(15, TimeUnit.SECONDS) && port.get() > 0)
            val address = "127.0.0.2:${port.get()}"

            val unpinned = SignalingClient(
                deviceId = "android-test-unpinned",
                token = "unpinned-secret-token",
                pin = null,
            )
            unpinned.connect(address, autoReconnect = false)
            Thread.sleep(300)
            assertEquals(SignalingClient.State.DISCONNECTED, unpinned.state.value)
            assertTrue(unpinned.lastReject.value?.notPaired == true)
            assertTrue("unpinned client must not send hello", capturedPayloads.isEmpty())
            unpinned.destroy()

            val mismatched = SignalingClient(
                deviceId = "android-test-mismatch",
                token = "mismatched-secret-token",
                pin = "0".repeat(64),
            )
            mismatched.connect(address, autoReconnect = false)
            val mismatchDeadline = System.currentTimeMillis() + 5_000
            while (handshakeFailures.get() == 0 && System.currentTimeMillis() < mismatchDeadline) {
                Thread.sleep(50)
            }
            Thread.sleep(200)
            assertTrue("expected TLS handshake failure on pin mismatch: $outputLines", handshakeFailures.get() >= 1)
            assertTrue("mismatched pin must never send hello", capturedPayloads.isEmpty())
            mismatched.destroy()

            val pinned = SignalingClient(
                deviceId = "android-test-pinned",
                token = "pinned-secret-token",
                pin = serverPin,
            )
            pinned.connect(address, autoReconnect = false)
            val connectDeadline = System.currentTimeMillis() + 10_000
            while (pinned.state.value != SignalingClient.State.CONNECTED && System.currentTimeMillis() < connectDeadline) {
                Thread.sleep(50)
            }
            assertEquals("output=$outputLines", SignalingClient.State.CONNECTED, pinned.state.value)
            assertEquals(serverPin, pinned.observedFingerprint)
            assertEquals(1, capturedPayloads.size)
            assertTrue(capturedPayloads[0].contains("pinned-secret-token"))
            assertFalse(capturedPayloads[0].contains("unpinned-secret-token"))
            assertFalse(capturedPayloads[0].contains("mismatched-secret-token"))
            pinned.destroy()
        } finally {
            serverProc.destroyForcibly()
            readerThread.join(1_000)
            keystoreFile.delete()
            serverSource.delete()
            unmockkObject(LowLatencyDecoderFactory.Companion)
        }
    }

    private companion object {
        val TLS_WS_PEER_JAVA = """
            import java.io.*;
            import java.net.*;
            import java.nio.charset.StandardCharsets;
            import java.security.*;
            import java.util.Base64;
            import javax.net.ssl.*;

            public class TlsWsPeer {
                public static void main(String[] args) throws Exception {
                    KeyStore ks = KeyStore.getInstance("PKCS12");
                    try (FileInputStream fis = new FileInputStream(args[0])) {
                        ks.load(fis, args[1].toCharArray());
                    }
                    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                    kmf.init(ks, args[1].toCharArray());
                    SSLContext ctx = SSLContext.getInstance("TLS");
                    ctx.init(kmf.getKeyManagers(), null, null);
                    SSLServerSocket server = (SSLServerSocket) ctx.getServerSocketFactory()
                        .createServerSocket(0, 10, InetAddress.getByName("127.0.0.2"));
                    System.out.println("PORT=" + server.getLocalPort());
                    System.out.flush();
                    while (true) {
                        SSLSocket sock = (SSLSocket) server.accept();
                        new Thread(() -> handle(sock)).start();
                    }
                }

                private static void handle(SSLSocket sock) {
                    try (SSLSocket tls = sock) {
                        try {
                            tls.startHandshake();
                        } catch (Exception e) {
                            System.out.println("HANDSHAKE_FAIL");
                            System.out.flush();
                            return;
                        }
                        String headers = readHeaders(tls.getInputStream());
                        if (headers == null) {
                            System.out.println("HANDSHAKE_FAIL");
                            System.out.flush();
                            return;
                        }
                        String wsKey = null;
                        for (String line : headers.split("\r\n")) {
                            if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                                wsKey = line.substring(line.indexOf(':') + 1).trim();
                            }
                        }
                        if (wsKey == null) return;
                        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
                        String accept = Base64.getEncoder().encodeToString(
                            sha1.digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.UTF_8))
                        );
                        String resp = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n";
                        OutputStream out = tls.getOutputStream();
                        out.write(resp.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        String msg = readTextFrame(tls.getInputStream());
                        if (msg == null) return;
                        System.out.println("PAYLOAD:" + msg);
                        System.out.flush();
                        String ack = "{\"type\":\"hello_ack\",\"v\":1,\"capabilities\":{\"input\":[\"touch\"],\"video_codecs\":[\"h264\"],\"resize\":true,\"clipboard\":false,\"audio\":false},\"server_version\":\"0.1.0\",\"host_id\":\"0123456789abcdef0123456789abcdef\",\"host_name\":\"Test Host\"}";
                        writeTextFrame(out, ack);
                        while (tls.getInputStream().read() != -1) {}
                    } catch (Exception ignored) {
                    }
                }

                private static String readHeaders(InputStream in) throws IOException {
                    ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    int state = 0;
                    int[] end = {'\r', '\n', '\r', '\n'};
                    while (state < 4) {
                        int b = in.read();
                        if (b < 0) return null;
                        buf.write(b);
                        state = (b == end[state]) ? state + 1 : (b == end[0] ? 1 : 0);
                    }
                    return buf.toString(StandardCharsets.UTF_8);
                }

                private static String readTextFrame(InputStream in) throws IOException {
                    int b0 = in.read(), b1 = in.read();
                    if (b0 < 0 || b1 < 0) return null;
                    boolean masked = (b1 & 0x80) != 0;
                    long len = b1 & 0x7f;
                    if (len == 126) len = (in.read() << 8) | in.read();
                    else if (len == 127) {
                        len = 0;
                        for (int i = 0; i < 8; i++) len = (len << 8) | in.read();
                    }
                    byte[] mask = masked ? in.readNBytes(4) : null;
                    byte[] data = in.readNBytes((int) len);
                    if (mask != null) {
                        for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
                    }
                    return new String(data, StandardCharsets.UTF_8);
                }

                private static void writeTextFrame(OutputStream out, String text) throws IOException {
                    byte[] data = text.getBytes(StandardCharsets.UTF_8);
                    out.write(0x81);
                    if (data.length < 126) {
                        out.write(data.length);
                    } else {
                        out.write(126);
                        out.write((data.length >> 8) & 0xff);
                        out.write(data.length & 0xff);
                    }
                    out.write(data);
                    out.flush();
                }
            }
        """.trimIndent()
    }
}
