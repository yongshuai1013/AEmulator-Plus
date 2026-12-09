/*
 * aemu-npu-scheduling of the native arm64 engine (Android 17 images with the NPU manager mainline module): a stand-in for the AIDL
 * android.hardware.npu.IScheduling/default that system_server's NpuManagerService asks for.
 * Added for AEmulator Plus (2026-12-05).
 *
 * Why: NpuManagerServiceImpl's constructor calls ServiceManager.waitForDeclaredService("android.hardware.npu.IScheduling/default")
 * and throws IllegalStateException("Failed to get IScheduling service") when there is none. A Pixel's Darwinn HAL
 * (android.hardware.neuralnetworks@service-darwinn-aidl) is what serves it on the phone, and it aborts here ("Incorrect driver
 * provider is used for the current device": there is no TPU), so system_server died in startOtherServices and took zygote with it
 * (exit 137). The guest has no NPU, so every call is answered with success and no data: setting a callback or scheduling
 * configuration is accepted and goes nowhere, and no model is ever loaded or asked to be unloaded.
 *
 * No firmware file is changed: this program, its rc file and its VINTF fragment (vendor#etc#vintf#manifest#aemu-npu.xml, kept by the
 * fixer because its name starts with "aemu-") are the engine's own files, laid beside the firmware's.
 *
 * Same method as native/powerhal/power_service.c: no AOSP headers and no generated AIDL code, libbinder_ndk's own functions.
 * Every transaction is logged (first 300) to stderr, which is run/aemu-npu-scheduling.log, so the methods the framework really
 * calls can be read from the next log. getInterfaceVersion / getInterfaceHash are answered (1, "notfrozen").
 * Built with zig: native/npuhal/build-service-zig.sh.
 */
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef struct AIBinder AIBinder;
typedef struct AIBinder_Class AIBinder_Class;
typedef struct AParcel AParcel;
typedef struct AStatus AStatus;

extern AIBinder_Class *AIBinder_Class_define(const char *descriptor, void *(*on_create)(void *), void (*on_destroy)(void *),
                                             int32_t (*on_transact)(AIBinder *, uint32_t, const AParcel *, AParcel *));
extern AIBinder *AIBinder_new(const AIBinder_Class *c, void *args);
extern void AIBinder_markVintfStability(AIBinder *b);
extern int32_t AServiceManager_addService(AIBinder *b, const char *instance);
extern bool ABinderProcess_setThreadPoolMaxThreadCount(uint32_t n);
extern void ABinderProcess_joinThreadPool(void);
extern int32_t AParcel_writeInt32(AParcel *p, int32_t v);
extern int32_t AParcel_writeString(AParcel *p, const char *s, int32_t len);
extern int32_t AParcel_getDataPosition(const AParcel *p);
extern int32_t AParcel_getDataSize(const AParcel *p);
extern int32_t AParcel_writeStatusHeader(AParcel *p, const AStatus *s);
extern AStatus *AStatus_newOk(void);
extern void AStatus_delete(AStatus *s);

#define DESCRIPTOR "android.hardware.npu.IScheduling"
#define INTERFACE_VERSION 1
enum { T_VERSION = 0xffffff, T_HASH = 0xfffffe };

static void ok(AParcel *out) { AStatus *s = AStatus_newOk(); AParcel_writeStatusHeader(out, s); AStatus_delete(s); }

static int32_t args_left(const AParcel *in) {
    if (!in) return 0;
    int32_t size = AParcel_getDataSize(in), pos = AParcel_getDataPosition(in);
    return size > pos ? size - pos : 0;
}

#ifdef AEMU_HOST_TEST
#define log_call(code, left, what) ((void)0)
#else
static void log_call(uint32_t code, int32_t left, const char *what);
#endif

static int32_t handle(uint32_t code, const AParcel *in, AParcel *out) {
    (void)in;
    switch (code) {
    case T_VERSION: ok(out); AParcel_writeInt32(out, INTERFACE_VERSION); return 0;
    case T_HASH: ok(out); AParcel_writeString(out, "notfrozen", 9); return 0;
    }
    ok(out);        /* every method: accepted, nothing to return (a oneway call's reply is dropped) */
    return 0;
}

int32_t aemu_npu_transact(AIBinder *b, uint32_t code, const AParcel *in, AParcel *out) {
    (void)b;
    int32_t left = args_left(in);
    log_call(code, left, "received");
    int32_t r = handle(code, in, out);
    log_call(code, left, "answered");
    return r;
}

#ifndef AEMU_HOST_TEST
extern long write(int fd, const void *buf, unsigned long n);

static void say(const char *s) { unsigned long n = 0; while (s[n]) n++; write(2, s, n); }
static void say_int(int32_t v) {
    char b[16]; int i = 16;
    uint32_t u = v < 0 ? (uint32_t)0 - (uint32_t)v : (uint32_t)v;
    do { b[--i] = (char)('0' + u % 10); u /= 10; } while (u);
    if (v < 0) b[--i] = '-';
    write(2, b + i, (unsigned long)(16 - i));
}
static void log_call(uint32_t code, int32_t left, const char *what) {
    static int logged;
    if (logged++ >= 600) return;
    say("npu: transaction "); say_int((int32_t)code); say(", "); say_int(left); say(" byte(s) of arguments -> "); say(what); say("\n");
}

static void *on_create(void *args) { return args; }
static void on_destroy(void *data) { (void)data; }

int main(int argc, char **argv, char **envp) {
    (void)argc; (void)argv; (void)envp;
    say("npu: aemu-npu-scheduling build 1 (every transaction logged before and after)\n");
    ABinderProcess_setThreadPoolMaxThreadCount(2);
    AIBinder_Class *c = AIBinder_Class_define(DESCRIPTOR, on_create, on_destroy, aemu_npu_transact);
    AIBinder *b = c ? AIBinder_new(c, 0) : 0;
    if (!b) { say("npu: no binder object\n"); return 1; }
    AIBinder_markVintfStability(b);
    int32_t e = AServiceManager_addService(b, DESCRIPTOR "/default");
    if (e) { say("npu: IScheduling/default registration failed, status "); say_int(e); say(" (-3 or EX_ILLEGAL_ARGUMENT: not declared in a VINTF manifest)\n"); }
    else say("npu: IScheduling/default registered\n");
    if (e) return 1;
    ABinderProcess_joinThreadPool();
    return 0;
}

extern __attribute__((noreturn)) void __libc_init(void *raw_args, void (*onexit)(void), int (*slingshot)(int, char **, char **),
                                                  const void *structors);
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
#endif
