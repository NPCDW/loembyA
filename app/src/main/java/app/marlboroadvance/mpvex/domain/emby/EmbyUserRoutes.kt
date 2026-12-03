package app.marlboroadvance.mpvex.domain.emby

import java.net.URLEncoder

internal data class EmbyUserRoute(val path: String, val query: Map<String, String?> = emptyMap()) {
  fun url(server: EmbyServer): String = urlAt(EmbyEndpoints.apiBaseUrl(server))

  fun originalUrl(server: EmbyServer): String {
    server.requireSupportedConnection()
    return urlAt(embyApiBaseUrl(server.baseUrl))
  }

  private fun urlAt(base: String): String = buildString {
    append(base).append(path)
    query.entries.filter { it.value != null }.takeIf { it.isNotEmpty() }?.let { entries ->
      entries.joinTo(this, separator = "&", prefix = "?") { (key, value) ->
        "$key=${URLEncoder.encode(value!!, "UTF-8")}"
      }
    }
  }
}

/** Jellyfin scopes these routes by query rather than by a /Users/{id} prefix. */
internal object EmbyUserRoutes {
  fun views(server: EmbyServer) = route(server, "/Views", "/UserViews")
  fun resume(server: EmbyServer) = route(server, "/Items/Resume", "/UserItems/Resume")
  fun latest(server: EmbyServer) = route(server, "/Items/Latest", "/Items/Latest")
  fun items(server: EmbyServer) = route(server, "/Items", "/Items")
  fun item(server: EmbyServer, itemId: String) = route(server, "/Items/$itemId", "/Items/${segment(server, itemId)}")

  fun state(server: EmbyServer, itemId: String, endpoint: String) =
    route(server, "/$endpoint/$itemId", "/User$endpoint/${segment(server, itemId)}")

  private fun route(server: EmbyServer, emby: String, jellyfin: String) = if (server.isJellyfin) {
    EmbyUserRoute(jellyfin, mapOf("userId" to server.userId.takeIf { it.isNotEmpty() }))
  } else {
    EmbyUserRoute("/Users/${server.userId}$emby")
  }

  fun segment(server: EmbyServer, value: String): String {
    if (!server.isJellyfin) return value
    require(value.isNotEmpty() && value != "." && value != "..") { "无效的媒体 ID" }
    return URLEncoder.encode(value, "UTF-8").replace("+", "%20")
  }
}
