# Lottery Miner — Android Bitcoin Mainnet P2P experiment

Current Android app version: **3.0.1** (versionCode **17**).

Lottery Miner is an experimental, phone-only Bitcoin Mainnet SHA-256d proof-of-work miner. The current mining path connects directly to Bitcoin P2P peers; it does not use Stratum, CKPool, a gateway, cloud workers, or a remote hash-rate provider.

This is a solo-mining experiment, not a profitable replacement for ASIC hardware. A valid block requires finding a SHA-256d hash below the current Bitcoin network target. There is no shortcut equation or alternate low-difficulty target that Bitcoin nodes will accept.

## Exact best-hash telemetry (v2.5.3)

The native SHA256d scan now returns the exact lowest hash from each completed batch. The app compares 256-bit hashes in big-endian display order, retains the best result for the session, and reports its nonce, candidate height, ExtraNonce and diff1-relative difficulty. This is observational telemetry only: it does not change the Mainnet target or make an individual hash more likely to qualify as a block.

## P2P discovery recovery (v2.5.6)

- DNS seed results are first selected across distinct network groups, then bounded fallback addresses are added only for those already-selected groups.
- A failed address releases its network group so the next same-group fallback can be tried; a successful peer reserves the group and cannot inflate the independent-peer quorum.
- Each recovery pass is bounded to 24 TCP/8333 attempts across at most 12 network groups, with 5-second connect and 8-second handshake timeouts. This avoids unbounded serial connection attempts on networks that block direct Bitcoin P2P.
- Diagnostics report how many candidate addresses and distinct network groups were discovered, the attempt budget, each peer failure, and a clear network/firewall hint when two independent peers cannot be established.

This improves recovery behavior but cannot bypass a mobile carrier, Wi-Fi router, DNS resolver, or firewall that blocks outbound TCP/8333. If the network blocks direct P2P, use a different network; the app must remain paused until its two-peer verification gate passes.

## Real P2P block acceptance verification (v2.5.7)

The CI regtest test now exercises the candidate payout/relay preflight and sends the app-generated block over a real TCP P2P connection to Bitcoin Core. It then verifies the exact candidate hash appears in Core’s active chain. The phone advertises no block-serving service; it parses remote service flags and pushes mined blocks only to peers advertising `NODE_NETWORK` or `NODE_NETWORK_LIMITED`. The app requires both a two-peer verified header quorum and at least one such block-serving peer before scanning, and rechecks that requirement after peer loss and ancestry synchronization. The test-only regtest magic and relaxed proof-of-work ceiling are not used by the Mainnet mining path. See [the v2.5.7 verification notes](docs/V2_5_7_REAL_P2P_REGTEST_ACCEPTANCE.md).

## Relay-peer loss safety gate (v2.5.8)

The engine now requires both (1) at least two independently verified header peers and (2) at least one connected peer advertising `NODE_NETWORK` or `NODE_NETWORK_LIMITED`. This is rechecked after ancestry synchronization, before each scan, during hashing, and before candidate payout persistence/relay. Losing the last block-serving peer cancels the active nonce scan and triggers peer recovery, even when two header-only peers remain connected.

## Peer advertised-height guard (v3.0.1)

The P2P handshake now reads each peer's advisory `start_height`, prefers peers reporting a more current starting height, and refuses to count a peer when its fully validated header stream ends more than 144 blocks below the height it advertised. The peer-reported value is never treated as consensus proof: header proof-of-work, linkage, difficulty, timestamp, and selected-tip checks remain authoritative. The fix is intended to improve stale-peer diagnosis and recovery; it cannot make a network that blocks TCP/8333 reachable.

## What the app currently does

- Performs SHA-256d nonce scanning on the Android device using native code.
- Uses up to eight physical CPU worker threads, subject to device safety and Android thermal limits.
- Partitions the 32-bit nonce space into 100 disjoint logical lanes. Lanes are work partitions, not additional CPU cores.
- Tracks total, per-lane, and per-physical-worker hash counts. The accounting invariant is that lane totals and worker totals must each equal the candidate's total hashes.
- Connects to Bitcoin Mainnet P2P peers and maintains a header-chain view. The implementation requires independent peer agreement for its current quorum checks.
- Builds a local coinbase-only candidate template and checks candidate proof-of-work before attempting relay.
- Exports diagnostics for local mining and verification.

## Important validation limits

This is **not a full Bitcoin validating node**. It does not maintain historical block bodies, the UTXO set, a complete mempool, or a full fork/reorganization DAG. Its locally assembled coinbase-only candidate is not equivalent to a production block template containing transactions from the mempool. A peer request or relay attempt is not proof that a block was accepted, mined into the best chain, or paid.

Automated tests can validate code paths and accounting, but cannot prove live peer availability, independent network acceptance, long-term device stability, or a confirmed block. Those require real-device operation and independent Bitcoin network evidence.

## Real-data rules

- Hashrate and hash totals must come from actual native nonce-scan work.
- Per-worker counters represent physical executor workers; logical nonce lanes must never be described as physical workers.
- Missing battery or temperature readings are unavailable, not fabricated.
- Thermal and battery safeguards can reduce or pause work. They reduce risk but cannot guarantee device safety.
- A local candidate is not a confirmed block or a payout. Confirm any block independently using authoritative Bitcoin network data.
- No simulated mining, fabricated hashrate, fabricated block discoveries, or fabricated earnings are included.

## Android device and safety

The app targets Android 16 (API 36) and supports arm64-v8a and x86_64 builds. Worker count is capped at eight and may be reduced by battery, temperature, or Android thermal policy. Battery temperature is not CPU temperature, and Android battery telemetry is not a wall-power meter.

Stop mining if the device becomes hot, unstable, or uncomfortable to hold. Phone CPU mining has an astronomically low chance of finding a Bitcoin block compared with modern ASIC miners. No block or reward is guaranteed.

## Build and verification

Requires JDK 17, Android SDK 36, NDK 27.0.12077973, CMake 3.22.1, Android Gradle Plugin 8.10.1, and Gradle 8.11.1.

```bash
cmake -S app/src/main/cpp -B build/native-tests -DBUILD_TESTING=ON -DCMAKE_BUILD_TYPE=Debug
cmake --build build/native-tests --parallel
ctest --test-dir build/native-tests --output-on-failure
gradle testDebugUnitTest lintDebug --no-daemon
gradle externalNativeBuildRelease --no-daemon
gradle assembleRelease --no-daemon
```

GitHub Actions runs host native tests, JVM tests, lint, Android native compilation, and APK assembly. If protected signing secrets are not configured, the release APK is unsigned and must not be installed or distributed as a production build. A tagged production release is refused unless the configured keystore signs and verifies the APK.

Configure these repository Actions secrets to enable signed releases:

- `ANDROID_KEYSTORE_BASE64`: base64-encoded release keystore
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

Never commit the keystore or passwords.

## Adaptive Mining Lab

The local SHA-256d benchmark runs only while mining is stopped. It scans a deterministic synthetic header against a zero target, does not connect to peers, and does not submit work. It measures local hashing performance only; it is not a real block candidate and must not be counted as mining progress.

Only SHA-256d is implemented as an executable mining algorithm. RandomX, VerusHash, GhostRider, AstroBWT, and other entries are research candidates only; they are not installed miners and must not be advertised as selectable or working algorithms.

## Google Play

Google Play policy does not allow apps that mine cryptocurrency on the device; it permits apps that remotely manage mining. Do not submit this on-device miner to Google Play as a mining app. See the [Google Play blockchain-based content policy](https://support.google.com/googleplay/android-developer/answer/13607354).
