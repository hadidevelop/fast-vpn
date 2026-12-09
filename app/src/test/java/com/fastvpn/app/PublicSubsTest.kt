package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicSubsTest {
    private val ok = listOf(Config.PublicSub("a", "A", "https://raw.githubusercontent.com/x/y/main/s.txt"))

    @Test
    fun builtInUntilASignedListIsAccepted() {
        assertEquals(Config.PUBLIC_SUBS, PublicSubs.current)
        assertEquals(0, PublicSubs.state.value.signedVersion)
    }

    @Test
    fun noRollback() {
        assertTrue(PublicSubs.accept(0, 1, ok))
        assertTrue(PublicSubs.accept(3, 3, ok))
        assertTrue(PublicSubs.accept(3, 4, ok))
        assertFalse(PublicSubs.accept(4, 3, ok))
        assertFalse(PublicSubs.accept(0, 0, ok))
    }

    @Test
    fun badListsAreRefused() {
        assertFalse(PublicSubs.accept(0, 1, emptyList()))
        assertFalse(PublicSubs.accept(0, 1, listOf(Config.PublicSub("a", "A", "http://e.com/x"))))
        assertFalse(PublicSubs.accept(0, 1, ok + ok))
        assertFalse(PublicSubs.accept(0, 1, listOf(Config.PublicSub("", "A", "https://e.com/x"))))
        assertFalse(PublicSubs.accept(0, 1, (1..21).map { Config.PublicSub("i$it", "n", "https://e.com/$it") }))
    }
}
