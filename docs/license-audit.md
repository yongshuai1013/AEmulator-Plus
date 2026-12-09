# Source and licensing audit — 2026-10-02

Scope: the AEmulator Plus checkout (derived from Sunset through sunset.30), its
build scripts and release packaging. Findings inherited from Sunset apply to Plus.
This is a technical inventory, not a legal compliance certification.

## Checked and improved

- Root `LICENSE` contains GNU GPL version 3. Upstream credits/history remain.
- `NOTICE.md` now prominently identifies the modified work, dates and features.
- New held-key/live-status sources and modified navbar/activity files carry dated notices.
- APK builds package `LICENSE`, `NOTICE.md`, this audit and build instructions
  under `assets/legal/`; Settings exposes the license and modification notices.
- Exact application revisions are identified by release tags in the Plus repository
  (<https://github.com/somerandomusernam2/AEmulator-Plus>). Release notes
  provide adjacent source links and disclose the limitations below.
- Sources/build scripts exist for Sunset's preload/trackball/vibration changes,
  DIRECTTRACK audio, host camera/sensor bridges and setup/rotation/Google-app helpers. No vendor ROM APKs
  or firmware images are added to the application source distribution.

## Unresolved: inherited prebuilt engine provenance

These tracked `app/src/main/jniLibs/arm64-v8a/` binaries lack matching engine
source/build scripts in this checkout (only `libaemuhost.so` has the
`native/hostjni` implementation):

- (`libqemu_gb.so`, `libqemu_kk.so` and their variants are gone: the ARM translator is now `libqemu_aemuplus_arm.so`, built from the `qemu-x86/` sources in this checkout);
- `libbinderd_gb.so`, `libbinderd_kk.so`;
- `libglserverd_gb.so`, `libglserverd_kk.so`, `libglserverd_kk_mali.so` (one-instruction binary patch of `libglserverd_kk.so`);
- `libdhdrun_gb.so`, `libdhdrun_kk.so`;
- `libdhdslot.so`, `libglbridge.so`.

There are also inherited guest assets without an established exact source
mapping, including `libashmemshim.so`, `libGLES*.so` (other than the source-backed
split wrapper), gralloc, Gingerbread camera, the audio-policy binaries, the
HTC-layout `audio.primary.default.so` and helper executables/JARs.

The other six audio HAL libraries (`audio.primary.aosp/directtrack/ics/
ics-qcom/ics-samsung/mtk.so`) are no longer in this category as of 2026-10-11:
they are built from `native/audiohal/audio_hal.c` by `native/audiohal/build.sh`
(NDK) or `build-zig.sh`, and were regenerated from that source for the
microphone change. Their individual origins and licenses still need
verification. Source-present is not proof of a binary/source match.

`app/src/main/assets/engines/kk-x86/gralloc.default.so` (added 2026-11-17, replaced the same day by the build with the single-page
fb0 fix; i386 AOSP gralloc for x86 Eclair, bionic, SHA-256 `a3566b25e83a731ab26b1d79db390e7ea2da753bc4e5f40daf4d14dcaf59a4d7`) was built outside this checkout: the change to the
AOSP source is `native/gralloc-eclair/gralloc-single-page-ashmem.patch`; the rest of the source tree, the toolchain and the build
script still have to be added.

`app/src/main/assets/engines/glibc-x86/gralloc.default.so` (SHA-256 `95b28fbf8c8b54ff3778ba6489fac77beac968d43c9be0cc032efadb3235fbcb`) is the file above with 97 bytes of its
dynamic string table rewritten by `tools/patch_gralloc_glibc.py` (same source, same open questions). `.../glibc-x86/aegr.so`
(SHA-256 `b1c2580ddd52753b42fd253868bd097c7620333b9cc76864fd3095d99e6de521`) is built from `native/revue-shims/aegr_shim.c` by `native/revue-shims/build-aegr.sh` (zig cc, freestanding i386) and
has no third-party code.

Inspection of the checkout and upstream README did not establish a pinned
repository/version/patch set for those binaries. A generic QEMU download,
upstream credits, a hash list or a tag containing only binaries is not a
substitute for matching modified source and build materials.

Before claiming complete Corresponding Source, obtain and publish/verify:

1. Exact source revisions, local patches, configurations and build scripts for
   each inherited engine binary, starting with the patched QEMU builds.
2. Component-specific copyright/license texts and required third-party notices.
3. A source-to-binary inventory and clean build verification for each component.
4. Notices/license coverage for resolved Gradle dependencies and copied code.
5. Availability of required source next to downloads and for historical releases
   already distributed. New notices do not retroactively complete old sources.

External coordination with upstream/original engine maintainers is needed if
these materials are not already available to the fork maintainer. No contact
has been sent as part of this audit. Existing release tags were not rewritten.

## License scope

The Plus and Sunset GPL notice does not assert ownership of upstream work, independently
licensed libraries, Android firmware, trademarks or vendor assets. Preserve
their original notices and verify their distribution terms individually.

GPLv3 §§5–6 address modified-work notices and object-code distribution;
Corresponding Source includes the source and scripts needed to build/install
the covered work, subject to the license's definitions/exceptions:
<https://www.gnu.org/licenses/gpl-3.0.en.html>.

**Status: notices and app build documentation improved; complete bundled-engine
source availability and third-party notice coverage remain unverified.**
