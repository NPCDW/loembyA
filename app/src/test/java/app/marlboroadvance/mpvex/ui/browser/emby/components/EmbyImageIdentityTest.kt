package app.marlboroadvance.mpvex.ui.browser.emby.components

import app.marlboroadvance.mpvex.domain.emby.EmbyServer
import app.marlboroadvance.mpvex.domain.emby.EmbyServerType
import org.junit.Assert.*
import org.junit.Test

class EmbyImageIdentityTest {
  private val server = EmbyServer(
    id = 1, name = "fixture", host = "emby.fixture.test", username = "user", password = "secret",
    sourceKey = "source", sourceRevision = 1, remoteId = "row", apiToken = "token",
    client = "Shared", device = "SharedDevice", deviceId = "SharedId", clientVersion = "4", userAgent = "Shared/4",
  )
  private val url = "http://emby.fixture.test:8096/emby/Items/1/Images/Primary"

  @Test fun cacheKeyIsStableAndDoesNotContainCredentials() {
    val key = EmbyImageLoader.cacheKey(server, url)
    assertEquals(key, EmbyImageLoader.cacheKey(server, url))
    assertEquals(64, key.length)
    assertFalse(key.contains("secret"))
    assertFalse(key.contains("token"))
  }

  @Test fun sameUrlForDifferentIdentityOrSourceNeverSharesCache() {
    val key = EmbyImageLoader.cacheKey(server, url)
    listOf(
      server.copy(id = 2), server.copy(remoteId = "other"), server.copy(sourceKey = "other"),
      server.copy(sourceRevision = 2), server.copy(username = "other"), server.copy(password = "other"),
      server.copy(userId = "other"), server.copy(apiToken = "other"), server.copy(client = "other"),
      server.copy(device = "other"), server.copy(deviceId = "other"), server.copy(clientVersion = "other"),
      server.copy(userAgent = "other"), server.copy(configuredBaseUrl = "https://other.test/prefix"),
    ).forEach { assertNotEquals(key, EmbyImageLoader.cacheKey(it, url)) }
  }

  @Test fun identicalUrlsDoNotShareImageOrInFlightCacheAcrossProtocols() {
    val jellyfin = server.copy(serverType = EmbyServerType.JELLYFIN)
    val legacyIdentity = EmbyImageLoader.sha256(
      server.sourceKey, server.sourceRevision.toString(), server.remoteId, server.id.toString(),
      server.username, server.password, server.userId, server.apiToken,
      server.client, server.device, server.deviceId, server.clientVersion, server.userAgent, server.baseUrl,
    )
    val embyKey = EmbyImageLoader.cacheKey(server, url)
    assertEquals(EmbyImageLoader.sha256(legacyIdentity, url), embyKey)
    assertNotEquals(embyKey, EmbyImageLoader.cacheKey(jellyfin, url))
    assertNotEquals(EmbyImageLoader.connectionCacheKey(server, url), EmbyImageLoader.connectionCacheKey(jellyfin, url))
  }

  @Test fun directAndReverseRoutesReuseTheFullOriginalUrlButNotOtherRepresentations() {
    val original = "$url/1?tag=a%2Fb&maxWidth=480&maxHeight=360&quality=90"
    val key = EmbyImageLoader.cacheKey(server, original)
    val first = server.copy(reverseProxyId = "relay-one", reverseProxyUrl = "https://relay-one.test/forward")
    val second = first.copy(reverseProxyId = "relay-two", reverseProxyUrl = "https://relay-two.test/api")
    for (route in listOf(first, second)) {
      val prefix = "${route.reverseProxyUrl}/"
      assertEquals(key, EmbyImageLoader.cacheKey(route, prefix + original))
      listOf(
        original.replace("/1?", "/2?"),
        original.replace("tag=a%2Fb", "tag=changed"),
        original.replace("a%2Fb", "a%2fb"),
        original.replace("maxWidth=480", "maxWidth=720"),
        original.replace("maxHeight=360", "maxHeight=540"),
        "$original&Format=jpg",
      ).forEach { assertNotEquals(key, EmbyImageLoader.cacheKey(route, prefix + it)) }
    }
  }

  @Test fun upstreamBaseChangesStayIsolatedOnTheSameReverseRoute() {
    val first = server.copy(reverseProxyId = "relay", reverseProxyUrl = "https://relay.test/forward")
    val second = first.copy(configuredBaseUrl = "${first.hostUrl}/tenant/emby")
    val firstUrl = "${first.reverseProxyUrl}/$url"
    val secondUrl = firstUrl.replace("/emby/Items/", "/tenant/emby/Items/")
    val key = EmbyImageLoader.cacheKey(first, firstUrl)
    assertNotEquals(key, EmbyImageLoader.cacheKey(second, secondUrl))
    assertNotEquals(key, EmbyImageLoader.cacheKey(second, firstUrl))
  }

  @Test fun reverseCacheKeyDoesNotUnwrapAnotherOriginsUrl() {
    val route = server.copy(reverseProxyId = "relay", reverseProxyUrl = "https://relay.test/forward")
    val external = "https://cdn.fixture.test/image.png?tag=a%2Fb"
    assertNotEquals(
      EmbyImageLoader.cacheKey(route, external),
      EmbyImageLoader.cacheKey(route, "${route.reverseProxyUrl}/$external"),
    )
  }

  @Test fun inFlightKeysSeparateRouteChangesEvenWhenTheRequestUrlIsIdentical() {
    val route = server.copy(reverseProxyId = "relay", reverseProxyUrl = "https://relay.test/forward")
    val key = EmbyImageLoader.connectionCacheKey(route, url)
    val cached = EmbyImageLoader.cacheKey(route, url)
    assertEquals(key, EmbyImageLoader.connectionCacheKey(route.copy(), url))
    listOf(
      route.copy(reverseProxyId = "other-relay"),
      route.copy(reverseProxyUrl = "https://relay.test/other"),
      route.copy(routeRevision = 1),
    ).forEach {
      assertNotEquals(key, EmbyImageLoader.connectionCacheKey(it, url))
      assertEquals(cached, EmbyImageLoader.cacheKey(it, url))
    }
  }

  @Test fun cacheKeySeparatesFieldBoundariesAndUrls() {
    assertNotEquals(
      EmbyImageLoader.cacheKey(server.copy(username = "ab", password = "c"), url),
      EmbyImageLoader.cacheKey(server.copy(username = "a", password = "bc"), url),
    )
    assertNotEquals(EmbyImageLoader.cacheKey(server, url), EmbyImageLoader.cacheKey(server, "$url?maxWidth=480"))
    assertNotEquals(EmbyImageLoader.sha256("ab", "c"), EmbyImageLoader.sha256("a", "bc"))
  }

  @Test fun fastHexDigestIsStableLowercaseAndDoesNotExposeParts() {
    val key = EmbyImageLoader.sha256("source-private", "https://example.test/image?token=secret")
    assertEquals(key, EmbyImageLoader.sha256("source-private", "https://example.test/image?token=secret"))
    assertEquals(64, key.length)
    assertTrue(key.all { it in "0123456789abcdef" })
    assertFalse(key.contains("secret"))
  }

  @Test fun photoCacheAcceptsSupportedSignaturesAndRejectsCorruptBodies() {
    assertTrue(EmbyImageLoader.hasSupportedImageSignature(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())))
    assertTrue(EmbyImageLoader.hasSupportedImageSignature(byteArrayOf(
      0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
    )))
    assertTrue(EmbyImageLoader.hasSupportedImageSignature("RIFF0000WEBP".toByteArray()))
    assertFalse(EmbyImageLoader.hasSupportedImageSignature("<html>not an image</html>".toByteArray()))
    assertFalse(EmbyImageLoader.hasSupportedImageSignature(byteArrayOf()))
  }
}
