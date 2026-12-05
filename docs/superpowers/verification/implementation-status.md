# Lottery Miner — Source and Verification Status

**Latest engineering update:** 2026-12-05
**Working branch:** `main`
**Target app version:** 2.5.8 (versionCode 15)
**Current status:** v2.5.8 peer-relay availability gate implemented in the working tree; CI and physical-device verification pending. This is not a release approval.

## v2.5.6 P2P recovery work

- DNS candidate selection first chooses distinct network groups across all configured seeds, then appends at most one fallback IP per selected group. A failed IP can therefore be retried without counting two same-group peers toward quorum.
- One recovery attempt is bounded to 24 address attempts across at most 12 network groups. Each socket uses a 5-second TCP connect timeout and an 8-second version/verack handshake timeout, preventing the former unbounded serial candidate scan from running through up to 128 slow handshakes.
- Recovery logs the candidate-address count, distinct network-group count, TCP/8333 attempt budget, and each per-address failure. If quorum cannot be established, the error explicitly identifies DNS, carrier, router, or firewall restrictions as possible causes and keeps mining paused.
- Added deterministic JVM tests for network-group diversity, same-group fallback ordering, cross-seed address deduplication, and group/fallback limits.

**Verification gate:** `git diff --check` passed in the project sandbox. That sandbox does not have Java or an Android SDK installed, so no local Gradle/JVM/Android build was run there. The GitHub Actions workflow must pass before the source change can be treated as build-verified. The phone must still demonstrate two independently verified peers on its real network; the code change cannot bypass a carrier/router blocking outbound TCP/8333.

---


**Baseline audit date:** 2026-12-02  
**Audited main commit:** `73578957308c8aba1f71ab87f395b0fa0fb1136c`  
**Baseline app version:** 2.0 (versionCode 2)  
**Baseline CI run:** [#1612 / 46891377564](https://github.com/fayisaftha786/lottery-miner/actions/runs/46891377564)  
**Current engineering branch:** `fix/ultra-p2p-completion`  
**Status:** implementation and verification in progress; do not treat this document as a release approval.

## Product mode

The current product path is **direct Bitcoin Mainnet P2P only**. It does not mine through Stratum, CKPool, a pool, a gateway, a proxy, a cloud worker, or a remote hashrate provider. SHA-256d is the only installed mining algorithm. The device supplies at most eight physical CPU workers; the 100 nonce lanes are partitions of the 32-bit nonce range, not extra processors.

## Audited implementation on main

The baseline source contains:
- Native C/JNI SHA-256d scanning, Bitcoin genesis self-test, independent fixed test vectors, exact target comparison, runtime ARM SHA-2 detection, and scalar fallback.
- Kotlin strided nonce partitioning and batch-ticket scheduling across 100 logical lanes, with 1–8 physical worker threads.
- Per-candidate, per-lane, per-worker, and session hash accounting.
- Bitcoin Mainnet P2P handshake/framing, DNS seed discovery, network-prefix-diverse peer quorum, header synchronization, contextual proof-of-work/linkage/time/difficulty/version checks, persistent header journal, heartbeat, reconnect, stale-work cancellation, and higher-work ancestry revalidation.
- Coinbase-only block candidate construction, local candidate checks, P2P inventory announcement/getdata response, and read-only two-explorer payout observation.
- Battery/thermal safety, foreground service, single-worker and multi-worker local SHA-256d benchmarks, diagnostic export, and payout watch.

## Important limits

This application is **not a full Bitcoin validating node**:
- It does not validate historical block bodies, every transaction/script, the UTXO set, or a complete fork/reorganization DAG.
- Candidate construction uses a coinbase-only block template. It does not include mempool transactions or fees and is not a general-purpose block-template engine.
- A local PoW hit, P2P `inv`, a peer `getdata` request, or an explorer record does not prove active-chain acceptance or wallet receipt.
- Header agreement among a small number of peers is a useful safety check, not a trustless substitute for full node validation.
- Bitcoin's consensus target is unchanged by phone-side code. No alternate formula, lane count, or worker scheduler guarantees block discovery.

## Current completion branch changes

The `fix/ultra-p2p-completion` branch adds:
- Exact expected nonce-count calculation and overflow-checked batch-ticket totals.
- A coverage predicate requiring the expected aggregate count, every exact lane count, and consistent non-negative physical worker counters.
- A regression test traversing the full production 100-lane / 32,768-batch plan and proving its exact `2^32` total and final uint32 nonce.
- Candidate height/ExtraNonce identity and explicit candidate scan outcomes, with per-candidate hash coverage in diagnostics and logs.
- Saved local benchmark restoration and thermal gating for the single-worker benchmark as well as the multi-worker benchmark.

These changes are not considered verified until the branch's CI has completed successfully. The physical device report must be compared against candidate identity, so counts from different ExtraNonce candidates are never treated as one scan.

## Build and CI baseline

Baseline run [#1612 / 46891377564](https://github.com/fayisaftha786/lottery-miner/actions/runs/46891377564) passed:
- Host-native CMake/CTest.
- JVM unit tests and Android lint.
- Release native compilation and Release APK assembly.
- 16 KB ELF/APK alignment checks.
- APK signature-state and checksum/source-commit checks.
- Debug APK assembly, debug signature/ABI checks, artifact download and integrity verification.

The protected release signing step was skipped because the repository signing secrets were not configured. Therefore the baseline Release APK is unsigned and is **not** a production-distributable signed release. Required Actions secrets are:
`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD`.

## Required release evidence

- Exact branch commit SHA, app version, ABI, build variant, APK checksum and signature state.
- Passing host-native tests, JVM tests, lint, Release/Debug assembly, native ABI and alignment checks.
- Exact test APK installed on the physical ARM64 device.
- Real 1/2/4/6/8-worker benchmark results and a sustained device soak test, with battery temperature, Android thermal status, worker count, and actual native hash counters.
- Network loss/reconnect, peer quorum recovery, clean stop/restart, and stale candidate cancellation checks.
- Any locally found block separately checked for peer/node acceptance, active-chain inclusion, maturity, and wallet receipt. These states must not be conflated.

A green CI run proves only the jobs configured for that source commit. It does not prove long-term phone safety, live peer reliability, block acceptance, payout, profitability, or block discovery.


## v2.5.7 real P2P block acceptance work

- The regtest acceptance test is upgraded from RPC `submitblock` to an actual TCP P2P session with Bitcoin Core.
- The candidate uses the app's payout/coinbase/Merkle/PoW audit, is sent as an unsolicited P2P `block` message to Bitcoin Core, and is checked in Core's active chain by exact hash.
- Mainnet remains the default network magic and enforces the Mainnet proof-of-work limit. Regtest settings are explicit test-only arguments.
- Runtime diagnostics now include bounded peer `reject` reason parsing. A reject message count is diagnostic, not proof of block acceptance; no message is not confirmation.
- This update does not change the phone's hash rate or mathematical chance of finding a Mainnet block. The app remains header-only, not a full validating node.


### v2.5.7 relay correction after CI evidence

- The first P2P test exposed a regtest-magic decode path bug; incoming frames now use the peer's selected network magic, with Mainnet remaining the default.
- The next real-Core test showed that Bitcoin Core did not issue `getdata` after this non-full-node client announced `inv`. The production miner path has therefore been changed to the documented unsolicited `block` push to peers that advertise `NODE_NETWORK` or `NODE_NETWORK_LIMITED`. The app itself still advertises no network service bits and does not pretend to be a full node.
- Peer handshake service flags are captured, and peers used for header quorum are tracked separately from peers eligible to receive a block push. Mining is held if no block-serving peer is connected.
- The updated regtest test pushes the candidate over a real P2P `block` message and checks the exact hash in Bitcoin Core's active chain. CI run #1896 passed for commit `7c18561`; physical Mainnet device verification remains separate.


## v2.5.8 relay availability safety correction

- A further source audit found that the last `NODE_NETWORK` / `NODE_NETWORK_LIMITED` peer could be removed during ancestry synchronization or a live scan while two header peers remained connected. The app could then continue hashing despite having no eligible full-node relay target.
- A single shared gate now requires both the independent header quorum and at least one block-serving peer. It is checked before/after sync, in the mining loop, during each scan progress callback, and before candidate persistence/relay.
- Removing the last block-serving peer marks mining paused, cancels the active scanner, and forces bounded peer reconnection plus independent ancestry revalidation.
- Added pure unit tests for the peer gate, including the unsafe case of two header peers with zero block-serving peers.
- App version is 2.5.8 (versionCode 15). CI and physical-device verification remain pending until the new run and a phone report complete.
