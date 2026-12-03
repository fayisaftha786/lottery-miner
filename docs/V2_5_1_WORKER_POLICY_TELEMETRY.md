# Lottery Miner v2.5.1 — worker-policy diagnostics

Date: 2026-12-03

Android package version: 2.5.1 (versionCode 8).

## What changed

- Keep requested physical workers, the Android thermal-policy maximum, and the effective allowed worker count as separate live values.
- Preserve the current worker-policy reason even when the cap is non-zero (for example, eight requested but four allowed).
- Log policy transitions only when the effective policy signature changes, including the thermal category/headroom sample and reason.
- Apply the same policy telemetry during peer synchronization and header revalidation, not only when a new candidate scan starts.
- Record the first reason that cancels a candidate scan: Mainnet tip change, independent peer quorum loss, explicit stop, or worker-policy reduction.
- Use the distinct `WORKER_POLICY_REDUCED` outcome when a non-zero worker cap requires restarting the candidate with fewer physical workers.
- Include candidate worker allocation and separate lane/worker accounting PASS/MISMATCH checks in the live screen and exported diagnostics.

## Unchanged consensus and safety behavior

This release does not alter Bitcoin SHA256d, the 32-bit nonce domain, the 100 logical lane partition, Mainnet header validation, independent peer quorum requirements, block relay checks, or payout verification. Worker reductions remain fail-safe; this change makes their cause visible.

## Verification

GitHub Actions runs migration converter tests, native CTest, JVM tests, Android lint, Release and Debug APK builds, 16 KB native ELF/APK alignment, debug APK signature/ABI verification, and release artifact integrity.

A protected release signing keystore is not configured in repository Actions secrets. The CI Release APK therefore remains unsigned; the Debug APK is signature-verified for device testing.

Physical Android 16 soak testing, live peer/network stability, block acceptance, and any payout must still be checked on the device. The app remains a header/SPV client, not a full validating Bitcoin node.
