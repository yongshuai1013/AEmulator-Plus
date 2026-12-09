// Added for AEmulator Plus (2026-12-04). GPL-3.0; see LICENSE and NOTICE.md.
//
// Guest programs built for a newer ARMv8 level than the phone's CPU: emulation of the instructions the CPU does not have.
//
// Android 17 firmware (HyperOS 4.0 here, linker64 and bionic included) is built for ARMv8.2-A: the dynamic linker alone
// has ~200 ldaprb / ldapr (FEAT_LRCPC) and ~500 cas / swp / ldadd (FEAT_LSE) inline. A phone whose CPU stops at ARMv8.0
// (Cortex-A53 / A73 / Kryo 2xx: Snapdragon 660 - 680, Helio G80-G85, Exynos 9610 ...) raises SIGILL at the first one, and
// every guest process dies with 132 in linker64 before main (the phone where it "works" has ARMv8.2+).
//
// The runner's SIGILL handler (fatal_relay) calls isa_emulate() before anything is relayed or reported. It decodes the
// faulting word; when it is one of the instructions below it does the access itself - with the same or a stronger memory
// order (everything is seq_cst here), and atomically against the guest's other threads (LL/SC on the phone) - writes the
// result registers, and the handler returns to pc + 4. Phones that have the instructions never get here.
//
//   FEAT_LRCPC   ldapr, ldaprb, ldaprh
//   FEAT_LRCPC2  ldapur*, ldapurs*, stlur*
//   FEAT_LSE     cas*, casp*, swp*, ldadd/ldclr/ldeor/ldset/ldsmax/ldsmin/ldumax/ldumin (+ the st* forms, Rt = xzr)
//   FEAT_DotProd sdot, udot (vector and by element): libc's __sched_cpucount (CPU_COUNT) is vectorised with udot, libinput with sdot
//
// No libc, no host dependency but the compiler's __atomic builtins (inline LL/SC for plain armv8-a): the same file is
// compiled for the host by tests/isaemu_test.c.

#ifndef AEMU_ISAEMU_H
#define AEMU_ISAEMU_H

#define ISA_NONE  0
#define ISA_LRCPC 1
#define ISA_LSE   2
#define ISA_DOTPROD 3

// the register file as the kernel's ucontext keeps it: x0..x30, sp, pc
struct isa_regs { u64 x[31]; u64 sp, pc; };

static inline u64 isa_rd(const struct isa_regs *r, int n) { return n == 31 ? 0 : r->x[n]; }          // xzr
static inline void isa_wr(struct isa_regs *r, int n, u64 v) { if (n != 31) r->x[n] = v; }
static inline u64 isa_base(const struct isa_regs *r, int n) { return n == 31 ? r->sp : r->x[n]; }    // sp

#define ISA_SEQ __ATOMIC_SEQ_CST
#define ISA_RLX __ATOMIC_RELAXED

// ld<op>: old value out, the new one stored; T the unsigned type of the access, S its signed twin
#define ISA_AMO(T, S, addr, val, op, out)                                                           \
    do {                                                                                            \
        T *p_ = (T *)(addr); T x_ = (T)(val), old_;                                                 \
        switch (op) {                                                                               \
        case 0: old_ = __atomic_fetch_add(p_, x_, ISA_SEQ); break;                                  \
        case 1: old_ = __atomic_fetch_and(p_, (T)~x_, ISA_SEQ); break;                              \
        case 2: old_ = __atomic_fetch_xor(p_, x_, ISA_SEQ); break;                                  \
        case 3: old_ = __atomic_fetch_or(p_, x_, ISA_SEQ); break;                                   \
        default: {                                                                                  \
            old_ = __atomic_load_n(p_, ISA_RLX);                                                    \
            for (;;) {                                                                              \
                T n_;                                                                               \
                switch (op) {                                                                       \
                case 4: n_ = (S)old_ > (S)x_ ? old_ : x_; break;      /* smax */                    \
                case 5: n_ = (S)old_ < (S)x_ ? old_ : x_; break;      /* smin */                    \
                case 6: n_ = old_ > x_ ? old_ : x_; break;            /* umax */                    \
                default: n_ = old_ < x_ ? old_ : x_; break;           /* umin */                    \
                }                                                                                   \
                if (__atomic_compare_exchange_n(p_, &old_, n_, 0, ISA_SEQ, ISA_RLX)) break;         \
            }                                                                                       \
        }                                                                                           \
        }                                                                                           \
        (out) = (u64)old_;                                                                          \
    } while (0)

#define ISA_SWP(T, addr, val, out) do { (out) = (u64)__atomic_exchange_n((T *)(addr), (T)(val), ISA_SEQ); } while (0)

// cas: Rs = the value found in memory (the compare value when the store happened)
#define ISA_CAS(T, addr, cmp, val, out)                                                             \
    do { T o_ = (T)(cmp); __atomic_compare_exchange_n((T *)(addr), &o_, (T)(val), 0, ISA_SEQ, ISA_SEQ); (out) = (u64)o_; } while (0)

static int isa_amo(struct isa_regs *r, u32 w) {
    int size = (int)(w >> 30), rs = (int)((w >> 16) & 31), rn = (int)((w >> 5) & 31), rt = (int)(w & 31);
    int o3 = (int)((w >> 15) & 1), op = (int)((w >> 12) & 7);
    u64 addr = isa_base(r, rn), v = isa_rd(r, rs), out = 0;
    if (o3) {
        if (op == 4) {                                              // ldapr / ldaprb / ldaprh: Rs must be 11111, A=1, R=0
            if (rs != 31 || ((w >> 22) & 3) != 2) return ISA_NONE;
            switch (size) {
            case 0: out = __atomic_load_n((u8 *)addr, __ATOMIC_ACQUIRE); break;
            case 1: out = __atomic_load_n((u16 *)addr, __ATOMIC_ACQUIRE); break;
            case 2: out = __atomic_load_n((u32 *)addr, __ATOMIC_ACQUIRE); break;
            default: out = __atomic_load_n((u64 *)addr, __ATOMIC_ACQUIRE); break;
            }
            isa_wr(r, rt, out);
            return ISA_LRCPC;
        }
        if (op != 0) return ISA_NONE;                               // (ST64B & co are not ours)
        switch (size) {
        case 0: ISA_SWP(u8, addr, v, out); break;
        case 1: ISA_SWP(u16, addr, v, out); break;
        case 2: ISA_SWP(u32, addr, v, out); break;
        default: ISA_SWP(u64, addr, v, out); break;
        }
    } else {
        switch (size) {
        case 0: ISA_AMO(u8, signed char, addr, v, op, out); break;
        case 1: ISA_AMO(u16, short, addr, v, op, out); break;
        case 2: ISA_AMO(u32, int, addr, v, op, out); break;
        default: ISA_AMO(u64, long, addr, v, op, out); break;
        }
    }
    isa_wr(r, rt, out);                                             // (Rt = xzr: the st<op> forms, nothing is written)
    return ISA_LSE;
}

static int isa_cas(struct isa_regs *r, u32 w) {
    int size = (int)(w >> 30), rs = (int)((w >> 16) & 31), rn = (int)((w >> 5) & 31), rt = (int)(w & 31);
    u64 addr = isa_base(r, rn), cmp = isa_rd(r, rs), val = isa_rd(r, rt), out = 0;
    switch (size) {
    case 0: ISA_CAS(u8, addr, cmp, val, out); break;
    case 1: ISA_CAS(u16, addr, cmp, val, out); break;
    case 2: ISA_CAS(u32, addr, cmp, val, out); break;
    default: ISA_CAS(u64, addr, cmp, val, out); break;
    }
    isa_wr(r, rs, out);
    return ISA_LSE;
}

// casp: Rs, Rs+1 compared with the pair at [Xn], Rt, Rt+1 stored; the pair that was found goes back to Rs, Rs+1
static int isa_casp(struct isa_regs *r, u32 w) {
    int sz = (int)((w >> 30) & 1), rs = (int)((w >> 16) & 31), rn = (int)((w >> 5) & 31), rt = (int)(w & 31);
    if ((rs & 1) || (rt & 1)) return ISA_NONE;                      // (odd or xzr register numbers are unallocated: SIGILL as on the CPU)
    u64 addr = isa_base(r, rn);
    if (!sz) {                                                      // two 32-bit halves, one 64-bit access (first register low)
        u64 cmp = (isa_rd(r, rs) & 0xffffffffUL) | (isa_rd(r, rs + 1) << 32);
        u64 val = (isa_rd(r, rt) & 0xffffffffUL) | (isa_rd(r, rt + 1) << 32), out;
        ISA_CAS(u64, addr, cmp, val, out);
        isa_wr(r, rs, out & 0xffffffffUL); isa_wr(r, rs + 1, out >> 32);
    } else {
        unsigned __int128 cmp = (unsigned __int128)isa_rd(r, rs) | ((unsigned __int128)isa_rd(r, rs + 1) << 64);
        unsigned __int128 val = (unsigned __int128)isa_rd(r, rt) | ((unsigned __int128)isa_rd(r, rt + 1) << 64), o = cmp;
        __atomic_compare_exchange_n((unsigned __int128 *)addr, &o, val, 0, ISA_SEQ, ISA_SEQ);
        isa_wr(r, rs, (u64)o); isa_wr(r, rs + 1, (u64)(o >> 64));
    }
    return ISA_LSE;
}

// ldapur / ldapurs / stlur: [Xn + simm9], opc 0 = store release, 1 = load acquire, 2 = signed load into Xt, 3 = signed load into Wt
static int isa_rcpc2(struct isa_regs *r, u32 w) {
    int size = (int)(w >> 30), opc = (int)((w >> 22) & 3), rn = (int)((w >> 5) & 31), rt = (int)(w & 31);
    long imm = (long)((w >> 12) & 0x1ff); if (imm & 0x100) imm -= 0x200;
    u64 addr = isa_base(r, rn) + (u64)imm, out = 0;
    if (opc == 0) {
        u64 v = isa_rd(r, rt);
        switch (size) {
        case 0: __atomic_store_n((u8 *)addr, (u8)v, __ATOMIC_RELEASE); break;
        case 1: __atomic_store_n((u16 *)addr, (u16)v, __ATOMIC_RELEASE); break;
        case 2: __atomic_store_n((u32 *)addr, (u32)v, __ATOMIC_RELEASE); break;
        default: __atomic_store_n((u64 *)addr, v, __ATOMIC_RELEASE); break;
        }
        return ISA_LRCPC;
    }
    if (opc == 1) {
        switch (size) {
        case 0: out = __atomic_load_n((u8 *)addr, __ATOMIC_ACQUIRE); break;
        case 1: out = __atomic_load_n((u16 *)addr, __ATOMIC_ACQUIRE); break;
        case 2: out = __atomic_load_n((u32 *)addr, __ATOMIC_ACQUIRE); break;
        default: out = __atomic_load_n((u64 *)addr, __ATOMIC_ACQUIRE); break;
        }
    } else {
        if (size == 3 || (opc == 3 && size == 2)) return ISA_NONE;  // (no such signed forms)
        switch (size) {
        case 0: out = (u64)(long)(signed char)__atomic_load_n((u8 *)addr, __ATOMIC_ACQUIRE); break;
        case 1: out = (u64)(long)(short)__atomic_load_n((u16 *)addr, __ATOMIC_ACQUIRE); break;
        default: out = (u64)(long)(int)__atomic_load_n((u32 *)addr, __ATOMIC_ACQUIRE); break;
        }
        if (opc == 3) out &= 0xffffffffUL;                          // ...into Wt
    }
    isa_wr(r, rt, out);
    return ISA_LRCPC;
}


// ---- FEAT_DotProd: sdot / udot, the vector form and the by-element form. The vector registers live in the signal frame's
// fpsimd_context (the kernel puts them back on sigreturn); vregs = its 32 x 16 bytes.
static u8 *isa_vregs(void *uc) {
    u8 *p = (u8 *)uc + 176 + 288, *end = p + 4096;                  // ucontext: uc_mcontext at 176, its __reserved at 288 in it
    while (p + 8 <= end) {
        u32 magic = *(u32 *)p, size = *(u32 *)(p + 4);
        if (magic == 0x46508001u && size >= 0x210) return p + 16;   // FPSIMD_MAGIC: head, fpsr, fpcr, then v0..v31
        if (!magic || size < 8) break;
        p += size;
    }
    return 0;
}

static int isa_dotprod(u8 *v, u32 w) {
    int q = (int)((w >> 30) & 1), uns = (int)((w >> 29) & 1), rd = (int)(w & 31), rn = (int)((w >> 5) & 31), rm, idx = -1;
    u32 vec = w & 0xbfe0fc00u, elt = w & 0xbfc0f400u;
    if (vec == 0x0e809400u || vec == 0x2e809400u) rm = (int)((w >> 16) & 31);
    else if (elt == 0x0f80e000u || elt == 0x2f80e000u) { rm = (int)(((w >> 16) & 15) | ((w >> 20) & 1) << 4); idx = (int)(((w >> 11) & 1) << 1 | ((w >> 21) & 1)); }
    else return ISA_NONE;
    u8 n[16], m[16]; u32 d[4];
    for (int i = 0; i < 16; i++) { n[i] = v[rn * 16 + i]; m[i] = v[rm * 16 + i]; }
    for (int i = 0; i < 4; i++) d[i] = *(u32 *)(v + rd * 16 + 4 * i);
    for (int e = 0; e < (q ? 4 : 2); e++) {
        int sum = 0;
        for (int i = 0; i < 4; i++) {
            u8 a = n[4 * e + i], b = idx < 0 ? m[4 * e + i] : m[4 * idx + i];
            sum += uns ? (int)a * (int)b : (int)(signed char)a * (int)(signed char)b;
        }
        d[e] += (u32)sum;                                           // (wraps, as the instruction does)
    }
    if (!q) d[2] = d[3] = 0;                                        // a 64-bit result clears the upper half
    for (int i = 0; i < 4; i++) *(u32 *)(v + rd * 16 + 4 * i) = d[i];
    return ISA_DOTPROD;
}

// Returns ISA_LRCPC / ISA_LSE when the word was emulated (the caller moves pc on), ISA_NONE for anything else.
static int isa_emulate(struct isa_regs *r, u32 w) {
    if ((w & 0x3f200c00u) == 0x38200000u) return isa_amo(r, w);                          // atomic memory operations (+ ldapr)
    if ((w & 0x3fa07c00u) == 0x08a07c00u) return isa_cas(r, w);                          // cas, casa, casl, casal (b, h, w, x)
    if ((w & 0xbfa07c00u) == 0x08207c00u) return isa_casp(r, w);                         // casp*
    if ((w & 0x3f200c00u) == 0x19000000u) return isa_rcpc2(r, w);                        // ldapur*, ldapurs*, stlur*
    return ISA_NONE;
}

#endif
