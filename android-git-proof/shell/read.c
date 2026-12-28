/* The reading verbs: show-ref symbolic-ref cat-file ls-tree ls-files log rev-parse. */
#include "wkgit.h"
#include <limits.h>
#include <stdarg.h>
#include <strings.h>
#include <sys/stat.h>
#include "refs_util.h"

static int at_root(git_repository *repo) { char rel[PATH_MAX]; return !wk_repo_path(repo, ".", rel, sizeof rel) && !rel[0]; }

int cmd_show_ref(int argc, char **argv) {
    int heads = 0, tags = 0, shown = 0;
    names_t l = {0};
    git_oid oid;
    git_repository *repo;
    for (int i = 1; i < argc; i++) {
        if (SAME(argv[i], "--heads")) heads = 1;
        else if (SAME(argv[i], "--tags")) tags = 1;
        else return UNSUP(argv[i]);
    }
    if (!(repo = wk_repo())) return 128;
    if (collect(repo, "refs/", &l)) return git_repository_free(repo), wk_fail("cannot list refs");
    for (size_t i = 0; i < l.n; i++) {
        const char *r = l.v[i];
        int wanted = (!heads && !tags) || (heads && PRE(r, HEADS)) || (tags && PRE(r, TAGS));
        if (wanted && !git_reference_name_to_id(&oid, repo, r)) out_oid(&oid, 0), printf(" %s\n", r), shown++;
    }
    names_free(&l);
    git_repository_free(repo);
    return shown ? 0 : 1;
}

/* symbolic-ref [-q] NAME: prints the target of a symbolic ref; setting one is not supported */
int cmd_symbolic_ref(int argc, char **argv) {
    int quiet = argc == 3 && SAME(argv[1], "-q"), rc = 0;
    git_repository *repo;
    git_reference *ref = NULL;
    if (quiet) argv++, argc--;
    if (argc != 2 || argv[1][0] == '-') return UNSUP(argc > 1 ? argv[1] : NULL);
    if (!(repo = wk_repo())) return 128;
    if (git_reference_lookup(&ref, repo, argv[1]) || git_reference_type(ref) != GIT_REFERENCE_SYMBOLIC)
        rc = quiet ? 1 : err(128, "fatal: ref %s is not a symbolic ref\n", argv[1]);
    else printf("%s\n", git_reference_symbolic_target(ref));
    git_reference_free(ref);
    git_repository_free(repo);
    return rc;
}

/* a tree's entries as ls-tree prints them; with recurse only the leaves are printed */
static int list_tree(git_repository *repo, const git_tree *t, char *path, int recurse) {
    size_t base = strlen(path), n = git_tree_entrycount(t);
    int rc = 0;
    for (size_t i = 0; i < n && !rc; i++) {
        const git_tree_entry *e = git_tree_entry_byindex(t, i);
        git_filemode_t mode = git_tree_entry_filemode(e);
        if (base + strlen(git_tree_entry_name(e)) + 2 > PATH_MAX) return wk_fail("path too long");
        if (base) path[base] = '/';
        strcpy(path + (base ? base + 1 : 0), git_tree_entry_name(e));
        if (recurse && mode == GIT_FILEMODE_TREE) {
            git_tree *sub = NULL;
            rc = git_tree_lookup(&sub, repo, git_tree_entry_id(e)) ? wk_fail("cannot read tree") : list_tree(repo, sub, path, 1);
            git_tree_free(sub);
        } else {
            printf("%06o %s ", (unsigned)mode, git_object_type2string(git_tree_entry_type(e)));
            out_oid(git_tree_entry_id(e), 0), putchar('\t'), put_path(path), putchar('\n');
        }
        path[base] = 0;
    }
    return rc;
}

int cmd_cat_file(int argc, char **argv) {
    git_repository *repo;
    git_object *obj = NULL;
    git_odb *odb = NULL;
    git_odb_object *o = NULL;
    char path[PATH_MAX] = "";
    int rc = 0;
    if (argc != 3 || argv[1][0] != '-' || !argv[1][1] || argv[1][2] || !strchr("pst", argv[1][1])) return UNSUP(argc > 1 ? argv[1] : NULL);
    if (!(repo = wk_repo())) return 128;
    if (git_revparse_single(&obj, repo, argv[2])) rc = err(128, "fatal: Not a valid object name %s\n", argv[2]);
    else if (argv[1][1] == 't') printf("%s\n", git_object_type2string(git_object_type(obj)));
    else if (argv[1][1] == 'p' && git_object_type(obj) == GIT_OBJECT_TREE) {
        git_tree *t = NULL;
        rc = git_tree_lookup(&t, repo, git_object_id(obj)) ? wk_fail("cannot read tree") : list_tree(repo, t, path, 0);
        git_tree_free(t);
    } else if (git_repository_odb(&odb, repo) || git_odb_read(&o, odb, git_object_id(obj))) rc = wk_fail("cannot read object");
    else if (argv[1][1] == 's') printf("%zu\n", git_odb_object_size(o));
    else fwrite(git_odb_object_data(o), 1, git_odb_object_size(o), stdout);
    git_odb_object_free(o), git_odb_free(odb), git_object_free(obj), git_repository_free(repo);
    return rc;
}

int cmd_ls_tree(int argc, char **argv) {
    int recurse = argc > 1 && SAME(argv[1], "-r"), i = recurse ? 2 : 1, rc;
    git_repository *repo;
    git_tree *t;
    char path[PATH_MAX] = "";
    if (argc - i != 1 || argv[i][0] == '-') return UNSUP(argc > 1 ? argv[1] : NULL);
    if (!(repo = wk_repo())) return 128;
    if (!at_root(repo)) return git_repository_free(repo), UNSUP("from a subdirectory");
    if (!(t = tree_of(repo, argv[i]))) rc = err(128, "fatal: Not a valid object name %s\n", argv[i]);
    else rc = list_tree(repo, t, path, recurse);
    git_tree_free(t), git_repository_free(repo);
    return rc;
}

int cmd_ls_files(int argc, char **argv) {
    git_repository *repo;
    git_index *idx = NULL;
    if (argc != 1) return UNSUP(argv[1]);
    if (!(repo = wk_repo())) return 128;
    if (!at_root(repo)) return git_repository_free(repo), UNSUP("from a subdirectory");
    if (git_repository_index(&idx, repo)) return git_repository_free(repo), wk_fail("cannot read the index");
    for (size_t i = 0; i < git_index_entrycount(idx); i++) put_path(git_index_get_byindex(idx, i)->path), putchar('\n');
    git_index_free(idx), git_repository_free(repo);
    return 0;
}

/* queue a commit once; the walk emits the newest first and ties in queue order, as git's default log does */
static int add_item(git_repository *repo, item_t **all, size_t *n, const git_oid *id) {
    git_commit *c = NULL;
    item_t *v = NULL;
    if (!git_commit_lookup(&c, repo, id) && (v = realloc(*all, (*n + 1) * sizeof **all))) {
        *all = v;
        v[*n] = (item_t){*id, git_commit_time(c), 0};
        (*n)++;
    }
    git_commit_free(c);
    return v ? 0 : -1;
}

/* %H %h %s %b %n %% : the placeholders the log format supports here */
static void put_format(const git_commit *c, const char *fmt) {
    const char *msg = git_commit_message(c);
    for (const char *p = fmt; *p; p++) {
        if (*p != '%') putchar(*p);
        else if (*++p == 'H' || *p == 'h') out_oid(git_commit_id(c), *p == 'h');
        else if (*p == 's') {
            const char *line = msg;
            int first = 1;
            while (*line && *line != '\n') {
                const char *e = strchr(line, '\n');
                size_t len = e ? (size_t)(e - line) : strlen(line);
                printf("%s%.*s", first ? "" : " ", (int)len, line);
                first = 0, line += len + (e ? 1 : 0);
            }
        } else if (*p == 'b') {
            const char *b = strstr(msg, "\n\n");
            if (b) fputs(b + 2, stdout);
        } else putchar(*p == 'n' ? '\n' : *p);
    }
    putchar('\n');
}

int cmd_log(int argc, char **argv) {
    const char *fmt;
    git_repository *repo;
    git_oid head;
    item_t *all = NULL;
    size_t n = 0;
    int rc = 0;
    if (argc != 2 || !PRE(argv[1], "--format=")) return UNSUP(argc > 1 ? argv[1] : NULL);
    fmt = argv[1] + 9;
    for (const char *p = fmt; *p; p++)
        if (*p == '%' && (!p[1] || !strchr("Hhsbn%", p[1]))) return UNSUP(p[1] ? "placeholder" : "%");
        else if (*p == '%') p++;
    if (!(repo = wk_repo())) return 128;
    if (git_reference_name_to_id(&head, repo, "HEAD") || add_item(repo, &all, &n, &head))
        rc = err(128, "fatal: your current branch does not have any commits yet\n");
    for (;;) {
        size_t best = n;
        git_commit *c = NULL;
        for (size_t i = 0; !rc && i < n; i++)
            if (!all[i].done && (best == n || all[i].when > all[best].when)) best = i;
        if (rc || best == n) break;
        all[best].done = 1;
        if (git_commit_lookup(&c, repo, &all[best].id)) rc = wk_fail("cannot read commit");
        else {
            put_format(c, fmt);
            for (unsigned j = 0; !rc && j < git_commit_parentcount(c); j++) {
                const git_oid *pid = git_commit_parent_id(c, j);
                size_t k = 0;
                while (k < n && !git_oid_equal(&all[k].id, pid)) k++;
                if (k == n && add_item(repo, &all, &n, pid)) rc = wk_fail("cannot read commit");
            }
        }
        git_commit_free(c);
    }
    free(all), git_repository_free(repo);
    return rc;
}

int cmd_rev_parse(int argc, char **argv) {
    int verify = 0, quiet = 0, i = 1;
    git_repository *repo;
    for (; i < argc && argv[i][0] == '-'; i++) {
        if (SAME(argv[i], "--verify")) verify = 1;
        else if (SAME(argv[i], "-q")) quiet = 1;
        else return UNSUP(argv[i]);
    }
    if (quiet && !verify) return UNSUP("-q without --verify");
    if (verify && argc - i != 1) return err(128, "fatal: Needed a single revision\n");
    if (!(repo = wk_repo())) return 128;
    for (; i < argc; i++) {
        git_object *obj = NULL;
        if (git_revparse_single(&obj, repo, argv[i])) {
            git_repository_free(repo);
            if (verify) return quiet ? 1 : err(128, "fatal: Needed a single revision\n");
            printf("%s\n", argv[i]);
            return err(128, "fatal: ambiguous argument '%s': unknown revision or path not in the working tree.\n", argv[i]);
        }
        out_oid(git_object_id(obj), 0), putchar('\n');
        git_object_free(obj);
    }
    git_repository_free(repo);
    return 0;
}
