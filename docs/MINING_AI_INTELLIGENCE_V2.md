# Mining AI Intelligence v2 — v3.0.3

## Purpose

The on-device Mining AI Agent now receives a single, inspectable context snapshot from the direct Bitcoin Mainnet P2P mining loop. The agent is deterministic and local; it is not a remote LLM and does not claim to predict winning nonces.

## Inputs used

- Selected header-chain tip height and hash, plus the candidate height and parent identity.
- Whether the candidate still extends the currently selected validated tip. A candidate that no longer matches is rejected by the agent; the mining loop also retains its independent stale-tip and quorum cancellation checks.
- The exact active consensus target, current-target block probability, and retarget forecast derived from validated headers. Retarget forecasts remain advisory; the actual target changes only when a consensus-valid header supplies the new nBits.
- Live native SHA256d rate, monotonic candidate hash/time counters, nonce-space coverage, and best observed hash difficulty.
- Connected P2P peers, block-serving peers, and independent ancestry-quorum state.
- Battery percentage, battery temperature, Android thermal status, current workers, and the hard safety worker cap.
- Candidate template transaction count, fee amount, and coinbase subsidy.

## Derived intelligence

- Current target difficulty, derived from the exact target used by the scanner.
- A difficulty-implied network hashrate estimate using the protocol's 600-second target interval. This is an estimate, not a direct measurement of global miners.
- Estimated device/network hashrate share and expected blocks/day, both statistical expectations.
- Exact-target expected block interval and 24-hour probability at the measured local hashrate.
- Candidate coverage and best-hash quality, explicitly labelled telemetry rather than block acceptance.
- A fee-opportunity status that exposes whether the work template contains only a coinbase transaction or includes a larger fee-bearing transaction set.

## Direct P2P mode limitations

The phone-only Direct P2P mode synchronizes and validates block headers and mines a coinbase-only candidate. It does not download/validate the complete mempool, UTXO set, historical block bodies, or all transaction scripts. It therefore cannot assemble mempool transactions or claim their fees. The agent reports this limitation instead of inventing fee data.

The optional Bitcoin Core RPC engine is a separate mode requiring the user's own synchronized Mainnet Bitcoin Core node. That node can provide a full getblocktemplate transaction set and validate a submitted block. This feature does not turn the phone-only Direct P2P mode into a full node and does not activate Core RPC automatically.

## Consensus and safety invariants

- The active Mainnet target is never lowered or replaced by AI.
- A best observed hash is not a block unless it meets the exact active target.
- P2P quorum and a block-serving peer remain mandatory for Direct P2P mining.
- Stale candidates are discarded; extraNonce rotation continues to create distinct coinbase/Merkle candidates after nonce-space exhaustion.
- Battery/thermal safety policy overrides every AI recommendation.
- Hashrate, network share, expected blocks/day, expected interval and probability are statistical or measured metrics only. They are not guarantees, payout promises, or evidence of profitability.

## Verification required

CI/unit tests must pass for the exact commit. Physical-device validation must then confirm that the new AI summary matches the real P2P report, target difficulty, candidate coverage, best-hash telemetry, battery/thermal values, and fee limitation. A report alone cannot prove Mainnet block acceptance; any locally found candidate must be independently observed in the active chain.
