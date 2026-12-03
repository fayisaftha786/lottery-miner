# Lottery Miner v2.4 — mining probability and payout audit

Date: 2026-12-03

## Scope

This note distinguishes (1) valid ways to increase the amount of Bitcoin Mainnet proof-of-work attempted by the phone, (2) ideas that cannot improve the probability of a valid SHA-256d result, and (3) the evidence required before calling a found candidate an accepted payout.

This is an engineering note, not a block or income guarantee.

## Consensus constraint: there is no easier SHA-256d equation

Bitcoin Mainnet validates the 80-byte block header using double SHA-256. The resulting 256-bit integer must be less than or equal to the target encoded by the block's consensus-valid nBits field. A hash that satisfies a lower/easier target, or a result produced by a different hash function, is not a Bitcoin Mainnet block.

For a fixed header target T, assuming SHA-256d outputs are uniformly distributed:

- Per-hash success probability: p = (T + 1) / 2^256.
- Expected attempts: 2^256 / (T + 1), approximately difficulty × 2^32.
- For N independent attempts: P(at least one hit) = 1 - (1 - p)^N.

For very small p, this is approximately N × p. Reordering nonce values, using a different equation, searching a smaller target, or inventing a score for a hash does not alter p. Only a hash satisfying the exact Mainnet target counts.

The 32-bit nonce field is only one part of the search space. Changing the coinbase ExtraNonce changes its transaction ID and the Merkle root; a new valid timestamp or permitted block-version field can also create a new header. These are legitimate ways to construct new candidate headers after a nonce range is exhausted. They do not make any individual hash more likely to pass.

## Dated probability example — not a live device measurement

The latest supplied device report available to this audit recorded about 60.78 MH/s. A network dashboard snapshot dated 2026-12-02 reported difficulty about 145.09 trillion and estimated network hashrate around 991.6 EH/s.

Using those dated values:

- Expected work per block is approximately 145.09e12 × 2^32 = 6.23e23 hashes.
- At 60.78 MH/s, the mean waiting time is about 324.9 million years.
- Probability of at least one block in 24 hours is about 8.43e-12 as a fraction (8.43e-10%).
- Probability in one 365.25-day year is about 3.08e-9 as a fraction (3.08e-7%).

The mean waiting time is not a deadline or a promise. A result can arrive earlier or much later. The values change with difficulty and measured sustained hashrate; use fresh network data and a fresh device benchmark before displaying updated estimates.

## What is already implemented in the native hashing path

- ARMv8 SHA-256 crypto instructions are selected only when the CPU reports support and the native known-answer self-test passes.
- The 80-byte header's first 64 bytes are compressed once per candidate as a SHA-256 midstate. Each nonce then performs the two remaining SHA-256 compression operations needed for SHA-256d.
- The scanner uses the exact Mainnet target and an exact 256-bit comparison.
- Physical CPU worker threads are capped at eight. The 100 nonce lanes are logical partitions, not 100 CPU cores.
- Native tests include the Bitcoin genesis known-answer vector, independent SHA-256d vectors, inclusive target equality, nonce boundaries and strided lane checks.

A new CPU pipeline, multi-buffer NEON implementation or Vulkan/GPU backend is only an improvement if it is independently checked against the same known-answer vectors and shows a higher sustained on-device SHA-256d rate under thermal limits. Do not enable an unmeasured backend or count benchmark-only work as mining.

## Payout acceptance gates

A locally found hash is only a candidate. The payout path must keep these states distinct:

1. Local PoW: hash meets the header's Mainnet target.
2. Local coinbase audit: BIP34 height, coinbase serialization, Merkle root, configured address script and no-fee subsidy all match.
3. P2P relay: a peer requested and received the full block. An inventory announcement or socket write is not acceptance.
4. Network confirmation: independent sources report the coinbase transaction and exact output in a best-chain block.
5. Candidate identity: the confirmed block hash must match the exact locally found block hash, not merely a transaction with matching height/output.
6. Coinbase maturity: continue monitoring until the output is spendable under Bitcoin's coinbase-maturity rule. The wallet must independently show the output and the user must control the private key for the configured address.

The app's one-transaction coinbase-only block can receive the block subsidy but contains no ordinary transactions, so it earns no transaction fees. A valid coinbase-only block is not a promise that peers will accept it: the parent may become stale, a full node may reject it for any consensus reason, or another block may win the race.

## v2.4 payout-verification correction

The explorer verifier now receives the locally found candidate block hash as an expected value. Two explorers agreeing that a matching coinbase transaction is in a best-chain block is not enough to mark this candidate accepted: both reported block hashes must also match the local candidate hash. A mismatch is a separate non-mature state, and regression tests cover both mismatch and exact-match cases.

This check makes the status stricter; it cannot force miners or full nodes to accept a candidate.

## Realistic improvement programme

- Measure sustained native SHA-256d throughput at 1, 2, 4, 6 and 8 physical workers on the actual phone, with repeated rounds and thermal telemetry. Use the fastest stable setting, not a short burst.
- Profile the native hot loop before changing it. Prioritize measured bottlenecks: compression scheduling, worker batch size, allocation/locking and thermal throttling.
- Prototype multi-buffer ARM SHA-256 or Vulkan compute separately. Require identical SHA-256d vectors, exhaustive nonce/accounting tests, and a real-device sustained-rate improvement before enabling.
- Verify every candidate's parent tip and nBits immediately before relay; stop stale work promptly. The engine repeats the parent/quorum/stale check after the local coinbase audit and before persisting or relaying a found candidate.
- Accept all-uppercase Bech32 payout addresses as the same destination script as lowercase addresses, while continuing to reject mixed-case Bech32.
- Pause direct P2P CPU mining below 20% battery and resume only at 25%, in addition to the configured upper battery threshold and Android thermal guards.
- Revisit all retained payout-watch records fairly rather than checking only the newest three; legacy v2.3 IMMATURE/MATURE records whose stored explorer block hash does not match the local candidate hash are downgraded to RECHECK_REQUIRED.
- Persist and monitor local candidate metadata without ever calling it a payout before network confirmation and candidate block-hash match.
- Keep safety pauses enabled. Phone temperature, battery and Android thermal policy limit sustainable throughput.

No code change can guarantee a block or income. The honest objective is to maximize measured, valid, non-duplicated Mainnet hashes per unit time and prevent any locally found block from being misreported as a confirmed payout.
