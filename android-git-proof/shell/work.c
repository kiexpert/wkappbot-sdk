#include "wkgit.h"
#include <errno.h>
#include <limits.h>
#include <sys/stat.h>
#include <unistd.h>
#include <git2/buffer.h>
#include <git2/commit.h>
#include <git2/ignore.h>
#include <git2/index.h>
#include <git2/message.h>
#include <git2/signature.h>
#include <git2/status.h>

#define OPT(j) (1u << (j))
#define CACHED OPT(0)
#define RECUR OPT(1)
#define STAGED (GIT_STATUS_INDEX_NEW | GIT_STATUS_INDEX_MODIFIED | GIT_STATUS_INDEX_DELETED | \
                GIT_STATUS_INDEX_RENAMED | GIT_STATUS_INDEX_TYPECHANGE)
#define WT_TRACKED (GIT_STATUS_WT_MODIFIED | GIT_STATUS_WT_DELETED | GIT_STATUS_WT_TYPECHANGE | \
                    GIT_STATUS_WT_RENAMED)

/* names[j] sets bit j; other "-x" words are unsupported (*bad). Positional words are compacted to argv[1..k-1]. */
static int parse(int argc, char **argv, const char *const *names, unsigned *bits, const char **bad) {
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

/* Another process holds the index lock: refuse, and never remove the lock file. */
static int locked(git_repository *repo) {
    char p[PATH_MAX];
    struct stat st;
    int busy;
    snprintf(p, sizeof p, "%sindex.lock", git_repository_path(repo));
    busy = !lstat(p, &st);
    if (busy) fprintf(stderr, "fatal: Unable to create '%s': File exists.\n", p);
    return busy;
}

static int save(git_index *ix) { return git_index_write(ix) ? wk_fail("unable to write new index file") : 0; }
static void rels_free(char **r, int n) { for (int i = 0; r && i < n; i++) free(r[i]); free(r); }
static void full_of(git_repository *repo, const char *rel, char *out) { snprintf(out, PATH_MAX, "%s%s", git_repository_workdir(repo), rel); }

static int present(git_repository *repo, const char *rel) {
    char f[PATH_MAX];
    struct stat st;
    full_of(repo, rel, f);
    return !lstat(f, &st);
}

/* Typed words -> work-tree paths ("" is the whole tree). NULL after a message on error. */
static char **rels_of(git_repository *repo, int n, char **typed) {
    char **out = calloc((size_t)n + 1, sizeof *out), rel[PATH_MAX];
    for (int i = 0; out && i < n; i++) {
        if (wk_repo_path(repo, typed[i], rel, sizeof rel)) { fprintf(stderr, "fatal: '%s' is outside repository\n", typed[i]); rels_free(out, n); return NULL; }
        out[i] = strdup(rel);
    }
    return out;
}

/* "" (the whole tree) gives an empty pathspec, which libgit2 reads as everything. */
static git_strarray spec(char **r, int n) {
    for (int i = 0; i < n; i++) if (!*r[i]) return (git_strarray){r, 0};
    return (git_strarray){r, (size_t)n};
}

/* Index path p is the work-tree path rel, or lies inside it ("" is everything). */
static int under(const char *p, const char *rel) {
    size_t n = strlen(rel);
    return !n || (!strncmp(p, rel, n) && (p[n] == 0 || p[n] == '/'));
}

static int tracked(git_index *ix, const char *rel) {
    for (size_t i = 0; i < git_index_entrycount(ix); i++) if (under(git_index_get_byindex(ix, i)->path, rel)) return 1;
    return 0;
}

/* Removes now-empty folders above full, never the work tree root (which ends in '/'). */
static void prune(const char *full, const char *root) {
    char f[PATH_MAX], *s;
    snprintf(f, sizeof f, "%s", full);
    while ((s = strrchr(f, '/')) && (size_t)(s - f) >= strlen(root)) { *s = 0; if (rmdir(f)) break; }
}

/* ---- init ------------------------------------------------------------------ */

int cmd_init(int argc, char **argv) {
    git_repository *old = NULL, *repo = NULL;
    git_repository_init_options o = {0};
    int existed;
    if (argc > 1) return wk_unsupported(argv[0], argv[1]);
    existed = !git_repository_open_ext(&old, ".", GIT_REPOSITORY_OPEN_NO_SEARCH, NULL);
    if (old) git_repository_free(old);
    o.version = GIT_REPOSITORY_INIT_OPTIONS_VERSION;   /* libgit2 reads init.defaultBranch itself */
    o.flags = GIT_REPOSITORY_INIT_MKPATH;
    if (git_repository_init_ext(&repo, ".", &o)) return wk_fail("cannot initialize the repository");
    printf("%s Git repository in %s\n", existed ? "Reinitialized existing" : "Initialized empty", git_repository_path(repo));
    git_repository_free(repo);
    return 0;
}

/* ---- add ------------------------------------------------------------------- */

int cmd_add(int argc, char **argv) {
    static const char *const none[] = {NULL};
    git_repository *repo = NULL;
    git_index *ix = NULL;
    char **r = NULL;
    unsigned bits = 0;
    const char *bad = NULL;
    int n = parse(argc, argv, none, &bits, &bad), rc = 0, shown = 0;
    if (n < 0) return wk_unsupported(argv[0], bad);
    if (n == 1) { fputs("Nothing specified, nothing added.\n", stderr); return 0; }
    if (!(repo = wk_repo())) return 128;
    r = rels_of(repo, n - 1, argv + 1);
    if (!r || locked(repo) || git_repository_index(&ix, repo)) rc = 128;
    for (int i = 0; !rc && i < n - 1; i++) {
        int ign = 0;
        if (!*r[i] || tracked(ix, r[i])) continue;
        if (!present(repo, r[i])) { fprintf(stderr, "fatal: pathspec '%s' did not match any files\n", argv[i + 1]); rc = 128; }
        else if (!git_ignore_path_is_ignored(&ign, repo, r[i]) && ign) {
            if (!shown++) fputs("The following paths are ignored by one of your .gitignore files:\n", stderr);
            fprintf(stderr, "%s\n", argv[i + 1]);
        }
    }
    if (!rc && shown) { fputs("hint: Use -f if you really want to add them.\n", stderr); rc = 1; }
    if (!rc) {
        git_strarray s = spec(r, n - 1);
        rc = (git_index_add_all(ix, &s, 0, NULL, NULL) || git_index_update_all(ix, &s, NULL, NULL)) ? wk_fail("adding files failed") : save(ix);
    }
    rels_free(r, n - 1);
    git_index_free(ix);
    git_repository_free(repo);
    return rc;
}

/* ---- rm -------------------------------------------------------------------- */

int cmd_rm(int argc, char **argv) {
    static const char *const names[] = {"--cached", "-r", NULL};
    unsigned bits = 0;
    const char *bad = NULL, *why;
    int n = parse(argc, argv, names, &bits, &bad), rc = 0;
    git_repository *repo = NULL;
    git_index *ix = NULL;
    char **r = NULL, **vic = NULL;
    size_t nv = 0, cnt = 0;
    if (n < 0) return wk_unsupported(argv[0], bad);
    if (n == 1) return wk_fail("No pathspec was given. Which files should I remove?");
    if (!(repo = wk_repo())) return 128;
    r = rels_of(repo, n - 1, argv + 1);
    if (!r || locked(repo) || git_repository_index(&ix, repo)) rc = 128;
    else cnt = git_index_entrycount(ix), vic = calloc((cnt + 1) * (size_t)(n - 1) + 1, sizeof *vic);
    for (int i = 0; !rc && i < n - 1; i++) {
        size_t before = nv;
        for (size_t k = 0; k < cnt; k++) if (under(git_index_get_byindex(ix, k)->path, r[i])) vic[nv++] = strdup(git_index_get_byindex(ix, k)->path);
        if (nv == before) { fprintf(stderr, "fatal: pathspec '%s' did not match any files\n", argv[i + 1]); rc = 128; }
        else if (!(bits & RECUR) && (nv - before > 1 || strcmp(vic[before], r[i]))) { fprintf(stderr, "fatal: not removing '%s' recursively without -r\n", argv[i + 1]); rc = 128; }
    }
    /* Nothing is removed unless every victim is safe to remove. */
    for (size_t v = 0; !rc && v < nv; v++) {
        unsigned f = 0;
        int staged, local;
        if (git_status_file(&f, repo, vic[v])) continue;
        staged = (f & STAGED) != 0;
        local = (f & (GIT_STATUS_WT_MODIFIED | GIT_STATUS_WT_TYPECHANGE)) != 0;
        why = !(bits & CACHED) ? (staged ? "changes staged in the index" : local ? "local modifications" : NULL)
                               : (staged && local) ? "staged content different from both the file and the HEAD" : NULL;
        if (why) { fprintf(stderr, "error: the following file has %s:\n    %s\n(use --cached to keep the file, or -f to force removal)\n", why, vic[v]); rc = 1; }
    }
    for (size_t v = 0; !rc && v < nv; v++) {
        char f[PATH_MAX];
        full_of(repo, vic[v], f);
        if (!(bits & CACHED) && !unlink(f)) prune(f, git_repository_workdir(repo));
        git_index_remove(ix, vic[v], 0);
        printf("rm '%s'\n", vic[v]);
    }
    if (!rc) rc = save(ix);
    for (size_t v = 0; v < nv; v++) free(vic[v]);
    free(vic);
    rels_free(r, n - 1);
    git_index_free(ix);
    git_repository_free(repo);
    return rc;
}

/* ---- mv -------------------------------------------------------------------- */

/* Renames work-tree path s to d, then re-keys every index entry under s to d (the entry keeps its blob). */
static int move_one(git_repository *repo, git_index *ix, const char *s, const char *d) {
    size_t sl = strlen(s), cnt = git_index_entrycount(ix), m = 0;
    git_index_entry *moved = calloc(cnt + 1, sizeof *moved);
    char sf[PATH_MAX], df[PATH_MAX];
    int rc = 0;
    full_of(repo, s, sf);
    full_of(repo, d, df);
    if (rename(sf, df)) { fprintf(stderr, "fatal: renaming '%s' failed: %s\n", s, strerror(errno)); free(moved); return 128; }
    for (size_t k = 0; k < cnt; k++) {
        const git_index_entry *e = git_index_get_byindex(ix, k);
        if (under(e->path, s)) { moved[m] = *e; moved[m++].path = strdup(e->path); }
    }
    for (size_t k = 0; k < m; k++) {
        char *old = (char *)moved[k].path, np[PATH_MAX];
        snprintf(np, sizeof np, "%s%s", d, old + sl);
        git_index_remove(ix, old, 0);
        moved[k].path = np;
        if (git_index_add(ix, &moved[k])) rc = wk_fail("cannot update the index");
        free(old);
    }
    free(moved);
    return rc;
}

int cmd_mv(int argc, char **argv) {
    static const char *const none[] = {NULL};
    git_repository *repo = NULL;
    git_index *ix = NULL;
    char **r = NULL;
    unsigned bits = 0;
    const char *bad = NULL;
    int n = parse(argc, argv, none, &bits, &bad), rc = 0;
    if (n < 0) return wk_unsupported(argv[0], bad);
    if (n < 3) { fputs("usage: git mv [<options>] <source> <destination>\n", stderr); return 129; }
    if (n > 3) return wk_unsupported(argv[0], "(several sources)");
    if (!(repo = wk_repo())) return 128;
    r = rels_of(repo, 2, argv + 1);
    if (!r || locked(repo) || git_repository_index(&ix, repo)) rc = 128;
    if (!rc) {
        struct stat st;
        char dfull[PATH_MAX], d[PATH_MAX];
        const char *s = r[0], *base = strrchr(s, '/'), *dst = r[1];
        full_of(repo, dst, dfull);
        int dir = !stat(dfull, &st) && S_ISDIR(st.st_mode);
        if (!*s) rc = wk_unsupported(argv[0], "(whole tree)");
        else if (!tracked(ix, s)) { fprintf(stderr, "fatal: not under version control, source=%s, destination=%s\n", argv[1], argv[2]); rc = 128; }
        else {
            if (dir) snprintf(d, sizeof d, "%s%s%s", dst, *dst ? "/" : "", base ? base + 1 : s);
            else snprintf(d, sizeof d, "%s", dst);
            if (present(repo, d)) { fputs("fatal: destination exists\n", stderr); rc = 128; }
            else rc = move_one(repo, ix, s, d) || save(ix);
        }
    }
    rels_free(r, 2);
    git_index_free(ix);
    git_repository_free(repo);
    return rc;
}

/* ---- commit ---------------------------------------------------------------- */

/* Appends one -m paragraph as git does: a blank line between paragraphs, then a final newline. */
static void add_para(char **m, size_t *len, const char *s) {
    size_t n = strlen(s);
    *m = realloc(*m, *len + n + 3);
    if (*len) (*m)[(*len)++] = '\n';
    memcpy(*m + *len, s, n);
    *len += n;
    if (*len && (*m)[*len - 1] != '\n') (*m)[(*len)++] = '\n';
    (*m)[*len] = 0;
}

/* Crud git would strip from names, and angle brackets or newlines: unsupported here. */
static int odd(const char *s) {
    size_t n = strlen(s);
    return strpbrk(s, "<>\n") || (unsigned char)s[0] <= ' ' || (unsigned char)s[n - 1] <= ' ' ||
           strchr(".,:;\"'\\", s[0]) || strchr(".,:;\"'\\", s[n - 1]);
}

/* "<unix seconds> <+-HHMM>" as in GIT_AUTHOR_DATE; other formats are unsupported. */
static int parse_when(const char *s, git_time_t *t, int *off) {
    char *end = NULL;
    int hh = 0, mm = 0;
    *t = strtoll(s, &end, 10);
    if (end == s) return -1;
    while (*end == ' ') end++;
    if ((*end != '+' && *end != '-') || strlen(end) != 5 || sscanf(end + 1, "%2d%2d", &hh, &mm) != 2) return -1;
    *off = (*end == '-' ? -1 : 1) * (hh * 60 + mm);
    return 0;
}

/* Non-empty value of GIT_<ROLE>_<what> or else user.<key>. */
static const char *who(git_config *cfg, const char *role, const char *what, const char *key, git_buf *b) {
    char var[64];
    const char *v;
    snprintf(var, sizeof var, "GIT_%s_%s", role, what);
    v = getenv(var);
    if (v && *v) return v;
    return git_config_get_string_buf(b, cfg, key) ? NULL : (b->size ? b->ptr : NULL);
}

/* Author or committer signature for role "AUTHOR" or "COMMITTER". Returns 0 or the exit code. */
static int ident(git_config *cfg, const char *role, git_signature **out) {
    git_buf nb = {0}, eb = {0};
    git_time_t t = 0;
    int off = 0, rc = 0;
    const char *name = who(cfg, role, "NAME", "user.name", &nb), *mail = who(cfg, role, "EMAIL", "user.email", &eb);
    const char *date = getenv(role[0] == 'A' ? "GIT_AUTHOR_DATE" : "GIT_COMMITTER_DATE");
    if (!name || !mail) { fprintf(stderr, "fatal: %s identity unknown\n", role); rc = 128; }
    else if (odd(name) || odd(mail)) rc = wk_unsupported("commit", "identity needs cleanup");
    else if (date && *date && parse_when(date, &t, &off)) rc = wk_unsupported("commit", "date format");
    else if ((date && *date) ? git_signature_new(out, name, mail, t, off) : git_signature_now(out, name, mail))
        rc = wk_fail("cannot build the signature");
    git_buf_dispose(&nb);
    git_buf_dispose(&eb);
    return rc;
}

static int do_commit(git_repository *repo, git_index *ix, const char *text) {
    git_oid hid, tid, cid;
    git_commit *parent = NULL;
    git_tree *tree = NULL;
    git_signature *au = NULL, *cm = NULL;
    git_config *cfg = NULL;
    git_reference *head = NULL;
    const git_commit *pa[1] = {NULL};
    const char *br = "HEAD";
    char sid[8];
    int has_head = !git_reference_name_to_id(&hid, repo, "HEAD"), rc = 0;
    char *final = NULL;
    if (wk_hook(repo, "pre-commit", NULL, NULL)) return 1;
    git_index_read(ix, 0); /* the hook may have staged something */
    if (git_index_write_tree(&tid, ix) || git_tree_lookup(&tree, repo, &tid)) rc = wk_fail("cannot write the tree");
    else if (has_head && git_commit_lookup(&parent, repo, &hid)) rc = wk_fail("cannot read HEAD");
    else if (has_head ? git_oid_equal(git_commit_tree_id(parent), &tid) : !git_index_entrycount(ix)) { fputs("nothing to commit\n", stdout); rc = 1; }
    else if (git_repository_config_snapshot(&cfg, repo)) rc = wk_fail("cannot read the config");
    else {
        pa[0] = parent;
        if ((rc = ident(cfg, "AUTHOR", &au)) == 0) rc = ident(cfg, "COMMITTER", &cm);
        if (!rc && !(final = wk_commit_message(repo, text, "message"))) rc = 1;
        if (!rc && git_commit_create(&cid, repo, "HEAD", au, cm, NULL, final, tree, has_head, pa)) rc = wk_fail("cannot create the commit");
        if (!rc) {
            text = final;
            git_oid_tostr(sid, sizeof sid, &cid);
            if (!git_repository_head(&head, repo)) br = git_reference_shorthand(head);
            printf("[%s%s %s] %.*s\n", br, has_head ? "" : " (root-commit)", sid, (int)strcspn(text, "\n"), text);
            (void)wk_hook(repo, "post-commit", NULL, NULL); /* git ignores its result */
        }
    }
    if (head) git_reference_free(head);
    if (tree) git_tree_free(tree);
    if (parent) git_commit_free(parent);
    if (au) git_signature_free(au);
    if (cm) git_signature_free(cm);
    if (cfg) git_config_free(cfg);
    free(final);
    return rc;
}

int cmd_commit(int argc, char **argv) {
    char *msg = NULL;
    size_t len = 0;
    git_buf pretty = {0};
    git_repository *repo = NULL;
    git_index *ix = NULL;
    int rc = 0;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "-m") || i + 1 >= argc) { free(msg); return wk_unsupported(argv[0], argv[i]); }
        add_para(&msg, &len, argv[++i]);
    }
    if (!msg) return wk_unsupported(argv[0], "without -m (would open an editor)");
    if (git_message_prettify(&pretty, msg, 0, '#')) rc = wk_fail("cannot clean up the message");
    else if (!pretty.size) { fputs("Aborting commit due to empty commit message.\n", stderr); rc = 1; }
    else if (!(repo = wk_repo()) || locked(repo) || git_repository_index(&ix, repo)) rc = 128;
    else if (git_index_has_conflicts(ix)) { fputs("error: Committing is not possible because you have unmerged files.\n", stderr); rc = 128; }
    else rc = do_commit(repo, ix, pretty.ptr);
    if (ix) git_index_free(ix);
    if (repo) git_repository_free(repo);
    git_buf_dispose(&pretty);
    free(msg);
    return rc;
}

/* ---- status ---------------------------------------------------------------- */

/* Porcelain path: C-quoted when it holds a space, control, quote, backslash or non-ASCII byte. */
static void put_path(const char *p) {
    int quote = 0;
    for (const unsigned char *t = (const unsigned char *)p; *t; t++) if (*t <= 0x20 || *t >= 0x7f || *t == '"' || *t == '\\') quote = 1;
    if (!quote) { fputs(p, stdout); return; }
    putchar('"');
    for (const unsigned char *s = (const unsigned char *)p; *s; s++) {
        if (*s >= 7 && *s <= 13) printf("\\%c", "abtnvfr"[*s - 7]);
        else if (*s == '"' || *s == '\\') printf("\\%c", *s);
        else if (*s < 0x20 || *s >= 0x7f) printf("\\%03o", (unsigned)*s);
        else putchar(*s);
    }
    putchar('"');
}

static void row(char x, char y, const char *a, const char *b) {
    printf("%c%c ", x, y);
    put_path(a);
    if (b) { fputs(" -> ", stdout); put_path(b); }
    putchar('\n');
}

/* Index column, then worktree column. libgit2 may set MODIFIED too on a rename, so RENAMED wins. */
static char code(unsigned f, int index) {
    if (index) {
        if (f & GIT_STATUS_INDEX_RENAMED) return 'R';
        if (f & GIT_STATUS_INDEX_NEW) return 'A';
        if (f & GIT_STATUS_INDEX_MODIFIED) return 'M';
        if (f & GIT_STATUS_INDEX_DELETED) return 'D';
        return (f & GIT_STATUS_INDEX_TYPECHANGE) ? 'T' : ' ';
    }
    if (f & GIT_STATUS_WT_MODIFIED) return 'M';
    if (f & GIT_STATUS_WT_DELETED) return 'D';
    if (f & GIT_STATUS_WT_TYPECHANGE) return 'T';
    return (f & GIT_STATUS_WT_RENAMED) ? 'R' : ' ';
}

/* Git prints tracked changes, then untracked, then ignored (pass 0, 1, 2). libgit2 folds a path that is
 * staged-deleted and re-created in the work tree into one entry, which git shows as two lines. */
/* The two letters of an unmerged path, from which of base, ours and theirs the index holds for it. */
static void conflict_row(git_index *ix, const char *path) {
    const git_index_entry *base = NULL, *ours = NULL, *theirs = NULL;
    if (git_index_conflict_get(&base, &ours, &theirs, ix, path)) return;
    const char *code = ours && theirs ? (base ? "UU" : "AA") : ours ? (base ? "UD" : "AU") : theirs ? (base ? "DU" : "UA") : "DD";
    row(code[0], code[1], path, NULL);
}

static void status_row(git_index *ix, const git_status_entry *e, int pass) {
    unsigned f = e->status;
    const git_diff_delta *any = e->index_to_workdir ? e->index_to_workdir : e->head_to_index;
    char x = code(f, 1), y = code(f, 0);
    if (f & GIT_STATUS_CONFLICTED) {
        if (pass == 0) conflict_row(ix, any->old_file.path);
    }
    else if (pass == 1 && (f & GIT_STATUS_WT_NEW)) row('?', '?', any->old_file.path, NULL);
    else if (pass == 2 && (f & GIT_STATUS_IGNORED)) row('!', '!', any->old_file.path, NULL);
    else if (pass == 0 && (f & (STAGED | WT_TRACKED))) {
        if (x == 'R') row(x, y, e->head_to_index->old_file.path, e->head_to_index->new_file.path);
        else if (y == 'R') row(x, y, e->index_to_workdir->old_file.path, e->index_to_workdir->new_file.path);
        else row(x, y, any->old_file.path, NULL);
    }
}

int cmd_status(int argc, char **argv) {
    static const char *const names[] = {"--porcelain", "--porcelain=v1", "--ignored", NULL};
    unsigned bits = 0;
    const char *bad = NULL;
    int n = parse(argc, argv, names, &bits, &bad), rc = 0;
    git_repository *repo = NULL;
    git_status_options o = {0};
    git_status_list *sl = NULL;
    if (n < 0) return wk_unsupported(argv[0], bad);
    if (n > 1) return wk_unsupported(argv[0], argv[1]);
    if (!(bits & (OPT(0) | OPT(1)))) return wk_unsupported(argv[0], "(only --porcelain is written)");
    if (!(repo = wk_repo())) return 128;
    o.version = GIT_STATUS_OPTIONS_VERSION;
    o.flags = GIT_STATUS_OPT_INCLUDE_UNTRACKED | GIT_STATUS_OPT_RENAMES_HEAD_TO_INDEX |
              GIT_STATUS_OPT_RENAMES_INDEX_TO_WORKDIR | ((bits & OPT(2)) ? GIT_STATUS_OPT_INCLUDE_IGNORED : 0);
    if (git_status_list_new(&sl, repo, &o)) rc = wk_fail("cannot read the status");
    else {
        size_t cnt = git_status_list_entrycount(sl);
        git_index *ix = NULL;
        if (git_repository_index(&ix, repo)) rc = wk_fail("cannot read the index");
        for (int pass = 0; !rc && pass < 3; pass++)
            for (size_t k = 0; k < cnt; k++) status_row(ix, git_status_byindex(sl, k), pass);
        git_index_free(ix);
    }
    if (sl) git_status_list_free(sl);
    git_repository_free(repo);
    return rc;
}

/* ---- check-ignore ---------------------------------------------------------- */

int cmd_check_ignore(int argc, char **argv) {
    git_repository *repo = NULL;
    git_index *ix = NULL;
    char **r = NULL;
    int rc = 1, err = 0;
    if (argc < 2) { fputs("fatal: no path specified\n", stderr); return 128; }
    for (int i = 1; i < argc; i++) if (argv[i][0] == '-') return wk_unsupported(argv[0], argv[i]);
    if (!(repo = wk_repo())) return 128;
    r = rels_of(repo, argc - 1, argv + 1);
    if (!r || git_repository_index(&ix, repo)) err = 128;
    for (int i = 0; !err && i < argc - 1; i++) {
        int ign = 0;
        size_t pos = 0;
        if (!*r[i] || !git_index_find(&pos, ix, r[i])) continue;   /* tracked paths are not ignored */
        if (!git_ignore_path_is_ignored(&ign, repo, r[i]) && ign) { printf("%s\n", argv[i + 1]); rc = 0; }
    }
    rels_free(r, argc - 1);
    git_index_free(ix);
    git_repository_free(repo);
    return err ? err : rc;
}
