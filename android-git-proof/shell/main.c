#include "wkgit.h"
#include <limits.h>
#include <sys/stat.h>
#include <unistd.h>

int wk_unsupported(const char *verb, const char *what) {
    fprintf(stderr, "git: unsupported: %s %s\n", verb, what ? what : "");
    return 129;   /* the code git itself uses for a usage error */
}

int wk_fail(const char *message) {
    const git_error *e = git_error_last();
    if (e && e->message) fprintf(stderr, "fatal: %s: %s\n", message, e->message);
    else fprintf(stderr, "fatal: %s\n", message);
    return 128;
}

git_repository *wk_repo(void) {
    git_repository *repo = NULL;
    if (git_repository_open_ext(&repo, ".", 0, NULL)) {
        wk_fail("not a git repository");
        return NULL;
    }
    return repo;
}

int wk_beyond_link(git_repository *repo, const char *rel) {
    const char *work = git_repository_workdir(repo);
    char path[PATH_MAX * 2];
    if (!work || (size_t)snprintf(path, sizeof path, "%s%s", work, rel) >= sizeof path) return 1;
    for (char *slash = strchr(path + strlen(work), '/'); slash; slash = strchr(slash + 1, '/')) {
        struct stat st;
        *slash = 0;
        int there = !lstat(path, &st);
        *slash = '/';
        if (there && !S_ISDIR(st.st_mode)) return 1;
    }
    return 0;
}

int wk_repo_path(git_repository *repo, const char *typed, char *out, size_t size) {
    char cwd[PATH_MAX], root[PATH_MAX], full[PATH_MAX * 2], clean[PATH_MAX * 2];
    const char *work = git_repository_workdir(repo);
    if (!work || !getcwd(cwd, sizeof cwd) || !realpath(work, root)) return -1;
    snprintf(full, sizeof full, "%s%s%s", typed[0] == '/' ? "" : cwd, typed[0] == '/' ? "" : "/", typed);
    /* remove "." and ".." by text: the file may not exist */
    size_t n = 0;
    for (char *part = strtok(full, "/"); part; part = strtok(NULL, "/")) {
        if (!strcmp(part, ".")) continue;
        if (!strcmp(part, "..")) {
            while (n > 0 && clean[--n] != '/') {}
            continue;
        }
        n += (size_t)snprintf(clean + n, sizeof clean - n, "/%s", part);
        if (n >= sizeof clean) return -1;
    }
    clean[n] = 0;
    size_t len = strlen(root);
    if (strncmp(clean, root, len) || (clean[len] && clean[len] != '/')) return -1;
    return (size_t)snprintf(out, size, "%s", clean[len] ? clean + len + 1 : "") < size ? 0 : -1;
}

static const struct { const char *name; int (*run)(int, char **); } verbs[] = {
    {"init", cmd_init}, {"add", cmd_add}, {"rm", cmd_rm}, {"mv", cmd_mv}, {"commit", cmd_commit},
    {"status", cmd_status}, {"check-ignore", cmd_check_ignore}, {"branch", cmd_branch}, {"switch", cmd_switch},
    {"checkout", cmd_checkout}, {"tag", cmd_tag}, {"show-ref", cmd_show_ref}, {"symbolic-ref", cmd_symbolic_ref},
    {"cat-file", cmd_cat_file}, {"ls-tree", cmd_ls_tree}, {"ls-files", cmd_ls_files}, {"log", cmd_log},
    {"rev-parse", cmd_rev_parse}, {"merge", cmd_merge}, {"stash", cmd_stash}, {"clone", cmd_clone},
    {"fetch", cmd_fetch}, {"push", cmd_push}, {"ls-remote", cmd_ls_remote},
};

/* verbs that change references or the index: git would also run these hooks, which this program cannot */
static int unrunnable_hooks(const char *verb) {
    static const char *const writing[] = {"add", "rm", "mv", "commit", "switch", "checkout", "merge", "stash", "fetch",
                                          "push", "branch", "tag"};
    static const char *const names[] = {"reference-transaction", "post-index-change", NULL};
    for (size_t i = 0; i < sizeof writing / sizeof writing[0]; i++)
        if (!strcmp(verb, writing[i])) {
            git_repository *repo = NULL;
            int found = !git_repository_open_ext(&repo, ".", 0, NULL) && wk_hook_refuse(repo, names);
            git_repository_free(repo);
            return found;
        }
    return 0;
}

int main(int argc, char **argv) {
    int at = 1;
    while (at + 1 < argc && !strcmp(argv[at], "-C")) {
        if (chdir(argv[at + 1])) { fprintf(stderr, "fatal: cannot change to %s\n", argv[at + 1]); return 128; }
        at += 2;
    }
    if (at >= argc) return wk_unsupported("", "no command");
    for (size_t i = 0; i < sizeof verbs / sizeof verbs[0]; i++)
        if (!strcmp(argv[at], verbs[i].name)) {
            git_libgit2_init();
            int rc = unrunnable_hooks(argv[at]) ? 1 : verbs[i].run(argc - at, argv + at);
            git_libgit2_shutdown();
            return rc;
        }
    return wk_unsupported(argv[at], "");
}
