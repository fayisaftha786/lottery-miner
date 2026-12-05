package com.lottery.miner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BitcoinP2pCodecTest {
    @Test fun encodesAndDecodesMainnetPingFrame() {
        val payload = ByteArray(8) { it.toByte() }
        val decoded = BitcoinP2pCodec.decode(BitcoinP2pCodec.encode("ping", payload))
        assertEquals("ping", decoded.command)
        assertArrayEquals(payload, decoded.payload)
    }
    @Test fun rejectsWrongNetworkMagic() {
        val frame = BitcoinP2pCodec.encode("verack", byteArrayOf()); frame[0] = 0
        assertThrows(IllegalArgumentException::class.java) { BitcoinP2pCodec.decode(frame) }
    }
    @Test fun supportsRegtestMagicWithoutChangingMainnetDefaults() {
        val payload = byteArrayOf(1, 2, 3, 4)
        val regtestFrame = BitcoinP2pCodec.encode("ping", payload, BitcoinP2pCodec.REGTEST_MAGIC)
        assertEquals("ping", BitcoinP2pCodec.decode(regtestFrame, BitcoinP2pCodec.REGTEST_MAGIC).command)
        assertArrayEquals(payload, BitcoinP2pCodec.decode(regtestFrame, BitcoinP2pCodec.REGTEST_MAGIC).payload)
        assertThrows(IllegalArgumentException::class.java) { BitcoinP2pCodec.decode(regtestFrame) }

        val mainnetFrame = BitcoinP2pCodec.encode("ping", payload)
        assertEquals("ping", BitcoinP2pCodec.decode(mainnetFrame).command)
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pCodec.decode(mainnetFrame, BitcoinP2pCodec.REGTEST_MAGIC)
        }
    }

    @Test fun mainnetMagicRemainsThePeerConstructorDefault() {
        // The default codec must keep Mainnet framing; Regtest must be opt-in.
        val payload = byteArrayOf(0x41, 0x42)
        val mainnet = BitcoinP2pCodec.encode("verack", payload)
        assertArrayEquals(BitcoinP2pCodec.MAINNET_MAGIC, mainnet.copyOfRange(0, 4))
        val regtest = BitcoinP2pCodec.encode("verack", payload, BitcoinP2pCodec.REGTEST_MAGIC)
        assertArrayEquals(BitcoinP2pCodec.REGTEST_MAGIC, regtest.copyOfRange(0, 4))
    }

    @Test fun parsesBip61RejectMessageAndOptionalBlockHash() {
        val command = "block".toByteArray(Charsets.US_ASCII)
        val reason = "bad-prevblk".toByteArray(Charsets.UTF_8)
        val payload = byteArrayOf(command.size.toByte()) + command + byteArrayOf(0x10) +
            byteArrayOf(reason.size.toByte()) + reason + ByteArray(32) { it.toByte() }
        val reject = BitcoinP2pCodec.parseRejectPayload(payload)
        assertEquals("block", reject.message)
        assertEquals(0x10, reject.code)
        assertEquals("bad-prevblk", reject.reason)
        assertEquals(64, reject.dataHex.length)
    }

    @Test fun rejectsMalformedRejectPayloads() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pCodec.parseRejectPayload(byteArrayOf(5, 'b'.code.toByte()))
        }
    }

    @Test fun rejectsChecksumTampering() {
        val frame = BitcoinP2pCodec.encode("ping", ByteArray(8)); frame[24] = 1
        assertThrows(IllegalArgumentException::class.java) { BitcoinP2pCodec.decode(frame) }
    }
    @Test fun rejectsTrailingBytesAndOversizedPayloadDeclaration() {
        val trailing = BitcoinP2pCodec.encode("verack", byteArrayOf()) + byteArrayOf(1)
        assertThrows(IllegalArgumentException::class.java) { BitcoinP2pCodec.decode(trailing) }
        val oversized = BitcoinP2pCodec.encode("verack", byteArrayOf())
        oversized[16] = 1; oversized[17] = 0; oversized[18] = 0; oversized[19] = 2
        assertThrows(IllegalArgumentException::class.java) { BitcoinP2pCodec.decode(oversized) }
    }
    @Test fun acceptsProtocolMaximumPayloadLimit() {
        assertEquals(4 * 1024 * 1024, BitcoinP2pCodec.MAX_PAYLOAD_BYTES)
    }
    @Test fun compactSizeUsesCanonicalBoundaries() {
        val values = listOf(0L, 252L, 253L, 65535L, 65536L, 0xffffffffL, 0x1_0000_0000L)
        values.forEach { value ->
            val encoded = BitcoinP2pCodec.encodeCompactSize(value)
            val (decoded, consumed) = BitcoinP2pCodec.decodeCompactSize(encoded)
            assertEquals(value, decoded); assertEquals(encoded.size, consumed)
        }
    }
    @Test fun rejectsNonCanonicalCompactSize() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pCodec.decodeCompactSize(byteArrayOf(253.toByte(), 1, 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pCodec.decodeCompactSize(byteArrayOf(254.toByte(), 1, 0, 0, 0))
        }
    }
}
