package app.marlboroadvance.mpvex.ui.browser.emby

import app.marlboroadvance.mpvex.domain.emby.EmbyServer
import app.marlboroadvance.mpvex.domain.emby.EmbyServerType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class BrowseResultCacheTest {
  @Test fun browseOwnersKeepSnapshotsSeparateAcrossReverseRoutes() {
    val direct = EmbyServer(name = "fixture", host = "emby.fixture.test", username = "fixture", password = "")
    val reverse = direct.copy(reverseProxyId = "relay", reverseProxyUrl = "https://relay.test/forward")
    val query = EmbyBrowseCache.query("items")
    val cache = BrowseResultCache(clock = { 0L })
    cache.put(EmbyBrowseCache.owner(direct), query, "direct result")
    assertNull(cache.peek<String>(EmbyBrowseCache.owner(reverse), query))
    cache.put(EmbyBrowseCache.owner(reverse), query, "reverse result")
    assertEquals("direct result", cache.peek<String>(EmbyBrowseCache.owner(direct), query))
    assertEquals("reverse result", cache.peek<String>(EmbyBrowseCache.owner(reverse), query))
  }

  @Test fun browseOwnersKeepSameRowAndQuerySeparateAcrossProtocols() {
    val emby = EmbyServer(name = "fixture", host = "media.fixture.test", username = "fixture", password = "")
    val jellyfin = emby.copy(serverType = EmbyServerType.JELLYFIN)
    val query = EmbyBrowseCache.query("items")
    val cache = BrowseResultCache(clock = { 0L })
    cache.put(EmbyBrowseCache.owner(emby), query, "Emby result")
    assertNull(cache.peek<String>(EmbyBrowseCache.owner(jellyfin), query))
    cache.put(EmbyBrowseCache.owner(jellyfin), query, "Jellyfin result")
    assertEquals("Emby result", cache.peek<String>(EmbyBrowseCache.owner(emby), query))
    assertEquals("Jellyfin result", cache.peek<String>(EmbyBrowseCache.owner(jellyfin), query))
  }

  @Test fun retainsEmptyResultsAndSeparatesQueriesAndOwners() = runTest {
    var now = 1000L
    val cache = BrowseResultCache(clock = { now })
    cache.put("user-a", "items:one", emptyList<String>())
    assertEquals(emptyList<String>(), cache.peek<List<String>>("user-a", "items:one"))
    assertNull(cache.peek<List<String>>("user-b", "items:one"))
    assertNull(cache.peek<List<String>>("user-a", "items:two"))
    now += 10 * 60 * 1000L
    assertNull(cache.peek<List<String>>("user-a", "items:one"))
  }

  @Test fun simultaneousReadsCoalesceAndFailureKeepsPreviousSnapshot() = runTest {
    val cache = BrowseResultCache(scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)))
    val gate = CompletableDeferred<String>()
    val started = CompletableDeferred<Unit>()
    var calls = 0
    val first = async { cache.load("owner", "query", force = true) { calls++; started.complete(Unit); gate.await() } }
    started.await()
    val second = async { cache.load("owner", "query", force = true) { calls++; "wrong" } }
    kotlinx.coroutines.yield()
    gate.complete("loaded")
    assertEquals("loaded", first.await())
    assertEquals("loaded", second.await())
    assertEquals(1, calls)
    try { cache.load<String>("owner", "query", force = true) { error("offline") }; fail("must fail") }
    catch (_: IllegalStateException) { }
    assertEquals("loaded", cache.peek<String>("owner", "query"))
  }

  @Test fun queryInvalidationPreventsLateRefreshFromOverwritingNewValue() = runTest {
    val cache = BrowseResultCache(scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)))
    cache.put("owner", "detail", "old")
    val gate = CompletableDeferred<String>()
    val started = CompletableDeferred<Unit>()
    val pending = async {
      cache.load("owner", "detail", force = true) {
        started.complete(Unit)
        gate.await()
      }
    }
    started.await()
    cache.invalidateQuery("owner", "detail")
    cache.put("owner", "detail", "confirmed")
    gate.complete("stale")

    assertEquals("confirmed", pending.await())
    assertEquals("confirmed", cache.peek<String>("owner", "detail"))
  }

  @Test fun invalidationPreventsLateResponseAndOldPageSnapshotResurrection() = runTest {
    val cache = BrowseResultCache(scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)))
    val revision = cache.revision("owner")
    val gate = CompletableDeferred<String>()
    val started = CompletableDeferred<Unit>()
    val pending = async { cache.load("owner", "query", force = true) { started.complete(Unit); gate.await() } }
    started.await()
    cache.invalidate("owner")
    cache.put("owner", "page", "old", revision)
    gate.complete("old")
    pending.await()
    assertNull(cache.peek<String>("owner", "query"))
    assertNull(cache.peek<String>("owner", "page"))
    cache.put("owner", "query", "new")
    assertEquals("new", cache.peek<String>("owner", "query"))
  }
}
