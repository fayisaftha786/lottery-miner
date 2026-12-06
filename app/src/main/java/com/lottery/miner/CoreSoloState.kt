package com.lottery.miner

/** Process-local dashboard state for the optional Bitcoin Core solo mode. */
object CoreSoloState {
    @Volatile var modeSelected: Boolean = false
    @Volatile var snapshot: BitcoinCoreSoloMiningEngine.Snapshot =
        BitcoinCoreSoloMiningEngine.Snapshot(
            BitcoinCoreSoloMiningEngine.State.STOPPED,
            "Bitcoin Core mode is not configured"
        )

    @Synchronized
    fun reset() {
        modeSelected = true
        snapshot = BitcoinCoreSoloMiningEngine.Snapshot(
            BitcoinCoreSoloMiningEngine.State.STOPPED,
            "Bitcoin Core mode ready"
        )
    }

    @Synchronized
    fun update(value: BitcoinCoreSoloMiningEngine.Snapshot) {
        modeSelected = true
        snapshot = value
    }
}
