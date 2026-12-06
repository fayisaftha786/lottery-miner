# Lottery Miner — Rebuild v3 design (consensus-first)

## Goal
Replace incremental patching with a clean, auditable solo-mining architecture. Do not promise a block or payout; report only measured hashes and independently observed acceptance/confirmation.

## Architectural decision
Use a user-controlled Bitcoin Core full node as the consensus/template authority (LAN or private VPN), and the Android phone as a SHA256d work client. This is still solo mining: no pool, gateway, proxy hashrate, or simulated work. The full node must be owned/controlled by the user and fully synchronized.

The phone-only P2P header client may remain as an optional network-status/diagnostics module, but it must not be treated as a substitute for full transaction/UTXO/script validation or authoritative block-template construction.

## Work lifecycle
1. Authenticate securely to the user's Bitcoin Core RPC endpoint; never hardcode credentials. Prefer private LAN/VPN; reject plaintext RPC over public networks.
2. Request `getblocktemplate` with required consensus rules and long-poll support.
3. Validate and parse template fields: height, previous hash, version, nBits/target, time bounds, transactions, fees, coinbase value, witness commitment, mutable fields and nonce range.
4. Construct coinbase paying the configured wallet script, with bounded ExtraNonce2; rebuild txid/witness commitment/Merkle root correctly when coinbase changes.
5. Serialize the exact 80-byte header and independently cross-check byte order, compact target decoding and target equality semantics.
6. Hash only this template using tested native SHA256d; workers claim non-overlapping ranges; stale-template generation token cancels old work immediately.
7. On a hit, rebuild the exact complete block and submit it via `submitblock`; record the exact RPC result/rejection reason.
8. Independently query node best-chain/block status and wallet payout; distinguish candidate, submitted, accepted, confirmed and payout states.
9. Log a reproducible evidence bundle: template ID/height/parent/bits, header bytes, nonce, hash, target, coinbase txid, Merkle root, submit response and confirmation observation. Exclude secrets.

## Required correctness gates
- Bitcoin Core regtest end-to-end tests using templates from Core and actual `submitblock` acceptance.
- Historical real-block header vectors; independent SHA256d implementation; compact-target boundary/equality tests.
- Coinbase serialization, BIP34 height, subsidy+fees, script, SegWit witness commitment, txid/wtxid and Merkle root tests.
- Nonce/extranonce/time mutation coverage, overflow and collision tests; full range accounting.
- Stale-tip/longpoll cancellation, reconnect and node disagreement tests.
- Worker race tests, thermal throttling, bounded memory and battery policy.
- No Mainnet release until all tests pass and a real-device integration session has evidence.

## Honest constraints
- If the user has no trusted full node, offer a clearly labeled phone-only experimental mode; do not pretend it is consensus-equivalent.
- The phone's measured MH/s remains vastly below network-scale ASIC hashrate. Architecture correctness prevents wasted work but cannot make the probability material.
- Do not add fake remote hash providers, fabricated workers, simulated hashes, hidden pool routing or guaranteed-block claims.
- Keep live payout/relay locked behind explicit user confirmation and secure RPC configuration.

## Milestones
A. Create isolated rebuild branch and preserve current release.
B. Build template/RPC adapter + regtest harness first, before UI.
C. Implement independent block assembly and Core acceptance.
D. Port scanner behind a narrow immutable WorkPackage interface.
E. Integrate Android UI, encrypted credentials, thermal controller and evidence export.
F. Run CI and device verification; publish APK only from a successful tagged workflow.
