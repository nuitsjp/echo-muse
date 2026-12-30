package jp.nuits.echomuse.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallLimitTest {
    @Test fun acceptsWholeMinutesIncludingBothLimits() {
        for (minutes in 1..60) assertEquals(minutes, parseCallLimitMinutes(minutes.toString()))
    }

    @Test fun rejectsEmptyFractionalAndOutOfRangeValues() {
        for (text in listOf("", "0", "-1", "1.5", "61", "600", "9999999999")) {
            assertNull(text, parseCallLimitMinutes(text))
        }
    }
}
