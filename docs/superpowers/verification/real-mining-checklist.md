# Lottery Miner — Direct Mainnet P2P Device Verification

This checklist is for the phone-only direct Bitcoin Mainnet P2P build. There is no pool, Stratum session, gateway, proxy, cloud worker, or accepted-share payout model in this mode.

## Before install
- [ ] Record the exact APK source commit, app version, ABI, build variant, checksum, and signature state.
- [ ] Install only the intended artifact. A debug-signed APK is for personal testing; a production release requires the protected release key.
- [ ] Enter only a public Bitcoin Mainnet payout address. Never enter a seed phrase, private key, or wallet password.
- [ ] Start in a cool, ventilated environment with a conservative worker count and thermal limit.

## Peer and header-chain checks
- [ ] App reports direct Mainnet P2P mode and no pool/gateway.
- [ ] At least two network-prefix-diverse peers complete handshake and selected-chain ancestry checks before hashing starts.
- [ ] Header height/hash advances only after contextual header proof-of-work, linkage, timestamp, difficulty, and version checks pass.
- [ ] Header journal records are complete 80-byte headers with no uncommitted trailing bytes.
- [ ] Disconnect a peer or disable the network: the app pauses stale work, drops quorum, and reports reconnection/revalidation rather than continuing against an unverified tip.
- [ ] Reconnect: mining resumes only after independent peer quorum and ancestry revalidation.
- [ ] Force the first DNS candidate in a network group to fail: the next same-group fallback is attempted, but only one successful peer from that group counts toward quorum.
- [ ] Verify discovery diagnostics show candidate count, distinct network-group count, TCP/8333 attempt budget, and actionable errors without bypassing quorum.
- [ ] On a network that blocks outbound TCP/8333, the bounded recovery pass reports the limitation and keeps mining paused without unbounded battery-draining retries.
- [ ] Announced competing headers cancel the active candidate and invoke the higher-work ancestry recovery path.
- [ ] Do not describe header validation as full block/script/UTXO validation.

## Hash engine and nonce coverage
- [ ] Native SHA-256d self-test and known-answer vectors pass.
- [ ] ARM SHA-2 acceleration is reported only when runtime detection and self-test pass.
- [ ] Physical CPU worker count remains between 1 and 8; 100 logical nonce lanes are not described as 100 CPU workers.
- [ ] Hashrate and hashes increase only from native scanner batches.
- [ ] Candidate identity (height + ExtraNonce), candidate total, lane totals, and worker totals are shown together.
- [ ] A candidate is marked FULL_NONCE_SPACE_EXHAUSTED only when all lane counts exactly cover the uint32 domain and aggregate/worker totals agree.
- [ ] A cancelled candidate is labelled stale, interrupted, peer-paused, safety-paused, or stopped; never full exhaustion.
- [ ] A new ExtraNonce creates a new candidate identity and resets its counters.

## Thermal safety and lifecycle
- [ ] Missing battery telemetry pauses work; unsafe battery/thermal status reduces or pauses workers.
- [ ] Single-worker and multi-worker benchmarks obey the same battery/thermal guard.
- [ ] Local benchmarks run only while mining is stopped and are clearly labelled synthetic-header measurements, never live mining hashes.
- [ ] Stop mining: all scan workers terminate, live hashrate becomes zero, sockets/readers/heartbeat tasks stop, and totals stop changing.
- [ ] Restart mining: no duplicate worker pool or stale candidate survives.
- [ ] Run a monitored 60-minute soak test. Record 5-minute/30-minute rate, worker count, battery/temperature, Android thermal status, pauses, peer reconnects, and crashes.

## Candidate and payout states
- [ ] A local proof-of-work hit is labelled LOCAL_CANDIDATE.
- [ ] P2P inventory announcement and peer getdata request are recorded separately; neither means block acceptance.
- [ ] Peer/node acceptance, active-chain inclusion, explorer observation, coinbase maturity, and wallet receipt are separate states.
- [ ] Candidate coinbase output script and subsidy are checked against the configured public payout address.
- [ ] A coinbase output is not labelled spendable before the maturity threshold.
- [ ] Explorer checks are observational and do not replace a full node or wallet confirmation.
- [ ] Recheck for reorganization/orphan status; never claim a payout without independently corroborated active-chain evidence.

## CI and release gate
- [ ] Host-native CMake/CTest passes.
- [ ] JVM unit tests and Android lint pass.
- [ ] Release and Debug APK assembly pass.
- [ ] ARM64 and x86_64 native libraries are present.
- [ ] 16 KB ELF segment and APK alignment checks pass.
- [ ] Artifact checksum, source commit provenance, and signature verification pass.
- [ ] A signed distributable Release APK is produced only when protected signing secrets are configured.
- [ ] The exact built artifact passes the physical-device checklist above.

**Evidence boundary:** CI cannot prove a device's sustained thermal behavior, peer connectivity in the user's network, block acceptance, payout, or block discovery. Report device evidence separately from automated build evidence.
