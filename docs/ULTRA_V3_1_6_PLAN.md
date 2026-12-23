# Ultra plan — v3.1.6 hardening (stacked on PR #79 / v3.1.5)

## What the maths allows (and does not)
- Each SHA256d hash is an independent trial that succeeds with probability `target / 2^256`.
  No ordering of nonces, no AI policy and no "lucky range" changes that probability.
  The only lever on block chance is **sustained device hashrate**:
  `blocks/day ≈ device H/s ÷ network H/s × 144`.
- At the ~38 MH/s measured on the test phone, the expected interval is hundreds of millions of
  years at current difficulty. Nothing in this release changes that, and none of the telemetry
  pretends to.

## What the AI/engine can honestly improve
1. Sustained hashrate without thermal collapse (item B).
2. No stale work, no background kills (item C).
3. Valid, fee-aware template when the user's own Bitcoin Core node is used (item D).
4. Truthful telemetry: device vs network figures cannot be confused (items A/E).

## Changes
| # | Change | Engine behaviour changed? |
|---|--------|---------------------------|
| A | `NetworkHashrateEstimator`: one arithmetic for difficulty-implied network hashrate, device share, expected blocks/day; labels say *device = measured*, *network = difficulty-implied estimate, not a measurement*. `MiningAiDecision.networkHashrateBasis`. | No |
| B | Sustained 4/6/8-worker test (`ThermalRecoveryBenchmark` + `MultiCoreSha256dBenchmark.runSustained`): multi-slice stages expose heat loss; every stage waits for a cooldown (≥30 s rest + battery temperature back within 1 °C of idle, max 90 s extra); uncooled stages are shown but never scored; ≥2 cooled stages per count are required; stages the live thermal/power cap forbids are skipped, never forced. No setting changes unless a recommendation exists. | No (advisory; fills the CPU-threads field only) |
| C | Optional, user-approved battery-optimization exemption button (sideloaded QA build; not for Google Play). | No |
| D | Core mode: BIP22 `getblocktemplate` **proposal** pre-validation of the exact assembled block (everything except PoW) before hashing starts; definite rejection / stale reply never starts a scan (bounded retries, then a clear error); a node that cannot answer does not block mining. Fee, transaction-count, subsidy and weight telemetry from the template. | Adds a pre-scan check in Core mode only |
| E | Core mode session hash counter is derived from the candidate's scanner counter (previously it could reset to zero if a snapshot was published before the first progress callback), and a previous candidate's scanner accounting is no longer reused. | Telemetry only |

Direct P2P mode is unchanged: header-only, coinbase-only, no mempool fees.

## Not done in this release (honest list)
- `CandidateTelemetry` exists and is tested but is **not yet wired** into the P2P engine; the P2P
  engine already uses one scanner callback for both the AI and the report (v3.1.2/3.1.5 work).
- No physical-device soak of the sustained test or the Core proposal path.
- Version name/package are intentionally **not** bumped here, to avoid touching the one-way
  backup-migration rules of v3.1.5; bump when #79 ships.
- Production signing is still not configured.

## Acceptance gates
1. CI green: JVM tests (new: `NetworkHashrateEstimatorTest`, `CandidateTelemetryTest`,
   `ThermalRecoveryBenchmarkTest`, template telemetry/proposal tests), lint, regtest.
2. Regtest acceptance: Bitcoin Core returns `null` for the app's proposal and a non-null reason for a
   proposal with a corrupted Merkle root.
3. Device: run the sustained test twice on the Vivo V40 Pro from idle; confirm the recommendation is
   stable and never exceeds the live thermal cap. Run Core mode against your own synced node and
   confirm "Block validation by your Core node: … validated".

## F. 2-way interleaved ARM SHA2 scan loop (speed only, odds unchanged)

The ARM SHA2 instructions of one hash form a long dependent chain, so one nonce at a time leaves the
CPU's SHA unit partly idle. `compress_arm2` runs two independent nonces in one instruction stream.

Safety gates (all evaluated at app start, any failure keeps the previous single-nonce loop):
1. `compress_arm` must already pass the genesis + known-answer self-test.
2. The pair loop must be bit-identical to the single loop (hits and their order, overflow count, best
   nonce/difficulty, best hash bytes) over odd/even/zero/one counts, strides and 32-bit wrap-around.
3. It must be at least 3% faster than the single loop when timed on the device (best of 4 alternating runs).

Found-block handling is unchanged: both loops call the same `record_digest()` in nonce order.
Verified off-device: pair logic on x86 (mutation-tested), `compress_arm2` against `compress_arm` and the
scalar reference on 20000 random inputs through a software NEON emulator, and a real aarch64
cross-compile (no stack spills, the two sha256h/h2 chains interleave). Not verifiable here: actual
speed-up, which is why gate 3 decides on the phone. The device report shows which loop is active.
