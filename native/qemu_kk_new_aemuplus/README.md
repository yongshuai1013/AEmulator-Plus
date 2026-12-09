# qemu_kk_new_aemuplus

Only our changes to QEMU 8.2.4 (the translator behind `libqemu_aemuplus_arm.so` / `libqemu_aemuplus_x86.so`); the QEMU source itself is not included.

- `patches/*.patch`: apply in order to a pristine QEMU 8.2.4 tree with `patch -p1`.
- `src/*`: new files, copied into `linux-user/`.
- `src-target/i386/target_proc.h`: replaces `linux-user/i386/target_proc.h`.

Base archive: https://github.com/qemu/qemu/archive/refs/tags/v8.2.4.tar.gz (sha256 `f446b29757094234c7a766a47af3d35a93d62d331f03befffd2e969d1c05ea56`).


Credits to SENSES for this QEMU source!!
