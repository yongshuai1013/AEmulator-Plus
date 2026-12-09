// Host test of isaemu.h (x86-64 or arm64): every word is built from the architecture's field layout and the result is
// compared with the plain C meaning of the instruction.   gcc -O1 -mcx16 -o isaemu_test isaemu_test.c -latomic && ./isaemu_test
#include <stdio.h>
#include <string.h>
typedef unsigned long u64; typedef unsigned int u32; typedef unsigned short u16; typedef unsigned char u8;
#include "../isaemu.h"
static int fails, checks;
#define CHECK(c, ...) do { checks++; if (!(c)) { fails++; printf("FAIL line %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)
static u32 amo(int size, int a, int rr, int rs, int o3, int op, int rn, int rt) {
    return (u32)size << 30 | 0x38200000u | (u32)a << 23 | (u32)rr << 22 | (u32)rs << 16 | (u32)o3 << 15 | (u32)op << 12 | (u32)rn << 5 | (u32)rt;
}
int main(void) {
    static u64 mem[4] __attribute__((aligned(16)));
    struct isa_regs r;
    // ldapr family (the word the linker died on: 0x38bfc308 = ldaprb w8, [x24])
    memset(&r, 0, sizeof r); mem[0] = 0x1122334455667788UL; r.x[24] = (u64)mem; r.x[8] = ~0UL;
    CHECK(isa_emulate(&r, 0x38bfc308u) == ISA_LRCPC && r.x[8] == 0x88, "ldaprb got %lx", r.x[8]);
    r.x[8] = ~0UL; CHECK(isa_emulate(&r, 0x78bfc308u) == ISA_LRCPC && r.x[8] == 0x7788, "ldaprh");
    r.x[8] = ~0UL; CHECK(isa_emulate(&r, 0xb8bfc308u) == ISA_LRCPC && r.x[8] == 0x55667788UL, "ldapr w");
    r.x[8] = 0;    CHECK(isa_emulate(&r, 0xf8bfc308u) == ISA_LRCPC && r.x[8] == 0x1122334455667788UL, "ldapr x");
    CHECK(isa_emulate(&r, 0xf8bfc31fu) == ISA_LRCPC, "ldapr xzr");
    CHECK(isa_emulate(&r, 0xf8a0c308u) == ISA_NONE, "ldapr with Rs != 31 is not ldapr");
    // ldapur / stlur / ldapurs
    memset(mem, 0, sizeof mem); mem[1] = 0x80ff7fff80ff7f80UL; r.x[1] = (u64)mem + 8 + 4;                       // base is 4 above mem[1]
    #define RC2(size, opc, imm, rn, rt) ((u32)(size) << 30 | 0x19000000u | (u32)(opc) << 22 | (u32)((imm) & 0x1ff) << 12 | (u32)(rn) << 5 | (u32)(rt))
    CHECK(isa_emulate(&r, RC2(0, 1, -4, 1, 2)) == ISA_LRCPC && r.x[2] == 0x80, "ldapurb %lx", r.x[2]);
    CHECK(isa_emulate(&r, RC2(0, 2, -4, 1, 2)) == ISA_LRCPC && r.x[2] == 0xffffffffffffff80UL, "ldapursb x %lx", r.x[2]);
    CHECK(isa_emulate(&r, RC2(0, 3, -4, 1, 2)) == ISA_LRCPC && r.x[2] == 0xffffff80UL, "ldapursb w %lx", r.x[2]);
    CHECK(isa_emulate(&r, RC2(1, 2, -3, 1, 2)) == ISA_LRCPC && r.x[2] == 0xffffffffffffff7fUL, "ldapursh %lx", r.x[2]);
    CHECK(isa_emulate(&r, RC2(2, 2, -4, 1, 2)) == ISA_LRCPC && r.x[2] == 0xffffffff80ff7f80UL, "ldapursw %lx", r.x[2]);
    CHECK(isa_emulate(&r, RC2(3, 2, 0, 1, 2)) == ISA_NONE, "no 64-bit signed form");
    r.x[3] = 0xdeadbeefcafef00dUL; CHECK(isa_emulate(&r, RC2(3, 0, 8, 1, 3)) == ISA_LRCPC, "stlur x");
    CHECK(*(u64 *)((char *)mem + 8 + 4 + 8) == 0xdeadbeefcafef00dUL, "stlur stored");
    // swp / ldadd / ldclr / ldeor / ldset / min-max on all sizes
    memset(&r, 0, sizeof r);
    r.x[5] = (u64)mem;
    for (int size = 0; size < 4; size++) {
        u64 mask = size == 3 ? ~0UL : (1UL << (8 << size)) - 1, sgn = 1UL << ((8 << size) - 1);
        u64 base = 0x1234567890abcdefUL & mask, v = 0xf0f0f0f0f0f0f0f0UL & mask;
        const char *nm[] = { "add", "clr", "eor", "set", "smax", "smin", "umax", "umin" };
        for (int op = 0; op < 8; op++) {
            mem[0] = base; r.x[6] = v; r.x[7] = 0xabcdabcdabcdabcdUL;
            int rc = isa_emulate(&r, amo(size, 1, 1, 6, 0, op, 5, 7));
            u64 exp;
            long sb = (long)((base ^ sgn) - sgn), sv = (long)((v ^ sgn) - sgn);                  // sign-extended from the access size
            switch (op) {
            case 0: exp = (base + v) & mask; break; case 1: exp = base & ~v; break; case 2: exp = base ^ v; break; case 3: exp = base | v; break;
            case 4: exp = (sb > sv ? base : v); break; case 5: exp = (sb < sv ? base : v); break;
            case 6: exp = base > v ? base : v; break; default: exp = base < v ? base : v; break;
            }
            CHECK(rc == ISA_LSE && r.x[7] == base && (mem[0] & mask) == exp, "ld%s size %d: old %lx mem %lx want %lx", nm[op], size, r.x[7], mem[0] & mask, exp);
        }
        mem[0] = base; r.x[6] = v; r.x[7] = 0;
        CHECK(isa_emulate(&r, amo(size, 1, 1, 6, 1, 0, 5, 7)) == ISA_LSE && r.x[7] == base && (mem[0] & mask) == v, "swp size %d", size);
        // st<op>: Rt = xzr, nothing written back
        mem[0] = base; r.x[6] = 1; r.x[31 - 31] = r.x[0];
        CHECK(isa_emulate(&r, amo(size, 0, 1, 6, 0, 0, 5, 31)) == ISA_LSE && (mem[0] & mask) == ((base + 1) & mask), "stadd size %d", size);
    }
    // cas: hit and miss, all sizes
    for (int size = 0; size < 4; size++) {
        u64 mask = size == 3 ? ~0UL : (1UL << (8 << size)) - 1;
        u32 casw = (u32)size << 30 | 0x08a07c00u | 1u << 22 | 1u << 15;                         // casal
        mem[0] = 0x1111111111111111UL & mask; r.x[1] = 0x1111111111111111UL & mask; r.x[2] = 0x2222222222222222UL & mask;
        CHECK(isa_emulate(&r, casw | 1u << 16 | 5u << 5 | 2u) == ISA_LSE && (mem[0] & mask) == (0x2222222222222222UL & mask) && r.x[1] == (0x1111111111111111UL & mask), "cas hit size %d", size);
        mem[0] = 0x3333333333333333UL & mask; r.x[1] = 0x1111111111111111UL & mask; r.x[2] = 0x2222222222222222UL & mask;
        CHECK(isa_emulate(&r, casw | 1u << 16 | 5u << 5 | 2u) == ISA_LSE && (mem[0] & mask) == (0x3333333333333333UL & mask) && r.x[1] == (0x3333333333333333UL & mask), "cas miss size %d", size);
    }
    // casp x2,x3,x4,x5,[x6] (64-bit) and 32-bit
    mem[0] = 0xaaaaUL; mem[1] = 0xbbbbUL; r.x[2] = 0xaaaa; r.x[3] = 0xbbbb; r.x[4] = 1; r.x[5] = 2; r.x[6] = (u64)mem;
    CHECK(isa_emulate(&r, 0x48207c00u | 1u << 30 | 2u << 16 | 6u << 5 | 4u) == ISA_LSE && mem[0] == 1 && mem[1] == 2 && r.x[2] == 0xaaaa && r.x[3] == 0xbbbb, "casp x");
    mem[0] = 0x0000000200000001UL; r.x[2] = 1; r.x[3] = 2; r.x[4] = 7; r.x[5] = 8;
    CHECK(isa_emulate(&r, 0x08207c00u | 2u << 16 | 6u << 5 | 4u) == ISA_LSE && mem[0] == 0x0000000800000007UL, "casp w");
    CHECK(isa_emulate(&r, 0x08207c00u | 3u << 16 | 6u << 5 | 4u) == ISA_NONE, "casp odd register");
    // unrelated words are left alone: ldar, ldaxr, ldr, add, nop, udf, ldaddal-lookalike
    u32 other[] = { 0xc8dffc00u, 0x885f7c00u, 0xf9400000u, 0x91000400u, 0xd503201fu, 0x00000000u, 0x78a0c000u };
    for (unsigned i = 0; i < sizeof other / sizeof *other; i++) CHECK(isa_emulate(&r, other[i]) == ISA_NONE, "word %08x must not be taken", other[i]);
    // sp as the base register
    u64 here[2] = { 5, 0 }; r.sp = (u64)here; r.x[6] = 3;
    CHECK(isa_emulate(&r, amo(3, 1, 1, 6, 0, 0, 31, 7)) == ISA_LSE && r.x[7] == 5 && here[0] == 8, "ldadd [sp]");
    printf("%d checks, %d failed\n", checks, fails);
    return fails != 0;
}
