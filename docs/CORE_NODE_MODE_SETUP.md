# Bitcoin Core-backed mining engine — internal implementation notes

> **Not exposed in the current phone-only UI:** The repository contains a separate Bitcoin Core RPC mining engine and regtest integration tests, but `MainActivity` hides the Core setup controls in the current build. Users cannot configure or select this path through the normal app interface. This document records the implementation and its security requirements; it is not a current end-user setup guide. Direct Mainnet P2P remains the only visible mining path.

## What this mode does

When invoked by the service integration, this engine uses the user's own Bitcoin Core Mainnet full node as the source of block templates and the authority for consensus validation. The Android phone performs real SHA256d work on the template's exact 80-byte header using the existing native scanner. It does not use a mining pool, gateway, rented hashrate, simulated work, or third-party template provider.

The direct-P2P phone mode remains separate and unchanged. The current user-facing build exposes only Direct P2P. The Core engine requires an independently operated and fully synchronized Bitcoin Core node; the app cannot turn a phone-only header client into a full validating node.

## Node requirements for a future user-facing release

1. Install Bitcoin Core from its official distribution and allow it to complete Mainnet initial block download.
2. Keep the node online while the phone mines. The node must retain its blockchain data and validate blocks/transactions locally.
3. Enable JSON-RPC on the node using a dedicated RPC username/password or the node's cookie authentication mechanism. The Android Core-mode setup screen currently stores username/password encrypted by Android Keystore; do not share credentials with any other application.
4. Enable access to the required RPC methods: getblockchaininfo, getblocktemplate, submitblock, and getblockhash. Use Bitcoin Core's standard RPC authorization/allow-list controls.
5. Connect the phone to the RPC endpoint only over a private LAN/VPN protected by HTTPS/TLS. The app rejects plain HTTP to remote hosts; HTTP is permitted only for loopback regtest/local testing.
6. Do not expose port 8332 directly to the public Internet. Do not use a public open RPC endpoint or put RPC credentials in a URL, chat message, screenshot, log, or source file.

Bitcoin Core's RPC server normally listens on loopback unless configured otherwise. If the node is remote, use a properly authenticated private network and a TLS reverse proxy rather than opening RPC broadly. The phone and node must be able to reach each other over the chosen private network.

## User-facing availability

There is no supported user setup flow in the current phone-only build because the Core setup button and status view are hidden in `MainActivity`. Do not follow the node setup details below as instructions to enable the current APK; they are engineering requirements for a future UI exposure and testing.

If this mode is to be made user-selectable later, first expose and test the setup screen, credential save/clear workflow, endpoint validation, service start/stop lifecycle, foreground-notification state, and recovery behavior on an actual Android device. A Core node must be fully synchronized, private-network reachable, and protected with HTTPS/TLS for remote access.

## Work, submission, and status

- Core supplies the transaction set, fees, height, previous block hash, target, time bounds and witness commitment through getblocktemplate.
- The app checks serialized transaction IDs, witness transaction IDs, fee/reward bounds, coinbase construction, witness commitment, Merkle root, target encoding, and block weight before scanning.
- While hashing, the engine uses Bitcoin Core's BIP22 `longpollid` when provided. A new block or mempool/template update interrupts the current scan; the next candidate is built from the refreshed template.
- The long-poll HTTP request has a bounded read timeout and is cancellable when the scan ends or the service stops. If long-poll transport fails, hashing is not falsely marked complete; the final active-tip and full-template comparison still prevents stale submission.
- Immediately before submission, the engine compares the full mining-work identity: parent, height, version, target, coinbase reward/flags, witness commitment and serialized transaction set. A mempool fee/transaction change therefore discards the old candidate and refreshes work.
- When a valid candidate is found, the exact complete block is sent to submitblock.
- A successful RPC response alone is not called a payout. The app checks that the exact block hash is visible at the expected height in the node's active chain.
- Coinbase outputs are not spendable until 100 confirmations. Wallet ownership and final wallet balance still need to be checked in the user's own wallet.
- The automated CI test uses Bitcoin Core regtest with an intentionally easy test-only target. Regtest acceptance is not Mainnet proof or a real payout.

## Important limits

This architecture improves block-template correctness and gives Bitcoin Core full consensus validation authority. It cannot change Bitcoin's Mainnet target, create extra hashrate, make 100 logical lanes equal 100 physical cores, or guarantee a block. A phone's measured hashrate remains negligible compared with the global ASIC network. Continue to treat observed hashrate and block probability as measured/statistical values only.

## Engineering troubleshooting notes

- **RPC authentication failed:** verify the exact endpoint, dedicated RPC username/password and node RPC access rules.
- **HTTPS required:** configure TLS on the private VPN/reverse proxy. Do not bypass the restriction by opening plaintext RPC to the Internet.
- **Node still syncing:** wait until initialblockdownload=false and blocks matches headers.
- **Template parent mismatch:** the node tip changed while the template was being fetched. The engine rejects stale work and requests a fresh template.
- **Mining paused:** check battery level, battery temperature and Android thermal state; safety throttling is intentional.
- **submitblock rejection:** retain the exact rejection text and diagnostic bundle. Do not treat a local hash, P2P socket write, or regtest result as a Mainnet payout.