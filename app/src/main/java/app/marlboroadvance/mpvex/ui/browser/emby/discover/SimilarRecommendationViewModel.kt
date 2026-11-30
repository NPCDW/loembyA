package app.marlboroadvance.mpvex.ui.browser.emby.discover

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.marlboroadvance.mpvex.domain.emby.EmbyItem
import app.marlboroadvance.mpvex.domain.emby.EmbyRepository
import app.marlboroadvance.mpvex.domain.emby.EmbyServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent.inject

/** Server recommendations for detail and random samples for home. */
class SimilarRecommendationViewModel(
  application: Application,
) : AndroidViewModel(application) {
  private val repository by inject<EmbyRepository>(EmbyRepository::class.java)

  private val _similar = MutableStateFlow<List<EmbyItem>>(emptyList())
  val similar: StateFlow<List<EmbyItem>> = _similar.asStateFlow()

  private val _mix = MutableStateFlow<List<EmbyItem>>(emptyList())
  val mix: StateFlow<List<EmbyItem>> = _mix.asStateFlow()

  fun loadSimilar(server: EmbyServer, seed: EmbyItem) {
    val seedId = seed.Id?.takeIf { it.isNotBlank() } ?: return
    viewModelScope.launch {
      try {
        val page = repository.getSimilarItems(
          server = server,
          itemId = seedId,
          limit = SIMILAR_LIMIT,
          includeItemTypes = listOf("Movie", "Series"),
          excludeIdList = listOf(seedId),
        )
        // Compatible servers may ignore played filters. Preserve server ordering without inventing local scores.
        _similar.value = page.Items.filter { it.UserData?.Played != true }
      } catch (error: CancellationException) {
        throw error
      } catch (_: Exception) {
        // Optional recommendations: retain the last successful result on failure.
      }
    }
  }

  fun loadMix(server: EmbyServer): Job = viewModelScope.launch {
    try {
      val page = repository.getRandomItems(
        server = server,
        includeItemTypes = listOf("Movie", "Series"),
        limit = HOME_MIX_COUNT,
      )
      _mix.value = page.Items.filter { it.UserData?.Played != true }
    } catch (error: CancellationException) {
      throw error
    } catch (_: Exception) {
      // Optional recommendations: retain the last successful result on failure.
    }
  }

  companion object {
    private const val SIMILAR_LIMIT = 20
    private const val HOME_MIX_COUNT = 12

    fun factory(application: Application): ViewModelProvider.Factory = viewModelFactory {
      initializer { SimilarRecommendationViewModel(application) }
    }
  }
}
