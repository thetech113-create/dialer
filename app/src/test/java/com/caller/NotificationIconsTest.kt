package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// The user 2026-12-05: a message notification showed the Phone logo. Every notification used a borrowed Android menu
// picture (android.R.drawable.ic_menu_send, ic_menu_call, ...) as its icon; ColorOS showed the app icon in its place,
// while it shows other apps' own white icons. Each notification now has the app's own white icon.
class NotificationIconsTest {
    private val main = listOf("src/main", "app/src/main").map(::File).first { it.exists() }

    @Test
    fun noNotificationBorrowsASystemIcon() {
        val borrowed = File(main, "java").walk().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                if (line.contains("setSmallIcon(android.R.drawable.")) "${file.name}:${i + 1}" else null
            }
        }.toList()
        assertEquals("notifications with a borrowed system icon", emptyList<String>(), borrowed)
    }

    @Test
    fun messagesCallsAndThePcEachHaveTheirOwnIcon() {
        val code = File(main, "java/com/caller")
        assertTrue(File(code, "SmsDeliverReceiver.kt").readText().contains("setSmallIcon(R.drawable.ic_stat_message)"))
        assertTrue(File(code, "MmsDeliverReceiver.kt").readText().contains("setSmallIcon(R.drawable.ic_stat_message)"))
        assertTrue(File(code, "LinkService.kt").readText().contains("setSmallIcon(R.drawable.ic_stat_pc)"))
        assertTrue(File(code, "MyInCallService.kt").readText().contains("setSmallIcon(R.drawable.ic_stat_call)"))
    }

    @Test
    fun theIconsAreWhiteShapesOnly() {
        listOf("ic_stat_message", "ic_stat_call", "ic_stat_pc").forEach { name ->
            val xml = File(main, "res/drawable/$name.xml").readText()
            val colors = Regex("fillColor=\"([^\"]+)\"").findAll(xml).map { it.groupValues[1] }.toList()
            assertTrue("$name has a shape", colors.isNotEmpty())
            assertTrue("$name is white only: $colors", colors.all { it == "#FFFFFFFF" })
            assertTrue("$name has no gradient", !xml.contains("gradient"))
        }
    }
}
