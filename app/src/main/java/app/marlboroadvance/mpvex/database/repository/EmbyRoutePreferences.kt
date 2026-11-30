package app.marlboroadvance.mpvex.database.repository

import android.content.Context
import app.marlboroadvance.mpvex.domain.emby.EmbyRouteSelection
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Only source fingerprints, server UUIDs and route IDs are stored on this device. */
internal interface EmbyRoutePreferences {
  fun read(sourceKey: String): Map<String, EmbyRouteSelection>
  fun save(sourceKey: String, selections: Map<String, EmbyRouteSelection>)
}

internal class AndroidEmbyRoutePreferences(context: Context) : EmbyRoutePreferences {
  private val preferences by lazy {
    context.getSharedPreferences("emby-local-routes", Context.MODE_PRIVATE)
  }

  override fun read(sourceKey: String): Map<String, EmbyRouteSelection> = try {
    preferences.getString(sourceKey, null)?.let { Json.decodeFromString<Map<String, EmbyRouteSelection>>(it) }.orEmpty()
  } catch (_: SerializationException) {
    emptyMap()
  }

  override fun save(sourceKey: String, selections: Map<String, EmbyRouteSelection>) {
    val editor = preferences.edit()
    if (selections.isEmpty()) editor.remove(sourceKey) else editor.putString(sourceKey, Json.encodeToString(selections))
    editor.apply()
  }
}

internal class InMemoryEmbyRoutePreferences : EmbyRoutePreferences {
  private val selections = mutableMapOf<String, Map<String, EmbyRouteSelection>>()
  override fun read(sourceKey: String): Map<String, EmbyRouteSelection> = selections[sourceKey].orEmpty()
  override fun save(sourceKey: String, selections: Map<String, EmbyRouteSelection>) {
    this.selections[sourceKey] = selections
  }
}
