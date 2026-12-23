package app.marlboroadvance.mpvex.ui.browser.emby

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.marlboroadvance.mpvex.R
import app.marlboroadvance.mpvex.database.repository.EmbyServerLoadState
import app.marlboroadvance.mpvex.database.repository.EmbyServerRepository
import app.marlboroadvance.mpvex.domain.emby.EmbyRepository
import app.marlboroadvance.mpvex.domain.emby.EmbyRouteOption
import app.marlboroadvance.mpvex.domain.emby.EmbyRouteSelection
import app.marlboroadvance.mpvex.domain.emby.EmbyServer
import app.marlboroadvance.mpvex.domain.emby.option
import app.marlboroadvance.mpvex.domain.postgres.PostgresException
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.get

internal data class ServerEnabledChange(val ref: EmbyServerRef, val errorResource: Int? = null) {
  val saving: Boolean get() = errorResource == null
}

/** Selection and routes are local. Only an explicit enable/disable action updates the shared row. */
internal class EmbyServerSelectionViewModel(
  val loadState: StateFlow<EmbyServerLoadState>,
  private val refreshSnapshot: suspend () -> Unit,
  private val snapshotById: (Long) -> EmbyServer?,
  private val selectLatest: (EmbyServer) -> Unit,
  private val saveLocalRoute: (EmbyServer, EmbyRouteSelection) -> Boolean = { _, _ -> false },
  private val saveServerEnabled: suspend (EmbyServer, Boolean) -> Boolean = { _, _ -> false },
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
  // Rows reflect the effective configuration, never the repository's active media session.
  val rows = loadState.map(::projectEmbyServerRows)
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), projectEmbyServerRows(loadState.value))
  private val _errorResource = MutableStateFlow<Int?>(null)
  val errorResource = _errorResource.asStateFlow()
  private val _refreshing = MutableStateFlow(false)
  val refreshing = _refreshing.asStateFlow()
  private var refreshJob: Job? = null
  private val _savingRoute = MutableStateFlow(false)
  val savingRoute = _savingRoute.asStateFlow()
  private val _enabledChange = MutableStateFlow<ServerEnabledChange?>(null)
  val enabledChange = _enabledChange.asStateFlow()

  private fun readyServer(row: EmbyServerRow): EmbyServer? {
    if (loadState.value !is EmbyServerLoadState.Ready) return null
    return snapshotById(row.id)?.takeIf { it.id == row.id && row.ref.matches(it) }
  }

  fun setEnabled(row: EmbyServerRow, enabled: Boolean) {
    if (_savingRoute.value || _enabledChange.value?.saving == true || enabled == !row.disabled) return
    _errorResource.value = null
    _enabledChange.value = ServerEnabledChange(row.ref)
    viewModelScope.launch {
      var errorResource: Int? = null
      try {
        val saved = withContext(ioDispatcher) {
          val latest = readyServer(row)
          latest != null && latest.disabled == row.disabled && !latest.needsDesktopLogin &&
            saveServerEnabled(latest, enabled)
        }
        if (!saved) errorResource = R.string.emby_servers_enabled_failed
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: PostgresException) {
        errorResource = embyPostgresErrorResource(error.reason)
      } catch (_: Exception) {
        errorResource = R.string.emby_servers_enabled_failed
      } finally {
        _enabledChange.value = errorResource?.let { ServerEnabledChange(row.ref, it) }
      }
    }
  }

  fun applyRoute(row: EmbyServerRow, selection: EmbyRouteSelection) {
    if (_savingRoute.value || _enabledChange.value?.saving == true) return
    _savingRoute.value = true
    _errorResource.value = null
    viewModelScope.launch {
      try {
        val saved = withContext(ioDispatcher) {
          val latest = readyServer(row)
          latest != null && saveLocalRoute(latest, selection)
        }
        if (!saved) _errorResource.value = R.string.emby_servers_route_failed
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        _errorResource.value = R.string.emby_servers_route_failed
      } finally {
        _savingRoute.value = false
      }
    }
  }

  fun refreshServers() {
    if (refreshJob?.isActive == true) return
    _errorResource.value = null
    if (_enabledChange.value?.saving != true) _enabledChange.value = null
    refreshJob = viewModelScope.launch {
      _refreshing.value = true
      try {
        refreshSnapshot()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        // The database load state contains its sanitized failure category; never expose exception text.
        _errorResource.value = R.string.emby_servers_refresh_failed
      } finally {
        _refreshing.value = false
      }
    }
  }

  /** Synchronous memory-only selection; caller navigates if and only if this returns true. */
  fun selectServer(row: EmbyServerRow): Boolean = selectServerSnapshot(row) != null

  /** Return the rechecked row to a bound home opener, never re-read ambient selection. */
  fun selectServerSnapshot(row: EmbyServerRow): EmbyServer? {
    _errorResource.value = null
    return try {
      val latest = readyServer(row)
      if (latest == null || !canSelectEmbyServer(latest)) {
        _errorResource.value = R.string.emby_servers_selection_failed
        null
      } else {
        // The repository rechecks source, credentials, and connection fingerprint atomically.
        selectLatest(latest)
        latest
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      _errorResource.value = R.string.emby_servers_selection_failed
      null
    }
  }

  companion object {
    fun factory(): ViewModelProvider.Factory = viewModelFactory {
      initializer {
        val repository = get<EmbyRepository>(EmbyRepository::class.java)
        val servers = get<EmbyServerRepository>(EmbyServerRepository::class.java)
        EmbyServerSelectionViewModel(
          repository.loadState, repository::refreshServers, servers::snapshotById,
          repository::selectServerAsUser, servers::selectRoute, servers::setEnabled,
        )
      }
    }
  }
}

/** Small non-credential projection. Disabled/invalid rows must not evaluate effectiveBaseUrl. */
internal data class EmbyServerRow(
  val id: Long,
  val sourceKey: String,
  val sourceRevision: Long,
  val remoteId: String,
  val name: String,
  val iconUrl: String,
  val disabled: Boolean,
  val canSelect: Boolean,
  val connectionError: String?,
  val currentLineName: String,
  val reverseProxyName: String,
  val reverseProxyUrl: String,
  val effectiveBaseUrl: String,
  val needsDesktopLogin: Boolean = false,
  val routeSelection: EmbyRouteSelection = EmbyRouteSelection(),
  val lineOptions: List<EmbyRouteOption> = emptyList(),
  val reverseProxyOptions: List<EmbyRouteOption> = emptyList(),
  val usesNoReverseProxy: Boolean = false,
) {
  val key: String get() = "$sourceKey/$remoteId"
  val ref: EmbyServerRef get() = EmbyServerRef(sourceKey, sourceRevision, remoteId)
  override fun toString(): String = "EmbyServerRow(id=$id, canSelect=$canSelect, configuration=[redacted])"
}

internal fun canSelectEmbyServer(server: EmbyServer): Boolean = server.connectionError == null

internal fun projectEmbyServerRows(state: EmbyServerLoadState): List<EmbyServerRow> {
  val servers = when (state) {
    is EmbyServerLoadState.Ready -> state.servers
    is EmbyServerLoadState.Failed -> state.servers
    EmbyServerLoadState.Loading -> emptyList()
  }
  return servers.map { server ->
    val error = server.connectionError
    val effective = if (error == null) runCatching { server.effectiveBaseUrl }.getOrDefault("") else ""
    EmbyServerRow(server.id, server.sourceKey, server.sourceRevision, server.remoteId,
      server.name, server.iconUrl, server.disabled,
      state is EmbyServerLoadState.Ready && error == null && effective.isNotEmpty(), error,
      server.currentLineName, server.reverseProxyName, safeEmbyDisplayUrl(server.reverseProxyUrl), effective,
      needsDesktopLogin = server.needsDesktopLogin,
      routeSelection = server.routeSelection,
      lineOptions = server.lines.filter { it.id.isNotBlank() && it.id != "no" }.map { it.option() },
      reverseProxyOptions = (state as? EmbyServerLoadState.Ready)?.reverseProxies.orEmpty(),
      usesNoReverseProxy = server.reverseProxyId.isEmpty() ||
        server.reverseProxyId == EmbyRouteSelection.NO_REVERSE_PROXY,
    )
  }
}

/** Strip userinfo/query/fragment even on a malformed desktop reverse-proxy row. */
internal fun safeEmbyDisplayUrl(value: String): String = runCatching {
  val uri = URI(value.trim())
  require(uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank())
  URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toASCIIString()
}.getOrDefault("")
