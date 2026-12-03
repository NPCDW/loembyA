package app.marlboroadvance.mpvex.domain.emby

import java.net.URLEncoder
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/** One row-scoped identity policy for API, images, subtitles and every media redirect hop. */
object EmbyRequestHeaders {
  private object JsonResponse
  private val identityHeaders = listOf(
    "X-Emby-Token", "X-Emby-Client", "X-Emby-Device-Name", "X-Emby-Device-Id", "X-Emby-Client-Version",
    "X-Emby-Authorization", "X-Emby-Device", // Also strip the obsolete device-name alias from older callers.
  )

  fun headers(server: EmbyServer, url: String, includeReferer: Boolean = true): Map<String, String> {
    val fresh = EmbyHttp.sessionServer(server)
    return if (fresh.isJellyfin) jellyfinHeaders(fresh, url, acceptJson = false)
    else headersForServer(fresh, url, includeReferer)
  }

  fun request(
    server: EmbyServer,
    url: String,
    extraHeaders: Map<String, String> = emptyMap(),
    acceptJson: Boolean = false,
  ): Request.Builder {
    val fresh = EmbyHttp.sessionServer(server)
    fresh.requireSupportedConnection()
    val builder = Request.Builder().url(url).tag(EmbyServer::class.java, fresh)
    if (acceptJson && fresh.isJellyfin) builder.tag(JsonResponse::class.java, JsonResponse)
    extraHeaders.forEach { (name, value) -> builder.header(name, value) }
    return route(builder.build(), fresh).newBuilder()
  }

  /** Run again as a network interceptor: OkHttp redirects can remove or inherit request headers. */
  internal fun route(request: Request, server: EmbyServer): Request {
    val url = request.url.toString()
    val own = EmbyEndpoints.belongsToServer(server, url)
    val builder = request.newBuilder().tag(EmbyServer::class.java, server)
    identityHeaders.forEach(builder::removeHeader)
    builder.removeHeader("User-Agent").removeHeader("Referer")
    if (server.isJellyfin) {
      val acceptJson = request.tag(JsonResponse::class.java) != null
      val login = request.url.encodedPath.endsWith("/Users/AuthenticateByName", ignoreCase = true)
      builder.removeHeader("Authorization")
      if (acceptJson) builder.removeHeader("Accept")
      val target = withoutExternalJellyfinToken(server, request.url)
      if (target != request.url) builder.url(target)
      jellyfinHeaders(server, target.toString(), acceptJson, includeToken = !login).forEach { (name, value) ->
        builder.header(name, value)
      }
      return builder.build()
    }
    headersForServer(server, url, includeReferer = true).forEach { (name, value) -> builder.header(name, value) }
    // Never introduce api_key on header-only requests or change a CDN's own signed query.
    if (own && request.url.queryParameter("api_key") != null) {
      builder.url(request.url.newBuilder().setQueryParameter("api_key", server.apiToken).build())
    }
    return builder.build()
  }

  private val jellyfinTokenParams = setOf("api_key", "apikey", "token", "access_token", "x-emby-token")

  /** Preserve unrelated CDN signatures, but do not forward this row's token in a redirect query. */
  internal fun withoutExternalJellyfinToken(server: EmbyServer, url: HttpUrl): HttpUrl {
    if (server.apiToken.isEmpty() || EmbyEndpoints.belongsToServer(server, url.toString())) return url
    val names = url.queryParameterNames.filter {
      it.lowercase() in jellyfinTokenParams && server.apiToken in url.queryParameterValues(it)
    }
    if (names.isEmpty()) return url
    return url.newBuilder().apply { names.forEach { removeAllQueryParameters(it) } }.build()
  }

  internal fun jellyfinHeaders(
    server: EmbyServer,
    url: String,
    acceptJson: Boolean,
    includeToken: Boolean = true,
  ): Map<String, String> = buildMap {
    put("User-Agent", server.userAgent)
    if (!EmbyEndpoints.belongsToServer(server, url)) return@buildMap
    if (acceptJson) put("Accept", "application/json; profile=\"PascalCase\"")
    put("Authorization", buildString {
      fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
      append("MediaBrowser Client=\"${encode(server.client)}\", Device=\"${encode(server.device)}\", ")
      append("DeviceId=\"${encode(server.deviceId)}\", Version=\"${encode(server.clientVersion)}\"")
      if (includeToken && server.apiToken.isNotEmpty()) append(", Token=\"${encode(server.apiToken)}\"")
    })
  }

  /** Keep the bound Emby identity on CDN redirects too; unrelated local proxies are exempt. */
  private fun headersForServer(server: EmbyServer, url: String, includeReferer: Boolean): Map<String, String> {
    val own = EmbyEndpoints.belongsToServer(server, url)
    val target = url.toHttpUrlOrNull() ?: return emptyMap()
    // A loopback Emby (including a configured reverse proxy) is valid; only unrelated local proxies are exempt.
    if (!own && (target.host.equals("localhost", true) || target.host.endsWith(".localhost", true) ||
        target.host == "::1" || target.host.startsWith("127."))) return emptyMap()
    return buildMap {
      put("User-Agent", server.userAgent)
      put("X-Emby-Token", server.apiToken) // Empty is meaningful, including before authentication.
      put("X-Emby-Client", server.client)
      put("X-Emby-Device-Name", server.device)
      put("X-Emby-Device-Id", server.deviceId)
      put("X-Emby-Client-Version", server.clientVersion)
      put("X-Emby-Authorization", EmbyClient.authorizationHeader(server.authIdentity))
      if (includeReferer) put("Referer", server.hostUrl)
    }
  }
}
