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

internal fun namePause(note: Int): Long = if (note % 3 == 2) 1500L else 350L

internal fun melodyPitch(note: Int, progress: Double): Double {
    val rise = ((progress - .1) / .2).coerceIn(0.0, 1.0)
    val fall = ((progress - .58) / .24).coerceIn(0.0, 1.0)
    return .9 + .04 * (note % 3) + .32 * rise - .28 * fall
}

// Render a short ascending/descending phrase over the voice on the same ring stream.
internal fun musicalName(voice: ShortArray, rate: Int, note: Int): ShortArray {
    val tones = when (note % 3) {
        0 -> doubleArrayOf(523.25, 659.25, 783.99)
        1 -> doubleArrayOf(587.33, 783.99, 880.0)
        else -> doubleArrayOf(783.99, 659.25, 523.25)
    }
    val samples = ShortArray((voice.size * 1.15).toInt() + rate / 3)
    var pos = 0.0
    var i = 0
    var end = samples.size
    while (i < end) {
        val index = pos.toInt()
        var sample = 0.0
        if (index < voice.lastIndex) {
            sample = .82 * (voice[index] + (voice[index + 1] - voice[index]) * (pos - index))
            pos += melodyPitch(note, pos / voice.size)
        } else if (end == samples.size) {
            end = minOf(end, i + rate / 4)
        }
        for (n in tones.indices) {
            val t = (i - n * voice.size * .30) / rate
            if (t >= 0) {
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
internal fun renderNameWave(bytes: ByteArray, note: Int): ByteArray {
    val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    require(bytes.size > 44 && String(bytes, 0, 4) == "RIFF" && String(bytes, 36, 4) == "data")
    require(wav.getShort(20).toInt() == 1 && wav.getShort(22).toInt() == 1 && wav.getShort(34).toInt() == 16)
    val rate = wav.getInt(24)
    require(rate in 8000..96000)
    val voice = ShortArray((bytes.size - 44) / 2)
    wav.position(44)
    wav.asShortBuffer().get(voice)
    val mix = musicalName(voice, rate, note)
    val result = ByteBuffer.allocate(44 + mix.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    result.put(bytes, 0, 44)
    result.putInt(4, result.capacity() - 8)
    result.putInt(40, mix.size * 2)
    result.asShortBuffer().put(mix)
    return result.array()
}
