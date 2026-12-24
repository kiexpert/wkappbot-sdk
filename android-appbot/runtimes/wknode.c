/*
 * The phone's `node`: starts libwknode.so (next to this file) with the fixed arguments of wk_node_args.
 *
 *   wknode -e CODE [ARG...]   run CODE (the only way in: a script file or stdin would skip the command gate)
 *   wknode --wait             initialise, then read "work folder NUL code" from stdin up to EOF and run it
 *
 * The limits do not depend on this launcher: libwknode.so itself refuses to run without them (wkguard.c).
 */
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "wkfs.h"

#define MAX_ARGS 64

int main(int argc, char **argv) {
    static char node[PATH_MAX];
    char folder[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", folder, sizeof folder - 1);
    char *slash;
    if (n <= 0 || (folder[n] = '\0', !(slash = strrchr(folder, '/')))) return 70;
    *slash = '\0';
    if (snprintf(node, sizeof node, "%s/libwknode.so", folder) >= (int)sizeof node) return 70;
    unsetenv("LD_PRELOAD");
    unsetenv("LD_LIBRARY_PATH");
    if (argc == 2 && (strcmp(argv[1], "--version") == 0 || strcmp(argv[1], "-v") == 0)) {
        execl(node, "node", "--version", (char *)NULL);
    } else {
        int code = argc >= 3 && (strcmp(argv[1], "-e") == 0 || strcmp(argv[1], "-c") == 0 || strcmp(argv[1], "--eval") == 0);
        int waiting = argc == 2 && strcmp(argv[1], "--wait") == 0;
        const char *fixed[WK_NODE_ARGS];
        char *args[WK_NODE_ARGS + MAX_ARGS + 3];
        int k = 0;
        if (!code && !waiting) {
            fputs("node on the phone runs code only as: node -e CODE (no script file or stdin: the command gate "
                  "could not see the code)\n", stderr);
            return 2;
        }
        if (argc > MAX_ARGS) {
            fputs("node: too many arguments\n", stderr);
            return 2;
        }
        int count = wk_node_args(fixed);
        if (!count) {
            fputs("node: the runtime is not set up\n", stderr);
            return 70;
        }
        if (code) setenv("WKRT_CODE", argv[2], 1);
        else unsetenv("WKRT_CODE");
        args[k++] = "node";
        for (int i = 0; i < count; i++) args[k++] = (char *)fixed[i];
        args[k++] = "--";
        for (int i = 3; code && i < argc; i++) args[k++] = argv[i];
        args[k] = NULL;
        execv(node, args);
    }
    perror("node: could not start");
    return 70;
}
