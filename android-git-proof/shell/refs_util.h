/* Small helpers shared by refs.c and read.c. */
#ifndef WK_REFS_UTIL_H
#define WK_REFS_UTIL_H
#include "wkgit.h"
#include <limits.h>
#include <stdarg.h>

#define ABBREV 7
#define HEADS "refs/heads/"
#define TAGS "refs/tags/"
#define REMOTES "refs/remotes/"
#define SAME(a, b) (!strcmp(a, b))
#define PRE(s, p) (!strncmp(s, p, strlen(p)))
#define UNSUP(...) wk_unsupported(argv[0], __VA_ARGS__)

typedef struct { char **v; size_t n; } names_t;
typedef struct { git_oid id; git_time_t when; int done; } item_t;

static inline int err(int rc, const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    return rc;
}

static inline int nomatch(const char *p) { return err(1, "error: pathspec '%s' did not match any file(s) known to git\n", p); }

static inline void names_free(names_t *l) { while (l->n) free(l->v[--l->n]); free(l->v); l->v = NULL; }
static inline int by_name(const void *a, const void *b) { return strcmp(*(char *const *)a, *(char *const *)b); }

/* every ref name under prefix, sorted; -1 on failure */
static inline int collect(git_repository *repo, const char *prefix, names_t *out) {
    git_reference_iterator *it;
    const char *name;
    int rc = git_reference_iterator_new(&it, repo) ? -1 : 0;
    out->v = NULL, out->n = 0;
    while (!rc && !git_reference_next_name(&name, it)) {
        char **v;
        if (!PRE(name, prefix)) continue;
        v = realloc(out->v, (out->n + 1) * sizeof *v);
        if (!v) rc = -1;
        else out->v = v, out->v[out->n++] = strdup(name);
    }
    if (!rc) git_reference_iterator_free(it);
    qsort(out->v, out->n, sizeof *out->v, by_name);
    return rc;
}

static inline void out_oid(const git_oid *id, int abbrev) { fwrite(git_oid_tostr_s(id), 1, abbrev ? ABBREV : GIT_OID_HEXSZ, stdout); }

/* git's path quoting: control bytes, quotes, backslash and non-ASCII bytes become C escapes */
static inline void put_path(const char *s) {
    const unsigned char *p = (const unsigned char *)s;
    int need = 0;
    for (; *p; p++) need |= *p < 0x20 || *p == '"' || *p == '\\' || *p >= 0x7f;
    if (!need) return (void)fputs(s, stdout);
    putchar('"');
    for (p = (const unsigned char *)s; *p; p++) {
        const char *from = "\a\b\t\n\v\f\r\"\\", *to = "abtnvfr\"\\", *hit = strchr(from, *p);
        if (hit) printf("\\%c", to[hit - from]);
        else if (*p < 0x20 || *p >= 0x7f) printf("\\%03o", *p);
        else putchar(*p);
    }
    putchar('"');
}

/* the tree of a revision; NULL when it does not resolve */
static inline git_tree *tree_of(git_repository *repo, const char *spec) {
    git_object *obj = NULL, *tr = NULL;
    git_tree *t = NULL;
    if (git_revparse_single(&obj, repo, spec) || git_object_peel(&tr, obj, GIT_OBJECT_TREE) || git_tree_lookup(&t, repo, git_object_id(tr))) t = NULL;
    git_object_free(tr), git_object_free(obj);
    return t;
}
#endif
