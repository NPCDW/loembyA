package app.marlboroadvance.mpvex.ui.browser.emby

import app.marlboroadvance.mpvex.domain.emby.EmbyItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbyDetailCacheTest {
  @Test fun seasonAndEpisodeUseTheSameEpisodesQuery() {
    assertEquals(
      EmbyDetailQueries.episodes("series", "season"),
      EmbyDetailQueries.episodes("series", "season"),
    )
    assertNotEquals(
      EmbyDetailQueries.episodes("series", "season"),
      EmbyDetailQueries.episodes("series", "other-season"),
    )
  }

  @Test fun detailHierarchyQueriesDoNotCollide() {
    val id = "same-id"
    val queries = setOf(
      EmbyDetailQueries.detail(id),
      EmbyDetailQueries.seasons(id),
      EmbyDetailQueries.seriesForSeason(id),
      EmbyDetailQueries.parentsForEpisode(id),
    )
    assertEquals(4, queries.size)
  }

  @Test fun moviePullReadsFreshMetadataDespiteRecentCache() = verifyMediaPull("Movie")

  @Test fun episodePullReadsFreshMetadataDespiteRecentCache() = verifyMediaPull("Episode")

  private fun verifyMediaPull(type: String) = runTest {
    val cache = BrowseResultCache(clock = { 0L }, scope = backgroundScope)
    val previous = EmbyItem(Id = "item", Type = type, Overview = "Before")
    val updated = previous.copy(Overview = "After")
    val query = EmbyDetailQueries.detail("item")
    cache.put("owner", query, previous)
    var published = previous
    var requests = 0

    assertTrue(type.usesEmbyMediaDetail())
    cache.loadScreenDetail(
      owner = "owner",
      itemId = "item",
      force = false,
      isCurrent = { true },
      pulledItemType = type.pullRefreshDetailType(),
      publish = { published = it },
    ) {
      requests++
      updated
    }

    assertEquals(1, requests)
    assertEquals(updated, published)
    assertEquals(updated, cache.peek<EmbyItem>("owner", query))
  }

  @Test fun seriesPullWaitsForFreshSeasonsEvenWhenMetadataIsEqual() = runTest {
    val cache = BrowseResultCache(clock = { 0L }, scope = backgroundScope)
    val detail = EmbyItem(Id = "series", Type = "Series", Name = "Same title")
    val oldSeasons = listOf(EmbyItem(Id = "season-1", Type = "Season"))
    val newSeasons = oldSeasons + EmbyItem(Id = "season-2", Type = "Season")
    val seasonRead = CompletableDeferred<Unit>()
    val finishSeasonRead = CompletableDeferred<Unit>()
    var detailRequests = 0
    var seasonRequests = 0
    val seasons = EmbySeriesSeasons(cache, "owner", "series", isCurrent = { true }) { offset, _ ->
      assertEquals(0, offset)
      val rows = if (++seasonRequests == 1) oldSeasons else {
        seasonRead.complete(Unit)
        finishSeasonRead.await()
        newSeasons
      }
      EmbyItemsPage(rows, rows.size)
    }
    seasons.refresh(force = false)
    cache.put("owner", EmbyDetailQueries.detail("series"), detail)

    val pull = async {
      cache.loadScreenDetail(
        owner = "owner",
        itemId = "series",
        force = false,
        isCurrent = { true },
        pulledItemType = "series",
        seasons = seasons,
        publish = { assertEquals(detail, it) },
      ) {
        detailRequests++
        detail.copy()
      }
    }

    withTimeout(5_000) { seasonRead.await() }
    assertFalse(pull.isCompleted)
    assertEquals(oldSeasons, seasons.items)
    finishSeasonRead.complete(Unit)
    pull.await()
    assertEquals(1, detailRequests)
    assertEquals(2, seasonRequests)
    assertEquals(newSeasons, seasons.items)
  }

  @Test fun lateDetailCannotPublishAfterServerChanges() = runTest {
    val cache = BrowseResultCache(scope = backgroundScope)
    val requestStarted = CompletableDeferred<Unit>()
    val response = CompletableDeferred<EmbyItem>()
    var current = true
    var published = false
    val pull = async {
      runCatching {
        cache.loadScreenDetail(
          owner = "owner",
          itemId = "movie",
          force = true,
          isCurrent = { current },
          publish = { published = true },
        ) {
          requestStarted.complete(Unit)
          response.await()
        }
      }
    }

    withTimeout(5_000) { requestStarted.await() }
    current = false
    response.complete(EmbyItem(Id = "movie", Type = "Movie"))
    assertTrue(pull.await().exceptionOrNull() is CancellationException)
    assertFalse(published)
  }
}
