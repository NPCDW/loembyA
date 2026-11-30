package app.marlboroadvance.mpvex.domain.emby

import kotlinx.serialization.Serializable

/** Null follows the applied shared server setting; "no" is an explicit direct connection. */
@Serializable
data class EmbyRouteSelection(val lineId: String? = null, val reverseProxyId: String? = null) {
  companion object { const val NO_REVERSE_PROXY = "no" }
}

data class EmbyRouteOption(val id: String, val name: String, val available: Boolean)

internal data class EmbyReverseProxy(val name: String, val url: String) {
  fun option(id: String): EmbyRouteOption = EmbyRouteOption(id, name, isValidEmbyRouteUrl(url.trim()))

  override fun toString(): String = "EmbyReverseProxy(connection=[redacted])"
}

@ConsistentCopyVisibility
data class EmbyServerRoute internal constructor(
  val baseUrl: String,
  val lineId: String,
  val reverseProxyId: String,
  val reverseProxyUrl: String,
) {
  override fun toString(): String = "EmbyServerRoute(connection=[redacted])"
}

internal fun EmbyServerLine.option(): EmbyRouteOption = EmbyRouteOption(id, name, isValidEmbyRouteUrl(baseUrl))

internal fun EmbyServer.reconcileRoute(
  selection: EmbyRouteSelection,
  proxies: Map<String, EmbyReverseProxy>,
): EmbyRouteSelection = EmbyRouteSelection(
  lineId = selection.lineId?.takeIf { id -> id.isNotBlank() && id != "no" && lines.any { it.id == id } },
  reverseProxyId = selection.reverseProxyId?.takeIf { it == EmbyRouteSelection.NO_REVERSE_PROXY || it in proxies },
)

internal fun EmbyServer.withLocalRoute(
  selection: EmbyRouteSelection,
  proxies: Map<String, EmbyReverseProxy>,
): EmbyServer {
  if (selection == EmbyRouteSelection()) return this
  val proxyId = selection.reverseProxyId
  val proxy = proxies[proxyId]
  return copy(
    lineId = selection.lineId ?: lineId,
    reverseProxyId = proxyId ?: reverseProxyId,
    reverseProxyName = if (proxyId == null) reverseProxyName else proxy?.name.orEmpty(),
    reverseProxyUrl = if (proxyId == null) reverseProxyUrl else proxy?.url.orEmpty(),
    routeSelection = selection,
    sharedRoute = route,
  )
}
