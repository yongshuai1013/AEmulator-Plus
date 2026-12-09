/*
 * The bridge end to end on a desktop: this program is the "guest application". It loads the guest driver (libvulkan_aemu.so,
 * guest.c) and talks to it through vkGetInstanceProcAddr like a program would, the driver serialises everything over a unix
 * socket to hostmain (host.c), which plays it on the machine's real Vulkan (Mesa's lavapipe in CI). Every result is checked
 * on the guest side, against what the GPU really computed.
 *
 *   e2e <libvulkan_aemu.so> <dir with compute.spv tri.vert.spv tri.frag.spv> [--threads N] [--abandon]
 *     (the socket is AEMU_VK_SOCKET in the environment)
 *
 * Covered: instance / device / queue, what the guest filters (Vulkan 1.0, no sparse, no extensions or layers), two-call
 * enumeration idioms, buffers + memory + the shadow copy of mapped memory in both directions (small and large, whole and
 * partial updates, coherent and - where the driver has it - non-coherent), a compute dispatch, an offscreen render pass with a
 * graphics pipeline, dynamic state, fills / copies / barriers, fences and wait-idle, error results travelling back (timeout,
 * not ready, out of memory), several devices used from several threads, and a client that disappears without cleaning up.
 */
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
static uint32_t want_minor(void) { const char *e = getenv("VKB_TEST_SDK"); return (e ? atoi(e) : 34) >= 28 ? 1 : 0; }
#include <string.h>
#include <unistd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <vulkan/vulkan.h>
#include "../../grallocwrap/note.h"       /* (the engine gralloc's handle: what the driver writes frames into) */

static int g_fail, g_checks;
static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
#define CHECK(c, ...) do { int ok_ = !!(c); pthread_mutex_lock(&g_mu); g_checks++; if (!ok_) { g_fail++; fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } pthread_mutex_unlock(&g_mu); } while (0)
static void die(void) { fprintf(stderr, "e2e: cannot go on\n"); exit(1); }
#define VKOK(x) do { VkResult r_ = (x); CHECK(r_ == VK_SUCCESS, "%s -> %d", #x, (int)r_); if (r_ != VK_SUCCESS) die(); } while (0)

#define FUNCS(X) \
    X(vkCreateInstance) X(vkDestroyInstance) X(vkEnumeratePhysicalDevices) X(vkGetPhysicalDeviceProperties) \
    X(vkGetPhysicalDeviceFeatures) X(vkGetPhysicalDeviceMemoryProperties) X(vkGetPhysicalDeviceQueueFamilyProperties) \
    X(vkEnumerateInstanceExtensionProperties) X(vkEnumerateDeviceExtensionProperties) X(vkEnumerateInstanceLayerProperties) \
    X(vkCreateDevice) X(vkDestroyDevice) X(vkGetDeviceQueue) X(vkQueueSubmit) X(vkQueueWaitIdle) X(vkDeviceWaitIdle) \
    X(vkAllocateMemory) X(vkFreeMemory) X(vkMapMemory) X(vkUnmapMemory) X(vkFlushMappedMemoryRanges) X(vkInvalidateMappedMemoryRanges) \
    X(vkCreateSemaphore) X(vkDestroySemaphore) X(vkCreateFence) X(vkDestroyFence) X(vkResetFences) X(vkGetFenceStatus) X(vkWaitForFences) \
    X(vkCreateBuffer) X(vkDestroyBuffer) X(vkGetBufferMemoryRequirements) X(vkBindBufferMemory) \
    X(vkCreateImage) X(vkDestroyImage) X(vkGetImageMemoryRequirements) X(vkBindImageMemory) \
    X(vkCreateImageView) X(vkDestroyImageView) X(vkCreateShaderModule) X(vkDestroyShaderModule) \
    X(vkCreateComputePipelines) X(vkCreateGraphicsPipelines) X(vkDestroyPipeline) \
    X(vkCreatePipelineLayout) X(vkDestroyPipelineLayout) X(vkCreateDescriptorSetLayout) X(vkDestroyDescriptorSetLayout) \
    X(vkCreateDescriptorPool) X(vkDestroyDescriptorPool) X(vkAllocateDescriptorSets) X(vkUpdateDescriptorSets) \
    X(vkCreateRenderPass) X(vkDestroyRenderPass) X(vkCreateFramebuffer) X(vkDestroyFramebuffer) \
    X(vkCreateCommandPool) X(vkDestroyCommandPool) X(vkAllocateCommandBuffers) X(vkFreeCommandBuffers) \
    X(vkBeginCommandBuffer) X(vkEndCommandBuffer) X(vkResetCommandBuffer) X(vkResetCommandPool) \
    X(vkCmdBindPipeline) X(vkCmdSetViewport) X(vkCmdSetScissor) X(vkCmdBindDescriptorSets) X(vkCmdDraw) X(vkCmdDispatch) \
    X(vkCmdCopyBuffer) X(vkCmdCopyImageToBuffer) X(vkCmdFillBuffer) X(vkCmdUpdateBuffer) X(vkCmdPipelineBarrier) \
    X(vkCmdBeginRenderPass) X(vkCmdEndRenderPass) X(vkCmdPushConstants) \
    X(vkCreateSampler) X(vkDestroySampler) X(vkCmdCopyBufferToImage) X(vkGetPhysicalDeviceFormatProperties) X(vkGetPhysicalDeviceFeatures2) \
    X(vkCreateSamplerYcbcrConversion) X(vkDestroySamplerYcbcrConversion)
#define DECL(n) static PFN_##n n;
FUNCS(DECL)
static void load(PFN_vkGetInstanceProcAddr gipa, VkInstance i) {
#define LD(n) n = (PFN_##n)gipa(i, #n); if (!n) { fprintf(stderr, "e2e: the driver has no %s\n", #n); exit(1); }
    FUNCS(LD)
#undef LD
}

static const char *g_dir;
static struct { int on; unsigned vendor, device, driver, type; const char *name; } g_expect;      /* --identity: what the host was told to show */
static uint32_t *load_spv(const char *name, size_t *size) {
    char path[512]; snprintf(path, sizeof path, "%s/%s", g_dir, name);
    FILE *f = fopen(path, "rb");
    if (!f) { fprintf(stderr, "e2e: cannot open %s\n", path); exit(1); }
    fseek(f, 0, SEEK_END); long n = ftell(f); fseek(f, 0, SEEK_SET);
    uint32_t *b = (uint32_t *)malloc((size_t)n);
    if (fread(b, 1, (size_t)n, f) != (size_t)n) { fprintf(stderr, "e2e: short read %s\n", path); exit(1); }
    fclose(f); *size = (size_t)n; return b;
}

static VkInstance g_inst;
static VkPhysicalDevice g_pd;
static VkPhysicalDeviceMemoryProperties g_mp;
static uint32_t g_qf;

static int find_type(uint32_t bits, VkMemoryPropertyFlags want, VkMemoryPropertyFlags avoid) {
    for (uint32_t i = 0; i < g_mp.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (g_mp.memoryTypes[i].propertyFlags & want) == want && !(g_mp.memoryTypes[i].propertyFlags & avoid)) return (int)i;
    return -1;
}
typedef struct { VkDevice dev; VkQueue q; VkCommandPool pool; } Dev;
static Dev make_device(void) {
    Dev d; float prio = 1.0f;
    VkDeviceQueueCreateInfo qi = { VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, 0, 0, g_qf, 1, &prio };
    VkDeviceCreateInfo di = { VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, 0, 0, 1, &qi };
    VKOK(vkCreateDevice(g_pd, &di, 0, &d.dev));
    vkGetDeviceQueue(d.dev, g_qf, 0, &d.q);
    VkCommandPoolCreateInfo pi = { VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, 0, VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, g_qf };
    VKOK(vkCreateCommandPool(d.dev, &pi, 0, &d.pool));
    return d;
}
typedef struct { VkBuffer buf; VkDeviceMemory mem; VkDeviceSize size; void *ptr; VkMemoryPropertyFlags flags; } Buf;
/* a buffer with its own memory of a type that has `want` and none of `avoid`; mapped for good when it is host visible */
static Buf make_buf(Dev *d, VkDeviceSize size, VkBufferUsageFlags usage, VkMemoryPropertyFlags want, VkMemoryPropertyFlags avoid) {
    Buf b = { 0, 0, size, 0, 0 };
    VkBufferCreateInfo bi = { VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, 0, 0, size, usage, VK_SHARING_MODE_EXCLUSIVE };
    VKOK(vkCreateBuffer(d->dev, &bi, 0, &b.buf));
    VkMemoryRequirements rq; vkGetBufferMemoryRequirements(d->dev, b.buf, &rq);
    CHECK(rq.size >= size && rq.alignment > 0 && rq.memoryTypeBits, "memory requirements %llu %llu %x", (unsigned long long)rq.size, (unsigned long long)rq.alignment, rq.memoryTypeBits);
    int t = find_type(rq.memoryTypeBits, want, avoid);
    if (t < 0) t = find_type(rq.memoryTypeBits, want, 0);        /* (a software driver has no memory that is not host visible) */
    if (t < 0) { fprintf(stderr, "e2e: no memory type with %x\n", want); die(); }
    b.flags = g_mp.memoryTypes[t].propertyFlags;
    VkMemoryAllocateInfo ai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, 0, rq.size, (uint32_t)t };
    VKOK(vkAllocateMemory(d->dev, &ai, 0, &b.mem));
    VKOK(vkBindBufferMemory(d->dev, b.buf, b.mem, 0));
    if (b.flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) VKOK(vkMapMemory(d->dev, b.mem, 0, VK_WHOLE_SIZE, 0, &b.ptr));
    return b;
}
static void free_buf(Dev *d, Buf *b) {
    if (b->ptr) vkUnmapMemory(d->dev, b->mem);
    vkDestroyBuffer(d->dev, b->buf, 0); vkFreeMemory(d->dev, b->mem, 0);
}
static void flush(Dev *d, Buf *b) {
    if (b->flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) return;
    VkMappedMemoryRange r = { VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, 0, b->mem, 0, VK_WHOLE_SIZE };
    VKOK(vkFlushMappedMemoryRanges(d->dev, 1, &r));
}
static void invalidate(Dev *d, Buf *b, int force) {
    if ((b->flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) && !force) return;
    VkMappedMemoryRange r = { VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, 0, b->mem, 0, VK_WHOLE_SIZE };
    VKOK(vkInvalidateMappedMemoryRanges(d->dev, 1, &r));
}
static VkCommandBuffer new_cb(Dev *d) {
    VkCommandBuffer cb;
    VkCommandBufferAllocateInfo ai = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, 0, d->pool, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1 };
    VKOK(vkAllocateCommandBuffers(d->dev, &ai, &cb));
    return cb;
}
static void barrier(VkCommandBuffer cb, VkPipelineStageFlags s, VkPipelineStageFlags t, VkAccessFlags sa, VkAccessFlags ta) {
    VkMemoryBarrier mb = { VK_STRUCTURE_TYPE_MEMORY_BARRIER, 0, sa, ta };
    vkCmdPipelineBarrier(cb, s, t, 0, 1, &mb, 0, 0, 0, 0);
}
/* submit, wait on a fence (poll or block) */
static void submit_wait(Dev *d, VkCommandBuffer cb, int poll) {
    VkFenceCreateInfo fi = { VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence f; VKOK(vkCreateFence(d->dev, &fi, 0, &f));
    VkSubmitInfo si = { VK_STRUCTURE_TYPE_SUBMIT_INFO, 0, 0, 0, 0, 1, &cb };
    VKOK(vkQueueSubmit(d->q, 1, &si, f));
    if (poll) { int n = 0; VkResult r; while ((r = vkGetFenceStatus(d->dev, f)) == VK_NOT_READY && n++ < 100000) usleep(100); CHECK(r == VK_SUCCESS, "fence status %d", (int)r); }
    else VKOK(vkWaitForFences(d->dev, 1, &f, VK_TRUE, 20ull * 1000 * 1000 * 1000));
    VKOK(vkResetFences(d->dev, 1, &f));
    CHECK(vkGetFenceStatus(d->dev, f) == VK_NOT_READY, "a reset fence is not ready");
    vkDestroyFence(d->dev, f, 0);
}

/* ---- compute: out[i] = in[i] * 3 + 1 ---- */
static uint32_t expect_c(uint32_t v) { return v * 3u + 1u; }
/* n elements. in: host visible; out: not host visible when possible; result: host visible, read back after a fence.
 * mode 0: coherent where there is a choice, 1: as 0 but the result is invalidated anyway, 2: non-coherent memory if there is */
static void compute_case(Dev *d, uint32_t n, int mode, int rounds) {
    const char *tag = mode == 2 ? "non-coherent" : "coherent";
    VkMemoryPropertyFlags HV = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, HC = VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    VkMemoryPropertyFlags want_h = mode == 2 ? HV : HV | HC, avoid_h = mode == 2 ? HC : 0;
    VkDeviceSize sz = (VkDeviceSize)n * 4;
    Buf in = make_buf(d, sz, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, want_h, avoid_h);
    Buf out = make_buf(d, sz, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0, HV);
    Buf res = make_buf(d, sz, VK_BUFFER_USAGE_TRANSFER_DST_BIT, want_h, avoid_h);
    CHECK(!(in.flags & HV) || in.ptr, "mapped");

    size_t spv_size; uint32_t *spv = load_spv("compute.spv", &spv_size);
    VkShaderModuleCreateInfo smi = { VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, 0, 0, spv_size, spv };
    VkShaderModule sm; VKOK(vkCreateShaderModule(d->dev, &smi, 0, &sm)); free(spv);
    VkDescriptorSetLayoutBinding bd[2] = {
        { 0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, 0 },
        { 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, 0 } };
    VkDescriptorSetLayoutCreateInfo dli = { VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, 0, 0, 2, bd };
    VkDescriptorSetLayout dl; VKOK(vkCreateDescriptorSetLayout(d->dev, &dli, 0, &dl));
    VkPipelineLayoutCreateInfo pli = { VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, 0, 0, 1, &dl };
    VkPipelineLayout pl; VKOK(vkCreatePipelineLayout(d->dev, &pli, 0, &pl));
    VkComputePipelineCreateInfo cpi = { VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO, 0, 0,
        { VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, 0, 0, VK_SHADER_STAGE_COMPUTE_BIT, sm, "main", 0 }, pl, 0, -1 };
    VkPipeline pipe; VKOK(vkCreateComputePipelines(d->dev, 0, 1, &cpi, 0, &pipe));
    VkDescriptorPoolSize ps = { VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 2 };
    VkDescriptorPoolCreateInfo dpi = { VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO, 0, 0, 1, 1, &ps };
    VkDescriptorPool dp; VKOK(vkCreateDescriptorPool(d->dev, &dpi, 0, &dp));
    VkDescriptorSetAllocateInfo dai = { VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, 0, dp, 1, &dl };
    VkDescriptorSet ds; VKOK(vkAllocateDescriptorSets(d->dev, &dai, &ds));
    VkDescriptorBufferInfo bi[2] = { { in.buf, 0, VK_WHOLE_SIZE }, { out.buf, 0, VK_WHOLE_SIZE } };
    VkWriteDescriptorSet wr[2] = {
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, 0, ds, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 0, &bi[0], 0 },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, 0, ds, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 0, &bi[1], 0 } };
    vkUpdateDescriptorSets(d->dev, 2, wr, 0, 0);

    /* out = 0xFFFFFFFF; dispatch; copy out -> res; make it visible to the host. A pass that does not run leaves the fill behind. */
    VkCommandBuffer cb = new_cb(d);
    VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    VKOK(vkBeginCommandBuffer(cb, &bgi));
    vkCmdFillBuffer(cb, out.buf, 0, VK_WHOLE_SIZE, 0xFFFFFFFFu);
    barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipe);
    vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pl, 0, 1, &ds, 0, 0);
    vkCmdDispatch(cb, n / 64, 1, 1);
    barrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
    VkBufferCopy cp = { 0, 0, sz };
    vkCmdCopyBuffer(cb, out.buf, res.buf, 1, &cp);
    barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
    VKOK(vkEndCommandBuffer(cb));

    uint32_t *src = (uint32_t *)in.ptr, *dst = (uint32_t *)res.ptr;
    for (uint32_t i = 0; i < n; i++) src[i] = i * 2654435761u;
    for (int round = 0; round < rounds; round++) {
        if (round > 0) {                       /* a partial update: a few blocks in the middle and the very last element */
            for (uint32_t i = n / 3; i < n / 3 + 3000 && i < n; i++) src[i] = ~i + (uint32_t)round;
            src[n - 1] = 0xDEADBEEFu + (uint32_t)round;
        }
        flush(d, &in);
        memset(dst, 0x5A, (size_t)sz);          /* stale data on the guest side: only the GPU's answer can replace it */
        flush(d, &res);
        submit_wait(d, cb, round & 1);
        invalidate(d, &res, mode == 1);
        uint32_t bad = 0, first = 0;
        for (uint32_t i = 0; i < n; i++) if (dst[i] != expect_c(src[i])) { if (!bad++) first = i; }
        CHECK(!bad, "compute %s n=%u round %d: %u wrong results, first at %u: got %08x want %08x", tag, n, round, bad, first, dst[first], expect_c(src[first]));
    }
    vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
    vkDestroyPipeline(d->dev, pipe, 0); vkDestroyDescriptorPool(d->dev, dp, 0); vkDestroyPipelineLayout(d->dev, pl, 0);
    vkDestroyDescriptorSetLayout(d->dev, dl, 0); vkDestroyShaderModule(d->dev, sm, 0);
    free_buf(d, &in); free_buf(d, &out); free_buf(d, &res);
}

/* ---- transfers that need no shader: vkCmdUpdateBuffer, vkCmdFillBuffer, vkCmdCopyBuffer ---- */
static void transfer_case(Dev *d) {
    VkMemoryPropertyFlags HV = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    Buf a = make_buf(d, 4096, VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
    Buf r = make_buf(d, 4096, VK_BUFFER_USAGE_TRANSFER_DST_BIT, HV, 0);
    memset(r.ptr, 0, 4096);
    VkCommandBuffer cb = new_cb(d);
    VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, 0, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT };
    VKOK(vkBeginCommandBuffer(cb, &bgi));
    vkCmdFillBuffer(cb, a.buf, 0, 4096, 0x11223344u);
    barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
    uint32_t data[16]; for (int i = 0; i < 16; i++) data[i] = 0xA0000000u + (uint32_t)i;
    vkCmdUpdateBuffer(cb, a.buf, 256, sizeof data, data);
    barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
    VkBufferCopy cp[2] = { { 0, 0, 4096 }, { 256, 2048, sizeof data } };
    vkCmdCopyBuffer(cb, a.buf, r.buf, 2, cp);
    barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
    VKOK(vkEndCommandBuffer(cb));
    submit_wait(d, cb, 0);
    uint32_t *p = (uint32_t *)r.ptr;
    CHECK(p[0] == 0x11223344u && p[1023] == 0x11223344u, "fill: %08x %08x", p[0], p[1023]);
    CHECK(p[64] == 0xA0000000u && p[79] == 0xA000000Fu && p[80] == 0x11223344u, "update: %08x %08x %08x", p[64], p[79], p[80]);
    CHECK(p[512] == 0xA0000000u && p[527] == 0xA000000Fu && p[528] == 0x11223344u, "second copy region: %08x %08x %08x", p[512], p[527], p[528]);
    VKOK(vkQueueWaitIdle(d->q));
    /* a command buffer that is reset and recorded again */
    VKOK(vkResetCommandBuffer(cb, 0));
    VKOK(vkBeginCommandBuffer(cb, &bgi));
    vkCmdFillBuffer(cb, a.buf, 0, 4096, 0x55667788u);
    barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
    VkBufferCopy cp1 = { 0, 0, 4096 };
    vkCmdCopyBuffer(cb, a.buf, r.buf, 1, &cp1);
    VKOK(vkEndCommandBuffer(cb));
    submit_wait(d, cb, 1);
    VKOK(vkDeviceWaitIdle(d->dev));
    CHECK(p[0] == 0x55667788u && p[1023] == 0x55667788u, "after reset: %08x", p[0]);
    vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
    free_buf(d, &a); free_buf(d, &r);
}

/* the triangle's pipeline for a render pass (dynamic viewport and scissor) */
static void tri_pipeline(Dev *d, VkRenderPass rp, VkPipelineLayout *plo, VkPipeline *pipeo, VkShaderModule *vsmo, VkShaderModule *fsmo) {
    size_t vs_size, fs_size; uint32_t *vs = load_spv("tri.vert.spv", &vs_size), *fs = load_spv("tri.frag.spv", &fs_size);
    VkShaderModuleCreateInfo vsi = { VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, 0, 0, vs_size, vs }, fsi = { VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, 0, 0, fs_size, fs };
    VkShaderModule vsm, fsm; VKOK(vkCreateShaderModule(d->dev, &vsi, 0, &vsm)); VKOK(vkCreateShaderModule(d->dev, &fsi, 0, &fsm)); free(vs); free(fs);
    VkPipelineLayoutCreateInfo pli = { VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO };
    VkPipelineLayout pl; VKOK(vkCreatePipelineLayout(d->dev, &pli, 0, &pl));
    VkPipelineShaderStageCreateInfo st[2] = {
        { VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, 0, 0, VK_SHADER_STAGE_VERTEX_BIT, vsm, "main", 0 },
        { VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, 0, 0, VK_SHADER_STAGE_FRAGMENT_BIT, fsm, "main", 0 } };
    VkPipelineVertexInputStateCreateInfo vin = { VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO };
    VkPipelineInputAssemblyStateCreateInfo ia = { VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO, 0, 0, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST };
    VkPipelineViewportStateCreateInfo vp = { VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO, 0, 0, 1, 0, 1, 0 };
    VkPipelineRasterizationStateCreateInfo rs = { VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO };
    rs.polygonMode = VK_POLYGON_MODE_FILL; rs.cullMode = VK_CULL_MODE_NONE; rs.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE; rs.lineWidth = 1.0f;
    VkPipelineMultisampleStateCreateInfo ms = { VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO };
    ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
    VkPipelineColorBlendAttachmentState cba = { 0 };
    cba.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;
    VkPipelineColorBlendStateCreateInfo cbs = { VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, 0, 0, VK_FALSE, VK_LOGIC_OP_COPY, 1, &cba };
    VkDynamicState dyn[2] = { VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR };
    VkPipelineDynamicStateCreateInfo dsi = { VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO, 0, 0, 2, dyn };
    VkGraphicsPipelineCreateInfo gpi = { VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO };
    gpi.stageCount = 2; gpi.pStages = st; gpi.pVertexInputState = &vin; gpi.pInputAssemblyState = &ia; gpi.pViewportState = &vp;
    gpi.pRasterizationState = &rs; gpi.pMultisampleState = &ms; gpi.pColorBlendState = &cbs; gpi.pDynamicState = &dsi;
    gpi.layout = pl; gpi.renderPass = rp; gpi.subpass = 0; gpi.basePipelineIndex = -1;
    VkPipeline pipe; VKOK(vkCreateGraphicsPipelines(d->dev, 0, 1, &gpi, 0, &pipe));
    *plo = pl; *pipeo = pipe; *vsmo = vsm; *fsmo = fsm;
}

/* ---- graphics: one triangle into a 64x64 image, read back ---- */
#define W 64
#define H 64
static void triangle_case(Dev *d) {
    VkImageCreateInfo ii = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, 0, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W, H, 1 }, 1, 1,
        VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
    VkImage img; VKOK(vkCreateImage(d->dev, &ii, 0, &img));
    VkMemoryRequirements rq; vkGetImageMemoryRequirements(d->dev, img, &rq);
    int t = find_type(rq.memoryTypeBits, 0, 0);
    VkMemoryAllocateInfo ai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, 0, rq.size, (uint32_t)t };
    VkDeviceMemory mem; VKOK(vkAllocateMemory(d->dev, &ai, 0, &mem));
    VKOK(vkBindImageMemory(d->dev, img, mem, 0));
    VkImageViewCreateInfo vi = { VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, 0, 0, img, VK_IMAGE_VIEW_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM,
        { VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY }, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
    VkImageView view; VKOK(vkCreateImageView(d->dev, &vi, 0, &view));

    VkAttachmentDescription at = { 0, VK_FORMAT_R8G8B8A8_UNORM, VK_SAMPLE_COUNT_1_BIT, VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE,
        VK_ATTACHMENT_LOAD_OP_DONT_CARE, VK_ATTACHMENT_STORE_OP_DONT_CARE, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL };
    VkAttachmentReference ref = { 0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL };
    VkSubpassDescription sp = { 0, VK_PIPELINE_BIND_POINT_GRAPHICS, 0, 0, 1, &ref };
    VkSubpassDependency dep = { 0, VK_SUBPASS_EXTERNAL, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT, 0 };
    VkRenderPassCreateInfo rpi = { VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, 0, 0, 1, &at, 1, &sp, 1, &dep };
    VkRenderPass rp; VKOK(vkCreateRenderPass(d->dev, &rpi, 0, &rp));
    VkFramebufferCreateInfo fbi = { VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, 0, 0, rp, 1, &view, W, H, 1 };
    VkFramebuffer fb; VKOK(vkCreateFramebuffer(d->dev, &fbi, 0, &fb));

    VkPipelineLayout pl; VkPipeline pipe; VkShaderModule vsm, fsm;
    tri_pipeline(d, rp, &pl, &pipe, &vsm, &fsm);

    Buf rb = make_buf(d, W * H * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
    memset(rb.ptr, 0x77, W * H * 4);
    VkCommandBuffer cb = new_cb(d);
    VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    VKOK(vkBeginCommandBuffer(cb, &bgi));
    VkClearValue cv; cv.color.float32[0] = 0; cv.color.float32[1] = 0; cv.color.float32[2] = 1; cv.color.float32[3] = 1;
    VkRenderPassBeginInfo rbi = { VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, 0, rp, fb, { { 0, 0 }, { W, H } }, 1, &cv };
    vkCmdBeginRenderPass(cb, &rbi, VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
    VkViewport v = { 0, 0, W, H, 0, 1 }; VkRect2D sc = { { 0, 0 }, { W, H } };
    vkCmdSetViewport(cb, 0, 1, &v); vkCmdSetScissor(cb, 0, 1, &sc);
    vkCmdDraw(cb, 3, 1, 0, 0);
    vkCmdEndRenderPass(cb);
    VkBufferImageCopy bic = { 0, 0, 0, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, { 0, 0, 0 }, { W, H, 1 } };
    vkCmdCopyImageToBuffer(cb, img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, rb.buf, 1, &bic);
    barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
    VKOK(vkEndCommandBuffer(cb));
    submit_wait(d, cb, 0);

    const uint8_t *px = (const uint8_t *)rb.ptr;
#define PX(x, y) (px + ((y) * W + (x)) * 4)
    CHECK(!memcmp(PX(32, 32), "\xff\x00\x00\xff", 4), "centre is %02x%02x%02x%02x, want red", PX(32, 32)[0], PX(32, 32)[1], PX(32, 32)[2], PX(32, 32)[3]);
    CHECK(!memcmp(PX(32, 50), "\xff\x00\x00\xff", 4), "(32,50) is %02x%02x%02x%02x, want red", PX(32, 50)[0], PX(32, 50)[1], PX(32, 50)[2], PX(32, 50)[3]);
    CHECK(!memcmp(PX(2, 2), "\x00\x00\xff\xff", 4), "corner is %02x%02x%02x%02x, want the clear colour", PX(2, 2)[0], PX(2, 2)[1], PX(2, 2)[2], PX(2, 2)[3]);
    CHECK(!memcmp(PX(61, 61), "\x00\x00\xff\xff", 4), "far corner is %02x%02x%02x%02x, want the clear colour", PX(61, 61)[0], PX(61, 61)[1], PX(61, 61)[2], PX(61, 61)[3]);
    CHECK(!memcmp(PX(32, 60), "\x00\x00\xff\xff", 4), "below the tip is %02x%02x%02x%02x, want the clear colour", PX(32, 60)[0], PX(32, 60)[1], PX(32, 60)[2], PX(32, 60)[3]);
    int red = 0, blue = 0;
    for (int i = 0; i < W * H; i++) { if (!memcmp(px + i * 4, "\xff\x00\x00\xff", 4)) red++; else if (!memcmp(px + i * 4, "\x00\x00\xff\xff", 4)) blue++; }
    /* NDC area 1.28 of 4: 32% of 4096 = 1310 pixels (edges are a pixel wide) */
    CHECK(red > 1200 && red < 1420 && red + blue == W * H, "triangle covers %d pixels, %d are the clear colour, %d else", red, blue, W * H - red - blue);

    vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
    free_buf(d, &rb);
    vkDestroyPipeline(d->dev, pipe, 0); vkDestroyPipelineLayout(d->dev, pl, 0);
    vkDestroyShaderModule(d->dev, vsm, 0); vkDestroyShaderModule(d->dev, fsm, 0);
    vkDestroyFramebuffer(d->dev, fb, 0); vkDestroyRenderPass(d->dev, rp, 0);
    vkDestroyImageView(d->dev, view, 0); vkDestroyImage(d->dev, img, 0); vkFreeMemory(d->dev, mem, 0);
}

/* ---- what Android's Vulkan loader does with the driver: swapchain images with a gralloc buffer each, acquire, draw, release ---- */
typedef VkResult (VKAPI_PTR *PFN_grusage)(VkDevice, VkFormat, VkImageUsageFlags, int *);
typedef VkResult (VKAPI_PTR *PFN_grusage2)(VkDevice, VkFormat, VkImageUsageFlags, uint32_t, uint64_t *, uint64_t *);
typedef VkResult (VKAPI_PTR *PFN_acquire)(VkDevice, VkImage, int, VkSemaphore, VkFence);
typedef VkResult (VKAPI_PTR *PFN_release)(VkQueue, uint32_t, const VkSemaphore *, VkImage, int *);
typedef struct { VkStructureType sType; const void *pNext; const void *handle; int stride; int format; int usage; uint64_t more[4]; } NativeBuffer;   /* (longer than the driver reads, like a newer loader's) */
static PFN_vkGetInstanceProcAddr g_gipa;
static void *g_lib;
#define NIMG 3
#define NFRAMES 7
#define PRESENT_SRC ((VkImageLayout)1000001002)
static void wsi_case(Dev *d, VkFormat fmt) {
    int bgra = fmt == VK_FORMAT_B8G8R8A8_UNORM;
    PFN_grusage grusage = (PFN_grusage)g_gipa(g_inst, "vkGetSwapchainGrallocUsageANDROID");
    PFN_grusage2 grusage2 = (PFN_grusage2)g_gipa(g_inst, "vkGetSwapchainGrallocUsage2ANDROID");
    PFN_acquire acquire = (PFN_acquire)g_gipa(g_inst, "vkAcquireImageANDROID");
    PFN_release release = (PFN_release)g_gipa(g_inst, "vkQueueSignalReleaseImageANDROID");
    CHECK(grusage && grusage2 && acquire && release, "the driver has no VK_ANDROID_native_buffer functions");
    if (!(grusage && grusage2 && acquire && release)) die();
    int usage = 0; uint64_t cu = 0, pu = 0;
    VKOK(grusage(d->dev, fmt, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, &usage));
    VKOK(grusage2(d->dev, fmt, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, 0, &cu, &pu));
    CHECK((usage & 0x30) && ((cu | pu) & 0x30) && (usage & 0x3), "gralloc usage %#x / %#llx %#llx: software access is what the driver needs", usage, (unsigned long long)cu, (unsigned long long)pu);

    VkAttachmentDescription at = { 0, fmt, VK_SAMPLE_COUNT_1_BIT, VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE,
        VK_ATTACHMENT_LOAD_OP_DONT_CARE, VK_ATTACHMENT_STORE_OP_DONT_CARE, VK_IMAGE_LAYOUT_UNDEFINED, PRESENT_SRC };
    VkAttachmentReference ref = { 0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL };
    VkSubpassDescription sp = { 0, VK_PIPELINE_BIND_POINT_GRAPHICS, 0, 0, 1, &ref };
    VkRenderPassCreateInfo rpi = { VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, 0, 0, 1, &at, 1, &sp };
    VkRenderPass rp; VKOK(vkCreateRenderPass(d->dev, &rpi, 0, &rp));
    VkPipelineLayout pl; VkPipeline pipe; VkShaderModule vsm, fsm;
    tri_pipeline(d, rp, &pl, &pipe, &vsm, &fsm);

    const int stride = W + 16;                                  /* a buffer is wider than the image: the padding must stay as it was */
    const size_t bsize = (size_t)stride * H * 4 + 4096;         /* (and has room for the note at its end) */
    uint8_t *buf[NIMG]; struct rgb_note_handle gh[NIMG]; NativeBuffer nb[NIMG];
    VkImage img[NIMG]; VkImageView view[NIMG]; VkFramebuffer fb[NIMG];
    for (int i = 0; i < NIMG; i++) {
        buf[i] = (uint8_t *)malloc(bsize); memset(buf[i], 0x77, bsize);
        { struct meta_note *mn = (struct meta_note *)(buf[i] + bsize - META_ROOM); memset(mn, 0, sizeof *mn); mn->magic = META_NOTE; }   /* the engine gralloc's note: pad[0] counts the writes */
        memset(&gh[i], 0, sizeof gh[i]);
        gh[i].version = 12; gh[i].num_fds = 1; gh[i].num_ints = 8; gh[i].fd = -1; gh[i].magic = 0x3141592; gh[i].size = (int)bsize; gh[i].base = (uint64_t)(uintptr_t)buf[i];
        memset(&nb[i], 0, sizeof nb[i]);
        nb[i].sType = (VkStructureType)1000010000; nb[i].handle = &gh[i]; nb[i].stride = stride; nb[i].format = bgra ? 5 : 1; nb[i].usage = usage;
        VkImageCreateInfo ii = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &nb[i], 0, VK_IMAGE_TYPE_2D, fmt, { W, H, 1 }, 1, 1,
            VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
        VKOK(vkCreateImage(d->dev, &ii, 0, &img[i]));           /* no vkBindImageMemory: the driver does it, as for the loader */
        VkImageViewCreateInfo vi = { VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, 0, 0, img[i], VK_IMAGE_VIEW_TYPE_2D, fmt,
            { VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY }, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
        VKOK(vkCreateImageView(d->dev, &vi, 0, &view[i]));
        VkFramebufferCreateInfo fbi = { VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, 0, 0, rp, 1, &view[i], W, H, 1 };
        VKOK(vkCreateFramebuffer(d->dev, &fbi, 0, &fb[i]));
    }
    VkSemaphoreCreateInfo semi = { VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
    VkSemaphore acq, done; VKOK(vkCreateSemaphore(d->dev, &semi, 0, &acq)); VKOK(vkCreateSemaphore(d->dev, &semi, 0, &done));
    VkFenceCreateInfo fci = { VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence afence; VKOK(vkCreateFence(d->dev, &fci, 0, &afence));
    VkCommandBuffer cb = new_cb(d);
    const size_t noteoff = bsize - META_ROOM;                       /* (the note is not the image: the checks below leave it out) */

    for (int f = 0; f < NFRAMES; f++) {
        int i = f % NIMG;
        int nfd = f == 2 ? open("/dev/null", O_RDONLY) : -1;     /* the previous user's fence: the driver takes it and closes it */
        VKOK(acquire(d->dev, img[i], nfd, acq, f == 1 ? afence : 0));
        if (f == 2) CHECK(fcntl(nfd, F_GETFD) == -1 && errno == EBADF, "the fence fd was not closed by the acquire");
        if (f == 1) { VKOK(vkWaitForFences(d->dev, 1, &afence, VK_TRUE, 20ull * 1000 * 1000 * 1000)); VKOK(vkResetFences(d->dev, 1, &afence)); }
        int c = f * 35;                                          /* clear colour: red c, blue 255 - c (a frame that is not this one shows) */
        VkClearValue cv; cv.color.float32[0] = c / 255.0f; cv.color.float32[1] = 0; cv.color.float32[2] = (255 - c) / 255.0f; cv.color.float32[3] = 1;
        VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        VKOK(vkResetCommandBuffer(cb, 0));
        VKOK(vkBeginCommandBuffer(cb, &bgi));
        VkRenderPassBeginInfo rbi = { VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, 0, rp, fb[i], { { 0, 0 }, { W, H } }, 1, &cv };
        vkCmdBeginRenderPass(cb, &rbi, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
        VkViewport v = { 0, 0, W, H, 0, 1 }; VkRect2D sc = { { 0, 0 }, { W, H } };
        vkCmdSetViewport(cb, 0, 1, &v); vkCmdSetScissor(cb, 0, 1, &sc);
        vkCmdDraw(cb, 3, 1, 0, 0);
        vkCmdEndRenderPass(cb);
        VKOK(vkEndCommandBuffer(cb));
        VkPipelineStageFlags ws = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        VkSubmitInfo si = { VK_STRUCTURE_TYPE_SUBMIT_INFO, 0, 1, &acq, &ws, 1, &cb, 1, &done };
        VKOK(vkQueueSubmit(d->q, 1, &si, 0));
        int fd = 12345;
        VKOK(release(d->q, 1, &done, img[i], &fd));              /* vkQueuePresentKHR of the loader ends here */
        CHECK(fd == -1, "release fence fd %d, want -1 (the frame is in the buffer)", fd);

        const uint8_t red[4] = { bgra ? 0 : 255, 0, bgra ? 255 : 0, 255 };
        const uint8_t clr[4] = { (uint8_t)(bgra ? 255 - c : c), 0, (uint8_t)(bgra ? c : 255 - c), 255 };
#define BPX(b, x, y) ((b) + ((size_t)(y) * stride + (x)) * 4)
        const uint8_t *cen = BPX(buf[i], 32, 32), *cor = BPX(buf[i], 2, 2), *far = BPX(buf[i], 61, 61), *tip = BPX(buf[i], 32, 60);
        CHECK(!memcmp(cen, red, 4), "frame %d image %d: centre %02x%02x%02x%02x, want the triangle's red", f, i, cen[0], cen[1], cen[2], cen[3]);
        for (int k = 0; k < 4; k++) {
            const uint8_t *q = k == 0 ? cor : k == 1 ? far : tip;
            int dev = 0; for (int j = 0; j < 4; j++) { int df = (int)q[j] - (int)clr[j]; if (df < -1 || df > 1) dev = 1; }
            CHECK(!dev, "frame %d image %d: background %02x%02x%02x%02x, want %02x%02x%02x%02x", f, i, q[0], q[1], q[2], q[3], clr[0], clr[1], clr[2], clr[3]);
        }
        int red_n = 0;
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) if (!memcmp(BPX(buf[i], x, y), red, 4)) red_n++;
        CHECK(red_n > 1200 && red_n < 1420, "frame %d: triangle covers %d pixels", f, red_n);
        int pad_bad = 0;                                         /* what is not the image: the row padding and the tail of the buffer stay as they were */
        for (int y = 0; y < H; y++) for (int x = W * 4; x < stride * 4; x++) if (buf[i][(size_t)y * stride * 4 + x] != 0x77) pad_bad++;
        for (size_t k = (size_t)stride * H * 4; k < noteoff; k++) if (buf[i][k] != 0x77) pad_bad++;
        CHECK(!pad_bad, "frame %d: %d bytes outside the image were written", f, pad_bad);
        {   /* SurfaceFlinger sees a frame only through the buffer's count of writes: every frame must bump it, once */
            const struct meta_note *mn = (const struct meta_note *)(buf[i] + noteoff);
            const uint64_t want = (uint64_t)(f / NIMG) + 1;
            CHECK(mn->magic == META_NOTE && mn->pad[0] == want, "frame %d image %d: write counter %llu, want %llu (a frame without it is never shown)", f, i, (unsigned long long)mn->pad[0], (unsigned long long)want);
        }
        if (f < NIMG - 1) for (int j = f + 1; j < NIMG; j++) { int ok = 1; for (size_t k = 0; k < noteoff; k++) if (buf[j][k] != 0x77) { ok = 0; break; } CHECK(ok, "frame %d wrote into the buffer of image %d", f, j); }
    }

    /* what must be refused, with the connection still there afterwards */
    VkImage plain; VkImageCreateInfo pii = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, 0, 0, VK_IMAGE_TYPE_2D, fmt, { 8, 8, 1 }, 1, 1,
        VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL, VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
    VKOK(vkCreateImage(d->dev, &pii, 0, &plain));
    int fd = 0;
    VkResult r = release(d->q, 0, 0, plain, &fd);
    CHECK(r != VK_SUCCESS && fd == -1, "releasing an image that is no swapchain image: %d", (int)r);
    VkSemaphore many[65]; for (int i = 0; i < 65; i++) many[i] = done;
    r = release(d->q, 65, many, img[0], &fd);
    CHECK(r != VK_SUCCESS, "releasing with 65 semaphores: %d", (int)r);
    VKOK(vkDeviceWaitIdle(d->dev));
    vkDestroyImage(d->dev, plain, 0);

    vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
    vkDestroyFence(d->dev, afence, 0); vkDestroySemaphore(d->dev, acq, 0); vkDestroySemaphore(d->dev, done, 0);
    for (int i = 0; i < NIMG; i++) { vkDestroyFramebuffer(d->dev, fb[i], 0); vkDestroyImageView(d->dev, view[i], 0); vkDestroyImage(d->dev, img[i], 0); free(buf[i]); }
    vkDestroyPipeline(d->dev, pipe, 0); vkDestroyPipelineLayout(d->dev, pl, 0);
    vkDestroyShaderModule(d->dev, vsm, 0); vkDestroyShaderModule(d->dev, fsm, 0); vkDestroyRenderPass(d->dev, rp, 0);
}

/* ---- what comes back when a call fails, and that the connection lives on ---- */
/* Skia (hwui over Vulkan) resets its command pool every frame and records into the SAME command buffers again: a pool reset does not free them,
 * the host must keep their handles (it forgot them once: every vkBeginCommandBuffer after the first reset answered VK_ERROR_INITIALIZATION_FAILED) */
static void pool_reset_case(Dev *d) {
    VkCommandPoolCreateInfo pi = { VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, 0, 0, g_qf };
    VkCommandPool pool; VKOK(vkCreateCommandPool(d->dev, &pi, 0, &pool));
    VkCommandBufferAllocateInfo ai = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, 0, pool, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 2 };
    VkCommandBuffer cb[2]; VKOK(vkAllocateCommandBuffers(d->dev, &ai, cb));
    VkFenceCreateInfo fi = { VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence f; VKOK(vkCreateFence(d->dev, &fi, 0, &f));
    for (int round = 0; round < 4; round++) {
        for (int i = 0; i < 2; i++) {
            VkCommandBufferBeginInfo bi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, 0, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT };
            VkResult r = vkBeginCommandBuffer(cb[i], &bi);
            CHECK(r == VK_SUCCESS, "round %d: vkBeginCommandBuffer after a pool reset -> %d", round, (int)r);
            r = vkEndCommandBuffer(cb[i]);
            CHECK(r == VK_SUCCESS, "round %d: vkEndCommandBuffer -> %d", round, (int)r);
        }
        VkSubmitInfo si = { VK_STRUCTURE_TYPE_SUBMIT_INFO }; si.commandBufferCount = 2; si.pCommandBuffers = cb;
        VkResult r = vkQueueSubmit(d->q, 1, &si, f);
        CHECK(r == VK_SUCCESS, "round %d: vkQueueSubmit -> %d", round, (int)r);
        r = vkWaitForFences(d->dev, 1, &f, VK_TRUE, 5000000000ull);
        CHECK(r == VK_SUCCESS, "round %d: fence wait -> %d", round, (int)r);
        VKOK(vkResetFences(d->dev, 1, &f));
        r = vkResetCommandPool(d->dev, pool, 0);
        CHECK(r == VK_SUCCESS, "round %d: vkResetCommandPool -> %d", round, (int)r);
    }
    vkDestroyFence(d->dev, f, 0);
    vkFreeCommandBuffers(d->dev, pool, 2, cb);
    vkDestroyCommandPool(d->dev, pool, 0);
}

static void error_case(Dev *d) {
    VkFenceCreateInfo fi = { VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence f; VKOK(vkCreateFence(d->dev, &fi, 0, &f));
    CHECK(vkGetFenceStatus(d->dev, f) == VK_NOT_READY, "new fence is not ready");
    VkResult r = vkWaitForFences(d->dev, 1, &f, VK_TRUE, 1000000);
    CHECK(r == VK_TIMEOUT, "wait on an unsignalled fence: %d, want VK_TIMEOUT", (int)r);
    vkDestroyFence(d->dev, f, 0);
    VkMemoryAllocateInfo ai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, 0, 1ull << 62, 0 };
    VkDeviceMemory m = 0;
    r = vkAllocateMemory(d->dev, &ai, 0, &m);
    /* (a driver that maps lazily, lavapipe, says yes: then the result is a handle to free, otherwise it is the driver's own error) */
    CHECK(r == VK_SUCCESS || r == VK_ERROR_OUT_OF_DEVICE_MEMORY || r == VK_ERROR_OUT_OF_HOST_MEMORY, "a 4 EiB allocation: %d", (int)r);
    if (r == VK_SUCCESS) vkFreeMemory(d->dev, m, 0);
    r = vkMapMemory(d->dev, 0, 0, 16, 0, (void *[]){ 0 });
    CHECK(r != VK_SUCCESS, "mapping VK_NULL_HANDLE succeeded");
    VkFenceCreateInfo again = { VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VKOK(vkCreateFence(d->dev, &again, 0, &f));       /* still alive */
    vkDestroyFence(d->dev, f, 0);
}

static void instance_case(PFN_vkGetInstanceProcAddr gipa) {
    /* creating an instance with an extension and a layer the guest does not offer: the guest drops them and still gives Vulkan 1.0 */
    uint32_t n = 99; VkExtensionProperties ep[4];
    VKOK(vkEnumerateInstanceExtensionProperties(0, &n, 0)); CHECK(n == 4, "the guest offers %u instance extensions, want the 4 that stand for Vulkan 1.1's queries", n);
    n = 4; memset(ep, 0, sizeof ep);
    VKOK(vkEnumerateInstanceExtensionProperties(0, &n, ep));
    CHECK(n == 4 && !strcmp(ep[0].extensionName, "VK_KHR_get_physical_device_properties2") && ep[0].specVersion == 2, "instance extension 0 is '%s' %u", ep[0].extensionName, ep[0].specVersion);
    { n = 2; VkResult xr = vkEnumerateInstanceExtensionProperties(0, &n, ep); CHECK(xr == VK_INCOMPLETE && n == 2, "a short array of instance extensions: %d, %u", (int)xr, n); }
    n = 99; VKOK(vkEnumerateInstanceLayerProperties(&n, 0)); CHECK(n == 0, "the guest offers %u layers", n);
    CHECK(vkEnumerateInstanceExtensionProperties("VK_LAYER_x", &n, 0) == VK_ERROR_LAYER_NOT_PRESENT, "a layer's extensions");
    const char *exts[1] = { "VK_KHR_surface" };
    VkApplicationInfo app = { VK_STRUCTURE_TYPE_APPLICATION_INFO, 0, "e2e", 1, "none", 1, VK_API_VERSION_1_0 };
    VkInstanceCreateInfo ci = { VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, 0, 0, &app, 0, 0, 1, exts };
    VkInstance probe; VKOK(vkCreateInstance(&ci, 0, &probe));
    load(gipa, probe);
    vkDestroyInstance(probe, 0);

    VkInstanceCreateInfo ci2 = { VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, 0, 0, &app };
    VKOK(vkCreateInstance(&ci2, 0, &g_inst));
    load(gipa, g_inst);
    uint32_t cnt = 0;
    VKOK(vkEnumeratePhysicalDevices(g_inst, &cnt, 0));
    CHECK(cnt >= 1, "no physical device (%u)", cnt);
    if (cnt < 1) die();
    VkPhysicalDevice *pds = (VkPhysicalDevice *)calloc(cnt, sizeof *pds);
    uint32_t one = 1;
    VkResult r = vkEnumeratePhysicalDevices(g_inst, &one, pds);
    CHECK(r == (cnt > 1 ? VK_INCOMPLETE : VK_SUCCESS) && one == 1, "a short array: %d, count %u", (int)r, one);
    VKOK(vkEnumeratePhysicalDevices(g_inst, &cnt, pds));
    g_pd = pds[0]; free(pds);
    VkPhysicalDeviceProperties pr; vkGetPhysicalDeviceProperties(g_pd, &pr);
    CHECK(VK_VERSION_MAJOR(pr.apiVersion) == 1 && VK_VERSION_MINOR(pr.apiVersion) == want_minor(), "apiVersion %u.%u, the guest shows 1.%u", VK_VERSION_MAJOR(pr.apiVersion), VK_VERSION_MINOR(pr.apiVersion), want_minor());
    CHECK(pr.deviceName[0] && pr.limits.maxImageDimension2D >= 4096 && pr.limits.maxComputeWorkGroupInvocations >= 128, "properties came back empty: '%s' %u", pr.deviceName, pr.limits.maxImageDimension2D);
    fprintf(stderr, "e2e: device '%s' vendor %#x device %#x\n", pr.deviceName, pr.vendorID, pr.deviceID);
    if (g_expect.on) {
        size_t nl = strlen(g_expect.name); if (nl > VK_MAX_PHYSICAL_DEVICE_NAME_SIZE - 1) nl = VK_MAX_PHYSICAL_DEVICE_NAME_SIZE - 1;
        CHECK(pr.vendorID == g_expect.vendor && pr.deviceID == g_expect.device && pr.driverVersion == g_expect.driver && (unsigned)pr.deviceType == g_expect.type,
              "identity: vendor %#x device %#x driver %#x type %d, want %#x %#x %#x %u", pr.vendorID, pr.deviceID, pr.driverVersion, (int)pr.deviceType, g_expect.vendor, g_expect.device, g_expect.driver, g_expect.type);
        CHECK(strlen(pr.deviceName) == nl && !strncmp(pr.deviceName, g_expect.name, nl), "identity: device name '%s' (%zu bytes), want '%s' cut to %zu bytes", pr.deviceName, strlen(pr.deviceName), g_expect.name, nl);
        CHECK(VK_VERSION_MAJOR(pr.apiVersion) == 1 && VK_VERSION_MINOR(pr.apiVersion) == want_minor() && pr.limits.maxImageDimension2D >= 4096 && pr.limits.maxComputeWorkGroupInvocations >= 128,
              "identity: the rest of the properties must stay the GPU's (api %u.%u, max image %u)", VK_VERSION_MAJOR(pr.apiVersion), VK_VERSION_MINOR(pr.apiVersion), pr.limits.maxImageDimension2D);
    }
    VkPhysicalDeviceFeatures ft; vkGetPhysicalDeviceFeatures(g_pd, &ft);
    CHECK(!ft.sparseBinding && !ft.sparseResidencyBuffer && !ft.sparseResidencyImage2D && !ft.sparseResidencyAliased, "sparse features are shown");
    /* the device extensions: VK_ANDROID_native_buffer first; with Vulkan 1.1 shown, the ones hwui's Vulkan looks for by name (sync fds above all) */
    n = 99; VKOK(vkEnumerateDeviceExtensionProperties(g_pd, 0, &n, 0));
    CHECK(n >= 1 && n < 64, "the guest offers %u device extensions", n);
    { VkExtensionProperties dx[64]; uint32_t one = 1, zero = 0, all = 64; memset(dx, 0, sizeof dx);
      VkResult xr1 = vkEnumerateDeviceExtensionProperties(g_pd, 0, &one, dx);
      CHECK((n == 1 ? xr1 == VK_SUCCESS : xr1 == VK_INCOMPLETE) && one == 1 && !strcmp(dx[0].extensionName, "VK_ANDROID_native_buffer"), "device extension '%s' (%d)", dx[0].extensionName, (int)xr1);
      VKOK(vkEnumerateDeviceExtensionProperties(g_pd, 0, &all, dx));
      CHECK(all == n, "the second call of the two-call idiom gave %u, the first %u", all, n);
      int fd = 0, sem = 0, ahb = 0;
      for (uint32_t i = 0; i < all; i++) { if (!strcmp(dx[i].extensionName, "VK_KHR_external_semaphore_fd")) fd = 1; if (!strcmp(dx[i].extensionName, "VK_KHR_external_semaphore")) sem = 1;
          if (!strcmp(dx[i].extensionName, "VK_ANDROID_external_memory_android_hardware_buffer")) ahb = 1; }
      CHECK(want_minor() == 1 ? (fd && sem) : (!fd && !sem), "VK_KHR_external_semaphore(_fd) %d %d with Vulkan 1.%u shown", sem, fd, want_minor());
      CHECK(!ahb, "VK_ANDROID_external_memory_android_hardware_buffer is offered with no libnativewindow behind it");
      VkResult xr = vkEnumerateDeviceExtensionProperties(g_pd, 0, &zero, dx);
      CHECK(xr == (n ? VK_INCOMPLETE : VK_SUCCESS) && zero == 0, "a zero-sized array for the extensions: %d, %u", (int)xr, zero); }
    vkGetPhysicalDeviceMemoryProperties(g_pd, &g_mp);
    CHECK(g_mp.memoryTypeCount > 0 && g_mp.memoryHeapCount > 0, "memory properties");
    uint32_t qn = 0; vkGetPhysicalDeviceQueueFamilyProperties(g_pd, &qn, 0);
    CHECK(qn > 0, "queue families");
    VkQueueFamilyProperties *qp = (VkQueueFamilyProperties *)calloc(qn, sizeof *qp);
    vkGetPhysicalDeviceQueueFamilyProperties(g_pd, &qn, qp);
    g_qf = qn;
    for (uint32_t i = 0; i < qn; i++) {
        CHECK(!(qp[i].queueFlags & VK_QUEUE_SPARSE_BINDING_BIT), "family %u offers sparse binding", i);
        if (g_qf == qn && (qp[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) && (qp[i].queueFlags & VK_QUEUE_COMPUTE_BIT)) g_qf = i;
    }
    free(qp);
    if (g_qf == qn) { fprintf(stderr, "e2e: no graphics+compute queue family\n"); die(); }
}

/* the version the guest shows: 1.1 from Android 9 (API 28), 1.0 below; the desktop build reads VKB_TEST_SDK (34 when unset) */

/* ---- what Android's loader needs of a 1.0 driver ----
 * The loader tells every program the instance is 1.1+ and forwards vkGetPhysicalDeviceProperties2 / Features2 / ... to the driver's function (core name, or the
 * _KHR name) without checking it is there: a driver without them is called through a null pointer (seen on Android 17: Chrome's GPU process and a sample app
 * died at pc 0 inside libvulkan.so GetPhysicalDeviceProperties2 / GetPhysicalDeviceFeatures2). So every name must resolve, and what it fills in must be right. */
static void vk11_case(PFN_vkGetInstanceProcAddr gipa) {
    static const char *const core[] = { "vkGetPhysicalDeviceProperties2", "vkGetPhysicalDeviceFeatures2", "vkGetPhysicalDeviceFormatProperties2",
        "vkGetPhysicalDeviceImageFormatProperties2", "vkGetPhysicalDeviceQueueFamilyProperties2", "vkGetPhysicalDeviceMemoryProperties2",
        "vkGetPhysicalDeviceSparseImageFormatProperties2", "vkGetPhysicalDeviceExternalBufferProperties", "vkGetPhysicalDeviceExternalSemaphoreProperties",
        "vkGetPhysicalDeviceExternalFenceProperties", "vkEnumeratePhysicalDeviceGroups" };
    for (size_t i = 0; i < sizeof core / sizeof core[0]; i++) {
        char khr[96]; snprintf(khr, sizeof khr, "%sKHR", core[i]);
        PFN_vkVoidFunction a = gipa(g_inst, core[i]), b = gipa(g_inst, khr);
        CHECK(a != 0, "the driver has no %s (the loader would call a null pointer)", core[i]);
        CHECK(b != 0, "the driver has no %s (the loader would call a null pointer)", khr);
        CHECK(a == b, "%s and %s are not the same function", core[i], khr);
    }
    PFN_vkGetPhysicalDeviceProperties2 gp2 = (PFN_vkGetPhysicalDeviceProperties2)gipa(g_inst, "vkGetPhysicalDeviceProperties2");
    PFN_vkGetPhysicalDeviceFeatures2 gf2 = (PFN_vkGetPhysicalDeviceFeatures2)gipa(g_inst, "vkGetPhysicalDeviceFeatures2");
    PFN_vkGetPhysicalDeviceFormatProperties2 gfp2 = (PFN_vkGetPhysicalDeviceFormatProperties2)gipa(g_inst, "vkGetPhysicalDeviceFormatProperties2");
    PFN_vkGetPhysicalDeviceImageFormatProperties2 gifp2 = (PFN_vkGetPhysicalDeviceImageFormatProperties2)gipa(g_inst, "vkGetPhysicalDeviceImageFormatProperties2");
    PFN_vkGetPhysicalDeviceQueueFamilyProperties2 gq2 = (PFN_vkGetPhysicalDeviceQueueFamilyProperties2)gipa(g_inst, "vkGetPhysicalDeviceQueueFamilyProperties2");
    PFN_vkGetPhysicalDeviceMemoryProperties2 gm2 = (PFN_vkGetPhysicalDeviceMemoryProperties2)gipa(g_inst, "vkGetPhysicalDeviceMemoryProperties2");
    PFN_vkGetPhysicalDeviceSparseImageFormatProperties2 gs2 = (PFN_vkGetPhysicalDeviceSparseImageFormatProperties2)gipa(g_inst, "vkGetPhysicalDeviceSparseImageFormatProperties2");
    PFN_vkGetPhysicalDeviceExternalBufferProperties geb = (PFN_vkGetPhysicalDeviceExternalBufferProperties)gipa(g_inst, "vkGetPhysicalDeviceExternalBufferProperties");
    PFN_vkGetPhysicalDeviceExternalSemaphoreProperties ges = (PFN_vkGetPhysicalDeviceExternalSemaphoreProperties)gipa(g_inst, "vkGetPhysicalDeviceExternalSemaphoreProperties");
    PFN_vkGetPhysicalDeviceExternalFenceProperties gef = (PFN_vkGetPhysicalDeviceExternalFenceProperties)gipa(g_inst, "vkGetPhysicalDeviceExternalFenceProperties");
    PFN_vkEnumeratePhysicalDeviceGroups egr = (PFN_vkEnumeratePhysicalDeviceGroups)gipa(g_inst, "vkEnumeratePhysicalDeviceGroups");
    PFN_vkGetPhysicalDeviceFormatProperties gfp = (PFN_vkGetPhysicalDeviceFormatProperties)gipa(g_inst, "vkGetPhysicalDeviceFormatProperties");
    if (!gp2 || !gf2 || !gfp2 || !gifp2 || !gq2 || !gm2 || !gs2 || !geb || !ges || !gef || !egr || !gfp) return;

    /* Properties2: the 1.0 part is the 1.0 answer; a structure chained behind it that the driver does not know is left exactly as the program made it */
    VkPhysicalDeviceProperties pr; vkGetPhysicalDeviceProperties(g_pd, &pr);
    VkPhysicalDeviceDriverProperties idp; memset(&idp, 0xAB, sizeof idp); idp.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES; idp.pNext = 0;   /* (1.2: not one of 1.1's) */
    VkPhysicalDeviceDriverProperties idp0 = idp;
    VkPhysicalDeviceMultiviewProperties mv; memset(&mv, 0xAB, sizeof mv); mv.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MULTIVIEW_PROPERTIES; mv.pNext = &idp;
    VkPhysicalDeviceProperties2 p2; memset(&p2, 0xCD, sizeof p2); p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2; p2.pNext = &mv;
    gp2(g_pd, &p2);
    CHECK(mv.sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MULTIVIEW_PROPERTIES && mv.pNext == &idp && !mv.maxMultiviewViewCount && !mv.maxMultiviewInstanceIndex, "a Vulkan 1.1 structure chained to Properties2 is not cleared (multiview)");
    CHECK(!strcmp(p2.properties.deviceName, pr.deviceName) && p2.properties.apiVersion == pr.apiVersion && p2.properties.limits.maxImageDimension2D == pr.limits.maxImageDimension2D, "Properties2 differs from Properties");
    CHECK(VK_VERSION_MAJOR(p2.properties.apiVersion) == 1 && VK_VERSION_MINOR(p2.properties.apiVersion) == want_minor(), "Properties2 apiVersion %u.%u, the guest shows 1.%u", VK_VERSION_MAJOR(p2.properties.apiVersion), VK_VERSION_MINOR(p2.properties.apiVersion), want_minor());
    CHECK(p2.sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2 && p2.pNext == &mv && !memcmp(&idp, &idp0, sizeof idp), "Properties2 changed the sType / pNext or a chained structure it does not know");
    gp2(g_pd, 0);                                                         /* (must not crash) */

    VkPhysicalDeviceFeatures ft; vkGetPhysicalDeviceFeatures(g_pd, &ft);
    VkPhysicalDeviceFeatures2 f2; memset(&f2, 0xCD, sizeof f2); f2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2; f2.pNext = 0;
    gf2(g_pd, &f2);
    CHECK(!memcmp(&f2.features, &ft, sizeof ft), "Features2 differs from Features");
    CHECK(!f2.features.sparseBinding && !f2.features.sparseResidencyBuffer && !f2.features.sparseResidencyImage2D && !f2.features.sparseResidencyAliased, "Features2 shows sparse features");
    CHECK(f2.sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2 && f2.pNext == 0, "Features2 changed sType / pNext");

    VkFormatProperties fp; gfp(g_pd, VK_FORMAT_R8G8B8A8_UNORM, &fp);
    VkFormatProperties2 fp2; memset(&fp2, 0, sizeof fp2); fp2.sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2;
    gfp2(g_pd, VK_FORMAT_R8G8B8A8_UNORM, &fp2);
    CHECK(!memcmp(&fp2.formatProperties, &fp, sizeof fp) && (fp2.formatProperties.optimalTilingFeatures & VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT), "FormatProperties2 differs from FormatProperties (or R8G8B8A8 cannot be rendered to)");

    VkPhysicalDeviceImageFormatInfo2 ii; memset(&ii, 0, sizeof ii); ii.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2;
    ii.format = VK_FORMAT_R8G8B8A8_UNORM; ii.type = VK_IMAGE_TYPE_2D; ii.tiling = VK_IMAGE_TILING_OPTIMAL; ii.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    VkExternalImageFormatProperties eo; memset(&eo, 0xEE, sizeof eo); eo.sType = VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES; eo.pNext = 0;
    VkImageFormatProperties2 ip2; memset(&ip2, 0, sizeof ip2); ip2.sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2; ip2.pNext = &eo;
    VkResult r = gifp2(g_pd, &ii, &ip2);
    CHECK(r == VK_SUCCESS && ip2.imageFormatProperties.maxExtent.width >= 4096, "ImageFormatProperties2: %d, max width %u", (int)r, ip2.imageFormatProperties.maxExtent.width);
    CHECK(!eo.externalMemoryProperties.externalMemoryFeatures && !eo.externalMemoryProperties.compatibleHandleTypes && !eo.externalMemoryProperties.exportFromImportedHandleTypes, "an external-memory answer for a query that asked for none");
    VkPhysicalDeviceExternalImageFormatInfo ei; memset(&ei, 0, sizeof ei); ei.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO;
    ei.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT; ii.pNext = &ei;
    r = gifp2(g_pd, &ii, &ip2);
    CHECK(r == VK_ERROR_FORMAT_NOT_SUPPORTED, "ImageFormatProperties2 with an external handle type: %d, want VK_ERROR_FORMAT_NOT_SUPPORTED", (int)r);
    ii.pNext = 0;
    CHECK(gifp2(g_pd, 0, &ip2) != VK_SUCCESS && gifp2(g_pd, &ii, 0) != VK_SUCCESS, "ImageFormatProperties2 with a null argument");

    /* QueueFamilyProperties2: the count, a full array, a short one */
    uint32_t qn1 = 0, qn2 = 0; vkGetPhysicalDeviceQueueFamilyProperties(g_pd, &qn1, 0); gq2(g_pd, &qn2, 0);
    CHECK(qn1 > 0 && qn1 == qn2, "QueueFamilyProperties2 count %u, 1.0 count %u", qn2, qn1);
    VkQueueFamilyProperties *q1 = (VkQueueFamilyProperties *)calloc(qn1, sizeof *q1);
    VkQueueFamilyProperties2 *q2 = (VkQueueFamilyProperties2 *)calloc(qn1 + 1, sizeof *q2);
    for (uint32_t i = 0; i < qn1 + 1; i++) q2[i].sType = VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2;
    vkGetPhysicalDeviceQueueFamilyProperties(g_pd, &qn1, q1);
    uint32_t want = qn1 + 1; gq2(g_pd, &want, q2);                       /* more room than families: the count comes back as the number of families */
    CHECK(want == qn1, "QueueFamilyProperties2 into a larger array: count %u, want %u", want, qn1);
    for (uint32_t i = 0; i < qn1; i++) CHECK(!memcmp(&q2[i].queueFamilyProperties, &q1[i], sizeof q1[i]) && q2[i].sType == VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2, "queue family %u differs", i);
    CHECK(!(q2[0].queueFamilyProperties.queueFlags & VK_QUEUE_SPARSE_BINDING_BIT), "QueueFamilyProperties2 offers sparse binding");
    { uint32_t one = 1; VkQueueFamilyProperties2 s; memset(&s, 0, sizeof s); s.sType = VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2; gq2(g_pd, &one, &s);
        CHECK(one == 1 && !memcmp(&s.queueFamilyProperties, &q1[0], sizeof q1[0]), "QueueFamilyProperties2 into an array of 1: count %u", one);
        uint32_t zero = 0; gq2(g_pd, &zero, &s); CHECK(zero == 0, "QueueFamilyProperties2 into an array of 0: count %u", zero); }
    free(q1); free(q2);

    VkPhysicalDeviceMemoryProperties2 m2; memset(&m2, 0, sizeof m2); m2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_PROPERTIES_2;
    gm2(g_pd, &m2);
    CHECK(m2.memoryProperties.memoryTypeCount == g_mp.memoryTypeCount && m2.memoryProperties.memoryHeapCount == g_mp.memoryHeapCount && !memcmp(m2.memoryProperties.memoryTypes, g_mp.memoryTypes, sizeof g_mp.memoryTypes), "MemoryProperties2 differs from MemoryProperties");

    uint32_t sn = 77; gs2(g_pd, 0, &sn, 0); CHECK(sn == 0, "SparseImageFormatProperties2: %u, no sparse resources are offered", sn);

    VkPhysicalDeviceExternalBufferInfo bi; memset(&bi, 0, sizeof bi); bi.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_BUFFER_INFO; bi.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT; bi.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
    VkExternalBufferProperties bp; memset(&bp, 0xEE, sizeof bp); bp.sType = VK_STRUCTURE_TYPE_EXTERNAL_BUFFER_PROPERTIES; bp.pNext = 0;
    geb(g_pd, &bi, &bp);
    CHECK(bp.externalMemoryProperties.externalMemoryFeatures == 0 && bp.externalMemoryProperties.exportFromImportedHandleTypes == 0 && bp.externalMemoryProperties.compatibleHandleTypes == (VkExternalMemoryHandleTypeFlags)bi.handleType, "ExternalBufferProperties offers something: %x %x %x", bp.externalMemoryProperties.externalMemoryFeatures, bp.externalMemoryProperties.exportFromImportedHandleTypes, bp.externalMemoryProperties.compatibleHandleTypes);
    VkPhysicalDeviceExternalSemaphoreInfo si; memset(&si, 0, sizeof si); si.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO; si.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_FD_BIT;
    VkExternalSemaphoreProperties sp; memset(&sp, 0xEE, sizeof sp); sp.sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES; sp.pNext = 0;
    ges(g_pd, &si, &sp);
    CHECK(sp.externalSemaphoreFeatures == 0 && sp.exportFromImportedHandleTypes == 0 && sp.compatibleHandleTypes == (VkExternalSemaphoreHandleTypeFlags)si.handleType, "ExternalSemaphoreProperties offers something");
    VkPhysicalDeviceExternalFenceInfo fi; memset(&fi, 0, sizeof fi); fi.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_FENCE_INFO; fi.handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_OPAQUE_FD_BIT;
    VkExternalFenceProperties fnp; memset(&fnp, 0xEE, sizeof fnp); fnp.sType = VK_STRUCTURE_TYPE_EXTERNAL_FENCE_PROPERTIES; fnp.pNext = 0;
    gef(g_pd, &fi, &fnp);
    CHECK(fnp.externalFenceFeatures == 0 && fnp.exportFromImportedHandleTypes == 0 && fnp.compatibleHandleTypes == (VkExternalFenceHandleTypeFlags)fi.handleType, "ExternalFenceProperties offers something");

    /* device groups: every physical device alone in its own group */
    uint32_t ndev = 0; VKOK(vkEnumeratePhysicalDevices(g_inst, &ndev, 0));
    uint32_t ng = 0; VKOK(egr(g_inst, &ng, 0));
    CHECK(ng == ndev, "EnumeratePhysicalDeviceGroups count %u, devices %u", ng, ndev);
    VkPhysicalDeviceGroupProperties *gp = (VkPhysicalDeviceGroupProperties *)calloc(ng + 1, sizeof *gp);
    for (uint32_t i = 0; i < ng + 1; i++) gp[i].sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GROUP_PROPERTIES;
    uint32_t gn = ng + 1; VKOK(egr(g_inst, &gn, gp));
    CHECK(gn == ng, "EnumeratePhysicalDeviceGroups into a larger array: %u, want %u", gn, ng);
    VkPhysicalDevice *all = (VkPhysicalDevice *)calloc(ndev, sizeof *all); uint32_t an = ndev; VKOK(vkEnumeratePhysicalDevices(g_inst, &an, all));
    for (uint32_t i = 0; i < ng; i++) CHECK(gp[i].physicalDeviceCount == 1 && gp[i].physicalDevices[0] == all[i] && gp[i].subsetAllocation == VK_FALSE && gp[i].sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GROUP_PROPERTIES, "group %u is not its device alone", i);
    uint32_t none = 0; r = egr(g_inst, &none, gp); CHECK(r == VK_INCOMPLETE && none == 0, "EnumeratePhysicalDeviceGroups into an array of 0: %d, %u", (int)r, none);
    CHECK(egr(g_inst, 0, gp) != VK_SUCCESS, "EnumeratePhysicalDeviceGroups with a null count");
    free(gp); free(all);
}

/* ---- every Vulkan 1.0 device command ----
 * Android's loader asks the driver for ALL of them when a program makes a device, and fails vkCreateDevice (VK_ERROR_INITIALIZATION_FAILED) when one is
 * missing: seen on Android 17 as "E vulkan: missing dev proc: vkGetDeviceMemoryCommitment" ... (22 of them: events, queries, sparse, pipeline cache data,
 * render area granularity), after which every Vulkan program drew nothing. The list is the registry's (tests/core10_device.inc, written by gen.py). */
static const char *const core10_device[] = {
#include "core10_device.inc"
};
static void loader_case(PFN_vkGetInstanceProcAddr gipa, Dev *d) {
    PFN_vkGetDeviceProcAddr gdpa = (PFN_vkGetDeviceProcAddr)gipa(g_inst, "vkGetDeviceProcAddr");
    CHECK(gdpa != 0, "no vkGetDeviceProcAddr");
    if (!gdpa) return;
    int missing = 0;
    for (size_t i = 0; i < sizeof core10_device / sizeof core10_device[0]; i++) {
        PFN_vkVoidFunction a = gipa(g_inst, core10_device[i]), b = gdpa(d->dev, core10_device[i]);
        if (!a || !b) { missing++; fprintf(stderr, "e2e: missing dev proc: %s\n", core10_device[i]); }
        CHECK(a != 0, "vkGetInstanceProcAddr has no %s (Android's loader would fail vkCreateDevice)", core10_device[i]);
        CHECK(b != 0, "vkGetDeviceProcAddr has no %s (Android's loader would fail vkCreateDevice)", core10_device[i]);
        CHECK(a == b, "%s differs between the instance and the device query", core10_device[i]);
    }
    CHECK(!missing, "%d of %zu Vulkan 1.0 device commands are missing", missing, sizeof core10_device / sizeof core10_device[0]);
    /* Vulkan 1.1's device commands: the driver says 1.1 on Android 9+, so a loader / program may ask for any of them */
    static const char *const core11_device[] = { "vkBindBufferMemory2", "vkBindImageMemory2", "vkGetImageMemoryRequirements2", "vkGetBufferMemoryRequirements2",
        "vkGetImageSparseMemoryRequirements2", "vkTrimCommandPool", "vkGetDeviceQueue2", "vkGetDeviceGroupPeerMemoryFeatures", "vkCmdSetDeviceMask", "vkCmdDispatchBase",
        "vkCreateSamplerYcbcrConversion", "vkDestroySamplerYcbcrConversion", "vkGetDescriptorSetLayoutSupport", "vkCreateDescriptorUpdateTemplate",
        "vkDestroyDescriptorUpdateTemplate", "vkUpdateDescriptorSetWithTemplate" };
    for (size_t i = 0; i < sizeof core11_device / sizeof core11_device[0]; i++) {
        CHECK(gipa(g_inst, core11_device[i]) != 0 && gdpa(d->dev, core11_device[i]) != 0, "Vulkan 1.1 device command %s is missing", core11_device[i]);
    }
    PFN_vkEnumerateInstanceVersion eiv = (PFN_vkEnumerateInstanceVersion)gipa(0, "vkEnumerateInstanceVersion");
    uint32_t iv = 0;
    CHECK(eiv && eiv(&iv) == VK_SUCCESS && VK_VERSION_MAJOR(iv) == 1 && VK_VERSION_MINOR(iv) == want_minor(), "vkEnumerateInstanceVersion is %u.%u, expected 1.%u", VK_VERSION_MAJOR(iv), VK_VERSION_MINOR(iv), want_minor());
    PFN_vkGetImageMemoryRequirements2 gir2 = (PFN_vkGetImageMemoryRequirements2)gipa(g_inst, "vkGetImageMemoryRequirements2");
    PFN_vkGetDeviceQueue2 gdq2 = (PFN_vkGetDeviceQueue2)gipa(g_inst, "vkGetDeviceQueue2");
    if (gdq2) {
        VkDeviceQueueInfo2 qi = { VK_STRUCTURE_TYPE_DEVICE_QUEUE_INFO_2, 0, 0, 0, 0 };
        VkQueue q = 0; gdq2(d->dev, &qi, &q);
        CHECK(q != 0, "vkGetDeviceQueue2 returned no queue");
    }
    (void)gir2;
}

/* the commands that were missing: events, queries, memory commitment, render area granularity, pipeline cache data and merging, sparse (not offered) */
static void extras_case(PFN_vkGetInstanceProcAddr gipa, Dev *d) {
#define GET(n) PFN_##n n = (PFN_##n)gipa(g_inst, #n); if (!n) { CHECK(0, "no " #n); return; }
    GET(vkCreateEvent) GET(vkDestroyEvent) GET(vkGetEventStatus) GET(vkSetEvent) GET(vkResetEvent)
    GET(vkCmdSetEvent) GET(vkCmdResetEvent) GET(vkCmdWaitEvents)
    GET(vkCreateQueryPool) GET(vkDestroyQueryPool) GET(vkGetQueryPoolResults)
    GET(vkCmdResetQueryPool) GET(vkCmdWriteTimestamp) GET(vkCmdCopyQueryPoolResults) GET(vkCmdBeginQuery) GET(vkCmdEndQuery)
    GET(vkGetDeviceMemoryCommitment) GET(vkGetRenderAreaGranularity)
    GET(vkCreatePipelineCache) GET(vkDestroyPipelineCache) GET(vkGetPipelineCacheData) GET(vkMergePipelineCaches)
    GET(vkGetImageSparseMemoryRequirements) GET(vkQueueBindSparse)
#undef GET
    /* events: set and reset from the host side of the API, and from the queue */
    VkEventCreateInfo ei = { VK_STRUCTURE_TYPE_EVENT_CREATE_INFO };
    VkEvent ev, ev2; VKOK(vkCreateEvent(d->dev, &ei, 0, &ev)); VKOK(vkCreateEvent(d->dev, &ei, 0, &ev2));
    CHECK(vkGetEventStatus(d->dev, ev) == VK_EVENT_RESET, "a new event is not reset");
    VKOK(vkSetEvent(d->dev, ev));   CHECK(vkGetEventStatus(d->dev, ev) == VK_EVENT_SET, "vkSetEvent did not set it");
    VKOK(vkResetEvent(d->dev, ev)); CHECK(vkGetEventStatus(d->dev, ev) == VK_EVENT_RESET, "vkResetEvent did not reset it");
    Buf b = make_buf(d, 4096, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
    { /* the queue sets ev2, waits on ev (set by the host API first), and only then fills the buffer */
        VKOK(vkSetEvent(d->dev, ev));
        VkCommandBuffer cb = new_cb(d);
        VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        VKOK(vkBeginCommandBuffer(cb, &bgi));
        vkCmdSetEvent(cb, ev2, VK_PIPELINE_STAGE_TRANSFER_BIT);
        VkMemoryBarrier mb = { VK_STRUCTURE_TYPE_MEMORY_BARRIER, 0, VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_TRANSFER_WRITE_BIT };
        vkCmdWaitEvents(cb, 1, &ev, VK_PIPELINE_STAGE_HOST_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 1, &mb, 0, 0, 0, 0);
        vkCmdFillBuffer(cb, b.buf, 0, VK_WHOLE_SIZE, 0x5A5A5A5Au);
        vkCmdResetEvent(cb, ev, VK_PIPELINE_STAGE_TRANSFER_BIT);
        VKOK(vkEndCommandBuffer(cb));
        submit_wait(d, cb, 0);
        VkMappedMemoryRange rg = { VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, 0, b.mem, 0, VK_WHOLE_SIZE };
        if (!(b.flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) VKOK(vkInvalidateMappedMemoryRanges(d->dev, 1, &rg));
        CHECK(((uint32_t *)b.ptr)[0] == 0x5A5A5A5Au && ((uint32_t *)b.ptr)[1023] == 0x5A5A5A5Au, "the fill behind vkCmdWaitEvents did not happen: %08x", ((uint32_t *)b.ptr)[0]);
        CHECK(vkGetEventStatus(d->dev, ev2) == VK_EVENT_SET, "vkCmdSetEvent did not set the event");
        CHECK(vkGetEventStatus(d->dev, ev) == VK_EVENT_RESET, "vkCmdResetEvent did not reset the event");
        vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
    }
    vkDestroyEvent(d->dev, ev, 0); vkDestroyEvent(d->dev, ev2, 0);

    /* queries: two timestamps, read back through vkGetQueryPoolResults and through a copy into a buffer */
    uint32_t qn = 0; vkGetPhysicalDeviceQueueFamilyProperties(g_pd, &qn, 0);
    VkQueueFamilyProperties *qp = (VkQueueFamilyProperties *)calloc(qn, sizeof *qp); vkGetPhysicalDeviceQueueFamilyProperties(g_pd, &qn, qp);
    uint32_t tbits = qp[g_qf].timestampValidBits; free(qp);
    VkQueryPoolCreateInfo qi = { VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO, 0, 0, VK_QUERY_TYPE_TIMESTAMP, 2 };
    VkQueryPool qpool; VKOK(vkCreateQueryPool(d->dev, &qi, 0, &qpool));
    if (tbits) {
        Buf rb = make_buf(d, 4096, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
        memset(rb.ptr, 0xEE, 64);
        VkCommandBuffer cb = new_cb(d);
        VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        VKOK(vkBeginCommandBuffer(cb, &bgi));
        vkCmdResetQueryPool(cb, qpool, 0, 2);
        vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, qpool, 0);
        vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, qpool, 1);
        vkCmdCopyQueryPoolResults(cb, qpool, 0, 2, rb.buf, 0, 8, VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT);
        VKOK(vkEndCommandBuffer(cb));
        submit_wait(d, cb, 0);
        uint64_t res[4] = { 7, 7, 7, 7 };
        VkResult r = vkGetQueryPoolResults(d->dev, qpool, 0, 2, sizeof(uint64_t) * 4, res, 16, VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WITH_AVAILABILITY_BIT | VK_QUERY_RESULT_WAIT_BIT);
        CHECK(r == VK_SUCCESS, "vkGetQueryPoolResults: %d", (int)r);
        CHECK(res[1] != 0 && res[3] != 0, "the timestamps are not available (%llu %llu)", (unsigned long long)res[1], (unsigned long long)res[3]);
        CHECK(res[2] >= res[0], "timestamps run backwards: %llu then %llu", (unsigned long long)res[0], (unsigned long long)res[2]);
        uint64_t *cp = (uint64_t *)rb.ptr;
        CHECK(cp[0] == res[0] && cp[1] == res[2], "vkCmdCopyQueryPoolResults %llu %llu, vkGetQueryPoolResults %llu %llu", (unsigned long long)cp[0], (unsigned long long)cp[1], (unsigned long long)res[0], (unsigned long long)res[2]);
        uint64_t only[2] = { 9, 9 };                                      /* (a result with no flag that waits, from a pool with a query that was never written: not ready or success, never a crash) */
        r = vkGetQueryPoolResults(d->dev, qpool, 0, 2, sizeof only, only, 8, VK_QUERY_RESULT_64_BIT);
        CHECK(r == VK_SUCCESS || r == VK_NOT_READY, "vkGetQueryPoolResults without a wait: %d", (int)r);
        vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
    } else fprintf(stderr, "e2e: SKIP timestamps, this queue family has none\n");
    vkDestroyQueryPool(d->dev, qpool, 0);
    VkQueryPoolCreateInfo oi = { VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO, 0, 0, VK_QUERY_TYPE_OCCLUSION, 4 };
    VkQueryPool opool; VKOK(vkCreateQueryPool(d->dev, &oi, 0, &opool)); vkDestroyQueryPool(d->dev, opool, 0);
    (void)vkCmdBeginQuery; (void)vkCmdEndQuery;

    /* memory commitment (the value is the driver's: lavapipe answers 0 for memory that is not lazy, so only 'not more than the allocation' is checked) */
    { VkDeviceSize cm = 0; vkGetDeviceMemoryCommitment(d->dev, b.mem, &cm); CHECK(cm <= b.size + 4096, "memory commitment %llu of a %llu byte allocation", (unsigned long long)cm, (unsigned long long)b.size); }

    /* render area granularity: any render pass */
    { VkAttachmentDescription at; memset(&at, 0, sizeof at);
      at.format = VK_FORMAT_R8G8B8A8_UNORM; at.samples = VK_SAMPLE_COUNT_1_BIT; at.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR; at.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
      at.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE; at.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE; at.finalLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
      VkAttachmentReference ar = { 0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL };
      VkSubpassDescription sp; memset(&sp, 0, sizeof sp); sp.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS; sp.colorAttachmentCount = 1; sp.pColorAttachments = &ar;
      VkRenderPassCreateInfo rpi = { VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, 0, 0, 1, &at, 1, &sp };
      VkRenderPass rp; VKOK(vkCreateRenderPass(d->dev, &rpi, 0, &rp));
      VkExtent2D gr = { 0xFFFF, 0xFFFF }; vkGetRenderAreaGranularity(d->dev, rp, &gr);
      CHECK(gr.width >= 1 && gr.width <= 4096 && gr.height >= 1 && gr.height <= 4096, "render area granularity %ux%u", gr.width, gr.height);
      vkDestroyRenderPass(d->dev, rp, 0); }

    /* pipeline caches: the guest keeps none of its own data (size 0), and merging is accepted */
    { VkPipelineCacheCreateInfo pi = { VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO };
      VkPipelineCache pc[2]; VKOK(vkCreatePipelineCache(d->dev, &pi, 0, &pc[0])); VKOK(vkCreatePipelineCache(d->dev, &pi, 0, &pc[1]));
      size_t sz = 77; VkResult r = vkGetPipelineCacheData(d->dev, pc[0], &sz, 0);
      CHECK(r == VK_SUCCESS && sz == 0, "vkGetPipelineCacheData size query: %d, %zu bytes", (int)r, sz);
      uint8_t blob[100]; memset(blob, 0x33, sizeof blob); sz = sizeof blob; r = vkGetPipelineCacheData(d->dev, pc[0], &sz, blob);
      CHECK(r == VK_SUCCESS && sz == 0, "vkGetPipelineCacheData with room: %d, %zu bytes", (int)r, sz);
      CHECK(vkGetPipelineCacheData(d->dev, pc[0], 0, 0) != VK_SUCCESS, "vkGetPipelineCacheData with a null size");
      VKOK(vkMergePipelineCaches(d->dev, pc[0], 1, &pc[1]));
      vkDestroyPipelineCache(d->dev, pc[0], 0); vkDestroyPipelineCache(d->dev, pc[1], 0); }

    /* sparse resources are not offered: nothing to list, nothing to bind */
    { VkImageCreateInfo ii; memset(&ii, 0, sizeof ii);
      ii.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO; ii.imageType = VK_IMAGE_TYPE_2D; ii.format = VK_FORMAT_R8G8B8A8_UNORM; ii.extent.width = ii.extent.height = 16; ii.extent.depth = 1;
      ii.mipLevels = ii.arrayLayers = 1; ii.samples = VK_SAMPLE_COUNT_1_BIT; ii.tiling = VK_IMAGE_TILING_OPTIMAL; ii.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT; ii.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
      VkImage im; VKOK(vkCreateImage(d->dev, &ii, 0, &im));
      uint32_t n = 55; vkGetImageSparseMemoryRequirements(d->dev, im, &n, 0); CHECK(n == 0, "sparse memory requirements: %u", n);
      vkDestroyImage(d->dev, im, 0); }
    CHECK(vkQueueBindSparse(d->q, 0, 0, VK_NULL_HANDLE) != VK_SUCCESS, "vkQueueBindSparse succeeded without sparse binding");
    free_buf(d, &b);
}

/* ---- two instances at once ----
 * The loader writes the instance a physical device belongs to into the physical device's own object; a program that makes a second instance (Chrome's GPU
 * process does, to probe) and destroys the first must be left with working physical devices of the second. Seen on Android 17: the GPU process died with pc 0
 * inside libvulkan.so's vkGetPhysicalDeviceProperties2 (a table of an instance that was gone). */
static void instances_case(PFN_vkGetInstanceProcAddr gipa) {
    PFN_vkCreateInstance ci = (PFN_vkCreateInstance)gipa(0, "vkCreateInstance");
    PFN_vkDestroyInstance di = (PFN_vkDestroyInstance)gipa(0, "vkDestroyInstance");
    PFN_vkEnumeratePhysicalDevices en = (PFN_vkEnumeratePhysicalDevices)gipa(0, "vkEnumeratePhysicalDevices");
    PFN_vkGetPhysicalDeviceProperties2 gp2 = (PFN_vkGetPhysicalDeviceProperties2)gipa(0, "vkGetPhysicalDeviceProperties2");
    PFN_vkGetPhysicalDeviceFeatures2 gf2 = (PFN_vkGetPhysicalDeviceFeatures2)gipa(0, "vkGetPhysicalDeviceFeatures2");
    PFN_vkCreateDevice cd = (PFN_vkCreateDevice)gipa(0, "vkCreateDevice");
    PFN_vkDestroyDevice dd = (PFN_vkDestroyDevice)gipa(0, "vkDestroyDevice");
    CHECK(ci && di && en && gp2 && gf2 && cd && dd, "procs for the two-instance case");
    if (!(ci && di && en && gp2 && gf2 && cd && dd)) return;
    VkApplicationInfo app = { VK_STRUCTURE_TYPE_APPLICATION_INFO, 0, "e2e", 1, "e2e", 1, VK_API_VERSION_1_0 };
    VkInstanceCreateInfo ii = { VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, 0, 0, &app };
    VkInstance a, b; VKOK(ci(&ii, 0, &a)); VKOK(ci(&ii, 0, &b));
    VkPhysicalDevice pa[4], pb[4]; uint32_t na = 4, nb = 4;
    VKOK(en(a, &na, pa)); VKOK(en(b, &nb, pb));
    CHECK(na >= 1 && nb >= 1, "no physical devices (%u, %u)", na, nb);
    if (na && nb) {
        CHECK(pa[0] != pb[0], "two instances got one physical device object");
        di(a, 0);                                                       /* the first instance goes, the second goes on */
        VkPhysicalDeviceProperties2 p2 = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2 };
        gp2(pb[0], &p2);
        CHECK(p2.properties.deviceName[0] != 0 && p2.properties.limits.maxImageDimension2D >= 4096, "properties of the second instance's device after the first one was destroyed");
        VkPhysicalDeviceFeatures2 f2 = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2 };
        gf2(pb[0], &f2);
        float prio = 1.0f;
        VkDeviceQueueCreateInfo q = { VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, 0, 0, 0, 1, &prio };
        VkDeviceCreateInfo dci = { VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, 0, 0, 1, &q };
        VkDevice dev = VK_NULL_HANDLE; VKOK(cd(pb[0], &dci, 0, &dev));
        dd(dev, 0);
        uint32_t again = 4; VkPhysicalDevice pc[4]; VKOK(en(b, &again, pc));
        CHECK(again == nb && pc[0] == pb[0], "the second instance lists its devices again: %u, same object %d", again, pc[0] == pb[0]);
    } else di(a, 0);
    di(b, 0);
}

/* ---- several devices, several threads, one connection ---- */
typedef struct { int idx; } TArg;
static void *thread_main(void *p) {
    TArg *a = (TArg *)p;
    Dev d = make_device();
    for (int i = 0; i < 3; i++) { compute_case(&d, 4096 * (1u + (uint32_t)a->idx), 0, 2); transfer_case(&d); }
    vkDestroyCommandPool(d.dev, d.pool, 0);
    vkDestroyDevice(d.dev, 0);
    return 0;
}


/* ---- ycbcr conversion: an NV12 image sampled through a conversion, in a compute shader (the conversion rides in the sampler's and the view's pNext) ---- */
static int g_expect_ycbcr = -1;                     /* -1: do not know, 0: the host was told it has none (AEMU_VK_NOYCBCR), 1: it has */
static void ycbcr_case(void) {
    VkPhysicalDeviceSamplerYcbcrConversionFeatures yf = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SAMPLER_YCBCR_CONVERSION_FEATURES };
    VkPhysicalDeviceFeatures2 f2 = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, &yf };
    memset(&yf.samplerYcbcrConversion, 0xFF, sizeof yf.samplerYcbcrConversion);        /* (what a program might leave there) */
    vkGetPhysicalDeviceFeatures2(g_pd, &f2);
    CHECK(yf.samplerYcbcrConversion == VK_TRUE || yf.samplerYcbcrConversion == VK_FALSE, "samplerYcbcrConversion is %u, not a boolean", yf.samplerYcbcrConversion);
    if (g_expect_ycbcr == 0) { CHECK(!yf.samplerYcbcrConversion, "the host has no ycbcr conversion but the guest reports it"); fprintf(stderr, "e2e: ycbcr off (host told it has none)\n"); return; }
    if (!yf.samplerYcbcrConversion) {
        CHECK(!getenv("REQUIRE_YCBCR"), "no ycbcr conversion on this Vulkan");
        fprintf(stderr, "e2e: SKIP ycbcr, this Vulkan has none\n"); return;
    }
    const VkFormat fmt = VK_FORMAT_G8_B8R8_2PLANE_420_UNORM;
    VkFormatProperties fp; vkGetPhysicalDeviceFormatProperties(g_pd, fmt, &fp);
    CHECK(!(fp.optimalTilingFeatures & VK_FORMAT_FEATURE_DISJOINT_BIT) && !(fp.linearTilingFeatures & VK_FORMAT_FEATURE_DISJOINT_BIT), "the format says it can be bound plane by plane, which the bridge does not carry");
    if (!(fp.optimalTilingFeatures & VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT) || !(fp.optimalTilingFeatures & (VK_FORMAT_FEATURE_MIDPOINT_CHROMA_SAMPLES_BIT | VK_FORMAT_FEATURE_COSITED_CHROMA_SAMPLES_BIT))) {
        fprintf(stderr, "e2e: SKIP ycbcr, no sampled NV12 here\n"); return;
    }
    VkChromaLocation loc = (fp.optimalTilingFeatures & VK_FORMAT_FEATURE_MIDPOINT_CHROMA_SAMPLES_BIT) ? VK_CHROMA_LOCATION_MIDPOINT : VK_CHROMA_LOCATION_COSITED_EVEN;

    float prio = 1.0f;                               /* a device made with the feature asked for in the chain, like a program that uses it */
    VkDeviceQueueCreateInfo qi = { VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, 0, 0, g_qf, 1, &prio };
    VkPhysicalDeviceSamplerYcbcrConversionFeatures on = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SAMPLER_YCBCR_CONVERSION_FEATURES, 0, VK_TRUE };
    VkDeviceCreateInfo di = { VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, &on, 0, 1, &qi };
    Dev d; VKOK(vkCreateDevice(g_pd, &di, 0, &d.dev));
    vkGetDeviceQueue(d.dev, g_qf, 0, &d.q);
    VkCommandPoolCreateInfo pi = { VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, 0, VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, g_qf };
    VKOK(vkCreateCommandPool(d.dev, &pi, 0, &d.pool));

    /* 8x8 luma, 4x4 chroma (Cb, Cr interleaved). RGB identity-style: the shader gets (Cr, Y, Cb) in (r, g, b) */
    uint8_t luma[64], chroma[32];
    for (int i = 0; i < 64; i++) luma[i] = (uint8_t)(i * 3 + 7);
    for (int i = 0; i < 16; i++) { chroma[2 * i] = (uint8_t)(200 - i * 9); chroma[2 * i + 1] = (uint8_t)(20 + i * 11); }     /* Cb, Cr */
    Buf st = make_buf(&d, 4096, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, 0);
    memcpy(st.ptr, luma, 64); memcpy((uint8_t *)st.ptr + 64, chroma, 32); flush(&d, &st);

    VkImageCreateInfo ii = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, 0, 0, VK_IMAGE_TYPE_2D, fmt, { 8, 8, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
        VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
    VkImage img; VKOK(vkCreateImage(d.dev, &ii, 0, &img));
    VkMemoryRequirements rq; vkGetImageMemoryRequirements(d.dev, img, &rq);
    int t = find_type(rq.memoryTypeBits, 0, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT); if (t < 0) t = find_type(rq.memoryTypeBits, 0, 0);
    VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, 0, rq.size, (uint32_t)t };
    VkDeviceMemory imem; VKOK(vkAllocateMemory(d.dev, &mai, 0, &imem)); VKOK(vkBindImageMemory(d.dev, img, imem, 0));

    VkSamplerYcbcrConversionCreateInfo yci = { VK_STRUCTURE_TYPE_SAMPLER_YCBCR_CONVERSION_CREATE_INFO, 0, fmt, VK_SAMPLER_YCBCR_MODEL_CONVERSION_YCBCR_IDENTITY, VK_SAMPLER_YCBCR_RANGE_ITU_FULL,
        { VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY }, loc, loc, VK_FILTER_NEAREST, VK_FALSE };
    VkSamplerYcbcrConversion conv = 0; VKOK(vkCreateSamplerYcbcrConversion(d.dev, &yci, 0, &conv));
    CHECK(conv != 0, "no conversion handle");
    VkSamplerYcbcrConversionInfo cinfo = { VK_STRUCTURE_TYPE_SAMPLER_YCBCR_CONVERSION_INFO, 0, conv };
    VkSamplerCreateInfo sci = { VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO, &cinfo, 0, VK_FILTER_NEAREST, VK_FILTER_NEAREST, VK_SAMPLER_MIPMAP_MODE_NEAREST,
        VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, 0, VK_FALSE, 1.0f, VK_FALSE, VK_COMPARE_OP_NEVER, 0, 0,
        VK_BORDER_COLOR_FLOAT_TRANSPARENT_BLACK, VK_FALSE };
    VkSampler smp; VKOK(vkCreateSampler(d.dev, &sci, 0, &smp));
    VkImageViewCreateInfo vi = { VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, &cinfo, 0, img, VK_IMAGE_VIEW_TYPE_2D, fmt,
        { VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY }, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
    VkImageView view; VKOK(vkCreateImageView(d.dev, &vi, 0, &view));

    Buf out = make_buf(&d, 64 * 4, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, 0);
    size_t spv_size; uint32_t *spv = load_spv("ycbcr.spv", &spv_size);
    VkShaderModuleCreateInfo smi = { VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, 0, 0, spv_size, spv };
    VkShaderModule sm; VKOK(vkCreateShaderModule(d.dev, &smi, 0, &sm)); free(spv);
    VkDescriptorSetLayoutBinding bd[2] = {
        { 0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, &smp },      /* (a ycbcr sampler has to be an immutable one) */
        { 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, 0 } };
    VkDescriptorSetLayoutCreateInfo dli = { VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, 0, 0, 2, bd };
    VkDescriptorSetLayout dl; VKOK(vkCreateDescriptorSetLayout(d.dev, &dli, 0, &dl));
    VkPipelineLayoutCreateInfo pli = { VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, 0, 0, 1, &dl };
    VkPipelineLayout pl; VKOK(vkCreatePipelineLayout(d.dev, &pli, 0, &pl));
    VkComputePipelineCreateInfo cpi = { VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO, 0, 0,
        { VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, 0, 0, VK_SHADER_STAGE_COMPUTE_BIT, sm, "main", 0 }, pl, 0, -1 };
    VkPipeline pipe; VKOK(vkCreateComputePipelines(d.dev, 0, 1, &cpi, 0, &pipe));
    VkDescriptorPoolSize ps[2] = { { VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1 }, { VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1 } };
    VkDescriptorPoolCreateInfo dpi = { VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO, 0, 0, 1, 2, ps };
    VkDescriptorPool dp; VKOK(vkCreateDescriptorPool(d.dev, &dpi, 0, &dp));
    VkDescriptorSetAllocateInfo dai = { VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, 0, dp, 1, &dl };
    VkDescriptorSet ds; VKOK(vkAllocateDescriptorSets(d.dev, &dai, &ds));
    VkDescriptorImageInfo dii = { smp, view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorBufferInfo dbi = { out.buf, 0, VK_WHOLE_SIZE };
    VkWriteDescriptorSet wr[2] = {
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, 0, ds, 0, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &dii, 0, 0 },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, 0, ds, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 0, &dbi, 0 } };
    vkUpdateDescriptorSets(d.dev, 2, wr, 0, 0);

    VkCommandBuffer cb = new_cb(&d);
    VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    VKOK(vkBeginCommandBuffer(cb, &bgi));
    vkCmdFillBuffer(cb, out.buf, 0, VK_WHOLE_SIZE, 0xFFFFFFFFu);
    VkImageMemoryBarrier b1 = { VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, 0, 0, VK_ACCESS_TRANSFER_WRITE_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, img, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0, 0, 0, 1, &b1);
    VkBufferImageCopy rg[2] = {
        { 0, 0, 0, { VK_IMAGE_ASPECT_PLANE_0_BIT, 0, 0, 1 }, { 0, 0, 0 }, { 8, 8, 1 } },
        { 64, 0, 0, { VK_IMAGE_ASPECT_PLANE_1_BIT, 0, 0, 1 }, { 0, 0, 0 }, { 4, 4, 1 } } };
    vkCmdCopyBufferToImage(cb, st.buf, img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 2, rg);
    VkImageMemoryBarrier b2 = b1; b2.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT; b2.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    b2.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL; b2.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, 0, 0, 0, 1, &b2);
    vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipe);
    vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pl, 0, 1, &ds, 0, 0);
    vkCmdDispatch(cb, 1, 1, 1);
    barrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
    VKOK(vkEndCommandBuffer(cb));
    memset(out.ptr, 0x5A, 64 * 4); flush(&d, &out);
    submit_wait(&d, cb, 0);
    invalidate(&d, &out, 1);

    /* luma is exact everywhere; chroma where a chroma sample sits right on the luma texel (even x, even y) under either siting. Full range: the
     * conversion takes 128 off Cb and Cr (0.5 in the unit range) before the identity model, and what falls below zero is clamped */
    const uint32_t *px = (const uint32_t *)out.ptr; int bad = 0, first = -1;
    for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) {
        uint32_t v = px[y * 8 + x], g = (v >> 8) & 0xFF;
        int ok = g == luma[y * 8 + x];
        if (!(x & 1) && !(y & 1)) { uint32_t b = (v >> 16) & 0xFF, r = v & 0xFF; int cb = chroma[2 * ((y / 2) * 4 + x / 2)] - 128, cr = chroma[2 * ((y / 2) * 4 + x / 2) + 1] - 128; ok = ok && (int)b == (cb < 0 ? 0 : cb) && (int)r == (cr < 0 ? 0 : cr); }
        if (!ok) { bad++; if (first < 0) first = y * 8 + x; }
    }
    CHECK(!bad, "ycbcr: %d texels wrong, first at %d: got %08x (luma %u, chroma %u/%u)", bad, first, first >= 0 ? px[first] : 0, first >= 0 ? luma[first] : 0,
          first >= 0 ? chroma[2 * ((first / 16) * 4 + (first % 8) / 2)] : 0, first >= 0 ? chroma[2 * ((first / 16) * 4 + (first % 8) / 2) + 1] : 0);

    /* disjoint planes are not carried: the format query says so and an image asking for it is refused */
    VkImageCreateInfo dj = ii; dj.flags = VK_IMAGE_CREATE_DISJOINT_BIT; VkImage djimg = 0;
    CHECK(vkCreateImage(d.dev, &dj, 0, &djimg) != VK_SUCCESS, "a disjoint image was created");

    vkDestroyPipeline(d.dev, pipe, 0); vkDestroyPipelineLayout(d.dev, pl, 0); vkDestroyDescriptorPool(d.dev, dp, 0);
    vkDestroyDescriptorSetLayout(d.dev, dl, 0); vkDestroyShaderModule(d.dev, sm, 0);
    vkDestroyImageView(d.dev, view, 0); vkDestroySampler(d.dev, smp, 0); vkDestroySamplerYcbcrConversion(d.dev, conv, 0);
    vkDestroyImage(d.dev, img, 0); vkFreeMemory(d.dev, imem, 0);
    free_buf(&d, &out); free_buf(&d, &st);
    vkDestroyCommandPool(d.dev, d.pool, 0); vkDestroyDevice(d.dev, 0);
}


/* ---- sync fds, AHardwareBuffer images: what hwui's Vulkan (Skia) does with a driver ---- */
typedef struct { VkStructureType sType; void *pNext; uint64_t usage; } AhbUsage;
typedef struct { VkStructureType sType; void *pNext; VkDeviceSize allocationSize; uint32_t memoryTypeBits; } AhbProps;
typedef struct { VkStructureType sType; void *pNext; VkFormat format; uint64_t externalFormat; VkFormatFeatureFlags formatFeatures; VkComponentMapping comps;
                 VkSamplerYcbcrModelConversion model; VkSamplerYcbcrRange range; VkChromaLocation xo, yo; } AhbFmtProps;
typedef struct { VkStructureType sType; const void *pNext; void *buffer; } AhbImport;
typedef struct { uint32_t width, height, layers, format; uint64_t usage; uint32_t stride, rfu0; uint64_t rfu1; } AhbDesc;
typedef struct { AhbDesc desc; struct rgb_note_handle gh; uint8_t *map; size_t size; } FakeAhb;
static const void *fake_ahb_handle(const void *b) { return &((const FakeAhb *)b)->gh; }
static void fake_ahb_describe(const void *b, AhbDesc *d) { *d = ((const FakeAhb *)b)->desc; }
static void fake_ahb_make(FakeAhb *a, uint32_t w, uint32_t h, uint32_t stride, uint64_t usage) {
    memset(a, 0, sizeof *a);
    a->size = (size_t)stride * h * 4 + 4096;
    int fd = memfd_create("ahb", 0);
    if (fd < 0 || ftruncate(fd, (off_t)a->size)) { fprintf(stderr, "e2e: memfd_create: %s\n", strerror(errno)); die(); }
    a->map = (uint8_t *)mmap(0, a->size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (a->map == MAP_FAILED) die();
    memset(a->map, 0x77, a->size);
    a->desc.width = w; a->desc.height = h; a->desc.layers = 1; a->desc.format = 1; a->desc.usage = usage; a->desc.stride = stride;
    a->gh.version = 12; a->gh.num_fds = 1; a->gh.num_ints = 8; a->gh.fd = fd; a->gh.magic = 0x3141592; a->gh.size = (int)a->size;
}

/* ---- a stand-in for the GL bridge's host (native/glbridge/host.c): answers OP_BUF_READ (0x4014: u64 id, u64 frame, u32 w, u32 h -> u32 1 and w*h*4 RGBA bytes) the way the phone's
 * host does for a buffer whose frame is newer than the guest's memory: pixel (x, y) of frame f is { x + f, y + f, 99, 255 }. `delay_ms` makes it slow to answer (a GPU readback
 * that takes its time); `requests` counts what it was asked. The driver reaches it through AEMU_GL_SOCKET (run-desktop.sh builds the driver with <out dir>/aemu_gl). ---- */
static struct { int fd; volatile int delay_ms; volatile int requests; volatile int stop; } g_glh = { -1 };
static void glh_pixel(uint8_t *p, uint32_t x, uint32_t y, uint64_t f) { p[0] = (uint8_t)(x + f); p[1] = (uint8_t)(y + f); p[2] = 99; p[3] = 255; }
static void *glh_conn(void *arg) {
    int c = (int)(intptr_t)arg;
    for (;;) {
        struct { uint32_t op, len; uint64_t id, frame; uint32_t w, h; } __attribute__((packed)) q;
        size_t got = 0;
        while (got < sizeof q) { ssize_t k = read(c, (char *)&q + got, sizeof q - got); if (k <= 0) { close(c); return 0; } got += (size_t)k; }
        __atomic_fetch_add(&g_glh.requests, 1, __ATOMIC_SEQ_CST);
        if (g_glh.delay_ms) usleep((useconds_t)g_glh.delay_ms * 1000);
        size_t n = (size_t)q.w * q.h * 4;
        uint8_t *buf = (uint8_t *)malloc(4 + n);
        uint32_t ok = 1; memcpy(buf, &ok, 4);
        for (uint32_t y = 0; y < q.h; y++) for (uint32_t x = 0; x < q.w; x++) glh_pixel(buf + 4 + ((size_t)y * q.w + x) * 4, x, y, q.frame);
        size_t off = 0; int bad = 0;
        while (off < 4 + n && !bad) { ssize_t k = write(c, buf + off, 4 + n - off); if (k <= 0) bad = 1; else off += (size_t)k; }
        free(buf);
        if (bad) { close(c); return 0; }
    }
}
static void *glh_accept(void *arg) {
    (void)arg;
    while (!g_glh.stop) {
        int c = accept(g_glh.fd, 0, 0);
        if (c < 0) break;
        pthread_t t; pthread_create(&t, 0, glh_conn, (void *)(intptr_t)c); pthread_detach(t);
    }
    return 0;
}
static int glh_start(const char *dir) {
    struct sockaddr_un a; memset(&a, 0, sizeof a); a.sun_family = AF_UNIX;
    snprintf(a.sun_path, sizeof a.sun_path, "%s/aemu_gl", dir);
    unlink(a.sun_path);
    g_glh.fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (g_glh.fd < 0 || bind(g_glh.fd, (struct sockaddr *)&a, sizeof a) < 0 || listen(g_glh.fd, 8) < 0) return -1;
    pthread_t t; pthread_create(&t, 0, glh_accept, 0); pthread_detach(t);
    return 0;
}
static uint64_t mono_ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (uint64_t)t.tv_sec * 1000 + (uint64_t)t.tv_nsec / 1000000; }
typedef struct { Dev *d; VkCommandBuffer cb; volatile int done; volatile uint64_t ms; } SubmitJob;
static void *submit_thread(void *arg) {
    SubmitJob *j = (SubmitJob *)arg; uint64_t t0 = mono_ms();
    VkSubmitInfo si = { VK_STRUCTURE_TYPE_SUBMIT_INFO, 0, 0, 0, 0, 1, &j->cb };
    VKOK(vkQueueSubmit(j->d->q, 1, &si, 0));
    j->ms = mono_ms() - t0; __atomic_store_n(&j->done, 1, __ATOMIC_SEQ_CST);
    return 0;
}
static void sync_fd_case(Dev *d) {
    if (want_minor() < 1) return;                                       /* (offered with Vulkan 1.1 shown) */
    PFN_vkGetPhysicalDeviceExternalSemaphoreProperties ges = (PFN_vkGetPhysicalDeviceExternalSemaphoreProperties)g_gipa(g_inst, "vkGetPhysicalDeviceExternalSemaphoreProperties");
    VkPhysicalDeviceExternalSemaphoreInfo si; memset(&si, 0, sizeof si); si.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO; si.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
    VkExternalSemaphoreProperties sp; memset(&sp, 0xEE, sizeof sp); sp.sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES; sp.pNext = 0;
    ges(g_pd, &si, &sp);
    CHECK((sp.externalSemaphoreFeatures & 3) == 3 && (sp.compatibleHandleTypes & VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT) && (sp.exportFromImportedHandleTypes & VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT),
          "sync fd semaphores: features %x compatible %x export %x", sp.externalSemaphoreFeatures, sp.compatibleHandleTypes, sp.exportFromImportedHandleTypes);
    typedef VkResult (VKAPI_PTR *PFN_getfd)(VkDevice, const VkSemaphoreGetFdInfoKHR *, int *);
    typedef VkResult (VKAPI_PTR *PFN_impfd)(VkDevice, const VkImportSemaphoreFdInfoKHR *);
    PFN_getfd getfd = (PFN_getfd)g_gipa(g_inst, "vkGetSemaphoreFdKHR"); PFN_impfd impfd = (PFN_impfd)g_gipa(g_inst, "vkImportSemaphoreFdKHR");
    CHECK(getfd && impfd, "the driver has no vkGetSemaphoreFdKHR / vkImportSemaphoreFdKHR");
    if (!getfd || !impfd) die();
    /* hwui's frame: a semaphore made for export is signalled by the frame's submit, then exported as the buffer's release fence */
    VkExportSemaphoreCreateInfo ex = { VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO, 0, VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT };
    VkSemaphoreCreateInfo semi = { VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, &ex };
    VkSemaphore sem; VKOK(vkCreateSemaphore(d->dev, &semi, 0, &sem));
    VkCommandBuffer cb = new_cb(d);
    VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    VKOK(vkBeginCommandBuffer(cb, &bgi)); barrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0); VKOK(vkEndCommandBuffer(cb));
    VkSubmitInfo sub = { VK_STRUCTURE_TYPE_SUBMIT_INFO, 0, 0, 0, 0, 1, &cb, 1, &sem };
    VKOK(vkQueueSubmit(d->q, 1, &sub, 0));
    VkSemaphoreGetFdInfoKHR gi = { VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR, 0, sem, VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT };
    int fd = 12345;
    VKOK(getfd(d->dev, &gi, &fd));
    CHECK(fd == -1, "an exported sync fd of finished work is %d, want -1 (signalled already)", fd);
    gi.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_FD_BIT; fd = 12345;
    CHECK(getfd(d->dev, &gi, &fd) != VK_SUCCESS, "an export of another handle type worked");
    /* the semaphore was consumed by the export: it can be signalled and waited for again; import: a fence that is signalled (data to read on a pipe) and the -1 one */
    int pfd[2]; CHECK(pipe(pfd) == 0, "pipe");
    CHECK(write(pfd[1], "x", 1) == 1, "write");
    VkSemaphore imp[2]; VKOK(vkCreateSemaphore(d->dev, &(VkSemaphoreCreateInfo){ VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO }, 0, &imp[0]));
    VKOK(vkCreateSemaphore(d->dev, &(VkSemaphoreCreateInfo){ VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO }, 0, &imp[1]));
    VkImportSemaphoreFdInfoKHR ii = { VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR, 0, imp[0], VK_SEMAPHORE_IMPORT_TEMPORARY_BIT, VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT, pfd[0] };
    VKOK(impfd(d->dev, &ii));
    CHECK(fcntl(pfd[0], F_GETFD) == -1 && errno == EBADF, "the imported fd was not closed (an import owns the fd)");
    ii.semaphore = imp[1]; ii.fd = -1;
    VKOK(impfd(d->dev, &ii));
    VkPipelineStageFlags st[2] = { VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT };
    VKOK(vkResetCommandBuffer(cb, 0)); VKOK(vkBeginCommandBuffer(cb, &bgi)); VKOK(vkEndCommandBuffer(cb));
    VkSubmitInfo ws = { VK_STRUCTURE_TYPE_SUBMIT_INFO, 0, 2, imp, st, 1, &cb };
    VkFenceCreateInfo fci = { VK_STRUCTURE_TYPE_FENCE_CREATE_INFO }; VkFence f; VKOK(vkCreateFence(d->dev, &fci, 0, &f));
    VKOK(vkQueueSubmit(d->q, 1, &ws, f));
    VKOK(vkWaitForFences(d->dev, 1, &f, VK_TRUE, 20ull * 1000 * 1000 * 1000));
    vkDestroyFence(d->dev, f, 0); close(pfd[1]);
    vkDestroySemaphore(d->dev, sem, 0); vkDestroySemaphore(d->dev, imp[0], 0); vkDestroySemaphore(d->dev, imp[1], 0);
    VKOK(vkDeviceWaitIdle(d->dev));
}
static VkImageMemoryBarrier img_barrier(VkImage im, VkImageLayout o, VkImageLayout n, uint32_t sq, uint32_t dq, VkAccessFlags sa, VkAccessFlags da) {
    VkImageMemoryBarrier b = { VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, 0, sa, da, o, n, sq, dq, im, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
    return b;
}
static void ahb_case(Dev *d) {
    if (want_minor() < 1) return;
    void *self = dlopen(0, RTLD_NOW);
    (void)self;
    /* the guest's libnativewindow is a stand-in here */
    void (*reg)(const void *(*)(const void *), void (*)(const void *, AhbDesc *)) = (void (*)(const void *(*)(const void *), void (*)(const void *, AhbDesc *)))dlsym(g_lib, "aemu_vk_test_ahb");
    CHECK(reg != 0, "the driver has no aemu_vk_test_ahb"); if (!reg) die();
    reg(fake_ahb_handle, fake_ahb_describe);
    typedef VkResult (VKAPI_PTR *PFN_ahbprops)(VkDevice, const void *, AhbProps *);
    typedef VkResult (VKAPI_PTR *PFN_getfd)(VkDevice, const VkSemaphoreGetFdInfoKHR *, int *);
    typedef void (VKAPI_PTR *PFN_clear)(VkCommandBuffer, VkImage, VkImageLayout, const VkClearColorValue *, uint32_t, const VkImageSubresourceRange *);
    PFN_ahbprops ahbprops = (PFN_ahbprops)g_gipa(g_inst, "vkGetAndroidHardwareBufferPropertiesANDROID"); PFN_getfd getfd = (PFN_getfd)g_gipa(g_inst, "vkGetSemaphoreFdKHR");
    PFN_clear clearc = (PFN_clear)g_gipa(g_inst, "vkCmdClearColorImage");
    PFN_vkGetPhysicalDeviceImageFormatProperties2 gifp2 = (PFN_vkGetPhysicalDeviceImageFormatProperties2)g_gipa(g_inst, "vkGetPhysicalDeviceImageFormatProperties2");
    CHECK(ahbprops && getfd && clearc && gifp2, "missing entry points"); if (!(ahbprops && getfd && clearc && gifp2)) die();

    /* the extension is offered now, and a format query with the AHardwareBuffer handle type works (hwui's window setup) */
    { VkExtensionProperties dx[64]; uint32_t all = 64; VKOK(vkEnumerateDeviceExtensionProperties(g_pd, 0, &all, dx)); int ahb = 0, ff = 0;
      for (uint32_t i = 0; i < all; i++) { if (!strcmp(dx[i].extensionName, "VK_ANDROID_external_memory_android_hardware_buffer")) ahb = 1; if (!strcmp(dx[i].extensionName, "VK_EXT_queue_family_foreign")) ff = 1; }
      CHECK(ahb && ff, "AHardwareBuffer extension %d, queue family foreign %d", ahb, ff); }
    /* Android's loader fails vkCreateDevice ("missing dev proc") for a command of a listed extension the driver lacks: every command of every extension offered must resolve */
    { static const struct { const char *ext, *cmd; } need[] = {
        { "VK_ANDROID_native_buffer", "vkGetSwapchainGrallocUsageANDROID" }, { "VK_ANDROID_native_buffer", "vkGetSwapchainGrallocUsage2ANDROID" },
        { "VK_ANDROID_native_buffer", "vkAcquireImageANDROID" }, { "VK_ANDROID_native_buffer", "vkQueueSignalReleaseImageANDROID" },
        { "VK_KHR_external_semaphore_fd", "vkGetSemaphoreFdKHR" }, { "VK_KHR_external_semaphore_fd", "vkImportSemaphoreFdKHR" },
        { "VK_ANDROID_external_memory_android_hardware_buffer", "vkGetAndroidHardwareBufferPropertiesANDROID" },
        { "VK_ANDROID_external_memory_android_hardware_buffer", "vkGetMemoryAndroidHardwareBufferANDROID" },
        { "VK_KHR_bind_memory2", "vkBindBufferMemory2KHR" }, { "VK_KHR_bind_memory2", "vkBindImageMemory2KHR" },
        { "VK_KHR_get_memory_requirements2", "vkGetImageMemoryRequirements2KHR" }, { "VK_KHR_get_memory_requirements2", "vkGetBufferMemoryRequirements2KHR" },
        { "VK_KHR_get_memory_requirements2", "vkGetImageSparseMemoryRequirements2KHR" }, { "VK_KHR_maintenance1", "vkTrimCommandPoolKHR" },
        { "VK_KHR_maintenance3", "vkGetDescriptorSetLayoutSupportKHR" },
        { "VK_KHR_sampler_ycbcr_conversion", "vkCreateSamplerYcbcrConversionKHR" }, { "VK_KHR_sampler_ycbcr_conversion", "vkDestroySamplerYcbcrConversionKHR" } };
      PFN_vkGetDeviceProcAddr gdpa = (PFN_vkGetDeviceProcAddr)g_gipa(g_inst, "vkGetDeviceProcAddr");
      VkExtensionProperties dx[64]; uint32_t all = 64; VKOK(vkEnumerateDeviceExtensionProperties(g_pd, 0, &all, dx));
      for (size_t i = 0; i < sizeof need / sizeof need[0]; i++) {
          int listed = 0; for (uint32_t k = 0; k < all; k++) if (!strcmp(dx[k].extensionName, need[i].ext)) listed = 1;
          if (listed) CHECK(gdpa(d->dev, need[i].cmd) != 0, "%s is offered but its command %s is missing (the loader fails vkCreateDevice)", need[i].ext, need[i].cmd);
      } }
    VkPhysicalDeviceExternalImageFormatInfo ei = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO, 0, 0x400 };
    VkPhysicalDeviceImageFormatInfo2 fi = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2, &ei, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_TYPE_2D, VK_IMAGE_TILING_OPTIMAL,
        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, 0 };
    AhbUsage au = { 1000129000, 0, 0 };
    VkExternalImageFormatProperties eo = { VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES, &au };
    VkImageFormatProperties2 fo = { VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2, &eo };
    VKOK(gifp2(g_pd, &fi, &fo));
    CHECK((au.usage & 0x200) && (au.usage & 0x100) && (eo.externalMemoryProperties.externalMemoryFeatures & VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) && (eo.externalMemoryProperties.compatibleHandleTypes & 0x400),
          "the format query with an AHardwareBuffer: usage %llx features %x", (unsigned long long)au.usage, eo.externalMemoryProperties.externalMemoryFeatures);
    ei.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
    CHECK(gifp2(g_pd, &fi, &fo) == VK_ERROR_FORMAT_NOT_SUPPORTED, "another external handle type is not refused");
    ei.handleType = 0x400; fi.format = VK_FORMAT_D16_UNORM;
    CHECK(gifp2(g_pd, &fi, &fo) == VK_ERROR_FORMAT_NOT_SUPPORTED, "a depth format as an AHardwareBuffer");

    const uint32_t W_ = 64, H_ = 48, STRIDE = W_ + 16;
    /* ---- a window buffer: the GPU draws, the frame's semaphore is exported, the buffer holds the frame ---- */
    { FakeAhb a; fake_ahb_make(&a, W_, H_, STRIDE, 0x100 | 0x200 | 0x33);
      AhbFmtProps fp = { 1000129002 }; AhbProps pr = { 1000129001, &fp };
      VKOK(ahbprops(d->dev, &a, &pr));
      CHECK(fp.format == VK_FORMAT_R8G8B8A8_UNORM && fp.externalFormat == 0 && (fp.formatFeatures & VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT) && (fp.formatFeatures & VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT) &&
            pr.allocationSize >= (VkDeviceSize)STRIDE * H_ * 4 && pr.memoryTypeBits, "the buffer's properties: format %d features %x size %llu types %x", (int)fp.format, fp.formatFeatures, (unsigned long long)pr.allocationSize, pr.memoryTypeBits);
      VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, 0, 0x400 };
      VkImageCreateInfo ci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
          VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
      VkImage im; VKOK(vkCreateImage(d->dev, &ci, 0, &im));
      int t = 0; while (!(pr.memoryTypeBits & (1u << t))) t++;
      AhbImport imp = { 1000129003, 0, &a };
      VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &imp, im, 0 };
      VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &ded, pr.allocationSize, (uint32_t)t };
      VkDeviceMemory mem; VKOK(vkAllocateMemory(d->dev, &mai, 0, &mem));
      VKOK(vkBindImageMemory(d->dev, im, mem, 0));
      VkSemaphore sem; VKOK(vkCreateSemaphore(d->dev, &(VkSemaphoreCreateInfo){ VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO }, 0, &sem));
      VkCommandBuffer cb = new_cb(d);
      for (int frame = 0; frame < 3; frame++) {
          VkClearColorValue cc; cc.float32[0] = frame == 0 ? 1.0f : 0.0f; cc.float32[1] = frame == 1 ? 1.0f : 0.0f; cc.float32[2] = frame == 2 ? 1.0f : 0.0f; cc.float32[3] = 1.0f;
          VkImageSubresourceRange rg = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
          VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
          VKOK(vkResetCommandBuffer(cb, 0)); VKOK(vkBeginCommandBuffer(cb, &bgi));
          /* what Skia records: the buffer comes from the foreign queue, is drawn into, and goes back to it */
          VkImageMemoryBarrier b1 = img_barrier(im, frame ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_QUEUE_FAMILY_FOREIGN_EXT, g_qf, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
          vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0, 0, 0, 1, &b1);
          clearc(cb, im, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &cc, 1, &rg);
          VkImageMemoryBarrier b2 = img_barrier(im, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, g_qf, VK_QUEUE_FAMILY_FOREIGN_EXT, VK_ACCESS_TRANSFER_WRITE_BIT, 0);
          vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, 0, 0, 0, 1, &b2);
          VKOK(vkEndCommandBuffer(cb));
          VkSubmitInfo sub = { VK_STRUCTURE_TYPE_SUBMIT_INFO, 0, 0, 0, 0, 1, &cb, 1, &sem };
          VKOK(vkQueueSubmit(d->q, 1, &sub, 0));
          VkSemaphoreGetFdInfoKHR gi = { VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR, 0, sem, VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT };
          int fd = 99; VKOK(getfd(d->dev, &gi, &fd));
          uint8_t want[4] = { (uint8_t)(frame == 0 ? 255 : 0), (uint8_t)(frame == 1 ? 255 : 0), (uint8_t)(frame == 2 ? 255 : 0), 255 };
          int bad = 0, padbad = 0;
          for (uint32_t y = 0; y < H_; y++) {
              for (uint32_t x = 0; x < W_; x++) if (memcmp(a.map + ((size_t)y * STRIDE + x) * 4, want, 4)) bad++;
              for (uint32_t x = W_; x < STRIDE; x++) if (a.map[((size_t)y * STRIDE + x) * 4] != 0x77) padbad++;
          }
          CHECK(fd == -1 && !bad, "window buffer, frame %d: fence %d, %d pixels of %u are not the clear colour", frame, fd, bad, W_ * H_);
          CHECK(!padbad, "window buffer, frame %d: the padding of the rows was written (%d)", frame, padbad);
          memset(a.map, 0x77, a.size);                                  /* (the next frame must bring its own pixels) */
      }
      VKOK(vkDeviceWaitIdle(d->dev));
      vkDestroySemaphore(d->dev, sem, 0); vkDestroyImage(d->dev, im, 0); vkFreeMemory(d->dev, mem, 0); vkFreeCommandBuffers(d->dev, d->pool, 1, &cb); }

    /* ---- a texture (a hardware bitmap): what the CPU put in the buffer is in the image once it is bound ---- */
    { FakeAhb a; fake_ahb_make(&a, W_, H_, STRIDE, 0x100 | 0x33);
      for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { uint8_t *p = a.map + ((size_t)y * STRIDE + x) * 4; p[0] = (uint8_t)x; p[1] = (uint8_t)y; p[2] = (uint8_t)(x ^ y); p[3] = 255; }
      AhbFmtProps fp = { 1000129002 }; AhbProps pr = { 1000129001, &fp };
      VKOK(ahbprops(d->dev, &a, &pr));
      VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, 0, 0x400 };
      VkImageCreateInfo ci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
          VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
      VkImage im; VKOK(vkCreateImage(d->dev, &ci, 0, &im));
      int t = 0; while (!(pr.memoryTypeBits & (1u << t))) t++;
      AhbImport imp = { 1000129003, 0, &a };
      VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &imp, im, 0 };
      VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &ded, pr.allocationSize, (uint32_t)t };
      VkDeviceMemory mem; VKOK(vkAllocateMemory(d->dev, &mai, 0, &mem));
      VKOK(vkBindImageMemory(d->dev, im, mem, 0));
      Buf out = make_buf(d, (VkDeviceSize)W_ * H_ * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
      memset(out.ptr, 0, (size_t)out.size);
      VkCommandBuffer cb = new_cb(d); VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
      VKOK(vkBeginCommandBuffer(cb, &bgi));
      /* Skia's first use of an imported texture: from the foreign queue, layout undefined - the content must survive that */
      VkImageMemoryBarrier b1 = img_barrier(im, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_QUEUE_FAMILY_FOREIGN_EXT, g_qf, 0, VK_ACCESS_TRANSFER_READ_BIT);
      vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0, 0, 0, 1, &b1);
      VkBufferImageCopy cp = { 0, 0, 0, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, { 0, 0, 0 }, { W_, H_, 1 } };
      vkCmdCopyImageToBuffer(cb, im, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.buf, 1, &cp);
      barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
      VKOK(vkEndCommandBuffer(cb));
      submit_wait(d, cb, 0);
      invalidate(d, &out, 1);
      int bad = 0;
      for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { const uint8_t *p = (const uint8_t *)out.ptr + ((size_t)y * W_ + x) * 4; if (p[0] != (uint8_t)x || p[1] != (uint8_t)y || p[2] != (uint8_t)(x ^ y) || p[3] != 255) bad++; }
      CHECK(!bad, "hardware bitmap: %d pixels of %u differ from what the CPU wrote", bad, W_ * H_);
      free_buf(d, &out); vkFreeCommandBuffers(d->dev, d->pool, 1, &cb); vkDestroyImage(d->dev, im, 0); vkFreeMemory(d->dev, mem, 0); }
    /* ---- a texture somebody else writes after the bind (SurfaceFlinger's screenshot of a window, a hardware bitmap of another image): the next submit fills the image again ---- */
    { FakeAhb a; fake_ahb_make(&a, W_, H_, STRIDE, 0x100 | 0x33);
      struct meta_note *mn = (struct meta_note *)(a.map + a.size - META_ROOM); memset(mn, 0, sizeof *mn); mn->magic = META_NOTE; mn->pad[0] = 1;   /* the engine gralloc's note: pad[0] counts the writes */
      for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { uint8_t *p = a.map + ((size_t)y * STRIDE + x) * 4; p[0] = 10; p[1] = 20; p[2] = 30; p[3] = 255; }
      AhbFmtProps fp = { 1000129002 }; AhbProps pr = { 1000129001, &fp };
      VKOK(ahbprops(d->dev, &a, &pr));
      VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, 0, 0x400 };
      VkImageCreateInfo ci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
          VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
      VkImage im; VKOK(vkCreateImage(d->dev, &ci, 0, &im));
      int t = 0; while (!(pr.memoryTypeBits & (1u << t))) t++;
      AhbImport imp = { 1000129003, 0, &a };
      VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &imp, im, 0 };
      VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &ded, pr.allocationSize, (uint32_t)t };
      VkDeviceMemory mem; VKOK(vkAllocateMemory(d->dev, &mai, 0, &mem));
      VKOK(vkBindImageMemory(d->dev, im, mem, 0));
      /* somebody writes the buffer: new pixels, one more write counted */
      for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { uint8_t *p = a.map + ((size_t)y * STRIDE + x) * 4; p[0] = (uint8_t)(x + 1); p[1] = (uint8_t)(y + 2); p[2] = 99; p[3] = 255; }
      __atomic_fetch_add(&mn->pad[0], 1, __ATOMIC_SEQ_CST);
      Buf out = make_buf(d, (VkDeviceSize)W_ * H_ * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
      memset(out.ptr, 0, (size_t)out.size);
      VkCommandBuffer cb = new_cb(d); VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
      VKOK(vkBeginCommandBuffer(cb, &bgi));
      /* Impeller's first use of an imported texture: undefined layout, no queue family change - the content must survive that too */
      VkImageMemoryBarrier b1 = img_barrier(im, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, 0, VK_ACCESS_TRANSFER_READ_BIT);
      vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0, 0, 0, 1, &b1);
      VkBufferImageCopy cp = { 0, 0, 0, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, { 0, 0, 0 }, { W_, H_, 1 } };
      vkCmdCopyImageToBuffer(cb, im, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.buf, 1, &cp);
      barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
      VKOK(vkEndCommandBuffer(cb));
      submit_wait(d, cb, 0);
      invalidate(d, &out, 1);
      int bad = 0;
      for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { const uint8_t *p = (const uint8_t *)out.ptr + ((size_t)y * W_ + x) * 4; if (p[0] != (uint8_t)(x + 1) || p[1] != (uint8_t)(y + 2) || p[2] != 99 || p[3] != 255) bad++; }
      CHECK(!bad, "texture written after the bind: %d pixels of %u are not the new ones (the image kept the pixels of the bind)", bad, W_ * H_);
      free_buf(d, &out); vkFreeCommandBuffers(d->dev, d->pool, 1, &cb); vkDestroyImage(d->dev, im, 0); vkFreeMemory(d->dev, mem, 0); }
    /* ---- a texture whose writer LOCKED it (the count moved) before the pixels did: a submit in the middle of the writer's frame fills the image with the old pixels and notes the
     * new count; the finished frame moves no count any more. The next submit must still bring the new pixels (the flicker between old and new frames of an animation) ---- */
    { FakeAhb a; fake_ahb_make(&a, W_, H_, STRIDE, 0x100 | 0x33);
      struct meta_note *mn = (struct meta_note *)(a.map + a.size - META_ROOM); memset(mn, 0, sizeof *mn); mn->magic = META_NOTE; mn->pad[0] = 1;
      for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { uint8_t *p = a.map + ((size_t)y * STRIDE + x) * 4; p[0] = 10; p[1] = 20; p[2] = 30; p[3] = 255; }
      AhbFmtProps fp = { 1000129002 }; AhbProps pr = { 1000129001, &fp };
      VKOK(ahbprops(d->dev, &a, &pr));
      VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, 0, 0x400 };
      VkImageCreateInfo ci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
          VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
      VkImage im; VKOK(vkCreateImage(d->dev, &ci, 0, &im));
      int t = 0; while (!(pr.memoryTypeBits & (1u << t))) t++;
      AhbImport imp = { 1000129003, 0, &a };
      VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &imp, im, 0 };
      VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &ded, pr.allocationSize, (uint32_t)t };
      VkDeviceMemory mem; VKOK(vkAllocateMemory(d->dev, &mai, 0, &mem));
      VKOK(vkBindImageMemory(d->dev, im, mem, 0));                        /* (filled with the pixels above, count 1) */
      Buf out = make_buf(d, (VkDeviceSize)W_ * H_ * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
      for (int phase = 0; phase < 2; phase++) {
          if (phase == 0) __atomic_fetch_add(&mn->pad[0], 1, __ATOMIC_SEQ_CST);   /* the writer locks the buffer: count 2, the pixels are still the old ones */
          else for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { uint8_t *p = a.map + ((size_t)y * STRIDE + x) * 4; p[0] = (uint8_t)(x + 3); p[1] = (uint8_t)(y + 4); p[2] = 77; p[3] = 255; }   /* it has drawn its frame and unlocked: the count stays 2 */
          memset(out.ptr, 0, (size_t)out.size);
          VkCommandBuffer cb = new_cb(d); VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
          VKOK(vkBeginCommandBuffer(cb, &bgi));
          VkImageMemoryBarrier b1 = img_barrier(im, phase ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, 0, VK_ACCESS_TRANSFER_READ_BIT);
          vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0, 0, 0, 1, &b1);
          VkBufferImageCopy cp = { 0, 0, 0, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, { 0, 0, 0 }, { W_, H_, 1 } };
          vkCmdCopyImageToBuffer(cb, im, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.buf, 1, &cp);
          barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
          VKOK(vkEndCommandBuffer(cb));
          submit_wait(d, cb, 0);
          invalidate(d, &out, 1);
          int bad = 0;
          for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) {
              const uint8_t *p = (const uint8_t *)out.ptr + ((size_t)y * W_ + x) * 4;
              int ok = phase == 0 ? (p[0] == 10 && p[1] == 20 && p[2] == 30 && p[3] == 255) : (p[0] == (uint8_t)(x + 3) && p[1] == (uint8_t)(y + 4) && p[2] == 77 && p[3] == 255);
              if (!ok) bad++;
          }
          CHECK(!bad, phase == 0 ? "texture, writer has locked it but not drawn: %d pixels of %u differ from the old picture" : "texture, writer drew after the fill without moving the count: %d pixels of %u are not the new ones (the image kept the pixels of the premature fill)", bad, W_ * H_);
          vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
      }
      free_buf(d, &out); vkDestroyImage(d->dev, im, 0); vkFreeMemory(d->dev, mem, 0); }
    /* ---- a texture whose buffer the program drew through the GL bridge: the frame is on the GL host, not in the buffer's memory (pad[1] is its number). The submit must fetch it,
     * put it into the memory and fill the image from it - ONCE per frame - and must not hold the driver's lock while the host takes its time to answer (SurfaceFlinger over Vulkan
     * did this for every layer of every frame with the lock held: submits stalled, black screen, ANR) ---- */
    if (g_glh.fd >= 0) {
      FakeAhb a; fake_ahb_make(&a, W_, H_, STRIDE, 0x100 | 0x33);
      struct meta_note *mn = (struct meta_note *)(a.map + a.size - META_ROOM); memset(mn, 0, sizeof *mn); mn->magic = META_NOTE; mn->id = 0xabc; mn->w = (int)W_; mn->h = (int)H_; mn->pad[0] = 1;
      for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { uint8_t *p = a.map + ((size_t)y * STRIDE + x) * 4; p[0] = 10; p[1] = 20; p[2] = 30; p[3] = 255; }
      AhbFmtProps fp = { 1000129002 }; AhbProps pr = { 1000129001, &fp };
      VKOK(ahbprops(d->dev, &a, &pr));
      VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, 0, 0x400 };
      VkImageCreateInfo ci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
          VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
      VkImage im; VKOK(vkCreateImage(d->dev, &ci, 0, &im));
      int t = 0; while (!(pr.memoryTypeBits & (1u << t))) t++;
      AhbImport imp = { 1000129003, 0, &a };
      VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &imp, im, 0 };
      VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &ded, pr.allocationSize, (uint32_t)t };
      VkDeviceMemory mem; VKOK(vkAllocateMemory(d->dev, &mai, 0, &mem));
      VKOK(vkBindImageMemory(d->dev, im, mem, 0));                        /* (frame number 0: nothing to fetch at the bind; filled with the 10/20/30 pixels) */
      Buf out = make_buf(d, (VkDeviceSize)W_ * H_ * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
      VkImageLayout old = VK_IMAGE_LAYOUT_UNDEFINED;
      uint64_t frame = 0; int req0 = g_glh.requests;
      for (int step = 0; step < 4; step++) {
          /* step 0: the program swaps frame 5 (the number goes up, the memory is untouched) -> fetched, filled
           * step 1: nothing new -> no request, the picture stays frame 5
           * step 2: frame 6, and the GL host is slow (250 ms): another thread must get through the driver while the submit waits for it
           * step 3: frame 7, the GL host does not answer in time (700 ms): the submit gives up after a bounded wait, the picture stays frame 6, the next one is fetched later */
          int expect_requests = 0;
          if (step == 0) { frame = 5; __atomic_store_n(&mn->pad[1], frame, __ATOMIC_SEQ_CST); expect_requests = 1; }
          if (step == 2) { frame = 6; g_glh.delay_ms = 250; __atomic_store_n(&mn->pad[1], frame, __ATOMIC_SEQ_CST); expect_requests = 1; }
          if (step == 3) { usleep(300 * 1000);                                         /* (step 2's slow fetch keeps this texture from being fetched for as long as it took) */
                           g_glh.delay_ms = 700; __atomic_store_n(&mn->pad[1], 7, __ATOMIC_SEQ_CST); expect_requests = 1; }
          memset(out.ptr, 0, (size_t)out.size);
          VkCommandBuffer cb = new_cb(d); VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
          VKOK(vkBeginCommandBuffer(cb, &bgi));
          VkImageMemoryBarrier b1 = img_barrier(im, old, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, 0, VK_ACCESS_TRANSFER_READ_BIT);
          vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0, 0, 0, 1, &b1);
          VkBufferImageCopy cp = { 0, 0, 0, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, { 0, 0, 0 }, { W_, H_, 1 } };
          vkCmdCopyImageToBuffer(cb, im, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.buf, 1, &cp);
          barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
          VKOK(vkEndCommandBuffer(cb));
          if (step >= 2) {
              SubmitJob job = { d, cb, 0, 0 }; pthread_t th;
              int before = g_glh.requests;
              pthread_create(&th, 0, submit_thread, &job);
              while (g_glh.requests == before && !job.done) usleep(1000);            /* (the submit is now waiting for the GL host) */
              uint64_t t0 = mono_ms();
              VkFenceCreateInfo fi = { VK_STRUCTURE_TYPE_FENCE_CREATE_INFO }; VkFence f; VKOK(vkCreateFence(d->dev, &fi, 0, &f));
              VkResult fr = vkGetFenceStatus(d->dev, f);
              vkDestroyFence(d->dev, f, 0);
              uint64_t took = mono_ms() - t0;
              CHECK(fr == VK_NOT_READY, "step %d: a fresh fence is %d", step, (int)fr);
              CHECK(!job.done && took < 120, "step %d: another thread's driver calls took %llu ms while a submit waited for the GL host (submit %s): the driver's lock is held across the host round trip", step, (unsigned long long)took, job.done ? "already done" : "still waiting");
              pthread_join(th, 0);
              CHECK(job.ms < 1000, "step %d: the submit took %llu ms (the wait for the GL host must be bounded)", step, (unsigned long long)job.ms);
              VKOK(vkQueueWaitIdle(d->q));
          } else submit_wait(d, cb, 0);
          invalidate(d, &out, 1);
          uint64_t want_f = step == 3 ? 6 : frame;                                  /* (step 3's answer came too late: the image still holds frame 6) */
          int bad = 0;
          for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) {
              uint8_t w[4]; glh_pixel(w, x, y, want_f);
              if (memcmp((const uint8_t *)out.ptr + ((size_t)y * W_ + x) * 4, w, 4)) bad++;
          }
          CHECK(!bad, "GL-frame step %d: %d pixels of %u are not those of frame %llu", step, bad, W_ * H_, (unsigned long long)want_f);
          if (step == 3) CHECK(g_glh.requests - req0 == 3, "step 3: the GL host was asked %d times in all, want 3", g_glh.requests - req0);
          else CHECK(g_glh.requests - req0 == (step == 0 ? 1 : step == 1 ? 1 : 2), "GL-frame step %d: the GL host was asked %d times in all (frame already seen: no new request)", step, g_glh.requests - req0);
          (void)expect_requests;
          old = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
          vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
      }
      g_glh.delay_ms = 0;
      free_buf(d, &out); vkDestroyImage(d->dev, im, 0); vkFreeMemory(d->dev, mem, 0); }
    /* ---- the layout a refill leaves a texture in is the one the SUBMITTED work left it in, not the recorded one (a frame recorded ahead moves the recorded layout early) ---- */
    { int (*lay)(uint64_t, uint32_t *, uint32_t *, uint32_t *) = (int (*)(uint64_t, uint32_t *, uint32_t *, uint32_t *))dlsym(g_lib, "aemu_vk_test_ahb_layouts");
      CHECK(lay != 0, "the driver has no aemu_vk_test_ahb_layouts"); if (!lay) die();
      FakeAhb a; fake_ahb_make(&a, W_, H_, STRIDE, 0x100 | 0x33);
      struct meta_note *mn = (struct meta_note *)(a.map + a.size - META_ROOM); memset(mn, 0, sizeof *mn); mn->magic = META_NOTE; mn->pad[0] = 1;
      AhbFmtProps fp = { 1000129002 }; AhbProps pr = { 1000129001, &fp };
      VKOK(ahbprops(d->dev, &a, &pr));
      VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, 0, 0x400 };
      VkImageCreateInfo ci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
          VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
      VkImage im; VKOK(vkCreateImage(d->dev, &ci, 0, &im));
      int t = 0; while (!(pr.memoryTypeBits & (1u << t))) t++;
      AhbImport imp = { 1000129003, 0, &a };
      VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &imp, im, 0 };
      VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &ded, pr.allocationSize, (uint32_t)t };
      VkDeviceMemory mem; VKOK(vkAllocateMemory(d->dev, &mai, 0, &mem));
      VKOK(vkBindImageMemory(d->dev, im, mem, 0));
      uint32_t rl = 0, sl = 0, fl = 0;
      CHECK(lay((uint64_t)im, &rl, &sl, &fl), "the driver keeps no record of the texture image");
      CHECK(rl == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL && sl == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, "after the bind: recorded layout %u, submitted layout %u (want %d, %d)", rl, sl, (int)VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, (int)VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
      /* a frame recorded ahead: SHADER_READ_ONLY -> TRANSFER_SRC, not submitted yet */
      VkCommandBuffer cb1 = new_cb(d); VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
      VKOK(vkBeginCommandBuffer(cb1, &bgi));
      VkImageMemoryBarrier b1 = img_barrier(im, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_READ_BIT);
      vkCmdPipelineBarrier(cb1, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0, 0, 0, 1, &b1);
      VKOK(vkEndCommandBuffer(cb1));
      CHECK(lay((uint64_t)im, &rl, &sl, &fl) && rl == VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL && sl == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            "frame recorded, not submitted: recorded layout %u (want %d), submitted layout %u (want %d: nothing has run)", rl, (int)VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, sl, (int)VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
      /* somebody writes the buffer; an unrelated submit refills the texture: it must leave the image where the submitted work left it (SHADER_READ_ONLY), not in the recorded layout */
      __atomic_fetch_add(&mn->pad[0], 1, __ATOMIC_SEQ_CST);
      { VkCommandBuffer c0 = new_cb(d); VKOK(vkBeginCommandBuffer(c0, &bgi)); VKOK(vkEndCommandBuffer(c0)); submit_wait(d, c0, 0); vkFreeCommandBuffers(d->dev, d->pool, 1, &c0); }
      CHECK(lay((uint64_t)im, &rl, &sl, &fl) && fl == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, "refill while the next frame is only recorded: left in layout %u (want %d)", fl, (int)VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
      /* the frame is submitted: the submitted layout follows */
      submit_wait(d, cb1, 0);
      CHECK(lay((uint64_t)im, &rl, &sl, &fl) && sl == VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, "after the submit: submitted layout %u (want %d)", sl, (int)VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
      /* another write; the next submit refills with the image in TRANSFER_SRC: the refill must leave it there (the program's next barrier says so), and the pixels must be the new ones */
      for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { uint8_t *p = a.map + ((size_t)y * STRIDE + x) * 4; p[0] = (uint8_t)(x + 3); p[1] = (uint8_t)(y + 4); p[2] = 77; p[3] = 255; }
      __atomic_fetch_add(&mn->pad[0], 1, __ATOMIC_SEQ_CST);
      Buf out = make_buf(d, (VkDeviceSize)W_ * H_ * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
      memset(out.ptr, 0, (size_t)out.size);
      VkCommandBuffer cb2 = new_cb(d); VKOK(vkBeginCommandBuffer(cb2, &bgi));
      VkBufferImageCopy cp = { 0, 0, 0, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, { 0, 0, 0 }, { W_, H_, 1 } };
      vkCmdCopyImageToBuffer(cb2, im, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.buf, 1, &cp);
      barrier(cb2, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
      VKOK(vkEndCommandBuffer(cb2));
      submit_wait(d, cb2, 0);
      invalidate(d, &out, 1);
      CHECK(lay((uint64_t)im, &rl, &sl, &fl) && fl == VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, "refill with the image in TRANSFER_SRC: left in layout %u (want %d)", fl, (int)VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
      int bad = 0;
      for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { const uint8_t *p = (const uint8_t *)out.ptr + ((size_t)y * W_ + x) * 4; if (p[0] != (uint8_t)(x + 3) || p[1] != (uint8_t)(y + 4) || p[2] != 77 || p[3] != 255) bad++; }
      CHECK(!bad, "texture refilled in TRANSFER_SRC: %d pixels of %u are not the new ones", bad, W_ * H_);
      free_buf(d, &out); vkFreeCommandBuffers(d->dev, d->pool, 1, &cb1); vkFreeCommandBuffers(d->dev, d->pool, 1, &cb2); vkDestroyImage(d->dev, im, 0); vkFreeMemory(d->dev, mem, 0); }
    /* an import that does not match the image is refused */
    { FakeAhb a; fake_ahb_make(&a, W_ / 2, H_, STRIDE, 0x100 | 0x33);
      VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, 0, 0x400 };
      VkImageCreateInfo ci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
          VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
      VkImage im; VKOK(vkCreateImage(d->dev, &ci, 0, &im));
      AhbImport imp = { 1000129003, 0, &a };
      VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &imp, im, 0 };
      VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &ded, 1 << 20, 0 };
      VkDeviceMemory mem = 0;
      CHECK(vkAllocateMemory(d->dev, &mai, 0, &mem) == VK_ERROR_INVALID_EXTERNAL_HANDLE, "a buffer of another size was imported");
      vkDestroyImage(d->dev, im, 0); }
    VKOK(vkDeviceWaitIdle(d->dev));
}

/* Skia's Graphite does not put a barrier around every use of an imported window buffer: the buffer stays in one layout between frames and is drawn into by a clear / copy / blit or a
 * render pass whose initial and final layouts carry the transition. The driver used to learn "the GPU wrote this buffer" from barriers only, so such a frame was never copied back
 * into the gralloc buffer and the compositor showed the frame before (old and new pictures alternating). */
static void ahb_nobarrier_case(Dev *d) {
    if (want_minor() < 1) return;
    typedef VkResult (VKAPI_PTR *PFN_ahbprops)(VkDevice, const void *, AhbProps *);
    typedef VkResult (VKAPI_PTR *PFN_getfd)(VkDevice, const VkSemaphoreGetFdInfoKHR *, int *);
    typedef void (VKAPI_PTR *PFN_clear)(VkCommandBuffer, VkImage, VkImageLayout, const VkClearColorValue *, uint32_t, const VkImageSubresourceRange *);
    typedef void (VKAPI_PTR *PFN_copyimg)(VkCommandBuffer, VkImage, VkImageLayout, VkImage, VkImageLayout, uint32_t, const VkImageCopy *);
    PFN_ahbprops ahbprops = (PFN_ahbprops)g_gipa(g_inst, "vkGetAndroidHardwareBufferPropertiesANDROID"); PFN_getfd getfd = (PFN_getfd)g_gipa(g_inst, "vkGetSemaphoreFdKHR");
    PFN_clear clearc = (PFN_clear)g_gipa(g_inst, "vkCmdClearColorImage"); PFN_copyimg copyimg = (PFN_copyimg)g_gipa(g_inst, "vkCmdCopyImage");
    CHECK(ahbprops && getfd && clearc && copyimg, "missing entry points"); if (!(ahbprops && getfd && clearc && copyimg)) die();
    const uint32_t W_ = 64, H_ = 48, STRIDE = W_ + 16;
    FakeAhb a; fake_ahb_make(&a, W_, H_, STRIDE, 0x100 | 0x200 | 0x33);
    AhbFmtProps fp = { 1000129002 }; AhbProps pr = { 1000129001, &fp };
    VKOK(ahbprops(d->dev, &a, &pr));
    VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, 0, 0x400 };
    VkImageCreateInfo ci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
    VkImage im; VKOK(vkCreateImage(d->dev, &ci, 0, &im));
    int t = 0; while (!(pr.memoryTypeBits & (1u << t))) t++;
    AhbImport imp = { 1000129003, 0, &a };
    VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &imp, im, 0 };
    VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &ded, pr.allocationSize, (uint32_t)t };
    VkDeviceMemory mem; VKOK(vkAllocateMemory(d->dev, &mai, 0, &mem));
    VKOK(vkBindImageMemory(d->dev, im, mem, 0));
    /* a second image (not a hardware buffer) to copy from */
    VkImageCreateInfo ci2 = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, 0, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
        VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
    VkImage src; VKOK(vkCreateImage(d->dev, &ci2, 0, &src));
    VkMemoryRequirements mr; vkGetImageMemoryRequirements(d->dev, src, &mr);
    VkPhysicalDeviceMemoryProperties mp; vkGetPhysicalDeviceMemoryProperties(g_pd, &mp);
    uint32_t st = 0; while (!(mr.memoryTypeBits & (1u << st))) st++;
    VkMemoryAllocateInfo m2 = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, 0, mr.size, st }; VkDeviceMemory smem; VKOK(vkAllocateMemory(d->dev, &m2, 0, &smem)); VKOK(vkBindImageMemory(d->dev, src, smem, 0));
    /* render pass + framebuffer over the buffer's image: initial and final layout GENERAL, no barrier anywhere */
    VkImageViewCreateInfo vi = { VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, 0, 0, im, VK_IMAGE_VIEW_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { 0, 0, 0, 0 }, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
    VkImageView view; VKOK(vkCreateImageView(d->dev, &vi, 0, &view));
    VkAttachmentDescription ad = { 0, VK_FORMAT_R8G8B8A8_UNORM, VK_SAMPLE_COUNT_1_BIT, VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE, VK_ATTACHMENT_LOAD_OP_DONT_CARE, VK_ATTACHMENT_STORE_OP_DONT_CARE,
        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL };
    VkAttachmentReference ar = { 0, VK_IMAGE_LAYOUT_GENERAL };
    VkSubpassDescription sp; memset(&sp, 0, sizeof sp); sp.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS; sp.colorAttachmentCount = 1; sp.pColorAttachments = &ar;
    VkRenderPassCreateInfo rpi = { VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, 0, 0, 1, &ad, 1, &sp, 0, 0 };
    VkRenderPass rp; VKOK(vkCreateRenderPass(d->dev, &rpi, 0, &rp));
    VkFramebufferCreateInfo fbi = { VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, 0, 0, rp, 1, &view, W_, H_, 1 };
    VkFramebuffer fb; VKOK(vkCreateFramebuffer(d->dev, &fbi, 0, &fb));
    VkSemaphore sem; VKOK(vkCreateSemaphore(d->dev, &(VkSemaphoreCreateInfo){ VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO }, 0, &sem));
    VkCommandBuffer cb = new_cb(d);
    static const char *how[] = { "barrier + clear (the old way)", "clear, no barrier", "render pass, no barrier", "copy, no barrier", "a recording that was abandoned, then a clear" };
    for (int frame = 0; frame < 5; frame++) {
        VkClearColorValue cc; cc.float32[0] = (frame % 3) == 0; cc.float32[1] = (frame % 3) == 1; cc.float32[2] = (frame % 3) == 2; cc.float32[3] = 1.0f;
        if (frame == 4) { cc.float32[0] = cc.float32[1] = 0.0f; cc.float32[2] = 1.0f; cc.float32[3] = 1.0f; }
        VkImageSubresourceRange rg = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
        VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        VKOK(vkResetCommandBuffer(cb, 0)); VKOK(vkBeginCommandBuffer(cb, &bgi));
        if (frame == 0) {
            VkImageMemoryBarrier b1 = img_barrier(im, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, VK_QUEUE_FAMILY_FOREIGN_EXT, g_qf, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0, 0, 0, 1, &b1);
            clearc(cb, im, VK_IMAGE_LAYOUT_GENERAL, &cc, 1, &rg);
        } else if (frame == 1 || frame == 4) {
            if (frame == 4) {   /* a recording that touches the image and is never submitted: begun again below, it must not mark the image of the next recording */
                VKOK(vkEndCommandBuffer(cb)); VKOK(vkResetCommandBuffer(cb, 0)); VKOK(vkBeginCommandBuffer(cb, &bgi));
            }
            clearc(cb, im, VK_IMAGE_LAYOUT_GENERAL, &cc, 1, &rg);
        } else if (frame == 2) {
            VkClearValue cv; memset(&cv, 0, sizeof cv); cv.color = cc;
            VkRenderPassBeginInfo rbi = { VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, 0, rp, fb, { { 0, 0 }, { W_, H_ } }, 1, &cv };
            vkCmdBeginRenderPass(cb, &rbi, VK_SUBPASS_CONTENTS_INLINE); vkCmdEndRenderPass(cb);
        } else {
            /* the colour comes from another image, by a copy */
            VkImageMemoryBarrier b0 = img_barrier(src, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0, 0, 0, 1, &b0);
            clearc(cb, src, VK_IMAGE_LAYOUT_GENERAL, &cc, 1, &rg);
            VkMemoryBarrier mb = { VK_STRUCTURE_TYPE_MEMORY_BARRIER, 0, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT };
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &mb, 0, 0, 0, 0);
            VkImageCopy rc = { { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, { 0, 0, 0 }, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, { 0, 0, 0 }, { W_, H_, 1 } };
            copyimg(cb, src, VK_IMAGE_LAYOUT_GENERAL, im, VK_IMAGE_LAYOUT_GENERAL, 1, &rc);
        }
        VKOK(vkEndCommandBuffer(cb));
        VkSubmitInfo sub = { VK_STRUCTURE_TYPE_SUBMIT_INFO, 0, 0, 0, 0, 1, &cb, 1, &sem };
        VKOK(vkQueueSubmit(d->q, 1, &sub, 0));
        VkSemaphoreGetFdInfoKHR gi = { VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR, 0, sem, VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT };
        int fd = 99; VKOK(getfd(d->dev, &gi, &fd));
        uint8_t want[4] = { (uint8_t)(cc.float32[0] > 0.5f ? 255 : 0), (uint8_t)(cc.float32[1] > 0.5f ? 255 : 0), (uint8_t)(cc.float32[2] > 0.5f ? 255 : 0), 255 };
        int bad = 0;
        for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) if (memcmp(a.map + ((size_t)y * STRIDE + x) * 4, want, 4)) bad++;
        CHECK(!bad, "window buffer drawn by %s: %d pixels of %u kept the frame before (the buffer was not copied back)", how[frame], bad, W_ * H_);
        memset(a.map, 0x77, a.size);                                  /* (the next frame must bring its own pixels) */
    }
    VKOK(vkDeviceWaitIdle(d->dev));
    vkDestroyFramebuffer(d->dev, fb, 0); vkDestroyRenderPass(d->dev, rp, 0); vkDestroyImageView(d->dev, view, 0);
    vkDestroySemaphore(d->dev, sem, 0); vkDestroyImage(d->dev, im, 0); vkFreeMemory(d->dev, mem, 0); vkDestroyImage(d->dev, src, 0); vkFreeMemory(d->dev, smem, 0);
    vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
}
/* A consumer's import of a window buffer (SurfaceFlinger sampling an application's frame; Graphite makes that image renderable, so the driver counts it a window buffer): another program writes
 * the buffer's memory, the consumer only SAMPLES the image (acquire barrier from the foreign queue, no write access). Its stale pixels must not be copied back over the new frame - they were
 * (every barrier on a window buffer marked it written), and one picture in five on screen was the old one. A barrier that does claim a write (source access mask) but is followed by no change
 * of the pixels must not copy back either. */
static void ahb_consumer_case(Dev *d) {
    if (want_minor() < 1) return;
    typedef VkResult (VKAPI_PTR *PFN_ahbprops)(VkDevice, const void *, AhbProps *);
    typedef VkResult (VKAPI_PTR *PFN_getfd)(VkDevice, const VkSemaphoreGetFdInfoKHR *, int *);
    PFN_ahbprops ahbprops = (PFN_ahbprops)g_gipa(g_inst, "vkGetAndroidHardwareBufferPropertiesANDROID"); PFN_getfd getfd = (PFN_getfd)g_gipa(g_inst, "vkGetSemaphoreFdKHR");
    CHECK(ahbprops && getfd, "missing entry points"); if (!(ahbprops && getfd)) die();
    const uint32_t W_ = 64, H_ = 48, STRIDE = W_ + 16;
    FakeAhb a; fake_ahb_make(&a, W_, H_, STRIDE, 0x100 | 0x200 | 0x33);
    for (uint32_t y = 0; y < H_; y++) memset(a.map + (size_t)y * STRIDE * 4, 0xAA, (size_t)W_ * 4);          /* what the buffer holds when the consumer imports it */
    AhbFmtProps fp = { 1000129002 }; AhbProps pr = { 1000129001, &fp };
    VKOK(ahbprops(d->dev, &a, &pr));
    VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, 0, 0x400 };
    VkImageCreateInfo ci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
    VkImage im; VKOK(vkCreateImage(d->dev, &ci, 0, &im));
    int t = 0; while (!(pr.memoryTypeBits & (1u << t))) t++;
    AhbImport imp = { 1000129003, 0, &a };
    VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &imp, im, 0 };
    VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &ded, pr.allocationSize, (uint32_t)t };
    VkDeviceMemory mem; VKOK(vkAllocateMemory(d->dev, &mai, 0, &mem));
    VKOK(vkBindImageMemory(d->dev, im, mem, 0));                                                                /* (the fill: the image now holds 0xAA) */
    VkSemaphore sem; VKOK(vkCreateSemaphore(d->dev, &(VkSemaphoreCreateInfo){ VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO }, 0, &sem));
    VkCommandBuffer cb = new_cb(d);
    static const char *how[] = { "an acquire barrier that only samples", "a barrier with a write access and no change of the pixels" };
    for (int step = 0; step < 2; step++) {
        for (uint32_t y = 0; y < H_; y++) memset(a.map + (size_t)y * STRIDE * 4, 0x30 + step, (size_t)W_ * 4);   /* the producer's new frame, written by another program */
        VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        VKOK(vkResetCommandBuffer(cb, 0)); VKOK(vkBeginCommandBuffer(cb, &bgi));
        VkImageMemoryBarrier b = step == 0
            ? img_barrier(im, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_QUEUE_FAMILY_FOREIGN_EXT, g_qf, 0, VK_ACCESS_SHADER_READ_BIT)
            : img_barrier(im, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
        vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, 0, 0, 0, 0, 1, &b);
        VKOK(vkEndCommandBuffer(cb));
        VkSubmitInfo sub = { VK_STRUCTURE_TYPE_SUBMIT_INFO, 0, 0, 0, 0, 1, &cb, 1, &sem };
        VKOK(vkQueueSubmit(d->q, 1, &sub, 0));
        VkSemaphoreGetFdInfoKHR gi = { VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR, 0, sem, VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT };
        int fd = 99; VKOK(getfd(d->dev, &gi, &fd));
        int bad = 0;
        for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_ * 4; x++) if (a.map[(size_t)y * STRIDE * 4 + x] != 0x30 + step) bad++;
        CHECK(!bad, "consumer's import with %s: the producer's frame was overwritten in %d bytes of %u (stale pixels copied back)", how[step], bad, W_ * H_ * 4);
    }
    VKOK(vkDeviceWaitIdle(d->dev));
    vkDestroySemaphore(d->dev, sem, 0); vkDestroyImage(d->dev, im, 0); vkFreeMemory(d->dev, mem, 0);
    vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
}
/* SurfaceFlinger (Graphite) imports an application's window buffer, usage with GPU_COLOR_OUTPUT and an image with COLOR_ATTACHMENT, only to SAMPLE it. The driver took every such import for a
 * window the program draws (a "producer"), and a producer is never filled again from the buffer: the compositor kept sampling the picture the buffer held when it was imported, whatever the
 * application drew after - five ring slots, five stale pictures shown over and over ("stuck", then flickering). Only an image the GPU is seen to write is a producer. */
static void ahb_consumer_refresh_case(Dev *d) {
    if (want_minor() < 1) return;
    typedef VkResult (VKAPI_PTR *PFN_ahbprops)(VkDevice, const void *, AhbProps *);
    PFN_ahbprops ahbprops = (PFN_ahbprops)g_gipa(g_inst, "vkGetAndroidHardwareBufferPropertiesANDROID");
    CHECK(ahbprops != 0, "missing entry point"); if (!ahbprops) die();
    const uint32_t W_ = 64, H_ = 48, STRIDE = W_ + 16;
    FakeAhb a; fake_ahb_make(&a, W_, H_, STRIDE, 0x100 | 0x200 | 0x33);
    struct meta_note *mn = (struct meta_note *)(a.map + a.size - META_ROOM); memset(mn, 0, sizeof *mn); mn->magic = META_NOTE; mn->pad[0] = 1;
    for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { uint8_t *p = a.map + ((size_t)y * STRIDE + x) * 4; p[0] = 10; p[1] = 20; p[2] = 30; p[3] = 255; }
    AhbFmtProps fp = { 1000129002 }; AhbProps pr = { 1000129001, &fp };
    VKOK(ahbprops(d->dev, &a, &pr));
    VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, 0, 0x400 };
    VkImageCreateInfo ci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, { W_, H_, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL,
        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED };
    VkImage im; VKOK(vkCreateImage(d->dev, &ci, 0, &im));
    int t = 0; while (!(pr.memoryTypeBits & (1u << t))) t++;
    AhbImport imp = { 1000129003, 0, &a };
    VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, &imp, im, 0 };
    VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &ded, pr.allocationSize, (uint32_t)t };
    VkDeviceMemory mem; VKOK(vkAllocateMemory(d->dev, &mai, 0, &mem));
    VKOK(vkBindImageMemory(d->dev, im, mem, 0));                                                        /* (filled: the old picture, count 1) */
    Buf out = make_buf(d, (VkDeviceSize)W_ * H_ * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
    for (int frame = 0; frame < 3; frame++) {
        /* the application draws its next frame into the buffer (its own copy-back: pixels, then one more write counted) */
        for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) { uint8_t *p = a.map + ((size_t)y * STRIDE + x) * 4; p[0] = (uint8_t)(x + frame); p[1] = (uint8_t)(y + 2 * frame); p[2] = (uint8_t)(90 + frame); p[3] = 255; }
        __atomic_fetch_add(&mn->pad[0], 1, __ATOMIC_SEQ_CST);
        memset(out.ptr, 0, (size_t)out.size);
        VkCommandBuffer cb = new_cb(d); VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        VKOK(vkBeginCommandBuffer(cb, &bgi));
        VkImageMemoryBarrier b1 = img_barrier(im, frame ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, 0, VK_ACCESS_TRANSFER_READ_BIT);
        vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0, 0, 0, 1, &b1);
        VkBufferImageCopy cp = { 0, 0, 0, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, { 0, 0, 0 }, { W_, H_, 1 } };
        vkCmdCopyImageToBuffer(cb, im, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.buf, 1, &cp);
        barrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
        VKOK(vkEndCommandBuffer(cb));
        submit_wait(d, cb, 0);
        invalidate(d, &out, 1);
        int bad = 0;
        for (uint32_t y = 0; y < H_; y++) for (uint32_t x = 0; x < W_; x++) {
            const uint8_t *p = (const uint8_t *)out.ptr + ((size_t)y * W_ + x) * 4;
            if (!(p[0] == (uint8_t)(x + frame) && p[1] == (uint8_t)(y + 2 * frame) && p[2] == (uint8_t)(90 + frame) && p[3] == 255)) bad++;
        }
        CHECK(!bad, "consumer's import of a window buffer, application's frame %d: %d pixels of %u are not the new ones (the image kept the picture it was filled with)", frame, bad, W_ * H_);
        vkFreeCommandBuffers(d->dev, d->pool, 1, &cb);
    }
    VKOK(vkDeviceWaitIdle(d->dev));
    vkDestroyImage(d->dev, im, 0); vkFreeMemory(d->dev, mem, 0);
}
int main(int argc, char **argv) {
    g_expect_ycbcr = getenv("AEMU_VK_NOYCBCR") ? 0 : 1;
    if (argc < 3) { fprintf(stderr, "usage: e2e <libvulkan_aemu.so> <spv dir> [--threads N] [--abandon]\n"); return 2; }
    g_dir = argv[2];
    if (glh_start(g_dir) < 0) fprintf(stderr, "e2e: no GL host stand-in (%s): the GL-frame case is skipped\n", strerror(errno));
    int threads = 0, abandon = 0;
    for (int i = 3; i < argc; i++) { if (!strcmp(argv[i], "--threads") && i + 1 < argc) threads = atoi(argv[++i]); else if (!strcmp(argv[i], "--abandon")) abandon = 1;
        else if (!strcmp(argv[i], "--identity") && i + 1 < argc) {
            static char spec[512]; snprintf(spec, sizeof spec, "%s", argv[++i]); int used = 0;
            if (sscanf(spec, "%x:%x:%x:%x:%n", &g_expect.vendor, &g_expect.device, &g_expect.driver, &g_expect.type, &used) < 4 || !used) { fprintf(stderr, "e2e: bad --identity\n"); return 2; }
            g_expect.name = spec + used; g_expect.on = 1;
        } }
    void *lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!lib) { fprintf(stderr, "e2e: %s\n", dlerror()); return 2; }
    PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr)dlsym(lib, "aemu_vkGetInstanceProcAddr");
    g_gipa = gipa; g_lib = lib;
    if (!gipa) { fprintf(stderr, "e2e: no aemu_vkGetInstanceProcAddr in %s\n", argv[1]); return 2; }
    PFN_vkCreateInstance ci = (PFN_vkCreateInstance)gipa(0, "vkCreateInstance");
    CHECK(ci != 0 && gipa(0, "vkNoSuchCommand") == 0 && gipa(0, 0) == 0, "vkGetInstanceProcAddr");
    load(gipa, 0 /* the loader would not give device-level names for a null instance, this driver does */);

    instance_case(gipa);
    vk11_case(gipa);
    Dev d = make_device();
    loader_case(gipa, &d);
    extras_case(gipa, &d);
    instances_case(gipa);
    if (abandon) {
        /* leave everything behind: memory, buffers, a mapping, a command buffer in the middle of recording, then vanish */
        Buf b = make_buf(&d, 1 << 20, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, 0);
        memset(b.ptr, 1, 1 << 20);
        VkCommandBuffer cb = new_cb(&d);
        VkCommandBufferBeginInfo bgi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        VKOK(vkBeginCommandBuffer(cb, &bgi));
        vkCmdFillBuffer(cb, b.buf, 0, VK_WHOLE_SIZE, 7);
        fprintf(stderr, "e2e: abandoned (%d checks, %d failed)\n", g_checks, g_fail);
        _exit(g_fail ? 1 : 0);
    }
    compute_case(&d, 1024, 0, 3);                       /* small: pulled after the fence by itself */
    compute_case(&d, 256 * 1024, 0, 3);                 /* 1 MiB: the limit of what comes back by itself */
    compute_case(&d, 1024, 1, 2);
    compute_case(&d, 4 * 1024 * 1024, 1, 2);            /* 16 MiB: partial updates, the result is invalidated like a program that reads it must */
    {
        VkPhysicalDeviceMemoryProperties *mp = &g_mp; int nc = 0;
        for (uint32_t i = 0; i < mp->memoryTypeCount; i++) { VkMemoryPropertyFlags f = mp->memoryTypes[i].propertyFlags; if ((f & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) && !(f & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) nc = 1; }
        if (nc) { compute_case(&d, 64 * 1024, 2, 3); compute_case(&d, 4 * 1024 * 1024, 2, 2); }
        else fprintf(stderr, "e2e: SKIP non-coherent memory, this driver has none\n");
    }
    transfer_case(&d);
    ycbcr_case();
    triangle_case(&d);
    wsi_case(&d, VK_FORMAT_R8G8B8A8_UNORM);
    wsi_case(&d, VK_FORMAT_B8G8R8A8_UNORM);
    sync_fd_case(&d);
    ahb_case(&d);
    ahb_nobarrier_case(&d);
    ahb_consumer_case(&d);
    ahb_consumer_refresh_case(&d);
    pool_reset_case(&d);
    error_case(&d);
    VKOK(vkDeviceWaitIdle(d.dev));
    vkDestroyCommandPool(d.dev, d.pool, 0);
    vkDestroyDevice(d.dev, 0);

    if (threads > 0) {
        pthread_t t[16]; TArg a[16];
        if (threads > 16) threads = 16;
        for (int i = 0; i < threads; i++) { a[i].idx = i; pthread_create(&t[i], 0, thread_main, &a[i]); }
        for (int i = 0; i < threads; i++) pthread_join(t[i], 0);
    }
    vkDestroyInstance(g_inst, 0);
    fprintf(stderr, "e2e: %d checks, %d failed\n", g_checks, g_fail);
    printf(g_fail ? "FAIL\n" : "PASS\n");
    return g_fail ? 1 : 0;
}
