#include "dictation_local_archive.h"
#include <git2.h>
#include <sys/stat.h>
#include <string.h>
#include <errno.h>

#define ARCHIVE_REF "refs/heads/local"
#define ARCHIVE_MARKER "appbot.localDictationArchive"

/* Only called from the app's private local archive owner action. A dedicated
 * bare object store has no worktree filters, hooks, enrolment, or push route. */
int wk_dictation_archive(const char *path, const void *snapshot, size_t size,
                         const void *review, size_t review_size, char oid[41]) {
    int rc = WK_DICTATION_ARCHIVE_REFUSED;
    git_repository *repo = NULL;
    git_config *config = NULL, *local = NULL;
    git_treebuilder *builder = NULL;
    git_tree *tree = NULL;
    git_commit *parent = NULL;
    git_reference *ref = NULL, *updated = NULL;
    git_signature *sig = NULL;
    git_strarray remotes = {0};
    git_oid text_oid, review_oid, tree_oid, commit_oid;
    struct stat st;
    int exists;
    int marker = 0;
    if (!oid) return rc;
    oid[0] = '\0';
    if (!path || *path != '/' || !snapshot || !review || size > WK_DICTATION_ARCHIVE_LIMIT ||
        review_size > WK_DICTATION_ARCHIVE_LIMIT || memchr(snapshot, '\0', size) ||
        memchr(review, '\0', review_size)) return rc;
    exists = lstat(path, &st) == 0;
    if ((exists && (!S_ISDIR(st.st_mode) || (st.st_mode & 077) != 0)) ||
        (!exists && errno != ENOENT)) return rc;
    if (git_libgit2_init() < 0) return rc;
    if (!exists) {
        /* Never initialise over an existing directory; private parent supplied by Android. */
        git_repository_init_options opt;
        if (git_repository_init_options_init(&opt, GIT_REPOSITORY_INIT_OPTIONS_VERSION)) goto end;
        opt.flags = GIT_REPOSITORY_INIT_BARE | GIT_REPOSITORY_INIT_NO_REINIT | GIT_REPOSITORY_INIT_MKDIR;
        opt.mode = 0700;
        opt.initial_head = "local";
        if (git_repository_init_ext(&repo, path, &opt) ||
            git_repository_config(&config, repo) ||
            git_config_open_level(&local, config, GIT_CONFIG_LEVEL_LOCAL) ||
            git_config_set_bool(local, ARCHIVE_MARKER, 1)) goto end;
    } else {
        if (git_repository_open_ext(&repo, path, GIT_REPOSITORY_OPEN_NO_SEARCH, NULL) ||
            git_repository_config(&config, repo) ||
            git_config_open_level(&local, config, GIT_CONFIG_LEVEL_LOCAL)) goto end;
    }
    if (!git_repository_is_bare(repo) || git_config_get_bool(&marker, local, ARCHIVE_MARKER) ||
        !marker || git_remote_list(&remotes, repo) || remotes.count) goto end;
    /* Commit directly from two immutable blobs, to one fixed local ref. */
    if (git_blob_create_from_buffer(&text_oid, repo, snapshot, size) ||
        git_blob_create_from_buffer(&review_oid, repo, review, review_size) ||
        git_treebuilder_new(&builder, repo, NULL) ||
        git_treebuilder_insert(NULL, builder, "transcript.jsonl", &text_oid, GIT_FILEMODE_BLOB) ||
        git_treebuilder_insert(NULL, builder, "review-candidates.jsonl", &review_oid, GIT_FILEMODE_BLOB) ||
        git_treebuilder_write(&tree_oid, builder) || git_tree_lookup(&tree, repo, &tree_oid)) goto end;
    int found = git_reference_lookup(&ref, repo, ARCHIVE_REF);
    if (found == 0) {
        const git_oid *tip = git_reference_target(ref);
        if (!tip || git_commit_lookup(&parent, repo, tip)) goto end;
        if (git_oid_equal(git_commit_tree_id(parent), &tree_oid)) {
            git_oid_tostr(oid, 41, tip);
            rc = WK_DICTATION_ARCHIVE_UNCHANGED;
            goto end;
        }
    } else if (found != GIT_ENOTFOUND) goto end;
    if (git_signature_now(&sig, "AppBot Local Archive", "appbot-local@invalid")) goto end;
    const git_commit *parents[] = { parent };
    if (git_commit_create(&commit_oid, repo, NULL, sig, sig, NULL, "Local transcript snapshot",
                          tree, parent ? 1 : 0, parent ? parents : NULL)) goto end;
    if (parent) {
        if (git_reference_create_matching(&updated, repo, ARCHIVE_REF, &commit_oid, 1,
                                         git_commit_id(parent), "Local transcript snapshot")) goto end;
    } else if (git_reference_create(&updated, repo, ARCHIVE_REF, &commit_oid, 0,
                                    "Local transcript snapshot")) goto end;
    git_oid_tostr(oid, 41, &commit_oid);
    rc = WK_DICTATION_ARCHIVE_OK;
end:
    git_strarray_dispose(&remotes);
    git_reference_free(updated); git_reference_free(ref);
    git_signature_free(sig); git_commit_free(parent);
    git_tree_free(tree); git_treebuilder_free(builder);
    git_config_free(local); git_config_free(config); git_repository_free(repo);
    git_libgit2_shutdown();
    return rc;
}
