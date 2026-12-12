#include "owner_ops.h"

#include <errno.h>
#include <fcntl.h>
#include <git2.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

enum { WK_LIMIT = 8192 };
struct connection { const char *url, *token; int auth_used, rejected; };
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
    if (!path) return 0;
    const char *ext = strrchr(path, '.');
    return ext && (!strcmp(ext, ".txt") || !strcmp(ext, ".md")) &&
        name_atom(path, (size_t)(ext - path), 64);
}
static int owner_branch_ref(char *ref, size_t size, const char *branch)
{
    if (!branch || !name_atom(branch, strlen(branch), 48)) return 0;
    int n = snprintf(ref, size, "refs/heads/appbot-test/%s", branch);
    return n > 0 && (size_t)n < size;
}
static int creds(git_credential **out, const char *url, const char *username, unsigned types, void *payload)
{
    (void)username;
    struct connection *c = payload;
    if (!url || strcmp(url, c->url) || c->auth_used || !(types & GIT_CREDENTIAL_USERPASS_PLAINTEXT))
        return GIT_EUSER;
    c->auth_used = 1;
    return git_credential_userpass_plaintext_new(out, "x-access-token", c->token);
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
    char input[WK_LIMIT + 1], output[WK_LIMIT + 1];
    if (!path_ok(file) || !value || strlen(value) > WK_LIMIT || (replace && (!*value || strlen(replace) > WK_LIMIT)))
        return WK_GIT_BAD_INPUT;
    if (!root || (dirfd = open(root, O_RDONLY | O_DIRECTORY | O_NOFOLLOW)) < 0) goto end;
    old = openat(dirfd, file, O_RDONLY | O_NOFOLLOW | O_NONBLOCK);
    if (old < 0 && errno != ENOENT) goto end;
    if (old >= 0 && (fstat(old, &st) || !S_ISREG(st.st_mode) || st.st_nlink != 1)) goto end;
    if (replace) {
        int original_length;
        if (old < 0 || (original_length = read_current(old, input, sizeof(input))) < 0 ||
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
    if (tmp < 0) goto end;
    have_temp = 1;
    if (write_full(tmp, value, strlen(value)) || fsync(tmp)) goto end;
    if (renameat(dirfd, temp, dirfd, file)) goto end;
    have_temp = 0;
    result = WK_GIT_OK;
end:
    if (tmp >= 0) close(tmp);
    if (have_temp) unlinkat(dirfd, temp, 0);
    if (old >= 0) close(old);
    if (dirfd >= 0) close(dirfd);
    return result;
}
static int commit_selected(git_repository *repo, const git_reference *head, const char *file, const char *message,
                           char *out, size_t out_size)
{
    int rc = WK_GIT_INTERNAL;
    git_commit *parent = NULL;
    git_tree *old_tree = NULL, *new_tree = NULL;
    git_index *index = NULL;
    git_signature *author = NULL;
    git_oid tree_id, commit_id;
    if (!path_ok(file) || !message || !*message || strlen(message) > 240 || strpbrk(message, "\r\n")) return WK_GIT_BAD_INPUT;
    const git_oid *oid = git_reference_target(head);
    if (!oid || git_commit_lookup(&parent, repo, oid) || git_commit_tree(&old_tree, parent) ||
        git_index_new(&index) || git_index_read_tree(index, old_tree)) goto end;
    /* Explicitly stage only the regular file, with no worktree filters or external Git process. */
    const char *root = git_repository_workdir(repo);
    int directory = root ? open(root, O_RDONLY | O_DIRECTORY | O_NOFOLLOW) : -1;
    int fd = directory >= 0 ? openat(directory, file, O_RDONLY | O_NOFOLLOW | O_NONBLOCK) : -1;
    struct stat st;
    char data[WK_LIMIT + 1];
    int n = (fd >= 0 && !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_nlink == 1)
         ? read_current(fd, data, sizeof(data)) : -1;
    if (fd >= 0) close(fd);
    if (directory >= 0) close(directory);
    if (n < 0 || memchr(data, '\0', (size_t)n)) { rc = WK_GIT_FILE_CONFLICT; goto end; }
    git_index_entry entry = {0};
    entry.path = file;
    entry.mode = GIT_FILEMODE_BLOB;
    if (git_blob_create_from_buffer(&entry.id, repo, data, (size_t)n) ||
        git_index_add(index, &entry) || git_index_write_tree_to(&tree_id, index, repo)) goto end;
    if (git_oid_equal(&tree_id, git_tree_id(old_tree))) { rc = WK_GIT_NO_CHANGES; goto end; }
    if (git_tree_lookup(&new_tree, repo, &tree_id) ||
        git_signature_now(&author, "AppBot Test", "appbot-test@users.noreply.github.com")) goto end;
    const git_commit *parents[] = { parent };
    if (git_commit_create(&commit_id, repo, NULL, author, author, NULL, message, new_tree, 1, parents)) goto end;
    /* Atomic expected-tip compare-and-swap; never rewrite a different checkout branch. */
    git_reference *updated = NULL;
    if (git_reference_create_matching(&updated, repo, git_reference_name(head), &commit_id, 1, oid, "AppBot test commit"))
        goto end;
    git_reference_free(updated);
    rc = git_oid_tostr(out, out_size, &commit_id) ? WK_GIT_OK : WK_GIT_INTERNAL;
end:
    git_signature_free(author);
    git_index_free(index);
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
    char spec[220];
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
        result ? WK_GIT_AUTH_OR_TRANSPORT : WK_GIT_OK;
}
int wk_git_owner_call(const char *path, const char *remote, const char *token,
    const char *branch, const char *ca_file, const char *ca_dir, int operation,
    const char *file, const char *value, const char *replace, char *out, size_t out_size)
{
    char ref[96];
    if (!path || !remote || strncmp(remote, "https://", 8) || !token || !*token ||
        !out || out_size < 41 || !owner_branch_ref(ref, sizeof(ref), branch)) return WK_GIT_BAD_INPUT;
    out[0] = '\0';
    int result = WK_GIT_INTERNAL;
    if (git_libgit2_init() < 1) return result;
    git_repository *repo = NULL;
    git_reference *head = NULL, *created = NULL;
    struct connection c = { remote, token, 0, 0 };
    if ((operation == 0 || operation == 4) &&
        (!(git_libgit2_features() & GIT_FEATURE_HTTPS) ||
         ((ca_file || ca_dir) && git_libgit2_opts(GIT_OPT_SET_SSL_CERT_LOCATIONS, ca_file, ca_dir)))) {
        result = WK_GIT_AUTH_OR_TRANSPORT;
        goto end;
    }
    if (operation == 0) {
        struct stat st;
        if (lstat(path, &st) == 0 || errno != ENOENT) { result = WK_GIT_REPO_EXISTS; goto end; }
        git_clone_options opts;
        if (git_clone_options_init(&opts, GIT_CLONE_OPTIONS_VERSION)) goto end;
        opts.checkout_branch = "main";
        opts.fetch_opts.callbacks.credentials = creds;
        opts.fetch_opts.callbacks.payload = &c;
        opts.fetch_opts.follow_redirects = GIT_REMOTE_REDIRECT_NONE;
        opts.fetch_opts.proxy_opts.type = GIT_PROXY_NONE;
        if (git_clone(&repo, remote, path, &opts)) { result = WK_GIT_AUTH_OR_TRANSPORT; goto end; }
        if (git_repository_head(&head, repo) || !git_reference_target(head) ||
            git_reference_create(&created, repo, ref, git_reference_target(head), 0, "AppBot test branch") ||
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
    git_reference_free(created);
    git_reference_free(head);
    git_repository_free(repo);
    git_libgit2_shutdown();
    return result;
}
