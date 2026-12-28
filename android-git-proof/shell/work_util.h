/* Option parsing and status masks shared by work.c and status.c. */
#ifndef WK_WORK_UTIL_H
#define WK_WORK_UTIL_H
#include "wkgit.h"

#define OPT(j) (1u << (j))
#define CACHED OPT(0)
#define RECUR OPT(1)
#define STAGED (GIT_STATUS_INDEX_NEW | GIT_STATUS_INDEX_MODIFIED | GIT_STATUS_INDEX_DELETED | \
                GIT_STATUS_INDEX_RENAMED | GIT_STATUS_INDEX_TYPECHANGE)
#define WT_TRACKED (GIT_STATUS_WT_MODIFIED | GIT_STATUS_WT_DELETED | GIT_STATUS_WT_TYPECHANGE | \
                    GIT_STATUS_WT_RENAMED)

/* names[j] sets bit j; other "-x" words are unsupported (*bad). Positional words are compacted to argv[1..k-1]. */
static inline int parse(int argc, char **argv, const char *const *names, unsigned *bits, const char **bad) {
    int k = 1, dd = 0;
    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        int hit = -1;
        if (!dd && !strcmp(a, "--")) dd = 1;
        else if (dd || a[0] != '-' || !a[1]) argv[k++] = argv[i];
        else {
            for (int j = 0; names[j]; j++) if (!strcmp(a, names[j])) hit = j;
            if (hit < 0) { *bad = a; return -1; }
            *bits |= OPT(hit);
        }
    }
    return k;
}
#endif
