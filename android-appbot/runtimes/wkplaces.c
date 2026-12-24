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

static int roots(char *files, char *temp, char *documents) {
#ifdef WKRT_HOST_TEST
    const char *f = getenv("WKRT_TEST_FILES"), *t = getenv("WKRT_TEST_TEMP");
    if (!f || !t) return 0;
    snprintf(files, PATH_MAX, "%s", f);
    snprintf(temp, PATH_MAX, "%s", t);
    documents[0] = '\0';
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
    unsigned user = (unsigned)getuid() / 100000u;
    snprintf(files, PATH_MAX, "/data/user/%u/%s/files", user, package);
    snprintf(temp, PATH_MAX, "/data/user/%u/%s/cache/wkrt-tmp", user, package);
    snprintf(documents, PATH_MAX, "/storage/emulated/%u/Documents", user);
    return 1;
#endif
}

const wk_places *wk_places_get(void) {
    char files[PATH_MAX], temp[PATH_MAX], documents[PATH_MAX], extra[PATH_MAX + 16];
    struct stat st;
    if (state) return state > 0 ? &places : NULL;
    state = -1;
    if (!roots(files, temp, documents)) return NULL;
    /* mkdir(2) directly: our own mkdir asks this function first */
    syscall_mkdir(temp);
    const char *work = (documents[0] && stat(documents, &st) == 0 && S_ISDIR(st.st_mode) && access(documents, W_OK) == 0)
                           ? documents : files;
    snprintf(places.work_given, PATH_MAX, "%s", work);
    snprintf(places.temp_given, PATH_MAX, "%s", temp);
    if (!realpath(work, places.work) || !realpath(temp, places.temp)) return NULL;
    char app[PATH_MAX];
    if (!realpath(files, app)) return NULL;
    snprintf(extra, sizeof extra, "%s/runtimes", app);
    snprintf(places.app_runtimes, PATH_MAX, "%.*s", PATH_MAX - 1, extra);
    snprintf(extra, sizeof extra, "%s/core", app);
    snprintf(places.app_core, PATH_MAX, "%.*s", PATH_MAX - 1, extra);
    state = 1;
    return &places;
}

int wk_node_args(const char *out[WK_NODE_ARGS]) {
    static char write[5][PATH_MAX + 32];
    const wk_places *p = wk_places_get();
    if (!p) return 0;
    const char *folders[] = {p->work, p->work_given, p->temp, p->temp_given};
    int k = 0;
    out[k++] = "--permission";
    out[k++] = "--allow-fs-read=*";
    for (int i = 0; i < 4; i++) {
        if (i % 2 && !strcmp(folders[i], folders[i - 1])) continue;
        snprintf(write[i], sizeof write[i], "--allow-fs-write=%s/*", folders[i]);
        out[k++] = write[i];
    }
    out[k++] = "--allow-fs-write=/dev/null";
    out[k++] = "-e";
    out[k++] = WK_NODE_BOOT;
    return k;
}
