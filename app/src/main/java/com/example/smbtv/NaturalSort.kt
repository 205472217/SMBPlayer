package com.example.smbtv

import java.text.Collator
import java.util.Locale

/**
 * Windows Explorer-style ordering for names such as "Episode 2" vs "Episode 10": runs of digits
 * compare by numeric value (leading zeros ignored) and everything else uses the device locale's
 * collation, so Chinese names fall back to pinyin order. Case differences are ignored (SECONDARY).
 */
object NaturalSort {

    /** A comparator that reuses one [Collator] for every comparison in a single sort. */
    fun comparator(): Comparator<String> {
        val collator = collator()
        return Comparator { a, b -> compare(a, b, collator) }
    }

    fun compare(a: String, b: String): Int = compare(a, b, collator())

    private fun collator(): Collator = Collator.getInstance(Locale.getDefault()).apply {
        strength = Collator.SECONDARY
    }

    private fun compare(a: String, b: String, collator: Collator): Int {
        val left = tokens(a)
        val right = tokens(b)
        val shared = minOf(left.size, right.size)
        for (i in 0 until shared) {
            val result = compareToken(left[i], right[i], collator)
            if (result != 0) return result
        }
        return left.size - right.size
    }

    private fun compareToken(a: Token, b: Token, collator: Collator): Int = when {
        a is Token.Number && b is Token.Number -> compareNumbers(a.value, b.value)
        a is Token.Text && b is Token.Text -> collator.compare(a.value, b.value)
        // Digits sort before letters when the two names split differently ("1a" vs "a1").
        a is Token.Number -> -1
        else -> 1
    }

    /** Compares digit runs by value so "2" precedes "10"; equal values compare as equal. */
    private fun compareNumbers(a: String, b: String): Int {
        val ai = a.indexOfFirst { it != '0' }.let { if (it < 0) a.lastIndex else it }
        val bi = b.indexOfFirst { it != '0' }.let { if (it < 0) b.lastIndex else it }
        val aLen = a.length - ai
        val bLen = b.length - bi
        if (aLen != bLen) return aLen - bLen
        for (k in 0 until aLen) {
            val diff = a[ai + k] - b[bi + k]
            if (diff != 0) return diff
        }
        return 0
    }

    private fun tokens(s: String): List<Token> {
        if (s.isEmpty()) return emptyList()
        val out = ArrayList<Token>(4)
        var start = 0
        var digits = s[0].isDigit()
        for (i in 1..s.length) {
            if (i == s.length || s[i].isDigit() != digits) {
                val part = s.substring(start, i)
                out += if (digits) Token.Number(part) else Token.Text(part)
                if (i < s.length) {
                    start = i
                    digits = s[i].isDigit()
                }
            }
        }
        return out
    }

    private sealed interface Token {
        class Text(val value: String) : Token
        class Number(val value: String) : Token
    }
}
