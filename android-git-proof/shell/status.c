/* git status --porcelain. */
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
