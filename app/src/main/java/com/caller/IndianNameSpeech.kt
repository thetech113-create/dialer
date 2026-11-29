package com.caller

/*
 * The English (India) voice reads a name with English spelling rules: "Hamsa" comes out as "Hyamsa". Contacts stay
 * saved as they are; only the text handed to the voice is respelled so that it says Indian sounds:
 * - a short "a" before two consonants, then a vowel ("Ham-sa", "San-deep", "Am-ma") is said like the "u" in "hum";
 * - a final "a" after a consonant ("Hamsa", "Rekha") is long: "aa";
 * - a first "s" before "e"/"a" and then "sh" is the same "sh" sound written "s" (Seshu, Sashi): "Sheshu".
 * Not touched: "aa"/"ai"/"au", an "a" before "r" (Karthik, Parvathi keep their long "aa"), clusters at the end of a word
 * (Anand, Bank), and any word with a digit or a non-Latin letter.
 */

private const val VOWELS = "aeiou"
private val DIGRAPHS = setOf("kh", "gh", "ch", "jh", "th", "dh", "ph", "bh", "sh")

private fun isConsonant(c: Char) = c in 'a'..'z' && c !in VOWELS

/** Number of consonant sounds starting at [from], and whether a vowel follows them (false: the word ends). */
private fun consonantRun(word: String, from: Int): Pair<Int, Boolean> {
    var i = from
    var sounds = 0
    while (i < word.length && isConsonant(word[i])) {
        i += if (i + 1 < word.length && word.substring(i, i + 2) in DIGRAPHS) 2 else 1
        sounds++
    }
    return sounds to (i < word.length)
}

private fun respellWord(word: String): String {
    if (word.length < 3 || !word.all { it in 'a'..'z' || it in 'A'..'Z' }) return word
    val lower = word.lowercase()
    val out = StringBuilder()
    for (i in lower.indices) {
        val c = lower[i]
        val prev = lower.getOrNull(i - 1)
        val next = lower.getOrNull(i + 1)
        if (c == 'a' && prev != 'a' && next != null && next != 'a' && next != 'r' && isConsonant(next)) {
            val (sounds, vowelFollows) = consonantRun(lower, i + 1)
            if (sounds >= 2 && vowelFollows) {
                out.append('u')
                continue
            }
        }
        out.append(c)
    }
    if (lower.last() == 'a' && isConsonant(lower[lower.length - 2])) out.append('a')
    if (lower[0] == 's' && lower[1] != 'h' && (lower[1] == 'e' || lower[1] == 'a') && lower.startsWith("sh", 2)) {
        out.insert(1, 'h')
    }
    return out.toString().replaceFirstChar { it.uppercase() }
}

/** [name] respelled word by word so the English voice says it the Indian way (see above). */
fun indianNameForEnglishVoice(name: String): String =
    name.split(' ').joinToString(" ") { respellWord(it) }
