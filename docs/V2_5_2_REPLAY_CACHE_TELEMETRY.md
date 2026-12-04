# Lottery Miner v2.5.2 — truthful session-cache telemetry

Date: 2026-12-04

Android package version: 2.5.2 (versionCode 9).

## Changes

- Report `REUSED_SESSION_CACHE` when the process reuses an in-memory header chain that was previously fully replayed and independently quorum-confirmed. Do not label this event as a fresh disk replay.
- Emit the `Revalidated ... saved Mainnet headers` event only after `BitcoinHeaderStore.loadChain` actually replays and validates the disk journal from compiled Mainnet genesis.
- Rename the exported diagnostic field to `Saved journal validation/cache` so the field describes both full replay and same-session cache reuse.
- Add a process-local journal mutation generation. Each append, atomic promotion, or trailing-record repair increments it. Cached snapshots are rejected after an in-process write even if file size and modification timestamp are later restored.
- Add tests for same-size journal rewrite invalidation and for distinguishing session-cache reuse from a full replay.

## Safety and scope

The optimization remains process-local. It is not persisted across app restarts. Cold starts and any cache mismatch continue through the original strict full replay from genesis. Independent peer quorum is still required before mining resumes.

This version does not change SHA256d, nonce enumeration, target difficulty, candidate construction, P2P block relay, or payout checks. It does not turn the application into a full Bitcoin validating node.

## Verification

CI must pass migration tests, native CTest, JVM tests, Android lint, release/debug APK builds, 16 KB ELF/APK alignment, debug APK signature/ABI checks, and release artifact integrity.

Physical Android testing must confirm that reports say `REUSED_SESSION_CACHE` during cache reuse and `COMPLETE` only after an actual disk replay. Network churn and long-duration stability still require device observation.

The repository has no configured protected release signing material; a release APK produced by CI remains unsigned. The debug APK is for test installation only.
