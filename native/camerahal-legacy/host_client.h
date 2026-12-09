#ifndef AEMU_HOST_CLIENT_H
#define AEMU_HOST_CLIENT_H
#ifdef __cplusplus
extern "C" {
#endif
/* what the guest has chosen, as the host needs it for a request */
struct hc_state { int id, pw, ph, picw, pich, fps_lo, fps_hi, zoom, flash, focus, ev, rotation, quality; };
int hc_info(int info[2][2]);            /* cameras: [facing, orientation] each; count */
char *hc_params(int id);                /* malloc'ed parameter string or 0 */
int hc_stream(const struct hc_state *s);                                    /* fd or -errno */
int hc_frame(int fd, unsigned char *buf, int w, int h);                     /* 0 or -errno */
void hc_controls(const struct hc_state *s);
int hc_focus(const struct hc_state *s);                                     /* 1 focused */
int hc_still(const struct hc_state *s, unsigned char **jpeg, unsigned *len);
void hc_close(int fd);
#ifdef __cplusplus
}
#endif
#endif
