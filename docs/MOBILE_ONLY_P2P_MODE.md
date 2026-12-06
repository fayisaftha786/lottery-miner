# Lottery Miner 3.0.1 — Mobile-only Direct P2P

This build is intended for a user who has an Android phone only. The visible mining path is direct Bitcoin Mainnet P2P; it does not ask for a Bitcoin Core RPC URL, RPC username, or RPC password.

## Phone-only flow

1. The app resolves Bitcoin DNS seeds using Android's network DNS.
2. It opens direct outbound TCP connections to Bitcoin Mainnet peers on port 8333.
3. It completes the Bitcoin P2P version/verack handshake and requires at least two peers from distinct network-prefix groups.
4. It additionally requires at least one connected peer advertising NODE_NETWORK or NODE_NETWORK_LIMITED so a locally found block can be relayed.
5. It validates the downloaded 80-byte headers from the compiled Mainnet genesis checkpoint, including proof of work, linkage, Mainnet difficulty transitions, median-time-past, future-time bound, and buried version floors. Validated batches are fsynced to app-private storage.
6. Only after peer quorum is re-established does the app build a coinbase-only next-block candidate and search the uint32 nonce space using local SHA256d workers.
7. A candidate is locally checked and sent as a Bitcoin P2P block message. A successful socket write is recorded as a relay attempt, not as acceptance. Explorer observation, active-chain inclusion, confirmations, maturity, and wallet receipt remain separate states.

## What the app needs

- A valid Bitcoin Mainnet payout address (not an address with a Stratum worker suffix).
- Android automatic date/time enabled.
- Working internet access with DNS and outbound TCP port 8333 allowed.
- At least two reachable independent peers, including at least one block-serving peer.
- Enough free app storage for the persistent header journal. A million 80-byte headers occupy about 80 MB before filesystem overhead.
- The foreground service and its notification must remain active during mining. Android thermal and battery guards can pause workers.

## What the app does not need

- No Bitcoin Core installation on the phone.
- No RPC password, RPC username, node URL, pool, gateway, proxy, cloud worker, or external hashrate.
- No seed phrase or private key. The app only needs the public payout address.

## Accurate limits

This is a header-chain P2P client, not a full Bitcoin validating node. It does not download and validate the historical block bodies, transaction scripts, or UTXO set. Its candidate builder creates a coinbase-only (empty, no-mempool-transaction) block, so it does not collect mempool fees. Bitcoin peers/full nodes perform their own full block validation.

A local proof-of-work hit or successful P2P write is not a block reward. The app must not show a payout as received unless independently verified. Coinbase rewards require 100 confirmations before they are spendable.

The 100 logical nonce lanes are work partitions, not 100 CPU cores. The phone executes at most eight physical CPU workers. No software change can reduce Bitcoin's consensus target or guarantee a Mainnet block. At phone-class SHA256d rates, expected wait time can be extraordinarily long.

## Troubleshooting

- **No DNS candidates:** check internet and DNS, then retry on another Wi-Fi/mobile network.
- **TCP/8333 timeouts:** the mobile carrier, hotspot, router, or firewall may block outbound Bitcoin P2P; try another network. A VPN may help only if it permits outbound TCP/8333.
- **Only one peer / no block-serving peer:** mining stays paused. Do not treat one peer or a peer count without block-serving capability as ready.
- **Header sync/revalidation running:** leave the app open and the foreground notification active; validated batches are persisted and can be resumed.
- **Peer quorum lost:** stale candidate work is cancelled and mining resumes only after independent ancestry checks pass again.
- **Relay sent / header observed:** these are not block acceptance. Wait for independent chain and payout verification.

## Verification boundary

Automated unit tests and Bitcoin Core Regtest P2P acceptance validate protocol encoding, candidate construction, and test-network acceptance. They do not demonstrate a Mainnet block or prove sustained behavior on a particular handset. A real-device test still needs to record the installed version/commit, peer quorum, sustained measured hashrate, thermal state, stop/reconnect behavior, and any independently observed block acceptance.
