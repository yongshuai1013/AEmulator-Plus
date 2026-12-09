#include "radio_binder.h"
#include "radio_emit.h"

#define D_RADIO "android.hardware.radio@1.0::IRadio"
#define D_RADIO_14 "android.hardware.radio@1.4::IRadio"
#define D_CONFIG_10 "android.hardware.radio.config@1.0::IRadioConfig"
#define D_CONFIG_11 "android.hardware.radio.config@1.1::IRadioConfig"
#define D_SEC "vendor.samsung.hardware.radio.secbridge@1.0::ISecBridge"
#define D_BASE "android.hidl.base@1.0::IBase"
#define TOK_RESP "android.hardware.radio@1.0::IRadioResponse"
#define TOK_RESP_11 "android.hardware.radio@1.1::IRadioResponse"
#define TOK_RESP_12 "android.hardware.radio@1.2::IRadioResponse"
#define TOK_RESP_13 "android.hardware.radio@1.3::IRadioResponse"
#define TOK_RESP_14 "android.hardware.radio@1.4::IRadioResponse"
#define TOK_IND "android.hardware.radio@1.0::IRadioIndication"
#define TOK_IND_14 "android.hardware.radio@1.4::IRadioIndication"
#define TOK_CONFIG_RESP_10 "android.hardware.radio.config@1.0::IRadioConfigResponse"
#define TOK_CONFIG_RESP_11 "android.hardware.radio.config@1.1::IRadioConfigResponse"
#define IND_PHYSICAL_CHANNELS_14 57
#define IND_DATA_CALL_LIST_14 58
#define DATA_FAIL_MISSING_APN 27

#define NODE_RADIO 0
#define NODE_SEC1 1
#define NODE_SEC2 2
#define NODE_CONFIG 3
static u8 g_nodes[4];
/* Added for AEmulator Plus (2026-12-07): dual SIM. The service runs once per SIM slot: "aemu-radio" (slot1, the default) and
 * "aemu-radio2" (started with the argument 2: registers IRadio/slot2, reads aemu-radio2.conf, talks on /dev/socket/aemu-radio2). */
static int g_slot;
static const char *g_slot_name = "slot1";
static const char *g_modem_uuid = "aemu-slot1";
static const char *g_sock_path = "/dev/socket/aemu-radio";

struct peer { u32 handle; int valid; u64 cookie; };
static struct peer g_resp = { 0, 0, 1 };
static struct peer g_ind = { 0, 0, 2 };
static struct peer g_config_resp = { 0, 0, 3 };

static i32 g_state;
static i32 g_pref = -1;
static i32 g_i0, g_i1;
static const char *g_s[5];
static int g_present, g_up, g_rat;
static int g_hidl14, g_data_active;
static int g_reported_rat = -1;
static int g_sim_power = 1;
static i32 g_preferred_bitmap = -1;
static i32 g_call = -1;
static char g_num[48];
static int g_cs = -1;
static char g_lb[1100];
static u32 g_ll;
struct pfd { int fd; short events, revents; };

static i32 supported_raf(void);

static void peer_drop(struct peer *x) {
    if (!x->valid) return;
    w_hc(BC_CLEAR_DEATH_NOTIFICATION, x->handle, x->cookie);
    w_u32(BC_RELEASE, x->handle);
    w_u32(BC_DECREFS, x->handle);
    x->valid = 0;
}

static void peer_set(struct peer *x, u32 handle) {
    peer_drop(x);
    w_u32(BC_INCREFS, handle);
    w_u32(BC_ACQUIRE, handle);
    w_hc(BC_REQUEST_DEATH_NOTIFICATION, handle, x->cookie);
    x->handle = handle;
    x->valid = 1;
}

static void peer_died(u64 cookie) {
    struct peer *x = cookie == g_resp.cookie ? &g_resp : cookie == g_ind.cookie ? &g_ind :
        cookie == g_config_resp.cookie ? &g_config_resp : NULL;
    w_cmd(BC_DEAD_BINDER_DONE, &cookie, 8);
    if (!x || !x->valid) return;
    LOG(L_INFO, "%s died", x == &g_resp ? "IRadioResponse" :
        x == &g_ind ? "IRadioIndication" : "IRadioConfigResponse");
    peer_drop(x);
    if (x == &g_resp) {
        g_state = 0;
        g_data_active = 0;
        g_call = -1;
    }
}

static void pb_calls(struct pb *p, int modern) {
    struct hstr *vec = aalloc(16);
    u8 *arr = aalloc(96);
    i32 *w = (i32 *)arr;
    char *c1, *c2;
    void *uus = aalloc(16);
    int pv, pa;

    vec->ptr = (u64)(uptr)arr; vec->size = 1;
    w[0] = g_call; w[1] = 1; w[2] = g_num[0] == '+' ? 145 : 129;
    arr[13] = 1; arr[15] = 1;
    hs_set(arr, 24, g_num, &c1);
    hs_set(arr, 48, "", &c2);
    ((struct hstr *)(arr + 72))->ptr = (u64)(uptr)uus;
    pv = pb_ptr(p, vec, 16, -1, 0);
    pa = pb_ptr(p, arr, modern ? 96 : 88, pv, 0);
    pb_ptr(p, c1, strlen(g_num) + 1, pa, 24);
    pb_ptr(p, c2, 1, pa, 48);
    pb_ptr(p, uus, 0, pa, 72);
}

static void respond(u32 rc, i32 serial, i32 err) {
    if (!g_resp.valid) return;
    struct pb p;
    pb_init(&p, 3072, 64);
    pb_cstr(&p, TOK_RESP);
    pb_info(&p, serial, err);
    switch (rc) {
    case 1: pb_card(&p, g_present); break;
    case 2: case 3: case 4: case 5: case 6: case 7: case 8: case 40: case 41: case 43: case 52: case 53: case 56: case 65:
    case 70: case 72: case 74: case 86: case 94: case 98: case 124:
        pb_i32(&p, g_i0); break;
    case 31: case 35: case 102:
        pb_i32(&p, g_i0); pb_i32(&p, g_i1); break;
    case 9: if (g_call >= 0) pb_calls(&p, 0); else pb_empty_vec(&p); break;
    case 33: case 46: case 59: case 66: case 79: case 82: case 99: case 114:
        pb_empty_vec(&p); break;
    case 11: case 49: case 60: case 90: case 95: case 108:
        pb_string(&p, g_s[0]); break;
    case 22:
        pb_string(&p, g_s[0]); pb_string(&p, g_s[1]); pb_string(&p, g_s[2]); break;
    case 85:
        for (int i = 0; i < 5; i++) pb_string(&p, g_s[i]);
        break;
    case 88:
        for (int i = 0; i < 4; i++) pb_string(&p, g_s[i]);
        break;
    case 18: {
        static const u32 offs[1] = { 8 };
        const char *vals[1] = { "" };
        u8 *m = aalloc(32);
        *(i32 *)m = g_i0;
        pb_strstruct(&p, m, 24, offs, vals, 1);
        break;
    }
    case 19: pb_signal(&p); break;
    case 20: pb_reg(&p, 1, g_up, g_rat); break;
    case 21: pb_reg(&p, 0, g_up, g_rat); break;
    case 25: case 26: case 77: case 103: {
        static const u32 offs[1] = { 8 };
        const char *vals[1] = { "" };
        u8 *m = aalloc(32);
        ((i32 *)m)[0] = 1;
        ((i32 *)m)[6] = -1;
        pb_strstruct(&p, m, 32, offs, vals, 1);
        break;
    }
    case 27: pb_setup(&p, err == 0); break;
    case 54: pb_setup_list(&p, g_i0); break;
    case 28: case 97: case 104: case 107: case 115: {
        static const u32 offs[1] = { 8 };
        const char *vals[1] = { g_s[0] };
        u8 *m = aalloc(32);
        ((i32 *)m)[0] = g_i0;
        ((i32 *)m)[1] = g_i1;
        pb_strstruct(&p, m, 24, offs, vals, 1);
        break;
    }
    case 105: pb_i32(&p, g_i0); pb_empty_vec(&p); break;
    case 118: case 119: {
        static const u32 offs[1] = { 16 };
        const char *vals[1] = { g_hidl14 ? g_modem_uuid : "" };
        i32 *capability = aalloc(40);

        if (g_hidl14) capability[2] = supported_raf();
        pb_strstruct(&p, (u8 *)capability, 40, offs, vals, 1);
        break;
    }
    case 120: case 121: case 122: pb_empty_struct(&p, 8); break;
    case 123: pb_empty_struct(&p, 32); break;
    case 125: {
        pb_i32(&p, 1);
        int pp = pb_ptr(&p, aalloc(48), 32, -1, 0);
        pb_empty_children(&p, pp, 0, 2);
        break;
    }
    default: break;
    }
    send_txn(BC_TRANSACTION, g_resp.handle, rc, TF_ONE_WAY, &p);
}

static void ind(u32 code, int has_arg, i32 arg) {
    if (!g_ind.valid) return;
    struct pb p;
    pb_init(&p, 128, 1);
    pb_cstr(&p, TOK_IND);
    pb_i32(&p, 0);
    if (has_arg) pb_i32(&p, arg);
    send_txn(BC_TRANSACTION, g_ind.handle, code, TF_ONE_WAY, &p);
}

static void ind_bytes(u32 code, const u8 *d, u32 n) {
    if (!g_ind.valid) return;
    struct pb p;
    pb_init(&p, 1024, 8);
    pb_cstr(&p, TOK_IND);
    pb_i32(&p, 0);
    struct hstr *vec = aalloc(16);
    u8 *arr = aalloc(n + 16);
    memcpy(arr, d, n);
    vec->ptr = (u64)(uptr)arr; vec->size = n;
    int pv = pb_ptr(&p, vec, 16, -1, 0);
    pb_ptr(&p, arr, n, pv, 0);
    send_txn(BC_TRANSACTION, g_ind.handle, code, TF_ONE_WAY, &p);
}

static void ind_ring(void) {
    struct pb p;

    if (!g_ind.valid) return;
    pb_init(&p, 512, 8);
    pb_cstr(&p, TOK_IND);
    pb_i32(&p, 0);
    pb_i32(&p, 1);
    pb_ptr(&p, aalloc(16), 4, -1, 0);
    send_txn(BC_TRANSACTION, g_ind.handle, 18, TF_ONE_WAY, &p);
}

static int is_lte_family(int rat) {
    return rat == RAT_LTE || rat == RAT_LTE_CA || rat == RAT_NR;
}

static void ind_mobile_link(int data_changed) {
    struct pb p;
    int active = g_state == 10 && g_data_active;

    if (!g_hidl14 || !g_ind.valid) return;
    if (data_changed) {
        pb_init(&p, 2048, 24);
        pb_cstr(&p, TOK_IND_14);
        pb_i32(&p, 0);
        pb_setup_14(&p, 1, active, 0);
        send_txn(BC_TRANSACTION, g_ind.handle, IND_DATA_CALL_LIST_14, TF_ONE_WAY, &p);
    }
    pb_init(&p, 1024, 12);
    pb_cstr(&p, TOK_IND_14);
    pb_i32(&p, 0);
    pb_channels_14(&p, active && is_lte_family(g_rat), g_rat);
    send_txn(BC_TRANSACTION, g_ind.handle, IND_PHYSICAL_CHANNELS_14, TF_ONE_WAY, &p);
}

static u32 skip_token(const u8 *d, u32 n) {
    u32 i = 0;
    while (i < n && d[i]) i++;
    i++;
    return (i + 3) & ~3u;
}

static i32 rd32(const u8 *d, u32 n, u32 pos) {
    i32 v = 0;
    if (pos + 4 <= n) memcpy(&v, d + pos, 4);
    return v;
}

static void load_state(void) {
    cfg_load();
    g_present = cfg_int("sim") != 0 && (!g_hidl14 || g_sim_power);
    g_up = cfg_int("up") != 0 && (!g_hidl14 || (g_state == 10 && g_sim_power));
    g_rat = g_reported_rat >= 0 ? g_reported_rat : cfg_int("rat");
    if (g_pref < 0) g_pref = is_lte_family(g_rat) ? 9 : 0;
}

static i32 supported_raf(void) {
    return (1 << 1) | (1 << 2) | (1 << 3) | (1 << 9) | (1 << 10) | (1 << 11) |
        (1 << RAT_LTE) | (1 << 15) | (1 << RAT_GSM) | (1 << RAT_TD_SCDMA) | (1 << RAT_LTE_CA) | (1 << RAT_NR);
}

static i32 preferred_raf(int rat) {
    i32 gsm = (1 << 1) | (1 << 2) | (1 << RAT_GSM);
    i32 wcdma = (1 << 3) | (1 << 9) | (1 << 10) | (1 << 11) | (1 << 15);
    i32 lte = (1 << RAT_LTE) | (1 << RAT_LTE_CA);

    if (rat <= 2 || rat == RAT_GSM) return gsm;
    if (rat == RAT_TD_SCDMA) return gsm | wcdma | (1 << RAT_TD_SCDMA);
    if (rat == RAT_NR) return gsm | wcdma | lte | (1 << RAT_NR);
    if (is_lte_family(rat)) return gsm | wcdma | lte;
    return gsm | wcdma;
}

static void respond_new(u32 code, const char *descriptor, i32 serial, i32 error) {
    struct pb response;
    i32 *restrictions;
    int parent;

    if (!g_resp.valid) return;
    pb_init(&response, 3072, 64);
    pb_cstr(&response, descriptor);
    pb_info(&response, serial, error);
    switch (code) {
    case 134: pb_empty_struct(&response, 8); break;
    case 140: if (g_call >= 0) pb_calls(&response, 1); else pb_empty_vec(&response); break;
    case 142: pb_reg_new(&response, 1, g_up, is_lte_family(g_rat) ? 3 : g_rat); break;
    case 146: pb_i32(&response, 1); break;
    case 149: pb_empty_vec(&response); break;
    case 150: pb_reg_new(&response, 0, g_up, g_rat); break;
    case 151: pb_card_14(&response, g_present); break;
    case 152: pb_i32(&response, g_preferred_bitmap); break;
    case 154: pb_setup_14(&response, 1, g_up && g_data_active, 0); break;
    case 157:
        restrictions = aalloc(40);
        parent = pb_ptr(&response, restrictions, 40, -1, 0);
        pb_empty_children(&response, parent, 0, 2);
        pb_i32(&response, 0);
        break;
    case 158: pb_signal_14(&response, g_up, g_rat); break;
    default: break;
    }
    send_txn(BC_TRANSACTION, g_resp.handle, code, TF_ONE_WAY, &response);
}

static void setup_mobile_link(const struct req *request, i32 serial) {
    const struct bbo *profile = request->n ? request->o[0].b : NULL;
    i32 types = profile && profile->length == 112 ? rd32((const u8 *)(uptr)profile->buffer, 112, 92) : 0;
    int cause = (types && !(types & 1)) ? DATA_FAIL_MISSING_APN : 0;
    int active = g_up && cause == 0;
    struct pb response;

    if (!g_resp.valid) return;
    if (active) g_data_active = 1;
    pb_init(&response, 3072, 64);
    pb_cstr(&response, TOK_RESP_14);
    pb_info(&response, serial, g_up ? 0 : 1);
    pb_setup_14(&response, 0, active, cause);
    send_txn(BC_TRANSACTION, g_resp.handle, 155, TF_ONE_WAY, &response);
    LOG(L_INFO, "setupDataCall_1_4: %s", active ? "eth0" : cause ? "APN type unavailable" : "radio unavailable");
    if (active) ind_mobile_link(1);
}

static int on_request_new(u32 code, const u8 *data, u32 length, u32 pos, i32 serial, const struct req *request) {

    switch (code) {
    case 2: respond_new(151, TOK_RESP_14, serial, 0); break;
    case 10: respond_new(140, TOK_RESP_12, serial, 0); break;
    case 20: case 155: respond_new(158, TOK_RESP_14, serial, 0); break;
    case 21: respond_new(142, TOK_RESP_12, serial, 0); break;
    case 22: respond_new(150, TOK_RESP_14, serial, 0); break;
    case 55: respond_new(154, TOK_RESP_14, serial, 0); break;
    case 100: respond_new(149, TOK_RESP_14, serial, 0); break;
    case 131: respond_new(130, TOK_RESP_11, serial, 6); break;
    case 132:
        g_sim_power = rd32(data, length, pos) != 0;
        if (!g_sim_power) g_data_active = 0;
        respond_new(131, TOK_RESP_11, serial, 0);
        ind(19, 0, 0);
        ind(3, 0, 0);
        if (!g_sim_power) ind_mobile_link(1);
        break;
    case 133: case 137: respond_new(132, TOK_RESP_11, serial, 6); break;
    case 134: respond_new(133, TOK_RESP_11, serial, 6); break;
    case 135: respond_new(134, TOK_RESP_11, serial, 6); break;
    case 136: respond_new(135, TOK_RESP_11, serial, 6); break;
    case 138:
        respond(127, serial, 0);
        if (g_data_active) ind_mobile_link(0);
        break;
    case 139: respond_new(138, TOK_RESP_12, serial, 0); break;
    case 140: respond_new(139, TOK_RESP_12, serial, 0); break;
    case 28: case 141:
        g_data_active = g_up;
        respond(27, serial, g_up ? 0 : 1);
        break;
    case 40: case 142:
        g_data_active = 0;
        respond(39, serial, 0);
        ind_mobile_link(1);
        break;
    case 143: respond_new(144, TOK_RESP_13, serial, 6); break;
    case 144: respond_new(145, TOK_RESP_13, serial, 6); break;
    case 145: respond_new(146, TOK_RESP_13, serial, 0); break;
    case 146: setup_mobile_link(request, serial); break;
    case 147: respond(101, serial, 0); break;
    case 148: respond(116, serial, 0); break;
    case 149: respond_new(147, TOK_RESP_14, serial, 6); break;
    case 150: respond_new(148, TOK_RESP_14, serial, 6); break;
    case 151:
        if (g_preferred_bitmap < 0) g_preferred_bitmap = preferred_raf(g_rat);
        respond_new(152, TOK_RESP_14, serial, 0);
        break;
    case 152:
        g_preferred_bitmap = rd32(data, length, pos);
        respond_new(153, TOK_RESP_14, serial, 0);
        break;
    case 153: respond_new(156, TOK_RESP_14, serial, 6); break;
    case 154: respond_new(157, TOK_RESP_14, serial, 0); break;
    default: return 0;
    }
    return 1;
}

static void on_request(u32 code, const u8 *d, u32 n, const struct req *r) {
    u32 pos = skip_token(d, n);
    u32 rc = code - 1;
    i32 serial, err = 0;
    int i;

    if (pos + 4 > n) return;
    serial = rd32(d, n, pos);
    pos += 4;
    g_i0 = 0; g_i1 = 0;
    for (i = 0; i < 5; i++) g_s[i] = "";
    load_state();
    if (g_hidl14 && on_request_new(code, d, n, pos, serial, r)) return;
    switch (code) {
    case 3: case 4: case 5: case 6: case 7: case 8: case 9:
        err = 6; g_i0 = -1; break;
    case 11: err = 2; break;
    case 12:
        if (!g_present) err = 2;
        g_s[0] = cfg("imsi");
        break;
    case 19: g_i0 = 16; break;
    case 23:
        if (g_up) { g_s[0] = cfg("operator"); g_s[1] = cfg("short"); g_s[2] = cfg("numeric"); }
        break;
    case 24: {
        i32 on = rd32(d, n, pos) != 0;
        respond(rc, serial, 0);
        g_state = on ? 10 : 0;
        if (!on) {
            g_data_active = 0;
            g_call = -1;
        }
        ind(1, 1, g_state);
        if (!on) ind_mobile_link(1);
        if (on) {
            if (g_present) ind(19, 0, 0);
            ind(3, 0, 0);
        }
        return;
    }
    case 28:
        if (!g_up) err = 2;
        break;
    case 29: {
        const struct bbo *b = r->n ? r->o[0].b : NULL;
        g_i0 = 0; g_i1 = 0;
        if (!g_present || !b || b->length < 88) { err = 2; break; }
        const u8 *m = (const u8 *)(uptr)b->buffer;
        const struct hstr *hp = (const struct hstr *)(m + 8);
        const char *path = hp->size && hp->ptr ? (const char *)(uptr)hp->ptr : "";
        sim_io(*(const i32 *)m, *(const i32 *)(m + 4), path, *(const i32 *)(m + 24), *(const i32 *)(m + 28), *(const i32 *)(m + 32));
        g_i0 = g_sw1; g_i1 = g_sw2; g_s[0] = g_hex;
        break;
    }
    case 13: case 14: case 15: case 18:
        g_call = -1;
        respond(rc, serial, 0);
        ind(2, 0, 0);
        return;
    case 39:
        if (g_call >= 0) g_call = 0;
        respond(rc, serial, 0);
        ind(2, 0, 0);
        return;
    case 41: g_i0 = 0; break;
    case 47: err = 6; break;
    case 50: g_s[0] = cfg("baseband"); break;
    case 55: g_i0 = g_up ? 1 : 0; break;
    case 60: err = 6; break;
    case 61: err = 6; break;
    case 65: g_pref = rd32(d, n, pos); break;
    case 66: g_i0 = g_pref; break;
    case 71: g_i0 = 2; break;
    case 86: err = 6; break;
    case 87: err = 6; break;
    case 89:
        g_s[0] = cfg("imei"); g_s[1] = cfg("imeisv");
        break;
    case 91: g_s[0] = "+10000000000"; break;
    case 96: err = 6; break;
    case 98: err = 6; break;
    case 99: g_i0 = g_rat; break;
    case 100: err = 6; break;
    case 104: err = 6; break;
    case 105: case 106: case 107: case 108: err = 6; g_i0 = 0; break;
    case 109: case 110: case 111: case 112: err = 6; break;
    case 116: err = 6; break;
    case 119: err = g_hidl14 ? 0 : 6; break;
    case 120: case 121: case 122: case 123: case 124: err = 6; break;
    case 126: g_i0 = 0; break;
    case 130: return;
    default: break;
    }
    respond(rc, serial, err);
}

static int node_kind(const struct btd *tr) {
    int i;

    for (i = 0; i < (int)sizeof g_nodes; i++) if (tr->cookie == (u64)(uptr)&g_nodes[i]) return i;
    return -1;
}

static void ibase(int kind, u32 code, int oneway) {
    static const char *const chain_14[] = {
        D_RADIO_14, "android.hardware.radio@1.3::IRadio", "android.hardware.radio@1.2::IRadio",
        "android.hardware.radio@1.1::IRadio", D_RADIO, D_BASE
    };
    static const char *const chain_config[] = { D_CONFIG_11, D_CONFIG_10, D_BASE };
    int modern = g_hidl14 && kind == NODE_RADIO;
    int config = kind == NODE_CONFIG;
    const char *desc = config ? D_CONFIG_11 : kind == NODE_RADIO ? (modern ? D_RADIO_14 : D_RADIO) : D_SEC;
    const char *const chain[] = { desc, D_BASE };
    struct pb p;
    switch (code) {
    case IB_PING: case IB_DEBUG: reply_ok_empty(); break;
    case IB_CHAIN:
        pb_init(&p, 512, 8);
        pb_i32(&p, 0);
        pb_string_vec(&p, config ? chain_config : modern ? chain_14 : chain, config ? 3 : modern ? 6 : 2);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_DESCRIPTOR:
        pb_init(&p, 256, 4);
        pb_i32(&p, 0);
        pb_string(&p, desc);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_HASH_CHAIN:
        pb_init(&p, 128, 4);
        pb_i32(&p, 0);
        pb_empty_vec(&p);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_SYSPROPS: case IB_INSTRUMENTATION: break;
    default:
        if (!oneway) reply_status(UNKNOWN_TRANSACTION);
        break;
    }
}

static void set_response_functions(const struct req *r) {
    if (r->n < 2 || !r->o[0].f || !r->o[1].f || r->o[0].type != T_HANDLE || r->o[1].type != T_HANDLE) {
        LOG(L_WARN, "setResponseFunctions without both callbacks");
        reply_ok_empty();
        return;
    }
    peer_set(&g_resp, (u32)r->o[0].f->binder);
    peer_set(&g_ind, (u32)r->o[1].f->binder);
    reply_ok_empty();
    load_state();
    LOG(L_INFO, "telephony connected, SIM %s, network %s", g_present ? "present" : "absent", g_up ? "up" : "down");
    ind(33, 0, 0);
    ind(1, 1, g_state);
}

/* number of SIM slots the phone has: 2 when the host runs a second modem (slots=2 in the first instance's file) */
static int slot_count(void) {
    return cfg_int("slots") >= 2 ? 2 : 1;
}

static void pb_sim_slot_status(struct pb *p) {
    int n = slot_count();
    struct hstr *slots = aalloc(16);
    u8 *slot = aalloc(48 * (u32)n);
    char *atr_bytes[2], *iccid_bytes[2];
    int vector_parent, slot_parent;

    slots->ptr = (u64)(uptr)slot;
    slots->size = (u32)n;
    for (int i = 0; i < n; i++) {
        int present = cfg_int(i == 0 ? "sim" : "sim2") != 0;
        const char *iccid = present ? cfg(i == 0 ? "iccid" : "iccid2") : "";
        const char *atr = present ? "3B00" : "";

        ((i32 *)(slot + 48 * i))[0] = present;
        ((i32 *)(slot + 48 * i))[1] = 1;
        hs_set(slot + 48 * i, 8, atr, &atr_bytes[i]);
        hs_set(slot + 48 * i, 32, iccid, &iccid_bytes[i]);
    }
    vector_parent = pb_ptr(p, slots, 16, -1, 0);
    slot_parent = pb_ptr(p, slot, 48 * (u32)n, vector_parent, 0);
    for (int i = 0; i < n; i++) {
        const char *atr_s = cfg_int(i == 0 ? "sim" : "sim2") != 0 ? "3B00" : "";
        const char *iccid_s = cfg_int(i == 0 ? "sim" : "sim2") != 0 ? cfg(i == 0 ? "iccid" : "iccid2") : "";

        pb_ptr(p, atr_bytes[i], strlen(atr_s) + 1, slot_parent, 48 * (u32)i + 8);
        pb_ptr(p, iccid_bytes[i], strlen(iccid_s) + 1, slot_parent, 48 * (u32)i + 32);
    }
}

static void pb_phone_capability(struct pb *p) {
    int n = slot_count();
    u8 *capability = aalloc(24);
    u8 *modems = aalloc((u32)n);
    struct hstr *modem_list = (struct hstr *)(capability + 8);
    int parent;

    capability[0] = 1;
    capability[1] = 1;
    for (int i = 0; i < n; i++) modems[i] = (u8)(i + 1);
    modem_list->ptr = (u64)(uptr)modems;
    modem_list->size = (u32)n;
    parent = pb_ptr(p, capability, 24, -1, 0);
    pb_ptr(p, modems, (u32)n, parent, 8);
}

static void on_config_request(u32 code, const u8 *data, u32 length, const struct req *request) {
    u32 pos = skip_token(data, length);
    const struct bbo *arg = request->n ? request->o[0].b : NULL;
    const struct bbo *mapping = request->n > 1 ? request->o[1].b : NULL;
    struct pb response;
    i32 serial, error = 0;
    u8 *modems;

    if (code == 1) {
        if (request->n >= 2 && request->o[0].type == T_HANDLE && request->o[1].type == T_HANDLE) {
            peer_set(&g_config_resp, (u32)request->o[0].f->binder);
        }
        reply_ok_empty();
        return;
    }
    if (!g_config_resp.valid || pos > length || length - pos < 4) return;
    serial = rd32(data, length, pos);
    pos += 4;
    if (code == 3) {
        int n = slot_count();

        /* only the identity mapping exists: the slots are not switched around */
        if (!arg || arg->length != 16 || !mapping || mapping->length != 4 * (u32)n) error = 44;
        else for (int i = 0; i < n; i++) if (rd32((const u8 *)(uptr)mapping->buffer, mapping->length, 4 * (u32)i) != i) error = 44;
    }
    if (code == 5 && (pos >= length || data[pos] >= slot_count())) error = 44;
    if (code == 6 && (!arg || arg->length != 1 || *(const u8 *)(uptr)arg->buffer != 1)) error = 44;

    pb_init(&response, 1024, 16);
    pb_cstr(&response, code <= 3 ? TOK_CONFIG_RESP_10 : TOK_CONFIG_RESP_11);
    pb_info(&response, serial, error);
    if (code == 2) {
        cfg_load();
        pb_sim_slot_status(&response);
    }
    if (code == 4) pb_phone_capability(&response);
    if (code == 7) {
        int n = slot_count();

        modems = aalloc((u32)n);
        for (int i = 0; i < n; i++) modems[i] = (u8)(i + 1);
        pb_ptr(&response, modems, (u32)n, -1, 0);
    }
    send_txn(BC_TRANSACTION, g_config_resp.handle, code - 1, TF_ONE_WAY, &response);
}

static void handle_txn(const struct btd *tr) {
    int oneway = (tr->flags & TF_ONE_WAY) != 0;
    int kind = node_kind(tr);
    struct req r;
    int bad = req_parse(tr, &r) < 0;
    u64 buf = tr->buffer;

    if (bad || kind < 0) {
        if (!oneway) reply_status(UNKNOWN_TRANSACTION);
    } else if (tr->code >= 0x0f000000u) {
        ibase(kind, tr->code, oneway);
    } else if (kind == NODE_CONFIG && tr->code >= 1 && tr->code <= 7) {
        on_config_request(tr->code, (const u8 *)(uptr)tr->buffer, (u32)tr->data_size, &r);
    } else if (kind == NODE_RADIO && tr->code == 1) {
        set_response_functions(&r);
    } else if (kind == NODE_RADIO && tr->code >= 2 && tr->code <= (g_hidl14 ? 155 : 130)) {
        on_request(tr->code, (const u8 *)(uptr)tr->buffer, (u32)tr->data_size, &r);
    } else if (!oneway) {
        reply_status(UNKNOWN_TRANSACTION);
    }
    w_cmd(BC_FREE_BUFFER, &buf, 8);
}

struct sync { int state; struct btd tr; };
static void process_br(const u8 *buf, size_t len, struct sync *s);

static int wait_reply(struct sync *s) {
    u8 rb[2048] __attribute__((aligned(8)));
    memset(s, 0, sizeof *s);
    int tries = 0;
    while (!s->state) {
        size_t n = 0;
        if (rw(rb, sizeof rb, &n) < 0) {
            struct pfd f;
            f.fd = g_fd; f.events = 1; f.revents = 0;
            poll(&f, 1, 500);
            if (++tries > 40) s->state = 2;
            continue;
        }
        process_br(rb, n, s);
    }
    return s->state == 1 ? 0 : -1;
}

static void process_br(const u8 *buf, size_t len, struct sync *s) {
    const u8 *p = buf, *end = buf + len;
    while (p + 4 <= end) {
        u32 cmd;
        memcpy(&cmd, p, 4);
        u32 sz = (cmd >> 16) & 0x3fff;
        p += 4;
        if (p + sz > end) break;
        switch (cmd) {
        case BR_TRANSACTION: case BR_TRANSACTION_SEC_CTX: {
            struct btd tr;
            memcpy(&tr, p, sizeof tr);
            handle_txn(&tr);
            break;
        }
        case BR_REPLY: {
            struct btd tr;
            memcpy(&tr, p, sizeof tr);
            if (s && !s->state) { s->tr = tr; s->state = 1; }
            else { u64 b = tr.buffer; w_cmd(BC_FREE_BUFFER, &b, 8); }
            break;
        }
        case BR_DEAD_REPLY: case BR_FAILED_REPLY:
            if (s && !s->state) s->state = 2;
            break;
        case BR_INCREFS: case BR_ACQUIRE: {
            u8 b[16];
            memcpy(b, p, 16);
            w_cmd(cmd == BR_INCREFS ? BC_INCREFS_DONE : BC_ACQUIRE_DONE, b, 16);
            break;
        }
        case BR_DEAD_BINDER: { u64 cookie; memcpy(&cookie, p, 8); peer_died(cookie); break; }
        default: break;
        }
        p += sz;
    }
}

static int register_node(int kind, const char *name) {
    struct pb p;
    pb_init(&p, 512, 8);
    pb_cstr(&p, "android.hidl.manager@1.0::IServiceManager");
    pb_string(&p, name);
    pb_node(&p, &g_nodes[kind]);
    send_txn(BC_TRANSACTION, 0, SM_ADD, 0, &p);
    struct sync s;
    int ok = 0;
    if (wait_reply(&s) == 0) {
        const struct btd *tr = &s.tr;
        if (!(tr->flags & TF_STATUS_CODE) && tr->data_size >= 8) {
            i32 status, val;
            memcpy(&status, (const void *)(uptr)tr->buffer, 4);
            memcpy(&val, (const void *)(uptr)(tr->buffer + 4), 4);
            ok = status == 0 && val != 0;
        }
        u64 buf = tr->buffer;
        w_cmd(BC_FREE_BUFFER, &buf, 8);
    }
    rw(NULL, 0, NULL);
    g_ap = 0;
    return ok;
}

static int register_retry(int kind, const char *name, int tries) {
    for (int i = 0; i < tries; i++) {
        if (register_node(kind, name)) return 1;
        usleep(500000);
    }
    return 0;
}

static void cs_close(void) {
    if (g_cs >= 0) close(g_cs);
    g_cs = -1;
    g_ll = 0;
}

static void cs_connect(void) {
    struct { u16 family; char path[108]; } sa;
    memset(&sa, 0, sizeof sa);
    sa.family = 1;
    const char *p = g_sock_path;
    for (int i = 0; p[i]; i++) sa.path[i] = p[i];
    int fd = socket(1, 1, 0);
    if (fd < 0) return;
    if (connect(fd, &sa, sizeof sa) < 0) { close(fd); return; }
    g_cs = fd;
    g_ll = 0;
    LOG(L_INFO, "command socket connected");
}

static void cs_line(char *l) {
    u8 d[512];
    int rat;
    size_t i = 0;
    const char *q;

    LOG(L_INFO, "command: %.12s", l);
    if (g_hidl14 && strncmp(l, "rat ", 4) == 0) {
        rat = parse_int(l + 4);
        if (rat < 1 || rat > RAT_NR || rat == 18 || rat == g_reported_rat) return;
        g_reported_rat = rat;
        g_preferred_bitmap = preferred_raf(rat);
        load_state();
        ind(3, 0, 0);
        ind_mobile_link(0);
    } else if (strncmp(l, "ring ", 5) == 0) {
        load_state();
        if (!g_up) return;
        for (q = l + 5; *q && i < sizeof g_num - 1; q++) g_num[i++] = *q;
        g_num[i] = 0;
        g_call = 4;
        ind(2, 0, 0);
        ind_ring();
    } else if (strncmp(l, "sms ", 4) == 0) {
        int n = hex_to_bytes(l + 4, d, (int)sizeof d);
        if (n > 0) ind_bytes(4, d, (u32)n);
    } else if (strncmp(l, "cb ", 3) == 0) {
        int n = hex_to_bytes(l + 3, d, (int)sizeof d);
        if (n > 0) ind_bytes(21, d, (u32)n);
    }
}

static void cs_read(void) {
    ssize_t n = read(g_cs, g_lb + g_ll, sizeof g_lb - 1 - g_ll);
    if (n <= 0) { cs_close(); return; }
    g_ll += (u32)n;
    u32 start = 0;
    for (u32 i = 0; i < g_ll; i++) {
        if (g_lb[i] != '\n') continue;
        g_lb[i] = 0;
        cs_line(g_lb + start);
        start = i + 1;
    }
    if (start) { memcpy(g_lb, g_lb + start, g_ll - start); g_ll -= start; }
    else if (g_ll >= sizeof g_lb - 1) g_ll = 0;
}

int main(int argc, char **argv, char **envp) {
    i32 version[2] = { 0, 0 };
    u32 zero = 0;

    (void)envp;
    if (argc > 1 && argv && argv[1] && argv[1][0] == '2' && !argv[1][1]) {
        g_slot = 1;
        g_slot_name = "slot2";
        g_modem_uuid = "aemu-slot2";
        g_sock_path = "/dev/socket/aemu-radio2";
        g_conf_path = CONF_PATH_2;
    }
    g_fd = open("/dev/hwbinder", O_RDWR | O_CLOEXEC | 04000);
    if (g_fd < 0) { LOG(L_ERR, "cannot open /dev/hwbinder"); return 1; }
    if (ioctl(g_fd, (int)BINDER_VERSION, version) < 0 || version[0] != 8) LOG(L_WARN, "binder protocol version %d (expected 8)", version[0]);
    if (mmap(NULL, 1024 * 1024 - 8192, PROT_READ, MAP_PRIVATE | MAP_NORESERVE, g_fd, 0) == (void *)-1) { LOG(L_ERR, "cannot map the transaction buffer"); return 1; }
    ioctl(g_fd, (int)BINDER_SET_MAX_THREADS, &zero);
    w_cmd(BC_ENTER_LOOPER, NULL, 0);
    rw(NULL, 0, NULL);
    cfg_load();
    g_hidl14 = cfg_int("hidl14") != 0;
    if (!register_retry(NODE_RADIO, g_slot_name, 240)) {
        LOG(L_ERR, "%s/%s was not accepted by hwservicemanager", g_hidl14 ? D_RADIO_14 : D_RADIO, g_slot_name);
        return 1;
    }
    LOG(L_INFO, "registered %s/%s", g_hidl14 ? D_RADIO_14 : D_RADIO, g_slot_name);
    /* the radio config and the Samsung bridge are phone-wide: only the first instance registers them */
    if (g_slot == 0 && g_hidl14 && cfg_int("radio_config")) {
        if (register_retry(NODE_CONFIG, "default", 3)) LOG(L_INFO, "registered %s/default", D_CONFIG_11);
        else LOG(L_WARN, "%s/default was not accepted by hwservicemanager", D_CONFIG_11);
    }
    if (g_slot == 0 && cfg_int("secbridge")) {
        if (register_retry(NODE_SEC1, "slot1", 10)) LOG(L_INFO, "registered %s/slot1", D_SEC);
        if (register_retry(NODE_SEC2, "slot2", 10)) LOG(L_INFO, "registered %s/slot2", D_SEC);
    }
    for (;;) {
        u8 rb[8192] __attribute__((aligned(8)));
        struct pfd f[2];
        rw(NULL, 0, NULL);
        g_ap = 0;
        memset(f, 0, sizeof f);
        f[0].fd = g_fd; f[0].events = 1;
        f[1].fd = g_cs; f[1].events = 1;
        int nf = g_cs >= 0 ? 2 : 1;
        int pr = poll(f, (unsigned long)nf, g_cs >= 0 ? -1 : 1000);
        if (pr < 0) { usleep(50000); continue; }
        if (g_cs < 0) cs_connect();
        if (f[0].revents & 1) {
            size_t n = 0;
            if (rw(rb, sizeof rb, &n) < 0) continue;
            process_br(rb, n, NULL);
            rw(NULL, 0, NULL);
            g_ap = 0;
        }
        if (f[1].revents & 25) cs_read();
    }
}

typedef void init_func_t(int, char *[], char *[]);
typedef void fini_func_t(void);
__attribute__((section(".preinit_array"), used)) init_func_t *__PREINIT_ARRAY__[2] = { (init_func_t *)-1, 0 };
__attribute__((section(".init_array.0"), used)) init_func_t *__INIT_ARRAY__[2] = { (init_func_t *)-1, 0 };
__attribute__((section(".fini_array.0"), used)) fini_func_t *__FINI_ARRAY__[2] = { (fini_func_t *)-1, 0 };
__attribute__((used)) void *__dso_handle = 0;
__attribute__((used)) static void _start_main(void *raw_args) {
    struct { init_func_t **preinit_array; init_func_t **init_array; fini_func_t **fini_array; } array;
    array.preinit_array = __PREINIT_ARRAY__;
    array.init_array = __INIT_ARRAY__;
    array.fini_array = __FINI_ARRAY__;
    __libc_init(raw_args, 0, main, &array);
}
__asm__(".text; .global _start; .type _start,%function; _start:"
        "bti j; mov x29,#0; mov x30,#0; mov x0,sp; b _start_main; .size _start, .-_start");
