package com.furwolf.openvowifi.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmsPeerMatcherTest {

    private val peers = listOf("SECBank", "Three UK", "65075", "+447700900123")

    @Test
    fun matchesAlphanumericPeerCaseInsensitive() {
        assertEquals("SECBank", SmsPeerMatcher.findMatchingPeer("secbank", peers))
        assertEquals("Three UK", SmsPeerMatcher.findMatchingPeer("threeuk", peers))
    }

    @Test
    fun matchesNumericPeerIgnoringFormatting() {
        assertEquals("+447700900123", SmsPeerMatcher.findMatchingPeer("+44 7700-900123", peers))
        assertEquals("+447700900123", SmsPeerMatcher.findMatchingPeer("(+44) 7700 900123", peers))
        assertEquals("65075", SmsPeerMatcher.findMatchingPeer(" 65075 ", peers))
    }

    @Test
    fun returnsNullForBlankOrUnknownPeer() {
        assertNull(SmsPeerMatcher.findMatchingPeer("", peers))
        assertNull(SmsPeerMatcher.findMatchingPeer("   ", peers))
        assertNull(SmsPeerMatcher.findMatchingPeer("+447911223344", peers))
    }
}
