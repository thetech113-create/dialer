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

// Keep a recognizable pentatonic motif across repeats and calls, even after a contact rename.
internal fun musicalName(voice: ShortArray, rate: Int, note: Int, melodySeed: Long = 0L): ShortArray {
    val scale = doubleArrayOf(392.0, 440.0, 523.25, 587.33, 659.25, 783.99, 880.0, 1046.5)
    val random = java.util.Random(melodySeed)
    var key = random.nextInt(scale.size)
    val tones = DoubleArray(11) {
        key = (key + 1 + random.nextInt(scale.size - 1)) % scale.size
        scale[key]
    }
    tones[10] = tones[0]
    val intro = rate / 2
    val samples = ShortArray(intro + (voice.size * 1.15).toInt() + 4 * rate)
    var pos = 0.0
    var i = 0
    var voiceEnd = -1
    var end = samples.size
    while (i < end) {
        val index = pos.toInt()
        var sample = 0.0
        if (i >= intro && index < voice.lastIndex) {
            sample = .82 * (voice[index] + (voice[index + 1] - voice[index]) * (pos - index))
            pos += melodyPitch(note, pos / voice.size)
        } else if (i >= intro && voiceEnd < 0) {
            voiceEnd = i
            end = i + 4 * rate
        }
        val beat = if (voiceEnd < 0) 0 else 3 + (i - voiceEnd) * 2 / rate
        for (n in maxOf(0, beat - 2)..maxOf(2, beat)) {
            val start = when (n) {
                0 -> 0.0
                1 -> intro.toDouble()
                2 -> intro + voice.size * .45
                else -> voiceEnd + (n - 3) * rate / 2.0
            }
            val t = (i - start) / rate
            if (t >= 0 && t < 1.5) {
                val phase = 2 * PI * tones[n] * t
                sample += 3200 * minOf(1.0, t * 120) * exp(-5 * t) *
                    (sin(phase) + .16 * sin(phase * 2))
            }
        }
        samples[i] = (sample * minOf(1.0, (end - i) * 80.0 / rate))
            .toInt().coerceIn(-32768, 32767).toShort()
        i++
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
    val mix = musicalName(voice, rate, note, melodySeed)
    val result = ByteBuffer.allocate(44 + mix.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    result.put(bytes, 0, 44)
    result.putInt(4, result.capacity() - 8)
    result.putInt(40, mix.size * 2)
    result.asShortBuffer().put(mix)
    return result.array()
}
