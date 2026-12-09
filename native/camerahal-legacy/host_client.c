/* AEmulator Plus, 2026-12-05. The CAM2 client of the legacy (Android 2.3) camera library, plain C so the C++ side stays
 * free of the protocol: info, parameter string, preview stream, controls, autofocus, stills. See ../camerahal/README.md. */
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include "../camerahal/transport.h"
#include "host_client.h"

int hc_info(int info[2][2]) {
    int fd = cam_connect(0, 0, 0), n = 0;
    if (fd < 0) return 0;
    unsigned char p[24];
    if (!cam_io(fd, p, 8, 0, 1000) && !memcmp(p, "INF1", 4)) {
        n = (int)cam_le32(p + 4);
        if (n < 0 || n > 2 || cam_io(fd, p + 8, (unsigned)n * 8, 0, 1000)) n = 0;
        for (int i = 0; i < n; i++) { info[i][0] = (int)cam_le32(p + 8 + i * 8); info[i][1] = (int)cam_le32(p + 12 + i * 8); }
    }
    close(fd);
    return n;
}
char *hc_params(int id) {
    cam_request r = { .op = 3, .camera = (unsigned)id, .quality = 90, .width = CAM_WIDTH, .height = CAM_HEIGHT, .pic_width = CAM_WIDTH,
        .pic_height = CAM_HEIGHT, .fps_lo = 15000, .fps_hi = 30000, .zoom = 100 };
    int fd = cam_connect2(&r);
    if (fd < 0) return 0;
    unsigned char h[8]; char *text = 0;
    if (!cam_io(fd, h, 8, 0, 1500) && !memcmp(h, "PRM2", 4)) {
        unsigned n = cam_le32(h + 4);
        if (n >= 8 && n <= CAM_MAX_PARAMS && (text = malloc(n + 1))) { if (cam_io(fd, text, n, 0, 1500)) { free(text); text = 0; } else text[n] = 0; }
    }
    close(fd);
    return text;
}
static cam_request make(const struct hc_state *s, unsigned op) {
    cam_request q = { .op = op, .camera = (unsigned)s->id, .quality = (unsigned)s->quality, .width = (unsigned)s->pw, .height = (unsigned)s->ph,
        .pic_width = (unsigned)s->picw, .pic_height = (unsigned)s->pich, .fps_lo = (unsigned)s->fps_lo, .fps_hi = (unsigned)s->fps_hi,
        .zoom = (unsigned)s->zoom, .flash = (unsigned)s->flash, .focus = (unsigned)s->focus, .ev = s->ev, .rotation = (unsigned)s->rotation };
    return q;
}
int hc_stream(const struct hc_state *s) { cam_request q = make(s, 1); return cam_connect2(&q); }
int hc_frame(int fd, unsigned char *buf, int w, int h) {
    unsigned bytes = (unsigned)w * h * 3 / 2; unsigned char hd[24];
    int r = cam_io(fd, hd, 16, 0, 5000);
    if (!r && !memcmp(hd, "ERR1", 4)) r = (int)cam_le32(hd + 4);
    if (!r && memcmp(hd, "FRM2", 4)) r = -EPROTO;
    if (!r) r = cam_io(fd, hd + 16, 8, 0, 2000);
    if (!r && (cam_le32(hd + 4) != bytes || cam_le32(hd + 8) != (unsigned)w || cam_le32(hd + 12) != (unsigned)h)) r = -EPROTO;
    if (!r) r = cam_io(fd, buf, bytes, 0, 2000);
    return r;
}
void hc_controls(const struct hc_state *s) {
    cam_request q = make(s, 4); int fd = cam_connect2(&q);
    if (fd < 0) return;
    unsigned char ack[16]; cam_io(fd, ack, 16, 0, 1000); close(fd);
}
int hc_focus(const struct hc_state *s) {
    cam_request q = make(s, 5); int fd = cam_connect2(&q), ok = 1;
    if (fd < 0) return 1;
    unsigned char ack[16];
    if (!cam_io(fd, ack, 16, 0, 6000) && !memcmp(ack, "ACK2", 4)) ok = (int)cam_le32(ack + 4) > 0;
    close(fd); return ok;
}
int hc_still(const struct hc_state *s, unsigned char **jpeg, unsigned *len) {
    cam_request q = make(s, 2); int fd = cam_connect2(&q);
    if (fd < 0) return fd;
    unsigned char h[24]; unsigned char *buf = 0;
    int r = cam_io(fd, h, 16, 0, 15000);
    if (!r && !memcmp(h, "ERR1", 4)) r = (int)cam_le32(h + 4);
    if (!r && memcmp(h, "JPG2", 4)) r = -EPROTO;
    if (!r) r = cam_io(fd, h + 16, 8, 0, 15000);
    unsigned size = !r ? cam_le32(h + 4) : 0;
    if (!r && (size < 2 || size > CAM_MAX_JPEG)) r = -EPROTO;
    if (!r) { buf = malloc(size); if (!buf) r = -ENOMEM; }
    if (!r) r = cam_io(fd, buf, size, 0, 30000);
    close(fd);
    if (r) { free(buf); return r; }
    *jpeg = buf; *len = size; return 0;
}
void hc_close(int fd) { if (fd >= 0) { shutdown(fd, SHUT_RDWR); close(fd); } }
