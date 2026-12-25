package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Test

class CallTranscriptTest {
    @Test fun finalTextReplacesDeltasAndCanArriveWithoutThem() {
        val transcript = CallTranscript()
        transcript.update("a", "par", false)
        assertEquals("part", transcript.update("a", "t", false))
        assertEquals("first", transcript.update("a", "first", true))
        assertEquals("first\n\nsecond", transcript.update("b", "second", true))
        assertEquals("first\n\nsecond", transcript.update("b", "second", true))
        assertEquals("x".repeat(2400), transcript.update("c", "x".repeat(2600), true))
    }
}
