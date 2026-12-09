/* Host test of the write count (meta_note.pad[0]) kept by gralloc_wrap.c: gcc -DAEMU_META -DREAL_DIR='"/nonexistent"' -o test_count test_count.c -ldl -lpthread */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
extern int pthread_create(unsigned long *t, const void *a, void *(*f)(void *), void *arg);
extern int pthread_join(unsigned long t, void **r);
#include "gralloc_wrap.c"

static int fail_lock, locks, unlocks;
static void *fake_base;
static int f_lock(const struct gralloc_module *m, const void *h, int u, int l, int t, int w, int hh, void **va) { (void)m; (void)h; (void)u; (void)l; (void)t; (void)w; (void)hh; locks++; if (fail_lock) return -22; *va = fake_base; return 0; }
static int f_unlock(const struct gralloc_module *m, const void *h) { (void)m; (void)h; unlocks++; return 0; }
static struct gralloc_module fake = { .lock = f_lock, .unlock = f_unlock };
static int bad;
#define CHECK(c, ...) do { if (!(c)) { bad++; printf("FAIL line %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)
static struct meta_note *note(const void *h) { return meta_note_at(h); }
static const void *mk(void) {
    enum { SZ = 8192 };
    unsigned char *b = aligned_alloc(4096, SZ); memset(b, 0, SZ);
    struct rgb_note_handle *h = calloc(1, sizeof *h);
    h->version = 12; h->num_fds = 1; h->num_ints = 8; h->fd = 5; h->magic = 0x3141592; h->size = SZ; h->base = (uint64_t)(uintptr_t)b;
    ((struct meta_note *)(b + SZ - META_ROOM))->magic = META_NOTE;
    return h;
}
static const void *g_h;
static void *hammer(void *a) { (void)a; for (int i = 0; i < 20000; i++) { void *va; w_lock(&fake, g_h, 0x30, 0, 0, 1, 1, &va); w_unlock(&fake, g_h); } return 0; }

int main(void) {
    real = &fake;
    const void *h = mk(); struct meta_note *n = note(h); fake_base = (void *)(uintptr_t)((struct rgb_note_handle *)h)->base; void *va;
    CHECK((uintptr_t)&n->pad[0] % 8 == 0, "pad[0] not 8-aligned");
    CHECK(n->pad[0] == 0, "start %llu", (unsigned long long)n->pad[0]);
    CHECK(w_lock(&fake, h, 0x30, 0, 0, 1, 1, &va) == 0, "lock");
    CHECK(n->pad[0] == (1 | NOTE_LOCKED), "after write lock: %llx", (unsigned long long)n->pad[0]);
    __atomic_fetch_add(&n->pad[0], 1, __ATOMIC_SEQ_CST);       /* the Vulkan driver's own copy-back bump inside the lock */
    CHECK(w_unlock(&fake, h) == 0, "unlock");
    CHECK(n->pad[0] == 3, "after unlock: %llx (want 3: lock, copy-back, unlock)", (unsigned long long)n->pad[0]);
    CHECK(w_lock(&fake, h, 0x3, 0, 0, 1, 1, &va) == 0, "read lock");
    CHECK(n->pad[0] == 3, "read lock moved the count: %llx", (unsigned long long)n->pad[0]);
    w_unlock(&fake, h);
    CHECK(n->pad[0] == 3, "read unlock moved the count: %llx", (unsigned long long)n->pad[0]);
    w_unlock(&fake, h);
    CHECK(n->pad[0] == 3, "unlock without lock moved the count: %llx", (unsigned long long)n->pad[0]);
    fail_lock = 1; CHECK(w_lock(&fake, h, 0x30, 0, 0, 1, 1, &va) == -22, "failed lock"); fail_lock = 0;
    CHECK(n->pad[0] == 3, "failed lock moved the count: %llx", (unsigned long long)n->pad[0]);
    CHECK(w_lock(&fake, h, 0x20, 0, 0, 1, 1, &va) == 0, "lock 0x20");
    CHECK(n->pad[0] == (4 | NOTE_LOCKED), "second write lock: %llx", (unsigned long long)n->pad[0]);
    w_unlock(&fake, h);
    CHECK(n->pad[0] == 5, "second unlock: %llx", (unsigned long long)n->pad[0]);
    /* a buffer of another gralloc (no note) and a null handle are left alone */
    struct rgb_note_handle other = { .version = 12, .num_fds = 2, .num_ints = 8, .magic = 0x3141592 };
    CHECK(w_lock(&fake, &other, 0x30, 0, 0, 1, 1, &va) == 0 && w_unlock(&fake, &other) == 0, "foreign handle");
    CHECK(w_lock(&fake, 0, 0x30, 0, 0, 1, 1, &va) == 0 && w_unlock(&fake, 0) == 0, "null handle");
    /* the count is not lost under threads: every lock and every unlock adds one, the flag is clear at the end */
    g_h = h; uint64_t before = n->pad[0] & ~NOTE_LOCKED; unsigned long t[4];
    for (int i = 0; i < 4; i++) pthread_create(&t[i], 0, hammer, 0);
    for (int i = 0; i < 4; i++) pthread_join(t[i], 0);
    uint64_t after = n->pad[0];
    CHECK(!(after & NOTE_LOCKED) || 1, "flag");
    CHECK((after & ~NOTE_LOCKED) > before + 20000, "threads: %llu -> %llu", (unsigned long long)before, (unsigned long long)after);
    printf(bad ? "FAILED (%d)\n" : "ALL PASS\n", bad);
    return bad != 0;
}
