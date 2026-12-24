/*
 * The file and process limits of python3 and node on the phone, compiled into our own binaries (into the python3
 * launcher itself, and into the guard library that node cannot be loaded without).
 *
 * These definitions come before libc in symbol lookup, so libpython, Node, SQLite, OpenSSL and every extension go
 * through them:
 *   - writes, deletes, renames and permission changes only inside the work folder and the app's temp folder;
 *   - the app's own data (tokens, preferences, databases) cannot be opened for reading either;
 *   - .git, .claude, .githooks and the harness's own files stay untouched there;
 *   - no program is ever started (shell commands belong to `exec bash -c`, which the command gate judges);
 *   - no native code is loaded from anywhere but the app's library folder and the system: code of its own would
 *     not have to go through any of the above.
 * Other reading is as wide as the app's own uid, like bash. The roots are worked out from this binary's own install path,
 * never from the environment. It is a strong guard rail for the code a model writes, not a kernel sandbox.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <spawn.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/xattr.h>
#include <unistd.h>
#include <utime.h>

#include "wkfs.h"

#define EXPORT __attribute__((visibility("default")))
/* The next definition after ours, which is libc's. */
#define REAL(name) static __typeof__(&name) real; if (!real) real = (__typeof__(&name))dlsym(RTLD_NEXT, #name)

static int has_prefix_folder(const char *path, const char *folder) {
    size_t n = strlen(folder);
    return n && strncmp(path, folder, n) == 0 && (path[n] == '/' || path[n] == '\0');
}

static int protected_name(const char *path) {
    const char *at = path;
    while (*at) {
        while (*at == '/') at++;
        size_t n = strcspn(at, "/");
        if ((n == 4 && !strncasecmp(at, ".git", 4)) || (n == 7 && !strncasecmp(at, ".claude", 7)) ||
            (n == 9 && !strncasecmp(at, ".githooks", 9)))
            return 1;
        at += n;
    }
    const char *base = strrchr(path, '/');
    base = base ? base + 1 : path;
    size_t n = strlen(base);
    return !strcasecmp(base, "CLAUDE.md") || !strcasecmp(base, "REFLEX.md") || !strcasecmp(base, "HANDOFF.md") ||
           !strcasecmp(base, "settings.json") || !strcasecmp(base, "settings.local.json") ||
           (n >= 11 && !strcasecmp(base + n - 11, ".skill.json"));
}

/*
 * The real path the kernel would act on: `dirfd` + `path`, links followed (the last one only if `follow`).
 * JUDGED: `out` holds it. ABSENT: a folder on the way does not exist, so there is nothing to open. UNKNOWN: it could
 * not be worked out (too long, a link that leads nowhere, ...) and the caller must refuse.
 */
enum { UNKNOWN = 0, JUDGED = 1, ABSENT = -1 };

static int resolve(int dirfd, const char *path, int follow, char out[PATH_MAX]) {
    char full[2 * PATH_MAX], head[PATH_MAX], real[PATH_MAX], link[64];
    size_t n;
    if (!path) return UNKNOWN;
    if (!*path) return ABSENT;
    if (path[0] == '/') {
        if (snprintf(full, sizeof full, "%s", path) >= (int)sizeof full) return UNKNOWN;
    } else {
        if (dirfd == AT_FDCWD) {
            if (!getcwd(head, sizeof head)) return UNKNOWN;
        } else {
            ssize_t got;
            snprintf(link, sizeof link, "/proc/self/fd/%d", dirfd);
            got = readlink(link, head, sizeof head - 1);
            if (got <= 0 || got >= (ssize_t)sizeof head - 1) return UNKNOWN;
            head[got] = '\0';
        }
        if (snprintf(full, sizeof full, "%s/%s", head, path) >= (int)sizeof full) return UNKNOWN;
    }
    /* The kernel takes a relative name up to PATH_MAX on top of its folder; we cannot resolve that, so it is refused. */
    if (strlen(full) >= PATH_MAX) return UNKNOWN;
    for (n = strlen(full); n > 1 && full[n - 1] == '/'; n--) full[n - 1] = '\0';
    if (follow) {
        struct stat st;
        if (realpath(full, out)) return JUDGED;
        /* a link that leads nowhere would be followed by a create: refuse rather than guess */
        if (lstat(full, &st) == 0) return UNKNOWN;
    }
    char *slash = strrchr(full, '/');
    if (!slash) return UNKNOWN;
    const char *name = slash + 1;
    if (!strcmp(name, ".") || !strcmp(name, "..")) return UNKNOWN;
    if (slash == full) return snprintf(out, PATH_MAX, "/%s", name) < PATH_MAX ? JUDGED : UNKNOWN;
    *slash = '\0';
    if (!realpath(full, real)) return errno == ENOENT || errno == ENOTDIR ? ABSENT : UNKNOWN;
    return snprintf(out, PATH_MAX, "%s/%s", real, name) < PATH_MAX ? JUDGED : UNKNOWN;
}

/* The app's data under any of the paths Android gives it (/data/data, /data/user, /data/user_de, mirrors). */
static int private_data(const wk_places *p, const char *path) {
    if (has_prefix_folder(path, p->app_data)) return 1;
    if (strncmp(path, "/data", 5) || !p->package_name[0]) return 0;
    size_t n = strlen(p->package_name);
    for (const char *at = strstr(path, p->package_name); at; at = strstr(at + 1, p->package_name))
        if (at[-1] == '/' && (at[n] == '/' || at[n] == '\0')) return 1;
    return 0;
}

static int may_read(const wk_places *p, const char *target) {
    if (!private_data(p, target)) return 1;
    return has_prefix_folder(target, p->app_runtimes) || has_prefix_folder(target, p->work) ||
           has_prefix_folder(target, p->temp);
}

static int may_write(const wk_places *p, const char *target) {
    if (protected_name(target)) return 0;
    /* inside a writable folder, never the folder itself */
    return (has_prefix_folder(target, p->work) && strcmp(target, p->work)) ||
           (has_prefix_folder(target, p->temp) && strcmp(target, p->temp));
}

static int readable(int dirfd, const char *path, int follow) {
    char target[PATH_MAX];
    const wk_places *p = wk_places_get();
    if (!p) return 0;
    int found = resolve(dirfd, path, follow, target);
    if (found == ABSENT) return 1; /* nothing there to open: let the real call say so */
    return found == JUDGED && may_read(p, target);
}

static int device(const char *path) {
    return !strcmp(path, "/dev/null") || !strcmp(path, "/dev/tty") || !strcmp(path, "/dev/stdout") ||
           !strcmp(path, "/dev/stderr");
}

static int allowed(int dirfd, const char *path, int follow) {
    char target[PATH_MAX];
    const wk_places *p = wk_places_get();
    if (path && device(path)) return 1;
    return p && resolve(dirfd, path, follow, target) == JUDGED && may_write(p, target);
}

/*
 * The names were judged before the open, and another thread can swap a link in between. So what was actually opened
 * is judged once more; -1 (and the handle closed by the caller) if it is not what was allowed.
 */
static int opened_ok(int fd, const char *asked, int writing) {
    char link[64], target[PATH_MAX];
    const wk_places *p = wk_places_get();
    ssize_t n;
    if (asked && device(asked)) return 1;
    snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
    n = readlink(link, target, sizeof target - 1);
    if (!p || n <= 0 || n >= (ssize_t)sizeof target - 1) return 0;
    target[n] = '\0';
    if (target[0] != '/') return 1; /* a pipe or a socket */
    return writing ? may_write(p, target) || !strcmp(target, "/dev/null") : may_read(p, target);
}

static int deny(void) {
    errno = EACCES;
    return -1;
}
#define NEED(dirfd, path, follow) if (!allowed(dirfd, path, follow)) return deny()

static int writes(int flags) {
    return (flags & O_ACCMODE) != O_RDONLY || (flags & (O_CREAT | O_TRUNC | O_APPEND));
}

/* Every open is judged: writes against the writable folders, reads against the app's private data. */
static int may_open(int dirfd, const char *path, int flags) {
    /* a path-only handle reads and writes nothing; bionic's realpath() opens one, so judging it would recurse */
    if (flags & O_PATH) return 1;
    if (writes(flags)) return allowed(dirfd, path, !(flags & (O_NOFOLLOW | O_EXCL)));
    return readable(dirfd, path, !(flags & O_NOFOLLOW));
}

#define MODE_OF(flags) mode_t mode = 0; if ((flags) & (O_CREAT | O_TMPFILE)) { va_list ap; va_start(ap, flags); \
    mode = (mode_t)va_arg(ap, int); va_end(ap); }

EXPORT int openat(int dirfd, const char *path, int flags, ...) {
    REAL(openat);
    MODE_OF(flags)
    if (!may_open(dirfd, path, flags)) return deny();
    int fd = real(dirfd, path, flags, mode);
    if (fd >= 0 && !(flags & O_PATH) && !opened_ok(fd, path, writes(flags))) {
        close(fd);
        return deny();
    }
    return fd;
}
EXPORT int open(const char *path, int flags, ...) {
    MODE_OF(flags)
    return openat(AT_FDCWD, path, flags, mode);
}
EXPORT int open64(const char *path, int flags, ...) {
    MODE_OF(flags)
    return openat(AT_FDCWD, path, flags, mode);
}
EXPORT int openat64(int dirfd, const char *path, int flags, ...) {
    MODE_OF(flags)
    return openat(dirfd, path, flags, mode);
}
EXPORT int __open_2(const char *path, int flags) { return openat(AT_FDCWD, path, flags, 0); }
EXPORT int __openat_2(int dirfd, const char *path, int flags) { return openat(dirfd, path, flags, 0); }
EXPORT int creat(const char *path, mode_t mode) { return openat(AT_FDCWD, path, O_CREAT | O_WRONLY | O_TRUNC, mode); }

static int may_fopen(const char *path, const char *how) {
    if (how && (strchr(how, 'w') || strchr(how, 'a') || strchr(how, '+'))) return allowed(AT_FDCWD, path, 1);
    return readable(AT_FDCWD, path, 1);
}
static FILE *checked(FILE *stream, const char *path, const char *how) {
    if (stream && !opened_ok(fileno(stream), path, strchr(how, 'w') || strchr(how, 'a') || strchr(how, '+'))) {
        fclose(stream);
        errno = EACCES;
        return NULL;
    }
    return stream;
}
#define FOPEN(name) EXPORT FILE *name(const char *path, const char *how) { REAL(name); \
    if (!may_fopen(path, how)) { errno = EACCES; return NULL; } return checked(real(path, how), path, how); }
FOPEN(fopen)
FOPEN(fopen64)
EXPORT FILE *freopen(const char *path, const char *how, FILE *stream) {
    REAL(freopen);
    if (path && !may_fopen(path, how)) {
        errno = EACCES;
        return NULL;
    }
    FILE *out = real(path, how, stream);
    return path ? checked(out, path, how) : out;
}

EXPORT int unlinkat(int d, const char *p, int f) { REAL(unlinkat); NEED(d, p, 0); return real(d, p, f); }
EXPORT int unlink(const char *p) { REAL(unlink); NEED(AT_FDCWD, p, 0); return real(p); }
EXPORT int rmdir(const char *p) { REAL(rmdir); NEED(AT_FDCWD, p, 0); return real(p); }
EXPORT int remove(const char *p) { REAL(remove); NEED(AT_FDCWD, p, 0); return real(p); }
EXPORT int rename(const char *a, const char *b) { REAL(rename); NEED(AT_FDCWD, a, 0); NEED(AT_FDCWD, b, 0); return real(a, b); }
EXPORT int renameat(int ad, const char *a, int bd, const char *b) {
    REAL(renameat); NEED(ad, a, 0); NEED(bd, b, 0); return real(ad, a, bd, b);
}
EXPORT int renameat2(int ad, const char *a, int bd, const char *b, unsigned f) {
    static int (*real)(int, const char *, int, const char *, unsigned);
    if (!real) real = (int (*)(int, const char *, int, const char *, unsigned))dlsym(RTLD_NEXT, "renameat2");
    NEED(ad, a, 0); NEED(bd, b, 0);
    if (!real) { errno = ENOSYS; return -1; }
    return real(ad, a, bd, b, f);
}
EXPORT int mkdir(const char *p, mode_t m) { REAL(mkdir); NEED(AT_FDCWD, p, 0); return real(p, m); }
EXPORT int mkdirat(int d, const char *p, mode_t m) { REAL(mkdirat); NEED(d, p, 0); return real(d, p, m); }
EXPORT int mkfifo(const char *p, mode_t m) { REAL(mkfifo); NEED(AT_FDCWD, p, 0); return real(p, m); }
EXPORT int mknod(const char *p, mode_t m, dev_t dev) { REAL(mknod); NEED(AT_FDCWD, p, 0); return real(p, m, dev); }
EXPORT int mknodat(int d, const char *p, mode_t m, dev_t dev) { REAL(mknodat); NEED(d, p, 0); return real(d, p, m, dev); }
/* A hard link to a file outside would let a later write change that file. */
EXPORT int linkat(int ad, const char *a, int bd, const char *b, int f) {
    REAL(linkat); NEED(ad, a, 1); NEED(bd, b, 0); return real(ad, a, bd, b, f);
}
EXPORT int link(const char *a, const char *b) { REAL(link); NEED(AT_FDCWD, a, 1); NEED(AT_FDCWD, b, 0); return real(a, b); }
/* A new link must itself be inside, and so must what it points at. */
static int link_target_allowed(const char *target, int d, const char *at) {
    char place[PATH_MAX], full[PATH_MAX];
    if (!target || !allowed(d, at, 0) || resolve(d, at, 0, place) != JUDGED) return 0;
    if (target[0] == '/') return allowed(AT_FDCWD, target, 1) || allowed(AT_FDCWD, target, 0);
    char *slash = strrchr(place, '/');
    if (!slash) return 0;
    *slash = '\0';
    if (snprintf(full, sizeof full, "%s/%s", place, target) >= (int)sizeof full) return 0;
    return allowed(AT_FDCWD, full, 1) || allowed(AT_FDCWD, full, 0);
}
EXPORT int symlinkat(const char *target, int d, const char *at) {
    REAL(symlinkat);
    if (!link_target_allowed(target, d, at)) return deny();
    return real(target, d, at);
}
EXPORT int symlink(const char *target, const char *at) {
    REAL(symlink);
    if (!link_target_allowed(target, AT_FDCWD, at)) return deny();
    return real(target, at);
}
EXPORT int truncate(const char *p, off_t n) { REAL(truncate); NEED(AT_FDCWD, p, 1); return real(p, n); }
EXPORT int truncate64(const char *p, off64_t n) { REAL(truncate64); NEED(AT_FDCWD, p, 1); return real(p, n); }

static int fd_allowed(int fd) {
    char link[64], path[PATH_MAX];
    ssize_t n;
    snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
    n = readlink(link, path, sizeof path - 1);
    if (n <= 0) return 0;
    path[n] = '\0';
    if (path[0] != '/') return 1; /* a pipe or a socket */
    return allowed(AT_FDCWD, path, 0);
}
EXPORT int chmod(const char *p, mode_t m) { REAL(chmod); NEED(AT_FDCWD, p, 1); return real(p, m); }
EXPORT int fchmod(int fd, mode_t m) { REAL(fchmod); if (!fd_allowed(fd)) return deny(); return real(fd, m); }
EXPORT int fchmodat(int d, const char *p, mode_t m, int f) {
    REAL(fchmodat); NEED(d, p, !(f & AT_SYMLINK_NOFOLLOW)); return real(d, p, m, f);
}
EXPORT int chown(const char *p, uid_t u, gid_t g) { REAL(chown); NEED(AT_FDCWD, p, 1); return real(p, u, g); }
EXPORT int lchown(const char *p, uid_t u, gid_t g) { REAL(lchown); NEED(AT_FDCWD, p, 0); return real(p, u, g); }
EXPORT int fchown(int fd, uid_t u, gid_t g) { REAL(fchown); if (!fd_allowed(fd)) return deny(); return real(fd, u, g); }
EXPORT int fchownat(int d, const char *p, uid_t u, gid_t g, int f) {
    REAL(fchownat); NEED(d, p, !(f & AT_SYMLINK_NOFOLLOW)); return real(d, p, u, g, f);
}
EXPORT int utime(const char *p, const struct utimbuf *t) { REAL(utime); NEED(AT_FDCWD, p, 1); return real(p, t); }
EXPORT int utimes(const char *p, const struct timeval t[2]) { REAL(utimes); NEED(AT_FDCWD, p, 1); return real(p, t); }
EXPORT int lutimes(const char *p, const struct timeval t[2]) { REAL(lutimes); NEED(AT_FDCWD, p, 0); return real(p, t); }
EXPORT int utimensat(int d, const char *p, const struct timespec t[2], int f) {
    REAL(utimensat);
    const char *volatile given = p; /* futimens reaches here with NULL, which the headers claim cannot happen */
    if (given) {
        NEED(d, p, !(f & AT_SYMLINK_NOFOLLOW));
    } else if (!fd_allowed(d)) {
        return deny();
    }
    return real(d, p, t, f);
}
EXPORT int futimens(int fd, const struct timespec t[2]) { REAL(futimens); if (!fd_allowed(fd)) return deny(); return real(fd, t); }
EXPORT int setxattr(const char *p, const char *n, const void *v, size_t s, int f) {
    REAL(setxattr); NEED(AT_FDCWD, p, 1); return real(p, n, v, s, f);
}
EXPORT int lsetxattr(const char *p, const char *n, const void *v, size_t s, int f) {
    REAL(lsetxattr); NEED(AT_FDCWD, p, 0); return real(p, n, v, s, f);
}
EXPORT int removexattr(const char *p, const char *n) { REAL(removexattr); NEED(AT_FDCWD, p, 1); return real(p, n); }
EXPORT int lremovexattr(const char *p, const char *n) { REAL(lremovexattr); NEED(AT_FDCWD, p, 0); return real(p, n); }

/* No programs. */
EXPORT int execve(const char *p, char *const a[], char *const e[]) { (void)p; (void)a; (void)e; return deny(); }
EXPORT int execv(const char *p, char *const a[]) { (void)p; (void)a; return deny(); }
EXPORT int execvp(const char *p, char *const a[]) { (void)p; (void)a; return deny(); }
EXPORT int execvpe(const char *p, char *const a[], char *const e[]) { (void)p; (void)a; (void)e; return deny(); }
EXPORT int fexecve(int fd, char *const a[], char *const e[]) { (void)fd; (void)a; (void)e; return deny(); }
EXPORT int posix_spawn(pid_t *pid, const char *p, const posix_spawn_file_actions_t *f, const posix_spawnattr_t *at,
                       char *const a[], char *const e[]) {
    (void)pid; (void)p; (void)f; (void)at; (void)a; (void)e;
    return EACCES;
}
EXPORT int posix_spawnp(pid_t *pid, const char *p, const posix_spawn_file_actions_t *f, const posix_spawnattr_t *at,
                        char *const a[], char *const e[]) {
    (void)pid; (void)p; (void)f; (void)at; (void)a; (void)e;
    return EACCES;
}
EXPORT int system(const char *command) { (void)command; errno = EACCES; return -1; }
EXPORT FILE *popen(const char *command, const char *how) { (void)command; (void)how; errno = EACCES; return NULL; }

/*
 * Native code. OpenSSL, for one, loads any library its configuration names, and the code in it need not call libc at
 * all. Only a bare system name, the app's own library folder and the system's folders are loaded.
 */
static int may_load(const char *name) {
    char real[PATH_MAX], own[PATH_MAX];
    if (!name || !strchr(name, '/')) return 1;
    if (strlen(name) >= PATH_MAX || !realpath(name, real)) return 0;
    if (!strncmp(real, "/system/", 8) || !strncmp(real, "/apex/", 6)) return 1;
    ssize_t n = readlink("/proc/self/exe", own, sizeof own - 1);
    if (n <= 0) return 0;
    own[n] = '\0';
    char *slash = strrchr(own, '/');
    if (!slash || slash == own) return 0;
    *slash = '\0';
    return has_prefix_folder(real, own);
}
static void say_refused(void) {
    static const char why[] = "refused on the phone: loading native code from outside the app\n";
    if (write(2, why, sizeof why - 1) < 0) return;
}
EXPORT void *dlopen(const char *name, int flags) {
    REAL(dlopen);
    if (!may_load(name)) {
        say_refused();
        return NULL;
    }
    return real(name, flags);
}
#ifdef __ANDROID__
#include <android/dlext.h>
EXPORT void *android_dlopen_ext(const char *name, int flags, const android_dlextinfo *info) {
    REAL(android_dlopen_ext);
    /* a handle instead of a name (a library from a file descriptor) would skip the check */
    if (!may_load(name) || (info && (info->flags & ANDROID_DLEXT_USE_LIBRARY_FD))) {
        say_refused();
        return NULL;
    }
    return real(name, flags, info);
}
#endif
