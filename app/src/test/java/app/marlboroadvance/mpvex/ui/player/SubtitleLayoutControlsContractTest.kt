package app.marlboroadvance.mpvex.ui.player

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleLayoutControlsContractTest {
  private fun source(path: String): String {
    val relativePath = "src/main/java/app/marlboroadvance/mpvex/ui/player/controls/components/$path"
    return sequenceOf(File(relativePath), File("app/$relativePath")).first { it.isFile }.readText()
  }

  @Test
  fun `scale and position appear in the subtitle sheet instead of the theme`() {
    val sheet = source("sheets/SubtitleTracksSheet.kt")
    val theme = source("panels/SubtitleSettingsMiscellaneousCard.kt")

    assertTrue(sheet.contains("beforeTracks = { SubtitleLayoutControls() }"))
    listOf("player_sheets_sub_scale", "player_sheets_sub_position").forEach { label ->
      assertTrue(label, sheet.contains(label))
      assertFalse(label, theme.contains(label))
    }
    assertFalse(theme.contains("preferences.subScale"))
    assertFalse(theme.contains("preferences.subPos"))
  }

  @Test
  fun `subtitle sheet reset changes only the live and saved scale and position`() {
    val resetButton = source("sheets/SubtitleTracksSheet.kt")
      .substringAfter("private fun SubtitleLayoutControls()")
      .substringAfter("TextButton(")
      .substringAfter("onClick = {")
      .substringBefore("},")
      .trimIndent()
      .lines()

    assertEquals(
      listOf(
        "PlayerLib.setPropertyFloat(\"sub-scale\", preferences.subScale.deleteAndGet())",
        "PlayerLib.setPropertyInt(\"sub-pos\", preferences.subPos.deleteAndGet())",
      ),
      resetButton,
    )
  }
}
