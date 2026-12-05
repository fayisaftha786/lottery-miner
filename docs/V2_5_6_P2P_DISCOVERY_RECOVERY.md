# Lottery Miner v2.5.6 — P2P discovery and recovery update

Date: 2026-12-05  
App version: 2.5.6 (versionCode 13)  
Status: code implemented; CI and physical-device verification are required before release.

## Problem addressed

The phone-only miner requires at least two peers from distinct approximate network groups before it may mine. DNS discovery previously returned only one address per network group. If that address was unavailable, a different address in the same group was not available as a fallback in the returned list. In addition, a recovery pass could attempt up to 128 candidates sequentially using 10-second connect and 12-second handshake timeouts, creating a potentially very long wait on networks that block or filter outbound TCP/8333.

## Changes

1. Resolve all configured DNS seeds and interleave their candidates.
2. Select distinct network groups first, preserving the existing /16 IPv4 and /32 IPv6 grouping heuristic.
3. Add at most one fallback IP for each already-selected group. Fallbacks remain attached to their group and do not create additional quorum members.
4. Limit each recovery pass to 24 addresses across at most 12 groups.
5. Use 5-second TCP connect and 8-second handshake timeouts for each attempt.
6. Report the candidate count, distinct group count, attempt budget and per-peer failures.
7. If two independent peers cannot be established, report likely network restrictions and continue to fail closed. Mining is not started or resumed until the quorum and chain ancestry checks pass.

## Invariants preserved

- A successful peer reserves its network group; another IP from that group cannot inflate the independent-peer quorum.
- A failed IP releases its group so the next selected fallback may be attempted.
- The two-peer independent-ancestry and exact selected-tip checks are unchanged.
- No stale or uncorroborated chain is used for mining.
- Direct Mainnet P2P remains the product mode; no pool, gateway, proxy, external hashrate or simulated work is introduced.

## Tests added

- Candidate selection keeps first-pass network diversity while appending bounded same-group fallbacks.
- Candidate selection deduplicates identical IP addresses returned by multiple DNS seeds.
- Candidate selection respects both the maximum number of groups and maximum addresses per group.

## Limitations and required evidence

This change cannot bypass carrier, router, firewall or DNS restrictions. If outbound TCP/8333 is blocked, test over another network. Automated tests cannot prove that the user's network can reach two independent Mainnet peers. A physical-device run must confirm peer quorum, selected-tip ancestry, header sync, stable hashes, battery/thermal behavior, and clean recovery after a network loss.

The application remains a header-checking miner, not a full Bitcoin validating node. Its coinbase-only candidate does not include mempool transactions or transaction fees. A local PoW hit or peer relay is not proof of block acceptance or a payout.
