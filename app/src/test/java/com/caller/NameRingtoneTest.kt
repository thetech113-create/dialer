package com.caller

import org.junit.Assert.*
import org.junit.Test

class NameRingtoneTest {
    @Test fun onlySavedNamesReplaceRinging() {
        assertEquals("Rahul", ringtoneName(true, " Rahul "))
        assertNull(ringtoneName(false, "Rahul"))
        assertNull(ringtoneName(true, null))
        assertNull(ringtoneName(true, " "))
        assertNull(ringtoneName(true, "+91 9988776655"))
        assertNull(ringtoneName(true, "Unknown"))
    }

    @Test fun melodyRepeatsAfterThreeNames() {
        assertTrue(namePitch(1) > namePitch(0))
        assertTrue(namePitch(2) < namePitch(1))
        assertEquals(namePitch(0), namePitch(3))
        assertTrue(namePause(false) >= 4000L)
        assertTrue(namePause(true) < 250L)
    }

    @Test fun voiceBranchReturnsBeforeOtherSoundsAndResetsOnStop() {
        val dir = java.io.File("src/main/java/com/caller")
        val service = dir.resolve("MyInCallService.kt").readText()
        val ring = service.substringAfter("private fun playIncomingRingtoneIfNeeded(")
        val voice = ring.indexOf("CallerAnnouncementManager.startNameRingtone")
        assertTrue(voice > ring.indexOf("ringerMode != AudioManager.RINGER_MODE_NORMAL"))
        val exit = ring.indexOf("return", voice)
        assertTrue(exit in (voice + 1) until ring.indexOf("CallerAnnouncementManager.announceIncomingCaller"))
        assertTrue(exit < ring.indexOf("startSystemRingtone("))
        assertTrue(ring.substringAfter("private fun stopIncomingRingtone(").contains("nameRingtonePlaying = false"))
        val manager = dir.resolve("CallerAnnouncementManager.kt").readText()
        assertTrue(manager.substringAfter("fun announceIncomingCaller(")
            .substringBefore("val resolvedContactName").contains("isNameRingtoneEnabled(appCtx)"))
    }

    @Test fun refreshingIncomingNotificationCannotSilenceTheVoice() {
        val service = java.io.File("src/main/java/com/caller/MyInCallService.kt").readText()
        assertFalse(service.contains("silenceMainActivityRingtone()"))
        val mute = service.substringAfter("override fun onSilenceRinger()").substringBefore("\n            }")
        assertTrue(mute.contains("markSilenced = true"))
        assertTrue(mute.contains("Intent(\"SILENCE_RINGTONE\")"))
    }

    @Test fun eachNameHasAnInternalMelodyAndAccompaniment() {
        for (note in 0..2) {
            assertTrue(melodyPitch(note, .45) > melodyPitch(note, .05))
            assertTrue(melodyPitch(note, .45) > melodyPitch(note, .95))
        }
        val music = musicalName(ShortArray(16000), 16000, 0)
        assertTrue(music.any { it != 0.toShort() })
        assertTrue(music.all { it.toInt() in -6000..6000 })
        val voice = musicalName(ShortArray(16000) { 16000 }, 16000, 0)
        assertTrue(voice.size > 12000)
        assertArrayEquals(music.copyOf(8000), voice.copyOf(8000))
        assertTrue(voice[13000] > 6000)
        assertFalse(voice.contentEquals(musicalName(ShortArray(16000) { 16000 }, 16000, 1)))
    }

    @Test fun renderedWaveHasCorrectLengthsAndRejectsUnsupportedAudio() {
        val wav = java.nio.ByteBuffer.allocate(32044).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray())
        wav.putShort(20, 1).putShort(22, 1).putInt(24, 16000).putShort(34, 16)
        wav.position(36)
        wav.put("data".toByteArray())
        val mix = renderNameWave(wav.array(), 0)
        val header = java.nio.ByteBuffer.wrap(mix).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(mix.size - 8, header.getInt(4))
        assertEquals(mix.size - 44, header.getInt(40))
        assertTrue(mix.drop(44).any { it.toInt() != 0 })
        wav.putShort(22, 2)
        assertTrue(runCatching { renderNameWave(wav.array(), 0) }.isFailure)
    }

    @Test fun sameContactKeepsTheTuneAndFourSecondsOfMusicSeparateNames() {
        val rate = 16000
        val voice = ShortArray(rate) { 16000 }
        fun render(id: Long) = musicalName(voice, rate, 0, id)
        val first = render(101)
        assertArrayEquals(first, render(101))
        assertFalse(first.contentEquals(render(102)))
        assertTrue(first.size >= 4 * rate)
        val tail = first.takeLast(4 * rate)
        assertTrue(tail.all { it.toInt() in -6000..6000 })
        assertTrue(tail.chunked(rate / 2).all { slot -> slot.any { kotlin.math.abs(it.toInt()) > 500 } })
    }

    @Test fun rhythmFollowsNameDurationAndContact() {
        val rate = 16000
        val short = nameBeat(rate / 2, rate, 101)
        val long = nameBeat(rate * 2, rate, 101)
        assertNotEquals(short, long)
        assertNotEquals(short, nameBeat(rate / 2, rate, 102))
        for (length in listOf(rate / 2, rate * 2, rate * 4)) {
            val beat = nameBeat(length, rate, 101)
            assertTrue(beat in rate * 26 / 100..rate * 40 / 100)
            val voice = ShortArray(length) { 16000 }
            val song = musicalName(voice, rate, 0, 101)
            val backing = musicalName(ShortArray(length), rate, 0, 101)
            assertArrayEquals(backing.copyOf(beat * 2), song.copyOf(beat * 2))
            assertTrue(song[beat * 2 + 100] > 6000)
            assertTrue(song.count { it > 6000 } > length * .7)
            assertTrue(song.takeLast(rate * 4).all { it.toInt() in -6000..6000 })
        }
    }

    @Test fun accentTracksTheLoudestPartOfTheVoice() {
        val voice = ShortArray(16000)
        voice.fill(14000, 9600, 10240)
        assertEquals(9920, nameAccent(voice, 16000))
    }
}
