#ifndef AEMU_SUPERSU_SOCKET_H
#define AEMU_SUPERSU_SOCKET_H

__attribute__((used, retain)) static const char supersu_socket_support[] = "aemu-supersu-sockets-v2";
static const char supersu_address_name[] = "eu.chainfire.supersu";
static const char supersu_creds_dir[] = "/dev/.aemu-supersu-creds/";
enum {
    SUPERSU_O_WRONLY = 01,
    SUPERSU_O_CREAT = 0100,
    SUPERSU_O_TRUNC = 01000,
    SUPERSU_O_NOFOLLOW = 1 << 15,
    SUPERSU_O_CLOEXEC = 02000000,
};

static void supersu_socket_name(char *name) {
    static const char hex[] = "0123456789abcdef";
    u64 hash = 14695981039346656037ULL;
    u64 i;

    for (i = 0; i < g_rootlen; i++) {
        hash ^= (unsigned char)g_root[i];
        hash *= 1099511628211ULL;
    }
    memcpy(name, "aemu", 4);
    for (i = 0; i < 16; i++) name[4 + i] = hex[(hash >> (60 - i * 4)) & 15];
}

static int supersu_socket_matches(const struct sockaddr_un *address, u64 len, const char *name) {
    u64 i;

    if (!address || len < 2 + sizeof supersu_address_name || len > sizeof *address ||
        address->family != 1 || address->path[0] != 0) return 0;
    for (i = 0; i < sizeof supersu_address_name - 1; i++) {
        if (address->path[i + 1] != name[i]) return 0;
    }
    return len == 2 + sizeof supersu_address_name || address->path[sizeof supersu_address_name] == 0 ||
           address->path[sizeof supersu_address_name] == ':';
}

static int supersu_credentials_path(char *path, u32 pid) {
    char digits[24];
    const char *text = utoa(pid, digits + sizeof digits);
    u64 size = slen(text) + 1;

    if (g_rootlen + sizeof supersu_creds_dir + size > 512) return 0;
    memcpy(path, g_root, g_rootlen);
    memcpy(path + g_rootlen, supersu_creds_dir, sizeof supersu_creds_dir - 1);
    memcpy(path + g_rootlen + sizeof supersu_creds_dir - 1, text, size);
    return 1;
}

static int supersu_socket_enabled(void) {
    char path[512];

    if (g_rootlen + sizeof supersu_creds_dir > sizeof path) return 0;
    memcpy(path, g_root, g_rootlen);
    memcpy(path + g_rootlen, supersu_creds_dir, sizeof supersu_creds_dir);
    return S4(NR_faccessat, AT_FDCWD, path, 0, 0) == 0;
}

static int supersu_request_directory(const char *path) {
    const char *suffix;

    if (!g_supersu_context || g_uid != 0 || !path) return 0;
    if (pre(path, "/data/data/")) suffix = path + sizeof "/data/data/" - 1;
    else if (pre(path, "/data/user/0/")) suffix = path + sizeof "/data/user/0/" - 1;
    else if (pre(path, "/data/user_de/0/")) suffix = path + sizeof "/data/user_de/0/" - 1;
    else return 0;
    if (!pre(suffix, "eu.chainfire.supersu/requests")) return 0;
    suffix += sizeof "eu.chainfire.supersu/requests" - 1;
    while (*suffix == '/') suffix++;
    return !*suffix;
}

static long supersu_request_host_mode(long nr, long dirfd, const char *path, const char *host, long mode) {
    struct kstat st;

    if ((nr != NR_mkdirat && nr != NR_fchmodat) || mode != 0600 || !supersu_request_directory(path)) return mode;
    if (nr == NR_fchmodat &&
        (S4(NR_newfstatat, dirfd, host, &st, 0x100) < 0 || (st.st_mode & 0170000) != 0040000)) return mode;
    return 0700;
}

static u32 supersu_request_guest_mode(const char *path, u32 mode) {
    u32 directory_mode = mode & 0170677;

    if (directory_mode != (0040000 | 0600) || !supersu_request_directory(path)) return 0;
    return mode & ~0100u;
}

static const char *supersu_proc_id(const char *path, u64 expected) {
    const char *end = path;

    while (*end >= '0' && *end <= '9') end++;
    if (end == path || end - path > 10 || atou(path) != expected) return 0;
    return end;
}

static int supersu_self_context_path(const char *path) {
    const char *entry;

    if (!pre(path, "/proc/")) return 0;
    entry = path + 6;
    if (pre(entry, "thread-self/")) return seq(entry + 11, "/attr/current");
    if (pre(entry, "self/")) entry += 4;
    else entry = supersu_proc_id(entry, (u64)S0(NR_getpid));
    if (!entry) return 0;
    if (pre(entry, "/task/")) entry = supersu_proc_id(entry + 6, (u64)S0(NR_gettid));
    return entry && seq(entry, "/attr/current");
}

static const char *supersu_mapped_app_process(char *line) {
    const char *path = line;

    while (*path && *path != '/') path++;
    if (!pre(path, g_root)) return 0;
    path += g_rootlen;
    if (seq(path, "/system/bin/app_process") || seq(path, "/system/bin/app_process32") ||
        seq(path, "/system/bin/app_process64")) return path;
    return 0;
}

static void supersu_resolve_app_process(const char *path, char *target, char *buf) {
    static const char maps[] = "/maps";
    char filename[24];
    const char *suffix;
    const char *program;
    char *line;
    char *end;
    u64 used = 0;
    unsigned int reads;
    long fd;
    long count;

    if (!g_supersu_context || g_uid != 0 || !pre(path, "/proc/") || !seq(target, g_self)) return;
    suffix = path + 6;
    while (*suffix >= '0' && *suffix <= '9') suffix++;
    if (suffix == path + 6 || suffix - path > 16 || !seq(suffix, "/exe")) return;
    memcpy(filename, path, suffix - path);
    memcpy(filename + (suffix - path), maps, sizeof maps);
    fd = S4(NR_openat, AT_FDCWD, filename, SUPERSU_O_CLOEXEC, 0);
    if (fd < 0) return;
    for (reads = 0; reads < 512 && used < PATH_MAX; reads++) {
        count = S3(NR_read, fd, buf + used, PATH_MAX - used);
        if (count <= 0) break;
        used += (u64)count;
        line = buf;
        for (end = buf; end < buf + used; end++) {
            if (*end != '\n') continue;
            *end = 0;
            program = supersu_mapped_app_process(line);
            if (program) {
                memcpy(target, program, slen(program) + 1);
                S1(NR_close, fd);
                return;
            }
            line = end + 1;
        }
        used -= (u64)(line - buf);
        memmove(buf, line, used);
    }
    S1(NR_close, fd);
}

static void supersu_record_credentials(void) {
    char path[512];
    u32 ids[2] = { (u32)g_uid, (u32)g_gid };
    long fd;

    if (!supersu_credentials_path(path, (u32)S0(NR_getpid))) return;
    fd = S4(NR_openat, AT_FDCWD, path,
            SUPERSU_O_WRONLY | SUPERSU_O_CREAT | SUPERSU_O_TRUNC | SUPERSU_O_NOFOLLOW | SUPERSU_O_CLOEXEC, 0600);
    if (fd < 0) return;
    S3(NR_write, fd, ids, sizeof ids);
    S1(NR_close, fd);
}

static int supersu_socket_address(struct sockaddr_un *out, const struct sockaddr_un *in, u64 len) {
    if (!supersu_socket_matches(in, len, supersu_address_name) || !supersu_socket_enabled()) return 0;
    memcpy(out, in, len);
    supersu_socket_name(out->path + 1);
    supersu_record_credentials();
    return 1;
}

static int supersu_socket_connected(long socket) {
    struct sockaddr_un address;
    char name[sizeof supersu_address_name - 1];
    u32 len = sizeof address;

    if (!supersu_socket_enabled()) return 0;
    supersu_socket_name(name);
    if (S3(NR_getsockname, socket, &address, &len) == 0 &&
        supersu_socket_matches(&address, len, name)) {
        return 1;
    }
    len = sizeof address;
    return S3(NR_getpeername, socket, &address, &len) == 0 &&
           supersu_socket_matches(&address, len, name);
}

static int supersu_read_credentials(u32 pid, u32 ids[2]) {
    char path[512];
    long fd;
    long count;

    if (!supersu_credentials_path(path, pid)) return 0;
    fd = S4(NR_openat, AT_FDCWD, path, SUPERSU_O_NOFOLLOW | SUPERSU_O_CLOEXEC, 0);
    if (fd < 0) return 0;
    count = S3(NR_read, fd, ids, 2 * sizeof(*ids));
    S1(NR_close, fd);
    return count == (long)(2 * sizeof(*ids));
}

static void supersu_restore_credentials(u32 *peer) {
    u32 ids[2];

    if (peer[1] == g_real_uid && supersu_read_credentials(peer[0], ids)) {
        peer[1] = ids[0];
        peer[2] = ids[1];
    }
}

static int supersu_peer_credentials(long socket, u32 *peer) {
    if (!supersu_socket_connected(socket)) return 0;
    supersu_restore_credentials(peer);
    return 1;
}

struct supersu_cmsg {
    u64 len;
    int level;
    int type;
    u32 credentials[3];
};

static struct supersu_cmsg *supersu_credential_message(const struct msgh *msg) {
    enum { SOCKET_LEVEL = 1, SCM_CREDENTIALS_TYPE = 2 };
    struct supersu_cmsg *cmsg;
    u64 len = __builtin_offsetof(struct supersu_cmsg, credentials) + 3 * sizeof(u32);

    if (!msg || !msg->control || msg->controllen < len || msg->controllen > sizeof(*cmsg)) return 0;
    cmsg = msg->control;
    return cmsg->len == len && cmsg->level == SOCKET_LEVEL && cmsg->type == SCM_CREDENTIALS_TYPE
        ? cmsg : 0;
}

static long supersu_sendmsg(long fd, const struct msgh *message, long flags, int *handled) {
    struct msgh host;
    struct supersu_cmsg control = {0};
    struct supersu_cmsg *guest = supersu_credential_message(message);

    *handled = guest && supersu_socket_connected(fd);
    if (!*handled) return 0;
    supersu_record_credentials();
    host = *message;
    memcpy(&control, guest, message->controllen);
    control.credentials[0] = (u32)S0(NR_getpid);
    control.credentials[1] = g_real_uid;
    control.credentials[2] = (u32)S0(NR_getgid);
    host.control = &control;
    return S3(NR_sendmsg, fd, &host, flags);
}

static long supersu_recvmsg(long fd, struct msgh *message, long flags) {
    long received = S3(NR_recvmsg, fd, message, flags);
    struct supersu_cmsg *cmsg = received >= 0 ? supersu_credential_message(message) : 0;

    if (cmsg && supersu_socket_connected(fd)) {
        supersu_restore_credentials(cmsg->credentials);
    }
    return received;
}

static long supersu_proc_status(const char *path, char *in, char *out, long flags) {
    const char *p = path + 6;
    const char *end = p;
    const char *line;
    const char *value;
    char digits[24];
    struct kstat st;
    u32 ids[2];
    int id;
    int i;
    long fd;
    long len;
    u64 written = 0;
    u64 value_len;

    if (flags & 3) return -1;
    while (*end >= '0' && *end <= '9') end++;
    if (end == p || end - p > 9 || !seq(end, "/status")) return -1;
    if (!supersu_read_credentials((u32)atou(p), ids)) return -1;
    fd = S4(NR_openat, AT_FDCWD, path, SUPERSU_O_CLOEXEC, 0);
    if (fd < 0) return fd;
    len = S2(NR_fstat, fd, &st) == 0 && st.st_uid == g_real_uid
        ? S3(NR_read, fd, in, PATH_MAX - 1) : -1;
    S1(NR_close, fd);
    if (len <= 0) return -1;
    in[len] = 0;
    for (line = in; *line && written < PATH_MAX - 128; line = *end ? end + 1 : end) {
        end = line;
        while (*end && *end != '\n') end++;
        id = pre(line, "Uid:") ? 0 : pre(line, "Gid:") ? 1 : -1;
        if (id < 0) {
            if ((u64)(end - line) >= PATH_MAX - written) break;
            memcpy(out + written, line, end - line);
            written += end - line;
        } else {
            value = utoa(ids[id], digits + sizeof digits);
            value_len = slen(value);
            memcpy(out + written, line, 4);
            written += 4;
            for (i = 0; i < 4; i++) {
                out[written++] = '\t';
                memcpy(out + written, value, value_len);
                written += value_len;
            }
        }
        if (*end) out[written++] = '\n';
    }
    fd = fake_memfile("aemu-supersu-status", out, written);
    if (fd >= 0 && (flags & SUPERSU_O_CLOEXEC)) S3(NR_fcntl, fd, 2, 1);
    return fd;
}

#endif
