#include "miner_core.h"
#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>

static void hex2bin(const char *hex, uint8_t *out, size_t n) {
    for (size_t i = 0; i < n; i++) {
        unsigned hi = (unsigned)(hex[2 * i] <= '9' ? hex[2 * i] - '0' : hex[2 * i] - 'a' + 10);
        unsigned lo = (unsigned)(hex[2 * i + 1] <= '9' ? hex[2 * i + 1] - '0' : hex[2 * i + 1] - 'a' + 10);
        out[i] = (uint8_t)((hi << 4) | lo);
    }
}


#define CONCURRENT_INIT_THREADS 16

static atomic_int init_test_ready = ATOMIC_VAR_INIT(0);
static atomic_int init_test_start = ATOMIC_VAR_INIT(0);

typedef struct {
    int passed;
} init_test_result;

static void *concurrent_init_worker(void *opaque) {
    init_test_result *result = (init_test_result *)opaque;
    static const char *genesis_header_hex =
        "01000000"
        "0000000000000000000000000000000000000000000000000000000000000000"
        "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a"
        "29ab5f49"
        "ffff001d"
        "1dac2b7c";
    static const uint8_t expected_display[32] = {
        0x00, 0x00, 0x00, 0x00, 0x00, 0x19, 0xd6, 0x68, 0x9c, 0x08, 0x5a, 0xe1, 0x65, 0x83, 0x1e, 0x93,
        0x4f, 0xf7, 0x63, 0xae, 0x46, 0xa2, 0xa6, 0xc1, 0x72, 0xb3, 0xf1, 0xb6, 0x0a, 0x8c, 0xe2, 0x6f
    };

    atomic_fetch_add_explicit(&init_test_ready, 1, memory_order_release);
    while (atomic_load_explicit(&init_test_start, memory_order_acquire) == 0) {
        /* Release all workers together to exercise first-use initialization. */
    }

    miner_core_init();
    if (miner_core_selftest_ok() != 1) return NULL;

    uint8_t header[80], digest[32];
    hex2bin(genesis_header_hex, header, sizeof(header));
    miner_sha256d_header(header, digest);
    for (size_t i = 0; i < sizeof(digest); i++) {
        if (digest[sizeof(digest) - 1 - i] != expected_display[i]) return NULL;
    }
    result->passed = 1;
    return NULL;
}

static void test_concurrent_first_use_initialization(void) {
    pthread_t threads[CONCURRENT_INIT_THREADS];
    init_test_result results[CONCURRENT_INIT_THREADS] = {{0}};

    for (int i = 0; i < CONCURRENT_INIT_THREADS; i++) {
        if (pthread_create(&threads[i], NULL, concurrent_init_worker, &results[i]) != 0) {
            fprintf(stderr, "could not create native initialization test thread %d\\n", i);
            abort();
        }
    }
    while (atomic_load_explicit(&init_test_ready, memory_order_acquire) < CONCURRENT_INIT_THREADS) {
        /* Wait until all workers are poised at the start gate. */
    }
    atomic_store_explicit(&init_test_start, 1, memory_order_release);

    for (int i = 0; i < CONCURRENT_INIT_THREADS; i++) {
        if (pthread_join(threads[i], NULL) != 0) {
            fprintf(stderr, "could not join native initialization test thread %d\\n", i);
            abort();
        }
        assert(results[i].passed == 1);
    }
}

int main(void) {
    test_concurrent_first_use_initialization();
    miner_core_init();
    assert(miner_core_selftest_ok() == 1);
    /* Pair-loop logic (ordering, odd counts, stride, wrap-around, overflow) must equal the single loop. */
    assert(miner_core_pair_logic_selftest() == 1);
    {
        const int ways = miner_core_interleave_ways();
        assert(ways == 1 || ways == 2);
        if (!miner_core_uses_hw()) assert(ways == 1); /* never interleave without the verified HW path */
    }

    uint8_t header[80] = {0};
    uint8_t target[32];
    memset(target, 0xff, sizeof(target));

    uint32_t found[2] = {0};
    uint32_t best_nonce = 0;
    uint32_t overflow = 0;
    double best_diff = 0.0;

    uint32_t stored = miner_scan(header, 0, 10, target, found, 1,
                                 &best_diff, &best_nonce, &overflow);
    assert(stored == 1);
    assert(overflow == 9);
    assert(best_diff > 0.0);

    /* Verify inclusive hash <= target at the exact Bitcoin genesis hash. */
    static const char *genesis_header_hex =
        "01000000"
        "0000000000000000000000000000000000000000000000000000000000000000"
        "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a"
        "29ab5f49"
        "ffff001d"
        "1dac2b7c";
    hex2bin(genesis_header_hex, header, sizeof(header));
    uint8_t digest_le[32];
    uint8_t exact_target[32];
    miner_sha256d_header(header, digest_le);
    for (size_t i = 0; i < 32; i++) exact_target[i] = digest_le[31 - i];

    uint32_t genesis_nonce = 0;
    stored = miner_scan(header, 2083236893u, 1, exact_target, &genesis_nonce, 1,
                        &best_diff, &best_nonce, &overflow);
    assert(stored == 1);
    assert(genesis_nonce == 2083236893u);

    /* Native search telemetry must return the exact winning hash in display order. */
    uint8_t best_hash_display[32];
    stored = miner_scan_strided_with_best_hash(
        header, 2083236893u, 1u, 1u, exact_target, &genesis_nonce, 1,
        &best_diff, &best_nonce, &overflow, best_hash_display
    );
    assert(stored == 1);
    assert(genesis_nonce == 2083236893u);
    assert(memcmp(best_hash_display, exact_target, sizeof(best_hash_display)) == 0);

    /*
     * Independent SHA-256d known-answer vectors generated with Python hashlib
     * (hashlib.sha256(hashlib.sha256(header).digest()).digest()).
     * These expected digests are fixed external vectors, not values derived
     * from miner_sha256d_header(), so they detect a shared hashing defect.
     */
    static const struct {
        const char *header_hex;
        const char *digest_hex;
    } independent_vectors[] = {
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
    for (size_t v = 0; v < sizeof(independent_vectors) / sizeof(independent_vectors[0]); v++) {
        hex2bin(independent_vectors[v].header_hex, header, sizeof(header));
        uint8_t expected_digest[32];
        hex2bin(independent_vectors[v].digest_hex, expected_digest, sizeof(expected_digest));
        miner_sha256d_header(header, digest_le);
        assert(memcmp(digest_le, expected_digest, sizeof(expected_digest)) == 0);
    }

    /* A target one unit below the hash must reject the same nonce. */
    for (int i = 31; i >= 0; i--) {
        if (exact_target[i] != 0) {
            exact_target[i]--;
            break;
        }
        exact_target[i] = 0xff;
    }
    stored = miner_scan(header, 2083236893u, 1, exact_target, &genesis_nonce, 1,
                        &best_diff, &best_nonce, &overflow);
    assert(stored == 0);

    /*
     * Exercise the optimized word comparison with several unrelated digest
     * patterns. An exact digest target must pass; target-1 must fail.
     */
    for (uint32_t trial = 0; trial < 4; trial++) {
        for (size_t i = 0; i < sizeof(header); i++) {
            header[i] = (uint8_t)(i * 37u + trial * 53u);
        }
        const uint32_t nonce = 0x10203040u + trial * 0x01010101u;
        header[76] = (uint8_t)nonce;
        header[77] = (uint8_t)(nonce >> 8);
        header[78] = (uint8_t)(nonce >> 16);
        header[79] = (uint8_t)(nonce >> 24);

        miner_sha256d_header(header, digest_le);
        for (size_t i = 0; i < 32; i++) exact_target[i] = digest_le[31 - i];

        stored = miner_scan(header, nonce, 1, exact_target, &genesis_nonce, 1,
                            &best_diff, &best_nonce, &overflow);
        assert(stored == 1 && genesis_nonce == nonce);

        int decremented = 0;
        for (int i = 31; i >= 0; i--) {
            if (exact_target[i] != 0) {
                exact_target[i]--;
                decremented = 1;
                break;
            }
            exact_target[i] = 0xff;
        }
        assert(decremented);
        stored = miner_scan(header, nonce, 1, exact_target, &genesis_nonce, 1,
                            &best_diff, &best_nonce, &overflow);
        assert(stored == 0);
    }

    /*
     * Independent SHA-256d batch vector for the production strided scan path.
     * Expected display hash and nonce were generated with Python hashlib,
     * independently of miner_sha256d_header() and scan_impl().
     */
    for (size_t i = 0; i < sizeof(header); i++) {
        header[i] = (uint8_t)(i * 37u + 53u);
    }
    memset(target, 0xff, sizeof(target));
    const uint32_t batch_start = 0x10203040u;
    const uint32_t batch_stride = 7u;
    const uint32_t batch_count = 17u;
    uint32_t batch_found[8] = {0};
    uint8_t expected_batch_best[32];
    hex2bin("1a7c6db2e535c79ad6aeb432d5fb43c0afaa3315c82fcd3dd8625736ffafa790",
            expected_batch_best, sizeof(expected_batch_best));
    stored = miner_scan_strided_with_best_hash(
        header, batch_start, batch_stride, batch_count, target,
        batch_found, 8, &best_diff, &best_nonce, &overflow, best_hash_display
    );
    assert(stored == 8);
    assert(overflow == 9);
    assert(best_nonce == 270545051u);
    assert(memcmp(best_hash_display, expected_batch_best, sizeof(expected_batch_best)) == 0);
    assert(batch_found[0] == batch_start);
    assert(batch_found[7] == batch_start + 7u * batch_stride);

    /* Nonce range wraps modulo 2^32 and visits both boundary values. */
    memset(target, 0xff, sizeof(target));
    stored = miner_scan(header, UINT32_MAX, 2, target, found, 2,
                        &best_diff, &best_nonce, &overflow);
    assert(stored == 2);
    assert(found[0] == UINT32_MAX);
    assert(found[1] == 0);


    /* Eight interleaved lanes: 0,8,..., 1,9,... through 7,15,... */
    for (uint32_t lane = 0; lane < 8; lane++) {
        uint32_t lane_found[8] = {0};
        stored = miner_scan_strided(header, lane, 8u, 4u, target, lane_found, 8,
                                    &best_diff, &best_nonce, &overflow);
        assert(stored == 4);
        for (uint32_t k = 0; k < stored; k++) {
            assert(lane_found[k] == lane + k * 8u);
        }
    }

    /* One hundred disjoint logical nonce lanes cover independent uint32 values. */
    for (uint32_t lane = 0; lane < 100; lane++) {
        uint32_t lane_found[8] = {0};
        stored = miner_scan_strided(header, lane, 100u, 4u, target, lane_found, 8,
                                    &best_diff, &best_nonce, &overflow);
        assert(stored == 4);
        for (uint32_t k = 0; k < stored; k++) {
            assert(lane_found[k] == lane + k * 100u);
        }
    }

    /* A known genesis PoW hit is found when the strided lane owns its nonce. */
    hex2bin(genesis_header_hex, header, sizeof(header));
    miner_sha256d_header(header, digest_le);
    for (size_t i = 0; i < 32; i++) exact_target[i] = digest_le[31 - i];
    const uint32_t genesis_lane = 2083236893u % 8u;
    const uint32_t genesis_ordinal = (2083236893u - genesis_lane) / 8u;
    uint32_t lane_hit = 0;
    stored = miner_scan_strided(header, 2083236893u, 8u, 1u, exact_target, &lane_hit, 1,
                                &best_diff, &best_nonce, &overflow);
    assert(stored == 1 && lane_hit == 2083236893u);
    assert(genesis_lane < 8u && genesis_ordinal > 0u);

    puts("native SHA256d self-test, inclusive target boundary, nonce wrap, bounded-hit accounting, and strided lanes passed");
    return 0;
}
