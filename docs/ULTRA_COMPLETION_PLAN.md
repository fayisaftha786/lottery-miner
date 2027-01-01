# Lottery Miner — Ultra Completion Plan

Status: engineering roadmap, not a claim that the app is production-complete.
Baseline: v3.1.6 Active Cooling PR head `46557ffef8a5714d5c22978387fa88c537da5006`.
Target device: Vivo V40 Pro, Android 16, arm64-v8a, 8 CPU cores.

## Completion definition

The app is complete only when source-level tests, CI artifacts, installation/upgrade checks, and real-device verification all pass. A successful CI build does not prove Mainnet block discovery, payout, thermal endurance, carrier TCP/8333 reachability, or production signing.

## Phase 0 — Thermal recovery diagnostics (current patch)

- Preserve every existing thermal, battery, and emergency stop.
- Distinguish `WAITING_FOR_COOLING` (recovery condition not met; timer not started) from `RECOVERY_TIMER_RUNNING` (stable-cooling delay actively counting down).
- Never report a fictitious remaining countdown while headroom/status is outside the recovery boundary.
- Regression test the reported 0.81 headroom case with OEM LIGHT=0.80, MODERATE=0.90 and 0.02 hysteresis margin.
- Verify Active Cooling remains opt-in and bypasses only the OEM LIGHT-only cap; MODERATE/SEVERE and battery protections remain in force.

Acceptance: JVM tests and CI pass; device report clearly shows the correct recovery state.

## Phase 1 — Worker governor and AI tuning

- Verify worker caps against real Android thermal status, OEM thresholds, battery policy, and requested worker count.
- Benchmark 1/2/4/6/8 workers only when the live safety policy allows them.
- Use sustained, cooled measurement windows; discard thermally contaminated or stale samples.
- Retain a configuration only when measured throughput improves by the configured margin and remains stable.
- Report per-stage temperature, headroom, thermal status, duration, average MH/s, hashes, and rejected/accepted reason.
- Keep 100 logical nonce lanes distinct from physical CPU workers.

Acceptance: no safety override, no stale candidate sample, exact lane/worker accounting, repeatable sustained device benchmark.

## Phase 2 — Direct P2P correctness and resilience

- Preserve Mainnet genesis anchoring, proof-of-work, linkage, timestamp, difficulty and cumulative-work checks.
- Exercise peer loss, reconnect/backoff, independent network-group quorum, stale candidate cancellation and reorg recovery.
- Test header journal truncation, corruption, restart recovery and bounded replay.
- Test full uint32 nonce exhaustion, ExtraNonce rotation, candidate identity changes and exact per-lane/per-worker totals.
- Relay only a locally assembled block that passes local structural, Merkle, coinbase, payout-script and target checks.
- Clearly label Direct P2P as header-only and coinbase-only; do not imply full-node validation or mempool fee inclusion.

Acceptance: deterministic JVM/native tests, regtest relay/acceptance tests, and a real-device multi-peer soak. No quorum weakening.

## Phase 3 — Bitcoin Core mode

- Require the user's own fully synchronized Mainnet Bitcoin Core node for full transaction-template mode.
- Validate RPC transport and credential handling; remote RPC must use a private network with authenticated TLS.
- Verify getblocktemplate/proposal handling, stale-template rejection, fee/transaction/weight accounting and submitblock result classification.
- Keep Core mode separate from Direct P2P mode and make mode limitations explicit.

Acceptance: Bitcoin Core regtest acceptance tests plus a real Android 16 test against the user's configured node. Do not claim full validation when only header sync is active.

## Phase 4 — Android lifecycle and endurance

- Test foreground-service start/stop, notification permission, wake-lock release, Doze, screen-off, app process death and reboot recovery.
- Test Wi-Fi/mobile-network transitions, DNS failure, TCP/8333 blocks, peer timeouts and reconnect backoff.
- Run 30-minute, 2-hour and 6-hour device soaks while recording temperature, Android thermal status/headroom, battery, worker count, H/s, session hashes and disconnects.
- Ensure stop/pause controls are immediate and all resources are released.
- Do not promise mining continues through Android/OEM forced process termination.

Acceptance: repeatable Android 16 device logs with no accounting mismatch, uncontrolled heat, stuck service or unrecoverable network state.

## Phase 5 — Release engineering

- Run all JVM, host-native, regtest, lint, APK assembly, ABI and 16 KB alignment checks.
- Verify application ID, versionCode/versionName, backup migration direction, permissions and release/debug separation.
- Configure production signing only through protected repository secrets; never commit signing keys or passwords.
- Verify release signature, checksum, install, upgrade and rollback/migration behavior.
- Publish only after signing and all release gates pass.

Acceptance: production-signed APK with recorded checksum and successful install/upgrade verification. An unsigned release artifact or ephemeral QA-signed APK is not a production release.

## Device report checklist

- App/version/build type and source commit.
- Android version, ABI, core count.
- Native backend and runtime self-test.
- P2P mode, peer count, block-serving peers, network-group diversity and quorum.
- Selected validated header, journal validation state and reorg state.
- Candidate identity, ExtraNonce, nonce coverage and hashes.
- Lane sum equals candidate hashes; worker sum equals candidate hashes.
- Current candidate rate, session total hashes and wall-clock average clearly separated.
- Thermal status, headroom, OEM thresholds, battery temperature/level, Active Cooling state, governor state and recovery timer state.
- AI sample candidate identity, sample age and live-counter delta.
- Block candidate, relay outcome, peer rejects and independently observed confirmation.
- Payout status explicitly distinguishes no candidate, local candidate, relayed block, accepted block and confirmed payout.

## Non-goals / honesty constraints

- Do not change Bitcoin's Mainnet target or proof-of-work rules.
- Do not fabricate hashrate, block odds, peer acceptance, block discovery or payouts.
- Do not force eight workers or bypass MODERATE/SEVERE/battery safety.
- Do not describe phone-scale CPU mining as a practical income source.
- Expected block interval is statistical and must be recalculated from the current target and measured hashrate.
