package com.lottery.miner

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryMiningSafetyPolicyTest {
    @Test fun pausesBelowTwentyPercent() {
        assertTrue(BatteryMiningSafetyPolicy.shouldPause(19, false))
    }

    @Test fun twentyPercentIsAllowedWhenNotAlreadyPaused() {
        assertFalse(BatteryMiningSafetyPolicy.shouldPause(20, false))
    }

    @Test fun pausedMiningDoesNotResumeUntilTwentyFivePercent() {
        assertTrue(BatteryMiningSafetyPolicy.shouldPause(24, true))
        assertFalse(BatteryMiningSafetyPolicy.shouldPause(25, true))
    }

    @Test fun unknownBatteryLevelFailsSafe() {
        assertTrue(BatteryMiningSafetyPolicy.shouldPause(null, false))
    }

    @Test fun rejectsOutOfRangeBatteryPercent() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BatteryMiningSafetyPolicy.shouldPause(101, false)
        }
    }
}
