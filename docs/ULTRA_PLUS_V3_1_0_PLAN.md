# Lottery Miner v3.1.0 Ultra+ — Engineering Plan

## Objective

Deliver one coherent reliability update after the v3.0.8 real-device reports. The goal is truthful lifecycle visibility, correct idle-state reporting, robust reconnect diagnosis, and regression protection—not an artificial increase in Bitcoin block probability.

## Audit findings driving this release

1. A diagnostics export from a fresh app process can occur before BitcoinP2pSoloEngine.start() invokes P2pSoloState.reset(). In that state candidate height is zero, scan status is NOT_STARTED, and lane/worker arrays are empty. The previous exporter classified those default empty arrays as MISMATCH, which is a false alarm rather than evidence of lost hashes.
2. Candidate aggregate/lane/worker counters are captured together in one synchronized snapshot. Mining AI opportunity telemetry is independently sampled and timestamped; it must not be mistaken for the same instant as the candidate snapshot.
3. A stopped/never-started report with zero peers and no P2P log entries does not prove reconnect failed. The engine starts only after the user invokes Start Mining; the report must state whether that session ever started.
4. A live candidate with missing arrays, invalid counts, or unequal sums must still report MISMATCH. The idle-state fix must not weaken this invariant.

## Release workstreams

### A. Session lifecycle and startup observability
- Publish explicit phases: NOT_STARTED, STARTING, INITIALIZING_NATIVE, CONNECTING_PEERS, SYNCING_HEADERS, READY, MINING, SAFETY_PAUSED, RECOVERING_PEERS, STOPPING, STOPPED, and ERROR.
- Capture session start/end timestamps and terminal error text.
- Distinguish a never-started app from a stopped session, active connection attempt, sync, safety pause, peer recovery, and terminal failure.

### B. Truthful candidate accounting
- Treat accounting as NOT_APPLICABLE until a candidate scan exists.
- Report PASS only when an actual candidate's 100 logical lane counts and physical-worker counts each reconcile with aggregate candidate hashes.
- Preserve MISMATCH for malformed or missing counters after a candidate has started.
- Keep logical nonce lanes distinct from physical CPU workers.

### C. Device report quality
- Show N/A rather than invented zero-percent coverage when no candidate exists.
- Suppress a fictitious candidate worker allocation in the idle state.
- Include session lifecycle and start/stop/error context while retaining privacy-safe wallet masking.
- Keep the independently timestamped AI sample separate from the current candidate snapshot.

### D. P2P recovery and chain safety
- Treat cached peer IPs as untrusted hints only; every reconnect requires a fresh live handshake.
- Preserve network-group diversity, independent selected-header ancestry validation, and at least one connected block-serving peer before work resumes.
- Continue cancelling stale candidate work on a Mainnet tip change or loss of quorum/block-serving capability.
- Keep retry budgets and backoff bounded per connection pass. Never mine on an unverified or stale chain.

### E. Hashing and consensus invariants
- Keep Bitcoin SHA-256d as the only executable proof-of-work algorithm.
- Keep the exact active Mainnet target and full uint32 nonce domain. No alternate equation, synthetic winning hash, target reduction, or simulated hashrate.
- Require aggregate, 100-lane, and worker accounting to reconcile at scan completion.
- Preserve host native tests and Bitcoin Core regtest block-acceptance integration.

### F. Mobile safety
- Keep Android thermal headroom thresholds, categorical thermal state, battery limits, stable-cooling hysteresis, and prompt worker reductions.
- Do not force all eight workers when OEM policy caps them.
- Report missing sensor values as unavailable, not fabricated measurements.

### G. Packaging and migration
- Build v3.1.0 with versionCode 25 and side-by-side QA package com.lottery.miner.v310test.
- Permit one-way backup restore from production and QA packages through v3.0.8-test into v3.1.0-test.
- Keep production signing isolated; an unsigned release artifact must never be labelled production-ready.

## Acceptance gates

1. Fresh/idle report: lifecycle NOT_STARTED; candidate coverage and accounting NOT_APPLICABLE; no false MISMATCH.
2. Started candidate with zero batches: lane and worker accounting PASS with correctly sized zeroed arrays.
3. Corrupt or missing lane/worker counters after candidate start: the corresponding accounting reports MISMATCH.
4. Lifecycle regression test covers startup, peer recovery, terminal error, and stopped session.
5. All JVM tests, lint, host native CTest, Bitcoin Core regtest acceptance, release/debug assembly, signing-state checks, ABI checks, and 16 KB alignment checks pass on the exact commit.
6. Real-device report after installation confirms lifecycle, reconnect, quorum, header sync, lane/worker accounting, thermal policy, and measured hashrate.
7. No block discovery or payout claim unless a locally found block is independently observed and confirmed on Mainnet.

## Explicit non-goals

- Do not claim that a phone can compete with Bitcoin ASIC farms or that this release materially increases block probability.
- Do not bypass carrier/router/firewall restrictions on outbound TCP/8333.
- Do not claim full-node validation: the direct-P2P engine remains a header-chain verifier and coinbase-only candidate builder, not a full UTXO/script-validating node.
- Do not change Bitcoin consensus, Mainnet difficulty, subsidy, or payout rules.


---

# v3.1.1 follow-up — persistent peer-failure rotation

## Device finding

The v3.1.0 device report showed the same previously handshaken numeric endpoints being attempted before DNS discovery on repeated recovery passes. During independent selected-tip verification, a peer then failed with a transport error such as Broken pipe. The engine closed and removed the live socket, but the endpoint remained in the persistent handshake cache. The next recovery pass could therefore select the same endpoint again.

A zero continuation-header count is not itself a peer failure: a peer can echo the selected tip and return no newer headers. Diagnostics now state this as “selected tip echoed; no newer headers”.

## v3.1.1 changes

- Add a bounded, app-private quarantine sidecar for failed endpoints. It persists through process restarts and is separate from the trusted header journal.
- Evict failed endpoints from the successful-handshake cache and filter them from DNS results while the cooldown is active.
- Start cooldown at two minutes, double it for repeat failures within a retained 24-hour failure-history window, and cap it at 30 minutes. Expiry permits rediscovery; this is not a permanent ban. Successful relay handshakes clear the failure history.
- Apply the same temporary exclusion to peers that do not advertise NODE_NETWORK or NODE_NETWORK_LIMITED. They may still assist header ancestry checks in the current session but are not remembered as usable block-relay candidates.
- Clear the cooldown after a successful block-serving handshake.
- Keep the independent selected-tip quorum, network-prefix grouping, full header proof-of-work/contextual checks, final exact-tip reconfirmation, and block-serving requirement unchanged.
- Give the v3.1.1 QA app a new package ID to avoid debug-key upgrade conflicts; allow a one-way v3.1.0 QA backup import and test it.
- Reject a full 2,000-header response that provides no new validated headers, while permitting short selected-tip echo responses. This prevents a broken peer from causing an unbounded sync loop on the same locator.

## v3.1.1 acceptance tests

1. A failed cached endpoint is removed from the cache and is absent from load() during cooldown.
2. A newly constructed cache object still observes the quarantine, proving process-restart persistence.
3. Expired quarantine permits a later DNS result to be attempted again.
4. Repeated failures apply bounded exponential cooldown; a successful handshake clears the quarantine.
5. Malformed quarantine records do not suppress valid addresses.
6. Failed and header-only peers do not become remembered block-relay candidates.
7. A successful short peer tip echo with no newer headers remains valid evidence only when it contains the required selected-tip proof; an empty response still cannot pass quorum. A full 2,000-header batch with zero continuation headers is rejected as no progress.
8. No work resumes with fewer than two independently confirmed peers or without a block-serving peer.
9. v3.1.0-test backup is accepted by v3.1.1-test; reverse migration to v3.1.0-test or production stays rejected.

The CI build and unit tests do not replace a real-device TCP/8333 retest. Mobile-carrier restrictions, current peer uptime, device thermal behavior, and actual mining progress must still be confirmed on the phone after installing the v3.1.1 QA APK.
