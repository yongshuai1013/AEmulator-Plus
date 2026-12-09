#define CONF_PATH "/vendor/etc/aemu-radio.conf"
#define CONF_PATH_2 "/vendor/etc/aemu-radio2.conf"
#define INT_MAX_U 0x7fffffff
#define RAT_LTE 14
#define RAT_GSM 16
#define RAT_TD_SCDMA 17
#define RAT_LTE_CA 19
#define RAT_NR 20

/* Added for AEmulator Plus (2026-12-07): the second modem instance reads its own file (see radio_service.c main) */
static const char *g_conf_path = CONF_PATH;
static char g_cfg[8192];
static size_t g_cfgl;

static void cfg_load(void) {
    g_cfgl = 0;
    int fd = open(g_conf_path, O_RDONLY);
    if (fd < 0) { g_cfg[0] = 0; return; }
    for (;;) {
        ssize_t n = read(fd, g_cfg + g_cfgl, sizeof g_cfg - 1 - g_cfgl);
        if (n <= 0) break;
        g_cfgl += (size_t)n;
        if (g_cfgl >= sizeof g_cfg - 1) break;
    }
    close(fd);
    g_cfg[g_cfgl] = 0;
    for (size_t i = 0; i < g_cfgl; i++) if (g_cfg[i] == '\n' || g_cfg[i] == '\r') g_cfg[i] = 0;
}

static const char *cfg(const char *key) {
    size_t kl = strlen(key), i = 0;
    while (i < g_cfgl) {
        size_t l = strlen(g_cfg + i);
        if (l > kl && g_cfg[i + kl] == '=' && strncmp(g_cfg + i, key, kl) == 0) return g_cfg + i + kl + 1;
        i += l + 1;
    }
    return "";
}

static i32 parse_int(const char *s) {
    i32 v = 0;
    int neg = 0;

    if (*s == '-') { neg = 1; s++; }
    while (*s >= '0' && *s <= '9') { v = v * 10 + (*s - '0'); s++; }
    return neg ? -v : v;
}

static i32 cfg_int(const char *key) {
    return parse_int(cfg(key));
}

static int hexval(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static int hex_to_bytes(const char *s, u8 *out, int cap) {
    int n = 0;
    if (!s[0]) return -1;
    while (s[0] && s[1] && n < cap) {
        int a = hexval(s[0]), b = hexval(s[1]);
        if (a < 0 || b < 0) return -1;
        out[n++] = (u8)((a << 4) | b);
        s += 2;
    }
    return n;
}

static char g_hex[256];
static i32 g_sw1, g_sw2;

static void put_hex(char **d, u32 v, int digits) {
    static const char H[] = "0123456789ABCDEF";
    for (int i = digits - 1; i >= 0; i--) *(*d)++ = H[(v >> (4 * i)) & 15];
}

static void hex_set_str(const char *s) {
    size_t i = 0;
    while (s[i] && i < sizeof g_hex - 1) { g_hex[i] = s[i]; i++; }
    g_hex[i] = 0;
}

static int path_is_mf(const char *p) {
    if (!p[0]) return 1;
    return strlen(p) == 4 && (p[0] == '3') && (p[1] == 'F' || p[1] == 'f') && p[2] == '0' && p[3] == '0';
}

static void sim_io(i32 cmd, i32 file, const char *path, i32 p1, i32 p2, i32 p3) {
    const char *key = NULL;
    int record = 0;
    g_hex[0] = 0;
    switch (file) {
    case 0x2fe2: if (path_is_mf(path)) key = "ef_iccid"; break;
    case 0x6f46: key = "ef_spn"; break;
    case 0x6fad: key = "ef_ad"; break;
    case 0x6f40: key = "ef_msisdn"; record = 1; break;
    default: break;
    }
    u8 data[64];
    int n = key ? hex_to_bytes(cfg(key), data, (int)sizeof data) : -1;
    g_sw1 = 0x90; g_sw2 = 0;
    if (cmd == 0xf2) { hex_set_str("00000000" "7F20" "02" "0000000000" "09" "00" "00" "0A" "03" "00" "838A838A"); return; }
    if (n < 0) { g_sw1 = 0x6a; g_sw2 = 0x82; return; }
    if (p1 < 0 || p1 > 255 || p2 < 0 || p2 > 255 || p3 < 0 || p3 > 255) { g_sw1 = 0x6a; g_sw2 = 0x86; return; }
    char *d = g_hex;
    if (cmd == 0xc0) {
        if (p1 != 0 || p2 != 0 || p3 != 15) { g_sw1 = 0x6a; g_sw2 = 0x86; return; }
        memcpy(d, "0000", 4); d += 4;
        put_hex(&d, (u32)n, 4);
        put_hex(&d, (u32)file, 4);
        memcpy(d, "04000000000102", 14); d += 14;
        put_hex(&d, record ? 1 : 0, 2);
        put_hex(&d, record ? (u32)n : 0, 2);
    } else if (cmd == 0xb0) {
        int off = (p1 << 8) | p2;
        if (record || p3 == 0 || off + p3 > n) { g_sw1 = 0x6a; g_sw2 = 0x86; return; }
        for (int i = 0; i < p3; i++) put_hex(&d, data[off + i], 2);
    } else if (cmd == 0xb2) {
        if (!record || p2 != 4 || p1 != 1 || p3 != n) { g_sw1 = 0x6a; g_sw2 = 0x86; return; }
        for (int i = 0; i < p3; i++) put_hex(&d, data[i], 2);
    } else { g_sw1 = 0x6d; g_sw2 = 0; return; }
    *d = 0;
}

static void pb_info(struct pb *p, i32 serial, i32 err) {
    i32 *m = aalloc(16);
    m[0] = 0; m[1] = serial; m[2] = err;
    pb_ptr(p, m, 12, -1, 0);
}

static struct hstr *hs_set(u8 *m, u32 off, const char *s, char **chars_out) {
    size_t n = strlen(s);
    char *chars = aalloc(n + 1);
    memcpy(chars, s, n);
    struct hstr *h = (struct hstr *)(m + off);
    h->ptr = (u64)(uptr)chars; h->size = (u32)n;
    *chars_out = chars;
    return h;
}

static void pb_strstruct(struct pb *p, u8 *m, size_t size, const u32 *offs, const char *const *vals, int n) {
    char *chars[8];
    for (int i = 0; i < n; i++) hs_set(m, offs[i], vals[i], &chars[i]);
    int parent = pb_ptr(p, m, size, -1, 0);
    for (int i = 0; i < n; i++) pb_ptr(p, chars[i], strlen(vals[i]) + 1, parent, offs[i]);
}

static void pb_empty_children(struct pb *p, int parent, u64 first_off, int count) {
    for (int i = 0; i < count; i++) pb_ptr(p, aalloc(16), 0, parent, first_off + 16 * (u64)i);
}

static void pb_card(struct pb *p, int present) {
    u8 *m = aalloc(40);
    i32 *w = (i32 *)m;
    int n = present ? 1 : 0;
    w[0] = present ? 1 : 0; w[1] = 0; w[2] = present ? 0 : -1; w[3] = -1; w[4] = -1;
    u8 *arr = aalloc(80);
    struct hstr *vec = (struct hstr *)(m + 24);
    vec->ptr = (u64)(uptr)arr; vec->size = (u32)n;
    i32 *a = (i32 *)arr;
    a[0] = 2; a[1] = 5; a[2] = 0;
    char *c1, *c2;
    hs_set(arr, 16, "", &c1);
    hs_set(arr, 32, "", &c2);
    int pp = pb_ptr(p, m, 40, -1, 0);
    int pa = pb_ptr(p, arr, (u64)n * 64, pp, 24);
    if (n) {
        pb_ptr(p, c1, 1, pa, 16);
        pb_ptr(p, c2, 1, pa, 32);
    }
}

static void pb_card_14(struct pb *p, int present) {
    u8 *card = aalloc(96);
    u8 *app = aalloc(64);
    i32 *status = (i32 *)card;
    i32 *app_status = (i32 *)app;
    struct hstr *apps = (struct hstr *)(card + 24);
    const char *iccid = present ? cfg("iccid") : "";
    const char *atr = present ? "3B00" : "";
    const char *aid = "A0000000871002";
    char *atr_bytes, *iccid_bytes, *eid_bytes, *aid_bytes, *label_bytes;
    int card_parent, app_parent;

    status[0] = present;
    status[2] = present ? 0 : -1;
    status[3] = -1;
    status[4] = -1;
    apps->ptr = (u64)(uptr)app;
    apps->size = present;
    app_status[0] = 2;
    app_status[1] = 5;
    hs_set(card, 48, atr, &atr_bytes);
    hs_set(card, 64, iccid, &iccid_bytes);
    hs_set(card, 80, "", &eid_bytes);
    hs_set(app, 16, aid, &aid_bytes);
    hs_set(app, 32, "USIM", &label_bytes);
    card_parent = pb_ptr(p, card, 96, -1, 0);
    app_parent = pb_ptr(p, app, present ? 64 : 0, card_parent, 24);
    if (present) {
        pb_ptr(p, aid_bytes, strlen(aid) + 1, app_parent, 16);
        pb_ptr(p, label_bytes, 5, app_parent, 32);
    }
    pb_ptr(p, atr_bytes, strlen(atr) + 1, card_parent, 48);
    pb_ptr(p, iccid_bytes, strlen(iccid) + 1, card_parent, 64);
    pb_ptr(p, eid_bytes, 1, card_parent, 80);
}

static void pb_signal(struct pb *p) {
    i32 *m = aalloc(64);
    for (int i = 0; i < 15; i++) m[i] = INT_MAX_U;
    m[0] = 20; m[1] = 99; m[8] = 99;
    pb_ptr(p, m, 60, -1, 0);
}

static void pb_reg(struct pb *p, int voice, int up, int rat) {
    size_t size = voice ? 120 : 104;
    u32 base = voice ? 32 : 16;
    u8 *m = aalloc(size);
    i32 *w = (i32 *)m;
    w[0] = up ? 1 : 0;
    w[1] = up ? rat : 0;
    if (!voice) w[3] = 1;
    *(i32 *)(m + base) = up ? 1 : 0;
    u8 *arr = aalloc(64);
    struct hstr *v0 = (struct hstr *)(m + base + 8);
    char *mcc = NULL, *mnc = NULL;
    const char *smcc = cfg("mcc"), *smnc = cfg("mnc");
    if (up) {
        v0->ptr = (u64)(uptr)arr; v0->size = 1;
        hs_set(arr, 0, smcc, &mcc);
        hs_set(arr, 16, smnc, &mnc);
        *(i32 *)(arr + 32) = 1;
        *(i32 *)(arr + 36) = 1;
    }
    int pp = pb_ptr(p, m, size, -1, 0);
    int pa = pb_ptr(p, arr, up ? 48 : 0, pp, base + 8);
    if (up) {
        pb_ptr(p, mcc, strlen(smcc) + 1, pa, 0);
        pb_ptr(p, mnc, strlen(smnc) + 1, pa, 16);
    }
    pb_empty_children(p, pp, base + 8 + 16, 4);
}

static void pb_empty_struct(struct pb *p, size_t size) { pb_ptr(p, aalloc(size + 8), size, -1, 0); }

static const u32 SETUP_OFFS[6] = { 16, 32, 48, 64, 80, 96 };

static void setup_fill(u8 *m, int ok, const char **vals) {
    static const char *const OK[6] = { "IP", "rmnet0", "10.0.2.15/24", "8.8.8.8 1.1.1.1", "10.0.2.2", "" };
    static const char *const NO[6] = { "", "", "", "", "", "" };
    i32 *w = (i32 *)m;
    w[0] = 0; w[1] = -1; w[2] = ok ? 1 : -1; w[3] = ok ? 2 : 0;
    w[28] = ok ? 1500 : 0;
    for (int i = 0; i < 6; i++) vals[i] = ok ? OK[i] : NO[i];
}

static void pb_setup(struct pb *p, int ok) {
    const char *vals[6];
    u8 *m = aalloc(128);
    setup_fill(m, ok, vals);
    pb_strstruct(p, m, 120, SETUP_OFFS, vals, 6);
}

static void pb_setup_list(struct pb *p, int n) {
    struct hstr *vec = aalloc(16);
    u8 *arr = aalloc((size_t)n * 128 + 16);
    vec->ptr = (u64)(uptr)arr; vec->size = (u32)n;
    int pv = pb_ptr(p, vec, 16, -1, 0);
    int pa = pb_ptr(p, arr, (u64)n * 120, pv, 0);
    for (int i = 0; i < n; i++) {
        const char *vals[6];
        char *chars[6];
        u8 *e = arr + (size_t)i * 120;
        setup_fill(e, 1, vals);
        for (int k = 0; k < 6; k++) hs_set(e, SETUP_OFFS[k], vals[k], &chars[k]);
        for (int k = 0; k < 6; k++) pb_ptr(p, chars[k], strlen(vals[k]) + 1, pa, (u64)i * 120 + SETUP_OFFS[k]);
    }
}

static void pb_reg_new(struct pb *p, int voice, int up, int rat) {
    u32 identity_offset = voice ? 32 : 16;
    u32 size = voice ? 120 : 112;
    u8 *registration = aalloc(size);
    i32 *state = (i32 *)registration;
    u8 *cell = aalloc(88);
    i32 *cell_numbers = (i32 *)(cell + 32);
    int nr = rat == RAT_NR;
    int lte = rat == RAT_LTE || rat == RAT_LTE_CA || nr;
    int cdma = (rat >= 4 && rat <= 8) || rat == 12 || rat == 13;
    int wcdma = rat == 3 || (rat >= 9 && rat <= 11) || rat == 15;
    int tdscdma = rat == RAT_TD_SCDMA;
    int vector_index = lte ? 3 : cdma ? 2 : wcdma ? 1 : tdscdma ? 4 : 0;
    int cell_type = lte ? 3 : cdma ? 2 : wcdma ? 4 : tdscdma ? 5 : 1;
    u32 cell_size = lte || tdscdma ? 88 : cdma ? 56 : 80;
    u32 names_offset = cdma ? 24 : tdscdma ? 56 : 48;
    u32 offset;
    struct hstr *vector;
    const char *mcc = cfg("mcc");
    const char *mnc = cfg("mnc");
    const char *name = cfg("operator");
    const char *short_name = cfg("short");
    char *mcc_bytes, *mnc_bytes, *name_bytes, *short_bytes;
    int parent, child, i;

    state[0] = up ? 1 : 0;
    state[1] = up ? (nr ? RAT_LTE : rat) : 0;
    if (!voice) {
        state[3] = 1;
        if (up && lte) registration[104] = 1;
        if (up && nr) {
            registration[107] = 1;
            registration[109] = 1;
        }
    }
    *(i32 *)(registration + identity_offset) = up ? cell_type : 0;
    if (!cdma) {
        hs_set(cell, 0, mcc, &mcc_bytes);
        hs_set(cell, 16, mnc, &mnc_bytes);
        cell_numbers[0] = 1;
        cell_numbers[1] = 1;
        cell_numbers[2] = 1;
        if (lte) *(i32 *)(cell + 80) = 20000;
        if (tdscdma) *(i32 *)(cell + 48) = 10054;
    }
    hs_set(cell, names_offset, name, &name_bytes);
    hs_set(cell, names_offset + 16, short_name, &short_bytes);
    parent = pb_ptr(p, registration, size, -1, 0);
    for (i = 0; i < 5; i++) {
        offset = identity_offset + 8 + 16 * (u32)i;
        if (!up || i != vector_index) {
            pb_empty_children(p, parent, offset, 1);
            continue;
        }
        vector = (struct hstr *)(registration + offset);
        vector->ptr = (u64)(uptr)cell;
        vector->size = 1;
        child = pb_ptr(p, cell, cell_size, parent, offset);
        if (!cdma) {
            pb_ptr(p, mcc_bytes, strlen(mcc) + 1, child, 0);
            pb_ptr(p, mnc_bytes, strlen(mnc) + 1, child, 16);
        }
        pb_ptr(p, name_bytes, strlen(name) + 1, child, names_offset);
        pb_ptr(p, short_bytes, strlen(short_name) + 1, child, names_offset + 16);
    }
}

static void pb_signal_14(struct pb *p, int up, int rat) {
    i32 *signal = aalloc(108);
    int i;

    for (i = 0; i < 27; i++) signal[i] = INT_MAX_U;
    if (up && (rat == RAT_LTE || rat == RAT_LTE_CA || rat == RAT_NR)) {
        signal[8] = 20;
        signal[9] = 90;
        signal[10] = 10;
        signal[11] = 100;
        if (rat == RAT_NR) {
            signal[21] = 90;
            signal[22] = 10;
            signal[23] = 20;
        }
    } else if (up && rat == RAT_TD_SCDMA) {
        signal[14] = 20;
        signal[15] = 99;
        signal[16] = 55;
    } else if (up && (rat == 3 || (rat >= 9 && rat <= 11) || rat == 15)) {
        signal[17] = 20;
        signal[18] = 99;
    } else if (up) {
        signal[0] = 20;
        signal[1] = 99;
    }
    pb_ptr(p, signal, 108, -1, 0);
}

static void pb_setup_14(struct pb *p, int list, int active, int cause) {
    static const char *const addresses[] = { "10.0.2.15/24" };
    static const char *const dns[] = { "8.8.8.8", "1.1.1.1" };
    static const char *const gateways[] = { "10.0.2.2" };
    const char *const *values[] = { addresses, dns, gateways };
    const int counts[] = { 1, 2, 1 };
    u8 *result = aalloc(112);
    i32 *fields = (i32 *)result;
    struct hstr *results = aalloc(16);
    struct hstr *entries[3];
    char *strings[3][2];
    char *iface_bytes;
    const char *iface = active ? "eth0" : "";
    int parent, child, i, j;

    results->ptr = (u64)(uptr)result;
    results->size = active;
    fields[0] = cause;
    fields[1] = -1;
    fields[2] = active ? 1 : -1;
    fields[3] = active ? 2 : 0;
    fields[26] = active ? 1500 : 0;
    hs_set(result, 24, iface, &iface_bytes);
    for (i = 0; i < 3; i++) {
        entries[i] = aalloc(32);
        ((struct hstr *)(result + 40 + 16 * i))->ptr = (u64)(uptr)entries[i];
        ((struct hstr *)(result + 40 + 16 * i))->size = active ? counts[i] : 0;
        for (j = 0; j < counts[i]; j++) hs_set((u8 *)entries[i], 16 * (u32)j, values[i][j], &strings[i][j]);
    }
    if (list) {
        parent = pb_ptr(p, results, 16, -1, 0);
        parent = pb_ptr(p, result, active ? 112 : 0, parent, 0);
        if (!active) return;
    } else {
        parent = pb_ptr(p, result, 112, -1, 0);
    }
    pb_ptr(p, iface_bytes, strlen(iface) + 1, parent, 24);
    for (i = 0; i < 3; i++) {
        child = pb_ptr(p, entries[i], active ? 16 * (u64)counts[i] : 0, parent, 40 + 16 * (u64)i);
        if (!active) continue;
        for (j = 0; j < counts[i]; j++)
            pb_ptr(p, strings[i][j], strlen(values[i][j]) + 1, child, 16 * (u64)j);
    }
    pb_empty_children(p, parent, 88, 1);
}

static void pb_channels_14(struct pb *p, int active, int rat) {
    const int nr = rat == RAT_NR;
    const int count = !active ? 0 : (nr || rat == RAT_LTE_CA) ? 2 : 1;
    struct hstr *vector = aalloc(16);
    u8 *cells = aalloc(96);
    i32 *cid = aalloc(8);
    int parent, i;

    vector->ptr = (u64)(uptr)cells;
    vector->size = count;
    *cid = 1;
    parent = pb_ptr(p, vector, 16, -1, 0);
    parent = pb_ptr(p, cells, 48 * (u64)count, parent, 0);
    for (i = 0; i < count; i++) {
        u8 *cell = cells + 48 * i;
        i32 *fields = (i32 *)cell;
        struct hstr *context_ids = (struct hstr *)(cell + 24);

        fields[0] = i == 0 ? 1 : 2;
        fields[1] = i == 1 && nr ? 100000 : 20000;
        fields[2] = i == 1 && nr ? RAT_NR : RAT_LTE;
        fields[4] = i == 1 && nr ? 3 : 2;
        fields[10] = i + 1;
        context_ids->ptr = (u64)(uptr)cid;
        context_ids->size = 1;
        pb_ptr(p, cid, 4, parent, 48 * (u64)i + 24);
    }
}
