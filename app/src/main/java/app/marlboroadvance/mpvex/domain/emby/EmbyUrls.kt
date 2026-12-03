package app.marlboroadvance.mpvex.domain.emby

import java.net.URI
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A typed reverse-prefix selection. An invalid selected row is blocked, never a direct-route fallback. */
class ReverseProxyRoute private constructor(
  val state: State,
  private val selection: String,
  private val prefix: String?,
) {
  enum class State { DIRECT, REVERSE, BLOCKED }

  /** Opaque process/cache identity; neither endpoints nor row identifiers are rendered. */
  val fingerprint: String = MessageDigest.getInstance("SHA-256")
    .digest(listOf(state.name, selection, prefix.orEmpty()).joinToString("") { "${it.length}:$it" }
      .toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

  fun resolveUrl(targetUrl: String): String {
    check(state != State.BLOCKED) { "Reverse route unavailable" }
    require(validHttpTarget(targetUrl)) { "Unsupported network target" }
    return applyReverseProxyUrl(targetUrl, prefix)
  }

  /** Resolve relative locations against the original target, then route exactly once (including other origins). */
  fun resolveRedirect(requestUrl: String, location: String): String {
    check(state != State.BLOCKED) { "Reverse route unavailable" }
    if (prefix != null && reverseTarget(location, prefix) != null) return resolveUrl(location)
    val original = prefix?.let { reverseTarget(requestUrl, it) } ?: requestUrl
    require(validHttpTarget(original)) { "Unsupported network target" }
    val target = try {
      when {
        location.isEmpty() -> original
        location.startsWith('?') -> original.substringBefore('#').substringBefore('?') + location
        location.startsWith('#') -> original.substringBefore('#') + location
        else -> URI(original).resolve(location).toString()
      }
    } catch (_: Exception) {
      throw IllegalArgumentException("Unsupported redirect target")
    }
    return resolveUrl(target)
  }

  override fun toString(): String = "ReverseProxyRoute(state=$state, selection=[redacted], endpoint=[redacted])"

  companion object {
    val DIRECT: ReverseProxyRoute = ReverseProxyRoute(State.DIRECT, "no", null)

    internal fun selected(id: String?, url: String?): ReverseProxyRoute {
      if (id.isNullOrEmpty() || id == "no") return DIRECT
      val prefix = url?.trim()?.takeIf {
        validHttpTarget(it) && URI(it).rawQuery == null && URI(it).rawFragment == null
      }?.let {
        runCatching { normalizeReverseProxyUrl(it) }.getOrNull()
      }
      return ReverseProxyRoute(if (prefix == null) State.BLOCKED else State.REVERSE, id, prefix)
    }
  }
}

private const val MAX_URL_LENGTH = 8192

private fun validHttpTarget(value: String): Boolean = value.length <= MAX_URL_LENGTH && runCatching {
  val uri = URI(value)
  uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank() &&
    uri.rawUserInfo == null && uri.port in -1..65535 && uri.port != 0
}.getOrDefault(false)

internal fun isValidEmbyRouteUrl(value: String): Boolean = validHttpTarget(value) && URI(value).let {
  it.rawQuery == null && it.rawFragment == null && runCatching { EmbyEndpoint.fromUrl(value) }.isSuccess
}

/** Match normalized authorities too: OkHttp canonicalizes case/default ports between requests and responses. */
internal fun reverseTarget(value: String, prefix: String): String? {
  if (value.startsWith(prefix)) return value.removePrefix(prefix)
  val configured = prefix.toHttpUrlOrNull() ?: return null
  val target = value.toHttpUrlOrNull() ?: return null
  if (configured.scheme != target.scheme || configured.host != target.host || configured.port != target.port) return null
  val pathPrefix = configured.encodedPath
  if (!target.encodedPath.startsWith(pathPrefix)) return null
  val uri = runCatching { URI(value) }.getOrNull() ?: return null
  val path = uri.rawPath?.takeIf { it.startsWith(pathPrefix) } ?: return null
  return path.removePrefix(pathPrefix) + (uri.rawQuery?.let { "?$it" } ?: "") +
    (uri.rawFragment?.let { "#$it" } ?: "")
}

/** Latest loemby apply_reverse_proxy_url: preserve raw encoding and never duplicate an existing prefix. */
internal fun applyReverseProxyUrl(targetUrl: String, reverseProxyUrl: String?): String {
  val prefix = reverseProxyUrl?.trim()?.takeIf { it.isNotEmpty() }?.let {
    if (it.endsWith('/')) it else "$it/"
  } ?: return targetUrl
  if (reverseTarget(targetUrl, prefix) != null || !validHttpTarget(targetUrl)) return targetUrl
  return prefix + targetUrl
}

/** Immutable URL value. No persisted alternate endpoints, network probes or automatic switching. */
data class EmbyEndpoint(
  val host: String,
  val port: Int,
  val useHttps: Boolean,
  val configuredBaseUrl: String = "",
) {
  val baseUrl: String
    get() = configuredBaseUrl.ifBlank {
      val authority = if (':' in host && !host.startsWith('[')) "[$host]" else host
      "${if (useHttps) "https" else "http"}://$authority:$port"
    }.trimEnd('/')
  val apiBaseUrl: String get() = embyApiBaseUrl(baseUrl)

  companion object {
    fun fromUrl(url: String): EmbyEndpoint {
      val parsed = url.toHttpUrlOrNull() ?: throw EmbyApiException(0, "服务器地址无效")
      if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.query != null || parsed.fragment != null) {
        throw EmbyApiException(0, "服务器地址无效")
      }
      return EmbyEndpoint(parsed.host, parsed.port, parsed.isHttps, url.trimEnd('/'))
    }
  }
}

/** The saved path is the full API prefix, including an empty path for a root deployment. */
internal fun embyApiBaseUrl(baseUrl: String): String = EmbyEndpoint.fromUrl(baseUrl).baseUrl

/** Matches loemby's normalize_url: trim and append one slash only if missing. */
internal fun normalizeReverseProxyUrl(value: String): String {
  val url = value.trim()
  EmbyEndpoint.fromUrl(url)
  return if (url.endsWith('/')) url else "$url/"
}

fun EmbyServer.requireSupportedConnection() {
  connectionError?.let { throw EmbyApiException(0, it) }
}

fun EmbyServer.primaryEndpoint(): EmbyEndpoint {
  requireSupportedConnection()
  return EmbyEndpoint.fromUrl(effectiveBaseUrl)
}

/** Pure URL helpers using the effective connection published by the server repository. */
object EmbyEndpoints {
  fun apiBaseUrl(server: EmbyServer): String {
    server.requireSupportedConnection()
    return reverse(server, embyApiBaseUrl(server.baseUrl))
  }

  private fun reversePrefix(server: EmbyServer): String? =
    if (server.reverseProxyId.isNotEmpty() && server.reverseProxyId != "no") {
      normalizeReverseProxyUrl(server.reverseProxyUrl)
    } else null

  private fun reverse(server: EmbyServer, original: String): String = reversePrefix(server).orEmpty() + original

  /** Remove only the selected reverse prefix around this server's own URL, preserving its raw path and query. */
  internal fun originalUrl(server: EmbyServer, url: String): String {
    val prefix = runCatching { reversePrefix(server) }.getOrNull() ?: return url
    if (!validHttpTarget(url)) return url
    val target = reverseTarget(url, prefix) ?: return url
    return if (validHttpTarget(target) && sameOrigin(server, target)) target else url
  }

  /** PlaybackInfo cannot opt the player into authenticated requests to a different origin. */
  internal fun resolveDirectStreamUrl(server: EmbyServer, url: String): String? {
    val reference = runCatching { URI(url) }.getOrNull() ?: return null
    if (reference.rawPath.isNullOrBlank()) return null
    val absolute = when {
      reference.isAbsolute -> url
      url.startsWith("//") -> "${URI(server.baseUrl).scheme}:$url"
      else -> null
    }
    if (absolute != null && (!validHttpTarget(absolute) || !belongsToServer(server, absolute))) return null
    return resolve(server, url)
  }

  /** Relative API paths and same-origin absolute URLs are routed; external CDN URLs stay untouched. */
  fun resolve(server: EmbyServer, url: String): String {
    server.requireSupportedConnection()
    if (isReverseUrl(server, url)) return url
    val absolute = url.toHttpUrlOrNull()
    val origin = server.baseUrl.toHttpUrlOrNull() ?: throw EmbyApiException(0, "服务器地址无效")
    val relative = if (absolute != null) {
      if (absolute.scheme != origin.scheme || absolute.host != origin.host || absolute.port != origin.port) return url
      absolute.encodedPath + (absolute.encodedQuery?.let { "?$it" } ?: "") + (absolute.encodedFragment?.let { "#$it" } ?: "")
    } else if (url.startsWith("//")) {
      return resolve(server, "${origin.scheme}:$url")
    } else url
    val base = embyApiBaseUrl(server.baseUrl)
    val prefix = base.toHttpUrlOrNull()!!.encodedPath.trimEnd('/')
    val path = "/" + relative.trimStart('/')
    val pathOnly = path.substringBefore('?').substringBefore('#')
    val original = if (prefix.isEmpty() || hasPathPrefix(pathOnly, prefix)) {
      server.hostUrl + path
    } else base + if (!server.isJellyfin && path.startsWith("/emby/", true)) path.substring(5) else path
    return reverse(server, original)
  }

  /** Rewrite only redirects back to this row's API; CDN and directory-relative locations keep HTTP semantics. */
  internal fun resolveRedirect(server: EmbyServer, requestUrl: String, location: String): String {
    val request = requestUrl.toHttpUrlOrNull() ?: return location
    val target = request.resolve(location) ?: return location
    if (isReverseUrl(server, target.toString())) return location
    val rootRelative = location.startsWith('/') && !location.startsWith("//")
    val absolute = location.toHttpUrlOrNull() != null || location.startsWith("//")
    if (!rootRelative && !absolute) return location
    if (rootRelative) {
      if (!belongsToServer(server, requestUrl) ||
        (!isReverseUrl(server, requestUrl) && !isApiPath(server, request.encodedPath))) return location
    } else if (!belongsToServer(server, target.toString())) return location
    if (!isApiPath(server, target.encodedPath)) return location
    val path = target.encodedPath + (target.encodedQuery?.let { "?$it" } ?: "") +
      (target.encodedFragment?.let { "#$it" } ?: "")
    return resolve(server, if (rootRelative) path else target.toString())
  }

  private fun isApiPath(server: EmbyServer, path: String): Boolean {
    val prefix = embyApiBaseUrl(server.baseUrl).toHttpUrlOrNull()!!.encodedPath.trimEnd('/')
    if (hasPathPrefix(path, prefix)) return true
    val pathWithoutSlash = path.lowercase().removePrefix("/")
    val endpoint = (if (server.isJellyfin) pathWithoutSlash else pathWithoutSlash.removePrefix("emby/"))
      .substringBefore('/')
    return endpoint in API_ROOTS || (server.isJellyfin && endpoint in JELLYFIN_API_ROOTS)
  }

  private val JELLYFIN_API_ROOTS = setOf("userviews", "useritems", "userfavoriteitems", "userplayeditems")
  private val API_ROOTS = setOf("items", "videos", "audio", "users", "sessions", "system", "persons",
    "shows", "movies", "genres", "studios", "artists", "musicgenres", "years", "search", "collections",
    "displaypreferences", "scheduledtasks", "notifications", "branding", "plugins")

  private fun hasPathPrefix(path: String, prefix: String): Boolean =
    prefix.isNotEmpty() && (path == prefix || path.startsWith("$prefix/"))

  private fun isReverseUrl(server: EmbyServer, url: String): Boolean = originalUrl(server, url) != url

  /** Whether it is safe to attach this server's API token to a URL (never to an external CDN). */
  fun belongsToServer(server: EmbyServer, url: String): Boolean =
    isReverseUrl(server, url) || sameOrigin(server, url)

  private fun sameOrigin(server: EmbyServer, url: String): Boolean {
    val original = server.baseUrl.toHttpUrlOrNull() ?: return false
    val target = url.toHttpUrlOrNull() ?: return false
    return original.scheme == target.scheme && original.host == target.host && original.port == target.port
  }

  fun hostUrl(server: EmbyServer): String {
    server.requireSupportedConnection()
    return reverse(server, server.hostUrl)
  }
}
