package com.example.smbtv

import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbnailSeekTest {

    @Test
    fun unknownDurationTriesThirtySeconds() {
        assertEquals(30_000L, thumbnailSeekMs(0L))
    }

    @Test
    fun longVideosSeekThirtySecondsIn() {
        assertEquals(30_000L, thumbnailSeekMs(30_001L))
        assertEquals(30_000L, thumbnailSeekMs(2 * 60 * 60 * 1000L))
    }

    @Test
    fun shortVideosUseTheirMidpoint() {
        assertEquals(5_000L, thumbnailSeekMs(10_000L))
        assertEquals(15_000L, thumbnailSeekMs(30_000L))
    }
}
