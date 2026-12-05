package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// The user 2026-12-05: change every notification channel (the phone kept old icons for the old channels). Every channel
// has a new id that replaces exactly one old one, and every channel is made through createReplacingChannel.
class NotificationChannelsTest {
    private val code = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
    private val sources = code.walk().filter { it.extension == "kt" }.toList()

    @Test
    fun everyNewChannelReplacesADifferentOldOne() {
        val replaces = NotificationChannelIds.REPLACES
        assertEquals("all 11 channels", 11, replaces.size)
        assertEquals("old ids are distinct", replaces.size, replaces.values.toSet().size)
        assertTrue("no new id is an old id", replaces.keys.none { it in replaces.values })
    }

    @Test
    fun everyChannelIsMadeThroughTheReplacingHelper() {
        val direct = sources.filter { it.name != "NotificationChannelIds.kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                if (Regex("""createNotificationChannel\((?!context\))""").containsMatchIn(line) && !line.contains("fun createNotificationChannel"))
                    "${file.name}:${i + 1}" else null
            }
        }
        assertEquals("channels made without moving the old one", emptyList<String>(), direct)
    }

    @Test
    fun noOldChannelIdIsStillUsed() {
        val used = sources.filter { it.name != "NotificationChannelIds.kt" }.flatMap { file ->
            val text = file.readText()
            NotificationChannelIds.REPLACES.values.filter { text.contains("\"$it\"") }.map { "${file.name}: $it" }
        }
        assertEquals("old channel ids still in the code", emptyList<String>(), used)
    }
}
