#include "wkgit.h"
#include "work_util.h"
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
        char on_disk[PATH_MAX];
        struct stat st;
        full_of(repo, vic[v], on_disk);
        if (wk_beyond_link(repo, vic[v]) || git_status_file(&f, repo, vic[v]) || (!(bits & CACHED) && !lstat(on_disk, &st) && S_ISDIR(st.st_mode))) {
            fprintf(stderr, "error: cannot check '%s'; nothing was removed\n", vic[v]);
            rc = 1;
            continue;
        }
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
        int there = !lstat(dfull, &st), dir = there && S_ISDIR(st.st_mode);
        if (!*s) rc = wk_unsupported(argv[0], "(whole tree)");
        else if (wk_beyond_link(repo, s) || wk_beyond_link(repo, dst) || (there && S_ISLNK(st.st_mode))) {
            fputs("fatal: source or destination is a link or beyond one; nothing was moved\n", stderr);
            rc = 128;
        }
        else if (!tracked(ix, s)) { fprintf(stderr, "fatal: not under version control, source=%s, destination=%s\n", argv[1], argv[2]); rc = 128; }
        else {
            if (dir) snprintf(d, sizeof d, "%s%s%s", dst, *dst ? "/" : "", base ? base + 1 : s);
            else snprintf(d, sizeof d, "%s", dst);
            if (wk_beyond_link(repo, d) || present(repo, d)) { fputs("fatal: destination exists\n", stderr); rc = 128; }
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

/* The parents a commit gets while a merge is being finished: each MERGE_HEAD. */
struct merged { git_commit *commit[8]; size_t n; git_repository *repo; };
static int add_merged(const git_oid *id, void *payload) {
    struct merged *m = payload;
    if (m->n == 8 || git_commit_lookup(&m->commit[m->n], m->repo, id)) return -1;
    m->n++;
    return 0;
}

static int do_commit(git_repository *repo, git_index *ix, const char *text) {
    git_oid hid, tid, cid;
    git_commit *parent = NULL;
    git_tree *tree = NULL;
    git_signature *au = NULL, *cm = NULL;
    git_config *cfg = NULL;
    git_reference *head = NULL;
    const git_commit *pa[9] = {NULL};
    struct merged other = {{0}, 0, repo};
    int state = git_repository_state(repo), merging = state == GIT_REPOSITORY_STATE_MERGE;
    const char *br = "HEAD";
    char sid[8];
    int has_head = !git_reference_name_to_id(&hid, repo, "HEAD"), rc = 0;
    char *final = NULL;
    if (state != GIT_REPOSITORY_STATE_NONE && !merging)
        return wk_unsupported("commit", "(during a rebase, cherry-pick, revert or bisect)");
    if (wk_hook(repo, "pre-commit", NULL, NULL)) return 1;
    git_index_read(ix, 0); /* the hook may have staged something */
    if (git_index_write_tree(&tid, ix) || git_tree_lookup(&tree, repo, &tid)) rc = wk_fail("cannot write the tree");
    else if (has_head && git_commit_lookup(&parent, repo, &hid)) rc = wk_fail("cannot read HEAD");
    else if (merging && (!has_head || git_repository_mergehead_foreach(repo, add_merged, &other) || !other.n)) rc = wk_fail("cannot read MERGE_HEAD");
    else if (!merging && (has_head ? git_oid_equal(git_commit_tree_id(parent), &tid) : !git_index_entrycount(ix))) { fputs("nothing to commit\n", stdout); rc = 1; }
    else if (git_repository_config_snapshot(&cfg, repo)) rc = wk_fail("cannot read the config");
    else {
        pa[0] = parent;
        for (size_t i = 0; i < other.n; i++) pa[1 + i] = other.commit[i];
        if ((rc = ident(cfg, "AUTHOR", &au)) == 0) rc = ident(cfg, "COMMITTER", &cm);
        if (!rc && !(final = wk_commit_message(repo, text, "message"))) rc = 1;
        if (!rc && git_commit_create(&cid, repo, "HEAD", au, cm, NULL, final, tree, (size_t)has_head + other.n, pa)) rc = wk_fail("cannot create the commit");
        if (!rc && merging && git_repository_state_cleanup(repo)) rc = wk_fail("committed, but cannot clear the merge state");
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
    for (size_t i = 0; i < other.n; i++) git_commit_free(other.commit[i]);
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
