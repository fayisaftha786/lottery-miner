package com.lottery.miner

import org.junit.Assert.*
import org.junit.Test

class BitcoinP2pBlockRelayTest {
    @Test fun encodesAndParsesBitcoinBlockInventory() {
        val hash = ByteArray(32) { it.toByte() }
        val encoded = BitcoinP2pBlockRelay.buildInventoryPayload(
            listOf(BitcoinP2pBlockRelay.Inventory(BitcoinP2pBlockRelay.MSG_BLOCK, hash))
        )
        assertEquals(37, encoded.size)
        assertEquals(1, encoded[0].toInt())
        assertEquals(2, encoded[1].toInt())
        assertArrayEquals(hash, encoded.copyOfRange(5, 37))
        val decoded = BitcoinP2pBlockRelay.parseInventoryPayload(encoded)
        assertEquals(1, decoded.size)
        assertEquals(BitcoinP2pBlockRelay.MSG_BLOCK, decoded.single().type)
        assertArrayEquals(hash, decoded.single().hashInternal)
    }

    @Test fun acceptsWitnessBlockInventoryType() {
        val hash = ByteArray(32) { (it * 7).toByte() }
        val payload = BitcoinP2pBlockRelay.buildInventoryPayload(
            listOf(BitcoinP2pBlockRelay.Inventory(BitcoinP2pBlockRelay.MSG_WITNESS_BLOCK, hash))
        )
        assertEquals(BitcoinP2pBlockRelay.MSG_WITNESS_BLOCK,
            BitcoinP2pBlockRelay.parseInventoryPayload(payload).single().type)
    }

    @Test fun rejectsTruncatedInventoryVectors() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pBlockRelay.parseInventoryPayload(byteArrayOf(1, 2, 0))
        }
    }
}


class BitcoinCoinbaseRelayValidationTest {
    private val payout = "bc1qe4xhqarfw9tqaxaad3cx6ayl0r93ehyqf5uses"

    private fun validCoinbase(height: Long = 900_000L): ByteArray =
        BitcoinCoinbaseTemplate.build(
            height = height,
            previousHashInternal = ByteArray(32),
            version = 0x20000000L,
            timestamp = 1_800_000_000L,
            bits = 0x1d00ffffL,
            payoutAddress = payout,
            extraNonce = byteArrayOf(1, 2, 3, 4)
        ).coinbaseTransaction

    @Test fun parsesAllBip34SmallIntegerHeightOpcodes() {
        for (height in 1L..16L) {
            val details = BitcoinP2pBlockRelay.inspectCoinbaseOnlyTransaction(validCoinbase(height))
            assertEquals("BIP34 height $height", height, details.height)
        }
    }

    @Test fun acceptsBuiltCoinbaseAndReturnsInternalTxid() {
        val txid = BitcoinP2pBlockRelay.validateCoinbaseOnlyTransaction(validCoinbase())
        assertEquals(32, txid.size)
        assertTrue(txid.any { it != 0.toByte() })
    }

    @Test fun inspectsExactCoinbaseHeightSubsidyAndPayoutScript() {
        val details = BitcoinP2pBlockRelay.inspectCoinbaseOnlyTransaction(validCoinbase())
        assertEquals(900_000L, details.height)
        assertEquals(312_500_000L, details.amountSats)
        assertArrayEquals(
            BitcoinCoinbaseTemplate.payoutScriptForAddress(payout),
            details.payoutScript
        )
        assertEquals(32, details.txidInternal.size)
    }

    @Test fun rejectsTrailingTransactionBytes() {
        val transaction = validCoinbase() + byteArrayOf(0)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pBlockRelay.validateCoinbaseOnlyTransaction(transaction)
        }
    }

    @Test fun rejectsNonNullCoinbasePrevout() {
        val transaction = validCoinbase()
        transaction[5] = 1
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pBlockRelay.validateCoinbaseOnlyTransaction(transaction)
        }
    }

    @Test fun rejectsUnsupportedOutputScript() {
        val transaction = validCoinbase()
        // The constructed output script is the last byte-range before 4-byte locktime.
        // Overwrite its leading opcode; the strict P2PKH/P2SH/SegWit template check rejects it.
        val scriptLengthOffset = transaction.size - 4 - 22
        transaction[scriptLengthOffset + 1] = 0x6a
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pBlockRelay.validateCoinbaseOnlyTransaction(transaction)
        }
    }

    @Test fun rejectsUnknownWitnessVersionPayoutScript() {
        val transaction = validCoinbase()
        val scriptStart = transaction.size - 4 - 22
        transaction[scriptStart] = 0x52 // OP_2 with a 20-byte program is not a supported payout template.
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pBlockRelay.validateCoinbaseOnlyTransaction(transaction)
        }
    }

    @Test fun rejectsTaprootPayoutScriptWithWrongProgramLength() {
        val transaction = validCoinbase()
        val scriptStart = transaction.size - 4 - 22
        transaction[scriptStart] = 0x51 // OP_1/20-byte program is not a Taproot output.
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pBlockRelay.validateCoinbaseOnlyTransaction(transaction)
        }
    }

    @Test fun rejectsCoinbasePayoutAboveTheBip34HeightSubsidy() {
        val transaction = validCoinbase()
        val scriptLength = transaction[41].toInt() and 0xff
        val outputValueOffset = 42 + scriptLength + 4 + 1
        transaction[outputValueOffset + 3] = 0x7f
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pBlockRelay.validateCoinbaseOnlyTransaction(transaction)
        }
    }

    @Test fun rejectsNonzeroCandidateLocktime() {
        val transaction = validCoinbase()
        transaction[transaction.size - 1] = 1
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pBlockRelay.validateCoinbaseOnlyTransaction(transaction)
        }
    }

    @Test fun rejectsCoinbaseWithoutBip34HeightPrefix() {
        val transaction = validCoinbase()
        // version(4), input count(1), prevout(36), script length at 41, script starts at 42
        transaction[42] = 0
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pBlockRelay.validateCoinbaseOnlyTransaction(transaction)
        }
    }
}
