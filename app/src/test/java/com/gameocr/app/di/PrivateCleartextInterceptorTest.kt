package com.gameocr.app.di

import com.gameocr.app.data.LogRepository
import com.gameocr.app.util.RuntimePerformanceDiagnostics
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PrivateCleartextInterceptorTest {

    private class FakeChain(private val req: Request) : Interceptor.Chain {
        var proceeded = false
        override fun request(): Request = req
        override fun proceed(request: Request): Response {
            proceeded = true
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("ok".toResponseBody())
                .build()
        }
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }

    private fun check(interceptor: PrivateCleartextInterceptor, url: String): Boolean {
        val chain = FakeChain(Request.Builder().url(url).build())
        return try {
            interceptor.intercept(chain).close()
            chain.proceeded
        } catch (_: IOException) {
            false
        }
    }

    @Test
    fun cleartextPolicy_table() {
        val interceptor = PrivateCleartextInterceptor()
        // https always allowed; http only private/loopback/link-local.
        assertTrue(check(interceptor, "https://example.com/v1"))
        assertTrue(check(interceptor, "http://127.0.0.1:8080/v1"))
        assertTrue(check(interceptor, "http://192.168.1.10:8080/v1"))
        assertTrue(check(interceptor, "http://10.0.0.5/v1"))
        assertTrue(check(interceptor, "http://localhost:11434/v1"))
        assertTrue(!check(interceptor, "http://example.com/v1"))
        assertTrue(!check(interceptor, "http://8.8.8.8/v1"))
        // User whitelist is exact-host, case-insensitive.
        interceptor.allowedHosts = setOf("Example.COM")
        assertTrue(check(interceptor, "http://example.com/v1"))
        assertTrue(!check(interceptor, "http://sub.example.com/v1"))
    }

    @Test
    fun appModuleMountsInterceptorOnBothLayers() {
        // application layer rejects the initial request before connecting;
        // network layer re-checks every redirect hop. Dropping either
        // reopens a bypass (initial cleartext, or redirect downgrade).
        val interceptor = PrivateCleartextInterceptor()
        val client = AppModule.provideOkHttp(
            interceptor,
            RuntimePerformanceDiagnostics(LogRepository()),
        )
        assertTrue(client.interceptors.contains(interceptor))
        assertTrue(client.networkInterceptors.contains(interceptor))
    }

    /**
     * Serves the response built by [firstResponse] (given the bound port,
     * so redirect Locations can point back at this server) for the first
     * complete request, then keeps accepting — a redirect hop may connect
     * before the network interceptor rejects it — but never answers
     * further requests. Returns the server and a counter of complete
     * requests actually received.
     */
    private fun serveOnce(
        firstResponse: (Int) -> String,
    ): Pair<ServerSocket, AtomicInteger> {
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val requests = AtomicInteger(0)
        val response = firstResponse(server.localPort)
        Thread {
            try {
                while (!server.isClosed) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val reader = socket.getInputStream().bufferedReader()
                        val firstLine = reader.readLine()
                        if (!firstLine.isNullOrEmpty()) {
                            while (!reader.readLine().isNullOrEmpty()) { /* headers */ }
                            if (requests.incrementAndGet() == 1) {
                                socket.getOutputStream().apply {
                                    write(response.toByteArray())
                                    flush()
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Server closed by the test; daemon thread ends quietly.
            }
        }.apply { isDaemon = true; start() }
        return server to requests
    }

    private fun client(interceptor: PrivateCleartextInterceptor): OkHttpClient =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            // example.com resolves to loopback so the redirect hop can
            // connect to the test server; the host is still a public name
            // as far as the cleartext policy is concerned.
            .dns(Dns { listOf(InetAddress.getLoopbackAddress()) })
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .addInterceptor(interceptor)
            .addNetworkInterceptor(interceptor)
            .build()

    @Test
    fun privateCleartextAllowed() {
        val (server, requests) = serveOnce {
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
        }
        try {
            client(PrivateCleartextInterceptor())
                .newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}/v1").build())
                .execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("ok", response.body!!.string())
                }
            assertEquals(1, requests.get())
        } finally {
            server.close()
        }
    }

    @Test
    fun redirectFromPrivateToPublicCleartextRejected() {
        // The redirect target is a public hostname over http; the network
        // interceptor must reject that hop before its request (carrying
        // the Authorization header) is written. The test server would
        // receive it as a second request if it were sent.
        val (server, requests) = serveOnce { port ->
            "HTTP/1.1 302 Found\r\n" +
                "Location: http://example.com:$port/secret\r\n" +
                "Content-Length: 0\r\nConnection: close\r\n\r\n"
        }
        try {
            val request = Request.Builder()
                .url("http://127.0.0.1:${server.localPort}/start")
                .header("Authorization", "Bearer secret")
                .build()
            try {
                client(PrivateCleartextInterceptor()).newCall(request).execute().close()
                fail("redirect to public cleartext must be rejected")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("Cleartext HTTP only allowed"))
            }
            // Only the initial private request reached the server; the
            // downgraded hop was rejected before being written.
            Thread.sleep(200)
            assertEquals(1, requests.get())
        } finally {
            server.close()
        }
    }
}
