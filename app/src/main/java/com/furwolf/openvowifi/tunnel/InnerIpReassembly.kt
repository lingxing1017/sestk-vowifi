package com.furwolf.openvowifi.tunnel

import java.net.Inet6Address
import java.net.InetAddress
import java.util.TreeMap
import java.util.concurrent.TimeUnit

/** Reassembles inner IP after outer ESP verification and before transport/inner ESP parsing. */
internal class InnerIpReassembly(
    private val timeoutMs: Long = 30_000,
    private val maxDatagrams: Int = 64,
    private val maxBytes: Int = 1024 * 1024,
    private val maxFragments: Int = 256,
    private val nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
) {
    data class Datagram(val version: Int, val source: InetAddress, val protocol: Int, val payload: ByteArray)

    private data class Key(
        val source: InetAddress,
        val destination: InetAddress,
        val id: Int,
        // IPv4 keys include Protocol; IPv6 takes Next Header only from fragment zero (RFC 8200).
        val ipv4Protocol: Int?
    )

    private data class First(val protocol: Int, val maxPayload: Int)
    private data class Piece(val bytes: ByteArray, val more: Boolean)
    private class Assembly(val createdAt: Long) {
        val pieces = TreeMap<Int, Piece>()
        var first: First? = null
        var finalSize: Int? = null
        var bytes = 0
    }

    private data class Header(val protocol: Int, val offset: Int)
    private val assemblies = LinkedHashMap<Key, Assembly>()
    private var bufferedBytes = 0
    private var closed = false

    init {
        require(timeoutMs > 0 && maxDatagrams > 0 && maxBytes > 0 && maxFragments > 0)
    }

    @Synchronized
    fun accept(packet: ByteArray, version: Int): Datagram? {
        if (closed || packet.isEmpty() || (u8(packet, 0) ushr 4) != version) return null
        val now = nowMs()
        expireAt(now)
        return when (version) {
            4 -> ipv4(packet, now)
            6 -> ipv6(packet, now)
            else -> null
        }
    }

    @Synchronized
    fun expire() = expireAt(nowMs())

    @Synchronized
    fun close() {
        closed = true
        assemblies.clear()
        bufferedBytes = 0
    }

    private fun ipv4(packet: ByteArray, now: Long): Datagram? {
        if (packet.size < 20) return null
        val headerSize = (u8(packet, 0) and 0x0f) * 4
        val totalSize = u16(packet, 2)
        if (headerSize < 20 || totalSize !in headerSize..packet.size) return null
        val field = u16(packet, 6)
        if ((field and 0x8000) != 0) return null // reserved flag
        val offset = (field and 0x1fff) * 8
        val more = (field and 0x2000) != 0
        val protocol = u8(packet, 9)
        val source = InetAddress.getByAddress(packet.copyOfRange(12, 16))
        if (offset == 0 && !more) return transport(4, source, Header(protocol, headerSize), packet, totalSize)
        val key = Key(source, InetAddress.getByAddress(packet.copyOfRange(16, 20)), u16(packet, 4), protocol)
        val first = if (offset == 0) First(protocol, 65535 - headerSize) else null
        val (next, payload) = assemble(key, packet, headerSize, totalSize, offset, more, first, 65535 - 20, now) ?: return null
        return transport(4, source, Header(next, 0), payload, payload.size)
    }

    private fun ipv6(packet: ByteArray, now: Long): Datagram? {
        if (packet.size < 40) return null
        val payloadSize = u16(packet, 4)
        val totalSize = 40 + payloadSize
        // Payload Length == 0 leaves no ordinary transport data. Jumbograms are not supported.
        if (payloadSize == 0 || totalSize > packet.size) return null
        val header = ipv6Headers(packet, u8(packet, 6), 40, totalSize) ?: return null
        val source = Inet6Address.getByAddress(null, packet.copyOfRange(8, 24), -1)
        if (header.protocol != 44) return transport(6, source, header, packet, totalSize)

        val fragmentHeader = header.offset
        if (totalSize - fragmentHeader < 8) return null
        val next = u8(packet, fragmentHeader)
        val field = u16(packet, fragmentHeader + 2)
        // The reserved fields are ignored on receipt (RFC 8200 §4.5).
        val offset = field and 0xfff8
        val more = (field and 1) != 0
        val start = fragmentHeader + 8
        if (offset == 0 && !more) {
            // An atomic fragment is independent of any pending assembly for the same ID (RFC 6946).
            return ipv6Transport(source, next, packet, start, totalSize)
        }
        val destination = Inet6Address.getByAddress(null, packet.copyOfRange(24, 40), -1)
        val key = Key(source, destination, u32(packet, fragmentHeader + 4), null)
        val first = if (offset == 0) {
            val firstHeader = ipv6Headers(packet, next, start, totalSize)
            if (firstHeader == null || !completeFirstIpv6Header(packet, firstHeader, totalSize)) return discard(key)
            First(next, 65535 - (fragmentHeader - 40))
        } else {
            null
        }
        val (protocol, payload) = assemble(key, packet, start, totalSize, offset, more, first, 65535, now) ?: return null
        return ipv6Transport(source, protocol, payload, 0, payload.size)
    }

    private fun ipv6Headers(packet: ByteArray, protocol: Int, start: Int, end: Int): Header? {
        var next = protocol
        var offset = start
        // Walk common clear extension headers. ESP/AH are not skipped as unauthenticated headers.
        while (next == 0 || next == 43 || next == 60) {
            if (end - offset < 2 || (next == 0 && offset != 40)) return null
            val length = (u8(packet, offset + 1) + 1) * 8
            if (length > end - offset) return null
            next = u8(packet, offset)
            offset += length
        }
        return Header(next, offset)
    }

    private fun completeFirstIpv6Header(packet: ByteArray, header: Header, end: Int): Boolean {
        val available = end - header.offset
        return when (header.protocol) {
            6 -> available >= 20 && ((u8(packet, header.offset + 12) ushr 4) * 4) in 20..available
            17, 50, 58 -> available >= 8
            44, 59 -> false
            else -> true // Other protocols are left to the caller, not treated as transport headers.
        }
    }

    private fun ipv6Transport(source: InetAddress, protocol: Int, packet: ByteArray, start: Int, end: Int): Datagram? {
        val header = ipv6Headers(packet, protocol, start, end) ?: return null
        if (header.protocol == 44 || header.protocol == 59) return null
        return transport(6, source, header, packet, end)
    }

    private fun transport(version: Int, source: InetAddress, header: Header, packet: ByteArray, end: Int): Datagram? {
        if (header.offset >= end || (version == 6 && header.protocol == 59)) return null
        val payload = if (header.offset == 0 && end == packet.size) packet else packet.copyOfRange(header.offset, end)
        return Datagram(version, source, header.protocol, payload)
    }

    private fun assemble(
        key: Key,
        packet: ByteArray,
        start: Int,
        end: Int,
        offset: Int,
        more: Boolean,
        first: First?,
        maxPayload: Int,
        now: Long
    ): Pair<Int, ByteArray>? {
        val length = end - start
        val stop = offset + length
        if (length <= 0 || (more && length % 8 != 0) || stop > maxPayload || length > maxBytes) return discard(key)
        val assembly = assemblies[key] ?: run {
            if (assemblies.size == maxDatagrams) discard(assemblies.entries.first().key)
            Assembly(now).also { assemblies[key] = it }
        }

        val knownFirst = assembly.first
        if (first != null && knownFirst != null && first != knownFirst) return discard(key)
        val limit = (knownFirst ?: first)?.maxPayload ?: maxPayload
        val last = assembly.pieces.lastEntry()
        val lastStop = if (last == null) 0 else last.key + last.value.bytes.size
        if (stop > limit || lastStop > limit) return discard(key)

        val finalSize = assembly.finalSize
        if (finalSize != null && (stop > finalSize || more && stop == finalSize || !more && stop != finalSize)) return discard(key)
        if (!more && lastStop > stop) return discard(key)

        val previous = assembly.pieces.floorEntry(offset)
        if (previous != null && previous.key + previous.value.bytes.size > offset) {
            val old = previous.value
            if (previous.key == offset && old.more == more && old.bytes.size == length &&
                old.bytes.indices.all { old.bytes[it] == packet[start + it] }
            ) return null // exact duplicate, do not add bytes or renew lifetime
            return discard(key) // reject conflicting/overlapping pieces, not first/last-write wins
        }
        if ((assembly.pieces.ceilingKey(offset) ?: Int.MAX_VALUE) < stop || assembly.pieces.size == maxFragments) {
            return discard(key)
        }
        while (bufferedBytes > maxBytes - length) {
            val oldest = assemblies.entries.first().key
            discard(oldest)
            if (oldest == key) return null
        }
        assembly.pieces[offset] = Piece(packet.copyOfRange(start, end), more)
        assembly.bytes += length
        bufferedBytes += length
        if (first != null) assembly.first = first
        if (!more) assembly.finalSize = stop

        val complete = assembly.first ?: return null
        val size = assembly.finalSize ?: return null
        if (assembly.bytes != size) return null // non-overlapping ranges within [0, size) still have holes
        val payload = ByteArray(size)
        assembly.pieces.forEach { (index, piece) -> piece.bytes.copyInto(payload, index) }
        discard(key)
        return complete.protocol to payload
    }

    private fun discard(key: Key): Nothing? {
        assemblies.remove(key)?.let { bufferedBytes -= it.bytes }
        return null
    }

    private fun expireAt(now: Long) {
        val it = assemblies.entries.iterator()
        while (it.hasNext()) {
            val assembly = it.next().value
            if (now - assembly.createdAt < timeoutMs) break // insertion order; deadline does not refresh
            bufferedBytes -= assembly.bytes
            it.remove()
        }
    }

    private fun u8(bytes: ByteArray, i: Int): Int = bytes[i].toInt() and 0xff
    private fun u16(bytes: ByteArray, i: Int): Int = (u8(bytes, i) shl 8) or u8(bytes, i + 1)
    private fun u32(bytes: ByteArray, i: Int): Int = (u16(bytes, i) shl 16) or u16(bytes, i + 2)
}
