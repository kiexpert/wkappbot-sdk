/*
 * The library libwknode.so cannot start without (prepare.py makes Node's first dependency point here). Before Node
 * runs a single instruction of its own it checks that Node was started with exactly our arguments: the permission
 * model, the writable folders and our bootstrap. Started any other way (by path from a shell, with other options) it
 * ends at once, so there is no Node without the limits. wkfs.c, linked into it, holds the file and process limits.
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "wkfs.h"

__attribute__((constructor)) static void wk_guard(int argc, char **argv, char **envp) {
    const char *want[WK_NODE_ARGS];
    int n = wk_node_args(want), ok = n > 0 && !getenv("LD_PRELOAD") && !getenv("LD_LIBRARY_PATH");
    (void)envp;
    if (ok && !(argc == 2 && !strcmp(argv[1], "--version"))) {
        ok = argc >= n + 1;
        for (int i = 0; ok && i < n; i++) ok = !strcmp(argv[i + 1], want[i]);
        if (ok && argc > n + 1) ok = !strcmp(argv[n + 1], "--");
    }
    if (!ok) {
        static const char why[] = "node on the phone starts only through its launcher (node -e CODE)\n";
        if (write(2, why, sizeof why - 1) < 0) _exit(126);
        _exit(126);
    }
    if (wk_switched_off()) {
        if (write(2, WK_OFF_MESSAGE, sizeof WK_OFF_MESSAGE - 1) < 0) _exit(126);
        _exit(126);
    }
    /* settings that would load code or hand permissions back */
    static const char *const drop[] = {"NODE_OPTIONS", "NODE_PATH", "NODE_V8_COVERAGE", "NODE_COMPILE_CACHE",
                                       "NODE_EXTRA_CA_CERTS", "NODE_ICU_DATA", "ICU_DATA", "OPENSSL_MODULES",
                                       "OPENSSL_ENGINES", "UV_USE_IO_URING", NULL};
    for (int i = 0; drop[i]; i++) unsetenv(drop[i]);
    setenv("OPENSSL_CONF", "/dev/null", 1); /* the build's own path does not exist on the phone */
    setenv("TMPDIR", wk_places_get()->temp_given, 1);
}
