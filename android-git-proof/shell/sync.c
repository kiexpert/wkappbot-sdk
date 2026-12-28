/* merge, stash, clone, fetch, push, ls-remote on libgit2. Identities and dates follow git's GIT_* variables, so commit
 * ids match. Push never forces, and a GitHub push is refused before any network use. No hook runs; no credential read. */
#include "wkgit.h"
#include <sys/stat.h>
#include <ctype.h>
#include <time.h>

#define TRY(call, text) do { if (call) { rc = wk_fail(text); goto out; } } while (0)

static int parse_when(const char *s, git_time_t *when, int *offset) {  /* "1700000000 +0000" */
    long long t; int z;
    if (sscanf(s, "%lld %d", &t, &z) != 2) return -1;
    *when = (git_time_t)t; *offset = (z / 100) * 60 + z % 100;
    return 0;
}

/* role is AUTHOR or COMMITTER: GIT_<role>_NAME/_EMAIL/_DATE first, then user.name and user.email from config. */
static git_signature *ident(git_repository *repo, const char *role) {
    char var[64];
    const char *name, *mail, *date;
    git_signature *def = NULL, *sig = NULL;
    git_time_t when = time(NULL);
    int offset = 0;
    snprintf(var, sizeof var, "GIT_%s_NAME", role); name = getenv(var);
    snprintf(var, sizeof var, "GIT_%s_EMAIL", role); mail = getenv(var);
    snprintf(var, sizeof var, "GIT_%s_DATE", role); date = getenv(var);
    if ((!name || !mail) && git_signature_default(&def, repo)) { wk_fail("no user identity configured"); return NULL; }
    if (!name) name = def->name;
    if (!mail) mail = def->email;
    if (date && parse_when(date, &when, &offset)) fprintf(stderr, "fatal: unsupported GIT_%s_DATE: %s\n", role, date);
    else if (git_signature_new(&sig, name, mail, when, offset)) wk_fail("bad identity");
    git_signature_free(def);
    return sig;
}

/* Writes a commit and moves `ref` to it when `ref` is not NULL. */
static int commit_as(git_repository *repo, const char *ref, const git_oid *tree_id, const git_commit **parents, size_t np, const char *msg, git_oid *out) {
    git_tree *tree = NULL;
    git_signature *au = NULL, *cm = NULL;
    int rc = -1;
    if (git_tree_lookup(&tree, repo, tree_id)) goto out;
    if (!(au = ident(repo, "AUTHOR")) || !(cm = ident(repo, "COMMITTER"))) goto out;
    rc = git_commit_create(out, repo, ref, au, cm, NULL, msg, tree, np, parents);
out:
    git_tree_free(tree); git_signature_free(au); git_signature_free(cm);
    return rc;
}

static git_commit *head_commit(git_repository *repo) {
    git_reference *head = NULL; git_commit *c = NULL;
    if (!git_repository_head(&head, repo)) git_commit_lookup(&c, repo, git_reference_target(head));
    git_reference_free(head); return c;
}

static int merge_ff(git_repository *repo, const git_annotated_commit *theirs, const char *src) {
    git_object *obj = NULL; git_reference *head = NULL, *moved = NULL; char msg[512]; int rc = 0;
    git_checkout_options co; git_checkout_options_init(&co, GIT_CHECKOUT_OPTIONS_VERSION);
    const git_oid *id = git_annotated_commit_id(theirs);
    co.checkout_strategy = GIT_CHECKOUT_SAFE; snprintf(msg, sizeof msg, "merge %s: Fast-forward", src);
    TRY(git_object_lookup(&obj, repo, id, GIT_OBJECT_COMMIT), "bad merge target");
    TRY(git_checkout_tree(repo, obj, &co), "cannot update the work tree");
    TRY(git_repository_head(&head, repo) || git_reference_set_target(&moved, head, id, msg), "cannot move HEAD");
    const char *squash[] = {"0", NULL};
    (void)wk_hook(repo, "post-merge", squash, NULL);
out:
    git_object_free(obj); git_reference_free(head); git_reference_free(moved);
    return rc;
}

static int merge_normal(git_repository *repo, const git_annotated_commit **heads, const char *src, const char *msg) {
    git_merge_options mo; git_merge_options_init(&mo, GIT_MERGE_OPTIONS_VERSION);
    git_checkout_options co; git_checkout_options_init(&co, GIT_CHECKOUT_OPTIONS_VERSION);
    git_index *idx = NULL; git_commit *ours = NULL, *theirs = NULL;
    const git_commit *parents[2];
    git_oid tree_id, commit_id; char text[512], *final = NULL; int rc = 0;
    co.checkout_strategy = GIT_CHECKOUT_SAFE | GIT_CHECKOUT_ALLOW_CONFLICTS;
    co.our_label = "HEAD"; co.their_label = src;
    TRY(git_merge(repo, heads, 1, &mo, &co), "merge failed");
    TRY(git_repository_index(&idx, repo), "cannot read the index");
    if (git_index_has_conflicts(idx)) { puts("Automatic merge failed; fix conflicts and then commit the result."); rc = 1; goto out; }
    TRY(git_index_write_tree(&tree_id, idx) || git_index_write(idx), "cannot write the merge tree");
    ours = head_commit(repo);
    TRY(!ours || git_commit_lookup(&theirs, repo, git_annotated_commit_id(heads[0])), "bad merge target");
    parents[0] = ours; parents[1] = theirs;
    if (msg) snprintf(text, sizeof text, "%s\n", msg);
    else snprintf(text, sizeof text, "Merge branch '%s'\n", src);
    if (wk_hook(repo, "pre-merge-commit", NULL, NULL) || !(final = wk_commit_message(repo, text, "merge"))) { rc = 1; goto out; }
    TRY(commit_as(repo, "HEAD", &tree_id, parents, 2, final, &commit_id), "cannot create the merge commit");
    TRY(git_repository_state_cleanup(repo), "cannot clear the merge state");
    const char *squash[] = {"0", NULL};
    (void)wk_hook(repo, "post-merge", squash, NULL);
out:
    git_commit_free(ours); git_commit_free(theirs); git_index_free(idx); free(final);
    return rc;
}

/* Like `reset --merge`: only the paths the merge changed in the index go back to HEAD. An edit to any other file stays. */
static int merge_abort(git_repository *repo) {
    git_object *commit = NULL; git_tree *tree = NULL; git_index *index = NULL; git_diff *diff = NULL;
    char **paths = NULL; size_t count = 0, kept = 0;
    int rc = 0;
    if (git_repository_state(repo) != GIT_REPOSITORY_STATE_MERGE) { fputs("fatal: There is no merge to abort (MERGE_HEAD missing).\n", stderr); return 128; }
    TRY(git_revparse_single(&commit, repo, "HEAD") || git_commit_tree(&tree, (git_commit *)commit), "no HEAD");
    TRY(git_repository_index(&index, repo) || git_diff_tree_to_index(&diff, repo, tree, index, NULL), "cannot read the index");
    paths = calloc(git_diff_num_deltas(diff) + 1, sizeof *paths);
    TRY(!paths, "out of memory");
    /* first look at every path the merge changed cleanly: an edit made since must not be overwritten */
    for (size_t i = 0; i < git_diff_num_deltas(diff); i++) {
        const git_diff_delta *d = git_diff_get_delta(diff, i);
        const char *path = d->new_file.path;
        if (d->status == GIT_DELTA_CONFLICTED) continue;
        char full[4096];
        struct stat st;
        unsigned flags = 0;
        size_t at;
        snprintf(full, sizeof full, "%s%s", git_repository_workdir(repo), path);
        int dirty = wk_beyond_link(repo, path);
        if (git_index_find(&at, index, path)) dirty |= !lstat(full, &st); /* deleted by the merge: nothing may be there */
        else dirty |= git_status_file(&flags, repo, path) || (flags & (GIT_STATUS_WT_MODIFIED | GIT_STATUS_WT_DELETED | GIT_STATUS_WT_TYPECHANGE)) != 0;
        if (dirty) {
            fprintf(stderr, "error: Entry '%s' not uptodate. Cannot merge.\n", path);
            rc = 128;
            goto out;
        }
    }
    for (size_t i = 0; i < git_diff_num_deltas(diff); i++) {
        const char *path = git_diff_get_delta(diff, i)->new_file.path;
        git_tree_entry *entry = NULL;
        if (!git_tree_entry_bypath(&entry, tree, path)) { paths[kept++] = (char *)path; git_tree_entry_free(entry); }
        else { /* added by the merge: HEAD has no such file */
            char full[4096];
            snprintf(full, sizeof full, "%s%s", git_repository_workdir(repo), path);
            remove(full);
        }
        count++;
    }
    if (kept) {
        git_checkout_options co;
        git_checkout_options_init(&co, GIT_CHECKOUT_OPTIONS_VERSION);
        co.checkout_strategy = GIT_CHECKOUT_FORCE | GIT_CHECKOUT_DISABLE_PATHSPEC_MATCH | GIT_CHECKOUT_DONT_UPDATE_INDEX;
        co.paths.strings = paths; co.paths.count = kept;
        TRY(git_checkout_tree(repo, commit, &co), "cannot restore the files");
    }
    TRY((count && git_index_read_tree(index, tree)) || git_index_write(index) || git_repository_state_cleanup(repo), "cannot reset the index");
out:
    free(paths); git_diff_free(diff); git_index_free(index); git_tree_free(tree); git_object_free(commit);
    return rc;
}

static int do_merge(git_repository *repo, const char *src, int ff_only, const char *msg) {
    git_annotated_commit *theirs = NULL;
    const git_annotated_commit *heads[1];
    git_merge_analysis_t an = 0;
    git_merge_preference_t pref = GIT_MERGE_PREFERENCE_NONE;
    int rc = 0;
    if (git_annotated_commit_from_revspec(&theirs, repo, src)) { fprintf(stderr, "merge: %s - not something we can merge\n", src); rc = 1; goto out; }
    heads[0] = theirs;
    TRY(git_merge_analysis(&an, &pref, repo, heads, 1), "merge analysis failed");
    if (an & GIT_MERGE_ANALYSIS_UP_TO_DATE) puts("Already up to date.");
    else if (an & GIT_MERGE_ANALYSIS_FASTFORWARD) rc = merge_ff(repo, theirs, src);
    else if (ff_only) { fputs("fatal: Not possible to fast-forward, aborting.\n", stderr); rc = 128; }
    else rc = merge_normal(repo, heads, src, msg);
out:
    git_annotated_commit_free(theirs);
    return rc;
}

int cmd_merge(int argc, char **argv) {
    int ff_only = 0, abort_only = 0, rc;
    const char *msg = NULL, *src = NULL;
    git_repository *repo;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--ff-only")) ff_only = 1;
        else if (!strcmp(argv[i], "--abort")) abort_only = 1;
        else if (!strcmp(argv[i], "-m") && i + 1 < argc) msg = argv[++i];
        else if (argv[i][0] == '-' || src) return wk_unsupported(argv[0], argv[i]);
        else src = argv[i];
    }
    if (!abort_only && !src) return wk_unsupported(argv[0], "(no commit given)");
    if (!(repo = wk_repo())) return 128;
    rc = abort_only ? merge_abort(repo) : do_merge(repo, src, ff_only, msg);
    git_repository_free(repo);
    return rc;
}

/* stash: a WIP commit on an index commit, refs/stash and its reflog, written as git writes them. */
/* 1 when tracked files differ from HEAD (index or work tree), 0 when clean, -1 on error. */
static int worktree_dirty(git_repository *repo) {
    git_status_list *list = NULL; int dirty = 0;
    git_status_options so; git_status_options_init(&so, GIT_STATUS_OPTIONS_VERSION); so.show = GIT_STATUS_SHOW_INDEX_AND_WORKDIR;
    if (git_status_list_new(&list, repo, &so)) return -1;
    for (size_t i = 0; i < git_status_list_entrycount(list); i++)
        if (git_status_byindex(list, i)->status & ~(GIT_STATUS_WT_NEW | GIT_STATUS_IGNORED)) dirty = 1;
    git_status_list_free(list); return dirty;
}

/* Points refs/stash at `w`. libgit2 appends a reflog line of its own for each ref write: that line is dropped, then
 * `msg` (when given) is appended with git's identity and time. */
static int stash_set(git_repository *repo, const git_oid *w, const char *msg) {
    git_reflog *log = NULL; git_signature *cm = NULL; git_reference *ref = NULL;
    size_t before = 0; int rc = -1;
    if (!git_reflog_read(&log, repo, "refs/stash")) before = git_reflog_entrycount(log);
    if (git_reference_create(&ref, repo, "refs/stash", w, 1, msg)) goto out;
    git_reflog_free(log); log = NULL;
    if (git_reflog_read(&log, repo, "refs/stash")) goto out;
    if (git_reflog_entrycount(log) > before) git_reflog_drop(log, 0, 1);
    if (msg && (!(cm = ident(repo, "COMMITTER")) || git_reflog_append(log, w, cm, msg))) goto out;
    if (git_reflog_write(log)) goto out;
    rc = 0;
out:
    git_reflog_free(log); git_reference_free(ref); git_signature_free(cm);
    return rc;
}

static int stash_push(git_repository *repo, const char *msg) {
    git_reference *head = NULL; git_commit *hc = NULL, *ic = NULL; git_tree *ht = NULL; git_index *idx = NULL; git_object *obj = NULL;
    git_oid i_tree, w_tree, i_id, w_id;
    const git_commit *ps[2];
    const char *branch, *summary;
    char sha[8], text[512]; int rc = 0;
    TRY(git_repository_head(&head, repo), "no HEAD");
    if (!git_reference_is_branch(head)) { rc = wk_unsupported("stash", "(detached HEAD)"); goto out; }
    branch = git_reference_shorthand(head);
    TRY(git_commit_lookup(&hc, repo, git_reference_target(head)) || git_tree_lookup(&ht, repo, git_commit_tree_id(hc)), "no HEAD commit");
    summary = git_commit_summary(hc);
    git_oid_tostr(sha, sizeof sha, git_commit_id(hc));
    TRY(git_repository_index(&idx, repo) || git_index_write_tree(&i_tree, idx) || git_index_update_all(idx, NULL, NULL, NULL)
        || git_index_write_tree(&w_tree, idx), "cannot read the work tree");
    if (git_oid_equal(&i_tree, git_tree_id(ht)) && git_oid_equal(&w_tree, git_tree_id(ht))) { puts("No local changes to save"); goto out; }
    snprintf(text, sizeof text, "index on %s: %s %s\n", branch, sha, summary);
    ps[0] = hc;
    TRY(commit_as(repo, NULL, &i_tree, ps, 1, text, &i_id) || git_commit_lookup(&ic, repo, &i_id), "cannot record the index");
    if (msg) snprintf(text, sizeof text, "On %s: %s", branch, msg);
    else snprintf(text, sizeof text, "WIP on %s: %s %s", branch, sha, summary);
    ps[0] = hc; ps[1] = ic;
    TRY(commit_as(repo, NULL, &w_tree, ps, 2, text, &w_id), "cannot record the stash");
    TRY(stash_set(repo, &w_id, text) || git_object_lookup(&obj, repo, git_commit_id(hc), GIT_OBJECT_COMMIT)
        || git_reset(repo, obj, GIT_RESET_HARD, NULL), "cannot save the stash");
    printf("Saved working directory and index state %s\n", text);
out:
    git_object_free(obj); git_index_free(idx); git_tree_free(ht); git_commit_free(ic); git_commit_free(hc);
    git_reference_free(head);
    return rc;
}

/* Drops the newest stash: refs/stash moves to the next one, or is deleted when none is left. */
static int stash_drop(git_repository *repo) {
    git_reflog *log = NULL; git_reference *ref = NULL; git_oid next;
    size_t left;
    int rc = -1;
    if (git_reflog_read(&log, repo, "refs/stash") || git_reflog_drop(log, 0, 1) || git_reflog_write(log)) goto out;
    left = git_reflog_entrycount(log);
    if (left) next = *git_reflog_entry_id_new(git_reflog_entry_byindex(log, 0));
    git_reflog_free(log); log = NULL;
    if (left) rc = stash_set(repo, &next, NULL);
    else if (!git_reference_lookup(&ref, repo, "refs/stash") && !git_reference_delete(ref)) rc = 0;
out:
    git_reflog_free(log); git_reference_free(ref);
    return rc;
}

/* Files the stash added to the index (not in HEAD) come back staged, as git does; the rest stays unstaged. */
static int restore_added(git_repository *repo, git_commit *wip, git_commit *head_c) {
    git_commit *ic = NULL; git_tree *ht = NULL, *it = NULL; git_diff *d = NULL; git_index *idx = NULL;
    int rc = -1;
    if (git_commit_parent(&ic, wip, 1) || git_commit_tree(&it, ic) || git_commit_tree(&ht, head_c)) goto out;
    if (git_diff_tree_to_tree(&d, repo, ht, it, NULL) || git_repository_index(&idx, repo)) goto out;
    for (size_t i = 0; i < git_diff_num_deltas(d); i++) {
        const git_diff_delta *dl = git_diff_get_delta(d, i);
        if (dl->status == GIT_DELTA_ADDED && git_index_add_bypath(idx, dl->new_file.path)) goto out;
    }
    if (git_index_write(idx)) goto out;
    rc = 0;
out:
    git_diff_free(d); git_index_free(idx); git_tree_free(ht); git_tree_free(it); git_commit_free(ic);
    return rc;
}

/* Applies the newest stash to the work tree (index untouched), then drops it. Supported only when HEAD is unchanged
 * since the stash and tracked files are clean; anything else is refused rather than merged. */
/* 1 when applying the stash would put a file where something not tracked by HEAD already is. */
static int in_the_way(git_repository *repo, git_commit *wip, git_commit *head_c) {
    git_commit *ic = NULL; git_tree *ht = NULL, *trees[2] = {NULL, NULL}; int found = -1;
    if (git_commit_parent(&ic, wip, 1) || git_commit_tree(&ht, head_c) || git_commit_tree(&trees[0], wip) || git_commit_tree(&trees[1], ic)) goto out;
    found = 0;
    for (int t = 0; !found && t < 2; t++) {
        git_diff *d = NULL;
        if (git_diff_tree_to_tree(&d, repo, ht, trees[t], NULL)) { found = -1; break; }
        for (size_t i = 0; !found && i < git_diff_num_deltas(d); i++) {
            const git_diff_delta *dl = git_diff_get_delta(d, i);
            char full[4096];
            struct stat st;
            snprintf(full, sizeof full, "%s%s", git_repository_workdir(repo), dl->new_file.path);
            if (wk_beyond_link(repo, dl->new_file.path) || (dl->status == GIT_DELTA_ADDED && !lstat(full, &st))) {
                fprintf(stderr, "error: %s already exists, no checkout\n", dl->new_file.path);
                found = 1;
            }
        }
        git_diff_free(d);
    }
out:
    git_tree_free(ht); git_tree_free(trees[0]); git_tree_free(trees[1]); git_commit_free(ic);
    return found;
}

static int stash_pop(git_repository *repo) {
    git_oid w; int rc = 0;
    git_commit *wip = NULL, *head_c = NULL; git_object *obj = NULL;
    git_checkout_options co; git_checkout_options_init(&co, GIT_CHECKOUT_OPTIONS_VERSION);
    if (git_reference_name_to_id(&w, repo, "refs/stash")) { fputs("No stash entries found.\n", stderr); return 1; }
    TRY(git_commit_lookup(&wip, repo, &w), "bad stash");
    head_c = head_commit(repo);
    if (!head_c || git_commit_parentcount(wip) != 2) { rc = wk_fail("bad stash"); goto out; }
    if (!git_oid_equal(git_commit_parent_id(wip, 0), git_commit_id(head_c))) { rc = wk_unsupported("stash pop", "(HEAD moved since the stash was made)"); goto out; }
    if (worktree_dirty(repo)) { fputs("error: local changes would be overwritten by stash pop\n", stderr); rc = 1; goto out; }
    if (in_the_way(repo, wip, head_c)) { fputs("error: could not restore the stash; nothing was changed\n", stderr); rc = 1; goto out; }
    TRY(git_object_lookup(&obj, repo, &w, GIT_OBJECT_COMMIT), "bad stash");
    co.checkout_strategy = GIT_CHECKOUT_FORCE | GIT_CHECKOUT_DONT_UPDATE_INDEX;
    TRY(git_checkout_tree(repo, obj, &co) || restore_added(repo, wip, head_c) || stash_drop(repo), "cannot apply the stash");
out:
    git_object_free(obj); git_commit_free(head_c); git_commit_free(wip);
    return rc;
}

int cmd_stash(int argc, char **argv) {
    const char *msg = NULL; git_repository *repo; git_reflog *log = NULL;
    int rc = 0, first = (argc > 1 && !strcmp(argv[1], "push")) ? 2 : 1;
    if (!(repo = wk_repo())) return 128;
    if (argc == 2 && !strcmp(argv[1], "pop")) rc = stash_pop(repo);
    else if (argc == 2 && !strcmp(argv[1], "list")) {
        if (!git_reflog_read(&log, repo, "refs/stash"))
            for (size_t i = 0; i < git_reflog_entrycount(log); i++)
                printf("stash@{%zu}: %s\n", i, git_reflog_entry_message(git_reflog_entry_byindex(log, i)));
    } else {
        for (int i = first; i < argc; i++) {
            if (!strcmp(argv[i], "-m") && i + 1 < argc) msg = argv[++i];
            else { git_repository_free(repo); return wk_unsupported(argv[0], argv[i]); }
        }
        rc = stash_push(repo, msg);
    }
    git_reflog_free(log); git_repository_free(repo);
    return rc;
}

/* github.com and subdomains, any spelling: https, ssh, git@ scp form, user@, port, case, trailing dot. */
static int is_github(const char *url) {
    const char *p = strstr(url, "://"), *slash, *at; char host[256]; size_t n, len;
    p = p ? p + 3 : url;
    at = strchr(p, '@'); slash = strchr(p, '/');
    if (at && (!slash || at < slash)) p = at + 1;
    n = strcspn(p, ":/");
    if (n == 0 || n >= sizeof host) return 0;
    for (len = 0; len < n; len++) host[len] = (char)tolower((unsigned char)p[len]);
    if (host[len - 1] == '.') len--;
    host[len] = '\0';
    return !strcmp(host, "github.com") || (len > 11 && !strcmp(host + len - 11, ".github.com"));
}

/* A configured remote name when there is a repository; otherwise the argument as a URL. */
static int open_remote(git_repository *repo, const char *name, git_remote **out) {  /* configured name, else a URL */
    if (!repo) return git_remote_create_detached(out, name);
    return git_remote_lookup(out, repo, name) ? git_remote_create_anonymous(out, repo, name) : 0;
}

/* clone <url> <dir>: the target directory is required here; without it git would guess a name, which is refused. */
int cmd_clone(int argc, char **argv) {
    git_repository *repo = NULL;
    git_clone_options opts; git_clone_options_init(&opts, GIT_CLONE_OPTIONS_VERSION);
    int rc = 0;
    if (argc != 3 || argv[1][0] == '-' || argv[2][0] == '-') return wk_unsupported(argv[0], "(needs exactly: URL DIR)");
    opts.checkout_opts.checkout_strategy = GIT_CHECKOUT_SAFE;
    if (git_clone(&repo, argv[1], argv[2], &opts)) return wk_fail("clone failed");
    git_oid head;
    char now[GIT_OID_SHA1_HEXSIZE + 1];
    if (!git_reference_name_to_id(&head, repo, "HEAD")) { /* runs only a hook of the user's own core.hooksPath */
        git_oid_tostr(now, sizeof now, &head);
        const char *args[] = {"0000000000000000000000000000000000000000", now, "1", NULL};
        rc = wk_hook(repo, "post-checkout", args, NULL) != 0;
    }
    git_repository_free(repo);
    return rc;
}

int cmd_fetch(int argc, char **argv) {
    const char *name = argc > 1 ? argv[1] : "origin";
    git_repository *repo; git_remote *remote = NULL; int rc = 0;
    git_fetch_options fo; git_fetch_options_init(&fo, GIT_FETCH_OPTIONS_VERSION);
    if (argc > 2 || (argc == 2 && argv[1][0] == '-')) return wk_unsupported(argv[0], "(remote name only)");
    if (!(repo = wk_repo())) return 128;
    fo.download_tags = GIT_REMOTE_DOWNLOAD_TAGS_AUTO;
    if (git_remote_lookup(&remote, repo, name)) {
        if (strchr(name, '/') || strchr(name, ':')) rc = wk_unsupported(argv[0], "(a URL without a configured remote)");
        else { fprintf(stderr, "fatal: '%s' does not appear to be a git repository\n", name); rc = 128; }
        goto out;
    }
    TRY(git_remote_fetch(remote, NULL, &fo, "fetch"), "fetch failed");
out:
    git_remote_free(remote); git_repository_free(repo);
    return rc;
}

/* "src[:dst]" -> full ref names. src resolves against local refs; dst defaults to the same ref name. */
static int build_spec(git_repository *repo, const char *arg, char *spec, size_t size, char *dst, size_t dsize, git_oid *oid) {
    char src[256], dest[512];
    const char *colon = strchr(arg, ':');
    size_t sl = colon ? (size_t)(colon - arg) : strlen(arg);
    git_reference *ref = NULL, *res = NULL;
    int rc = -1;
    if (sl == 0 || sl >= sizeof src || strlen(arg) >= sizeof dest - 16) return -1;
    memcpy(src, arg, sl); src[sl] = '\0';
    if (git_reference_dwim(&ref, repo, src) || git_reference_resolve(&res, ref)) goto out;
    snprintf(dest, sizeof dest, "%s", colon ? colon + 1 : git_reference_name(res));
    if (strncmp(dest, "refs/", 5)) snprintf(dst, dsize, "refs/heads/%s", dest);
    else snprintf(dst, dsize, "%s", dest);
    snprintf(spec, size, "%s:%s", git_reference_name(res), dst);
    *oid = *git_reference_target(res);
    rc = 0;
out:
    git_reference_free(res); git_reference_free(ref);
    return rc;
}

/* git runs these in a repository on this machine that is pushed into; this program cannot, so it does not push past them */
static int receiving_hooks(const char *url) {
    static const char *const names[] = {"pre-receive", "update", "post-receive", "post-update", NULL};
    git_repository *to = NULL;
    if (strstr(url, "://") && strncmp(url, "file://", 7)) return 0;
    if (git_repository_open(&to, strncmp(url, "file://", 7) ? url : url + 7)) return 0;
    int found = wk_hook_refuse(to, names);
    git_repository_free(to);
    return found;
}

int cmd_push(int argc, char **argv) {
    git_repository *repo = NULL; git_remote *remote = NULL;
    const git_remote_head **heads = NULL; size_t hn = 0;
    char spec[1200], dst[1024], *pl[1] = {spec};
    git_oid local, theirs = {{0}};
    git_strarray sa = {pl, 1};
    git_push_options po; git_push_options_init(&po, GIT_PUSH_OPTIONS_VERSION);
    int have = 0, connected = 0, rc = 0;
    if (argc != 3 || argv[1][0] == '-' || argv[2][0] == '-' || argv[2][0] == '+') return wk_unsupported(argv[0], "(one remote, one refspec)");
    if (!(repo = wk_repo())) return 128;
    TRY(open_remote(repo, argv[1], &remote), "bad remote");
    if (is_github(git_remote_url(remote)) || (git_remote_pushurl(remote) && is_github(git_remote_pushurl(remote)))) {
        fputs("git: unsupported: push to GitHub from the shell; use: wkappbot git push\n", stderr); rc = 2; goto out;
    }
    if (build_spec(repo, argv[2], spec, sizeof spec, dst, sizeof dst, &local)) {
        fprintf(stderr, "error: src refspec %s does not match any\n", argv[2]); rc = 1; goto out;
    }
    TRY(git_remote_connect(remote, GIT_DIRECTION_PUSH, NULL, NULL, NULL), "cannot connect to remote"); connected = 1;
    TRY(git_remote_ls(&heads, &hn, remote), "cannot list remote refs");
    for (size_t h = 0; h < hn && !have; h++)
        if (!strcmp(heads[h]->name, dst)) { have = 1; theirs = heads[h]->oid; }
    if (have && git_oid_equal(&theirs, &local)) puts("Everything up-to-date");
    else if (have && git_graph_descendant_of(repo, &local, &theirs) != 1) {
        fprintf(stderr, " ! [rejected] %s (non-fast-forward)\n", dst);
        fputs("error: failed to push some refs (non-fast-forward; fetch and merge first)\n", stderr);
        rc = 1;
    } else {
        const char *rname = git_remote_name(remote);
        char track[1200];
        git_reference *r = NULL;
        {
            char was[GIT_OID_SHA1_HEXSIZE + 1], now[GIT_OID_SHA1_HEXSIZE + 1], lines[2600];
            git_oid_tostr(now, sizeof now, &local);
            git_oid_tostr(was, sizeof was, &theirs);
            snprintf(lines, sizeof lines, "%.*s %s %s %s\n", (int)strcspn(spec, ":"), spec, now, dst, was);
            const char *args[] = {rname ? rname : git_remote_url(remote), git_remote_url(remote), NULL};
            if (wk_hook(repo, "pre-push", args, lines)) { rc = 1; goto out; }
            if (receiving_hooks(git_remote_url(remote))) { rc = 1; goto out; }
        }
        TRY(git_remote_upload(remote, &sa, &po), "push failed");
        if (rname && !strncmp(dst, "refs/heads/", 11)) {  /* keep the remote-tracking ref in step, as git does */
            snprintf(track, sizeof track, "refs/remotes/%s/%s", rname, dst + 11);
            TRY(git_reference_create(&r, repo, track, &local, 1, "push"), "cannot update the tracking ref");
            git_reference_free(r);
        }
    }
out:
    if (connected) git_remote_disconnect(remote);
    git_remote_free(remote); git_repository_free(repo);
    return rc;
}

int cmd_ls_remote(int argc, char **argv) {
    git_repository *repo = NULL; git_remote *remote = NULL;
    const git_remote_head **heads = NULL; size_t hn = 0; int rc = 0, connected = 0;
    if (argc != 2 || argv[1][0] == '-') return wk_unsupported(argv[0], "(only a repository argument)");
    if (git_repository_open_ext(&repo, ".", 0, NULL)) repo = NULL;
    TRY(open_remote(repo, argv[1], &remote), "bad remote");
    TRY(git_remote_connect(remote, GIT_DIRECTION_FETCH, NULL, NULL, NULL), "cannot connect to remote"); connected = 1;
    TRY(git_remote_ls(&heads, &hn, remote), "cannot list remote refs");
    for (size_t i = 0; i < hn; i++) printf("%s\t%s\n", git_oid_tostr_s(&heads[i]->oid), heads[i]->name);
out:
    if (connected) git_remote_disconnect(remote);
    git_remote_free(remote); git_repository_free(repo);
    return rc;
}
