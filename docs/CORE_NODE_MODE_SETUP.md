# Bitcoin Core-backed solo mode — implementation notes

> **Availability in v3.0.1:** This page describes the optional Bitcoin Core RPC engine present in the source tree, but its setup button is intentionally hidden in the current phone-only UI. The v3.0.1 APK exposes Direct Mainnet P2P mining only. These steps are not currently reachable from the released screen; do not follow them expecting to find a Core-node button.

## What this mode does

The optional Core mode uses the user's own Bitcoin Core Mainnet full node as the source of block templates and the authority for consensus validation. The Android phone performs real SHA256d work on the template's exact 80-byte header using the existing native scanner. It does not use a mining pool, gateway, rented hashrate, simulated work, or third-party template provider.

The existing direct-P2P phone mode remains separate and unchanged. Core mode requires an independently operated and fully synchronized Bitcoin Core node; the app cannot turn a phone-only header client into a full validating node.

## Node requirements

1. Install Bitcoin Core from its official distribution and allow it to complete Mainnet initial block download.
2. Keep the node online while the phone mines. The node must retain its blockchain data and validate blocks/transactions locally.
3. Enable JSON-RPC on the node using a dedicated RPC username/password or the node's cookie authentication mechanism. The Android Core-mode setup screen currently stores username/password encrypted by Android Keystore; do not share credentials with any other application.
4. Enable access to the required RPC methods: getblockchaininfo, getblocktemplate, submitblock, and getblockhash. Use Bitcoin Core's standard RPC authorization/allow-list controls.
5. Connect the phone to the RPC endpoint only over a private LAN/VPN protected by HTTPS/TLS. The app rejects plain HTTP to remote hosts; HTTP is permitted only for loopback regtest/local testing.
6. Do not expose port 8332 directly to the public Internet. Do not use a public open RPC endpoint or put RPC credentials in a URL, chat message, screenshot, log, or source file.

Bitcoin Core's RPC server normally listens on loopback unless configured otherwise. If the node is remote, use a properly authenticated private network and a TLS reverse proxy rather than opening RPC broadly. The phone and node must be able to reach each other over the chosen private network.

## Requirements before re-enabling the Core-mode UI

1. Update to a build containing the Core mode feature.
2. Enter a valid Bitcoin Mainnet payout address that you control. The app does not need the wallet's private key and never asks for it.
3. Re-enable the Core-mode setup entry point in a future build before expecting these settings to be available.
4. Enter the private HTTPS RPC endpoint, RPC username, and RPC password. Leave the password empty on subsequent edits to retain the encrypted saved password.
5. Select a conservative CPU-worker count and device safety limits. The phone is limited to at most eight physical CPU workers; one hundred nonce lanes are logical scheduling partitions, not one hundred CPU cores.
6. Start Core solo mining. The app checks that the node reports chain=main, is not in initial block download, and that the active chain tip exactly matches the template parent before work begins.

## Work, submission, and status

- Core supplies the transaction set, fees, height, previous block hash, target, time bounds and witness commitment through getblocktemplate.
- The app checks serialized transaction IDs, witness transaction IDs, fee/reward bounds, coinbase construction, witness commitment, Merkle root, target encoding, and block weight before scanning.
- If the node's active tip or target changes, a stale candidate is discarded.
- When a valid candidate is found, the exact complete block is sent to submitblock.
- A successful RPC response alone is not called a payout. The app checks that the exact block hash is visible at the expected height in the node's active chain.
- Coinbase outputs are not spendable until 100 confirmations. Wallet ownership and final wallet balance still need to be checked in the user's own wallet.
- The automated CI test uses Bitcoin Core regtest with an intentionally easy test-only target. Regtest acceptance is not Mainnet proof or a real payout.

## Important limits

This architecture improves block-template correctness and gives Bitcoin Core full consensus validation authority. It cannot change Bitcoin's Mainnet target, create extra hashrate, make 100 logical lanes equal 100 physical cores, or guarantee a block. A phone's measured hashrate remains negligible compared with the global ASIC network. Continue to treat observed hashrate and block probability as measured/statistical values only.

## Troubleshooting

- **RPC authentication failed:** verify the exact endpoint, dedicated RPC username/password and node RPC access rules.
- **HTTPS required:** configure TLS on the private VPN/reverse proxy. Do not bypass the restriction by opening plaintext RPC to the Internet.
- **Node still syncing:** wait until initialblockdownload=false and blocks matches headers.
- **Template parent mismatch:** the node tip changed while the template was being fetched. The engine rejects stale work and requests a fresh template.
- **Mining paused:** check battery level, battery temperature and Android thermal state; safety throttling is intentional.
- **submitblock rejection:** retain the exact rejection text and diagnostic bundle. Do not treat a local hash, P2P socket write, or regtest result as a Mainnet payout.