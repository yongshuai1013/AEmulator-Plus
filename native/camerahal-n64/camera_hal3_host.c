/*
 * camera.aemu_host.so (HAL 3.2 / 3.3 / 3.4, arm64) - the phone's cameras for the native engine, host passthrough.
 * Added for AEmulator Plus, 2026-12-05. Built on camera_hal3.c's structure (types, metadata tables, vendor tags).
 *
 * One source, three declared device versions (-DCAM_HAL3_VERSION=0x302 / 0x303 (default) / 0x304): Android 8.0 takes a
 * 3.2 device, 8.1 a 3.3 one, 9 and later a 3.4 one (see CameraSupport.kt). The versions behave the same here: in
 * hardware/camera3.h the structures this HAL touches (camera3_stream_t, stream configuration, capture request and
 * result, device ops) have the same layout in 3.2, 3.3 and 3.4 (android-8.0.0_r1 and 8.1.0_r1 headers are identical there,
 * and android-9.0.0_r1 adds its physical-camera fields only for 3.5). Only common.version and camera_info.device_version
 * differ; a device version is accepted by the guest's camera.device@3.x-impl library of the same version.
 *
 * Unlike camera.default.so (camera_hal3.c, a fixed 640x480 over the text protocol) this one speaks the CAM2 protocol of
 * ../camerahal (HostCameraBridge): the characteristics are what the phone's camera reports (narrowed by the machine's
 * custom camera spec), streams come at the size the application configures (any listed size up to 4K), the frame rate,
 * zoom (SCALER_CROP_REGION), flash, focus mode and exposure compensation of each request reach the phone, autofocus
 * triggers run a real AF scan and BLOB streams are real Camera2 JPEGs of the chosen picture size.
 * Selected with ro.hardware.camera=aemu_host; installed only when the machine's Host camera setting is on.
 */
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <pthread.h>
#include <dlfcn.h>
#include "../camerahal/transport.h"
#include "camera_tags_aosp.h"
#ifndef STATISTICS_OIS_TIMESTAMPS
#define STATISTICS_OIS_DATA_MODE 0x110011       /* ANDROID_STATISTICS_OIS_* (Android 9) */
#define STATISTICS_OIS_TIMESTAMPS 0x110012
#define STATISTICS_OIS_X_SHIFTS 0x110013
#define STATISTICS_OIS_Y_SHIFTS 0x110014
#endif

/* the camera device API version this build declares: 0x302 (3.2), 0x303 (3.3) or 0x304 (3.4) */
#ifndef CAM_HAL3_VERSION
#define CAM_HAL3_VERSION 0x303
#endif
#if CAM_HAL3_VERSION != 0x302 && CAM_HAL3_VERSION != 0x303 && CAM_HAL3_VERSION != 0x304
#error "CAM_HAL3_VERSION must be 0x302, 0x303 or 0x304 (a 3.5 device has a bigger stream/request/result layout)"
#endif
#define EXPORT __attribute__((visibility("default")))
extern int cam_usleep(unsigned us) __asm__("usleep");
#define usleep cam_usleep

struct hw_module;
struct hw_device;
struct hw_module_methods { int (*open)(const struct hw_module *m, const char *id, struct hw_device **dev); };
struct hw_module {
    uint32_t tag;
    uint16_t module_api_version, hal_api_version;
    const char *id, *name, *author;
    struct hw_module_methods *methods;
    void *dso;
    uint64_t reserved[25];
};
struct hw_device {
    uint32_t tag, version;
    struct hw_module *module;
    uint64_t reserved[12];
    int (*close)(struct hw_device *dev);
};
#define HARDWARE_MODULE_TAG 0x484d4f44
#define HARDWARE_DEVICE_TAG 0x48574454

struct camera_info {
    int facing, orientation;
    uint32_t device_version; const void *static_characteristics;
    int resource_cost; char **conflicting_devices; size_t conflicting_devices_length;
};
struct camera_module {
    struct hw_module common;
    int (*get_number_of_cameras)(void);
    int (*get_camera_info)(int id, struct camera_info *info);
    void *set_callbacks, *get_vendor_tag_ops, *open_legacy, *set_torch_mode, *init, *reserved[5];
};

struct gralloc_module {
    struct hw_module common;
    int (*registerBuffer)(const struct gralloc_module *m, const void *handle);
    int (*unregisterBuffer)(const struct gralloc_module *m, const void *handle);
    int (*lock)(const struct gralloc_module *m, const void *handle, int usage, int l, int t, int w, int h, void **vaddr);
    int (*unlock)(const struct gralloc_module *m, const void *handle);
};

/* hardware/camera3.h, device API 3.2 - 3.4 (the same layout; 3.5 appends physical-camera fields this HAL does not use) */
struct stream {
    int type; uint32_t width, height; int format; uint32_t usage, max_buffers;
    void *priv; int data_space, rotation; void *reserved[7];
};
struct stream_config { uint32_t num; struct stream **streams; uint32_t mode; };
struct stream_buffer { struct stream *stream; const void **buffer; int status, acquire_fence, release_fence; };
struct capture_request {
    uint32_t frame; const void *settings; struct stream_buffer *input;
    uint32_t num_out; const struct stream_buffer *out;
};
struct capture_result {
    uint32_t frame; const void *result; uint32_t num_out; const struct stream_buffer *out;
    const struct stream_buffer *input; uint32_t partial;
};
struct notify_msg {
    int type;
    union {
        struct { uint32_t frame; struct stream *stream; int code; } error;
        struct { uint32_t frame; uint64_t timestamp; } shutter;
        uint8_t generic[32];
    } m;
};
struct callback_ops {
    void (*result)(const struct callback_ops *cb, const struct capture_result *r);
    void (*notify)(const struct callback_ops *cb, const struct notify_msg *m);
};
struct camera3;
struct camera3_ops {
    int (*initialize)(struct camera3 *d, const struct callback_ops *cb);
    int (*configure_streams)(struct camera3 *d, struct stream_config *c);
    void *register_stream_buffers;
    const void *(*default_settings)(struct camera3 *d, int type);
    int (*process_capture_request)(struct camera3 *d, struct capture_request *r);
    void *get_metadata_vendor_tag_ops;
    void (*dump)(struct camera3 *d, int fd);
    int (*flush)(struct camera3 *d);
    void *reserved[8];
};

#define FORMAT_RGBA_8888 1
#define FORMAT_BLOB 0x21
#define FORMAT_IMPLEMENTATION_DEFINED 0x22
#define FORMAT_YCBCR_420_888 0x23
#define USAGE_SW_WRITE_OFTEN 0x30
#define MAX_BUFS 6
#define QUEUE 16

struct request { uint32_t frame; int nbuf; struct stream_buffer bufs[MAX_BUFS]; const void *handles[MAX_BUFS]; void *settings; };

static uint32_t vendor_tag(const char *section, const char *name);
static const struct gralloc_module *g_gralloc;
static const struct gralloc_module *gralloc(void) {
    if (!g_gralloc) {
        void *h = dlopen("libhardware.so", 0);
        int (*get)(const char *, const struct hw_module **) = h ? dlsym(h, "hw_get_module") : 0;
        const struct hw_module *m = 0;
        if (get && get("gralloc", &m) == 0) g_gralloc = (const struct gralloc_module *)m;
    }
    return g_gralloc;
}
#define COUNT(a) (sizeof(a) / sizeof((a)[0]))
/* ---- metadata (libcamera_metadata.so) ---- */
struct ro_entry { size_t index; uint32_t tag; uint8_t type; size_t count; const void *data; };
static void *(*md_alloc)(size_t entries, size_t data);
static int (*md_add)(void *m, uint32_t tag, const void *data, size_t count);
static int (*md_append)(void *dst, const void *src);
static size_t (*md_entries)(const void *m);
static size_t (*md_data)(const void *m);
static void (*md_free)(void *m);
static int (*md_find)(const void *m, uint32_t tag, struct ro_entry *e);
static int md_ready(void) {
    if (md_alloc) return 1;
    void *h = dlopen("libcamera_metadata.so", 2);
    if (!h) return 0;
    md_add = dlsym(h, "add_camera_metadata_entry");
    md_append = dlsym(h, "append_camera_metadata");
    md_entries = dlsym(h, "get_camera_metadata_entry_count");
    md_data = dlsym(h, "get_camera_metadata_data_count");
    md_free = dlsym(h, "free_camera_metadata");
    md_find = dlsym(h, "find_camera_metadata_ro_entry");
    void *a = dlsym(h, "allocate_camera_metadata");
    if (!md_add || !md_append || !md_entries || !md_data || !md_free || !md_find || !a) return 0;
    md_alloc = a;
    return 1;
}

struct ent { uint32_t tag; uint32_t count; const void *data; };
#define B(tag, ...) { tag, sizeof((const uint8_t[]){__VA_ARGS__}), (const uint8_t[]){__VA_ARGS__} }
#define I(tag, ...) { tag, sizeof((const int32_t[]){__VA_ARGS__}) / 4, (const int32_t[]){__VA_ARGS__} }
#define F(tag, ...) { tag, sizeof((const float[]){__VA_ARGS__}) / 4, (const float[]){__VA_ARGS__} }
#define L(tag, ...) { tag, sizeof((const int64_t[]){__VA_ARGS__}) / 8, (const int64_t[]){__VA_ARGS__} }
#define R(tag, num, den) { tag, 1, (const int32_t[]){num, den} }

static const struct ent STATIC[] = {
    B(COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, 0, 1),
    B(CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, 0, 3),
    B(CONTROL_AVAILABLE_EFFECTS, 0),
    B(CONTROL_AVAILABLE_SCENE_MODES, 0),
    B(CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, 0),
    B(CONTROL_AWB_AVAILABLE_MODES, 1),
    I(CONTROL_MAX_REGIONS, 0, 0, 0),
    B(CONTROL_SCENE_MODE_OVERRIDES, 1, 1, 0),
    B(CONTROL_AE_LOCK_AVAILABLE, 0),
    B(CONTROL_AWB_LOCK_AVAILABLE, 0),
    B(CONTROL_AVAILABLE_MODES, 1),
    B(EDGE_AVAILABLE_EDGE_MODES, 0, 1),
    B(HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, 1),
    I(JPEG_AVAILABLE_THUMBNAIL_SIZES, 0, 0, 160, 120),
    F(LENS_INFO_AVAILABLE_APERTURES, 2.8f),
    F(LENS_INFO_AVAILABLE_FILTER_DENSITIES, 0.0f),
    B(LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, 0),
    I(LENS_INFO_SHADING_MAP_SIZE, 17, 13),      /* AEmulator Plus, 2026-12-07: a map Google Camera can interpolate (see result_metadata) */
    B(LENS_INFO_FOCUS_DISTANCE_CALIBRATION, 0),
    B(NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, 0, 1),
    I(REQUEST_MAX_NUM_OUTPUT_STREAMS, 0, 3, 1),
    I(REQUEST_MAX_NUM_INPUT_STREAMS, 0),
    B(REQUEST_PIPELINE_MAX_DEPTH, 4),
    I(REQUEST_PARTIAL_RESULT_COUNT, 1),
    B(REQUEST_AVAILABLE_CAPABILITIES, 0),
    B(SCALER_CROPPING_TYPE, 0),
    I(SENSOR_INFO_SENSITIVITY_RANGE, 100, 100),
    L(SENSOR_INFO_EXPOSURE_TIME_RANGE, 1000000, 33333333),
    B(SENSOR_INFO_TIMESTAMP_SOURCE, 0),
    I(SENSOR_AVAILABLE_TEST_PATTERN_MODES, 0),
    I(SENSOR_MAX_ANALOG_SENSITIVITY, 100),
    B(SHADING_AVAILABLE_MODES, 0, 1),
    B(STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES, 0),
    I(STATISTICS_INFO_MAX_FACE_COUNT, 0),
    B(STATISTICS_INFO_AVAILABLE_HOT_PIXEL_MAP_MODES, 0),
    B(STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES, 0, 1),
    B(TONEMAP_AVAILABLE_TONE_MAP_MODES, 1, 2),
    I(SYNC_MAX_LATENCY, -1),
    B(INFO_SUPPORTED_HARDWARE_LEVEL, 0),    /* LIMITED */
    I(REQUEST_AVAILABLE_REQUEST_KEYS,
      COLOR_CORRECTION_ABERRATION_MODE, CONTROL_AE_ANTIBANDING_MODE, CONTROL_AE_EXPOSURE_COMPENSATION, CONTROL_AE_LOCK,
      CONTROL_AE_MODE, CONTROL_AE_TARGET_FPS_RANGE, CONTROL_AE_PRECAPTURE_TRIGGER, CONTROL_AF_MODE, CONTROL_AF_TRIGGER,
      CONTROL_AWB_LOCK, CONTROL_AWB_MODE, CONTROL_CAPTURE_INTENT, CONTROL_EFFECT_MODE, CONTROL_MODE, CONTROL_SCENE_MODE,
      CONTROL_VIDEO_STABILIZATION_MODE, EDGE_MODE, FLASH_MODE, HOT_PIXEL_MODE, JPEG_ORIENTATION, JPEG_QUALITY,
      JPEG_THUMBNAIL_QUALITY, JPEG_THUMBNAIL_SIZE, LENS_APERTURE, LENS_FILTER_DENSITY, LENS_FOCAL_LENGTH,
      LENS_FOCUS_DISTANCE, LENS_OPTICAL_STABILIZATION_MODE, NOISE_REDUCTION_MODE, SCALER_CROP_REGION, SHADING_MODE,
      STATISTICS_FACE_DETECT_MODE, STATISTICS_LENS_SHADING_MAP_MODE, TONEMAP_MODE),
    I(REQUEST_AVAILABLE_RESULT_KEYS,
      COLOR_CORRECTION_ABERRATION_MODE, CONTROL_AE_ANTIBANDING_MODE, CONTROL_AE_EXPOSURE_COMPENSATION, CONTROL_AE_LOCK,
      CONTROL_AE_MODE, CONTROL_AE_TARGET_FPS_RANGE, CONTROL_AE_PRECAPTURE_TRIGGER, CONTROL_AF_MODE, CONTROL_AF_TRIGGER,
      CONTROL_AWB_LOCK, CONTROL_AWB_MODE, CONTROL_CAPTURE_INTENT, CONTROL_EFFECT_MODE, CONTROL_MODE, CONTROL_SCENE_MODE,
      CONTROL_VIDEO_STABILIZATION_MODE, EDGE_MODE, FLASH_MODE, HOT_PIXEL_MODE, JPEG_ORIENTATION, JPEG_QUALITY,
      JPEG_THUMBNAIL_QUALITY, JPEG_THUMBNAIL_SIZE, LENS_APERTURE, LENS_FILTER_DENSITY, LENS_FOCAL_LENGTH,
      LENS_FOCUS_DISTANCE, LENS_OPTICAL_STABILIZATION_MODE, NOISE_REDUCTION_MODE, SCALER_CROP_REGION, SHADING_MODE,
      STATISTICS_FACE_DETECT_MODE, STATISTICS_LENS_SHADING_MAP_MODE, TONEMAP_MODE,
      CONTROL_AE_STATE, CONTROL_AF_STATE, CONTROL_AWB_STATE, FLASH_STATE, LENS_STATE, REQUEST_PIPELINE_DEPTH,
      SENSOR_TIMESTAMP, SENSOR_ROLLING_SHUTTER_SKEW, STATISTICS_SCENE_FLICKER,
      SENSOR_EXPOSURE_TIME, SENSOR_SENSITIVITY, SENSOR_FRAME_DURATION, LENS_FOCUS_RANGE, STATISTICS_LENS_SHADING_MAP,
      STATISTICS_OIS_TIMESTAMPS, STATISTICS_OIS_X_SHIFTS, STATISTICS_OIS_Y_SHIFTS),
    I(REQUEST_AVAILABLE_CHARACTERISTICS_KEYS,
      COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, CONTROL_AE_AVAILABLE_MODES,
      CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, CONTROL_AE_COMPENSATION_RANGE, CONTROL_AE_COMPENSATION_STEP,
      CONTROL_AF_AVAILABLE_MODES, CONTROL_AVAILABLE_EFFECTS, CONTROL_AVAILABLE_SCENE_MODES,
      CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, CONTROL_AWB_AVAILABLE_MODES, CONTROL_MAX_REGIONS,
      CONTROL_AE_LOCK_AVAILABLE, CONTROL_AWB_LOCK_AVAILABLE, CONTROL_AVAILABLE_MODES, EDGE_AVAILABLE_EDGE_MODES,
      FLASH_INFO_AVAILABLE, HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, JPEG_AVAILABLE_THUMBNAIL_SIZES, JPEG_MAX_SIZE,
      LENS_FACING, LENS_INFO_AVAILABLE_APERTURES, LENS_INFO_AVAILABLE_FILTER_DENSITIES,
      LENS_INFO_AVAILABLE_FOCAL_LENGTHS, LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, LENS_INFO_HYPERFOCAL_DISTANCE,
      LENS_INFO_MINIMUM_FOCUS_DISTANCE, LENS_INFO_SHADING_MAP_SIZE, LENS_INFO_FOCUS_DISTANCE_CALIBRATION,
      NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, REQUEST_MAX_NUM_OUTPUT_STREAMS, REQUEST_MAX_NUM_INPUT_STREAMS,
      REQUEST_PIPELINE_MAX_DEPTH, REQUEST_PARTIAL_RESULT_COUNT, REQUEST_AVAILABLE_CAPABILITIES,
      REQUEST_AVAILABLE_REQUEST_KEYS, REQUEST_AVAILABLE_RESULT_KEYS, REQUEST_AVAILABLE_CHARACTERISTICS_KEYS,
      SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, SCALER_AVAILABLE_STREAM_CONFIGURATIONS, SCALER_AVAILABLE_MIN_FRAME_DURATIONS,
      SCALER_AVAILABLE_STALL_DURATIONS, SCALER_CROPPING_TYPE, SENSOR_INFO_ACTIVE_ARRAY_SIZE,
      SENSOR_INFO_SENSITIVITY_RANGE, SENSOR_INFO_EXPOSURE_TIME_RANGE, SENSOR_INFO_MAX_FRAME_DURATION,
      SENSOR_INFO_PHYSICAL_SIZE, SENSOR_INFO_PIXEL_ARRAY_SIZE, SENSOR_INFO_TIMESTAMP_SOURCE, SENSOR_ORIENTATION,
      SENSOR_AVAILABLE_TEST_PATTERN_MODES, SENSOR_MAX_ANALOG_SENSITIVITY, SHADING_AVAILABLE_MODES,
      STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES, STATISTICS_INFO_MAX_FACE_COUNT,
      STATISTICS_INFO_AVAILABLE_HOT_PIXEL_MAP_MODES, STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES,
      TONEMAP_AVAILABLE_TONE_MAP_MODES, SYNC_MAX_LATENCY, INFO_SUPPORTED_HARDWARE_LEVEL),
};


/* a request template; CONTROL_CAPTURE_INTENT is added per template */
static const struct ent TEMPLATE[] = {
    B(COLOR_CORRECTION_ABERRATION_MODE, 1),
    B(CONTROL_AE_ANTIBANDING_MODE, 3),
    I(CONTROL_AE_EXPOSURE_COMPENSATION, 0),
    B(CONTROL_AE_LOCK, 0),
    B(CONTROL_AE_MODE, 1),
    B(CONTROL_AE_PRECAPTURE_TRIGGER, 0),
    B(CONTROL_AF_TRIGGER, 0),
    B(CONTROL_AWB_LOCK, 0),
    B(CONTROL_AWB_MODE, 1),
    B(CONTROL_EFFECT_MODE, 0),
    B(CONTROL_MODE, 1),
    B(CONTROL_SCENE_MODE, 0),
    B(CONTROL_VIDEO_STABILIZATION_MODE, 0),
    B(EDGE_MODE, 1),
    B(FLASH_MODE, 0),
    B(HOT_PIXEL_MODE, 1),
    I(JPEG_ORIENTATION, 0),
    B(JPEG_QUALITY, 90),
    B(JPEG_THUMBNAIL_QUALITY, 90),
    I(JPEG_THUMBNAIL_SIZE, 0, 0),
    F(LENS_APERTURE, 2.8f),
    F(LENS_FILTER_DENSITY, 0.0f),
    F(LENS_FOCAL_LENGTH, 3.5f),
    F(LENS_FOCUS_DISTANCE, 0.0f),
    B(LENS_OPTICAL_STABILIZATION_MODE, 0),
    B(NOISE_REDUCTION_MODE, 1),
    B(SHADING_MODE, 1),
    B(STATISTICS_FACE_DETECT_MODE, 0),
    B(STATISTICS_LENS_SHADING_MAP_MODE, 0),
    B(TONEMAP_MODE, 1),
};

/* ======================================================================================================================
 * Host passthrough (AEmulator Plus, 2026-12-05). Everything below the metadata tables is new: the camera's description is
 * the host's own (the "PRM2" parameter string of the CAM2 bridge, see ../camerahal/README.md), frames come at the size the
 * application configured, and pictures are real Camera2 JPEGs of the size it asked for.
 * ====================================================================================================================== */
#define LSM_W 17                                /* the lens shading map the HAL returns: unity gain, LSM_W x LSM_H x 4 floats */
#define LSM_H 13
#ifndef CONTROL_ZOOM_RATIO_RANGE
#define CONTROL_ZOOM_RATIO_RANGE 0x1002e        /* ANDROID_CONTROL_ZOOM_RATIO_RANGE (Android 11) */
#define CONTROL_ZOOM_RATIO 0x1002f
#endif
#define MAXCAM 8                                /* host lenses: one guest camera each (the bridge's INF2 lens list) */
#define MAXSZ 48
#define MAXFPS 24
struct sz { int w, h; };
struct hostcam {
    int ok, facing, orientation;
    char *params;
    struct sz yuv[MAXSZ]; int nyuv;         /* preview and video sizes: IMPLEMENTATION_DEFINED and YCbCr_420_888 streams */
    struct sz jpg[MAXSZ]; int njpg;         /* picture sizes: BLOB streams */
    int fps[MAXFPS][2]; int nfps;           /* target ranges in frames a second */
    int zoom_max;                           /* percent, 100 = no zoom */
    int af_auto, af_pic, af_vid, flash;
    int af_macro, af_edof, af_inf;          /* focus modes beyond HAL1's three (aemu-focus-modes) */
    float aperture;                         /* f-number the guest is told (0 = the table's) */
    int iso_lo, iso_hi, cfa, hwlevel;       /* ISO range (0 = the table's), colour filter (-1 none), claimed hardware level (-1 = limited) */
    int ev_min, ev_max, ev_num, ev_den;     /* range in steps, step as a fraction */
    float focal, sensor_w, sensor_h;
    struct sz array;                        /* the sensor array: the biggest picture */
    unsigned jpeg_max;
    void *meta;
};
static struct hostcam g_cam[MAXCAM];
static int g_count = -1;
static pthread_mutex_t g_count_lock = PTHREAD_MUTEX_INITIALIZER;

static int value(const char *params, const char *key, char *out, unsigned cap) {
    size_t k = strlen(key);
    for (const char *p = params; p && *p; ) {
        const char *end = strchr(p, ';'); if (!end) end = p + strlen(p);
        if ((size_t)(end - p) > k && !memcmp(p, key, k) && p[k] == '=') {
            unsigned n = (unsigned)(end - p - k - 1);
            if (n >= cap) return -1;
            memcpy(out, p + k + 1, n); out[n] = 0; return 1;
        }
        p = *end ? end + 1 : end;
    }
    return 0;
}
/* "WxH,WxH,..." (every size once; only widths the engine's gralloc lays out without padding surprises: multiples of 16) */
static int parse_sizes(const char *text, struct sz *out, int max, int need16) {
    int n = 0;
    for (const char *p = text; *p && n < max; ) {
        char *e; long w = strtol(p, &e, 10);
        if (*e != 'x') break;
        long h = strtol(e + 1, &e, 10);
        int dup = 0;
        for (int i = 0; i < n; i++) if (out[i].w == w && out[i].h == h) dup = 1;
        if (!dup && w >= 16 && h >= 16 && w <= 16384 && h <= 16384 && !(w & 1) && !(h & 1) && (!need16 || !(w & 15))) { out[n].w = (int)w; out[n].h = (int)h; n++; }
        p = *e == ',' ? e + 1 : e;
        if (*e != ',') break;
    }
    return n;
}
static int has_word(const char *list, const char *word) {
    size_t n = strlen(word);
    for (const char *p = list; *p; ) {
        const char *e = strchr(p, ','); if (!e) e = p + strlen(p);
        if ((size_t)(e - p) == n && !memcmp(p, word, n)) return 1;
        p = *e ? e + 1 : e;
    }
    return 0;
}
static void sort_desc(struct sz *a, int n) {
    for (int i = 1; i < n; i++) { struct sz t = a[i]; int j = i; while (j > 0 && (long)a[j - 1].w * a[j - 1].h < (long)t.w * t.h) { a[j] = a[j - 1]; j--; } a[j] = t; }
}
static int fetch_params(unsigned id, char **out) {
    cam_request r = { .op = 3, .camera = id, .quality = 90, .width = CAM_WIDTH, .height = CAM_HEIGHT, .pic_width = CAM_WIDTH,
        .pic_height = CAM_HEIGHT, .fps_lo = 15000, .fps_hi = 30000, .zoom = 100 };
    int fd = cam_connect2(&r);
    if (fd < 0) return fd;
    unsigned char h[8]; char *text = 0; int e = cam_io(fd, h, 8, 0, 1500);
    if (!e && !memcmp(h, "PRM2", 4)) {
        unsigned n = cam_le32(h + 4);
        if (n >= 8 && n <= CAM_MAX_PARAMS && (text = malloc(n + 1))) { if (cam_io(fd, text, n, 0, 1500)) { free(text); text = 0; } else text[n] = 0; }
    }
    close(fd);
    if (!text) return -EPROTO;
    *out = text; return 0;
}
static int describe(struct hostcam *c) {
    char v[4096];
    memset(c->yuv, 0, sizeof(c->yuv));
    if (value(c->params, "preview-size-values", v, sizeof(v)) != 1) return 0;
    c->nyuv = parse_sizes(v, c->yuv, MAXSZ, 1);
    if (value(c->params, "video-size-values", v, sizeof(v)) == 1) {
        struct sz t[MAXSZ]; int n = parse_sizes(v, t, MAXSZ, 1);
        for (int i = 0; i < n && c->nyuv < MAXSZ; i++) { int dup = 0; for (int j = 0; j < c->nyuv; j++) if (c->yuv[j].w == t[i].w && c->yuv[j].h == t[i].h) dup = 1; if (!dup) c->yuv[c->nyuv++] = t[i]; }
    }
    if (value(c->params, "picture-size-values", v, sizeof(v)) != 1) return 0;
    c->njpg = parse_sizes(v, c->jpg, MAXSZ, 0);
    if (!c->nyuv || !c->njpg) return 0;
    sort_desc(c->yuv, c->nyuv); sort_desc(c->jpg, c->njpg);
    c->array = c->jpg[0];
    /* frame rate ranges "(lo,hi),(lo,hi)" in 1/1000 fps */
    c->nfps = 0;
    if (value(c->params, "preview-fps-range-values", v, sizeof(v)) == 1) {
        for (const char *p = v; (p = strchr(p, '(')) && c->nfps < MAXFPS; ) {
            char *e; long lo = strtol(p + 1, &e, 10); if (*e != ',') break;
            long hi = strtol(e + 1, &e, 10);
            if (lo >= 1000 && hi >= lo && hi <= 960000) { c->fps[c->nfps][0] = (int)(lo / 1000); c->fps[c->nfps][1] = (int)(hi / 1000); c->nfps++; }
            p = e;
        }
    }
    if (!c->nfps) { c->fps[0][0] = 15; c->fps[0][1] = 30; c->nfps = 1; }
    c->zoom_max = 100;
    if (value(c->params, "zoom-ratios", v, sizeof(v)) == 1) for (const char *p = v; *p; ) { long z = strtol(p, 0, 10); if (z > c->zoom_max && z <= 4000) c->zoom_max = (int)z; p = strchr(p, ','); if (!p) break; p++; }
    c->af_auto = c->af_pic = c->af_vid = c->flash = 0;
    if (value(c->params, "focus-mode-values", v, sizeof(v)) == 1) { c->af_auto = has_word(v, "auto"); c->af_pic = has_word(v, "continuous-picture"); c->af_vid = has_word(v, "continuous-video"); }
    c->af_macro = c->af_edof = c->af_inf = 0; c->aperture = 0; c->iso_lo = c->iso_hi = 0; c->cfa = -1; c->hwlevel = -1;
    /* what only Camera2 can say: the whole focus set, the lens, the ISO range, the colour filter and the claimed level */
    if (value(c->params, "aemu-focus-modes", v, sizeof(v)) == 1) {
        c->af_auto = has_word(v, "auto"); c->af_pic = has_word(v, "continuous-picture"); c->af_vid = has_word(v, "continuous-video");
        c->af_macro = has_word(v, "macro"); c->af_edof = has_word(v, "edof"); c->af_inf = has_word(v, "infinity");
    }
    if (value(c->params, "aemu-aperture", v, sizeof(v)) == 1) { double d = strtod(v, 0); if (d >= 0.5 && d <= 64) c->aperture = (float)d; }
    if (value(c->params, "aemu-iso", v, sizeof(v)) == 1) {
        char *e; long lo = strtol(v, &e, 10);
        if (*e == '-') { long hi = strtol(e + 1, 0, 10); if (lo >= 1 && hi >= lo && hi <= 10000000) { c->iso_lo = (int)lo; c->iso_hi = (int)hi; } }
    }
    if (value(c->params, "aemu-cfa", v, sizeof(v)) == 1) { long n = strtol(v, 0, 10); if (n >= 0 && n <= 4) c->cfa = (int)n; }
    if (value(c->params, "aemu-hwlevel", v, sizeof(v)) == 1) { long n = strtol(v, 0, 10); if (n == 0 || n == 1 || n == 3) c->hwlevel = (int)n; }
    if (value(c->params, "flash-mode-values", v, sizeof(v)) == 1) c->flash = has_word(v, "on");
    c->ev_min = c->ev_max = 0; c->ev_num = 0; c->ev_den = 1000;
    if (value(c->params, "min-exposure-compensation", v, sizeof(v)) == 1) c->ev_min = (int)strtol(v, 0, 10);
    if (value(c->params, "max-exposure-compensation", v, sizeof(v)) == 1) c->ev_max = (int)strtol(v, 0, 10);
    if (value(c->params, "exposure-compensation-step", v, sizeof(v)) == 1) { double d = strtod(v, 0); if (d > 0 && d < 4) c->ev_num = (int)(d * 1000 + 0.5); }
    c->focal = 3.5f;
    if (value(c->params, "focal-length", v, sizeof(v)) == 1) { double d = strtod(v, 0); if (d > 0.5 && d < 200) c->focal = (float)d; }
    c->sensor_w = 3.2f; c->sensor_h = 2.4f;
    if (value(c->params, "aemu-sensor-mm", v, sizeof(v)) == 1) {
        char *e; double a = strtod(v, &e);
        if (*e == 'x') { double b = strtod(e + 1, 0); if (a > 0.5 && b > 0.5 && a < 100 && b < 100) { c->sensor_w = (float)a; c->sensor_h = (float)b; } }
    }
    /* a still of the biggest size is at most one byte a pixel (quality 90 stays far below), 1 MiB at least */
    unsigned long px = (unsigned long)c->array.w * c->array.h;
    c->jpeg_max = px < (1ul << 20) ? (1u << 20) : px > (48ul << 20) ? (48u << 20) : (unsigned)px;
    return 1;
}

/* ---- the static characteristics of a camera, from what the host reports ---- */
static long long frame_ns(const struct hostcam *c, struct sz s) {
    int top = 5;
    for (int i = 0; i < c->nfps; i++) if (c->fps[i][1] > top) top = c->fps[i][1];
    if (top > 60) top = 60;
    if ((long)s.w * s.h > 2100000 && top > 30) top = 30;      /* the emulated guest cannot draw bigger frames faster */
    return 1000000000ll / top;
}
/* entries of STATIC the camera's own values replace (a key may be added once), and the key lists that grow by what this camera adds */
static int overridden(const struct hostcam *c, uint32_t tag) {
    switch (tag) {
    case LENS_INFO_AVAILABLE_APERTURES: return c->aperture > 0;
    case SENSOR_INFO_SENSITIVITY_RANGE: case SENSOR_MAX_ANALOG_SENSITIVITY: return c->iso_hi > 0;
    case INFO_SUPPORTED_HARDWARE_LEVEL: return c->hwlevel >= 0;
    case CONTROL_MAX_REGIONS: return 1;       /* AEmulator Plus, 2026-12-06: built below from the camera's focus modes */
    default: return 0;
    }
}
static int extra_keys(const struct hostcam *c, uint32_t list, int32_t *out) {
    int n = 0;
    if (list == REQUEST_AVAILABLE_REQUEST_KEYS || list == REQUEST_AVAILABLE_RESULT_KEYS) { if (c->zoom_max > 100) out[n++] = CONTROL_ZOOM_RATIO; }
    else if (list == REQUEST_AVAILABLE_CHARACTERISTICS_KEYS) {
        if (c->zoom_max > 100) out[n++] = CONTROL_ZOOM_RATIO_RANGE;
        /* AEmulator Plus, 2026-12-06: always listed (and added in build_static): Google Camera reads these as boxed Integers and
         * crashed with a NullPointerException (Integer.intValue) at start when the HAL left them out */
        out[n++] = SENSOR_INFO_COLOR_FILTER_ARRANGEMENT;
        out[n++] = SENSOR_INFO_WHITE_LEVEL;
        out[n++] = SENSOR_BLACK_LEVEL_PATTERN;
        out[n++] = SENSOR_INFO_LENS_SHADING_APPLIED;
        out[n++] = SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE;
    }
    return n;
}
static void *build_static(struct hostcam *c, int id) {
    unsigned n = COUNT(STATIC), ncfg = (unsigned)(c->nyuv * 2 + c->njpg);
    unsigned long data = 0;
    for (unsigned i = 0; i < n; i++) data += (unsigned long)STATIC[i].count * 8 + 8;
    if (!md_ready()) return 0;
    void *m = md_alloc(n + 40, data + 4096 + (unsigned long)ncfg * 112);
    if (!m) return 0;
    for (unsigned i = 0; i < n; i++) {
        int32_t extra[8]; int nx = extra_keys(c, STATIC[i].tag, extra);
        if (overridden(c, STATIC[i].tag)) continue;
        if (nx) {
            int32_t *both = malloc(4 * (size_t)(STATIC[i].count + (unsigned)nx));
            if (both) { memcpy(both, STATIC[i].data, 4 * (size_t)STATIC[i].count); memcpy(both + STATIC[i].count, extra, 4 * (size_t)nx); md_add(m, STATIC[i].tag, both, STATIC[i].count + (unsigned)nx); free(both); continue; }
        }
        md_add(m, STATIC[i].tag, STATIC[i].data, STATIC[i].count);
    }
    /* AEmulator Plus, 2026-12-06: a camera with a focus motor says it can meter and focus on one region. Google Camera asks whether
     * autofocus is supported (minimum focus distance above 0 and at least one AF region) and asserts it when it builds the tap-to-focus
     * indicator: all zero here made it die with an IllegalArgumentException (fxw.<init>) as soon as the viewfinder came up. The regions
     * of a request are not used by this HAL, so the claim costs nothing. */
    { int has_af = c->af_auto || c->af_pic || c->af_vid || c->af_macro || c->af_edof || c->af_inf;
      int32_t regions[3] = { 1, 0, has_af ? 1 : 0 };
      md_add(m, CONTROL_MAX_REGIONS, regions, 3); }
    if (c->aperture > 0) { float a = c->aperture; md_add(m, LENS_INFO_AVAILABLE_APERTURES, &a, 1); }
    if (c->iso_hi > 0) {
        int32_t r[2] = { c->iso_lo > 0 ? c->iso_lo : 100, c->iso_hi }, analog = c->iso_hi;
        md_add(m, SENSOR_INFO_SENSITIVITY_RANGE, r, 2); md_add(m, SENSOR_MAX_ANALOG_SENSITIVITY, &analog, 1);
    }
    if (c->hwlevel >= 0) { uint8_t level = (uint8_t)c->hwlevel; md_add(m, INFO_SUPPORTED_HARDWARE_LEVEL, &level, 1); }
    { uint8_t cfa = (uint8_t)(c->cfa >= 0 ? c->cfa : 0);       /* RGGB when the host does not say */
      md_add(m, SENSOR_INFO_COLOR_FILTER_ARRANGEMENT, &cfa, 1); }
    { int32_t white = 1023, black[4] = { 64, 64, 64, 64 }; uint8_t shading = 0;
      md_add(m, SENSOR_INFO_WHITE_LEVEL, &white, 1);
      md_add(m, SENSOR_BLACK_LEVEL_PATTERN, black, 4);
      md_add(m, SENSOR_INFO_LENS_SHADING_APPLIED, &shading, 1); }
    if (c->zoom_max > 100) { float zr[2] = { 1.0f, (float)c->zoom_max / 100.0f }; md_add(m, CONTROL_ZOOM_RATIO_RANGE, zr, 2); }
    uint8_t facing = c->facing ? 0 : 1;             /* LENS_FACING: 0 front, 1 back */
    int32_t orientation = c->orientation;
    md_add(m, LENS_FACING, &facing, 1);
    md_add(m, SENSOR_ORIENTATION, &orientation, 1);
    int32_t role = id;                              /* Xiaomi's camera application finds its cameras by role: 0 main back, 1 front */
    uint32_t vt = vendor_tag("com.xiaomi.cameraid.role", "cameraId");
    if (vt) md_add(m, vt, &role, 1);

    int32_t ranges[2 * MAXFPS]; int minlo = 1000;
    for (int i = 0; i < c->nfps; i++) { ranges[2 * i] = c->fps[i][0]; ranges[2 * i + 1] = c->fps[i][1]; if (c->fps[i][0] < minlo) minlo = c->fps[i][0]; }
    md_add(m, CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, ranges, (size_t)(2 * c->nfps));
    int32_t ev[2] = { c->ev_min, c->ev_max };
    md_add(m, CONTROL_AE_COMPENSATION_RANGE, ev, 2);
    int32_t step[2] = { c->ev_num > 0 ? c->ev_num : 0, c->ev_num > 0 ? c->ev_den : 1 };
    md_add(m, CONTROL_AE_COMPENSATION_STEP, step, 1);
    uint8_t af[8]; int naf = 0; af[naf++] = 0;
    if (c->af_auto) af[naf++] = 1;
    if (c->af_macro) af[naf++] = 2;
    if (c->af_vid) af[naf++] = 3;
    if (c->af_pic) af[naf++] = 4;
    if (c->af_edof) af[naf++] = 5;
    md_add(m, CONTROL_AF_AVAILABLE_MODES, af, (size_t)naf);
    uint8_t ae[3] = { 1, 2, 3 };
    md_add(m, CONTROL_AE_AVAILABLE_MODES, ae, c->flash ? 3 : 1);
    uint8_t flash = (uint8_t)c->flash;
    md_add(m, FLASH_INFO_AVAILABLE, &flash, 1);
    int32_t jmax = (int32_t)c->jpeg_max;
    md_add(m, JPEG_MAX_SIZE, &jmax, 1);
    float focal = c->focal, mind = (c->af_auto || c->af_pic || c->af_vid || c->af_macro || c->af_edof || c->af_inf) ? 10.0f : 0.0f, hyper = mind > 0 ? 0.5f : 0.0f;
    md_add(m, LENS_INFO_AVAILABLE_FOCAL_LENGTHS, &focal, 1);
    md_add(m, LENS_INFO_MINIMUM_FOCUS_DISTANCE, &mind, 1);
    md_add(m, LENS_INFO_HYPERFOCAL_DISTANCE, &hyper, 1);
    float zoom = (float)c->zoom_max / 100.0f;
    md_add(m, SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, &zoom, 1);
    int32_t *cfg = malloc(sizeof(int32_t) * 4 * ncfg);
    int64_t *dmin = malloc(sizeof(int64_t) * 4 * ncfg), *dstall = malloc(sizeof(int64_t) * 4 * ncfg);
    if (cfg && dmin && dstall) {
        unsigned k = 0;
        for (int i = 0; i < c->nyuv; i++) for (int f = 0; f < 2; f++) {
            int fmt = f ? FORMAT_YCBCR_420_888 : FORMAT_IMPLEMENTATION_DEFINED;
            cfg[4 * k] = fmt; cfg[4 * k + 1] = c->yuv[i].w; cfg[4 * k + 2] = c->yuv[i].h; cfg[4 * k + 3] = 0;
            dmin[4 * k] = fmt; dmin[4 * k + 1] = c->yuv[i].w; dmin[4 * k + 2] = c->yuv[i].h; dmin[4 * k + 3] = frame_ns(c, c->yuv[i]);
            dstall[4 * k] = fmt; dstall[4 * k + 1] = c->yuv[i].w; dstall[4 * k + 2] = c->yuv[i].h; dstall[4 * k + 3] = 0;
            k++;
        }
        for (int i = 0; i < c->njpg; i++) {
            cfg[4 * k] = FORMAT_BLOB; cfg[4 * k + 1] = c->jpg[i].w; cfg[4 * k + 2] = c->jpg[i].h; cfg[4 * k + 3] = 0;
            dmin[4 * k] = FORMAT_BLOB; dmin[4 * k + 1] = c->jpg[i].w; dmin[4 * k + 2] = c->jpg[i].h; dmin[4 * k + 3] = 33333333;
            dstall[4 * k] = FORMAT_BLOB; dstall[4 * k + 1] = c->jpg[i].w; dstall[4 * k + 2] = c->jpg[i].h;
            dstall[4 * k + 3] = (long)c->jpg[i].w * c->jpg[i].h > 12000000 ? 300000000 : 100000000;
            k++;
        }
        md_add(m, SCALER_AVAILABLE_STREAM_CONFIGURATIONS, cfg, 4 * (size_t)k);
        md_add(m, SCALER_AVAILABLE_MIN_FRAME_DURATIONS, dmin, 4 * (size_t)k);
        md_add(m, SCALER_AVAILABLE_STALL_DURATIONS, dstall, 4 * (size_t)k);
    }
    free(cfg); free(dmin); free(dstall);
    int32_t active[4] = { 0, 0, c->array.w, c->array.h }, pixels[2] = { c->array.w, c->array.h };
    float phys[2] = { c->sensor_w, c->sensor_h };
    int64_t maxdur = 1000000000ll / (minlo < 1 ? 1 : minlo);
    if (maxdur < 100000000) maxdur = 100000000;
    md_add(m, SENSOR_INFO_ACTIVE_ARRAY_SIZE, active, 4);
    md_add(m, SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE, active, 4);
    md_add(m, SENSOR_INFO_PIXEL_ARRAY_SIZE, pixels, 2);
    md_add(m, SENSOR_INFO_PHYSICAL_SIZE, phys, 2);
    md_add(m, SENSOR_INFO_MAX_FRAME_DURATION, &maxdur, 1);
    return m;
}

/* ---- the host: metadata for the module ---- */
/* the lens list: "INF2" (every host lens) from a bridge that has it, else "INF1" (one camera a facing) */
static int read_infos(int v2, int *n) {
    int fd = -1, valid = 0;
    if (v2) {
        cam_request r = { .op = 6, .camera = 0, .quality = 90, .width = CAM_WIDTH, .height = CAM_HEIGHT, .pic_width = CAM_WIDTH,
            .pic_height = CAM_HEIGHT, .fps_lo = 15000, .fps_hi = 30000, .zoom = 100 };
        fd = cam_connect2(&r);
    } else fd = cam_connect(0, 0, 0);
    if (fd < 0) return 0;
    unsigned char p[8 + 8 * MAXCAM];
    if (!cam_io(fd, p, 8, 0, 1000) && !memcmp(p, v2 ? "INF2" : "INF1", 4)) {
        int count = (int)cam_le32(p + 4);
        if (count >= 0 && count <= (v2 ? MAXCAM : 2) && !cam_io(fd, p + 8, (unsigned)count * 8, 0, 1000)) {
            valid = 1;
            for (int i = 0; i < count; i++) {
                g_cam[i].facing = (int)cam_le32(p + 8 + i * 8); g_cam[i].orientation = (int)cam_le32(p + 12 + i * 8);
                if (g_cam[i].facing < 0 || g_cam[i].facing > 1 || g_cam[i].orientation % 90 || g_cam[i].orientation > 270) valid = 0;
            }
            *n = count;
        }
    }
    close(fd);
    return valid;
}
static int count_cameras(void) {
    pthread_mutex_lock(&g_count_lock);
    if (g_count < 0) {
        int n = 0, valid = read_infos(1, &n) || read_infos(0, &n);
        /* every camera needs its description: a bridge that does not know "CAM2" is not the one this HAL ships with */
        for (int i = 0; valid && i < n; i++) {
            valid = !fetch_params((unsigned)i, &g_cam[i].params) && describe(&g_cam[i]);
            g_cam[i].ok = valid;
        }
        g_count = valid ? n : 0;
    }
    int n = g_count;
    pthread_mutex_unlock(&g_count_lock);
    return n;
}
static const void *static_info(int id) {
    if (id < 0 || id >= count_cameras()) return 0;
    pthread_mutex_lock(&g_count_lock);
    if (!g_cam[id].meta) g_cam[id].meta = build_static(&g_cam[id], id);
    void *m = g_cam[id].meta;
    pthread_mutex_unlock(&g_count_lock);
    return m;
}

/* ---- the device ---- */
struct ctl { int fps_lo, fps_hi, zoom, flash, focus, ev, rotation, quality; };
struct camera3 {
    struct hw_device common;
    struct camera3_ops *ops;
    void *priv;
    /* ours */
    int id, fd, hostw, hosth, picw, pich;
    volatile int running, streaming;
    pthread_t reader, worker, af;
    int reader_on, worker_on, af_on;
    const struct callback_ops *cb;
    pthread_mutex_t lock;
    unsigned char *frame; int fw, fh;        /* the newest host frame (NV21) and its size */
    volatile unsigned frame_seq;
    struct request queue[QUEUE];
    volatile unsigned head, tail;
    void *last;                              /* the settings of the last request that had any */
    void *templates[7];
    struct ctl ctl;                          /* what the host was last told */
    volatile int af_state;
    unsigned char *scratch;                  /* a still, while it is copied */
};
static struct hostcam *cam_of(struct camera3 *d) { return &g_cam[d->id]; }

static uint64_t now_ns(void) {
    int64_t sec = 0; long nsec = 0;
    cam_monotonic(&sec, &nsec);
    return (uint64_t)sec * 1000000000ull + (uint64_t)nsec;
}
static cam_request request_of(const struct camera3 *d, unsigned op, int w, int h) {
    cam_request q = { .op = op, .camera = (unsigned)d->id, .quality = (unsigned)d->ctl.quality, .width = (unsigned)w, .height = (unsigned)h,
        .pic_width = (unsigned)d->picw, .pic_height = (unsigned)d->pich, .fps_lo = (unsigned)d->ctl.fps_lo, .fps_hi = (unsigned)d->ctl.fps_hi,
        .zoom = (unsigned)d->ctl.zoom, .flash = (unsigned)d->ctl.flash, .focus = (unsigned)d->ctl.focus, .ev = d->ctl.ev,
        .rotation = (unsigned)d->ctl.rotation };
    return q;
}

/* ---- the host's frames ---- */
static void *reader(void *arg) {
    struct camera3 *d = arg;
    unsigned bytes = (unsigned)d->hostw * (unsigned)d->hosth * 3 / 2;
    unsigned char *back = malloc(bytes);
    int r = back ? 0 : -ENOMEM;
    while (!r && d->streaming) {
        unsigned char h[24];
        r = cam_io(d->fd, h, 16, 0, 5000);
        if (!r && !memcmp(h, "ERR1", 4)) r = (int)cam_le32(h + 4);
        if (!r && memcmp(h, "FRM2", 4)) r = -EPROTO;
        if (!r) r = cam_io(d->fd, h + 16, 8, 0, 2000);
        if (!r && (cam_le32(h + 4) != bytes || cam_le32(h + 8) != (unsigned)d->hostw || cam_le32(h + 12) != (unsigned)d->hosth)) r = -EPROTO;
        if (!r) r = cam_io(d->fd, back, bytes, 0, 2000);
        if (r || !d->streaming) break;
        pthread_mutex_lock(&d->lock);
        unsigned char *t = d->frame; d->frame = back; back = t; d->fw = d->hostw; d->fh = d->hosth; d->frame_seq++;
        pthread_mutex_unlock(&d->lock);
        if (!back) back = malloc(bytes);        /* the first frame: there was no older one to take over */
        if (!back) r = -ENOMEM;
    }
    free(back);
    return 0;
}
static void stop_stream(struct camera3 *d) {
    if (d->reader_on) {
        d->streaming = 0;
        if (d->fd >= 0) shutdown(d->fd, SHUT_RDWR);      /* wakes the reader blocked in poll/read */
        pthread_join(d->reader, 0);
        d->reader_on = 0;
    }
    if (d->fd >= 0) { close(d->fd); d->fd = -1; }
    pthread_mutex_lock(&d->lock);
    free(d->frame); d->frame = 0; d->fw = d->fh = 0;
    pthread_mutex_unlock(&d->lock);
}
static int start_stream(struct camera3 *d, int w, int h) {
    stop_stream(d);
    d->hostw = w; d->hosth = h;
    cam_request q = request_of(d, 1, w, h);
    int fd = cam_connect2(&q);
    if (fd < 0) return fd;
    d->fd = fd; d->streaming = 1;
    if (pthread_create(&d->reader, 0, reader, d)) { close(fd); d->fd = -1; d->streaming = 0; return -ENOMEM; }
    d->reader_on = 1;
    return 0;
}
static void send_controls(struct camera3 *d) {
    cam_request q = request_of(d, 4, d->hostw, d->hosth);
    int fd = cam_connect2(&q);
    if (fd < 0) return;
    unsigned char ack[16]; cam_io(fd, ack, 16, 0, 1000); close(fd);
}
static void *af_worker(void *arg) {
    struct camera3 *d = arg;
    cam_request q = request_of(d, 5, d->hostw, d->hosth);
    int ok = 1, fd = cam_connect2(&q);
    if (fd >= 0) {
        unsigned char ack[16];
        if (!cam_io(fd, ack, 16, 0, 6000) && !memcmp(ack, "ACK2", 4)) ok = (int)cam_le32(ack + 4) > 0;
        close(fd);
    }
    d->af_state = ok ? 4 : 5;       /* FOCUSED_LOCKED / NOT_FOCUSED_LOCKED */
    return 0;
}
/* one picture of the size the BLOB stream has, as a real Camera2 JPEG ("JPG2": the EXIF orientation is in it) */
static int take_still(struct camera3 *d, int pw, int ph, unsigned char **jpeg, unsigned *len) {
    cam_request q = request_of(d, 2, d->hostw, d->hosth);
    q.pic_width = (unsigned)pw; q.pic_height = (unsigned)ph;
    int fd = cam_connect2(&q);
    if (fd < 0) return fd;
    unsigned char h[24]; int r = cam_io(fd, h, 16, 0, 15000);
    if (!r && !memcmp(h, "ERR1", 4)) r = (int)cam_le32(h + 4);
    if (!r && memcmp(h, "JPG2", 4)) r = -EPROTO;
    if (!r) r = cam_io(fd, h + 16, 8, 0, 15000);
    unsigned size = !r ? cam_le32(h + 4) : 0;
    if (!r && (size < 2 || size > CAM_MAX_JPEG)) r = -EPROTO;
    unsigned char *buf = 0;
    if (!r) { buf = malloc(size); if (!buf) r = -ENOMEM; }
    if (!r) r = cam_io(fd, buf, size, 0, 30000);
    close(fd);
    if (r) { free(buf); return r; }
    *jpeg = buf; *len = size;
    return 0;
}

/* ---- frames into the application's buffers ---- */
static void crop_for(int sw, int sh, int dw, int dh, int *x0, int *y0, int *cw, int *ch) {
    int w = sw, h = sh;
    if ((long)sw * dh > (long)sh * dw) w = (int)((long)sh * dw / dh); else h = (int)((long)sw * dh / dw);
    w &= ~1; h &= ~1;
    if (w < 2) w = 2;
    if (h < 2) h = 2;
    *cw = w; *ch = h; *x0 = ((sw - w) / 2) & ~1; *y0 = ((sh - h) / 2) & ~1;
}
/* NV21 of any size into NV21 [dw]x[dh] (what the application's buffer holds as one block): centred crop to its shape, nearest point */
static void put_nv21(unsigned char *dst, int dw, int dh, const unsigned char *src, int sw, int sh) {
    if (dw == sw && dh == sh) { memcpy(dst, src, (size_t)dw * dh * 3 / 2); return; }
    int x0, y0, cw, ch; crop_for(sw, sh, dw, dh, &x0, &y0, &cw, &ch);
    for (int y = 0; y < dh; y++) {
        const unsigned char *row = src + (size_t)(y0 + (int)((long)y * ch / dh)) * sw + x0;
        unsigned char *o = dst + (size_t)y * dw;
        for (int x = 0; x < dw; x++) o[x] = row[(int)((long)x * cw / dw)];
    }
    const unsigned char *suv = src + (size_t)sw * sh;
    unsigned char *duv = dst + (size_t)dw * dh;
    for (int y = 0; y < dh / 2; y++) {
        const unsigned char *row = suv + (size_t)((y0 + (int)((long)(y * 2) * ch / dh)) / 2) * sw + x0;
        unsigned char *o = duv + (size_t)y * dw;
        for (int x = 0; x < dw / 2; x++) { int sx = ((int)((long)(x * 2) * cw / dw) / 2) * 2; o[2 * x] = row[sx]; o[2 * x + 1] = row[sx + 1]; }
    }
}
static unsigned char clamp8(int v) { return v < 0 ? 0 : v > 255 ? 255 : (unsigned char)v; }
/* NV21 of any size into RGBA_8888 [dw]x[dh] (rows of dw pixels: widths are multiples of 16, the engine's gralloc has no padding then) */
static void put_rgba(unsigned char *dst, int dw, int dh, const unsigned char *src, int sw, int sh) {
    int x0, y0, cw, ch; crop_for(sw, sh, dw, dh, &x0, &y0, &cw, &ch);
    int *xmap = malloc(sizeof(int) * (size_t)dw);
    if (!xmap) return;
    for (int x = 0; x < dw; x++) xmap[x] = x0 + (int)((long)x * cw / dw);
    for (int y = 0; y < dh; y++) {
        int sy = y0 + (int)((long)y * ch / dh);
        const unsigned char *luma = src + (size_t)sy * sw, *chroma = src + (size_t)sw * sh + (size_t)(sy / 2) * sw;
        unsigned char *o = dst + (size_t)y * dw * 4;
        for (int x = 0; x < dw; x++, o += 4) {
            int sx = xmap[x];
            int yy = luma[sx] - 16; if (yy < 0) yy = 0;
            int v = chroma[sx & ~1] - 128, u = chroma[(sx & ~1) + 1] - 128;
            o[0] = clamp8((298 * yy + 409 * v + 128) >> 8);
            o[1] = clamp8((298 * yy - 100 * u - 208 * v + 128) >> 8);
            o[2] = clamp8((298 * yy + 516 * u + 128) >> 8);
            o[3] = 255;
        }
    }
    free(xmap);
}

/* ---- requests ---- */
static void *result_metadata(struct camera3 *d, uint64_t ts) {
    const void *s = d->last ? d->last : d->templates[1];
    void *m = md_alloc((s ? md_entries(s) : 0) + 24, (s ? md_data(s) : 0) + 160 + 4 * LSM_W * LSM_H * 4 + 512);
    if (!m) return 0;
    if (s) md_append(m, s);
    static const uint8_t converged = 2, zero = 0, depth = 1;
    static const int64_t skew = 0;
    struct hostcam *c = cam_of(d);
    int64_t t = (int64_t)ts;
    uint8_t af = (uint8_t)d->af_state, flash = c->flash ? 2 : 0;
    md_add(m, SENSOR_TIMESTAMP, &t, 1);
    md_add(m, REQUEST_PIPELINE_DEPTH, &depth, 1);
    md_add(m, CONTROL_AE_STATE, &converged, 1);
    md_add(m, CONTROL_AF_STATE, &af, 1);
    md_add(m, CONTROL_AWB_STATE, &converged, 1);
    md_add(m, FLASH_STATE, &flash, 1);
    md_add(m, LENS_STATE, &zero, 1);
    md_add(m, STATISTICS_SCENE_FLICKER, &zero, 1);
    md_add(m, SENSOR_ROLLING_SHUTTER_SKEW, &skew, 1);

    /* AEmulator Plus, 2026-12-07: what Google Camera needs in every result and a LIMITED HAL used to leave out. Without it the
     * app logged "Missing expected metadata value ... lensShadingCorrectionMap" ("Frame rejected") and "Error binning frame"
     * (NullPointerException on every frame), so no preview frame ever reached its viewfinder, which stayed black. A key the
     * request already carries (manual sensor) is left as the request has it. */
    struct ro_entry e;
    long long fns = d->hostw > 0 && d->hosth > 0 ? frame_ns(c, (struct sz){ d->hostw, d->hosth }) : 33333333ll;
    if (md_find(m, SENSOR_FRAME_DURATION, &e)) { int64_t v = (int64_t)fns; md_add(m, SENSOR_FRAME_DURATION, &v, 1); }
    if (md_find(m, SENSOR_EXPOSURE_TIME, &e)) {
        int64_t v = (int64_t)(fns / 2);
        if (v < 1000000) v = 1000000; else if (v > 33333333) v = 33333333;      /* inside SENSOR_INFO_EXPOSURE_TIME_RANGE */
        md_add(m, SENSOR_EXPOSURE_TIME, &v, 1);
    }
    if (md_find(m, SENSOR_SENSITIVITY, &e)) { int32_t v = c->iso_lo > 0 ? c->iso_lo : 100; md_add(m, SENSOR_SENSITIVITY, &v, 1); }
    if (md_find(m, LENS_FOCUS_RANGE, &e)) { float r[2] = { 0.0f, 0.0f }; md_add(m, LENS_FOCUS_RANGE, r, 2); }
    /* no stabiliser: one centred sample, so the OIS arrays are never null */
    if (md_find(m, STATISTICS_OIS_TIMESTAMPS, &e)) {
        float zero = 0.0f;
        md_add(m, STATISTICS_OIS_TIMESTAMPS, &t, 1);
        md_add(m, STATISTICS_OIS_X_SHIFTS, &zero, 1);
        md_add(m, STATISTICS_OIS_Y_SHIFTS, &zero, 1);
    }
    /* the lens shading map, when the request asked for it (mode ON): no vignetting, gain 1.0. The map size goes along: the
     * framework reads it from the result when it builds CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP. */
    if (!md_find(m, STATISTICS_LENS_SHADING_MAP_MODE, &e) && e.count >= 1 && ((const uint8_t *)e.data)[0] == 1) {
        static const int32_t size[2] = { LSM_W, LSM_H };
        float map[4 * LSM_W * LSM_H];
        for (int i = 0; i < 4 * LSM_W * LSM_H; i++) map[i] = 1.0f;
        if (md_find(m, LENS_INFO_SHADING_MAP_SIZE, &e)) md_add(m, LENS_INFO_SHADING_MAP_SIZE, size, 2);
        md_add(m, STATISTICS_LENS_SHADING_MAP, map, 4 * LSM_W * LSM_H);
    }
    return m;
}
/* what the settings of a request ask of the camera, on top of what it had */
static void read_controls(struct camera3 *d, const void *settings, struct ctl *c, int *af_trigger) {
    struct ro_entry e;
    struct hostcam *h = cam_of(d);
    *af_trigger = 0;
    if (!settings) return;
    if (!md_find(settings, CONTROL_AE_TARGET_FPS_RANGE, &e) && e.count >= 2) {
        int lo = ((const int32_t *)e.data)[0], hi = ((const int32_t *)e.data)[1];
        for (int i = 0; i < h->nfps; i++) if (h->fps[i][0] == lo && h->fps[i][1] == hi) { c->fps_lo = lo * 1000; c->fps_hi = hi * 1000; }
    }
    if (!md_find(settings, SCALER_CROP_REGION, &e) && e.count >= 4) {
        int cw = ((const int32_t *)e.data)[2];
        if (cw > 0 && h->array.w > 0) { long z = (long)h->array.w * 100 / cw; c->zoom = z < 100 ? 100 : z > h->zoom_max ? h->zoom_max : (int)z; }
    }
    if (!md_find(settings, CONTROL_ZOOM_RATIO, &e) && e.count >= 1) {       /* Android 11: the ratio, not a crop (advertised in CONTROL_ZOOM_RATIO_RANGE) */
        float z = ((const float *)e.data)[0];
        if (z >= 1.0f) { long p = (long)(z * 100.0f + 0.5f); c->zoom = p < 100 ? 100 : p > h->zoom_max ? h->zoom_max : (int)p; }
    }
    int ae = 1, fm = 0;
    if (!md_find(settings, CONTROL_AE_MODE, &e) && e.count >= 1) ae = ((const uint8_t *)e.data)[0];
    if (!md_find(settings, FLASH_MODE, &e) && e.count >= 1) fm = ((const uint8_t *)e.data)[0];
    c->flash = !h->flash ? 0 : fm == 2 ? 3 : ae == 3 ? 1 : ae == 4 ? 2 : 0;
    if (!md_find(settings, CONTROL_AF_MODE, &e) && e.count >= 1) {
        int m = ((const uint8_t *)e.data)[0];
        c->focus = m == 1 && h->af_auto ? 1 : m == 4 && h->af_pic ? 2 : m == 3 && h->af_vid ? 3 : m == 2 && h->af_macro ? 4 : m == 5 && h->af_edof ? 5 : m == 0 && h->af_inf ? 6 : 0;
    }
    if (!md_find(settings, CONTROL_AE_EXPOSURE_COMPENSATION, &e) && e.count >= 1) {
        int v = ((const int32_t *)e.data)[0]; c->ev = v < h->ev_min ? h->ev_min : v > h->ev_max ? h->ev_max : v;
    }
    if (!md_find(settings, JPEG_ORIENTATION, &e) && e.count >= 1) {
        int v = ((const int32_t *)e.data)[0]; v = ((v % 360) + 360) % 360; c->rotation = v - v % 90;
    }
    if (!md_find(settings, JPEG_QUALITY, &e) && e.count >= 1) { int v = ((const uint8_t *)e.data)[0]; c->quality = v < 1 ? 1 : v > 100 ? 100 : v; }
    if (!md_find(settings, CONTROL_AF_TRIGGER, &e) && e.count >= 1) *af_trigger = ((const uint8_t *)e.data)[0];
}
/* the size the framework allocated a BLOB buffer for: JPEG_MAX_SIZE scaled by the picture's share of the biggest one */
static unsigned blob_capacity(struct camera3 *d, int w, int h) {
    struct hostcam *c = cam_of(d);
    unsigned long big = (unsigned long)c->array.w * c->array.h, px = (unsigned long)w * h;
    if (!big) return 0;
    return (unsigned)((double)(c->jpeg_max - 8) * ((double)px / (double)big)) + 8;
}

static void answer(struct camera3 *d, struct request *r) {
    const struct gralloc_module *g = gralloc();
    int blob = 0, picw = 0, pich = 0;
    for (int i = 0; i < r->nbuf; i++) if (r->bufs[i].stream->format == FORMAT_BLOB) { blob = 1; picw = (int)r->bufs[i].stream->width; pich = (int)r->bufs[i].stream->height; }
    if (r->settings) { if (d->last) md_free(d->last); d->last = r->settings; r->settings = 0; }

    /* the controls of this request: a new frame rate needs a new stream, the others go to the running one */
    struct ctl want = d->ctl; int trigger = 0;
    read_controls(d, d->last, &want, &trigger);
    int restart = want.fps_lo != d->ctl.fps_lo || want.fps_hi != d->ctl.fps_hi;
    int changed = want.zoom != d->ctl.zoom || want.flash != d->ctl.flash || want.focus != d->ctl.focus || want.ev != d->ctl.ev;
    d->ctl = want;
    if (restart && d->hostw) start_stream(d, d->hostw, d->hosth);
    else if (changed && d->fd >= 0) send_controls(d);
    if (trigger == 1 && cam_of(d)->af_auto && d->fd >= 0) {
        if (d->af_on) { pthread_join(d->af, 0); d->af_on = 0; }
        d->af_state = 3;        /* ACTIVE_SCAN */
        if (!pthread_create(&d->af, 0, af_worker, d)) d->af_on = 1; else d->af_state = 4;
    } else if (trigger == 2) d->af_state = 0;
    else if (!trigger && d->af_state != 3 && d->af_state != 4 && d->af_state != 5)
        d->af_state = (d->ctl.focus == 2 || d->ctl.focus == 3) ? 2 : 0;     /* continuous: PASSIVE_FOCUSED */

    unsigned fseq = d->frame_seq;
    unsigned char *jpeg = 0; unsigned jlen = 0; int jok = 0;
    if (blob) jok = take_still(d, picw, pich, &jpeg, &jlen) == 0;
    /* a third of a second at most for the next frame (nothing comes while the phone's camera permission is being asked) */
    for (int i = 0; i < 300 && d->running && d->frame_seq == fseq && d->fd >= 0; i++) usleep(1000);

    uint64_t ts = now_ns();
    struct notify_msg n;
    memset(&n, 0, sizeof(n));
    n.type = 2;     /* CAMERA3_MSG_SHUTTER */
    n.m.shutter.frame = r->frame;
    n.m.shutter.timestamp = ts;
    d->cb->notify(d->cb, &n);

    pthread_mutex_lock(&d->lock);
    for (int i = 0; i < r->nbuf; i++) {
        struct stream_buffer *b = &r->bufs[i];
        struct stream *s = b->stream;
        if (b->acquire_fence >= 0) close(b->acquire_fence);
        b->acquire_fence = -1; b->release_fence = -1;
        b->status = 1;      /* CAMERA3_BUFFER_STATUS_ERROR until filled */
        void *va = 0;
        if (!g || !b->buffer) continue;
        if (s->format == FORMAT_BLOB) {
            unsigned cap = blob_capacity(d, (int)s->width, (int)s->height);
            if (!jok || !jpeg || cap < jlen + 8) continue;
            if (g->lock(g, *b->buffer, USAGE_SW_WRITE_OFTEN, 0, 0, (int)cap, 1, &va) != 0 || !va) continue;
            memcpy(va, jpeg, jlen);
            /* at the very end of the buffer: camera3_jpeg_blob { uint16 id = 0xff, uint32 size } */
            struct { uint16_t id; uint32_t size; } __attribute__((packed)) tail = { 0x00ff, jlen };
            memcpy((char *)va + cap - sizeof(tail), &tail, sizeof(tail));
            b->status = 0;
            g->unlock(g, *b->buffer);
            continue;
        }
        if (g->lock(g, *b->buffer, USAGE_SW_WRITE_OFTEN, 0, 0, (int)s->width, (int)s->height, &va) != 0 || !va) continue;
        if (d->frame) {
            if (s->format == FORMAT_YCBCR_420_888) put_nv21(va, (int)s->width, (int)s->height, d->frame, d->fw, d->fh);
            else put_rgba(va, (int)s->width, (int)s->height, d->frame, d->fw, d->fh);
        } else if (s->format == FORMAT_YCBCR_420_888) {
            size_t len = (size_t)s->width * s->height;       /* no frame yet: black */
            memset(va, 16, len); memset((char *)va + len, 128, len / 2);
        } else memset(va, 0, (size_t)s->width * s->height * 4);
        b->status = 0;
        g->unlock(g, *b->buffer);
    }
    pthread_mutex_unlock(&d->lock);
    free(jpeg);

    void *meta = result_metadata(d, ts);
    struct capture_result res = { r->frame, meta, (uint32_t)r->nbuf, r->bufs, 0, 1 };
    d->cb->result(d->cb, &res);
    if (meta) md_free(meta);
}

static void *worker(void *arg) {
    struct camera3 *d = arg;
    while (d->running) {
        if (d->head == d->tail) { usleep(1000); continue; }
        struct request *r = &d->queue[d->head % QUEUE];
        answer(d, r);
        d->head++;
    }
    return 0;
}

static int d_initialize(struct camera3 *d, const struct callback_ops *cb) { d->cb = cb; return 0; }

static int d_configure(struct camera3 *d, struct stream_config *c) {
    if (!c || !c->num) return -22;
    struct hostcam *h = cam_of(d);
    for (int i = 0; i < 500 && d->head != d->tail; i++) usleep(2000);
    int best_w = 0, best_h = 0, pw = 0, ph = 0;
    for (uint32_t i = 0; i < c->num; i++) {
        struct stream *s = c->streams[i];
        if (!s || s->type != 0 /* CAMERA3_STREAM_OUTPUT */) return -22;
        if (s->format == FORMAT_IMPLEMENTATION_DEFINED) s->format = FORMAT_RGBA_8888;
        if (s->format != FORMAT_RGBA_8888 && s->format != FORMAT_YCBCR_420_888 && s->format != FORMAT_BLOB) return -22;
        int known = 0;
        if (s->format == FORMAT_BLOB) {
            for (int k = 0; k < h->njpg; k++) if ((uint32_t)h->jpg[k].w == s->width && (uint32_t)h->jpg[k].h == s->height) known = 1;
            if ((long)s->width * s->height > (long)pw * ph) { pw = (int)s->width; ph = (int)s->height; }
        } else {
            for (int k = 0; k < h->nyuv; k++) if ((uint32_t)h->yuv[k].w == s->width && (uint32_t)h->yuv[k].h == s->height) known = 1;
            if ((long)s->width * s->height > (long)best_w * best_h) { best_w = (int)s->width; best_h = (int)s->height; }
        }
        if (!known) return -22;
        s->usage |= USAGE_SW_WRITE_OFTEN;
        s->max_buffers = 4;
    }
    if (!best_w) {      /* only a picture: a small preview stream keeps the host's session light */
        best_w = h->yuv[h->nyuv - 1].w; best_h = h->yuv[h->nyuv - 1].h;
    }
    /* a session with no picture stream is configured with the smallest still the host offers: the bridge reconfigures when one is asked for */
    if (!pw) { pw = h->jpg[h->njpg - 1].w; ph = h->jpg[h->njpg - 1].h; }
    int same = d->fd >= 0 && d->hostw == best_w && d->hosth == best_h && d->picw == pw && d->pich == ph;
    d->picw = pw; d->pich = ph;
    if (!same) { int e = start_stream(d, best_w, best_h); if (e) return e; }
    return 0;
}

static const void *d_template(struct camera3 *d, int type) {
    if (type < 1 || type > 6) return 0;
    if (!d->templates[type]) {
        struct hostcam *h = cam_of(d);
        unsigned n = COUNT(TEMPLATE);
        if (!md_ready()) return 0;
        unsigned long data = 0;
        for (unsigned i = 0; i < n; i++) data += (unsigned long)TEMPLATE[i].count * 8 + 8;
        void *m = md_alloc(n + 8, data + 256);
        if (!m) return 0;
        for (unsigned i = 0; i < n; i++) md_add(m, TEMPLATE[i].tag, TEMPLATE[i].data, TEMPLATE[i].count);
        uint8_t intent = (uint8_t)type;     /* CONTROL_CAPTURE_INTENT values are the template numbers */
        md_add(m, CONTROL_CAPTURE_INTENT, &intent, 1);
        /* the steady rate nearest 30 fps, else the range with the highest top at most 30 */
        int lo = h->fps[0][0], hi = h->fps[0][1], found = 0;
        for (int i = 0; i < h->nfps; i++) if (h->fps[i][0] == h->fps[i][1] && h->fps[i][1] <= 30 && (!found || h->fps[i][1] > hi)) { lo = h->fps[i][0]; hi = h->fps[i][1]; found = 1; }
        for (int i = 0; !found && i < h->nfps; i++) if (h->fps[i][1] <= 30 && (h->fps[i][1] > hi || (h->fps[i][1] == hi && h->fps[i][0] > lo) || (h->fps[0][1] > 30 && i == 0))) { lo = h->fps[i][0]; hi = h->fps[i][1]; }
        int32_t range[2] = { lo, hi }, crop[4] = { 0, 0, h->array.w, h->array.h };
        md_add(m, CONTROL_AE_TARGET_FPS_RANGE, range, 2);
        md_add(m, SCALER_CROP_REGION, crop, 4);
        uint8_t afmode = (type == 3 || type == 4) && h->af_vid ? 3 : h->af_pic ? 4 : 0;     /* record: continuous video; else continuous picture */
        md_add(m, CONTROL_AF_MODE, &afmode, 1);
        d->templates[type] = m;
    }
    return d->templates[type];
}

static int d_request(struct camera3 *d, struct capture_request *q) {
    if (!q || !q->num_out || q->num_out > MAX_BUFS || q->input) return -22;
    if (!q->settings && !d->last && !d_template(d, 1)) return -22;
    for (int i = 0; i < 2000 && d->tail - d->head >= QUEUE - 1; i++) usleep(2000);
    if (d->tail - d->head >= QUEUE - 1) return -19;
    struct request *r = &d->queue[d->tail % QUEUE];
    r->frame = q->frame;
    r->nbuf = (int)q->num_out;
    for (int i = 0; i < r->nbuf; i++) r->bufs[i] = q->out[i];
    r->settings = 0;
    if (q->settings) {
        r->settings = md_alloc(md_entries(q->settings) + 2, md_data(q->settings) + 16);
        if (r->settings) md_append(r->settings, q->settings);
    }
    d->tail++;
    return 0;
}

static void d_dump(struct camera3 *d, int fd) { (void)d; (void)fd; }
static int d_flush(struct camera3 *d) {
    for (int i = 0; i < 1000 && d->head != d->tail; i++) usleep(2000);
    return 0;
}

static struct camera3_ops ops = {
    .initialize = d_initialize, .configure_streams = d_configure, .default_settings = d_template,
    .process_capture_request = d_request, .dump = d_dump, .flush = d_flush,
};

static int dev_close(struct hw_device *h) {
    struct camera3 *d = (struct camera3 *)h;
    d->running = 0;
    if (d->worker_on) pthread_join(d->worker, 0);
    if (d->af_on) pthread_join(d->af, 0);
    stop_stream(d);
    for (unsigned i = d->head; i != d->tail; i++) if (d->queue[i % QUEUE].settings) md_free(d->queue[i % QUEUE].settings);
    for (int i = 0; i < 7; i++) if (d->templates[i]) md_free(d->templates[i]);
    if (d->last) md_free(d->last);
    pthread_mutex_destroy(&d->lock);
    free(d);
    return 0;
}

static int cam_open(const struct hw_module *m, const char *id, struct hw_device **out) {
    int n = (id && id[0] >= '0' && id[0] <= '9') ? id[0] - '0' : 0;
    if (n > 1 || (id && id[1])) return -22;
    if (n >= count_cameras()) return -19;
    if (!md_ready()) return -19;
    struct camera3 *d = calloc(1, sizeof(*d));
    if (!d) return -12;
    d->common.tag = HARDWARE_DEVICE_TAG;
    d->common.version = CAM_HAL3_VERSION;      /* CAMERA_DEVICE_API_VERSION_3_x */
    d->common.module = (struct hw_module *)m;
    d->common.close = dev_close;
    d->ops = &ops;
    d->id = n; d->fd = -1; d->running = 1;
    pthread_mutex_init(&d->lock, 0);
    struct hostcam *h = &g_cam[n];
    /* the host's defaults: its own rate nearest 30 fps, no zoom, no flash, its focus mode, quality 90 */
    d->ctl.fps_lo = 15000; d->ctl.fps_hi = 30000;
    for (int i = 0; i < h->nfps; i++) if (h->fps[i][0] == h->fps[i][1] && h->fps[i][1] <= 30) { d->ctl.fps_lo = h->fps[i][0] * 1000; d->ctl.fps_hi = h->fps[i][1] * 1000; }
    d->ctl.zoom = 100; d->ctl.focus = h->af_pic ? 2 : h->af_auto ? 1 : 0; d->ctl.quality = 90;
    d->af_state = 0;
    if (pthread_create(&d->worker, 0, worker, d) != 0) { pthread_mutex_destroy(&d->lock); free(d); return -12; }
    d->worker_on = 1;
    *out = &d->common;
    return 0;
}

static int cam_info(int id, struct camera_info *info) {
    if (id < 0 || id >= count_cameras()) return -22;
    info->facing = g_cam[id].facing;        /* 0 back, 1 front */
    info->orientation = g_cam[id].orientation;
    info->device_version = CAM_HAL3_VERSION;
    info->static_characteristics = static_info(id);
    if (!info->static_characteristics) return -19;
    info->resource_cost = 50;               /* half of the total each: see camera_hal.c */
    info->conflicting_devices = 0;
    info->conflicting_devices_length = 0;
    return 0;
}
static int mod_set_callbacks(const void *cb) { (void)cb; return 0; }
static int mod_set_torch(const char *id, int on) { (void)id; (void)on; return -38; }   /* ENOSYS: the torch is the flash mode of a request */

static struct hw_module_methods methods = { cam_open };

#ifdef CAM_VENDOR_TAGS
/* A vendor camera app sets its vendor's request keys without asking whether they exist, and a key the HAL does not
 * name is an exception there: the tags are declared (kernel's own table), nothing is done with them */
#include CAM_VENDOR_TAGS
#define NVTAGS ((int)(sizeof g_vtags / sizeof g_vtags[0]))
#define VTAG0 0x80000000u
struct vendor_tag_ops {
    int (*get_tag_count)(const struct vendor_tag_ops *o);
    void (*get_all_tags)(const struct vendor_tag_ops *o, uint32_t *tags);
    const char *(*get_section_name)(const struct vendor_tag_ops *o, uint32_t tag);
    const char *(*get_tag_name)(const struct vendor_tag_ops *o, uint32_t tag);
    int (*get_tag_type)(const struct vendor_tag_ops *o, uint32_t tag);
    void *reserved[8];
};
static int vt_count(const struct vendor_tag_ops *o) { (void)o; return NVTAGS; }
static void vt_all(const struct vendor_tag_ops *o, uint32_t *tags) { (void)o; for (int i = 0; i < NVTAGS; i++) tags[i] = VTAG0 + (uint32_t)i; }
static const char *vt_section(const struct vendor_tag_ops *o, uint32_t tag) { (void)o; return tag - VTAG0 < (uint32_t)NVTAGS ? g_vtags[tag - VTAG0].section : 0; }
static const char *vt_name(const struct vendor_tag_ops *o, uint32_t tag) { (void)o; return tag - VTAG0 < (uint32_t)NVTAGS ? g_vtags[tag - VTAG0].name : 0; }
static int vt_type(const struct vendor_tag_ops *o, uint32_t tag) { (void)o; return tag - VTAG0 < (uint32_t)NVTAGS ? g_vtags[tag - VTAG0].type : -1; }
static int same(const char *a, const char *b) { while (*a && *a == *b) a++, b++; return *a == *b; }
static uint32_t vendor_tag(const char *section, const char *name) {
    for (int i = 0; i < NVTAGS; i++) if (same(g_vtags[i].section, section) && same(g_vtags[i].name, name)) return VTAG0 + (uint32_t)i;
    return 0;
}
static void mod_vendor_tag_ops(struct vendor_tag_ops *o) {
    o->get_tag_count = vt_count; o->get_all_tags = vt_all; o->get_section_name = vt_section;
    o->get_tag_name = vt_name; o->get_tag_type = vt_type;
}
#else
static uint32_t vendor_tag(const char *section, const char *name) { (void)section; (void)name; return 0; }
#endif
EXPORT struct camera_module HMI = {
    .common = {
        .tag = HARDWARE_MODULE_TAG,
        .module_api_version = 0x0204,   /* CAMERA_MODULE_API_VERSION_2_4 */
        .hal_api_version = 0,
        .id = "camera",
        .name = "AEmulator host camera (HAL 3)",
        .author = "AEmulator Plus",
        .methods = &methods,
    },
    .get_number_of_cameras = count_cameras,
    .get_camera_info = cam_info,
    .set_callbacks = (void *)mod_set_callbacks,
    .set_torch_mode = (void *)mod_set_torch,
#ifdef CAM_VENDOR_TAGS
    .get_vendor_tag_ops = (void *)mod_vendor_tag_ops,
#endif
};
