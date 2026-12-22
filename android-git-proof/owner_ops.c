#include "owner_ops.h"

#include <errno.h>
#include <fcntl.h>
#include <git2.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

enum { WK_LIMIT = WK_GIT_TEXT_LIMIT, WK_PATH = 1024, WK_SEGMENT = 255 };
struct connection { const char *url, *token; int auth_used, rejected, auth_refused; };
static int ascii_alnum(char x)
{
    return (x >= 'a' && x <= 'z') || (x >= 'A' && x <= 'Z') || (x >= '0' && x <= '9');
}
static int name_atom(const char *s, size_t n, size_t max)
{
    if (!n || n > max || !ascii_alnum(s[0]) || !ascii_alnum(s[n - 1])) return 0;
    for (size_t i = 1; i + 1 < n; ++i)
        if (!ascii_alnum(s[i]) && s[i] != '_' && s[i] != '-') return 0;
    return 1;
}
int wk_git_is_github_remote(const char *remote)
{
    const char prefix[] = "https://github.com/";
    if (!remote || strncmp(remote, prefix, sizeof(prefix) - 1)) return 0;
    const char *owner = remote + sizeof(prefix) - 1;
    const char *sep = strchr(owner, '/');
    if (!sep || !name_atom(owner, (size_t)(sep - owner), 39)) return 0;
    const char *repo = sep + 1;
    const size_t n = strlen(repo);
    return n > 4 && !strcmp(repo + n - 4, ".git") && name_atom(repo, n - 4, 80);
}
static int path_ok(const char *path)
{
    if (!path || !*path || strlen(path) > WK_PATH) return 0;
    const char *part = path;
    for (const char *p = path;; ++p) {
        const unsigned char c = (unsigned char)*p;
        if (c && (c < 32 || c == 127 || c == 92)) return 0;
        if (c == '/' || c == 0) {
            const size_t n = (size_t)(p - part);
            if (!n || n > WK_SEGMENT || (n == 1 && part[0] == '.') ||
                (n == 2 && !strncmp(part, "..", 2)) ||
                (n == 4 && !strncasecmp(part, ".git", 4))) return 0;
            if (!c) return 1;
            part = p + 1;
        }
    }
}
static int open_parent(const char *root, const char *path, char *leaf, int create_dirs)
{
    if (!root || !path_ok(path)) return -1;
    int fd = open(root, O_RDONLY | O_DIRECTORY | O_NOFOLLOW);
    if (fd < 0) return -1;
    const char *part = path, *slash;
    while ((slash = strchr(part, '/'))) {
        char dir[WK_SEGMENT + 1];
        const size_t n = (size_t)(slash - part);
        memcpy(dir, part, n);
        dir[n] = 0;
        int next = openat(fd, dir, O_RDONLY | O_DIRECTORY | O_NOFOLLOW);
        if (next < 0 && errno == ENOENT && create_dirs &&
            (mkdirat(fd, dir, 0700) == 0 || errno == EEXIST))
            next = openat(fd, dir, O_RDONLY | O_DIRECTORY | O_NOFOLLOW);
        close(fd);
        if (next < 0) return -1;
        fd = next;
        part = slash + 1;
    }
    memcpy(leaf, part, strlen(part) + 1);
    return fd;
}
static int owner_branch_ref(char *ref, size_t size, const char *branch)
{
    if (!branch || !*branch || strlen(branch) > 200 || branch[0] == '-' || !strcmp(branch, "@")) return 0;
    int n = snprintf(ref, size, "refs/heads/%s", branch);
    int valid = 0;
    return n > 0 && (size_t)n < size && !git_reference_name_is_valid(&valid, ref) && valid;
}
static int creds(git_credential **out, const char *url, const char *username, unsigned types, void *payload)
{
    (void)username;
    struct connection *c = payload;
    if (!url || strcmp(url, c->url) || !(types & GIT_CREDENTIAL_USERPASS_PLAINTEXT))
        return GIT_EUSER;
    if (c->auth_used) {
        c->auth_refused = 1; /* same trusted URL asked again after our single credential attempt */
        return GIT_EUSER;
    }
    c->auth_used = 1;
    return git_credential_userpass_plaintext_new(out, "x-access-token", c->token);
}
/* Expose only fixed result codes, never a remote message, URL, or credential. */
static int network_failure(int result, const struct connection *c)
{
    if (result == GIT_ECERTIFICATE) return WK_GIT_TLS_REJECTED;
    if (result == GIT_EAUTH || (result == GIT_EUSER && c->auth_refused))
        return WK_GIT_AUTH_REJECTED;
    return WK_GIT_AUTH_OR_TRANSPORT;
}
static int push_status(const char *ref, const char *status, void *payload)
{
    (void)ref;
    struct connection *c = payload;
    if (status) c->rejected = 1;
    return 0;
}
static int write_full(int fd, const char *data, size_t size)
{
    while (size) {
        ssize_t n = write(fd, data, size);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        data += n;
        size -= (size_t)n;
    }
    return 0;
}
static int read_current(int fd, char *data, size_t size)
{
    size_t done = 0;
    while (done < size) {
        ssize_t r = read(fd, data + done, size - done);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0) return -1;
        if (!r) return (int)done;
        done += (size_t)r;
    }
    return -1;
}
static int edit(git_repository *repo, const char *file, const char *value, const char *replace)
{
    const char *root = git_repository_workdir(repo);
    int dirfd = -1, old = -1, tmp = -1, have_temp = 0, result = WK_GIT_FILE_CONFLICT;
    const char *temp = ".wk-appbot-edit-tmp";
    struct stat st;
    char *input = NULL, *output = NULL;
    char leaf[WK_SEGMENT + 1];
    if (!path_ok(file) || !value || strlen(value) > WK_LIMIT || (replace && (!*value || strlen(replace) > WK_LIMIT)))
        return WK_GIT_BAD_INPUT;
    if ((dirfd = open_parent(root, file, leaf, !replace)) < 0) goto end;
    old = openat(dirfd, leaf, O_RDONLY | O_NOFOLLOW | O_NONBLOCK);
    if (old < 0 && errno != ENOENT) goto end;
    if (old >= 0 && (fstat(old, &st) || !S_ISREG(st.st_mode) || st.st_nlink != 1)) goto end;
    if (replace) {
        if (old < 0) goto end;
        input = malloc(WK_LIMIT + 1);
        output = malloc(WK_LIMIT + 1);
        if (!input || !output) { result = WK_GIT_INTERNAL; goto end; }
        const int original_length = read_current(old, input, WK_LIMIT + 1);
        if (original_length < 0 ||
            memchr(input, '\0', (size_t)original_length)) goto end;
        input[original_length] = '\0';
        const char *hit = strstr(input, value);
        if (!hit || strstr(hit + 1, value)) goto end;
        size_t prefix = (size_t)(hit - input), old_len = strlen(value), new_len = strlen(replace);
        size_t suffix = (size_t)original_length - prefix - old_len;
        if (prefix + new_len + suffix > WK_LIMIT) goto end;
        memcpy(output, input, prefix);
        memcpy(output + prefix, replace, new_len);
        memcpy(output + prefix + new_len, hit + old_len, suffix + 1);
        value = output;
    }
    tmp = openat(dirfd, temp, O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW, 0600);
    if (tmp < 0 && errno == EEXIST) {
        /* A process killed between create and rename leaves this fixed-name temp behind, and O_EXCL would then refuse every later write in this
         * directory for good. The name is ours alone: drop the stale entry (a symlink is unlinked, never followed) and retry once. */
        if (unlinkat(dirfd, temp, 0)) goto end;
        tmp = openat(dirfd, temp, O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW, 0600);
    }
    if (tmp < 0) goto end;
    have_temp = 1;
    if ((old >= 0 && (st.st_mode & S_IXUSR) && fchmod(tmp, 0700)) ||
        write_full(tmp, value, strlen(value)) || fsync(tmp)) goto end;
    if (renameat(dirfd, temp, dirfd, leaf)) goto end;
    have_temp = 0;
    result = WK_GIT_OK;
end:
    if (tmp >= 0) close(tmp);
    if (have_temp) unlinkat(dirfd, temp, 0);
    if (old >= 0) close(old);
    if (dirfd >= 0) close(dirfd);
    free(input);
    free(output);
    return result;
}
/* A SIGKILL mid-commit leaves `<gitdir>/<ref>.lock` (or index.lock) behind and libgit2 never removes it, so every later commit failed with
 * GIT_ELOCKED (CI: the Owner Git host stress, rounds after a kill). But a live writer on a slow phone can hold a lock for seconds (a large
 * index write, an fsync), and removing a live lock corrupts the repository. So a lock is declared dead only when BOTH hold: it is older than
 * WK_LOCK_DEAD_AGE_SEC, and two looks at least WK_LOCK_LOOK_GAP_SEC apart saw the same mtime and size (nobody is writing to it). Until then we
 * only wait. [relative] is the path under the git dir. */
enum { WK_LOCK_DEAD_AGE_SEC = 10, WK_LOCK_LOOK_GAP_SEC = 2, WK_LOCK_WAIT_SEC = 16 };
struct lock_watch { int seen; time_t looked_at; time_t mtime; off_t size; };
static int lock_is_dead(git_repository *repo, const char *relative, struct lock_watch *w)
{
    char path[1536];
    struct stat st;
    if (snprintf(path, sizeof(path), "%s%s.lock", git_repository_path(repo), relative) >= (int)sizeof(path)) return 0;
    if (lstat(path, &st) || !S_ISREG(st.st_mode)) { w->seen = 0; return 0; }
    time_t now = time(NULL);
    if (difftime(now, st.st_mtime) < WK_LOCK_DEAD_AGE_SEC) { w->seen = 0; return 0; }
    if (!w->seen || w->mtime != st.st_mtime || w->size != st.st_size) {
        w->seen = 1; w->looked_at = now; w->mtime = st.st_mtime; w->size = st.st_size;
        return 0;
    }
    if (difftime(now, w->looked_at) < WK_LOCK_LOOK_GAP_SEC) return 0;
    return unlink(path) == 0;
}
static void wait_for_lock(void)
{
    struct timespec pause = { 0, 200 * 1000 * 1000 };
    nanosleep(&pause, NULL);
}
static int commit_selected(git_repository *repo, const git_reference *head, const char *file, const char *message,
                           char *out, size_t out_size)
{
    int rc = WK_GIT_INTERNAL;
    git_commit *parent = NULL;
    git_tree *old_tree = NULL, *new_tree = NULL;
    git_index *index = NULL, *disk = NULL;
    git_signature *author = NULL;
    char *data = NULL;
    git_oid tree_id, commit_id;
    if (!path_ok(file) || !message || !*message || strlen(message) > 240 || strpbrk(message, "\r\n")) return WK_GIT_BAD_INPUT;
    const git_oid *oid = git_reference_target(head);
    if (!oid || git_commit_lookup(&parent, repo, oid) || git_commit_tree(&old_tree, parent) ||
        git_index_new(&index) || git_index_read_tree(index, old_tree)) goto end;
    /* Explicitly stage only the regular file, with no worktree filters or external Git process. */
    const char *root = git_repository_workdir(repo);
    char leaf[WK_SEGMENT + 1];
    int directory = open_parent(root, file, leaf, 0);
    int fd = directory >= 0 ? openat(directory, leaf, O_RDONLY | O_NOFOLLOW | O_NONBLOCK) : -1;
    struct stat st;
    data = malloc(WK_LIMIT + 1);
    int n = (data && fd >= 0 && !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_nlink == 1)
         ? read_current(fd, data, WK_LIMIT + 1) : -1;
    if (fd >= 0) close(fd);
    if (directory >= 0) close(directory);
    if (n < 0 || memchr(data, '\0', (size_t)n)) { rc = WK_GIT_FILE_CONFLICT; goto end; }
    git_index_entry entry = {0};
    entry.path = file;
    entry.mode = (st.st_mode & S_IXUSR) ? GIT_FILEMODE_BLOB_EXECUTABLE : GIT_FILEMODE_BLOB;
    if (git_blob_create_from_buffer(&entry.id, repo, data, (size_t)n) ||
        git_index_add(index, &entry) || git_index_write_tree_to(&tree_id, index, repo)) goto end;
    if (git_oid_equal(&tree_id, git_tree_id(old_tree))) { rc = WK_GIT_NO_CHANGES; goto end; }
    if (git_tree_lookup(&new_tree, repo, &tree_id) ||
        git_signature_now(&author, "AppBot Test", "appbot-test@users.noreply.github.com")) goto end;
    const git_commit *parents[] = { parent };
    if (git_commit_create(&commit_id, repo, NULL, author, author, NULL, message, new_tree, 1, parents)) goto end;
    /* Atomic expected-tip compare-and-swap; never rewrite a different checkout branch. */
    git_reference *updated = NULL;
    int ref_rc = 0;
    struct lock_watch ref_watch = {0};
    for (time_t start = time(NULL); ; ) {
        ref_rc = git_reference_create_matching(&updated, repo, git_reference_name(head), &commit_id, 1, oid, "AppBot test commit");
        if (ref_rc != GIT_ELOCKED || difftime(time(NULL), start) >= WK_LOCK_WAIT_SEC) break;
        lock_is_dead(repo, git_reference_name(head), &ref_watch);
        wait_for_lock();
    }
    if (ref_rc) goto end;
    git_reference_free(updated);
    /* The commit was built from an in-memory index, so the checkout's own index still describes the OLD tip: `git status` would list the file just
     * committed as untracked and every earlier committed file as a staged deletion. Bring the on-disk index to the new tree (only the committed state;
     * the worktree is untouched, so uncommitted files stay uncommitted). */
    if (git_repository_index(&disk, repo) || git_index_read_tree(disk, new_tree)) goto end;
    int index_rc = 0;
    struct lock_watch index_watch = {0};
    for (time_t start = time(NULL); ; ) {
        index_rc = git_index_write(disk);
        if (index_rc != GIT_ELOCKED || difftime(time(NULL), start) >= WK_LOCK_WAIT_SEC) break;
        lock_is_dead(repo, "index", &index_watch);
        wait_for_lock();
    }
    if (index_rc) goto end;
    rc = git_oid_tostr(out, out_size, &commit_id) ? WK_GIT_OK : WK_GIT_INTERNAL;
end:
    free(data);
    git_signature_free(author);
    git_index_free(index);
    git_index_free(disk);
    git_tree_free(old_tree);
    git_tree_free(new_tree);
    git_commit_free(parent);
    return rc;
}
/* No remote/config mutation; a single explicit ref and no '+' (force) or deletion form. */
static int push(git_repository *repo, struct connection *c, const char *ref)
{
    git_remote *remote = NULL;
    git_push_options opts;
    char spec[440];
    int n = snprintf(spec, sizeof(spec), "%s:%s", ref, ref);
    if (n < 0 || (size_t)n >= sizeof(spec) || git_push_options_init(&opts, GIT_PUSH_OPTIONS_VERSION))
        return WK_GIT_INTERNAL;
    opts.callbacks.credentials = creds;
    opts.callbacks.push_update_reference = push_status;
    opts.callbacks.payload = c;
    opts.follow_redirects = GIT_REMOTE_REDIRECT_NONE;
    opts.proxy_opts.type = GIT_PROXY_NONE;
    if (git_remote_create_anonymous(&remote, repo, c->url)) return WK_GIT_AUTH_OR_TRANSPORT;
    char *items[] = { spec };
    git_strarray refs = { items, 1 };
    const int result = git_remote_push(remote, &refs, &opts);
    git_remote_free(remote);
    return c->rejected || result == GIT_ENONFASTFORWARD ? WK_GIT_PUSH_REJECTED :
        result ? network_failure(result, c) : WK_GIT_OK;
}
int wk_git_owner_call(const char *path, const char *remote, const char *token,
    const char *branch, const char *ca_file, const char *ca_dir, int operation,
    const char *file, const char *value, const char *replace, char *out, size_t out_size)
{
    char ref[220];
    if (!path || !remote || strncmp(remote, "https://", 8) || !token || !*token ||
        !out || out_size < 41) return WK_GIT_BAD_INPUT;
    out[0] = '\0';
    int result = WK_GIT_INTERNAL;
    if (git_libgit2_init() < 1) return result;
    if (!owner_branch_ref(ref, sizeof(ref), branch)) {
        git_libgit2_shutdown();
        return WK_GIT_BAD_INPUT;
    }
    git_repository *repo = NULL;
    git_reference *head = NULL, *created = NULL, *tracking = NULL;
    git_object *tip = NULL;
    struct connection c = { remote, token, 0, 0, 0 };
    if ((operation == 0 || operation == 4) &&
        (!(git_libgit2_features() & GIT_FEATURE_HTTPS) ||
         ((ca_file || ca_dir) && git_libgit2_opts(GIT_OPT_SET_SSL_CERT_LOCATIONS, ca_file, ca_dir)))) {
        result = WK_GIT_AUTH_OR_TRANSPORT;
        goto end;
    }
    if (operation == 0) {
        struct stat st;
        if (lstat(path, &st) == 0) {
            // Idempotently return to that branch's own checkout; never switch or overwrite it.
            result = !S_ISDIR(st.st_mode) || git_repository_open_ext(&repo, path, GIT_REPOSITORY_OPEN_NO_SEARCH, NULL) ||
                git_repository_is_bare(repo) || git_repository_head(&head, repo) ||
                strcmp(ref, git_reference_name(head)) ? WK_GIT_REPO_EXISTS : WK_GIT_OK;
            goto end;
        }
        if (errno != ENOENT) { result = WK_GIT_REPO_EXISTS; goto end; }
        git_clone_options opts;
        if (git_clone_options_init(&opts, GIT_CLONE_OPTIONS_VERSION)) goto end;
        opts.fetch_opts.callbacks.credentials = creds;
        opts.fetch_opts.callbacks.payload = &c;
        opts.fetch_opts.follow_redirects = GIT_REMOTE_REDIRECT_NONE;
        opts.fetch_opts.proxy_opts.type = GIT_PROXY_NONE;
        const int clone_rc = git_clone(&repo, remote, path, &opts);
        if (clone_rc) { result = network_failure(clone_rc, &c); goto end; }
        if (git_repository_head(&head, repo) || !git_reference_target(head)) goto end;
        if (!strcmp(ref, git_reference_name(head))) { result = WK_GIT_OK; goto end; }

        // An existing remote branch starts at its own tip, a new branch at the remote default.
        char tracking_name[228];
        const int n = snprintf(tracking_name, sizeof(tracking_name), "refs/remotes/origin/%s", branch);
        if (n <= 0 || (size_t)n >= sizeof(tracking_name)) goto end;
        const int tracking_rc = git_reference_lookup(&tracking, repo, tracking_name);
        const git_oid *start = git_reference_target(head);
        if (!tracking_rc) {
            git_checkout_options checkout;
            if (git_reference_peel(&tip, tracking, GIT_OBJECT_COMMIT) ||
                git_checkout_options_init(&checkout, GIT_CHECKOUT_OPTIONS_VERSION)) goto end;
            checkout.checkout_strategy = GIT_CHECKOUT_SAFE;
            if (git_checkout_tree(repo, tip, &checkout)) goto end;
            start = git_object_id(tip);
        } else if (tracking_rc != GIT_ENOTFOUND) goto end;
        if (!start || git_reference_create(&created, repo, ref, start, 0, "AppBot branch") ||
            git_repository_set_head(repo, ref)) goto end;
        result = WK_GIT_OK;
        goto end;
    }
    if (git_repository_open_ext(&repo, path, GIT_REPOSITORY_OPEN_NO_SEARCH, NULL) ||
        git_repository_is_bare(repo)) { result = WK_GIT_NO_REPO; goto end; }
    if (git_repository_head(&head, repo) || strcmp(ref, git_reference_name(head))) {
        result = WK_GIT_WRONG_BRANCH;
        goto end;
    }
    switch (operation) {
        case 1: result = edit(repo, file, value, NULL); break;
        case 2: result = edit(repo, file, value, replace); break;
        case 3: result = commit_selected(repo, head, file, value, out, out_size); break;
        case 4: result = push(repo, &c, ref); break;
        default: result = WK_GIT_BAD_INPUT; break;
    }
end:
    git_object_free(tip);
    git_reference_free(tracking);
    git_reference_free(created);
    git_reference_free(head);
    git_repository_free(repo);
    git_libgit2_shutdown();
    return result;
}
