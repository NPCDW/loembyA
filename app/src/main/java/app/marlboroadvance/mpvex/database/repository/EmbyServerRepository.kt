package app.marlboroadvance.mpvex.database.repository

import app.marlboroadvance.mpvex.domain.emby.EmbyReverseProxy
import app.marlboroadvance.mpvex.domain.emby.EmbyRouteOption
import app.marlboroadvance.mpvex.domain.emby.EmbyRouteSelection
import app.marlboroadvance.mpvex.domain.emby.EmbyServer
import app.marlboroadvance.mpvex.domain.emby.option
import app.marlboroadvance.mpvex.domain.emby.reconcileRoute
import app.marlboroadvance.mpvex.domain.emby.withLocalRoute
import app.marlboroadvance.mpvex.domain.postgres.EmbyServerIdentityMap
import app.marlboroadvance.mpvex.domain.postgres.JdbcPostgresServerEnabledWriter
import app.marlboroadvance.mpvex.domain.postgres.PostgresEmbyStore
import app.marlboroadvance.mpvex.domain.postgres.PostgresException
import app.marlboroadvance.mpvex.domain.postgres.PostgresExecutor
import app.marlboroadvance.mpvex.domain.postgres.PostgresFailure
import app.marlboroadvance.mpvex.domain.postgres.PostgresSourceState
import app.marlboroadvance.mpvex.domain.postgres.PostgresSourceToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface EmbyServerLoadState {
  data object Loading : EmbyServerLoadState
  data class Ready(
    val servers: List<EmbyServer>,
    val reverseProxies: List<EmbyRouteOption> = emptyList(),
  ) : EmbyServerLoadState
  data class Failed(val reason: PostgresFailure, val servers: List<EmbyServer>) : EmbyServerLoadState
}

/** PostgreSQL owns the catalog. Only the effective Android selection is local. */
class EmbyServerRepository internal constructor(
  private val executor: PostgresExecutor,
  private val identities: EmbyServerIdentityMap,
  private val enabledWriter: JdbcPostgresServerEnabledWriter,
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
  private val routes: EmbyRoutePreferences = InMemoryEmbyRoutePreferences(),
) {
  private data class Snapshot(
    val source: PostgresSourceToken,
    val sharedServers: List<EmbyServer>,
    val proxies: Map<String, EmbyReverseProxy>,
    val servers: List<EmbyServer>,
  )
  private val state = MutableStateFlow<EmbyServerLoadState>(EmbyServerLoadState.Loading)
  val loadState: StateFlow<EmbyServerLoadState> = state.asStateFlow()
  val sourceChanged: StateFlow<PostgresSourceState> get() = executor.sourceChanges
  private val refreshLock = Mutex()
  private val snapshotLock = Any()
  private var sourceGeneration = 0L
  private var nextRouteRevision = 0L
  @Volatile private var snapshot: Snapshot? = null
  @Volatile private var started = false
  @Volatile private var foreground = false
  private val pollingLock = Any()
  private var pollingJob: Job? = null

  init {
    // Subscribe only; no secure config load or network during App/Koin construction.
    scope.launch {
      sourceChanged.collect {
        synchronized(snapshotLock) {
          val cached = snapshot
          if (cached != null && !executor.isCurrent(cached.source)) {
            snapshot = null
            sourceGeneration++
            state.value = EmbyServerLoadState.Loading
          }
        }
        // No event-triggered reconnect: gate checks/saves config first, then business requests refresh.
      }
    }
  }

  val allServers: Flow<List<EmbyServer>> = flow {
    ensureStarted()
    loadState.map { current ->
      when (current) {
        EmbyServerLoadState.Loading -> null
        is EmbyServerLoadState.Ready -> current.servers
        is EmbyServerLoadState.Failed -> current.servers.takeIf { validSnapshot() != null }
      }
    }.filterNotNull().collect { emit(it) }
  }

  private suspend fun ensureStarted() {
    if (!started || state.value is EmbyServerLoadState.Loading) refresh()
  }

  private fun validSnapshot(): Snapshot? = snapshot?.takeIf { executor.isCurrent(it.source) }

  /** Pure memory lookup for image/player consumers; null never claims that the database was queried. */
  fun snapshotById(id: Long): EmbyServer? = validSnapshot()?.servers?.firstOrNull { it.id == id }
  fun snapshotServers(): List<EmbyServer> = validSnapshot()?.servers.orEmpty()

  suspend fun refresh(): Unit = refreshLock.withLock { refreshLocked() }

  private suspend fun refreshLocked() {
    started = true
    ensurePolling()
    val generation = synchronized(snapshotLock) {
      if (validSnapshot() == null) {
        // A delayed source observer must not discard the first refresh of the new source.
        if (snapshot != null) sourceGeneration++
        snapshot = null
        state.value = EmbyServerLoadState.Loading
      }
      sourceGeneration
    }
    var source: PostgresSourceToken? = null
    try {
      enabledWriter.awaitSettlement()
      val remote = executor.read { session ->
        source = session.source
        PostgresEmbyStore(session.connection, session::track).readServerList(session.source.sourceKey)
      }
      val token = source ?: throw PostgresException(PostgresFailure.LOAD)
      val servers = remote.servers.map { server ->
        server.copy(id = identities.localId(token.sourceKey, server.remoteId), sourceRevision = token.revision)
      }
      if (!executor.isCurrent(token)) throw PostgresException(PostgresFailure.SOURCE_CHANGED)
      synchronized(snapshotLock) {
        // Only a successful current read can prove that a local choice no longer exists.
        if (sourceGeneration == generation && executor.isCurrent(token)) {
          val saved = routes.read(token.sourceKey)
          val reconciled = buildMap {
            for (server in servers) {
              val selection = saved[server.remoteId]?.let { server.reconcileRoute(it, remote.reverseProxies) }
              if (selection != null && selection != EmbyRouteSelection()) put(server.remoteId, selection)
            }
          }
          if (executor.isCurrent(token)) {
            if (saved != reconciled) routes.save(token.sourceKey, reconciled)
            publish(token, servers, remote.reverseProxies, reconciled)
          }
        }
      }
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      synchronized(snapshotLock) {
        if (sourceGeneration == generation) {
          val retained = validSnapshot()
          if (retained == null) snapshot = null
          state.value = EmbyServerLoadState.Failed((error as? PostgresException)?.reason ?: PostgresFailure.UNKNOWN, retained?.servers.orEmpty())
        }
      }
    }
  }

  private fun Snapshot.sharedRow(server: EmbyServer): EmbyServer? = sharedServers.singleOrNull {
    it.id == server.id && it.remoteId == server.remoteId &&
      it.sourceKey == server.sourceKey && it.sourceRevision == server.sourceRevision
  }

  /** Serialize with polling so a read started before the change cannot overwrite the committed flag. */
  internal suspend fun setEnabled(server: EmbyServer, enabled: Boolean): Boolean = refreshLock.withLock {
    if (state.value !is EmbyServerLoadState.Ready) return@withLock false
    val current = validSnapshot() ?: return@withLock false
    val shared = current.sharedRow(server) ?: return@withLock false
    val disabled = !enabled
    if (shared.disabled != server.disabled || shared.disabled == disabled || shared.needsDesktopLogin) {
      return@withLock false
    }

    val committed = try {
      enabledWriter.setEnabled(current.source, shared.remoteId, enabled)
    } catch (error: PostgresException) {
      if (error.reason != PostgresFailure.COMMIT_UNKNOWN) throw error
      false
    }
    if (!executor.isCurrent(current.source)) throw PostgresException(PostgresFailure.SOURCE_CHANGED)
    if (committed) {
      synchronized(snapshotLock) {
        val latest = validSnapshot() ?: return@withLock false
        val updated = latest.sharedServers.map {
          if (it.remoteId == shared.remoteId) it.copy(disabled = disabled) else it
        }
        // Local route choices can change while JDBC is running.
        publish(latest.source, updated, latest.proxies, latest.servers.associate { it.remoteId to it.routeSelection })
      }
    } else {
      // A conflicting update or lost commit response is reconciled once, even if the screen was closed.
      withContext(NonCancellable) { refreshLocked() }
      currentCoroutineContext().ensureActive()
      val loaded = state.value
      if (loaded is EmbyServerLoadState.Failed) throw PostgresException(loaded.reason)
    }
    validSnapshot()?.sharedRow(server)?.disabled == disabled
  }

  /** Serialized with sync publication; callers must present the exact source and row they opened. */
  internal fun selectRoute(server: EmbyServer, selection: EmbyRouteSelection): Boolean = synchronized(snapshotLock) {
    if (state.value !is EmbyServerLoadState.Ready) return@synchronized false
    val current = validSnapshot() ?: return@synchronized false
    val shared = current.sharedRow(server) ?: return@synchronized false
    if (shared.disabled || shared.reconcileRoute(selection, current.proxies) != selection) return@synchronized false
    val saved = routes.read(current.source.sourceKey)
    val previous = saved[shared.remoteId] ?: EmbyRouteSelection()
    if (selection.lineId != previous.lineId && selection.lineId != null &&
      shared.lines.none { it.id == selection.lineId && it.option().available }) return@synchronized false
    if (selection.reverseProxyId != previous.reverseProxyId && selection.reverseProxyId != null &&
      selection.reverseProxyId != EmbyRouteSelection.NO_REVERSE_PROXY &&
      current.proxies[selection.reverseProxyId]?.option(selection.reverseProxyId)?.available != true) {
      return@synchronized false
    }
    if (!executor.isCurrent(current.source)) return@synchronized false
    if (selection != previous) {
      val updated = if (selection == EmbyRouteSelection()) {
        saved - shared.remoteId
      } else {
        saved + (shared.remoteId to selection)
      }
      routes.save(current.source.sourceKey, updated)
      publish(current.source, current.sharedServers, current.proxies, updated)
    }
    true
  }

  private fun publish(
    source: PostgresSourceToken,
    sharedServers: List<EmbyServer>,
    proxies: Map<String, EmbyReverseProxy>,
    selections: Map<String, EmbyRouteSelection>,
  ) {
    val previous = snapshot?.takeIf { it.source == source }?.servers.orEmpty().associateBy { it.remoteId }
    val servers = sharedServers.map { shared ->
      val server = shared.withLocalRoute(selections[shared.remoteId] ?: EmbyRouteSelection(), proxies)
      val old = previous[server.remoteId]
      val revision = if (old != null && old.serverType == server.serverType &&
        old.route == server.route && old.connectionError == server.connectionError) {
        old.routeRevision
      } else {
        ++nextRouteRevision
      }
      server.copy(routeRevision = revision)
    }
    snapshot = Snapshot(source, sharedServers, proxies, servers)
    state.value = EmbyServerLoadState.Ready(servers, proxies.map { (id, proxy) -> proxy.option(id) })
  }

  internal fun isCurrentRoute(source: PostgresSourceToken, remoteId: String, revision: Long): Boolean =
    validSnapshot()?.takeIf { it.source == source }?.servers?.any {
      it.remoteId == remoteId && it.routeRevision == revision && it.connectionError == null
    } == true

  /** Actual refresh for management entry/manual reload; failures are not masqueraded as an empty list. */
  suspend fun getAll(): List<EmbyServer> {
    refresh()
    return when (val loaded = loadState.value) {
      is EmbyServerLoadState.Ready -> loaded.servers
      is EmbyServerLoadState.Failed -> throw PostgresException(loaded.reason)
      EmbyServerLoadState.Loading -> throw PostgresException(PostgresFailure.LOAD)
    }
  }

  suspend fun getById(id: Long): EmbyServer? {
    validSnapshot()?.let { cached ->
      cached.servers.firstOrNull { it.id == id }?.let { return it }
      // A stale success may serve known media requests, but cannot prove a missing record after failure.
      (loadState.value as? EmbyServerLoadState.Failed)?.let { throw PostgresException(it.reason) }
      return null
    }
    ensureStarted()
    validSnapshot()?.servers?.firstOrNull { it.id == id }?.let { return it }
    when (val loaded = loadState.value) {
      is EmbyServerLoadState.Failed -> throw PostgresException(loaded.reason)
      EmbyServerLoadState.Loading -> throw PostgresException(PostgresFailure.LOAD)
      is EmbyServerLoadState.Ready -> return loaded.servers.firstOrNull { it.id == id }
    }
  }

  /** Guard delayed session results without SQL or configuration writes. */
  fun isCurrent(server: EmbyServer): Boolean = server.sourceKey.isNotEmpty() && server.remoteId.isNotEmpty() &&
    executor.isCurrent(PostgresSourceToken(server.sourceKey, server.sourceRevision))

  /** Optional foreground hook. Fast lifecycle toggles cannot create overlapping polling loops. */
  fun setForeground(value: Boolean) {
    synchronized(pollingLock) {
      val changed = foreground != value
      foreground = value
      if (!value) {
        // Let an in-flight read finish; the polling loop is paused.
        return
      }
      ensurePolling()
      if (changed && started) scope.launch { refresh() }
    }
  }

  private fun ensurePolling() {
    synchronized(pollingLock) {
      if (!started || !foreground || pollingJob?.isActive == true) return
      pollingJob = scope.launch(start = CoroutineStart.LAZY) {
        while (true) {
          delay(60_000)
          if (foreground) refresh()
        }
      }.also { it.start() }
    }
  }
}
