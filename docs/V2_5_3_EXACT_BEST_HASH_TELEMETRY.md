# v2.5.3 — Exact Native Best-Hash Search Telemetry

## Purpose

The native SHA256d scanner already computed the lowest hash and its diff1-relative difficulty for every completed nonce batch. The Android scanner previously discarded that result. This release carries the exact batch-best hash through JNI and retains the lowest observed hash across the mining session.

## Implementation

- Native C converts its exact 8-word best-hash comparison result to 32-byte conventional display-order big-endian bytes.
- A dedicated JNI method returns those bytes with the existing best-difficulty and best-nonce outputs.
- Kotlin compares hashes as unsigned 256-bit values by lexicographic comparison of display-order bytes. Floating point is not used to choose the best hash.
- The session records best hash, its associated nonce, candidate height and ExtraNonce.
- The app dashboard and exported device report label this as an observed best hash, not a block candidate or a payout.
- The native regression test checks the result against the known Bitcoin genesis proof-of-work hash. JVM tests cover unsigned ordering, formatting, session monotonicity and reset behaviour.

## Probability and integrity

This telemetry does not make an individual SHA256d result more likely to meet the network target. It does not change Bitcoin difficulty, Target, block headers, nonce ownership, or consensus validation. It makes the result of work already performed observable and verifiable. Hash counters continue to count only the scanner's assigned nonce attempts; telemetry does not add synthetic hashes.

## Verification status

The repository CI must pass native core tests, Kotlin/JVM tests, lint, Android release/debug APK build, ABI checks, ELF/APK alignment and artifact integrity checks before distribution. A CI build does not replace a physical-device test on the target Android phone.
