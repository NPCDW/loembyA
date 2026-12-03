package app.marlboroadvance.mpvex.domain.emby

import okhttp3.RequestBody
import okio.BufferedSink

/** Disallow OkHttp follow-ups that would send a write again, e.g. 503 with Retry-After: 0. */
internal fun RequestBody.singleUse(): RequestBody = object : RequestBody() {
  override fun contentType() = this@singleUse.contentType()
  override fun contentLength() = this@singleUse.contentLength()
  override fun isOneShot() = true
  override fun writeTo(sink: BufferedSink) = this@singleUse.writeTo(sink)
}
