package com.furwolf.openvowifi.tunnel

import com.furwolf.openvowifi.tunnel.TunnelFixtures.innerSa
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class InnerSipSaRegistryTest {
    @Test
    fun replacedGenerationsAreReceiveOnlyBoundedByCountTimeAndExplicitClear() {
        var now = 0L
        val store = InnerSipSaRegistry(graceMs = 10, maxRetired = 2, nowMs = { now })
        val a = innerSa(1, spi = 700)
        val b = innerSa(2, spi = 702)
        val c = innerSa(3, spi = 704)
        val d = innerSa(4, spi = 706)
        store.install(a)
        assertSame(a, store.receive(700, 1) { it })
        store.install(b)
        assertSame(a, store.receive(700, 2) { it })
        assertSame(b, store.nextOutbound(b.serverPortS)!!.sa)
        store.install(c)
        now = 1
        store.install(d)
        assertNull(store.receive(700, 3) { it }) // count limit
        assertSame(b, store.receive(702, 1) { it })
        now = 10
        store.expire()
        assertNull(store.receive(702, 2) { it }) // b has aged out
        assertSame(c, store.receive(704, 1) { it })
        store.install(null)
        assertNull(store.current())
        assertNull(store.receive(704, 2) { it })
    }

    @Test
    fun indistinguishableWireSaCannotResetReplayOrTransmitSequence() {
        val store = InnerSipSaRegistry()
        val original = innerSa(8)
        val spi = original.clientSpiC.toInt()
        store.install(original)
        assertSame(original, store.receive(spi, 52) { it })
        assertEquals(1, store.nextOutbound(original.serverPortS)!!.sequence)
        val reinstall = original.copy(ik = original.ik.copyOf(), ck = original.ck.copyOf())
        store.install(reinstall)
        assertSame(reinstall, store.current())
        assertNull(store.receive(spi, 52) { it })
        assertSame(reinstall, store.receive(spi, 50) { it })
        assertEquals(2, store.nextOutbound(reinstall.serverPortS)!!.sequence)
        val changed = innerSa(12)
        store.install(changed)
        assertEquals(1, store.nextOutbound(changed.serverPortS)!!.sequence)
    }

    @Test
    fun outboundSpiUsesClientSourcePortEvenWhenServerPortsMatch() {
        val store = InnerSipSaRegistry()
        val sa = innerSa(20).copy(serverPortC = 9900, serverPortS = 9900)
        store.install(sa)
        val clientOut = store.nextOutbound(dstPort = 9900, srcPort = sa.clientPortC)!!
        val serverReplyOut = store.nextOutbound(dstPort = 9900, srcPort = sa.clientPortS)!!
        assertEquals(sa.serverSpiS, clientOut.spi)
        assertEquals(sa.serverSpiC, serverReplyOut.spi)
        assertEquals("spi-c", store.describeInboundSpi(sa.clientSpiC.toInt()))
        assertEquals("spi-s", store.describeInboundSpi(sa.clientSpiS.toInt()))
        assertEquals("unknown", store.describeInboundSpi(0x1234))
    }
}
