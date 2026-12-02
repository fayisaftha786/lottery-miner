# Lottery Miner — Ultra P2P Completion Plan

Status: active engineering plan for the direct-P2P Android application. This is not a claim that the app is already production-ready.

## Product boundary

The product target is a phone-only Bitcoin Mainnet SHA-256d proof-of-work experiment that connects directly to Bitcoin P2P peers. The mining path must not use Stratum, CKPool, a pool, a gateway, a proxy, cloud workers, or remotely supplied hashrate. SHA-256d is the only implemented mining algorithm. The 100 nonce lanes are scheduling partitions; the device executes at most eight physical CPU workers.

A phone-only miner cannot change Bitcoin's consensus target or guarantee a block. The app must report measured work and statistical probability honestly. It must not fabricate hashes, blocks, shares, rewards, external hashrate, or earnings.

## Audited baseline (main commit 73578957308c8aba1f71ab87f395b0fa0fb1136c)

Implemented source paths include:
- Native C/JNI SHA-256d with Bitcoin genesis and independent known-answer self-tests; ARM SHA-2 is selected only after runtime capability detection and self-test.
- Strided native scanning with a Kotlin batch-ticket scheduler, one to eight physical worker threads, and 100 logical lanes.
- Bitcoin Mainnet P2P framing, version handshake, DNS seed discovery, peer-prefix diversity checks, header synchronization, contextual header/PoW checks, persistent header journal, independent peer quorum, reconnect, heartbeat, stale-candidate cancellation, and higher-work revalidation.
- Coinbase-only block candidate construction, local candidate checks, P2P inventory announcement / getdata serving, and two-explorer payout observation.
- Battery/thermal policy, foreground service, local single-core and multi-core benchmarks, diagnostic export, payout watch, and unit/native tests.

Known architectural limits that must remain visible:
- This is a header-chain/SPV view, not a fully validating Bitcoin node. It does not validate historical block bodies, all transaction scripts, the UTXO set, or a complete fork/reorganization DAG.
- The candidate template is coinbase-only. It does not include mempool transactions or fees and is not a general-purpose getblocktemplate implementation.
- A local proof-of-work hit, an inventory announcement, a getdata response, or an explorer listing is not by itself proof of active-chain acceptance or wallet receipt.
- A green CI run does not prove sustained device thermals, peer availability, block acceptance, or payout.

## Completion work

### 1. Prove nonce scheduling and scan accounting
- Enumerate the full 100-lane batch-ticket plan in unit tests.
- Assert all planned batches are valid, each lane receives exactly its required nonce count, the total equals 4,294,967,296, and the final nonce is 0xffffffff.
- Assert lane totals and worker totals equal the candidate total in every published snapshot.
- Set the full-space-completed state only when every lane and the aggregate counts exactly match the entire uint32 nonce domain.
- Expose the candidate's expected count, observed count, coverage, and completion/interruption reason in diagnostics. Never infer full exhaustion from elapsed time or a log line.

### 2. Make candidate lifecycle traceable
- Give each candidate an explicit height and ExtraNonce identifier.
- Distinguish SCANNING, FULL_NONCE_SPACE_EXHAUSTED, BLOCK_CANDIDATE_FOUND, STALE_TIP_CANCELLED, PEER_QUORUM_PAUSED, SAFETY_PAUSED, and STOPPED/INTERRUPTED outcomes.
- Include the candidate identity in completion and cancellation logs so a report cannot accidentally compare counters from one candidate with log entries from another.
- Keep the session-wide hash count separate from per-candidate counters.

### 3. Make benchmark records useful and truthful
- Keep single-worker and multi-worker benchmark records separate from live mining counters.
- Restore saved benchmark measurements when the app opens, including measurement time, worker count, hashes, duration, and hardware SHA status.
- Apply the same battery/thermal safety gate to single-worker and multi-worker benchmarks.
- Never label a synthetic-header benchmark as a mining candidate or as network work.

### 4. Keep P2P and header-chain handling fail-closed
- Preserve independent peer quorum requirements and stop stale work when the selected tip changes.
- Preserve transactional header-batch validation and durable checkpoints.
- Keep reconnect/backoff bounded and restart candidate work only after independent ancestry revalidation.
- Do not label the header chain as a full node or imply that peer-prefix diversity proves trust against a coordinated adversary.

### 5. Protect block and payout state
- Recheck exact header PoW, candidate height, previous hash, coinbase height, output script, subsidy, and merkle root before relay.
- Keep local candidate, peer announcement, peer data request, explorer observation, active-chain inclusion, maturity, and wallet receipt as distinct states.
- Never store a seed phrase, private key, or wallet password.
- Report coinbase maturity conservatively and recheck status for possible reorganization.

### 6. Android lifecycle, safety, and presentation
- Maintain the 1..8 physical worker cap and separate logical lane count.
- Pause on missing critical battery telemetry or unsafe battery/thermal state; release workers and wakelock on stop.
- Keep direct-P2P mode explicit and remove misleading pool/gateway language from visible UI.
- Display candidate scan coverage and persisted benchmark information without fabricated or stale-live labels.
- Verify foreground-service start, notification, stop, restart, and process lifecycle.

### 7. Release and verification gates
- Native CMake/CTest, JVM tests, Android lint, Release and Debug APK assembly.
- Verify ARM64/x86_64 native libraries, 16 KB ELF/APK alignment, APK integrity, and source commit provenance.
- A protected signed release requires the repository keystore secrets. Without them, the Release artifact is unsigned and is not a production distribution.
- Physical-device acceptance remains a separate gate: exact APK version/commit, 1/2/4/6/8 worker measurements, a sustained soak test, network loss/reconnect, clean stop, and independently observed block/payout states.

## Definition of done

Source work is complete only when all code-level gates pass on the exact commit and the APK artifact is traceable to that commit. A personal debug APK can be installable without release signing; a distributable production release requires protected signing. Real-device soak evidence must be reported separately. No engineering test can guarantee Bitcoin block discovery or a payout.
