package com.lottery.miner

import org.junit.Assert.*
import org.junit.Test

class NonceLanesTest {
    @Test fun oneHundredLanesStartAtDistinctNoncesAndUseHundredStride() {
        val lanes = NonceLanes(100)
        val first = (0 until 100).map { lanes.nextBatch(it, 0L, 8)!! }
        assertEquals((0L..99L).toList(), first.map { it.startNonce })
        assertTrue(first.all { it.stride == 100L && it.count == 8 })
        assertEquals(100, first.map { it.startNonce }.toSet().size)
    }

    @Test fun firstTenRoundsCoverOneThousandContiguousNoncesWithoutOverlap() {
        val lanes = NonceLanes(100)
        val firstTenRounds = (0 until 100).flatMap { lane ->
            (0 until 10).map { ordinal -> lanes.nonceAt(lane, ordinal.toLong()) }
        }.sorted()
        assertEquals((0L..999L).toList(), firstTenRounds)
        assertEquals(firstTenRounds.size, firstTenRounds.toSet().size)
    }

    @Test fun allOneHundredLaneCountsExactlyPartitionTheFullUint32Domain() {
        val lanes = NonceLanes(100)
        val counts = (0 until 100).map { lanes.nonceCount(it) }
        assertEquals(NonceLanes.NONCE_SPACE, counts.sum())
        assertEquals(2, counts.distinct().size)
        assertTrue(counts.take(96).all { it == 42_949_673L })
        assertTrue(counts.drop(96).all { it == 42_949_672L })
        assertEquals(NonceLanes.MAX_NONCE, (0 until 100).maxOf { lane ->
            lanes.nonceAt(lane, lanes.nonceCount(lane) - 1L)
        })
        for (lane in 0 until 100) {
            assertEquals(lane.toLong(), lanes.nonceAt(lane, 0L) % 100L)
            assertEquals(lane.toLong(), lanes.nonceAt(lane, lanes.nonceCount(lane) - 1L) % 100L)
        }
    }

    @Test fun batchTicketsAssignEveryLaneInRoundRobinOrderWithoutDuplicates() {
        val lanes = NonceLanes(100)
        val plan = NonceBatchTicketPlan(lanes, 1)
        val firstRound = (0L until 100L).map { plan.batchForTicket(it)!! }
        assertEquals((0..99).toList(), firstRound.map { it.laneId })
        assertEquals((0L..99L).toList(), firstRound.map { it.startNonce }.sorted())
        assertEquals(100, firstRound.map { it.startNonce }.toSet().size)

        val secondRound = (100L until 200L).map { plan.batchForTicket(it)!! }
        assertEquals((0..99).toList(), secondRound.map { it.laneId })
        assertEquals((100L..199L).toList(), secondRound.map { it.startNonce }.sorted())
        assertEquals(100, secondRound.map { it.startNonce }.toSet().size)
    }

    @Test fun batchTicketPlanIncludesEveryLaneThroughTheFinalUint32Nonce() {
        val lanes = NonceLanes(100)
        val plan = NonceBatchTicketPlan(lanes, 32_768)
        val finalBatches = (0 until 100).map { lane ->
            val lastOrdinal = lanes.nonceCount(lane) - 1L
            val lastRound = lastOrdinal / 32_768L
            val ticket = lastRound * 100L + lane
            plan.batchForTicket(ticket)!!
        }
        assertTrue(finalBatches.all { batch ->
            batch.lastNonce == lanes.nonceAt(batch.laneId, lanes.nonceCount(batch.laneId) - 1L)
        })
        assertEquals(NonceLanes.MAX_NONCE, finalBatches.maxOf { it.lastNonce })
        assertNull(plan.batchForTicket(plan.totalTickets))
    }

    @Test fun finalBatchNeverWrapsPastUint32Max() {
        val lanes = NonceLanes(100)
        var highestFinalNonce = 0L
        for (lane in 0 until 100) {
            val total = lanes.nonceCount(lane)
            val batch = lanes.nextBatch(lane, total - 1L, 100)
            assertNotNull(batch)
            assertEquals(1, batch!!.count)
            assertEquals(lane.toLong(), batch.startNonce % 100L)
            assertEquals(lanes.nonceAt(lane, total - 1L), batch.lastNonce)
            assertNull(lanes.nextBatch(lane, total, 100))
            highestFinalNonce = maxOf(highestFinalNonce, batch.lastNonce)
        }
        assertEquals(NonceLanes.MAX_NONCE, highestFinalNonce)
    }

    @Test fun rejectsInvalidLaneAndBatchInputs() {
        val lanes = NonceLanes(100)
        assertThrows(IllegalArgumentException::class.java) { lanes.nonceAt(100, 0) }
        assertThrows(IllegalArgumentException::class.java) { lanes.nextBatch(0, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { NonceLanes(0) }
        assertThrows(IllegalArgumentException::class.java) { NonceLanes(101) }
    }
}
