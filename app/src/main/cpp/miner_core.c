#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 199309L /* clock_gettime under strict -std=c11 */
#endif
#include "miner_core.h"
#include <string.h>
#include <stdatomic.h>
#include <time.h>

const uint32_t SHA256_K[64] = {
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2};

static const uint32_t IV[8] = {0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                               0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};

#define ROR(x, n) (((x) >> (n)) | ((x) << (32 - (n))))

static void compress_scalar(uint32_t st[8], const uint32_t win[16]) {
    uint32_t w[64];
    memcpy(w, win, 64);
    for (int i = 16; i < 64; i++) {
        uint32_t s0 = ROR(w[i - 15], 7) ^ ROR(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = ROR(w[i - 2], 17) ^ ROR(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    uint32_t a = st[0], b = st[1], c = st[2], d = st[3], e = st[4], f = st[5], g = st[6], h = st[7];
    for (int i = 0; i < 64; i++) {
        uint32_t S1 = ROR(e, 6) ^ ROR(e, 11) ^ ROR(e, 25);
        uint32_t ch = (e & f) ^ (~e & g);
        uint32_t t1 = h + S1 + ch + SHA256_K[i] + w[i];
        uint32_t S0 = ROR(a, 2) ^ ROR(a, 13) ^ ROR(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t t2 = S0 + maj;
        h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
    }
    st[0] += a; st[1] += b; st[2] += c; st[3] += d;
    st[4] += e; st[5] += f; st[6] += g; st[7] += h;
}

/* Reference 2-way compressor: exactly two sequential single compressions (used to test the pair loop on any CPU). */
static void compress2_scalar(uint32_t sa[8], const uint32_t wa[16], uint32_t sb[8], const uint32_t wb[16]) {
    compress_scalar(sa, wa);
    compress_scalar(sb, wb);
}

static compress_fn_t g_fn = compress_scalar;
static compress2_fn_t g_fn2 = NULL; /* non-NULL only after equivalence + speed gates passed */
static int g_hw = 0;
static int g_ok = 0;

static uint32_t be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}

static void digest_bytes(const uint32_t d[8], uint8_t h[32]) {
    for (int j = 0; j < 8; j++) {
        h[4 * j] = (uint8_t)(d[j] >> 24);
        h[4 * j + 1] = (uint8_t)(d[j] >> 16);
        h[4 * j + 2] = (uint8_t)(d[j] >> 8);
        h[4 * j + 3] = (uint8_t)d[j];
    }
}

/*
 * The displayed Bitcoin hash is the byte-reversed SHA-256 digest. Convert
 * the digest state directly to eight big-endian numeric words in that order.
 * This avoids writing a temporary 32-byte digest for every nonce in the hot
 * scan loop. Words are compared from most-significant to least-significant.
 */
static void digest_numeric_words(const uint32_t digest[8], uint32_t words[8]) {
    for (int i = 0; i < 8; i++) words[i] = __builtin_bswap32(digest[7 - i]);
}

static void numeric_words_to_display_bytes(const uint32_t words[8], uint8_t out[32]) {
    for (int i = 0; i < 8; i++) {
        out[4 * i] = (uint8_t)(words[i] >> 24);
        out[4 * i + 1] = (uint8_t)(words[i] >> 16);
        out[4 * i + 2] = (uint8_t)(words[i] >> 8);
        out[4 * i + 3] = (uint8_t)words[i];
    }
}

static void hash_with(compress_fn_t fn, const uint8_t header[80], uint8_t out[32]) {
    uint32_t w1[16], w2[16], w3[16], mid[8], s[8], d[8];
    for (int i = 0; i < 16; i++) w1[i] = be32(header + 4 * i);
    memcpy(mid, IV, 32);
    fn(mid, w1);
    w2[0] = be32(header + 64);
    w2[1] = be32(header + 68);
    w2[2] = be32(header + 72);
    w2[3] = be32(header + 76);
    w2[4] = 0x80000000u;
    for (int i = 5; i < 15; i++) w2[i] = 0;
    w2[15] = 640;
    memcpy(s, mid, 32);
    fn(s, w2);
    memcpy(w3, s, 32);
    w3[8] = 0x80000000u;
    for (int i = 9; i < 15; i++) w3[i] = 0;
    w3[15] = 256;
    memcpy(d, IV, 32);
    fn(d, w3);
    digest_bytes(d, out);
}

typedef struct {
    uint32_t target_words[8];
    uint32_t best_words[8];
    double bd;
    uint32_t bn;
    uint32_t nfound;
    uint32_t total_found;
    uint32_t max_found;
    uint32_t *found;
    int have_best;
} scan_ctx_t;

/*
 * Compare one nonce digest with the proof-of-work target and the current best hash directly as
 * 32-bit words. Only a new best hash needs conversion to floating point; a Mainnet target hit is
 * returned for block verification and relay by the P2P engine. Digests must be recorded in nonce
 * order so that the reported hits and best hash are independent of how they were computed.
 */
static inline void record_digest(scan_ctx_t *c, const uint32_t d[8], uint32_t n) {
    const double DIFF1 = 65535.0 * 0x1p208;
    int target_order = 0;
    int best_order = 0;
    for (int word = 0; word < 8; word++) {
        const uint32_t value = __builtin_bswap32(d[7 - word]);
        if (target_order == 0) {
            if (value < c->target_words[word]) target_order = -1;
            else if (value > c->target_words[word]) target_order = 1;
        }
        if (c->have_best && best_order == 0) {
            if (value < c->best_words[word]) best_order = -1;
            else if (value > c->best_words[word]) best_order = 1;
        }
        if (target_order != 0 && (!c->have_best || best_order != 0)) break;
    }

    if (target_order <= 0) {
        if (c->nfound < c->max_found) c->found[c->nfound++] = n;
        if (c->total_found < UINT32_MAX) c->total_found++;
    }

    if (!c->have_best || best_order < 0) {
        digest_numeric_words(d, c->best_words);
        c->have_best = 1;
        double v = 0.0;
        for (int word = 0; word < 8; word++) {
            v = v * 4294967296.0 + (double)c->best_words[word];
        }
        double diff = v > 0.0 ? DIFF1 / v : 1e300;
        /* Exact 256-bit comparison selected this better hash. Always
         * update its nonce even when the displayed double rounds equally. */
        c->bd = diff;
        c->bn = n;
    }
}

/*
 * fn2 may be NULL (single-nonce loop only). When non-NULL, nonces are hashed two at a time with the
 * interleaved compressor and recorded in the original order; an odd final nonce uses fn.
 */
static uint32_t scan_impl(compress_fn_t fn, compress2_fn_t fn2, const uint8_t header[80], uint32_t start,
                          uint32_t stride, uint32_t count,
                          const uint8_t target[32], uint32_t *found, uint32_t max_found,
                          double *best_diff, uint32_t *best_nonce, uint32_t *overflow_count,
                          uint8_t *best_hash_display) {
    uint32_t w1[16], w2[16], w2b[16], w3[16], w3b[16], mid[8];
    for (int i = 0; i < 16; i++) w1[i] = be32(header + 4 * i);
    memcpy(mid, IV, 32);
    fn(mid, w1); /* midstate: first 64 header bytes never change while scanning nonces */

    w2[0] = be32(header + 64);
    w2[1] = be32(header + 68);
    w2[2] = be32(header + 72);
    w2[3] = 0;
    w2[4] = 0x80000000u;
    for (int i = 5; i < 15; i++) w2[i] = 0;
    w2[15] = 640;
    memcpy(w2b, w2, sizeof(w2));

    for (int i = 8; i < 15; i++) w3[i] = 0;
    w3[8] = 0x80000000u;
    w3[15] = 256;
    memcpy(w3b, w3, sizeof(w3));

    scan_ctx_t ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.found = found;
    ctx.max_found = max_found;
    for (int i = 0; i < 8; i++) ctx.target_words[i] = be32(target + 4 * i);

    uint32_t i = 0;
    if (fn2 != NULL) {
        for (; i + 1u < count; i += 2u) {
            const uint32_t n0 = start + (uint32_t)((uint64_t)i * (uint64_t)stride);
            const uint32_t n1 = start + (uint32_t)((uint64_t)(i + 1u) * (uint64_t)stride);
            uint32_t sa[8], sb[8], da[8], db[8];
            w2[3] = __builtin_bswap32(n0); /* header nonce is little-endian */
            w2b[3] = __builtin_bswap32(n1);
            memcpy(sa, mid, 32);
            memcpy(sb, mid, 32);
            fn2(sa, w2, sb, w2b);
            memcpy(w3, sa, 32);
            memcpy(w3b, sb, 32);
            memcpy(da, IV, 32);
            memcpy(db, IV, 32);
            fn2(da, w3, db, w3b);
            record_digest(&ctx, da, n0);
            record_digest(&ctx, db, n1);
        }
    }
    for (; i < count; i++) {
        const uint32_t n = start + (uint32_t)((uint64_t)i * (uint64_t)stride);
        uint32_t s[8], d[8];
        w2[3] = __builtin_bswap32(n); /* header nonce is little-endian */
        memcpy(s, mid, 32);
        fn(s, w2);
        memcpy(w3, s, 32);
        memcpy(d, IV, 32);
        fn(d, w3);
        record_digest(&ctx, d, n);
    }

    *best_diff = ctx.bd;
    *best_nonce = ctx.bn;
    if (overflow_count != NULL) *overflow_count = ctx.total_found - ctx.nfound;
    if (best_hash_display != NULL) {
        if (ctx.have_best) numeric_words_to_display_bytes(ctx.best_words, best_hash_display);
        else memset(best_hash_display, 0, 32);
    }
    return ctx.nfound;
}

static void hex2bin(const char *hex, uint8_t *out, int n) {
    for (int i = 0; i < n; i++) {
        unsigned v = 0;
        for (int k = 0; k < 2; k++) {
            char c = hex[2 * i + k];
            v = v * 16 + (unsigned)(c <= '9' ? c - '0' : c - 'a' + 10);
        }
        out[i] = (uint8_t)v;
    }
}

/* Bitcoin genesis block header (nonce 2083236893) */
static const char *GENESIS_HEX =
    "01000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a"
    "29ab5f49"
    "ffff001d"
    "1dac2b7c";

static int selftest(compress_fn_t fn) {
    static const uint8_t expect_display[32] = {
        0x00, 0x00, 0x00, 0x00, 0x00, 0x19, 0xd6, 0x68, 0x9c, 0x08, 0x5a, 0xe1, 0x65, 0x83, 0x1e, 0x93,
        0x4f, 0xf7, 0x63, 0xae, 0x46, 0xa2, 0xa6, 0xc1, 0x72, 0xb3, 0xf1, 0xb6, 0x0a, 0x8c, 0xe2, 0x6f};
    uint8_t hdr[80], out[32];
    hex2bin(GENESIS_HEX, hdr, 80);
    hash_with(fn, hdr, out);
    for (int i = 0; i < 32; i++)
        if (out[31 - i] != expect_display[i]) return 0;

    uint8_t tgt[32];
    memset(tgt, 0, 32);
    tgt[4] = 0xff;
    tgt[5] = 0xff;
    hdr[76] = hdr[77] = hdr[78] = hdr[79] = 0;
    uint32_t found[4], bn, overflow = 0;
    double bd;
    uint32_t nf = scan_impl(fn, NULL, hdr, 2083236893u - 40u, 1u, 100u, tgt, found, 4, &bd, &bn, &overflow, NULL);
    if (nf != 1 || found[0] != 2083236893u || bn != 2083236893u) return 0;

    /*
     * Validate the selected implementation against independent SHA-256d
     * known-answer vectors. This executes for both scalar and ARM SHA2 paths,
     * so a CPU feature bit alone can never enable an incorrect accelerator.
     */
    static const struct {
        const char *header_hex;
        const char *digest_hex;
    } vectors[] = {
        {
            "00254a6f94b9de03284d7297bce1062b50759abfe4092e53789dc2e70c31567b"
            "a0c5ea0f34597ea3c8ed12375c81a6cbf0153a5f84a9cef3183d6287acd1f61b"
            "40658aafd4f91e43688db2d740302010",
            "739f31ec63e5b01cd933fcb42f27ece2663dd02009b9b1e0a2a809f02ffb93c2"
        },
        {
            "355a7fa4c9ee13385d82a7ccf1163b6085aacff4193e6388add2f71c41668bb0"
            "d5fa1f44698eb3d8fd22476c91b6db00254a6f94b9de03284d7297bce1062b50"
            "759abfe4092e53789dc2e70c41312111",
            "446f8c36675dcba95c9a4ea2d07b19ed400871034f1a30182597056ed6c2b66b"
        },
        {
            "6a8fb4d9fe23486d92b7dc01264b7095badf04294e7398bde2072c51769bc0e5"
            "0a2f54799ec3e80d32577ca1c6eb10355a7fa4c9ee13385d82a7ccf1163b6085"
            "aacff4193e6388add2f71c4142322212",
            "c0408d345262a2e27f6de904a895afb464127d3f65b6426821a6a4556ec10153"
        },
        {
            "9fc4e90e33587da2c7ec11365b80a5caef14395e83a8cdf2173c6186abd0f51a"
            "3f6489aed3f81d42678cb1d6fb20456a8fb4d9fe23486d92b7dc01264b7095ba"
            "df04294e7398bde2072c517643332313",
            "5f77e202d08675a2ff8d72ec616e90570ba97ad9074dec54c72a1b4eac34f01f"
        }
    };

    uint8_t expected[32];
    for (size_t v = 0; v < sizeof(vectors) / sizeof(vectors[0]); v++) {
        hex2bin(vectors[v].header_hex, hdr, 80);
        hex2bin(vectors[v].digest_hex, expected, 32);
        hash_with(fn, hdr, out);
        if (memcmp(out, expected, sizeof(expected)) != 0) return 0;
    }
    return 1;
}


/*
 * Equivalence check: the pair loop (fn2) must report exactly what the single-nonce loop (fn) reports
 * for the same scan: same hits in the same order, same overflow count, same best nonce/difficulty and
 * the same best hash bytes. Covers odd/even/zero/one counts, strides and 32-bit nonce wrap-around.
 */
static int scan_pair_equivalence(compress_fn_t fn, compress2_fn_t fn2) {
    static const struct {
        uint32_t start, stride, count;
    } cases[] = {
        {0u, 1u, 0u},          {0u, 1u, 1u},          {5u, 1u, 2u},          {11u, 2u, 3u},
        {0u, 1u, 257u},        {0xFFFFFF00u, 1u, 512u}, {5u, 3u, 1001u},      {123456u, 1u, 4096u},
        {0xFFFFFFF0u, 7u, 100u}, {42u, 65537u, 513u}};
    uint64_t rng = 0x9E3779B97F4A7C15ull;
    for (int h = 0; h < 4; h++) {
        uint8_t hdr[80], tgt[32];
        for (int i = 0; i < 80; i++) {
            rng = rng * 6364136223846793005ull + 1442695040888963407ull;
            hdr[i] = (uint8_t)(rng >> 56);
        }
        /* Loose target: roughly 1 hit in 256 nonces so ordering and overflow are exercised. */
        memset(tgt, 0xff, 32);
        tgt[0] = 0x00;
        for (size_t c = 0; c < sizeof(cases) / sizeof(cases[0]); c++) {
            uint32_t fa[4] = {0}, fb[4] = {0}, bna = 0, bnb = 0, ova = 0, ovb = 0;
            double bda = -1.0, bdb = -2.0;
            uint8_t ha[32], hb[32];
            memset(ha, 0xAA, 32);
            memset(hb, 0x55, 32);
            const uint32_t na = scan_impl(fn, NULL, hdr, cases[c].start, cases[c].stride, cases[c].count,
                                          tgt, fa, 4, &bda, &bna, &ova, ha);
            const uint32_t nb = scan_impl(fn, fn2, hdr, cases[c].start, cases[c].stride, cases[c].count,
                                          tgt, fb, 4, &bdb, &bnb, &ovb, hb);
            if (na != nb || ova != ovb || bna != bnb || memcmp(fa, fb, sizeof(fa)) != 0 ||
                memcmp(&bda, &bdb, sizeof(bda)) != 0 || memcmp(ha, hb, 32) != 0) {
                return 0;
            }
        }
        hdr[0] ^= 0x5a; /* next header differs deterministically as well */
    }
    return 1;
}

int miner_core_pair_logic_selftest(void) {
    return scan_pair_equivalence(compress_scalar, compress2_scalar);
}

#ifdef HAVE_ARM_SHA2
static double monotonic_seconds(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return -1.0;
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

/*
 * Time the single and 2-way loops on identical work, alternating, and keep each best-of-N. The
 * interleaved loop is only enabled if it is clearly faster than the single loop on this device;
 * any timing failure keeps the proven single-nonce loop.
 */
static int pair_is_faster(compress_fn_t fn, compress2_fn_t fn2) {
    uint8_t hdr[80], tgt[32];
    for (int i = 0; i < 80; i++) hdr[i] = (uint8_t)(i * 7 + 1);
    memset(tgt, 0, 32); /* effectively no hits: pure throughput */
    const uint32_t count = 1u << 17;
    double best1 = 1e30, best2 = 1e30;
    for (int round = 0; round < 4; round++) {
        uint32_t found[1], bn, ov;
        double bd;
        double t0 = monotonic_seconds();
        scan_impl(fn, NULL, hdr, 0u, 1u, count, tgt, found, 1, &bd, &bn, &ov, NULL);
        double t1 = monotonic_seconds();
        scan_impl(fn, fn2, hdr, 0u, 1u, count, tgt, found, 1, &bd, &bn, &ov, NULL);
        double t2 = monotonic_seconds();
        if (t0 < 0.0 || t1 < 0.0 || t2 < 0.0) return 0;
        if (t1 - t0 < best1) best1 = t1 - t0;
        if (t2 - t1 < best2) best2 = t2 - t1;
    }
    return best1 > 0.0 && best2 > 0.0 && best2 < best1 * 0.97;
}
#endif /* HAVE_ARM_SHA2 */

/* Single-publication initialization: scanner and benchmark may enter concurrently. */
static atomic_int g_init_state = ATOMIC_VAR_INIT(0); /* 0=uninitialized, 1=initializing, 2=ready */

void miner_core_init(void) {
    int expected = 0;
    if (atomic_compare_exchange_strong_explicit(
            &g_init_state, &expected, 1,
            memory_order_acq_rel, memory_order_acquire)) {
        g_fn = compress_scalar;
        g_fn2 = NULL;
        g_hw = 0;
        g_ok = selftest(compress_scalar);
#ifdef HAVE_ARM_SHA2
        if (arm_sha2_supported() && selftest(compress_arm)) {
            g_fn = compress_arm;
            g_hw = 1;
            /* 2-way loop: enabled only if bit-identical to the single loop AND faster on this device. */
            if (scan_pair_equivalence(compress_arm, compress_arm2) &&
                pair_is_faster(compress_arm, compress_arm2)) {
                g_fn2 = compress_arm2;
            }
        }
#endif
        atomic_store_explicit(&g_init_state, 2, memory_order_release);
        return;
    }
    while (atomic_load_explicit(&g_init_state, memory_order_acquire) != 2) {
        /* Self-tests are short; wait for the initializing thread to publish. */
    }
}

int miner_core_uses_hw(void) { miner_core_init(); return g_hw; }
int miner_core_selftest_ok(void) { miner_core_init(); return g_ok; }
int miner_core_interleave_ways(void) { miner_core_init(); return g_fn2 != NULL ? 2 : 1; }

void miner_sha256d_header(const uint8_t header[80], uint8_t out[32]) {
    miner_core_init();
    hash_with(g_fn, header, out);
}

uint32_t miner_scan(const uint8_t header[80], uint32_t start, uint32_t count,
                    const uint8_t target[32], uint32_t *found, uint32_t max_found,
                    double *best_diff, uint32_t *best_nonce, uint32_t *overflow_count) {
    miner_core_init();
    return scan_impl(g_fn, g_fn2, header, start, 1u, count, target, found, max_found, best_diff, best_nonce, overflow_count, NULL);
}

uint32_t miner_scan_strided(const uint8_t header[80], uint32_t start, uint32_t stride, uint32_t count,
                            const uint8_t target[32], uint32_t *found, uint32_t max_found,
                            double *best_diff, uint32_t *best_nonce, uint32_t *overflow_count) {
    miner_core_init();
    if (stride == 0u) return 0u;
    return scan_impl(g_fn, g_fn2, header, start, stride, count, target, found, max_found, best_diff, best_nonce, overflow_count, NULL);
}

uint32_t miner_scan_strided_with_best_hash(const uint8_t header[80], uint32_t start, uint32_t stride, uint32_t count,
                                            const uint8_t target[32], uint32_t *found, uint32_t max_found,
                                            double *best_diff, uint32_t *best_nonce, uint32_t *overflow_count,
                                            uint8_t best_hash_display[32]) {
    miner_core_init();
    if (stride == 0u || best_hash_display == NULL) return 0u;
    return scan_impl(g_fn, g_fn2, header, start, stride, count, target, found, max_found,
                     best_diff, best_nonce, overflow_count, best_hash_display);
}
