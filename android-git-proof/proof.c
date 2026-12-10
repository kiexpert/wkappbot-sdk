/* CI-only Bionic fixture; never packaged or callable through MCP. */
#include <git2.h>
#include <stdio.h>
#include <string.h>

#define CHECK(condition) do { \
    if (!(condition)) { \
        const git_error *error = git_error_last(); \
        fprintf(stderr, "%s: %s\n", #condition, error ? error->message : "assertion failed"); \
        goto done; \
    } \
} while (0)

int main(void)
{
    int rc = 1, major, minor, patch;
    int initialized = git_libgit2_init() > 0;
    git_repository *repo = NULL;
    git_status_list *status = NULL;
    git_reference *head = NULL;
    git_commit *commit = NULL;
    git_diff *diff = NULL;
    git_patch *delta = NULL;
    git_buf text = GIT_BUF_INIT;
    git_status_options opts;

    CHECK(initialized);
    CHECK(git_libgit2_version(&major, &minor, &patch) == 0);
    CHECK(major == 1 && minor == 9 && patch == 7);
    CHECK(!(git_libgit2_features() & (GIT_FEATURE_HTTPS | GIT_FEATURE_SSH)));
    printf("libgit2 version %d.%d.%d\n", major, minor, patch);
    CHECK(git_repository_open_ext(&repo, "./fixture", GIT_REPOSITORY_OPEN_NO_SEARCH, NULL) == 0);

    CHECK(git_status_options_init(&opts, GIT_STATUS_OPTIONS_VERSION) == 0);
    opts.flags = GIT_STATUS_OPT_INCLUDE_UNTRACKED | GIT_STATUS_OPT_NO_REFRESH;
    CHECK(git_status_list_new(&status, repo, &opts) == 0);
    CHECK(git_status_list_entrycount(status) == 2);
    int tracked = 0, untracked = 0;
    for (size_t i = 0; i < git_status_list_entrycount(status); i++) {
        const git_status_entry *entry = git_status_byindex(status, i);
        CHECK(entry && entry->index_to_workdir);
        const char *path = entry->index_to_workdir->new_file.path;
        tracked += entry->status == GIT_STATUS_WT_MODIFIED && strcmp(path, "tracked.txt") == 0;
        untracked += entry->status == GIT_STATUS_WT_NEW && strcmp(path, "untracked.txt") == 0;
    }
    CHECK(tracked == 1 && untracked == 1);
    puts("status: tracked modified; untracked detected");

    CHECK(git_repository_head(&head, repo) == 0);
    CHECK(git_commit_lookup(&commit, repo, git_reference_target(head)) == 0);
    CHECK(strcmp(git_commit_summary(commit), "Synthetic test commit") == 0);
    puts("log: expected HEAD commit");

    CHECK(git_diff_index_to_workdir(&diff, repo, NULL, NULL) == 0);
    CHECK(git_diff_num_deltas(diff) == 1);
    CHECK(git_patch_from_diff(&delta, diff, 0) == 0 && delta);
    CHECK(git_patch_to_buf(&text, delta) == 0);
    CHECK(strstr(text.ptr, "\n-before\n+after\n"));
    puts("diff: expected before/after");
    rc = 0;
done:
    git_buf_dispose(&text);
    git_patch_free(delta);
    git_diff_free(diff);
    git_commit_free(commit);
    git_reference_free(head);
    git_status_list_free(status);
    git_repository_free(repo);
    if (initialized) git_libgit2_shutdown();
    return rc;
}
