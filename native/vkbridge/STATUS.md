# Vulkan bridge - status

See `docs/vulkan-bridge.md`. Summary (2026-12-01):

## Done
- wire format, generator (reproducible from vk.xml 1.4.369), host, guest driver
- presenting: VK_ANDROID_native_buffer in the guest (native-buffer images, gralloc usage, acquire, release) and `VKB_OP_PRESENT` on the wire:
  the host copies the image and sends the pixels, the guest writes them into the window's gralloc buffer
- `tests/run-desktop.sh [--asan]`: end-to-end on lavapipe (`e2e.c`: compute, transfers, offscreen triangle, a stand-in for Android's loader
  presenting 7 frames in RGBA and BGRA, fences, errors, threads, vanishing client) and a hostile-guest wire test (`robust.c`, present included);
  all pass, also under ASan + UBSan
- host bugs found by the tests and fixed (double free after vkFreeMemory, null handles / outputs / arrays, count pointers) - generator + host.c
- `build-host-zig.sh` (libaemuvk.so, arm64), `build-guest-zig.sh` (vulkan.default.so, arm64 and x86-64), no NDK needed
- `VkHost.kt`, `VulkanBridge.kt` (opt-in: the "Vulkan renderer" setting under Phone GPU), wired into `GuestVm` start / stop

## Not done
- never run on a phone / with Android's loader and a firmware's gralloc (the first run will tell); Kotlin not compiled here
- Vulkan 1.2+, RGB565 swapchains, AHardwareBuffer external memory, disjoint (plane by plane) ycbcr images, external formats

## 2026-12-01: first run on a phone (Android 17 guest)
* The loader finds the driver only in `vendor/lib64/hw` (sphal namespace), see `VulkanBridge.kt`.
* That guest's libc has no `bcmp`, which clang emits for `memcmp()==0`: dlopen failed ("cannot locate symbol bcmp"). `build-guest-zig.sh` now links its own hidden `bcmp`; the drivers have no `bcmp` import.
* Android's loader fails the instance ("missing instance proc: vkGetPhysicalDeviceSparseImageFormatProperties", the app's probe then reports invalid JSON) when the driver does not answer that proc: it is answered now (no sparse formats). All 13 instance procs the loader requires resolve (checked on a desktop build).

## 2026-12-01: second phone log (Android 17 guest, OnePlus PLR110, Adreno 829) - crash in the loader's Vulkan 1.1 queries
* The bridge works as far as enumeration (probe apps list the device: "Adreno (TM) 829", API 1.0.0, 7 device extensions), but every program that goes on to call
  `vkGetPhysicalDeviceProperties2` / `Features2` died: pc 0 called from `libvulkan.so` `GetPhysicalDeviceProperties2+56` / `GetPhysicalDeviceFeatures2+56`
  (Chrome `CrGpuMain`, then Chrome aborts "Timed out waiting for GPU channel"; the `tech.incr.vulkanandroid` sample). The loader says 1.1+ to programs and calls the
  driver for these without a null check; the driver had none of them.
* Fixed in `guest.c`: all Vulkan 1.1 physical-device queries (core and `_KHR` names), `vkEnumeratePhysicalDeviceGroups`, and the four instance extensions that stand for
  them; see `docs/vulkan-bridge.md` "Vulkan 1.1's physical-device queries". `tests/e2e.c` `vk11_case` reproduces the failure on the old driver (all 11 names missing) and
  passes on the new one; `tests/run-desktop.sh` 584 checks (was 517) pass, also under ASan + UBSan. `build-guest-zig.sh` rebuilds the arm64 and x86-64 drivers (the script
  reproduced the shipped binaries byte for byte from the old source before the change).
* Not verified: the rebuilt arm64 / x86-64 drivers were not run (they need bionic); no phone run after the fix. Still unseen on a phone: a swapchain frame reaching
  SurfaceFlinger (`VKB_OP_PRESENT`). Chrome will probably still not use Vulkan (it wants `VK_ANDROID_external_memory_android_hardware_buffer`, not offered) and fall back to GL.
* Known, not from this change: `tests/run-desktop.sh --asan` ends with a 12-byte LeakSanitizer report in `tests/robust.c` (`recv_reply`, the test client), same on the
  untouched source.

## 2026-12-01: third phone log (Android 17 guest, OnePlus PLR110) - vkCreateDevice refused by the loader
* "Vulkan Android Test" (Vulkan Blocks engine) enumerated the device and then logged `E vulkan: missing dev proc: vkGetDeviceMemoryCommitment` (22 names), `vkCreateDevice failed: -3`,
  "Render system init failed": Android's loader needs the driver to have EVERY Vulkan 1.0 device command. Fixed: 19 more generated commands + 3 answered in `guest.c`
  (see NOTICE.md). `tests/e2e.c` `loader_case` checks all 121 names (list written by gen.py from the registry) through both `GetInstanceProcAddr` and `GetDeviceProcAddr`.
* GPU identity: `VkIdentity.kt` / `vkhost_identity` (the chip's name, vendor ID, device ID; the phone's own when the chip has no Vulkan). `run-desktop.sh` runs the suite against a host with a faked identity.
* hwui: `skiavk` when the bridge is up and API >= 29 (`VulkanBridge.hwuiVulkan`), file `hwui-gl` in the VM folder to keep GL.
* Same log, Chrome's `CrGpuMain` died at pc 0 inside `libvulkan.so` (+0xe394 = `GetPhysicalDeviceProperties2`, +0xe090 = `GetPhysicalDeviceFeatures2`) although the driver in that boot (192464 bytes,
  the one with the 1.1 queries) returns both names. Disassembly of the guest's `libvulkan.so`: the call goes through `[[physicalDevice]+424]` (core name) or `+432` (KHR name); `CreateInstance`
  fills slot 424 unconditionally from the driver, so the table read is not the live instance's. Suspected: one guest object for a physical device shared by two instances (the host gave the same id
  for the same phone handle) and freed with the first. Fixed on that guess (per-instance entries, `host.c`); not confirmed on a phone.
* Still not seen: a frame reaching SurfaceFlinger (`VKB_OP_PRESENT`) - the first run past vkCreateDevice will tell. Likely next walls: hwui over Vulkan needs what the driver does not offer
  (Vulkan 1.1, `VK_ANDROID_external_memory_android_hardware_buffer`, ycbcr), so `skiavk` may fail to start or be very slow (every frame is read back over the socket).
* Unchanged but worth knowing: the host passes `vkGetQueryPoolResults` / `vkCmdCopyQueryPoolResults` sizes and strides to the phone's driver as the guest gave them (valid on the wire, not checked against the API).


## 2026-12-02: Vulkan 1.1 on Android 9+
* hwui aborted "Physical device Vulkan version < 1.1" (Android 17 log). The guest driver now shows 1.1 when the guest's API level is >= 28 (1.0 below), has all 16
  Vulkan 1.1 device commands, and clears the 1.1 structures chained to Properties2 / Features2. See `docs/vulkan-bridge.md`. Desktop suite passes at both levels;
  not run on a phone. Still not offered: AHardwareBuffer external memory, ycbcr conversion, real memory sharing.

## 2026-12-02: real shared memory
* Host-visible allocations no longer go through a shadow copy. The guest makes a memfd, maps it, and sends the fd over the socket (`VKB_OP_ALLOC_SHARED`,
  SCM_RIGHTS); the host maps the same pages and imports them as the device memory with VK_EXT_external_memory_host. The program, the host and the GPU use
  the same bytes: no diffing, no MEM_WRITE / MEM_READ, no flush cost. Non-coherent types still get the host's real vkFlush / vkInvalidateMappedMemoryRanges
  (`VKB_OP_MEM_SYNC`); an invalidate is the only one answered.
* The host adds what it needs by itself: the phone's instance is made at 1.1 (when the loader can) and VK_EXT_external_memory_host is added to the device
  (the guest sends no extensions). Protocol 2: the HELLO answer carries `caps` (`VKB_CAP_SHARED`).
* Fallback, per allocation: no memfd in the guest, no extension on the phone, a memory type the driver cannot import, an alignment it cannot take -> answered
  "not shared", the guest allocates the usual way (the shadow scheme above, unchanged). `AEMU_VK_NOSHARE=1` forces that for tests (host and, in desktop
  builds, guest).
* Tests: `run-desktop.sh` runs a phase that counts the shared allocations in the host log (`REQUIRE_SHARED=1` makes zero a failure; lavapipe imports host
  pointers) and a NOSHARE phase; `robust.c` sends the new messages with and without a descriptor, with unknown devices / memory.
* Not covered by any test: a non-coherent type (lavapipe has none), so `VKB_OP_MEM_SYNC` has only been read, not run. Not run on a phone either: whether the
  phone's driver imports host pointers for the types games use, whether SELinux / seccomp allow memfd_create in the guest (if not, it falls back silently).
* Still not offered: AHardwareBuffer external memory (see the last section).

## 2026-12-02: ycbcr conversion
* `vkCreate/DestroySamplerYcbcrConversion` are carried (generated commands, new handle kind). The conversion rides in the `pNext` of `VkSamplerCreateInfo` and
  `VkImageViewCreateInfo` as one u64 (`PNEXT_YCBCR` in gen.py; every other chained structure is still dropped). Protocol 3.
* The feature: the host asks the phone (`VKB_OP_PD_CAPS`, `VKB_PDCAP_YCBCR`: Vulkan 1.1 device with `samplerYcbcrConversion`) and enables it on the device by itself
  (the guest sends no feature chain, `vkh_pre_vkCreateDevice`). The guest reports it in Features2 only when the phone has it. `AEMU_VK_NOYCBCR=1` on the host
  shows a phone without it (tests).
* Not carried: images whose planes are bound one by one (`VK_IMAGE_CREATE_DISJOINT_BIT`, `VkBindImagePlaneMemoryInfo`): `DISJOINT` is taken out of the format
  features, a query or an image asking for it is refused. Ordinary multi-planar images (NV12 ...) in one allocation work. No external formats (see below).
* Test: `e2e.c` `ycbcr_case` uploads an NV12 image (both planes), samples it in a compute shader through an immutable ycbcr sampler + view and checks luma
  everywhere and chroma where it is exact. Passes on lavapipe; not run on a phone. The extension name VK_KHR_sampler_ycbcr_conversion is not advertised (core 1.1
  names only).

## AHardwareBuffer external memory: why it is not here
* A guest AHardwareBuffer is the guest gralloc's buffer: one fd of CPU memory, linear, its shape in a note in the last bytes (`grallocwrap/note.h`). Nothing in the
  repository shares buffers with the phone's GPU. The Vulkan import (`VkImportAndroidHardwareBufferInfoANDROID`) needs an image the GPU can use over that memory.
* Over the shared memory this bridge now has, a buffer is visible to the GPU as a VkBuffer, but an image is not: an optimal-tiling image cannot be laid over a
  linear buffer, and a linear image's row pitch is the driver's choice, not the gralloc stride. Copying in and out around every submit needs the layout of the image
  at that point, which the host does not track (barriers and render pass layouts are decoded, not followed).
* What it needs: buffers allocated on the phone (a real AHardwareBuffer, imported with VK_ANDROID_external_memory_android_hardware_buffer on the host, its dma-buf fd
  handed to the guest) behind the guest's gralloc, plus the codec carrying the AHB structures in pNext (VkImportAndroidHardwareBufferInfoANDROID,
  VkExternalFormatANDROID, VkAndroidHardwareBufferFormatPropertiesANDROID ...). That is a gralloc / allocator project first, a Vulkan one second.
* The driver does not advertise VK_ANDROID_external_memory_android_hardware_buffer, and says no to external memory handle types in format queries, so programs
  take the path they take without it.

## 2026-12-03: hwui over the bridge (Android 17 log, "Failed to initialize Vulkan: Missing required external semaphore extension")
* hwui (`VulkanManager::setupDevice`) aborts without `VK_KHR_external_semaphore_fd`, and then needs AHardwareBuffer images: its window buffers are AHBs wrapped by Skia (no swapchain, so `VKB_OP_PRESENT` is not used by hwui).
* Guest driver now offers (Vulkan 1.1 shown): `VK_KHR_external_semaphore(_fd)` (sync_fd only), `VK_KHR_external_memory`, `VK_ANDROID_external_memory_android_hardware_buffer` (when libnativewindow is there),
  `VK_EXT_queue_family_foreign`, dedicated allocation / memory requirements2 / bind memory2 / maintenance1-3 / image format list, ycbcr when the phone has it.
* sync fds: export = host queue waits for the semaphore + fence wait, returns fd -1 (signalled); import = poll the fd in the guest, then an empty submit signals the semaphore.
* AHB images: image made on the phone; the gralloc buffer is mirrored through the new `VKB_OP_IMAGE_READ` / `VKB_OP_IMAGE_WRITE` (protocol 4). Textures (no GPU_COLOR_OUTPUT usage) are copied into the image at bind;
  window buffers (GPU_COLOR_OUTPUT) are copied back into the gralloc buffer when the frame's semaphore is exported, if a barrier released them to the foreign queue. Layouts are tracked from barriers
  (`vkCmdPipelineBarrier` is now a custom guest entry; foreign/external queue family indices are replaced by IGNORED, and UNDEFINED acquires from foreign keep the content).
* Tests: `e2e.c` `sync_fd_case`, `ahb_case` (fake AHardwareBuffer via `aemu_vk_test_ahb`, window frames x3, hardware bitmap, mismatched import) pass on lavapipe; whole `run-desktop.sh` passes.
* Not run on a phone. Costs: a window frame is read back over the socket (3.9 MB at 768x1280) and the export waits for the GPU. Unseen yet: Skia on this driver past device creation (it may want more), RGB565/F16 windows untested.

## 2026-12-03: hwui over Vulkan drew nothing (Android 17 log: `skia: Failed vulkan call. Error: -3, BeginCommandBuffer` / `EndCommandBuffer` / `QueueSubmit`, `VulkanManager::finishFrame(): Failed to get semaphore Fd`, Davey 1000 ms frames)
* Cause: the host's `vkResetCommandPool` handler forgot every command buffer of the pool (`vkh_remove_children`, copied from the descriptor pool reset, where the sets
  really are freed). A command pool reset only resets its command buffers; they stay allocated and Skia records into the same ones every frame. After the first reset the
  host no longer knew their ids: `vkBeginCommandBuffer` -> "unknown id" -> VK_ERROR_INITIALIZATION_FAILED (-3), then End / Submit the same, no frame ever drew.
* Fixed in `g_host.h` and in `gen.py` (`vkResetCommandPool` is no longer an OWNER; the generated file was edited by hand the same way, vk.xml is not here to regenerate it).
  `tests/e2e.c` `pool_reset_case` records / submits / resets the same two command buffers four times. Not run here (no Vulkan headers / lavapipe in this session),
  and not run on a phone: rebuild `libaemuvk.so` with `build-host-zig.sh` (the host half is what changed; the guest driver is unchanged).

## 2026-12-03 (second log): Skia's -3 errors gone, hwui still drew nothing on screen
* The log after the command-pool fix: no more `Failed vulkan call`, layers have buffers in SurfaceFlinger, but fb0 stayed black: the frames were drawn on the phone and never
  copied back into the window's gralloc buffer. The copy-back (`ahb_download_device`, at `vkGetSemaphoreFdKHR`) needed `producer` (gralloc usage GPU_COLOR_OUTPUT in
  `AHardwareBuffer_describe`) AND a barrier to the foreign queue family. A buffer not flagged as producer was treated as a texture (copied in at bind, never out); a frame
  without that exact barrier was never copied.
* Now: producer also when the image was created with COLOR_ATTACHMENT usage; a window buffer is copied back after any barrier that names it (not only the release to foreign).
* New log lines (tag aemu-vk, `logcat`): `hardware buffer WxH ... usage 0x..: window (copied back)|texture (copied in)` (first 12), `window buffer WxH copied back (layout N, K sampled
  bytes non-zero)` (first 6), `a window buffer was drawn but is in an unknown layout / not bound: not copied back`. If the next log shows none of them, hwui's buffers
  never reach this path (the first line tells which).
* Not run on a phone; guest drivers (arm64 + x86-64) rebuilt, desktop suite not run in this session.

## 2026-12-03 (third log): frames copied back correctly, still nothing on screen
* The log shows `aemu-vk: hardware buffer ... usage 0xb33: window (copied back)` and `window buffer WxH copied back (... non-zero)`: hwui over Vulkan draws and its pixels are in the
  gralloc buffers. `screen-timing.txt` has `framebuffer_updates 0` and `gpu_frames_submitted` ~12: the screen is in GPU passthrough (SurfaceFlinger posts its own frames; fb0 black is
  normal there), so the missing piece was between the buffer and SurfaceFlinger.
* Cause: SurfaceFlinger's RenderEngine runs through the GL bridge, which sends a gralloc buffer to the phone's GPU only when the buffer's count of writes (`meta_note.pad[0]`,
  bumped by the gralloc on every lock for writing) changed (`glbridge/guest.c` `image_upload`). The Vulkan driver wrote the frame straight into the mapping, the count never moved,
  and SurfaceFlinger drew the buffer's first (black) upload for ever.
* Fixed: `ahb_wrote()` in `guest.c` bumps that count after every copy-back (atomic add; logs `a window buffer has no write counter` if the note is not there, which would mean a gralloc built
  without AEMU_META). Both guest drivers rebuilt. Not run on a phone.

## 2026-12-03 (fourth log): it renders, but icons do not draw
* No error in the log; read from the code. hwui's hardware-bitmap uploader (icons: 112x112 buffers, gralloc usage 0xb33 = sampled + colour output) draws the bitmap into the AHardwareBuffer
  through one VkImage, flushes and waits on a FENCE (CPU sync): no semaphore export, so the copy-back into the gralloc buffer never ran, and the bitmap's later images (other VkImage of
  the same buffer, made when the render thread samples it) were bound as "window": no upload at bind. Empty textures = icons missing.
* Changed (`guest.c`): (1) a barrier naming a window/producer image marks it `pending`; a `vkQueueSubmit` after it makes it `dirty` (a half-recorded frame is never copied);
  (2) successful `vkWaitForFences` / `vkGetFenceStatus` / `vkQueueWaitIdle` / `vkDeviceWaitIdle` copy dirty buffers back (`ahb_sync`), as the semaphore export does; (3) every AHB image gets
  the gralloc content at bind (`ahb_upload`), producers too. Both guest drivers rebuilt. Not run on a phone.
* Cost: a window buffer is also uploaded once when its image is bound (3.9 MB at 768x1280), and a fence wait after a frame's submit copies that frame early (the export then finds nothing to do).

## 2026-12-03 (fifth log): the "Vulkan Android Test" sample (tech.incr.vulkanandroid) shows nothing
* Not hwui: the sample is a NativeActivity that makes a VkSwapchainKHR through Android's loader (VK_ANDROID_native_buffer, `vkQueueSignalReleaseImageANDROID` -> `VKB_OP_PRESENT`).
  The log is clean up to `Engine initialized successfully`, swapchain of 5 images, device 'Samsung Xclipse 530': it draws, the host copies the frame back, the guest driver writes it into the
  gralloc buffer - and SurfaceFlinger shows the buffer's first (black) upload for ever.
* Cause: the same one as hwui's (third log above), in the other writer. `wsi_store()` (the swapchain path) put the pixels into the buffer's mapping without moving the gralloc's count of writes
  (`meta_note.pad[0]`); only `ahb_wrote()` (hwui's path) did. The GL bridge's `image_upload` sends a buffer to the phone's GPU only when that count changes.
* Fixed (`guest.c`): `wsi_wrote()` bumps the count after every stored swapchain frame (both the engine gralloc's mapping in this process, `h->base`, and the mapped-here fallback, before the munmap);
  logs `a swapchain buffer has no write counter` (3 times) when the note is not there. Both guest drivers rebuilt (`build-guest-zig.sh all`, same imports as before).
* Test: `e2e.c` swapchain case: every buffer now has the engine gralloc's note at its end, and each frame must leave `pad[0]` at 1, 2, 3 ... (once per present of that image). Fails with
  "write counter 0, want 1" on the old driver, passes on the new one; whole `run-desktop.sh` passes (lavapipe: 1226 / 2062 / 1188 checks, 0 failed). Not run on a phone.
* Also seen in that log, not changed: the sample's first frame is slow (`do_init ... took 4572 ms`, "Fully drawn +17 s") - every swapchain frame is read back over the socket (3.9 MB at 768x1280).

## 2026-12-03: device features chained in pNext were dropped (HyperOS 4 launcher: wallpaper only, no icons / text)
* `aemu_vkCreateDevice` sent `pNext = 0`, so a program that enables features through a `VkPhysicalDeviceFeatures2` chain (pEnabledFeatures NULL; Impeller, which the HyperOS 4
  launcher is built on, does) ran on a phone device with none of them enabled. Now the Features2 block is sent as the plain feature set (`pEnabledFeatures`), and the first three
  calls log `vkCreateDevice: N features enabled through a Features2 chain (...)` (tag aemu-vk).
* Not confirmed to be the cause of the missing icons / text. Not run on a phone; desktop suite not run. Both guest drivers rebuilt (same imports as before; the unmodified source
  reproduced the shipped arm64 binary byte for byte first).

## 2026-12-03 (sixth log): graphical glitches while the HyperOS 4 launcher plays an app's open / close animation (Vulkan renderer on)
* From the log (`aemu-vk` + launcher lines, no crash, no Vulkan error): the launcher (Impeller / Flutter) registers an AHardwareBuffer as a texture at the start of an
  animation (`shell_holder_register_ahb_texture_image_with_colorspace`; the sampled-only buffers logged as `texture (copied in)` above) and draws it while the app window opens / closes.
  The bridge copied such a buffer into its phone-side image ONCE, when the image's memory was bound; a buffer written afterwards (SurfaceFlinger's screenshot of a window, another image
  of the same buffer - hwui's hardware-bitmap uploader -, a CPU lock) never reached the GPU, so the animation could sample an old (empty / previous) picture.
* `guest.c`: `ahb_refresh()` (called before every `vkQueueSubmit`): a texture image (bound, not a producer) whose gralloc write count (`meta_note.pad[0]`) moved since it was filled is
  filled again (`ahb_upload_ex(r, 1)`, the tracked layout is left alone). `ahbrec.seen` is the count read just before the pixels are copied (a write that lands during the copy moves it
  again and the next submit refills). Producers (window buffers, images the GPU wrote) are never filled from the buffer after the bind. No gralloc note -> count 0 -> old behaviour.
  Log: `texture hardware buffer WxH changed (writes A -> B): filled again` (first 12).
* `guest.c` `vkCmdPipelineBarrier`: an AHB image's `UNDEFINED` old layout now keeps the content for any bound image with a known layout, not only for a transfer from the foreign queue.
  Impeller's first use of an imported texture is UNDEFINED -> SHADER_READ_ONLY with no queue family change, which lets the phone's driver drop what the bind filled in.
* Test: `e2e.c` `ahb_case` "a texture somebody else writes after the bind" (fails on the old driver: all 3072 pixels stale; passes now); the whole `run-desktop.sh` passes (lavapipe).
  Both guest drivers rebuilt (`build-guest-zig.sh all`; the unmodified source reproduced the shipped arm64 and x86_64 binaries byte for byte first; same imports).
* NOT confirmed on a phone: no log of an animation with the new driver exists. If glitches remain, the next log should show `texture hardware buffer ... filled again` lines when an
  animation starts (if none appear, the animation's pictures are not AHB textures and the cause is elsewhere: look at `window buffer ... copied back` timing and `Davey` lines).

## 2026-12-03: fewer copies of a frame (no behaviour change)
* `host.c`: `VKB_OP_PRESENT` / `VKB_OP_IMAGE_READ` answer with the presenter's mapping sent straight from where it lives (`Conn.tail`, one `writev`), instead of copying the frame
  (3.9 MB at 768x1280) into the reply buffer first. Same bytes on the wire, same padding to 4. `build-host-zig.sh` imports `writev` for it (`writev@LIBC`, the only new import).
* `guest.c` `ahb_upload_ex`: the buffer's rows are gathered straight into the outgoing message; the malloc'd "tight" copy of the whole frame is gone.
* Not changed: protocol, opcodes, command hash, every answer, every log line, the guest drivers' import / export sets (identical to the shipped ones).
* Checked: `run-desktop.sh` and `--asan` give the same check counts as before the change (2081 / 1245 / 1248 / 1207 / abandoned 553 / robust 414, 0 failed; the 12-byte
  `robust.c recv_reply` leak is the known one). The unmodified sources reproduced the shipped `libaemuvk.so` and both guest drivers byte for byte before they were rebuilt.
* Not measured on a phone, not run on a phone.

## 2026-12-03: why is it slow? counters first (Impeller on a Snapdragon 8 Gen 5: "slideshow")
* No profile of that phone exists, so nothing below is a fix for it yet. What was added so ONE run answers it (logcat, tag `aemu-vk`):
  - `host-visible memory type N (flags ..., K KB) is COPIED, not shared: <reason>` (first 8): until now the fallback to the copy scheme was silent. Reasons: host offers no
    shared memory / the guest cannot make a memfd / mmap failed / the phone's driver would not import the pages.
  - `perf 3.0s: submits N | shadow scan .. ms (.. MB compared, .. MB sent) | pull .. | buffer fill .. | buffer copy-back .. | present .. | host-visible memory: A shared, B copied`
    every ~3 s while programs submit. Lock free, `PF_INTERVAL_NS` overrides the interval (desktop tests).
* How to read it: `copied` > 0 with large `MB compared` = the copy scheme is running and every submit compares all the mapped memory (Impeller maps big arenas) -> fix is the
  shared path, not the renderer. `present` / `buffer copy-back` ms near the frame time = the per-frame readback is the cost. Both small = the time is not in the bridge.
* `build-guest-zig.sh`: the hidden `bcmp` (needed because Android 17's libc has none) compared one volatile byte at a time; now 64 bytes per step (about 2-3x on a desktop
  micro-benchmark, same results). Only the shadow scheme calls it. New import: `clock_gettime@LIBC` (nothing else changed in either guest driver).
* Desktop suite: same check counts as before (2081 / 1245 / 1248 / 1207 / 553 / 414, 0 failed), also under ASan + UBSan (the known 12-byte robust.c leak only).

## 2026-12-03: the phone refuses the shared-memory import (log tvvb3n, Snapdragon 8 Gen 5 / Adreno 829, Android 17 guest)
* From the log: every host-visible allocation is `COPIED, not shared: ... (host said not shared)` (memory type 6, flags 0xf; perf lines: `0 shared, N copied`, up to 2780 MB
  compared in 3 s). The guest made the memfd and mapped it; the host answered "not shared". Which of the host's checks said no is NOT in the log: `host.c` logs through its own
  process, and no bundle file has that log. So the cause is not known yet; nothing here claims it.
* The answer now says why: when not shared, the answer's VkResult slot holds a `SH_*` code and its id slot a detail (an older guest ignores both when told "not shared"; no
  protocol change). The guest prints `the host's reason N: <text>; detail 0x..` after the COPIED line (first 8). Codes: 2 extension not enabled on the device (detail bit 1
  clear = the driver does not list VK_EXT_external_memory_host), 4 alignment, 5 descriptor size, 6/7 mmap (errno), 8 vkGetMemoryHostPointerPropertiesEXT (VkResult),
  9 no importable type (type << 32 | memoryTypeBits), 10 vkAllocateMemory (type << 32 | VkResult), 11 vkMapMemory.
* One real change in behaviour: the host used to refuse when the driver does not import host pages as the memory type the guest asked for (`memoryTypeBits` from
  vkGetMemoryHostPointerPropertiesEXT lacks it). Now it imports them as the best other host-visible type the driver accepts (coherent when the guest's type is, cached and
  device-local as close as possible); `shared memory: type A imported as type B` goes to the host's logcat (`aemu-vk`). Not run on a phone: a driver whose importable types differ
  from the guest's type is not something lavapipe has (one type). If the extension is simply not offered by the Adreno driver, this changes nothing and code 2 will say so.
* The host's logcat now also has `device: VK_EXT_external_memory_host offered / NOT offered by the phone's driver` (first 4 devices) and `shared memory refused: reason ..`.
* Checked: `run-desktop.sh` gives the same check counts as before (2081 / 1245 / 1248 / 1207 / 553 / 414, 0 failed; 112 shared allocations on lavapipe). The unmodified sources reproduced
  the shipped `libaemuvk.so` and both guest drivers byte for byte first; rebuilt after the change, the import sets are identical. Not run on a phone.

## 2026-12-03 (second log, tvvb3n-114431): the cause is confirmed - the Adreno driver does not offer VK_EXT_external_memory_host
* Guest log: `the host's reason 2 ... detail 0x1` on every COPIED line: the loader is 1.1, the phone's device does not list VK_EXT_external_memory_host. So the host-pointer import
  cannot work on this phone, whatever the memory type (the type fallback added earlier changes nothing here; it stays for drivers that do list the extension).
* Nothing fixes this inside the host-pointer scheme. The other way is to turn it round: the phone's driver makes the memory, exports it (VK_KHR_external_memory_fd +
  VK_EXT_external_memory_dma_buf), the guest maps the dma-buf fd. Whether that works on Adreno is unknown (is the extension listed, can a host-visible type be exported, can
  the guest mmap the fd, are the pages the ones vkMapMemory shows), so nothing of it is built: only a probe.
* Probe (`dmabuf_probe`, host.c): when the host-pointer extension is missing, the host also enables VK_KHR_external_memory(_fd) + VK_EXT_external_memory_dma_buf if the device lists
  them, and on the first shared allocation makes a 64 KB exportable allocation of the guest's type, exports it, maps the fd in the host and compares with vkMapMemory. Answer
  code 14, detail = bits (low byte 1 alloc, 2 fd, 4 mmap, 8 same bytes; next byte the device state; high 32 bits the first failure). The guest prints it as `the host's reason 14`.
  `AEMU_VK_NOHOSTPTR=1` on the host forces this path for tests. Nothing is shared by it: allocations stay copied.
* Desktop suite: same check counts as before, 0 failed, 112 shared allocations (default); with `AEMU_VK_NOHOSTPTR=1` all phases pass in the copy scheme and the probe reports
  `0xfffffffe00007900` (lavapipe cannot make a dma-buf in the sandbox: export allocation failed). Host and guest import sets unchanged. Not run on a phone.


## 2026-12-03: shared memory fallback - a real AHardwareBuffer (BLOB), made by the host
* Why: the Adreno driver does not offer VK_EXT_external_memory_host, so the guest's memfd pages cannot be imported and every host-visible allocation took the copy scheme.
  The turned-round way: the host makes the memory. One on-device report (Adreno 830, Android 16, an ordinary app's SELinux domain) found a BLOB AHardwareBuffer works for this:
  CPU writes reach the GPU and come back with zero wrong words over 2 x 64 MB with no flush / invalidate, mapping speed matches plain memory (cached, coherent).
  Android's docs say a BLOB buffer can be locked for read/write by several threads or processes at once. (That report is not from this repository; nothing here has run on a phone.)
* How (`host.c` `alloc_shared_ahb`): the order per allocation is unchanged - the guest's memfd import first - and when that says no (any reason) and the guest said it can take a
  descriptor back, the host does `AHardwareBuffer_allocate` (BLOB, width = size, height 1, CPU read/write often + GPU_DATA_BUFFER), takes the dma-buf fd from the buffer's native handle
  (the first fd big enough), maps it, `vkGetAndroidHardwareBufferPropertiesANDROID`, imports it with `VkImportAndroidHardwareBufferInfoANDROID` as the best host-visible type the buffer
  allows (`pick_import_type`, coherent when the guest's type is), and answers `shared = 2` with a dup of the fd attached to the reply (SCM_RIGHTS). The guest maps THAT fd instead of its memfd.
  The AHardwareBuffer is released with the memory (`ent_free`, after the unmap). The libraries are found with dlopen (libnativewindow.so), so no new link dependency.
* Safety check: for a coherent type the host writes two bytes through the dma-buf mapping and reads them through `vkMapMemory` of the imported memory; a mismatch (a wrong fd from the handle) is
  refused (`SH_AHB_CHECK`) and the allocation falls back to the copy scheme. A non-coherent type still gets the host's real flush / invalidate (`VKB_OP_MEM_SYNC`), as before.
* The host adds VK_ANDROID_external_memory_android_hardware_buffer (+ VK_EXT_queue_family_foreign, VK_KHR_external_memory / dedicated_allocation / sampler_ycbcr_conversion when listed) to the device
  by itself. `AEMU_VK_NOAHB=1` (host) turns the fallback off. `AEMU_VK_AHB=1` (host) goes straight to it, skipping the memfd import - for trying it on a phone where the host-pointer import works.
  The dma-buf probe (`dmabuf_probe`) now runs only when the AHB extension is missing or `AEMU_VK_DMABUF_PROBE=1`.
* Protocol (still 4, compatible both ways): HELLO caps bit `VKB_CAP_SHARED_FD`; `VKB_OP_ALLOC_SHARED` has an optional trailing `u32 flags` (bit 0: the guest can take a descriptor back). A guest without it
  never gets shared = 2; a host without it never sees the flag. New reason codes 15..24 (`host_reason` in guest.c). The guest reads every answer's length with `recvmsg` to catch the descriptor.
  If the guest cannot map the host's descriptor, the memory is used through the copy scheme (MEM_WRITE / MEM_READ over the host's mapping); it is not leaked.
* Tests (`run-desktop.sh`, two new phases; lavapipe has no AHardwareBuffer): `AEMU_VK_AHB_FAKE=1` swaps the AHardwareBuffer for a memfd the host makes, imports as host pages and sends back, which runs
  everything else for real: the flag, the answer with a descriptor, the guest mapping the host's fd, freeing. e2e passes (1245 / 2081 checks, 0 failed, 112 allocations made by the host); with
  `AEMU_VK_NOAHB` none come from the fallback. Also passes under ASan + UBSan with `ASAN_OPTIONS=detect_leaks=0` (the known 12-byte `robust.c` leak otherwise stops the script before these phases).
* NOT covered by any test and never run: the real AHardwareBuffer calls and the Vulkan AHB import (`alloc_shared_ahb` outside the stand-in), the fd choice from a real gralloc handle, SELinux / seccomp
  letting the guest process map a dma-buf, and the Adreno numbers above on this app. `libaemuvk.so` and both guest drivers were rebuilt (`build-host-zig.sh`, `build-guest-zig.sh all`): new imports
  `fcntl lseek sendmsg syscall` (host), `recvmsg` (guest), nothing else. What to look for in a log: host `shared memory: AHardwareBuffer BLOB ...` / `AHardwareBuffer fallback refused: reason N`, guest
  `is SHARED through the host's AHardwareBuffer` and the `perf` line's `shared` count going up.

## 2026-12-03: 32-bit guests (arm32, x86), Android 8.0+
* `build-guest-zig.sh arm32|x86`; `guest.c` `AEMU_BIONIC32` (mmap64 / ftruncate64 / bionic timespec / plain dlsym), 64-bit atomics on 8-aligned storage on i386 (`aemu_u64a`), no wrap of `(size_t)m->size` on 32-bit.
* `VulkanBridge`: the 32-bit driver only from API 26 (`MIN_API_32`), `bitsFor()` and its unit test.
* `tests/run-desktop.sh --m32`: guest driver + test app as 32-bit programs against the 64-bit host: ALL PASS. Not run: the arm32 build (no ARM host here), anything on a phone or with Android's 32-bit loader.


## 2026-12-06: animation flicker (old / new frame alternating) - layouts named to the phone's driver by fills and copy-backs
* Suspected cause, found by reading (NOT confirmed on a phone): `ahbrec.layout` is moved by every RECORDED barrier, but the phone's image is only where the SUBMITTED work left it.
  With a frame recorded before the one before it ran (animations), (1) `ahb_refresh` -> `ahb_upload_ex` always left the image in SHADER_READ_ONLY, and (2) `ahb_download_device` read it in the recorded
  layout: both told the phone's driver a layout the image was not in (undefined behaviour: stale / half-decompressed pixels, a texture or window flickering between the old and the new picture).
* `guest.c`: `ahbrec.xlayout` = layout as of the submitted command buffers (barriers are queued per command buffer, `cbt_add`, applied in `ahb_submitted` in submission order). A refill leaves the image
  in `xlayout` (SHADER_READ_ONLY only at the bind, or when `xlayout` is a layout the host cannot take: logged), a copy-back reads in `xlayout`. Logs (first few): `window buffer WxH copied back in layout A
  (the layout recorded so far is B)` and `texture hardware buffer ... left in SHADER_READ_ONLY`. If these appear while the flicker happens, the cause is confirmed.
* Test: `e2e.c` (after "a texture somebody else writes"): recorded vs submitted layout, refill with the next frame only recorded / with the image in TRANSFER_SRC. Needs `aemu_vk_test_ahb_layouts`
  (desktop builds only: the shipped drivers' export set is unchanged). Fails if `ahb_io_layout` returns the recorded layout. `run-desktop.sh` passes (lavapipe), also under ASan + UBSan.
* Not changed: producers are still never refilled from the buffer after the bind; no hook for render-pass layout transitions (initial / final layout), which neither `layout` nor `xlayout` sees.
* Rebuilt: arm64, x86_64, arm32, x86 guest drivers (same imports / exports as the build from the unpatched source). The host (`libaemuvk.so`) is untouched. Not run on a phone.


## 2026-12-06 (second entry): the flicker is the texture refill racing the writer (log sduz9c, video aemu-20261206-112517)
* Video: a screen of an animation (blurred dialog) that shows a repeating run of five pictures whose panel offset and dimming jump back and forth (the panel's top edge at about 35, 48, 48, 42, 65 on a 285 px high thumbnail,
  instead of a steady motion), and long stretches of one old picture - frames shown out of order, not a layout glitch. The log (the build with `ahbtrace`) shows the layout fix of the entry
  above was not the cause: every copy-back reads `layout 2 (recorded 2)`, every `submit marks img X dirty` is followed by its `copy-back img X`, the SurfaceFlinger output buffers (7b, ba, c3)
  are written in strict rotation. What moves in lockstep are four CPU-writable RGBX textures (`usage 0x933`, 79 / b8 / c1 / c5): each is `REFILL`ed about once per frame, `count N+1 seen N`.
* Cause (read from `gralloc_wrap.c` `w_lock`): the gralloc's write count (`meta_note.pad[0]`) is bumped when a writer LOCKS the buffer for writing - before it has drawn a pixel - and `w_unlock`
  bumps nothing. `ahb_refresh` (before every `vkQueueSubmit`, for EVERY bound texture) filled the image when the count moved and recorded the new count as `seen`. A submit that lands inside
  the writer's draw (SurfaceFlinger's frame for any other layer, any frame, 90-144 per second) therefore copied the buffer's OLD pixels (the ones from several frames ago, the buffer is one of
  a rotation of four) and marked them current; the finished frame (unlock, queueBuffer) moves no count, so the compositor then sampled the old pixels. Whether a frame came out right or
  several frames old depended on where the submit fell: old / new frames alternating. (The GL bridge reads the count when the buffer is bound as a texture, i.e. after the writer has queued it.)
* `guest.c`: a fill now keeps a hash of the pixels it sent (`ahbrec.sig`, taken from the tight copy in the message; `ahb_hash`: four multiply chains, whole rows, every n-th row beyond 4 MB, the
  padding of a row never counts) and a deadline `watch_until` (1 s). `ahb_refresh` still fills on a moved count, and in addition, for textures filled in the last second, hashes the live buffer
  and fills again when it differs from what the last fill sent (`REFILL (pixels moved behind the count)` in the trace, `texture hardware buffer WxH: pixels changed after the fill although the write
  count did not` in the log, first 12). Measured on a desktop: ~50 us per MB hashed, at most ~4 MB (about 0.1 ms for 540x960, 0.3 ms for 1080x2400) per texture per submit, only inside the window.
  `ahbtrace`: the `skipped (producer)` lines are gone (they used up the 80 lines a second and hid the submit / copy-back lines in the last log).
* Test: `e2e.c` "a texture whose writer LOCKED it before the pixels did" (count moves, submit fills the old pixels, pixels change without a count, next submit must show them): fails on the
  old driver (`the image kept the pixels of the premature fill`), passes now. `run-desktop.sh` 1278 / 2152 / 1316 checks, 0 failed, also with `--asan` (lavapipe, Mesa 25.2.8).
* Rebuilt: arm64, x86_64, arm32, x86 guest drivers (`build-guest-zig.sh all`, zig 0.17.1; the unmodified source reproduced all four shipped binaries byte for byte first; dynamic symbol
  sets identical to the shipped ones). The host (`libaemuvk.so`) is untouched. NOT run on a phone.
* Not covered: a writer that takes longer than a second from lock to unlock (the texture stays as it was until the next lock); a writer that changes pixels outside every sampled row of a buffer
  bigger than 4 MB. The exact fix would be a second count bump at `w_unlock` (and "locked" state in the count), which means rebuilding `gralloc.default.so` of every Android 17 engine; not done.


## 2026-12-06 (third entry): the write count moves again at unlock - gralloc rebuilt for every engine
* `native/grallocwrap/gralloc_wrap.c`: `w_lock` for writing still adds 1 to `meta_note.pad[0]` and now also sets `NOTE_LOCKED` (bit 63, `note.h`) for as long as the lock is open; `w_unlock` clears the bit and adds 1 again, only when it was set
  (unlocking a read lock moves nothing). The count therefore moves once when a writer starts and once when it has finished, so a texture fill that landed inside the writer's draw (the case of the entry above)
  is repeated at the next submit, from the finished pixels, without the hash. The adds are atomic (the driver's own copy-back bump, `note_ctr_inc`, adds to the same word). Readers only compare the value with the one they saw (`guest.c`, `glbridge/guest.c`, host `gen`): none needed a change.
  The 1 s hash in `guest.c` stays: it still covers a writer that never goes through this gralloc's lock / unlock (the Vulkan driver's own copy-backs, `lock_ycbcr`, which takes the wrapped module's lock directly).
* Test: `native/grallocwrap/test_count.c` (desktop, includes `gralloc_wrap.c` with a fake wrapped module): lock / unlock / read lock / unlock without lock / failed lock / foreign handle / null handle / the driver's bump inside a lock / 4 threads; ALL PASS (also with UBSan).
* Rebuilt with zig 0.17.1 (`native/grallocwrap/build-zig.sh`, no NDK; the 32-bit builds carry their own division helpers, `rt32.c`): arm64 of n64-23, 26-31, 33-37; arm32 of n64-23, 26-31; x86-64 of common-x86_64 and n64-30/x86_64; all with `-DAEMU_META`, 6.0 also `-DNOTE_FB_USAGE -DREAL_DIR=/system` as `build23.sh`.
  Imports are the same set as the shipped n64-28 build (pthread_mutex_lock/unlock, getpid, socket, connect, close, write, read, dlopen, dlsym, malloc, memcpy, free, open), no atomic / compiler helpers (inline ldaxr / ldrexd / lock-prefixed on arm64 / arm32 / x86-64), export `HMI`, soname `gralloc.default.so`.
  n64-36 and n64-37 are still byte-identical (`Gralloc5On16Test`).
* The shipped n64-31...37 arm64 builds (6928 bytes) were older than the source: they had no `lock_ycbcr` failure log (`/data/misc/cameraserver/ycbcr.log`, import `open`); the rebuilt ones have it, like the shipped 26-30 ones.
* NOT run on a phone / with bionic. NOT byte-reproduced: the shipped binaries come from the NDK's clang, these from zig's (sizes differ).


## 2026-12-06 (fourth entry): the flicker is SurfaceFlinger's Vulkan textures reading frames that are still on the host (log sduz9c, videos 114021 / 130402)
* Video 130402 (after the entries above): home screen and app drawer alternate every other frame while the drawer slides up - old and new pictures, not a layout glitch.
* Cause (read from `glbridge/guest.c` `bridge_swap`, `glbridge/host.c` `buf_read`, `grallocwrap/gralloc_wrap.c` `w_lock` / `gpu_fetch`): a program that draws through the GL bridge does NOT write its frame into the
  gralloc buffer's memory. `bridge_swap` counts `meta_note.pad[1]` up and sends `OP_SWAP_BUF`: the frame stays in the host's buffer of that number. The guest's memory is brought up to date only when somebody LOCKS the
  buffer (`w_lock` -> `gpu_fetch` -> `OP_BUF_READ`; the host answers once per frame). SurfaceFlinger's old RenderEngine (GL bridge) binds the host's own buffer and never needed that; SkiaVk (this log: "Threaded RenderEngine with
  SkiaVk Backend") reads the memory through `ahb_upload_ex`, which never fetched. It saw the frame that some other lock happened to fetch last (and the write count moves only for those locks): old and new frames alternating.
  This also explains why the three earlier entries (layouts, count race, count at unlock) left the symptom: they fixed real races on the count, but the pixels were not in the memory to begin with.
* `guest.c`: `ahb_frame()` reads `pad[1]`; `ahb_host_fetch()` asks the GL host for the newest frame the way `gpu_fetch` does (own connection to /dev/socket/aemu_gl, 1 s poll, rows straight into the mapping, only RGBA / RGBX);
  `ahb_upload_ex` fetches before it reads the count (`ahbrec.seen_frame`); `ahb_refresh` fills a texture when `pad[1]` moved, not only when the write count did. A failed / broken-off fetch is not marked seen: retried at the next submit.
  Log: `texture hardware buffer WxH: frame N fetched from the GL host` (first 8), `no GL host at ...` (twice); `ahbtrace` says `REFILL (new GL frame)`.
* Rebuilt: arm64, x86_64, arm32, x86 guest drivers (`build-guest-zig.sh all`, zig 0.17.1). Imports identical to the previous build (poll / read / send / socket / connect / close / getpid were already imported). `guest.c` also compiles clean with gcc in the desktop-test configuration.
* NOT run: `tests/run-desktop.sh` (no lavapipe / glslang here) and nothing on a phone. If the flicker stays, send a log with `ahbtrace` on: a `REFILL (new GL frame)` line per app frame means the fetch is running; none means the textures are not GL-bridge frames and the cause is elsewhere.


## 2026-12-06 (fifth entry): the fourth entry's fetch stalled SurfaceFlinger - the GL-frame fetch no longer holds the driver's lock (videos 132746 / 132845)
* Videos 132746 and 132845 (built with the fourth entry): lock screen, then black with only the status bar; later a "Pixel Launcher isn't responding" dialog and a blank launcher. Worse than the
  alternating frames of 130402, and not a flicker: a stall. (No log came with them; what follows is read from the code and reproduced on the desktop.)
* Cause: `ahb_refresh` called `ahb_host_fetch` for every texture whose GL frame number moved, inside `vkQueueSubmit`, WITH `G.mu` HELD, and each call is a synchronous round trip to the GL host
  (`OP_BUF_READ`: the host waits up to 250 ms for a frame that is on its way, up to 200 ms for the GPU, reads the frame back on the phone's GPU and sends it) with a 1 s poll on the guest side.
  Android 18 SurfaceFlinger composes through Vulkan only, so every layer of every frame is such a texture: its submits stopped for tens of ms (or far more) a frame, every other thread of the
  process waited on the same lock, apps could not dequeue buffers (the launcher ANR). Reproduced: `tests/e2e.c` "a texture whose buffer the program drew through the GL bridge" - with a GL host
  that takes 250 ms to answer, another thread's driver call waited 249 ms (699 ms for a 700 ms host) on the old driver.
* Fix (`guest.c`): `ahb_refresh` is now three steps - (1) under `G.mu`, collect the textures with a newer GL frame (at most `AHB_FETCH_MAX` = 6 per submit) and their buffer ids; (2) release `G.mu`
  and fetch (`ahb_gl_fetch`: own mutex for the one GL connection, answer read into a private buffer, wait for the answer at most 300 ms - the connection is dropped on a late answer, as a late
  answer would be read as the next one's); (3) take `G.mu` again, find each texture by image id (it may be gone), copy the rows into its buffer, fill. A fetch that took more than 12 ms keeps
  that texture from being fetched again for as long as it took (at most half the time goes into fetching), a failed one for 200 ms; while it waits the image keeps the previous frame. The bind
  still fetches under the lock (once per new buffer; `ahb_host_fetch` is now a thin wrapper of the same function). New counters: the `perf` line has `GL frames fetched N x ms (MB)`, and the first
  slow ones are logged (`GL frame fetch for a WxH texture took N ms`).
* Test: `e2e.c` has a stand-in for the GL host (`glh_*`; the driver is built with `-DAEMU_GL_SOCKET=<out>/aemu_gl` in `run-desktop.sh`): frame fetched and filled once per frame (no second request),
  another thread not held up while the host takes 250 ms, a host that answers after 700 ms gives up in bounded time and the picture stays. Fails on the old driver (3 checks), passes on the new one;
  whole suite 1371 / 2207 / 1374 checks, 0 failed, also with `--asan` (`ASAN_OPTIONS=detect_leaks=0`). Lavapipe, Mesa 25.x.
* Rebuilt: arm64, x86_64, arm32, x86 guest drivers (zig 0.17.1; the unmodified source reproduced the shipped arm64 driver byte for byte first; imports and exports of all four identical to before).
  The host (`libaemuvk.so`) and the GL host are untouched. NOT run on a phone.
* What to look for in the next log: the `perf` line's `GL frames fetched N x M ms`: M / 3000 is the share of time spent fetching. If it is large (the readback of a frame on the phone's GPU is the
  real cost), the fix is to stop copying GL-bridge frames at all: import the GL host's own AHardwareBuffer of that buffer id into the Vulkan host (zero copy) - a host-side change, not done.
  If frames still alternate while `GL frame fetch ... took` lines appear, the backoff is showing stale frames: raise `AHB_FETCH_SLOW_NS`.

## 2026-12-06 (later): Graphite draws into hardware-buffer images without barriers (Android 18 SurfaceFlinger flicker, log sduz9c)
* Symptom: only on the Graphite path (Ganesh Vulkan is fine on the same Android 18 image). The video (498 frames) shows a repeating cycle of 3-5 distinct pictures - the shade panel with and without its
  tiles, once with no panel at all - i.e. old pictures coming back, not one animation. SurfaceFlinger's output buffers were copied back in strict rotation, so the copy-back itself was not the problem:
  whether a frame was copied back at all was.
* Cause (read in AOSP 17 `libs/renderengine/skia/GraphiteVkRenderEngine.cpp` and Skia `graphite/vk/VulkanTexture.cpp`, `VulkanResourceProvider.cpp`): the driver learned "the GPU wrote this hardware-buffer
  image" (-> dirty -> copy-back at the next fence wait / semaphore export) and the image's layout ONLY from `vkCmdPipelineBarrier`. Ganesh puts a barrier around every use of an imported buffer. Graphite keeps
  the layout of a wrapped texture across frames and emits no barrier while it does not change, draws into it through a render pass whose initialLayout / finalLayout carry the transition, and
  snapshots (blur) through copies / blits. Such a frame never marked the image dirty: the gralloc buffer kept the frame before.
* Fix (`guest.c`, custom entry points that call the generated ones): `vkCmdBeginRenderPass` marks every hardware-buffer image among the framebuffer's attachments written and applies the render pass's initial /
  final layouts to the tracked layout (`vkCreateImageView` / `vkCreateFramebuffer` / `vkCreateRenderPass` and their destroys keep small id tables; only views of hardware-buffer images are kept);
  `vkCmdCopyImage` / `BlitImage` / `ResolveImage` / `CopyBufferToImage` / `ClearColorImage` mark the destination written; `vkBeginCommandBuffer` / `vkResetCommandBuffer` drop what an earlier, never
  submitted recording of that handle left in the per-command-buffer lists (Graphite resets a pool and re-records the same handles every frame).
* Not covered: `vkCmdBeginRenderPass2` / dynamic rendering (neither is offered), writes by compute shaders or `vkCmdCopyBuffer`-style storage-image writes (no case seen).
* Test: `e2e.c` `ahb_nobarrier_case`: a window buffer drawn by a clear, a render pass, a copy, and after an abandoned recording, each WITHOUT a barrier. Fails on the old driver (4 checks: every such frame keeps
  the frame before), passes on the new one. Suite 1418 / 2254 / 1421 checks, 0 failed, also with `--asan`. Lavapipe, Mesa 25.x.
* Rebuilt: arm64, x86_64, arm32, x86 guest drivers (zig 0.17.1); imports and exports identical to the shipped ones. Host untouched. NOT run on a phone.
* What to look for in the next log: `hardware buffer image WxH is written by the GPU (render pass|clear|copy|blit...)` lines (first 12) show which Graphite paths were the ones that were missed. If frames still
  alternate, the next suspect is the 3x copy-back rate (perf line: copy-backs vs submits) and compute / storage-image writes.

## 2026-12-07: the barrier-free-write fix did not remove the flicker (log sduz9c, video 010113); content trace added
* New video (438 frames): a clean cycle of 5 pictures (A B C D E, repeating) - four current ones (clock 1:01, shade at different animation steps) and one OLD one (clock 1:00, blurred backdrop, no shade
  content) - so one picture in every five is a full frame about a minute old. Before the fix the cycle was 3-ish pictures.
* In the log the new driver ran (the barrier-free paths are in), and the five-slot ring of 720x1280 layer textures behaves: each slot is written once per round and refilled once per round, counts equal
  because it is a round robin, no skipped copy-backs ("drawn but not copied back" never logged), SurfaceFlinger's three output buffers (0x1b00) copied back in layout 2 in rotation. So the staleness is
  not visible in the count / dirty / layout bookkeeping. NOT found yet.
* Added `hashtrace` lines (guest.c, `ahb_hash_trace`): every bind / refill (hash of the pixels sent to the phone) and every copy-back (hash of the pixels read back), up to 400 a second, with a ms clock.
  The same picture has the same hash in every program: match a writer's copy-back with SurfaceFlinger's refill of the same buffer, and look at SurfaceFlinger's own copy-backs (the frames that go to the
  screen): a hash that repeats after tens of seconds is the old picture, and the stage where it first appears says which part is stale (writer not drawing / copy-back / refill / SF output).

## 2026-12-07 (hashtrace log 011258): a consumer's import of a window buffer copied its stale pixels back over the producer's frame
* hashtrace of the flicker stretch: SurfaceFlinger's own output (the frames that go to the screen) was `98888 98888 ...` - every 5th composed frame a different picture, each one right after a
  copy-back of image 22a7. The 5 slots of that window's ring: four copy back one picture, 22a7 another, and 22a7's copy-back hash was IDENTICAL to its fill hash at every one of its 49 copy-backs (count
  rising, layout 5 = SHADER_READ_ONLY: it was only sampled). The picture (687f..) was the one image `a` had copied back into the same buffer minutes earlier.
* Cause: `producer` is taken from the buffer's usage (GPU_COLOR) or the image's COLOR_ATTACHMENT usage, and Graphite makes the images it imports renderable - so SurfaceFlinger's import of an application's window
  buffer counted as a window buffer, and `vkCmdPipelineBarrier` marked every barrier on a window buffer as "written" (dirty). Each SF submit that sampled the buffer copied the image back - which still held
  what it was filled with - over the buffer, undoing the application's newer frame. Ganesh imported layer buffers sampled-only, so it never got there.
* Fix (guest.c): (1) a barrier marks an image written only when it says so: a write access in its source mask, or an old / new layout that is a write layout (TRANSFER_DST, COLOR_ATTACHMENT, GENERAL); an acquire from
  the foreign queue into SHADER_READ_ONLY is not one. (2) A copy-back whose pixels (every row hashed) equal what the image and the buffer last agreed on (`last`: the last fill, or the last copy-back) is
  not written: nothing was drawn since, and writing it can only destroy a newer frame. Covers every other way an image can come to be called written without having been.
* Tests: `e2e.c` `ahb_consumer_case` (a window-usage import, the buffer overwritten by "another program", then only an acquire barrier - and a barrier with a write access but no change): both fail on the old
  rules, pass now. Suites 1438 / 2274 / 1441 checks, 0 failed. LeakSanitizer reports 12 bytes in `tests/robust.c recv_reply` (test code, also in the tree before this change).
* `hashtrace` stays in (400 lines / s): `copyskip` lines are the copy-backs that were not written - if the flicker is gone and `copyskip` shows the slot above, this was it.

## 2026-12-07 (log 082418): SurfaceFlinger's imports of window buffers were never filled again - five ring slots frozen at their bind-time pictures
* hashtrace: SurfaceFlinger's output was `RSTUQ RSTUQ ...` (then `VWXYZ ...`), an exact 5-picture loop, while the application's five ring slots (850 86c 89b 8ac 8c3) had settled on ONE picture and
  SurfaceFlinger logged no `refill` at all in that stretch. The screen: the shade animation looping through five old frames, then frozen (launcher ANR: no input handled, the log's other half).
* Cause: `ahb_refresh` skips every image with `producer` set (it is the writer, nothing to fill), and `producer` was set at the import from the buffer's usage (GPU_COLOR_OUTPUT) or the image's
  usage (COLOR_ATTACHMENT). Window buffers have both, in every program - and Graphite imports every layer buffer it samples as a renderable image. So SurfaceFlinger's import of an application's window
  buffer was a "producer": filled once at the import, never again. Each slot of the ring kept the picture it held when SurfaceFlinger first met it. (Ganesh imported layers sampled-only; the
  usage alone could not tell them apart. The barrier rule fixed earlier hid half of this: the stale image used to be copied back over the frame as well.)
* Fix (guest.c): an import is NOT a producer. The first write the GPU is seen to make makes it one: a barrier with a write access / into or out of a write layout, a render pass attachment, a copy /
  blit / resolve / clear destination (`ahb_cmd_writes`, the barrier hook). A consumer's import is refilled whenever the buffer's write count moves, like any texture.
* Test: `ahb_consumer_refresh_case` (window usage + COLOR_ATTACHMENT import, the application writes three frames, the consumer only samples): failed on the old driver (3 checks), passes now. Suites
  1441 / 1479 / 1482 / 2315 checks, 0 failed, also with --asan.
* Look for in the next log: `hashtrace refill` lines for the ring of 720x1280 windows in SurfaceFlinger (one per application frame), and SurfaceFlinger's output no longer repeating a 5-cycle.
