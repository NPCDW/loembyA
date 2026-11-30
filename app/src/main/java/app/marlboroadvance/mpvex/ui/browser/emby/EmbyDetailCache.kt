package app.marlboroadvance.mpvex.ui.browser.emby

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.marlboroadvance.mpvex.domain.emby.EmbyItem
import app.marlboroadvance.mpvex.domain.emby.EmbyItemPolicy
import app.marlboroadvance.mpvex.domain.emby.EmbyServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun String?.usesEmbyMediaDetail(): Boolean =
  equals("Movie", ignoreCase = true) || equals("Episode", ignoreCase = true)

internal fun String?.pullRefreshDetailType(): String? = takeIf {
  it.usesEmbyMediaDetail() || it.equals("Series", ignoreCase = true)
}

internal object EmbyDetailQueries {
  fun detail(itemId: String): String = EmbyBrowseCache.query("detail-v1", itemId)
  fun seasons(seriesId: String): String = EmbyBrowseCache.query("seasons-v1", seriesId)
  fun seriesForSeason(seasonId: String): String = EmbyBrowseCache.query("season-series-v1", seasonId)
  fun parentsForEpisode(episodeId: String): String = EmbyBrowseCache.query("episode-parents-v1", episodeId)
  fun episodes(seriesId: String, seasonId: String): String =
    EmbyBrowseCache.query("episodes-v1", seriesId, seasonId)
}

internal object EmbyDetailCache {
  fun item(server: EmbyServer, itemId: String): EmbyItem? =
    EmbyBrowseCache.results.peek(EmbyBrowseCache.owner(server), EmbyDetailQueries.detail(itemId))

  suspend fun loadItem(
    server: EmbyServer,
    itemId: String,
    force: Boolean = false,
    loader: suspend () -> EmbyItem,
  ): EmbyItem = EmbyBrowseCache.results.load(
    EmbyBrowseCache.owner(server), EmbyDetailQueries.detail(itemId), force, loader,
  )

  suspend fun loadScreenItem(
    server: EmbyServer,
    itemId: String,
    force: Boolean,
    isCurrent: () -> Boolean,
    pulledItemType: String? = null,
    seasons: EmbySeriesSeasons? = null,
    publish: (EmbyItem) -> Unit,
    loader: suspend () -> EmbyItem,
  ) = EmbyBrowseCache.results.loadScreenDetail(
    EmbyBrowseCache.owner(server), itemId, force, isCurrent, pulledItemType, seasons, publish, loader,
  )

  suspend fun loadEpisodes(
    server: EmbyServer,
    seriesId: String,
    seasonId: String,
    startIndex: Int,
    limit: Int,
    loader: suspend () -> PagedResult<EmbyItem>,
  ): PagedResult<EmbyItem> = EmbyBrowseCache.results.load(
    owner = EmbyBrowseCache.owner(server),
    query = EmbyBrowseCache.query("episode-page-v1", seriesId, seasonId, startIndex, limit),
    loader = loader,
  )

  fun putEpisodes(server: EmbyServer, seriesId: String, seasonId: String, snapshot: PagedListSnapshot<EmbyItem>) {
    EmbyBrowseCache.results.put(
      EmbyBrowseCache.owner(server),
      "page:${EmbyDetailQueries.episodes(seriesId, seasonId)}",
      snapshot,
    )
  }

  fun invalidateItem(server: EmbyServer, itemId: String) {
    EmbyBrowseCache.results.invalidateQuery(
      EmbyBrowseCache.owner(server),
      EmbyDetailQueries.detail(itemId),
    )
  }

  fun updateUserData(server: EmbyServer, item: EmbyItem) {
    val itemId = item.Id ?: return
    val owner = EmbyBrowseCache.owner(server)
    EmbyBrowseCache.results.put(owner, EmbyDetailQueries.detail(itemId), item)
  }
}

@Composable
internal fun rememberDetailPage(server: EmbyServer, seriesId: String, seasonId: String): PagedList<EmbyItem> =
  rememberBrowsePage(server, EmbyDetailQueries.episodes(seriesId, seasonId))

internal suspend fun BrowseResultCache.loadScreenDetail(
  owner: String,
  itemId: String,
  force: Boolean,
  isCurrent: () -> Boolean,
  pulledItemType: String? = null,
  seasons: EmbySeriesSeasons? = null,
  publish: (EmbyItem) -> Unit,
  loader: suspend () -> EmbyItem,
) {
  fun validate(item: EmbyItem): EmbyItem {
    require(item.Id == itemId) { "媒体 ID 不匹配" }
    require(pulledItemType == null || item.Type.equals(pulledItemType, ignoreCase = true)) { "媒体类型已变化" }
    return EmbyItemPolicy.requireSupported(item)
  }

  val seriesSeasons = if (pulledItemType.equals("Series", ignoreCase = true)) requireNotNull(seasons) else null
  ensureDetailCurrent(isCurrent)
  val detail = validate(load(owner, EmbyDetailQueries.detail(itemId), force || pulledItemType != null) {
    val loaded = validate(loader())
    ensureDetailCurrent(isCurrent)
    loaded
  })
  ensureDetailCurrent(isCurrent)
  publish(detail)
  // Called directly by the pull gesture, not via an effect keyed on the metadata DTO.
  seriesSeasons?.refresh(force = true)
}

@Composable
internal fun rememberSeriesSeasons(item: EmbyItem?, server: EmbyServer?, viewModel: EmbyViewModel): EmbySeriesSeasons? {
  val seriesId = item?.takeIf { it.Type.equals("Series", ignoreCase = true) }?.Id ?: return null
  if (server == null) return null
  return remember(seriesId, server, viewModel) {
    EmbySeriesSeasons(
      cache = EmbyBrowseCache.results,
      owner = EmbyBrowseCache.owner(server),
      seriesId = seriesId,
      isCurrent = { viewModel.currentServer.value == server },
      loadPage = { offset, limit -> viewModel.loadSeasons(server, seriesId, startIndex = offset, limit = limit) },
    )
  }
}

internal class EmbySeriesSeasons(
  private val cache: BrowseResultCache,
  private val owner: String,
  seriesId: String,
  private val isCurrent: () -> Boolean,
  private val loadPage: suspend (Int, Int) -> EmbyItemsPage,
) {
  private val query = "items:${EmbyDetailQueries.seasons(seriesId)}"
  private val cached = cache.peek<List<EmbyItem>>(owner, query)
  private var generation = 0L
  var items by mutableStateOf(cached.orEmpty())
    private set
  var loading by mutableStateOf(cached == null)
    private set
  var error by mutableStateOf<String?>(null)
    private set
  var loaded by mutableStateOf(cached != null)
    private set

  suspend fun refresh(force: Boolean) {
    ensureDetailCurrent(isCurrent)
    val request = ++generation
    loading = !loaded
    error = null
    try {
      val result = cache.load(owner, query, force) { loadAllPages() }
      ensureDetailCurrent(isCurrent)
      if (request == generation) {
        items = result
        loaded = true
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      ensureDetailCurrent(isCurrent)
      if (request == generation) error = failure.message ?: "加载失败"
    } finally {
      if (request == generation) loading = false
    }
  }

  private suspend fun loadAllPages(): List<EmbyItem> {
    val seasons = mutableListOf<EmbyItem>()
    var offset = 0
    repeat(50) {
      ensureDetailCurrent(isCurrent)
      val page = loadPage(offset, PAGE_SIZE)
      ensureDetailCurrent(isCurrent)
      seasons.addAll(page.items)
      offset += page.consumedCount
      if (page.consumedCount == 0 ||
        (page.totalCount > 0 && offset >= page.totalCount) ||
        (page.totalCount <= 0 && page.consumedCount < PAGE_SIZE)
      ) {
        return seasons.distinctBy { it.Id }
      }
    }
    kotlin.error("季列表分页未完成")
  }

  companion object {
    private const val PAGE_SIZE = 50
  }
}

private suspend fun ensureDetailCurrent(isCurrent: () -> Boolean) {
  currentCoroutineContext().ensureActive()
  if (!isCurrent()) throw CancellationException("当前服务器已变化")
}
