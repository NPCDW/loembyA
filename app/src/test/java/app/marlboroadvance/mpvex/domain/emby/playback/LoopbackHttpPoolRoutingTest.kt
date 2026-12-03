package app.marlboroadvance.mpvex.domain.emby.playback

import app.marlboroadvance.mpvex.domain.emby.EmbyServer
import app.marlboroadvance.mpvex.domain.emby.EmbyServerType
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LoopbackHttpPoolRoutingTest {
  @Test fun jellyfinRedirectRecomputesBoundHeadersAndRetainsOnlyTransferHeadersAcrossOrigins() = runBlocking {
    val gateway = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val cdn = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val pool = LoopbackHttpPool()
    val server = EmbyServer(
      name = "Jellyfin", host = "media.example", username = "", password = "", apiToken = "fixture",
      configuredBaseUrl = "https://media.example/jellyfin", serverType = EmbyServerType.JELLYFIN,
      reverseProxyId = "gateway", reverseProxyUrl = "http://127.0.0.1:${gateway.address.port}/gateway",
    )
    val ownPath = "/gateway/https://media.example/jellyfin"
    val auth = java.util.concurrent.CopyOnWriteArrayList<String>()
    val cdnHeaders = java.util.concurrent.atomic.AtomicReference<Map<String, String>>()
    val query = java.util.concurrent.atomic.AtomicReference<String>()
    gateway.createContext("$ownPath/start") { call ->
      auth.add(call.requestHeaders.getFirst("Authorization").orEmpty())
      auth.add(call.requestHeaders.getFirst("Accept").orEmpty())
      call.responseHeaders.add("Location", "http://127.0.0.1:${cdn.address.port}/asset?api_key=fixture&sig=a%2Fb")
      call.sendResponseHeaders(302, -1)
      call.close()
    }
    cdn.createContext("/asset") { call ->
      cdnHeaders.set(call.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() })
      query.set(call.requestURI.rawQuery)
      call.responseHeaders.add("Location", "${server.effectiveBaseUrl}/final")
      call.sendResponseHeaders(302, -1)
      call.close()
    }
    gateway.createContext("$ownPath/final") { call ->
      auth.add(call.requestHeaders.getFirst("Authorization").orEmpty())
      auth.add(call.requestHeaders.getFirst("Accept").orEmpty())
      call.sendResponseHeaders(200, -1)
      call.close()
    }
    gateway.start(); cdn.start()
    try {
      pool.execute(
        server, "${server.effectiveBaseUrl}/start",
        headers = mapOf(
          "Authorization" to "stale", "Accept" to "stale", "x-emby-token" to "stale", "Cookie" to "stale",
          "Referer" to "stale", "X-Custom-Authorization" to "stale", "Range" to "bytes=0-7",
        ),
      ).use { assertEquals(200, it.code) }
      assertEquals(4, auth.size)
      assertTrue(auth[0].startsWith("MediaBrowser "))
      assertEquals("application/json; profile=\"PascalCase\"", auth[1])
      assertEquals(auth.take(2), auth.drop(2))
      assertEquals("sig=a%2Fb", query.get())
      val headers = cdnHeaders.get()
      assertEquals(server.userAgent, headers["user-agent"])
      assertEquals("bytes=0-7", headers["range"])
      listOf("authorization", "accept", "x-emby-token", "cookie", "referer", "x-custom-authorization").forEach {
        assertFalse(headers.containsKey(it))
      }
    } finally {
      pool.close(); gateway.stop(0); cdn.stop(0)
    }
  }

  @Test fun noRedirectPolicyNeverReplaysPostOrLeaksAuthorizationToOtherOrigin() = runBlocking {
    val first = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val second = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val firstCalls = AtomicInteger()
    val secondCalls = AtomicInteger()
    val pool = LoopbackHttpPool()
    second.createContext("/target") { call ->
      secondCalls.incrementAndGet()
      call.sendResponseHeaders(200, -1)
      call.close()
    }
    first.createContext("/redirect") { call ->
      firstCalls.incrementAndGet()
      assertEquals("POST", call.requestMethod)
      assertEquals("Bearer test-marker", call.requestHeaders.getFirst("Authorization"))
      assertNull(call.requestHeaders.getFirst("X-Emby-Token"))
      call.responseHeaders.add("Location", "http://127.0.0.1:${second.address.port}/target")
      call.sendResponseHeaders(307, -1)
      call.close()
    }
    first.start(); second.start()
    try {
      pool.execute(
        url = "http://127.0.0.1:${first.address.port}/redirect", method = "POST", body = "{}",
        headers = mapOf("Authorization" to "Bearer test-marker"), retry = false,
        redirectPolicy = LoopbackHttpPool.RedirectPolicy.NONE,
      ).use { response ->
        assertEquals(307, response.code)
        assertNotNull(response.header("Location"))
      }
      assertEquals(1, firstCalls.get())
      assertEquals(0, secondCalls.get())
    } finally {
      pool.close(); first.stop(0); second.stop(0)
    }
  }

  @Test fun retryFalseKeepsTransientPostFailureToOneAttempt() = runBlocking {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val calls = AtomicInteger()
    val pool = LoopbackHttpPool()
    server.createContext("/write") { call ->
      calls.incrementAndGet()
      call.sendResponseHeaders(503, -1)
      call.close()
    }
    server.start()
    try {
      pool.execute(
        url = "http://127.0.0.1:${server.address.port}/write", method = "POST", body = "{}", retry = false,
        redirectPolicy = LoopbackHttpPool.RedirectPolicy.NONE,
      ).use { assertEquals(503, it.code) }
      assertEquals(1, calls.get())
    } finally {
      pool.close(); server.stop(0)
    }
  }
}
