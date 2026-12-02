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

    @Test fun productionBatchPlanCoversEveryUint32NonceExactlyOnceByLaneOrder() {
        val lanes = NonceLanes(100)
        val plan = NonceBatchTicketPlan(lanes, 32_768)
        val nextOrdinalByLane = LongArray(lanes.laneCount)
        val hashesByLane = LongArray(lanes.laneCount)
        var totalHashes = 0L
        var highestNonce = -1L

        for (ticket in 0L until plan.totalTickets) {
            val batch = plan.batchForTicket(ticket)
            assertNotNull("ticket $ticket must carry a production batch", batch)
            val item = requireNotNull(batch)
            assertEquals((ticket % lanes.laneCount).toInt(), item.laneId)
            assertEquals(nextOrdinalByLane[item.laneId], item.firstOrdinal)
            assertEquals(lanes.nonceAt(item.laneId, item.firstOrdinal), item.startNonce)
            assertTrue(item.count in 1..32_768)
            assertEquals(item.startNonce + (item.count - 1L) * lanes.laneCount, item.lastNonce)
            assertTrue(item.lastNonce <= NonceLanes.MAX_NONCE)

            nextOrdinalByLane[item.laneId] = Math.addExact(item.firstOrdinal, item.count.toLong())
            hashesByLane[item.laneId] = Math.addExact(hashesByLane[item.laneId], item.count.toLong())
            totalHashes = Math.addExact(totalHashes, item.count.toLong())
            highestNonce = maxOf(highestNonce, item.lastNonce)
        }

        assertEquals(NonceLanes.NONCE_SPACE, plan.expectedHashCount)
        assertEquals(NonceLanes.NONCE_SPACE, totalHashes)
        assertEquals(NonceLanes.MAX_NONCE, highestNonce)
        for (lane in 0 until lanes.laneCount) {
            assertEquals(lanes.nonceCount(lane), nextOrdinalByLane[lane])
            assertEquals(lanes.nonceCount(lane), hashesByLane[lane])
        }
        assertNull(plan.batchForTicket(plan.totalTickets))
    }

    @Test fun fullCoverageRequiresExactAggregateLaneAndWorkerTotals() {
        val lanes = NonceLanes(100)
        val plan = NonceBatchTicketPlan(lanes, 32_768)
        val exactLaneHashes = (0 until lanes.laneCount).map(lanes::nonceCount)
        val exactWorkerHashes = List(8) { NonceLanes.NONCE_SPACE / 8L }

        assertTrue(plan.isFullyCovered(
            NonceLanes.NONCE_SPACE, exactLaneHashes, exactWorkerHashes
        ))
        assertFalse(plan.isFullyCovered(
            NonceLanes.NONCE_SPACE - 1L, exactLaneHashes, exactWorkerHashes
        ))
        assertFalse(plan.isFullyCovered(
            NonceLanes.NONCE_SPACE, exactLaneHashes.dropLast(1) + (exactLaneHashes.last() - 1L),
            exactWorkerHashes
        ))
        assertFalse(plan.isFullyCovered(
            NonceLanes.NONCE_SPACE, exactLaneHashes,
            exactWorkerHashes.dropLast(1) + (exactWorkerHashes.last() - 1L)
        ))
        assertFalse(plan.isFullyCovered(
            NonceLanes.NONCE_SPACE, exactLaneHashes, emptyList()
        ))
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
