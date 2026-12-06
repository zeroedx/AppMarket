package com.app.market.data.download

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadRangeTest {
    @Test
    fun partialResponseMustMatchTheOffsetAndCoverTheRemainder() {
        assertEquals(100L, partialDownloadEnd("bytes 10-99/100", 10, 100))
        assertNull(partialDownloadEnd("bytes 9-98/100", 10, 100))
        assertNull(partialDownloadEnd("bytes 10-99/110", 10, 100))
        assertNull(partialDownloadEnd("bytes 10-99/*", 10, 110))
        assertNull(partialDownloadEnd(null, 10, 100))
    }

    @Test
    fun unsatisfiedRangeConfirmsCompletionOnlyWhenTotalMatchesLocalBytes() {
        assertTrue(completeUnsatisfiedRange("bytes */100", 100))
        assertFalse(completeUnsatisfiedRange("bytes */90", 100))
        assertFalse(completeUnsatisfiedRange(null, 100))
    }
}
