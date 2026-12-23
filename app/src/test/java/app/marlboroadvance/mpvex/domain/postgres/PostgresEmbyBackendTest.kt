package app.marlboroadvance.mpvex.domain.postgres

import android.app.Application
import app.marlboroadvance.mpvex.database.repository.EmbyServerLoadState
import app.marlboroadvance.mpvex.database.repository.EmbyServerRepository
import app.marlboroadvance.mpvex.database.repository.InMemoryEmbyRoutePreferences
import app.marlboroadvance.mpvex.domain.emby.EmbyAuthResult
import app.marlboroadvance.mpvex.domain.emby.EmbyHttp
import app.marlboroadvance.mpvex.domain.emby.EmbyRepository
import app.marlboroadvance.mpvex.domain.emby.EmbyRouteSelection
import app.marlboroadvance.mpvex.domain.emby.EmbyServer
import app.marlboroadvance.mpvex.domain.emby.EmbyServerType
import app.marlboroadvance.mpvex.domain.emby.EmbyUserDto
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Timestamp
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** JVM prepared-SQL and source-isolation regression tests; never connects to a database. */
class PostgresEmbyBackendTest {
  private val config = PostgresConfig("db.example", database = "emby", username = "user", password = "private")

  private val noWrites = JdbcPostgresServerEnabledWriter(
    Storage(config), PostgresConnectionFactory { _, _ -> error("Unexpected shared write") },
  )

  @Test fun `source fingerprint excludes password and isolates every other source field`() {
    val key = config.sourceKey()
    assertEquals(key, config.copy(password = "different").sourceKey())
    listOf(config.copy(host = "other.example"), config.copy(port = 5555), config.copy(database = "other"),
      config.copy(username = "other"), config.copy(sslMode = PostgresSslMode.REQUIRE)).forEach { assertNotEquals(key, it.sourceKey()) }
    assertEquals(64, key.length)
    assertFalse(key.contains(config.host))
  }

  @Test fun `full URL identity plaintext nullable credentials and selected lines roundtrip`() {
    val fixture = Fixture()
    fixture.row["base_url"] = "https://[2001:db8::1]:8920/proxy/emby"
    fixture.row["username"] = null
    fixture.row["password"] = "p\\\"\n"
    fixture.row["auth_token"] = "enc:v1:not-device-encrypted"
    fixture.row["disabled"] = 1
    val servers = PostgresEmbyStore(fixture.connection).getAll("source")
    val server = servers.single()
    assertEquals("https://[2001:db8::1]:8920/proxy/emby", server.baseUrl)
    assertEquals("https://[2001:db8::1]:8920", server.hostUrl)
    assertEquals("2001:db8::1", server.host)
    assertEquals("", server.username)
    assertEquals(fixture.row["password"], server.password)
    assertEquals(fixture.row["auth_token"], server.apiToken)
    assertEquals("Desktop", server.authIdentity.client)
    assertTrue(server.disabled)
    assertEquals(0, server.lastConnected)
    assertEquals("", server.version)
    assertTrue(fixture.sql.any {
      it == "SELECT ${SERVER_COLUMNS.joinToString(", ")} FROM emby_server ORDER BY order_by, create_time, id"
    })
    assertFalse(fixture.dataQueries().any { it.contains("SELECT *") })
    assertFalse(fixture.dataQueries().any { it.contains("browse_proxy_id") || it.contains("play_proxy_id") })
    assertEquals(5, fixture.queryTimeout)
  }

  @Test fun `optional icon column maps unchanged in both queries and null or missing use default`() {
    val fixture = Fixture()
    val icon = "data:image/png;base64,iVBORw0KGgo="
    fixture.row["icon_url"] = icon
    val store = PostgresEmbyStore(fixture.connection)
    val server = store.getAll("source").single()
    assertEquals(icon, server.iconUrl)
    assertEquals(icon, store.getByRemoteId(server.remoteId, "source")?.iconUrl)
    fixture.row["icon_url"] = null
    assertEquals("", PostgresEmbyStore(fixture.connection).getAll("source").single().iconUrl)
    fixture.row.remove("icon_url")
    val legacy = PostgresEmbyStore(fixture.connection)
    assertEquals("", legacy.getAll("source").single().iconUrl)
    assertEquals("", legacy.getByRemoteId(server.remoteId, "source")?.iconUrl)
    assertTrue(fixture.sql.all { it.startsWith("SELECT ") })
    assertEquals(0, fixture.commits)
  }

  @Test fun `server type projection is optional and only exact Jellyfin selects its protocol`() {
    val legacy = Fixture()
    val legacyStore = PostgresEmbyStore(legacy.connection)
    val legacyRow = legacyStore.getAll("source").single()
    assertEquals(EmbyServerType.EMBY, legacyRow.serverType)
    assertFalse(legacyRow.isJellyfin)
    assertEquals(legacyRow, legacyStore.getByRemoteId(legacyRow.remoteId, "source"))
    assertFalse(legacy.dataQueries().any { it.contains("server_type") })

    for (value in listOf(null, "", "Emby", "jellyfin", "JELLYFIN", "Jellyfin ", "Other", "Jellyfin")) {
      val current = Fixture()
      current.row["server_type"] = value
      val store = PostgresEmbyStore(current.connection)
      val row = store.getAll("source").single()
      val jellyfin = value == "Jellyfin"
      assertEquals(if (jellyfin) EmbyServerType.JELLYFIN else EmbyServerType.EMBY, row.serverType)
      assertEquals(jellyfin, row.isJellyfin)
      assertEquals(row, store.getByRemoteId(row.remoteId, "source"))
      assertEquals(2, current.dataQueries().count { it.contains("server_type FROM emby_server") })
    }
  }

  @Test fun `missing optional reverse proxy column is compatible but required columns fail`() {
    val fixture = Fixture()
    fixture.row.remove("reverse_proxy_id")
    assertEquals("no", PostgresEmbyStore(fixture.connection).getAll("source").single().reverseProxyId)
    fixture.row.remove("client")
    try { PostgresEmbyStore(fixture.connection).getAll("source"); fail("Expected schema failure") }
    catch (error: PostgresException) { assertEquals(PostgresFailure.SCHEMA_INCOMPATIBLE, error.reason) }
  }

  @Test fun `successful memory serves repeated media lookup and failure retains last success without SQLite`() = runBlocking {
    val storage = Storage(config)
    val fixture = Fixture()
    var connections = 0
    var offline = false
    val executor = JdbcPostgresExecutor(storage, PostgresConnectionFactory { _, _ ->
      connections++
      if (offline) throw SQLException("unsafe credentials private", "08001")
      fixture.connection
    })
    val scope = CoroutineScope(SupervisorJob())
    val repo = EmbyServerRepository(executor, IdentityMap(), noWrites, scope)
    try {
      val first = repo.getAll().single()
      assertTrue(first.id >= EMBY_IDENTITY_MIN)
      repeat(10) { assertEquals(first, repo.getById(first.id)) }
      assertEquals(1, connections)
      offline = true
      repo.refresh()
      assertEquals(PostgresFailure.CONNECTION, (repo.loadState.value as EmbyServerLoadState.Failed).reason)
      assertEquals(listOf(first), (repo.loadState.value as EmbyServerLoadState.Failed).servers)
      assertEquals(first, repo.getById(first.id))
      try { repo.getById(first.id + 1); fail("Stale success cannot prove missing") }
      catch (error: PostgresException) { assertEquals(PostgresFailure.CONNECTION, error.reason) }
      storage.save(config.copy(database = "different"))
      assertNull(repo.snapshotById(first.id))
      assertTrue(repo.snapshotServers().isEmpty())
    } finally { scope.cancel() }
  }

  @Test fun `initial failed lookup throws failure rather than reporting missing`() = runBlocking {
    val storage = Storage(config)
    val scope = CoroutineScope(SupervisorJob())
    val executor = JdbcPostgresExecutor(storage, PostgresConnectionFactory { _, _ -> throw SQLException("private", "08001") })
    val repo = EmbyServerRepository(executor, IdentityMap(), noWrites, scope)
    try {
      try { repo.getById(1); fail("Expected explicit load failure") }
      catch (error: PostgresException) { assertEquals(PostgresFailure.CONNECTION, error.reason) }
      assertEquals(emptyList<EmbyServer>(), (repo.loadState.value as EmbyServerLoadState.Failed).servers)
    } finally { scope.cancel() }
  }

  @Test fun `source switch during query rolls back and cannot publish an old result`() = runBlocking {
    val storage = Storage(config)
    val fixture = Fixture()
    val executor = JdbcPostgresExecutor(storage, PostgresConnectionFactory { _, _ -> fixture.connection })
    try {
      executor.read { storage.sourceChanges.value = PostgresSourceState(1, config.copy(database = "other").sourceKey()); "old" }
      fail("Expected source switch failure")
    } catch (error: PostgresException) { assertEquals(PostgresFailure.SOURCE_CHANGED, error.reason) }
    assertTrue(fixture.rollbacks > 0)
    assertEquals(0, fixture.commits)
  }

  @Test fun `read executor uses readonly transaction rollback and fixed readonly driver properties`() = runBlocking {
    val fixture = Fixture()
    val executor = JdbcPostgresExecutor(Storage(config), PostgresConnectionFactory { _, properties ->
      assertEquals("true", properties.getProperty("readOnly"))
      assertEquals("always", properties.getProperty("readOnlyMode"))
      fixture.connection
    })
    assertEquals("read", executor.read { "read" })
    assertTrue(fixture.readOnly)
    assertFalse(fixture.autoCommit)
    assertEquals(0, fixture.commits)
    assertEquals(1, fixture.rollbacks)
    try { executor.read { throw PostgresException(PostgresFailure.DATABASE) }; fail("Expected failure") }
    catch (error: PostgresException) { assertEquals(PostgresFailure.DATABASE, error.reason) }
    assertEquals(0, fixture.commits)
    assertEquals(2, fixture.rollbacks)
  }

  @Test fun `repository construction does not load configuration and source guards reject stale rows`() = runBlocking {
    val fixture = Fixture()
    val storage = Storage(config)
    val scope = CoroutineScope(SupervisorJob() + QueueDispatcher())
    val executor = JdbcPostgresExecutor(storage, PostgresConnectionFactory { _, _ -> fixture.connection })
    val repo = EmbyServerRepository(executor, IdentityMap(), noWrites, scope)
    try {
      assertEquals(0, storage.loads)
      assertNull(repo.snapshotById(EMBY_IDENTITY_MIN))
      val server = repo.getAll().single()
      assertTrue(repo.isCurrent(server))
      storage.save(config.copy(password = "new"))
      assertFalse(repo.isCurrent(server))
      assertNull(repo.snapshotById(server.id))
    } finally { scope.cancel() }
  }

  @Test fun `all and UUID lookup issue only SELECT and attach reverse proxy without applying stale line settings`() {
    val fixture = Fixture()
    fixture.row["line_id"] = "selected"
    fixture.row["reverse_proxy_id"] = "reverse"
    fixture.lines = listOf(mapOf(
      "id" to "selected",
      "name" to "桌面当前线路",
      "base_url" to "https://stale.test",
      "emby_server_id" to fixture.row["id"],
      "reverse_proxy_id" to "old-reverse",
    ))
    fixture.proxies = listOf(mapOf("id" to "reverse", "name" to "只读反代", "url" to " https://relay.test/prefix "))
    val store = PostgresEmbyStore(fixture.connection)
    val row = store.getAll("source").single()
    assertEquals("桌面当前线路", row.currentLineName)
    assertEquals("只读反代", row.reverseProxyName)
    assertEquals("https://relay.test/prefix/https://emby.example/prefix/emby", row.effectiveBaseUrl)
    assertNull(row.connectionError)
    assertEquals(row, store.getByRemoteId(row.remoteId, "source"))
    assertTrue(fixture.sql.all { it.startsWith("SELECT ") && !it.contains("FOR UPDATE") && !it.contains("advisory") })
    assertTrue(fixture.calls.any {
      it.first == "SELECT ${SERVER_COLUMNS.joinToString(", ")} FROM emby_server WHERE id = ?" &&
        it.second == listOf(row.remoteId)
    })
    assertFalse(fixture.dataQueries().any { it.contains("browse_proxy_id") || it.contains("play_proxy_id") })
    assertEquals(0, fixture.commits)
  }

  @Test fun `missing selected line or reverse reference stays visible with an explicit error`() {
    val fixture = Fixture()
    fixture.row["line_id"] = "missing-line"
    val missingLine = PostgresEmbyStore(fixture.connection).getAll("source").single()
    assertTrue(missingLine.connectionError!!.contains("线路不存在"))
    fixture.row["line_id"] = ""
    fixture.row["reverse_proxy_id"] = "missing-reverse"
    val missingReverse = PostgresEmbyStore(fixture.connection).getAll("source").single()
    assertTrue(missingReverse.connectionError!!.contains("反向代理引用不存在"))
    assertEquals(fixture.row["base_url"], missingReverse.baseUrl)
  }

  @Test fun `same row protocol switch advances route revision and drops only the session overlay`() = runBlocking {
    val fixture = Fixture()
    fixture.row["server_type"] = "Emby"
    val executor = JdbcPostgresExecutor(Storage(config), PostgresConnectionFactory { _, _ -> fixture.connection })
    val scope = CoroutineScope(SupervisorJob() + QueueDispatcher())
    val rows = EmbyServerRepository(executor, IdentityMap(), noWrites, scope)
    val loginToken = UUID.randomUUID().toString()
    val sessions = EmbyRepository(rows, Application(), scope) { server, _, _ ->
      EmbyAuthResult(AccessToken = loginToken, User = EmbyUserDto(Id = server.userId))
    }
    try {
      val emby = rows.getAll().single()
      val source = PostgresSourceToken(emby.sourceKey, emby.sourceRevision)
      assertTrue(rows.isCurrentRoute(source, emby.remoteId, emby.routeRevision))
      assertEquals(loginToken, sessions.relogin(emby).apiToken)
      fixture.row["server_type"] = "unknown"
      assertEquals(emby.routeRevision, rows.getAll().single().routeRevision)
      assertEquals(loginToken, sessions.sessionServer(emby).apiToken)

      fixture.row["server_type"] = "Jellyfin"
      val jellyfin = rows.getAll().single()
      assertTrue(jellyfin.isJellyfin)
      assertEquals(emby.id, jellyfin.id)
      assertEquals(emby.remoteId, jellyfin.remoteId)
      assertEquals(source, PostgresSourceToken(jellyfin.sourceKey, jellyfin.sourceRevision))
      assertEquals(emby.route, jellyfin.route)
      assertTrue(jellyfin.routeRevision > emby.routeRevision)
      assertFalse(rows.isCurrentRoute(source, emby.remoteId, emby.routeRevision))
      assertTrue(rows.isCurrentRoute(source, jellyfin.remoteId, jellyfin.routeRevision))
      assertEquals(emby.apiToken, sessions.sessionServer(jellyfin).apiToken)
      for (stale in listOf(emby, emby.copy(routeRevision = jellyfin.routeRevision))) {
        val failure = assertThrows(PostgresException::class.java) { sessions.sessionServer(stale) }
        assertEquals(PostgresFailure.SOURCE_CHANGED, failure.reason)
      }

      fixture.row["server_type"] = "Emby"
      val restored = rows.getAll().single()
      assertTrue(restored.routeRevision > jellyfin.routeRevision)
      assertEquals(emby.id, restored.id)
      assertEquals(emby.apiToken, sessions.sessionServer(restored).apiToken)
      assertEquals(0, fixture.commits)
    } finally {
      EmbyHttp.resetSessionSourceForTests()
      scope.cancel()
    }
  }

  @Test fun `android choices refresh by ID and fall back separately without shared writes`() = runBlocking {
    val fixture = Fixture()
    fixture.row["reverse_proxy_id"] = "shared"
    val line = mapOf(
      "id" to "local", "name" to "Mobile line", "base_url" to "https://mobile.test/emby",
      "emby_server_id" to fixture.row["id"], "reverse_proxy_id" to "no",
    )
    val sharedProxy = mapOf("id" to "shared", "name" to "Shared", "url" to "https://shared-relay.test/r")
    val localProxy = mapOf("id" to "local-proxy", "name" to "Mobile proxy", "url" to "https://mobile-relay.test/r")
    fixture.lines = listOf(line, line + ("id" to "other") + ("emby_server_id" to UUID.randomUUID().toString()))
    fixture.proxies = listOf(sharedProxy, localProxy)
    val storage = Storage(config)
    val executor = JdbcPostgresExecutor(storage, PostgresConnectionFactory { _, _ -> fixture.connection })
    val scope = CoroutineScope(SupervisorJob())
    val preferences = InMemoryEmbyRoutePreferences()
    val repo = EmbyServerRepository(executor, IdentityMap(), noWrites, scope, preferences)
    try {
      val original = repo.getAll().single()
      assertEquals(listOf("local"), original.lines.map { it.id })
      assertEquals(listOf("shared", "local-proxy"), (repo.loadState.value as EmbyServerLoadState.Ready)
        .reverseProxies.map { it.id })
      assertFalse(repo.selectRoute(original, EmbyRouteSelection(lineId = "other")))
      assertTrue(repo.selectRoute(original, EmbyRouteSelection("local", "local-proxy")))
      val first = repo.snapshotById(original.id)!!
      assertEquals("https://mobile-relay.test/r/https://mobile.test/emby", first.effectiveBaseUrl)
      assertEquals(original.route, first.sharedRoute)
      repo.refresh()
      assertEquals(first.routeRevision, repo.snapshotById(first.id)?.routeRevision)

      fixture.lines = listOf(line + ("name" to "New line") + ("base_url" to "https://new.test/emby"))
      fixture.proxies = listOf(sharedProxy, localProxy + ("url" to "https://new-relay.test/r"))
      val updated = repo.getAll().single()
      assertEquals("New line", updated.currentLineName)
      assertEquals("https://new-relay.test/r/https://new.test/emby", updated.effectiveBaseUrl)
      assertFalse(repo.isCurrentRoute(PostgresSourceToken(first.sourceKey, first.sourceRevision), first.remoteId,
        first.routeRevision))

      fixture.proxies = listOf(sharedProxy)
      val fallback = repo.getAll().single()
      assertEquals(EmbyRouteSelection(lineId = "local"), fallback.routeSelection)
      assertEquals("https://shared-relay.test/r/https://new.test/emby", fallback.effectiveBaseUrl)
      assertFalse(repo.selectRoute(fallback, EmbyRouteSelection("local", "local-proxy")))
      assertTrue(repo.selectRoute(fallback, EmbyRouteSelection("local", EmbyRouteSelection.NO_REVERSE_PROXY)))
      fixture.lines = emptyList()
      fixture.proxies = listOf(sharedProxy, localProxy)
      val direct = repo.getAll().single()
      assertEquals(EmbyRouteSelection(reverseProxyId = EmbyRouteSelection.NO_REVERSE_PROXY), direct.routeSelection)
      assertEquals(original.baseUrl, direct.effectiveBaseUrl)
      assertTrue(repo.selectRoute(direct, EmbyRouteSelection()))
      val restored = repo.snapshotById(original.id)!!
      assertEquals(original.effectiveBaseUrl, restored.effectiveBaseUrl)
      assertNotEquals(original.routeRevision, restored.routeRevision)
      assertTrue(fixture.sql.all { it.startsWith("SELECT ") })
      assertEquals(0, fixture.commits)
    } finally { scope.cancel() }
  }

  @Test fun `android choice survives restart and failed reads without crossing sources`() = runBlocking {
    val fixture = Fixture()
    val storage = Storage(config)
    val preferences = InMemoryEmbyRoutePreferences()
    var offline = false
    val executor = JdbcPostgresExecutor(storage, PostgresConnectionFactory { _, _ ->
      if (offline) throw SQLException("offline", "08001")
      fixture.connection
    })
    val scope = CoroutineScope(SupervisorJob())
    try {
      fixture.row["reverse_proxy_id"] = "shared"
      fixture.proxies = listOf(mapOf("id" to "shared", "name" to "Shared", "url" to "https://relay.test/r"))
      val repo = EmbyServerRepository(executor, IdentityMap(), noWrites, scope, preferences)
      val server = repo.getAll().single()
      val direct = EmbyRouteSelection(reverseProxyId = EmbyRouteSelection.NO_REVERSE_PROXY)
      assertTrue(repo.selectRoute(server, direct))
      offline = true
      repo.refresh()
      assertFalse(repo.selectRoute(server, EmbyRouteSelection()))
      assertEquals(direct, preferences.read(server.sourceKey)[server.remoteId])
      offline = false
      val restarted = EmbyServerRepository(executor, IdentityMap(), noWrites, scope, preferences)
      assertEquals(server.baseUrl, restarted.getAll().single().effectiveBaseUrl)
      storage.save(config.copy(database = "another"))
      assertFalse(restarted.selectRoute(server, EmbyRouteSelection()))
      assertEquals(server.effectiveBaseUrl, restarted.getAll().single().effectiveBaseUrl)
      storage.save(config.copy())
      assertEquals(direct, restarted.getAll().single().routeSelection)
    } finally { scope.cancel() }
  }

  private class QueueDispatcher : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) { /* Deterministically park background reconciliation. */ }
  }

  private fun newServer(): EmbyServer = EmbyServer(name = "Custom", host = "emby.example", useHttps = true,
    username = "user", password = "secret", configuredBaseUrl = "https://emby.example/prefix/emby",
    remoteId = UUID.randomUUID().toString(), deviceId = UUID.randomUUID().toString(), lineId = UUID.randomUUID().toString())

  private fun Fixture.writableRepository(
    scope: CoroutineScope,
    storage: Storage = Storage(config),
  ): EmbyServerRepository {
    val reader = JdbcPostgresExecutor(storage, PostgresConnectionFactory { _, properties ->
      check(properties.getProperty("readOnly") == "true")
      if (readOffline) throw SQLException("offline", "08001")
      connection
    })
    val writer = JdbcPostgresServerEnabledWriter(storage, PostgresConnectionFactory { _, properties ->
      check(properties.getProperty("readOnly") == "false")
      connection
    })
    return EmbyServerRepository(reader, IdentityMap(), writer, scope)
  }

  @Test fun toggleChangesOnlySharedDisabledAndPreservesLocalRoute() = runBlocking {
    val fixture = Fixture()
    val scope = CoroutineScope(SupervisorJob())
    val repo = fixture.writableRepository(scope)
    try {
      val server = repo.getAll().single()
      val source = PostgresSourceToken(server.sourceKey, server.sourceRevision)
      val route = EmbyRouteSelection(reverseProxyId = EmbyRouteSelection.NO_REVERSE_PROXY)
      assertTrue(repo.selectRoute(server, route))
      val before = repo.snapshotById(server.id)!!
      assertTrue(repo.setEnabled(before, false))
      assertFalse(repo.isCurrentRoute(source, server.remoteId, before.routeRevision))
      val disabled = repo.snapshotById(server.id)!!
      assertTrue(disabled.disabled)
      assertEquals(route, disabled.routeSelection)
      assertFalse(repo.setEnabled(before, false))
      assertTrue(repo.setEnabled(disabled, true))
      val enabled = repo.snapshotById(server.id)!!
      assertFalse(enabled.disabled)
      assertEquals(route, enabled.routeSelection)
      assertTrue(repo.isCurrentRoute(source, server.remoteId, enabled.routeRevision))
      assertEquals(enabled, repo.getAll().single())
      assertEquals(2, fixture.commits)
      assertEquals(
        listOf(
          "UPDATE emby_server SET disabled = 1 WHERE id = ? AND disabled = 0" to listOf(server.remoteId),
          "UPDATE emby_server SET disabled = 0 WHERE id = ? AND disabled = 1 AND auth_token <> ''" to
            listOf(server.remoteId),
        ),
        fixture.calls.filterNot { it.first.startsWith("SELECT ") },
      )
    } finally { scope.cancel() }
  }

  @Test fun desktopLogoutBetweenReadAndEnableIsReconciledWithoutOverwritingCredentials() = runBlocking {
    val fixture = Fixture()
    fixture.row["disabled"] = 1
    val scope = CoroutineScope(SupervisorJob())
    val repo = fixture.writableRepository(scope)
    try {
      val server = repo.getAll().single()
      fixture.row["auth_token"] = null
      assertFalse(repo.setEnabled(server, true))
      val current = repo.snapshotById(server.id)!!
      assertTrue(current.disabled)
      assertTrue(current.apiToken.isEmpty())
      assertFalse(repo.setEnabled(current, true))
      assertEquals(1, fixture.sql.count { it.startsWith("UPDATE ") })
      assertEquals(0, fixture.commits)
    } finally { scope.cancel() }
  }

  @Test fun lostCommitResponseIsReadBackWithoutRepeatingServerUpdate() = runBlocking {
    val fixture = Fixture()
    val scope = CoroutineScope(SupervisorJob())
    val repo = fixture.writableRepository(scope)
    try {
      val server = repo.getAll().single()
      fixture.commitFailure = true
      assertTrue(repo.setEnabled(server, false))
      assertTrue(repo.snapshotById(server.id)!!.disabled)
      assertEquals(1, fixture.commits)
      assertEquals(1, fixture.sql.count { it.startsWith("UPDATE ") })
      assertTrue(fixture.sql.last().startsWith("SELECT "))
      assertTrue(fixture.readOnly)
    } finally { scope.cancel() }
  }

  @Test fun staleServerIdentityOrSourceChangeBeforeCommitCannotWrite() = runBlocking {
    val fixture = Fixture()
    val storage = Storage(config)
    val scope = CoroutineScope(SupervisorJob())
    val repo = fixture.writableRepository(scope, storage)
    try {
      val server = repo.getAll().single()
      assertFalse(repo.setEnabled(server.copy(remoteId = UUID.randomUUID().toString()), false))
      assertFalse(repo.setEnabled(server.copy(sourceRevision = 1), false))
      assertFalse(repo.setEnabled(server.copy(id = server.id + 1), false))
      assertTrue(fixture.sql.all { it.startsWith("SELECT ") })
      fixture.afterUpdate = { storage.sourceChanges.value = PostgresSourceState(1, config.sourceKey()) }
      try {
        repo.setEnabled(server, false)
        fail("Expected source switch failure")
      } catch (error: PostgresException) {
        assertEquals(PostgresFailure.SOURCE_CHANGED, error.reason)
      }
      assertEquals(0, fixture.row["disabled"])
      assertEquals(0, fixture.commits)
      assertEquals(2, fixture.rollbacks)
      assertNull(repo.snapshotById(server.id))
    } finally { scope.cancel() }
  }

  @Test fun failedReadbackBlocksFurtherTogglesUntilAConfirmedRefresh() = runBlocking {
    val fixture = Fixture()
    val scope = CoroutineScope(SupervisorJob())
    val repo = fixture.writableRepository(scope)
    try {
      val server = repo.getAll().single()
      fixture.commitFailure = true
      fixture.readOffline = true
      try {
        repo.setEnabled(server, false)
        fail("Expected readback failure")
      } catch (error: PostgresException) {
        assertEquals(PostgresFailure.CONNECTION, error.reason)
      }
      assertTrue(repo.loadState.value is EmbyServerLoadState.Failed)
      assertFalse(repo.setEnabled(server, false))
      fixture.readOffline = false
      assertTrue(repo.getAll().single().disabled)
      assertEquals(1, fixture.sql.count { it.startsWith("UPDATE ") })
    } finally { scope.cancel() }
  }

  private class IdentityMap : EmbyServerIdentityMap {
    private val values = linkedMapOf<Pair<String, String>, Long>()
    override suspend fun localId(sourceKey: String, remoteId: String): Long = values.getOrPut(sourceKey to remoteId) { EMBY_IDENTITY_MIN + values.size }
  }

  private class Storage(var config: PostgresConfig) : PostgresConfigStorage {
    override val sourceChanges = MutableStateFlow(PostgresSourceState(0, config.sourceKey()))
    var loads = 0
    override suspend fun load(): PostgresConfig { loads++; return config }
    override suspend fun save(config: PostgresConfig) {
      this.config = config
      sourceChanges.value = PostgresSourceState(sourceChanges.value.revision + 1, config.sourceKey())
    }
  }

  private class Fixture {
    val row = linkedMapOf<String, Any?>("id" to UUID.randomUUID().toString(), "create_time" to Timestamp(1234),
      "base_url" to "https://emby.example/prefix/emby", "username" to "desktop-user", "password" to "desktop-pass",
      "server_name" to "Custom desktop name", "server_id" to "emby-uuid", "auth_token" to "old-token", "user_id" to "old-user",
      "client" to "Desktop", "device" to "DesktopDevice", "device_id" to "desktop-id", "client_version" to "2.0",
      "user_agent" to "Desktop/2.0", "order_by" to 7,
      "last_playback_time" to Timestamp(9988), "keep_alive_days" to 7, "disabled" to 0, "icon_url" to "icon", "line_id" to "",
      "reverse_proxy_id" to "no")
    val lineColumns = listOf("id", "create_time", "name", "emby_server_id", "emby_server_name", "base_url", "reverse_proxy_id")
    var lines: List<Map<String, Any?>> = emptyList()
    var proxies: List<Map<String, Any?>> = emptyList()
    val calls = mutableListOf<Pair<String, List<Any?>>>()
    val sql get() = calls.map { it.first }
    fun dataQueries() = sql.filterNot { it.contains(" LIMIT 0") }
    var queryTimeout = 0
    var afterUpdate: () -> Unit = {}
    private var pendingDisabled: Int? = null
    var commits = 0
    var rollbacks = 0
    var readOnly = false
    var readOffline = false
    var autoCommit = true
    var commitFailure = false
    val connection = proxy(Connection::class.java) { name, args -> when (name) {
      "prepareStatement" -> prepared(args!![0] as String)
      "setAutoCommit" -> { autoCommit = args!![0] as Boolean; null }
      "getAutoCommit" -> autoCommit
      "commit" -> {
        commits++
        pendingDisabled?.let { row["disabled"] = it }
        pendingDisabled = null
        if (commitFailure) throw SQLException("private", "08006")
        null
      }
      "rollback" -> { rollbacks++; pendingDisabled = null; null }
      "setReadOnly" -> { readOnly = args!![0] as Boolean; null }
      "close", "setTransactionIsolation" -> null
      "isClosed" -> false
      else -> null
    } }

    private fun prepared(sql: String): PreparedStatement {
      val bound = linkedMapOf<Int, Any?>()
      return proxy(PreparedStatement::class.java) { name, args -> when (name) {
        "setQueryTimeout" -> { queryTimeout = args!![0] as Int; null }
        "setObject", "setString" -> { bound[args!![0] as Int] = args[1]; null }
        "execute", "executeUpdate", "executeQuery" -> {
          calls += sql to bound.values.toList()
          when (name) {
            "execute" -> error("Non-query attempted by read-only backend")
            "executeUpdate" -> {
              check(!readOnly && !autoCommit && queryTimeout == JdbcPostgresIo.QUERY_TIMEOUT_SECONDS)
              val enable = sql.startsWith("UPDATE emby_server SET disabled = 0")
              val expected = if (enable) 1 else 0
              val loggedOut = (row["auth_token"] as String?).isNullOrEmpty()
              if (row["id"] != bound[1] || row["disabled"] != expected || (enable && loggedOut)) {
                0
              } else {
                pendingDisabled = 1 - expected
                afterUpdate()
                1
              }
            }
            else -> when {
              sql.contains("emby_line") -> results(lineColumns, lines)
              sql.contains("reverse_proxy_server") -> results(listOf("id", "name", "url"), proxies)
              sql.contains("LIMIT 0") -> results(row.keys.toList(), emptyList())
              sql.contains("FROM emby_server") -> {
                val columns = sql.removePrefix("SELECT ").substringBefore(" FROM ").split(", ")
                check(row.keys.containsAll(columns)) { "Server projection contains an absent column" }
                results(columns, listOf(row))
              }
              else -> error("Unexpected query: $sql")
            }
          }
        }
        "close", "cancel" -> null
        else -> null
      } }
    }

    private fun results(columns: List<String>, data: List<Map<String, Any?>>): ResultSet {
      var index = -1
      val metadata = proxy(ResultSetMetaData::class.java) { name, args -> when (name) {
        "getColumnCount" -> columns.size
        "getColumnLabel" -> columns[(args!![0] as Int) - 1]
        else -> null
      } }
      return proxy(ResultSet::class.java) { name, args -> when (name) {
        "next" -> { index++; index < data.size }
        "getMetaData" -> metadata
        "getString" -> (args!![0] as String).let { column ->
          check(column in columns) { "Server column was not projected" }
          data[index][column] as String?
        }
        "getInt" -> data[index][args!![0] as String] as? Int ?: 0
        "getTimestamp" -> data[index][args!![0] as String] as Timestamp?
        "close" -> null
        else -> null
      } }
    }
  }

  companion object {
    val SERVER_COLUMNS = listOf(
      "id", "create_time", "base_url", "username", "password", "server_name", "server_id", "auth_token", "user_id",
      "client", "device", "device_id", "client_version", "user_agent", "order_by", "disabled", "line_id", "icon_url",
      "reverse_proxy_id",
    )

    private fun <T> proxy(type: Class<T>, call: (String, Array<out Any?>?) -> Any?): T = type.cast(
      Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> call(method.name, args) })
  }
}
