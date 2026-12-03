package app.marlboroadvance.mpvex.ui.browser.emby.photo

import app.marlboroadvance.mpvex.domain.emby.EmbyServer
import app.marlboroadvance.mpvex.ui.browser.emby.components.NetworkImageCachePolicy
import coil3.request.CachePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class EmbyPhotoImageCacheTest {
  private val server = EmbyServer(
    id = 1, name = "fixture", host = "emby.fixture.test", username = "user", password = "secret",
    sourceKey = "source", sourceRevision = 1, remoteId = "row", apiToken = "token",
  )

  @Test fun decodedMemoryIsReadableOnlyWithinOriginalWriteTtl() {
    val key = EmbyPhotoImageLoader.cacheKey(server, "https://emby.fixture.test/image")
    val writtenAt = 4_000L
    NetworkImageCachePolicy.record(key, writtenAt)
    assertEquals(CachePolicy.ENABLED, EmbyPhotoImageLoader.memoryCachePolicy(key, writtenAt))
    assertEquals(CachePolicy.ENABLED, EmbyPhotoImageLoader.memoryCachePolicy(
      key, writtenAt + NetworkImageCachePolicy.TTL_MS - 1,
    ))
    assertEquals(CachePolicy.WRITE_ONLY, EmbyPhotoImageLoader.memoryCachePolicy(
      key, writtenAt + NetworkImageCachePolicy.TTL_MS,
    ))
    assertEquals(CachePolicy.WRITE_ONLY, EmbyPhotoImageLoader.memoryCachePolicy(key, writtenAt - 1))
    NetworkImageCachePolicy.forget(key)
  }

  @Test fun reverseRouteReusesPhotoFreshnessWithoutSharingTheJpegFallback() {
    val url = "${server.hostUrl}/emby/Items/1/Images/Primary?tag=a%2Fb&maxWidth=1280"
    val route = server.copy(reverseProxyId = "relay", reverseProxyUrl = "https://relay.test/forward", routeRevision = 1)
    val routed = "${route.reverseProxyUrl}/$url"
    val key = EmbyPhotoImageLoader.cacheKey(server, url)
    val routedKey = EmbyPhotoImageLoader.cacheKey(route, routed)
    val fallbackKey = EmbyPhotoImageLoader.cacheKey(route, "$routed&Format=jpg")
    val writtenAt = 6_000L
    NetworkImageCachePolicy.record(key, writtenAt)
    try {
      assertEquals(key, routedKey)
      assertEquals(CachePolicy.ENABLED, EmbyPhotoImageLoader.memoryCachePolicy(routedKey, writtenAt))
      assertNotEquals(key, fallbackKey)
      assertEquals(CachePolicy.WRITE_ONLY, EmbyPhotoImageLoader.memoryCachePolicy(fallbackKey, writtenAt))
      assertNotEquals(key, EmbyPhotoImageLoader.cacheKey(route.copy(apiToken = "other"), routed))
    } finally {
      NetworkImageCachePolicy.forget(key)
    }
  }

  @Test fun exactPhotoCacheKeyIncludesUrlAndServerIdentity() {
    val url = "https://emby.fixture.test/image"
    val key = EmbyPhotoImageLoader.cacheKey(server, url)
    assertEquals(key, EmbyPhotoImageLoader.cacheKey(server, url))
    assertNotEquals(key, EmbyPhotoImageLoader.cacheKey(server, "$url?format=jpg"))
    assertNotEquals(key, EmbyPhotoImageLoader.cacheKey(server.copy(apiToken = "other"), url))
  }
}
