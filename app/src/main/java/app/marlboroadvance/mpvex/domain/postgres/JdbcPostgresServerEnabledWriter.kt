package app.marlboroadvance.mpvex.domain.postgres

import java.sql.Connection
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** The server repository serializes this single-field change with catalog refreshes. */
internal class JdbcPostgresServerEnabledWriter(
  private val storage: PostgresConfigStorage,
  private val factory: PostgresConnectionFactory = PostgresConnectionFactory(),
) {
  private var pendingCommit: CompletableDeferred<Unit>? = null

  private fun checkSource(source: PostgresSourceToken) {
    val current = storage.sourceChanges.value
    val differentKey = current.sourceKey.isNotEmpty() && current.sourceKey != source.sourceKey
    if (current.revision != source.revision || differentKey) {
      throw PostgresException(PostgresFailure.SOURCE_CHANGED)
    }
  }

  /** A timed-out JDBC worker can still be inside commit when the caller starts its readback. */
  suspend fun awaitSettlement() {
    val pending = pendingCommit ?: return
    withTimeoutOrNull(JdbcPostgresIo.TOTAL_TIMEOUT_MS) { pending.await() }
      ?: throw PostgresException(PostgresFailure.COMMIT_UNKNOWN)
    pendingCommit = null
  }

  /** False means the row no longer satisfies the expected state or the shared login requirement. */
  suspend fun setEnabled(source: PostgresSourceToken, remoteId: String, enabled: Boolean): Boolean {
    require(source.sourceKey.isNotBlank() && remoteId.isNotBlank())
    checkSource(source)
    if (pendingCommit != null) throw PostgresException(PostgresFailure.COMMIT_UNKNOWN)
    val config = storage.load() ?: throw PostgresException(PostgresFailure.LOAD)
    if (config.sourceKey() != source.sourceKey) throw PostgresException(PostgresFailure.SOURCE_CHANGED)
    val commitAllowed = AtomicBoolean(true)
    val settled = CompletableDeferred<Unit>()
    val committed = try {
      JdbcPostgresIo.run { control ->
        checkSource(source)
        factory.openServerEnabled(config).use { connection ->
          control.connection.set(connection)
          control.checkCancelled()
          connection.autoCommit = false
          connection.isReadOnly = false
          connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
          try {
            checkSource(source)
            val sql = if (enabled) ENABLE_SQL else DISABLE_SQL
            val affected = connection.prepareStatement(sql).use { statement ->
              control.statement.set(statement)
              statement.queryTimeout = JdbcPostgresIo.QUERY_TIMEOUT_SECONDS
              statement.setString(1, remoteId)
              statement.executeUpdate()
            }
            control.statement.set(null)
            if (affected != 1) {
              connection.rollback()
              return@use false
            }
            control.checkCancelled()
            checkSource(source)
            if (!commitAllowed.compareAndSet(true, false)) throw CancellationException()
            try {
              connection.commit()
            } finally {
              settled.complete(Unit)
            }
            true
          } catch (error: Throwable) {
            if (!settled.isCompleted) runCatching { connection.rollback() }
            throw error
          }
        }
      }
    } catch (error: Exception) {
      // Either prevent a late commit or wait for the one already dispatched before reconciling by SELECT.
      if (commitAllowed.getAndSet(false)) throw error
      pendingCommit = settled
      throw PostgresException(PostgresFailure.COMMIT_UNKNOWN)
    }
    checkSource(source)
    return committed
  }

  private companion object {
    const val ENABLE_SQL = "UPDATE emby_server SET disabled = 0 WHERE id = ? AND disabled = 1 AND auth_token <> ''"
    const val DISABLE_SQL = "UPDATE emby_server SET disabled = 1 WHERE id = ? AND disabled = 0"
  }
}
