#include "dictation_local_archive.h"
#include <git2.h>
#include <sys/stat.h>
#include <string.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <stdint.h>

#define ARCHIVE_REF "refs/heads/local"
#define ARCHIVE_MARKER "appbot.localDictationArchive"

typedef struct {
    const void *bytes;
    size_t size;
    int fd;
    git_object_size_t file_size;
} archive_input;

/* Stream the immutable private staging file through libgit2; no aggregate RAM budget.
 * The fixed chunk is a resource bound, not a total snapshot size limit. */
static int write_blob(git_oid *oid, git_repository *repo, const archive_input *in) {
    if (in->fd < 0) return git_blob_create_from_buffer(oid, repo, in->bytes, in->size);
    git_odb *odb = NULL;
    git_odb_stream *stream = NULL;
    git_object_size_t left = in->file_size;
    char chunk[64 * 1024];
    int rc = -1;
    if (git_repository_odb(&odb, repo) ||
        git_odb_open_wstream(&stream, odb, left, GIT_OBJECT_BLOB)) goto end;
    while (left > 0) {
        size_t want = left > sizeof(chunk) ? sizeof(chunk) : (size_t)left;
        ssize_t got;
        do { got = read(in->fd, chunk, want); } while (got < 0 && errno == EINTR);
        if (got <= 0 || memchr(chunk, '\0', (size_t)got) ||
            git_odb_stream_write(stream, chunk, (size_t)got)) goto end;
        left -= (git_object_size_t)got;
    }
    ssize_t extra;
    do { extra = read(in->fd, chunk, 1); } while (extra < 0 && errno == EINTR);
    if (extra != 0) goto end;
    rc = git_odb_stream_finalize_write(oid, stream);
end:
    git_odb_stream_free(stream); git_odb_free(odb);
    /* No transcript staging buffer is kept after this call. */
    volatile char *p = chunk;
    for (size_t i=0; i<sizeof(chunk); ++i) p[i]=0;
    return rc;
}

static int open_private_input(const char *path, archive_input *in) {
    struct stat st;
    if (!path || *path != '/') return -1;
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return -1;
    if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_size < 0 || (st.st_mode & 077) != 0) {
        close(fd); return -1;
    }
    in->fd = fd; in->file_size = (git_object_size_t)st.st_size;
    return 0;
}

/* Only called from the app's private local archive owner action. Dedicated bare
 * object store has no worktree filters, hooks, enrolment or push route. */
static int archive_core(const char *path, const archive_input *snapshot,
                        const archive_input *review, char oid[41]) {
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
    if (!path || *path != '/' || !snapshot || !review) return rc;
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
    if (write_blob(&text_oid, repo, snapshot) ||
        write_blob(&review_oid, repo, review) ||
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


/* Compatibility buffer API: keep its existing guard for callers with whole arrays. */
int wk_dictation_archive(const char *path, const void *snapshot, size_t size,
                         const void *review, size_t review_size, char oid[41]) {
    if (!oid) return WK_DICTATION_ARCHIVE_REFUSED;
    oid[0] = '\0';
    if (!snapshot || !review || size > WK_DICTATION_ARCHIVE_LIMIT ||
        review_size > WK_DICTATION_ARCHIVE_LIMIT || memchr(snapshot, '\0', size) ||
        memchr(review, '\0', review_size)) return WK_DICTATION_ARCHIVE_REFUSED;
    archive_input a = { snapshot, size, -1, 0 }, b = { review, review_size, -1, 0 };
    return archive_core(path, &a, &b, oid);
}

/* New app-private file API removes the user-visible total-size limit without
 * removing path, marker, remote, NUL or atomic-ref verification. */
int wk_dictation_archive_files(const char *path, const char *snapshot, const char *review, char oid[41]) {
    if (!oid) return WK_DICTATION_ARCHIVE_REFUSED;
    oid[0] = '\0';
    archive_input a = { NULL, 0, -1, 0 }, b = { NULL, 0, -1, 0 };
    int rc = WK_DICTATION_ARCHIVE_REFUSED;
    if (!open_private_input(snapshot, &a) && !open_private_input(review, &b))
        rc = archive_core(path, &a, &b, oid);
    if (a.fd >= 0) close(a.fd);
    if (b.fd >= 0) close(b.fd);
    return rc;
}
