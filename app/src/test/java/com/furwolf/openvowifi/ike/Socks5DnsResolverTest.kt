package com.furwolf.openvowifi.ike

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Socks5DnsResolverTest {

    @Test
    fun parsesIpLiteralsWithoutDnsAndRejectsDomains() {
        assertEquals(
            InetAddress.getByAddress(byteArrayOf(178.toByte(), 250.toByte(), 1, 2)),
            DnsPacketCodec.parseIpLiteralOrNull("178.250.1.2")
        )
        assertEquals(
            InetAddress.getByName("2001:db8::1"),
            DnsPacketCodec.parseIpLiteralOrNull("[2001:db8::1]")
        )
        assertEquals(
            InetAddress.getByName("::1"),
            DnsPacketCodec.parseIpLiteralOrNull("::1")
        )
        assertNull(DnsPacketCodec.parseIpLiteralOrNull("epdg.epc.mnc020.mcc234.pub.3gppnetwork.org"))
        assertNull(DnsPacketCodec.parseIpLiteralOrNull("999.1.1.1"))
    }

    @Test
    fun parsesCompressedDnsResponseWithCnameAndMultipleARecords() {
        val domain = "epdg.epc.mnc020.mcc234.pub.3gppnetwork.org"
        val txId = 0x4A2B
        val query = DnsPacketCodec.encodeQuery(domain, DnsPacketCodec.TYPE_A, txId)
        val resp = buildDnsResponse(
            query = query,
            records = listOf(
                DnsRecord(DnsPacketCodec.TYPE_A, byteArrayOf(178.toByte(), 250.toByte(), 10, 1)),
                DnsRecord(DnsPacketCodec.TYPE_A, byteArrayOf(178.toByte(), 250.toByte(), 10, 2))
            ),
            includeCname = true
        )

        val parsed = DnsPacketCodec.parseResponse(resp, resp.size, txId)
        assertNotNull(parsed)
        assertEquals(0, parsed!!.rcode)
        assertFalse(parsed.truncated)
        assertEquals(listOf("178.250.10.1", "178.250.10.2"), parsed.addresses.map { it.hostAddress })
        assertNull(DnsPacketCodec.parseResponse(resp, resp.size, txId xor 1))
    }

    @Test
    fun resolvesHostOverSocks5UdpDnsAndFallsBackToTcpDnsWhenUdpBlocked() {
        val domain = "epdg.epc.mnc020.mcc234.pub.3gppnetwork.org"
        val expectedIp = byteArrayOf(178.toByte(), 250.toByte(), 99, 1)

        // 1) UDP DNS path succeeds
        Socks5UdpTransportTest.MockSocks5Server(
            udpHandler = { _, port, payload ->
                if (port != 53) return@MockSocks5Server null
                buildDnsResponse(payload, listOf(DnsRecord(DnsPacketCodec.TYPE_A, expectedIp)))
            }
        ).use { server ->
            val cfg = Socks5ProxyConfig(enabled = true, host = "127.0.0.1", port = server.tcpPort)
            val result = Socks5DnsResolver.resolveHost(
                config = cfg,
                host = domain,
                dnsServers = listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))),
                udpTimeoutMs = 1_000
            )
            assertEquals("SOCKS5-UDP-DNS", result.viaProtocol)
            assertEquals(listOf("178.250.99.1"), result.addresses.map { it.hostAddress })

            val probeLogs = mutableListOf<String>()
            val probeRes = Socks5DnsResolver.runConnectivityProbeDetailed(
                config = cfg,
                testDomain = domain,
                dnsServers = listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))),
                udpTimeoutMs = 1_000,
                log = probeLogs::add
            )
            assertTrue(probeRes.success)
            assertNotNull(probeRes.rttMs)
            assertTrue(probeRes.badgeText.startsWith("UDP "))
            assertTrue(probeLogs.any { it.contains("178.250.99.1") })
        }

        // 2) UDP DNS dropped -> automatically falls back to SOCKS5 TCP DNS
        Socks5UdpTransportTest.MockSocks5Server(
            udpHandler = { _, _, _ -> null },
            tcpConnectHandler = { _, port, sock ->
                if (port != 53) return@MockSocks5Server
                val input = sock.getInputStream()
                val lenHi = input.read()
                val lenLo = input.read()
                if (lenHi < 0 || lenLo < 0) return@MockSocks5Server
                val qLen = (lenHi shl 8) or lenLo
                val query = ByteArray(qLen)
                var off = 0
                while (off < qLen) {
                    val n = input.read(query, off, qLen - off)
                    if (n < 0) return@MockSocks5Server
                    off += n
                }
                val dnsResp = buildDnsResponse(query, listOf(DnsRecord(DnsPacketCodec.TYPE_A, expectedIp)))
                val out = sock.getOutputStream()
                out.write((dnsResp.size ushr 8) and 0xFF)
                out.write(dnsResp.size and 0xFF)
                out.write(dnsResp)
                out.flush()
            }
        ).use { server ->
            val cfg = Socks5ProxyConfig(enabled = true, host = "127.0.0.1", port = server.tcpPort)
            val result = Socks5DnsResolver.resolveHost(
                config = cfg,
                host = domain,
                dnsServers = listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))),
                udpTimeoutMs = 250,
                tcpTimeoutMs = 1_500
            )
            assertEquals("SOCKS5-TCP-DNS", result.viaProtocol)
            assertEquals(listOf("178.250.99.1"), result.addresses.map { it.hostAddress })
        }

        // 3) Remote DNS probe sends ATYP=DOMAINNAME to DNS host (e.g. one.one.one.one:53)
        val seenProbeHosts = mutableListOf<Pair<String, Int>>()
        Socks5UdpTransportTest.MockSocks5Server(
            udpDomainHandler = { host, port, payload ->
                seenProbeHosts.add(host to port)
                if (port != 53) return@MockSocks5Server null
                buildDnsResponse(payload, listOf(DnsRecord(DnsPacketCodec.TYPE_A, expectedIp)))
            }
        ).use { server ->
            val cfg = Socks5ProxyConfig(enabled = true, host = "127.0.0.1", port = server.tcpPort, remoteDns = true)
            val probeLogs = mutableListOf<String>()
            val probe = Socks5DnsResolver.runConnectivityProbeDetailed(
                config = cfg,
                testDomain = domain,
                dnsHosts = listOf("one.one.one.one"),
                udpTimeoutMs = 1_000,
                log = probeLogs::add
            )
            assertTrue(probe.success)
            assertEquals(listOf("one.one.one.one" to 53), seenProbeHosts)
            assertTrue(probe.detailText.contains("域名直传"))
            assertTrue(probeLogs.any { it.contains("UDP 域名直传测试通过") })
        }
    }

    private data class DnsRecord(val type: Int, val rdata: ByteArray)

    private fun buildDnsResponse(
        query: ByteArray,
        records: List<DnsRecord>,
        includeCname: Boolean = false
    ): ByteArray {
        val out = ByteArrayOutputStream()
        // Copy TXID
        out.write(query[0].toInt() and 0xFF)
        out.write(query[1].toInt() and 0xFF)
        // Flags: QR=1, RD=1, RA=1, RCODE=0
        out.write(0x81)
        out.write(0x80)
        // QDCOUNT = 1
        out.write(0x00)
        out.write(0x01)
        // ANCOUNT
        val totalAnswers = records.size + if (includeCname) 1 else 0
        out.write((totalAnswers ushr 8) and 0xFF)
        out.write(totalAnswers and 0xFF)
        // NSCOUNT, ARCOUNT = 0
        out.write(ByteArray(4))
        // Copy original Question section
        out.write(query, 12, query.size - 12)

        if (includeCname) {
            // Compressed NAME pointer to offset 12 (0xC00C)
            out.write(0xC0)
            out.write(0x0C)
            out.write(0x00); out.write(0x05) // CNAME
            out.write(0x00); out.write(0x01) // IN
            out.write(byteArrayOf(0, 0, 0, 60)) // TTL
            val cnameTarget = byteArrayOf(4, 'e'.code.toByte(), 'p'.code.toByte(), 'd'.code.toByte(), 'g'.code.toByte(), 0)
            out.write(0x00); out.write(cnameTarget.size)
            out.write(cnameTarget)
        }

        for (rec in records) {
            out.write(0xC0)
            out.write(0x0C)
            out.write((rec.type ushr 8) and 0xFF)
            out.write(rec.type and 0xFF)
            out.write(0x00); out.write(0x01) // IN
            out.write(byteArrayOf(0, 0, 0, 60)) // TTL
            out.write((rec.rdata.size ushr 8) and 0xFF)
            out.write(rec.rdata.size and 0xFF)
            out.write(rec.rdata)
        }
        return out.toByteArray()
    }
}
