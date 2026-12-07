# Lottery Miner Ultra Upgrade Plan

Status: proposed engineering plan; not an implementation or a claim of Mainnet payout readiness.

## 0. Baseline and architecture decision

The current default `main` README describes an Android CPU miner using Stratum V1 with CKPool. It explicitly says ordinary accepted shares are not a payout and that a solo block must be found and accepted. The repository also has separate direct-P2P / phone-only experimental work on feature branches and PRs. These architectures must not be mixed or presented as equivalent.

**Recommended product shape: two explicitly separated modes**
1. **Pool-assisted solo (practical phone mode):** Stratum V1 solo endpoint, with pool-issued jobs and pool-side block submission/acceptance. UI must distinguish accepted shares from a found block and reward.
2. **Direct Bitcoin Core solo (advanced mode):** only enabled when a trusted, synchronized Bitcoin Core mainnet node/template service is configured. Keep node RPC credentials off the phone; use a private authenticated HTTPS/VPN bridge if needed. Never expose Bitcoin Core RPC publicly.
3. **Phone-only P2P experiment:** keep labelled experimental until it has complete block-template construction and authoritative full-node validation. Header quorum and explorer checks are not full consensus validation.

Do not silently switch modes or claim that P2P header sync is equivalent to a full validating node.

## 1. Correctness gates before performance work

- Freeze and record the exact branch, commit, app version, ABI, build variant, and wallet-address network.
- Add/retain independent SHA-256d known-answer tests, including Bitcoin genesis header and randomized differential vectors.
- Test exact 256-bit target comparison at target-1, target, and target+1 boundaries.
- Test nonce wraparound, extranonce rollover, timestamp refresh, version rolling, job-generation cancellation, and stale-job rejection.
- Prove worker nonce ranges are disjoint and collectively cover the intended 32-bit nonce domain; test no duplicate or skipped ranges under cancellation/restart.
- Verify that the exact best nonce and exact 32-byte hash remain paired; never use rounded floating-point difficulty for target acceptance.
- Separate benchmark counters from mining-session counters and pool-accepted share counters.

**Gate:** all native/JVM tests pass; no unexplained counter mismatch; no false accepted-share or block status.

## 2. Adaptive native SHA-256d engine

- Detect ARMv8 SHA-2 support at runtime; execute the ARM crypto path only after a known-answer self-test. Preserve a tested scalar fallback.
- Inspect the hot loop for avoidable allocation, repeated message schedule work, JNI crossings, locks, and progress callbacks.
- Reuse SHA-256 midstate only for header bytes that are invariant for the current job. Recompute all dependent data when merkle root, version, nTime, or other header fields change.
- Use bounded batches and per-worker buffers; keep progress callbacks outside the inner hash loop.
- Preserve exact target comparison and endianness rules.
- Compare single-state and any paired/two-lane path on-device; enable an alternative only when repeated median measurements show a real improvement and all differential tests pass.

No alternate equation can reduce Bitcoin's consensus work. Optimizations may reduce local overhead per valid SHA-256d hash; they do not change the network target or success probability per hash.

## 3. Measured worker scheduler (1–8 physical workers)

- Benchmark 1, 2, 4, 6, and 8 physical workers after warm-up, with randomized/reversed trial order and at least three scored rounds.
- Report median and spread, not only peak hashrate.
- Run a 30–60 minute sustained test and measure 5-minute/30-minute rate, thermal state, battery temperature, battery drain, stop latency, and crashes.
- Select the fewest workers within a measured tolerance of the best sustained throughput, rather than forcing all cores.
- Reduce workers on thermal/battery pressure; pause on missing critical telemetry or unsafe device state.
- Treat Android thermal APIs as signals, not guarantees. Do not promise safe operation under all conditions.

100 logical lanes are partitions only. They are not 100 physical workers and do not create extra compute capacity.

## 4. Job/template lifecycle and stale-work control

For Stratum mode:
- Validate `mining.notify`, `mining.set_difficulty`, extranonce parameters, and server responses.
- Apply staged difficulty only to the correct next job.
- Honour `clean_jobs`; cancel stale jobs promptly.
- Track each submitted share by connection/job/session identity. Unknown responses remain unknown; only explicit valid acceptance increments accepted shares.
- Add bounded reconnect/backoff and reset all session-scoped state after reconnect.
- Add TLS only for documented pool TLS endpoints, with normal certificate and hostname validation; never use trust-all certificates.

For Bitcoin Core solo:
- Use `getblocktemplate` from a synchronized Mainnet node, including required transactions, fees, version rules, target, time constraints, and witness commitment data.
- On a candidate, serialize the complete block and submit via `submitblock`.
- Interpret the node's actual result: JSON null means accepted by that node; a rejection string is a rejection reason. Follow with active-chain checks.
- Do not call a candidate accepted based only on local PoW, peer `inv`, `getdata`, or explorer indexing.

## 5. Direct-P2P experiment hardening

- Keep the P2P client fail-closed when peer quorum, ancestry, or freshness checks fail.
- Persist a reorg-capable header DAG or defer candidate construction to the trusted Bitcoin Core node; a single selected header chain without a fork DAG is not enough for robust reorg handling.
- Do not claim full validation without block-body, transaction, script, UTXO, deployment/activation, and contextual consensus checks.
- Ensure candidate block construction includes all template-required transactions and witness commitment when applicable. Coinbase-only construction is a restricted template, not a general template engine.
- Parse and surface peer reject reasons; distinguish local validation, relay, node acceptance, active-chain inclusion, and payout states.

## 6. Payout address and reward verification

- Validate the configured address for Bitcoin Mainnet and derive the exact output script.
- Display a masked address and an explicit address-confirmation screen before mining.
- Verify the coinbase output script and amount against the configured payout destination and applicable subsidy plus included transaction fees.
- Do not store seed phrases, private keys, or wallet passwords.
- Use truthful states: LOCAL_CANDIDATE, SUBMITTED, NODE_ACCEPTED, ACTIVE_CHAIN, IMMATURE, MATURE, REJECTED, ORPHANED, WALLET_VERIFIED.
- Coinbase maturity is reached at 100 active-chain confirmations. A mature explorer result is still not proof that the user's wallet controls or has credited the output; confirm independently in the wallet.
- Recheck active-chain status to detect reorgs. Keep explorer sources observational, not consensus authority.

## 7. Network, security, and reliability

- Keep pool credentials minimal; never request or store wallet secrets.
- For node RPC, never embed credentials in the APK or expose RPC to the public internet. Prefer a user-controlled node behind a private VPN/tunnel and authenticated TLS bridge.
- Add request timeouts, retry budgets, exponential backoff, cancellation, and bounded queues.
- Redact payout addresses in diagnostic exports by default.
- Ensure foreground-service lifecycle, stop action, process death recovery, and durable diagnostics are tested.
- Show network mode, connection security, job age, last accepted share time, current target source, and verification level clearly.

## 8. Benchmarks and probability reporting

For Bitcoin difficulty D, approximate expected hashes per block are D × 2^32. At measured hashrate H, mean waiting time is D × 2^32 / H. For interval t, the Poisson approximation for at least one block is 1 - exp(-H × t / (D × 2^32)).

- Fetch current difficulty/network parameters from a timestamped source; mark stale or unavailable data explicitly.
- Use measured sustained hashrate, not an assumed peak.
- Label probability as statistical, never as a guarantee.
- Show solo block chance separately from pool share acceptance and pool payout rules.
- Do not imply that accepted shares increase solo block odds; they are evidence of work, not proportional earnings in a solo arrangement.

## 9. CI, release, and physical-device acceptance

CI must run:
- Native C tests and sanitizer-capable host tests where supported.
- JVM unit tests and Android lint.
- Debug and release APK assembly.
- ARM64 native known-answer/self-test checks and ABI verification.
- 16 KB ELF/APK alignment checks.
- Artifact integrity and signature verification.
- Regression tests for target boundaries, nonce partitioning, stale jobs, reconnects, payout parsing, maturity, reorg/orphan states, and RPC response classification.

Physical-device gate:
- Identify exact APK commit and package version.
- Run 1/2/4/6/8 worker benchmark and sustained soak test on the target Android phone.
- Confirm actual ARM SHA2 path selection through diagnostics.
- Verify live pool job reception and accepted-share counters only if pool mode is used.
- Verify direct node submission only against a user-controlled synchronized Bitcoin Core Mainnet node.
- Test network loss, process restart, manual stop, thermal throttling, and payout-address mismatch.
- Do not claim a production-ready payout path until an actual accepted Mainnet block and wallet receipt are independently verified.

## 10. Delivery order and stop/go criteria

1. **Audit/freeze:** record current main and experimental branch status; choose mode boundaries.
2. **Correctness:** close native hashing, nonce partition, job lifecycle, and payout state test gaps.
3. **Performance:** ARM SHA2 and measured adaptive worker scheduler; accept only repeatable gains.
4. **Template and consensus:** harden Stratum jobs; implement Bitcoin Core template/submitblock path only with a trusted node.
5. **Payout and UI:** address confirmation, truthful state machine, reorg-aware tracking, diagnostics.
6. **CI/release:** green CI, signed installable artifact, checksum and commit provenance.
7. **Device validation:** sustained measurements and real network verification.

A phase is not complete merely because it compiles. Each phase requires its stated tests and evidence. No hashrate multiplier, block discovery, or payout is guaranteed.
