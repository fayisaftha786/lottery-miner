# Lottery Miner v2.5.7 — real P2P block acceptance verification

App version: 2.5.7 (versionCode 14)

## What changed

- The isolated Bitcoin Core regtest test now connects over a real TCP Bitcoin P2P session rather than submitting the candidate through the RPC `submitblock` method.
- The test uses regtest network magic only on its dedicated test peer. Production peers and codec calls still default to Mainnet magic.
- The production miner path now pushes the exact serialized `block` message directly to peers that advertise `NODE_NETWORK` or `NODE_NETWORK_LIMITED`. The phone itself continues to advertise zero network services and never claims to be a full node.
- Peer service flags are parsed from each `version` handshake; header-quorum peers and block-serving peers are tracked separately. A successful socket write is logged as a push attempt, not acceptance. The miner scan is paused if no connected peer advertises a block-serving service, because a candidate that cannot be relayed is not a usable solo-mining attempt.
- The app-generated candidate runs through the same payout/coinbase/Merkle/PoW preflight used by the production block-push path.
- The optional `getheaders` responder returns the exact candidate header only when the request locator contains its parent and the candidate still extends the selected tip; stale cached candidates are not served as extensions.
- The test sends the app-generated candidate as an unsolicited P2P `block` message to Bitcoin Core, then checks that the exact block hash appears in Core's active chain using read-only RPC queries.
- Peer `reject` messages are parsed with bounds and surfaced in real-device diagnostics. This reports the peer's explicit rejection reason when the peer sends BIP61 messages; a lack of a reject message is not evidence of acceptance.

## What this proves when CI passes

The exact serialized app candidate passed local structural and payout checks, was pushed as a P2P `block` message to a real Bitcoin Core regtest peer, and was accepted into that regtest node's active chain. The active-chain hash must exactly match the candidate hash.

## What it does not prove

Regtest acceptance is not a Mainnet block or payout. Mainnet difficulty, live peer policy, current consensus state, transaction scripts in arbitrary blocks, and wallet receipt remain separate. The mobile app remains a header-only client, not a full validating Bitcoin node. Its production candidate builder remains Mainnet-PoW-limited by default; the relaxed target and regtest magic are test-only inputs.
