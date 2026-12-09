/*
 * How Unity (GLES 3) fills its dynamic geometry, end to end: guest.c -> socket -> host.c on llvmpipe.
 *   sh run-unity.sh
 * Unity maps a chunk of its vertex buffer and a chunk of its index buffer through the same target
 * (GL_COPY_WRITE_BUFFER), both at once, writes them, then unmaps the two:
 *   bind(VB) map  bind(IB) map  ...write...  bind(VB) unmap  bind(IB) unmap  draw
 * A mapping belongs to the buffer, not to the target. When the driver kept one mapping per target, the index buffer's
 * map failed and its indices never reached the host: every UI image, text run and full-screen blit of Pokemon TCG Live
 * drew with stale or zero indices. The pixels that come back through eglSwapBuffers are checked.
 */
#include <stdarg.h>
#include <stdio.h>
#include <time.h>
#include "../../guest.c"

int __android_log_print(int prio, const char *tag, const char *fmt, ...) {
    (void)prio; char line[512];
    va_list ap; va_start(ap, fmt); vsnprintf(line, sizeof line, fmt, ap); va_end(ap);
    if (getenv("GL_VERBOSE") || strstr(line, "host")) fprintf(stderr, "  [%s] %s\n", tag, line);
    return 0;
}
int __system_property_get(const char *name, char *value) { (void)name; value[0] = 0; return 0; }

static int bad, checks;
#define CHECK(c) do { checks++; if (!(c)) { printf("FAIL line %d: %s\n", __LINE__, #c); bad++; } } while (0)
enum { W = 160, H = 120 };
static uint8_t *g_mem;
static struct ANativeWindowBuffer g_buf;
static struct ANativeWindow g_win;
static void inc(struct native_base *b) { (void)b; }
static void dec(struct native_base *b) { (void)b; }
static int fw_dequeue(struct ANativeWindow *w, struct ANativeWindowBuffer **b, int *fence) { (void)w; *b = &g_buf; *fence = -1; return 0; }
static int fw_queue(struct ANativeWindow *w, struct ANativeWindowBuffer *b, int fence) { (void)w; (void)b; (void)fence; return 0; }
static int fw_query(const struct ANativeWindow *w, int what, int *v) { (void)w; *v = what == 0 ? W : H; return 0; }
static int fw_perform(struct ANativeWindow *w, int op, ...) { (void)w; (void)op; return 0; }
static int fw_cancel(struct ANativeWindow *w, struct ANativeWindowBuffer *b, int fence) { (void)w; (void)b; (void)fence; return 0; }
static int fw_interval(struct ANativeWindow *w, int i) { (void)w; (void)i; return 0; }

static int is(const char *what, int x, int y, int r, int g, int b) {
    const uint8_t *p = g_mem + ((size_t)y * W + x) * 4;
    if (abs(p[0] - r) <= 2 && abs(p[1] - g) <= 2 && abs(p[2] - b) <= 2) return 1;
    printf("    %s: pixel (%d,%d) is %d,%d,%d, wanted %d,%d,%d\n", what, x, y, p[0], p[1], p[2], r, g, b);
    return 0;
}

#define GL_COLOR_BUFFER_BIT 0x4000
#define GL_FLOAT 0x1406
#define GL_UNSIGNED_SHORT 0x1403
#define GL_TRIANGLES 4
#define GL_ARRAY_BUFFER 0x8892
#define GL_ELEMENT_ARRAY_BUFFER 0x8893
#define GL_COPY_WRITE_BUFFER 0x8F37
#define GL_DYNAMIC_DRAW 0x88E8
#define GL_MAP_WRITE_BIT 0x0002
#define GL_MAP_INVALIDATE_RANGE_BIT 0x0004
#define GL_MAP_INVALIDATE_BUFFER_BIT 0x0008
#define GL_MAP_FLUSH_EXPLICIT_BIT 0x0010
#define GL_MAP_UNSYNCHRONIZED_BIT 0x0020

static GLuint g_prog;
static GLint g_color;
static void make_prog(void) {
    GLuint vs = glCreateShader(0x8B31), fs = glCreateShader(0x8B30);
    const char *vsrc = "#version 300 es\nlayout(location=0) in vec3 pos; void main() { gl_Position = vec4(pos, 1.0); }";
    const char *fsrc = "#version 300 es\nprecision mediump float; uniform vec4 color; out vec4 o; void main() { o = color; }";
    glShaderSource(vs, 1, &vsrc, 0); glCompileShader(vs); glShaderSource(fs, 1, &fsrc, 0); glCompileShader(fs);
    g_prog = glCreateProgram(); glAttachShader(g_prog, vs); glAttachShader(g_prog, fs); glLinkProgram(g_prog);
    GLint ok = 0; glGetProgramiv(g_prog, 0x8B82, &ok); CHECK(ok);
    g_color = glGetUniformLocation(g_prog, "color");
}

/* a quad from x0..x1 (clip space, full height) as 4 vertices of 3 floats (and 2 unused ones: Unity's 20-byte stride) */
static void quad(float *v, float x0, float x1) {
    const float q[4][5] = { { x0, -1, 0, 0, 0 }, { x1, -1, 0, 1, 0 }, { x1, 1, 0, 1, 1 }, { x0, 1, 0, 0, 1 } };
    memcpy(v, q, sizeof q);
}
static const GLushort k_idx[6] = { 0, 1, 2, 0, 2, 3 };

static void draw(GLuint vb, GLuint ib, float r, float g, float b) {
    glUseProgram(g_prog);
    glUniform4f(g_color, r, g, b, 1);
    glBindBuffer(GL_ARRAY_BUFFER, vb);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, 0, 20, 0);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ib);
    glDrawElements(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, 0);
}

int main(void) {
    int tries = 0;
    setvbuf(stdout, 0, _IOLBF, 0);
    for (; tries < 50; tries++) { struct ts *T = ts_get(); if (T) break; usleep(100000); }
    if (tries == 50) { printf("no host\n"); return 2; }
    g_mem = calloc(1, (size_t)W * H * 4);
    g_buf.common.incRef = inc; g_buf.common.decRef = dec;
    g_buf.width = W; g_buf.height = H; g_buf.stride = W; g_buf.format = 1; g_buf.usage_deprecated = 0x933; g_buf.handle = g_mem;
    g_win.common.incRef = inc; g_win.common.decRef = dec; g_win.common.version = (int)sizeof(struct ANativeWindow);
    g_win.dequeueBuffer = fw_dequeue; g_win.queueBuffer = fw_queue; g_win.query = fw_query; g_win.perform = fw_perform;
    g_win.setSwapInterval = fw_interval; g_win.cancelBuffer = fw_cancel;
    CHECK(solo());
    EGLDisplay d = eglGetDisplay(0);
    CHECK(eglInitialize(d, 0, 0));
    EGLConfig cfg; EGLint n = 0;
    const EGLint attrs[] = { 0x3040, 0x40, 0x3024, 8, 0x3023, 8, 0x3022, 8, 0x3021, 8, 0x3025, 24, 0x3026, 8, 0x3033, 0x4, EGL_NONE };
    CHECK(eglChooseConfig(d, attrs, &cfg, 1, &n) && n == 1);
    const EGLint c3[] = { 0x3098, 3, EGL_NONE };
    EGLContext c = eglCreateContext(d, cfg, 0, c3);
    EGLSurface s = eglCreateWindowSurface(d, cfg, &g_win, 0);
    CHECK(c != 0 && s != 0 && eglMakeCurrent(d, s, s, c));
    make_prog();

    GLuint b[6];
    glGenBuffers(6, b);
    /* (Unity makes its dynamic buffers empty, then fills chunks of them by mapping) */
    for (int i = 0; i < 6; i++) { glBindBuffer(GL_COPY_WRITE_BUFFER, b[i]); glBufferData(GL_COPY_WRITE_BUFFER, 4096, 0, GL_DYNAMIC_DRAW); }

    printf("a vertex chunk and an index chunk mapped through GL_COPY_WRITE_BUFFER at once\n");
    {
        glBindBuffer(GL_COPY_WRITE_BUFFER, b[0]);
        float *v = glMapBufferRange(GL_COPY_WRITE_BUFFER, 0, 80, GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_RANGE_BIT | GL_MAP_UNSYNCHRONIZED_BIT);
        glBindBuffer(GL_COPY_WRITE_BUFFER, b[1]);
        GLushort *ix = glMapBufferRange(GL_COPY_WRITE_BUFFER, 0, 12, GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_RANGE_BIT | GL_MAP_UNSYNCHRONIZED_BIT);
        CHECK(v != 0); CHECK(ix != 0);
        if (v) quad(v, -1, 1);
        if (ix) memcpy(ix, k_idx, sizeof k_idx);
        glBindBuffer(GL_COPY_WRITE_BUFFER, b[0]);
        CHECK(glUnmapBuffer(GL_COPY_WRITE_BUFFER));
        glBindBuffer(GL_COPY_WRITE_BUFFER, b[1]);
        CHECK(glUnmapBuffer(GL_COPY_WRITE_BUFFER));
        glClearColor(0, 0, 0, 1); glClear(GL_COLOR_BUFFER_BIT);
        draw(b[0], b[1], 1, 0, 0);
        eglSwapBuffers(d, s);
        CHECK(is("full-window red quad", W / 2, H / 2, 255, 0, 0));
        CHECK(is("full-window red quad, corner", 2, 2, 255, 0, 0));
    }

    printf("both unmapped in the order they were mapped in, with explicit flushes\n");
    {
        glBindBuffer(GL_COPY_WRITE_BUFFER, b[2]);
        float *v = glMapBufferRange(GL_COPY_WRITE_BUFFER, 0, 80, GL_MAP_WRITE_BIT | GL_MAP_FLUSH_EXPLICIT_BIT | GL_MAP_INVALIDATE_BUFFER_BIT);
        glBindBuffer(GL_COPY_WRITE_BUFFER, b[3]);
        GLushort *ix = glMapBufferRange(GL_COPY_WRITE_BUFFER, 0, 12, GL_MAP_WRITE_BIT | GL_MAP_FLUSH_EXPLICIT_BIT | GL_MAP_INVALIDATE_BUFFER_BIT);
        CHECK(v != 0); CHECK(ix != 0);
        if (v) quad(v, -1, 0);         /* the left half */
        if (ix) memcpy(ix, k_idx, sizeof k_idx);
        void *pv = 0;
        glGetBufferPointerv(GL_COPY_WRITE_BUFFER, 0x88BD, &pv);
        CHECK(pv == ix);               /* (the pointer of the buffer bound now, not of the first one mapped) */
        glFlushMappedBufferRange(GL_COPY_WRITE_BUFFER, 0, 12);
        glBindBuffer(GL_COPY_WRITE_BUFFER, b[2]);
        glFlushMappedBufferRange(GL_COPY_WRITE_BUFFER, 0, 80);
        CHECK(glUnmapBuffer(GL_COPY_WRITE_BUFFER));
        glBindBuffer(GL_COPY_WRITE_BUFFER, b[3]);
        CHECK(glUnmapBuffer(GL_COPY_WRITE_BUFFER));
        glClearColor(0, 0, 1, 1); glClear(GL_COLOR_BUFFER_BIT);
        draw(b[2], b[3], 0, 1, 0);
        eglSwapBuffers(d, s);
        CHECK(is("green left half", W / 4, H / 2, 0, 255, 0));
        CHECK(is("blue right half", 3 * W / 4, H / 2, 0, 0, 255));
    }

    printf("one buffer mapped through two targets is still one mapping; a second map of it fails\n");
    {
        glBindBuffer(GL_COPY_WRITE_BUFFER, b[4]);
        float *v = glMapBufferRange(GL_COPY_WRITE_BUFFER, 0, 80, GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_RANGE_BIT);
        CHECK(v != 0);
        glBindBuffer(GL_ARRAY_BUFFER, b[4]);
        CHECK(glMapBufferRange(GL_ARRAY_BUFFER, 0, 80, GL_MAP_WRITE_BIT) == 0);
        if (v) quad(v, 0, 1);          /* the right half */
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        CHECK(glUnmapBuffer(GL_ARRAY_BUFFER));      /* unmapped through the other target it is bound to */
        glBindBuffer(GL_COPY_WRITE_BUFFER, b[5]);
        GLushort *ix = glMapBufferRange(GL_COPY_WRITE_BUFFER, 0, 12, GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_RANGE_BIT);
        CHECK(ix != 0);
        if (ix) memcpy(ix, k_idx, sizeof k_idx);
        CHECK(glUnmapBuffer(GL_COPY_WRITE_BUFFER));
        CHECK(!glUnmapBuffer(GL_COPY_WRITE_BUFFER));    /* (not mapped any more) */
        glClearColor(0, 0, 0, 1); glClear(GL_COLOR_BUFFER_BIT);
        draw(b[4], b[5], 1, 1, 0);
        eglSwapBuffers(d, s);
        CHECK(is("black left half", W / 4, H / 2, 0, 0, 0));
        CHECK(is("yellow right half", 3 * W / 4, H / 2, 255, 255, 0));
    }

    printf("a buffer deleted while it is mapped takes its mapping along\n");
    {
        GLuint t; glGenBuffers(1, &t);
        glBindBuffer(GL_COPY_WRITE_BUFFER, t);
        glBufferData(GL_COPY_WRITE_BUFFER, 64, 0, GL_DYNAMIC_DRAW);
        CHECK(glMapBufferRange(GL_COPY_WRITE_BUFFER, 0, 64, GL_MAP_WRITE_BIT) != 0);
        glDeleteBuffers(1, &t);
        int left = 0;
        for (int i = 0; i < 8; i++) if (G()->maps[i].ptr) left++;
        CHECK(left == 0);
    }

    CHECK(eglMakeCurrent(d, 0, 0, 0));
    eglDestroyContext(d, c);
    eglDestroySurface(d, s);
    printf("unity dynamic buffers end to end: %d checks, %d failed\n", checks, bad);
    return bad != 0;
}
