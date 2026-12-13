package com.furwolf.openvowifi.ike

import java.net.Inet4Address
import java.net.InetAddress

/**
 * IKE 报文关联性/合法性门卫（RFC 7296 §2.2、§2.6、§3.1）。
 *
 * 加密阶段（IKE_AUTH/INFORMATIONAL）只允许进入解密流程的报文必须同时满足：
 *  1. IKE 总长度字段 [24..27] 与实际接收字节一致（超界/截断一律丢弃）；
 *  2. 版本 2.0（0x20）；
 *  3. Flags：R(Response)=1 且 I(Initiator)=0，即必须是对端发出的响应；
 *  4. Exchange Type 与 Message ID 与当前等待的请求匹配；
 *  5. SPIi 精确匹配；加密阶段还要求 SPIr 精确匹配（SA_INIT 阶段允许 0/新分配的 SPIr）。
 *
 * 只有解密 + 完整性校验都成功的 SK/SKF 才会被解析载荷；失败报文按无效丢弃并继续等待，
 * 绝不把失败当成致命错误中断建链，也绝不把未验证的数据当有效载荷处理。
 */
object IkeMessageGuard {

    const val FLAG_INITIATOR = 0x08 // RFC 7296 §3.1 I 位
    const val FLAG_RESPONSE = 0x20 // RFC 7296 §3.1 R 位
    const val IKE_VERSION_2_0 = 0x20 // Major=2, Minor=0

    /** RFC 7383 分片总数上限（防分片表内存放大，真实 IKE_AUTH 报文远小于此） */
    const val MAX_SKF_FRAGMENTS = 64

    const val HEADER_LEN = 28

    /**
     * 按 IKE 头部 Length 字段截断收到的报文。
     * @return null 表示报文非法（不足 28B，或声明长度 < 28 / 超出实际接收长度）
     */
    fun trimToIkeLength(raw: ByteArray): ByteArray? {
        if (raw.size < HEADER_LEN) return null
        val ikeLen = readInt32(raw, 24)
        if (ikeLen < HEADER_LEN || ikeLen > raw.size) return null
        return if (ikeLen == raw.size) raw else raw.copyOfRange(0, ikeLen)
    }

    /**
     * 校验 IKE 响应头与本端状态是否正确关联。
     * @param expectedSpiR SA_INIT 阶段传 null（接受 0 或新分配的 SPIr）；加密阶段必须精确匹配
     */
    fun isAssociatedResponse(
        raw: ByteArray,
        expectedSpiI: ByteArray,
        expectedSpiR: ByteArray?,
        expectedExchangeType: Int,
        expectedMessageId: Int
    ): Boolean {
        if (raw.size < HEADER_LEN) return false
        if ((raw[17].toInt() and 0xFF) != IKE_VERSION_2_0) return false
        val flags = raw[19].toInt() and 0xFF
        if (flags and FLAG_INITIATOR != 0) return false // 必须来自响应方
        if (flags and FLAG_RESPONSE == 0) return false // 必须是响应报文
        if ((raw[18].toInt() and 0xFF) != expectedExchangeType) return false
        if (readInt32(raw, 20) != expectedMessageId) return false
        if (expectedSpiI.size != 8 || !raw.copyOfRange(0, 8).contentEquals(expectedSpiI)) return false
        if (expectedSpiR != null) {
            if (expectedSpiR.size != 8 || !raw.copyOfRange(8, 16).contentEquals(expectedSpiR)) return false
        }
        return true
    }

    /**
     * SK/SKF 载荷长度字段（[30..31]）与报文实际剩余长度是否一致。
     * 用于解密前的形式校验，防止尾随字节/截断报文进入解密。
     */
    fun skPayloadLengthMatches(raw: ByteArray): Boolean {
        if (raw.size < HEADER_LEN + 4) return false
        val payloadLen = readUInt16(raw, HEADER_LEN + 2)
        return payloadLen == raw.size - HEADER_LEN
    }

    /**
     * 解析并校验 SKF (RFC 7383) 分片头。
     * @return null 表示非法（编号 0、超出总数、总数超上限）
     */
    fun parseSkfFragmentHeader(raw: ByteArray): Pair<Int, Int>? {
        if (raw.size < HEADER_LEN + 8) return null
        val fragNum = readUInt16(raw, HEADER_LEN + 4)
        val total = readUInt16(raw, HEADER_LEN + 6)
        if (fragNum < 1 || total < 1 || fragNum > total) return null
        if (total > MAX_SKF_FRAGMENTS) return null
        return fragNum to total
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readInt32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
}

/**
 * 198.18.0.0/15（RFC 2544 基准保留段）fake-ip 识别与真实地址优先策略。
 *
 * 背景：本地代理 TUN 的 fake-ip DNS 会把 ePDG FQDN 解析进 198.18.0.0/15，
 * 真实用户因此出现 IKE/UDP 全部超时。策略：
 *  - DNS 选择与 CP 下发地址中，若同时存在真实地址则优先真实地址（不硬失败）；
 *  - 仅剩 fake-ip 时保留并给出明确提示，由用户自查本机代理 DNS 配置。
 */
object IkeAddressPolicy {

    const val FAKE_IP_RANGE = "198.18.0.0/15"

    fun isFakeIp19818(addr: InetAddress): Boolean {
        if (addr !is Inet4Address) return false
        val b = addr.address
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return b0 == 198 && (b1 == 18 || b1 == 19)
    }

    /** 组内保持相对顺序：真实地址在前，fake-ip 段地址殿后 */
    fun preferRealAddresses(addrs: List<InetAddress>): List<InetAddress> =
        addrs.filterNot { isFakeIp19818(it) } + addrs.filter { isFakeIp19818(it) }

    fun fakeIpAddresses(addrs: List<InetAddress>): List<InetAddress> =
        addrs.filter { isFakeIp19818(it) }
}
