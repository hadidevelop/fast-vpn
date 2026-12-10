package com.fastvpn.app

import com.fastvpn.app.ui.Format
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class FormatDigitsTest {
    @Test
    fun persianDigitsInPersian() {
        assertEquals("\u06F1\u06F2\u06F3 ms", Format.digits("123", Locale.forLanguageTag("fa")) + " ms")
        assertEquals("\u06F1\u066B\u06F5 MB/s", Format.digits("1.5 MB/s", Locale.forLanguageTag("fa")))
    }

    @Test
    fun latinDigitsElsewhere() {
        assertEquals("1.5 MB/s", Format.digits("1.5 MB/s", Locale.ENGLISH))
    }
}
