# Lottery Miner v2.5.7 — real P2P block acceptance verification

App version: 2.5.7 (versionCode 14)

## What changed

- The isolated Bitcoin Core regtest test now connects over a real TCP Bitcoin P2P session rather than submitting the candidate through the RPC `submitblock` method.
- The test uses regtest network magic only on its dedicated test peer. Production peers and codec calls still default to Mainnet magic.
- The app-generated candidate runs through the same payout/coinbase/Merkle/PoW preflight and block-inventory preparation used by the production relay path.
- If Core first requests headers, the app returns the exact candidate header only when the request locator contains its parent and the candidate still extends the selected tip; stale cached candidates are not served as extensions.
- Bitcoin Core must request the announced block with `getdata`; the test responds using the production `serveGetData` implementation, then checks the exact block hash in Core's active chain using RPC read-only queries.
- Peer `reject` messages are parsed with bounds and surfaced in real-device diagnostics. This reports the peer's explicit rejection reason when the peer sends BIP61 messages; a lack of a reject message is not evidence of acceptance.

## What this proves when CI passes

The exact serialized app candidate passed local structural and payout checks, was announced to a real Bitcoin Core regtest peer, was requested by that peer, was served over P2P, and was accepted into that regtest node's active chain. The active-chain hash must exactly match the candidate hash.

## What it does not prove

Regtest acceptance is not a Mainnet block or payout. Mainnet difficulty, live peer policy, current consensus state, transaction scripts in arbitrary blocks, and wallet receipt remain separate. The mobile app remains a header-only client, not a full validating Bitcoin node. Its production candidate builder remains Mainnet-PoW-limited by default; the relaxed target and regtest magic are test-only inputs.
