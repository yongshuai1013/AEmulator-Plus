// qemu-user test of the SIGILL emulation on CPU models without LSE / LRCPC / DotProd:
//   zig cc --target=aarch64-linux-musl -O1 -static -nostdlib -ffreestanding -fno-builtin -fno-stack-protector -fno-pic -no-pie -o t isaemu_qemu_test.c
//   for c in cortex-a53 cortex-a57; do qemu-aarch64 -cpu $c ./t; done     (expect: failures=0; qemu 8.2 "max" mis-executes ldapursb itself)
// freestanding arm64 test: the same hook as run64.c's isa_try(), on a CPU model without LSE / LRCPC
typedef unsigned long u64; typedef unsigned int u32; typedef unsigned short u16; typedef unsigned char u8;
#include "../isaemu.h"
static long sc(long n, long a, long b, long c, long d) {
    register long x8 __asm__("x8") = n, x0 __asm__("x0") = a, x1 __asm__("x1") = b, x2 __asm__("x2") = c, x3 __asm__("x3") = d;
    __asm__ volatile(".arch armv8.4-a+lse+rcpc\n svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory"); return x0;
}
static int traps;
static void on_ill(int sig, void *info, void *uc) {
    struct { u64 fault; struct isa_regs r; u64 pstate; } *c = (void *)((char *)uc + 176);
    u32 w = *(volatile u32 *)c->r.pc;
    int k = isa_emulate(&c->r, w);
    if (!k) { u8 *v = isa_vregs(uc); if (v) k = isa_dotprod(v, w); }
    if (!k) { sc(94, 77, 0, 0, 0); }                              // exit_group(77): an instruction nobody emulates
    c->r.pc += 4; traps++;
}
struct ksa { void *h; u64 flags; void *restorer; u64 mask; };
static void put(const char *s) { u64 n = 0; while (s[n]) n++; sc(64, 1, (long)s, (long)n, 0); }
static void putn(u64 v) { char b[24]; int i = 23; b[i] = 0; do { b[--i] = '0' + v % 10; v /= 10; } while (v); put(b + i); }
static int bad;
#define EXPECT(c, name) do { if (!(c)) { bad++; put("FAIL "); put(name); put("\n"); } } while (0)
void _start(void) {
    struct ksa sa = { (void *)on_ill, 4 | 0x40000000, 0, 0 };
    sc(134, 4, (long)&sa, 0, 8);
    static u64 m[4] __attribute__((aligned(16)));
    u64 a, b, c;
    // the very instruction the Samsung died on
    m[0] = 0x1122334455667788UL; u64 p = (u64)m, r1;
    __asm__ volatile(".arch armv8.4-a+lse+rcpc\n ldaprb %w0, [%1]" : "=r"(r1) : "r"(p) : "memory"); EXPECT(r1 == 0x88, "ldaprb");
    __asm__ volatile(".arch armv8.4-a+lse+rcpc\n ldapr %x0, [%1]" : "=r"(r1) : "r"(p) : "memory"); EXPECT(r1 == 0x1122334455667788UL, "ldapr x");
    __asm__ volatile(".arch armv8.4-a+lse+rcpc\n ldaprh %w0, [%1]" : "=r"(r1) : "r"(p) : "memory"); EXPECT(r1 == 0x7788, "ldaprh");
    // refcount-style: ldaddal, 100 times, and the value it returns
    m[1] = 0; for (int i = 0; i < 100; i++) { u64 one = 1, old; __asm__ volatile(".arch armv8.4-a+lse+rcpc\n ldaddal %x1, %x0, [%2]" : "=r"(old) : "r"(one), "r"(&m[1]) : "memory"); EXPECT(old == (u64)i, "ldaddal old"); }
    EXPECT(m[1] == 100, "ldaddal total");
    { u32 x = 7, old; static u32 w[2]; w[0] = 5; __asm__ volatile(".arch armv8.4-a+lse+rcpc\n swpal %w1, %w0, [%2]" : "=r"(old) : "r"(x), "r"(&w[0]) : "memory"); EXPECT(old == 5 && w[0] == 7, "swpal w"); }
    { u64 cmp = 100, nw = 200; __asm__ volatile(".arch armv8.4-a+lse+rcpc\n casal %x0, %x1, [%2]" : "+r"(cmp) : "r"(nw), "r"(&m[1]) : "memory"); EXPECT(cmp == 100 && m[1] == 200, "casal hit");
      cmp = 100; __asm__ volatile(".arch armv8.4-a+lse+rcpc\n casal %x0, %x1, [%2]" : "+r"(cmp) : "r"(nw), "r"(&m[1]) : "memory"); EXPECT(cmp == 200 && m[1] == 200, "casal miss"); }
    { u32 x = 0x3, old; static u8 bb[2]; bb[0] = 0xf0; __asm__ volatile(".arch armv8.4-a+lse+rcpc\n ldclralb %w1, %w0, [%2]" : "=r"(old) : "r"(x), "r"(&bb[0]) : "memory"); EXPECT(old == 0xf0 && bb[0] == 0xf0, "ldclralb"); }
    { u64 one = 1; __asm__ volatile(".arch armv8.4-a+lse+rcpc\n stadd %x0, [%1]" :: "r"(one), "r"(&m[1]) : "memory"); EXPECT(m[1] == 201, "stadd"); }
    { u64 x2 = 1, x3 = 2; m[2] = 1; m[3] = 2; register u64 r2 __asm__("x2") = 1, r3 __asm__("x3") = 2, r4 __asm__("x4") = 9, r5 __asm__("x5") = 10;
      __asm__ volatile(".arch armv8.4-a+lse+rcpc\n caspal x2, x3, x4, x5, [%4]" : "+r"(r2), "+r"(r3) : "r"(r4), "r"(r5), "r"(&m[2]) : "memory"); EXPECT(m[2] == 9 && m[3] == 10 && r2 == 1 && r3 == 2, "caspal"); (void)x2; (void)x3; }
    { u64 x; m[0] = 0xdeadbeef80ff7f80UL; __asm__ volatile(".arch armv8.4-a+lse+rcpc\n ldapursb %x0, [%1, #-3]" : "=r"(x) : "r"((u64)m + 3) : "memory"); EXPECT(x == 0xffffffffffffff80UL || x == 0xffffffffffffff80UL, "ldapursb"); (void)a; (void)b; (void)c;
      u64 v = 0x1234; __asm__ volatile(".arch armv8.4-a+lse+rcpc\n stlur %x0, [%1, #8]" :: "r"(v), "r"(&m[1]) : "memory"); EXPECT(m[2] == 0x1234, "stlur"); }
    // FEAT_DotProd: real sdot / udot, vector and by-element, 64- and 128-bit; compared with the plain C meaning
    {
        u8 n[16], m[16], d0[16], out[16], ref[16]; int bad0 = bad;
        for (int i = 0; i < 16; i++) { n[i] = (u8)(i * 37 + 11); m[i] = (u8)(250 - i * 29); d0[i] = (u8)(i * 7 + 1); }
        #define LOADS "ld1 {v1.16b}, [%0]\n ld1 {v2.16b}, [%1]\n ld1 {v3.16b}, [%2]\n "
        #define DOT(name, ins, vd) do { for (int i = 0; i < 16; i++) out[i] = 0xee; \
            __asm__ volatile(".arch armv8.4-a+dotprod\n " LOADS ins "\n st1 {" vd ".16b}, [%3]\n" :: "r"(n), "r"(m), "r"(d0), "r"(out) : "memory", "v1", "v2", "v3", "v17"); \
            for (int i = 0; i < 16; i++) EXPECT(out[i] == ref[i], name); } while (0)
        #define REF(uns, q, idx) do { u32 dd[4]; for (int e = 0; e < 4; e++) dd[e] = *(u32 *)(d0 + 4 * e); \
            for (int e = 0; e < (q ? 4 : 2); e++) { int sum = 0; for (int i = 0; i < 4; i++) { u8 a = n[4 * e + i], b = (idx) < 0 ? m[4 * e + i] : m[4 * (idx) + i]; \
                sum += (uns) ? (int)a * (int)b : (int)(signed char)a * (int)(signed char)b; } dd[e] += (u32)sum; } \
            if (!(q)) { dd[2] = dd[3] = 0; } for (int e = 0; e < 4; e++) *(u32 *)(ref + 4 * e) = dd[e]; } while (0)
        REF(1, 1, -1); DOT("udot 16b", "mov v17.16b, v3.16b\n udot v17.4s, v1.16b, v2.16b", "v17");
        REF(0, 1, -1); DOT("sdot 16b", "mov v17.16b, v3.16b\n sdot v17.4s, v1.16b, v2.16b", "v17");
        REF(1, 0, -1); DOT("udot 8b", "mov v17.16b, v3.16b\n udot v17.2s, v1.8b, v2.8b", "v17");
        REF(0, 0, -1); DOT("sdot 8b", "mov v17.16b, v3.16b\n sdot v17.2s, v1.8b, v2.8b", "v17");
        REF(1, 1, 2); DOT("udot elt 2", "mov v17.16b, v3.16b\n udot v17.4s, v1.16b, v2.4b[2]", "v17");
        REF(0, 0, 3); DOT("sdot elt 3 8b", "mov v17.16b, v3.16b\n sdot v17.2s, v1.8b, v2.4b[3]", "v17");
        REF(1, 1, 1); DOT("udot elt 1", "mov v17.16b, v3.16b\n udot v17.4s, v1.16b, v2.4b[1]", "v17");
        REF(0, 1, 0); DOT("sdot elt 0", "mov v17.16b, v3.16b\n sdot v17.4s, v1.16b, v2.4b[0]", "v17");
        // Rm above v15: the by-element form takes its 5th register bit from M
        { for (int i = 0; i < 16; i++) out[i] = 0xee;
          __asm__ volatile(".arch armv8.4-a+dotprod\n " LOADS "mov v20.16b, v2.16b\n mov v17.16b, v3.16b\n udot v17.4s, v1.16b, v20.4b[3]\n st1 {v17.16b}, [%3]\n" :: "r"(n), "r"(m), "r"(d0), "r"(out) : "memory", "v1", "v2", "v3", "v17", "v20");
          REF(1, 1, 3); for (int i = 0; i < 16; i++) EXPECT(out[i] == ref[i], "udot v20.4b[3]"); }
        // the accumulator is also a source: udot v1.4s, v1.16b, v1.16b (all three the same register)
        { for (int i = 0; i < 16; i++) out[i] = 0xee; u32 e0[4];
          __asm__ volatile(".arch armv8.4-a+dotprod\n ld1 {v1.16b}, [%0]\n udot v1.4s, v1.16b, v1.16b\n st1 {v1.16b}, [%1]\n" :: "r"(n), "r"(out) : "memory", "v1");
          for (int e = 0; e < 4; e++) { u32 s = 0; for (int i = 0; i < 4; i++) s += (u32)n[4 * e + i] * n[4 * e + i]; e0[e] = *(u32 *)(n + 4 * e) + s; }
          for (int e = 0; e < 4; e++) EXPECT(*(u32 *)(out + 4 * e) == e0[e], "udot aliased"); }
        if (bad == bad0) put("dotprod ok\n");
    }
    put("traps="); putn((u64)traps); put(" failures="); putn((u64)bad); put("\n");
    sc(94, bad ? 1 : 0, 0, 0, 0);
}
