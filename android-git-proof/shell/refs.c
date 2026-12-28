/* Refs, objects and history verbs: branch switch checkout tag show-ref symbolic-ref cat-file ls-tree ls-files log
 * rev-parse, with git 2.43's output and exit codes for the forms here. Other forms go to wk_unsupported. Checkouts
 * refuse entries that escape the work tree or name .git, never write through a symlink, never run a hook. */
#include "wkgit.h"
#include <limits.h>
#include <stdarg.h>
#include <strings.h>
#include <sys/stat.h>

#include "refs_util.h"

/* a name that would leave the work tree or reach .git */
static int bad_name(const char *n) {
    return !*n || SAME(n, ".") || SAME(n, "..") || !strcasecmp(n, ".git") || strpbrk(n, "/\\") != NULL;
}

static int bad_rel(const char *rel) {
    char buf[PATH_MAX];
    snprintf(buf, sizeof buf, "%s", rel);
    for (char *p = strtok(buf, "/"); p; p = strtok(NULL, "/"))
        if (bad_name(p)) return 1;
    return 0;
}

/* 1 when no directory on the way to rel is an existing symbolic link (a write cannot leave the work tree) */
static int leading_clear(const char *work, const char *rel) {
    char p[PATH_MAX];
    if (snprintf(p, sizeof p, "%s/%s", work, rel) >= (int)sizeof p) return 0;
    for (char *s = strchr(p + strlen(work) + 1, '/'); s; s = strchr(s + 1, '/')) {
        struct stat st;
        int link;
        *s = 0, link = !lstat(p, &st) && S_ISLNK(st.st_mode), *s = '/';
        if (link) return 0;
    }
    return 1;
}

/* 1 when a symbolic link entry of the same tree is a leading directory of path */
static int under_tree_link(const git_tree *root, const char *path) {
    char buf[PATH_MAX];
    snprintf(buf, sizeof buf, "%s", path);
    for (char *s = strchr(buf, '/'); s; s = strchr(s + 1, '/')) {
        git_tree_entry *e = NULL;
        int link;
        *s = 0, link = !git_tree_entry_bypath(&e, root, buf) && git_tree_entry_filemode(e) == GIT_FILEMODE_LINK;
        git_tree_entry_free(e);
        if (link) return 1;
    }
    return 0;
}

/* 0 safe, 1 refused, 2 unsupported, 3 library error; path is the directory walked so far */
static int check_tree(git_repository *repo, const git_tree *root, const git_tree *t, const char *work, char *path) {
    size_t base = strlen(path), n = git_tree_entrycount(t);
    for (size_t i = 0; i < n; i++) {
        const git_tree_entry *e = git_tree_entry_byindex(t, i);
        const char *name = git_tree_entry_name(e);
        git_filemode_t mode = git_tree_entry_filemode(e);
        int rc = 0;
        if (bad_name(name)) return err(1, "error: invalid path '%s'\n", name);
        if (base + strlen(name) + 2 > PATH_MAX) return 2;
        if (base) path[base] = '/';
        strcpy(path + (base ? base + 1 : 0), name);
        if (mode == GIT_FILEMODE_COMMIT || under_tree_link(root, path)) rc = 2;
        else if (mode == GIT_FILEMODE_TREE) {
            git_tree *sub = NULL;
            rc = git_tree_lookup(&sub, repo, git_tree_entry_id(e)) ? 3 : check_tree(repo, root, sub, work, path);
            git_tree_free(sub);
        } else if (!leading_clear(work, path)) rc = err(1, "error: '%s' is beyond a symbolic link\n", path);
        path[base] = 0;
        if (rc) return rc;
    }
    return 0;
}

static int guard_tree(git_repository *repo, const git_tree *t, const char *verb) {
    const char *work = git_repository_workdir(repo);
    char path[PATH_MAX] = "";
    int r;
    if (!work) return wk_unsupported(verb, "in a bare repository");
    r = check_tree(repo, t, t, work, path);
    if (r == 2) return wk_unsupported(verb, "tree with a submodule or a path below a symbolic link");
    return r == 3 ? wk_fail("cannot read tree") : r;
}

/* a typed path as a work-tree path: 0 ok, else the exit code */
static int typed_rel(git_repository *repo, const char *typed, char *rel) {
    const char *work = git_repository_workdir(repo);
    if (!work) return wk_unsupported("checkout", "in a bare repository");
    if (wk_repo_path(repo, typed, rel, PATH_MAX)) return err(128, "fatal: %s: '%s' is outside repository\n", typed, typed);
    if (!*rel) return wk_unsupported("checkout", "the whole work tree");
    return bad_rel(rel) || !leading_clear(work, rel) ? nomatch(typed) : 0;
}

/* 0 no entry, 1 exact file, 2 directory prefix */
static int index_match(git_index *idx, const char *rel) {
    size_t pos, n = strlen(rel);
    if (!git_index_find(&pos, idx, rel)) return 1;
    for (size_t i = 0; i < git_index_entrycount(idx); i++) {
        const char *p = git_index_get_byindex(idx, i)->path;
        if (!strncmp(p, rel, n) && p[n] == '/') return 2;
    }
    return 0;
}


static int has_remote_branch(git_repository *repo, const char *name) {
    names_t l;
    int found = 0;
    if (collect(repo, REMOTES, &l)) return 0;
    for (size_t i = 0; i < l.n && !found; i++) {
        const char *rest = strchr(l.v[i] + strlen(REMOTES), '/');
        found = rest && SAME(rest + 1, name);
    }
    names_free(&l);
    return found;
}

/* a new branch at HEAD */
static int new_branch(git_repository *repo, const char *name) {
    int valid = 0, rc = 0;
    git_oid head;
    git_commit *c = NULL;
    git_reference *ref = NULL;
    if (git_branch_name_is_valid(&valid, name) || !valid) return err(128, "fatal: '%s' is not a valid branch name\n", name);
    if (git_reference_name_to_id(&head, repo, "HEAD") || git_commit_lookup(&c, repo, &head))
        return err(128, "fatal: not a valid object name: 'HEAD'\n");
    if (git_branch_create(&ref, repo, name, c, 0)) rc = wk_fail("cannot create branch");
    git_reference_free(ref);
    git_commit_free(c);
    return rc;
}

/* git's "X\tpath" lines: differences between the new HEAD tree and the work tree, staged or not */
static void show_changes(git_repository *repo, git_tree *t) {
    git_diff *d = NULL;
    if (git_diff_tree_to_workdir_with_index(&d, repo, t, NULL)) return;
    for (size_t i = 0; i < git_diff_num_deltas(d); i++) {
        const git_diff_delta *dl = git_diff_get_delta(d, i);
        char k = dl->status == GIT_DELTA_ADDED ? 'A' : dl->status == GIT_DELTA_DELETED ? 'D' : dl->status == GIT_DELTA_MODIFIED ? 'M' : 0;
        if (k) printf("%c\t%s\n", k, dl->new_file.path);
    }
    git_diff_free(d);
}

/* move the work tree and index to commit, then point HEAD at refname */
static int switch_to(git_repository *repo, const git_oid *commit_id, const char *refname) {
    git_commit *c = NULL;
    git_tree *t = NULL;
    git_object *tobj = NULL;
    git_checkout_options o;
    int rc = 0, e;
    git_oid before = {{0}};
    char was[GIT_OID_SHA1_HEXSIZE + 1], now[GIT_OID_SHA1_HEXSIZE + 1];
    (void)git_reference_name_to_id(&before, repo, "HEAD");
    if (git_commit_lookup(&c, repo, commit_id) || git_commit_tree(&t, c)) rc = wk_fail("cannot read commit");
    else if ((rc = guard_tree(repo, t, "checkout")) == 0 && git_object_lookup(&tobj, repo, git_tree_id(t), GIT_OBJECT_TREE))
        rc = wk_fail("cannot read tree");
    if (!rc) {
        git_checkout_options_init(&o, GIT_CHECKOUT_OPTIONS_VERSION);
        o.checkout_strategy = GIT_CHECKOUT_SAFE;
        e = git_checkout_tree(repo, tobj, &o);
        if (e == GIT_ECONFLICT) rc = err(1, "error: Your local changes would be overwritten by checkout\nAborting\n");
        else if (e) rc = wk_fail("checkout failed");
        else if (git_repository_set_head(repo, refname)) rc = wk_fail("cannot update HEAD");
        else {
            show_changes(repo, t);
            git_oid_tostr(was, sizeof was, &before);
            git_oid_tostr(now, sizeof now, commit_id);
            const char *args[] = {was, now, "1", NULL};
            if (wk_hook(repo, "post-checkout", args, NULL)) rc = 1;
        }
    }
    git_object_free(tobj), git_tree_free(t), git_commit_free(c);
    return rc;
}

/* branch -d NAME: only a branch whose tip HEAD contains */
static int delete_branch(git_repository *repo, const char *name) {
    char full[PATH_MAX];
    git_reference *ref = NULL;
    git_oid head, tip;
    int rc = 0;
    snprintf(full, sizeof full, HEADS "%s", name);
    if (git_reference_lookup(&ref, repo, full) || !git_reference_target(ref)) {
        git_reference_free(ref);
        return err(1, "error: branch '%s' not found.\n", name);
    }
    tip = *git_reference_target(ref);
    if (git_branch_is_head(ref)) rc = err(1, "error: cannot delete branch '%s' used by worktree\n", name);
    else if (git_reference_name_to_id(&head, repo, "HEAD") || (git_oid_cmp(&head, &tip) && !git_graph_descendant_of(repo, &head, &tip)))
        rc = err(1, "error: The branch '%s' is not fully merged.\n", name);
    else {
        printf("Deleted branch %s (was ", name), out_oid(&tip, 1), puts(").");
        if (git_branch_delete(ref)) rc = wk_fail("cannot delete branch");
    }
    git_reference_free(ref);
    return rc;
}

int cmd_branch(int argc, char **argv) {
    git_repository *repo = wk_repo();
    git_reference *h = NULL;
    names_t l = {0};
    char cur[PATH_MAX] = "";
    int rc = 0;
    if (!repo) return 128;
    if (argc == 3 && SAME(argv[1], "-d")) rc = delete_branch(repo, argv[2]);
    else if (argc == 2 && argv[1][0] != '-') rc = new_branch(repo, argv[1]);
    else if (argc == 1 || (argc == 2 && SAME(argv[1], "--list"))) {
        if (git_repository_head_detached(repo)) rc = UNSUP("detached HEAD listing");
        else if (!git_repository_head_unborn(repo) && !git_reference_lookup(&h, repo, "HEAD"))
            snprintf(cur, sizeof cur, "%s", git_reference_symbolic_target(h));
        if (!rc && collect(repo, HEADS, &l)) rc = wk_fail("cannot list branches");
        for (size_t i = 0; !rc && i < l.n; i++) printf("%s%s\n", SAME(l.v[i], cur) ? "* " : "  ", l.v[i] + strlen(HEADS));
        names_free(&l);
    } else if (argc == 2 && SAME(argv[1], "-r")) {
        if (collect(repo, "refs/remotes/", &l)) rc = wk_fail("cannot list branches");
        for (size_t i = 0; !rc && i < l.n; i++) {
            git_reference *r = NULL;
            const char *target = !git_reference_lookup(&r, repo, l.v[i]) ? git_reference_symbolic_target(r) : NULL;
            if (target) printf("  %s -> %s\n", l.v[i] + strlen("refs/remotes/"), target + strlen("refs/remotes/"));
            else printf("  %s\n", l.v[i] + strlen("refs/remotes/"));
            git_reference_free(r);
        }
        names_free(&l);
    } else rc = UNSUP(argc > 1 ? argv[1] : NULL);
    git_reference_free(h);
    git_repository_free(repo);
    return rc;
}

int cmd_switch(int argc, char **argv) {
    git_repository *repo;
    git_oid oid;
    char full[PATH_MAX];
    const char *name = argc == 2 && argv[1][0] != '-' ? argv[1] : argc == 3 && SAME(argv[1], "-c") && argv[2][0] != '-' ? argv[2] : NULL;
    int rc = 0;
    if (!name) return UNSUP(argc > 1 ? argv[1] : NULL);
    if (!(repo = wk_repo())) return 128;
    snprintf(full, sizeof full, HEADS "%s", name);
    if (argc == 3) rc = new_branch(repo, name);
    if (!rc && git_reference_name_to_id(&oid, repo, full))
        rc = has_remote_branch(repo, name) ? UNSUP("remote branch DWIM") : err(128, "fatal: invalid reference: %s\n", name);
    else if (!rc) rc = switch_to(repo, &oid, full);
    git_repository_free(repo);
    return rc;
}


/* checkout -- PATH (from the index) or checkout TREE -- PATH: literal paths, forced, as git restores files */
static int restore_paths(const char *spec, int n, char **paths) {
    git_repository *repo = wk_repo();
    git_tree *t = NULL;
    git_object *tobj = NULL;
    git_index *idx = NULL;
    git_checkout_options o;
    char **rel = calloc((size_t)n, sizeof *rel);
    int rc = 0;
    if (!repo) return 128;
    if (!rel) rc = wk_fail("out of memory");
    else if (spec && !(t = tree_of(repo, spec))) rc = err(128, "fatal: Not a valid object name %s\n", spec);
    else if (spec) rc = guard_tree(repo, t, "checkout") ? : (git_object_lookup(&tobj, repo, git_tree_id(t), GIT_OBJECT_TREE) ? wk_fail("cannot read tree") : 0);
    else if (git_repository_index(&idx, repo)) rc = wk_fail("cannot read the index");
    for (int i = 0; !rc && i < n; i++) {
        git_tree_entry *e = NULL;
        rel[i] = malloc(PATH_MAX);
        if (!rel[i]) rc = wk_fail("out of memory");
        else if ((rc = typed_rel(repo, paths[i], rel[i]))) ;
        else if (t && git_tree_entry_bypath(&e, t, rel[i])) rc = nomatch(paths[i]);
        else if (t && git_tree_entry_filemode(e) == GIT_FILEMODE_TREE) rc = wk_unsupported("checkout", "a directory path");
        else if (!t && !index_match(idx, rel[i])) rc = nomatch(paths[i]);
        else if (!t && index_match(idx, rel[i]) == 2) rc = wk_unsupported("checkout", "a directory path");
        git_tree_entry_free(e);
    }
    if (!rc) {
        git_checkout_options_init(&o, GIT_CHECKOUT_OPTIONS_VERSION);
        o.checkout_strategy = GIT_CHECKOUT_FORCE | GIT_CHECKOUT_DISABLE_PATHSPEC_MATCH;
        o.paths.strings = rel, o.paths.count = (size_t)n;
        if (t ? git_checkout_tree(repo, tobj, &o) : git_checkout_index(repo, NULL, &o)) rc = wk_fail("unable to restore paths");
        else {
            git_oid head = {{0}};
            char now[GIT_OID_SHA1_HEXSIZE + 1];
            (void)git_reference_name_to_id(&head, repo, "HEAD");
            git_oid_tostr(now, sizeof now, &head);
            const char *args[] = {now, now, "0", NULL};
            if (wk_hook(repo, "post-checkout", args, NULL)) rc = 1;
        }
    }
    for (int i = 0; rel && i < n; i++) free(rel[i]);
    free(rel), git_object_free(tobj), git_tree_free(t), git_index_free(idx), git_repository_free(repo);
    return rc;
}

int cmd_checkout(int argc, char **argv) {
    git_repository *repo;
    git_oid oid;
    char full[PATH_MAX];
    int rc;
    if (argc == 2 && argv[1][0] != '-') {
        if (!(repo = wk_repo())) return 128;
        snprintf(full, sizeof full, HEADS "%s", argv[1]);
        rc = git_reference_name_to_id(&oid, repo, full) ? UNSUP("not a local branch") : switch_to(repo, &oid, full);
        git_repository_free(repo);
        return rc;
    }
    if (argc == 3 && SAME(argv[1], "-b") && argv[2][0] != '-') {
        if (!(repo = wk_repo())) return 128;
        rc = new_branch(repo, argv[2]);
        git_repository_free(repo);
        return rc ? rc : cmd_switch(2, (char *[]){argv[0], argv[2]});
    }
    if (argc >= 3 && SAME(argv[1], "--")) return restore_paths(NULL, argc - 2, argv + 2);
    if (argc >= 4 && argv[1][0] != '-' && SAME(argv[2], "--")) return restore_paths(argv[1], argc - 3, argv + 3);
    return UNSUP(argc > 1 ? argv[1] : NULL);
}

/* the tagger from GIT_COMMITTER_*; -2 for a date form not supported here */
static int tagger(git_repository *repo, git_signature **sig) {
    const char *name = getenv("GIT_COMMITTER_NAME"), *mail = getenv("GIT_COMMITTER_EMAIL"), *date = getenv("GIT_COMMITTER_DATE");
    long long when;
    char sign;
    int hh, mm;
    if (!name || !mail) return git_signature_default(sig, repo);
    if (!date) return git_signature_now(sig, name, mail);
    if (sscanf(date, "%lld %c%2d%2d", &when, &sign, &hh, &mm) != 4 || (sign != '+' && sign != '-')) return -2;
    return git_signature_new(sig, name, mail, (git_time_t)when, (hh * 60 + mm) * (sign == '-' ? -1 : 1));
}

/* git's cleanup of a one-line message: trailing blanks removed, one newline added */
static int tidy(const char *m, char *out, size_t size) {
    size_t n = strlen(m);
    if (strchr(m, '\n') || !n) return -1;
    while (n && (m[n - 1] == ' ' || m[n - 1] == '\t')) n--;
    if (!n || n + 2 > size) return -1;
    memcpy(out, m, n), out[n] = '\n', out[n + 1] = 0;
    return 0;
}

int cmd_tag(int argc, char **argv) {
    int list = 0, annotate = 0, rc = 0;
    const char *msg = NULL, *name = NULL;
    char full[PATH_MAX], text[PATH_MAX];
    git_repository *repo;
    git_object *obj = NULL;
    git_signature *sig = NULL;
    git_reference *ref = NULL;
    git_oid oid;
    names_t l = {0};
    for (int i = 1; i < argc; i++) {
        if (SAME(argv[i], "-l") || SAME(argv[i], "--list")) list = 1;
        else if (SAME(argv[i], "-a")) annotate = 1;
        else if (SAME(argv[i], "-m") && i + 1 < argc) msg = argv[++i], annotate = 1;
        else if (argv[i][0] == '-' || name) return UNSUP(argv[i]);
        else name = argv[i];
    }
    if (!(repo = wk_repo())) return 128;
    if (list || !name) {
        if (name || annotate) rc = UNSUP("--list with arguments");
        else if (collect(repo, TAGS, &l)) rc = wk_fail("cannot list tags");
        for (size_t i = 0; !rc && i < l.n; i++) printf("%s\n", l.v[i] + strlen(TAGS));
        names_free(&l);
    } else if (annotate && !msg) rc = UNSUP("tag without -m (needs an editor)");
    else if (snprintf(full, sizeof full, TAGS "%s", name), !git_reference_is_valid_name(full))
        rc = err(128, "fatal: '%s' is not a valid tag name.\n", name);
    else if (!git_reference_name_to_id(&oid, repo, full)) rc = err(128, "fatal: tag '%s' already exists\n", name);
    else if (git_revparse_single(&obj, repo, "HEAD")) rc = err(128, "fatal: Failed to resolve 'HEAD' as a valid ref.\n");
    else if (!annotate) rc = git_reference_create(&ref, repo, full, git_object_id(obj), 0, NULL) ? wk_fail("cannot create tag") : 0;
    else if (tidy(msg, text, sizeof text)) rc = UNSUP("tag message needs cleanup");
    else if ((rc = tagger(repo, &sig))) rc = rc == -2 ? UNSUP("GIT_COMMITTER_DATE format") : wk_fail("no tagger identity");
    else if (git_tag_create(&oid, repo, name, obj, sig, text, 0)) rc = wk_fail("cannot create tag");
    git_reference_free(ref), git_signature_free(sig), git_object_free(obj), git_repository_free(repo);
    return rc;
}

