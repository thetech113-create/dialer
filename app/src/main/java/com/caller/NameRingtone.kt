package com.caller

internal fun ringtoneName(enabled: Boolean, savedName: String?): String? =
    savedName?.trim()?.takeIf { enabled && it.any(Char::isLetter) && !it.equals("Unknown", true) }

internal fun namePitch(note: Int): Float = when (note % 3) {
    0 -> 1f
    1 -> 1.19f
    else -> 1.06f
}

internal fun namePause(note: Int): Long = if (note % 3 == 2) 1500L else 350L
