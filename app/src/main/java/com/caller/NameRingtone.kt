package com.caller

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.exp

internal fun ringtoneName(enabled: Boolean, savedName: String?): String? =
    savedName?.trim()?.takeIf { enabled && it.any(Char::isLetter) && !it.equals("Unknown", true) }

internal fun namePitch(note: Int): Float = when (note % 3) {
    0 -> 1f
    1 -> 1.19f
    else -> 1.06f
}

internal fun namePause(musicPlayed: Boolean): Long = if (musicPlayed) 100L else 4000L

internal fun melodyPitch(note: Int, progress: Double): Double {
    val rise = ((progress - .1) / .2).coerceIn(0.0, 1.0)
    val fall = ((progress - .58) / .24).coerceIn(0.0, 1.0)
    return .9 + .04 * (note % 3) + .32 * rise - .28 * fall
}

// Two pulses introduce the voice. Let longer names breathe and keep the tempo stable per caller.
internal fun nameBeat(length: Int, rate: Int, seed: Long): Int {
    val durationMs = length * 1000L / rate
    val pulseMs = 275 + (durationMs / 24).coerceAtMost(80) + Math.floorMod(seed, 5L) * 9
    return (pulseMs * rate / 1000).toInt()
}

// Use the strongest 40 ms of the actual voice as an accent, without guessing syllables from spelling.
internal fun nameAccent(voice: ShortArray, rate: Int): Int {
    val window = rate / 25
    var strongest = 0L
    var accent = voice.size / 2
    for (start in voice.indices step window) {
        var energy = 0L
        for (i in start until minOf(start + window, voice.size)) {
            energy += voice[i].toLong() * voice[i]
        }
        if (energy > strongest) {
            strongest = energy
            accent = start + window / 2
        }
    }
    return minOf(accent, voice.size)
}

internal fun musicalName(voice: ShortArray, rate: Int, note: Int, melodySeed: Long = 0L): ShortArray {
    val scale = doubleArrayOf(392.0, 440.0, 523.25, 587.33, 659.25, 783.99, 880.0, 1046.5)
    val random = java.util.Random(melodySeed)
    val root = random.nextInt(4)
    val motif = intArrayOf(root, root + 2, root + 3 + random.nextInt(2), root + 1)
    val rhythm = when (Math.floorMod(melodySeed, 3L)) {
        0L -> intArrayOf(0, 2, 3, 5, 6)
        1L -> intArrayOf(0, 1, 3, 4, 6)
        else -> intArrayOf(0, 2, 4, 5, 7)
    }
    val beat = nameBeat(voice.size, rate, melodySeed)
    val intro = 2 * beat
    val accent = nameAccent(voice, rate)
    val samples = ShortArray(intro + (voice.size * 1.15).toInt() + 4 * rate + 2 * beat)
    var pos = 0.0
    var i = intro
    var accentAt = intro
    while (pos < voice.lastIndex) {
        val index = pos.toInt()
        if (pos <= accent) accentAt = i
        val value = voice[index] + (voice[index + 1] - voice[index]) * (pos - index)
        samples[i++] = (.80 * value).toInt().toShort()
        pos += melodyPitch(note, pos / voice.size)
    }
    val voiceEnd = i
    val answer = ((voiceEnd + beat - 1) / beat) * beat
    val end = answer + (4 * rate + beat - 1) / beat * beat

    // A plucked note with a short, falling drum tone on accented beats.
    fun strike(start: Int, key: Int, strong: Boolean, gain: Double) {
        val hz = scale[key]
        for (j in 0 until minOf(beat * 2, end - start)) {
            val t = j.toDouble() / rate
            val phase = 2 * PI * hz * t
            val pluck = 2400 * exp(-7 * t) * (sin(phase) + .18 * sin(phase * 2))
            val drum = if (strong) 1750 * exp(-18 * t) * sin(2 * PI * (155 * t + 2 * (1 - exp(-48 * t)))) else 0.0
            val fade = minOf(1.0, t * 200, minOf(end - start - j, beat * 2 - j) * 60.0 / rate)
            val limit = if (start + j in intro until voiceEnd) 32767 else 5900
            samples[start + j] = (samples[start + j] + gain * fade * (pluck + drum))
                .toInt().coerceIn(-limit, limit).toShort()
        }
    }
    strike(0, motif[0], true, 1.0)
    strike(beat, motif[1], false, 1.0)
    strike(accentAt, motif[2], true, .6)
    for (start in intro until voiceEnd step beat) {
        if (kotlin.math.abs(start - accentAt) > beat / 3) strike(start, root, true, .32)
    }
    // Answer the opening figure, then resolve back to the contact's root.
    var bar = answer
    while (bar < end) {
        for ((k, step) in rhythm.withIndex()) {
            val start = bar + step * beat / 2
            if (start >= end) break
            val key = if (start + beat >= end) root else motif[(k + note % 3) % motif.size]
            strike(start, key, step % 4 == 0, 1.0)
        }
        bar += 4 * beat
    }
    return samples.copyOf(end)
}

// Android TTS writes a standard 44-byte header for mono PCM16. Other formats use direct speech.
internal fun renderNameWave(bytes: ByteArray, note: Int, melodySeed: Long = 0L): ByteArray {
    val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    require(bytes.size > 44 && String(bytes, 0, 4) == "RIFF" && String(bytes, 36, 4) == "data")
    require(wav.getShort(20).toInt() == 1 && wav.getShort(22).toInt() == 1 && wav.getShort(34).toInt() == 16)
    val rate = wav.getInt(24)
    require(rate in 8000..96000)
    val voice = ShortArray((bytes.size - 44) / 2)
    wav.position(44)
    wav.asShortBuffer().get(voice)
    // Trim engine padding so the first audible consonant lands on the beat.
    val first = voice.indexOfFirst { kotlin.math.abs(it.toInt()) > 96 }
    val last = voice.indexOfLast { kotlin.math.abs(it.toInt()) > 96 }
    val trimmed = if (first < 0) voice else voice.copyOfRange(
        maxOf(0, first - rate / 50), minOf(voice.size, last + rate / 25)
    )
    val mix = musicalName(trimmed, rate, note, melodySeed)
    val result = ByteBuffer.allocate(44 + mix.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    result.put(bytes, 0, 44)
    result.putInt(4, result.capacity() - 8)
    result.putInt(40, mix.size * 2)
    result.asShortBuffer().put(mix)
    return result.array()
}
