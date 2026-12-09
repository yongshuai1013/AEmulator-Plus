#ifndef AEMU_GUEST_OWNER_H
#define AEMU_GUEST_OWNER_H

static int relative_directory_owner(long dirfd, const char *path, long flags,
                                    const struct kstat *st, u32 owner[2])
{
    enum {
        AARCH64_FGETXATTR = 10,
        AARCH64_O_DIRECTORY = 040000,
        AARCH64_O_NOFOLLOW = 0100000,
        AARCH64_O_CLOEXEC = 02000000,
        AT_SYMLINK_NOFOLLOW_FLAG = 0x100,
        FILE_TYPE_MASK = 0170000,
        DIRECTORY_TYPE = 0040000,
    };
    struct kstat opened;
    long open_flags = AARCH64_O_DIRECTORY | AARCH64_O_CLOEXEC;
    long fd;
    long size = -1;

    if (!g_vm || !path || !path[0] || path[0] == '/' ||
        (st->st_mode & FILE_TYPE_MASK) != DIRECTORY_TYPE) {
        return 0;
    }
    if (flags & AT_SYMLINK_NOFOLLOW_FLAG) {
        open_flags |= AARCH64_O_NOFOLLOW;
    }
    fd = S4(NR_openat, dirfd, path, open_flags, 0);
    if (fd < 0) {
        return 0;
    }
    if (S2(NR_fstat, fd, &opened) == 0 &&
        opened.st_dev == st->st_dev && opened.st_ino == st->st_ino) {
        size = S4(AARCH64_FGETXATTR, fd, OWN_ATTR, owner, 2 * sizeof(*owner));
    }
    S1(NR_close, fd);
    return size == (long)(2 * sizeof(*owner));
}

#endif
