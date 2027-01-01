/*
 * The writable folders, from the install path of the running binary (/data/app/.../<package>-<suffix>/lib/<abi>/x.so)
 * and the uid: nothing here can be moved by an argument or an environment variable.
 */
#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#include "wkboot.h" /* generated from node-boot.js */
#include "wkfs.h"

static void syscall_mkdir(const char *path) { syscall(SYS_mkdirat, AT_FDCWD, path, 0700); }

static wk_places places;
static int state; /* 0 not yet, 1 ready, -1 not an installed app */

static int roots(char *files, char *temp, char *documents, char *package_name) {
#ifdef WKRT_HOST_TEST
    const char *f = getenv("WKRT_TEST_FILES"), *t = getenv("WKRT_TEST_TEMP");
    if (!f || !t) return 0;
    snprintf(files, PATH_MAX, "%s", f);
    snprintf(temp, PATH_MAX, "%s", t);
    documents[0] = '\0';
    package_name[0] = '\0';
    return 1;
#else
    char exe[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof exe - 1);
    if (n <= 0) return 0;
    exe[n] = '\0';
    if (strncmp(exe, "/data/app/", 10) && strncmp(exe, "/mnt/expand/", 12)) return 0;
    for (int up = 0; up < 3; up++) { /* file, abi, lib */
        char *slash = strrchr(exe, '/');
        if (!slash || slash == exe) return 0;
        *slash = '\0';
    }
    char *package = strrchr(exe, '/');
    if (!package) return 0;
    package++;
    package[strcspn(package, "-")] = '\0';
    snprintf(package_name, sizeof places.package_name, "%s", package);
    unsigned user = (unsigned)getuid() / 100000u;
    snprintf(files, PATH_MAX, "/data/user/%u/%s/files", user, package);
    snprintf(temp, PATH_MAX, "/data/user/%u/%s/cache/wkrt-tmp", user, package);
    snprintf(documents, PATH_MAX, "/storage/emulated/%u/Documents", user);
    return 1;
#endif
}

const wk_places *wk_places_get(void) {
    char files[PATH_MAX], temp[PATH_MAX], documents[PATH_MAX], own[PATH_MAX + 16], extra[PATH_MAX + 16];
    struct stat st;
    if (state) return state > 0 ? &places : NULL;
    state = -1;
    if (!roots(files, temp, documents, places.package_name)) return NULL;
    /* mkdir(2) directly: our own mkdir asks this function first */
    syscall_mkdir(temp);
    /* folders a program may write: Documents when writable, and HOME, which holds the default work folder of ExecTool.pickWorkDir */
    snprintf(own, sizeof own, "%s/work", files);
    int shared = documents[0] && stat(documents, &st) == 0 && S_ISDIR(st.st_mode) && access(documents, W_OK) == 0;
    syscall_mkdir(own); /* also holds HOME, so it is made whichever the work folder is */
    const char *work = shared ? documents : own;
    snprintf(places.work_given, PATH_MAX, "%.*s", PATH_MAX - 1, work);
    snprintf(places.temp_given, PATH_MAX, "%s", temp);
    if (!realpath(work, places.work) || !realpath(temp, places.temp)) return NULL;
    char app[PATH_MAX];
    if (!realpath(files, app)) return NULL;
    snprintf(extra, sizeof extra, "%s/runtimes", app);
    snprintf(places.app_runtimes, PATH_MAX, "%.*s", PATH_MAX - 1, extra);
    char *slash = strrchr(app, '/');
    if (!slash || slash == app) return NULL;
    *slash = '\0'; /* <data>/files -> <data> */
    snprintf(places.app_data, PATH_MAX, "%s", app);
    /* the same folder as ExecTool.home, taken only when it is that very folder; else the temp folder stands in */
    char home[PATH_MAX + 8], wanted[PATH_MAX + 32];
    snprintf(home, sizeof home, "%.*s/home", PATH_MAX - 1, own);
    snprintf(wanted, sizeof wanted, "%s/files/work/home", places.app_data);
    syscall_mkdir(home);
    if (realpath(home, places.home) && !strcmp(places.home, wanted)) {
        snprintf(places.home_given, PATH_MAX, "%.*s", PATH_MAX - 1, home);
    } else {
        snprintf(places.home, PATH_MAX, "%s", places.temp);
        snprintf(places.home_given, PATH_MAX, "%s", places.temp_given);
    }
    state = 1;
    return &places;
}

int wk_node_args(const char *out[WK_NODE_ARGS]) {
    static char write[6][PATH_MAX + 32];
    const wk_places *p = wk_places_get();
    if (!p) return 0;
    const char *folders[] = {p->work, p->work_given, p->temp, p->temp_given, p->home, p->home_given};
    int k = 0;
    out[k++] = "--permission";
    /* worker_threads (WebAssembly compute): a default Worker inherits all these flags; --disable-warning silences the
       PERM0006 SecurityWarning that --allow-worker prints at every start and every Worker */
    out[k++] = "--allow-worker";
    out[k++] = "--disable-warning=PERM0006";
    out[k++] = "--allow-fs-read=*";
    size_t inside = strlen(p->work);
    for (int i = 0; i < 6; i++) {
        if (i % 2 && !strcmp(folders[i], folders[i - 1])) continue;
        /* a HOME inside the work folder is already covered by it */
        if (i >= 4 && !strncmp(p->home, p->work, inside) && p->home[inside] == '/') continue;
        snprintf(write[i], sizeof write[i], "--allow-fs-write=%s/*", folders[i]);
        out[k++] = write[i];
    }
    out[k++] = "--allow-fs-write=/dev/null";
    out[k++] = "-e";
    out[k++] = WK_NODE_BOOT;
    return k;
}

int wk_switched_off(void) {
    char flag[PATH_MAX + 32];
    struct stat st;
    const wk_places *p = wk_places_get();
    if (!p) return 1;
    snprintf(flag, sizeof flag, "%s/files/runtimes-off", p->app_data);
    return stat(flag, &st) == 0;
}
