/* The integer division helpers the 32-bit arm build needs (ARMv7-A Thumb-2 has UDIV only on some cores; the build targets plain v7): the NDK build links
 * clang's builtins for them, the zig build (build-zig.sh) has no compiler runtime, so they are here, hidden. Shift and subtract, no division inside. */
#include <stdint.h>
typedef struct { uint32_t q, r; } uqr;
__attribute__((visibility("hidden"))) uqr __aeabi_uidivmod(uint32_t n, uint32_t d) {
    uqr o = { 0, 0 };
    if (!d) { o.q = 0xffffffffu; o.r = n; return o; }       /* (division by zero: the caller's bug; no trap) */
    for (int i = 31; i >= 0; i--) {
        o.r = (o.r << 1) | ((n >> i) & 1);
        if (o.r >= d) { o.r -= d; o.q |= 1u << i; }
    }
    return o;
}
__attribute__((visibility("hidden"))) uint32_t __aeabi_uidiv(uint32_t n, uint32_t d) { return __aeabi_uidivmod(n, d).q; }
typedef struct { int32_t q, r; } sqr;
__attribute__((visibility("hidden"))) sqr __aeabi_idivmod(int32_t n, int32_t d) {
    uint32_t un = n < 0 ? 0u - (uint32_t)n : (uint32_t)n, ud = d < 0 ? 0u - (uint32_t)d : (uint32_t)d;
    uqr u = __aeabi_uidivmod(un, ud);
    sqr o = { (n < 0) != (d < 0) ? -(int32_t)u.q : (int32_t)u.q, n < 0 ? -(int32_t)u.r : (int32_t)u.r };
    return o;
}
__attribute__((visibility("hidden"))) int32_t __aeabi_idiv(int32_t n, int32_t d) { return __aeabi_idivmod(n, d).q; }
