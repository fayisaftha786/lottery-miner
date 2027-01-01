# Lottery Miner — Bitcoin Mainnet SHA-256d solo-mining experiment

Current Android app version: **3.1.5** (versionCode **30**).

The side-loadable v3.1.6 QA build uses package **com.lottery.miner.v316test**, separate from production and the previous v3.1.5-test package. Export an in-app backup from the old app before migration, install v3.1.6-test, and restore the backup. The v3.1.6 QA package accepts production and QA backups through v3.1.5-test. Keep the backup until settings, payout history, and header journal restore have been checked.

Lottery Miner is an experimental Android solo-mining app with two separate paths: phone-only Direct Mainnet P2P (header-only validation) and an optional Bitcoin Core RPC mode that uses the user's own fully synchronized full node as the consensus/template authority. The Core setup controls are available in the UI; remote RPC requires private-network HTTPS/TLS. The app does not use Stratum, CKPool, a gateway, rented cloud workers, or a remote hashrate provider.

This is a solo-mining experiment, not a profitable replacement for ASIC hardware. A valid block requires finding a SHA-256d hash below the current Bitcoin network target. There is no shortcut equation or alternate low-difficulty target that Bitcoin nodes will accept.

## Mining modes

### Direct Mainnet P2P (phone-only)

- Performs real SHA-256d nonce scanning on the Android device using native code.
- Uses up to eight physical CPU worker threads, subject to device safety and Android thermal limits.
- Partitions the 32-bit nonce space into 100 disjoint logical lanes. Lanes are work partitions, not additional CPU cores.
- Tracks total, per-lane, and per-physical-worker hash counts. The accounting invariant is that lane totals and worker totals each equal the candidate's total hashes.
- Connects to Bitcoin Mainnet P2P peers and maintains a contextual header-chain view. Mining requires independent peer agreement and at least one connected block-serving peer.
- Builds a coinbase-only candidate. It does not download/validate the full mempool or claim transaction fees.
- The phone is **not a full Bitcoin validating node**: it does not maintain historical block bodies, the UTXO set, full transaction/script validation, or a complete fork/reorganization DAG. Peer relay or a local proof-of-work candidate is not proof of network acceptance or payout.

### Bitcoin Core RPC engine status

The optional Core mode is now user-selectable. It uses BIP22 `getblocktemplate`, transaction and witness-commitment checks, long-poll template refresh, exact block assembly, `submitblock`, and an active-chain check. RPC credentials are encrypted using Android Keystore AES-GCM. The app requires the user's own fully synchronized Mainnet Core node; remote connections must use private-network HTTPS/TLS. Automated acceptance coverage runs against Bitcoin Core regtest and does not prove a Mainnet payout.

[Core mode setup and security requirements](docs/CORE_NODE_MODE_SETUP.md). Do not expose RPC credentials or port 8332 publicly. Direct P2P mode remains header-only and experimental; it is not equivalent to a full validating node.

## Exact best-hash telemetry

The native SHA256d scan returns the exact lowest hash from each completed batch. The app compares 256-bit hashes in big-endian display order and reports the best observed hash, nonce, candidate height, ExtraNonce and diff1-relative difficulty. This is observational telemetry only: it does not change the Mainnet target or make an individual hash more likely to qualify as a block.

## Version 3.0.6 update

- Persists up to eight numeric peer IPs that completed a real P2P handshake, then tries them as bounded reconnect hints before DNS candidates.
- Rejects hostnames, non-canonical IPv4 forms, malformed addresses, unspecified, loopback, link-local, and multicast addresses in the peer cache; cached peers still must pass a fresh handshake and the same independent header-quorum and block-serving gates.
- Adds dedicated peer-cache tests for IP parsing, invalid input, deduplication, bounded retention, truncated input windows, and failed replacement.
- No consensus rule, proof-of-work target, or block probability is changed by this reconnect improvement.

## Version 3.0.7 update

- Uses a new side-by-side QA application ID (`com.lottery.miner.v307test`) so the v3.0.7 APK can be installed even when the v3.0.6 test APK was signed by a different CI debug key. The old QA app remains installed until its backup is exported and restored into the new QA package.
- Makes candidate identity, candidate hash total, 100 logical lane counters, physical worker counters, and scan status available as one synchronized diagnostic snapshot.
- Starts each candidate by atomically publishing its height, parent, ExtraNonce, worker allocation, and zeroed counters.
- Removes a post-scan scalar counter write that could race with the final progress callback.
- Adds concurrent snapshot regression tests; an exported report must no longer compare lane counts from one moment with the aggregate/worker counts from a later moment.
- Labels the last Mining AI sample time and identifies the saved-journal cache count as the startup checkpoint, so independently refreshed telemetry is not mistaken for one simultaneous snapshot.

## Version 3.1.0 Ultra+ reliability update

- Adds an explicit P2P session lifecycle: NOT_STARTED, STARTING, native initialization, peer connection, header sync, READY, MINING, safety pause, peer recovery, stopping, stopped, and terminal error.
- Distinguishes a never-started candidate from an actual scan-accounting failure. Lane/worker accounting is NOT_APPLICABLE before a candidate exists, PASS only when real scan counters reconcile, and MISMATCH only when a started candidate has invalid or missing counters.
- Makes the device report state whether mining was started in the current app process, whether a candidate exists, and when a session started/stopped or failed.
- Keeps the consensus SHA-256d rule, Mainnet target, nonce domain, and payout requirements unchanged. The AI remains a worker/safety advisor; difficulty forecasts never lower the Bitcoin network target.
- Adds regression tests for idle/default state, a just-started zero-progress candidate, missing lane/worker counters, session lifecycle transitions, and one-way QA backup migration.
- Uses QA package com.lottery.miner.v310test; it accepts backups from production and previous QA packages through v3.0.8-test. Migration remains one-way into the new QA package.

## Version 3.1.1 P2P recovery reliability patch

- Failed handshakes, transport disconnects, timeouts, and peers that fail selected-tip ancestry verification are removed from the remembered-peer cache and temporarily quarantined.
- Quarantine survives process restarts, starts at two minutes, doubles across repeat failures recorded within a 24-hour history window, and is capped at 30 minutes. Expired peers can be rediscovered; a successful block-serving handshake clears the cooldown.
- DNS seed results are filtered against active cooldowns, preventing the same stale IPs from immediately re-entering every recovery pass.
- Header-only peers may assist header verification but are not remembered as mining relay candidates; the app still requires at least one NODE_NETWORK/NODE_NETWORK_LIMITED peer.
- Header confirmation diagnostics now say when a peer echoed the selected tip without newer headers. That normal response is distinguished from an empty/unproven response or a transport failure.
- Rejects a full 2,000-header response that fails to advance the selected chain, preventing a malicious or broken peer from keeping the sync loop on the same locator forever. Short selected-tip echo responses remain valid.
- Independent two-peer selected-tip quorum, network-group diversity, proof-of-work/header validation, cumulative chainwork, and block-serving gates are unchanged. Mining remains paused until every gate passes.
- Adds regression tests for persistent cooldowns, process restart, expiry, exponential backoff, successful-handshake recovery, malformed cooldown state, and v3.1.0 QA backup migration.

## P2P discovery and relay safety

- DNS seed results are selected across distinct approximate network groups, with bounded fallback addresses.
- A failed address releases its network group so another address can be tried; a successful peer reserves the group and cannot inflate the independent-peer quorum.
- Each recovery pass is bounded to 24 TCP/8333 attempts across at most 12 network groups, with bounded connect and handshake timeouts.
- Peer-advertised start height is advisory only. Header proof-of-work, linkage, difficulty, timestamp, selected-tip proof and cumulative chainwork remain authoritative.
- Losing the last block-serving peer cancels nonce scanning and triggers peer recovery, even when header peers remain connected.
- IP-prefix diversity is only a heuristic; it does not prove independent operators or provide Sybil-resistant quorum.

These safeguards cannot bypass a mobile carrier, Wi-Fi router, DNS resolver, or firewall that blocks outbound TCP/8333. If direct P2P is blocked, the app must remain paused until its peer-verification gates pass.

## Native hashing and nonce coverage

The app uses SHA-256d only. On arm64 devices it may use the ARM SHA-2 extension after runtime feature detection and known-answer self-tests; otherwise it uses the scalar implementation. The self-test includes the Bitcoin genesis header and independent hash vectors. One hundred logical nonce lanes partition the complete uint32 domain without overlap or gaps; they still run on at most eight physical CPU threads. No alternative proof-of-work equation, fake hashrate, synthetic winning nonce, or simulated payout is used.

## Real-data and validation rules

- Hashrate and hash totals come from actual native nonce-scan work. A standalone benchmark is separate from mining telemetry.
- Per-worker counters represent physical executor workers; logical nonce lanes are never described as physical workers.
- Missing battery or temperature readings are unavailable, not fabricated. Battery temperature is not CPU temperature and is not a wall-power measurement.
- Thermal and battery safeguards may reduce or pause work; they reduce risk but cannot guarantee device safety.
- A local candidate, P2P relay attempt, Core `submitblock` response, or regtest acceptance is not automatically a confirmed Mainnet payout. Confirm the exact block independently in the active Mainnet chain.
- A Mainnet coinbase reward is not spendable until it has 100 confirmations.

Automated tests can validate code paths, accounting and regtest acceptance. They cannot prove live peer availability, device stability over a long soak, Mainnet block discovery, or a confirmed payout. Those require real-device operation and independent Bitcoin network evidence.

## Android device and safety

The app targets Android 16 (API 36) and supports arm64-v8a and x86_64 builds. Worker count is capped at eight and may be reduced by battery, temperature, or Android thermal policy. Stop mining if the device becomes hot, unstable, or uncomfortable to hold. Phone CPU mining has an astronomically low chance of finding a Bitcoin block compared with modern ASIC miners. No block or reward is guaranteed.

## Debug APK installation

The v3.1.6 CI debug/QA APK uses application ID `com.lottery.miner.v316test` and a `-test` version suffix. It is side-by-side with production (`com.lottery.miner`) and the previous v3.1.5-test QA package (`com.lottery.miner.v315test`). To migrate from v3.1.5-test, stop mining, export an in-app backup, install v3.1.6-test, and restore the backup. The v3.1.6 QA package accepts production and QA backups through v3.1.5-test; migration is one-way into v3.1.6-test and cannot restore backwards into older QA packages or production. CI QA APKs use an ephemeral QA-only signing key; successive builds of the same QA package may not install as in-place updates because their signing certificates differ. Before replacing an earlier v3.1.6-test build, stop mining, export a backup, uninstall the old v3.1.6-test app, install the new APK, then restore the backup. Keep the backup until restore is checked. Imported headers are replay-validated before promotion, payout confirmations are reset for fresh verification, and peer IP cache entries are deliberately not imported so fresh peer discovery can repopulate them. The production application ID remains `com.lottery.miner`; a production upgrade must be signed with the exact same protected release key as the currently installed production app.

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

GitHub Actions runs host native tests, JVM tests, lint, Android native compilation, regtest acceptance and APK verification. If protected signing secrets are not configured, the release APK is unsigned and must not be installed or distributed as a production build. The debug test APK is signed with the CI debug key and is intended for testing, not production distribution.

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
