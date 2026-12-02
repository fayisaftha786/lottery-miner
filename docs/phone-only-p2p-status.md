# Phone-only Bitcoin Mainnet P2P miner — implementation and verification status

This branch is configured so the Android app's visible Start action uses direct Bitcoin Mainnet P2P. The P2P path does not use Stratum, a pool, a Gateway, a proxy, or externally supplied hashrate.

## Implemented

- Mainnet P2P message framing with network magic, command/padding checks, payload bounds, exact frame length, and SHA256d checksums.
- Canonical CompactSize encoding/decoding and bounded getheaders/headers/inventory message parsing.
- DNS seed discovery and outbound TCP connections to Bitcoin Mainnet peers, version/verack handshake, ping/pong, and independent reader/writer handling.
- Header PoW checks, compact target decoding, Mainnet PoW limit, chainwork calculation, contextual previous-hash linkage, 2016-block difficulty retarget selection, previous-11-block Median Time Past, two-hour future-time bound, and buried BIP34/BIP66/BIP65 version floors.
- Sequential header synchronization from the hard-coded Mainnet genesis header using exponential ancestor locators read from the durable header journal. Final peer quorum checks use a one-entry selected-tip locator so an empty response from a lagging peer cannot be mistaken for exact-tip agreement. At least two peers from distinct approximate IP network groups (/16 for IPv4 and /32 for IPv6) are required. The app compares cumulative header chainwork and reports this as network-prefix-diverse peer agreement. This is a diversity heuristic only; IP prefixes do not prove different operators or autonomous systems and are not a Sybil-resistant trust quorum.
- Coinbase-only block candidate construction, BIP34 height encoding, subsidy halving, Mainnet P2PKH/P2SH and Bech32/Bech32m payout scripts, and single-transaction Merkle-root construction.
- Eight interleaved, non-overlapping nonce lanes (W1 checks 0,8,16…; W2 checks 1,9,17… etc.) using the same Bitcoin SHA256d proof-of-work equation.
- Native ARM SHA-256 acceleration where supported and self-tested, plus the native strided scan JNI API.
- The visible Android Start action launches a foreground phone-only P2P engine; the UI reports peers, synchronized header tip, worker-lane hashes, real hashrate, battery/thermal state, block announcements, and requested block payloads.
- A locally found block is announced with an `inv` inventory message only after a final stale-tip/height/parent check. Before relay, the block header PoW, coinbase-only input/output structure, null prevout, BIP34 height prefix, subsidy limit at that height, payout script template, zero locktime, and coinbase txid/Merkle-root match are checked. The full `block` payload is sent only when a peer asks for that hash using `getdata`.
- Overlapping `headers` announcements from multiple peers are trimmed through the already-applied tip before contextual validation, so duplicate delivery of the same new block does not incorrectly disconnect a peer. A non-extending competing branch invalidates the selected-chain view and stops mining rather than continuing on a potentially stale tip.
- If a saved checkpoint no longer links to a peer's active ancestry, reorg recovery can rebuild an alternate linear header journal from Mainnet genesis into a separate temporary file. A second network-prefix-diverse peer must independently rebuild and agree on the exact same current best-work tip; the journals are compared byte-for-byte as header prefixes, the new cumulative chainwork must exceed the saved chain, and only then is the replacement journal promoted with Android `AtomicFile`. If peers disagree, the existing journal is retained and mining is not resumed.
- Worker telemetry separates the safety policy's allowed lane count from lanes that have actually completed at least one real hash batch.
- Battery charging/level, battery temperature, and Android thermal-state safeguards can pause or reduce the active worker count.
- JVM and native tests cover message framing, header parsing/PoW, contextual Mainnet header rules, coinbase serialization, nonce lane partitioning, native SHA256d scanning, and inventory serialization.

## Important limits — this is not a fully validating Bitcoin node

- Header synchronization verifies proof-of-work and contextual header rules, but it does not download and validate the historical block bodies, transaction scripts, UTXO set, or every consensus deployment/activation condition. Header-chain agreement is not equivalent to full-node consensus validation.
- Validated headers are appended as exact 80-byte records to an app-private journal. Each complete batch is contextually validated before it is appended and fsynced; on restart the journal is replayed from the compiled Mainnet genesis checkpoint and revalidated before network sync resumes. A partial trailing record is discarded; a complete invalid record causes a fail-closed error. Reorganization recovery is limited to a newly rebuilt linear chain whose full header journal is independently confirmed by a second peer at the exact same tip and has greater cumulative chainwork; arbitrary multi-branch fork DAG handling, historical side-branch retention, and full reorg semantics are not implemented. A non-linking header is rejected rather than silently accepted.
- Mining templates contain only the coinbase transaction. They claim the subsidy only, include no mempool transactions or fees, and are built from the selected peer header-chain tip.
- A peer accepting a TCP write, receiving `inv`, or requesting `getdata` does not prove the block was accepted. A peer-announced matching header is evidence of propagation only; confirmations require a later best-chain view.
- Android thermal-headroom sampling is rate-limited to at most once per 10 seconds and cached between samples. On API 35+, OEM-provided thermal status thresholds are used when available; older or unsupported devices fall back to conservative limits. Categorical thermal status is still checked on each safety pass. The device's actual thermal response must still be verified on-device.
- CI can compile and test the application, but it cannot prove that a particular Android carrier/network can reach Mainnet peers or that a found block is accepted. That requires a real-device network test.
- Phone CPU hashrate is extraordinarily small compared with industrial Bitcoin ASIC hashrate. No nonce ordering or additional worker strategy changes the network target or guarantees a block.

No block has been found, accepted, confirmed, or paid out by this code. The app reports those events only when directly observed.
