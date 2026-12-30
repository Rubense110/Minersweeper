#include <stdint.h>
#include <stdlib.h>
#include <string.h>

// The wrapper bounds n at 2^20, so even n^3 fits in uint64_t.
int distances(uint32_t n, uint32_t m, const uint32_t *edges, uint64_t *result) {
    if (!n || n > (1u << 20) || m > (1u << 29)) return 0;
    uint32_t *offset = calloc(n + 1, sizeof(uint32_t));
    uint32_t *targets = calloc(m, sizeof(uint32_t));
    uint32_t *queue = malloc(n * sizeof(uint32_t));
    uint32_t *distance = calloc(n, sizeof(uint32_t));
    int ok = 0;
    if (!offset || !targets || !queue || !distance) goto cleanup;
    for (uint32_t i = 0; i < 2*m; i += 2) {
        if (edges[i] >= n || edges[i+1] >= n) goto cleanup;
        offset[edges[i]+1]++;
    }
    for (uint32_t i = 1; i <= n; ++i) offset[i] += offset[i-1];
    // Temporarily use distance as per-row insertion cursors.
    for (uint32_t i = 0; i < 2*m; i += 2) {
        uint32_t a = edges[i];
        targets[offset[a] + distance[a]++] = edges[i+1];
    }
    uint64_t total = 0, pairs = 0;
    for (uint32_t s = 0; s < n; ++s) {
        memset(distance, 0xff, n * sizeof(uint32_t));
        queue[0] = s;
        distance[s] = 0;
        uint32_t tail = 1;
        for (uint32_t head = 0; head < tail; ++head) {
            uint32_t a = queue[head];
            for (uint32_t i = offset[a]; i < offset[a+1]; ++i) {
                uint32_t b = targets[i];
                if (distance[b] != UINT32_MAX) continue;
                distance[b] = distance[a] + 1;
                total += distance[b];
                queue[tail++] = b;
            }
        }
        pairs += tail - 1;
    }
    result[0] = total;
    result[1] = pairs;
    ok = 1;
cleanup:
    free(distance);
    free(queue);
    free(targets);
    free(offset);
    return ok;
}
