# Lottery Miner v3.1.2 — Ultra Audit and Acceptance Plan

Audit baseline: real-device report generated 2026-12-10 18:45:28 GMT+05:30, app 3.1.1-test, Android 16 / arm64-v8a. Source baseline: v3.1.1 Mainnet P2P peer-recovery branch.

## Current device evidence

The supplied report shows a live Direct Mainnet P2P mining session with two network-prefix-diverse peers independently confirming selected header ancestry, two block-serving peers, a validated header tip at height 979548, and a candidate at height 979549 whose parent matched that selected tip. The durable header journal reported complete 80-byte records with no trailing bytes. Six physical CPU workers were active under the device's safety cap, 100 logical nonce lanes were progressing, lane and worker accounting both passed, and the thermal policy reported LIGHT status.

These are good operational signals for peer synchronization and local SHA256d work. They do not prove a locally found block or payout. The report showed no block candidate.

## Audit findings and v3.1.2 changes

### 1. Mining AI sample versus live scanner counters

The scanner publishes progress approximately every 250 ms. The AI worker-tuning loop samples approximately once per second. Therefore, the reported AI counter 50,626,560 and later live scanner counter 63,864,832 can legitimately differ even for the same candidate. This is a sampling-time difference, not by itself evidence of skipped nonce work.

The previous report did not show the sample's exact candidate identity, sample counter, monotonic elapsed time, rate, or age. v3.1.2 stores the exact values on each immutable AI decision and includes a diagnostic comparison:
- same candidate: show live count and hashes advanced since that AI sample;
- different candidate: explicitly mark the counters as not comparable;
- live count lower than the sample for the same candidate: report a counter regression for investigation.

A new test verifies that exact candidate id and counter values survive into the decision, and another rejects candidate counters outside the uint32 nonce domain.

### 2. Hashrate labels

The scanner's displayed rate is candidate-local cumulative-average H/s. Session total hashes include all candidates in the session. Dividing session hashes by wall-clock session duration gives a different metric and includes peer connection, header synchronization, safety pauses, and candidate transitions.

v3.1.2 labels these separately:
- current candidate scan cumulative-average hashrate;
- session total SHA256d hashes;
- session wall-clock average hashrate, explicitly including connection/sync/safety-pause time.

### 3. Full uint32 nonce coverage

The existing scanner partitions the uint32 nonce domain into 100 disjoint arithmetic lanes and uses globally unique batch tickets. Every batch's count is accounted to its lane and physical worker. A scan is marked FULL_NONCE_SPACE_EXHAUSTED only after workers finish and aggregate, per-lane, and per-worker totals match the exact planned domain without cancellation.

The current tests include a production-batch walk proving each lane's ordinal sequence is continuous and the complete uint32 domain is covered exactly once. This consensus-neutral scheduling design is retained. Do not weaken the full-coverage check, silently wrap nonce values, or label a cancelled scan as fully exhausted.

### 4. Candidate and block construction

The Direct P2P phone mode builds a coinbase-only candidate from the selected header-chain tip. It does not obtain a complete mempool, historical block bodies, UTXO set, or every transaction script. It therefore cannot truthfully report mempool fees or claim full-node validation. The optional Bitcoin Core getblocktemplate/RPC path is separate and requires the user's own synchronized Bitcoin Core node.

The coinbase-only path should continue to be tested against Bitcoin Core regtest for serialized block acceptance. Keep the exact target from validated Mainnet nBits; the AI must never lower the network target or substitute a forecast target.

### 5. P2P and chain model

Keep these fail-closed requirements:
- two independently grouped peers must verify selected-tip ancestry;
- at least one block-serving peer must remain available;
- a changed/competing valid tip cancels stale work and forces revalidation;
- peer cooldown/backoff and no-progress header-sync guard stay enabled.

Current header synchronization validates a sequential selected ancestry and does not implement a complete fork-DAG/reorganization manager. A future reorg-aware chain-work manager is a separate major enhancement: stage competing branches, validate every contextual header and proof of work, compare cumulative chainwork, commit a winning branch atomically, and never resume mining until independent peers confirm the selected best-work chain. Do not ship a partial fork-switch implementation.

### 6. Device safety and performance

Physical CPU workers are not logical nonce lanes. The current Android/OEM thermal worker cap must always override AI tuning. The observed six-worker cap at LIGHT thermal status is not a defect and must not be bypassed to force all eight cores. Improve sustained performance only with measured per-worker trials, thermal headroom, battery and temperature safeguards, and stable soak measurements.

## Acceptance gates

### Source and automated tests
- JVM tests, lint, host native CTest, and Bitcoin Core regtest block-acceptance test all pass on the exact branch head.
- Candidate sample identity/counters and uint32 counter bounds tests pass.
- Existing full uint32 lane/batch accounting tests remain unchanged and pass.
- Native SHA256d scalar/ARM self-tests and target comparison tests pass.
- P2P quorum, peer quarantine, selected-tip proof, no-progress guard, stale-tip cancellation, and block relay tests pass.
- APK native ELF and stored-library ZIP alignment checks pass for arm64-v8a and x86_64.

### Real-device Mainnet soak after installing v3.1.2-test
- Verify two independent peers and at least one block-serving peer continuously.
- Verify selected tip and candidate parent identity remain consistent; any competing tip cancels and rebuilds work.
- Capture reports after startup, at least 30 minutes, and a longer multi-hour soak.
- Confirm AI sample candidateId equals the live candidate while on the same candidate; the reported live-minus-sample delta is non-negative and plausible for the sample age.
- Confirm candidate scan count never exceeds 4,294,967,296; lane sum and worker sum equal the candidate count at every snapshot.
- Observe at least one full uint32 nonce-space exhaustion, exact FULL_NONCE_SPACE_EXHAUSTED status, and ExtraNonce rotation with candidate identity changing.
- Confirm worker count never exceeds the latest safety allowance and automatically reduces on thermal/power events.
- Record phone temperature, battery behavior, app foreground/background behavior, process restarts, and peer recovery.
- No block or payout is claimed unless a complete candidate is accepted by the Bitcoin network and independently observed in the selected chain.

## Version and artifact notes

v3.1.2 QA configuration: versionName 3.1.2-test, versionCode 27, package com.lottery.miner.v312test. The QA build uses an ephemeral QA-only signing identity and is not a production signing key. The production release remains unsigned until protected release signing credentials are configured. Back up app data before migration; peer IP cache is intentionally not migrated and should be rediscovered.

## Probability and realistic limits

The supplied rate was about 50.86 MH/s, with a report-derived expected block interval of roughly 388 million years and a 24-hour chance around 7.052e-10 percent at that measured rate. These are statistical estimates, not expected payout dates or guarantees. Software tuning cannot turn a phone CPU into ASIC-scale Bitcoin mining. Faster hashes improve the probability linearly, but do not make a low rate competitive with the global network.

## Completion boundary

CI can verify deterministic tests, native code, block construction on regtest, packaging, and APK integrity. Only a physical phone on its actual network can verify current TCP/8333 reachability, live independent peers, real thermal behavior, and a sustained Mainnet session. The app is not a full validating Bitcoin node and should not be described as one.
