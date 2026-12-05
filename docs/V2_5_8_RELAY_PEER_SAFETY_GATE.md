# Lottery Miner 2.5.8 — block relay peer availability gate

App version: 2.5.8 (versionCode 15)

## Audit finding

The v2.5.7 implementation separated header-quorum peers from block-serving peers. A remaining edge case existed: if the last peer advertising `NODE_NETWORK` or `NODE_NETWORK_LIMITED` disconnected or was removed during ancestry verification, two header peers could remain. The scan loop previously checked only header quorum and could therefore continue SHA-256d work without an eligible block relay destination.

## Correction

The app now requires both a two-peer independent header quorum and at least one connected block-serving peer. The shared predicate is checked after peer synchronization and before scanning. A last block-serving peer disconnect cancels the running scanner and initiates peer recovery. The requirement is checked during the scan and again before payout record persistence and relay.

A socket write remains only a relay attempt. It is not evidence of peer acceptance, active-chain inclusion, confirmations, or wallet receipt.

## Scope and limitations

This change does not increase the hash rate or mathematical probability of finding a Mainnet block. The app remains a header-only client and does not validate historical block bodies, arbitrary transaction scripts, or the UTXO set. Bitcoin Core Regtest acceptance from v2.5.7 remains the integration proof for the serialized candidate and P2P block-push path; this new gate requires its own CI run and phone verification.
