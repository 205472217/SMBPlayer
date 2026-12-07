package com.example.smbtv

import org.junit.Assert.assertEquals
import org.junit.Test

class NaturalSortTest {

    private fun sorted(vararg names: String) = names.toList().sortedWith(NaturalSort.comparator())

    @Test
    fun numericRunsCompareByValue() {
        assertEquals(
            listOf("episode1.mkv", "episode2.mkv", "episode10.mkv"),
            sorted("episode10.mkv", "episode2.mkv", "episode1.mkv"),
        )
    }

    @Test
    fun leadingZerosAreIgnored() {
        assertEquals(
            listOf("file1", "file2", "file007", "file010"),
            sorted("file010", "file2", "file1", "file007"),
        )
    }

    @Test
    fun caseDifferencesAreIgnored() {
        assertEquals(
            listOf("alpha", "Beta", "gamma"),
            sorted("gamma", "Beta", "alpha"),
        )
    }

    @Test
    fun chineseNamesWithNumbersOrderNumerically() {
        assertEquals(
            listOf("第1集", "第2集", "第10集"),
            sorted("第10集", "第2集", "第1集"),
        )
    }

    @Test
    fun digitsSortBeforeTextWhenSplitsDiffer() {
        assertEquals(listOf("1a", "a1"), sorted("a1", "1a"))
    }
}
