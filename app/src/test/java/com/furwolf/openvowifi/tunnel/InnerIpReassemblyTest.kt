package com.furwolf.openvowifi.tunnel

import com.furwolf.openvowifi.tunnel.TunnelFixtures.ipv4
import com.furwolf.openvowifi.tunnel.TunnelFixtures.ipv6Fragment
import com.furwolf.openvowifi.tunnel.TunnelFixtures.sip
import com.furwolf.openvowifi.tunnel.TunnelFixtures.udp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InnerIpReassemblyTest {
    @Test
    fun ipv4PassThroughAndOutOfOrderDuplicateFragmentsWithDifferentHeaderLengths() {
        val rx = InnerIpReassembly()
        val payload = udp(sip("ipv4"))
        assertArrayEquals(payload, rx.accept(ipv4(payload, id = 7), 4)!!.payload)
        val first = ipv4(payload.copyOfRange(0, 16), id = 8, more = true, options = byteArrayOf(1, 0, 0, 0))
        val middle = ipv4(payload.copyOfRange(16, 32), id = 8, offset = 16, more = true)
        val last = ipv4(payload.copyOfRange(32, payload.size), id = 8, offset = 32)

        assertNull(rx.accept(last, 4))
        assertNull(rx.accept(middle, 4))
        assertNull(rx.accept(middle.copyOf(), 4))
        val complete = rx.accept(first, 4)!!
        assertEquals(4, complete.version)
        assertEquals(17, complete.protocol)
        assertArrayEquals(payload, complete.payload)
        assertNull(rx.accept(last, 4)) // a completed entry cannot deliver again from a lone trailing fragment
    }

    @Test
    fun ipv6AtomicFragmentDoesNotInterfereWithPendingDatagramAndExtensions() {
        val rx = InnerIpReassembly()
        val payload = udp(sip("ipv6"), ipv6 = true)
        val fragmentable = byteArrayOf(17, 0, 1, 4, 0, 0, 0, 0) + payload // Destination Options, then UDP
        val first = ipv6Fragment(fragmentable.copyOfRange(0, 24), id = 15, nextHeader = 60, more = true)
        val last = ipv6Fragment(fragmentable.copyOfRange(24, fragmentable.size), id = 15, nextHeader = 60, offset = 24)
        val atomic = udp(sip("atomic"), ipv6 = true)

        assertNull(rx.accept(last, 6))
        assertArrayEquals(atomic, rx.accept(ipv6Fragment(atomic, id = 15, nextHeader = 17), 6)!!.payload)
        assertNull(rx.accept(last.copyOf(), 6))
        val complete = rx.accept(first, 6)!!
        assertEquals(6, complete.version)
        assertEquals(17, complete.protocol)
        assertArrayEquals(payload, complete.payload)
    }

    @Test
    fun duplicatesDoNotExtendExpiryAndCloseDropsPendingAssemblies() {
        var now = 0L
        val rx = InnerIpReassembly(timeoutMs = 10, nowMs = { now })
        val payload = udp(sip("expires"))
        val head = ipv4(payload.copyOfRange(0, 16), id = 1, more = true)
        val tail = ipv4(payload.copyOfRange(16, payload.size), id = 1, offset = 16)
        assertNull(rx.accept(head, 4))
        now = 5
        assertNull(rx.accept(head, 4))
        now = 11
        rx.expire()
        assertNull(rx.accept(tail, 4))
        assertArrayEquals(payload, rx.accept(head, 4)!!.payload)
        assertNull(rx.accept(head, 4))
        rx.close()
        assertNull(rx.accept(tail, 4))
        assertNull(rx.accept(ipv4(payload, id = 2), 4))
    }

    @Test
    fun boundsEvictIncompleteDatagramsWithoutCrossingIds() {
        val rx = InnerIpReassembly(maxDatagrams = 1)
        val a = udp(sip("first"))
        val b = udp(sip("second"))
        assertNull(rx.accept(ipv4(a.copyOfRange(0, 16), id = 1, more = true), 4))
        assertNull(rx.accept(ipv4(b.copyOfRange(16, b.size), id = 2, offset = 16), 4))
        assertArrayEquals(b, rx.accept(ipv4(b.copyOfRange(0, 16), id = 2, more = true), 4)!!.payload)
        assertNull(rx.accept(ipv4(a.copyOfRange(16, a.size), id = 1, offset = 16), 4))
    }
}
