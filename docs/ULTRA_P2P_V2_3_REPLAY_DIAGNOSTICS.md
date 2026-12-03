# Lottery Miner 2.3 — Ultra P2P verification plan

## Evidence from the 2026-12-03 device report

- The app reported 978,545 complete 80-byte journal records (78,283,600 bytes, no trailing bytes).
- The status line showed "Revalidating saved Mainnet headers: height 776000". The implementation replays the saved journal from genesis in batches, so 776,000 is a replay progress height, not proof that the saved journal was truncated to height 776,000.
- The app's prior diagnostics used one "Header height/hash" field for both local replay progress and peer-sync chain progress. This obscured the distinction between a replay-in-progress snapshot and the peer-confirmed tip.
- The report showed 5 connected peers but no quorum, 0 active CPU workers, and no active mining rate at capture time. Mining is expected to remain paused until independent peer ancestry checks pass.
- Nonce accounting and the completed full uint32 scans in the supplied report were internally coherent. No consensus shortcut or alternative proof-of-work formula is introduced.

## 2.3 implementation

1. Add independent saved-header replay state: status, replayed height, total journal records, and bounded error detail.
2. Keep replay progress separate from the peer-sync header height/hash so the report cannot mislabel partial local replay as the current Mainnet tip.
3. Show replay count and percentage in the live dashboard and verification export.
4. Mark replay COMPLETE only when the replayed height equals the exact durable journal record count. Reject regressing or out-of-range progress in state updates.
5. Fail closed and expose a bounded diagnostic error if the saved journal cannot be read or validated.
6. Add JVM regression tests for monotonic progress, exact completion, failure reporting, and reset behavior.
7. Increment the app version to 2.3 / versionCode 5.

## Acceptance gates

- CI must pass JVM unit tests, lint, native tests, debug/release compilation, ABI and packaging checks.
- On the Android 16 / arm64 device, the next report must show:
  - replay status COMPLETE (or NOT_REQUIRED on a fresh journal);
  - replayed records equal persistent journal records;
  - peer quorum explicitly established by at least two network-prefix-diverse peers;
  - nonzero live hashrate and worker counts only after quorum is established;
  - a candidate scan status and its exact coverage counters;
  - battery and thermal state within the configured safety policy.
- A 60-minute soak should check peer disconnect/reconnect, quorum loss/recovery, candidate cancellation on tip changes, thermal throttling, and clean stop/restart.
- Candidate announcement, peer getdata, peer-observed header, active-chain inclusion, confirmations, and spendable payout remain separate states.

## Hard limits

- The scanner must continue to use exact Bitcoin Mainnet SHA-256d and the full 32-bit nonce space for each candidate.
- 100 logical lanes are partitions, not 100 CPU cores; the phone's physical worker count is limited by device capability and safety policy.
- No change can make phone SHA-256d mining competitive with modern Bitcoin ASIC hashrate or guarantee a block.
- This app validates headers, not historical block bodies, scripts, or the UTXO set; it is not a full validating Bitcoin node.
- CI cannot validate carrier routing, real peer quality, Android OEM thermal behavior, pool-free payout, or real-device uptime. Those require device-side evidence.
