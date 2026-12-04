package com.caller

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// MainActivity sends an intent with no action and no data to Messages. Two of the app's own intents had no action: the PC
// link notification (the user 2026-12-04: it opened a Messages page) and the widget's fallback when it could not call.
class MainActivityIntentsTest {
    @Test
    fun everyIntentToMainActivityNamesWhatToOpen() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val missing = folder.walk().filter { it.extension == "kt" }.flatMap { file ->
            val lines = file.readLines()
            lines.indices.filter { lines[it].contains("Intent(this, MainActivity::class.java)") }
                // MainActivity replacing its own intent after a blocked post-call launch does not open anything.
                .filterNot { lines[it].contains("setIntent(") }
                .filterNot { i -> lines.subList(i, minOf(i + 3, lines.size)).any { it.contains("action = ") || it.contains(".setAction(") } }
                .map { "${file.name}:${it + 1}" }
        }.toList()
        assertTrue("intents to MainActivity without an action (they would open Messages): $missing", missing.isEmpty())
    }

    @Test
    fun theWidgetFallbackOpensTheKeypadWithTheNumber() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val widget = File(folder, "WidgetCallActivity.kt").readText()
        assertTrue(widget.contains("action = Intent.ACTION_DIAL"))
        assertTrue(widget.contains("data = Uri.fromParts(\"tel\", phoneNumber, null)"))
    }
}
